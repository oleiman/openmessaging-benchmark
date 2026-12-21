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
import io.vertx.proton.ProtonHelper;
import io.vertx.proton.ProtonMessageHandler;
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
    /** Pools first, then the fakes, so the pools close before the brokers go away. */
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
        ConnectionPool p =
                new ConnectionPool(vertx, Arrays.asList(endpoints), CONTAINER, linksPerConnection);
        toClose.add(0, p);
        return p;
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
        List<CompletableFuture<ProtonSender>> attaches = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            attaches.add(p.attachSender("q" + i));
        }
        for (CompletableFuture<ProtonSender> a : attaches) {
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
        Vertx brokerVertx = Vertx.vertx();
        toClose.add(
                () ->
                        brokerVertx
                                .close()
                                .toCompletionStage()
                                .toCompletableFuture()
                                .get(10, TimeUnit.SECONDS));
        ProtonServer broker = ProtonServer.create(brokerVertx);
        broker.connectHandler(
                conn -> {
                    conn.openHandler(ar -> conn.open());
                    conn.sessionOpenHandler(session -> session.open());
                    conn.receiverOpenHandler(
                            r -> {
                                r.setSource(r.getRemoteSource());
                                r.open(); // with no target
                                brokerVertx.setTimer(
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
        CompletableFuture<Integer> port = new CompletableFuture<>();
        broker.listen(
                0,
                "127.0.0.1",
                ar -> {
                    if (ar.succeeded()) {
                        port.complete(ar.result().actualPort());
                    } else {
                        port.completeExceptionally(ar.cause());
                    }
                });

        ConnectionPool p = pool(64, "127.0.0.1:" + get(port));
        Throwable t = failure(p.attachSender("q-absent"));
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
    public void attachesWaitingOnAFailedConnectionFail() throws Exception {
        String closed = "127.0.0.1:" + closedPort();
        ConnectionPool p = pool(64, closed);
        List<CompletableFuture<ProtonSender>> attaches = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            attaches.add(p.attachSender("q"));
        }
        for (CompletableFuture<ProtonSender> a : attaches) {
            String message = failure(a).getMessage();
            assertTrue(message, names(message, closed));
        }
        assertEquals(0, p.connectionCount());
    }

    @Test
    public void closeAllEndsEveryConnection() throws Exception {
        FakeAmqpBroker f = fake();
        ConnectionPool p = pool(2, f.endpoint());
        for (int i = 0; i < 3; i++) {
            get(p.attachSender("q"));
        }
        assertEquals(2, p.connectionCount());
        // The fake answers each close, so this ends long before the deadline.
        get(p.closeAll(60_000));
        assertEquals(0, p.connectionCount());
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
