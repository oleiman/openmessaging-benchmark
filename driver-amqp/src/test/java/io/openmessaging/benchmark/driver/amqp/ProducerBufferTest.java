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

import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ProducerBufferTest {

    /** Whether {@code t} is waiting for room in {@link ProducerBuffer#acquire}. */
    static boolean waitingForRoom(Thread t) {
        if (t.getState() != Thread.State.WAITING) {
            return false;
        }
        for (StackTraceElement frame : t.getStackTrace()) {
            if (frame.getClassName().equals(ProducerBuffer.class.getName())
                    && frame.getMethodName().equals("acquire")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Starts {@code buffer.acquire(bytes)} on a thread of its own, which ends when the acquire
     * returns: so that a test can watch it block, and fail rather than hang if it never returns.
     */
    private static Thread acquireOnAThread(ProducerBuffer buffer, int bytes) {
        Thread t =
                new Thread(
                        () -> {
                            try {
                                buffer.acquire(bytes);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Whether the acquire on {@code t} returns within {@code ms}. */
    private static boolean returnsWithin(Thread t, long ms) throws InterruptedException {
        t.join(ms);
        return !t.isAlive();
    }

    @Test
    public void blocksWhenFullAndWakesOnRelease() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(100);
        buffer.acquire(60);
        Thread second = acquireOnAThread(buffer, 60);
        // An unfinished acquire shows the block only once it is waiting for room.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!waitingForRoom(second)) {
            assertTrue("the second acquire never waited for room", System.nanoTime() < deadline);
            Thread.sleep(10);
        }
        assertFalse("a second 60 bytes got into a buffer of 100", returnsWithin(second, 100));
        buffer.release(60);
        assertTrue("still blocked after the release", returnsWithin(second, 1000));
        assertEquals(60, buffer.used());
    }

    @Test
    public void fillsToExactlyTheCapacity() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(100);
        buffer.acquire(60);
        assertTrue(
                "40 more bytes didn't fit in the 40 left",
                returnsWithin(acquireOnAThread(buffer, 40), 1000));
        assertEquals(100, buffer.used());
    }

    @Test
    public void emptyBufferAdmitsAnOversizeMessage() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(10);
        assertTrue(
                "an empty buffer held back a message bigger than it",
                returnsWithin(acquireOnAThread(buffer, 50), 1000));
        assertEquals(50, buffer.used());
    }
}
