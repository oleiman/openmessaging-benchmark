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

import io.vertx.core.Context;
import java.util.concurrent.CompletableFuture;

/**
 * A link that {@link ConnectionPool} attached, with the context to use it on and the news of its
 * end.
 *
 * <p>Touch the link only on {@link #context()}. Leave its close and detach handlers alone: the
 * pool's own complete {@link #closed()}. To close the link, call {@code link().close()} on the
 * context, and {@code closed()} completes once the broker answers.
 */
public final class AttachedLink<L> {
    private final L link;
    private final Context context;
    private final CompletableFuture<String> closed;

    AttachedLink(L link, Context context, CompletableFuture<String> closed) {
        this.link = link;
        this.context = context;
        this.closed = closed;
    }

    /** The attached proton link. Touch it only on {@link #context()}. */
    public L link() {
        return link;
    }

    /** The Vert.x context of the link's connection. */
    public Context context() {
        return context;
    }

    /**
     * Completes once, with the reason, when the link is gone. That happens on whichever comes
     * first:
     *
     * <ul>
     *   <li>The broker detaches the link. The reason is {@code <condition>: <description>} if the
     *       broker gave an error, else {@code detached by the broker}.
     *   <li>The broker answers the link's own close. The reason is {@code detached}, or the
     *       broker's error if its answer carries one.
     *   <li>The link's connection ends. The reason is {@code connection to <host:port> lost} for a
     *       dropped connection, or else why the connection ended.
     * </ul>
     *
     * <p>The pool records the end itself, so a link that ends before its caller gets this handle
     * has this future complete already. It completes on {@link #context()}, and never
     * exceptionally.
     */
    public CompletableFuture<String> closed() {
        return closed;
    }
}
