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

import one.nio.rpc.RpcServerListener.Outcome;

/**
 * Read-only JMX view of one RPC server's built-in metrics, aggregated across call kinds.
 * Values start at zero and accumulate over the server's lifetime. They remain available
 * while the server runs with collection disabled. Reads can run concurrently with updates
 * and do not provide a consistent snapshot across attributes.
 *
 * @see RpcServer#rpcMetrics()
 */
public interface RpcServerMetricsMXBean {
    /**
     * Reads the completion count across all observed outcomes.
     *
     * @return the number of recorded completions
     */
    long getCompletedCalls();

    /**
     * Reads the count of completions with {@link Outcome#FAILURE}.
     *
     * @return the number of recorded failures
     */
    long getFailedCalls();

    /**
     * Reads the count of completions with {@link Outcome#REJECTED}.
     *
     * @return the number of recorded rejections
     */
    long getRejectedCalls();

    /**
     * Reads the count of completions with {@link Outcome#UNKNOWN}.
     *
     * @return the number of recorded completions without a known outcome
     */
    long getUnknownCalls();

    /**
     * Reads the sum of observed durations across all completions. Each duration follows
     * the timing contract of {@link RpcCallEvent#elapsedNanos()}.
     *
     * @return the total duration in seconds
     */
    double getTotalDurationSeconds();

    /**
     * Reads the parse error count across all parse stages.
     *
     * @return the number of recorded parse errors
     */
    long getParseErrors();
}
