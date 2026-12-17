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
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.stream.BidiStream;
import one.nio.rpc.stream.StreamProxy;
import one.nio.serial.MethodSerializer;
import one.nio.serial.Repository;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Checks operation identity and completion for unary, custom and streaming RPC calls.
 */
public class RpcServerMetricsTest extends RpcMetricsTestSupport {
    /**
     * Checks that service, operation name and signature all participate in value equality.
     */
    @Test
    public void distinguishesOperationIdentities() {
        RpcOperation operation = new RpcOperation("Catalog", "GetItem", "(I)V");
        RpcOperation copy = new RpcOperation("Catalog", "GetItem", "(I)V");
        assertEquals(operation, copy);
        assertEquals(operation.hashCode(), copy.hashCode());
        assertNotEquals(operation, new RpcOperation("Inventory", "GetItem", "(I)V"));
        assertNotEquals(operation, new RpcOperation("Catalog", "ListItems", "(I)V"));
        assertNotEquals(operation, new RpcOperation("Catalog", "GetItem", "(J)V"));
    }

    /**
     * Exercises a response that passes sizing and fails during serialization, along with normal and error results.
     */
    @Test
    public void recordsUnaryCallsAndSerializationFallback() throws Exception {
        RecordingListener metrics = new RecordingListener();
        ServerConfig config = config(0, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, new TestService(), metrics);
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("echo", String.class, "ok"));
            assertEquals("ok", client.readResponse());
            metrics.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);

            client.send(call("echo", int.class, 42));
            assertEquals(42, client.readResponse());
            metrics.assertCompletion(operation("echo", "(I)I"), CallKind.UNARY, Outcome.SUCCESS);

            client.send(call("brokenResponse"));
            assertTrue(client.readResponse() instanceof NotSerializableException);
            metrics.assertCompletion(operation("brokenResponse", "()Ljava/lang/Object;"),
                                     CallKind.UNARY, Outcome.FAILURE);

            client.send(call("errorValue"));
            assertTrue(client.readResponse() instanceof AssertionError);
            metrics.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);

            client.send(call("throwException"));
            client.assertClosed();
            metrics.assertCompletion(CallKind.UNARY, Outcome.FAILURE);
            metrics.assertEmpty();
        } finally {
            server.stop();
        }
    }

    /**
     * Uses the registered custom method serializer to dispatch a binary RPC on a worker.
     */
    @Test
    public void resolvesOperationDuringInvocationWithACustomMethodSerializer() throws Exception {
        RecordingListener metrics = new RecordingListener();
        ServerConfig config = config(1, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, new TestService(), metrics);
        Method method = TestService.class.getMethod("echoWithCustomSerializer", String.class);
        TrackingMethodSerializer serializer = new TrackingMethodSerializer(method);

        server.start();
        try (Client client = new Client(server)) {
            Repository.provideSerializer(serializer);
            try {
                client.send(new RemoteCall(serializer, "ok"));
                assertEquals("custom: ok", client.readResponse());
                metrics.assertCompletion(operation("echoWithCustomSerializer",
                                                   "(Ljava/lang/String;)Ljava/lang/String;"),
                                         CallKind.UNARY, Outcome.SUCCESS);
            } finally {
                Repository.removeSerializer(serializer.uid());
            }
        } finally {
            server.stop();
        }
        assertEquals(1, serializer.methodReads.get());
        metrics.assertEmpty();
    }

    /**
     * Checks registration of a custom operation and keeps the invocation open after its terminal response.
     */
    @Test
    public void recordsOverrideCompletionOnceAtResponseHandoff() throws Exception {
        RpcOperation custom = new RpcOperation("Catalog", "GetItem", "");
        AtomicReference<RpcOperation> startedOperation = new AtomicReference<>(custom);
        RecordingListener metrics = new RecordingListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                startedOperation.set(event.operation());
                return super.onCallStarted(event);
            }
        };
        CountDownLatch releaseOverride = new CountDownLatch(1);
        ServerConfig config = config(0, 0);
        TestRpcServer<Object> server = new TestRpcServer<Object>(config, null, metrics) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected void invoke(Object request, Void meta) throws Exception {
                        if ("custom".equals(request)) {
                            rpcCallContext().bindOperation(custom);
                            byte[] response = "custom response".getBytes(StandardCharsets.US_ASCII);
                            write(response, 0, response.length);
                            rpcCallContext().complete(CallKind.UNARY, Outcome.FAILURE);
                            rpcCallContext().bindOperation(new RpcOperation("Catalog", "AfterCompletion", ""));
                            rpcCallContext().complete(CallKind.UNARY, Outcome.SUCCESS);
                            await(releaseOverride);
                        } else {
                            writeResponse(request);
                        }
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("custom");
            byte[] response = new byte["custom response".length()];
            client.in.readFully(response);
            assertEquals("custom response", new String(response, StandardCharsets.US_ASCII));
            metrics.assertCompletion(custom, CallKind.UNARY, Outcome.FAILURE);
            assertNull(startedOperation.get());
            metrics.assertEmpty();

            releaseOverride.countDown();
            client.send("ordinary");
            assertEquals("ordinary", client.readResponse());
            metrics.assertCompletion(null, CallKind.UNARY, Outcome.SUCCESS);
            metrics.assertEmpty();
        } finally {
            releaseOverride.countDown();
            server.stop();
        }
    }

    /**
     * Reports an unknown result when a raw response leaves observation without an outcome.
     */
    @Test
    public void recordsUnknownWhenRawResponseDoesNotReportAnOutcome() throws Exception {
        RecordingListener listener = new RecordingListener();
        CountDownLatch returnFromInvocation = new CountDownLatch(1);
        BlockingQueue<Callable<Void>> deferredReplies = new LinkedBlockingQueue<>();
        byte[] reply = {42};
        TestRpcServer<Object> server = new TestRpcServer<Object>(config(0, 0), null, listener) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected void invoke(Object request, Void meta) throws Exception {
                        if ("raw".equals(request)) {
                            write(reply, 0, reply.length);
                            await(returnFromInvocation);
                        } else if ("deferred".equals(request)) {
                            RpcCallContext context = rpcCallContext();
                            context.defer();
                            deferredReplies.add(() -> {
                                finishRpcCall(context, () -> write(reply, 0, reply.length));
                                return null;
                            });
                        } else {
                            writeResponse(request);
                        }
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("raw");
            assertEquals(42, client.in.readUnsignedByte());
            listener.assertEmpty();
            returnFromInvocation.countDown();
            listener.assertCompletion(CallKind.UNARY, Outcome.UNKNOWN);

            client.send("deferred");
            client.send("barrier");
            assertEquals("barrier", client.readResponse());
            listener.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
            listener.assertEmpty();

            Callable<Void> deferredReply = deferredReplies.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(deferredReply);
            deferredReply.call();
            assertEquals(42, client.in.readUnsignedByte());
            listener.assertCompletion(CallKind.UNARY, Outcome.UNKNOWN);
            listener.assertEmpty();
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
            assertEquals(2, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.UNKNOWN));
            assertJmxMetrics(server, 3, 0, 0, 2, 0);
        } finally {
            returnFromInvocation.countDown();
            server.stop();
        }
    }

    /**
     * Rejects an invalid explicit completion while allowing the same call to complete.
     */
    @Test
    public void rejectsNullCompletionArgumentsWithoutCompletingTheCall() throws Exception {
        RecordingListener listener = new RecordingListener();
        ServerConfig config = config(0, 0);
        byte[] response = {1};
        TestRpcServer<Object> server = new TestRpcServer<Object>(config, null, listener) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected void invoke(Object request, Void meta) throws IOException {
                        RpcCallContext context = rpcCallContext();
                        assertThrows(NullPointerException.class, () -> context.complete(null, Outcome.FAILURE));
                        assertThrows(NullPointerException.class, () -> context.complete(CallKind.UNARY, null));
                        assertThrows(NullPointerException.class, () -> context.bindOperation(null));
                        write(response, 0, response.length);
                        context.complete(CallKind.UNARY, Outcome.FAILURE);
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("custom");
            assertEquals(1, client.in.readUnsignedByte());
            listener.assertCompletion(null, CallKind.UNARY, Outcome.FAILURE);

            server.rpcListeners().clear();
            client.send("unobserved");
            assertEquals(1, client.in.readUnsignedByte());
        } finally {
            server.stop();
        }
        listener.assertEmpty();
    }

    /**
     * Observes the stream handshake before allowing the handler to finish or invalidate the stream.
     */
    @Test
    public void recordsStreamOutcomeOnlyAfterTheStreamFinishes() throws Exception {
        RecordingListener metrics = new RecordingListener();
        TestService service = new TestService();
        ServerConfig config = config(0, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, service, metrics);
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("echo", String.class, "unary"));
            assertEquals("unary", client.readResponse());
            metrics.assertCompletion(ECHO, CallKind.UNARY, Outcome.SUCCESS);

            client.send(call("openStream", boolean.class, false));
            assertEquals(RpcPacket.STREAM_HEADER, client.in.readInt());
            await(service.entered);
            metrics.assertEmpty();
            service.release.countDown();
            client.assertStreamPayload("stream payload");
            metrics.assertCompletion(OPEN_STREAM, CallKind.STREAM, Outcome.SUCCESS);

            client.send(call("openStream", boolean.class, true));
            assertEquals(RpcPacket.STREAM_HEADER, client.in.readInt());
            client.assertStreamPayload("stream payload");
            metrics.assertCompletion(OPEN_STREAM, CallKind.STREAM, Outcome.FAILURE);

            client.send(call("failStream"));
            assertEquals(RpcPacket.STREAM_HEADER, client.in.readInt());
            client.assertClosed();
            metrics.assertCompletion(operation("failStream", "()Lone/nio/rpc/stream/BidiStream;"),
                                     CallKind.STREAM, Outcome.FAILURE);
            metrics.assertEmpty();
            assertJmxMetrics(server, 4, 2, 0, 0, 0);
        } finally {
            service.release.countDown();
            server.stop();
        }
    }

    /**
     * Preserves the inferred stream kind when an overridden hook cannot report its outcome.
     */
    @Test
    public void preservesTheStreamKindWhenTheStreamHookIsOverridden() throws Exception {
        RecordingListener metrics = new RecordingListener();
        ServerConfig config = config(0, 0);
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config, new TestService(), metrics) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected void streamCommunicate(StreamProxy streamProxy) throws IOException {
                        byte[] response = "custom stream".getBytes(StandardCharsets.US_ASCII);
                        write(response, 0, response.length);
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("openStream", boolean.class, false));
            byte[] response = new byte["custom stream".length()];
            client.in.readFully(response);
            assertEquals("custom stream", new String(response, StandardCharsets.US_ASCII));
            metrics.assertCompletion(OPEN_STREAM, CallKind.STREAM, Outcome.UNKNOWN);
            metrics.assertEmpty();
        } finally {
            server.stop();
        }
    }

    private static final class TrackingMethodSerializer extends MethodSerializer<Object> {
        private final AtomicInteger methodReads = new AtomicInteger();

        TrackingMethodSerializer(Method method) {
            super(method);
        }

        @Override
        public Method method() {
            methodReads.incrementAndGet();
            return super.method();
        }
    }
}
