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
 * Decides which connection each new link goes on: a connection fills to {@code
 * linksPerConnection} links before the next one opens, and each new connection goes to the next
 * endpoint, round robin.
 */
final class LinkPlacer {
    private final int endpoints;
    private final int linksPerConnection;
    private int placed;

    LinkPlacer(int endpoints, int linksPerConnection) {
        if (endpoints < 1 || linksPerConnection < 1) {
            throw new IllegalArgumentException(
                    "need at least one endpoint and one link per connection, got "
                            + endpoints
                            + " and "
                            + linksPerConnection);
        }
        this.endpoints = endpoints;
        this.linksPerConnection = linksPerConnection;
    }

    synchronized Slot next() {
        int connection = placed / linksPerConnection;
        boolean opensConnection = placed % linksPerConnection == 0;
        placed++;
        return new Slot(connection % endpoints, connection, opensConnection);
    }

    static final class Slot {
        /** Index into the endpoint list. */
        final int endpoint;
        /** Ordinal of the connection within the pool. */
        final int connection;
        /** Whether this link is the connection's first, so the connection has to be opened. */
        final boolean opensConnection;

        Slot(int endpoint, int connection, boolean opensConnection) {
            this.endpoint = endpoint;
            this.connection = connection;
            this.opensConnection = opensConnection;
        }
    }
}
