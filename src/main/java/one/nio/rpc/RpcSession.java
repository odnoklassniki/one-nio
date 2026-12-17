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
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import one.nio.http.Request;
import one.nio.net.ProxyProtocol;
import one.nio.net.Session;
import one.nio.net.Socket;
import one.nio.rpc.RpcServerListener.CallKind;
import one.nio.rpc.RpcServerListener.CallListener;
import one.nio.rpc.RpcServerListener.Outcome;
import one.nio.rpc.RpcServerListener.ParseStage;
import one.nio.rpc.RpcServerListeners.FailurePhase;
import one.nio.rpc.stream.RpcStreamImpl;
import one.nio.rpc.stream.StreamProxy;
import one.nio.serial.CalcSizeStream;
import one.nio.serial.DataStream;
import one.nio.serial.DeserializeStream;
import one.nio.serial.MethodSerializer;
import one.nio.serial.Repository;
import one.nio.serial.SerializeStream;
import one.nio.serial.SerializerNotFoundException;
import one.nio.util.Utf8;

public class RpcSession<S, M> extends Session {
    protected static final Logger logSerialize = LoggerFactory.getLogger("one-serializer-logger");
    protected static final int BUFFER_SIZE = 8000;
    protected static final byte HTTP_REQUEST_UID = (byte) Repository.get(Request.class).uid();

    private static final long INCOMPLETE_HTTP_HEADER = Long.MIN_VALUE;

    private static final ThreadLocal<RpcCall> currentCall = new ThreadLocal<>();

    protected final RpcServer<S> server;
    protected InetSocketAddress peer;
    protected boolean proxyProtocol;
    protected byte[] buffer;
    protected int bytesRead;
    protected int requestSize;
    protected long requestStartTime;

    private boolean httpRequest;
    private boolean httpHeaderSizeErrorReported;

    public RpcSession(Socket socket, RpcServer<S> server) {
        super(socket);
        this.server = server;
        this.peer = socket.getRemoteAddress();
        this.buffer = new byte[BUFFER_SIZE];
    }

    @Override
    protected void processRead(byte[] unusedBuffer) throws Exception {
        byte[] buffer = this.buffer;
        int requestSize = this.requestSize;

        // Read 4-bytes header
        if (requestSize == 0) {
            if (proxyProtocol) {
                parseProxyProtocol();
            }

            if (bytesRead < 4 && (bytesRead += super.read(buffer, bytesRead, 4 - bytesRead)) < 4) {
                return;
            }

            requestSize = RpcPacket.getSize(buffer);
            httpRequest = requestSize >= RpcPacket.HTTP_GET && RpcPacket.isHttpHeader(requestSize);
            if (httpRequest) {
                // Looks like HTTP request - try to parse as HTTP
                bytesRead += super.read(buffer, bytesRead, BUFFER_SIZE - bytesRead);
                long httpSize;
                try {
                    httpSize = parseHttpHeader(buffer, bytesRead);
                } catch (RuntimeException e) {
                    server.rpcListeners().onParseError(server, ParseStage.HTTP_HEADER);
                    throw e;
                }
                if (httpSize == INCOMPLETE_HTTP_HEADER) {
                    return;
                }
                requestSize = (int) httpSize;
                if (requestSize < 0) {
                    // Let the next read reject the converted header through the legacy path.
                    httpHeaderSizeErrorReported = true;
                    server.rpcListeners().onParseError(server, ParseStage.HTTP_HEADER);
                    return;
                }
            } else {
                bytesRead = 0;
            }

            try {
                RpcPacket.checkReadSize(requestSize, socket);
            } catch (IOException e) {
                if (httpHeaderSizeErrorReported) {
                    httpHeaderSizeErrorReported = false;
                } else {
                    server.rpcListeners().onParseError(server, httpRequest ? ParseStage.HTTP_HEADER : ParseStage.FRAME);
                }
                throw e;
            }
            if (requestSize > buffer.length) {
                this.buffer = buffer = expandBuffer(requestSize);
            }

            this.requestSize = requestSize;
            this.requestStartTime = selector.lastWakeupTime();
        }

        // Read request
        int remaining = requestSize - bytesRead;
        try {
            bytesRead += super.read(buffer, bytesRead, remaining);
        } catch (IndexOutOfBoundsException | IOException e) {
            if (httpRequest && remaining < 0) {
                server.rpcListeners().onParseError(server, ParseStage.HTTP_HEADER);
            }
            throw e;
        }
        if (bytesRead < requestSize) {
            return;
        }

        // Request is complete - deserialize it
        M meta = onRequestRead();
        this.bytesRead = 0;
        this.requestSize = 0;

        final Object request;
        try {
            request = new DeserializeStream(buffer, requestSize).readObject();
        } catch (SerializerNotFoundException e) {
            runUnobserved(() -> writeResponse(e));
            return;
        } catch (Exception e) {
            runUnobserved(() -> {
                ParseStage stage = httpRequest ? ParseStage.HTTP_HEADER : ParseStage.DESERIALIZATION;
                server.rpcListeners().onParseError(server, stage);
                handleDeserializationException(e);
            });
            server.incRequestsRejected();
            return;
        } finally {
            if (requestSize > BUFFER_SIZE) {
                this.buffer = new byte[BUFFER_SIZE];
            }
        }

        RpcCall call = startCall(request, meta);
        final boolean async;
        try {
            async = isAsyncRequest(request);
        } catch (Throwable e) {
            if (call != null) {
                call.complete(null, Outcome.FAILURE);
            }
            throw e;
        }

        if (async) {
            try {
                server.asyncExecute(new AsyncRequest(request, meta, call));
            } catch (RejectedExecutionException e) {
                dispatchRequest(request, meta, call, e);
                server.incRequestsRejected();
                return;
            } catch (Throwable e) {
                if (call != null) {
                    call.complete(null, Outcome.FAILURE);
                }
                throw e;
            }
        } else {
            dispatchRequest(request, meta, call, null);
        }
        server.incRequestsProcessed();
    }

