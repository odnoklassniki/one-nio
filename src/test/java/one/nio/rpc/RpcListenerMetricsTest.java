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

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.RpcServerListener.ParseStage;
import one.nio.rpc.RpcServerListeners.FailurePhase;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Checks listener callbacks, concurrent calls and failure isolation.
 */
public class RpcListenerMetricsTest extends RpcMetricsTestSupport {
    /**
     * Gives later listeners the same duration even while the first completion callback is blocked.
     */
    @Test
    public void sharesDurationAcrossCompletionCallbacks() throws Exception {
        CountDownLatch releaseFirst = new CountDownLatch(1);
        BlockingQueue<Completion> firstCompletions = new LinkedBlockingQueue<>();
        BlockingQueue<Completion> secondCompletions = new LinkedBlockingQueue<>();
        RpcServerListener first = started -> completed -> {
            firstCompletions.add(new Completion(completed));
            try {
                await(releaseFirst);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        TestRpcServer<TestService> server = new TestRpcServer<>(config(0, 0), new TestService(), first);
        server.rpcListeners().add(started -> completed -> secondCompletions.add(new Completion(completed)));
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("echo", String.class, "ok"));
            Completion firstCompletion = nextCompletion(firstCompletions, CallKind.UNARY, Outcome.SUCCESS);
            assertEquals("ok", client.readResponse());
            assertNull(secondCompletions.poll());

            releaseFirst.countDown();
            Completion secondCompletion = nextCompletion(secondCompletions, CallKind.UNARY, Outcome.SUCCESS);
            assertEquals(ECHO, firstCompletion.operation);
            assertEquals(ECHO, secondCompletion.operation);
            assertEquals(firstCompletion.elapsedNanos, secondCompletion.elapsedNanos);
            assertEquals(firstCompletion.elapsedNanos * 1e-9,
                         server.rpcMetrics().getTotalDurationSeconds(CallKind.UNARY, Outcome.SUCCESS), 0.0);
        } finally {
            releaseFirst.countDown();
            server.stop();
        }
        assertNull(firstCompletions.poll());
        assertNull(secondCompletions.poll());
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
    }

    /**
     * Lets the later request finish while the first worker still holds its call open.
     */
    @Test
    public void correlatesOverlappingCallsOnOneSession() throws Exception {
        BlockingQueue<ObservedCall> starts = new LinkedBlockingQueue<>();
        BlockingQueue<ParseStage> parseErrors = new LinkedBlockingQueue<>();
        RpcServerListener listener = new RpcServerListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                ObservedCall call = new ObservedCall(event.operation());
                starts.add(call);
                return call;
            }

