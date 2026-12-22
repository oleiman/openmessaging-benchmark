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

import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.proton.ProtonConnection;
import io.vertx.proton.ProtonDelivery;
import io.vertx.proton.ProtonHelper;
import io.vertx.proton.ProtonLink;
import io.vertx.proton.ProtonReceiver;
import io.vertx.proton.ProtonSender;
import io.vertx.proton.ProtonServer;
import io.vertx.proton.ProtonServerOptions;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.transport.DeliveryState;
import org.apache.qpid.proton.amqp.transport.ReceiverSettleMode;
import org.apache.qpid.proton.amqp.transport.SenderSettleMode;
import org.apache.qpid.proton.amqp.transport.Source;
import org.apache.qpid.proton.amqp.transport.Target;
import org.apache.qpid.proton.message.Message;

/**
 * A loopback stand-in for the queues POC's AMQP 1.0 server: a vertx-proton server on 127.0.0.1, on
 * an ephemeral port and its own Vert.x. Every connection it accepts runs on the one context the
 * server listens on, and so does all of its state; the knobs and records are safe to use from a
 * test's thread.
 *
 * <p>Like the broker, it grants each client sender min(100, 1,024 ÷ the client senders on that
 * connection) credit, and gives a credit back as it settles each transfer, so a held settlement
 * holds a credit. Unlike the broker, it works out a sender's share once, as the sender attaches,
 * and doesn't shrink the shares of the senders attached before it. It accepts every transfer
 * unless told otherwise.
 */
final class FakeAmqpBroker implements AutoCloseable {
    static final String NOT_FOUND = "amqp:not-found";
    static final String NO_SUCH_QUEUE = "no queue has that name";
    /** The default of the broker's queue_publisher_credit_window. */
    private static final int CREDIT_WINDOW = 100;

    /** A client connection, as the fake saw it. */
    static final class Connection {
        /** The links the client attached, refused ones included, in attach order. */
        final List<Link> links = new CopyOnWriteArrayList<>();
        /** The client's container id, from its open. */
        volatile String container;
        /** Whether the client sent an AMQP close, answered or not. */
        volatile boolean closedByClient;
        volatile boolean disconnected;

        private final ProtonConnection connection;
        // Touched only on the fake's context.
        private final Set<ProtonReceiver> senders = new HashSet<>();
        private final List<ProtonSender> receivers = new ArrayList<>();

        private Connection(ProtonConnection connection) {
            this.connection = connection;
        }
    }

    /** A link the client attached. */
    static final class Link {
        final String name;
        /** True for a client sender, whose messages the fake receives. */
        final boolean sender;
        /** The address of a sender's target, or of a receiver's source. */
        final String address;
        /** The settle modes the client asked for in its attach. */
        final SenderSettleMode senderSettleMode;
        final ReceiverSettleMode receiverSettleMode;
        final boolean refused;

        private Link(
                String name,
                boolean sender,
                String address,
                SenderSettleMode senderSettleMode,
                ReceiverSettleMode receiverSettleMode,
                boolean refused) {
            this.name = name;
            this.sender = sender;
            this.address = address;
            this.senderSettleMode = senderSettleMode;
            this.receiverSettleMode = receiverSettleMode;
            this.refused = refused;
        }
    }

    /** A client receiver's answer to a delivery the fake fed it. */
    static final class Disposition {
        final DeliveryState state;
        final boolean settled;

        private Disposition(DeliveryState state, boolean settled) {
            this.state = state;
            this.settled = settled;
        }
    }

    private static final class Held {
        final ProtonReceiver receiver;
        final ProtonDelivery delivery;
        final Message message;

        Held(ProtonReceiver receiver, ProtonDelivery delivery, Message message) {
            this.receiver = receiver;
            this.delivery = delivery;
            this.message = message;
        }
    }

