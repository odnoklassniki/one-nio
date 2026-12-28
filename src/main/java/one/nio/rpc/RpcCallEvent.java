/*
 * Copyright 2025 VK
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package one.nio.rpc;

import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.Outcome;

/**
 * Read-only view of a server RPC call. The view is valid only within the start or completion
 * callback to which it is passed. Copy any values needed after the callback, rather than retaining
 * the view. The same view is used throughout a call and its operation and kind can change
 * between start and completion.
 */
public interface RpcCallEvent {
    /**
     * Returns the server handling this call.
     *
     * @return the server
     */
    RpcServer<?> server();

    /**
     * Returns the registered operation identity.
     *
     * @return the operation, or null if it has not been resolved
     */
    RpcOperation operation();

    /**
     * Returns the requested kind at start and the observed kind at completion. A rejection
     * reports the requested kind unless a custom rejection hook explicitly reports another kind.
     * Calls with an unknown kind are initially reported as unary.
     *
     * @return the call kind
     */
    CallKind kind();

    /**
     * Returns the observed outcome.
     *
     * @return the outcome, or null in a start callback
     */
    Outcome outcome();

    /**
     * Returns the duration from the end of start callbacks through response handoff, terminal
     * failure, stream termination or explicit completion. For {@link Outcome#UNKNOWN} without an
     * explicit completion, it ends when the invocation or deferred completion action returns.
     * The duration includes worker wait and any deferred interval up to that point. It excludes
     * unary response delivery after handoff and is sampled once before any completion callbacks run.
     *
     * @return the duration in nanoseconds, or zero in a start callback
     */
    long elapsedNanos();
}
