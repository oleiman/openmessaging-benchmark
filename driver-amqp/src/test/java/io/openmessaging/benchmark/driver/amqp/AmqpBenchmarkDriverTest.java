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
import io.openmessaging.benchmark.driver.BenchmarkConsumer;
import io.openmessaging.benchmark.driver.BenchmarkProducer;
import io.openmessaging.benchmark.driver.ConsumerCallback;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.apache.bookkeeper.stats.NullStatsLogger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

public class AmqpBenchmarkDriverTest {
    private static final String DECLARE = "/redpanda.core.admin.v2.QueueService/DeclareQueue";
    private static final String GET = "/redpanda.core.admin.v2.QueueService/GetQueue";

    @Rule public final Timeout timeout = Timeout.seconds(60);
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    private FakeAmqpBroker fake;
    private FakeAdminServer admin;
    /** Closed before the fakes go away. A test may close one itself first. */
    private final List<AmqpBenchmarkDriver> drivers = new ArrayList<>();

    /** Records what OMB's callback was given. */
    private static final class Recorder implements ConsumerCallback {
        final List<byte[]> payloads = new CopyOnWriteArrayList<>();
        final List<Long> times = new CopyOnWriteArrayList<>();
        volatile int errors;

        @Override
        public void messageReceived(byte[] payload, long publishTimestamp) {
            payloads.add(payload);
            times.add(publishTimestamp);
        }

        @Override
        public void messageReceived(ByteBuffer payload, long publishTimestamp) {}

        @Override
        public void messageReceived(int payloadSize, long e2eLatencyNs) {}

        @Override
        public synchronized void error() {
            errors++;
        }
    }

    @Before
    public void setUp() throws Exception {
        fake = new FakeAmqpBroker();
        admin = new FakeAdminServer();
    }

    @After
    public void tearDown() throws Exception {
        for (AmqpBenchmarkDriver d : drivers) {
            d.close();
        }
        admin.close();
        fake.close();
    }

    /** A driver yaml with these AMQP endpoints and the fake admin server, then {@code extra}. */
    private File yaml(List<String> amqpEndpoints, String extra) throws IOException {
        String text =
                "name: AMQP\n"
                        + "driverClass: "
                        + AmqpBenchmarkDriver.class.getName()
                        + "\n"
                        + "amqpEndpoints: ['"
                        + String.join("', '", amqpEndpoints)
                        + "']\n"
                        + "adminEndpoints: ['"
                        + admin.endpoint()
                        + "']\n"
                        + extra;
        File f = tmp.newFile();
        Files.write(f.toPath(), text.getBytes(UTF_8));
        return f;
    }

    /** A driver, initialized against the fake broker and admin server. */
    private AmqpBenchmarkDriver driver(String extra) throws Exception {
        AmqpBenchmarkDriver d = new AmqpBenchmarkDriver();
        drivers.add(d);
        d.initialize(
                yaml(Collections.singletonList(fake.endpoint()), extra), NullStatsLogger.INSTANCE);
        return d;
    }

