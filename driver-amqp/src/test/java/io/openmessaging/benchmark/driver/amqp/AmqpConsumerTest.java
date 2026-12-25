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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.openmessaging.benchmark.driver.ConsumerCallback;
import io.vertx.core.Vertx;
import io.vertx.proton.ProtonReceiver;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.message.Message;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

public class AmqpConsumerTest {
    private static final String CONTAINER = "omb-consumer-test";

    @Rule public final Timeout timeout = Timeout.seconds(60);

    private Vertx vertx;
    private FakeAmqpBroker fake;
    private final List<AutoCloseable> toClose = new ArrayList<>();

    /** Records what OMB's callback was given. */
    private static class Recorder implements ConsumerCallback {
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

    private final DeliveryCheck check = new DeliveryCheck();
    /** Off unless a test turns it on, before it makes its consumer. */
    private Drain drain = new Drain(check::deliveries, 5000, 0);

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

    private AmqpConsumer consumer(int credit, Recorder recorder) throws Exception {
        ConnectionPool pool =
                new ConnectionPool(
                        vertx, Collections.singletonList(fake.endpoint()), CONTAINER, 64);
        toClose.add(0, pool);
        AttachedLink<ProtonReceiver> link =
                pool.attachReceiver("q", credit, AmqpConsumer.handler(recorder, check))
                        .get(10, TimeUnit.SECONDS);
        return new AmqpConsumer(link, drain);
    }

