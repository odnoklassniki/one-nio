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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import one.nio.config.ConfigParser;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.RpcServerListener.ParseStage;
import one.nio.rpc.stream.BidiStream;
import one.nio.serial.CalcSizeStream;
import one.nio.serial.Serializer;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Shared fixtures for observing RPC calls through live client and server sockets.
 */
abstract class RpcMetricsTestSupport {
    static final int TIMEOUT_SECONDS = 5;
    static final MBeanServer MBEAN_SERVER = ManagementFactory.getPlatformMBeanServer();
    static final String RPC_METRICS = "one.nio.rpc:type=RpcServerMetrics";
    static final RpcOperation ECHO = operation("echo", "(Ljava/lang/String;)Ljava/lang/String;");
    static final RpcOperation OPEN_STREAM = operation("openStream", "(Z)Lone/nio/rpc/stream/BidiStream;");
    static final RpcOperation SLOW_FAILURE = operation("slowFailure", "()Ljava/lang/Exception;");

    static ObjectName rpcMetricsName(int port) throws Exception {
        ObjectName pattern = new ObjectName(RPC_METRICS + ",port=" + port + ",id=*");
        Set<ObjectName> names = MBEAN_SERVER.queryNames(pattern, null);
        assertEquals("Expected one RPC metrics bean for port " + port, 1, names.size());
        return names.iterator().next();
    }

    static void assertJmxMetrics(RpcServer<?> server, long completed, long failed,
                                 long rejected, long unknown, long parseErrors) throws Exception {
        ObjectName name = rpcMetricsName(0);
        assertEquals(completed, MBEAN_SERVER.getAttribute(name, "CompletedCalls"));
        assertEquals(failed, MBEAN_SERVER.getAttribute(name, "FailedCalls"));
        assertEquals(rejected, MBEAN_SERVER.getAttribute(name, "RejectedCalls"));
        assertEquals(unknown, MBEAN_SERVER.getAttribute(name, "UnknownCalls"));
        assertEquals(parseErrors, MBEAN_SERVER.getAttribute(name, "ParseErrors"));

        double seconds = 0;
        for (CallKind kind : CallKind.values()) {
            for (Outcome outcome : Outcome.values()) {
                seconds += server.rpcMetrics().getTotalDurationSeconds(kind, outcome);
            }
        }
        assertEquals(seconds, (double) MBEAN_SERVER.getAttribute(name, "TotalDurationSeconds"), 1e-12);
    }

    static ServerConfig config(int workers, int queueTime) {
        ServerConfig config = ConfigParser.parse("acceptors:\n - address: 127.0.0.1\n   port: 0", ServerConfig.class);
        config.selectors = 1;
        config.closeSessions = true;
        config.minWorkers = workers;
        config.maxWorkers = workers;
        config.queueTime = queueTime;
        return config;
    }

    static RemoteCall call(String method) throws NoSuchMethodException {
        return new RemoteCall(TestService.class.getMethod(method));
    }

    static RemoteCall call(String method, Class<?> argumentType, Object argument) throws NoSuchMethodException {
        return new RemoteCall(TestService.class.getMethod(method, argumentType), argument);
    }

    static RpcOperation operation(String method, String descriptor) {
        return new RpcOperation(TestService.class.getName(), method, descriptor);
    }

