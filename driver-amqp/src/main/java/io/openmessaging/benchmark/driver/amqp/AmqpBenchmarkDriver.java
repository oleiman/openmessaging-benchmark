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

import io.openmessaging.benchmark.driver.BenchmarkConsumer;
import io.openmessaging.benchmark.driver.BenchmarkDriver;
import io.openmessaging.benchmark.driver.BenchmarkProducer;
import io.openmessaging.benchmark.driver.ConsumerCallback;
import io.vertx.core.Vertx;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.bookkeeper.stats.StatsLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The OMB driver for AMQP 1.0 queues on the Redpanda queues POC. An OMB topic is a queue: the
 * driver declares it through the brokers' admin API, and its producers and consumers attach sender
 * and receiver links to it. The two kinds of link go on two pools of connections, each sized so
 * that the brokers can grant every link the window or credit it asks for (see {@link
 * BrokerLimits}).
 *
 * <p>The driver keeps the worker's part of the {@link DeliveryCheck}, and logs it as it closes.
 *
 * <p>Threads: a producer's {@code sendAsync} blocks while the producers' shared buffer is full, so
 * call it from OMB's threads only (see {@link AmqpProducer}). Consumer callbacks run on Vert.x's
 * event loops.
 */
public final class AmqpBenchmarkDriver implements BenchmarkDriver {
    private static final Logger log = LoggerFactory.getLogger(AmqpBenchmarkDriver.class);
    /** How long a declare or a lookup keeps retrying a broker that answers 503 or 504. */
    private static final Duration ADMIN_RETRY_BUDGET = Duration.ofSeconds(30);

    private AmqpConfig cfg;
    private Vertx vertx;
    /** Every pool made so far, the sender pool first. */
    private final List<ConnectionPool> pools = new ArrayList<>();
    private ConnectionPool senderPool;
    private ConnectionPool receiverPool;
    private QueueAdmin admin;
    /** The room for messages past their windows, shared by all of the driver's producers. */
    private ProducerBuffer buffer;

    private final Queue<AmqpProducer> producers = new ConcurrentLinkedQueue<>();
    private final Queue<AmqpConsumer> consumers = new ConcurrentLinkedQueue<>();
    /** Each queue's subscription: the first name a consumer on it was given. */
    private final ConcurrentMap<String, String> subscriptions = new ConcurrentHashMap<>();
    private final Object creditReportLock = new Object();
    private volatile boolean creditReported;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final DeliveryCheck check = new DeliveryCheck();
    private Drain drain;
    /** What close logged for the delivery check; null until then. */
    private volatile String deliveryCheckLine;

    /**
     * Reads the config and opens one connection to every AMQP endpoint, then closes it. An
     * endpoint that can't be reached, a broker with no AMQP listener say, fails this at once with
     * an {@link IOException} that names it.
     */
    @Override
    public void initialize(File configurationFile, StatsLogger statsLogger) throws IOException {
        cfg = AmqpConfig.read(configurationFile);
        drain = new Drain(check::deliveries, cfg.drainIdleMs, cfg.drainTimeoutMs);
        int senderLinks = BrokerLimits.senderLinksPerConnection(cfg);
        int receiverLinks = BrokerLimits.receiverLinksPerConnection(cfg);
        // Link names start with their pool's container id, and every worker gets the same config:
        // a random part keeps the names of one worker's links apart from another's.
        String id = "omb-" + UUID.randomUUID().toString().substring(0, 8);
        vertx = Vertx.vertx();
        boolean ready = false;
        try {
            senderPool = pool(id + "-senders", senderLinks);
            receiverPool = pool(id + "-receivers", receiverLinks);
            admin =
                    new QueueAdmin(
                            vertx, cfg.adminEndpoints, cfg.declareConcurrency, ADMIN_RETRY_BUDGET);
            buffer = new ProducerBuffer(cfg.effectiveProducerBufferBytes());
            checkReachable();
            ready = true;
        } finally {
            if (!ready) {
                close();
            }
        }
        log.info(
                "sender links per connection: {}, receiver links per connection: {}",
                senderLinks,
                receiverLinks);
    }