    private static Message message(byte[] payload, long creationTime) {
        Message m = Message.Factory.create();
        m.setBody(new Data(new Binary(payload)));
        if (creationTime != 0) {
            m.setCreationTime(creationTime);
        }
        return m;
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met in 20 s");
            }
            Thread.sleep(5);
        }
    }

    private void awaitSettled(int n) throws Exception {
        await(() -> fake.dispositions().size() >= n);
        for (FakeAmqpBroker.Disposition d : fake.dispositions()) {
            assertTrue(d.state instanceof Accepted);
            assertTrue(d.settled);
        }
    }

    @Test
    public void deliversPayloadAndCreationTimeThenAccepts() throws Exception {
        Recorder recorder = new Recorder();
        consumer(10, recorder);
        byte[] payload = {1, 2, 3, 4, 5};
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            messages.add(message(payload, 1234));
        }
        fake.feed("q", messages);
        awaitSettled(5);
        assertEquals(5, fake.dispositions().size());
        assertEquals(5, recorder.payloads.size());
        for (int i = 0; i < 5; i++) {
            assertArrayEquals(payload, recorder.payloads.get(i));
            assertEquals(1234L, (long) recorder.times.get(i));
        }
        assertEquals(0, recorder.errors);
    }

    @Test
    public void missingCreationTimeCountsAsAnError() throws Exception {
        Recorder recorder = new Recorder();
        consumer(10, recorder);
        fake.feed("q", Collections.singletonList(message(new byte[] {9}, 0)));
        awaitSettled(1);
        assertEquals(1, recorder.errors);
        assertTrue(recorder.payloads.isEmpty());
    }

    @Test
    public void aBodyThatIsNotDataCountsAsAnError() throws Exception {
        Recorder recorder = new Recorder();
        consumer(10, recorder);
        Message m = Message.Factory.create();
        m.setBody(new org.apache.qpid.proton.amqp.messaging.AmqpValue("text"));
        m.setCreationTime(1234);
        fake.feed("q", Collections.singletonList(m));
        awaitSettled(1);
        assertEquals(1, recorder.errors);
        assertTrue(recorder.payloads.isEmpty());
    }

    @Test
    public void aThrowingCallbackStillSettlesTheDelivery() throws Exception {
        Recorder recorder =
                new Recorder() {
                    @Override
                    public void messageReceived(byte[] payload, long publishTimestamp) {
                        throw new IllegalStateException("boom");
                    }
                };
        consumer(10, recorder);
        fake.feed("q", Collections.singletonList(message(new byte[] {1}, 1234)));
        awaitSettled(1);
        assertEquals(1, recorder.errors);
    }

    @Test
    public void keepsTheCreditOutstanding() throws Exception {
        Recorder recorder = new Recorder();
        consumer(8, recorder);
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            messages.add(message(new byte[] {(byte) i}, 1234));
        }
        fake.feed("q", messages);
        awaitSettled(100);
        await(() -> recorder.payloads.size() == 100);
        assertEquals(100, recorder.payloads.size());
        assertTrue(fake.maxReceiverCredit() <= 8);
        assertTrue(fake.maxReceiverCredit() > 0);
        assertFalse(fake.sawDrain());
    }

    /** Tests that the check tallies each delivery by its message-id. */
    @Test
    public void theCheckTalliesEachDeliveryByItsMessageId() throws Exception {
        consumer(10, new Recorder());
        DeliveryCheck producers = new DeliveryCheck();
        long producer = producers.newProducerId();
        List<Message> messages = new ArrayList<>();
        for (long seq = 0; seq < 2; seq++) {
            producers.sent(producer, seq);
            producers.accepted(producer, seq);
            Message m = message(new byte[] {1}, 1234);
            m.setMessageId(DeliveryCheck.messageId(producer, seq));
            messages.add(m);
        }
        messages.add(message(new byte[] {1}, 1234));
        fake.feed("q", messages);
        awaitSettled(3);

        ObjectMapper json = new ObjectMapper();
        JsonNode got = json.readTree(check.line("none", 0));
        assertEquals(2, got.get("received").asLong());
        assertEquals(1, got.get("unidentified").asLong());
        assertEquals(
                json.readTree(producers.line("none", 0)).get("acceptedHash").asText(),
                got.get("receivedHash").asText());
    }

    /**
     * Tests that the check reads each delivery's header as the broker sent it: first-acquirer
     * marks a first delivery, and a delivery with no header reads as the spec's defaults,
     * first-acquirer false and delivery-count 0.
     */
    @Test
    public void theCheckReadsEachDeliverysHeader() throws Exception {
        consumer(10, new Recorder());
        UUID id = DeliveryCheck.messageId(new DeliveryCheck().newProducerId(), 0);
        Message first = message(new byte[] {1}, 1234);
        first.setFirstAcquirer(true);
        Message counted = message(new byte[] {1}, 1234);
        counted.setDeliveryCount(1);
        Message noHeader = message(new byte[] {1}, 1234);
        List<Message> messages = Arrays.asList(first, counted, noHeader);
        for (Message m : messages) {
            m.setMessageId(id);
        }
        fake.feed("q", messages);
        awaitSettled(3);

        JsonNode got = new ObjectMapper().readTree(check.line("none", 0));
        assertEquals(3, got.get("received").asLong());
        assertEquals(1, got.get("firstReceived").asLong());
        assertEquals(1, got.get("uncountedRepeats").asLong());
    }

    /**
     * Tests that a consumer's close holds its detach until the worker's drain ends, and that the
     * consumer goes on receiving meanwhile.
     */
    @Test
    public void closeHoldsTheDetachUntilTheDrainEnds() throws Exception {
        drain = new Drain(check::deliveries, 300, 10_000);
        Recorder recorder = new Recorder();
        AmqpConsumer consumer = consumer(10, recorder);
        CompletableFuture<Long> closeMs = new CompletableFuture<>();
        Thread closer =
                new Thread(
                        () -> {
                            long start = System.nanoTime();
                            consumer.close();
                            closeMs.complete(
                                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                        });
        closer.start();
        Thread.sleep(100);
        assertFalse("detached before the drain ended", consumer.closed().isDone());
        fake.feed("q", Arrays.asList(message(new byte[] {1}, 1234), message(new byte[] {2}, 1234)));

        long ms = closeMs.get(10, TimeUnit.SECONDS);
        assertTrue("close returned after " + ms + " ms", ms >= 300);
        assertEquals(2, recorder.payloads.size());
        awaitSettled(2);
        consumer.closed().get(10, TimeUnit.SECONDS);
        assertEquals("quiet", drain.outcome());
    }

    @Test
    public void closeReturnsAtOnceWithTheDrainOff() throws Exception {
        fake.ignoreDetachesAndCloses();
        AmqpConsumer consumer = consumer(10, new Recorder());
        long start = System.nanoTime();
        consumer.close();
        consumer.close();
        assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(150));
        Thread.sleep(200);
        assertFalse(consumer.closed().isDone());
    }

    @Test
    public void closedCompletesWhenTheBrokerAnswersTheClose() throws Exception {
        AmqpConsumer consumer = consumer(10, new Recorder());
        consumer.close();
        consumer.closed().get(10, TimeUnit.SECONDS);
    }

    @Test
    public void closedCompletesWhenTheBrokerDetaches() throws Exception {
        AmqpConsumer consumer = consumer(10, new Recorder());
        fake.detachLink(fake.connections().get(0).links.get(0).name, null, null);
        consumer.closed().get(10, TimeUnit.SECONDS);
        consumer.close(); // after the link is gone: no effect
    }
}
