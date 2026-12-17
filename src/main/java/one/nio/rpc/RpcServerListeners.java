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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.ParseStage;

/**
 * Maintains the listener registrations for one RPC server. Calls observe the registrations
 * present at call start and keep the resulting completion listeners through completion.
 * Parse errors observe the registrations present when the error is reported. Warnings for
 * observation failures are limited to one per second for each of classification, start,
 * completion and parse error delivery on this server.
 *
 * @see RpcServer#rpcListeners()
 */
public final class RpcServerListeners {
    private static final Logger log = LoggerFactory.getLogger(RpcServerListeners.class);
    private static final int MAX_CONSECUTIVE_DISCOVERY_FAILURES = 8;
    private static final long WARNING_INTERVAL_NANOS = 1_000_000_000L;
    private static final int FAILURE_PHASE_COUNT = FailurePhase.values().length;
    private static final RpcServerListener[] EMPTY = new RpcServerListener[0];

    private final AtomicReferenceArray<Long> lastWarningNanos = new AtomicReferenceArray<>(FAILURE_PHASE_COUNT);
    private final InMemoryRpcServerMetrics metrics = new InMemoryRpcServerMetrics();
    private volatile RpcServerListener[] listeners = EMPTY;

    // Populated during construction and drained by the owner of RpcServer's stop attempt.
    private List<AutoCloseable> providersToClose;

    enum FailurePhase {
        CLASSIFICATION("RPC request classification failed"),
        START("RPC server listener failed on call start"),
        COMPLETION("RPC server listener failed on call completion"),
        PARSE_ERROR("RPC server listener failed on parse error");

        final String message;

        FailurePhase(String message) {
            this.message = message;
        }
    }

    RpcServerListeners() {
        setDefaultMetricsEnabled(true);
    }

    RpcServerListeners(Collection<? extends RpcServerListener> listeners) {
        for (RpcServerListener listener : Objects.requireNonNull(listeners, "listeners")) {
            add(listener);
        }
    }

    /**
     * Adds a listener for subsequent call starts and parse errors. Adding the same instance
     * again leaves its existing registration in place. Adding a listener does not transfer
     * ownership to the server. This method is thread-safe.
     *
     * @param listener the non-null listener to add
     * @throws NullPointerException if the listener is null
     */
    public synchronized void add(RpcServerListener listener) {
        addIfAbsent(listener);
    }

    private boolean addIfAbsent(RpcServerListener listener) {
        Objects.requireNonNull(listener, "listener");
        if (indexOf(listener) >= 0) {
            return false;
        }
        RpcServerListener[] updated = Arrays.copyOf(listeners, listeners.length + 1);
        updated[updated.length - 1] = listener;
        listeners = updated;
        return true;
    }

    /**
     * Removes a listener by identity. Calls that already started still notify their captured
     * completion listeners. A removed SPI provider remains owned by the server until it stops.
     * This method is thread-safe.
     *
     * @param listener the non-null listener to remove
     * @return true if the listener was registered
     * @throws NullPointerException if the listener is null
     */
    public synchronized boolean remove(RpcServerListener listener) {
        Objects.requireNonNull(listener, "listener");
        int index = indexOf(listener);
        if (index < 0) {
            return false;
        }
        RpcServerListener[] updated = Arrays.copyOf(listeners, listeners.length - 1);
        System.arraycopy(listeners, index + 1, updated, index, updated.length - index);
        listeners = updated;
        return true;
    }

    /**
     * Enables or disables built-in metrics collection for subsequent call starts and parse
     * errors. Calls that already started keep their captured completion listeners. This
     * method preserves accumulated values and is idempotent and thread-safe.
     *
     * @param enabled true to enable collection, false to disable it
     */
    public void setDefaultMetricsEnabled(boolean enabled) {
        if (enabled) {
            add(metrics.listener());
        } else {
            remove(metrics.listener());
        }
    }

    /**
     * Removes all registrations, including the built-in collector and discovered providers.
     * Calls that already started still notify their captured completion listeners.
     * Subsequent call starts and parse errors have no listeners until a listener is added
     * or built-in metrics are enabled.
     * Discovered providers remain owned by the server until it stops. This method is thread-safe.
     */
    public synchronized void clear() {
        listeners = EMPTY;
    }

