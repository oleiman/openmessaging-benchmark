/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.openmessaging.benchmark.driver.amqp;

import io.openmessaging.benchmark.driver.BenchmarkProducer;
import io.vertx.core.Context;
import io.vertx.proton.ProtonDelivery;
import io.vertx.proton.ProtonSender;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.UnsignedLong;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.Modified;
import org.apache.qpid.proton.amqp.messaging.Outcome;
import org.apache.qpid.proton.amqp.messaging.Rejected;
import org.apache.qpid.proton.amqp.messaging.Released;
import org.apache.qpid.proton.amqp.messaging.Target;
import org.apache.qpid.proton.amqp.transport.DeliveryState;
import org.apache.qpid.proton.codec.DroppingWritableBuffer;
import org.apache.qpid.proton.message.Message;

/**
 * An OMB producer on one sender link, with at most {@code window} sends unsettled on it.
 *
 * <p>A send waits in the link's queue until the link has fewer than {@code window} unsettled sends
 * and the broker's credit for one more. While it waits, it holds room in the worker's {@link
 * ProducerBuffer}, which all its producers share: its encoded size plus {@link
 * #QUEUED_OVERHEAD_BYTES}, so the buffer bounds the heap however small the payloads. The room comes
 * back as the message goes out. Once the buffer is full, {@link #sendAsync} blocks until room
 * frees. So publish latency includes the time a message waits here, and publish delay rises once
 * the buffer is full.
 *
 * <p>A send's future completes when the broker settles it as accepted, and fails when the broker
 * settles it any other way. Once the link is gone (see {@link AttachedLink#closed()}), every
 * message it held fails, queued or unsettled.
 *
 * <p>Each message's id is the producer's id and the message's sequence number on it, and the
 * producer tallies each message that goes out, and how the broker settles it, in the worker's
 * {@link DeliveryCheck}.
 *
 * <p>Once {@link #close()} has been called, on any thread, a send throws an {@link
 * IllegalStateException} at once, without taking room in the buffer, as Kafka's producer does
 * after close. OMB's threads go on sending on a closed producer until they end their pass over
 * their producers, which may be after the driver has closed Vert.x. The throw ends a thread's
 * loop with one logged error, where a failed future would log a warning for each send left.
 *
 * <p>Threads: {@link #sendAsync} may block, so call it from OMB's threads, never from an event
 * loop. All the link's state lives on the link's context: the methods hand their work there and
 * return, and the futures complete there, unless they fail at once.
 */
public final class AmqpProducer implements BenchmarkProducer {
    /**
     * What a queued message takes in the buffer on top of its encoded size: a fixed allowance for
     * the objects that hold it (the message and its sections, the send and its future), so that
     * even an empty payload takes room.
     */
    static final int QUEUED_OVERHEAD_BYTES = 512;

    private final AttachedLink<ProtonSender> link;
    private final ProtonSender sender;
    private final Context context;
    private final int window;
    private final ProducerBuffer buffer;
    /** The queue the link sends to: its target's address, set when the pool made the link. */
    private final String queue;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private final DeliveryCheck check;
    private final long producerId;
    /** The sequence number of the next message. */
    private final AtomicLong nextSeq = new AtomicLong();
    /** The link's credit, as the context last saw it. */
    private volatile int credit;
    /**
     * The broker's max-message-size for the link, if it set one. {@link #start()} sets it on the
     * context, and {@link #sendAsync} reads it on the caller's thread.
     */
    private volatile long linkMaxMessageBytes = Long.MAX_VALUE;
    /**
     * Set by {@link #close()} on the caller's thread, so that {@link #sendAsync} sees it at once,
     * even once the context runs no more tasks.
     */
    private volatile boolean closeCalled;

    // Touched only on the context.
    /** Sends waiting for the window or credit, oldest first, each holding room in the buffer. */
    private final Deque<Send> queued = new ArrayDeque<>();
    /** Sends gone out that the broker hasn't settled, oldest first. */
    private final Set<Send> unsettled = new LinkedHashSet<>();
    /** Set once {@link #close()} has run here: nothing more goes out. */
    private boolean closing;
    /** Set once the detach has started, when nothing that went out is left unsettled. */
    private boolean detaching;
    /** Why the link is gone, once it is. */
    private String closedReason;

