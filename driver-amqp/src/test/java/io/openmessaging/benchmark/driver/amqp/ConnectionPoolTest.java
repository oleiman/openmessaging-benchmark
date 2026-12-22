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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.vertx.core.Vertx;
import io.vertx.proton.ProtonClientOptions;
import io.vertx.proton.ProtonConnection;
import io.vertx.proton.ProtonHelper;
import io.vertx.proton.ProtonMessageHandler;
import io.vertx.proton.ProtonReceiver;
import io.vertx.proton.ProtonSender;
import io.vertx.proton.ProtonServer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.apache.qpid.proton.amqp.transport.ReceiverSettleMode;
import org.apache.qpid.proton.amqp.transport.SenderSettleMode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ConnectionPoolTest {
    private static final String CONTAINER = "omb-pool-test";
    private static final ProtonMessageHandler IGNORE = (delivery, message) -> {};

    private Vertx vertx;
    /** Pools first, then the brokers, so the pools close before the brokers go away. */
    private final List<AutoCloseable> toClose = new ArrayList<>();

    @Before
    public void setUp() {
        vertx = Vertx.vertx();
    }

    @After
    public void tearDown() throws Exception {
        for (AutoCloseable c : toClose) {
            c.close();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private FakeAmqpBroker fake() throws Exception {
        FakeAmqpBroker f = new FakeAmqpBroker();
        toClose.add(f);
        return f;
    }

    private ConnectionPool pool(int linksPerConnection, String... endpoints) {
        return pool(ConnectionPool.TIMEOUT_MS, linksPerConnection, endpoints);
    }

    private ConnectionPool pool(long timeoutMs, int linksPerConnection, String... endpoints) {
        ConnectionPool p =
                new ConnectionPool(
                        vertx, Arrays.asList(endpoints), CONTAINER, linksPerConnection, timeoutMs);
        toClose.add(0, p);
        return p;
    }

    /**
     * A bare vertx-proton server on 127.0.0.1, for brokers the fake can't play: it hands each
     * connection, with the server's Vert.x, to {@code onConnect}. Returns its endpoint.
     */
    private String server(BiConsumer<Vertx, ProtonConnection> onConnect) throws Exception {
        Vertx serverVertx = Vertx.vertx();
        toClose.add(
                () ->
                        serverVertx
                                .close()
                                .toCompletionStage()
                                .toCompletableFuture()
                                .get(10, TimeUnit.SECONDS));
        ProtonServer server = ProtonServer.create(serverVertx);
        server.connectHandler(conn -> onConnect.accept(serverVertx, conn));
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

    /** A port on 127.0.0.1 that nothing listens on. */
    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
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

    /** Whether the message names {@code endpoint}, and not merely a longer port that starts alike. */
    private static boolean names(String message, String endpoint) {
        return Pattern.compile(Pattern.quote(endpoint) + "(?!\\d)").matcher(message).find();
    }

    /** The number of links on each of the fake's connections, smallest first. */
    private static List<Integer> linkCounts(FakeAmqpBroker f) {
        List<Integer> counts = new ArrayList<>();
        for (FakeAmqpBroker.Connection c : f.connections()) {
            counts.add(c.links.size());
        }
        Collections.sort(counts);
        return counts;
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

    @Test
    public void clientOptionsMatchTheBroker() {
        ProtonClientOptions options = ConnectionPool.clientOptions();
        assertEquals(Collections.singleton("ANONYMOUS"), options.getEnabledSaslMechanisms());
        assertEquals(65536, options.getMaxFrameSize());
        assertEquals(0, options.getHeartbeat());
    }

    @Test
    public void checkReachableFailsNamingTheBroker() throws Exception {
        FakeAmqpBroker f = fake();
        get(pool(64, f.endpoint()).checkReachable());

        String closed = "127.0.0.1:" + closedPort();
        String message = failure(pool(64, f.endpoint(), closed).checkReachable()).getMessage();
        assertTrue(message, names(message, closed));
        assertFalse(message, names(message, f.endpoint()));
    }

    @Test
    public void fillsAConnectionBeforeOpeningTheNext() throws Exception {
        FakeAmqpBroker f0 = fake();
        FakeAmqpBroker f1 = fake();
        ConnectionPool p = pool(3, f0.endpoint(), f1.endpoint());
        // All at once, so most attaches wait on a connection that is still opening.
        List<CompletableFuture<AttachedLink<ProtonSender>>> attaches = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            attaches.add(p.attachSender("q" + i));
        }
        for (CompletableFuture<AttachedLink<ProtonSender>> a : attaches) {
            get(a);
        }
        assertEquals(Arrays.asList(1, 3), linkCounts(f0));
        assertEquals(Collections.singletonList(3), linkCounts(f1));
        assertEquals(3, p.connectionCount());
    }

    @Test
    public void linkNamesAreUnique() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(4, f.endpoint());
        List<CompletableFuture<?>> attaches = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            attaches.add(p.attachSender("q"));
            attaches.add(p.attachReceiver("q", 8, IGNORE));
        }
        for (CompletableFuture<?> a : attaches) {
            get(a);
        }
        Set<String> names = new HashSet<>();
        for (FakeAmqpBroker.Connection c : f.connections()) {
            assertEquals(CONTAINER, c.container);
            for (FakeAmqpBroker.Link l : c.links) {
                assertTrue(l.name, l.name.matches(Pattern.quote(CONTAINER) + "-\\d+"));
                names.add(l.name);
            }
        }
        assertEquals(10, names.size());
    }

    @Test
    public void refusedAttachFailsWithTheBrokersCondition() throws Exception {
        FakeAmqpBroker f = fake();
        f.refuse("q-absent");
        ConnectionPool p = pool(64, f.endpoint());
        List<CompletableFuture<?>> attaches =
                Arrays.asList(p.attachSender("q-absent"), p.attachReceiver("q-absent", 8, IGNORE));
        for (CompletableFuture<?> attach : attaches) {
            Throwable t = failure(attach);
            assertTrue(String.valueOf(t), t instanceof AttachRefusedException);
            String message = t.getMessage();
            assertTrue(message, message.contains("q-absent"));
            assertTrue(message, message.contains("amqp:not-found"));
            assertTrue(message, message.contains("no queue has that name"));
        }
        // A refusal detaches only its own link.
        get(p.attachSender("q"));
    }

    /**
     * A broker may send a refusal's attach and its detach apart, and the attach must then fail with
     * the broker's error rather than complete with a dead link.
     */
    @Test
    public void refusalWithALaterDetachFails() throws Exception {
        String endpoint =
                server(
                        (serverVertx, conn) -> {
                            conn.openHandler(ar -> conn.open());
                            conn.sessionOpenHandler(session -> session.open());
                            conn.receiverOpenHandler(
                                    r -> {
                                        r.setSource(r.getRemoteSource());
                                        r.open(); // with no target
                                        serverVertx.setTimer(
                                                100,
                                                id -> {
                                                    r.setCondition(
                                                            ProtonHelper.condition(
                                                                    "amqp:not-found",
                                                                    "no queue has that name"));
                                                    r.close();
                                                });
                                    });
                        });
        Throwable t = failure(pool(64, endpoint).attachSender("q-absent"));
        assertTrue(String.valueOf(t), t instanceof AttachRefusedException);
        assertTrue(t.getMessage(), t.getMessage().contains("amqp:not-found"));
    }

    @Test
    public void settleModes() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(64, f.endpoint());
        get(p.attachSender("q"));
        get(p.attachReceiver("q", 8, IGNORE));
        FakeAmqpBroker.Link sender = null;
        FakeAmqpBroker.Link receiver = null;
        for (FakeAmqpBroker.Link l : f.connections().get(0).links) {
            if (l.sender) {
                sender = l;
            } else {
                receiver = l;
            }
        }
        assertNotNull(sender);
        assertNotNull(receiver);
        assertEquals(SenderSettleMode.UNSETTLED, sender.senderSettleMode);
        assertEquals(ReceiverSettleMode.FIRST, receiver.receiverSettleMode);
    }

    @Test
    public void closedCompletesWhenTheConnectionDrops() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(64, f.endpoint());
        AttachedLink<ProtonSender> link = get(p.attachSender("q"));
        f.dropConnectionOf(f.connections().get(0).links.get(0).name);
        assertEquals("connection to " + f.endpoint() + " lost", get(link.closed()));
    }

    @Test
    public void closedCompletesWhenTheBrokerDetaches() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(64, f.endpoint());
        AttachedLink<ProtonSender> sender = get(p.attachSender("q"));
        AttachedLink<ProtonReceiver> receiver = get(p.attachReceiver("q", 8, IGNORE));
        List<FakeAmqpBroker.Link> links = f.connections().get(0).links;
        f.detachLink(links.get(0).name, "amqp:resource-deleted", "queue deleted");
        f.detachLink(links.get(1).name, null, null);
        assertEquals("amqp:resource-deleted: queue deleted", get(sender.closed()));
        assertEquals("detached by the broker", get(receiver.closed()));
        // A detach ends only its own link.
        get(p.attachSender("q"));
    }

    @Test
    public void closedCompletesWhenALocalCloseIsAnswered() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(64, f.endpoint());
        AttachedLink<ProtonSender> answered = get(p.attachSender("q"));
        answered.context().runOnContext(v -> answered.link().close());
        assertEquals("detached", get(answered.closed()));

        // Until the broker answers, the link isn't gone, unless its connection goes first.
        f.ignoreDetachesAndCloses();
        AttachedLink<ProtonSender> unanswered = get(p.attachSender("q"));
        unanswered.context().runOnContext(v -> unanswered.link().close());
        Thread.sleep(200);
        assertFalse(unanswered.closed().isDone());
        p.close();
        assertEquals("connection pool closed", get(unanswered.closed()));
    }

    /** The pool records a link's end itself, so one that ends before its caller looks is kept. */
    @Test
    public void closedKeepsADetachThatCameWithTheAttach() throws Exception {
        String endpoint =
                server(
                        (serverVertx, conn) -> {
                            conn.openHandler(ar -> conn.open());
                            conn.sessionOpenHandler(session -> session.open());
                            conn.receiverOpenHandler(
                                    r -> {
                                        r.setSource(r.getRemoteSource());
                                        r.setTarget(r.getRemoteTarget());
                                        r.open();
                                        r.setCondition(
                                                ProtonHelper.condition(
                                                        "amqp:resource-deleted", "queue deleted"));
                                        r.close();
                                    });
                        });
        AttachedLink<ProtonSender> link = get(pool(64, endpoint).attachSender("q"));
        assertEquals("amqp:resource-deleted: queue deleted", get(link.closed()));
    }

    @Test
    public void attachTimesOutWhenTheBrokerNeverAnswers() throws Exception {
        FakeAmqpBroker f = fake();
        f.ignoreAttaches();
        ConnectionPool p = pool(1500, 64, f.endpoint());
        List<CompletableFuture<?>> attaches =
                Arrays.asList(p.attachSender("q-silent"), p.attachReceiver("q-silent", 8, IGNORE));
        for (CompletableFuture<?> attach : attaches) {
            String message = failure(attach).getMessage();
            assertTrue(message, message.contains("attach to q-silent timed out"));
            assertTrue(message, names(message, f.endpoint()));
        }
        // An attach that times out leaves its connection up.
        assertEquals(1, p.connectionCount());
    }

    @Test
    public void openTimesOutWhenTheBrokerNeverAnswers() throws Exception {
        // It takes TCP connections into its backlog, and never says a word.
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            String endpoint = "127.0.0.1:" + silent.getLocalPort();
            ConnectionPool p = pool(1500, 64, endpoint);
            CompletableFuture<Void> reachable = p.checkReachable();
            CompletableFuture<AttachedLink<ProtonSender>> attach = p.attachSender("q-waiting");

            String message = failure(reachable).getMessage();
            assertTrue(message, names(message, endpoint));
            assertTrue(message, message.contains("timed out"));
            message = failure(attach).getMessage();
            assertTrue(message, message.contains("attach to q-waiting"));
            assertTrue(message, names(message, endpoint));
            assertTrue(message, message.contains("timed out"));
            assertEquals(0, p.connectionCount());
        }
    }

    @Test
    public void attachClockStartsWhenTheAttachIsSent() throws Exception {
        // The broker's open comes back after 300 ms, and its attach never does.
        String endpoint =
                server(
                        (serverVertx, conn) -> {
                            conn.openHandler(ar -> serverVertx.setTimer(300, id -> conn.open()));
                            conn.sessionOpenHandler(session -> session.open());
                            conn.receiverOpenHandler(r -> {});
                        });
        ConnectionPool p = pool(2000, 64, endpoint);
        long start = System.nanoTime();
        String message = failure(p.attachSender("q")).getMessage();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(message, message.contains("attach to q timed out"));
        // The open's 300 ms, then the attach's full 2,000. Timers never fire early, so this can't
        // be less. Had the clock started as the attach waited for the open, it would be about 2,000.
        assertTrue("failed after " + elapsedMs + " ms", elapsedMs >= 2250);
    }

    @Test
    public void attachesWaitingOnAFailedConnectionFail() throws Exception {
        String closed = "127.0.0.1:" + closedPort();
        ConnectionPool p = pool(64, closed);
        List<CompletableFuture<AttachedLink<ProtonSender>>> attaches = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            attaches.add(p.attachSender("q"));
        }
        for (CompletableFuture<AttachedLink<ProtonSender>> a : attaches) {
            String message = failure(a).getMessage();
            assertTrue(message, names(message, closed));
        }
        assertEquals(0, p.connectionCount());
    }

    @Test
    public void closeAllEndsEveryConnection() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(2, f.endpoint());
        List<AttachedLink<ProtonSender>> links = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            links.add(get(p.attachSender("q")));
        }
        assertEquals(2, p.connectionCount());
        // The fake answers each close, so this ends long before the deadline.
        get(p.closeAll(60_000));
        assertEquals(0, p.connectionCount());
        for (AttachedLink<ProtonSender> link : links) {
            assertEquals("connection pool closed", get(link.closed()));
        }
        assertTrue(failure(p.attachSender("q")) instanceof IllegalStateException);
    }

    @Test
    public void closeAllStopsWaitingAtTheDeadline() throws Exception {
        FakeAmqpBroker f = fake();
        f.ignoreDetachesAndCloses();
        ConnectionPool p = pool(64, f.endpoint());
        get(p.attachSender("q"));
        get(p.closeAll(200));
        assertEquals(1, p.connectionCount());
        p.close();
        await(() -> p.connectionCount() == 0);
    }
}
