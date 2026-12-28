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
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.management.MBeanAttributeInfo;
import javax.management.MBeanServerDelegate;
import javax.management.MBeanServerNotification;
import javax.management.NotificationListener;
import javax.management.ObjectName;

import org.junit.Test;

import one.nio.net.SocketUtil;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.server.ServerConfig;
import one.nio.server.ServerMXBean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Checks RPC server lifecycle, session statistics and JMX registration.
 */
public class RpcServerLifecycleTest extends RpcMetricsTestSupport {
    /**
     * Preserves the legacy server bean and gives each RPC server its own read-only metrics bean.
     */
    @Test
    public void registersIndependentMetricsForServersOnPortZero() throws Exception {
        ObjectName rpcPattern = new ObjectName(RPC_METRICS + ",port=0,id=*");
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=0");

        RecordingListener listener = new RecordingListener();
        ObjectName firstName;
        ObjectName secondName;
        RpcServer<?> second = new RpcServer<>(config(0, 0));
        try {
            CustomRpcServer first = new CustomRpcServer(config(0, 0), listener);
            try {
                assertTrue(MBEAN_SERVER.queryNames(rpcPattern, null).isEmpty());
                first.start();
                firstName = rpcMetricsName(0);
                assertEquals("custom", MBEAN_SERVER.getAttribute(legacyName, "Marker"));
                assertEquals(0L, MBEAN_SERVER.getAttribute(legacyName, "RequestsProcessed"));
                try (Client client = new Client(first)) {
                    client.send(call("echo", String.class, "ok"));
                    assertEquals("ok", client.readResponse());
                    listener.assertCompletion(CallKind.UNARY, Outcome.SUCCESS);
                }
                assertEquals(1L, MBEAN_SERVER.getAttribute(firstName, "CompletedCalls"));
                MBeanAttributeInfo[] attributes = MBEAN_SERVER.getMBeanInfo(firstName).getAttributes();
                assertEquals(6, attributes.length);
                for (MBeanAttributeInfo attribute : attributes) {
                    assertTrue(attribute.getName(), attribute.isReadable());
                    assertFalse(attribute.getName(), attribute.isWritable());
                }

                second.start();
                Set<ObjectName> names = MBEAN_SERVER.queryNames(rpcPattern, null);
                assertEquals(2, names.size());
                assertTrue(names.contains(firstName));
                secondName = names.stream().filter(name -> !name.equals(firstName)).findFirst().get();
                assertEquals(1L, MBEAN_SERVER.getAttribute(firstName, "CompletedCalls"));
                assertEquals(0L, MBEAN_SERVER.getAttribute(secondName, "CompletedCalls"));
            } finally {
                first.stop();
            }
            assertFalse(MBEAN_SERVER.isRegistered(firstName));
            assertEquals(0L, MBEAN_SERVER.getAttribute(secondName, "CompletedCalls"));
        } finally {
            second.stop();
        }
        assertFalse(MBEAN_SERVER.isRegistered(secondName));
    }

    /**
     * Checks that a stop during legacy MXBean registration leaves both beans unregistered.
     */
    @Test
    public void leavesNoMetricsWhenStoppedDuringServerBeanRegistration() throws Exception {
        int port = SocketUtil.getFreePort();
        ServerConfig config = config(0, 0);
        config.acceptors[0].port = port;
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=" + port);
        ObjectName rpcPattern = new ObjectName(RPC_METRICS + ",port=" + port + ",id=*");

        RpcServer<?> server = new RpcServer<>(config);
        AtomicInteger stops = new AtomicInteger();
        NotificationListener stopOnRegistration = (notification, handback) -> {
            if (MBeanServerNotification.REGISTRATION_NOTIFICATION.equals(notification.getType())
                    && legacyName.equals(((MBeanServerNotification) notification).getMBeanName())) {
                server.stop();
                stops.incrementAndGet();
            }
        };
        try {
            MBEAN_SERVER.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRegistration, null, null);
            try {
                server.start();
            } finally {
                MBEAN_SERVER.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRegistration);
            }
            assertEquals(1, stops.get());
            assertFalse(MBEAN_SERVER.isRegistered(legacyName));
            assertTrue(MBEAN_SERVER.queryNames(rpcPattern, null).isEmpty());

