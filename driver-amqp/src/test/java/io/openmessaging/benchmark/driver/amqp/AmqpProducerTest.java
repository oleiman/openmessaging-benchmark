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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.proton.ProtonConnection;
import io.vertx.proton.ProtonSender;
import io.vertx.proton.ProtonServer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.Symbol;
import org.apache.qpid.proton.amqp.UnsignedLong;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.Modified;
import org.apache.qpid.proton.amqp.messaging.Rejected;
import org.apache.qpid.proton.amqp.messaging.Released;
import org.apache.qpid.proton.amqp.transport.ErrorCondition;
import org.apache.qpid.proton.codec.DroppingWritableBuffer;
import org.apache.qpid.proton.message.Message;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

public class AmqpProducerTest {
    private static final String CONTAINER = "omb-producer-test";
    /** A buffer no test fills unless it means to. */
    private static final long ROOMY = 1 << 20;

    /** sendAsync blocks by design: a test that breaks it fails here, rather than hang the build. */
    @Rule public final Timeout timeout = Timeout.seconds(60);

    private Vertx vertx;
    private FakeAmqpBroker fake;
    private final DeliveryCheck check = new DeliveryCheck();
    /** Pools first, then the servers, so the pools close before the servers go away. */
    private final List<AutoCloseable> toClose = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        vertx = Vertx.vertx();
        fake = new FakeAmqpBroker();
    }

    @After
    public void tearDown() throws Exception {
        for (AutoCloseable c : toClose) {
            c.close();
        }
        fake.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** A sender link to {@code endpoint}, on a pool of its own. */
    private AttachedLink<ProtonSender> attach(String endpoint) throws Exception {
        ConnectionPool pool =
                new ConnectionPool(vertx, Collections.singletonList(endpoint), CONTAINER, 64);
        toClose.add(0, pool);
        return get(pool.attachSender("q"));
    }

    private AmqpProducer producer(int window, ProducerBuffer buffer) throws Exception {
        return new AmqpProducer(attach(fake.endpoint()), window, buffer, check);
    }

    /** The name of the one link the fake holds. */
    private String linkName() {
        return fake.connections().get(0).links.get(0).name;
    }

    /**
     * A bare vertx-proton server on 127.0.0.1, for a broker the fake can't play: it hands each
     * connection to {@code onConnect}. Returns its endpoint.
     */
    private String server(Consumer<ProtonConnection> onConnect) throws Exception {
        Vertx serverVertx = Vertx.vertx();
        toClose.add(
                () ->
                        serverVertx
                                .close()
                                .toCompletionStage()
                                .toCompletableFuture()
                                .get(10, TimeUnit.SECONDS));
        ProtonServer server = ProtonServer.create(serverVertx);
        server.connectHandler(onConnect::accept);
        CompletableFuture<Integer> port = new CompletableFuture<>();
        server.listen(
                0,
                "127.0.0.1",
                ar -> {
                    if (ar.succeeded()) {
                        port.complete(ar.result().actualPort());
                    } else {
                        port.completeExceptionally(ar.cause());
                    }
                });
        return "127.0.0.1:" + get(port);
    }

    /**
     * A broker that sets a max-message-size of 100 bytes on the links it accepts, and adds what
     * they receive to {@code received}. Returns its endpoint.
     */
    private String limitedServer(List<Message> received) throws Exception {
        return server(
                conn -> {
                    conn.openHandler(ar -> conn.open());
                    conn.sessionOpenHandler(session -> session.open());
                    conn.receiverOpenHandler(
                            r -> {
                                r.setTarget(r.getRemoteTarget());
                                r.setMaxMessageSize(UnsignedLong.valueOf(100));
                                // Credit by prefetch; accepts each message once handled.
                                r.handler((delivery, message) -> received.add(message));
                                r.open();
                            });
                });
    }

    private static List<CompletableFuture<Void>> send(AmqpProducer p, int n, byte[] payload) {
        List<CompletableFuture<Void>> sends = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            sends.add(p.sendAsync(Optional.empty(), payload));
        }
        return sends;
    }

    /**
     * Waits until the fake has received {@code received} messages and the buffer holds the room of
     * {@code queued} more. A test's messages are all the same size, so the first one the fake
     * received gives the room each takes.
     */
    private void awaitQueued(int received, ProducerBuffer buffer, int queued) throws Exception {
        await(() -> fake.received().size() == received);
        long held = (long) queued * charge(fake.received().get(0));
        await(() -> buffer.used() == held);
    }

    /**
     * {@link #awaitQueued}, then checks that neither moves on: no more messages go out without a
     * settlement.
     */
    private void awaitSteady(int received, ProducerBuffer buffer, int queued) throws Exception {
        awaitQueued(received, buffer, queued);
        Thread.sleep(200);
        assertEquals(received, fake.received().size());
        assertEquals((long) queued * charge(fake.received().get(0)), buffer.used());
    }

    /** A message's encoded size, measured on the copy the broker received. */
    private static int encodedSize(Message m) {
        return m.encode(new DroppingWritableBuffer());
    }

    /** The room a message takes in the buffer, from the copy the broker received. */
    private static int charge(Message m) {
        return encodedSize(m) + AmqpProducer.QUEUED_OVERHEAD_BYTES;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(UTF_8);
    }

    private static byte[] body(Message m) {
        Binary b = ((Data) m.getBody()).getValue();
        int from = b.getArrayOffset();
        return Arrays.copyOfRange(b.getArray(), from, from + b.getLength());
    }

    /** The check's tallies, as the driver would log them. */
    private JsonNode tallies() throws Exception {
        return new ObjectMapper().readTree(check.line("none", 0));
    }

    private static <T> T get(CompletableFuture<T> f) throws Exception {
        return f.get(10, TimeUnit.SECONDS);
    }

    private static Throwable failure(CompletableFuture<?> f) throws Exception {
        try {
            f.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        }
        fail("expected a failure");
        return null;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting");
            }
            Thread.sleep(10);
        }
    }

    /** Waits until everything handed to the link's context before this has run there. */
    private static void awaitContext(AttachedLink<?> link) throws Exception {
        CompletableFuture<Void> ran = new CompletableFuture<>();
        link.context().runOnContext(v -> ran.complete(null));
        get(ran);
    }

    /**
     * Makes {@code send} on a thread of its own and returns its future, failing the test if the
     * call hasn't returned within 1 s: if it waits for room, say.
     */
    private static CompletableFuture<Void> returnsAtOnce(Supplier<CompletableFuture<Void>> send)
            throws Exception {
        CompletableFuture<CompletableFuture<Void>> call = new CompletableFuture<>();
        Thread t = new Thread(() -> call.complete(send.get()));
        t.setDaemon(true);
        t.start();
        try {
            return call.get(1, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("the send was still blocked after 1 s", e);
        }
    }

    @Test
    public void acceptedCompletesTheFuture() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(16, buffer);
        long before = System.currentTimeMillis();
        List<CompletableFuture<Void>> sends = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            sends.add(p.sendAsync(Optional.of("ignored"), bytes("message " + i)));
        }
        long after = System.currentTimeMillis();
        for (CompletableFuture<Void> s : sends) {
            get(s);
        }
        List<Message> received = fake.received();
        assertEquals(10, received.size());
        for (int i = 0; i < 10; i++) {
            Message m = received.get(i);
            assertArrayEquals(bytes("message " + i), body(m));
            long created = m.getCreationTime();
            assertTrue(before + " <= " + created + " <= " + after, before <= created);
            assertTrue(before + " <= " + created + " <= " + after, created <= after);
        }
        assertEquals(0, buffer.used());
    }

    @Test
    public void windowCapsUnsettledSends() throws Exception {
        fake.grantSenderCredit(100);
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(4, buffer);
        List<CompletableFuture<Void>> sends = send(p, 20, new byte[100]);
        // 4 go out, though the credit would take 100, and 16 wait in the buffer.
        awaitSteady(4, buffer, 16);

        fake.releaseSettlements(2);
        get(sends.get(0));
        get(sends.get(1));
        awaitSteady(6, buffer, 14);
    }

    @Test
    public void brokerCreditCapsSendsBelowTheWindow() throws Exception {
        fake.grantSenderCredit(5);
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(16, buffer);
        await(() -> p.credit() == 5);
        send(p, 10, new byte[100]);
        awaitSteady(5, buffer, 5);
        await(() -> p.credit() == 0);
    }

    @Test
    public void rejectedReleasedModifiedFail() throws Exception {
        fake.outcome(
                m -> {
                    switch (new String(body(m), UTF_8)) {
                        case "reject":
                            Rejected rejected = new Rejected();
                            rejected.setError(
                                    new ErrorCondition(
                                            Symbol.valueOf("amqp:precondition-failed"),
                                            "queue is full"));
                            return rejected;
                        case "release":
                            return Released.getInstance();
                        case "modify":
                            return new Modified();
                        default:
                            return Accepted.getInstance();
                    }
                });
        AmqpProducer p = producer(16, new ProducerBuffer(ROOMY));
        CompletableFuture<Void> rejected = p.sendAsync(Optional.empty(), bytes("reject"));
        CompletableFuture<Void> released = p.sendAsync(Optional.empty(), bytes("release"));
        CompletableFuture<Void> modified = p.sendAsync(Optional.empty(), bytes("modify"));
        CompletableFuture<Void> accepted = p.sendAsync(Optional.empty(), bytes("accept"));
        assertEquals(
                "rejected: amqp:precondition-failed: queue is full",
                failure(rejected).getMessage());
        assertEquals("released", failure(released).getMessage());
        assertEquals("modified", failure(modified).getMessage());
        get(accepted);
        // The broker took none of the three, and said so: they're refused, not in doubt.
        JsonNode t = tallies();
        assertEquals(1, t.get("accepted").asLong());
        assertEquals(3, t.get("refused").asLong());
        assertEquals(0, t.get("inDoubt").asLong());
    }

    @Test
    public void lostConnectionFailsEveryHeldMessage() throws Exception {
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(4, buffer);
        List<CompletableFuture<Void>> sends = send(p, 10, new byte[100]);
        // 4 are out, unsettled, and 6 wait in the buffer.
        awaitQueued(4, buffer, 6);

        fake.dropConnectionOf(linkName());
        String expected = "link closed: connection to " + fake.endpoint() + " lost";
        for (CompletableFuture<Void> s : sends) {
            assertEquals(expected, failure(s).getMessage());
        }
        get(p.closed());
        assertEquals(0, buffer.used());
    }

    @Test
    public void oversizeFailsWithoutSending() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(16, buffer);
        CompletableFuture<Void> oversize = p.sendAsync(Optional.empty(), new byte[65025]);
        assertTrue("not failed at once", oversize.isCompletedExceptionally());
        String message = failure(oversize).getMessage();
        assertTrue(message, message.contains("65024"));
        assertEquals(0, buffer.used());

        // The link still works, and the oversize message never went out on it.
        get(p.sendAsync(Optional.empty(), bytes("after")));
        assertEquals(1, fake.received().size());
        assertArrayEquals(bytes("after"), body(fake.received().get(0)));
    }

    @Test
    public void aMessageOfExactlyTheLimitIsSent() throws Exception {
        AmqpProducer p = producer(16, new ProducerBuffer(ROOMY));
        // What the encoding adds to a payload this long, measured on a message the fake received.
        get(p.sendAsync(Optional.empty(), new byte[1000]));
        int overhead = encodedSize(fake.received().get(0)) - 1000;
        int largest = BrokerLimits.MAX_MESSAGE_BYTES - overhead;

        get(p.sendAsync(Optional.empty(), new byte[largest]));
        String message = failure(p.sendAsync(Optional.empty(), new byte[largest + 1])).getMessage();
        assertTrue(message, message.contains((BrokerLimits.MAX_MESSAGE_BYTES + 1) + " bytes"));
        assertTrue(message, message.contains(BrokerLimits.MAX_MESSAGE_BYTES + " bytes"));
        assertEquals(2, fake.received().size());
    }

    @Test
    public void overTheLinksMaxMessageSizeFailsWithoutSending() throws Exception {
        List<Message> received = new CopyOnWriteArrayList<>();
        AttachedLink<ProtonSender> link = attach(limitedServer(received));
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = new AmqpProducer(link, 16, buffer, check);
        // The producer reads the link's limit on the link's context, once it's made.
        awaitContext(link);
        CompletableFuture<Void> oversize = p.sendAsync(Optional.empty(), new byte[200]);
        assertTrue("not failed at once", oversize.isCompletedExceptionally());
        String message = failure(oversize).getMessage();
        assertTrue(message, message.contains("max-message-size of 100 bytes"));
        assertEquals(0, buffer.used());

        get(p.sendAsync(Optional.empty(), bytes("fits")));
        assertEquals(1, received.size());
        assertArrayEquals(bytes("fits"), body(received.get(0)));
    }

    /**
     * Tests that a message over the broker's limit or the link's max-message-size fails at once
     * when the buffer is full.
     */
    @Test
    public void oversizeMessagesFailAtOnceWhenTheBufferIsFull() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(1);
        // The test takes the buffer's only byte, so a send that asked for room would wait.
        buffer.acquire(1);

        // The fake sets no max-message-size, so only the broker's limit applies on its link.
        AmqpProducer onFake = producer(16, buffer);
        CompletableFuture<Void> overBroker =
                returnsAtOnce(() -> onFake.sendAsync(Optional.empty(), new byte[65025]));
        assertTrue("not failed at once", overBroker.isCompletedExceptionally());
        String brokerMessage = failure(overBroker).getMessage();
        assertTrue(brokerMessage, brokerMessage.contains("65024"));

        List<Message> received = new CopyOnWriteArrayList<>();
        AttachedLink<ProtonSender> link = attach(limitedServer(received));
        AmqpProducer onLimited = new AmqpProducer(link, 16, buffer, check);
        awaitContext(link);
        CompletableFuture<Void> overLink =
                returnsAtOnce(() -> onLimited.sendAsync(Optional.empty(), new byte[200]));
        assertTrue("not failed at once", overLink.isCompletedExceptionally());
        String linkMessage = failure(overLink).getMessage();
        assertTrue(linkMessage, linkMessage.contains("max-message-size of 100 bytes"));

        assertEquals(1, buffer.used());
        assertEquals(0, fake.received().size());
        assertEquals(0, received.size());
    }

    /**
     * Tests that a message over the link's max-message-size fails on the link's context, and the
     * link stays attached, when it is sent before the producer has read that limit.
     */
    @Test
    public void aSendBeforeTheLinksLimitIsReadFailsOnTheContext() throws Exception {
        List<Message> received = new CopyOnWriteArrayList<>();
        AttachedLink<ProtonSender> link = attach(limitedServer(received));
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        // Hold the link's context, so the producer reads the limit only after the send.
        CountDownLatch gate = new CountDownLatch(1);
        CompletableFuture<Void> holding = new CompletableFuture<>();
        link.context()
                .runOnContext(
                        v -> {
                            holding.complete(null);
                            try {
                                gate.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        });
        get(holding);
        AmqpProducer p;
        CompletableFuture<Void> early;
        try {
            p = new AmqpProducer(link, 16, buffer, check);
            early = p.sendAsync(Optional.empty(), new byte[200]);
            assertFalse("failed before the producer read the link's limit", early.isDone());
        } finally {
            gate.countDown();
        }
        String message = failure(early).getMessage();
        assertTrue(message, message.contains("max-message-size of 100 bytes"));
        assertEquals(0, buffer.used());

        get(p.sendAsync(Optional.empty(), bytes("fits")));
        assertEquals(1, received.size());
        assertArrayEquals(bytes("fits"), body(received.get(0)));
    }

    /**
     * A broker whose credit comes apart from its settlements: the queue drains on new credit, and
     * on a settlement that brings none.
     */
    @Test
    public void newCreditAndSettlementsEachLetTheQueueDrain() throws Exception {
        CompletableFuture<Runnable> grant = new CompletableFuture<>();
        List<Message> received = new CopyOnWriteArrayList<>();
        String endpoint =
                server(
                        conn -> {
                            conn.openHandler(ar -> conn.open());
                            conn.sessionOpenHandler(session -> session.open());
                            conn.receiverOpenHandler(
                                    r -> {
                                        r.setTarget(r.getRemoteTarget());
                                        // No credit until the test grants it, and none back as
                                        // it accepts each message once handled.
                                        r.setPrefetch(0);
                                        r.handler((delivery, message) -> received.add(message));
                                        r.open();
                                        Context context = Vertx.currentContext();
                                        grant.complete(
                                                () -> context.runOnContext(v -> r.flow(100)));
                                    });
                        });
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = new AmqpProducer(attach(endpoint), 1, buffer, check);
        List<CompletableFuture<Void>> sends = send(p, 3, new byte[100]);
        Thread.sleep(200);
        assertEquals(0, received.size());

        // The credit sends the first; each settlement, with a window of 1, the next.
        get(grant).run();
        for (CompletableFuture<Void> s : sends) {
            get(s);
        }
        assertEquals(3, received.size());
        assertEquals(0, buffer.used());
        await(() -> p.credit() == 97);
    }

    @Test
    public void sendAsyncBlocksWhenTheBufferIsFull() throws Exception {
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(1024);
        AmqpProducer p = producer(1, buffer);
        byte[] payload = new byte[600];
        CompletableFuture<Void> first = p.sendAsync(Optional.empty(), payload);
        // A message takes more room than the buffer has, so this send may wait for the first to
        // go out.
        p.sendAsync(Optional.empty(), payload);
        // The first is out, unsettled, and the second waits in the buffer.
        awaitQueued(1, buffer, 1);

        CompletableFuture<CompletableFuture<Void>> third = new CompletableFuture<>();
        Thread t = new Thread(() -> third.complete(p.sendAsync(Optional.empty(), payload)));
        t.setDaemon(true);
        t.start();
        // An unfinished call shows the block only once it is waiting for room.
        await(() -> ProducerBufferTest.waitingForRoom(t));
        Thread.sleep(200);
        assertFalse("the third send returned with the buffer full", third.isDone());

        fake.releaseSettlements(1);
        get(first);
        get(third);
        // The second went out in the first's place, and the third waits in the buffer.
        awaitQueued(2, buffer, 1);
    }

    /**
     * Tests that a message waiting in the link's queue holds its encoded size plus 512 bytes of the
     * buffer, even when its payload is empty.
     */
    @Test
    public void aQueuedMessageHoldsItsEncodedSizePlus512Bytes() throws Exception {
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(1, buffer);
        List<CompletableFuture<Void>> sends = send(p, 2, new byte[0]);
        // The first is out, unsettled, and the second waits in the buffer.
        await(() -> fake.received().size() == 1);
        long held = buffer.used();

        // Let the second out, to measure it on the copy the fake receives.
        fake.releaseSettlements(1);
        get(sends.get(0));
        await(() -> fake.received().size() == 2);
        assertEquals(encodedSize(fake.received().get(1)) + 512, held);
        assertEquals(0, buffer.used());
    }

    /**
     * Tests that a closed producer's link detaches once the broker has settled every message that
     * went out, so that none of them is left in doubt, and that the messages still queued fail.
     */
    @Test
    public void closeDetachesOnceTheBrokerHasSettledWhatWentOut() throws Exception {
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(1, buffer);
        List<CompletableFuture<Void>> sends = send(p, 3, new byte[100]);
        awaitQueued(1, buffer, 2);

        p.close();
        Thread.sleep(200);
        assertFalse("detached with a message unsettled", p.closed().isDone());

        fake.releaseSettlements(1);
        get(sends.get(0));
        get(p.closed());
        // "detached" is the broker's answer to the link's own close; a bare detach would read as
        // the broker's.
        assertEquals("link closed: detached", failure(sends.get(1)).getMessage());
        assertEquals("link closed: detached", failure(sends.get(2)).getMessage());
        assertEquals(0, buffer.used());
        JsonNode t = tallies();
        assertEquals(1, t.get("accepted").asLong());
        assertEquals(0, t.get("inDoubt").asLong());
    }

    /** Tests that each message's id is its producer's id and its sequence number on it. */
    @Test
    public void eachMessageCarriesItsProducerIdAndSequenceNumber() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer first = producer(16, buffer);
        for (CompletableFuture<Void> s : send(first, 3, new byte[10])) {
            get(s);
        }
        AmqpProducer second = producer(16, buffer);
        get(second.sendAsync(Optional.empty(), new byte[10]));

        List<Message> received = fake.received();
        assertEquals(4, received.size());
        long producerId = ((UUID) received.get(0).getMessageId()).getMostSignificantBits();
        for (int seq = 0; seq < 3; seq++) {
            assertEquals(
                    DeliveryCheck.messageId(producerId, seq), received.get(seq).getMessageId());
        }
        UUID other = (UUID) received.get(3).getMessageId();
        assertTrue(producerId != other.getMostSignificantBits());
        assertEquals(0, other.getLeastSignificantBits());
    }

    /** Tests that the check tallies each message the broker accepted, and each it refused. */
    @Test
    public void theCheckTalliesWhatTheBrokerAcceptedAndRefused() throws Exception {
        fake.outcome(
                m -> "reject".equals(new String(body(m), UTF_8))
                        ? new Rejected()
                        : Accepted.getInstance());
        AmqpProducer p = producer(16, new ProducerBuffer(ROOMY));
        CompletableFuture<Void> accepted = p.sendAsync(Optional.empty(), bytes("accept"));
        CompletableFuture<Void> rejected = p.sendAsync(Optional.empty(), bytes("reject"));
        get(accepted);
        failure(rejected);

        JsonNode t = tallies();
        assertEquals(1, t.get("accepted").asLong());
        assertEquals(1, t.get("refused").asLong());
        assertEquals(0, t.get("inDoubt").asLong());
    }

    /**
     * Tests that a message the broker settles with no outcome, as the POC does with a message still
     * unsettled when its link detaches, is in doubt rather than refused.
     */
    @Test
    public void aMessageSettledWithNoOutcomeIsInDoubt() throws Exception {
        fake.outcome(m -> null);
        AmqpProducer p = producer(16, new ProducerBuffer(ROOMY));
        CompletableFuture<Void> send = p.sendAsync(Optional.empty(), new byte[10]);
        assertEquals("settled with no outcome", failure(send).getMessage());

        JsonNode t = tallies();
        assertEquals(0, t.get("refused").asLong());
        assertEquals(1, t.get("inDoubt").asLong());
    }

    /** Tests that a message is in doubt when its link goes before the broker settles it. */
    @Test
    public void aMessageUnsettledWhenItsLinkGoesIsInDoubt() throws Exception {
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = producer(4, buffer);
        List<CompletableFuture<Void>> sends = send(p, 6, new byte[100]);
        // 4 are out, unsettled, and 2 wait in the buffer, never sent.
        awaitQueued(4, buffer, 2);

        fake.dropConnectionOf(linkName());
        for (CompletableFuture<Void> s : sends) {
            failure(s);
        }
        JsonNode t = tallies();
        assertEquals(0, t.get("accepted").asLong());
        assertEquals(4, t.get("inDoubt").asLong());
    }

    @Test
    public void closeReturnsBeforeTheBrokerAnswersAndStopsSending() throws Exception {
        fake.ignoreDetachesAndCloses();
        fake.holdSettlements();
        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AttachedLink<ProtonSender> link = attach(fake.endpoint());
        AmqpProducer p = new AmqpProducer(link, 1, buffer, check);
        List<CompletableFuture<Void>> sends = send(p, 3, new byte[100]);
        awaitQueued(1, buffer, 2);

        long start = System.nanoTime();
        p.close();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        // A close that waited for the broker would never return here.
        assertTrue("close took " + elapsedMs + " ms", elapsedMs < 1000);

        // Once the close has run on the link's context, a settlement sends nothing more.
        awaitContext(link);
        fake.releaseSettlements(1);
        get(sends.get(0));
        Thread.sleep(200);
        assertEquals(1, fake.received().size());
        assertEquals(2L * charge(fake.received().get(0)), buffer.used());
        assertFalse(p.closed().isDone());
    }

    /**
     * Tests that a send on a closed producer throws at once, as Kafka's producer does, before it
     * takes room in the buffer, while the broker has yet to answer the link's detach.
     */
    @Test
    public void sendAfterCloseThrowsWithoutTakingRoom() throws Exception {
        // The link stays attached, so only the close can make the send throw.
        fake.ignoreDetachesAndCloses();
        ProducerBuffer buffer = new ProducerBuffer(1024);
        AmqpProducer p = producer(16, buffer);
        p.close();
        // The test takes all the room, so a send that took room would wait for it here.
        buffer.acquire(1024);

        IllegalStateException e =
                assertThrows(
                        IllegalStateException.class,
                        () -> p.sendAsync(Optional.empty(), bytes("late")));
        assertTrue(e.getMessage(), e.getMessage().contains("'q'"));
        buffer.release(1024);
        assertEquals(0, buffer.used());
    }

    /**
     * Tests that a send waiting for room in a full buffer when its producer closes gives the room
     * back once it gets it, and throws.
     */
    @Test
    public void aSendWaitingForRoomThrowsOnceTheProducerCloses() throws Exception {
        // The link stays attached, so only the close can make the send throw.
        fake.ignoreDetachesAndCloses();
        ProducerBuffer buffer = new ProducerBuffer(1024);
        AmqpProducer p = producer(16, buffer);
        // The test takes all the room, so the send waits for it.
        buffer.acquire(1024);
        CompletableFuture<CompletableFuture<Void>> call = new CompletableFuture<>();
        Thread t =
                new Thread(
                        () -> {
                            try {
                                call.complete(p.sendAsync(Optional.empty(), new byte[100]));
                            } catch (RuntimeException e) {
                                call.completeExceptionally(e);
                            }
                        });
        t.setDaemon(true);
        t.start();
        await(() -> ProducerBufferTest.waitingForRoom(t));

        p.close();
        buffer.release(1024);
        Throwable thrown = failure(call);
        assertTrue(String.valueOf(thrown), thrown instanceof IllegalStateException);
        assertEquals(0, buffer.used());
    }

    @Test
    public void aLinkGoneBeforeTheProducerFailsItsSends() throws Exception {
        AttachedLink<ProtonSender> link = attach(fake.endpoint());
        fake.detachLink(linkName(), "amqp:resource-deleted", "queue deleted");
        assertEquals("amqp:resource-deleted: queue deleted", get(link.closed()));

        ProducerBuffer buffer = new ProducerBuffer(ROOMY);
        AmqpProducer p = new AmqpProducer(link, 16, buffer, check);
        get(p.closed());
        assertEquals(
                "link closed: amqp:resource-deleted: queue deleted",
                failure(p.sendAsync(Optional.empty(), bytes("late"))).getMessage());
        assertEquals(0, buffer.used());
        assertEquals(0, fake.received().size());
    }

    @Test
    public void sendToAPartitionIsUnsupported() throws Exception {
        AmqpProducer p = producer(16, new ProducerBuffer(ROOMY));
        assertEquals(-1, p.partitionCount());
        Throwable t = failure(p.sendAsync(Optional.empty(), 0, bytes("x")));
        assertTrue(String.valueOf(t), t instanceof UnsupportedOperationException);
    }
}