    static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue("Timed out waiting for the RPC path", latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    static final class TestService {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        /**
         * Provides the string overload used in unary success and operation identity checks.
         *
         * @param value request payload
         * @return the echoed payload
         */
        public String echo(String value) {
            return value;
        }

        /**
         * Provides a primitive overload with the same name and a distinct JVM descriptor.
         *
         * @param value request payload
         * @return the echoed payload
         */
        public int echo(int value) {
            return value;
        }

        /**
         * Confirms invocation through the custom method serializer.
         *
         * @param value request payload
         * @return the payload with the custom endpoint's marker
         */
        public String echoWithCustomSerializer(String value) {
            return "custom: " + value;
        }

        /**
         * Exercises an invocation failure before response handoff.
         *
         * @throws IllegalStateException on every invocation
         */
        public String throwException() {
            throw new IllegalStateException("call failed");
        }

        /**
         * Supplies an error object as data for a successful unary response.
         *
         * @return the error carried in the response payload
         */
        public Object errorValue() {
            return new AssertionError("data carried by the response");
        }

        /**
         * Triggers the server's serialization fallback during response handoff.
         *
         * @return a payload that can be sized but fails when written
         */
        public Object brokenResponse() {
            return new UnwritableResponse();
        }

        /**
         * Occupies a worker until the test releases it.
         *
         * @return the first response after release
         * @throws InterruptedException if interrupted while waiting for release
         */
        public String slowResponse() throws InterruptedException {
            entered.countDown();
            await(release);
            return "first response";
        }

        /**
         * Occupies a worker and hands off an exception as response data after release.
         *
         * @return the exception carried in the response payload
         * @throws InterruptedException if interrupted while waiting for release
         */
        public Exception slowFailure() throws InterruptedException {
            slowResponse();
            return new IllegalStateException("first response failed");
        }

        /**
         * Exercises a failure inside the stream handler.
         *
         * @return a stream whose handler throws when the stream starts
         */
        public BidiStream<Object, Object> failStream() {
            return BidiStream.create(stream -> {
                throw new IOException("stream failed");
            });
        }

        /**
         * Keeps the stream open until the test releases it, then sends a payload.
         *
         * @param invalidate whether to mark the stream as failed after sending the payload
         * @return the stream used to observe successful or invalidated termination
         */
        public BidiStream<Object, Object> openStream(boolean invalidate) {
            return BidiStream.create(stream -> {
                entered.countDown();
                try {
                    await(release);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                stream.send("stream payload");
                if (invalidate) {
                    stream.invalidate();
                }
            });
        }
    }

    static final class UnwritableResponse implements Externalizable {
        private static final long serialVersionUID = 1L;

        @Override
        public void writeExternal(ObjectOutput output) throws IOException {
            if (output instanceof CalcSizeStream) {
                output.writeInt(0);
            } else {
                throw new IOException("response cannot be written");
            }
        }

        @Override
        public void readExternal(ObjectInput input) throws IOException {
            input.readInt();
        }
    }

    static class TestRpcServer<S> extends RpcServer<S> {
        TestRpcServer(ServerConfig config, S service, RpcServerListener listener) throws IOException {
            super(config, service);
            rpcListeners().add(listener);
        }

        int boundPort() {
            return acceptor.sockets().iterator().next().getLocalAddress().getPort();
        }
    }

    static final class Client implements AutoCloseable {
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;

        Client(TestRpcServer<?> server) throws IOException {
            socket = new Socket("127.0.0.1", server.boundPort());
            socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
        }

        void send(Object request) throws IOException {
            byte[] body = Serializer.serialize(request);
            out.writeInt(body.length);
            out.write(body);
        }

        void sendHttp(String request) throws IOException {
            out.write(request.getBytes(StandardCharsets.US_ASCII));
        }

        Object readResponse() throws IOException, ClassNotFoundException {
            byte[] body = new byte[in.readInt()];
            in.readFully(body);
            return Serializer.deserialize(body);
        }

        void assertStreamPayload(Object response) throws IOException {
            byte[] expected = Serializer.serialize(response);
            byte[] actual = new byte[expected.length];
            in.readFully(actual);
            assertArrayEquals(expected, actual);
        }

        void assertClosed() throws IOException {
            assertEquals(-1, in.read());
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    static class RecordingListener implements RpcServerListener {
        final BlockingQueue<Object> events = new LinkedBlockingQueue<>();

        @Override
        public CallListener onCallStarted(RpcCallEvent event) {
            return completed -> events.add(new Completion(completed));
        }

        @Override
        public void onParseError(RpcServer<?> server, ParseStage stage) {
            events.add(stage);
        }

        void assertCompletion(CallKind kind, Outcome outcome) throws InterruptedException {
            nextCompletion(events, kind, outcome);
        }

        void assertCompletion(RpcOperation operation, CallKind kind, Outcome outcome) throws InterruptedException {
            assertEquals(operation, nextCompletion(events, kind, outcome).operation);
        }

        void assertParseError(ParseStage stage) throws InterruptedException {
            assertEquals(stage, events.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }

        void assertEmpty() {
            assertNull(events.poll());
        }

        void assertEmptyWhileWaiting() throws InterruptedException {
            assertNull(events.poll(100, TimeUnit.MILLISECONDS));
        }
    }

    static Completion nextCompletion(BlockingQueue<?> events, CallKind kind, Outcome outcome)
            throws InterruptedException {
        Object event = events.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertTrue("Expected completion, got " + event, event instanceof Completion);
        Completion completion = (Completion) event;
        assertEquals(kind, completion.kind);
        assertEquals(outcome, completion.outcome);
        return completion;
    }

    static final class Completion {
        final RpcOperation operation;
        final CallKind kind;
        final Outcome outcome;
        final long elapsedNanos;

        Completion(RpcCallEvent event) {
            this.operation = event.operation();
            this.kind = event.kind();
            this.outcome = event.outcome();
            this.elapsedNanos = event.elapsedNanos();
        }
    }
}