    AmqpProducer(
            AttachedLink<ProtonSender> link,
            int window,
            ProducerBuffer buffer,
            DeliveryCheck check) {
        if (window < 1) {
            throw new IllegalArgumentException("window must be at least 1, got " + window);
        }
        this.link = link;
        this.sender = link.link();
        this.context = link.context();
        this.window = window;
        this.buffer = buffer;
        this.check = check;
        this.producerId = check.newProducerId();
        // Read here, maybe off the context: the pool set the target as it made the link, and
        // nothing changes it once the attach has completed.
        this.queue =
                sender.getTarget() instanceof Target
                        ? ((Target) sender.getTarget()).getAddress()
                        : null;
        // This may not be the context's thread, and a stage on a completed future runs on the
        // thread that adds it: so watch the link from its context.
        context.runOnContext(v -> start());
    }

    /**
     * Sends {@code payload} as one Data section, with its creation time now and its message-id
     * from {@link DeliveryCheck#messageId}. Blocks while the buffer has no room for it. The key is
     * ignored.
     *
     * <p>A message that encodes to more than the broker takes fails at once, without being sent and
     * without waiting for room: over {@link BrokerLimits#MAX_MESSAGE_BYTES}, or over the link's
     * max-message-size. The producer reads that limit on the link's context just after it's made,
     * so a send made before then is checked there instead, before it queues.
     *
     * <p>Once {@link #close()} has been called, the send throws an {@link
     * IllegalStateException} at once, before it takes room, as Kafka's producer does after
     * close. A send that was waiting for room when {@code close()} was called gives the room back
     * once it gets it, and throws the same way.
     */
    @Override
    public CompletableFuture<Void> sendAsync(Optional<String> key, byte[] payload) {
        if (closeCalled) {
            throw producerClosed();
        }
        long seq = nextSeq.getAndIncrement();
        Message message = Message.Factory.create();
        message.setMessageId(DeliveryCheck.messageId(producerId, seq));
        message.setBody(new Data(new Binary(payload)));
        message.setCreationTime(System.currentTimeMillis());
        int encodedBytes = message.encode(new DroppingWritableBuffer());
        if (encodedBytes > BrokerLimits.MAX_MESSAGE_BYTES) {
            return failed(
                    tooBig(
                            encodedBytes,
                            "the broker's limit of " + BrokerLimits.MAX_MESSAGE_BYTES));
        }
        long linkLimit = linkMaxMessageBytes;
        if (encodedBytes > linkLimit) {
            return failed(tooBig(encodedBytes, "the link's max-message-size of " + linkLimit));
        }
        // At most 65,024 + 512, given the broker's limit.
        int charge = encodedBytes + QUEUED_OVERHEAD_BYTES;
        try {
            buffer.acquire(charge);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failed(new InterruptedIOException("interrupted waiting for room in the buffer"));
        }
        // close() may have been called while this send waited for room. If it's called after this
        // check instead, the send queues on the context and holds its room until the link is gone.
        if (closeCalled) {
            buffer.release(charge);
            throw producerClosed();
        }
        Send send = new Send(message, seq, encodedBytes, charge);
        context.runOnContext(v -> enqueue(send));
        return send.future;
    }

    /**
     * The link's credit now: what the broker granted, less what has gone out since. It reads 0
     * until the producer has started on the link's context. Safe from any thread.
     */
    int credit() {
        return credit;
    }

    /**
     * Stops sending and returns. From here on, {@link #sendAsync} throws an {@link
     * IllegalStateException}, and nothing more goes out. The link detaches once the broker has
     * settled each message that went out, so that none is left in doubt; the driver's close bounds
     * that wait. {@link #closed()} completes once the link is gone.
     */
    @Override
    public void close() {
        closeCalled = true;
        context.runOnContext(
                v -> {
                    if (closedReason == null && !closing) {
                        closing = true;
                        detachOnceSettled();
                    }
                });
    }

    /**
     * Completes when the link's {@link AttachedLink#closed()} does, after every message the link
     * held has failed.
     */
    CompletableFuture<Void> closed() {
        return closed;
    }

    // The rest runs on the context.

