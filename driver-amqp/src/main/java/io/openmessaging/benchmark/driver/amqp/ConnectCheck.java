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

import io.vertx.core.Vertx;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * {@code ConnectCheck <driver.yaml>}: checks that every AMQP endpoint in a driver yaml opens a
 * connection, as the driver's {@code initialize} does. If they all do, it prints them and exits 0;
 * else it prints why not and exits 1. It doesn't check the admin endpoints.
 */
public final class ConnectCheck {
    /** How long Vert.x gets to close before the check exits anyway. */
    private static final long VERTX_CLOSE_TIMEOUT_MS = 10_000;

    private ConnectCheck() {}

    public static void main(String[] args) {
        int code = 1;
        try {
            code = check(args);
        } catch (Throwable t) {
            // A classpath conflict, say: report it, and exit all the same.
            t.printStackTrace();
        }
        // Vert.x's threads aren't daemons, so the JVM would wait for any that linger.
        System.exit(code);
    }

    private static int check(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: ConnectCheck <driver.yaml>");
            return 1;
        }
        AmqpConfig cfg;
        try {
            cfg = AmqpConfig.read(new File(args[0]));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println(args[0] + ": " + e.getMessage());
            return 1;
        }
        Vertx vertx = Vertx.vertx();
        try (ConnectionPool pool =
                new ConnectionPool(vertx, cfg.amqpEndpoints, "omb-connect-check", 1)) {
            pool.checkReachable().get();
            System.out.println(
                    "AMQP reachable on "
                            + cfg.amqpEndpoints.size()
                            + " brokers: "
                            + String.join(", ", cfg.amqpEndpoints));
            return 0;
        } catch (ExecutionException e) {
            System.err.println(e.getCause().getMessage());
            return 1;
        } catch (InterruptedException | RuntimeException e) {
            // A RuntimeException is an endpoint that isn't host:port.
            System.err.println(e);
            return 1;
        } finally {
            try {
                vertx.close()
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(VERTX_CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                // Exits anyway.
            }
        }
    }
}
