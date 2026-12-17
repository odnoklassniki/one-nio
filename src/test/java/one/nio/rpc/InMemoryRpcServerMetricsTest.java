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

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.channels.ClosedSelectorException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import javax.management.MBeanServer;
import javax.management.MBeanServerDelegate;
import javax.management.MBeanServerNotification;
import javax.management.NotificationListener;
import javax.management.ObjectName;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import one.nio.config.ConfigParser;
import one.nio.net.ConnectionString;
import one.nio.net.SocketUtil;
import one.nio.net.SslConfig;
import one.nio.net.SslContext;
import one.nio.rpc.RpcMetricsTestSupport.RecordingListener;
import one.nio.rpc.RpcMetricsTestSupport.TestService;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.RpcServerListener.ParseStage;
import one.nio.serial.Serializer;
import one.nio.server.ServerConfig;
import one.nio.server.acceptor.Acceptor;

import static one.nio.rpc.RpcMetricsTestSupport.rpcMetricsName;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Checks the default in-memory collector and discovered listeners on a live server.
 */
public class InMemoryRpcServerMetricsTest {
    private static final int TIMEOUT_SECONDS = 5;
    private static final ThreadLocal<List<CloseableRecordingListener>> DISCOVERED = new ThreadLocal<>();

    /**
     * Isolates each service descriptor under its own class path entry.
     */
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    /**
     * Checks per-server counts and durations after a successful call and a frame parse failure.
     */
    @Test
    public void readsMetricsFromTheDefaultCollector() throws Exception {
        ServerConfig rpcConfig = config();
        RpcServer<TestService> rpc = new RpcServer<>(rpcConfig, new TestService());
        rpc.start();
        try (RpcClient client = new RpcClient(address(rpcConfig))) {
            InMemoryRpcServerMetrics metrics = rpc.rpcMetrics();
            assertEmpty(metrics);

            RpcServer<?> other = new RpcServer<>(config());
            other.start();
            try {
                assertNotSame(metrics, other.rpcMetrics());

                assertEquals("real RPC", client.invoke(echo("real RPC")));
                awaitProcessed(rpc, 1);
                assertEquals(1, metrics.getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
                double totalSeconds = metrics.getTotalDurationSeconds(CallKind.UNARY, Outcome.SUCCESS);
                assertTrue(totalSeconds > 0.0);
                assertEquals(0, metrics.getParseErrors(ParseStage.FRAME));

                try (Socket invalid = new Socket("127.0.0.1", rpcConfig.acceptors[0].port)) {
                    invalid.setSoTimeout(5000);
                    new DataOutputStream(invalid.getOutputStream()).writeInt(0);
                    assertEquals(-1, invalid.getInputStream().read());
                }

                assertEquals(1, metrics.getParseErrors(ParseStage.FRAME));
                assertEquals(0, metrics.getParseErrors(ParseStage.HTTP_HEADER));
                assertEquals(0, metrics.getParseErrors(ParseStage.DESERIALIZATION));
                assertEquals(totalSeconds, metrics.getTotalDurationSeconds(CallKind.UNARY, Outcome.SUCCESS), 0.0);
                for (CallKind kind : CallKind.values()) {
                    for (Outcome outcome : Outcome.values()) {
                        long expected = kind == CallKind.UNARY && outcome == Outcome.SUCCESS ? 1 : 0;
                        assertEquals(expected, metrics.getCompletedCalls(kind, outcome));
                    }
                }
                assertEmpty(other.rpcMetrics());
            } finally {
                other.stop();
            }
        } finally {
            rpc.stop();
        }
    }

    /**
     * Checks that durations for different operations accumulate in seconds in the same aggregate.
     */
    @Test
    public void accumulatesDurationInSeconds() {
        InMemoryRpcServerMetrics metrics = new InMemoryRpcServerMetrics();
        RpcCallEvent getItem = completedStream("GetItem", 1_250_000_000);
        RpcCallEvent listItems = completedStream("ListItems", 750_000_000);
        CallListener first = metrics.listener().onCallStarted(getItem);
        CallListener second = metrics.listener().onCallStarted(listItems);
        assertEquals(0, metrics.getCompletedCalls(CallKind.STREAM, Outcome.FAILURE));

        second.onCallCompleted(listItems);
        first.onCallCompleted(getItem);

        assertEquals(2, metrics.getCompletedCalls(CallKind.STREAM, Outcome.FAILURE));
        assertEquals(2.0, metrics.getTotalDurationSeconds(CallKind.STREAM, Outcome.FAILURE), 0.0);
    }

    /**
     * Keeps discovered and added listeners active with built-in metrics and closes SPI providers after clearing.
     */
    @Test
    public void notifiesAllDiscoveredAndAddedListenersAlongsideBuiltInMetrics() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class, OtherDiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            CloseableRecordingListener explicit = new CloseableRecordingListener();
            ServerConfig config = config();
            RpcServer<TestService> server = createServer(config, loader, discovered);
            server.rpcListeners().add(explicit);
            server.start();
            try (RpcClient client = new RpcClient(address(config))) {
                assertEquals(2, discovered.size());
                assertEquals("all listeners", client.invoke(echo("all listeners")));
                awaitProcessed(server, 1);
                assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
                for (CloseableRecordingListener listener : discovered) {
                    listener.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                }
                explicit.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);

                server.rpcListeners().clear();
                for (CloseableRecordingListener listener : discovered) {
                    assertEquals(0, listener.closeCalls);
                }
                assertEquals("after clear", client.invoke(echo("after clear")));
                awaitProcessed(server, 2);
                assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
                for (CloseableRecordingListener listener : discovered) {
                    listener.assertEmpty();
                }
                explicit.assertEmpty();
            } finally {
                server.stop();
            }
            for (CloseableRecordingListener listener : discovered) {
                assertEquals(1, listener.closeCalls);
            }
            assertEquals(0, explicit.closeCalls);
        }
    }

    /**
     * Keeps a removed SPI provider alive until stop and isolates a failure closing another provider.
     */
    @Test
    public void closesRemovedSpiProviderDespiteAnotherCloseFailure() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class, OtherDiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            ServerConfig config = config();
            RpcServer<TestService> server = createServer(config, loader, discovered);
            try {
                CloseableRecordingListener first = discovered.get(0);
                CloseableRecordingListener removed = discovered.get(1);
                first.closeFailure = new AssertionError("test provider close failed");
                assertTrue(server.rpcListeners().remove(removed));
                assertEquals(0, removed.closeCalls);
                server.start();
                try (RpcClient client = new RpcClient(address(config))) {
                    assertEquals("after remove", client.invoke(echo("after remove")));
                    awaitProcessed(server, 1);
                    first.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                    removed.assertEmpty();
                }
            } finally {
                server.stop();
            }
            for (CloseableRecordingListener listener : discovered) {
                assertEquals(1, listener.closeCalls);
            }

            List<CloseableRecordingListener> replacements = new ArrayList<>();
            RpcServer<TestService> replacement = createServer(config, loader, replacements);
            try {
                replacement.start();
                server.stop();
                for (CloseableRecordingListener listener : discovered) {
                    assertEquals(1, listener.closeCalls);
                }
                ObjectName name = new ObjectName("one.nio.server:type=Server,port=" + config.acceptors[0].port);
                assertTrue(ManagementFactory.getPlatformMBeanServer().isRegistered(name));
                try (RpcClient client = new RpcClient(address(config))) {
                    assertEquals("same port", client.invoke(echo("same port")));
                    assertEquals(2, replacements.size());
                    for (CloseableRecordingListener listener : replacements) {
                        listener.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                    }
                }
            } finally {
                replacement.stop();
            }
        }
    }

    /**
     * Preserves a fatal close error while giving the other SPI provider a chance to close.
     */
    @Test
    public void propagatesFatalCloseFailureAfterClosingOtherProviders() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class, OtherDiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            RpcServer<TestService> server = createServer(config(), loader, discovered);
            InternalError fatal = new InternalError("fatal test provider close");
            discovered.get(0).closeFailure = fatal;
            server.start();
            assertSame(fatal, assertThrows(InternalError.class, server::stop));
            assertEquals(1, discovered.get(0).closeCalls);
            assertEquals(1, discovered.get(1).closeCalls);
        }
    }

    /**
     * Allows an in-progress SPI sample to read server queue statistics during provider closure.
     */
    @Test
    public void closesSpiProviderWhileQueueSamplingFinishes() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            ServerConfig config = config();
            RpcServer<TestService> server = createServer(config, loader, discovered);
            CloseableRecordingListener provider = discovered.get(0);
            ReentrantLock providerLock = new ReentrantLock();
            CountDownLatch samplerEntered = new CountDownLatch(1);
            CountDownLatch readQueue = new CountDownLatch(1);
            AtomicBoolean closeHeldServerMonitor = new AtomicBoolean();
            AtomicBoolean closeAcquiredProviderLock = new AtomicBoolean();
            provider.onClose = () -> {
                closeHeldServerMonitor.set(Thread.holdsLock(server));
                readQueue.countDown();
                try {
                    if (providerLock.tryLock(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        providerLock.unlock();
                        closeAcquiredProviderLock.set(true);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            server.start();
            try (RpcClient client = new RpcClient(address(config))) {
                assertEquals("sample", client.invoke(echo("sample")));
                provider.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                FutureTask<Void> sample = runInBackground(() -> {
                    providerLock.lock();
                    try {
                        samplerEntered.countDown();
                        assertTrue(await(readQueue));
                        server.getQueueMaxBytes();
                    } catch (ClosedSelectorException expected) {
                        // On the Java transport shutdown may already have closed the selector.
                    } finally {
                        providerLock.unlock();
                    }
                });
                try {
                    assertTrue(await(samplerEntered));
                    server.stop();
                    assertTrue("SPI close could not acquire the provider lock", closeAcquiredProviderLock.get());
                    assertFalse("SPI close holds the server monitor", closeHeldServerMonitor.get());
                } finally {
                    readQueue.countDown();
                    sample.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
                assertEquals(1, provider.closeCalls);
            } finally {
                server.stop();
            }
        }
    }

    /**
     * Defers a failed shutdown's retry until SPI closure finishes and preserves both failures.
     */
    @Test
    public void closesSpiProviderBeforeAllowingFailedShutdownToRetry() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            ServerConfig config = config();
            AtomicInteger shutdownAttempts = new AtomicInteger();
            IllegalStateException shutdownFailure = new IllegalStateException("First session close failed");
            RpcServer<TestService> server = createServer(loader, discovered, () -> new RpcServer<TestService>(
                    config, new TestService()) {
                /**
                 * Creates an RPC session that fails its first close attempt to exercise shutdown retry.
                 *
                 * @param socket the accepted client socket
                 * @return the session used to simulate the shutdown failure
                 */
                @Override
                public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                    return new RpcSession<TestService, Void>(socket, this) {
                        /**
                         * Records the close attempt and delegates socket cleanup after the first attempt.
                         *
                         * @throws IllegalStateException on the first close attempt
                         */
                        @Override
                        public synchronized void close() {
                            if (shutdownAttempts.incrementAndGet() == 1) {
                                throw shutdownFailure;
                            }
                            super.close();
                        }
                    };
                }
            });
            CloseableRecordingListener provider = discovered.get(0);
            InternalError fatal = new InternalError("Fatal SPI close failed");
            CountDownLatch closeEntered = new CountDownLatch(1);
            CountDownLatch finishClose = new CountDownLatch(1);
            AtomicBoolean closeHeldServerMonitor = new AtomicBoolean();
            provider.closeFailure = fatal;
            provider.onClose = () -> {
                closeHeldServerMonitor.set(Thread.holdsLock(server));
                server.stop();
                closeEntered.countDown();
                await(finishClose);
            };
            server.start();
            try (RpcClient client = new RpcClient(address(config))) {
                assertEquals("active session", client.invoke(echo("active session")));
                FutureTask<Void> firstStop = runInBackground(server::stop);
                try {
                    assertTrue(await(closeEntered));
                    assertFalse("SPI close holds the server monitor", closeHeldServerMonitor.get());
                    runInBackground(server::stop).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    assertEquals(1, shutdownAttempts.get());
                    assertThrows(IllegalThreadStateException.class, server::start);
                    assertThrows(IllegalStateException.class, () -> server.reconfigure(config));
                } finally {
                    finishClose.countDown();
                    ExecutionException failure = assertThrows(ExecutionException.class,
                                                              () -> firstStop.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                    assertSame(fatal, failure.getCause());
                    assertEquals(1, fatal.getSuppressed().length);
                    assertSame(shutdownFailure, fatal.getSuppressed()[0]);
                    server.stop();
                }
                server.stop();
                assertEquals(2, shutdownAttempts.get());
                assertEquals(1, provider.closeCalls);
            } finally {
                server.stop();
            }
        }
    }

    /**
     * Closes the SPI provider outside the server monitor after a stop in either JMX registration.
     */
    @Test
    public void closesSpiProviderAfterStopDuringBeanRegistration() throws Exception {
        for (boolean rpcRegistration : new boolean[]{false, true}) {
            try (URLClassLoader loader = providerLoader(DiscoveredListener.class)) {
                List<CloseableRecordingListener> discovered = new ArrayList<>();
                ServerConfig config = config();
                int port = config.acceptors[0].port;
                RpcServer<TestService> server = createServer(config, loader, discovered);
                CloseableRecordingListener provider = discovered.get(0);
                AtomicBoolean closeHeldServerMonitor = new AtomicBoolean();
                provider.onClose = () -> closeHeldServerMonitor.set(Thread.holdsLock(server));

                MBeanServer beans = ManagementFactory.getPlatformMBeanServer();
                ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=" + port);
                ObjectName rpcPattern = new ObjectName("one.nio.rpc:type=RpcServerMetrics,port=" + port + ",id=*");
                ObjectName stopAtRegistration = rpcRegistration ? rpcPattern : legacyName;
                NotificationListener stopOnRegistration = (notification, handback) -> {
                    if (MBeanServerNotification.REGISTRATION_NOTIFICATION.equals(notification.getType())
                            && stopAtRegistration.apply(((MBeanServerNotification) notification).getMBeanName())) {
                        server.stop();
                    }
                };
                beans.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRegistration, null, null);
                try {
                    server.start();
                    assertEquals(1, provider.closeCalls);
                    assertFalse("SPI close holds the server monitor", closeHeldServerMonitor.get());
                    assertFalse(beans.isRegistered(legacyName));
                    assertTrue(beans.queryNames(rpcPattern, null).isEmpty());
                    assertThrows(IllegalThreadStateException.class, server::start);
                } finally {
                    beans.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRegistration);
                    server.stop();
                }
                assertEquals(1, provider.closeCalls);
            }
        }
    }

    /**
     * Releases the new TLS listener if its synchronous JMX notification requests shutdown.
     */
    @Test
    public void releasesTlsPortWhenStoppedDuringReconfigure() throws Exception {
        Assume.assumeTrue(one.nio.net.Socket.USE_NATIVE_SOCKET);
        class TlsServer extends RpcServer<TestService> {
            TlsServer(ServerConfig config) throws IOException {
                super(config);
            }

            Acceptor acceptor() {
                return acceptor;
            }
        }

        MBeanServer beans = ManagementFactory.getPlatformMBeanServer();
        ObjectName sslPattern = new ObjectName("one.nio.net:type=SslContext,id=*");
        TlsServer server = new TlsServer(config());
        try {
            server.start();
            ServerConfig replacement = config();
            replacement.acceptors[0].ssl = new SslConfig();
            AtomicBoolean stopRequested = new AtomicBoolean();
            NotificationListener stopOnRegistration = (notification, handback) -> {
                if (MBeanServerNotification.REGISTRATION_NOTIFICATION.equals(notification.getType())
                        && sslPattern.apply(((MBeanServerNotification) notification).getMBeanName())
                        && stopRequested.compareAndSet(false, true)) {
                    server.stop();
                }
            };
            beans.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRegistration, null, null);
            try {
                server.reconfigure(replacement);
            } finally {
                beans.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRegistration);
            }

            assertTrue("TLS context registration did not request stop", stopRequested.get());
            Acceptor acceptor = server.acceptor();
            acceptor.syncStart();
            InetAddress address = InetAddress.getByName(replacement.acceptors[0].address);
            int port = replacement.acceptors[0].port;
            assertTrue("The TLS port stayed bound after reconfigure", canBind(address, port));
            assertFalse("The TLS acceptor socket stayed open", acceptor.sockets().iterator().next().isOpen());

            server.stop();
            assertTrue("The TLS port stayed bound after a second stop", canBind(address, port));
        } finally {
            try {
                server.stop();
            } finally {
                // Also release a replacement acceptor leaked by the revision under test.
                Acceptor acceptor = server.acceptor();
                acceptor.shutdown();
                SslContext context = acceptor.sockets().iterator().next().getSslContext();
                if (context != null) {
                    context.close();
                }
            }
        }
    }

    private static boolean canBind(InetAddress address, int port) throws IOException {
        try (ServerSocket socket = new ServerSocket(port, 1, address)) {
            return socket.isBound();
        } catch (BindException e) {
            return false;
        }
    }

    /**
     * Leaves constructor-supplied and explicitly added listeners under the caller's ownership.
     */
    @Test
    public void leavesExplicitListenersUnderCallerOwnership() throws Exception {
        CloseableRecordingListener explicit = new CloseableRecordingListener();
        CloseableRecordingListener added = new CloseableRecordingListener();
        ServerConfig config = config();
        RpcServer<TestService> server = new RpcServer<>(config, new TestService(), Collections.singletonList(explicit));
        server.rpcListeners().add(added);
        server.start();
        try (RpcClient client = new RpcClient(address(config))) {
            assertEquals("explicit listener", client.invoke(echo("explicit listener")));
            explicit.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
            added.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
        } finally {
            server.stop();
        }
        assertEquals(0, explicit.closeCalls);
        assertEquals(0, added.closeCalls);
    }

    /**
     * Still delivers a deferred completion to the captured SPI callback after the provider closes.
     */
    @Test
    public void deliversDeferredSpiCompletionAfterStop() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            BlockingQueue<Runnable> completions = new LinkedBlockingQueue<>();
            ServerConfig config = config();
            RpcServer<TestService> server = createServer(loader, discovered, () -> new RpcServer<TestService>(
                    config, new TestService()) {
                @Override
                public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                    return new RpcSession<TestService, Void>(socket, this) {
                        @Override
                        protected void invoke(Object request, Void meta) {
                            RpcCallContext context = rpcCallContext();
                            context.defer();
                            completions.add(() -> context.complete(CallKind.UNARY, Outcome.SUCCESS));
                        }
                    };
                }
            });
            Runnable complete;
            server.start();
            try (Socket client = new Socket("127.0.0.1", config.acceptors[0].port)) {
                byte[] request = Serializer.serialize(echo("deferred"));
                DataOutputStream out = new DataOutputStream(client.getOutputStream());
                out.writeInt(request.length);
                out.write(request);
                complete = completions.poll(5, TimeUnit.SECONDS);
                assertNotNull(complete);
                discovered.get(0).assertEmpty();
            } finally {
                server.stop();
            }

            CloseableRecordingListener provider = discovered.get(0);
            assertEquals(1, provider.closeCalls);
            complete.run();
            provider.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
            provider.assertEmpty();
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
        }
    }

    /**
     * Continues discovering healthy providers after incompatible classes and failed constructors.
     */
    @Test
    public void continuesDiscoveryAfterProviderFailures() throws Exception {
        try (URLClassLoader loader = providerLoader(
                BrokenListener.class, String.class, LinkageBrokenListener.class, DiscoveredListener.class)) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            ServerConfig config = config();
            RpcServer<TestService> server = createServer(config, loader, discovered);
            server.start();
            try (RpcClient client = new RpcClient(address(config))) {
                assertEquals(1, discovered.size());
                assertEquals("healthy provider", client.invoke(echo("healthy provider")));
                awaitProcessed(server, 1);
                discovered.get(0).assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                discovered.get(0).assertEmpty();
                assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
            } finally {
                server.stop();
            }
        }
    }

    /**
     * Rolls back successful discovery and releases the bound port after a fatal provider failure.
     */
    @Test
    public void propagatesFatalProviderFailure() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class, FatalListener.class)) {
            for (boolean multiAcceptor : new boolean[]{false, true}) {
                List<CloseableRecordingListener> discovered = new ArrayList<>();
                ServerConfig config = config();
                config.multiAcceptor = multiAcceptor;
                InternalError failure = assertThrows(InternalError.class,
                                                     () -> createServer(config, loader, discovered));
                assertEquals("fatal test provider", failure.getMessage());
                assertEquals(1, discovered.size());
                assertEquals(1, discovered.get(0).closeCalls);
                try (ServerSocket rebound = new ServerSocket(config.acceptors[0].port, 1,
                                                             InetAddress.getByName("127.0.0.1"))) {
                    assertTrue(rebound.isBound());
                }
            }
        }
    }

    /**
     * Avoids loading providers when the port is already occupied during base server setup.
     */
    @Test
    public void skipsDiscoveryWhenServerSetupFails() throws Exception {
        try (URLClassLoader loader = providerLoader(DiscoveredListener.class);
             ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            ServerConfig config = config();
            config.acceptors[0].port = occupied.getLocalPort();
            assertThrows(IOException.class, () -> createServer(config, loader, discovered));
            assertTrue(discovered.isEmpty());
        }
    }

    /**
     * Keeps built-in metrics active if the class loader cannot enumerate service descriptors.
     */
    @Test
    public void fallsBackToBuiltInMetricsAfterServiceLookupFails() throws Exception {
        String descriptor = "META-INF/services/" + RpcServerListener.class.getName();
        AtomicInteger attempts = new AtomicInteger();
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (descriptor.equals(name)) {
                    assertTrue("Provider discovery did not advance", attempts.incrementAndGet() < 10);
                    throw new IOException("test service descriptor lookup failed");
                }
                return super.getResources(name);
            }
        };
        ServerConfig config = config();
        RpcServer<TestService> server = createServer(config, loader, new ArrayList<>());
        server.start();
        try (RpcClient client = new RpcClient(address(config))) {
            assertEquals("built-in fallback", client.invoke(echo("built-in fallback")));
            awaitProcessed(server, 1);
            assertTrue(attempts.get() > 0);
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
        } finally {
            server.stop();
        }
    }

    /**
     * Stops a stalled descriptor enumeration while keeping the built-in collector and an earlier provider.
     */
    @Test
    public void stopsAfterRepeatedServiceEnumerationFailures() throws Exception {
        verifyStalledServiceEnumeration(false);
        verifyStalledServiceEnumeration(true);
    }

    private void verifyStalledServiceEnumeration(boolean serviceConfigurationError) throws Exception {
        String descriptor = "META-INF/services/" + RpcServerListener.class.getName();
        AtomicInteger failures = new AtomicInteger();
        try (URLClassLoader providers = providerLoader(DiscoveredListener.class)) {
            ClassLoader loader = new ClassLoader(providers) {
                @Override
                public Enumeration<URL> getResources(String name) throws IOException {
                    Enumeration<URL> resources = super.getResources(name);
                    if (!descriptor.equals(name)) {
                        return resources;
                    }
                    return new Enumeration<URL>() {
                        @Override
                        public boolean hasMoreElements() {
                            if (resources.hasMoreElements()) {
                                return true;
                            }
                            assertTrue("Provider discovery did not stop", failures.incrementAndGet() < 10);
                            if (serviceConfigurationError) {
                                throw new ServiceConfigurationError("test lazy descriptor enumeration failed");
                            }
                            throw new UncheckedIOException(new IOException("test lazy descriptor enumeration failed"));
                        }

                        @Override
                        public URL nextElement() {
                            return resources.nextElement();
                        }
                    };
                }
            };
            List<CloseableRecordingListener> discovered = new ArrayList<>();
            ServerConfig config = config();
            RpcServer<TestService> server = createServer(config, loader, discovered);
            server.start();
            try (RpcClient client = new RpcClient(address(config))) {
                assertTrue(failures.get() > 0);
                assertEquals(1, discovered.size());
                assertEquals("built-in fallback", client.invoke(echo("built-in fallback")));
                awaitProcessed(server, 1);
                assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
                discovered.get(0).assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                discovered.get(0).assertEmpty();
            } finally {
                server.stop();
            }
        }
    }

    /**
     * Starts with no observation or service discovery and retains JMX metrics across collection changes.
     */
    @Test
    public void skipsServiceLookupWithAnExplicitEmptyRegistry() throws Exception {
        String descriptor = "META-INF/services/" + RpcServerListener.class.getName();
        AtomicInteger lookups = new AtomicInteger();
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        ClassLoader loader = new ClassLoader(previous) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (descriptor.equals(name)) {
                    lookups.incrementAndGet();
                }
                return super.getResources(name);
            }
        };
        ServerConfig config = config();
        RpcServer<TestService> server;
        thread.setContextClassLoader(loader);
        try {
            server = new RpcServer<>(config, new TestService(), Collections.emptyList());
        } finally {
            thread.setContextClassLoader(previous);
        }
        server.start();
        try (RpcClient client = new RpcClient(address(config))) {
            MBeanServer beanServer = ManagementFactory.getPlatformMBeanServer();
            ObjectName name = rpcMetricsName(config.acceptors[0].port);
            assertEquals(0L, beanServer.getAttribute(name, "CompletedCalls"));
            assertEquals("no listener", client.invoke(echo("no listener")));
            awaitProcessed(server, 1);
            assertEquals(0, lookups.get());
            assertEmpty(server.rpcMetrics());
            assertEquals(0L, beanServer.getAttribute(name, "CompletedCalls"));

            server.rpcListeners().setDefaultMetricsEnabled(true);
            assertEquals("metrics enabled", client.invoke(echo("metrics enabled")));
            awaitProcessed(server, 2);
            assertEquals(1, server.rpcMetrics().getCompletedCalls(CallKind.UNARY, Outcome.SUCCESS));
            assertEquals(1L, beanServer.getAttribute(name, "CompletedCalls"));
            Object duration = beanServer.getAttribute(name, "TotalDurationSeconds");

            server.rpcListeners().setDefaultMetricsEnabled(false);
            assertEquals(1L, beanServer.getAttribute(name, "CompletedCalls"));
            assertEquals("metrics disabled", client.invoke(echo("metrics disabled")));
            awaitProcessed(server, 3);
            assertEquals(1L, beanServer.getAttribute(name, "CompletedCalls"));
            assertEquals(duration, beanServer.getAttribute(name, "TotalDurationSeconds"));

            server.rpcListeners().setDefaultMetricsEnabled(true);
            assertEquals("metrics re-enabled", client.invoke(echo("metrics re-enabled")));
            awaitProcessed(server, 4);
            assertEquals(2L, beanServer.getAttribute(name, "CompletedCalls"));
            duration = beanServer.getAttribute(name, "TotalDurationSeconds");

            server.rpcListeners().clear();
            assertEquals(2L, beanServer.getAttribute(name, "CompletedCalls"));
            assertEquals("listeners cleared", client.invoke(echo("listeners cleared")));
            awaitProcessed(server, 5);
            assertEquals(2L, beanServer.getAttribute(name, "CompletedCalls"));
            assertEquals(duration, beanServer.getAttribute(name, "TotalDurationSeconds"));

            ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=" + config.acceptors[0].port);
            assertEquals(5L, beanServer.getAttribute(legacyName, "RequestsProcessed"));
            beanServer.invoke(legacyName, "reset", new Object[0], new String[0]);
            assertEquals(0L, beanServer.getAttribute(legacyName, "RequestsProcessed"));
            assertEquals(2L, beanServer.getAttribute(name, "CompletedCalls"));
            assertEquals(duration, beanServer.getAttribute(name, "TotalDurationSeconds"));
        } finally {
            server.stop();
        }
    }

    private static RpcCallEvent completedStream(String name, long elapsedNanos) {
        RpcOperation operation = new RpcOperation("Catalog", name, "");
        return new RpcCallEvent() {
            @Override
            public RpcServer<?> server() {
                return null;
            }

            @Override
            public RpcOperation operation() {
                return operation;
            }

            @Override
            public CallKind kind() {
                return CallKind.STREAM;
            }

            @Override
            public Outcome outcome() {
                return Outcome.FAILURE;
            }

            @Override
            public long elapsedNanos() {
                return elapsedNanos;
            }
        };
    }

    private URLClassLoader providerLoader(Class<?>... providers) throws IOException {
        Path root = temp.newFolder().toPath();
        Path services = Files.createDirectories(root.resolve("META-INF/services"));
        StringBuilder descriptor = new StringBuilder();
        for (Class<?> provider : providers) {
            descriptor.append(provider.getName()).append('\n');
        }
        Files.write(services.resolve(RpcServerListener.class.getName()),
                    descriptor.toString().getBytes(StandardCharsets.UTF_8));
        return new URLClassLoader(new URL[]{root.toUri().toURL()}, getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(LinkageBrokenListener.class.getName())) {
                    throw new NoClassDefFoundError("missing dependency of test provider");
                }
                return super.loadClass(name, resolve);
            }
        };
    }

    private static RpcServer<TestService> createServer(ServerConfig config, ClassLoader loader,
                                                       List<CloseableRecordingListener> discovered) throws Exception {
        return createServer(loader, discovered, () -> new RpcServer<>(config, new TestService()));
    }

    private static RpcServer<TestService> createServer(ClassLoader loader, List<CloseableRecordingListener> discovered,
                                                       Callable<RpcServer<TestService>> factory) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        DISCOVERED.set(discovered);
        try {
            return factory.call();
        } finally {
            DISCOVERED.remove();
            thread.setContextClassLoader(previous);
        }
    }

    private static ServerConfig config() throws IOException {
        int port = SocketUtil.getFreePort();
        return ConfigParser.parse("selectors: 1\ncloseSessions: true\nacceptors:\n"
                                          + " - address: 127.0.0.1\n   port: " + port, ServerConfig.class);
    }

    private static ConnectionString address(ServerConfig config) {
        return new ConnectionString("127.0.0.1:" + config.acceptors[0].port + "?readTimeout=5000");
    }

    private static RemoteCall echo(String response) throws NoSuchMethodException {
        return new RemoteCall(TestService.class.getMethod("echo", String.class), response);
    }

    private static void awaitProcessed(RpcServer<?> server, long count) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (server.getRequestsProcessed() < count && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertEquals(count, server.getRequestsProcessed());
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static FutureTask<Void> runInBackground(Runnable action) {
        FutureTask<Void> task = new FutureTask<>(action, null);
        Thread thread = new Thread(task, "rpc-spi-lifecycle-test");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    private static void assertEmpty(InMemoryRpcServerMetrics metrics) {
        for (CallKind kind : CallKind.values()) {
            for (Outcome outcome : Outcome.values()) {
                assertEquals(0, metrics.getCompletedCalls(kind, outcome));
                assertEquals(0.0, metrics.getTotalDurationSeconds(kind, outcome), 0.0);
            }
        }
        for (ParseStage stage : ParseStage.values()) {
            assertEquals(0, metrics.getParseErrors(stage));
        }
    }

    private static class CloseableRecordingListener extends RecordingListener implements AutoCloseable {
        private int closeCalls;
        private Error closeFailure;
        private Runnable onClose;

        /**
         * Records the close attempt and runs the configured close action, if present.
         *
         * @throws Error if the test configures a failure to raise after the close action
         */
        @Override
        public void close() {
            closeCalls++;
            if (onClose != null) {
                onClose.run();
            }
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    /**
     * Public provider instantiated by ServiceLoader from the test descriptor.
     */
    public static final class DiscoveredListener extends CloseableRecordingListener {
        /**
         * Records this discovered instance for assertions after the server starts.
         */
        public DiscoveredListener() {
            DISCOVERED.get().add(this);
        }
    }

    /**
     * A second provider instantiated from the same service descriptor.
     */
    public static final class OtherDiscoveredListener extends CloseableRecordingListener {
        /**
         * Records this discovered instance for assertions after the server starts.
         */
        public OtherDiscoveredListener() {
            DISCOVERED.get().add(this);
        }
    }

    /**
     * A provider whose class fails to load through the test class loader.
     */
    public static final class LinkageBrokenListener extends RecordingListener {
    }

    /**
     * Public provider whose constructor fails during discovery.
     */
    public static final class BrokenListener extends RecordingListener {
        /**
         * Supplies a provider construction failure during discovery.
         */
        public BrokenListener() {
            throw new AssertionError("provider constructor failed");
        }
    }

    /**
     * Public provider whose construction raises a fatal JVM error.
     */
    public static final class FatalListener extends RecordingListener {
        /**
         * Simulates a fatal error during provider construction.
         */
        public FatalListener() {
            throw new InternalError("fatal test provider");
        }
    }

}
