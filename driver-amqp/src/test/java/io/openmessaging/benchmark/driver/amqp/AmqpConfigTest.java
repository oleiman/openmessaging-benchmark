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
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AmqpConfigTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static final String ENDPOINTS =
            "amqpEndpoints: ['10.0.0.1:5672', '10.0.0.2:5672']\n"
                    + "adminEndpoints: ['http://10.0.0.1:9644', 'http://10.0.0.2:9644']\n";

    private AmqpConfig read(String yaml) throws IOException {
        File f = tmp.newFile();
        Files.write(f.toPath(), yaml.getBytes(StandardCharsets.UTF_8));
        return AmqpConfig.read(f);
    }

    private void assertRejected(String yaml, String... fragments) throws IOException {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> read(yaml));
        for (String s : fragments) {
            assertTrue("message '" + e.getMessage() + "' lacks " + s, e.getMessage().contains(s));
        }
    }

    @Test
    public void readsEverySetting() throws IOException {
        AmqpConfig c =
                read(
                        ENDPOINTS
                                + "topicNamePrefix: q\n"
                                + "linksPerConnection: 8\n"
                                + "producerWindow: 4\n"
                                + "producerBufferBytes: 1000\n"
                                + "consumerCredit: 5\n"
                                + "declareConcurrency: 3\n"
                                + "closeTimeoutMs: 7000\n"
                                + "drainIdleMs: 250\n"
                                + "drainTimeoutMs: 9000\n");
        assertEquals(Arrays.asList("10.0.0.1:5672", "10.0.0.2:5672"), c.amqpEndpoints);
        assertEquals(
                Arrays.asList("http://10.0.0.1:9644", "http://10.0.0.2:9644"), c.adminEndpoints);
        assertEquals("q", c.topicNamePrefix);
        assertEquals(8, c.linksPerConnection);
        assertEquals(4, c.producerWindow);
        assertEquals(1000, c.producerBufferBytes);
        assertEquals(5, c.consumerCredit);
        assertEquals(3, c.declareConcurrency);
        assertEquals(7000, c.closeTimeoutMs);
        assertEquals(250, c.drainIdleMs);
        assertEquals(9000, c.drainTimeoutMs);
    }

    @Test
    public void defaultsApply() throws IOException {
        AmqpConfig c = read(ENDPOINTS);
        assertEquals("queue", c.topicNamePrefix);
        assertEquals(64, c.linksPerConnection);
        assertEquals(16, c.producerWindow);
        assertEquals(32, c.consumerCredit);
        assertEquals(16, c.declareConcurrency);
        assertEquals(60000, c.closeTimeoutMs);
        assertEquals(5000, c.drainIdleMs);
        assertEquals(60000, c.drainTimeoutMs);
    }

    @Test
    public void ignoresUnknownKeys() throws IOException {
        read("name: AMQP\ndriverClass: x.Y\n" + ENDPOINTS);
    }

    @Test
    public void effectiveBufferDefaultsToAnEighthOfTheHeap() throws IOException {
        assertEquals(Runtime.getRuntime().maxMemory() / 8, read(ENDPOINTS).effectiveProducerBufferBytes());
        assertEquals(
                1000, read(ENDPOINTS + "producerBufferBytes: 1000\n").effectiveProducerBufferBytes());
    }

    @Test
    public void rejectsOutOfRangeSettings() throws IOException {
        assertRejected(ENDPOINTS + "producerWindow: 1025\n", "producerWindow", "1024");
        assertRejected(ENDPOINTS + "consumerCredit: 2049\n", "consumerCredit", "2048");
        assertRejected(ENDPOINTS + "linksPerConnection: 65\n", "linksPerConnection", "64");
        for (String s :
                new String[] {
                    "producerWindow: 0",
                    "consumerCredit: 0",
                    "linksPerConnection: 0",
                    "declareConcurrency: 0",
                    "closeTimeoutMs: 0",
                    "drainIdleMs: 0",
                    "drainTimeoutMs: -1",
                    "producerBufferBytes: -1"
                }) {
            assertRejected(ENDPOINTS + s + "\n", s.substring(0, s.indexOf(':')));
        }
        // A drain that gives up before its consumers could go quiet would cut off every run.
        assertRejected(
                ENDPOINTS + "drainIdleMs: 5000\ndrainTimeoutMs: 4999\n",
                "drainTimeoutMs",
                "drainIdleMs");
        read(ENDPOINTS + "drainIdleMs: 5000\ndrainTimeoutMs: 0\n");
        read(ENDPOINTS + "drainIdleMs: 5000\ndrainTimeoutMs: 5000\n");
    }

    @Test
    public void rejectsMissingOrEmptyEndpoints() throws IOException {
        String admin = "adminEndpoints: ['http://a:9644']\n";
        String amqp = "amqpEndpoints: ['a:5672']\n";
        assertRejected("amqpEndpoints: []\n" + admin, "amqpEndpoints");
        assertRejected(amqp + "adminEndpoints: []\n", "adminEndpoints");
        assertRejected(admin, "amqpEndpoints");
        assertRejected(amqp, "adminEndpoints");
    }
}
