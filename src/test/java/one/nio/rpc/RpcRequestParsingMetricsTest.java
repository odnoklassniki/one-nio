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
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Assume;
import org.junit.Test;

import one.nio.http.Request;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.RpcServerListener.ParseStage;
import one.nio.serial.SerializerNotFoundException;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Checks RPC parsing metrics, serializer negotiation and nested requests.
 */
public class RpcRequestParsingMetricsTest extends RpcMetricsTestSupport {
    /**
     * Feeds the parser over the wire and reuses the connection after a serializer negotiation response.
     */
    @Test
    public void classifiesParseFailuresAndPreservesTheNegotiationResponse() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        RecordingListener metrics = new RecordingListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                starts.incrementAndGet();
                return super.onCallStarted(event);
            }
        };
        ServerConfig config = config(0, 0);
        TestRpcServer<Object> server = new TestRpcServer<Object>(config, null, metrics) {
            @Override
            public RpcSession<Object, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<Object, Void>(socket, this) {
                    @Override
                    protected void invoke(Object request, Void meta) throws IOException {
                        writeResponse(request instanceof Request ? ((Request) request).getMethodName() : request);
                    }

                    @Override
                    protected void handleDeserializationException(Exception e) throws IOException {
                        writeResponse("bad request");
                    }
                };
            }
        };
        server.start();
        try {
            try (Client client = new Client(server)) {
                client.out.writeInt(0);
                client.assertClosed();
                metrics.assertParseError(ParseStage.FRAME);
            }
            try (Client client = new Client(server)) {
                client.sendHttp("POST / HTTP/1.1\r\nContent-Length: wrong\r\n\r\n");
                client.assertClosed();
                metrics.assertParseError(ParseStage.HTTP_HEADER);
            }
            try (Client client = new Client(server)) {
                // The legacy size calculation sends this to the HTTP deserializer, which rejects the header.
                client.sendHttp("POST / HTTP/1.1\r\nContent-Length: 4294967296\r\n\r\n");
                assertEquals("bad request", client.readResponse());
                metrics.assertParseError(ParseStage.HTTP_HEADER);
            }
            try (Client client = new Client(server)) {
                client.sendHttp("HEADINVALID / HTTP/1.1\r\n\r\n");
                assertEquals("bad request", client.readResponse());
                metrics.assertParseError(ParseStage.HTTP_HEADER);
            }
            try (Client client = new Client(server)) {
                client.sendHttp("GET / HTTP/1.1\r\n\r\n");
                assertEquals("GET", client.readResponse());
                metrics.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                client.sendHttp("POST / HTTP/1.1\r\nContent-Length: 4\r\n\r\n");
                client.sendHttp("body");
                assertEquals("POST", client.readResponse());
                metrics.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                client.sendHttp("HEAD / HTTP/1.1\r\nContent-Length: -000000000000\r\n\r\n");
                assertEquals("HEAD", client.readResponse());
                metrics.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
            }
            try (Client client = new Client(server)) {
                client.out.writeInt(1);
                client.out.writeByte(0);
                assertEquals("bad request", client.readResponse());
                metrics.assertParseError(ParseStage.DESERIALIZATION);

                long unknownUid = Long.MAX_VALUE;
                client.out.writeInt(Long.BYTES);
                client.out.writeLong(unknownUid);
                Object response = client.readResponse();
                assertTrue(response instanceof SerializerNotFoundException);
                assertEquals(unknownUid, ((SerializerNotFoundException) response).getUid());

                client.send("next");
                assertEquals("next", client.readResponse());
                metrics.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                metrics.assertEmpty();
            }
            try (Client client = new Client(server)) {
                client.sendHttp("POST / HTTP/1.1\r\nContent-Length: 8\r\n");
                client.socket.shutdownOutput();
                client.assertClosed();
            }
            metrics.assertEmpty();
            assertEquals(4, starts.get());
            assertJmxMetrics(server, 4, 0, 0, 0, 5);
        } finally {
            server.stop();
        }
    }

    /**
     * Keeps a nested serializer negotiation response out of the enclosing RPC's metrics.
     */
    @Test
    public void keepsNestedSerializerNegotiationOutOfTheOuterCall() throws Exception {
        verifyNestedReply(NestedRequest.SERIALIZER_NEGOTIATION);
    }

    /**
     * Reports a nested parse failure without completing the enclosing RPC.
     */
    @Test
    public void keepsNestedParseFailureOutOfTheOuterCall() throws Exception {
        verifyNestedReply(NestedRequest.PARSE_FAILURE);
    }

    /**
     * Keeps a nested control reply from completing the outer RPC before it binds its operation.
     */
    @Test
    public void keepsNestedControlRequestOutOfTheOuterCall() throws Exception {
        verifyNestedReply(NestedRequest.CONTROL);
    }

    private void verifyNestedReply(NestedRequest nestedRequest) throws Exception {
        String controlRequest = "control request";
        long unknownUid = Long.MAX_VALUE;
        RpcOperation outer = new RpcOperation("Catalog", "Outer", "");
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
                    private boolean nestedReplyWritten;

                    @Override
                    protected RpcCallInfo classifyRequest(Object request, Void meta) {
                        return controlRequest.equals(request) ? null : super.classifyRequest(request, meta);
                    }

                    @Override
                    protected void invoke(Object request, Void meta) throws Exception {
                        if (controlRequest.equals(request)) {
                            writeResponse(new IllegalStateException("control reply"));
                            return;
                        }

                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
                        while (!nestedReplyWritten) {
                            if (System.nanoTime() - deadline >= 0) {
                                throw new SocketTimeoutException("nested reply");
                            }
                            processRead(null);
                            Thread.yield();
                        }
                        rpcCallContext().bindOperation(outer);
                        writeResponse(request);
                    }

                    @Override
                    protected void handleDeserializationException(Exception e) throws IOException {
                        writeResponse(e);
                    }

                    @Override
                    protected int writeResponse(Object response) throws IOException {
                        int size = super.writeResponse(response);
                        if (response instanceof Exception) {
                            nestedReplyWritten = true;
                        }
                        return size;
                    }
                };
            }
        };
        server.start();
        try (Client client = new Client(server)) {
            client.send("outer response");
            if (nestedRequest == NestedRequest.SERIALIZER_NEGOTIATION) {
                client.out.writeInt(Long.BYTES);
                client.out.writeLong(unknownUid);
                Object nestedReply = client.readResponse();
                assertTrue(nestedReply instanceof SerializerNotFoundException);
                assertEquals(unknownUid, ((SerializerNotFoundException) nestedReply).getUid());
            } else if (nestedRequest == NestedRequest.PARSE_FAILURE) {
                client.out.writeInt(1);
                client.out.writeByte(0);
                assertTrue(client.readResponse() instanceof IndexOutOfBoundsException);
                listener.assertParseError(ParseStage.DESERIALIZATION);
            } else {
                client.send(controlRequest);
                Object nestedReply = client.readResponse();
                assertTrue(nestedReply instanceof IllegalStateException);
                assertEquals("control reply", ((IllegalStateException) nestedReply).getMessage());
            }

            assertEquals("outer response", client.readResponse());
            listener.assertCompletion(outer, CallKind.UNARY, Outcome.SUCCESS);
        } finally {
            server.stop();
        }

        assertEquals(1, starts.get());
        listener.assertEmpty();
        assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
        assertEquals(0, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.FAILURE));
        int parseFailures = nestedRequest == NestedRequest.PARSE_FAILURE ? 1 : 0;
        assertEquals(parseFailures, server.rpcMetrics().getParseErrors(ParseStage.DESERIALIZATION));
        assertEquals(nestedRequest == NestedRequest.CONTROL ? 2 : 1, server.getRequestsProcessed());
        assertEquals(parseFailures, server.getRequestsRejected());
    }

    /**
     * A complete header with an invalid size reports an error before the legacy close on the next read.
     */
    @Test
    public void recordsInvalidHttpSizeOnlyAfterTheHeaderIsComplete() throws Exception {
        Assume.assumeFalse(one.nio.net.Socket.USE_NATIVE_SOCKET);

        String partialHeader = "POST / HTTP/1.1\r\nContent-Length: -128\r\n";
        CountDownLatch partialRead = new CountDownLatch(1);
        CountDownLatch headerRead = new CountDownLatch(1);
        RecordingListener metrics = new RecordingListener();
        ServerConfig config = config(0, 0);
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config, new TestService(), metrics) {
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    @Override
                    protected void processRead(byte[] unusedBuffer) throws Exception {
                        super.processRead(unusedBuffer);
                        if (bytesRead == partialHeader.length()) {
                            partialRead.countDown();
                        } else if (bytesRead == partialHeader.length() + 2) {
                            headerRead.countDown();
                        }
                    }
                };
            }
        };
        server.start();
        Object headerError;
        Object retryError;
        try {
            try (Client client = new Client(server)) {
                client.sendHttp(partialHeader);
                await(partialRead);
                metrics.assertEmpty();

                client.sendHttp("\r\n");
                await(headerRead);
                headerError = metrics.events.poll();

                int readTimeout = client.socket.getSoTimeout();
                client.socket.setSoTimeout(100);
                assertThrows(SocketTimeoutException.class, client.in::read);
                client.socket.setSoTimeout(readTimeout);
                client.socket.shutdownOutput();
                client.assertClosed();
                retryError = metrics.events.poll();
            }

            try (Client client = new Client(server)) {
                client.out.writeInt(0);
                client.assertClosed();
                metrics.assertParseError(ParseStage.FRAME);
            }
        } finally {
            server.stop();
        }
        assertEquals("parse error before the next read", ParseStage.HTTP_HEADER, headerError);
        assertNull("additional parse error after the next read", retryError);
        metrics.assertEmpty();
    }

    /**
     * Checks that the Java socket's rejection of a negative HTTP body read range records one parse error.
     */
    @Test
    public void recordsHttpHeaderErrorWhenJavaSocketRejectsTheBodyReadRange() throws Exception {
        Assume.assumeFalse(one.nio.net.Socket.USE_NATIVE_SOCKET);

        RecordingListener metrics = new RecordingListener();
        ServerConfig config = config(0, 0);
        TestRpcServer<TestService> server = new TestRpcServer<>(config, new TestService(), metrics);
        server.start();
        try (Client client = new Client(server)) {
            client.sendHttp("POST / HTTP/1.1\r\nContent-Length: -1\r\n\r\n");
            client.assertClosed();
            metrics.assertParseError(ParseStage.HTTP_HEADER);
        } finally {
            server.stop();
        }
        metrics.assertEmpty();
    }

    private enum NestedRequest {
        SERIALIZER_NEGOTIATION,
        PARSE_FAILURE,
        CONTROL
    }
}
