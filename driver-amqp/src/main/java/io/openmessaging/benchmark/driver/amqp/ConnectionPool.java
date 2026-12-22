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

import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.impl.VertxInternal;
import io.vertx.proton.ProtonClient;
import io.vertx.proton.ProtonClientOptions;
import io.vertx.proton.ProtonConnection;
import io.vertx.proton.ProtonLink;
import io.vertx.proton.ProtonLinkOptions;
import io.vertx.proton.ProtonMessageHandler;
import io.vertx.proton.ProtonQoS;
import io.vertx.proton.ProtonReceiver;
import io.vertx.proton.ProtonSender;
import io.vertx.proton.ProtonSession;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import org.apache.qpid.proton.amqp.transport.ErrorCondition;

/**
 * The AMQP connections that carry one kind of link: the driver keeps one pool for its sender links
 * and one for its receiver links. Links fill a connection before the next one opens, and
 * connections go round robin over the endpoints (see {@link LinkPlacer}). Each connection has one
 * session, and its links are named {@code <containerId>-<n>}.
 *
 * <p>Threads: OMB's threads call these methods, which only hand the work to the connection's Vert.x
 * context. Every proton object is touched on its connection's context alone, and the futures
 * complete there. Each connection gets a context of its own, so a pool's connections spread over
 * Vert.x's event loops.
 *
 * <p>A connection has {@link #TIMEOUT_MS} to open. An attach has as long again for the broker's
 * answer, counted from when it is sent, not from when it started to wait for its connection.
 *
 * <p>A lost connection isn't reconnected. The attaches waiting on it fail, the links on it end
 * (see {@link AttachedLink#closed()}), and so does any later attach placed on it.
 */
public final class ConnectionPool implements AutoCloseable {
    /** How long a connection has to open, and an attach to be answered. */
    static final long TIMEOUT_MS = 30_000;

    private static final String POOL_CLOSED = "connection pool closed";
    /** Not a timer: Vert.x numbers its timers from 0. */
    private static final long NO_TIMER = -1;

    private final Vertx vertx;
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final String containerId;
    private final LinkPlacer placer;
    private final long timeoutMs;
    private final ProtonClient client;
    private final ProtonClientOptions options = clientOptions();
    private final AtomicLong linkIds = new AtomicLong();
    private final AtomicInteger openConnections = new AtomicInteger();

    private final Object lock = new Object();
    /** Indexed by the connection's ordinal. Guarded by {@link #lock}. */
    private final List<Conn> connections = new ArrayList<>();
    /** Guarded by {@link #lock}. */
    private boolean closed;

    public ConnectionPool(
            Vertx vertx, List<String> amqpEndpoints, String containerId, int linksPerConnection) {
        this(vertx, amqpEndpoints, containerId, linksPerConnection, TIMEOUT_MS);
    }

    /** As the public constructor, with {@code timeoutMs} in place of {@link #TIMEOUT_MS}. */
    ConnectionPool(
            Vertx vertx,
            List<String> amqpEndpoints,
            String containerId,
            int linksPerConnection,
            long timeoutMs) {
        if (timeoutMs < 1) {
            throw new IllegalArgumentException("timeout must be at least 1 ms, got " + timeoutMs);
        }
        this.vertx = vertx;
        for (String e : amqpEndpoints) {
            endpoints.add(Endpoint.parse(e));
        }
        this.containerId = containerId;
        this.placer = new LinkPlacer(endpoints.size(), linksPerConnection);
        this.timeoutMs = timeoutMs;
        this.client = ProtonClient.create(vertx);
    }

    /** SASL ANONYMOUS only, the broker's max frame size, and a heartbeat of 0: no idle timeout. */
    static ProtonClientOptions clientOptions() {
        return new ProtonClientOptions()
                .addEnabledSaslMechanism("ANONYMOUS")
                .setMaxFrameSize(BrokerLimits.MAX_FRAME_SIZE)
                .setHeartbeat(0);
    }

