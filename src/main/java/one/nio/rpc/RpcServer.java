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
import java.util.Collection;
import java.util.UUID;

import one.nio.mgt.Management;
import one.nio.net.Socket;
import one.nio.server.RejectedSessionException;
import one.nio.server.SelectorThread;
import one.nio.server.Server;
import one.nio.server.ServerConfig;

/**
 * Serves RPC calls and owns the SPI listeners discovered for this server.
 *
 * @param <S> type of the service handling RPC invocations
 */
public class RpcServer<S> extends Server {
    protected final S service;
    private final RpcServerListeners rpcListeners;
    private final String rpcMetricsName;
    private boolean stopRequested;
    private boolean stopFailed;
    private boolean starting;
    private boolean reconfiguring;

    /**
     * Creates an RPC server whose subclass handles calls without a supplied service.
     *
     * @param config server configuration
     * @throws IOException if server setup fails
     */
    public RpcServer(ServerConfig config) throws IOException {
        this(config, null);
    }

    /**
     * Creates an RPC server with its own in-memory collector and the compatible listeners
     * discovered through {@link java.util.ServiceLoader} using the current thread's context class loader,
     * or the listener interface's class loader when the context class loader is absent.
     * A bounded number of consecutive discovery failures without registering another provider
     * stops discovery. The server keeps the registrations found so far and closes discovered
     * providers that implement {@link AutoCloseable} when it stops.
     *
     * @param config  server configuration
     * @param service target for RPC invocations, or null for subclass dispatch
     * @throws IOException if server setup fails
     */
    public RpcServer(ServerConfig config, S service) throws IOException {
        this(config, service, new RpcServerListeners(), true);
    }

    /**
     * Creates an RPC server with the supplied listeners as its initial registrations.
     * This mode skips SPI discovery and starts with built-in metrics disabled.
     * The server takes a snapshot of the collection in iteration order. The caller remains
     * responsible for closing the supplied listeners. Use
     * {@link RpcServerListeners#setDefaultMetricsEnabled(boolean)} on {@link #rpcListeners()}
     * to enable built-in metrics.
     *
     * @param config    server configuration
     * @param service   target for RPC invocations, or null for subclass dispatch
     * @param listeners initial listener registrations
     * @throws IOException          if server setup fails
     * @throws NullPointerException if the collection or any listener is null
     */
    public RpcServer(ServerConfig config, S service, Collection<? extends RpcServerListener> listeners) throws IOException {
        this(config, service, new RpcServerListeners(listeners), false);
    }

    private RpcServer(ServerConfig config, S service, RpcServerListeners listeners,
                      boolean discoverProviders) throws IOException {
        super(config);
        this.service = service;
        this.rpcListeners = listeners;
        try {
            this.rpcMetricsName = "one.nio.rpc:type=RpcServerMetrics,port=" + port + ",id=" + UUID.randomUUID();
            if (discoverProviders) {
                listeners.loadProviders();
            }
        } catch (RuntimeException | Error e) {
            try {
                closeUnstartedServer();
            } finally {
                listeners.closeProviders();
            }
            throw e;
        }
    }

    private void closeUnstartedServer() {
        // Server.stop() also unregisters the base MXBean by port. This server has not registered it.
        acceptor.shutdown();
        // MultiAcceptor shuts down its selector but leaves the bound sockets open.
        for (Socket socket : acceptor.sockets()) {
            if (socket.isOpen()) {
                socket.close();
            }
        }
        for (SelectorThread selector : selectors) {
            selector.shutdown();
        }
    }

    /**
     * Starts the server and then registers its built-in RPC metrics in the platform MBean server
     * if shutdown has yet to begin.
     * The port in the MXBean name comes from the initial configuration and remains the same
     * after {@link #reconfigure(ServerConfig)}.
     * A stop requested by a synchronous JMX notification runs after the outermost lifecycle
     * operation finishes, even if startup fails. See {@link #stop()} for failure handling.
     *
     * @throws IllegalThreadStateException if the server has already started or shutdown has begun
     */
    @Override
    public void start() {
        boolean closeProviders = false;
        Throwable startFailure = null;
        Throwable shutdownFailure = null;
        try {
            synchronized (this) {
                if (stopRequested) {
                    throw new IllegalThreadStateException("RPC server is stopping or has stopped");
                }
                if (starting) {
                    throw new IllegalThreadStateException("RPC server is already starting");
                }
                starting = true;
                try {
                    super.start();
                    if (!stopRequested) {
                        Management.registerMXBean(rpcMetrics(), rpcMetricsName);
                    }
                } catch (RuntimeException | Error failure) {
                    startFailure = failure;
                    throw failure;
                } finally {
                    starting = false;
                    if (!reconfiguring && stopRequested) {
                        closeProviders = rpcListeners.hasProvidersToClose();
                        shutdownFailure = stopServer(true, closeProviders);
                    }
                }
            }
        } finally {
            if (closeProviders || shutdownFailure != null) {
                finishStop(closeProviders, startFailure, shutdownFailure);
            }
        }
    }

