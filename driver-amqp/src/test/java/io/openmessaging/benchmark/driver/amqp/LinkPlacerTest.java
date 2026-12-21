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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class LinkPlacerTest {

    /** The next {@code n} slots, as (endpoint,connection,T|F) with T when the slot opens one. */
    private static List<String> slots(LinkPlacer placer, int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            LinkPlacer.Slot s = placer.next();
            out.add(
                    "("
                            + s.endpoint
                            + ","
                            + s.connection
                            + ","
                            + (s.opensConnection ? "T" : "F")
                            + ")");
        }
        return out;
    }

    @Test
    public void fillsThenRotatesEndpoints() {
        assertEquals(
                Arrays.asList(
                        "(0,0,T)", "(0,0,F)", "(1,1,T)", "(1,1,F)", "(2,2,T)", "(2,2,F)",
                        "(0,3,T)"),
                slots(new LinkPlacer(3, 2), 7));
    }

    @Test
    public void oneLinkPerConnection() {
        assertEquals(
                Arrays.asList("(0,0,T)", "(1,1,T)", "(2,2,T)", "(0,3,T)", "(1,4,T)"),
                slots(new LinkPlacer(3, 1), 5));
    }
}