    /**
     * Opens one connection to every endpoint, then closes it. Fails if any endpoint can't be
     * reached or doesn't open in time, naming each one that can't and why.
     */
    public CompletableFuture<Void> checkReachable() {
        List<CompletableFuture<String>> problems = new ArrayList<>();
        for (Endpoint e : endpoints) {
            Probe probe = new Probe(e);
            newContext().runOnContext(v -> probe.run());
            problems.add(probe.problem);
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture.allOf(problems.toArray(new CompletableFuture<?>[0]))
                .whenComplete(
                        (v, t) -> {
                            List<String> unreachable = new ArrayList<>();
                            for (CompletableFuture<String> problem : problems) {
                                String p = problem.join();
                                if (p != null) {
                                    unreachable.add(p);
                                }
                            }
                            if (unreachable.isEmpty()) {
                                result.complete(null);
                            } else {
                                result.completeExceptionally(
                                        new IOException(
                                                "AMQP endpoints unreachable: "
                                                        + String.join("; ", unreachable)));
                            }
                        });
        return result;
    }

    /**
     * Attaches a sender link, at least once (sender settle mode unsettled), with target address
     * {@code address}. Completes when the broker's attach comes back with a target; fails with an
     * {@link AttachRefusedException} when it comes back without one.
     */
    public CompletableFuture<AttachedLink<ProtonSender>> attachSender(String address) {
        String name = nextLinkName();
        return attach(
                new TrackedLink<ProtonSender>(
                        address,
                        session ->
                                session.createSender(
                                                address, new ProtonLinkOptions().setLinkName(name))
                                        .setQoS(ProtonQoS.AT_LEAST_ONCE),
                        sender -> sender.getRemoteTarget() != null));
    }

    /**
     * Attaches a receiver link, at least once (receiver settle mode first), with source address
     * {@code address}, {@code credit} kept as prefetch, and auto-accept off, so {@code handler}
     * settles each delivery. Completes when the broker's attach comes back with a source; fails
     * with an {@link AttachRefusedException} when it comes back without one.
     */
    public CompletableFuture<AttachedLink<ProtonReceiver>> attachReceiver(
            String address, int credit, ProtonMessageHandler handler) {
        String name = nextLinkName();
        return attach(
                new TrackedLink<ProtonReceiver>(
                        address,
                        session ->
                                session.createReceiver(
                                                address, new ProtonLinkOptions().setLinkName(name))
                                        .setQoS(ProtonQoS.AT_LEAST_ONCE)
                                        .setPrefetch(credit)
                                        .setAutoAccept(false)
                                        .handler(handler),
                        receiver -> receiver.getRemoteSource() != null));
    }

    /**
     * Closes every connection, which ends its links, and refuses any later attach. Completes once
     * the broker has answered every close, or after {@code timeoutMs}, whichever comes first. Then
     * {@link #connectionCount()} says how many are still open, and {@link #close()} drops them.
     */
    public CompletableFuture<Void> closeAll(long timeoutMs) {
        List<Conn> all = shutDown();
        CompletableFuture<Void> done = new CompletableFuture<>();
        CompletableFuture<?>[] gone = new CompletableFuture<?>[all.size()];
        for (int i = 0; i < gone.length; i++) {
            gone[i] = all.get(i).gone;
        }
        CompletableFuture.allOf(gone).whenComplete((v, t) -> done.complete(null));
        for (Conn c : all) {
            c.close();
        }
        if (!done.isDone()) {
            long timer = vertx.setTimer(Math.max(1, timeoutMs), id -> done.complete(null));
            done.whenComplete((v, t) -> vertx.cancelTimer(timer));
        }
        return done;
    }

    /** The connections not gone yet: opening, open, or closed by us with no answer from the broker. */
    public int connectionCount() {
        return openConnections.get();
    }

    /** Drops every connection at once, without waiting for the broker, and refuses any later attach. */
    @Override
    public void close() {
        for (Conn c : shutDown()) {
            c.abort();
        }
    }

    private List<Conn> shutDown() {
        synchronized (lock) {
            closed = true;
            return new ArrayList<>(connections);
        }
    }

    private String nextLinkName() {
        return containerId + "-" + linkIds.getAndIncrement();
    }

    private <T extends ProtonLink<T>> CompletableFuture<AttachedLink<T>> attach(
            TrackedLink<T> link) {
        Conn conn;
        synchronized (lock) {
            if (closed) {
                link.future.completeExceptionally(
                        new IllegalStateException("connection pool " + containerId + " is closed"));
                return link.future;
            }
            // Placing the link and creating its connection happen together, so a link placed on a
            // connection always finds it.
            LinkPlacer.Slot slot = placer.next();
            if (slot.opensConnection) {
                conn = new Conn(endpoints.get(slot.endpoint), newContext());
                connections.add(conn);
                openConnections.incrementAndGet();
                conn.start();
            } else {
                conn = connections.get(slot.connection);
            }
        }
        conn.attach(link);
        return link.future;
    }

    /**
     * A new event-loop context, so that each connection gets an event loop of its own.
     *
     * <p>This is Vert.x's internal API, because the public one has no plain way to a new
     * event-loop context. {@code getOrCreateContext()} gives a thread that isn't Vert.x's one
     * sticky context for every connection it makes, so all of a worker's links would share one
     * event loop. A new context comes only with a verticle deployment, or a thread Vert.x hasn't
     * seen, and either would cost one per connection. The jar pins its Vert.x and shades it (see
     * the pom), so this call can't drift under us.
     */
    private Context newContext() {
        return ((VertxInternal) vertx).createEventLoopContext();
    }

    private void cancelTimer(long timer) {
        if (timer != NO_TIMER) {
            vertx.cancelTimer(timer);
        }
    }

    private static String describe(Throwable t) {
        String name = t.getClass().getSimpleName();
        return t.getMessage() == null ? name : name + ": " + t.getMessage();
    }

    /** An error the broker sent, as {@code <condition>: <description>}, or that it sent none. */
    static String condition(ErrorCondition c) {
        if (c == null || c.getCondition() == null) {
            return "no error condition";
        }
        return c.getCondition() + (c.getDescription() == null ? "" : ": " + c.getDescription());
    }

    /**
     * Why a link is gone, from the broker's detach: its error if it gave one, else whose detach it
     * was. {@code closedHere} if the link's own close started it.
     */
    private static String linkGone(ErrorCondition c, boolean closedHere) {
        if (c != null && c.getCondition() != null) {
            return condition(c);
        }
        return closedHere ? "detached" : "detached by the broker";
    }

    /** One endpoint's part in {@link #checkReachable()}. Everything in it runs on one context. */
    private final class Probe {
        final Endpoint endpoint;
        /** Completes with null if the endpoint opened an AMQP connection, else with what went wrong. */
        final CompletableFuture<String> problem = new CompletableFuture<>();

        private ProtonConnection connection;
        /** The probe's deadline. It runs on past the open, so a close the broker never answers ends. */
        private long timer = NO_TIMER;

        Probe(Endpoint endpoint) {
            this.endpoint = endpoint;
        }

        void run() {
            timer = vertx.setTimer(timeoutMs, id -> timedOut());
            try {
                client.connect(options, endpoint.host, endpoint.port, this::connected);
            } catch (RuntimeException e) {
                finish(describe(e));
                stopTimer();
            }
        }

        private void connected(AsyncResult<ProtonConnection> ar) {
            if (ar.failed()) {
                finish(describe(ar.cause()));
                stopTimer();
                return;
            }
            connection = ar.result();
            if (problem.isDone()) {
                connection.disconnect(); // timed out while it connected
                return;
            }
            connection.setContainer(containerId);
            connection.openHandler(
                    answer -> {
                        // A failed open means the broker closed at once; the close handler says why.
                        if (answer.succeeded()) {
                            finish(null);
                            connection.close();
                        }
                    });
            connection.closeHandler(
                    answer -> {
                        finish("closed by the broker: " + condition(connection.getRemoteCondition()));
                        connection.disconnect();
                    });
            connection.disconnectHandler(
                    c -> {
                        finish("connection lost before the broker's open");
                        stopTimer();
                    });
            connection.open();
        }

        private void timedOut() {
            timer = NO_TIMER;
            finish("timed out: not open after " + timeoutMs + " ms");
            if (connection != null) {
                connection.disconnect();
            }
        }

        /** Records the outcome, if none is yet: null if the endpoint is reachable. */
        private void finish(String cause) {
            problem.complete(cause == null ? null : endpoint + " (" + cause + ")");
        }

        private void stopTimer() {
            cancelTimer(timer);
            timer = NO_TIMER;
        }
    }

    private enum State {
        /** TCP and SASL. */
        CONNECTING,
        /** Our open is sent; the broker's isn't back yet. */
        OPENING,
        OPEN,
        /** Our close is sent; the broker's isn't back yet. */
        CLOSING,
        GONE
    }

    /** One connection and its session. Everything in it is touched only on {@link #context}. */
    private final class Conn {
        final Endpoint endpoint;
        /** Where the pool hands the connection its work. */
        final Context context;
        /** Completes once the connection is gone, or has failed to come up. */
        final CompletableFuture<Void> gone = new CompletableFuture<>();

        /** Placed before the broker's open came back. */
        private final List<TrackedLink<?>> waiting = new ArrayList<>();
        /** Attach sent, no answer yet. */
        private final Set<TrackedLink<?>> attaching = new HashSet<>();
        /** Attached, and not gone yet. */
        private final Set<TrackedLink<?>> live = new HashSet<>();

        private State state = State.CONNECTING;
        /** Why links can't attach here, once they can't; and why the live ones ended. */
        private String failure;
        private long openTimer = NO_TIMER;

        private ProtonConnection connection;
        /** The context the connection's callbacks run on, as Vert.x reports it in them. */
        private Context connectionContext;
        private ProtonSession session;

        Conn(Endpoint endpoint, Context context) {
            this.endpoint = endpoint;
            this.context = context;
        }

        // Called from any thread: these only hand the work to the context.

        void start() {
            context.runOnContext(v -> connect());
        }

        void attach(TrackedLink<?> link) {
            context.runOnContext(v -> place(link));
        }

        void close() {
            context.runOnContext(v -> closeGracefully());
        }

        void abort() {
            context.runOnContext(v -> drop(POOL_CLOSED));
        }

        // The rest runs on the context.

        private void connect() {
            openTimer = vertx.setTimer(timeoutMs, id -> openTimedOut());
            try {
                client.connect(options, endpoint.host, endpoint.port, this::connected);
            } catch (RuntimeException e) {
                ended("connection to " + endpoint + " failed: " + describe(e));
            }
        }

        private void connected(AsyncResult<ProtonConnection> ar) {
            if (ar.failed()) {
                ended("connection to " + endpoint + " failed: " + describe(ar.cause()));
                return;
            }
            connection = ar.result();
            if (state != State.CONNECTING) {
                // The pool was closed, or the open timed out, while this connected.
                connection.disconnect();
                ended(failure);
                return;
            }
            connectionContext = Vertx.currentContext();
            connection.setContainer(containerId);
            connection.openHandler(this::opened);
            connection.closeHandler(ar2 -> remoteClosed());
            connection.disconnectHandler(c -> ended("connection to " + endpoint + " lost"));
            state = State.OPENING;
            connection.open();
        }

        private void openTimedOut() {
            openTimer = NO_TIMER;
            if (state != State.OPEN && state != State.GONE) {
                drop("connection to " + endpoint + " timed out: not open after " + timeoutMs + " ms");
            }
        }

        private void opened(AsyncResult<ProtonConnection> ar) {
            // A failed open means the broker closed the connection at once: remoteClosed says why.
            if (state != State.OPENING || ar.failed()) {
                return;
            }
            cancelTimer(openTimer);
            openTimer = NO_TIMER;
            session = connection.createSession();
            session.setIncomingCapacity(Integer.MAX_VALUE);
            session.closeHandler(
                    ar2 ->
                            drop(
                                    "session on "
                                            + endpoint
                                            + " ended by the broker: "
                                            + condition(session.getRemoteCondition())));
            session.open();
            state = State.OPEN;
            List<TrackedLink<?>> ready = new ArrayList<>(waiting);
            waiting.clear();
            for (TrackedLink<?> link : ready) {
                open(link);
            }
        }

        private void place(TrackedLink<?> link) {
            switch (state) {
                case CONNECTING:
                case OPENING:
                    waiting.add(link);
                    break;
                case OPEN:
                    open(link);
                    break;
                default:
                    link.failed(failure);
            }
        }

        private <T extends ProtonLink<T>> void open(TrackedLink<T> link) {
            T l;
            try {
                l = link.create.apply(session);
            } catch (RuntimeException e) {
                link.failed(describe(e));
                return;
            }
            link.link = l;
            attaching.add(link);
            l.openHandler(ar -> answered(link, ar.failed()));
            // These stay for the link's life: its end reaches the caller through closed().
            l.closeHandler(ar -> detached(link, l::close));
            l.detachHandler(ar -> detached(link, l::detach));
            l.open();
            // The clock starts now that the attach is on its way.
            link.timer = vertx.setTimer(timeoutMs, id -> attachTimedOut(link));
        }

        /** The broker's attach came back; {@code detachedToo} if its detach came in with it. */
        private <T extends ProtonLink<T>> void answered(TrackedLink<T> link, boolean detachedToo) {
            if (!attaching.contains(link)) {
                return; // failed or timed out already
            }
            if (link.answered.test(link.link)) {
                // Attached. A detach that came in with the attach reaches detached() next.
                stopAttaching(link);
                live.add(link);
                link.future.complete(new AttachedLink<>(link.link, connectionContext, link.closed));
            } else if (detachedToo) {
                // Refused, and the broker's detach, with the error, came in with its attach.
                stopAttaching(link);
                link.refused();
            }
            // Otherwise refused, and the broker's detach, with the error, follows.
        }

        /**
         * The broker detached the link, or answered the link's own close. {@code answer} answers a
         * detach that the broker started.
         */
        private <T extends ProtonLink<T>> void detached(TrackedLink<T> link, Runnable answer) {
            boolean closedHere = !link.link.isOpen();
            if (attaching.contains(link)) {
                stopAttaching(link);
                link.refused();
            } else if (live.remove(link)) {
                link.closed.complete(linkGone(link.link.getRemoteCondition(), closedHere));
            }
            if (!closedHere) {
                answer.run();
            }
        }

        private void attachTimedOut(TrackedLink<?> link) {
            link.timer = NO_TIMER;
            if (attaching.remove(link)) {
                link.future.completeExceptionally(
                        new IOException(
                                "attach to "
                                        + link.address
                                        + " timed out: no answer from "
                                        + endpoint
                                        + " after "
                                        + timeoutMs
                                        + " ms"));
                link.link.close(); // gives up on it: a late answer finds it closed
            }
        }

        private void stopAttaching(TrackedLink<?> link) {
            attaching.remove(link);
            cancelTimer(link.timer);
            link.timer = NO_TIMER;
        }

        private void closeGracefully() {
            switch (state) {
                case CONNECTING:
                    // connected() drops it.
                    state = State.CLOSING;
                    fail(POOL_CLOSED);
                    break;
                case OPENING:
                case OPEN:
                    state = State.CLOSING;
                    fail(POOL_CLOSED);
                    connection.close();
                    break;
                default:
                    // Closing or gone already.
            }
        }

        /** The broker closed the connection, on its own or in answer to our close. */
        private void remoteClosed() {
            if (state == State.GONE) {
                return;
            }
            if (state != State.CLOSING) {
                fail(
                        "connection to "
                                + endpoint
                                + " closed by the broker: "
                                + condition(connection.getRemoteCondition()));
                connection.close();
            }
            drop(failure);
        }

        /** Closes the socket at once, with no AMQP close. */
        private void drop(String reason) {
            if (connection != null) {
                connection.disconnect();
            }
            ended(reason);
        }

        /**
         * The connection is gone, or never came up: count it out, then fail the attaches waiting
         * on it and end its links.
         */
        private void ended(String reason) {
            state = State.GONE;
            cancelTimer(openTimer);
            openTimer = NO_TIMER;
            if (!gone.isDone()) {
                openConnections.decrementAndGet();
                gone.complete(null);
            }
            fail(reason);
            List<TrackedLink<?>> ending = new ArrayList<>(live);
            live.clear();
            for (TrackedLink<?> link : ending) {
                link.closed.complete(failure);
            }
        }

        /** Fails every attach waiting on this connection, with the first reason it was given. */
        private void fail(String reason) {
            if (failure == null) {
                failure = reason;
            }
            List<TrackedLink<?>> doomed = new ArrayList<>(waiting);
            doomed.addAll(attaching);
            waiting.clear();
            attaching.clear();
            for (TrackedLink<?> link : doomed) {
                cancelTimer(link.timer);
                link.timer = NO_TIMER;
                link.failed(failure);
            }
        }
    }

    /**
     * A link the pool attaches, then watches until it's gone. Once placed, it is touched only on
     * its connection's context.
     */
    private static final class TrackedLink<T extends ProtonLink<T>> {
        final String address;
        final Function<ProtonSession, T> create;
        /** Whether the broker's attach came back with the terminus asked for. */
        final Predicate<T> answered;
        final CompletableFuture<AttachedLink<T>> future = new CompletableFuture<>();
        final CompletableFuture<String> closed = new CompletableFuture<>();
        /** Set as the attach is sent. */
        T link;
        /** The attach's deadline, while it waits for the broker's answer. */
        long timer = NO_TIMER;

        TrackedLink(String address, Function<ProtonSession, T> create, Predicate<T> answered) {
            this.address = address;
            this.create = create;
            this.answered = answered;
        }

        void refused() {
            ErrorCondition c = link.getRemoteCondition();
            future.completeExceptionally(
                    new AttachRefusedException(
                            address,
                            c == null || c.getCondition() == null
                                    ? null
                                    : c.getCondition().toString(),
                            c == null ? null : c.getDescription()));
        }

        void failed(String reason) {
            future.completeExceptionally(
                    new IOException("attach to " + address + " failed: " + reason));
        }
    }

    private static final class Endpoint {
        final String host;
        final int port;
        private final String text;

        private Endpoint(String host, int port, String text) {
            this.host = host;
            this.port = port;
            this.text = text;
        }

        static Endpoint parse(String text) {
            int colon = text.lastIndexOf(':');
            if (colon > 0) {
                try {
                    int port = Integer.parseInt(text.substring(colon + 1));
                    if (port > 0 && port <= 65535) {
                        return new Endpoint(text.substring(0, colon), port, text);
                    }
                } catch (NumberFormatException e) {
                    // not a port: refused below
                }
            }
            throw new IllegalArgumentException("AMQP endpoint '" + text + "' is not host:port");
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
