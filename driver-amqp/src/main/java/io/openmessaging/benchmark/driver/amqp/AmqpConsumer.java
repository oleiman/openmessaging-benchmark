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

import io.openmessaging.benchmark.driver.BenchmarkConsumer;
import io.openmessaging.benchmark.driver.ConsumerCallback;
import io.vertx.core.Context;
import io.vertx.proton.ProtonMessageHandler;
import io.vertx.proton.ProtonReceiver;
import java.util.concurrent.CompletableFuture;
import org.apache.qpid.proton.amqp.Binary;
import org.apache.qpid.proton.amqp.messaging.Accepted;
import org.apache.qpid.proton.amqp.messaging.Data;
import org.apache.qpid.proton.amqp.messaging.Section;
import org.apache.qpid.proton.message.Message;

/**
 * An OMB consumer on one receiver link. The receiver keeps its credit through prefetch and never
 * drains.
 *
 * <p>The work is in {@link #handler}, which {@link ConnectionPool#attachReceiver} installs when it
 * attaches the link: deliveries can arrive before the caller holds the link, so the handler can't
 * depend on a consumer.
 */
public final class AmqpConsumer implements BenchmarkConsumer {
    private final AttachedLink<ProtonReceiver> link;
    private final Context context;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    // Touched only on the context.
    private boolean closing;

    AmqpConsumer(AttachedLink<ProtonReceiver> link) {
        this.link = link;
        this.context = link.context();
        // This may not be the context's thread, and a stage on a completed future runs on the
        // thread that adds it: so watch the link from its context.
        context.runOnContext(v -> link.closed().whenComplete((reason, t) -> closed.complete(null)));
    }

    /**
     * The handler for a receiver's deliveries. For each, it gives the Data body and the creation
     * time to {@code callback.messageReceived}. A delivery with no creation time, or with a body
     * that isn't a Data section, goes to {@code callback.error()} instead. Either way it then
     * accepts and settles the delivery, before it returns: vertx-proton gives the credit back as
     * the handler returns, so settling later would let unsettled deliveries outgrow the credit.
     */
    static ProtonMessageHandler handler(ConsumerCallback callback) {
        return (delivery, message) -> {
            try {
                deliver(callback, message);
            } catch (RuntimeException e) {
                // A throwing callback must not leave the delivery unsettled.
                try {
                    callback.error();
                } catch (RuntimeException ignored) {
                    // Nothing more to do with it.
                }
            } finally {
                delivery.disposition(Accepted.getInstance(), true);
            }
        };
    }

    private static void deliver(ConsumerCallback callback, Message message) {
        long creationTime = message.getCreationTime();
        Section body = message.getBody();
        if (creationTime == 0 || !(body instanceof Data)) {
            callback.error();
            return;
        }
        Binary value = ((Data) body).getValue();
        if (value == null) {
            callback.error();
            return;
        }
        byte[] payload = new byte[value.getLength()];
        System.arraycopy(value.getArray(), value.getArrayOffset(), payload, 0, payload.length);
        callback.messageReceived(payload, creationTime);
    }

    /** Starts the link's detach and returns. {@link #closed()} completes once the link is gone. */
    @Override
    public void close() {
        context.runOnContext(
                v -> {
                    if (!closing && !closed.isDone()) {
                        closing = true;
                        // Not detach(): that leaves the link active on this side, and the pool
                        // would take the broker's answer for a detach the broker started.
                        link.link().close();
                    }
                });
    }

    /** Completes when the link's {@link AttachedLink#closed()} does. */
    CompletableFuture<Void> closed() {
        return closed;
    }
}