    private final Vertx vertx = Vertx.vertx();
    private final Context context;
    private final ProtonServer server;

    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    private final List<Message> received = new CopyOnWriteArrayList<>();
    private final List<Disposition> dispositions = new CopyOnWriteArrayList<>();
    private final AtomicInteger maxReceiverCredit = new AtomicInteger();
    private volatile boolean sawDrain;

    private final Set<String> refused = ConcurrentHashMap.newKeySet();
    private volatile Integer senderCredit;
    private volatile Function<Message, DeliveryState> outcome = m -> Accepted.getInstance();
    private volatile boolean holdSettlements;
    private volatile boolean ignoreDetachesAndCloses;
    private volatile boolean ignoreAttaches;
    private volatile boolean routeToReceivers;

    // Touched only on the context.
    private final Deque<Held> held = new ArrayDeque<>();
    private final Map<String, Deque<Message>> queues = new HashMap<>();
    private final Map<String, List<ProtonSender>> receiversByAddress = new HashMap<>();
    /** The links the fake answered, by name. */
    private final Map<String, ProtonLink<?>> linksByName = new HashMap<>();

    FakeAmqpBroker() throws Exception {
        context = vertx.getOrCreateContext();
        server =
                ProtonServer.create(
                        vertx,
                        new ProtonServerOptions().setMaxFrameSize(BrokerLimits.MAX_FRAME_SIZE));
        server.connectHandler(this::accept);
        CompletableFuture<Void> listening = new CompletableFuture<>();
        context.runOnContext(
                v ->
                        server.listen(
                                0,
                                "127.0.0.1",
                                ar -> {
                                    if (ar.succeeded()) {
                                        listening.complete(null);
                                    } else {
                                        listening.completeExceptionally(ar.cause());
                                    }
                                }));
        try {
            listening.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            vertx.close();
            throw e;
        }
    }

    String endpoint() {
        return "127.0.0.1:" + port();
    }

    int port() {
        return server.actualPort();
    }

    // ---- Knobs.

    /** Grants every client sender this credit, instead of the broker's share of 1,024. */
    void grantSenderCredit(int credit) {
        senderCredit = credit;
    }

    /** The outcome for each received message, applied as it is settled. Accepted by default. */
    void outcome(Function<Message, DeliveryState> outcome) {
        this.outcome = outcome;
    }

    /** From now on, holds every received transfer unsettled until {@link #releaseSettlements}. */
    void holdSettlements() {
        holdSettlements = true;
    }

    /** Settles the {@code n} oldest held transfers, oldest first, and gives their credit back. */
    void releaseSettlements(int n) {
        onContext(
                () -> {
                    if (held.size() < n) {
                        throw new IllegalStateException(
                                "only " + held.size() + " settlements are held, not " + n);
                    }
                    for (int i = 0; i < n; i++) {
                        settle(held.poll());
                    }
                });
    }

    /** Refuses attaches to {@code address} with amqp:not-found, as the broker does. */
    void refuse(String address) {
        refused.add(address);
    }

    /**
     * Queues messages on {@code address}. They go to the client receivers attached there, round
     * robin, as their credit allows; any that don't fit wait for more credit or a later receiver.
     */
    void feed(String address, List<Message> messages) {
        onContext(
                () -> {
                    queues.computeIfAbsent(address, a -> new ArrayDeque<>()).addAll(messages);
                    pump(address);
                });
    }

    /**
     * From now on, also queues each message a client sender sends on its link's address, as {@link
     * #feed} does, so it goes on to the client receivers on that address. It still settles the
     * transfer as {@link #outcome} says.
     */
    void routeToReceivers() {
        routeToReceivers = true;
    }

    /** Closes the TCP connection that carries the link named {@code linkName}, with no AMQP close. */
    void dropConnectionOf(String linkName) {
        for (Connection c : connections) {
            for (Link l : c.links) {
                if (l.name.equals(linkName)) {
                    onContext(c.connection::disconnect);
                    return;
                }
            }
        }
        throw new IllegalArgumentException("no connection carries a link named " + linkName);
    }

    /** From now on, never answers a client's detach, link close or connection close. */
    void ignoreDetachesAndCloses() {
        ignoreDetachesAndCloses = true;
    }

