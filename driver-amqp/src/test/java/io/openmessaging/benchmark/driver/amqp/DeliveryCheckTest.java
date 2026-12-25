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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.UUID;
import org.junit.Test;

public class DeliveryCheckTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode line(DeliveryCheck check) throws IOException {
        return JSON.readTree(check.line("none", 0));
    }

    private static void sentAndAccepted(DeliveryCheck check, long producer, long seq) {
        check.sent(producer, seq);
        check.accepted(producer, seq);
    }

    /**
     * Tests that the producers' and the consumers' tallies agree, count and hash, when every
     * message the broker accepted is received exactly once.
     */
    @Test
    public void talliesAgreeWhenEveryAcceptedMessageIsReceivedOnce() throws Exception {
        DeliveryCheck producers = new DeliveryCheck();
        DeliveryCheck consumers = new DeliveryCheck();
        long a = producers.newProducerId();
        long b = producers.newProducerId();
        for (long seq = 0; seq < 3; seq++) {
            sentAndAccepted(producers, a, seq);
            sentAndAccepted(producers, b, seq);
        }
        // In another order, as competing consumers would see them.
        for (long seq = 2; seq >= 0; seq--) {
            consumers.received(DeliveryCheck.messageId(b, seq), false, 0);
            consumers.received(DeliveryCheck.messageId(a, seq), false, 0);
        }

        JsonNode sent = line(producers);
        JsonNode got = line(consumers);
        assertEquals(6, sent.get("accepted").asLong());
        assertEquals(0, sent.get("inDoubt").asLong());
        assertEquals(6, got.get("received").asLong());
        assertEquals(0, got.get("unidentified").asLong());
        assertEquals(sent.get("acceptedHash").asText(), got.get("receivedHash").asText());
        assertTrue(sent.get("acceptedHash").asText().matches("[0-9a-f]{16}"));
    }

    /**
     * Tests that the hashes disagree when a message is lost and another is received twice, though
     * the counts agree.
     */
    @Test
    public void aLostMessageBehindADuplicateLeavesTheHashesApart() throws Exception {
        DeliveryCheck producers = new DeliveryCheck();
        DeliveryCheck consumers = new DeliveryCheck();
        long p = producers.newProducerId();
        sentAndAccepted(producers, p, 0);
        sentAndAccepted(producers, p, 1);
        consumers.received(DeliveryCheck.messageId(p, 0), false, 0);
        consumers.received(DeliveryCheck.messageId(p, 0), false, 0);

        JsonNode sent = line(producers);
        JsonNode got = line(consumers);
        assertEquals(sent.get("accepted").asLong(), got.get("received").asLong());
        assertNotEquals(sent.get("acceptedHash").asText(), got.get("receivedHash").asText());
    }

    /**
     * Tests that the hashes tell a message lost on one producer apart from a duplicate, from
     * another producer, with the same sequence number, though the counts agree.
     */
    @Test
    public void aLostMessageBehindAnotherProducersDuplicateLeavesTheHashesApart()
            throws Exception {
        DeliveryCheck producers = new DeliveryCheck();
        DeliveryCheck consumers = new DeliveryCheck();
        long a = producers.newProducerId();
        long b = producers.newProducerId();
        sentAndAccepted(producers, a, 0);
        sentAndAccepted(producers, b, 0);
        consumers.received(DeliveryCheck.messageId(a, 0), false, 0);
        consumers.received(DeliveryCheck.messageId(a, 0), false, 0);

        JsonNode sent = line(producers);
        JsonNode got = line(consumers);
        assertEquals(sent.get("accepted").asLong(), got.get("received").asLong());
        assertNotEquals(sent.get("acceptedHash").asText(), got.get("receivedHash").asText());
    }

    /**
     * Tests that the hashes tell apart lost and duplicated messages that swap two producers'
     * sequence numbers, so that each producer and each sequence number is received as often as
     * it was accepted: a hash that adds a producer's part to a sequence number's would miss them.
     */
    @Test
    public void lostAndDuplicatedMessagesSwappedAcrossProducersLeaveTheHashesApart()
            throws Exception {
        DeliveryCheck producers = new DeliveryCheck();
        DeliveryCheck consumers = new DeliveryCheck();
        long a = producers.newProducerId();
        long b = producers.newProducerId();
        for (long seq = 0; seq < 2; seq++) {
            sentAndAccepted(producers, a, seq);
            sentAndAccepted(producers, b, seq);
        }
        // (a, 0) and (b, 1) are lost; (a, 1) and (b, 0) come twice.
        for (int i = 0; i < 2; i++) {
            consumers.received(DeliveryCheck.messageId(a, 1), false, 0);
            consumers.received(DeliveryCheck.messageId(b, 0), false, 0);
        }

        JsonNode sent = line(producers);
        JsonNode got = line(consumers);
        assertEquals(sent.get("accepted").asLong(), got.get("received").asLong());
        assertNotEquals(sent.get("acceptedHash").asText(), got.get("receivedHash").asText());
    }

    /**
     * Tests that a duplicate adds to the received hash, rather than cancel its first delivery out.
     */
    @Test
    public void aDuplicateAddsToTheReceivedHash() throws Exception {
        DeliveryCheck once = new DeliveryCheck();
        DeliveryCheck twice = new DeliveryCheck();
        UUID id = DeliveryCheck.messageId(once.newProducerId(), 7);
        once.received(id, false, 0);
        twice.received(id, false, 0);
        twice.received(id, false, 0);

        assertNotEquals("0000000000000000", line(twice).get("receivedHash").asText());
        assertNotEquals(
                line(once).get("receivedHash").asText(), line(twice).get("receivedHash").asText());
    }

    /**
     * Tests that a message sent with no outcome from the broker is in doubt, with the hash a
     * consumer that received it would tally, and that a message the broker refused is not.
     */
    @Test
    public void aMessageSentWithNoOutcomeIsInDoubt() throws Exception {
        DeliveryCheck producers = new DeliveryCheck();
        DeliveryCheck consumers = new DeliveryCheck();
        long p = producers.newProducerId();
        sentAndAccepted(producers, p, 0);
        producers.sent(p, 1);
        producers.refused(p, 1);
        producers.sent(p, 2);
        consumers.received(DeliveryCheck.messageId(p, 2), false, 0);

        JsonNode sent = line(producers);
        assertEquals(1, sent.get("accepted").asLong());
        assertEquals(1, sent.get("refused").asLong());
        assertEquals(1, sent.get("inDoubt").asLong());
        assertEquals(
                line(consumers).get("receivedHash").asText(), sent.get("inDoubtHash").asText());
    }

    /**
     * Tests that a delivery without a message id of the driver's own is unidentified, and counts
     * as no first delivery or repeat.
     */
    @Test
    public void aDeliveryWithoutTheDriversMessageIdIsUnidentified() throws Exception {
        DeliveryCheck consumers = new DeliveryCheck();
        consumers.received(null, false, 0);
        consumers.received("order-1", true, 0);
        consumers.received(DeliveryCheck.messageId(1, 1), true, 0);

        JsonNode got = line(consumers);
        assertEquals(1, got.get("received").asLong());
        assertEquals(1, got.get("firstReceived").asLong());
        assertEquals(0, got.get("uncountedRepeats").asLong());
        assertEquals(2, got.get("unidentified").asLong());
        assertEquals(3, consumers.deliveries());
    }

    /**
     * Tests that the first deliveries' tally equals the accepted one, count and hash, when the
     * broker marks each accepted message's first delivery first-acquirer and delivers one again,
     * and that the received tally counts the repeat too.
     */
    @Test
    public void firstDeliveriesMatchTheAcceptedMessagesBesideARepeat() throws Exception {
        DeliveryCheck producers = new DeliveryCheck();
        DeliveryCheck consumers = new DeliveryCheck();
        long p = producers.newProducerId();
        for (long seq = 0; seq < 3; seq++) {
            sentAndAccepted(producers, p, seq);
            consumers.received(DeliveryCheck.messageId(p, seq), true, 0);
        }
        // Message 1 again, after a failure cut its first delivery off.
        consumers.received(DeliveryCheck.messageId(p, 1), false, 1);

        JsonNode sent = line(producers);
        JsonNode got = line(consumers);
        assertEquals(4, got.get("received").asLong());
        assertEquals(3, got.get("firstReceived").asLong());
        assertEquals(sent.get("acceptedHash").asText(), got.get("firstReceivedHash").asText());
        assertEquals(0, got.get("uncountedRepeats").asLong());
    }

    /**
     * Tests that a repeat, a delivery not marked first-acquirer, counts as uncounted when its
     * delivery-count is 0, and not when it has one.
     */
    @Test
    public void aRepeatWithDeliveryCountZeroIsUncounted() throws Exception {
        DeliveryCheck consumers = new DeliveryCheck();
        UUID id = DeliveryCheck.messageId(consumers.newProducerId(), 0);
        consumers.received(id, true, 0);
        consumers.received(id, false, 0);
        consumers.received(id, false, 2);

        JsonNode got = line(consumers);
        assertEquals(3, got.get("received").asLong());
        assertEquals(1, got.get("firstReceived").asLong());
        assertEquals(1, got.get("uncountedRepeats").asLong());
    }

    /** Tests that no two producers share an id, on one worker or on two. */
    @Test
    public void producerIdsAreDistinct() {
        DeliveryCheck one = new DeliveryCheck();
        DeliveryCheck other = new DeliveryCheck();
        long first = one.newProducerId();
        assertNotEquals(first, one.newProducerId());
        assertNotEquals(first, other.newProducerId());
    }

    @Test
    public void theLineCarriesTheDrain() throws Exception {
        JsonNode l = JSON.readTree(new DeliveryCheck().line("cut-off", 60000));
        assertEquals("cut-off", l.get("drain").asText());
        assertEquals(60000, l.get("drainMs").asLong());
        assertEquals("0000000000000000", l.get("acceptedHash").asText());
    }
}