            server.stop();
            assertThrows(IllegalThreadStateException.class, server::start);
            assertFalse(MBEAN_SERVER.isRegistered(legacyName));
            assertTrue(MBEAN_SERVER.queryNames(rpcPattern, null).isEmpty());
        } finally {
            server.stop();
            for (ObjectName name : MBEAN_SERVER.queryNames(rpcPattern, null)) {
                MBEAN_SERVER.unregisterMBean(name);
            }
        }
    }

    /**
     * Removes the second server's beans when replacing the shared server MXBean requests its stop.
     */
    @Test
    public void leavesNoMetricsWhenStoppedWhileReplacingServerBean() throws Exception {
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=0");
        ObjectName rpcPattern = new ObjectName(RPC_METRICS + ",port=0,id=*");
        RpcServer<?> first = new RpcServer<>(config(0, 0));
        try {
            first.start();
            ObjectName firstName = rpcMetricsName(0);
            RpcServer<?> second = new RpcServer<>(config(0, 0));
            try {
                AtomicBoolean stopRequested = new AtomicBoolean();
                NotificationListener stopOnRemoval = (notification, handback) -> {
                    if (MBeanServerNotification.UNREGISTRATION_NOTIFICATION.equals(notification.getType())
                            && legacyName.equals(((MBeanServerNotification) notification).getMBeanName())
                            && stopRequested.compareAndSet(false, true)) {
                        second.stop();
                    }
                };
                MBEAN_SERVER.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRemoval, null, null);
                try {
                    second.start();
                } finally {
                    MBEAN_SERVER.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnRemoval);
                }

                assertTrue("The shared bean replacement did not request stop", stopRequested.get());
                assertFalse("Shared MXBean still registered", MBEAN_SERVER.isRegistered(legacyName));
                assertEquals(Collections.singleton(firstName), MBEAN_SERVER.queryNames(rpcPattern, null));

                second.stop();
                assertFalse(MBEAN_SERVER.isRegistered(legacyName));
                assertEquals(Collections.singleton(firstName), MBEAN_SERVER.queryNames(rpcPattern, null));
            } finally {
                second.stop();
            }
        } finally {
            first.stop();
        }
    }

    /**
     * Checks that stopping a server before its first start prevents it from starting later.
     */
    @Test
    public void rejectsFirstStartAfterStop() throws Exception {
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=0");
        ObjectName rpcPattern = new ObjectName(RPC_METRICS + ",port=0,id=*");
        RpcServer<?> server = new RpcServer<>(config(0, 0));
        server.stop();

        assertThrows(IllegalThreadStateException.class, server::start);
        assertFalse(MBEAN_SERVER.isRegistered(legacyName));
        assertTrue(MBEAN_SERVER.queryNames(rpcPattern, null).isEmpty());
    }

    /**
     * Checks that shutdown is terminal before its synchronous JMX notification is delivered.
     */
    @Test
    public void rejectsLifecycleChangesDuringAndAfterStop() throws Exception {
        int port = SocketUtil.getFreePort();
        ServerConfig config = config(0, 0);
        config.acceptors[0].port = port;
        config.closeSessions = false;
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=" + port);
        RpcServer<?> server = new RpcServer<>(config);
        try {
            server.start();
            ObjectName rpcName = rpcMetricsName(port);
            config.keepAlive = 10_000;
            server.reconfigure(config);
            assertEquals(10_000L, server.getKeepAlive());

            AtomicReference<Boolean> legacyBeanAfterNestedStop = new AtomicReference<>();
            AtomicReference<Exception> startFailure = new AtomicReference<>();
            AtomicReference<Exception> reconfigureFailure = new AtomicReference<>();
            NotificationListener stopOnUnregistration = (notification, handback) -> {
                if (MBeanServerNotification.UNREGISTRATION_NOTIFICATION.equals(notification.getType())
                        && rpcName.equals(((MBeanServerNotification) notification).getMBeanName())) {
                    server.stop();
                    legacyBeanAfterNestedStop.set(MBEAN_SERVER.isRegistered(legacyName));
                    try {
                        server.start();
                    } catch (RuntimeException e) {
                        startFailure.set(e);
                    }
                    try {
                        server.reconfigure(config);
                    } catch (IOException | RuntimeException e) {
                        reconfigureFailure.set(e);
                    }
                }
            };
            MBEAN_SERVER.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnUnregistration, null, null);
            try {
                server.stop();
            } finally {
                MBEAN_SERVER.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, stopOnUnregistration);
            }

            assertEquals(Boolean.TRUE, legacyBeanAfterNestedStop.get());
            assertTrue("Start failure: " + startFailure.get(),
                       startFailure.get() instanceof IllegalThreadStateException);
            assertTrue("Reconfigure failure: " + reconfigureFailure.get(),
                       reconfigureFailure.get() instanceof IllegalStateException);
            assertThrows(IllegalThreadStateException.class, server::start);
            assertThrows(IllegalStateException.class, () -> server.reconfigure(config));
            assertFalse(MBEAN_SERVER.isRegistered(legacyName));
            assertFalse(MBEAN_SERVER.isRegistered(rpcName));
        } finally {
            server.stop();
        }
    }

    /**
     * Retries a failed session close without unregistering a replacement server's MXBean.
     */
    @Test
    public void resumesFailedStopWithoutRemovingReplacementBean() throws Exception {
        ServerConfig config = config(0, 0);
        IllegalStateException failure = new IllegalStateException("Session close failed");
        AtomicInteger attempts = new AtomicInteger();
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config, new TestService(), event -> null) {
            /**
             * Creates a session whose first close fails before releasing the socket.
             */
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    /**
                     * Reports the controlled failure once, then closes the actual session.
                     */
                    @Override
                    public synchronized void close() {
                        if (attempts.incrementAndGet() == 1) {
                            throw failure;
                        }
                        super.close();
                    }
                };
            }
        };
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=0");
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("echo", String.class, "ok"));
            assertEquals("ok", client.readResponse());
            ObjectName rpcName = rpcMetricsName(0);
            assertSame(failure, assertThrows(IllegalStateException.class, server::stop));
            assertFalse(MBEAN_SERVER.isRegistered(legacyName));
            assertFalse(MBEAN_SERVER.isRegistered(rpcName));
            assertThrows(IllegalThreadStateException.class, server::start);
            assertThrows(IllegalStateException.class, () -> server.reconfigure(config));

            RpcServer<?> replacement = new RpcServer<>(config(0, 0));
            try {
                replacement.start();
                server.stop();
                server.stop();
                assertEquals(2, attempts.get());
                client.assertClosed();
                assertTrue(MBEAN_SERVER.isRegistered(legacyName));
                assertThrows(RejectedExecutionException.class, () -> server.asyncExecute(server::incRequestsProcessed));
            } finally {
                replacement.stop();
            }
        } finally {
            server.stop();
        }
    }

    /**
     * Reads selector statistics from an RPC listener and queue statistics through the server MXBean.
     */
    @Test
    public void readsServerStatisticsForAnActiveRpcSession() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        BlockingQueue<Long> operationsFromCallback = new LinkedBlockingQueue<>();
        RpcServerListener listener = event -> {
            if (calls.incrementAndGet() == 2) {
                operationsFromCallback.add(event.server().getSelectorOperations());
            }
            return null;
        };
        TestRpcServer<TestService> server = new TestRpcServer<TestService>(config(0, 0), new TestService(), listener) {
            /**
             * Creates a session with a known queue sample for the server MXBean.
             */
            @Override
            public RpcSession<TestService, ?> createSession(one.nio.net.Socket socket) {
                return new RpcSession<TestService, Void>(socket, this) {
                    /**
                     * Reports one queued item of 42 bytes.
                     */
                    @Override
                    public synchronized void getQueueStats(long[] stats) {
                        stats[0] = 1;
                        stats[1] = 42;
                    }
                };
            }
        };
        ObjectName legacyName = new ObjectName("one.nio.server:type=Server,port=0");
        server.start();
        try (Client client = new Client(server)) {
            client.send(call("echo", String.class, "first"));
            assertEquals("first", client.readResponse());
            client.send(call("echo", String.class, "second"));
            assertEquals("second", client.readResponse());

            Long operations = operationsFromCallback.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertNotNull(operations);
            assertTrue(operations > 0);
            assertTrue((long) MBEAN_SERVER.getAttribute(legacyName, "SelectorOperations") > 0);
            assertEquals(42L, MBEAN_SERVER.getAttribute(legacyName, "QueueMaxBytes"));
            assertEquals(42L, MBEAN_SERVER.getAttribute(legacyName, "QueueAvgBytes"));
            server.reset();
            assertEquals(0L, server.getRequestsProcessed());
            assertEquals(2L, server.rpcMetrics().getCompletedCalls());
        } finally {
            server.stop();
        }
    }

    /**
     * Management contract supplied by an application subclass.
     */
    public interface CustomRpcServerMXBean extends ServerMXBean {
        /**
         * Reads an attribute owned by the subclass.
         *
         * @return the subclass marker
         */
        String getMarker();
    }

    private static final class CustomRpcServer extends TestRpcServer<TestService> implements CustomRpcServerMXBean {
        CustomRpcServer(ServerConfig config, RpcServerListener listener) throws IOException {
            super(config, new TestService(), listener);
        }

        @Override
        public String getMarker() {
            return "custom";
        }
    }
}
