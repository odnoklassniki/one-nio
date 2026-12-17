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

import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.RpcServerListener.ParseStage;

/**
 * Provides read-only access to RPC completion counts and total durations by call kind and
 * outcome across operations, and parse error counts by stage. Each RPC server registers its
 * own collector by default. Counts and sums are cumulative for the lifetime of the server.
 * {@link one.nio.server.Server#reset()} resets the server's legacy counters independently
 * of these metrics.
 * <p>
 * Recorded durations follow {@link RpcCallEvent#elapsedNanos()}, and completions are grouped
 * by the observed {@link Outcome}.
 * <p>
 * Reads and updates can run concurrently. Separate reads can reflect different points in time.
 * Call kinds, outcomes and parse stages must be non-null.
 */
public final class InMemoryRpcServerMetrics implements RpcServerMetricsMXBean {
    private static final int CALL_KIND_COUNT = CallKind.values().length;
    private static final int OUTCOME_COUNT = Outcome.values().length;
    private static final int PARSE_STAGE_COUNT = ParseStage.values().length;

    private final Completion[][] completions = new Completion[CALL_KIND_COUNT][OUTCOME_COUNT];
    private final LongAdder[] parseErrors = new LongAdder[PARSE_STAGE_COUNT];
    private final RpcServerListener listener = new Listener();

    InMemoryRpcServerMetrics() {
        for (Completion[] byOutcome : completions) {
            for (int i = 0; i < byOutcome.length; i++) {
                byOutcome[i] = new Completion();
            }
        }

        for (int i = 0; i < parseErrors.length; i++) {
            parseErrors[i] = new LongAdder();
        }
    }

    RpcServerListener listener() {
        return listener;
    }

    /**
     * Reads the completion count for the given call kind and outcome.
     *
     * @param kind    kind of call
     * @param outcome observed outcome
     * @return the current count, or zero if no such calls have completed
     */
    public long getCompletedCalls(CallKind kind, Outcome outcome) {
        return completions[kind.ordinal()][outcome.ordinal()].count.sum();
    }

    /**
     * Reads the sum of recorded durations for the given call kind and outcome.
     *
     * @param kind    kind of call
     * @param outcome observed outcome
     * @return the accumulated duration in seconds, or zero if no such calls have completed
     */
    public double getTotalDurationSeconds(CallKind kind, Outcome outcome) {
        return completions[kind.ordinal()][outcome.ordinal()].seconds.sum();
    }

    /**
     * Reads the parse error count for the given stage.
     *
     * @param stage stage at which parsing failed
     * @return the current count, or zero if no errors have been recorded at this stage
     */
    public long getParseErrors(ParseStage stage) {
        return parseErrors[stage.ordinal()].sum();
    }

    @Override
    public long getCompletedCalls() {
        long count = 0;
        for (Completion[] byOutcome : completions) {
            for (Completion completion : byOutcome) {
                count += completion.count.sum();
            }
        }
        return count;
    }

    @Override
    public long getFailedCalls() {
        return sumCompletedCalls(Outcome.FAILURE);
    }

    @Override
    public long getRejectedCalls() {
        return sumCompletedCalls(Outcome.REJECTED);
    }

    @Override
    public long getUnknownCalls() {
        return sumCompletedCalls(Outcome.UNKNOWN);
    }

    @Override
    public double getTotalDurationSeconds() {
        double seconds = 0;
        for (Completion[] byOutcome : completions) {
            for (Completion completion : byOutcome) {
                seconds += completion.seconds.sum();
            }
        }
        return seconds;
    }

    @Override
    public long getParseErrors() {
        long count = 0;
        for (LongAdder parseError : parseErrors) {
            count += parseError.sum();
        }
        return count;
    }

    private long sumCompletedCalls(Outcome outcome) {
        long count = 0;
        int index = outcome.ordinal();
        for (Completion[] byOutcome : completions) {
            count += byOutcome[index].count.sum();
        }
        return count;
    }

    private final class Listener implements RpcServerListener, CallListener {
        @Override
        public CallListener onCallStarted(RpcCallEvent event) {
            return this;
        }

        @Override
        public void onCallCompleted(RpcCallEvent event) {
            Completion completion = completions[event.kind().ordinal()][event.outcome().ordinal()];
            completion.seconds.add(event.elapsedNanos() * 1e-9);
            completion.count.increment();
        }

        @Override
        public void onParseError(RpcServer<?> server, ParseStage stage) {
            parseErrors[stage.ordinal()].increment();
        }
    }

    private static final class Completion {
        private final LongAdder count = new LongAdder();
        // A long in nanoseconds can overflow when summing many concurrent calls.
        private final DoubleAdder seconds = new DoubleAdder();
    }
}
