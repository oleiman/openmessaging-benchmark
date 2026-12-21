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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Client for the broker's queue admin API (POST JSON to {@code
 * /redpanda.core.admin.v2.QueueService/<Rpc>}). Calls are spread round-robin over the endpoints, at
 * most {@code concurrency} are in flight, and 503/504 answers are retried on the next endpoint
 * within the retry budget.
 */
public final class QueueAdmin implements AutoCloseable {
    private static final String SERVICE = "/redpanda.core.admin.v2.QueueService/";
    private static final long INITIAL_BACKOFF_MS = 100;
    private static final long MAX_BACKOFF_MS = 2_000;
    /** The longest one attempt may wait for an answer. */
    private static final long MAX_ATTEMPT_MS = 10_000;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Vertx vertx;
    private final HttpClient client;
    private final List<String> endpoints;
    private final int concurrency;
    private final long retryBudgetNanos;
    private final AtomicInteger next = new AtomicInteger();

    private final Object lock = new Object();
    private final ArrayDeque<Call> waiting = new ArrayDeque<>();
    private int inFlight;

    public QueueAdmin(
            Vertx vertx, List<String> adminEndpoints, int concurrency, Duration retryBudget) {
        if (adminEndpoints.isEmpty()) {
            throw new IllegalArgumentException("no admin endpoints");
        }
        this.vertx = vertx;
        this.client = vertx.createHttpClient(new HttpClientOptions().setMaxPoolSize(concurrency));
        this.endpoints = adminEndpoints;
        this.concurrency = concurrency;
        this.retryBudgetNanos = retryBudget.toNanos();
    }

