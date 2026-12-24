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
import static org.junit.Assert.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

public class DrainTest {
    @Rule public final Timeout timeout = Timeout.seconds(30);

    private final AtomicLong deliveries = new AtomicLong();
    private final AtomicBoolean delivering = new AtomicBoolean();

    @After
    public void tearDown() {
        delivering.set(false);
    }

    /** Counts a delivery every 10 ms, for {@code ms} or until the test ends. */
    private void deliverFor(long ms) {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        delivering.set(true);
        Thread t =
                new Thread(
                        () -> {
                            while (delivering.get() && System.nanoTime() < until) {
                                deliveries.incrementAndGet();
                                try {
                                    Thread.sleep(10);
                                } catch (InterruptedException e) {
                                    return;
                                }
                            }
                        });
        t.setDaemon(true);
        t.start();
    }

    private static long msSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /**
     * Tests that a close waits while deliveries arrive, and goes on once they stop for the idle
     * time.
     */
    @Test
    public void holdsTheCloseUntilDeliveriesStopForTheIdleTime() {
        deliverFor(300);
        Drain drain = new Drain(deliveries::get, 150, 10_000);
        long start = System.nanoTime();
        drain.await();
        long ms = msSince(start);
        assertTrue("returned after " + ms + " ms, while deliveries still arrived", ms >= 300);
        assertTrue("returned after " + ms + " ms, long after they stopped", ms < 5000);
        assertEquals("quiet", drain.outcome());
        assertTrue(drain.waitedMs() >= 300);
    }

    /** Tests that a close goes on at the timeout when deliveries never stop. */
    @Test
    public void givesUpAtTheTimeoutWhileDeliveriesGoOn() {
        deliverFor(60_000);
        // An idle time well past the deliveries' 10 ms, so a stall of the delivering thread on a
        // busy host doesn't pass for quiet.
        Drain drain = new Drain(deliveries::get, 1000, 1500);
        long start = System.nanoTime();
        drain.await();
        long ms = msSince(start);
        assertTrue("returned after " + ms + " ms", ms >= 1500 && ms < 6000);
        assertEquals("cut-off", drain.outcome());
    }

    /** Tests that only the first close on a worker waits. */
    @Test
    public void onlyTheFirstCloseWaits() {
        Drain drain = new Drain(deliveries::get, 300, 10_000);
        long start = System.nanoTime();
        drain.await();
        assertTrue(msSince(start) >= 250);

        long again = System.nanoTime();
        drain.await();
        long ms = msSince(again);
        assertTrue("the second close waited " + ms + " ms", ms < 100);
        assertEquals("quiet", drain.outcome());
    }

    @Test
    public void aTimeoutOfZeroTurnsItOff() {
        Drain drain = new Drain(deliveries::get, 5000, 0);
        long start = System.nanoTime();
        drain.await();
        long ms = msSince(start);
        assertTrue("waited " + ms + " ms", ms < 1000);
        assertEquals("off", drain.outcome());
    }

    @Test
    public void noneBeforeAnyClose() {
        Drain drain = new Drain(deliveries::get, 5000, 60_000);
        assertEquals("none", drain.outcome());
        assertEquals(0, drain.waitedMs());
    }

    /** Tests that an interrupt ends the wait, with the thread's interrupt kept. */
    @Test
    public void anInterruptEndsTheWait() {
        deliverFor(60_000);
        Drain drain = new Drain(deliveries::get, 200, 20_000);
        Thread.currentThread().interrupt();
        long start = System.nanoTime();
        drain.await();
        long ms = msSince(start);
        // Clears the flag for JUnit, after reading it.
        assertTrue("the interrupt was lost", Thread.interrupted());
        assertTrue("waited " + ms + " ms", ms < 1000);
        assertEquals("cut-off", drain.outcome());
    }
}