    private RpcCall startCall(Object request, M meta) {
        RpcServerListeners registry = server.rpcListeners();
        RpcServerListener[] listeners = registry.snapshot();
        if (listeners.length == 0) {
            return null;
        }
        RpcCallInfo info;
        try {
            info = classifyRequest(request, meta);
        } catch (Throwable e) {
            registry.onObservationFailure(FailurePhase.CLASSIFICATION, e);
            return null;
        }
        if (info == null) {
            return null;
        }
        RpcCall call = new RpcCall(this, info, listeners);
        return call.firstListener == null ? null : call;
    }

    /**
     * Classifies a successfully parsed request before listener callbacks and worker selection.
     * This hook runs on the selector when the call has listener registrations. A custom transport
     * can exclude its control requests or supply the identity and kind of a known operation.
     * Use stable identities from the transport's routing table.
     * Use {@link RpcCallInfo#UNKNOWN} to observe an unresolved request and bind the operation later
     * through {@link #rpcCallContext()}.
     * <p>
     * The default implementation excludes the built-in serializer exchange. It identifies regular
     * {@link RemoteCall}s with a standard {@link MethodSerializer} and leaves other calls unresolved.
     * If classification fails, the server proceeds with the request without observing it and logs a
     * rate-limited warning. {@link VirtualMachineError} and {@link ThreadDeath} propagate.
     *
     * @param request parsed request
     * @param meta    metadata returned by {@link #onRequestRead()}
     * @return request classification, or null to exclude it from observation
     */
    protected RpcCallInfo classifyRequest(Object request, M meta) {
        if (request != null && request.getClass() == RemoteCall.class) {
            MethodSerializer<?> serializer = ((RemoteCall) request).serializer();
            if (Repository.provide.equals(serializer) || Repository.request.equals(serializer)) {
                return null;
            }
            if (serializer != null && serializer.getClass() == MethodSerializer.class) {
                return serializer.rpcCallInfo();
            }
        }
        return RpcCallInfo.UNKNOWN;
    }

    private void parseProxyProtocol() throws IOException {
        InetSocketAddress originalAddress = ProxyProtocol.parse(socket, buffer);
        if (originalAddress != null) {
            peer = originalAddress;
        }
        proxyProtocol = false;
    }

