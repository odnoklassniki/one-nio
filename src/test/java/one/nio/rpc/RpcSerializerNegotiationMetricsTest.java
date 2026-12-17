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

import java.io.File;
import java.io.Serializable;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import one.nio.config.ConfigParser;
import one.nio.net.ConnectionString;
import one.nio.net.SocketUtil;
import one.nio.rpc.RpcMetricsTestSupport.RecordingListener;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.serial.Repository;
import one.nio.serial.Serializer;
import one.nio.server.ServerConfig;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Runs serializer negotiation with separate client and server repositories.
 */
public class RpcSerializerNegotiationMetricsTest {
    /**
     * Stores each client process's diagnostic output.
     */
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    /**
     * Sends an argument whose serializer the server requests from the client.
     */
    @Test
    public void excludesTheProvidedArgumentSerializerFromCompletionMetrics() throws Exception {
        verifyExchange(Exchange.ARGUMENT);
    }

    /**
     * Receives a response whose serializer the client requests from the server.
     */
    @Test
    public void excludesTheRequestedResultSerializerFromCompletionMetrics() throws Exception {
        verifyExchange(Exchange.RESULT);
    }

    /**
     * Resolves operation metadata when the server restores a MethodSerializer sent by the client.
     */
    @Test
    public void observesTheMethodRestoredDuringSerializerExchange() throws Exception {
        verifyExchange(Exchange.METHOD);
    }

    private void verifyExchange(Exchange exchange) throws Exception {
        AtomicInteger starts = new AtomicInteger();
        AtomicReference<RpcOperation> startedOperation = new AtomicReference<>();
        RecordingListener listener = new RecordingListener() {
            @Override
            public CallListener onCallStarted(RpcCallEvent event) {
                starts.incrementAndGet();
                startedOperation.set(event.operation());
                return super.onCallStarted(event);
            }
        };
        Service service = new Service();
        if (exchange != Exchange.METHOD) {
            Repository.registerMethod(exchange.method());
        }

        int port = SocketUtil.getFreePort();
        ServerConfig config = ConfigParser.parse("selectors: 1\ncloseSessions: true\nacceptors:\n"
                                                         + " - address: 127.0.0.1\n   port: " + port,
                                                 ServerConfig.class);
        if (exchange == Exchange.RESULT) {
            config.minWorkers = 1;
            config.maxWorkers = 1;
            config.queueTime = 1000;
        }

        RpcServer<Service> server = new RpcServer<>(config, service);
        server.rpcListeners().add(listener);
        server.start();
        try {
            runClient(port, exchange);
        } finally {
            server.stop();
        }

        assertEquals("business method invocations", 1, service.calls.get());
        assertEquals("JMX processed calls, including the control call", 2, server.getRequestsProcessed());
        assertEquals("JMX rejected calls", 0, server.getRequestsRejected());
        assertEquals("application call starts for " + exchange, 1, starts.get());
        RpcOperation operation = RpcOperation.forMethod(exchange.method());
        assertEquals(operation, startedOperation.get());
        listener.assertCompletion(operation, CallKind.UNARY, Outcome.SUCCESS);
        listener.assertEmpty();
    }

    private void runClient(int port, Exchange exchange) throws Exception {
        File output = temp.newFile();
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java");
        List<String> command = new ArrayList<>();
        command.add(java.toString());
        String strategy = System.getProperty("one.nio.serial.gen.mode");
        if (strategy != null) {
            command.add("-Done.nio.serial.gen.mode=" + strategy);
        }
        command.add("-cp");
        command.add(clientClasspath());
        command.add(getClass().getName());
        command.add(Integer.toString(port));
        command.add(exchange.name());

        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start();
        try {
            boolean finished = process.waitFor(20, TimeUnit.SECONDS);
            String diagnostics = new String(Files.readAllBytes(output.toPath()), StandardCharsets.UTF_8);
            assertTrue("Client JVM timed out:\n" + diagnostics, finished);
            assertEquals("Client JVM output:\n" + diagnostics, 0, process.exitValue());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static String clientClasspath() throws Exception {
        StringJoiner entries = new StringJoiner(File.pathSeparator);
        entries.add(System.getProperty("java.class.path"));
        // Gradle exposes the test classes and dependencies through the worker's classloader.
        for (ClassLoader loader = RpcSerializerNegotiationMetricsTest.class.getClassLoader();
             loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader) {
                for (URL url : ((URLClassLoader) loader).getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        entries.add(Paths.get(url.toURI()).toString());
                    }
                }
            }
        }
        return entries.toString();
    }

