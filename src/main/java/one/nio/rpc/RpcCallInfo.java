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

import java.util.Objects;

import one.nio.rpc.RpcServerListener.CallKind;

/**
 * Identifies the operation and kind of a parsed request before dispatch.
 * A transport can reuse an instance for each call to one registered operation.
 *
 * @see RpcSession#classifyRequest(Object, Object)
 */
public final class RpcCallInfo {
    /**
     * Classifies a request whose operation and kind are not yet known.
     */
    public static final RpcCallInfo UNKNOWN = new RpcCallInfo(null, CallKind.UNARY);

    final RpcOperation operation;
    final CallKind kind;

    /**
     * Creates a classification for an observed call.
     *
     * @param operation registered operation, or null if unknown
     * @param kind      requested kind, or {@link CallKind#UNARY} if unknown
     * @throws NullPointerException if the kind is null
     */
    public RpcCallInfo(RpcOperation operation, CallKind kind) {
        this.operation = operation;
        this.kind = Objects.requireNonNull(kind, "kind");
    }
}
