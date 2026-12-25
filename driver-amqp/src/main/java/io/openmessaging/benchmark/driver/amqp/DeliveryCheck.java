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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * One worker's part of the delivery check, which tells whether a run delivered each message the
 * brokers accepted exactly once. Each message carries its producer's id and its sequence number on
 * that producer, as its message-id (see {@link #messageId}). A worker tallies the messages its
 * producers sent, those of them the brokers accepted or refused, and the deliveries its consumers
 * received: all of them, and apart, those marked first-acquirer. A tally is a count and a sum of a
 * hash of each message's id, so the tallies of every worker in a run add up: the run delivered
 * each accepted message exactly once when the received count and hash equal the accepted ones. A
 * broker that marks redeliveries marks each message's first delivery first-acquirer, and no other.
 * Then the first deliveries' count and hash equal the accepted ones when each accepted message
 * came once as a first delivery, and the other deliveries are repeats. The driver logs the tallies
 * as it closes (see {@link #line}).
 *
 * <p>For each producer, the hash is a bijection of the sequence number, so no two of its messages
 * hash alike; and a sum, unlike an exclusive or, can't cancel a duplicate out. A message sent with
 * no outcome from the broker, because its link went first, is in doubt: the broker may have taken
 * it.
 *
 * <p>Threads: any. The tallies are {@link LongAdder}s, whose sums wrap as a hash sum should.
 */
final class DeliveryCheck {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Random, so that the producers of two workers don't share ids. */
    private final long firstProducer = new SecureRandom().nextLong();

    private final AtomicLong producers = new AtomicLong();
    private final Tally sent = new Tally();
    private final Tally accepted = new Tally();
    private final Tally refused = new Tally();
    private final Tally received = new Tally();
    private final Tally firstReceived = new Tally();
    private final LongAdder uncountedRepeats = new LongAdder();
    private final LongAdder unidentified = new LongAdder();

    /** An id for a new producer: unique on this worker, and, being random, across workers. */
    long newProducerId() {
        return mix(firstProducer + producers.getAndIncrement());
    }

    /** The message-id of message {@code seq} of producer {@code producerId}. */
    static UUID messageId(long producerId, long seq) {
        return new UUID(producerId, seq);
    }

    void sent(long producerId, long seq) {
        sent.add(hash(producerId, seq));
    }

    void accepted(long producerId, long seq) {
        accepted.add(hash(producerId, seq));
    }

    /** A message the broker settled with an outcome other than accepted: it didn't take it. */
    void refused(long producerId, long seq) {
        refused.add(hash(producerId, seq));
    }

    /**
     * Tallies a delivery by its message-id and its header's first-acquirer and delivery-count. One
     * whose message-id isn't a UUID, so not one {@link #messageId} made, is unidentified, and
     * counts in no other tally. Of the rest, one marked first-acquirer is a first delivery. One
     * that isn't is a repeat, if the broker marks redeliveries, and with a delivery-count of 0, a
     * repeat whose header counts no earlier delivery. From a broker that doesn't mark them, every
     * delivery with a delivery-count of 0 counts as such a repeat.
     */
    void received(Object messageId, boolean firstAcquirer, long deliveryCount) {
        if (messageId instanceof UUID) {
            UUID id = (UUID) messageId;
            long h = hash(id.getMostSignificantBits(), id.getLeastSignificantBits());
            received.add(h);
            if (firstAcquirer) {
                firstReceived.add(h);
            } else if (deliveryCount == 0) {
                uncountedRepeats.increment();
            }
        } else {
            unidentified.increment();
        }
    }

    /** Every delivery so far, identified or not. */
    long deliveries() {
        return received.count.sum() + unidentified.sum();
    }

    /**
     * The tallies as one line of JSON, with how the worker's drain ended and how long it waited
     * (see {@link Drain}). In doubt is what was sent less what was accepted or refused. Each hash
     * is 16 hex digits.
     */
    String line(String drain, long drainMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accepted", accepted.count.sum());
        m.put("acceptedHash", hex(accepted.hash.sum()));
        m.put("refused", refused.count.sum());
        m.put("inDoubt", sent.count.sum() - accepted.count.sum() - refused.count.sum());
        m.put("inDoubtHash", hex(sent.hash.sum() - accepted.hash.sum() - refused.hash.sum()));
        m.put("received", received.count.sum());
        m.put("receivedHash", hex(received.hash.sum()));
        m.put("firstReceived", firstReceived.count.sum());
        m.put("firstReceivedHash", hex(firstReceived.hash.sum()));
        m.put("uncountedRepeats", uncountedRepeats.sum());
        m.put("unidentified", unidentified.sum());
        m.put("drain", drain);
        m.put("drainMs", drainMs);
        try {
            return JSON.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long hash(long producerId, long seq) {
        return mix(producerId ^ mix(seq));
    }

    /** SplitMix64's finalizer: a bijection of the longs that spreads each bit over all of them. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    private static String hex(long v) {
        return String.format("%016x", v);
    }

    private static final class Tally {
        final LongAdder count = new LongAdder();
        final LongAdder hash = new LongAdder();

        void add(long h) {
            count.increment();
            hash.add(h);
        }
    }
}
