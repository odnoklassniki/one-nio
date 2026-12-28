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

import one.nio.serial.SerializedWrapper;

/**
 * Observes RPC calls and parse errors on one server. Different calls may notify a listener
 * concurrently. Callbacks run synchronously and may hold the session monitor. They should return
 * promptly and avoid blocking operations, including server lifecycle operations and reset.
 * Callbacks can read {@link RpcServer#rpcMetrics() built-in RPC metrics} directly. Read server
 * queue statistics separately because their collection can wait on other sessions.
 * The server isolates callback failures and logs a rate-limited warning per phase.
 * {@link VirtualMachineError} and {@link ThreadDeath} propagate.
 * <p>
 * The server closes its {@link AutoCloseable} SPI listeners on shutdown. Provide a separate
 * instance per server. Completion callbacks can run during or after {@code close()}, as can
 * start and parse error callbacks if shutdown is interrupted. Guard against recreating resources
 * after closure. Listeners passed to the constructor or {@link RpcServerListeners#add(RpcServerListener)}
 * remain owned by the caller.
 *
 * @see RpcServer#rpcListeners()
 */
@FunctionalInterface
public interface RpcServerListener {
    /**
     * Describes how a parsed RPC call was handled. For {@link Outcome#REJECTED}, this defaults
     * to the requested kind, or {@link #UNARY} if unknown. A custom rejection hook can report
     * another kind through {@link RpcSession.RpcCallContext#complete(CallKind, Outcome)}.
     */
    enum CallKind {
        UNARY, STREAM
    }

    /**
     * Describes the outcome observed for a parsed RPC call.
     */
    enum Outcome {
        /**
         * A normal response was handed off, a stream completed successfully, or a custom
         * transport explicitly reported success.
         * An {@link Error} handed off as response data is a normal value to {@link RpcClient}.
         * A successfully handed-off {@link SerializedWrapper} also counts as a normal response.
         * Its contents can decode to an exception on the client, but the server does not
         * deserialize the wrapper to classify the outcome.
         */
        SUCCESS,

        /**
         * Dispatch, invocation, response handling or streaming failed.
         * An {@link Exception} handed off as the standard RPC response also counts as a failure,
         * including an exception sent as a serialization fallback. A worker-pool rejection
         * takes precedence and reports {@link #REJECTED}.
         */
        FAILURE,

        /**
         * The worker pool rejected the call before invocation, including when the rejection
         * exception was sent as the standard RPC response.
         */
        REJECTED,

        /**
         * The eventual RPC result is unknown. When a custom transport reports this outcome
         * explicitly, the observed duration ends at that report. Otherwise this outcome is
         * recorded when an invocation returns without deferring completion or reporting an
         * outcome, or when a deferred completion action returns without reporting an outcome.
         * In these cases the observed duration ends at the return. Any later duration is unknown.
         */
        UNKNOWN
    }

    /**
     * Identifies where the server failed to parse an incoming request.
     */
    enum ParseStage {
        FRAME, HTTP_HEADER, DESERIALIZATION
    }

    /**
     * Starts observing an application call on its selector thread, after parsing and before worker
     * selection or waiting for a worker. The built-in {@link RpcClient} serializer exchange uses
     * {@link RemoteCall} requests for {@link one.nio.serial.Repository#provide} and
     * {@link one.nio.serial.Repository#request}. These control requests do not start calls.
     * Transports using their own request types need separate filtering.
     *
     * @param event the call at start, with its known operation and requested kind
     * @return a listener for this call's completion, or null to skip its completion callback
     */
    CallListener onCallStarted(RpcCallEvent event);

    /**
     * Reports a request parse failure on its selector thread. A parse failure has no call start
     * or completion callbacks. A failed read with an invalid HTTP body range is reported as
     * {@link ParseStage#HTTP_HEADER}.
     * Incomplete reads, other socket read errors, and
     * {@link one.nio.serial.SerializerNotFoundException} during deserialization are outside this callback.
     * <p>
     * The default implementation ignores the parse error.
     *
     * @param server server handling the request
     * @param stage  stage at which parsing failed
     */
    default void onParseError(RpcServer<?> server, ParseStage stage) {
    }

    /**
     * Receives the terminal event for the call that returned this listener from
     * {@link RpcServerListener#onCallStarted(RpcCallEvent)}.
     */
    @FunctionalInterface
    interface CallListener {
        /**
         * Reports completion once after unary response handoff, terminal failure, stream
         * termination, explicit completion, or a return with {@link Outcome#UNKNOWN}.
         * The callback runs on the selector, worker or application thread that records the
         * outcome. The event contains the final operation, kind, outcome and observed duration.
         * Worker pool rejections report {@link Outcome#REJECTED}, even when sent as an exception.
         * A captured callback can run during or after SPI provider closure, for example when
         * a deferred call completes on an application thread after the server stops.
         *
         * @param event the completed call
         */
        void onCallCompleted(RpcCallEvent event);
    }
}