    private void start() {
        UnsignedLong max = sender.getRemoteMaxMessageSize();
        // 0 is no limit, and so is a size past Long.MAX_VALUE, which reads as negative. From here
        // on sendAsync checks it; enqueue checks the sends that came before.
        if (max != null && max.longValue() > 0) {
            linkMaxMessageBytes = max.longValue();
        }
        // Runs now if the link is gone already. The pool completes it on this context.
        link.closed()
                .whenComplete((reason, t) -> linkClosed(t == null ? reason : String.valueOf(t)));
        // Called at each flow from the broker that leaves credit, and now if there is some.
        sender.sendQueueDrainHandler(s -> pump());
        pump();
    }

    private void enqueue(Send send) {
        if (closedReason != null) {
            buffer.release(send.charge);
            send.future.completeExceptionally(linkClosedError());
        } else if (send.encodedBytes > linkMaxMessageBytes) {
            // Sent before start() read the link's limit.
            buffer.release(send.charge);
            send.future.completeExceptionally(
                    tooBig(
                            send.encodedBytes,
                            "the link's max-message-size of " + linkMaxMessageBytes));
        } else {
            queued.add(send);
            pump();
        }
    }

    /** Once closing, detaches as soon as nothing that went out is left unsettled. */
    private void detachOnceSettled() {
        if (closing && !detaching && closedReason == null && unsettled.isEmpty()) {
            detaching = true;
            // Not detach(): that leaves the link active on this side, and the pool would take the
            // broker's answer for a detach the broker started.
            sender.close();
        }
    }

    /** Sends the queued messages, oldest first, while the window and the credit allow. */
    private void pump() {
        while (closedReason == null
                && !closing
                && !queued.isEmpty()
                && unsettled.size() < window
                && !sender.sendQueueFull()) {
            Send send = queued.poll();
            buffer.release(send.charge);
            unsettled.add(send);
            check.sent(producerId, send.seq);
            sender.send(send.message, delivery -> updated(send, delivery));
        }
        credit = sender.getCredit();
    }

    private void updated(Send send, ProtonDelivery delivery) {
        // Not settled yet, or failed already as the link went.
        if (!delivery.remotelySettled() || !unsettled.remove(send)) {
            return;
        }
        DeliveryState state = delivery.getRemoteState();
        if (state instanceof Accepted) {
            check.accepted(producerId, send.seq);
            send.future.complete(null);
        } else {
            // Rejected, released or modified: the broker didn't take it. With no outcome, it may
            // have, so the message stays in doubt.
            if (state instanceof Outcome) {
                check.refused(producerId, send.seq);
            }
            send.future.completeExceptionally(new IOException(outcome(state)));
        }
        pump();
        detachOnceSettled();
    }

    private void linkClosed(String reason) {
        closedReason = reason;
        // Oldest first: the unsettled went out before any of the queued.
        List<Send> lost = new ArrayList<>(unsettled);
        unsettled.clear();
        for (Send send : lost) {
            send.future.completeExceptionally(linkClosedError());
        }
        for (Send send = queued.poll(); send != null; send = queued.poll()) {
            buffer.release(send.charge);
            send.future.completeExceptionally(linkClosedError());
        }
        closed.complete(null);
    }

    private IOException linkClosedError() {
        return new IOException("link closed: " + closedReason);
    }

    private static String outcome(DeliveryState state) {
        if (state instanceof Rejected) {
            return "rejected: " + ConnectionPool.condition(((Rejected) state).getError());
        }
        if (state instanceof Released) {
            return "released";
        }
        if (state instanceof Modified) {
            return "modified";
        }
        return state == null ? "settled with no outcome" : "settled as " + state.getType();
    }

    private IllegalStateException producerClosed() {
        return new IllegalStateException("producer for queue '" + queue + "' is closed");
    }

    private static IllegalArgumentException tooBig(int encodedBytes, String limit) {
        return new IllegalArgumentException(
                "message of " + encodedBytes + " bytes, encoded, is over " + limit + " bytes");
    }

    private static CompletableFuture<Void> failed(Throwable t) {
        CompletableFuture<Void> f = new CompletableFuture<>();
        f.completeExceptionally(t);
        return f;
    }

    /** One message, from {@link #sendAsync} until the broker settles it or the link goes. */
    private static final class Send {
        final Message message;
        final long seq;
        final int encodedBytes;
        /** The room it holds in the buffer until it goes out. */
        final int charge;
        final CompletableFuture<Void> future = new CompletableFuture<>();

        Send(Message message, long seq, int encodedBytes, int charge) {
            this.message = message;
            this.seq = seq;
            this.encodedBytes = encodedBytes;
            this.charge = charge;
        }
    }
}