    /**
     * Applies the new server configuration and keeps the original port in the RPC MXBean name.
     * A stop requested by a synchronous JMX notification runs after the outermost lifecycle
     * operation finishes, even if applying the configuration fails. See {@link #stop()} for
     * failure handling.
     *
     * @param config new server configuration
     * @throws IOException           if applying the configuration fails
     * @throws IllegalStateException if shutdown has begun
     */
    @Override
    public void reconfigure(ServerConfig config) throws IOException {
        boolean closeProviders = false;
        Throwable reconfigureFailure = null;
        Throwable shutdownFailure = null;
        try {
            synchronized (this) {
                if (stopRequested) {
                    throw new IllegalStateException("RPC server is stopping or has stopped");
                }
                boolean alreadyReconfiguring = reconfiguring;
                reconfiguring = true;
                try {
                    super.reconfigure(config);
                } catch (IOException | RuntimeException | Error failure) {
                    reconfigureFailure = failure;
                    throw failure;
                } finally {
                    reconfiguring = alreadyReconfiguring;
                    if (!starting && !reconfiguring && stopRequested) {
                        closeProviders = rpcListeners.hasProvidersToClose();
                        shutdownFailure = stopServer(true, closeProviders);
                    }
                }
            }
        } finally {
            if (closeProviders || shutdownFailure != null) {
                finishStop(closeProviders, reconfigureFailure, shutdownFailure);
            }
        }
    }

    /**
     * Unregisters the built-in RPC metrics, stops the server, and closes the SPI providers
     * it owns. Concurrent calls wait for an in-progress server shutdown attempt. SPI provider
     * closure runs outside the server monitor. Reentrant calls during shutdown, calls during
     * provider closure, and calls after successful shutdown have no effect. A failed shutdown
     * can be retried once the attempt and any pending provider closure finish.
     * A reentrant stop requested during {@link #start()} or {@link #reconfigure(ServerConfig)} runs
     * after the outermost lifecycle operation finishes. Shutdown failure propagates from
     * that operation or from this method for a direct stop. If the lifecycle operation also
     * failed, its failure takes precedence unless only the shutdown failure is an {@link Error}.
     * The other failure is suppressed. Nonfatal provider close failures are logged. A fatal
     * provider close error takes precedence, with any lifecycle and shutdown failures suppressed.
     * Already captured completion callbacks can run concurrently with or after provider closure.
     */
    @Override
    public void stop() {
        boolean closeProviders;
        Throwable shutdownFailure;
        synchronized (this) {
            if (stopRequested && !stopFailed) {
                return;
            }
            boolean firstAttempt = !stopRequested;
            stopRequested = true;
            stopFailed = false;
            if (starting || reconfiguring) {
                return;
            }
            closeProviders = firstAttempt && rpcListeners.hasProvidersToClose();
            shutdownFailure = stopServer(firstAttempt, closeProviders);
        }
        finishStop(closeProviders, null, shutdownFailure);
    }

    // Called with the server monitor held, before closing the SPI providers.
    private Throwable stopServer(boolean firstAttempt, boolean closeProviders) {
        try {
            if (firstAttempt) {
                Management.unregisterMXBean(rpcMetricsName);
            }
            super.stop();
        } catch (RuntimeException | Error failure) {
            if (!closeProviders) {
                stopFailed = true;
            }
            return failure;
        }
        return null;
    }

    private void finishStop(boolean closeProviders, Throwable lifecycleFailure, Throwable shutdownFailure) {
        Throwable closeFailure = null;
        if (closeProviders) {
            try {
                rpcListeners.closeProviders();
            } catch (RuntimeException | Error failure) {
                closeFailure = failure;
            } finally {
                // No retry may enter while provider closure is in progress.
                if (shutdownFailure != null) {
                    synchronized (this) {
                        stopFailed = true;
                    }
                }
            }
        }

        Throwable failure = lifecycleFailure;
        if (shutdownFailure != null) {
            if (lifecycleFailure != null
                    && (!(shutdownFailure instanceof Error) || lifecycleFailure instanceof Error)) {
                suppress(lifecycleFailure, shutdownFailure);
            } else {
                suppress(shutdownFailure, lifecycleFailure);
                failure = shutdownFailure;
            }
        }
        if (closeFailure != null) {
            suppress(closeFailure, shutdownFailure);
            if (failure != shutdownFailure) {
                suppress(closeFailure, failure);
            }
            failure = closeFailure;
        }
        if (failure != lifecycleFailure) {
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            throw (RuntimeException) failure;
        }
    }

    private static void suppress(Throwable failure, Throwable suppressed) {
        if (suppressed != null && suppressed != failure) {
            failure.addSuppressed(suppressed);
        }
    }

    public final S service() {
        return service;
    }

    /**
     * Returns the registry of this server's RPC listeners.
     *
     * @return the non-null registry for this server
     */
    public final RpcServerListeners rpcListeners() {
        return rpcListeners;
    }

    /**
     * Returns a read-only view of this server's built-in metrics. Collection is enabled by
     * default for servers that discover listeners through SPI. Use
     * {@link RpcServerListeners#setDefaultMetricsEnabled(boolean)} on {@link #rpcListeners()}
     * to change collection without resetting the recorded values.
     *
     * @return the non-null metrics for this server
     */
    public final InMemoryRpcServerMetrics rpcMetrics() {
        return rpcListeners.metrics();
    }

    @Override
    public RpcSession<S, ?> createSession(Socket socket) throws RejectedSessionException {
        return new RpcSession<>(socket, this);
    }
}