    private byte[] expandBuffer(int requestSize) {
        byte[] newBuffer = new byte[requestSize];
        System.arraycopy(buffer, 0, newBuffer, 0, bytesRead);
        return newBuffer;
    }

    private static long parseHttpHeader(byte[] buffer, int bytesRead) {
        int contentLength = 0;
        int lineStart = 4;
        for (int i = 4; i < bytesRead; i++) {
            // Parse line by line
            if (buffer[i] == '\n') {
                if (buffer[i - 1] == '\n' || buffer[i - 1] == '\r' && buffer[i - 2] == '\n') {
                    // Make HTTP request deserializable with the standard DeserializeStream
                    buffer[0] = HTTP_REQUEST_UID;
                    int totalSize = i + 1 + contentLength;
                    return totalSize;
                } else if (i - lineStart > 16 && startsWith(buffer, lineStart, "content-length: ")) {
                    int end = buffer[i - 1] == '\r' ? i - 1 : i;
                    contentLength = (int) Utf8.parseLong(buffer, lineStart + 16, end - (lineStart + 16));
                }
                lineStart = i + 1;
            }
        }

        // The headers are not yet complete. Return error if the buffer is already full.
        return bytesRead < BUFFER_SIZE ? INCOMPLETE_HTTP_HEADER : Integer.MAX_VALUE;
    }