    /**
     * Performs one business call with an initially unknown argument or result serializer.
     *
     * @param args listening port and the exchange scenario
     * @throws Exception if the RPC exchange fails
     */
    public static void main(String[] args) throws Exception {
        Exchange exchange = Exchange.valueOf(args[1]);
        ConnectionString address = new ConnectionString("127.0.0.1:" + args[0] + "?readTimeout=5000");
        try (NegotiatingClient client = new NegotiatingClient(address)) {
            if (exchange == Exchange.ARGUMENT) {
                Object result = client.invoke(new RemoteCall(exchange.method(), new Argument("payload")));
                assertEquals("received payload", result);
                assertEquals(1, client.provided);
                assertEquals(0, client.requested);
            } else if (exchange == Exchange.METHOD) {
                assertEquals("restored method", client.invoke(new RemoteCall(exchange.method())));
                assertEquals(1, client.provided);
                assertEquals(0, client.requested);
            } else {
                Result result = (Result) client.invoke(new RemoteCall(exchange.method()));
                assertEquals("sent payload", result.value);
                assertEquals(0, client.provided);
                assertEquals(1, client.requested);
            }
        }
    }

    private enum Exchange {
        ARGUMENT, RESULT, METHOD;

        Method method() throws NoSuchMethodException {
            switch (this) {
                case ARGUMENT:
                    return Service.class.getMethod("provideSerializer", Argument.class);
                case RESULT:
                    return Service.class.getMethod("requestSerializer");
                default:
                    return Service.class.getMethod("restoredMethod");
            }
        }
    }

    // These business methods share the control methods' names and have distinct wire descriptors.
    static final class Service {
        private final AtomicInteger calls = new AtomicInteger();

        /**
         * Accepts a payload whose serializer the server requests before invocation.
         *
         * @param argument the payload sent by the separate client JVM
         * @return an acknowledgment containing the decoded value
         */
        public String provideSerializer(Argument argument) {
            calls.incrementAndGet();
            return "received " + argument.value;
        }

        /**
         * Confirms invocation after the server restores the method serializer from the client.
         *
         * @return the marker identifying the restored endpoint
         */
        public String restoredMethod() {
            calls.incrementAndGet();
            return "restored method";
        }

        /**
         * Supplies a result whose serializer the client requests before decoding its response.
         *
         * @return the payload with a server-side serializer
         */
        public Result requestSerializer() {
            calls.incrementAndGet();
            return new Result("sent payload");
        }
    }

    private static final class Argument implements Serializable {
        private static final long serialVersionUID = 1L;
        private final String value;

        Argument(String value) {
            this.value = value;
        }
    }

    private static final class Result implements Serializable {
        private static final long serialVersionUID = 1L;
        private final String value;

        Result(String value) {
            this.value = value;
        }
    }

    private static final class NegotiatingClient extends RpcClient {
        private int provided;
        private int requested;

        NegotiatingClient(ConnectionString address) {
            super(address);
        }

        @Override
        protected void provideSerializer(Serializer serializer) throws Exception {
            super.provideSerializer(serializer);
            provided++;
        }

        @Override
        protected Serializer requestSerializer(long uid) throws Exception {
            Serializer serializer = super.requestSerializer(uid);
            requested++;
            return serializer;
        }
    }
}
