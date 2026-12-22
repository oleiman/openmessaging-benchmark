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
 * The credit the brokers granted the sender links, for the driver's log at the end of the attach
 * phase. A link below the window can't keep the window it was asked for, which shows a broker
 * whose limits differ from those {@link BrokerLimits} assumes.
 */
final class CreditReport {
    private CreditReport() {}

    /** Like {@code sender links: 4; granted credit min 8, max 100; 1 below the window of 16}. */
    static String summarize(int[] credits, int window) {
        if (credits.length == 0) {
            return "sender links: 0";
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        int below = 0;
        for (int c : credits) {
            min = Math.min(min, c);
            max = Math.max(max, c);
            if (c < window) {
                below++;
            }
        }
        return "sender links: "
                + credits.length
                + "; granted credit min "
                + min
                + ", max "
                + max
                + "; "
                + below
                + " below the window of "
                + window;
    }
}