    /**
     * Reports whether the registry currently has any listeners.
     *
     * @return true when there are no registrations
     */
    public boolean isEmpty() {
        return listeners.length == 0;
    }

    private int indexOf(RpcServerListener listener) {
        for (int i = 0; i < listeners.length; i++) {
            if (listeners[i] == listener) {
                return i;
            }
        }
        return -1;
    }

    InMemoryRpcServerMetrics metrics() {
        return metrics;
    }

    RpcServerListener[] snapshot() {
        return listeners;
    }

    CallListener onCallStarted(RpcServerListener listener, RpcCallEvent event) {
        try {
            return listener.onCallStarted(event);
        } catch (Throwable e) {
            onObservationFailure(FailurePhase.START, e);
            return null;
        }
    }

    void onCallCompleted(CallListener listener, RpcCallEvent event) {
        try {
            listener.onCallCompleted(event);
        } catch (Throwable e) {
            onObservationFailure(FailurePhase.COMPLETION, e);
        }
    }

    void onParseError(RpcServer<?> server, ParseStage stage) {
        for (RpcServerListener listener : listeners) {
            try {
                listener.onParseError(server, stage);
            } catch (Throwable e) {
                onObservationFailure(FailurePhase.PARSE_ERROR, e);
            }
        }
    }

    void onObservationFailure(FailurePhase phase, Throwable failure) {
        rethrowFatal(failure);
        if (log.isWarnEnabled() && tryAcquireWarning(phase, System.nanoTime())) {
            log.warn(phase.message, failure);
        }
    }

    boolean tryAcquireWarning(FailurePhase phase, long now) {
        int index = phase.ordinal();
        Long previous = lastWarningNanos.get(index);
        return (previous == null || now - previous >= WARNING_INTERVAL_NANOS)
                && lastWarningNanos.compareAndSet(index, previous, now);
    }

    @SuppressWarnings("removal")
    private static void rethrowFatal(Throwable e) {
        if (e instanceof VirtualMachineError) {
            throw (VirtualMachineError) e;
        }
        if (e instanceof ThreadDeath) {
            throw (ThreadDeath) e;
        }
    }

    private static void rethrowFatalDiscoveryFailure(Throwable e) {
        // ServiceLoader can wrap a provider failure, including a failed class initializer.
        Throwable cause = e instanceof ServiceConfigurationError ? e.getCause() : e;
        rethrowFatal(cause instanceof ExceptionInInitializerError ? cause.getCause() : cause);
    }

    boolean hasProvidersToClose() {
        return providersToClose != null;
    }

    @SuppressWarnings("removal")
    void closeProviders() {
        List<AutoCloseable> providers = providersToClose;
        providersToClose = null;
        if (providers == null) {
            return;
        }

        Error fatal = null;
        for (AutoCloseable provider : providers) {
            try {
                provider.close();
            } catch (VirtualMachineError | ThreadDeath e) {
                if (fatal == null) {
                    fatal = e;
                }
            } catch (Throwable e) {
                log.warn("Cannot close RPC server listener provider {}", provider.getClass().getName(), e);
            }
        }
        if (fatal != null) {
            throw fatal;
        }
    }

    void loadProviders() {
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                loader = RpcServerListener.class.getClassLoader();
            }
            Iterator<RpcServerListener> providers = ServiceLoader.load(RpcServerListener.class, loader).iterator();
            int consecutiveFailures = 0;
            while (consecutiveFailures < MAX_CONSECUTIVE_DISCOVERY_FAILURES) {
                try {
                    if (!providers.hasNext()) {
                        return;
                    }
                    RpcServerListener provider = providers.next();
                    if (addIfAbsent(provider) && provider instanceof AutoCloseable) {
                        if (providersToClose == null) {
                            providersToClose = new ArrayList<>();
                        }
                        providersToClose.add((AutoCloseable) provider);
                    }
                    consecutiveFailures = 0;
                } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                    rethrowFatalDiscoveryFailure(e);
                    // Either iterator operation may fail after consuming a provider or without advancing.
                    consecutiveFailures++;
                    log.warn("Cannot load RPC server listener provider", e);
                }
            }
            log.warn("Stopped RPC server listener discovery after {} consecutive failures",
                     MAX_CONSECUTIVE_DISCOVERY_FAILURES);
        } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
            rethrowFatalDiscoveryFailure(e);
            log.warn("Cannot initialize RPC server listener discovery", e);
        }
    }
}
