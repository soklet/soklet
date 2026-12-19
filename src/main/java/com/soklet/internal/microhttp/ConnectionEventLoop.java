package com.soklet.internal.microhttp;

import org.jspecify.annotations.NonNull;
import com.soklet.internal.HelperThreads;

import com.soklet.MetricsCollector.TransportFailureReason;
import com.soklet.HttpDate;
import com.soklet.StreamTerminationReason;
import com.soklet.StreamingResponseCanceledException;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static com.soklet.internal.ObjectIdentity.sameInstance;

/**
 * This class represents an independent, threaded event loop for managing a group of connections.
 * It has its own selector, direct off-heap byte buffer, timeout queue, task queue, and state-per-connection.
 * <p>
 * ConnectionEventLoop instances are managed by a parent EventLoop.
 *
 * <p>
 * The diagram below outlines the various connection states.
 *
 * <pre>
 *                                                   Write Complete Non-Persistent
 *                                   Write     +--------------------------------------------+
 *                                   Complete  |                                            |
 *              Read                 Request   |                Write                       |
 *              Partial              Pipelined |                Partial                     |
 *              +-----+                +-----+ |                +-----+                     |
 *              |     |                |     | |                |     |    Write            |
 *              |     v                |     v |                |     v    Complete         v
 *            +-+--------+  Read-     ++-------+-+  Write-    +-+--------+ Non-       +----------+
 *    Accept  |          |  Complete  |          |  Partial   |          | Persist.   |          |
 * ---------->| READABLE +----------->| DISPATCH +----------->| WRITABLE +----------->|  CLOSED  |
 *            |          |            |          |            |          |            |          |
 *            +----+-----+            +----------+ Write      +-+---+----+            +----------+
 *                 |                        ^      Complete     |   |
 *                 |                        |      Request      |   |
 *                 |                        |      Pipelined    |   |
 *                 |                        +-------------------+   |
 *                 |                                                |
 *                 +------------------------------------------------+
 *                               Write Complete Persistent
 * </pre>
 */
class ConnectionEventLoop {
    private static final long MAX_RESPONSE_BYTES_PER_WRITE_TURN = 1024L * 1024L;
    private static final int MAX_QUEUED_TASKS_PER_TURN = 256;
    private static final int MAX_REMOTE_CLOSE_CAUSE_DEPTH = 32;
    // A completed closing response must survive unread client data (RFC 9112,
    // section 9.6), without allowing a peer to retain a connection indefinitely.
    private static final @NonNull Duration MAX_LINGERING_CLOSE_DURATION = Duration.ofSeconds(1);
    private static final long MAX_LINGERING_CLOSE_BYTES = 16L * 1024L * 1024L;

    @FunctionalInterface
    private interface ThrowingTask {
        void run() throws Exception;
    }

    private static final class PendingRegistration {
        final @NonNull SocketChannel socketChannel;
        final EventLoop.@NonNull ConnectionAdmission admission;
        final @NonNull AtomicBoolean claimed;

        private PendingRegistration(@NonNull SocketChannel socketChannel, EventLoop.@NonNull ConnectionAdmission admission) {
            this.socketChannel = socketChannel;
            this.admission = admission;
            this.claimed = new AtomicBoolean();
        }

        private boolean claim() {
            return claimed.compareAndSet(false, true);
        }

        private void closeAndRelease() {
            CloseUtils.closeQuietly(socketChannel);
            admission.release();
        }
    }

    private enum DispatchState {
        HANDLING,
        RESPONSE_PENDING,
        INVALID_RESPONSE_PENDING,
        PREPARING,
        COMMITTED,
        CANCELED
    }

    private enum ResponseDisposition {
        ACCEPTED,
        CANCELED,
        DUPLICATE
    }

    private static final class ResponseOffer {
        final @NonNull ResponseDisposition disposition;
        final @NonNull StreamTerminationReason discardReason;
        final @Nullable Throwable discardCause;

        private ResponseOffer(@NonNull ResponseDisposition disposition, @NonNull StreamTerminationReason discardReason,
                              @Nullable Throwable discardCause) {
            this.disposition = disposition;
            this.discardReason = discardReason;
            this.discardCause = discardCause;
        }
    }

    private static final class DispatchCancellation {
        final @Nullable MicrohttpResponse pendingResponse;

        private DispatchCancellation(@Nullable MicrohttpResponse pendingResponse) {
            this.pendingResponse = pendingResponse;
        }
    }

    /**
     * The ownership ticket for one handler dispatch. Handler callbacks may arrive from any thread, so all
     * state transitions are synchronized on this object. Connection-level references are still changed only
     * by the event-loop thread.
     */
    private static final class InFlightDispatch {
        final @NonNull MicrohttpRequest request;
        final boolean monitorClientDisconnects;
        final boolean closeConnectionOnInputEnd;
        private @NonNull DispatchState state;
        private @Nullable MicrohttpResponse pendingResponse;
        private @Nullable StreamTerminationReason cancelationReason;
        private @Nullable Throwable cancelationCause;

        private InFlightDispatch(@NonNull MicrohttpRequest request, boolean monitorClientDisconnects,
                                 boolean closeConnectionOnInputEnd) {
            this.request = request;
            this.monitorClientDisconnects = monitorClientDisconnects;
            this.closeConnectionOnInputEnd = closeConnectionOnInputEnd;
            this.state = DispatchState.HANDLING;
        }

        private synchronized @NonNull ResponseOffer offerResponse(@NonNull MicrohttpResponse response) {
            if (state == DispatchState.HANDLING) {
                pendingResponse = response;
                state = DispatchState.RESPONSE_PENDING;
                return new ResponseOffer(ResponseDisposition.ACCEPTED, StreamTerminationReason.INTERNAL_ERROR, null);
            }

            if (state == DispatchState.CANCELED) {
                StreamTerminationReason reason = cancelationReason == null
                        ? StreamTerminationReason.UNKNOWN
                        : cancelationReason;
                return new ResponseOffer(ResponseDisposition.CANCELED, reason, cancelationCause);
            }

            return new ResponseOffer(ResponseDisposition.DUPLICATE, StreamTerminationReason.INTERNAL_ERROR, null);
        }

        private synchronized @NonNull ResponseOffer offerNullResponse() {
            if (state == DispatchState.HANDLING) {
                state = DispatchState.INVALID_RESPONSE_PENDING;
                return new ResponseOffer(ResponseDisposition.ACCEPTED, StreamTerminationReason.INTERNAL_ERROR, null);
            }

            if (state == DispatchState.CANCELED) {
                StreamTerminationReason reason = cancelationReason == null
                        ? StreamTerminationReason.UNKNOWN
                        : cancelationReason;
                return new ResponseOffer(ResponseDisposition.CANCELED, reason, cancelationCause);
            }

            return new ResponseOffer(ResponseDisposition.DUPLICATE, StreamTerminationReason.INTERNAL_ERROR, null);
        }

        private synchronized @Nullable MicrohttpResponse beginPreparation() {
            if (state != DispatchState.RESPONSE_PENDING) {
                return null;
            }

            MicrohttpResponse response = pendingResponse;
            pendingResponse = null;
            state = DispatchState.PREPARING;
            return response;
        }

        private synchronized void commit() {
            if (state != DispatchState.PREPARING) {
                throw new IllegalStateException("Cannot commit response from dispatch state " + state);
            }

            state = DispatchState.COMMITTED;
        }

        private synchronized @Nullable DispatchCancellation cancel(@NonNull StreamTerminationReason reason,
                                                                    @Nullable Throwable cause) {
            if (state == DispatchState.COMMITTED || state == DispatchState.CANCELED) {
                return null;
            }

            MicrohttpResponse response = pendingResponse;
            pendingResponse = null;
            cancelationReason = reason;
            cancelationCause = cause;
            state = DispatchState.CANCELED;
            return new DispatchCancellation(response);
        }

        private synchronized boolean shouldMonitorClientDisconnects() {
            return monitorClientDisconnects
                    && (state == DispatchState.HANDLING
                    || state == DispatchState.RESPONSE_PENDING
                    || state == DispatchState.INVALID_RESPONSE_PENDING);
        }
    }

    private final @NonNull Options options;
    private final @NonNull Logger logger;
    private final @NonNull Handler handler;
    private final @NonNull AtomicLong connectionCounter;
    private final @NonNull AtomicBoolean stop;
    private final @NonNull AtomicBoolean draining;
    private final @NonNull Consumer<@NonNull Throwable> unexpectedTerminationHandler;
    private final @NonNull Runnable terminationHandler;
    private final @NonNull TransportFailureObserver transportFailureObserver;

    private final @NonNull Scheduler timeoutQueue;
    private final @NonNull Queue<@NonNull Runnable> taskQueue;
    private final @NonNull Queue<@NonNull PendingRegistration> pendingRegistrations;
    private final @NonNull ByteBuffer buffer;
    private final @NonNull Selector selector;
    private final @NonNull Thread thread;
    private final @NonNull AtomicInteger connectionCount;
    private final @NonNull Random batchOrder = new Random(42L);
    private final @NonNull AtomicInteger pendingRegistrationCount;
    private final @NonNull AtomicBoolean registrationsClosed;
    private final @NonNull Object lifecycleLock;
    private boolean started;
    private boolean closedBeforeStart;

    ConnectionEventLoop(
            @NonNull Options options,
            @NonNull Logger logger,
            @NonNull Handler handler,
            @NonNull AtomicLong connectionCounter,
            @NonNull AtomicBoolean stop,
            @NonNull AtomicBoolean draining,
            @NonNull Consumer<@NonNull Throwable> unexpectedTerminationHandler,
            @NonNull Runnable terminationHandler,
            @NonNull TransportFailureObserver transportFailureObserver) throws IOException {
        this.options = options;
        this.logger = logger;
        this.handler = handler;
        this.connectionCounter = connectionCounter;
        this.stop = stop;
        this.draining = draining;
        this.unexpectedTerminationHandler = unexpectedTerminationHandler;
        this.terminationHandler = terminationHandler;
        this.transportFailureObserver = transportFailureObserver;
        for (Header header : options.earlyErrorResponseHeaders()) {
            if (!validEarlyErrorHeader(header))
                throw new IllegalArgumentException("Invalid early-error response header.");
        }

        connectionCount = new AtomicInteger();
        pendingRegistrationCount = new AtomicInteger();
        registrationsClosed = new AtomicBoolean();
        timeoutQueue = new Scheduler();
        taskQueue = new ConcurrentLinkedQueue<>();
        pendingRegistrations = new ConcurrentLinkedQueue<>();
        buffer = ByteBuffer.allocateDirect(options.readBufferSize());
        Selector openedSelector = Selector.open();
        Thread eventLoopThread;
        try {
            eventLoopThread = HelperThreads.platform(this::run, "connection-event-loop");
            eventLoopThread.setDaemon(false);
        } catch (RuntimeException | Error throwable) {
            CloseUtils.closeQuietly(openedSelector);
            throw throwable;
        }
        selector = openedSelector;
        thread = eventLoopThread;
        lifecycleLock = new Object();
    }

