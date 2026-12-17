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
import java.io.NotSerializableException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import one.nio.net.ConnectionString;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Checks metrics for worker handoff, rejection and deferred responses.
 */
public class RpcAsyncMetricsTest extends RpcMetricsTestSupport {
    private static final RpcOperation SLOW_RESPONSE = operation("slowResponse", "()Ljava/lang/String;");

    /**
     * Saturates a one-worker server while pipelining a second request on the same connection.
     */
    @Test
    public void recordsRejectionWhileAnotherCallIsStillRunning() throws Exception {
        RecordingListener metrics = new RecordingListener();
        TestService service = new TestService();
        ServerConfig config = config(1, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, service, metrics);
        server.start();
        try (Client client = new Client(server)) {
            try {
                client.send(call("slowResponse"));
                await(service.entered);

                client.send(call("echo", String.class, "rejected"));
                assertTrue(client.readResponse() instanceof RejectedExecutionException);
                metrics.assertCompletion(ECHO, CallKind.UNARY, Outcome.REJECTED);

                client.send("custom request");
                assertTrue(client.readResponse() instanceof RejectedExecutionException);
                metrics.assertCompletion(null, CallKind.UNARY, Outcome.REJECTED);
                metrics.assertEmpty();

                service.release.countDown();
                assertEquals("first response", client.readResponse());
                metrics.assertCompletion(SLOW_RESPONSE, CallKind.UNARY, Outcome.SUCCESS);
                metrics.assertEmpty();
                assertJmxMetrics(server, 3, 0, 2, 0, 0);
            } finally {
                service.release.countDown();
                server.stop();
            }
        } finally {
            server.stop();
        }
    }

    /**
     * Checks the requested call kind when the standard rejection response reaches an RPC client.
     */
    @Test
    public void recordsRequestedCallKindWhenTheWorkerPoolRejectsAnRpc() throws Exception {
        RecordingListener metrics = new RecordingListener();
        TestService service = new TestService();
        ServerConfig config = config(1, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, service, metrics);
        ConnectionString address = new ConnectionString("127.0.0.1:" + server.boundPort() + "?readTimeout=5000");
        server.start();
        try (RpcClient client = new RpcClient(address); Client busy = new Client(server)) {
            try {
                busy.send(call("slowResponse"));
                await(service.entered);

                assertThrows(RejectedExecutionException.class,
                             () -> client.invoke(call("openStream", boolean.class, false)));
                assertThrows(RejectedExecutionException.class,
                             () -> client.invoke(call("echo", String.class, "rejected")));

                metrics.assertCompletion(OPEN_STREAM, CallKind.STREAM, Outcome.REJECTED);
                metrics.assertCompletion(ECHO, CallKind.UNARY, Outcome.REJECTED);

                service.release.countDown();
                assertEquals("first response", busy.readResponse());
            } finally {
                service.release.countDown();
                server.stop();
            }
        } finally {
            server.stop();
        }
        metrics.assertCompletion(SLOW_RESPONSE, CallKind.UNARY, Outcome.SUCCESS);
        metrics.assertEmpty();
    }

