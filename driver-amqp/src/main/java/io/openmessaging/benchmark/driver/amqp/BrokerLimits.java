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

/** Limits of the Redpanda queues POC's AMQP 1.0 server, which the driver sizes itself to. */
public final class BrokerLimits {
    public static final int MAX_LINKS_PER_CONNECTION = 64;
    public static final int MAX_HELD_TRANSFERS_PER_CONNECTION = 1024;
    public static final int MAX_UNSETTLED_PER_CONSUMER_CONNECTION = 2048;
    public static final int MAX_FRAME_SIZE = 65536;
    public static final int MAX_MESSAGE_BYTES = 65024;

    private BrokerLimits() {}

    /** Sender links per connection: the held-transfer budget is split evenly over them. */
    public static int senderLinksPerConnection(AmqpConfig c) {
        return Math.min(c.linksPerConnection, MAX_HELD_TRANSFERS_PER_CONNECTION / c.producerWindow);
    }

    /** Receiver links per connection: the unsettled budget is split evenly over them. */
    public static int receiverLinksPerConnection(AmqpConfig c) {
        return Math.min(
                c.linksPerConnection, MAX_UNSETTLED_PER_CONSUMER_CONNECTION / c.consumerCredit);
    }
}