    private class Connection {
        static final @NonNull String HTTP_1_0 = "HTTP/1.0";
        static final @NonNull String HTTP_1_1 = "HTTP/1.1";

        static final @NonNull String HEADER_CONNECTION = "Connection";
        static final @NonNull String HEADER_CONTENT_LENGTH = "Content-Length";
        static final @NonNull String HEADER_TRANSFER_ENCODING = "Transfer-Encoding";

        static final @NonNull String KEEP_ALIVE = "Keep-Alive";
        static final @NonNull String CLOSE = "close";
        static final @NonNull String CHUNKED = "chunked";

        static final byte @NonNull [] CONTINUE_RESPONSE =
                "HTTP/1.1 100 Continue\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII);

        final @NonNull SocketChannel socketChannel;
        final @NonNull SelectionKey selectionKey;
        final @NonNull ByteTokenizer byteTokenizer;
        final @NonNull String id;
        final @Nullable SocketAddress peerAddress;
        final @Nullable InetSocketAddress remoteAddress;
        final EventLoop.@NonNull ConnectionAdmission admission;
        @NonNull RequestParser requestParser;
        @Nullable
        WritableSource writableSource;
        @Nullable
        MicrohttpResponse responseInDelivery;
        @Nullable
        ByteBuffer continueResponseBuffer;
        // One reusable timer per connection carries the request-read deadline. Dispatching a request only disarms it, so
        // the common keep-alive cycle neither allocates nor touches the timer queue; a timer that fires before the current
        // deadline queues itself again for that deadline.
        final Scheduler.@NonNull Task requestReadTimer;
        boolean requestReadTimeoutArmed;
        long requestReadTimeoutDeadline;
        @Nullable
        Cancelable responseWriteIdleTimeoutTask;
        @Nullable
        Cancelable lingeringCloseTimeoutTask;
        @Nullable
        InFlightDispatch inFlightDispatch;
        boolean requestReadTimeoutBodyPhase;
        long requestReadTimeoutTokenizerMark;
        boolean responseWriteIdleTimeoutEnabled;
        boolean httpOneDotZero;
        boolean headRequest;
        boolean keepAlive;
        boolean closeAfterResponse;
        boolean requestFullyParsed;
        boolean inputHalfClosed;
        boolean lingeringClose;
        long lingeringCloseBytesDiscarded;
        boolean streamingResponseClosesOnInputEnd;
        Handler.@NonNull StreamingResponseInputPolicy streamingResponseInputPolicy =
                Handler.StreamingResponseInputPolicy.NONE;
        final @NonNull AtomicBoolean writeReadyTaskQueued = new AtomicBoolean();
        boolean unparsedResponsePending;
        int streamingResponseBytesDiscarded;
        final @NonNull AtomicBoolean closed;

        private Connection(@NonNull SocketChannel socketChannel, @NonNull SelectionKey selectionKey,
                           EventLoop.@NonNull ConnectionAdmission admission) throws IOException {
            this.socketChannel = socketChannel;
            this.selectionKey = selectionKey;
            this.peerAddress = socketChannel.getRemoteAddress();
            this.remoteAddress = this.peerAddress instanceof InetSocketAddress address ? address : null;
            byteTokenizer = new ByteTokenizer();
            id = Long.toString(connectionCounter.getAndIncrement());
            this.admission = admission;
            closed = new AtomicBoolean(false);
            requestParser = new RequestParser(byteTokenizer, remoteAddress, options.maxRequestBodySize(),
                    options.maxHeaderCount(), options.maxHeadersSize(), options.maxRequestTargetLength());
            requestReadTimer = timeoutQueue.newTask(this::onRequestReadTimer);
            scheduleRequestReadTimeoutForCurrentParserState();
        }