    /**
     * Checks that a rejection hook can return before an application thread sends the response,
     * with one completion for the requested stream at response handoff.
     */
    @Test
    public void recordsDeferredRejectionFromAnApplicationThread() throws Exception {
        BlockingQueue<Callable<Void>> responses = new LinkedBlockingQueue<>();
        RecordingListener listener = new RecordingListener();
        TestService service = new TestService();
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config(1, 0), service, listener) {
            /**
             * Runs {@code echo} on the selector so its response confirms that the rejection hook has returned.
             */
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected boolean isAsyncRequest(Object request) {
                        return !"echo".equals(((RemoteCall) request).method().getName());
                    }

                    @Override
                    protected void handleRejectedExecution(RejectedExecutionException e, Object request) {
                        RpcCallContext context = rpcCallContext();
                        context.defer();
                        responses.add(() -> {
                            finishRpcCall(context, () -> writeResponse(e));
                            return null;
                        });
                    }
                };
            }
        };

        server.start();
        try (Client client = new Client(server)) {
            client.send(call("slowResponse"));
            await(service.entered);

            client.send(call("openStream", boolean.class, false));
            client.send(call("echo", String.class, "barrier"));
            assertEquals("barrier", client.readResponse());
            listener.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
            listener.assertEmpty();

            Callable<Void> response = responses.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(response);
            response.call();
            assertTrue(client.readResponse() instanceof RejectedExecutionException);
            listener.assertCompletion(OPEN_STREAM, CallKind.STREAM, Outcome.REJECTED);

            service.release.countDown();
            assertEquals("first response", client.readResponse());
            listener.assertCompletion(SLOW_RESPONSE, CallKind.UNARY, Outcome.SUCCESS);
            listener.assertEmpty();
        } finally {
            service.release.countDown();
            server.stop();
        }
    }

    /**
     * Checks that a custom rejection hook can report a unary request as a stream.
     */
    @Test
    public void preservesTheKindReportedByACustomRejectionHook() throws Exception {
        RecordingListener metrics = new RecordingListener();
        TestService service = new TestService();
        ServerConfig config = config(1, 0);
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config, service, metrics) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected void handleRejectedExecution(RejectedExecutionException e, Object request)
                            throws IOException {
                        byte[] response = "busy".getBytes(StandardCharsets.US_ASCII);
                        write(response, 0, response.length);
                        rpcCallContext().complete(CallKind.STREAM, Outcome.FAILURE);
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("slowResponse"));
            await(service.entered);

            client.send(call("echo", String.class, "rejected"));
            byte[] response = new byte["busy".length()];
            client.in.readFully(response);
            assertEquals("busy", new String(response, StandardCharsets.US_ASCII));
            metrics.assertCompletion(ECHO, CallKind.STREAM, Outcome.REJECTED);

            service.release.countDown();
            assertEquals("first response", client.readResponse());
            metrics.assertCompletion(SLOW_RESPONSE, CallKind.UNARY, Outcome.SUCCESS);
            metrics.assertEmpty();
        } finally {
            service.release.countDown();
            server.stop();
        }
    }

    /**
     * Records the kind supplied by the classifier when handing off a standard rejection response.
     */
    @Test
    public void recordsClassifiedKindWhenWritingTheStandardRejectionResponse() throws Exception {
        RecordingListener metrics = new RecordingListener();
        TestService service = new TestService();
        CountDownLatch releaseRejection = new CountDownLatch(1);
        ServerConfig config = config(1, 0);
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config, service, metrics) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected RpcCallInfo classifyRequest(Object request, Void meta) {
                        return "custom request".equals(request)
                                ? new RpcCallInfo(null, CallKind.STREAM)
                                : super.classifyRequest(request, meta);
                    }

                    @Override
                    protected void handleRejectedExecution(RejectedExecutionException e, Object request)
                            throws IOException {
                        writeResponse(e);
                        try {
                            await(releaseRejection);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("slowResponse"));
            await(service.entered);

            client.send("custom request");
            assertTrue(client.readResponse() instanceof RejectedExecutionException);
            metrics.assertCompletion(null, CallKind.STREAM, Outcome.REJECTED);

            releaseRejection.countDown();
            service.release.countDown();
            assertEquals("first response", client.readResponse());
            metrics.assertCompletion(SLOW_RESPONSE, CallKind.UNARY, Outcome.SUCCESS);
        } finally {
            releaseRejection.countDown();
            service.release.countDown();
            server.stop();
        }
        metrics.assertEmpty();
    }

    /**
     * Measures a request whose selector waits in the worker pool before a worker can start it.
     */
    @Test
    public void includesTheWaitForWorkerHandoff() throws Exception {
        CountDownLatch secondStarted = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        TestService service = new TestService();
        ServerConfig config = config(1, 1000);
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config, service, listener) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected boolean isAsyncRequest(Object request) {
                        if (request instanceof RemoteCall && "echo".equals(((RemoteCall) request).method().getName())) {
                            secondStarted.countDown();
                        }
                        return super.isAsyncRequest(request);
                    }
                };
            }
        };
        InMemoryRpcServerMetrics metrics = server.rpcMetrics();
        server.start();
        try (Client first = new Client(server); Client second = new Client(server)) {
            first.send(call("slowFailure"));
            await(service.entered);
            second.send(call("echo", String.class, "second response"));
            await(secondStarted);
            long observedWaitStart = System.nanoTime();
            // Keep the worker occupied long enough to distinguish queue time from execution time.
            listener.assertEmptyWhileWaiting();
            long releasedAt = System.nanoTime();
            service.release.countDown();
            assertTrue(first.readResponse() instanceof IllegalStateException);
            assertEquals("second response", second.readResponse());
            listener.assertCompletion(SLOW_FAILURE, CallKind.UNARY, Outcome.FAILURE);
            listener.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
            assertEquals(1, metrics.getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
            double waitedSeconds = (releasedAt - observedWaitStart) * 1e-9;
            assertTrue(metrics.getTotalDurationSeconds(CallKind.UNARY, Outcome.SUCCESS) >= waitedSeconds);
            listener.assertEmpty();
        } finally {
            service.release.countDown();
            server.stop();
        }
    }

    /**
     * Runs another request on the session before handing off the deferred response from a
     * different thread. Concurrent signals for the first call must produce one terminal event.
     */
    @Test
    public void completesDeferredCallsOnceFromAnotherThread() throws Exception {
        RpcOperation operation = new RpcOperation("Catalog", "Find", "");
        BlockingQueue<Runnable> completionSignals = new LinkedBlockingQueue<>();
        BlockingQueue<Runnable> responses = new LinkedBlockingQueue<>();
        BlockingQueue<Completion> events = new LinkedBlockingQueue<>();
        RpcServerListener listener = start -> completed -> events.add(new Completion(completed));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch compete = new CountDownLatch(1);

        TestRpcServer<Object> server = new TestRpcServer<Object>(config(0, 0), null, listener) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected void invoke(Object request, Void meta) throws IOException {
                        if (!"async".equals(request)) {
                            writeResponse(request);
                            return;
                        }
                        RpcCallContext context = rpcCallContext();
                        context.defer();
                        responses.add(() -> {
                            context.bindOperation(operation);
                            try {
                                write(new byte[]{1}, 0, 1);
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        });
                        completionSignals.add(() -> context.complete(CallKind.UNARY, Outcome.FAILURE));
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("async");
            client.send("barrier");
            assertEquals("barrier", client.readResponse());
            assertNull(nextCompletion(events, CallKind.UNARY, Outcome.SUCCESS).operation);
            assertNull(events.poll());

            Runnable response = responses.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Runnable complete = completionSignals.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(response);
            assertNotNull(complete);
            long beforeResponse = System.nanoTime();
            executor.submit(response).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, client.in.readUnsignedByte());
            assertNull(events.poll());

            List<Future<?>> attempts = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    await(compete);
                    complete.run();
                    return null;
                }));
            }
            await(ready);
            long elapsedDuringHandoff = System.nanoTime() - beforeResponse;
            compete.countDown();
            for (Future<?> attempt : attempts) {
                attempt.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
            complete.run();

            Completion completion = nextCompletion(events, CallKind.UNARY, Outcome.FAILURE);
            assertEquals(operation, completion.operation);
            assertTrue(completion.elapsedNanos >= elapsedDuringHandoff);
            assertNull(events.poll());
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.FAILURE));
        } finally {
            compete.countDown();
            executor.shutdownNow();
            server.stop();
        }
    }

    /**
     * Completes a standard deferred exception response on an application thread after another
     * RPC on the connection has completed successfully.
     */
    @Test
    public void recordsDeferredExceptionResponseFromAnApplicationThread() throws Exception {
        BlockingQueue<Callable<Void>> responses = new LinkedBlockingQueue<>();
        RecordingListener listener = new RecordingListener();
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config(0, 0), new TestService(), listener) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected void invoke(Object request, Void meta) throws Exception {
                        if ("slowFailure".equals(((RemoteCall) request).method().getName())) {
                            RpcCallContext context = rpcCallContext();
                            context.defer();
                            responses.add(() -> {
                                finishRpcCall(context,
                                        () -> writeResponse(new IllegalStateException("deferred failure")));
                                return null;
                            });
                        } else {
                            super.invoke(request, meta);
                        }
                    }
                };
            }
        };

        ExecutorService executor = Executors.newSingleThreadExecutor();
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("slowFailure"));
            client.send(call("echo", String.class, "barrier"));
            assertEquals("barrier", client.readResponse());
            listener.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);
            listener.assertEmpty();

            Callable<Void> response = responses.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(response);
            executor.submit(response).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Object reply = client.readResponse();
            assertTrue(reply instanceof IllegalStateException);
            assertEquals("deferred failure", ((IllegalStateException) reply).getMessage());
            listener.assertCompletion(SLOW_FAILURE, CallKind.UNARY, Outcome.FAILURE);
        } finally {
            executor.shutdownNow();
            server.stop();
        }
        listener.assertEmpty();
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.FAILURE));
    }

    /**
     * Gives inherited response handling the deferred call's context when a second RPC on the same
     * session finishes it inline and then writes its own response.
     */
    @Test
    public void keepsInlineDeferredSerializationFallbackSeparateFromTheActiveCall() throws Exception {
        RpcOperation first = new RpcOperation("Catalog", "First", "");
        RpcOperation second = new RpcOperation("Catalog", "Second", "");
        RecordingListener listener = new RecordingListener();

        TestRpcServer<Object> server = new TestRpcServer<Object>(config(0, 0), null, listener) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    private RpcCallContext pending;

                    @Override
                    protected RpcCallInfo classifyRequest(Object request, Void meta) {
                        return new RpcCallInfo("first".equals(request) ? first : second, CallKind.UNARY);
                    }

                    @Override
                    protected void invoke(Object request, Void meta) throws Exception {
                        if ("first".equals(request)) {
                            pending = rpcCallContext();
                            pending.defer();
                        } else {
                            finishRpcCall(pending, () -> writeResponse(new UnwritableResponse()));
                            writeResponse("second response");
                        }
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("first");
            client.send("second");
            assertTrue(client.readResponse() instanceof NotSerializableException);
            assertEquals("second response", client.readResponse());
            listener.assertCompletion(first, CallKind.UNARY, Outcome.FAILURE);
            listener.assertCompletion(second, CallKind.UNARY, Outcome.SUCCESS);
        } finally {
            server.stop();
        }
        listener.assertEmpty();
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.FAILURE));
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
    }
}