    /** The receiver links the fake has seen attach to {@code address}. */
    private int receiverLinks(String address) {
        int n = 0;
        for (FakeAmqpBroker.Connection c : fake.connections()) {
            for (FakeAmqpBroker.Link l : c.links) {
                if (!l.sender && address.equals(l.address)) {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * Waits until every connection the fake took is gone, then checks that the client sent an AMQP
     * close on each before it went: the driver closes the connections before Vert.x, which would
     * drop them with no close.
     */
    private void awaitEveryConnectionClosed() throws Exception {
        await(
                () -> {
                    for (FakeAmqpBroker.Connection c : fake.connections()) {
                        if (!c.disconnected) {
                            return false;
                        }
                    }
                    return true;
                });
        for (FakeAmqpBroker.Connection c : fake.connections()) {
            assertTrue("a connection went with no AMQP close", c.closedByClient);
        }
    }

    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    /** Whether {@code message} names {@code endpoint}, not a longer port that starts with it. */
    private static boolean names(String message, String endpoint) {
        return Pattern.compile(Pattern.quote(endpoint) + "(?!\\d)").matcher(message).find();
    }

    /** The delivery check's tallies, as the driver logged them as it closed. */
    private static JsonNode tallies(AmqpBenchmarkDriver d) throws IOException {
        return new ObjectMapper().readTree(d.deliveryCheckLine());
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

    @Test
    public void runsAWorkloadEndToEnd() throws Exception {
        fake.routeToReceivers();
        AmqpBenchmarkDriver driver = driver("topicNamePrefix: orders\ndrainIdleMs: 200\n");
        assertEquals("orders", driver.getTopicNamePrefix());
        List<String> queues = new ArrayList<>();
        List<CompletableFuture<Void>> declares = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            queues.add(driver.getTopicNamePrefix() + "-" + i);
            declares.add(driver.createTopic(queues.get(i), 64));
        }
        for (CompletableFuture<Void> d : declares) {
            get(d);
        }
        List<FakeAdminServer.Request> requests = new ArrayList<>(admin.requests());
        assertEquals(3, requests.size());
        for (String q : queues) {
            String name = "\"" + q + "\"";
            assertTrue(
                    q + " declared",
                    requests.stream()
                            .anyMatch(r -> DECLARE.equals(r.path) && r.body.contains(name)));
        }
        assertTrue(get(driver.validateTopicExists(queues.get(0))));
        String queried = "\"" + queues.get(0) + "\"";
        assertTrue(
                "GetQueue names the queue",
                admin.requests().stream()
                        .anyMatch(r -> GET.equals(r.path) && r.body.contains(queried)));

        // As OMB does: the consumers, then the producers.
        List<Recorder> recorders = new ArrayList<>();
        for (String q : queues) {
            Recorder r = new Recorder();
            recorders.add(r);
            get(driver.createConsumer(q, "sub", r));
        }
        List<BenchmarkProducer> producers = new ArrayList<>();
        for (String q : queues) {
            producers.add(get(driver.createProducer(q)));
        }

        long before = System.currentTimeMillis();
        List<CompletableFuture<Void>> sends = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            // Each payload names its queue, so the right consumer must get it.
            int q = i % 3;
            sends.add(producers.get(q).sendAsync(Optional.empty(), new byte[] {(byte) q}));
        }
        for (CompletableFuture<Void> s : sends) {
            get(s);
        }
        await(() -> recorders.stream().mapToInt(r -> r.payloads.size()).sum() == 30);
        long now = System.currentTimeMillis();
        for (int q = 0; q < 3; q++) {
            Recorder r = recorders.get(q);
            assertEquals(10, r.payloads.size());
            assertEquals(0, r.errors);
            for (byte[] p : r.payloads) {
                assertArrayEquals(new byte[] {(byte) q}, p);
            }
            for (long t : r.times) {
                assertTrue(t + " is before the first send at " + before, t >= before);
                assertTrue(t + " is later than now, " + now, t <= now);
            }
        }

        long start = System.nanoTime();
        driver.close();
        // The fake answers every close, so no part of the 60 s budget runs out.
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("close took " + ms + " ms", ms < 5000);
        JsonNode t = tallies(driver);
        assertEquals(30, t.get("accepted").asLong());
        assertEquals(0, t.get("inDoubt").asLong());
        assertEquals(30, t.get("received").asLong());
        assertEquals(0, t.get("unidentified").asLong());
        assertEquals(t.get("acceptedHash").asText(), t.get("receivedHash").asText());
        assertEquals("quiet", t.get("drain").asText());
        // OMB's producer threads go on sending until their pass over their producers ends.
        for (BenchmarkProducer p : producers) {
            assertThrows(
                    IllegalStateException.class,
                    () -> p.sendAsync(Optional.empty(), new byte[] {0}));
        }
        awaitEveryConnectionClosed();
    }

    /**
     * Tests that the tallies of a worker with the producers and of a worker with the consumers
     * agree, count and hash, when the broker delivers each message it accepted once to one of a
     * queue's competing consumers.
     */
    @Test
    public void talliesOfAProducerWorkerAndAConsumerWorkerAgree() throws Exception {
        fake.routeToReceivers();
        AmqpBenchmarkDriver producing = driver("drainIdleMs: 200\n");
        AmqpBenchmarkDriver consuming = driver("drainIdleMs: 200\n");
        Recorder recorder = new Recorder();
        for (int i = 0; i < 3; i++) {
            get(consuming.createConsumer("q", "sub", recorder));
        }
        List<BenchmarkProducer> producers =
                Arrays.asList(
                        get(producing.createProducer("q")), get(producing.createProducer("q")));
        List<CompletableFuture<Void>> sends = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            sends.add(producers.get(i % 2).sendAsync(Optional.empty(), new byte[] {(byte) i}));
        }
        for (CompletableFuture<Void> s : sends) {
            get(s);
        }
        await(() -> recorder.payloads.size() == 100);
        producing.close();
        consuming.close();

        JsonNode sent = tallies(producing);
        JsonNode got = tallies(consuming);
        assertEquals(100, sent.get("accepted").asLong());
        assertEquals(0, sent.get("received").asLong());
        assertEquals(100, got.get("received").asLong());
        assertEquals(0, got.get("accepted").asLong());
        assertEquals(sent.get("acceptedHash").asText(), got.get("receivedHash").asText());
        // A worker with no consumers has nothing to drain.
        assertEquals("none", sent.get("drain").asText());
        assertEquals("quiet", got.get("drain").asText());
    }

    /** Tests that a message the broker never settles is in doubt once the driver has closed. */
    @Test
    public void aMessageTheBrokerNeverSettlesIsInDoubt() throws Exception {
        fake.holdSettlements();
        AmqpBenchmarkDriver driver = driver("closeTimeoutMs: 500\n");
        BenchmarkProducer producer = get(driver.createProducer("q"));
        for (int i = 0; i < 3; i++) {
            producer.sendAsync(Optional.empty(), new byte[] {(byte) i});
        }
        await(() -> fake.received().size() == 3);
        driver.close();

        JsonNode t = tallies(driver);
        assertEquals(0, t.get("accepted").asLong());
        assertEquals(3, t.get("inDoubt").asLong());
    }

    @Test
    public void initializeNamesAnUnreachableBroker() throws Exception {
        String closed = "127.0.0.1:" + closedPort();
        File yaml = yaml(Arrays.asList(fake.endpoint(), closed), "");
        AmqpBenchmarkDriver driver = new AmqpBenchmarkDriver();
        drivers.add(driver);
        IOException e =
                assertThrows(
                        IOException.class,
                        () -> driver.initialize(yaml, NullStatsLogger.INSTANCE));
        assertTrue(e.getMessage(), names(e.getMessage(), closed));
        assertFalse(e.getMessage(), names(e.getMessage(), fake.endpoint()));
    }

    @Test
    public void secondSubscriptionOnAQueueFails() throws Exception {
        // A short drain, so that the driver's close doesn't wait 5 s for these consumers.
        AmqpBenchmarkDriver driver = driver("drainIdleMs: 100\n");
        get(driver.createConsumer("orders", "s1", new Recorder()));

        String message =
                failure(driver.createConsumer("orders", "s2", new Recorder())).getMessage();
        assertTrue(message, message.contains("orders"));
        assertTrue(message, message.contains("s1"));
        assertTrue(message, message.contains("s2"));

        // Competing consumers on the first subscription are fine.
        get(driver.createConsumer("orders", "s1", new Recorder()));
        // And the refused one never attached.
        assertEquals(2, receiverLinks("orders"));
    }

    @Test
    public void closeIsBoundedWhenTheBrokerNeverAnswers() throws Exception {
        AmqpBenchmarkDriver driver = driver("closeTimeoutMs: 500\ndrainIdleMs: 100\n");
        List<CompletableFuture<BenchmarkProducer>> producerAttaches = new ArrayList<>();
        List<CompletableFuture<BenchmarkConsumer>> consumerAttaches = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            producerAttaches.add(driver.createProducer("q-" + i));
            consumerAttaches.add(driver.createConsumer("q-" + i, "sub", new Recorder()));
        }
        List<BenchmarkProducer> producers = new ArrayList<>();
        for (CompletableFuture<BenchmarkProducer> p : producerAttaches) {
            producers.add(get(p));
        }
        List<BenchmarkConsumer> consumers = new ArrayList<>();
        for (CompletableFuture<BenchmarkConsumer> c : consumerAttaches) {
            consumers.add(get(c));
        }
        fake.ignoreDetachesAndCloses();

        long start = System.nanoTime();
        // As OMB's stopAll does: every producer, then every consumer, then the driver.
        for (BenchmarkProducer p : producers) {
            p.close();
        }
        for (BenchmarkConsumer c : consumers) {
            c.close();
        }
        driver.close();
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("close took " + ms + " ms", ms < 2000);
        // Each connection got its close, and was dropped when the broker didn't answer.
        awaitEveryConnectionClosed();
    }

    @Test
    public void rotateStartsAtTheOffset() {
        List<String> abc = Arrays.asList("a", "b", "c");
        assertEquals(Arrays.asList("b", "c", "a"), AmqpBenchmarkDriver.rotate(abc, 1));
        assertEquals(abc, AmqpBenchmarkDriver.rotate(abc, 3));
        // A copy: the list it was given is as it was.
        assertEquals(Arrays.asList("a", "b", "c"), abc);
    }
}
