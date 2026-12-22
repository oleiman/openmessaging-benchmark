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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class ProducerBufferTest {

    /**
     * Starts {@code buffer.acquire(bytes)} on a thread of its own, so that a test can watch it
     * block, and fail rather than hang if it never returns. The latch opens when it returns.
     */
    private static CountDownLatch acquireOnAThread(ProducerBuffer buffer, int bytes) {
        CountDownLatch acquired = new CountDownLatch(1);
        Thread t =
                new Thread(
                        () -> {
                            try {
                                buffer.acquire(bytes);
                                acquired.countDown();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        });
        t.setDaemon(true);
        t.start();
        return acquired;
    }

    @Test
    public void blocksWhenFullAndWakesOnRelease() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(100);
        buffer.acquire(60);
        CountDownLatch second = acquireOnAThread(buffer, 60);
        assertFalse(
                "a second 60 bytes got into a buffer of 100",
                second.await(100, TimeUnit.MILLISECONDS));
        buffer.release(60);
        assertTrue("still blocked after the release", second.await(1, TimeUnit.SECONDS));
        assertEquals(60, buffer.used());
    }

    @Test
    public void fillsToExactlyTheCapacity() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(100);
        buffer.acquire(60);
        assertTrue(
                "40 more bytes didn't fit in the 40 left",
                acquireOnAThread(buffer, 40).await(1, TimeUnit.SECONDS));
        assertEquals(100, buffer.used());
    }

    @Test
    public void emptyBufferAdmitsAnOversizeMessage() throws Exception {
        ProducerBuffer buffer = new ProducerBuffer(10);
        assertTrue(
                "an empty buffer held back a message bigger than it",
                acquireOnAThread(buffer, 50).await(1, TimeUnit.SECONDS));
        assertEquals(50, buffer.used());
    }
}
