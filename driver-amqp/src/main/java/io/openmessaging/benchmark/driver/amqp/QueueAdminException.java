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

/** A queue admin call that the broker refused, or that never reached it. */
public final class QueueAdminException extends RuntimeException {
    private final int status;
    private final String code;
    private final String endpoint;

    /**
     * @param status the HTTP status, or 0 when the endpoint couldn't be reached
     * @param code the broker's error code, or "unreachable"
     */
    public QueueAdminException(
            String rpc, String queue, String endpoint, int status, String code, String message) {
        super(
                rpc
                        + " "
                        + queue
                        + " at "
                        + endpoint
                        + ": "
                        + (status == 0
                                ? ("timeout".equals(code) ? "" : code + ": ")
                                : "HTTP " + status + " " + code + ": ")
                        + message);
        this.endpoint = endpoint;
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String endpoint() {
        return endpoint;
    }

    public String code() {
        return code;
    }
}
