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

import static io.openmessaging.benchmark.driver.amqp.BrokerLimits.receiverLinksPerConnection;
import static io.openmessaging.benchmark.driver.amqp.BrokerLimits.senderLinksPerConnection;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class BrokerLimitsTest {
    private static AmqpConfig cfg(int links, int window, int credit) {
        AmqpConfig c = new AmqpConfig();
        c.linksPerConnection = links;
        c.producerWindow = window;
        c.consumerCredit = credit;
        return c;
    }

    @Test
    public void linksAreCappedByTheirSharedBudget() {
        assertEquals(64, senderLinksPerConnection(cfg(64, 16, 32)));
        assertEquals(64, receiverLinksPerConnection(cfg(64, 16, 32)));
        assertEquals(16, senderLinksPerConnection(cfg(64, 64, 32)));
        assertEquals(10, senderLinksPerConnection(cfg(64, 100, 32)));
        assertEquals(20, receiverLinksPerConnection(cfg(64, 16, 100)));
        assertEquals(8, senderLinksPerConnection(cfg(8, 16, 32)));
        assertEquals(1, senderLinksPerConnection(cfg(64, 1024, 32)));
    }
}