    /** From now on, never answers a client's attach. It still records the link. */
    void ignoreAttaches() {
        ignoreAttaches = true;
    }

    /**
     * Closes the link named {@code linkName}, as the broker does when it ends a link: with the
     * error {@code condition} and {@code description}, or with no error if {@code condition} is
     * null.
     */
    void detachLink(String linkName, String condition, String description) {
        onContext(
                () -> {
                    ProtonLink<?> link = linksByName.get(linkName);
                    if (link == null) {
                        throw new IllegalArgumentException("no link named " + linkName);
                    }
                    if (condition != null) {
                        link.setCondition(ProtonHelper.condition(condition, description));
                    }
                    link.close();
                });
    }

    // ---- Records.

    /** Every connection the fake accepted, in the order it accepted them. */
    List<Connection> connections() {
        return new ArrayList<>(connections);
    }

    /** Every message the client senders sent, in arrival order. */
    List<Message> received() {
        return new ArrayList<>(received);
    }

    /** The dispositions the client receivers sent back for the messages the fake fed them. */
    List<Disposition> dispositions() {
        return new ArrayList<>(dispositions);
    }

    /** The most credit any client receiver had outstanding, seen at each of its flows. */
    int maxReceiverCredit() {
        return maxReceiverCredit.get();
    }

    /**
     * Whether any flow from a client receiver had drain set. The fake sees each flow that grants
     * credit; a vertx-proton receiver drains only while it has credit outstanding.
     */
    boolean sawDrain() {
        return sawDrain;
    }

    @Override
    public void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    // ---- The broker, on the context.

    private void accept(ProtonConnection conn) {
        Connection c = new Connection(conn);
        connections.add(c);
        conn.openHandler(
                ar -> {
                    c.container = conn.getRemoteContainer();
                    conn.open();
                });
        conn.closeHandler(
                ar -> {
                    c.closedByClient = true;
                    if (!ignoreDetachesAndCloses) {
                        conn.close();
                    }
                });
        conn.disconnectHandler(
                x -> {
                    c.disconnected = true;
                    for (List<ProtonSender> onAddress : receiversByAddress.values()) {
                        onAddress.removeAll(c.receivers);
                    }
                });
        conn.sessionOpenHandler(session -> session.open());
        conn.receiverOpenHandler(r -> onClientSender(c, r));
        conn.senderOpenHandler(s -> onClientReceiver(c, s));
    }

    private void onClientSender(Connection c, ProtonReceiver r) {
        Target target = r.getRemoteTarget();
        String address = target == null ? null : target.getAddress();
        boolean refuse = address != null && refused.contains(address);
        c.links.add(record(r, true, address, refuse));
        if (ignoreAttaches) {
            return;
        }
        r.setSource(r.getRemoteSource());
        if (refuse) {
            refuse(r);
            return;
        }
        r.setTarget(target);
        r.setPrefetch(0);
        r.setAutoAccept(false);
        r.handler((delivery, message) -> onTransfer(r, address, delivery, message));
        answerDetach(r, () -> c.senders.remove(r));
        c.senders.add(r);
        linksByName.put(r.getName(), r);
        r.open();
        Integer fixed = senderCredit;
        int credit =
                fixed != null
                        ? fixed
                        : Math.min(
                                CREDIT_WINDOW,
                                BrokerLimits.MAX_HELD_TRANSFERS_PER_CONNECTION / c.senders.size());
        if (credit > 0) {
            r.flow(credit);
        }
    }

    private void onTransfer(
            ProtonReceiver r, String address, ProtonDelivery delivery, Message message) {
        received.add(message);
        if (routeToReceivers) {
            queues.computeIfAbsent(address, a -> new ArrayDeque<>()).add(message);
            pump(address);
        }
        Held h = new Held(r, delivery, message);
        if (holdSettlements) {
            held.add(h);
        } else {
            settle(h);
        }
    }

