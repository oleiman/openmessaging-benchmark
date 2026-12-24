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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.File;
import java.io.IOException;
import java.util.List;

public class AmqpConfig {
    /** "host:port", one per broker. */
    public List<String> amqpEndpoints;
    /** "http://host:port", one per broker. */
    public List<String> adminEndpoints;

    public String topicNamePrefix = "queue";
    public int linksPerConnection = BrokerLimits.MAX_LINKS_PER_CONNECTION;
    public int producerWindow = 16;
    /**
     * The room, in bytes, for messages waiting to go out. A message takes its encoded size plus 512
     * bytes for the objects that hold it ({@code AmqpProducer.QUEUED_OVERHEAD_BYTES}), so even an
     * empty payload takes room. 0 means a heap-derived default, see {@link
     * #effectiveProducerBufferBytes()}.
     */
    public long producerBufferBytes = 0;

    public int consumerCredit = 32;
    public int declareConcurrency = 16;
    public long closeTimeoutMs = 60_000;
    /**
     * How long a worker's consumers must go without a delivery, at the first consumer close, before
     * they detach: long enough to tell an empty queue from a slow one. See {@link Drain}.
     */
    public long drainIdleMs = 5_000;
    /**
     * The most the first consumer close on a worker waits for its consumers to go quiet, on top of
     * {@link #closeTimeoutMs}: 0, which turns the drain off, or at least {@link #drainIdleMs}. The
     * two must leave OMB's stop-all inside its 300 s request timeout.
     */
    public long drainTimeoutMs = 60_000;

    private static final ObjectMapper mapper =
            new ObjectMapper(new YAMLFactory())
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public static AmqpConfig read(File file) throws IOException {
        AmqpConfig c = mapper.readValue(file, AmqpConfig.class);
        c.validate();
        return c;
    }

    public void validate() {
        requireNonEmpty("amqpEndpoints", amqpEndpoints);
        requireNonEmpty("adminEndpoints", adminEndpoints);
        requireRange(
                "producerWindow", producerWindow, BrokerLimits.MAX_HELD_TRANSFERS_PER_CONNECTION);
        requireRange(
                "consumerCredit", consumerCredit, BrokerLimits.MAX_UNSETTLED_PER_CONSUMER_CONNECTION);
        requireRange("linksPerConnection", linksPerConnection, BrokerLimits.MAX_LINKS_PER_CONNECTION);
        if (declareConcurrency < 1) {
            throw new IllegalArgumentException("declareConcurrency must be at least 1");
        }
        if (closeTimeoutMs < 1) {
            throw new IllegalArgumentException("closeTimeoutMs must be at least 1");
        }
        if (drainIdleMs < 1) {
            throw new IllegalArgumentException("drainIdleMs must be at least 1");
        }
        if (drainTimeoutMs < 0) {
            throw new IllegalArgumentException("drainTimeoutMs must not be negative");
        }
        if (drainTimeoutMs > 0 && drainTimeoutMs < drainIdleMs) {
            throw new IllegalArgumentException(
                    "drainTimeoutMs must be 0, to turn the drain off, or at least drainIdleMs ("
                            + drainIdleMs
                            + " ms): a shorter one cuts off every drain before the consumers can"
                            + " go quiet");
        }
        if (producerBufferBytes < 0) {
            throw new IllegalArgumentException("producerBufferBytes must not be negative");
        }
    }

    public long effectiveProducerBufferBytes() {
        return producerBufferBytes > 0 ? producerBufferBytes : Runtime.getRuntime().maxMemory() / 8;
    }

    private static void requireNonEmpty(String name, List<String> v) {
        if (v == null || v.isEmpty()) {
            throw new IllegalArgumentException(name + " must list at least one endpoint");
        }
    }

    private static void requireRange(String name, int v, int max) {
        if (v < 1 || v > max) {
            throw new IllegalArgumentException(name + " must be between 1 and " + max + ", got " + v);
        }
    }
}