            @Override
            public void onParseError(RpcServer<?> server, ParseStage stage) {
                parseErrors.add(stage);
            }
        };
        TestService service = new TestService();
        ServerConfig config = config(2, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, service, listener);
        ObservedCall first;
        ObservedCall second;
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("slowFailure"));
            await(service.entered);
            first = starts.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals(SLOW_FAILURE, first.operation);
            assertNull(first.completions.poll());

            client.send(call("echo", String.class, "second response"));
            second = starts.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(second);
            assertNotSame(first, second);
            assertEquals(ECHO, second.operation);
            assertEquals("second response", client.readResponse());
            assertEquals(ECHO, nextCompletion(second.completions, CallKind.UNARY, Outcome.SUCCESS).operation);
            assertNull(first.completions.poll());

            service.release.countDown();
            assertTrue(client.readResponse() instanceof IllegalStateException);
            assertEquals(SLOW_FAILURE, nextCompletion(first.completions, CallKind.UNARY, Outcome.FAILURE).operation);
        } finally {
            service.release.countDown();
            server.stop();
        }
        assertNull(first.completions.poll());
        assertNull(second.completions.poll());
        assertNull(starts.poll());
        assertNull(parseErrors.poll());
    }

    /**
     * Delivers events to later listeners when earlier listeners skip or fail a callback.
     */
    @Test
    public void isolatesCallbackFailuresAndContinuesReadingTheSession() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        RecordingListener listener = new RecordingListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                int started = starts.incrementAndGet();
                if (started == 1) {
                    throw new AssertionError("start callback failed");
                }
                if (started == 2) {
                    return null;
                }
                CallListener observer = super.onCallStarted(event);
                return completed -> {
                    observer.onCallCompleted(completed);
                    throw new AssertionError("completion callback failed");
                };
            }

            @Override
            public void onParseError(RpcServer<?> server, ParseStage stage) {
                super.onParseError(server, stage);
                throw new AssertionError("parse callback failed");
            }
        };
        ServerConfig config = config(0, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, new TestService(), listener);
        RecordingListener other = new RecordingListener();
        server.rpcListeners().add(other);
        server.start();
        try (Client client = new Client(server)) {
            client.out.writeInt(1);
            client.out.writeByte(0);
            assertTrue(client.readResponse() instanceof IndexOutOfBoundsException);
            listener.assertParseError(ParseStage.DESERIALIZATION);
            other.assertParseError(ParseStage.DESERIALIZATION);

            for (String reply : Arrays.asList("start failure", "skip completion")) {
                client.send(call("echo", String.class, reply));
                assertEquals(reply, client.readResponse());
                other.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
            }
            for (String reply : Arrays.asList("first", "second")) {
                client.send(call("echo", String.class, reply));
                assertEquals(reply, client.readResponse());
                listener.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
                other.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
            }
            client.send(call("throwException"));
            client.assertClosed();
            listener.assertCompletion(CallKind.UNARY, Outcome.FAILURE);
            other.assertCompletion(CallKind.UNARY, Outcome.FAILURE);
            listener.assertEmpty();
            other.assertEmpty();
            assertEquals(5, starts.get());
        } finally {
            server.stop();
        }
    }

    /**
     * Retains observers for an in-flight call while replacing the registrations for later calls.
     */
    @Test
    public void retainsStartedCallListenersAfterReplacingTheRegistry() throws Exception {
        RecordingListener original = new RecordingListener();
        RecordingListener replacement = new RecordingListener();
        TestService service = new TestService();
        AtomicInteger classifications = new AtomicInteger();
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config(2, 0), service, original) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected RpcCallInfo classifyRequest(Object request, Void meta) {
                        classifications.incrementAndGet();
                        return super.classifyRequest(request, meta);
                    }
                };
            }
        };
        InMemoryRpcServerMetrics metrics = server.rpcMetrics();
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("slowFailure"));
            await(service.entered);

            server.rpcListeners().setDefaultMetricsEnabled(false);
            server.rpcListeners().setDefaultMetricsEnabled(false);
            assertTrue(server.rpcListeners().remove(original));
            assertFalse(server.rpcListeners().remove(original));
            assertTrue(server.rpcListeners().isEmpty());
            server.rpcListeners().add(replacement);
            server.rpcListeners().add(replacement);
            client.send(call("echo", String.class, "second response"));
            assertEquals("second response", client.readResponse());
            replacement.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);

            service.release.countDown();
            assertTrue(client.readResponse() instanceof IllegalStateException);
            original.assertCompletion(SLOW_FAILURE, CallKind.UNARY, Outcome.FAILURE);

            server.rpcListeners().clear();
            assertTrue(server.rpcListeners().isEmpty());
            client.send(call("echo", String.class, "after clear"));
            assertEquals("after clear", client.readResponse());
            assertEquals(0, metrics.getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));

            server.rpcListeners().setDefaultMetricsEnabled(true);
            server.rpcListeners().setDefaultMetricsEnabled(true);
            assertFalse(server.rpcListeners().isEmpty());
            assertSame(metrics, server.rpcMetrics());
            server.rpcListeners().add(original);
            client.send(call("echo", String.class, "after re-enable"));
            assertEquals("after re-enable", client.readResponse());
            original.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
        } finally {
            service.release.countDown();
            server.stop();
        }
        original.assertEmpty();
        replacement.assertEmpty();
        assertEquals(3, classifications.get());
        assertEquals(1, metrics.getCompletedCalls(CallKind.UNARY, Outcome.FAILURE));
        assertEquals(1, metrics.getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
    }

    /**
     * Continues serving the connection when its observer classifier fails for one request.
     */
    @Test
    public void skipsObservationWhenClassificationFails() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        RecordingListener listener = new RecordingListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                starts.incrementAndGet();
                return super.onCallStarted(event);
            }
        };
        TestRpcServer<Object> server = new TestRpcServer<Object>(config(0, 0), null, listener) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected RpcCallInfo classifyRequest(Object request, Void meta) {
                        if ("classifier failure".equals(request)) {
                            throw new IllegalStateException("controlled classifier failure");
                        }
                        return new RpcCallInfo(ECHO, CallKind.UNARY);
                    }

                    @Override
                    protected void invoke(Object request, Void meta) throws IOException {
                        writeResponse(request);
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("classifier failure");
            assertEquals("classifier failure", client.readResponse());
            assertEquals(0, starts.get());
            listener.assertEmpty();
            assertEquals(0, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));

            client.send("next observed call");
            assertEquals("next observed call", client.readResponse());
            listener.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
        } finally {
            server.stop();
        }
        assertEquals(1, starts.get());
        listener.assertEmpty();
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
        assertEquals(2, server.getRequestsProcessed());
        assertEquals(0, server.getRequestsRejected());
    }

    /**
     * Admits an immediate warning per phase and server, then admits only one competing warning
     * when that phase's interval elapses.
     */
    @Test
    public void limitsObserverWarningsIndependentlyAndReopensAfterTheInterval() throws Exception {
        RpcServerListeners registry = new RpcServerListeners(Collections.emptyList());
        RpcServerListeners otherRegistry = new RpcServerListeners(Collections.emptyList());
        long start = -500;
        long interval = TimeUnit.SECONDS.toNanos(1);
        for (FailurePhase phase : FailurePhase.values()) {
            assertTrue(registry.tryAcquireWarning(phase, start));
            assertFalse(registry.tryAcquireWarning(phase, start + interval - 1));
        }
        assertTrue(otherRegistry.tryAcquireWarning(FailurePhase.CLASSIFICATION, start));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch compete = new CountDownLatch(1);
        try {
            List<Future<Boolean>> warnings = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                warnings.add(executor.submit(() -> {
                    ready.countDown();
                    await(compete);
                    return registry.tryAcquireWarning(FailurePhase.CLASSIFICATION, start + interval);
                }));
            }
            await(ready);
            compete.countDown();
            assertNotEquals(warnings.get(0).get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                            warnings.get(1).get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertFalse(registry.tryAcquireWarning(FailurePhase.CLASSIFICATION, start + 2 * interval - 1));
            assertTrue(registry.tryAcquireWarning(FailurePhase.CLASSIFICATION, start + 2 * interval));
        } finally {
            compete.countDown();
            executor.shutdownNow();
        }
    }

    /**
     * Excludes custom control messages and supplies a registered operation before call start.
     */
    @Test
    public void classifiesCustomRequestsBeforeObservation() throws Exception {
        RpcOperation early = new RpcOperation("Catalog", "Find", "(I)");
        BlockingQueue<RpcServer<?>> servers = new LinkedBlockingQueue<>();
        BlockingQueue<Completion> starts = new LinkedBlockingQueue<>();
        RecordingListener listener = new RecordingListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                servers.add(event.server());
                starts.add(new Completion(event));
                return super.onCallStarted(event);
            }
        };
        TestRpcServer<Object> server = new TestRpcServer<Object>(config(0, 0), null, listener) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected RpcCallInfo classifyRequest(Object request, Void meta) {
                        return "control".equals(request) ? null : new RpcCallInfo(early, CallKind.UNARY);
                    }

                    @Override
                    protected void invoke(Object request, Void meta) throws IOException {
                        writeResponse("control".equals(request) ? "negotiated" : request);
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("control");
            assertEquals("negotiated", client.readResponse());
            client.send("application");
            assertEquals("application", client.readResponse());
            Completion started = starts.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(started);
            assertEquals(early, started.operation);
            assertEquals(CallKind.UNARY, started.kind);
            assertNull(started.outcome);
            assertEquals(0, started.elapsedNanos);
            assertSame(server, servers.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            listener.assertCompletion(early, CallKind.UNARY, Outcome.SUCCESS);
            listener.assertEmpty();
            assertNull(starts.poll());
            assertNull(servers.poll());
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
        } finally {
            server.stop();
        }
    }

    private static final class ObservedCall implements CallListener {
        private final RpcOperation operation;
        private final BlockingQueue<Completion> completions = new LinkedBlockingQueue<>();

        ObservedCall(RpcOperation operation) {
            this.operation = operation;
        }

        @Override
        public void onCallCompleted(RpcCallEvent event) {
            completions.add(new Completion(event));
        }
    }
}
