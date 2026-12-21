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

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** A loopback stand-in for the broker's admin API, answering from a script. */
final class FakeAdminServer implements AutoCloseable {
    static final class Request {
        final String path;
        final String contentType;
        final String body;

        Request(String path, String contentType, String body) {
            this.path = path;
            this.contentType = contentType;
            this.body = body;
        }
    }

    static final class Response {
        final int status;
        final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }

        static Response ok() {
            return new Response(200, "{}");
        }

        static Response error(int status, String code, String message) {
            return new Response(
                    status, "{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}");
        }
    }

    private final HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxInFlight = new AtomicInteger();
    private volatile Function<Request, Response> script = r -> Response.ok();
    private volatile long delayMs;

    FakeAdminServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext(
                "/",
                exchange -> {
                    int now = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(now, Math::max);
                    try {
                        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                        byte[] chunk = new byte[4096];
                        int n;
                        while ((n = exchange.getRequestBody().read(chunk)) > 0) {
                            buf.write(chunk, 0, n);
                        }
                        byte[] in = buf.toByteArray();
                        Request request =
                                new Request(
                                        exchange.getRequestURI().getPath(),
                                        exchange.getRequestHeaders().getFirst("Content-Type"),
                                        new String(in, StandardCharsets.UTF_8));
                        requests.add(request);
                        if (delayMs > 0) {
                            Thread.sleep(delayMs);
                        }
                        Response response = script.apply(request);
                        byte[] out = response.body.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(response.status, out.length);
                        try (OutputStream os = exchange.getResponseBody()) {
                            os.write(out);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                        exchange.close();
                    }
                });
        server.start();
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void respondWith(Function<Request, Response> script) {
        this.script = script;
    }

    void delayAnswersBy(long ms) {
        this.delayMs = ms;
    }

    List<Request> requests() {
        return requests;
    }

    int maxInFlight() {
        return maxInFlight.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