    /**
     * A pool with its own copy of the endpoints, rotated by a random offset. A pool's connections
     * go round robin over its endpoints from the first, and every worker gets the same config:
     * without the rotation, the brokers at the front of the list would take every worker's
     * leftover connections, and all of them at one connection per worker.
     */
    private ConnectionPool pool(String containerId, int linksPerConnection) {
        List<String> endpoints =
                rotate(
                        cfg.amqpEndpoints,
                        ThreadLocalRandom.current().nextInt(cfg.amqpEndpoints.size()));
        ConnectionPool pool = new ConnectionPool(vertx, endpoints, containerId, linksPerConnection);
        pools.add(pool);
        return pool;
    }

    /** A copy of {@code endpoints} that starts at {@code offset}, and wraps around. */
    static List<String> rotate(List<String> endpoints, int offset) {
        List<String> rotated = new ArrayList<>(endpoints);
        Collections.rotate(rotated, -offset);
        return rotated;
    }

    private void checkReachable() throws IOException {
        try {
            senderPool.checkReachable().get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw new IOException(cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while checking the AMQP endpoints");
        }
    }

    @Override
    public String getTopicNamePrefix() {
        return cfg.topicNamePrefix;
    }

    /** Declares the queue. A queue has no partitions, so {@code partitions} is ignored. */
    @Override
    public CompletableFuture<Void> createTopic(String topic, int partitions) {
        return admin.declare(topic);
    }

    @Override
    public CompletableFuture<Boolean> validateTopicExists(String topicName) {
        return admin.exists(topicName);
    }

    @Override
    public CompletableFuture<BenchmarkProducer> createProducer(String topic) {
        return senderPool
                .attachSender(topic)
                .thenApply(
                        link -> {
                            AmqpProducer producer =
                                    new AmqpProducer(link, cfg.producerWindow, buffer, check);
                            producers.add(producer);
                            return new Producer(producer);
                        });
    }

    /**
     * Attaches a consumer to the queue. A queue gives each message to one of its consumers and
     * doesn't fan out, so it keeps the first subscription name it is given, and refuses any other.
     * More consumers with that same name compete for the queue's messages.
     */
    @Override
    public CompletableFuture<BenchmarkConsumer> createConsumer(
            String topic, String subscriptionName, ConsumerCallback consumerCallback) {
        String first = subscriptions.putIfAbsent(topic, subscriptionName);
        if (first != null && !first.equals(subscriptionName)) {
            CompletableFuture<BenchmarkConsumer> refused = new CompletableFuture<>();
            refused.completeExceptionally(
                    new IllegalArgumentException(
                            "queue '"
                                    + topic
                                    + "' has the subscription '"
                                    + first
                                    + "' already, so it can't take '"
                                    + subscriptionName
                                    + "' too: a queue doesn't fan out to subscriptions"));
            return refused;
        }
        return receiverPool
                .attachReceiver(
                        topic, cfg.consumerCredit, AmqpConsumer.handler(consumerCallback, check))
                .thenApply(
                        link -> {
                            AmqpConsumer consumer = new AmqpConsumer(link, drain);
                            consumers.add(consumer);
                            return consumer;
                        });
    }

    /**
     * Closes the links of every producer and consumer still open, then the connections, then
     * Vert.x, in at most {@code closeTimeoutMs} in all. The links, and then the connections, get
     * at most half of what is left of that time each, so a broker that never answers leaves time
     * for what comes after. Connections still open after their share are dropped, and the driver
     * logs how many links and connections the brokers hadn't let go of. Then it logs the delivery
     * check's line, like {@code AMQP delivery check: {"accepted":300084,...}}.
     *
     * <p>A worker with consumers drains first (see {@link Drain}), outside that budget. OMB closes
     * the consumers before the driver, and the first of those closes waits for the drain already.
     */
    @Override
    public void close() {
        if (vertx == null || !closed.compareAndSet(false, true)) {
            return;
        }
        if (!consumers.isEmpty()) {
            drain.await();
        }
        long start = System.nanoTime();
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(cfg.closeTimeoutMs);

        List<CompletableFuture<Void>> links = new ArrayList<>();
        for (AmqpProducer p : producers) {
            p.close();
            links.add(p.closed());
        }
        for (AmqpConsumer c : consumers) {
            c.close();
            links.add(c.closed());
        }
        awaitUntil(allOf(links), halfwayTo(deadline));
        long linksOpen = links.stream().filter(f -> !f.isDone()).count();

        int connections = connectionCount();
        long connectionsDeadline = halfwayTo(deadline);
        long connectionsMs =
                TimeUnit.NANOSECONDS.toMillis(Math.max(0, connectionsDeadline - System.nanoTime()));
        List<CompletableFuture<Void>> poolsClosed = new ArrayList<>();
        for (ConnectionPool p : pools) {
            poolsClosed.add(p.closeAll(connectionsMs));
        }
        awaitUntil(allOf(poolsClosed), connectionsDeadline);
        int connectionsOpen = connectionCount();
        // Drops the connections the brokers didn't let go of. All of this goes before Vert.x
        // closes: from then on Vert.x drops what is handed to its contexts.
        for (ConnectionPool p : pools) {
            p.close();
        }
        if (admin != null) {
            admin.close();
        }
        boolean vertxClosed =
                awaitUntil(vertx.close().toCompletionStage().toCompletableFuture(), deadline);

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        if (linksOpen > 0 || connectionsOpen > 0) {
            log.warn(
                    "closed after {} ms with {} of {} links still open{}",
                    elapsedMs,
                    linksOpen,
                    links.size(),
                    connectionsOpen > 0
                            ? String.format(
                                    " and %d of %d connections: the brokers didn't answer their close"
                                            + " in time, so the connections were dropped",
                                    connectionsOpen,
                                    connections)
                            : ": the brokers didn't answer their link closes in time");
        }
        if (!vertxClosed) {
            log.warn("Vert.x still closing {} ms after the driver's close began", elapsedMs);
        }
        deliveryCheckLine = check.line(drain.outcome(), drain.waitedMs());
        log.info("AMQP delivery check: {}", deliveryCheckLine);
    }

    /** The delivery check's line, as {@link #close()} logged it; null until then. */
    String deliveryCheckLine() {
        return deliveryCheckLine;
    }

    private int connectionCount() {
        int n = 0;
        for (ConnectionPool p : pools) {
            n += p.connectionCount();
        }
        return n;
    }

    /**
     * Logs the credit the brokers granted every producer's link, once, at the first send on any of
     * them. That send is OMB's probe, a coordinator round trip after the last attach, so the
     * brokers' first flows have landed by then. A send that comes meanwhile waits here until the
     * report has read every link's credit, so no send has used any of it yet.
     */
    private void reportCreditOnce() {
        if (creditReported) {
            return;
        }
        synchronized (creditReportLock) {
            if (!creditReported) {
                int[] credits = producers.stream().mapToInt(AmqpProducer::credit).toArray();
                log.info("{}", CreditReport.summarize(credits, cfg.producerWindow));
                creditReported = true;
            }
        }
    }

    /** Halfway from now to {@code deadline}, a {@link System#nanoTime()}, or now if it's past. */
    private static long halfwayTo(long deadline) {
        long now = System.nanoTime();
        return now + Math.max(0, deadline - now) / 2;
    }

    private static CompletableFuture<Void> allOf(List<CompletableFuture<Void>> futures) {
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
    }

    /**
     * Waits for {@code f} until {@code deadline}, a {@link System#nanoTime()}. Returns whether it
     * completed; a thread that is interrupted stops waiting, and keeps its interrupt.
     */
    private static boolean awaitUntil(CompletableFuture<?> f, long deadline) {
        try {
            f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            return true;
        } catch (ExecutionException e) {
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** A producer as OMB holds it: the first send on any of them reports the credit first. */
    private final class Producer implements BenchmarkProducer {
        private final AmqpProducer producer;

        Producer(AmqpProducer producer) {
            this.producer = producer;
        }

        @Override
        public CompletableFuture<Void> sendAsync(Optional<String> key, byte[] payload) {
            reportCreditOnce();
            return producer.sendAsync(key, payload);
        }

        @Override
        public void close() {
            producer.close();
        }
    }
}