    /** DeclareQueue: creates the queue, or succeeds if it is already there. */
    public CompletableFuture<Void> declare(String queue) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        submit(new Call("DeclareQueue", queue, result, ok -> result.complete(null)));
        return result;
    }

    /** GetQueue: 200 is true, 404 is false. */
    public CompletableFuture<Boolean> exists(String queue) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        Call call = new Call("GetQueue", queue, result, result::complete);
        call.notFoundIsFalse = true;
        submit(call);
        return result;
    }

    @Override
    public void close() {
        client.close();
    }

    private interface Done {
        void ok(boolean found);
    }

    private final class Call {
        final String rpc;
        final String queue;
        final CompletableFuture<?> result;
        final Done done;
        boolean notFoundIsFalse;
        long startNanos;
        long backoffMs = INITIAL_BACKOFF_MS;

        Call(String rpc, String queue, CompletableFuture<?> result, Done done) {
            this.rpc = rpc;
            this.queue = queue;
            this.result = result;
            this.done = done;
        }
    }

    private void submit(Call call) {
        synchronized (lock) {
            if (inFlight >= concurrency) {
                waiting.add(call);
                return;
            }
            inFlight++;
        }
        start(call);
    }

    private void finish(Call call, QueueAdminException failure) {
        if (failure != null) {
            call.result.completeExceptionally(failure);
        }
        Call nextCall;
        synchronized (lock) {
            nextCall = waiting.poll();
            if (nextCall == null) {
                inFlight--;
            }
        }
        if (nextCall != null) {
            start(nextCall);
        }
    }

    private void start(Call call) {
        call.startNanos = System.nanoTime();
        attempt(call);
    }

    private void attempt(Call call) {
        String endpoint = endpoints.get(Math.floorMod(next.getAndIncrement(), endpoints.size()));
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (RuntimeException e) {
            finish(call, unreachable(call, endpoint, e));
            return;
        }
        RequestOptions options =
                new RequestOptions()
                        .setMethod(HttpMethod.POST)
                        .setHost(uri.getHost())
                        .setPort(uri.getPort() < 0 ? 80 : uri.getPort())
                        .setURI(SERVICE + call.rpc);
        String body;
        try {
            body = MAPPER.writeValueAsString(MAPPER.createObjectNode().put("name", call.queue));
        } catch (Exception e) {
            finish(call, unreachable(call, endpoint, e));
            return;
        }
        long remainingMs =
                TimeUnit.NANOSECONDS.toMillis(
                        retryBudgetNanos - (System.nanoTime() - call.startNanos));
        long timeoutMs = Math.max(1, Math.min(MAX_ATTEMPT_MS, remainingMs));
        // Whichever of the answer, the failure and the timer comes first settles the attempt.
        AtomicBoolean settled = new AtomicBoolean();
        long timer =
                vertx.setTimer(
                        timeoutMs,
                        id -> {
                            if (settled.compareAndSet(false, true)) {
                                guarded(call, endpoint, () -> onTimeout(call, endpoint));
                            }
                        });
        client.request(options)
                .compose(
                        req -> {
                            req.putHeader("Content-Type", "application/json");
                            return req.send(Buffer.buffer(body));
                        })
                .compose(resp -> resp.body().map(b -> new Object[] {resp.statusCode(), b}))
                .onSuccess(
                        r -> {
                            if (settled.compareAndSet(false, true)) {
                                vertx.cancelTimer(timer);
                                guarded(
                                        call,
                                        endpoint,
                                        () ->
                                                onResponse(
                                                        call, endpoint, (Integer) r[0],
                                                        (Buffer) r[1]));
                            }
                        })
                .onFailure(
                        t -> {
                            if (settled.compareAndSet(false, true)) {
                                vertx.cancelTimer(timer);
                                finish(call, unreachable(call, endpoint, t));
                            }
                        });
    }

    /** Whatever goes wrong while handling an attempt's outcome must still end the call. */
    private void guarded(Call call, String endpoint, Runnable handler) {
        try {
            handler.run();
        } catch (Throwable t) {
            finish(
                    call,
                    new QueueAdminException(
                            call.rpc, call.queue, endpoint, 0, "internal", String.valueOf(t)));
        }
    }

    private void onTimeout(Call call, String endpoint) {
        long elapsed = System.nanoTime() - call.startNanos;
        retryOrFail(
                call,
                new QueueAdminException(
                        call.rpc,
                        call.queue,
                        endpoint,
                        0,
                        "timeout",
                        "no answer in " + TimeUnit.NANOSECONDS.toMillis(elapsed) + " ms"));
    }

    /**
     * Retries after the backoff if the next attempt would still start inside the budget, else fails
     * with the last error, so an attempt never starts with no budget left.
     */
    private void retryOrFail(Call call, QueueAdminException lastError) {
        long delay = call.backoffMs;
        long elapsed = System.nanoTime() - call.startNanos;
        if (elapsed + TimeUnit.MILLISECONDS.toNanos(delay) >= retryBudgetNanos) {
            finish(call, lastError);
            return;
        }
        call.backoffMs = Math.min(call.backoffMs * 2, MAX_BACKOFF_MS);
        vertx.setTimer(delay, id -> guarded(call, lastError.endpoint(), () -> attempt(call)));
    }

    private void onResponse(Call call, String endpoint, int status, Buffer body) {
        if (status == 200) {
            call.done.ok(true);
            finish(call, null);
            return;
        }
        if (status == 404 && call.notFoundIsFalse) {
            call.done.ok(false);
            finish(call, null);
            return;
        }
        String code = "unknown";
        String message = body.toString();
        try {
            JsonNode json = MAPPER.readTree(body.getBytes());
            if (json != null && json.hasNonNull("code")) {
                code = json.get("code").asText();
            }
            if (json != null && json.hasNonNull("message")) {
                message = json.get("message").asText();
            }
        } catch (Exception ignored) {
            // not JSON: keep the raw body as the message
        }
        QueueAdminException failure =
                new QueueAdminException(call.rpc, call.queue, endpoint, status, code, message);
        if (status == 503 || status == 504) {
            retryOrFail(call, failure);
        } else {
            finish(call, failure);
        }
    }

    private QueueAdminException unreachable(Call call, String endpoint, Throwable cause) {
        return new QueueAdminException(
                call.rpc, call.queue, endpoint, 0, "unreachable", String.valueOf(cause));
    }
}