        private void onRequestReadTimeout() {
            // Policy: close quietly ONLY when no request data is in flight - nothing buffered (e.g. a
            // browser/LB preconnect or a clean idle keep-alive reap) AND no bytes arrived since this wait
            // began (the tokenizer mark was captured when this wait was armed). Anything else - body
            // phase, buffered partial request bytes (including a stalled pipelined request), or bytes that
            // arrived during the wait - is a partial-request timeout and must be recorded; otherwise a
            // slow client could hold connection slots without ever appearing in transport-failure signals.
            if (requestDataInFlight()) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.REQUEST_READ_TIMEOUT)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(
                                new LogEntry("event", "request_timeout"),
                                new LogEntry("id", id));
                    }
                    respondToUnparsedRequest(UnparsedRequestRejection.Reason.REQUEST_READ_TIMEOUT,
                            rawErrorResponse(408, "Request Timeout"),
                            byteTokenizer.rawPosition() + byteTokenizer.remaining());
                }
                return;
            }
            failSafeClose();
        }

        private void runReadableTask() {
            if (closed.get())
                return;
            if (lingeringClose) {
                // This terminal phase has no request/response callbacks left
                // to protect. Do not create even a provisional read-failure
                // observation for ordinary EOF/reset after the final response.
                onReadable();
                return;
            }
            runConnectionTask("read_error", TransportFailureReason.READ_ERROR,
                    this::onReadable);
        }

        private void onReadable() {
            if (lingeringClose) {
                try {
                    readDuringLingeringClose();
                } catch (IOException | RuntimeException failure) {
                    // No request or response remains to cancel. A reset during
                    // this terminal drain simply ends the retained connection.
                    failSafeClose();
                }
                return;
            }

            if (draining.get()) {
                InFlightDispatch dispatch = inFlightDispatch;

                if (dispatch != null) {
                    closeAfterResponse = true;
                    if (!dispatch.shouldMonitorClientDisconnects()) {
                        disableReadInterest();
                        return;
                    }
                    // Keep the explicitly opted-in bounded monitor active until response commitment. This
                    // detects an abortive disconnect and consumes bounded pipelined bytes, avoiding an RST
                    // when graceful drain closes the socket after the active response.
                } else if (writableSource != null) {
                    closeAfterResponse = true;
                    if (streamingResponseInputPolicy == Handler.StreamingResponseInputPolicy.NONE) {
                        disableReadInterest();
                        return;
                    }
                } else {
                    failSafeClose(StreamTerminationReason.SERVER_STOPPING, null);
                    return;
                }
            }

            try {
                doOnReadable();
            } catch (RequestTooLargeException e) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(
                                new LogEntry("event", "exceed_request_max_close"),
                                new LogEntry("id", id),
                                new LogEntry("request_size", Integer.toString(byteTokenizer.size())));
                    }
                    respondToRequestTooLarge(e);
                }
            } catch (ExpectationFailedException e) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.UNKNOWN)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(e,
                                new LogEntry("event", "expectation_failed"),
                                new LogEntry("id", id));
                    }
                    respondToExpectationFailed();
                }
            } catch (MalformedRequestException e) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.MALFORMED_REQUEST)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(e,
                                new LogEntry("event", "malformed_request"),
                                new LogEntry("id", id));
                    }
                    respondToMalformedRequest();
                }
            } catch (IOException | RuntimeException e) {
                if (shouldRecordReadFailure(e)) {
                    try (TransportFailureObserver.Observation ignored =
                                 beginTransportFailure(TransportFailureReason.READ_ERROR)) {
                        if (logger.failureEnabled()) {
                            Throwable readFailure = e instanceof SocketChannelIo.SocketIoException
                                    && e.getCause() instanceof IOException socketFailure ? socketFailure : e;
                            logger.logFailure(readFailure,
                                    new LogEntry("event", "read_error"),
                                    new LogEntry("id", id));
                        }
                        closeAfterReadFailure(e);
                    }
                } else {
                    closeAfterReadFailure(e);
                }
            }
        }

        private void closeAfterReadFailure(@NonNull Throwable throwable) {
            InFlightDispatch dispatch = inFlightDispatch;
            if (dispatch != null && dispatch.shouldMonitorClientDisconnects()) {
                failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, throwable);
            } else if (streamingResponseInputPolicy != Handler.StreamingResponseInputPolicy.NONE
                    && writableSource != null) {
                failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, throwable);
            } else {
                failSafeClose();
            }
        }

        private void doOnReadable() throws IOException {
            InFlightDispatch dispatch = inFlightDispatch;
            if (dispatch != null && dispatch.shouldMonitorClientDisconnects()) {
                doOnReadableWhileAwaitingResponse(dispatch);
                return;
            }
            if (streamingResponseInputPolicy != Handler.StreamingResponseInputPolicy.NONE
                    && writableSource != null) {
                doOnReadableDuringStreamingResponse();
                return;
            }
            if (dispatch != null) {
                // onParseRequest leaves a plain read registration in place. Reads stay suspended
                // until a non-monitored response is ready; early input waits in the socket.
                disableReadInterest();
                return;
            }

            buffer.clear();
            int numBytes = SocketChannelIo.read(socketChannel, buffer);
            if (numBytes < 0) {
                if (logger.enabled()) {
                    logger.log(
                            new LogEntry("event", "read_close"),
                            new LogEntry("id", id));
                }
                failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, null);
                return;
            }
            buffer.flip();
            if (logger.enabled()) {
                logger.log(
                        new LogEntry("event", "read_bytes"),
                        new LogEntry("id", id),
                        new LogEntry("read_bytes", Integer.toString(numBytes)),
                        new LogEntry("request_bytes", Long.toString((long) byteTokenizer.remaining() + numBytes)));
            }
            if (requestParser.parse(buffer)) {
                requestFullyParsed = true;
                if (requestParser.observedWireByteCount() > options.maxRequestSize()) {
                    try (TransportFailureObserver.Observation ignored =
                                 beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                        if (logger.failureEnabled()) {
                            logger.logFailure(
                                    new LogEntry("event", "exceed_request_max_close"),
                                    new LogEntry("id", id),
                                    new LogEntry("request_size", Long.toString(requestParser.observedWireByteCount())));
                        }
                        respondToRequestTooLarge(RequestTooLargeException.Reason.CONTENT);
                    }
                    return;
                }
                if (logger.enabled()) {
                    logger.log(
                            new LogEntry("event", "read_request"),
                            new LogEntry("id", id),
                            new LogEntry("request_bytes", Integer.toString(byteTokenizer.remaining())));
                }
                onParseRequest();
            } else {
                if (byteTokenizer.size() > options.maxRequestSize()) {
                    try (TransportFailureObserver.Observation ignored =
                                 beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                        if (logger.failureEnabled()) {
                            logger.logFailure(
                                    new LogEntry("event", "exceed_request_max_close"),
                                    new LogEntry("id", id),
                                    new LogEntry("request_size", Integer.toString(byteTokenizer.size())));
                        }
                        respondToRequestTooLarge(RequestTooLargeException.Reason.CONTENT);
                    }
                } else {
                    onPartialRequestParsed();
                }
            }
        }

        private void doOnReadableWhileAwaitingResponse(@NonNull InFlightDispatch dispatch) throws IOException {
            if (dispatch != inFlightDispatch || !dispatch.shouldMonitorClientDisconnects()) {
                disableReadInterest();
                return;
            }

            buffer.clear();
            int remainingCapacity = options.maxRequestSize() - byteTokenizer.size();
            boolean overflowProbe = remainingCapacity <= 0;
            buffer.limit(overflowProbe ? 1 : Math.min(buffer.capacity(), remainingCapacity));
            int numBytes = SocketChannelIo.read(socketChannel, buffer);

            if (numBytes < 0) {
                if (logger.enabled()) {
                    logger.log(
                            new LogEntry("event", "read_half_close_while_response_pending"),
                            new LogEntry("id", id));
                }
                if (dispatch.closeConnectionOnInputEnd) {
                    failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, null);
                    return;
                }
                // EOF is only a half-close of the client's sending side. The client may still be waiting
                // to read responses. Retain and drain complete pipelined requests already in memory, but
                // never return to socket reads once those bytes are exhausted.
                inputHalfClosed = true;
                if (byteTokenizer.size() == 0) {
                    closeAfterResponse = true;
                }
                disableReadInterest();
                return;
            }

            if (numBytes == 0) {
                return;
            }

            if (overflowProbe) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(
                                new LogEntry("event", "exceed_request_max_close"),
                                new LogEntry("id", id),
                                new LogEntry("request_size", Long.toString((long) options.maxRequestSize() + 1L)));
                    }
                    failSafeClose(StreamTerminationReason.BACKPRESSURE, null);
                }
                return;
            }

            buffer.flip();
            byteTokenizer.add(buffer);

            if (logger.enabled()) {
                logger.log(
                        new LogEntry("event", "read_bytes_while_response_pending"),
                        new LogEntry("id", id),
                        new LogEntry("read_bytes", Integer.toString(numBytes)),
                        new LogEntry("buffered_request_bytes", Integer.toString(byteTokenizer.size())));
            }
        }

        private void doOnReadableDuringStreamingResponse() throws IOException {
            if (streamingResponseInputPolicy == Handler.StreamingResponseInputPolicy.NONE
                    || writableSource == null) {
                disableReadInterest();
                return;
            }

            boolean retainPipelinedRequests =
                    streamingResponseInputPolicy == Handler.StreamingResponseInputPolicy.RETAIN;
            buffer.clear();
            int bufferedBytes = retainPipelinedRequests
                    ? byteTokenizer.size() : streamingResponseBytesDiscarded;
            int remainingCapacity = options.maxRequestSize() - bufferedBytes;
            boolean overflowProbe = remainingCapacity <= 0;
            buffer.limit(overflowProbe ? 1 : Math.min(buffer.capacity(), remainingCapacity));
            int numBytes = SocketChannelIo.read(socketChannel, buffer);

            if (numBytes < 0) {
                if (logger.enabled()) {
                    logger.log(
                            new LogEntry("event", "read_half_close_during_streaming_response"),
                            new LogEntry("id", id));
                }
                if (streamingResponseClosesOnInputEnd) {
                    failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, null);
                    return;
                }
                // EOF closes only the client's sending side. The committed response may continue
                // writing. Retained, complete pipelined requests may still follow that response.
                inputHalfClosed = true;
                if (retainPipelinedRequests && byteTokenizer.size() == 0) {
                    closeAfterResponse = true;
                }
                streamingResponseInputPolicy = Handler.StreamingResponseInputPolicy.NONE;
                disableReadInterest();
                return;
            }

            if (numBytes == 0) {
                return;
            }

            if (overflowProbe) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(retainPipelinedRequests
                                     ? TransportFailureReason.REQUEST_TOO_LARGE
                                     : TransportFailureReason.UNKNOWN)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(
                                new LogEntry("event", "streaming_response_read_limit_close"),
                                new LogEntry("id", id),
                                new LogEntry(retainPipelinedRequests
                                        ? "buffered_request_bytes" : "discarded_bytes",
                                        Long.toString((long) options.maxRequestSize() + 1L)));
                    }
                    failSafeClose(StreamTerminationReason.BACKPRESSURE, null);
                }
                return;
            }

            if (retainPipelinedRequests) {
                buffer.flip();
                byteTokenizer.add(buffer);
                if (logger.enabled()) {
                    logger.log(
                            new LogEntry("event", "read_pipelined_bytes_during_streaming_response"),
                            new LogEntry("id", id),
                            new LogEntry("read_bytes", Integer.toString(numBytes)),
                            new LogEntry("buffered_request_bytes", Integer.toString(byteTokenizer.size())));
                }
                return;
            }

            streamingResponseBytesDiscarded += numBytes;
            // These bytes intentionally bypass ByteTokenizer. If this finite stream completes,
            // close instead of ever treating discarded input as a subsequent HTTP request.
            closeAfterResponse = true;

            if (logger.enabled()) {
                logger.log(
                        new LogEntry("event", "read_bytes_during_streaming_response"),
                        new LogEntry("id", id),
                        new LogEntry("read_bytes", Integer.toString(numBytes)),
                        new LogEntry("discarded_bytes", Integer.toString(streamingResponseBytesDiscarded)));
            }
        }

        private void respondToRequestTooLarge(@NonNull RequestTooLargeException exception) {
            respondToRequestTooLarge(exception.reason());
        }

        private void respondToRequestTooLarge(RequestTooLargeException.@NonNull Reason reason) {
            if (reason == RequestTooLargeException.Reason.HEADERS) {
                respondToUnparsedRequest(
                        UnparsedRequestRejection.Reason.REQUEST_HEADERS_TOO_LARGE,
                        rawErrorResponse(431, "Request Header Fields Too Large"));
                return;
            }

            if (reason == RequestTooLargeException.Reason.URI_TOO_LONG) {
                respondToUnparsedRequest(
                        UnparsedRequestRejection.Reason.REQUEST_TARGET_TOO_LONG,
                        rawErrorResponse(414, "URI Too Long"));
                return;
            }

            if (selectionKey.isValid() && selectionKey.interestOps() != 0) {
                selectionKey.interestOps(0);
            }

            cancelRequestReadTimeout();

            MicrohttpRequest request = requestParser.request();

            if (request.method() == null || request.uri() == null || request.version() == null) {
                int base = byteTokenizer.rawPosition() - byteTokenizer.position();
                int boundary = (int) Math.min((long) byteTokenizer.rawPosition() + byteTokenizer.remaining(),
                        (long) base + options.maxRequestSize() + 1L);
                respondToUnparsedRequest(UnparsedRequestRejection.Reason.REQUEST_TOO_LARGE,
                        rawErrorResponse(413, "Content Too Large"), boundary);
                return;
            }

            @Nullable List<Header> parsedHeaders = request.headers();
            List<Header> headers = parsedHeaders == null ? new ArrayList<>(0) : new ArrayList<>(parsedHeaders);
            MicrohttpRequest tooLargeRequest = new MicrohttpRequest(request.parsedMethod(), request.parsedUri(), request.parsedVersion(), headers, new byte[0], true, remoteAddress,
                    request.observedWireByteCount());

            applyConnectionPolicy(tooLargeRequest);
            closeAfterResponse = true;
            byteTokenizer.compact();
            requestParser.reset();
            dispatchRequest(tooLargeRequest);
        }

        private void respondToMalformedRequest() {
            respondToUnparsedRequest(
                    UnparsedRequestRejection.Reason.MALFORMED_REQUEST,
                    rawErrorResponse(400, "Bad Request"));
        }

        private void respondToExpectationFailed() {
            respondToUnparsedRequest(
                    UnparsedRequestRejection.Reason.EXPECTATION_FAILED,
                    rawErrorResponse(417, "Expectation Failed"));
        }

        private void respondToUnparsedRequest(
                UnparsedRequestRejection.@NonNull Reason reason, byte @NonNull [] fallbackResponse) {
            respondToUnparsedRequest(reason, fallbackResponse, requestParser.failureBoundaryExclusive());
        }

        private void respondToUnparsedRequest(UnparsedRequestRejection.@NonNull Reason reason,
                                             byte @NonNull [] fallbackResponse, int failureBoundaryExclusive) {
            prepareForRawErrorResponse();
            ByteTokenizer.CapturedPrefix capture = byteTokenizer.capturePrefixAndRelease(
                    failureBoundaryExclusive,
                    options.unparsedRequestCaptureLimitInBytes());
            requestParser.reset();

            UnparsedRequestRejection rejection = new UnparsedRequestRejection(
                    reason, remoteAddress, capture.bytes(), capture.observedByteCount(),
                    capture.truncated());
            AtomicBoolean responseClaimed = new AtomicBoolean();
            unparsedResponsePending = true;

            Consumer<byte[]> callback = response -> {
                byte[] exactResponse = response;
                if (exactResponse == null
                        || exactResponse.length > options.unparsedResponseSizeLimitInBytes())
                    exactResponse = fallbackResponse;
                else
                    exactResponse = exactResponse.clone();

                if (!responseClaimed.compareAndSet(false, true) || closed.get())
                    return;

                byte[] responseSnapshot = exactResponse;
                taskQueue.add(() -> {
                    unparsedResponsePending = false;
                    if (!closed.get())
                        writeRawErrorResponse(responseSnapshot);
                });
                selector.wakeup();
            };

            boolean accepted;
            try {
                accepted = handler.handleUnparsedRequest(rejection, callback);
            } catch (Throwable ignored) {
                accepted = false;
            }

            if (!accepted && responseClaimed.compareAndSet(false, true)) {
                unparsedResponsePending = false;
                writeRawErrorResponse(fallbackResponse);
            }
        }

        private void prepareForRawErrorResponse() {
            // A rejection can release the tokenizer before its response is written.
            // Retain the fact that no complete request boundary was established.
            requestFullyParsed = false;
            if (selectionKey.isValid() && selectionKey.interestOps() != 0) {
                selectionKey.interestOps(0);
            }
            cancelRequestReadTimeout();
            cancelResponseWriteIdleTimeout();
            // An unsent interim response can be omitted once a final rejection
            // is ready. A prefix already on the wire must finish before the
            // final status line; dropping it would corrupt the HTTP response.
            if (continueResponseBuffer != null && continueResponseBuffer.position() == 0)
                continueResponseBuffer = null;
            closeAfterResponse = true;
        }

        private void writeRawErrorResponse(byte @NonNull [] response) {
            responseWriteIdleTimeoutEnabled = !options.responseWriteIdleTimeout().isZero();
            if (responseWriteIdleTimeoutEnabled)
                resetResponseWriteIdleTimeoutIfNeeded();
            writableSource = new ByteBufferWritableSource(ByteBuffer.wrap(response));
            try {
                writePendingOutput();
            } catch (IOException e) {
                failSafeClose();
            }
        }

        private void onParseRequest() {
            if (selectionKey.isValid()) {
                // A plain read registration survives the dispatch, avoiding a selector
                // deregister/register pair per request. doOnReadable still suspends reads
                // on the first readiness event while a non-monitored response is pending.
                int interestOps = selectionKey.interestOps();
                if (interestOps != 0 && interestOps != SelectionKey.OP_READ) {
                    selectionKey.interestOps(0);
                }
            }
            // Leave the timer queued: it finds the deadline disarmed if it fires during the exchange, and the next wait
            // reuses it.
            requestReadTimeoutArmed = false;
            MicrohttpRequest request = requestParser.request();
            applyConnectionPolicy(request);
            if (inputHalfClosed && byteTokenizer.remaining() == 0) {
                closeAfterResponse = true;
            }
            byteTokenizer.compact();
            requestParser.reset();
            requestReadTimeoutBodyPhase = false;
            requestReadTimeoutTokenizerMark = byteTokenizer.totalBytesAdded();
            dispatchRequest(request);
        }

        private void dispatchRequest(@NonNull MicrohttpRequest request) {
            boolean monitorClientDisconnects;
            boolean closeConnectionOnInputEnd;

            try (TransportFailureObserver.Observation observation =
                         beginTransportFailure(TransportFailureReason.UNKNOWN)) {
                try {
                    monitorClientDisconnects =
                            handler.monitorClientDisconnectsBeforeResponse(request);
                    closeConnectionOnInputEnd = handler.closeConnectionOnInputEnd(request);
                    observation.discard();
                } catch (Throwable throwable) {
                    logThrowable(throwable,
                            new LogEntry("event", "request_disconnect_monitor_error"),
                            new LogEntry("id", id));
                    failSafeClose(StreamTerminationReason.INTERNAL_ERROR, throwable);
                    return;
                }
            }

            // The synthetic request dispatched for an oversized body cannot be
            // followed by another request. Re-arming the retaining monitor here
            // would only let the peer fill ByteTokenizer and abort the 413 that
            // is being prepared. An ordinary `Connection: close` request still
            // needs pre-response disconnect monitoring for handler cancelation.
            monitorClientDisconnects = monitorClientDisconnects
                    && !request.contentTooLarge();

            InFlightDispatch dispatch = new InFlightDispatch(request, monitorClientDisconnects,
                    closeConnectionOnInputEnd);
            inFlightDispatch = dispatch;

            if (monitorClientDisconnects && inputHalfClosed && closeConnectionOnInputEnd) {
                failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, null);
                return;
            }

            if (monitorClientDisconnects) {
                enableReadInterestForDisconnectMonitoring();
            }

            try (TransportFailureObserver.Observation observation =
                         beginTransportFailure(TransportFailureReason.UNKNOWN)) {
                try {
                    handler.handle(request, response -> onResponse(dispatch, response));
                    observation.discard();
                } catch (Throwable throwable) {
                    logThrowable(throwable,
                            new LogEntry("event", "request_handler_error"),
                            new LogEntry("id", id));
                    failSafeClose(StreamTerminationReason.INTERNAL_ERROR, throwable);
                }
            }
        }

        private void onResponse(@NonNull InFlightDispatch dispatch, @Nullable MicrohttpResponse microhttpResponse) {
            if (microhttpResponse == null) {
                ResponseOffer offer = dispatch.offerNullResponse();

                if (offer.disposition == ResponseDisposition.ACCEPTED) {
                    queueConnectionTask("response_ready_error",
                            TransportFailureReason.RESPONSE_READY_ERROR, () -> {
                        throw new NullPointerException("Handler response callback received null");
                    });
                    wakeupSelectorForCallback();
                } else if (offer.disposition == ResponseDisposition.DUPLICATE) {
                    try (TransportFailureObserver.Observation ignored =
                                 beginDuplicateResponseFailure()) {
                        // No response body exists to discard on this path.
                    }
                }
                return;
            }

            ResponseOffer offer = dispatch.offerResponse(microhttpResponse);

            if (offer.disposition != ResponseDisposition.ACCEPTED) {
                if (offer.disposition == ResponseDisposition.DUPLICATE) {
                    try (TransportFailureObserver.Observation ignored =
                                 beginDuplicateResponseFailure()) {
                        discardResponse(microhttpResponse, offer.discardReason,
                                offer.discardCause);
                    }
                } else {
                    discardResponse(microhttpResponse, offer.discardReason,
                            offer.discardCause);
                }
                return;
            }

            // enqueuing the callback invocation and waking the selector
            // ensures that the microhttpResponse callback works properly when
            // invoked inline from the event loop thread or a separate background thread
            queueConnectionTask("response_ready_error",
                    TransportFailureReason.RESPONSE_READY_ERROR,
                    () -> prepareToWriteResponse(dispatch));
            wakeupSelectorForCallback();
        }

        private TransportFailureObserver.@NonNull Observation
                beginDuplicateResponseFailure() {
            TransportFailureObserver.Observation observation =
                    beginTransportFailure(TransportFailureReason.UNKNOWN);
            try {
                if (logger.failureEnabled()) {
                    logger.logFailure(
                            new LogEntry("event", "duplicate_response"),
                            new LogEntry("id", id));
                }
            } catch (Throwable ignored) {
                // Logging must not affect callback ownership.
            }
            return observation;
        }

        private void wakeupSelectorForCallback() {
            // selector wakeup is not necessary if callback was invoked within event loop thread
            // since scheduler tasks are processed at the end of every event loop iteration
            if (!sameInstance(Thread.currentThread(), thread)) {
                selector.wakeup();
            }
        }

        private void prepareToWriteResponse(@NonNull InFlightDispatch dispatch) throws Exception {
            MicrohttpResponse microhttpResponse = dispatch.beginPreparation();

            if (microhttpResponse == null) {
                return;
            }

            if (closed.get()) {
                TransportFailureObserver.@Nullable Observation
                        cancelFailureObservation =
                        cancelDispatch(dispatch,
                                StreamTerminationReason.SERVER_STOPPING, null);
                try {
                    discardResponse(microhttpResponse,
                            StreamTerminationReason.SERVER_STOPPING, null);
                } finally {
                    if (cancelFailureObservation != null)
                        cancelFailureObservation.close();
                }
                return;
            }

            responseInDelivery = microhttpResponse;
            boolean committed = false;
            boolean bodyOwnershipAttempted = false;
            Handler.StreamingResponseInputPolicy nextStreamingInputPolicy =
                    Handler.StreamingResponseInputPolicy.NONE;

            try {
                if (microhttpResponse.streaming() && httpOneDotZero) {
                    bodyOwnershipAttempted = true;
                    microhttpResponse = StreamingMicrohttpResponses.forRequestVersion(microhttpResponse, HTTP_1_0);
                    responseInDelivery = microhttpResponse;
                    closeAfterResponse = true;
                }
                if (mustNotSendBody(microhttpResponse.status()) || microhttpResponse.status() == 205) {
                    bodyOwnershipAttempted = true;
                    microhttpResponse.closeBody(StreamTerminationReason.PROTOCOL_UNSUPPORTED, null);
                    microhttpResponse = microhttpResponse.withoutBodyOrFramingHeaders();
                    // 205 forbids content but still needs a zero-length delimiter on persistent HTTP/1.1.
                    if (microhttpResponse.status() == 205) {
                        List<Header> resetHeaders = new ArrayList<>(microhttpResponse.headers());
                        resetHeaders.add(new Header(HEADER_CONTENT_LENGTH, "0"));
                        microhttpResponse = microhttpResponse.withHeaders(resetHeaders);
                    }
                }
                // RFC 9110 §9.3.2: HEAD responses carry no content. The normal marshaling path strips
                // HEAD bodies before reaching this layer; this guards responses that bypass it (e.g.
                // canned failsafe responses and error-path marshaling), preserving the hypothetical
                // Content-Length while omitting the bytes so a keep-alive client cannot desync. Raw
                // parse-error responses are exempt: they always close the connection and may predate
                // method parsing. headRequest is set by applyConnectionPolicy at every dispatch site.
                if (headRequest) {
                    if (microhttpResponse.streaming()) {
                        bodyOwnershipAttempted = true;
                        microhttpResponse.closeStreamingBody(StreamTerminationReason.PROTOCOL_UNSUPPORTED, null);
                        microhttpResponse = microhttpResponse.withoutBodyOrFramingHeaders();
                    } else if (microhttpResponse.bodyLength() > 0) {
                        bodyOwnershipAttempted = true;
                        microhttpResponse = microhttpResponse.withBodyOmittedForHead();
                    }
                }
                if (hasHeaderToken(microhttpResponse.headers(), HEADER_CONNECTION, CLOSE)) {
                    closeAfterResponse = true;
                }
                if (draining.get()) {
                    closeAfterResponse = true;
                }
                if (microhttpResponse.streaming()) {
                    nextStreamingInputPolicy = handler.streamingResponseInputPolicy(dispatch.request);
                    if (nextStreamingInputPolicy == null) {
                        throw new NullPointerException("Streaming response input policy is null");
                    }
                    if (nextStreamingInputPolicy == Handler.StreamingResponseInputPolicy.DISCARD
                            && byteTokenizer.size() > 0) {
                        // Bytes already coalesced with the request predate committed monitoring but
                        // must obey the same no-pipelining contract.
                        closeAfterResponse = true;
                    }
                    if (nextStreamingInputPolicy == Handler.StreamingResponseInputPolicy.RETAIN
                            && byteTokenizer.size() > options.maxRequestSize()) {
                        // A read may have coalesced the next request with this one before the monitor
                        // was armed. Enforce the same finite buffer bound before committing any headers.
                        try (TransportFailureObserver.Observation ignored =
                                     beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                            if (logger.failureEnabled()) {
                                logger.logFailure(
                                        new LogEntry("event", "streaming_response_read_limit_close"),
                                        new LogEntry("id", id),
                                        new LogEntry("buffered_request_bytes",
                                                Integer.toString(byteTokenizer.size())));
                            }
                            TransportFailureObserver.@Nullable Observation cancelFailureObservation =
                                    cancelDispatch(dispatch, StreamTerminationReason.BACKPRESSURE, null);
                            try {
                                responseInDelivery = null;
                                bodyOwnershipAttempted = true;
                                discardResponse(microhttpResponse, StreamTerminationReason.BACKPRESSURE, null);
                                failSafeClose(StreamTerminationReason.BACKPRESSURE, null);
                            } finally {
                                if (cancelFailureObservation != null)
                                    cancelFailureObservation.close();
                            }
                        }
                        return;
                    }
                }
                responseWriteIdleTimeoutEnabled = !microhttpResponse.streaming()
                        && !options.responseWriteIdleTimeout().isZero();
                String version = httpOneDotZero ? HTTP_1_0 : HTTP_1_1;
                List<Header> headers = new ArrayList<>();
                if (httpOneDotZero && keepAlive && !closeAfterResponse) {
                    headers.add(new Header(HEADER_CONNECTION, KEEP_ALIVE));
                }
                if (closeAfterResponse && !hasHeaderToken(microhttpResponse.headers(), HEADER_CONNECTION, CLOSE)) {
                    headers.add(new Header(HEADER_CONNECTION, CLOSE));
                }
                if (microhttpResponse.streaming()) {
                    if (!microhttpResponse.hasHeader(HEADER_TRANSFER_ENCODING)) {
                        headers.add(new Header(HEADER_TRANSFER_ENCODING, CHUNKED));
                    }
                } else if (shouldAddContentLength(microhttpResponse)) {
                    headers.add(new Header(HEADER_CONTENT_LENGTH, Long.toString(microhttpResponse.bodyLength())));
                }
                // Responses that bypass owner-level marshaling (MCP and failsafes included)
                // still need a generation-time Date. Preserve an explicit application value.
                if (!microhttpResponse.hasHeader("Date")) {
                    headers.add(new Header("Date", HttpDate.currentSecondHeaderValue()));
                }
                MicrohttpResponse.HeadWriter serializedHead = microhttpResponse.prepareHead(version, headers, Integer.MAX_VALUE);
                disableReadInterest();
                bodyOwnershipAttempted = true;
                WritableSource preparedSource = microhttpResponse.writableSource(serializedHead);

                // Creating the complete source is the last fallible ownership step before commitment.
                // Once installed, all later failures belong to the source and must not call Handler.cancel.
                writableSource = preparedSource;
                dispatch.commit();
                committed = true;
                if (inFlightDispatch == dispatch) {
                    inFlightDispatch = null;
                }
                streamingResponseInputPolicy = nextStreamingInputPolicy;
                streamingResponseClosesOnInputEnd = dispatch.closeConnectionOnInputEnd;
                streamingResponseBytesDiscarded = 0;
                if (nextStreamingInputPolicy != Handler.StreamingResponseInputPolicy.NONE) {
                    enableReadInterestForDisconnectMonitoring();
                }

                preparedSource.writeReadyCallback(this::onWritableSourceReady);
                preparedSource.start();
                if (logger.enabled()) {
                    logger.log(
                            new LogEntry("event", "response_ready"),
                            new LogEntry("id", id),
                            new LogEntry("num_bytes", Long.toString((long) serializedHead.size() + microhttpResponse.bodyLength())));
                }
                // Ownership is committed before the first socket write. Route that write through
                // the same failure classifier as later selector- and callback-driven writes so a
                // scheduling detail cannot change the source's termination reason.
                onWritable();
            } catch (Throwable throwable) {
                if (!committed) {
                    TransportFailureObserver.@Nullable Observation
                            cancelFailureObservation =
                            cancelDispatch(dispatch,
                                    StreamTerminationReason.INTERNAL_ERROR, throwable);
                    try {
                        if (!bodyOwnershipAttempted) {
                            responseInDelivery = null;
                            discardResponse(microhttpResponse,
                                    StreamTerminationReason.INTERNAL_ERROR, throwable);
                        }
                    } finally {
                        if (cancelFailureObservation != null)
                            cancelFailureObservation.close();
                    }
                }

                if (throwable instanceof Exception exception) {
                    throw exception;
                }
                if (throwable instanceof Error error) {
                    throw error;
                }
                throw new RuntimeException(throwable);
            }
        }

        private void onWritable() {
            try {
                writePendingOutput();
            } catch (StreamingResponseCanceledException e) {
                failSafeClose(e.getCancelationReason(),
                        e.getCancelationCause().orElse(null));
            } catch (IOException | RuntimeException e) {
                if (isRemoteClose(e)) {
                    failSafeClose(StreamTerminationReason.CLIENT_DISCONNECTED, e);
                    return;
                }
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.WRITE_ERROR)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(e,
                                new LogEntry("event", "write_error"),
                                new LogEntry("id", id));
                    }
                    failSafeClose(StreamTerminationReason.WRITE_FAILED, e);
                }
            }
        }

        private void onWritableSourceReady() {
            if (closed.get() || !writeReadyTaskQueued.compareAndSet(false, true)) {
                return;
            }
            queueConnectionTask("write_error", TransportFailureReason.WRITE_ERROR, () -> {
                // Clear before checking readiness: a producer may publish bytes while this
                // task runs, and that later notification must be able to schedule a turn.
                writeReadyTaskQueued.set(false);
                if (closed.get() || writableSource == null || !selectionKey.isValid()) {
                    return;
                }
                if ((selectionKey.interestOps() & SelectionKey.OP_WRITE) == 0) {
                    selectionKey.interestOps(selectionKey.interestOps() | SelectionKey.OP_WRITE);
                }
                onWritable();
            });
            if (!sameInstance(Thread.currentThread(), thread)) {
                selector.wakeup();
            }
        }

        private void writePendingOutput() throws IOException {
            if (continueResponseBuffer != null)
                doOnWritableContinueResponse();
            else
                doOnWritable();
        }

        private void doOnWritable() throws IOException {
            WritableSource activeWritableSource = writableSource;
            if (activeWritableSource == null) {
                failSafeClose();
                return;
            }

            long numBytes = activeWritableSource.writeTo(socketChannel, MAX_RESPONSE_BYTES_PER_WRITE_TURN);
            if (!activeWritableSource.hasRemaining()) { // response fully written
                // Capture before clearing streaming counters or parser state. A successful
                // parse proves this request ended; any additional observed input still
                // requires the bounded terminal drain, including bytes discarded by a stream.
                boolean needsLingeringClose = !requestFullyParsed
                        || byteTokenizer.remaining() > 0 || streamingResponseBytesDiscarded > 0;
                activeWritableSource.close();
                writableSource = null; // done with current write source, remove reference
                MicrohttpResponse deliveredResponse = responseInDelivery;
                responseInDelivery = null;
                streamingResponseInputPolicy = Handler.StreamingResponseInputPolicy.NONE;
                streamingResponseClosesOnInputEnd = false;
                streamingResponseBytesDiscarded = 0;
                cancelResponseWriteIdleTimeout();
                if (deliveredResponse != null)
                    deliveredResponse.reserveBodyTermination(StreamTerminationReason.COMPLETED, null);

                try {
                    if (logger.enabled()) {
                        logger.log(
                                new LogEntry("event", "write_response"),
                                new LogEntry("id", id),
                                new LogEntry("num_bytes", Long.toString(numBytes)));
                    }
                    if (closeAfterResponse) { // non-persistent connection
                        if (logger.enabled()) {
                            logger.log(
                                new LogEntry("event", "close_after_response"),
                                new LogEntry("id", id));
                        }
                        closeCompletedResponse(needsLingeringClose);
                    }
                } finally {
                    if (deliveredResponse != null)
                        deliverBodyTermination(deliveredResponse);
                }

                if (!closeAfterResponse) { // persistent connection
                    parseBufferedRequestAfterResponse(needsLingeringClose);
                }
            } else { // response not fully written, switch to or remain in write mode
                // The idle deadline is armed only while output remains: renewed by progress,
                // or first armed here. A zero-byte turn keeps the deadline already running.
                if (numBytes > 0 || responseWriteIdleTimeoutTask == null) {
                    resetResponseWriteIdleTimeoutIfNeeded();
                }
                if (!selectionKey.isValid()) {
                    failSafeClose();
                    return;
                }
                if (activeWritableSource.isReadyToWrite()) {
                    if ((selectionKey.interestOps() & SelectionKey.OP_WRITE) == 0) {
                        selectionKey.interestOps(selectionKey.interestOps() | SelectionKey.OP_WRITE);
                    }
                } else if ((selectionKey.interestOps() & SelectionKey.OP_WRITE) != 0) {
                    selectionKey.interestOps(selectionKey.interestOps() & ~SelectionKey.OP_WRITE);
                }
                if (logger.enabled()) {
                    logger.log(
                        new LogEntry("event", "write"),
                        new LogEntry("id", id),
                        new LogEntry("num_bytes", Long.toString(numBytes)));
                }
            }
        }

        private void closeCompletedResponse(boolean needsLingeringClose) throws IOException {
            closeAfterResponse = true;
            if (needsLingeringClose)
                beginLingeringClose();
            else
                closeAfterCompleteRequest();
        }

        private void closeAfterCompleteRequest() throws IOException {
            if (closed.get())
                return;
            if (stop.get() || inputHalfClosed || !selectionKey.isValid()) {
                failSafeClose();
                return;
            }

            // Normal handlers suspend reads while their response is pending. A later
            // request can therefore be queued in the socket rather than the tokenizer.
            // One nonblocking byte detects that case without delaying an idle close.
            int count;
            try {
                buffer.clear();
                buffer.limit(1);
                count = SocketChannelIo.read(socketChannel, buffer);
            } catch (IOException | RuntimeException failure) {
                // This is terminal input, not a new request or a response-write failure.
                failSafeClose();
                return;
            }
            if (count > 0) {
                beginLingeringClose(count);
            } else {
                if (count < 0)
                    inputHalfClosed = true;
                failSafeClose();
            }
        }

        private void beginLingeringClose() throws IOException {
            beginLingeringClose(0);
        }

        private void beginLingeringClose(long initialBytesDiscarded) throws IOException {
            if (closed.get())
                return;
            if (stop.get() || inputHalfClosed || !selectionKey.isValid()) {
                failSafeClose();
                return;
            }

            // Sending FIN first allows clients to finish reading the response
            // while their already-started upload is discarded. Never parse or
            // dispatch any bytes after this terminal response.
            socketChannel.shutdownOutput();
            cancelRequestReadTimeout();
            byteTokenizer.clear();
            requestParser.reset();
            lingeringClose = true;
            lingeringCloseBytesDiscarded = initialBytesDiscarded;
            selectionKey.interestOps(SelectionKey.OP_READ);
            lingeringCloseTimeoutTask = timeoutQueue.schedule(this::failSafeClose,
                    MAX_LINGERING_CLOSE_DURATION);
        }

        private void readDuringLingeringClose() throws IOException {
            long remaining = MAX_LINGERING_CLOSE_BYTES - lingeringCloseBytesDiscarded;
            if (remaining <= 0) {
                failSafeClose();
                return;
            }

            // One bounded nonblocking read per readiness turn keeps other
            // connections and shutdown/timer tasks responsive, including when a
            // peer continuously sends data. A zero-byte read waits for readiness.
            buffer.clear();
            buffer.limit((int) Math.min(buffer.capacity(), remaining));
            int count = SocketChannelIo.read(socketChannel, buffer);
            if (count < 0) {
                inputHalfClosed = true;
                failSafeClose();
                return;
            }
            lingeringCloseBytesDiscarded += count;
            if (lingeringCloseBytesDiscarded >= MAX_LINGERING_CLOSE_BYTES)
                failSafeClose();
        }

        private void onPartialRequestParsed() {
            if (inputHalfClosed) {
                failSafeClose();
                return;
            }

            if (requestParser.declaredLengthExceedsAggregateLimit(options.maxRequestSize())) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                    respondToRequestTooLarge(RequestTooLargeException.Reason.CONTENT);
                }
                return;
            }

            scheduleRequestReadTimeoutForCurrentParserState();

            if (requestParser.consumeContinueExpectation()) {
                continueResponseBuffer = ByteBuffer.wrap(CONTINUE_RESPONSE);
                // Inline and selector-driven writes share disconnect classification.
                onWritable();
                return;
            }

            if (!selectionKey.isValid()) {
                failSafeClose();
                return;
            }
            selectionKey.interestOps(SelectionKey.OP_READ);
        }

        private void doOnWritableContinueResponse() throws IOException {
            ByteBuffer activeContinueResponseBuffer = continueResponseBuffer;
            if (activeContinueResponseBuffer == null) {
                return;
            }

            int numBytes = SocketChannelIo.write(socketChannel, activeContinueResponseBuffer);
            // A final response queued behind this interim one needs a deadline even
            // before its own first write; afterwards only progress renews it.
            if (writableSource != null && (numBytes > 0 || responseWriteIdleTimeoutTask == null))
                resetResponseWriteIdleTimeoutIfNeeded();
            if (activeContinueResponseBuffer.hasRemaining()) {
                if (!selectionKey.isValid()) {
                    failSafeClose();
                    return;
                }
                selectionKey.interestOps(SelectionKey.OP_WRITE);
                return;
            }

            continueResponseBuffer = null;
            if (!selectionKey.isValid()) {
                failSafeClose();
                return;
            }
            // A body-read deadline can queue a final rejection while this
            // interim response is backpressured. Keep writing that final
            // response rather than returning to request parsing after a 100.
            selectionKey.interestOps(writableSource == null ? SelectionKey.OP_READ : SelectionKey.OP_WRITE);
        }

        private void parseBufferedRequestAfterResponse(boolean needsLingeringClose) throws IOException {
            if (draining.get()) {
                // Drain intent is published before its per-connection task runs. It can
                // arrive during the final write or the body-completion callback, after
                // this response was prepared as persistent. Keep its pre-cleanup risk.
                closeCompletedResponse(needsLingeringClose);
                return;
            }
            parseBufferedRequestAfterResponse();
        }

        private void parseBufferedRequestAfterResponse() {
            // A previous response may have seen a complete next request in its tail.
            // Only this next request's own parse may establish its closing policy.
            requestFullyParsed = false;
            try {
                if (requestParser.parse()) { // subsequent request in buffer
                    requestFullyParsed = true;
                    if (byteTokenizer.position() > options.maxRequestSize()) {
                        try (TransportFailureObserver.Observation ignored =
                                     beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                            if (logger.failureEnabled()) {
                                logger.logFailure(
                                        new LogEntry("event", "exceed_request_max_close"),
                                        new LogEntry("id", id),
                                        new LogEntry("request_size", Integer.toString(byteTokenizer.position())));
                            }
                            respondToRequestTooLarge(RequestTooLargeException.Reason.CONTENT);
                        }
                        return;
                    }
                    if (logger.enabled()) {
                        logger.log(
                                new LogEntry("event", "pipeline_request"),
                                new LogEntry("id", id),
                                new LogEntry("request_bytes", Integer.toString(byteTokenizer.remaining())));
                    }
                    onParseRequest();
                } else { // switch back to read mode
                    onPartialRequestParsed();
                }
            } catch (RequestTooLargeException e) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.REQUEST_TOO_LARGE)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(
                                new LogEntry("event", "exceed_request_max_close"),
                                new LogEntry("id", id),
                                new LogEntry("request_size", Integer.toString(byteTokenizer.size())));
                    }
                    respondToRequestTooLarge(e);
                }
            } catch (ExpectationFailedException e) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.UNKNOWN)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(e,
                                new LogEntry("event", "expectation_failed"),
                                new LogEntry("id", id));
                    }
                    respondToExpectationFailed();
                }
            } catch (MalformedRequestException e) {
                try (TransportFailureObserver.Observation ignored =
                             beginTransportFailure(TransportFailureReason.MALFORMED_REQUEST)) {
                    if (logger.failureEnabled()) {
                        logger.logFailure(e,
                                new LogEntry("event", "malformed_request"),
                                new LogEntry("id", id));
                    }
                    respondToMalformedRequest();
                }
            }
        }

        private void enableReadInterestForDisconnectMonitoring() {
            if (!selectionKey.isValid() || inputHalfClosed) {
                return;
            }

            if ((selectionKey.interestOps() & SelectionKey.OP_READ) == 0) {
                selectionKey.interestOps(selectionKey.interestOps() | SelectionKey.OP_READ);
            }
        }

        private void disableReadInterest() {
            if (!selectionKey.isValid()) {
                return;
            }

            if ((selectionKey.interestOps() & SelectionKey.OP_READ) != 0) {
                selectionKey.interestOps(selectionKey.interestOps() & ~SelectionKey.OP_READ);
            }
        }

        private TransportFailureObserver.@Nullable Observation cancelDispatch(
                @NonNull InFlightDispatch dispatch, @NonNull StreamTerminationReason reason,
                @Nullable Throwable cause) {
            DispatchCancellation cancellation = dispatch.cancel(reason, cause);

            if (cancellation == null) {
                return null;
            }

            if (inFlightDispatch == dispatch) {
                inFlightDispatch = null;
            }

            TransportFailureObserver.Observation failureObservation =
                    beginTransportFailure(TransportFailureReason.UNKNOWN);
            try {
                handler.cancel(dispatch.request, reason, cause);
                failureObservation.discard();
            } catch (Throwable throwable) {
                logThrowable(throwable,
                        new LogEntry("event", "request_cancel_error"),
                        new LogEntry("id", id));
            }

            try {
                if (cancellation.pendingResponse != null) {
                    discardResponse(cancellation.pendingResponse, reason, cause);
                }
                return failureObservation;
            } catch (RuntimeException | Error throwable) {
                failureObservation.close();
                throw throwable;
            }
        }

        private void discardResponse(@NonNull MicrohttpResponse response, @NonNull StreamTerminationReason reason,
                                     @Nullable Throwable cause) {
            @Nullable Throwable closeFailure = null;
            boolean bodyCloseFailed = false;
            TransportFailureObserver.Observation failureObservation =
                    beginTransportFailure(TransportFailureReason.UNKNOWN);

            try {
                response.closeBody(reason, cause);
            } catch (Throwable throwable) {
                closeFailure = throwable;
                bodyCloseFailed = true;
                logThrowable(throwable,
                        new LogEntry("event", "response_discard_error"),
                        new LogEntry("id", id));
            } finally {
                try {
                    response.reserveBodyTermination(reason,
                            cause == null ? closeFailure : cause);
                    deliverBodyTermination(response);
                    if (!bodyCloseFailed)
                        failureObservation.discard();
                } finally {
                    failureObservation.close();
                }
            }
        }

        private void deliverBodyTermination(@NonNull MicrohttpResponse response) {
            try (TransportFailureObserver.Observation observation =
                         beginTransportFailure(TransportFailureReason.UNKNOWN)) {
                try {
                    response.deliverBodyTermination();
                    observation.discard();
                } catch (Throwable throwable) {
                    logThrowable(throwable,
                            new LogEntry("event", "response_termination_listener_error"),
                            new LogEntry("id", id));
                }
            }
        }

        private void failSafeClose() {
            failSafeClose(null, null);
        }

        private void failSafeClose(@Nullable StreamTerminationReason cancelationReason, @Nullable Throwable cause) {
            if (!closed.compareAndSet(false, true))
                return;

            if (cause instanceof SocketChannelIo.SocketIoException)
                cause = cause.getCause();

            StreamTerminationReason effectiveReason = cancelationReason == null
                    ? StreamTerminationReason.CLIENT_DISCONNECTED
                    : cancelationReason;
            InFlightDispatch dispatch = inFlightDispatch;
            inFlightDispatch = null;
            MicrohttpResponse response = responseInDelivery;
            responseInDelivery = null;
            Throwable responseCloseFailure = null;
            TransportFailureObserver.@Nullable Observation
                    cancelFailureObservation = null;
            TransportFailureObserver.@Nullable Observation
                    responseCloseObservation = null;

            try {
                if (dispatch != null) {
                    cancelFailureObservation = cancelDispatch(
                            dispatch, effectiveReason, cause);
                }
                cancelRequestReadTimeout();
                cancelResponseWriteIdleTimeout();
                if (lingeringCloseTimeoutTask != null) {
                    lingeringCloseTimeoutTask.cancel();
                    lingeringCloseTimeoutTask = null;
                }
                lingeringClose = false;
                if (writableSource != null) {
                    WritableSource source = writableSource;
                    writableSource = null;
                    responseCloseObservation = beginTransportFailure(
                            TransportFailureReason.UNKNOWN);
                    try {
                        source.close(effectiveReason, cause);
                        responseCloseObservation.discard();
                    } catch (Throwable throwable) {
                        responseCloseFailure = throwable;
                        logThrowable(throwable,
                                new LogEntry("event", "response_close_error"),
                                new LogEntry("id", id));
                    }
                }
                continueResponseBuffer = null;
                streamingResponseInputPolicy = Handler.StreamingResponseInputPolicy.NONE;
                streamingResponseClosesOnInputEnd = false;
                streamingResponseBytesDiscarded = 0;
                try {
                    selectionKey.cancel();
                } finally {
                    CloseUtils.closeQuietly(socketChannel);
                    connectionCount.decrementAndGet();
                    admission.release();
                }
                if (response != null) {
                    response.reserveBodyTermination(effectiveReason,
                            cause == null ? responseCloseFailure : cause);
                    deliverBodyTermination(response);
                }
            } finally {
                try {
                    if (responseCloseObservation != null)
                        responseCloseObservation.close();
                } finally {
                    if (cancelFailureObservation != null)
                        cancelFailureObservation.close();
                }
            }
        }

        private void scheduleRequestReadTimeoutForCurrentParserState() {
            boolean bodyPhase = requestParser.readingBody();

            if (requestReadTimeoutArmed && requestReadTimeoutBodyPhase == bodyPhase) {
                return;
            }

            Duration timeout = bodyPhase
                    ? options.requestBodyTimeout()
                    : options.requestHeaderTimeout();
            // A phase change restarts the wait, as a fresh deadline in the other phase.
            requestReadTimeoutArmed = true;
            requestReadTimeoutBodyPhase = bodyPhase;
            requestReadTimeoutTokenizerMark = byteTokenizer.totalBytesAdded();
            requestReadTimeoutDeadline = timeoutQueue.deadlineAfter(timeout);

            // A timer still queued from an earlier wait may stay when it fires no later than the new deadline; it then
            // queues itself again for the deadline. Otherwise queue it for the deadline now.
            if (!requestReadTimer.isQueued() || requestReadTimer.time() > requestReadTimeoutDeadline) {
                timeoutQueue.reschedule(requestReadTimer, requestReadTimeoutDeadline);
            }
        }

        private void onRequestReadTimer() {
            // Skip a run that is stale: the connection closed, the deadline was disarmed, or an earlier task in this
            // timer batch queued the timer again.
            if (closed.get() || !requestReadTimeoutArmed || requestReadTimer.isQueued()) {
                return;
            }

            if (requestReadTimeoutDeadline > timeoutQueue.now()) {
                timeoutQueue.reschedule(requestReadTimer, requestReadTimeoutDeadline);
                return;
            }

            runConnectionTask("request_timeout_error",
                    TransportFailureReason.REQUEST_READ_TIMEOUT_ERROR,
                    this::onRequestReadTimeout);
        }

        private void cancelRequestReadTimeout() {
            requestReadTimeoutArmed = false;
            requestReadTimer.cancel();
        }

        private boolean shouldRecordReadFailure(@NonNull Throwable throwable) {
            return requestDataInFlight() || !isRemoteClose(throwable);
        }

        private boolean requestDataInFlight() {
            return requestReadTimeoutBodyPhase
                    || byteTokenizer.size() > 0
                    || byteTokenizer.totalBytesAdded() > requestReadTimeoutTokenizerMark;
        }

        private void onResponseWriteIdleTimeout() {
            SocketTimeoutException failure = new SocketTimeoutException("HTTP response write timed out");
            try (TransportFailureObserver.Observation ignored =
                         beginTransportFailure(
                                 TransportFailureReason.RESPONSE_WRITE_IDLE_TIMEOUT)) {
                if (logger.failureEnabled()) {
                    logger.logFailure(failure,
                            new LogEntry("event", "response_write_idle_timeout"),
                            new LogEntry("id", id));
                }
                failSafeClose(StreamTerminationReason.WRITE_FAILED, failure);
            }
        }

        private void resetResponseWriteIdleTimeoutIfNeeded() {
            if (!responseWriteIdleTimeoutEnabled) {
                return;
            }

            cancelResponseWriteIdleTimeout();
            responseWriteIdleTimeoutTask = timeoutQueue.schedule(
                    () -> runConnectionTask("response_write_idle_timeout_error",
                            TransportFailureReason.RESPONSE_WRITE_IDLE_TIMEOUT_ERROR,
                            this::onResponseWriteIdleTimeout),
                    options.responseWriteIdleTimeout());
        }

        private void cancelResponseWriteIdleTimeout() {
            if (responseWriteIdleTimeoutTask != null) {
                responseWriteIdleTimeoutTask.cancel();
                responseWriteIdleTimeoutTask = null;
            }
        }

        private void queueConnectionTask(@NonNull String failureEvent,
                                         @NonNull TransportFailureReason failureReason,
                                         @NonNull ThrowingTask task) {
            taskQueue.add(() -> runConnectionTask(failureEvent, failureReason, task));
        }

        private void runConnectionTask(@NonNull String failureEvent,
                                       @NonNull TransportFailureReason failureReason,
                                       @NonNull ThrowingTask task) {
            try (TransportFailureObserver.Observation observation =
                         beginTransportFailure(failureReason)) {
                try {
                    task.run();
                    observation.discard();
                } catch (Throwable throwable) {
                    logThrowable(throwable,
                            new LogEntry("event", failureEvent),
                            new LogEntry("id", id));
                    failSafeClose(StreamTerminationReason.INTERNAL_ERROR, throwable);
                }
            }
        }

        private void beginDrain() {
            if (closed.get())
                return;

            // The response has already completed; only bounded terminal input
            // draining remains. Forced stop still closes it in the loop finally.
            if (lingeringClose)
                return;

            InFlightDispatch dispatch = inFlightDispatch;

            if (dispatch != null) {
                closeAfterResponse = true;
                if (!dispatch.shouldMonitorClientDisconnects())
                    disableReadInterest();
                return;
            }

            if (writableSource != null) {
                closeAfterResponse = true;
                if (streamingResponseInputPolicy == Handler.StreamingResponseInputPolicy.NONE)
                    disableReadInterest();
                return;
            }

            if (unparsedResponsePending) {
                closeAfterResponse = true;
                disableReadInterest();
                return;
            }

            failSafeClose(StreamTerminationReason.SERVER_STOPPING, null);
        }

        private void applyConnectionPolicy(@NonNull MicrohttpRequest request) {
            closeAfterResponse = false;
            httpOneDotZero = request.parsedVersion().equalsIgnoreCase(HTTP_1_0);
            headRequest = "HEAD".equals(request.method());

            boolean hasClose = hasHeaderToken(request.headers(), HEADER_CONNECTION, CLOSE);
            boolean hasKeepAlive = hasHeaderToken(request.headers(), HEADER_CONNECTION, KEEP_ALIVE);

            if (hasClose) {
                keepAlive = false;
                closeAfterResponse = true;
            } else if (httpOneDotZero) {
                keepAlive = hasKeepAlive;
                closeAfterResponse = !keepAlive;
            } else {
                keepAlive = true;
            }
        }

        private boolean shouldAddContentLength(@NonNull MicrohttpResponse microhttpResponse) {
            if (microhttpResponse.hasHeader(HEADER_CONTENT_LENGTH)) {
                return false;
            }

            if (mustNotSendBody(microhttpResponse.status())) {
                return false;
            }

            return !headRequest || microhttpResponse.bodyLength() > 0L;
        }

        private boolean mustNotSendBody(int status) {
            return (status >= 100 && status < 200) || status == 204 || status == 304;
        }

        private boolean hasHeaderToken(@Nullable List<@NonNull Header> headers, @NonNull String headerName, @NonNull String token) {
            if (headers == null) {
                return false;
            }
            for (Header header : headers) {
                if (!header.name().equalsIgnoreCase(headerName)) {
                    continue;
                }
                String value = header.value();
                if (value == null) {
                    continue;
                }
                for (String part : value.split(",", -1)) {
                    if (token.equalsIgnoreCase(part.trim())) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    int numConnections() {
        return connectionCount.get();
    }

    int numPendingRegistrations() {
        return pendingRegistrationCount.get();
    }

    int connectionLoad() {
        return numConnections() + numPendingRegistrations();
    }

    private static boolean isRemoteClose(@Nullable Throwable throwable) {
        Throwable current = throwable;

        // Sources can supply arbitrary exception chains, including cycles. Classification
        // must not strand the event loop before it can close the failed response.
        for (int depth = 0; current != null && depth < MAX_REMOTE_CLOSE_CAUSE_DEPTH; ++depth) {
            if (current instanceof ResponseBodySourceException)
                return false;
            if (current instanceof SocketChannelIo.SocketIoException)
                return true;

            current = current.getCause();
        }

        return false;
    }

    void start() {
        boolean notifyTermination = false;
        try {
            synchronized (lifecycleLock) {
                if (closedBeforeStart) {
                    return;
                }
                if (started) {
                    throw new IllegalStateException(
                            "Connection event loop has already been started.");
                }

                started = true;
                try {
                    thread.start();
                } catch (RuntimeException | Error throwable) {
                    started = false;
                    closedBeforeStart = true;
                    registrationsClosed.set(true);
                    closePendingRegistrations();
                    CloseUtils.closeQuietly(selector);
                    notifyTermination = true;
                    throw throwable;
                }
            }
        } finally {
            if (notifyTermination)
                notifyTermination();
        }
    }

    void wakeup() {
        selector.wakeup();
    }

    void join() throws InterruptedException {
        thread.join();
    }

    boolean joinUntil(long deadlineNanos) throws InterruptedException {
        while (thread.isAlive()) {
            long remainingNanos = EventLoop.remainingNanos(deadlineNanos,
                    System.nanoTime());
            if (remainingNanos <= 0L)
                return false;
            long millis = remainingNanos / 1_000_000L;
            int nanos = (int) (remainingNanos % 1_000_000L);
            thread.join(millis, nanos);
        }
        return true;
    }

    boolean isTerminated() {
        return !thread.isAlive();
    }

    void beginDrain() {
        taskQueue.add(() -> {
            for (SelectionKey selKey : selector.keys()) {
                Object attachment = selKey.attachment();
                if (attachment instanceof Connection connection) {
                    connection.beginDrain();
                }
            }
        });
        selector.wakeup();
    }

    private void run() {
        try {
            doStart();
        } catch (Throwable throwable) {
            try {
                if (logger.failureEnabled()) {
                    logger.logFailure(throwable, new LogEntry("event", "sub_event_loop_terminate"));
                }
            } catch (Throwable ignored) {
                // No safe fallback sink is available from the connection-event-loop thread.
            }
            try {
                unexpectedTerminationHandler.accept(throwable);
            } catch (Throwable ignored) {
                // The parent event loop owns reporting; no secondary failure may escape here.
            }
        } finally {
            try {
                registrationsClosed.set(true);
                closePendingRegistrations();
                try {
                    for (SelectionKey selKey : selector.keys()) {
                        Object attachment = selKey.attachment();
                        if (attachment instanceof Connection connection) {
                            connection.failSafeClose(
                                    StreamTerminationReason.SERVER_STOPPING, null);
                        }
                    }
                } catch (ClosedSelectorException ignored) {
                    // A fatal selector failure may already have closed it.
                }
                CloseUtils.closeQuietly(selector);
            } finally {
                notifyTermination();
            }
        }
    }

    private byte @NonNull [] rawErrorResponse(int status, @NonNull String reason) {
        StringBuilder response = new StringBuilder()
                .append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                .append("Connection: close\r\n")
                .append("Content-Length: 0\r\n");
        boolean hasDate = false;
        for (Header header : options.earlyErrorResponseHeaders()) {
            if (!validEarlyErrorHeader(header))
                throw new IllegalArgumentException("Invalid early-error response header.");
            hasDate |= "date".equalsIgnoreCase(header.name());
        }
        // Generate at rejection time, not event-loop construction time.
        if (!hasDate)
            response.append("Date: ").append(HttpDate.currentSecondHeaderValue()).append("\r\n");
        for (Header header : options.earlyErrorResponseHeaders())
            response.append(header.name()).append(": ").append(header.value()).append("\r\n");
        response.append("\r\n");
        return response.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private boolean validEarlyErrorHeader(@Nullable Header header) {
        if (header == null || header.name() == null || header.value() == null
                || header.name().isEmpty())
            return false;

        String name = header.name();
        if ("connection".equalsIgnoreCase(name)
                || "content-length".equalsIgnoreCase(name)
                || "transfer-encoding".equalsIgnoreCase(name))
            return false;

        for (int index = 0; index < name.length(); index++) {
            char character = name.charAt(index);
            if (!(character >= '0' && character <= '9')
                    && !(character >= 'A' && character <= 'Z')
                    && !(character >= 'a' && character <= 'z')
                    && "!#$%&'*+-.^_`|~".indexOf(character) < 0)
                return false;
        }

        for (int index = 0; index < header.value().length(); index++) {
            char character = header.value().charAt(index);
            if (character < 0x20 || character > 0x7E)
                return false;
        }
        return true;
    }

    private void doStart() throws IOException {
        java.util.ArrayList<SelectionKey> batch = new java.util.ArrayList<>(64);
        while (!stop.get()) {
            // Interrupts are not this loop's shutdown signal; stop + wakeup is.
            // A stray callback interrupt must not make select spin forever.
            Thread.interrupted();
            selector.select(timeoutQueue.selectTimeoutMillis(options.selectTimeoutMillis()));
            Set<SelectionKey> selectedKeys = selector.selectedKeys();
            Iterator<SelectionKey> it = selectedKeys.iterator();
            while (it.hasNext()) {
                batch.add(it.next());
                it.remove();
            }
            int count = batch.size();
            int index = count > 1 ? batchOrder.nextInt(count) : 0;
            for (int remaining = count; remaining > 0; remaining--) {
                SelectionKey selKey = batch.get(index);
                if (++index == count) index = 0;
                try {
                    if (!selKey.isValid()) {
                        continue;
                    }
                    Object attachment = selKey.attachment();
                    if (attachment instanceof Connection connection) {
                        if (selKey.isReadable()) {
                            connection.runReadableTask();
                        } else if (selKey.isWritable()) {
                            connection.runConnectionTask("write_error",
                                    TransportFailureReason.WRITE_ERROR,
                                    connection::onWritable);
                        }
                    }
                } catch (Throwable throwable) {
                    try (TransportFailureObserver.Observation ignored =
                                 beginTransportFailure(
                                         TransportFailureReason.SELECTION_KEY_ERROR)) {
                        logThrowable(throwable,
                                new LogEntry("event", "selection_key_error"));
                        Object attachment = selKey.attachment();
                        if (attachment instanceof Connection connection) {
                            connection.failSafeClose();
                        } else {
                            selKey.cancel();
                        }
                    }
                }
            }
            batch.clear();
            // An indexed loop avoids a capturing lambda and an iterator on every turn.
            List<Runnable> expiredTasks = timeoutQueue.expired();
            for (int i = 0; i < expiredTasks.size(); i++)
                runLoopTask(expiredTasks.get(i), "timeout_task_error", TransportFailureReason.TIMEOUT_TASK_ERROR);
            Runnable task;
            int tasksRun = 0;
            while (tasksRun < MAX_QUEUED_TASKS_PER_TURN
                    && (task = taskQueue.poll()) != null) {
                runLoopTask(task, "task_error", TransportFailureReason.TASK_ERROR);
                tasksRun++;
            }
            // A busy producer must not keep the selector from observing reads and resets.
            // Make the next select return promptly when a finite task turn left work behind.
            if (!taskQueue.isEmpty())
                selector.wakeup();
        }
    }

    void register(@NonNull SocketChannel socketChannel, EventLoop.@NonNull ConnectionAdmission admission) {
        PendingRegistration pendingRegistration = new PendingRegistration(socketChannel, admission);
        pendingRegistrationCount.incrementAndGet();
        pendingRegistrations.add(pendingRegistration);

        if (registrationsClosed.get()) {
            closePendingRegistration(pendingRegistration);
            return;
        }

        taskQueue.add(() -> processPendingRegistration(pendingRegistration));

        // If shutdown raced with adding the task after its final queue drain, the registering
        // thread performs the cleanup. The pending ticket makes this idempotent with every other
        // race outcome.
        if (registrationsClosed.get()) {
            closePendingRegistration(pendingRegistration);
        }
        selector.wakeup(); // wakeup event loop thread to process task immediately
    }

    private void processPendingRegistration(@NonNull PendingRegistration pendingRegistration) {
        if (!claimPendingRegistration(pendingRegistration)) {
            return;
        }

        if (stop.get() || draining.get() || registrationsClosed.get()) {
            pendingRegistration.closeAndRelease();
            return;
        }

        try (TransportFailureObserver.Observation observation =
                     beginTransportFailure(TransportFailureReason.REGISTER_ERROR)) {
            try {
                doRegister(pendingRegistration);
                observation.discard();
            } catch (Throwable throwable) {
                logThrowable(throwable, new LogEntry("event", "register_error"));
                pendingRegistration.closeAndRelease();
            }
        }
    }

    private void doRegister(@NonNull PendingRegistration pendingRegistration) throws IOException {
        SocketChannel socketChannel = pendingRegistration.socketChannel;
        @Nullable SelectionKey selectionKey = null;
        @Nullable Connection connection = null;

        try {
            configureAcceptedSocket(socketChannel);
            selectionKey = socketChannel.register(selector, SelectionKey.OP_READ);
            connection = new Connection(socketChannel, selectionKey, pendingRegistration.admission);
            connectionCount.incrementAndGet();
            selectionKey.attach(connection);

            try {
                if (logger.enabled()) {
                    InetSocketAddress remoteAddress = connection.remoteAddress;
                    SocketAddress socketAddress = connection.peerAddress;
                    String remoteAddressString = remoteAddress != null
                            ? remoteAddress.toString()
                            : (socketAddress != null ? socketAddress.toString() : "unknown");
                    logger.log(
                            new LogEntry("event", "accept"),
                            new LogEntry("remote_address", remoteAddressString),
                            new LogEntry("id", connection.id));
                }
            } catch (Throwable throwable) {
                logThrowable(throwable,
                        new LogEntry("event", "accept_log_error"),
                        new LogEntry("id", connection.id));
            }
        } catch (Throwable throwable) {
            if (connection != null) {
                connection.failSafeClose(StreamTerminationReason.INTERNAL_ERROR, throwable);
            } else {
                if (selectionKey != null) {
                    selectionKey.cancel();
                }
                pendingRegistration.closeAndRelease();
            }

            if (throwable instanceof IOException ioException) {
                throw ioException;
            }
            if (throwable instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (throwable instanceof Error error) {
                throw error;
            }
            throw new IOException("Unexpected connection registration failure", throwable);
        }
    }

    static void configureAcceptedSocket(@NonNull SocketChannel socketChannel) throws IOException {
        socketChannel.configureBlocking(false);
        try {
            // Response headers and bodies may use separate writes. Avoid holding a small
            // body behind Nagle while a keep-alive peer delays acknowledging the headers.
            socketChannel.setOption(StandardSocketOptions.TCP_NODELAY, true);
        } catch (IOException ignored) {
            // This optional tuning can fail if the peer has already reset the socket.
            // Registration and the first read/write retain their own failure diagnostics.
        }
    }

    private boolean claimPendingRegistration(@NonNull PendingRegistration pendingRegistration) {
        if (!pendingRegistration.claim()) {
            return false;
        }

        pendingRegistrations.remove(pendingRegistration);
        pendingRegistrationCount.decrementAndGet();
        return true;
    }

    private void closePendingRegistration(@NonNull PendingRegistration pendingRegistration) {
        if (claimPendingRegistration(pendingRegistration)) {
            pendingRegistration.closeAndRelease();
        }
    }

    private void closePendingRegistrations() {
        PendingRegistration pendingRegistration;
        while ((pendingRegistration = pendingRegistrations.poll()) != null) {
            if (pendingRegistration.claim()) {
                pendingRegistrationCount.decrementAndGet();
                pendingRegistration.closeAndRelease();
            }
        }
    }

    void closeBeforeStart() {
        synchronized (lifecycleLock) {
            if (started || closedBeforeStart) {
                return;
            }

            closedBeforeStart = true;
            registrationsClosed.set(true);
            closePendingRegistrations();
            CloseUtils.closeQuietly(selector);
        }
        notifyTermination();
    }

    boolean resourcesClosed() {
        return !selector.isOpen();
    }

    private void notifyTermination() {
        try {
            terminationHandler.run();
        } catch (Throwable ignored) {
            // Parent lifecycle notification must not escape cleanup.
        }
    }

    private void runLoopTask(@NonNull Runnable task, @NonNull String failureEvent,
                             @NonNull TransportFailureReason failureReason) {
        try (TransportFailureObserver.Observation observation =
                     beginTransportFailure(failureReason)) {
            try {
                task.run();
                observation.discard();
            } catch (Throwable throwable) {
                logThrowable(throwable, new LogEntry("event", failureEvent));
            }
        }
    }

    private TransportFailureObserver.@NonNull Observation beginTransportFailure(
            @NonNull TransportFailureReason reason) {
        return TransportFailureObservations.beginSafely(
                transportFailureObserver, reason);
    }

    private void logThrowable(@NonNull Throwable throwable, @NonNull LogEntry @NonNull ... entries) {
        try {
            if (logger.failureEnabled()) {
                logger.logFailure(throwable, entries);
            }
        } catch (Throwable ignored) {
            // Logging must not terminate the event loop.
        }
    }
}