    private void settle(Held h) {
        h.delivery.disposition(outcome.apply(h.message), true);
        if (h.receiver.isOpen()) {
            h.receiver.flow(1);
        }
    }

    private void onClientReceiver(Connection c, ProtonSender s) {
        Source source = s.getRemoteSource();
        String address = source == null ? null : source.getAddress();
        boolean refuse = address != null && refused.contains(address);
        c.links.add(record(s, false, address, refuse));
        if (ignoreAttaches) {
            return;
        }
        s.setTarget(s.getRemoteTarget());
        if (refuse) {
            refuse(s);
            return;
        }
        s.setSource(source);
        List<ProtonSender> onAddress =
                receiversByAddress.computeIfAbsent(address, a -> new ArrayList<>());
        s.sendQueueDrainHandler(
                x -> {
                    maxReceiverCredit.accumulateAndGet(s.getCredit(), Math::max);
                    if (s.getDrain()) {
                        sawDrain = true;
                    }
                    pump(address);
                });
        answerDetach(s, () -> onAddress.remove(s));
        onAddress.add(s);
        c.receivers.add(s);
        linksByName.put(s.getName(), s);
        s.open();
    }

    /** Sends queued messages to the address's receivers, one each in turn, while any has credit. */
    private void pump(String address) {
        Deque<Message> queue = queues.get(address);
        List<ProtonSender> links = receiversByAddress.get(address);
        if (queue == null || links == null) {
            return;
        }
        boolean progress = true;
        while (progress && !queue.isEmpty()) {
            progress = false;
            for (ProtonSender s : links) {
                if (queue.isEmpty()) {
                    break;
                }
                if (!s.sendQueueFull()) {
                    s.send(
                            queue.poll(),
                            d ->
                                    dispositions.add(
                                            new Disposition(
                                                    d.getRemoteState(), d.remotelySettled())));
                    progress = true;
                }
            }
        }
    }

    /** Answers the attach with no terminus on the queue's side, then detaches with the error. */
    private static void refuse(ProtonLink<?> link) {
        link.open();
        link.setCondition(ProtonHelper.condition(NOT_FOUND, NO_SUCH_QUEUE));
        link.close();
    }

    private <T extends ProtonLink<T>> void answerDetach(T link, Runnable onDetached) {
        link.closeHandler(
                ar -> {
                    onDetached.run();
                    if (!ignoreDetachesAndCloses) {
                        link.close();
                    }
                });
        link.detachHandler(
                ar -> {
                    onDetached.run();
                    if (!ignoreDetachesAndCloses) {
                        link.detach();
                    }
                });
    }

    private static Link record(ProtonLink<?> link, boolean sender, String address, boolean refused) {
        org.apache.qpid.proton.engine.Link p = protonLink(link);
        return new Link(
                link.getName(),
                sender,
                address,
                p.getRemoteSenderSettleMode(),
                p.getRemoteReceiverSettleMode(),
                refused);
    }

    /**
     * The proton-j link behind a vertx-proton one. vertx-proton's API shows only the QoS a peer
     * asked for, not its raw settle modes, so the fake reads them from proton-j.
     */
    private static org.apache.qpid.proton.engine.Link protonLink(ProtonLink<?> link) {
        try {
            Field f = Class.forName("io.vertx.proton.impl.ProtonLinkImpl").getDeclaredField("link");
            f.setAccessible(true);
            return (org.apache.qpid.proton.engine.Link) f.get(link);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot reach the proton-j link of " + link, e);
        }
    }

    /** Runs {@code action} on the context, and waits for it. Never call it from the context. */
    private void onContext(Runnable action) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        context.runOnContext(
                v -> {
                    try {
                        action.run();
                        done.complete(null);
                    } catch (Throwable t) {
                        done.completeExceptionally(t);
                    }
                });
        try {
            done.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof RuntimeException
                    ? (RuntimeException) cause
                    : new IllegalStateException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (TimeoutException e) {
            throw new IllegalStateException("the fake broker's context did not run the action", e);
        }
    }
}
