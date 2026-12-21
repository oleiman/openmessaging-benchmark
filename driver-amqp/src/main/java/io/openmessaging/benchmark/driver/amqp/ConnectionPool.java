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
 * <p>A lost connection isn't reconnected: the links waiting on it fail, and so does any later
 * attach placed on it.
 */
public final class ConnectionPool implements AutoCloseable {
    private static final String POOL_CLOSED = "connection pool closed";

    private final Vertx vertx;
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final String containerId;
    private final LinkPlacer placer;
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
        this.vertx = vertx;
        for (String e : amqpEndpoints) {
            endpoints.add(Endpoint.parse(e));
        }
        this.containerId = containerId;
        this.placer = new LinkPlacer(endpoints.size(), linksPerConnection);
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
     * reached, naming each one that can't and why.
     */
    public CompletableFuture<Void> checkReachable() {
        List<CompletableFuture<String>> probes = new ArrayList<>();
        for (Endpoint e : endpoints) {
            probes.add(probe(e));
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture.allOf(probes.toArray(new CompletableFuture<?>[0]))
                .whenComplete(
                        (v, t) -> {
                            List<String> unreachable = new ArrayList<>();
                            for (CompletableFuture<String> probe : probes) {
                                String problem = probe.join();
                                if (problem != null) {
                                    unreachable.add(problem);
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
    public CompletableFuture<ProtonSender> attachSender(String address) {
        String name = nextLinkName();
        return attach(
                new PendingLink<ProtonSender>(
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
    public CompletableFuture<ProtonReceiver> attachReceiver(
            String address, int credit, ProtonMessageHandler handler) {
        String name = nextLinkName();
        return attach(
                new PendingLink<ProtonReceiver>(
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

    private <T extends ProtonLink<T>> CompletableFuture<T> attach(PendingLink<T> link) {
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
     * A new event-loop context. A non-Vert.x thread otherwise gets one sticky context for all the
     * connections it makes, so all of a worker's links would share one event loop. Vert.x has no
     * public API for a new context; this one is internal but stable across 4.x, and the jar pins
     * and shades its Vert.x.
     */
    private Context newContext() {
        return ((VertxInternal) vertx).createEventLoopContext();
    }

    /** Completes with null if the endpoint opened an AMQP connection, else with what went wrong. */
    private CompletableFuture<String> probe(Endpoint endpoint) {
        CompletableFuture<String> problem = new CompletableFuture<>();
        newContext()
                .runOnContext(
                        v -> {
                            try {
                                client.connect(
                                        options,
                                        endpoint.host,
                                        endpoint.port,
                                        ar -> {
                                            if (ar.failed()) {
                                                problem.complete(
                                                        endpoint
                                                                + " ("
                                                                + describe(ar.cause())
                                                                + ")");
                                            } else {
                                                probeOpen(endpoint, ar.result(), problem);
                                            }
                                        });
                            } catch (RuntimeException e) {
                                problem.complete(endpoint + " (" + describe(e) + ")");
                            }
                        });
        return problem;
    }

    private void probeOpen(
            Endpoint endpoint, ProtonConnection connection, CompletableFuture<String> problem) {
        connection.setContainer(containerId);
        connection.openHandler(
                ar -> {
                    // A failed open means the broker closed at once; the close handler says why.
                    if (ar.succeeded()) {
                        problem.complete(null);
                        connection.close();
                    }
                });
        connection.closeHandler(
                ar -> {
                    problem.complete(
                            endpoint
                                    + " (closed by the broker: "
                                    + condition(connection.getRemoteCondition())
                                    + ")");
                    connection.disconnect();
                });
        connection.disconnectHandler(
                c -> problem.complete(endpoint + " (connection lost before the broker's open)"));
        connection.open();
    }

    private static String describe(Throwable t) {
        String name = t.getClass().getSimpleName();
        return t.getMessage() == null ? name : name + ": " + t.getMessage();
    }

    private static String condition(ErrorCondition c) {
        if (c == null || c.getCondition() == null) {
            return "no error condition";
        }
        return c.getCondition() + (c.getDescription() == null ? "" : ": " + c.getDescription());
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
        final Context context;
        /** Completes once the connection is gone, or has failed to come up. */
        final CompletableFuture<Void> gone = new CompletableFuture<>();

        /** Placed before the broker's open came back. */
        private final List<PendingLink<?>> waiting = new ArrayList<>();
        /** Attach sent, no answer yet. */
        private final Set<PendingLink<?>> attaching = new HashSet<>();

        private State state = State.CONNECTING;
        /** Why links can't attach here, once they can't. */
        private String failure;

        private ProtonConnection connection;
        private ProtonSession session;

        Conn(Endpoint endpoint, Context context) {
            this.endpoint = endpoint;
            this.context = context;
        }

        // Called from any thread: these only hand the work to the context.

        void start() {
            context.runOnContext(v -> connect());
        }

        void attach(PendingLink<?> link) {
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
            try {
                client.connect(options, endpoint.host, endpoint.port, this::connected);
            } catch (RuntimeException e) {
                ended(describe(e));
            }
        }

        private void connected(AsyncResult<ProtonConnection> ar) {
            if (ar.failed()) {
                ended(describe(ar.cause()));
                return;
            }
            connection = ar.result();
            if (state != State.CONNECTING) {
                // The pool was closed while this connected.
                connection.disconnect();
                ended(failure);
                return;
            }
            connection.setContainer(containerId);
            connection.openHandler(this::opened);
            connection.closeHandler(ar2 -> remoteClosed());
            connection.disconnectHandler(c -> ended("connection lost"));
            state = State.OPENING;
            connection.open();
        }

        private void opened(AsyncResult<ProtonConnection> ar) {
            // A failed open means the broker closed the connection at once: remoteClosed says why.
            if (state != State.OPENING || ar.failed()) {
                return;
            }
            session = connection.createSession();
            session.setIncomingCapacity(Integer.MAX_VALUE);
            session.closeHandler(
                    ar2 ->
                            drop(
                                    "session ended by the broker: "
                                            + condition(session.getRemoteCondition())));
            session.open();
            state = State.OPEN;
            List<PendingLink<?>> ready = new ArrayList<>(waiting);
            waiting.clear();
            for (PendingLink<?> link : ready) {
                open(link);
            }
        }

        private void place(PendingLink<?> link) {
            switch (state) {
                case CONNECTING:
                case OPENING:
                    waiting.add(link);
                    break;
                case OPEN:
                    open(link);
                    break;
                default:
                    link.failed(endpoint, failure);
            }
        }

        private <T extends ProtonLink<T>> void open(PendingLink<T> link) {
            T l;
            try {
                l = link.create.apply(session);
            } catch (RuntimeException e) {
                link.failed(endpoint, describe(e));
                return;
            }
            attaching.add(link);
            l.openHandler(
                    ar -> {
                        if (!attaching.contains(link)) {
                            return; // failed already, with its connection
                        }
                        if (ar.failed()) {
                            // The broker's detach came in with its attach.
                            attaching.remove(link);
                            link.refused(l);
                        } else if (link.answered.test(l)) {
                            attaching.remove(link);
                            link.future.complete(l);
                        }
                        // Otherwise the broker refused the link, and its detach, with the error,
                        // follows.
                    });
            // Until the caller sets its own, these answer the broker's detach.
            l.closeHandler(
                    ar -> {
                        if (attaching.remove(link)) {
                            link.refused(l);
                        }
                        l.close();
                    });
            l.detachHandler(
                    ar -> {
                        if (attaching.remove(link)) {
                            link.refused(l);
                        }
                        l.detach();
                    });
            l.open();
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
                fail("closed by the broker: " + condition(connection.getRemoteCondition()));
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

        /** The connection is gone, or never came up: count it out, then fail what waits on it. */
        private void ended(String reason) {
            state = State.GONE;
            if (!gone.isDone()) {
                openConnections.decrementAndGet();
                gone.complete(null);
            }
            fail(reason);
        }

        /** Fails every link waiting on this connection, with the first reason it was given. */
        private void fail(String reason) {
            if (failure == null) {
                failure = reason;
            }
            List<PendingLink<?>> doomed = new ArrayList<>(waiting);
            doomed.addAll(attaching);
            waiting.clear();
            attaching.clear();
            for (PendingLink<?> link : doomed) {
                link.failed(endpoint, failure);
            }
        }
    }

    /** A link on its way to being attached. */
    private static final class PendingLink<T extends ProtonLink<T>> {
        final String address;
        final Function<ProtonSession, T> create;
        /** Whether the broker's attach came back with the terminus asked for. */
        final Predicate<T> answered;
        final CompletableFuture<T> future = new CompletableFuture<>();

        PendingLink(String address, Function<ProtonSession, T> create, Predicate<T> answered) {
            this.address = address;
            this.create = create;
            this.answered = answered;
        }

        void refused(T link) {
            ErrorCondition c = link.getRemoteCondition();
            future.completeExceptionally(
                    new AttachRefusedException(
                            address,
                            c == null || c.getCondition() == null
                                    ? null
                                    : c.getCondition().toString(),
                            c == null ? null : c.getDescription()));
        }

        void failed(Endpoint endpoint, String reason) {
            future.completeExceptionally(
                    new IOException(
                            "attach to " + address + " on " + endpoint + " failed: " + reason));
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
