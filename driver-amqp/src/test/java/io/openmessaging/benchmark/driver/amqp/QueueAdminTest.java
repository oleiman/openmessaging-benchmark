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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class QueueAdminTest {
    private static final String SERVICE = "/redpanda.core.admin.v2.QueueService/";

    private Vertx vertx;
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

    private FakeAdminServer server() throws Exception {
        FakeAdminServer s = new FakeAdminServer();
        toClose.add(s);
        return s;
    }

    private QueueAdmin admin(int concurrency, long budgetMs, String... endpoints) {
        QueueAdmin a =
                new QueueAdmin(
                        vertx, Arrays.asList(endpoints), concurrency, Duration.ofMillis(budgetMs));
        toClose.add(a);
        return a;
    }

    private static <T> T get(CompletableFuture<T> f) throws Exception {
        return f.get(10, TimeUnit.SECONDS);
    }

    private static QueueAdminException failure(CompletableFuture<?> f) throws Exception {
        try {
            f.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return (QueueAdminException) e.getCause();
        }
        fail("expected a failure");
        return null;
    }

    @Test
    public void declarePostsTheNameAsJson() throws Exception {
        FakeAdminServer s = server();
        get(admin(4, 1000, s.endpoint()).declare("q1"));

        assertEquals(1, s.requests().size());
        FakeAdminServer.Request r = s.requests().get(0);
        assertEquals(SERVICE + "DeclareQueue", r.path);
        assertEquals("application/json", r.contentType);
        JsonNode body = new ObjectMapper().readTree(r.body);
        assertEquals(1, body.size());
        assertEquals("q1", body.get("name").asText());
    }

    @Test
    public void declareFailureCarriesStatusCodeAndMessage() throws Exception {
        FakeAdminServer s = server();
        s.respondWith(
                r ->
                        FakeAdminServer.Response.error(
                                400,
                                "failed_precondition",
                                "the queue's partition does not host queues"));
        QueueAdminException e = failure(admin(4, 1000, s.endpoint()).declare("q1"));

        assertEquals(400, e.status());
        assertEquals("failed_precondition", e.code());
        assertTrue(e.getMessage(), e.getMessage().contains("q1"));
        assertTrue(e.getMessage(), e.getMessage().contains(s.endpoint()));
        assertTrue(e.getMessage(), e.getMessage().contains("HTTP 400"));
        assertTrue(
                e.getMessage(),
                e.getMessage().contains("the queue's partition does not host queues"));
        assertEquals(1, s.requests().size());
    }

    @Test
    public void retriesUnavailableUntilTheLeaderAnswers() throws Exception {
        FakeAdminServer s = server();
        AtomicInteger n = new AtomicInteger();
        s.respondWith(
                r ->
                        n.incrementAndGet() <= 2
                                ? FakeAdminServer.Response.error(503, "unavailable", "no leader")
                                : FakeAdminServer.Response.ok());
        get(admin(4, 10_000, s.endpoint()).declare("q1"));

        assertEquals(3, s.requests().size());
    }

    @Test
    public void givesUpOnUnavailableAfterTheRetryBudget() throws Exception {
        FakeAdminServer s = server();
        s.respondWith(r -> FakeAdminServer.Response.error(503, "unavailable", "no leader"));
        long start = System.nanoTime();
        QueueAdminException e = failure(admin(4, 500, s.endpoint()).declare("q1"));

        assertEquals(503, e.status());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000);
    }

    @Test
    public void lastBrokerErrorWinsWhenTheBackoffWouldPassTheBudget() throws Exception {
        FakeAdminServer s = server();
        s.respondWith(r -> FakeAdminServer.Response.error(503, "unavailable", "no leader"));
        // Backoffs are 100 and 200 ms: the retry at ~100 ms fits in 250 ms, the next one
        // (~300 ms) never does, so the call must end with the 503 and not start a third attempt.
        QueueAdminException e = failure(admin(4, 250, s.endpoint()).declare("q1"));

        assertEquals(503, e.status());
        assertEquals("unavailable", e.code());
        assertEquals(2, s.requests().size());
    }

    @Test
    public void errorBodyThatIsNotJsonStillFailsTheCall() throws Exception {
        FakeAdminServer s = server();
        s.respondWith(r -> new FakeAdminServer.Response(500, "oops"));
        QueueAdminException e = failure(admin(4, 1000, s.endpoint()).declare("q1"));

        assertEquals(500, e.status());
        assertTrue(e.getMessage(), e.getMessage().contains("oops"));
    }

    @Test
    public void callsInFlightAreNotCappedByTheHttpPool() throws Exception {
        FakeAdminServer s = server();
        s.delayAnswersBy(200);
        QueueAdmin a = admin(12, 5000, s.endpoint());
        List<CompletableFuture<Void>> calls = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            calls.add(a.declare("q" + i));
        }
        for (CompletableFuture<Void> c : calls) {
            get(c);
        }

        assertTrue("max in flight " + s.maxInFlight(), s.maxInFlight() > 5);
    }

    @Test
    public void givesUpWhenTheBrokerNeverAnswers() throws Exception {
        FakeAdminServer s = server();
        s.delayAnswersBy(2_000);
        long start = System.nanoTime();
        QueueAdminException e = failure(admin(4, 500, s.endpoint()).declare("q1"));

        assertEquals(0, e.status());
        assertEquals("timeout", e.code());
        assertTrue(e.getMessage(), e.getMessage().contains(s.endpoint()));
        assertTrue(e.getMessage(), e.getMessage().contains("no answer in"));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000);
    }

    @Test
    public void existsMapsNotFoundToFalse() throws Exception {
        FakeAdminServer s = server();
        QueueAdmin a = admin(4, 1000, s.endpoint());

        assertTrue(get(a.exists("q1")));
        assertEquals(SERVICE + "GetQueue", s.requests().get(0).path);

        s.respondWith(r -> FakeAdminServer.Response.error(404, "not_found", "no such queue"));
        assertFalse(get(a.exists("q1")));

        s.respondWith(r -> FakeAdminServer.Response.error(500, "internal", "boom"));
        assertEquals(500, failure(a.exists("q1")).status());
    }

    @Test
    public void boundsCallsInFlight() throws Exception {
        FakeAdminServer s = server();
        s.delayAnswersBy(50);
        QueueAdmin a = admin(4, 1000, s.endpoint());
        List<CompletableFuture<Void>> calls = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            calls.add(a.declare("q" + i));
        }
        for (CompletableFuture<Void> c : calls) {
            get(c);
        }

        assertEquals(40, s.requests().size());
        assertTrue("max in flight " + s.maxInFlight(), s.maxInFlight() <= 4);
    }

    @Test
    public void spreadsCallsOverEndpoints() throws Exception {
        FakeAdminServer s1 = server();
        FakeAdminServer s2 = server();
        QueueAdmin a = admin(1, 1000, s1.endpoint(), s2.endpoint());
        for (int i = 0; i < 10; i++) {
            get(a.declare("q" + i));
        }

        assertEquals(5, s1.requests().size());
        assertEquals(5, s2.requests().size());
    }

    @Test
    public void unreachableEndpointNamesIt() throws Exception {
        String endpoint;
        try (ServerSocket socket = new ServerSocket(0)) {
            endpoint = "http://127.0.0.1:" + socket.getLocalPort();
        }
        QueueAdminException e = failure(admin(4, 1000, endpoint).declare("q1"));

        assertEquals(0, e.status());
        assertEquals("unreachable", e.code());
        assertTrue(e.getMessage(), e.getMessage().contains(endpoint));
        assertTrue(e.getMessage(), e.getMessage().contains("unreachable"));
    }
}
