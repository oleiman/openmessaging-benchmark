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
 * The broker answered an attach without the terminus asked for, and detached the link with an
 * error, such as amqp:not-found for a queue that doesn't exist.
 */
public final class AttachRefusedException extends RuntimeException {

    /**
     * @param condition the broker's error condition, or null if it gave none
     * @param description the broker's description of the error, or null if it gave none
     */
    public AttachRefusedException(String address, String condition, String description) {
        super(
                "attach to "
                        + address
                        + " refused: "
                        + (condition == null ? "no error condition" : condition)
                        + (description == null ? "" : ": " + description));
    }
}
