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

/**
 * The room, in bytes, that a worker's producers hold in messages past their windows, shared by all
 * of them. A send takes room for its message before it queues, and blocks while the room isn't
 * there; the room comes back as the message goes out, or fails. A message takes its encoded size
 * plus {@link AmqpProducer#QUEUED_OVERHEAD_BYTES}. An empty buffer admits any message, so one
 * bigger than the whole buffer still goes, alone.
 */
final class ProducerBuffer {
    private final long capacityBytes;
    /** Guarded by this. */
    private long used;

    ProducerBuffer(long capacityBytes) {
        if (capacityBytes < 1) {
            throw new IllegalArgumentException(
                    "buffer capacity must be at least 1 byte, got " + capacityBytes);
        }
        this.capacityBytes = capacityBytes;
    }

    /** Takes room for {@code bytes}, waiting while the buffer isn't empty and they don't fit. */
    synchronized void acquire(int bytes) throws InterruptedException {
        while (used > 0 && used + bytes > capacityBytes) {
            wait();
        }
        used += bytes;
    }

    /** Gives back room that {@link #acquire} took. */
    synchronized void release(int bytes) {
        used -= bytes;
        // Waiters may want different sizes, so each one checks whether its own fits now.
        notifyAll();
    }

    synchronized long used() {
        return used;
    }
}
