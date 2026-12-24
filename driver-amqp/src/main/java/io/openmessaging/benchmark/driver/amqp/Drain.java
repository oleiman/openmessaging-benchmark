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

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Holds the first consumer close on a worker until the worker's consumers have gone {@code idleMs}
 * without a delivery, or {@code timeoutMs} have passed. OMB stops all its workers at about the
 * same time, and each stops its producers before it closes its consumers. So the first consumer
 * close on a worker comes as the producers, on this worker or others, stop sending, and the queues
 * still hold what was in flight: the drain lets the consumers take it, so that the {@link
 * DeliveryCheck} counts it. Later closes go on at once. A timeout of 0 turns the drain off.
 *
 * <p>The drain can't know that the queues are empty, only that nothing came for {@code idleMs}: a
 * broker that stalls for that long, or a pause of the client's own, such as a long GC, passes for
 * quiet.
 */
final class Drain {
    private final LongSupplier deliveries;
    private final long idleMs;
    private final long timeoutMs;
    private final Object lock = new Object();
    // Guarded by lock.
    private boolean done;
    private volatile String outcome = "none";
    private volatile long waitedMs;

    /** {@code deliveries} counts every delivery to the worker's consumers so far. */
    Drain(LongSupplier deliveries, long idleMs, long timeoutMs) {
        this.deliveries = deliveries;
        this.idleMs = idleMs;
        this.timeoutMs = timeoutMs;
    }

    /**
     * On the first call, blocks until no delivery has come for {@code idleMs}, or for at most
     * {@code timeoutMs}. An interrupt ends the wait, and the thread keeps it. Later calls return at
     * once, once the first is done.
     */
    void await() {
        synchronized (lock) {
            if (done) {
                return;
            }
            done = true;
            if (timeoutMs == 0) {
                outcome = "off";
                return;
            }
            long start = System.nanoTime();
            boolean quiet = waitForQuiet(start);
            waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            outcome = quiet ? "quiet" : "cut-off";
        }
    }

    private boolean waitForQuiet(long start) {
        long idle = TimeUnit.MILLISECONDS.toNanos(idleMs);
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long pollMs = Math.max(1, Math.min(50, idleMs / 4));
        long seen = deliveries.getAsLong();
        long quietSince = start;
        while (true) {
            long now = System.nanoTime();
            if (now - quietSince >= idle) {
                return true;
            }
            if (now - deadline >= 0) {
                return false;
            }
            try {
                Thread.sleep(pollMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            long d = deliveries.getAsLong();
            if (d != seen) {
                seen = d;
                quietSince = System.nanoTime();
            }
        }
    }

    /**
     * {@code none} until a close, then {@code off} for a timeout of 0, {@code quiet} when the
     * consumers went quiet, or {@code cut-off} when the timeout or an interrupt ended the wait
     * first.
     */
    String outcome() {
        return outcome;
    }

    /** How long the drain waited, 0 until it has. */
    long waitedMs() {
        return waitedMs;
    }
}