    private static boolean startsWith(byte[] buffer, int from, String s) {
        int length = s.length();
        for (int i = 0; i < length; i++) {
            // Make letters case-insensitive
            if ((buffer[from + i] | 32) != s.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    protected boolean isAsyncRequest(Object request) {
        return server.getWorkersUsed();
    }

    // To be overridden
    protected M onRequestRead() {
        return null;
    }

    protected int writeResponse(Object response) throws IOException {
        CalcSizeStream css = new CalcSizeStream();
        css.writeObject(response);
        int responseSize = css.count();
        RpcPacket.checkWriteSize(responseSize);
        byte[] buffer = new byte[responseSize + 4];

        try {
            DataStream ds = css.hasCycles() ? new SerializeStream(buffer, css.capacity()) : new DataStream(buffer);
            ds.writeInt(responseSize);
            ds.writeObject(response);
        } catch (IOException | RuntimeException e) {
            logSerialize.warn("Exception while serializing: {}", response, e);
            return writeResponse(new NotSerializableException(e.getMessage()));
        }
        super.write(buffer, 0, buffer.length);
        RpcCall call = activeCall();
        if (call != null) {
            call.complete(call.rejected ? null : CallKind.UNARY,
                          response instanceof Exception ? Outcome.FAILURE : Outcome.SUCCESS);
        }
        return responseSize;
    }

    protected void streamCommunicate(StreamProxy streamProxy) throws IOException {
        Outcome outcome = Outcome.FAILURE;
        try {
            outcome = communicate(streamProxy);
        } finally {
            RpcCall call = activeCall();
            if (call != null) {
                call.complete(CallKind.STREAM, outcome);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Outcome communicate(StreamProxy<?, ?> streamProxy) throws IOException {
        if (selector != null) {
            selector.disable(this);
        }

        socket.setBlocking(true);
        socket.setTos(Socket.IPTOS_THROUGHPUT);
        socket.writeFully(RpcPacket.STREAM_HEADER_ARRAY, 0, 4);

        RpcStreamImpl<?, ?> stream;
        try (RpcStreamImpl<?, ?> resource = stream = new RpcStreamImpl<>(socket)) {
            streamProxy.handler.communicate(resource);
            streamProxy.bytesRead = resource.getBytesRead();
            streamProxy.bytesWritten = resource.getBytesWritten();
        } catch (ClassNotFoundException e) {
            close();
            throw new IOException(e);
        } catch (Throwable e) {
            close();
            throw e;
        }

        socket.setTos(0);
        socket.setBlocking(false);

        if (selector != null) {
            selector.enable(this);
        }

        return stream.isInvalidated() ? Outcome.FAILURE : Outcome.SUCCESS;
    }

    /**
     * Invokes a parsed request. The default implementation invokes the requested Java method
     * and hands off its reply or runs its stream.
     * <p>
     * If an override returns normally before replying, without deferring or reporting an outcome,
     * the server records {@link Outcome#UNKNOWN} and ends the measured duration at return.
     * A later direct call to {@link #writeResponse(Object)} from another request's handler on
     * the same session can complete the observation for that other request.
     * To observe a deferred reply, capture the context and call {@link RpcCallContext#defer()}
     * before handing off the work. Run inherited response and stream hooks through
     * {@link #finishRpcCall(RpcCallContext, RpcCompletion)}.
     * For example, an override with an application-owned {@code executor} and a prepared
     * {@code response} can hand off the write as follows.
     *
     * <pre>{@code
     * RpcCallContext context = rpcCallContext();
     * context.defer();
     * executor.execute(() -> {
     *     try {
     *         finishRpcCall(context, () -> writeResponse(response));
     *     } catch (Exception e) {
     *         handleException(e);
     *     }
     * });
     * }</pre>
     *
     * @param request the parsed request
     * @param meta    metadata returned by {@link #onRequestRead()}
     * @throws Exception if executing the request or handing off its response throws
     */
    protected void invoke(Object request, M meta) throws Exception {
        RemoteCall remoteCall = (RemoteCall) request;
        Method method = remoteCall.method();
        RpcCall call = activeCall();
        if (method != null && call != null) {
            call.inferOperation(method);
        }

        Object response = method.invoke(server.service, remoteCall.args());
        if (response instanceof StreamProxy) {
            if (call != null) {
                call.setKind(CallKind.STREAM);
            }
            streamCommunicate((StreamProxy) response);
        } else {
            writeResponse(response);
        }
    }

    protected void handleDeserializationException(Exception e) throws IOException {
        writeResponse(e);
        log.error("Cannot deserialize request from " + getRemoteHost(), e);
    }

    protected void handleRejectedExecution(RejectedExecutionException e, Object request) throws IOException {
        writeResponse(e);
        log.error("RejectedExecutionException for request: " + request);
    }

    /**
     * Gets the observation context for the current invocation or rejection hook. Use it to bind
     * a routed operation or report a custom response. For work handed to another thread, call
     * {@link RpcCallContext#defer()} before the handoff and pass the context to that thread.
     *
     * @return the context, or an inert context outside an observed dispatch
     */
    protected final RpcCallContext rpcCallContext() {
        RpcCall call = activeCall();
        if (call == null) {
            return RpcCallContext.UNOBSERVED;
        }
        if (call.context == null) {
            call.context = new RpcCallContext(call);
        }
        return call.context;
    }

    /**
     * Runs the work that hands off or terminates a deferred call. Inherited response and stream
     * hooks observe this call during the action, including serialization fallback. Any call
     * previously active on the current thread is restored when the action exits. If the hooks do
     * not report a result and the action does not complete the context explicitly, normal return
     * reports {@link Outcome#UNKNOWN} and ends the measured duration. An exception reports
     * {@link Outcome#FAILURE} unless an outcome was already recorded. A worker rejection always
     * reports {@link Outcome#REJECTED}, including when the action fails.
     * <p>
     * The action runs even when there are no observers or an outcome was already recorded.
     * The transport is responsible for sending the response once.
     *
     * @param context    context captured on the original dispatch thread after calling
     *                   {@link RpcCallContext#defer()}
     * @param completion action that hands off the response or terminates the call
     * @throws NullPointerException     if either argument is null
     * @throws IllegalArgumentException if an observed context belongs to another session
     * @throws IllegalStateException    if an observed call was not deferred
     * @throws Exception                if the completion action fails
     */
    protected final void finishRpcCall(RpcCallContext context, RpcCompletion completion) throws Exception {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(completion, "completion");
        RpcCall call = context.call;
        if (call == null) {
            runUnobserved(completion);
            return;
        }
        if (call.session != this) {
            throw new IllegalArgumentException("RPC call belongs to another session");
        }
        if (!call.deferred) {
            throw new IllegalStateException("RPC call was not deferred");
        }

        RpcCall previous = currentCall.get();
        currentCall.set(call);
        Outcome outcome = Outcome.FAILURE;
        try {
            completion.finish();
            outcome = Outcome.UNKNOWN;
        } finally {
            currentCall.set(previous);
            call.complete(null, outcome);
        }
    }

    private void runUnobserved(RpcCompletion action) throws Exception {
        RpcCall previous = activeCall();
        if (previous == null) {
            action.finish();
            return;
        }

        // A pre-dispatch reply can be sent from a nested read while another call is observed.
        currentCall.set(null);
        try {
            action.finish();
        } finally {
            currentCall.set(previous);
        }
    }

    /**
     * Hands off a response or terminates a deferred invocation while its observation context
     * is attached to the current thread.
     */
    @FunctionalInterface
    protected interface RpcCompletion {
        /**
         * Runs the completion action.
         *
         * @throws Exception if the action fails
         */
        void finish() throws Exception;
    }

    private RpcCall activeCall() {
        RpcCall call = currentCall.get();
        return call != null && call.session == this ? call : null;
    }

    private void dispatchRequest(Object request, M meta, RpcCall call, RejectedExecutionException rejection)
            throws Exception {
        RpcCall previous = currentCall.get();
        if (call != null) {
            call.rejected = rejection != null;
        } else if (previous == null || previous.session != this) {
            invokeOrReject(request, meta, rejection);
            return;
        }

        // A null call masks an observed outer invocation on the same session.
        currentCall.set(call);
        Outcome outcome = Outcome.FAILURE;
        try {
            invokeOrReject(request, meta, rejection);
            outcome = Outcome.UNKNOWN;
        } finally {
            currentCall.set(previous);
            if (call != null && (!call.deferred || outcome == Outcome.FAILURE)) {
                call.complete(null, outcome);
            }
        }
    }

    private void invokeOrReject(Object request, M meta, RejectedExecutionException rejection) throws Exception {
        if (rejection == null) {
            invoke(request, meta);
        } else {
            handleRejectedExecution(rejection, request);
        }
    }

    /**
     * Lets a custom invocation or rejection handler control observation of its current call.
     * Use the context on the dispatch thread until calling {@link #defer()}. A deferred context
     * may then be handed to other threads using normal safe publication. The first completion
     * wins, and later changes to the operation or kind have no effect.
     */
    protected static final class RpcCallContext {
        private static final RpcCallContext UNOBSERVED = new RpcCallContext(null);

        private final RpcCall call;

        private RpcCallContext(RpcCall call) {
            this.call = call;
        }

        /**
         * Binds the registered operation chosen by the transport, replacing any earlier identity.
         *
         * @param operation registered operation
         * @throws NullPointerException if the operation is null
         */
        public void bindOperation(RpcOperation operation) {
            Objects.requireNonNull(operation, "operation");
            if (call != null) {
                call.bindOperation(operation);
            }
        }

        /**
         * Transfers responsibility for completion to the caller. Invoke this on the dispatch
         * thread before handing work to another thread. Use
         * {@link RpcSession#finishRpcCall(RpcCallContext, RpcCompletion)} for inherited response
         * and stream hooks, or report completion explicitly after a custom response or terminal
         * failure. If the invocation or rejection hook throws, dispatch reports
         * {@link Outcome#FAILURE} for an invocation or {@link Outcome#REJECTED} for a worker
         * rejection, unless another completion has already won. This method has no effect
         * on unobserved or already completed calls.
         */
        public void defer() {
            if (call != null && !call.deferred && call.session.activeCall() == call && call.firstListener != null) {
                call.deferred = true;
            }
        }

        /**
         * Completes observation after sending a custom response or terminating the invocation.
         * Pass {@link Outcome#UNKNOWN} to end observation when the eventual RPC result is unknown.
         * The observed duration ends at this report if it provides the first completion.
         * Arguments are validated even if observation is disabled. A worker rejection always
         * reports {@link Outcome#REJECTED}. For a deferred call, concurrent and repeated calls
         * to this method produce at most one completion.
         *
         * @param kind    final kind
         * @param outcome observed outcome
         * @throws NullPointerException if either argument is null
         */
        public void complete(CallKind kind, Outcome outcome) {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(outcome, "outcome");
            if (call != null) {
                call.complete(kind, outcome);
            }
        }
    }

    private static final class RpcCall implements RpcCallEvent {
        private final RpcSession<?, ?> session;
        private final long startedAtNanos;
        private CallListener firstListener;
        private CallListener secondListener;
        private CallListener[] remainingListeners;
        private RpcCallContext context;

        private RpcOperation operation;
        private CallKind kind;
        private Outcome outcome;
        private long elapsedNanos;
        private boolean rejected;
        private boolean deferred;

        RpcCall(RpcSession<?, ?> session, RpcCallInfo info, RpcServerListener[] listeners) {
            this.session = session;
            this.operation = info.operation;
            this.kind = info.kind;

            RpcServerListeners registry = session.server.rpcListeners();
            int count = 0;
            for (RpcServerListener listener : listeners) {
                CallListener completion = registry.onCallStarted(listener, this);
                if (completion == null) {
                    continue;
                }
                if (count == 0) {
                    firstListener = completion;
                } else if (count == 1) {
                    secondListener = completion;
                } else {
                    if (remainingListeners == null) {
                        remainingListeners = new CallListener[listeners.length - 2];
                    }
                    remainingListeners[count - 2] = completion;
                }
                count++;
            }
            this.startedAtNanos = count == 0 ? 0 : System.nanoTime();
        }

        @Override
        public RpcServer<?> server() {
            return session.server;
        }

        @Override
        public RpcOperation operation() {
            return operation;
        }

        @Override
        public CallKind kind() {
            return kind;
        }

        @Override
        public Outcome outcome() {
            return outcome;
        }

        @Override
        public long elapsedNanos() {
            return elapsedNanos;
        }

        void inferOperation(Method method) {
            if (deferred) {
                synchronized (this) {
                    inferOperationIfMissing(method);
                }
            } else {
                inferOperationIfMissing(method);
            }
        }

        private void inferOperationIfMissing(Method method) {
            if (firstListener != null && operation == null) {
                operation = RpcOperation.forMethod(method);
            }
        }

        void bindOperation(RpcOperation operation) {
            if (deferred) {
                synchronized (this) {
                    if (firstListener != null) {
                        this.operation = operation;
                    }
                }
            } else if (firstListener != null) {
                this.operation = operation;
            }
        }

        void setKind(CallKind kind) {
            if (deferred) {
                synchronized (this) {
                    if (firstListener != null) {
                        this.kind = kind;
                    }
                }
            } else if (firstListener != null) {
                this.kind = kind;
            }
        }

        void complete(CallKind kind, Outcome outcome) {
            CallListener listener;
            if (deferred) {
                synchronized (this) {
                    listener = seal(kind, outcome);
                }
            } else {
                listener = seal(kind, outcome);
            }
            if (listener == null) {
                return;
            }

            CallListener second = secondListener;
            CallListener[] remaining = remainingListeners;
            secondListener = null;
            remainingListeners = null;
            RpcServerListeners registry = session.server.rpcListeners();
            registry.onCallCompleted(listener, this);
            if (second != null) {
                registry.onCallCompleted(second, this);
            }
            if (remaining != null) {
                for (CallListener next : remaining) {
                    if (next == null) {
                        break;
                    }
                    registry.onCallCompleted(next, this);
                }
            }
        }

        private CallListener seal(CallKind kind, Outcome outcome) {
            CallListener listener = firstListener;
            if (listener != null) {
                firstListener = null;
                if (kind != null) {
                    this.kind = kind;
                }
                this.outcome = rejected ? Outcome.REJECTED : outcome;
                this.elapsedNanos = System.nanoTime() - startedAtNanos;
            }
            return listener;
        }
    }

    private class AsyncRequest implements Runnable {
        private final Object request;
        private final M meta;
        private final RpcCall call;

        AsyncRequest(Object request, M meta, RpcCall call) {
            this.request = request;
            this.meta = meta;
            this.call = call;
        }

        @Override
        public void run() {
            try {
                dispatchRequest(request, meta, call, null);
            } catch (Throwable e) {
                handleException(e);
            }
        }
    }
}
