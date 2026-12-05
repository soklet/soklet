/*
 * Copyright 2022-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet;

import com.soklet.exception.IllegalRequestException;
import com.soklet.internal.HelperThreads;
import com.soklet.internal.microhttp.ConnectionListener;
import com.soklet.internal.microhttp.EventLoop;
import com.soklet.internal.microhttp.Handler;
import com.soklet.internal.microhttp.Header;
import com.soklet.internal.microhttp.LogEntry;
import com.soklet.internal.microhttp.Logger;
import com.soklet.internal.microhttp.MicrohttpRequest;
import com.soklet.internal.microhttp.MicrohttpResponse;
import com.soklet.internal.microhttp.Options;
import com.soklet.internal.microhttp.OptionsBuilder;
import com.soklet.internal.microhttp.StreamLifecycleCoordinator;
import com.soklet.internal.microhttp.StreamingMicrohttpResponses;
import com.soklet.internal.microhttp.UnparsedRequestRejection;
import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.IdentityHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import static com.soklet.internal.ObjectIdentity.sameInstance;
import static com.soklet.Utilities.emptyByteArray;
import static com.soklet.Utilities.trimAggressivelyToEmpty;
import static java.lang.String.format;
import static java.util.Locale.ENGLISH;
import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class DefaultHttpServer implements HttpServer {
	private enum ResponseOwner { UNCLAIMED, HANDLER, TIMEOUT }
	@NonNull
	private static final String DEFAULT_HOST;
	@NonNull
	private static final Integer DEFAULT_CONCURRENCY;
	@NonNull
	private static final Duration DEFAULT_REQUEST_HEADER_TIMEOUT;
	@NonNull
	private static final Duration DEFAULT_REQUEST_BODY_TIMEOUT;
	@NonNull
	private static final Duration DEFAULT_RESPONSE_WRITE_IDLE_TIMEOUT;
	@NonNull
	private static final ResponseCompressor DEFAULT_RESPONSE_COMPRESSOR;
	@NonNull
	private static final RequestDecompressionPolicy DEFAULT_REQUEST_DECOMPRESSION_POLICY;
	@NonNull
	private static final Duration DEFAULT_REQUEST_HANDLER_TIMEOUT;
	@NonNull
	private static final Duration DEFAULT_SOCKET_SELECT_TIMEOUT;
	@NonNull
	private static final Integer DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES;
	@NonNull
	private static final Integer DEFAULT_MAXIMUM_HEADER_COUNT;
	@NonNull
	private static final Integer DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES;
	@NonNull
	private static final Integer DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES;
	@NonNull
	private static final Integer DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES;
	@NonNull
	private static final Integer DEFAULT_SOCKET_PENDING_CONNECTION_LIMIT;
	@NonNull
	private static final Integer DEFAULT_CONCURRENT_CONNECTION_LIMIT;
	@NonNull
	private static final Integer DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY_MULTIPLIER;
	@NonNull
	private static final Integer DEFAULT_VIRTUAL_REQUEST_HANDLER_CONCURRENCY_MULTIPLIER;
	@NonNull
	private static final Integer DEFAULT_STREAMING_QUEUE_CAPACITY_IN_BYTES;
	@NonNull
	private static final Integer DEFAULT_STREAMING_CHUNK_SIZE_IN_BYTES;
	@NonNull
	private static final Duration DEFAULT_STREAMING_RESPONSE_TIMEOUT;
	@NonNull
	static final Integer DEFAULT_STREAMING_LIFECYCLE_CAPACITY;
	@NonNull
	static final Integer DEFAULT_STREAMING_CALLBACK_CONCURRENCY;
	@NonNull
	static final Duration DEFAULT_STREAMING_CLEANUP_TIMEOUT;
	private static final @NonNull Integer UNPARSED_REQUEST_CAPTURE_LIMIT_IN_BYTES;
	private static final @NonNull Integer UNPARSED_RESPONSE_SIZE_LIMIT_IN_BYTES;

	static {
		DEFAULT_HOST = "0.0.0.0";
		DEFAULT_CONCURRENCY = Runtime.getRuntime().availableProcessors();
		DEFAULT_REQUEST_HEADER_TIMEOUT = Duration.ofSeconds(60);
		DEFAULT_REQUEST_BODY_TIMEOUT = Duration.ofSeconds(60);
		DEFAULT_RESPONSE_WRITE_IDLE_TIMEOUT = Duration.ofSeconds(60);
		DEFAULT_RESPONSE_COMPRESSOR = ResponseCompressor.disabledInstance();
		DEFAULT_REQUEST_DECOMPRESSION_POLICY = RequestDecompressionPolicy.disabledInstance();
		DEFAULT_REQUEST_HANDLER_TIMEOUT = Duration.ofSeconds(60);
		DEFAULT_SOCKET_SELECT_TIMEOUT = Duration.ofMillis(100);
		DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES = 1_024 * 1_024 * 10;
		DEFAULT_MAXIMUM_HEADER_COUNT = 100;
		DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES = 64 * 1_024;
		DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES = 8_192;
		DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES = 1_024 * 64;
		DEFAULT_SOCKET_PENDING_CONNECTION_LIMIT = 0;
		DEFAULT_CONCURRENT_CONNECTION_LIMIT = 8_192;
		DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY_MULTIPLIER = 64;
		DEFAULT_VIRTUAL_REQUEST_HANDLER_CONCURRENCY_MULTIPLIER = 16;
		DEFAULT_STREAMING_QUEUE_CAPACITY_IN_BYTES = 1_024 * 1_024;
		DEFAULT_STREAMING_CHUNK_SIZE_IN_BYTES = 1_024 * 16;
		DEFAULT_STREAMING_RESPONSE_TIMEOUT = Duration.ZERO;
		DEFAULT_STREAMING_LIFECYCLE_CAPACITY = 256;
		DEFAULT_STREAMING_CALLBACK_CONCURRENCY = 4;
		DEFAULT_STREAMING_CLEANUP_TIMEOUT = Duration.ofSeconds(5);
		UNPARSED_REQUEST_CAPTURE_LIMIT_IN_BYTES = 64 * 1_024;
		UNPARSED_RESPONSE_SIZE_LIMIT_IN_BYTES = 64 * 1_024;
	}

	@NonNull
	private final Integer port;
	@NonNull
	private final String host;
	@NonNull
	private final Integer concurrency;
	@NonNull
	private final Duration requestHeaderTimeout;
	@NonNull
	private final Duration requestBodyTimeout;
	@NonNull
	private final Duration responseWriteIdleTimeout;
	@NonNull
	private final ResponseCompressor responseCompressor;
	@NonNull
	private final RequestDecompressionPolicy requestDecompressionPolicy;
	@NonNull
	private final Duration requestHandlerTimeout;
	@NonNull
	private final Integer requestHandlerConcurrency;
	@NonNull
	private final Integer requestHandlerQueueCapacity;
	@NonNull
	private final Duration socketSelectTimeout;
	@NonNull
	private final Integer maximumRequestSizeInBytes;
	@NonNull
	private final Integer maximumRequestBodySizeInBytes;
	@NonNull
	private final Integer maximumHeaderCount;
	@NonNull
	private final Integer maximumHeadersSizeInBytes;
	@NonNull
	private final Integer maximumRequestTargetLengthInBytes;
	@NonNull
	private final Integer requestReadBufferSizeInBytes;
	@NonNull
	private final Integer socketPendingConnectionLimit;
	@NonNull
	private final Integer concurrentConnectionLimit;
	@NonNull
	private final MultipartParser multipartParser;
	@NonNull
	private final IdGenerator<?> idGenerator;
	@NonNull
	private final ReentrantLock lock;
	@NonNull
	private final Supplier<@NonNull ExecutorService> requestHandlerExecutorServiceSupplier;
	@NonNull
	private final Supplier<@NonNull ExecutorService> streamingExecutorServiceSupplier;
	@NonNull
	private final BuiltInTransportLifecycleAdapter lifecycleAdapter;
	@NonNull
	private volatile Runnable startSetupHook = () -> {};
	@NonNull
	private final Integer streamingLifecycleCapacity;
	@NonNull
	private final Integer streamingCallbackConcurrency;
	@NonNull
	private final Duration streamingCleanupTimeout;
	@NonNull
	private final Integer streamingQueueCapacityInBytes;
	@NonNull
	private final Integer streamingChunkSizeInBytes;
	@NonNull
	private final Duration streamingResponseTimeout;
	@NonNull
	private final Duration streamingResponseIdleTimeout;
	@Nullable
	private volatile ExecutorService requestHandlerExecutorService;
	@Nullable
	private volatile Supplier<@NonNull Optional<AdmissionFence.@NonNull Admission>> outerRequestAdmissionSupplier;
	@Nullable
	private volatile ExecutorService streamingExecutorService;
	@Nullable
	private volatile StreamLifecycleCoordinator streamLifecycleCoordinator;
	@Nullable
	private volatile Supplier<@NonNull StreamLifecycleCoordinator> streamLifecycleCoordinatorFactoryForTests;
	@Nullable
	private volatile ScheduledExecutorService streamingTimeoutExecutorService;
	@Nullable
	private volatile AtomicBoolean streamingForcedShutdownStarted;
	@Nullable
	private volatile TimeoutScheduler requestHandlerTimeoutScheduler;
	@Nullable
	private volatile RequestHandler requestHandler;
	@NonNull
	private volatile LifecycleObserver lifecycleObserver = LifecycleObserver.defaultInstance();
	@NonNull
	private volatile LifecyclePolicy lifecyclePolicy = LifecyclePolicy.defaultInstance();
	@Nullable
	private volatile MetricsCollector metricsCollector;
	@Nullable
	private volatile ResponseMarshaler responseMarshaler;
	@Nullable
	private volatile EventLoop eventLoop;
	@Nullable
	private volatile InetSocketAddress boundAddress;

	DefaultHttpServer(@NonNull Builder builder) {
		requireNonNull(builder);

		this.lock = new ReentrantLock();

		this.port = builder.port;
		this.host = builder.host != null ? builder.host : DEFAULT_HOST;
		this.concurrency = builder.concurrency != null ? builder.concurrency : DEFAULT_CONCURRENCY;
		this.maximumRequestSizeInBytes = builder.maximumRequestSizeInBytes != null ? builder.maximumRequestSizeInBytes : DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES;
		this.maximumRequestBodySizeInBytes = builder.maximumRequestBodySizeInBytes != null
				? builder.maximumRequestBodySizeInBytes : this.maximumRequestSizeInBytes;
		this.maximumHeaderCount = builder.maximumHeaderCount != null ? builder.maximumHeaderCount : DEFAULT_MAXIMUM_HEADER_COUNT;
		this.maximumHeadersSizeInBytes = builder.maximumHeadersSizeInBytes != null ? builder.maximumHeadersSizeInBytes : DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES;
		this.maximumRequestTargetLengthInBytes = builder.maximumRequestTargetLengthInBytes != null ? builder.maximumRequestTargetLengthInBytes : DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES;
		this.requestReadBufferSizeInBytes = builder.requestReadBufferSizeInBytes != null ? builder.requestReadBufferSizeInBytes : DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES;
		this.requestHeaderTimeout = builder.requestHeaderTimeout != null ? builder.requestHeaderTimeout : DEFAULT_REQUEST_HEADER_TIMEOUT;
		this.requestBodyTimeout = builder.requestBodyTimeout != null ? builder.requestBodyTimeout : DEFAULT_REQUEST_BODY_TIMEOUT;
		this.responseWriteIdleTimeout = builder.responseWriteIdleTimeout != null ? builder.responseWriteIdleTimeout : DEFAULT_RESPONSE_WRITE_IDLE_TIMEOUT;
		this.responseCompressor = builder.responseCompressor != null ? builder.responseCompressor : DEFAULT_RESPONSE_COMPRESSOR;
		this.requestDecompressionPolicy = builder.requestDecompressionPolicy != null ? builder.requestDecompressionPolicy : DEFAULT_REQUEST_DECOMPRESSION_POLICY;
		this.requestHandlerTimeout = builder.requestHandlerTimeout != null ? builder.requestHandlerTimeout : DEFAULT_REQUEST_HANDLER_TIMEOUT;
		this.socketSelectTimeout = builder.socketSelectTimeout != null ? builder.socketSelectTimeout : DEFAULT_SOCKET_SELECT_TIMEOUT;
		this.socketPendingConnectionLimit = builder.socketPendingConnectionLimit != null ? builder.socketPendingConnectionLimit : DEFAULT_SOCKET_PENDING_CONNECTION_LIMIT;
		this.concurrentConnectionLimit = builder.concurrentConnectionLimit != null ? builder.concurrentConnectionLimit : DEFAULT_CONCURRENT_CONNECTION_LIMIT;
		this.multipartParser = builder.multipartParser != null ? builder.multipartParser : DefaultMultipartParser.defaultInstance();
		this.idGenerator = builder.idGenerator != null ? builder.idGenerator : IdGenerator.defaultInstance();

		if (this.port < 0 || this.port > 65_535)
			throw new IllegalArgumentException("Port must be between 0 and 65535");

		if (this.concurrency < 1)
			throw new IllegalArgumentException("Concurrency must be > 0");

		if (this.requestReadBufferSizeInBytes < 1)
			throw new IllegalArgumentException("Request read buffer size must be > 0");

		if (this.socketSelectTimeout.isNegative() || this.socketSelectTimeout.isZero())
			throw new IllegalArgumentException("Socket select timeout must be > 0");

		int defaultRequestHandlerConcurrency = Math.max(1,
				this.concurrency * DEFAULT_VIRTUAL_REQUEST_HANDLER_CONCURRENCY_MULTIPLIER);

		this.requestHandlerConcurrency = builder.requestHandlerConcurrency != null
				? builder.requestHandlerConcurrency
				: defaultRequestHandlerConcurrency;

		if (this.requestHandlerConcurrency < 1)
			throw new IllegalArgumentException("Request handler concurrency must be > 0");

		this.requestHandlerQueueCapacity = builder.requestHandlerQueueCapacity != null
				? builder.requestHandlerQueueCapacity
				: Math.max(1, this.requestHandlerConcurrency * DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY_MULTIPLIER);

		if (this.requestHandlerQueueCapacity < 1)
			throw new IllegalArgumentException("Request handler queue capacity must be > 0");

		if (this.maximumRequestSizeInBytes < 1)
			throw new IllegalArgumentException("Maximum request size must be > 0");

		if (this.maximumRequestBodySizeInBytes < 1)
			throw new IllegalArgumentException("Maximum request body size must be > 0");

		if (this.maximumRequestBodySizeInBytes > this.maximumRequestSizeInBytes)
			throw new IllegalArgumentException("Maximum request body size must not exceed maximum request size");

		if (this.maximumHeaderCount < 1)
			throw new IllegalArgumentException("Maximum header count must be > 0");

		if (this.maximumHeadersSizeInBytes < 1)
			throw new IllegalArgumentException("Maximum headers size must be > 0");

		if (this.maximumRequestTargetLengthInBytes < 1)
			throw new IllegalArgumentException("Maximum request target length must be > 0");

		if (this.requestHeaderTimeout.isNegative() || this.requestHeaderTimeout.isZero())
			throw new IllegalArgumentException("Request header timeout must be > 0");

		if (this.requestBodyTimeout.isNegative() || this.requestBodyTimeout.isZero())
			throw new IllegalArgumentException("Request body timeout must be > 0");

		if (this.responseWriteIdleTimeout.isNegative())
			throw new IllegalArgumentException("Response write idle timeout must be >= 0");

		this.requestHandlerExecutorServiceSupplier = builder.requestHandlerExecutorServiceSupplier != null ? builder.requestHandlerExecutorServiceSupplier : () -> {
			String threadNamePrefix = "request-handler-";
			int threadPoolSize = getRequestHandlerConcurrency();
			int queueCapacity = getRequestHandlerQueueCapacity();

			ThreadFactory threadFactory = Utilities.createVirtualThreadFactory(threadNamePrefix, (Thread thread, Throwable throwable) -> {
				safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Unexpected exception occurred during server HTTP request processing")
						.throwable(throwable)
						.build());
			});

			return new ThreadPoolExecutor(
					threadPoolSize,
					threadPoolSize,
					0L,
					TimeUnit.MILLISECONDS,
					new ArrayBlockingQueue<>(queueCapacity),
					threadFactory);
		};

		this.streamingLifecycleCapacity = builder.streamingLifecycleCapacity != null
				? builder.streamingLifecycleCapacity
				: DEFAULT_STREAMING_LIFECYCLE_CAPACITY;

		if (this.streamingLifecycleCapacity < 1 || this.streamingLifecycleCapacity > Integer.MAX_VALUE / 2)
			throw new IllegalArgumentException("Streaming lifecycle capacity must be between 1 and Integer.MAX_VALUE / 2");

		this.streamingCallbackConcurrency = builder.streamingCallbackConcurrency != null
				? builder.streamingCallbackConcurrency
				: DEFAULT_STREAMING_CALLBACK_CONCURRENCY;

		if (this.streamingCallbackConcurrency < 1 || this.streamingCallbackConcurrency > this.streamingLifecycleCapacity)
			throw new IllegalArgumentException("Streaming callback concurrency must be positive and no greater than streaming lifecycle capacity");

		this.streamingCleanupTimeout = builder.streamingCleanupTimeout != null
				? builder.streamingCleanupTimeout
				: DEFAULT_STREAMING_CLEANUP_TIMEOUT;

		try {
			if (this.streamingCleanupTimeout.toNanos() <= 0L)
				throw new IllegalArgumentException("Streaming cleanup timeout must be > 0");
		} catch (ArithmeticException overflow) {
			throw new IllegalArgumentException("Streaming cleanup timeout must be representable in nanoseconds", overflow);
		}

		this.streamingQueueCapacityInBytes = builder.streamingQueueCapacityInBytes != null
				? builder.streamingQueueCapacityInBytes
				: DEFAULT_STREAMING_QUEUE_CAPACITY_IN_BYTES;

		if (this.streamingQueueCapacityInBytes < 1)
			throw new IllegalArgumentException("Streaming queue capacity must be > 0");

		this.streamingChunkSizeInBytes = builder.streamingChunkSizeInBytes != null
				? builder.streamingChunkSizeInBytes
				: DEFAULT_STREAMING_CHUNK_SIZE_IN_BYTES;

		if (this.streamingChunkSizeInBytes < 1)
			throw new IllegalArgumentException("Streaming chunk size must be > 0");

		this.streamingResponseTimeout = builder.streamingResponseTimeout != null
				? builder.streamingResponseTimeout
				: DEFAULT_STREAMING_RESPONSE_TIMEOUT;

		try {
			if (this.streamingResponseTimeout.toNanos() < 0L)
				throw new IllegalArgumentException("Streaming response timeout must be >= 0");
		}
		catch (ArithmeticException overflow) {
			throw new IllegalArgumentException("Streaming response timeout must be representable in nanoseconds", overflow);
		}

		this.streamingResponseIdleTimeout = builder.streamingResponseIdleTimeout != null
				? builder.streamingResponseIdleTimeout
				: this.requestBodyTimeout;

		try {
			if (this.streamingResponseIdleTimeout.toNanos() < 0L)
				throw new IllegalArgumentException("Streaming response idle timeout must be >= 0");
		}
		catch (ArithmeticException overflow) {
			throw new IllegalArgumentException("Streaming response idle timeout must be representable in nanoseconds", overflow);
		}

		this.streamingExecutorServiceSupplier = builder.streamingExecutorServiceSupplier != null ? builder.streamingExecutorServiceSupplier : () -> {
			String threadNamePrefix = "streaming-";
			// Lifecycle admission bounds the number of producer tasks and retained
			// cleanup lifetimes. Each admitted producer gets its own virtual thread.
			return Utilities.createVirtualThreadsNewThreadPerTaskExecutor(threadNamePrefix, (Thread thread, Throwable throwable) -> {
				safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Unexpected exception occurred during server streaming response processing")
						.throwable(throwable)
						.build());
			});
		};

		if (this.requestHandlerTimeout.isNegative() || this.requestHandlerTimeout.isZero())
			throw new IllegalArgumentException("Request handler timeout must be > 0");

		if (this.concurrentConnectionLimit < 0)
			throw new IllegalArgumentException("Concurrent connection limit must be >= 0");

		this.lifecycleAdapter = new BuiltInTransportLifecycleAdapter(
				InternalLifecycleComponentType.HTTP, new HttpLifecycleOperations(),
				this::getGracefulShutdownTimeout,
				this::getForcedShutdownTimeout);
	}

	@NonNull
	@Override
	public TransportIdentity getTransportIdentity() {
		return getLifecycleAdapter().identity().publicIdentity();
	}

	@NonNull
	@Override
	public TransportRuntime attach(
			@NonNull HttpTransportAttachmentContext attachmentContext,
			@NonNull StartupContext startupContext) {
		requireNonNull(startupContext);
		HttpTransportAttachmentContext exactContext = requireNonNull(
				attachmentContext);
		initialize(exactContext.getSokletConfig(),
				exactContext.getAdmissionFencedRequestHandler());
		this.outerRequestAdmissionSupplier = exactContext.builtInDispatchAdmissionSupplier();
		return getLifecycleAdapter().delegatedRuntime(
				exactContext.getTransportTerminationSignal(), exactContext.executionOwnerToken(),
				DefaultHttpServer.this::start);
	}

	public void start() {
		getLock().lock();

		try {
			if (getLifecycleAdapter().shutdownInProgress())
				throw new IllegalStateException(
						"Cannot start HTTP server while shutdown is in progress");
			if (isStarted())
				return;

			if (getRequestHandler().isEmpty())
				throw new IllegalStateException(format("No %s was registered for %s", RequestHandler.class, getClass()));

			BuiltInTransportLifecycleAdapter.Generation lifecycleGeneration =
					getLifecycleAdapter().beginStart();
			AtomicBoolean streamingForcedShutdownStarted = new AtomicBoolean();
			this.streamingForcedShutdownStarted = streamingForcedShutdownStarted;
			try {
				this.startSetupHook.run();

			OptionsBuilder optionsBuilder = OptionsBuilder.newBuilder()
					.withHost(getHost())
					.withPort(getPort())
					.withConcurrency(getConcurrency())
					.withRequestHeaderTimeout(getRequestHeaderTimeout())
					.withRequestBodyTimeout(getRequestBodyTimeout())
					.withResponseWriteIdleTimeout(getResponseWriteIdleTimeout())
					.withResolution(getSocketSelectTimeout())
					.withReadBufferSize(getRequestReadBufferSizeInBytes())
					.withMaxRequestSize(getMaximumRequestSizeInBytes())
					.withMaxRequestBodySize(getMaximumRequestBodySizeInBytes())
					.withMaxHeaderCount(getMaximumHeaderCount())
					.withMaxHeadersSize(getMaximumHeadersSizeInBytes())
					.withMaxRequestTargetLength(getMaximumRequestTargetLengthInBytes())
					.withAcceptLength(getSocketPendingConnectionLimit())
					.withMaxConnections(getConcurrentConnectionLimit())
					.withUnparsedRequestCaptureLimitInBytes(
							UNPARSED_REQUEST_CAPTURE_LIMIT_IN_BYTES)
					.withUnparsedResponseSizeLimitInBytes(
							UNPARSED_RESPONSE_SIZE_LIMIT_IN_BYTES);
			Options options = optionsBuilder.build();

			Logger logger = transportLogger();

			ConnectionListener connectionListener = new ConnectionListener() {
				@Override
				public void willAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
					notifyWillAcceptConnection(remoteAddress);
				}

				@Override
				public void didAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
					notifyDidAcceptConnection(remoteAddress);
				}

				@Override
				public void didFailToAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
					notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.MAX_CONNECTIONS, null);
				}

				@Override
				public void didFailToAcceptConnection(@Nullable InetSocketAddress remoteAddress,
																							@Nullable Throwable throwable) {
					notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, throwable);
				}

				@Override
				public void didTerminateEventLoop(@NonNull EventLoop eventLoop,
																			@NonNull Throwable throwable) {
					// The failure signal is the first framework-visible consequence.  The
					// adapter's coordinator exclusively owns transport-wide quiesce/force.
					getLifecycleAdapter().signalUnexpectedFailure(lifecycleGeneration, throwable);
					notifyDidFailToAcceptConnection(null,
							ConnectionRejectionReason.INTERNAL_ERROR, throwable);
				}
			};

			// Each parsed dispatch holds both the built-in and, when decorated,
			// framework admissions before the application worker is queued.
			Map<MicrohttpRequest, HttpDispatchAdmission> lifecycleAdmissions =
					Collections.synchronizedMap(new IdentityHashMap<>());
			Supplier<Optional<AdmissionFence.Admission>> outerAdmissionSupplier = this.outerRequestAdmissionSupplier;
			Handler handlerDelegate = ((microhttpRequest, microHttpCallback) -> {
				HttpDispatchAdmission dispatchAdmission = lifecycleAdmissions.get(microhttpRequest);
				ExecutorService requestHandlerExecutorServiceReference = this.requestHandlerExecutorService;
				TimeoutScheduler requestHandlerTimeoutSchedulerReference = this.requestHandlerTimeoutScheduler;
				InetSocketAddress remoteAddress = microhttpRequest.remoteAddress();
				String requestTarget = microhttpRequest.uri();

				notifyWillAcceptRequest(remoteAddress, requestTarget);

				if (requestHandlerExecutorServiceReference == null) {
					IllegalStateException executorUnavailableException = new IllegalStateException("Request handler executor service is unavailable");

					notifyDidFailToAcceptRequest(remoteAddress, requestTarget, RequestRejectionReason.INTERNAL_ERROR, executorUnavailableException);

					safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Request handler executor service is unavailable").build());
					try {
						microHttpCallback.accept(provideMicrohttpFailsafeResponse(503, microhttpRequest,
								executorUnavailableException));
					} catch (Throwable t2) {
						safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "An error occurred while writing a failsafe response")
								.throwable(t2)
								.build());
					}
					return;
				}

				AtomicReference<ResponseOwner> responseOwner = new AtomicReference<>(ResponseOwner.UNCLAIMED);
				AtomicReference<MicrohttpResponse> timeoutResponseRef = new AtomicReference<>();
				AtomicReference<TimeoutScheduler.ScheduledTask> timeoutFutureRef = new AtomicReference<>();
				AtomicReference<Thread> handlerThreadRef = new AtomicReference<>();
				Object handlerThreadLock = new Object();
				AtomicReference<MicrohttpResponse> unparsedFallbackResponseRef = new AtomicReference<>();
				Thread submittingThread = Thread.currentThread();
				AtomicBoolean executedInline = new AtomicBoolean(false);

				if (requestHandlerTimeoutSchedulerReference != null && !requestHandlerTimeoutSchedulerReference.isShutdown()) {
					timeoutFutureRef.set(requestHandlerTimeoutSchedulerReference.schedule(() -> {
						MicrohttpResponse rejectionFallback = unparsedFallbackResponseRef.get();
						MicrohttpResponse timeoutResponse = rejectionFallback != null ? rejectionFallback : withConnectionClose(
								provideMicrohttpFailsafeResponse(503, microhttpRequest, new TimeoutException("Request handling timed out")));
						timeoutResponseRef.set(timeoutResponse);
						if (!responseOwner.compareAndSet(ResponseOwner.UNCLAIMED, ResponseOwner.TIMEOUT))
							return;

						// Retirement takes the same monitor, so a pooled worker cannot start
						// another request while this request's interrupt is still in flight.
						synchronized (handlerThreadLock) {
							Thread handlerThread = handlerThreadRef.getAndSet(null);
							if (handlerThread != null)
								handlerThread.interrupt();
						}

						try {
							microHttpCallback.accept(timeoutResponse);
						} catch (Throwable t2) {
							safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "An error occurred while writing a timeout response")
									.throwable(t2)
									.build());
						}
					}, getRequestHandlerTimeout()));
				}

				try {
					requestHandlerExecutorServiceReference.submit(() -> {
						// Refuse caller-runs/direct dispatch before publishing a handler
						// thread or entering application code. A handler timeout must never
						// interrupt the connection selector through handlerThreadRef.
						if (sameInstance(Thread.currentThread(), submittingThread)) {
							executedInline.set(true);
							return;
						}
						try {
							synchronized (handlerThreadLock) {
								if (responseOwner.get() != ResponseOwner.UNCLAIMED)
									return;
								handlerThreadRef.set(Thread.currentThread());
							}

							RequestHandler requestHandler = getRequestHandler().orElse(null);

							if (requestHandler == null)
								return;

							Request request = null;

							try (HttpTransportResponseFeedback feedback = HttpTransportResponseFeedback.create()) {
								notifyWillReadRequest(remoteAddress, requestTarget);

								// Normalize body
								byte[] body = microhttpRequest.body();
								int encodedBodySizeInBytes = body == null ? 0 : body.length;

								if (body != null && body.length == 0)
									body = null;

								List<Header> requestHeaders = microhttpRequest.headers();
								boolean contentTooLarge = microhttpRequest.contentTooLarge();

								// Transparently decompress the body if the (opt-in) policy applies.
								// Size/ratio violations use Soklet's normal content-too-large response path.
								if (!contentTooLarge) {
									try {
										DecompressedRequestBody decompressedRequestBody = maybeDecompressRequestBody(requestHeaders, body);

										if (decompressedRequestBody != null) {
											body = decompressedRequestBody.body();
											requestHeaders = decompressedRequestBody.adjustedHeaders();
										}
									} catch (RequestBodyDecompressionException e) {
										if (e.getReason() != RequestBodyDecompressionException.Reason.DECOMPRESSED_CONTENT_TOO_LARGE)
											throw e;

										contentTooLarge = true;
										body = null;
									}
								}

								HttpMethod httpMethod;

								try {
									String normalizedMethod = microhttpRequest.parsedMethod();

									if (normalizedMethod.equals("PRI"))
										throw new IllegalRequestException("HTTP/2.0 Connection Preface specified, but Soklet only supports HTTP/1.1");

									httpMethod = HttpMethod.valueOf(normalizedMethod);
								} catch (IllegalArgumentException e) {
									throw new IllegalRequestException("Unsupported HTTP method specified");
								}

								request = Request.withRawUrl(httpMethod, microhttpRequest.parsedUri())
										.lifecycleAdmission(dispatchAdmission == null ? null : dispatchAdmission.outer())
										.multipartParser(getMultipartParser())
										.idGenerator(getIdGenerator())
										.microhttpHeaders(requestHeaders)
										.body(body)
										.encodedBodySizeInBytes(encodedBodySizeInBytes)
										.remoteAddress(microhttpRequest.remoteAddress())
										.contentTooLarge(contentTooLarge)
										.build();

								notifyDidReadRequest(remoteAddress, requestTarget);

								Request requestForResponse = request;

								requestHandler.handleRequest(requestForResponse, HttpTransportResponseFeedback.fromWriter(feedback, requestResult -> {
									HttpResponseStreamObservation observation = requestResult.getResponseStreamObservation();
									// Elect response ownership before reserving or submitting an HTTP
									// stream. A late handler observes the timeout's finite response.
									if (!responseOwner.compareAndSet(ResponseOwner.UNCLAIMED, ResponseOwner.HANDLER)) {
										if (responseOwner.get() == ResponseOwner.TIMEOUT) {
											// The timeout snapshot was published before its ownership CAS.
											// Release only an owned, already-open body; lazy sources must
											// remain unopened and duplicate handler offers retain ownership.
											Throwable cleanupFailure = null;
											try { requestResult.getMarshaledResponse().close(); }
											catch (Throwable failure) { cleanupFailure = failure; }
											MicrohttpResponse timeoutResponse = requireNonNull(timeoutResponseRef.get());
											if (observation != null)
												observation.recordFiniteHandoff(httpMethod, timeoutResponse.bodyLength());
											return HttpTransportResponseOutcome.replaced(
													describeFiniteTransportResponse(timeoutResponse), cleanupFailure, null);
										}
										throw new RejectedExecutionException("Response ownership has already been claimed.");
									}
									cancelTimeout(timeoutFutureRef.getAndSet(null));
									MicrohttpResponse microhttpResponse;
									StreamLifecycleCoordinator terminationCoordinator = this.streamLifecycleCoordinator;
									// Establish the admitted stream before source construction, which
									// can already elect a terminal outcome before preparation is published.
									// Only a streaming MarshaledResponse yields a streaming transport response.
									boolean streamCandidate = observation != null && requestResult.getMarshaledResponse().isStreaming();
									Instant streamEstablishedAt = streamCandidate ? Instant.now() : null;
									long streamEstablishedNanos = streamCandidate ? System.nanoTime() : 0L;
									try {
										microhttpResponse = toMicrohttpResponse(requestForResponse,
												requestResult.getResourceMethod().orElse(null),
												requestResult.getMarshaledResponse(),
												requestResult.getHeadResponseCompressionBody().orElse(null),
												requestResult.getHeadResponseBodyLength().orElse(null),
												streamingForcedShutdownStarted::get, observation);
										// Resolve transport-owned protocol replacement synchronously, so
										// write/finish observation receives the response actually offered.
										microhttpResponse = StreamingMicrohttpResponses.forRequestVersion(
												microhttpResponse, microhttpRequest.parsedVersion());
									} catch (Throwable preparationFailure) {
										Runnable reportRejection = () -> {
											if (requestResult.getMarshaledResponse().isStreaming()) {
												Runnable notification = () -> notifyDidTerminateResponseStream(
														observation == null ? requestForResponse : observation.getRequest(),
														requestResult.getResourceMethod().orElse(null), requestResult.getMarshaledResponse(),
														Instant.now(), Duration.ZERO, streamingForcedShutdownStarted.get()
																? StreamTerminationReason.SERVER_STOPPING
																: preparationFailure instanceof RejectedExecutionException
																		? StreamTerminationReason.BACKPRESSURE : StreamTerminationReason.PRODUCER_FAILED,
														preparationFailure);
												if ((terminationCoordinator == null || !terminationCoordinator.dispatchRejectionObserver(notification))
														&& (terminationCoordinator == null || terminationCoordinator.snapshot().accepting())
														&& !streamingForcedShutdownStarted.get())
													safelyLog(LogEvent.with(LogEventType.RESPONSE_STREAM_CANCELED,
															"Unadmitted stream rejection observer capacity was unavailable.")
															.request(requestForResponse).build());
											} else
												safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Unable to prepare response")
														.throwable(preparationFailure).build());
										};
										try {
											int statusCode = preparationFailure instanceof RejectedExecutionException ? 503 : 500;
											MicrohttpResponse failsafeResponse = provideMicrohttpFailsafeResponse(statusCode, microhttpRequest, preparationFailure);
											if (statusCode == 503) failsafeResponse = withConnectionClose(failsafeResponse);
											MarshaledResponse replacement = describeFiniteTransportResponse(failsafeResponse);
											Throwable writeFailure = null;
											try {
												microHttpCallback.accept(failsafeResponse);
												if (observation != null) observation.recordFiniteHandoff(httpMethod, failsafeResponse.bodyLength());
											}
											catch (Throwable throwable) { writeFailure = throwable; }
											return HttpTransportResponseOutcome.replaced(replacement, preparationFailure, writeFailure);
										} finally {
											// Offer the wire response before application observer entry, and
											// dispatch rejection through bounded callback work. Finite
											// handling finish never waits for application observers.
											reportRejection.run();
										}
									}

									if (microhttpResponse.streaming() && observation != null) {
										// A streaming response implies a stream candidate, so the times were read above; the fallback
										// only satisfies the type system.
										Instant establishedAt = streamEstablishedAt != null ? streamEstablishedAt : Instant.now();
										long establishedNanos = streamEstablishedAt != null ? streamEstablishedNanos : System.nanoTime();
										observation.prepare(new DefaultStreamingResponseHandle(ServerType.HTTP, observation.getRequest(),
												requestResult.getResourceMethod().orElse(null), requestResult.getMarshaledResponse(), establishedAt),
												establishedNanos, this.metricsCollector, getLifecycleObserver(), this::safelyLog);
									}
									boolean replaced = !microhttpResponse.streaming()
											&& (requestResult.getMarshaledResponse().isStreaming()
													|| microhttpResponse.status() != requestResult.getMarshaledResponse().getStatusCode());
									try { microHttpCallback.accept(microhttpResponse); }
									catch (Throwable throwable) {
										StreamingMicrohttpResponses.discard(microhttpResponse);
										if (replaced)
											return HttpTransportResponseOutcome.replaced(describeFiniteTransportResponse(microhttpResponse), null, throwable);
										throw propagateResponseWriteFailure(throwable);
									}
									if (observation != null && !microhttpResponse.streaming())
										observation.recordFiniteHandoff(httpMethod, microhttpResponse.bodyLength());
									return replaced
											? HttpTransportResponseOutcome.replaced(describeFiniteTransportResponse(microhttpResponse), null, null)
											: HttpTransportResponseOutcome.accepted();
								}));
							} catch (Throwable t) {
								Integer failsafeStatusCode = 500;
								RequestReadFailureReason failureReason = RequestReadFailureReason.INTERNAL_ERROR;

								if (t instanceof IllegalRequestException) {
									failsafeStatusCode = 400;
									failureReason = RequestReadFailureReason.UNPARSEABLE_REQUEST;
									String message = t.getMessage() == null ? t.getClass().getName() : t.getMessage();
									safelyLog(LogEvent.with(LogEventType.SERVER_UNPARSEABLE_REQUEST, message)
											.throwable(t)
											.build());
								} else if (t instanceof URISyntaxException) {
									failsafeStatusCode = 400;
									failureReason = RequestReadFailureReason.UNPARSEABLE_REQUEST;
									// URISyntaxException renders its request-controlled input in its message.
									// The typed failure callback below still receives both the raw target and
									// original exception so applications may apply their own disclosure policy.
									safelyLog(LogEvent.with(LogEventType.SERVER_UNPARSEABLE_REQUEST,
											"Unable to parse request URI").build());
								} else if (t instanceof RequestBodyDecompressionException requestBodyDecompressionException) {
									failsafeStatusCode = requestBodyDecompressionException.getReason().getStatusCode();
									failureReason = RequestReadFailureReason.REQUEST_BODY_DECOMPRESSION_FAILED;
									String message = t.getMessage() == null ? t.getClass().getName() : t.getMessage();
									safelyLog(LogEvent.with(LogEventType.SERVER_UNPARSEABLE_REQUEST, message)
											.throwable(t)
											.build());
								} else {
									safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "An unexpected error occurred during request handling")
											.throwable(t)
											.build());
								}

								if (request == null) {
									notifyDidFailToReadRequest(microhttpRequest.remoteAddress(),
											microhttpRequest.uri(),
											failureReason,
											t);
								}

								UnparsedRequestReason unparsedReason = request == null ? unparsedReasonForFailure(t) : null;
								MicrohttpResponse unparsedResponse = null;
								if (unparsedReason != null && responseOwner.get() == ResponseOwner.UNCLAIMED) {
									MicrohttpResponse fallback = unparsedBodylessResponse(failsafeStatusCode);
									unparsedFallbackResponseRef.set(fallback);
									UnparsedRequest unparsedRequest = UnparsedRequest
											.withServerTypeAndReason(ServerType.HTTP, unparsedReason)
											.remoteAddress(microhttpRequest.remoteAddress())
											.observedByteCount(microhttpRequest.observedWireByteCount())
											.captureTruncated(microhttpRequest.observedWireByteCount() > 0).build();
									UnparsedRequestResponseSupport.PreparedResponse prepared = UnparsedRequestResponseSupport.marshal(
											unparsedRequest, this.responseMarshaler, getLifecycleObserver(), this::safelyLog,
											() -> responseOwner.get() == ResponseOwner.UNCLAIMED,
											getLifecycleAdapter()::enterCallbackExecution);
									unparsedResponse = prepared == null ? fallback : prepared.response();
								}

								if (responseOwner.compareAndSet(ResponseOwner.UNCLAIMED, ResponseOwner.HANDLER)) {
									cancelTimeout(timeoutFutureRef.getAndSet(null));
									try {
										microHttpCallback.accept(unparsedResponse != null ? unparsedResponse
												: provideMicrohttpFailsafeResponse(failsafeStatusCode, microhttpRequest, t));
									} catch (Throwable t2) {
										safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "An error occurred while writing a failsafe response")
												.throwable(t2)
												.build());
									}
								}
							}
						} finally {
							synchronized (handlerThreadLock) {
								handlerThreadRef.compareAndSet(Thread.currentThread(), null);
							}
							// Timeout delivery is fenced by handlerThreadLock. This worker may now
							// return to an executor that preserves interrupt status between tasks.
							lifecycleGeneration.clearHandlerTaskInterrupt();
						}
					});
					if (executedInline.get())
						throw new RejectedExecutionException("Request handler executor must dispatch asynchronously");

					notifyDidAcceptRequest(remoteAddress, requestTarget);
				} catch (RejectedExecutionException e) {
					RequestRejectionReason rejectionReason = rejectionReasonFor(requestHandlerExecutorServiceReference);
					notifyDidFailToAcceptRequest(remoteAddress, requestTarget, rejectionReason, e);

					safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Request handler executor rejected task")
							.throwable(e)
							.build());

					if (responseOwner.compareAndSet(ResponseOwner.UNCLAIMED, ResponseOwner.HANDLER)) {
						cancelTimeout(timeoutFutureRef.getAndSet(null));
						try {
							microHttpCallback.accept(withConnectionClose(provideMicrohttpFailsafeResponse(503, microhttpRequest, e)));
						} catch (Throwable t2) {
							safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "An error occurred while writing a failsafe response")
									.throwable(t2)
									.build());
						}
					}
				}
			});
			// Distinct pipelined dispatches can be record-equal, especially when the
			// parser reuses its empty body. Admissions belong to dispatch identity.
			Handler handler = new Handler() {
				@Override
				public void handle(@NonNull MicrohttpRequest request,
						@NonNull Consumer<@NonNull MicrohttpResponse> responseConsumer) {
					AdmissionFence.Admission builtInAdmission = getLifecycleAdapter()
							.tryAdmit(lifecycleGeneration).orElse(null);
					HttpDispatchAdmission admission = builtInAdmission == null ? null
							: HttpDispatchAdmission.acquire(builtInAdmission, outerAdmissionSupplier);
					if (admission == null) {
						RejectedExecutionException exception = new RejectedExecutionException(
								"HTTP request rejected because the server is shutting down");
						rejectRequestDuringShutdown(request, responseConsumer, exception);
						return;
					}

					HttpDispatchAdmission existing = lifecycleAdmissions.putIfAbsent(
							request, admission);
					if (existing != null) {
						admission.close();
						throw new IllegalStateException(
								"HTTP request was dispatched more than once concurrently");
					}
					if (!getLifecycleAdapter().admissionOpen(lifecycleGeneration)) {
						releaseLifecycleAdmission(lifecycleAdmissions, request);
						RejectedExecutionException exception = new RejectedExecutionException(
								"HTTP request rejected because shutdown won admission");
						rejectRequestDuringShutdown(request, responseConsumer, exception);
						return;
					}

					try {
						handlerDelegate.handle(request, response -> {
							try {
								responseConsumer.accept(response);
							} finally {
								releaseLifecycleAdmission(lifecycleAdmissions, request);
							}
						});
					} catch (RuntimeException | Error throwable) {
						releaseLifecycleAdmission(lifecycleAdmissions, request);
						throw throwable;
					}
				}

				@Override
				public void cancel(@NonNull MicrohttpRequest request,
						@NonNull StreamTerminationReason reason, @Nullable Throwable cause) {
					releaseLifecycleAdmission(lifecycleAdmissions, request);
				}

				@Override
				public Handler.@NonNull StreamingResponseInputPolicy streamingResponseInputPolicy(
						@NonNull MicrohttpRequest request) {
					return Handler.StreamingResponseInputPolicy.RETAIN;
				}

				@Override
				public boolean handleUnparsedRequest(
						@NonNull UnparsedRequestRejection rejection,
						@NonNull Consumer<byte @NonNull []> responseConsumer) {
					AdmissionFence.Admission admission = getLifecycleAdapter()
							.tryAdmit(lifecycleGeneration).orElse(null);
					if (admission == null)
						return false;
					if (!getLifecycleAdapter().admissionOpen(lifecycleGeneration)) {
						admission.close();
						return false;
					}

					try {
						boolean accepted = submitUnparsedRequest(rejection,
								responseConsumer, admission, lifecycleGeneration);
						if (!accepted)
							admission.close();
						return accepted;
					} catch (RuntimeException | Error throwable) {
						admission.close();
						throw throwable;
					}
				}
			};

				this.requestHandlerExecutorService = getRequestHandlerExecutorServiceSupplier().get();
				this.streamingExecutorService = getStreamingExecutorServiceSupplier().get();
				Supplier<StreamLifecycleCoordinator> streamLifecycleCoordinatorFactory = this.streamLifecycleCoordinatorFactoryForTests;
				this.streamLifecycleCoordinator = streamLifecycleCoordinatorFactory == null
						? StreamLifecycleCoordinator.withCallbackExecution(getStreamingLifecycleCapacity(),
								getStreamingCallbackConcurrency(), getStreamingCleanupTimeout(),
								throwable -> safelyLog(LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR,
										"An exception occurred during streaming lifecycle supervision")
										.throwable(throwable).build()), getLifecycleAdapter()::runCallback)
						: requireNonNull(streamLifecycleCoordinatorFactory.get());
				ScheduledThreadPoolExecutor streamingTimeoutExecutor = new ScheduledThreadPoolExecutor(1,
						new NonvirtualThreadFactory("streaming-timeout"));
				streamingTimeoutExecutor.setRemoveOnCancelPolicy(true);
				this.streamingTimeoutExecutorService = streamingTimeoutExecutor;
				this.requestHandlerTimeoutScheduler = new TimeoutScheduler(new NonvirtualThreadFactory("request-handler-timeout"));
				EventLoop eventLoop = new EventLoop(options, logger, handler, connectionListener);
				eventLoop.useCoordinatorOwnedUnexpectedTermination();
				this.eventLoop = eventLoop;
				InetSocketAddress address = eventLoop.getLocalAddress();
				eventLoop.start();
				this.boundAddress = address;
				getLifecycleAdapter().markReady(lifecycleGeneration);
			} catch (BindException e) {
				getLifecycleAdapter().failedStart(lifecycleGeneration, e, false);
				throw new UncheckedIOException(format("Soklet was unable to start the HTTP server - port %d is already in use.", getPort()), e);
			} catch (IOException e) {
				getLifecycleAdapter().failedStart(lifecycleGeneration, e, false);
				throw new UncheckedIOException(e);
			} catch (RuntimeException e) {
				getLifecycleAdapter().failedStart(lifecycleGeneration, e, false);
				throw e;
			} catch (Error error) {
				try {
					getLifecycleAdapter().failedStart(lifecycleGeneration, error, false);
				} catch (Throwable cleanupFailure) {
					if (!sameInstance(cleanupFailure, error))
						error.addSuppressed(cleanupFailure);
				}
				throw error;
			}
		} finally {
			getLock().unlock();
		}
	}

	public void stop() {
		BuiltInTransportLifecycleAdapter.Generation generation;
		ReentrantLock lock = getLock();
		lock.lock();
		try {
			generation = getLifecycleAdapter().requestStop();
		} finally {
			lock.unlock();
		}
		getLifecycleAdapter().awaitStop(generation);
	}

	@NonNull
	protected MicrohttpResponse provideMicrohttpFailsafeResponse(@NonNull Integer statusCode,
																															 @NonNull MicrohttpRequest microhttpRequest,
																															 @NonNull Throwable throwable) {
		requireNonNull(statusCode);
		requireNonNull(microhttpRequest);
		requireNonNull(throwable);
		return provideDefaultMicrohttpFailsafeResponse(statusCode);
	}

	private static @NonNull MicrohttpResponse provideDefaultMicrohttpFailsafeResponse(int statusCode) {
		Charset charset = StandardCharsets.UTF_8;
		String reasonPhrase = StatusCode.fromStatusCode(statusCode)
				.map(StatusCode::getReasonPhrase)
				.orElse("Unknown");
		List<Header> headers = List.of(new Header("Content-Type", format("text/plain; charset=%s", charset.name())));
		byte[] body = format("HTTP %s: %s", statusCode, reasonPhrase).getBytes(charset);

		return new MicrohttpResponse(statusCode, reasonPhrase, headers, body);
	}

	/**
	 * Refusal remains an inline transport observation, not application handling.
	 * Offer the finite response first, and still report a failed handoff once.
	 * The selector owns callback execution until it returns; the offer only queues
	 * output, so a blocking observer can delay the write and remains shutdown work.
	 */
	private void rejectRequestDuringShutdown(@NonNull MicrohttpRequest request,
			@NonNull Consumer<@NonNull MicrohttpResponse> responseConsumer,
			@NonNull RejectedExecutionException exception) {
		try {
			responseConsumer.accept(withConnectionClose(
					provideMicrohttpFailsafeResponse(503, request, exception)));
		} finally {
			notifyDidFailToAcceptRequest(request.remoteAddress(), request.uri(),
					RequestRejectionReason.REQUEST_HANDLER_EXECUTOR_SHUTDOWN, exception);
		}
	}

	static @NonNull MarshaledResponse defaultPreparationFailureResponse() {
		return describeFiniteTransportResponse(provideDefaultMicrohttpFailsafeResponse(500));
	}

	/** The simulator uses the same finite response as built-in HTTP admission rejection. */
	static @NonNull MarshaledResponse provideDefaultStreamingAdmissionRejection() {
		return describeFiniteTransportResponse(withConnectionClose(provideDefaultMicrohttpFailsafeResponse(503)));
	}

	private static @NonNull MarshaledResponse describeFiniteTransportResponse(@NonNull MicrohttpResponse response) {
		Map<String, List<String>> headers = new LinkedCaseInsensitiveMap<>();
		for (Header header : response.headers())
			Utilities.addParsedHeader(headers, header.name(), header.value());
		MarshaledResponse.Builder builder = MarshaledResponse.withStatusCode(response.status()).headers(headers);
		try { builder.body(response.body()); }
		catch (IllegalStateException ignored) {
			// Custom failsafe providers may use lazy bodies. Do not open/capture one
			// for observation; status and headers still describe the actual response.
		}
		return builder.build();
	}

	private static @NonNull RuntimeException propagateResponseWriteFailure(@NonNull Throwable throwable) {
		if (throwable instanceof Error error) throw error;
		return throwable instanceof RuntimeException runtimeException ? runtimeException
				: new IllegalStateException("Unable to hand response to HTTP transport.", throwable);
	}

	private void cancelTimeout(TimeoutScheduler.@Nullable ScheduledTask timeoutTask) {
		if (timeoutTask != null)
			timeoutTask.cancel();
	}

	private static void releaseLifecycleAdmission(
			@NonNull Map<@NonNull MicrohttpRequest, @NonNull HttpDispatchAdmission> admissions,
			@NonNull MicrohttpRequest request) {
		HttpDispatchAdmission admission = admissions.remove(requireNonNull(request));
		if (admission != null)
			admission.close();
	}

	private record HttpDispatchAdmission(AdmissionFence.@NonNull Admission builtIn,
			AdmissionFence.@Nullable Admission outer) implements AutoCloseable {
		@Nullable
		static HttpDispatchAdmission acquire(AdmissionFence.@NonNull Admission builtIn,
				@Nullable Supplier<@NonNull Optional<AdmissionFence.@NonNull Admission>> outerSupplier) {
			if (outerSupplier == null)
				return new HttpDispatchAdmission(builtIn, null);
			try {
				AdmissionFence.Admission outer = outerSupplier.get().orElse(null);
				if (outer != null)
					return new HttpDispatchAdmission(builtIn, outer);
				builtIn.close();
				return null;
			} catch (RuntimeException | Error failure) {
				builtIn.close();
				throw failure;
			}
		}

		@Override public void close() {
			try {
				if (this.outer != null)
					this.outer.close();
			} finally {
				this.builtIn.close();
			}
		}
	}

	@NonNull
	private static MicrohttpResponse withConnectionClose(@NonNull MicrohttpResponse response) {
		requireNonNull(response);

		if (hasConnectionCloseHeader(response))
			return response;

		List<Header> headers = new ArrayList<>();

		headers.addAll(response.headers());

		headers.add(new Header("Connection", "close"));
		return response.withHeaders(headers);
	}

	private static boolean hasConnectionCloseHeader(@NonNull MicrohttpResponse response) {
		requireNonNull(response);

		List<Header> headers = response.headers();

		for (Header header : headers) {
			if (!"Connection".equalsIgnoreCase(header.name()))
				continue;

			String value = java.util.Objects.requireNonNullElse(header.value(), "");

			for (String part : value.split(",", -1)) {
				if ("close".equalsIgnoreCase(part.trim()))
					return true;
			}
		}

		return false;
	}

	@NonNull
	public Boolean isStarted() {
		getLock().lock();

		try {
			EventLoop eventLoop = getEventLoop().orElse(null);
			return eventLoop != null && eventLoop.isRunning();
		} finally {
			getLock().unlock();
		}
	}

	public void initialize(@NonNull SokletConfig sokletConfig,
												 @NonNull RequestHandler requestHandler) {
		requireNonNull(requestHandler);
		requireNonNull(sokletConfig);

		this.requestHandler = requestHandler;
		this.outerRequestAdmissionSupplier = null;
		this.lifecycleObserver = sokletConfig.getAggregateLifecycleObserver();
		this.lifecyclePolicy = sokletConfig.getLifecyclePolicy();
		this.metricsCollector = sokletConfig.getMetricsCollector();
		this.responseMarshaler = sokletConfig.getResponseMarshaler();
		this.preHandlingCallbacks = new PreHandlingCallbacks(sokletConfig.getAggregateLifecycleObserver(),
				sokletConfig.getMetricsCollector());
	}

	private boolean submitUnparsedRequest(
			@NonNull UnparsedRequestRejection rejection,
			@NonNull Consumer<byte @NonNull []> responseConsumer,
			AdmissionFence.@NonNull Admission admission,
			BuiltInTransportLifecycleAdapter.@NonNull Generation generation) {
		return UnparsedRequestResponseSupport.submit(this.requestHandlerExecutorService,
				this.requestHandlerTimeoutScheduler, getRequestHandlerTimeout(), () -> UnparsedRequest
						.withServerTypeAndReason(ServerType.HTTP, unparsedRequestReason(rejection.reason()))
						.remoteAddress(rejection.remoteAddress())
						.capturedBytes(rejection.capturedBytesForTransfer())
						.observedByteCount(rejection.observedByteCount())
						.captureTruncated(rejection.captureTruncated()).build(),
				this.responseMarshaler, getLifecycleObserver(), this::safelyLog,
				responseConsumer, admission::close, getLifecycleAdapter()::enterCallbackExecution,
				generation::clearHandlerTaskInterrupt);
	}

	@NonNull
	private static UnparsedRequestReason unparsedRequestReason(
			UnparsedRequestRejection.@NonNull Reason reason) {
		return switch (requireNonNull(reason)) {
			case MALFORMED_REQUEST -> UnparsedRequestReason.MALFORMED_REQUEST;
			case REQUEST_TARGET_TOO_LONG -> UnparsedRequestReason.REQUEST_TARGET_TOO_LONG;
			case EXPECTATION_FAILED -> UnparsedRequestReason.EXPECTATION_FAILED;
			case REQUEST_HEADERS_TOO_LARGE -> UnparsedRequestReason.REQUEST_HEADERS_TOO_LARGE;
			case REQUEST_READ_TIMEOUT -> UnparsedRequestReason.REQUEST_READ_TIMEOUT;
			case REQUEST_TOO_LARGE -> UnparsedRequestReason.REQUEST_TOO_LARGE;
		};
	}

	@Nullable
	private static UnparsedRequestReason unparsedReasonForFailure(@NonNull Throwable throwable) {
		if (throwable instanceof RequestBodyDecompressionException exception) {
			return switch (exception.getReason()) {
				case UNSUPPORTED_CONTENT_ENCODING -> UnparsedRequestReason.UNSUPPORTED_CONTENT_ENCODING;
				case MALFORMED_CONTENT -> UnparsedRequestReason.REQUEST_BODY_DECOMPRESSION_FAILED;
				case DECOMPRESSED_CONTENT_TOO_LARGE -> UnparsedRequestReason.REQUEST_TOO_LARGE;
			};
		}
		return throwable instanceof IllegalRequestException || throwable instanceof URISyntaxException
				? UnparsedRequestReason.MALFORMED_REQUEST : null;
	}

	@NonNull
	private static MicrohttpResponse unparsedBodylessResponse(int statusCode) {
		return UnparsedRequestResponseSupport.prepare(MarshaledResponse.fromStatusCode(statusCode)).response();
	}

	@NonNull
	Logger transportLogger() {
		return new Logger() {
			@Override
			public boolean enabled() {
				return false;
			}

			@Override
			public boolean failureEnabled() {
				return true;
			}

			@Override
			public void log(@Nullable LogEntry @Nullable ... logEntries) {
				// Trace logging is disabled for the embedded transport by default.
			}

			@Override
			public void log(@Nullable Exception e,
											@Nullable LogEntry @Nullable ... logEntries) {
				// Trace logging is disabled for the embedded transport by default.
			}

			@Override
			public void logFailure(@Nullable LogEntry @Nullable ... logEntries) {
				logTransportFailure(null, logEntries);
			}

			@Override
			public void logFailure(@Nullable Exception e,
														 @Nullable LogEntry @Nullable ... logEntries) {
				logTransportFailure(e, logEntries);
			}

			@Override
			public void logFailure(@Nullable Throwable throwable,
														 @Nullable LogEntry @Nullable ... logEntries) {
				logTransportFailure(throwable, logEntries);
			}
		};
	}

	private void logTransportFailure(@Nullable Throwable throwable,
																	 @Nullable LogEntry @Nullable ... logEntries) {
		String event = valueForLogEntry("event", logEntries).orElse("unknown");
		MetricsCollector.TransportFailureReason reason = transportFailureReasonFor(event);
		String connectionId = valueForLogEntry("id", logEntries).orElse(null);
		String message = connectionId == null
				? format("HTTP transport failure: %s", event)
				: format("HTTP transport failure: %s (connectionId=%s)", event, connectionId);

		safelyLog(LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE, message)
				.throwable(throwable)
				.build());
		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didRecordTransportFailure",
				(metricsCollector) -> metricsCollector.didRecordTransportFailure(ServerType.HTTP, reason, throwable));
	}

	@NonNull
	private static Optional<@NonNull String> valueForLogEntry(@NonNull String key,
																									 @Nullable LogEntry @Nullable ... logEntries) {
		requireNonNull(key);

		if (logEntries == null)
			return Optional.empty();

		for (LogEntry logEntry : logEntries) {
			if (logEntry == null)
				continue;
			if (key.equals(logEntry.key()))
				return Optional.ofNullable(logEntry.value());
		}

		return Optional.empty();
	}

	private static MetricsCollector.@NonNull TransportFailureReason transportFailureReasonFor(@Nullable String event) {
		if (event == null)
			return MetricsCollector.TransportFailureReason.UNKNOWN;

		return switch (event) {
			case "request_timeout" -> MetricsCollector.TransportFailureReason.REQUEST_READ_TIMEOUT;
			case "exceed_request_max_close" -> MetricsCollector.TransportFailureReason.REQUEST_TOO_LARGE;
			case "malformed_request" -> MetricsCollector.TransportFailureReason.MALFORMED_REQUEST;
			case "read_error" -> MetricsCollector.TransportFailureReason.READ_ERROR;
			case "write_error" -> MetricsCollector.TransportFailureReason.WRITE_ERROR;
			case "response_write_idle_timeout" -> MetricsCollector.TransportFailureReason.RESPONSE_WRITE_IDLE_TIMEOUT;
			case "response_ready_error" -> MetricsCollector.TransportFailureReason.RESPONSE_READY_ERROR;
			case "request_timeout_error" -> MetricsCollector.TransportFailureReason.REQUEST_READ_TIMEOUT_ERROR;
			case "response_write_idle_timeout_error" -> MetricsCollector.TransportFailureReason.RESPONSE_WRITE_IDLE_TIMEOUT_ERROR;
			case "task_error" -> MetricsCollector.TransportFailureReason.TASK_ERROR;
			case "timeout_task_error" -> MetricsCollector.TransportFailureReason.TIMEOUT_TASK_ERROR;
			case "selection_key_error" -> MetricsCollector.TransportFailureReason.SELECTION_KEY_ERROR;
			case "register_error" -> MetricsCollector.TransportFailureReason.REGISTER_ERROR;
			case "accept_loop_error" -> MetricsCollector.TransportFailureReason.ACCEPT_LOOP_ERROR;
			case "connection_setup_error" -> MetricsCollector.TransportFailureReason.CONNECTION_SETUP_ERROR;
			case "event_loop_terminate", "sub_event_loop_terminate" -> MetricsCollector.TransportFailureReason.EVENT_LOOP_TERMINATED;
			default -> MetricsCollector.TransportFailureReason.UNKNOWN;
		};
	}

	@NonNull
	protected Map<@NonNull String, @NonNull List<@NonNull String>> headersFromMicrohttpRequest(@NonNull MicrohttpRequest microhttpRequest) {
		requireNonNull(microhttpRequest);

		Map<String, List<String>> headers = new LinkedCaseInsensitiveMap<>();
		for (Header header : microhttpRequest.parsedHeaders())
			Utilities.addParsedHeader(headers, header.name(), header.value());

		Utilities.freezeStringValueLists(headers);
		return Collections.unmodifiableMap(headers);
	}

	@NonNull
	protected MicrohttpResponse toMicrohttpResponse(@NonNull MarshaledResponse marshaledResponse) {
		return toMicrohttpResponse(null, null, marshaledResponse, null, null, () -> false, null);
	}

	@NonNull
	protected MicrohttpResponse toMicrohttpResponse(@Nullable Request request,
																	@Nullable ResourceMethod resourceMethod,
																	@NonNull MarshaledResponse marshaledResponse) {
		return toMicrohttpResponse(request, resourceMethod, marshaledResponse, null, null,
				() -> false, null);
	}

	@NonNull
	private MicrohttpResponse toMicrohttpResponse(@Nullable Request request,
																@Nullable ResourceMethod resourceMethod,
																@NonNull MarshaledResponse marshaledResponse,
																@Nullable MarshaledResponseBody headResponseCompressionBody,
			@Nullable Long headResponseBodyLength,
																@NonNull BooleanSupplier streamingForcedShutdownStarted,
			@Nullable HttpResponseStreamObservation streamObservation) {
		try {
			MicrohttpResponse response = prepareMicrohttpResponse(request, resourceMethod, marshaledResponse,
					headResponseCompressionBody, headResponseBodyLength, streamingForcedShutdownStarted, streamObservation);
			if (!response.streaming() && marshaledResponse.hasOwnedChannels())
				response = response.withBodyTerminationListener((reason, cause) -> {
					try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
						marshaledResponse.close();
					}
				});
			return response;
		} catch (RuntimeException | Error failure) {
			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				MarshaledResponse.closeChannels(marshaledResponse.ownedChannels(), failure);
			}
			throw failure;
		}
	}

	@NonNull
	private MicrohttpResponse prepareMicrohttpResponse(@Nullable Request request,
																@Nullable ResourceMethod resourceMethod,
																@NonNull MarshaledResponse marshaledResponse,
																@Nullable MarshaledResponseBody headResponseCompressionBody,
			@Nullable Long headResponseBodyLength,
																@NonNull BooleanSupplier streamingForcedShutdownStarted,
			@Nullable HttpResponseStreamObservation streamObservation) {
		requireNonNull(marshaledResponse);
		requireNonNull(streamingForcedShutdownStarted);
		if (marshaledResponse.getStatusCode() < 200 || marshaledResponse.getStatusCode() > 599)
			throw new IllegalStateException("Final HTTP response status code must be between 200 and 599.");

		List<Header> headers = new ArrayList<>();

		// Emit one header line per value (list order and repeated values preserved)
		for (Map.Entry<String, List<String>> entry : marshaledResponse.getHeaders().entrySet()) {
			String name = entry.getKey();
			List<String> values = entry.getValue();

			if (name == null || values == null || values.isEmpty())
				continue;

			List<String> normalizedValues = normalizeHeaderValues(values);
			if (normalizedValues.isEmpty())
				continue;

			for (String value : normalizedValues)
				headers.add(new Header(name, value));
		}

		// Structured cookies follow raw Set-Cookie values and retain their supplied order.
		for (ResponseCookie cookie : marshaledResponse.getCookies())
			headers.add(new Header("Set-Cookie", cookie.toSetCookieHeaderRepresentation()));

		// Stable, case-insensitive ordering keeps occurrences of the same HTTP field
		// in their original order, including raw and structured Set-Cookie values.
		headers.sort(RESPONSE_HEADER_NAME_ORDER);

		String reasonPhrase = reasonPhraseForStatusCode(marshaledResponse.getStatusCode());
		StreamingResponseBody streamingResponseBody = marshaledResponse.getStreamingResponseBody().orElse(null);
		if (streamingResponseBody == null || marshaledResponse.getStatusCode() == 426)
			headers = transportResponseHeaders(headers, marshaledResponse,
					request != null && request.getHttpMethod() == HttpMethod.HEAD);

		if (streamingResponseBody != null) {
			Request streamingRequest = requireNonNull(request);
			ResourceMethod streamingResourceMethod = resourceMethod;
			ExecutorService streamingExecutorService = getStreamingExecutorService().orElse(null);
			ScheduledExecutorService streamingTimeoutExecutorService = getStreamingTimeoutExecutorService().orElse(null);

			if (streamingExecutorService == null)
				throw new IllegalStateException("Streaming executor service is unavailable.");

			if (streamingTimeoutExecutorService == null)
				throw new IllegalStateException("Streaming timeout executor service is unavailable.");

			Duration streamingResponseTimeout = getStreamingResponseTimeout();
			Duration streamingResponseIdleTimeout = getStreamingResponseIdleTimeout();
			Instant deadline = streamingResponseTimeout.isZero()
					? null
					: Instant.now().plus(streamingResponseTimeout);
			Duration idleTimeout = streamingResponseIdleTimeout.isZero()
					? null
					: streamingResponseIdleTimeout;

			StreamLifecycleCoordinator streamLifecycleCoordinator = this.streamLifecycleCoordinator;
			StreamLifecycleCoordinator.Reservation reservation = streamLifecycleCoordinator == null
					? null : streamLifecycleCoordinator.tryReserve();
			if (reservation == null)
				throw new RejectedExecutionException("Streaming lifecycle capacity is unavailable.");

			CountDownLatch preparationFinished = new CountDownLatch(1);
			AtomicBoolean preparationSucceeded = new AtomicBoolean();
			try {
				reservation.bindCleanupFailureObserver(throwable -> safelyLog(
						LogEvent.with(LogEventType.RESPONSE_STREAM_CLOSE_FAILED,
								"A streaming response cleanup operation failed")
								.throwable(throwable).request(streamingRequest)
								.resourceMethod(streamingResourceMethod).marshaledResponse(marshaledResponse).build()));
				reservation.bindProducerFailureObserver(throwable -> safelyLog(
						LogEvent.with(LogEventType.RESPONSE_STREAM_FAILED,
								"A streaming response producer failed after cancelation")
								.throwable(throwable).request(streamingRequest)
								.resourceMethod(streamingResourceMethod).marshaledResponse(marshaledResponse).build()));
				MicrohttpResponse response = StreamingMicrohttpResponses.withStreamingBody(
						marshaledResponse.getStatusCode(),
						reasonPhrase,
						headers,
						streamingRequest,
						streamingResponseBody,
						streamingExecutorService,
						streamingTimeoutExecutorService,
						getStreamingQueueCapacityInBytes(),
						getStreamingChunkSizeInBytes(),
						deadline,
						idleTimeout,
						streamingForcedShutdownStarted,
						new StreamingMicrohttpResponses.TerminationListener() {
							@Override public void didTerminate(@NonNull Instant establishedAt, @NonNull Duration streamDuration,
									@Nullable StreamTerminationReason cancelationReason, @Nullable Throwable throwable) {
								didTerminate(establishedAt, streamDuration, cancelationReason, throwable, System.nanoTime(), 0L);
							}
							@Override public void didTerminate(@NonNull Instant establishedAt, @NonNull Duration streamDuration,
									@Nullable StreamTerminationReason cancelationReason, @Nullable Throwable throwable,
									long terminatedNanos, long bodyBytes) {
							try { marshaledResponse.close(); }
							catch (RuntimeException | Error cleanupFailure) { reservation.reportCleanupFailure(cleanupFailure); }
							boolean interrupted = false;
							while (true) {
								try { preparationFinished.await(); break; }
								catch (InterruptedException ignored) { interrupted = true; }
							}
							if (interrupted) Thread.currentThread().interrupt();
							if (preparationSucceeded.get())
								notifyDidTerminateResponseStream(streamingRequest, streamingResourceMethod, marshaledResponse,
										establishedAt, streamDuration, cancelationReason, throwable, streamObservation, terminatedNanos, bodyBytes);

							}
						},
						(throwable) -> safelyLog(LogEvent.with(LogEventType.RESPONSE_STREAM_CANCELATION_CALLBACK_FAILED,
										"An exception occurred while invoking a streaming response cancelation callback")
								.throwable(throwable)
								.request(streamingRequest)
								.resourceMethod(streamingResourceMethod)
								.marshaledResponse(marshaledResponse)
								.build()), reservation);
				preparationSucceeded.set(true);
				return response;
			} catch (RuntimeException | Error throwable) {
				reservation.abandon();
				throw throwable;
			} finally {
				preparationFinished.countDown();
			}
		}

		MarshaledResponseBody body = marshaledResponse.getBody().orElse(null);
		boolean head = request != null && request.getHttpMethod() == HttpMethod.HEAD;
		MarshaledResponseBody compressionBody = head && body == null
				? headResponseCompressionBody
				: body;

		// A 304 validates a selected representation without supplying bytes to a planner.
		// Retain encoding variation whenever transport compression could have produced
		// the cached representation. Validators remain application-owned: a bodyless
		// response cannot reveal whether its representation would pass the planner.
		if (request != null && marshaledResponse.getStatusCode() == 304
				&& !sameInstance(getResponseCompressor(), ResponseCompressor.disabledInstance())
				&& !hasHeader(headers, "Content-Encoding") && !hasHeader(headers, "Content-Range")) {
			headers = varyAcceptEncodingHeaders(headers);
		}

		if (isResponseCompressionCandidate(request, marshaledResponse, headers, compressionBody)) {
			Request compressionRequest = requireNonNull(request);
			MarshaledResponseBody uncompressedBody = requireNonNull(compressionBody);
			// The transport result carries HEAD's original representation separately, so planning
			// sees the same body as GET without retaining it in lifecycle/log response objects.
			MarshaledResponse compressionResponse = sameInstance(body, uncompressedBody) ? marshaledResponse
					: marshaledResponse.copy().body(uncompressedBody).finish();
			// Integrity fields describe the application's exact representation bytes.
			// Preserve them by keeping identity, while retaining negotiation below.
			boolean integrityProtected = hasHeader(headers, "Content-Digest") || hasHeader(headers, "Repr-Digest")
					|| hasHeader(headers, "Digest") || hasHeader(headers, "Content-MD5");
			ResponseCompressionPlan plan = integrityProtected ? ResponseCompressionPlan.none() : requireNonNull(
					getResponseCompressor().plan(compressionRequest, compressionResponse),
					"Response compressor must not return null.");

			// Both encoded and identity responses participate in encoding negotiation. This must
			// also cover a custom planner that examines Accept-Encoding and returns none().
			headers = varyAcceptEncodingHeaders(headers);
			String contentEncoding = plan.getContentEncoding().orElse(null);

			if (contentEncoding != null && requestAcceptsContentEncoding(compressionRequest, contentEncoding)) {
				headers = compressedHeaders(headers, contentEncoding);
				return new MicrohttpResponse(marshaledResponse.getStatusCode(), reasonPhrase, headers,
						head ? emptyByteArray() : compressResponseBody(plan, uncompressedBody));
			}

			if (!requestAcceptsIdentity(compressionRequest))
				return new MicrohttpResponse(406, reasonPhraseForStatusCode(406),
						compressionNotAcceptableHeaders(headers), emptyByteArray());
		}

		if (body == null)
			return new MicrohttpResponse(marshaledResponse.getStatusCode(), reasonPhrase,
					finiteContentLengthHeaders(headers, request, marshaledResponse.getStatusCode(), 0L, headResponseBodyLength), emptyByteArray());

		headers = finiteContentLengthHeaders(headers, request, marshaledResponse.getStatusCode(), body.getLength(), headResponseBodyLength);

		if (body instanceof MarshaledResponseBody.Bytes bytes)
			return new MicrohttpResponse(marshaledResponse.getStatusCode(), reasonPhrase, headers, bytes.getBytes());

		if (body instanceof MarshaledResponseBody.File file)
			return MicrohttpResponse.withFileBody(
					marshaledResponse.getStatusCode(), reasonPhrase, headers,
					file.getPath(), file.getOffset(), file.getCount());

		if (body instanceof MarshaledResponseBody.FileChannel fileChannel)
			return MicrohttpResponse.withFileChannelBody(
					marshaledResponse.getStatusCode(), reasonPhrase, headers,
					// The descriptor's termination listener closes owned channels under the
					// lifecycle owner scope, including current and replaced response bodies.
					fileChannel.getChannel(), fileChannel.getOffset(), fileChannel.getCount(), false);

		if (body instanceof MarshaledResponseBody.SecureFile secureFile)
			return MicrohttpResponse.withSecureFileBody(
					marshaledResponse.getStatusCode(), reasonPhrase, headers, secureFile);

		if (body instanceof MarshaledResponseBody.ByteBuffer byteBuffer)
			return MicrohttpResponse.withByteBufferBody(marshaledResponse.getStatusCode(), reasonPhrase, headers, byteBuffer.getBuffer());

		throw new IllegalStateException(format("Unsupported marshaled response body type: %s", body.getClass().getName()));
	}

	@NonNull
	static MarshaledResponse simulatedTransportResponse(@NonNull Request request, @NonNull MarshaledResponse response,
			@Nullable Long headRepresentationLength) {
		List<Header> fields = new ArrayList<>();
		for (Map.Entry<String, List<String>> entry : response.getHeaders().entrySet())
			for (String value : entry.getValue()) fields.add(new Header(entry.getKey(), value));
		boolean dropCookies = !response.getCookies().isEmpty() && hasHeaderToken(fields, "Connection", "Set-Cookie");
		fields = transportResponseHeaders(fields, response, request.getHttpMethod() == HttpMethod.HEAD);
		if (!response.isStreaming())
			fields = finiteContentLengthHeaders(fields, request, response.getStatusCode(), response.getBodyLength(), headRepresentationLength);
		Map<String, List<String>> result = new LinkedCaseInsensitiveMap<>();
		for (Header field : fields) {
			// Microhttp omits Content-Length when serializing a 304.
			if (response.getStatusCode() == 304 && field.name().equalsIgnoreCase("Content-Length")) continue;
			List<String> values = result.get(field.name());
			if (values == null) {
				values = new ArrayList<>();
				result.put(field.name(), values);
			}
			values.add(field.value());
		}
		if (!result.containsKey("Date"))
			result.put("Date", List.of(HttpDate.currentSecondHeaderValue()));
		MarshaledResponse.Copier copy = response.copy().headers(result);
		if (dropCookies) copy.cookies(List.of());
		return copy.finish();
	}

	@NonNull
	private static List<@NonNull Header> transportResponseHeaders(@NonNull List<@NonNull Header> headers,
			@NonNull MarshaledResponse response, boolean head) {
		int statusCode = response.getStatusCode();
		boolean upgradeRequired = statusCode == 426;
		if (upgradeRequired)
			Utilities.requireUpgradeProtocols(response);
		// Most responses carry no Connection field, so the set is created only when one is present.
		Set<String> connectionNamedHeaders = null;
		boolean close = false;
		for (Header header : headers) {
			if (!header.name().equalsIgnoreCase("Connection")) continue;
			for (String token : header.value().split(",", -1)) {
				String name = token.trim();
				if (!name.isEmpty()) {
					if (connectionNamedHeaders == null) connectionNamedHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
					connectionNamedHeaders.add(name);
				}
				if (name.equalsIgnoreCase("close")) close = true;
			}
		}
		boolean preserveHeadLength = false;
		if (head && statusCode != 204 && statusCode != 205) {
			List<Header> lengths = headers.stream().filter(header -> header.name().equalsIgnoreCase("Content-Length")).toList();
			preserveHeadLength = lengths.size() == 1 && !lengths.get(0).value().isEmpty()
					&& lengths.get(0).value().chars().allMatch(character -> character >= '0' && character <= '9');
		}
		List<Header> result = new ArrayList<>(headers.size());
		for (Header header : headers) {
			boolean representationLength = preserveHeadLength && header.name().equalsIgnoreCase("Content-Length");
			boolean upgradeAdvertisement = upgradeRequired && header.name().equalsIgnoreCase("Upgrade");
			if (representationLength || upgradeAdvertisement
					|| (!TRANSPORT_OWNED_HEADER_NAMES.contains(header.name())
					&& (connectionNamedHeaders == null || !connectionNamedHeaders.contains(header.name()))))
				result.add(header);
		}
		if (upgradeRequired) result.add(new Header("Connection", close ? "Upgrade, close" : "Upgrade"));
		else if (close) result.add(new Header("Connection", "close"));
		result.sort(RESPONSE_HEADER_NAME_ORDER);
		return result;
	}

	// Stable sorts in this order keep repeated fields, including Set-Cookie, in their original order.
	@NonNull
	private static final Comparator<@NonNull Header> RESPONSE_HEADER_NAME_ORDER = Comparator.comparing(Header::name, String.CASE_INSENSITIVE_ORDER);
	// Response field names are validated ASCII tokens, so case-insensitive lookup matches lowercase comparison.
	@NonNull
	private static final Set<@NonNull String> TRANSPORT_OWNED_HEADER_NAMES;

	static {
		Set<String> transportOwnedHeaderNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
		transportOwnedHeaderNames.addAll(List.of("connection", "content-length", "keep-alive", "proxy-connection",
				"te", "trailer", "transfer-encoding", "upgrade"));
		TRANSPORT_OWNED_HEADER_NAMES = Collections.unmodifiableSet(transportOwnedHeaderNames);
	}

	@NonNull
	private static List<@NonNull Header> finiteContentLengthHeaders(@NonNull List<@NonNull Header> headers, @Nullable Request request,
			int statusCode, long bodyLength, @Nullable Long headRepresentationLength) {
		if (statusCode == 204 || statusCode == 304) return headers;
		if (statusCode == 205) {
			List<Header> result = new ArrayList<>(headers);
			result.add(new Header("Content-Length", "0"));
			result.sort(RESPONSE_HEADER_NAME_ORDER);
			return result;
		}
		boolean head = request != null && request.getHttpMethod() == HttpMethod.HEAD;
		if (head && headers.stream().anyMatch(header -> header.name().equalsIgnoreCase("Content-Length"))) return headers;
		Long length = head && bodyLength == 0L ? headRepresentationLength : Long.valueOf(bodyLength);
		if (length == null) return headers;
		List<Header> result = new ArrayList<>(headers);
		result.add(new Header("Content-Length", Long.toString(length)));
		result.sort(RESPONSE_HEADER_NAME_ORDER);
		return result;
	}

	private boolean isResponseCompressionCandidate(@Nullable Request request,
			@NonNull MarshaledResponse marshaledResponse, @NonNull List<@NonNull Header> headers,
			@Nullable MarshaledResponseBody body) {
		if (request == null || sameInstance(getResponseCompressor(), ResponseCompressor.disabledInstance()))
			return false;

		if (!(body instanceof MarshaledResponseBody.Bytes || body instanceof MarshaledResponseBody.ByteBuffer)
				|| body.getLength() == 0)
			return false;

		int statusCode = marshaledResponse.getStatusCode();
		return statusCode >= 200 && statusCode != 204 && statusCode != 205 && statusCode != 206 && statusCode != 304
				&& !hasHeader(headers, "Content-Encoding")
				&& !hasHeader(headers, "Content-Range")
				&& !marshaledResponse.getHeaders().containsKey("Transfer-Encoding");
	}

	private boolean requestAcceptsContentEncoding(@NonNull Request request, @NonNull String contentEncoding) {
		Integer codingQ = contentEncodingQuality(request, contentEncoding);
		if (codingQ != null)
			return codingQ > 0;
		Integer wildcardQ = contentEncodingQuality(request, "*");
		// Preserve opt-in response encoding when the client does not advertise any coding.
		return wildcardQ != null && wildcardQ > 0;
	}

	private boolean requestAcceptsIdentity(@NonNull Request request) {
		Integer identityQ = contentEncodingQuality(request, "identity");
		if (identityQ != null)
			return identityQ > 0;
		Integer wildcardQ = contentEncodingQuality(request, "*");
		return wildcardQ == null || wildcardQ > 0;
	}

	@Nullable
	private Integer contentEncodingQuality(@NonNull Request request, @NonNull String contentEncoding) {
		Integer quality = null;
		for (String value : request.getHeaderValues("Accept-Encoding").orElse(List.of())) {
			for (String part : value.split(",", -1)) {
				EncodingPreference preference = EncodingPreference.fromHeaderValue(part).orElse(null);
				if (preference != null && contentEncoding.equalsIgnoreCase(preference.coding()))
					quality = Math.max(quality == null ? 0 : quality, preference.q());
			}
		}
		return quality;
	}

	@NonNull
	private List<@NonNull Header> varyAcceptEncodingHeaders(@NonNull List<@NonNull Header> headers) {
		if (hasHeaderToken(headers, "Vary", "Accept-Encoding") || hasHeaderToken(headers, "Vary", "*"))
			return headers;

		List<Header> result = new ArrayList<>(headers.size() + 1);
		boolean updated = false;
		for (Header header : headers) {
			if (!updated && header.name().equalsIgnoreCase("Vary")) {
				String value = Utilities.trimAggressivelyToNull(header.value());
				result.add(new Header(header.name(), value == null ? "Accept-Encoding" : value + ", Accept-Encoding"));
				updated = true;
			} else {
				result.add(header);
			}
		}
		if (!updated)
			result.add(new Header("Vary", "Accept-Encoding"));
		result.sort(RESPONSE_HEADER_NAME_ORDER);
		return result;
	}

	@NonNull
	private List<@NonNull Header> compressedHeaders(@NonNull List<@NonNull Header> headers,
			@NonNull String contentEncoding) {
		List<Header> result = new ArrayList<>(headers.size() + 1);
		for (Header header : headers) {
			if (header.name().equalsIgnoreCase("Content-Length"))
				continue;
			result.add(header.name().equalsIgnoreCase("ETag")
					? new Header(header.name(), weakEntityTagHeaderValue(header.value())) : header);
		}
		result.add(new Header("Content-Encoding", contentEncoding));
		result.sort(RESPONSE_HEADER_NAME_ORDER);
		return result;
	}

	@NonNull
	private List<@NonNull Header> compressionNotAcceptableHeaders(@NonNull List<@NonNull Header> headers) {
		// Keep response policy (including CORS, cookies, cache directives and all Vary dimensions),
		// but do not attach the rejected representation's metadata to the empty 406 response.
		Set<String> representationHeaders = Set.of("content-length", "content-type", "content-encoding",
				"content-language", "content-location", "content-range", "etag", "last-modified", "accept-ranges",
				"content-md5", "content-digest", "repr-digest", "digest");
		List<Header> result = new ArrayList<>(headers.size());
		for (Header header : headers)
			if (!representationHeaders.contains(header.name().toLowerCase(ENGLISH)))
				result.add(header);
		return result;
	}

	private byte @NonNull [] compressResponseBody(@NonNull ResponseCompressionPlan plan,
			@NonNull MarshaledResponseBody body) {
		ResponseCompressionCodec codec = plan.getCodec().orElseThrow();
		ByteBuffer input = body instanceof MarshaledResponseBody.Bytes bytes
				? ByteBuffer.wrap(bytes.getBytes()).asReadOnlyBuffer()
				: ((MarshaledResponseBody.ByteBuffer) body).getBuffer();
		Thread invocationThread = Thread.currentThread();
		AtomicBoolean active = new AtomicBoolean(true);
		Supplier<byte @NonNull []> compressedBodySupplier = new Supplier<>() {
			private byte @Nullable [] compressedBytes;

			@Override
			public byte @NonNull [] get() {
				if (!sameInstance(Thread.currentThread(), invocationThread) || !active.get())
					throw new IllegalStateException("Compression supplier must be used synchronously during its response callback.");
				if (this.compressedBytes == null)
					this.compressedBytes = requireNonNull(codec.compress(input.asReadOnlyBuffer()),
							"Response compression codec must not return null.");
				return this.compressedBytes;
			}
		};

		try {
			var compressedBodyProvider = plan.getCompressedBodyProvider().orElse(null);
			return requireNonNull(compressedBodyProvider == null ? compressedBodySupplier.get()
					: compressedBodyProvider.apply(compressedBodySupplier), "Compressed body provider must not return null.");
		} finally {
			active.set(false);
		}
	}

	@NonNull
	private String weakEntityTagHeaderValue(@NonNull String headerValue) {
		requireNonNull(headerValue);
		EntityTag entityTag = EntityTag.fromHeaderValue(headerValue).orElse(null);

		if (entityTag == null || entityTag.isWeak())
			return headerValue;

		return EntityTag.fromWeakValue(entityTag.getValue()).toHeaderValue();
	}

	/**
	 * Applies the (opt-in) request decompression policy to an incoming request body.
	 *
	 * @return the decompressed body plus adjusted headers, or {@code null} if no decompression applies
	 * @throws RequestBodyDecompressionException if the request must be rejected (415/400/413)
	 */
	@Nullable
	private DecompressedRequestBody maybeDecompressRequestBody(@NonNull List<@NonNull Header> headers,
																														 byte @Nullable [] body) {
		requireNonNull(headers);

		RequestDecompressionPolicy requestDecompressionPolicy = getRequestDecompressionPolicy();

		if (!requestDecompressionPolicy.isEnabled())
			return null;

		List<String> contentEncodings = contentEncodingTokens(headers);

		if (contentEncodings.isEmpty())
			return null;

		// "identity" is a no-op coding
		if (contentEncodings.size() == 1 && "identity".equals(contentEncodings.get(0)))
			return null;

		boolean singleGzipCoding = contentEncodings.size() == 1
				&& ("gzip".equals(contentEncodings.get(0)) || "x-gzip".equals(contentEncodings.get(0)));

		if (!singleGzipCoding)
			throw new RequestBodyDecompressionException(RequestBodyDecompressionException.Reason.UNSUPPORTED_CONTENT_ENCODING,
					"Unsupported request Content-Encoding");

		// A Content-Encoding header with no body to decode: pass through unchanged
		if (body == null)
			return null;

		long maximumDecompressedBodySizeInBytes = requestDecompressionPolicy.getMaximumDecompressedBodySizeInBytes()
				.map(Integer::longValue)
				.orElse(getMaximumRequestSizeInBytes().longValue());

		byte[] decompressedBody = gunzipRequestBody(body, maximumDecompressedBodySizeInBytes,
				requestDecompressionPolicy.getMaximumCompressionRatio().longValue());

		return new DecompressedRequestBody(decompressedBody, headersForDecompressedBody(headers, decompressedBody.length));
	}

	/**
	 * All {@code Content-Encoding} coding tokens across header lines and comma-separated values,
	 * trimmed and lowercased.
	 */
	@NonNull
	private List<@NonNull String> contentEncodingTokens(@NonNull List<@NonNull Header> headers) {
		requireNonNull(headers);

		List<String> tokens = new ArrayList<>(2);

		for (Header header : headers) {
			if (!header.name().equalsIgnoreCase("Content-Encoding"))
				continue;

			String value = header.value();

			if (value == null)
				continue;

			for (String token : value.split(",", -1)) {
				String normalized = token.trim().toLowerCase(ENGLISH);

				if (!normalized.isEmpty())
					tokens.add(normalized);
			}
		}

		return tokens;
	}

	/**
	 * Rewrites headers after transparent decompression so handlers observe a self-consistent request:
	 * {@code Content-Encoding} is removed, any original {@code Content-Length} is replaced with the
	 * decompressed size, and {@code Transfer-Encoding} is removed (wire framing was already resolved,
	 * and a fully-buffered decompressed body must not carry both framing headers).
	 */
	@NonNull
	private List<@NonNull Header> headersForDecompressedBody(@NonNull List<@NonNull Header> headers,
																													 int decompressedBodyLength) {
		requireNonNull(headers);

		List<Header> adjustedHeaders = new ArrayList<>(headers.size() + 1);

		for (Header header : headers) {
			if (header.name().equalsIgnoreCase("Content-Encoding")
					|| header.name().equalsIgnoreCase("Content-Length")
					|| header.name().equalsIgnoreCase("Transfer-Encoding"))
				continue;

			adjustedHeaders.add(header);
		}

		adjustedHeaders.add(new Header("Content-Length", Integer.toString(decompressedBodyLength)));
		return adjustedHeaders;
	}

	/**
	 * Gunzips a request body with decompression-bomb guards: decompression aborts as soon as the output
	 * exceeds {@code maximumDecompressedSizeInBytes} or {@code (compressed size × maximumCompressionRatio) + 8 KB}.
	 * <p>
	 * Package-private for testing.
	 *
	 * @throws RequestBodyDecompressionException on malformed gzip content (400) or a limit violation (413)
	 */
	static byte @NonNull [] gunzipRequestBody(byte @NonNull [] compressedBody,
																						long maximumDecompressedSizeInBytes,
																						long maximumCompressionRatio) {
		requireNonNull(compressedBody);

		// The additive allowance keeps legitimately small compressed bodies from tripping the ratio check
		long ratioAllowanceInBytes = maximumCompressionRatio * (long) compressedBody.length + 8_192L;
		ByteArrayOutputStream outputStream = new ByteArrayOutputStream(Math.min(Math.max(32, compressedBody.length * 4), 65_536));
		byte[] buffer = new byte[8_192];
		long totalDecompressedBytes = 0L;

		try (GZIPInputStream gzipInputStream = new GZIPInputStream(new ByteArrayInputStream(compressedBody))) {
			int bytesRead;

			while ((bytesRead = gzipInputStream.read(buffer)) != -1) {
				totalDecompressedBytes += bytesRead;

				if (totalDecompressedBytes > maximumDecompressedSizeInBytes)
					throw new RequestBodyDecompressionException(RequestBodyDecompressionException.Reason.DECOMPRESSED_CONTENT_TOO_LARGE,
							format("Decompressed request body exceeds the %d-byte limit", maximumDecompressedSizeInBytes));

				if (totalDecompressedBytes > ratioAllowanceInBytes)
					throw new RequestBodyDecompressionException(RequestBodyDecompressionException.Reason.DECOMPRESSED_CONTENT_TOO_LARGE,
							format("Decompressed request body exceeds the %d:1 compression ratio limit", maximumCompressionRatio));

				outputStream.write(buffer, 0, bytesRead);
			}
		} catch (IOException e) {
			throw new RequestBodyDecompressionException(RequestBodyDecompressionException.Reason.MALFORMED_CONTENT,
					"Request body could not be decompressed as gzip", e);
		}

		return outputStream.toByteArray();
	}

	private record DecompressedRequestBody(
			byte @NonNull [] body,
			@NonNull List<@NonNull Header> adjustedHeaders
	) {}

	@NonNull
	private Boolean hasHeader(@NonNull List<@NonNull Header> headers,
														@NonNull String name) {
		requireNonNull(headers);
		requireNonNull(name);

		for (Header header : headers) {
			if (header.name().equalsIgnoreCase(name))
				return true;
		}

		return false;
	}

	@NonNull
	private static Boolean hasHeaderToken(@NonNull List<@NonNull Header> headers,
																 @NonNull String name,
																 @NonNull String token) {
		requireNonNull(headers);
		requireNonNull(name);
		requireNonNull(token);

		for (Header header : headers) {
			if (!header.name().equalsIgnoreCase(name))
				continue;

			String value = header.value();

			if (value == null)
				continue;

			for (String part : value.split(",", -1)) {
				if (token.equalsIgnoreCase(part.trim()))
					return true;
			}
		}

		return false;
	}

	@NonNull
	protected String reasonPhraseForStatusCode(@NonNull Integer statusCode) {
		requireNonNull(statusCode);

		StatusCode formalStatusCode = StatusCode.fromStatusCode(statusCode).orElse(null);
		return formalStatusCode == null ? "Unknown" : formalStatusCode.getReasonPhrase();
	}

	@NonNull
	private static List<@NonNull String> normalizeHeaderValues(@NonNull List<@NonNull String> values) {
		return List.copyOf(requireNonNull(values));
	}


	protected void safelyLog(@NonNull LogEvent logEvent) {
		requireNonNull(logEvent);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didReceiveLogEvent(logEvent);
		} catch (Throwable throwable) {
			LifecycleObserverLogFallback.report(throwable);
		}
	}

	protected void safelyCollectMetrics(@NonNull String message,
																			@NonNull Consumer<@NonNull MetricsCollector> metricsConsumer) {
		requireNonNull(message);
		requireNonNull(metricsConsumer);

		safelyCollectMetrics(this.metricsCollector, message, metricsConsumer);
	}

	private void safelyCollectMetrics(@Nullable MetricsCollector metricsCollector,
																		@NonNull String message,
																		@NonNull Consumer<@NonNull MetricsCollector> metricsConsumer) {
		if (metricsCollector == null)
			return;

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			metricsConsumer.accept(metricsCollector);
		} catch (Throwable throwable) {
			safelyLog(LogEvent.with(LogEventType.METRICS_COLLECTOR_FAILED, message)
					.throwable(throwable)
					.build());
		}
	}

	private void notifyDidTerminateResponseStream(@Nullable Request request,
																								@Nullable ResourceMethod resourceMethod,
																								@NonNull MarshaledResponse marshaledResponse,
																								@NonNull Instant establishedAt,
																								@NonNull Duration streamDuration,
																								@Nullable StreamTerminationReason cancelationReason,
																								@Nullable Throwable throwable) {
		notifyDidTerminateResponseStream(request, resourceMethod, marshaledResponse, establishedAt,
				streamDuration, cancelationReason, throwable, null, 0L, 0L);
	}

	private void notifyDidTerminateResponseStream(@Nullable Request request,
																								@Nullable ResourceMethod resourceMethod,
																								@NonNull MarshaledResponse marshaledResponse,
																								@NonNull Instant establishedAt,
																								@NonNull Duration streamDuration,
																								@Nullable StreamTerminationReason cancelationReason,
																								@Nullable Throwable throwable,
			@Nullable HttpResponseStreamObservation streamObservation, long terminatedNanos, long bodyBytes) {
		requireNonNull(marshaledResponse);
		requireNonNull(establishedAt);
		requireNonNull(streamDuration);


		if (request == null)
			return;

		StreamingResponseHandle streamingResponse = new DefaultStreamingResponseHandle(ServerType.HTTP,
				streamObservation == null ? request : streamObservation.getRequest(), resourceMethod, marshaledResponse, establishedAt);
		StreamTermination termination = StreamTermination
				.with(cancelationReason == null ? StreamTerminationReason.COMPLETED : cancelationReason, streamDuration)
				.cause(throwable)
				.build();

		if (streamObservation != null) {
			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				HttpResponseStreamObservation.Delivery delivery = streamObservation.deliver(streamingResponse, termination,
						terminatedNanos, bodyBytes, this.metricsCollector, this::safelyLog);
				streamingResponse = delivery.handle();
				termination = delivery.termination();
			}
		}
		if (cancelationReason != null && cancelationReason != StreamTerminationReason.CLIENT_DISCONNECTED
				&& cancelationReason != StreamTerminationReason.SERVER_STOPPING) {
			LogEventType logEventType = cancelationReason == StreamTerminationReason.PRODUCER_FAILED
					? LogEventType.RESPONSE_STREAM_FAILED
					: LogEventType.RESPONSE_STREAM_CANCELED;

			safelyLog(LogEvent.with(logEventType, format("Streaming response terminated: %s", cancelationReason.name()))
					.throwable(throwable)
					.request(request)
					.resourceMethod(resourceMethod)
					.marshaledResponse(marshaledResponse)
					.build());
		}

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().willTerminateResponseStream(streamingResponse, termination);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_TERMINATE_RESPONSE_STREAM_FAILED,
							format("An exception occurred while invoking %s::willTerminateResponseStream", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.request(request)
					.resourceMethod(resourceMethod)
					.marshaledResponse(marshaledResponse)
					.build());
		}

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didTerminateResponseStream(streamingResponse, termination);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_TERMINATE_RESPONSE_STREAM_FAILED,
							format("An exception occurred while invoking %s::didTerminateResponseStream", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.request(request)
					.resourceMethod(resourceMethod)
					.marshaledResponse(marshaledResponse)
					.build());
		}
	}

	private void notifyWillAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().willAcceptConnection(ServerType.HTTP, remoteAddress);
		} catch (Throwable throwable) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_ACCEPT_CONNECTION_FAILED,
							format("An exception occurred while invoking %s::willAcceptConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(throwable)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::willAcceptConnection",
				(metricsCollector) -> metricsCollector.willAcceptConnection(ServerType.HTTP, remoteAddressSnapshot));
	}

	private void notifyDidAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didAcceptConnection(ServerType.HTTP, remoteAddress);
		} catch (Throwable throwable) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_ACCEPT_CONNECTION_FAILED,
							format("An exception occurred while invoking %s::didAcceptConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(throwable)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didAcceptConnection",
				(metricsCollector) -> metricsCollector.didAcceptConnection(ServerType.HTTP, remoteAddressSnapshot));
	}

	private void notifyDidFailToAcceptConnection(@Nullable InetSocketAddress remoteAddress,
																							 @NonNull ConnectionRejectionReason reason,
																							 @Nullable Throwable throwable) {
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToAcceptConnection(ServerType.HTTP, remoteAddress, reason, throwable);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_FAIL_TO_ACCEPT_CONNECTION_FAILED,
							format("An exception occurred while invoking %s::didFailToAcceptConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		ConnectionRejectionReason reasonSnapshot = reason;
		Throwable throwableSnapshot = throwable;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didFailToAcceptConnection",
				(metricsCollector) -> metricsCollector.didFailToAcceptConnection(ServerType.HTTP,
						remoteAddressSnapshot,
						reasonSnapshot,
						throwableSnapshot));
	}

	// initialize() publishes the observer, collector and their override flags as one value, so a
	// notification can never pair one configuration's flags with another configuration's callbacks.
	@NonNull
	private volatile PreHandlingCallbacks preHandlingCallbacks = PreHandlingCallbacks.DEFAULT;

	/** Which per-request accept/read callbacks do anything beyond the interfaces' no-op defaults. */
	private static final class PreHandlingCallbacks {
		private static final int WILL_ACCEPT_REQUEST = 1;
		private static final int DID_ACCEPT_REQUEST = 1 << 1;
		private static final int WILL_READ_REQUEST = 1 << 2;
		private static final int DID_READ_REQUEST = 1 << 3;
		private static final int ALL = WILL_ACCEPT_REQUEST | DID_ACCEPT_REQUEST | WILL_READ_REQUEST | DID_READ_REQUEST;
		@NonNull
		private static final PreHandlingCallbacks DEFAULT = new PreHandlingCallbacks(LifecycleObserver.defaultInstance(), null);

		@NonNull
		private final LifecycleObserver lifecycleObserver;
		@Nullable
		private final MetricsCollector metricsCollector;
		private final int observerCallbacks;
		private final int metricsCallbacks;

		private PreHandlingCallbacks(@NonNull LifecycleObserver lifecycleObserver,
																 @Nullable MetricsCollector metricsCollector) {
			this.lifecycleObserver = requireNonNull(lifecycleObserver);
			this.metricsCollector = metricsCollector;
			this.observerCallbacks = overriddenCallbacks(lifecycleObserver, LifecycleObserver.class);
			this.metricsCallbacks = metricsCollector == null ? 0 : overriddenCallbacks(metricsCollector, MetricsCollector.class);
		}

		private boolean observes(int callback) {
			return (this.observerCallbacks & callback) != 0;
		}

		private boolean collects(int callback) {
			return (this.metricsCallbacks & callback) != 0;
		}

		private static int overriddenCallbacks(@NonNull Object target,
																					 @NonNull Class<?> callbackType) {
			// Only Soklet's own observers and collectors skip callbacks. Their classes are final and package-private,
			// so a missing declaration really means the interface's no-op default. Every other implementation keeps
			// every callback: a proxy, such as the multi-observer aggregate, may route any method, and a mock or other
			// instrumented class can intercept a default method it doesn't declare (Mockito's inline mock maker does).
			if (!isBuiltIn(target))
				return ALL;

			Class<?> type = target.getClass();

			return (overrides(type, callbackType, "willAcceptRequest") ? WILL_ACCEPT_REQUEST : 0)
					| (overrides(type, callbackType, "didAcceptRequest") ? DID_ACCEPT_REQUEST : 0)
					| (overrides(type, callbackType, "willReadRequest") ? WILL_READ_REQUEST : 0)
					| (overrides(type, callbackType, "didReadRequest") ? DID_READ_REQUEST : 0);
		}

		private static boolean isBuiltIn(@NonNull Object target) {
			if (sameInstance(target, LifecycleObserver.defaultInstance()) || sameInstance(target, LifecycleObservers.aggregate(List.of())))
				return true;

			Class<?> type = target.getClass();
			return type == DefaultMetricsCollector.class || type == DisabledMetricsCollector.class;
		}

		private static boolean overrides(@NonNull Class<?> type,
																		 @NonNull Class<?> callbackType,
																		 @NonNull String methodName) {
			try {
				return type.getMethod(methodName, ServerType.class, InetSocketAddress.class, String.class)
						.getDeclaringClass() != callbackType;
			} catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
				// Anything reflection cannot classify keeps its callback
				return true;
			}
		}
	}

	private void notifyWillAcceptRequest(@Nullable InetSocketAddress remoteAddress,
																			 @Nullable String requestTarget) {
		PreHandlingCallbacks callbacks = this.preHandlingCallbacks;

		if (callbacks.observes(PreHandlingCallbacks.WILL_ACCEPT_REQUEST)) {
			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				callbacks.lifecycleObserver.willAcceptRequest(ServerType.HTTP, remoteAddress, requestTarget);
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_ACCEPT_REQUEST_FAILED,
								format("An exception occurred while invoking %s::willAcceptRequest", LifecycleObserver.class.getSimpleName()))
						.throwable(t)
						.build());
			}
		}

		if (!callbacks.collects(PreHandlingCallbacks.WILL_ACCEPT_REQUEST))
			return;

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(callbacks.metricsCollector,
				"An exception occurred while invoking MetricsCollector::willAcceptRequest",
				(metricsCollector) -> metricsCollector.willAcceptRequest(ServerType.HTTP,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidAcceptRequest(@Nullable InetSocketAddress remoteAddress,
																			@Nullable String requestTarget) {
		PreHandlingCallbacks callbacks = this.preHandlingCallbacks;

		if (callbacks.observes(PreHandlingCallbacks.DID_ACCEPT_REQUEST)) {
			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				callbacks.lifecycleObserver.didAcceptRequest(ServerType.HTTP, remoteAddress, requestTarget);
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_ACCEPT_REQUEST_FAILED,
								format("An exception occurred while invoking %s::didAcceptRequest", LifecycleObserver.class.getSimpleName()))
						.throwable(t)
						.build());
			}
		}

		if (!callbacks.collects(PreHandlingCallbacks.DID_ACCEPT_REQUEST))
			return;

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(callbacks.metricsCollector,
				"An exception occurred while invoking MetricsCollector::didAcceptRequest",
				(metricsCollector) -> metricsCollector.didAcceptRequest(ServerType.HTTP,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidFailToAcceptRequest(@Nullable InetSocketAddress remoteAddress,
																						@Nullable String requestTarget,
																						@NonNull RequestRejectionReason reason,
																						@Nullable Throwable throwable) {
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToAcceptRequest(ServerType.HTTP, remoteAddress, requestTarget, reason, throwable);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_FAIL_TO_ACCEPT_REQUEST_FAILED,
							format("An exception occurred while invoking %s::didFailToAcceptRequest", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;
		RequestRejectionReason reasonSnapshot = reason;
		Throwable throwableSnapshot = throwable;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didFailToAcceptRequest",
				(metricsCollector) -> metricsCollector.didFailToAcceptRequest(ServerType.HTTP,
						remoteAddressSnapshot,
						requestTargetSnapshot,
						reasonSnapshot,
						throwableSnapshot));
	}

	private void notifyWillReadRequest(@Nullable InetSocketAddress remoteAddress,
																		 @Nullable String requestTarget) {
		PreHandlingCallbacks callbacks = this.preHandlingCallbacks;

		if (callbacks.observes(PreHandlingCallbacks.WILL_READ_REQUEST)) {
			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				callbacks.lifecycleObserver.willReadRequest(ServerType.HTTP, remoteAddress, requestTarget);
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_READ_REQUEST_FAILED,
								format("An exception occurred while invoking %s::willReadRequest", LifecycleObserver.class.getSimpleName()))
						.throwable(t)
						.build());
			}
		}

		if (!callbacks.collects(PreHandlingCallbacks.WILL_READ_REQUEST))
			return;

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(callbacks.metricsCollector,
				"An exception occurred while invoking MetricsCollector::willReadRequest",
				(metricsCollector) -> metricsCollector.willReadRequest(ServerType.HTTP,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidReadRequest(@Nullable InetSocketAddress remoteAddress,
																		@Nullable String requestTarget) {
		PreHandlingCallbacks callbacks = this.preHandlingCallbacks;

		if (callbacks.observes(PreHandlingCallbacks.DID_READ_REQUEST)) {
			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				callbacks.lifecycleObserver.didReadRequest(ServerType.HTTP, remoteAddress, requestTarget);
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_READ_REQUEST_FAILED,
								format("An exception occurred while invoking %s::didReadRequest", LifecycleObserver.class.getSimpleName()))
						.throwable(t)
						.build());
			}
		}

		if (!callbacks.collects(PreHandlingCallbacks.DID_READ_REQUEST))
			return;

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(callbacks.metricsCollector,
				"An exception occurred while invoking MetricsCollector::didReadRequest",
				(metricsCollector) -> metricsCollector.didReadRequest(ServerType.HTTP,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidFailToReadRequest(@Nullable InetSocketAddress remoteAddress,
																					@Nullable String requestTarget,
																					@NonNull RequestReadFailureReason reason,
																					@Nullable Throwable throwable) {
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToReadRequest(ServerType.HTTP, remoteAddress, requestTarget, reason, throwable);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_FAIL_TO_READ_REQUEST_FAILED,
							format("An exception occurred while invoking %s::didFailToReadRequest", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;
		RequestReadFailureReason reasonSnapshot = reason;
		Throwable throwableSnapshot = throwable;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didFailToReadRequest",
				(metricsCollector) -> metricsCollector.didFailToReadRequest(ServerType.HTTP,
						remoteAddressSnapshot,
						requestTargetSnapshot,
						reasonSnapshot,
						throwableSnapshot));
	}

	@NonNull
	private static RequestRejectionReason rejectionReasonFor(@NonNull ExecutorService executorService) {
		requireNonNull(executorService);

		if (executorService.isShutdown() || executorService.isTerminated())
			return RequestRejectionReason.REQUEST_HANDLER_EXECUTOR_SHUTDOWN;

		return RequestRejectionReason.REQUEST_HANDLER_QUEUE_FULL;
	}

	@Override
	@NonNull
	public Optional<@NonNull InetSocketAddress> getBoundAddress() {
		return Optional.ofNullable(this.boundAddress);
	}

	@NonNull
	protected Integer getPort() {
		return this.port;
	}

	@NonNull
	protected Integer getConcurrency() {
		return this.concurrency;
	}

	@NonNull
	protected String getHost() {
		return this.host;
	}

	@NonNull
	protected Duration getRequestHeaderTimeout() {
		return this.requestHeaderTimeout;
	}

	@NonNull
	protected Duration getRequestBodyTimeout() {
		return this.requestBodyTimeout;
	}

	@NonNull
	protected Duration getResponseWriteIdleTimeout() {
		return this.responseWriteIdleTimeout;
	}

	@NonNull
	protected ResponseCompressor getResponseCompressor() {
		return this.responseCompressor;
	}

	@NonNull
	protected RequestDecompressionPolicy getRequestDecompressionPolicy() {
		return this.requestDecompressionPolicy;
	}

	@NonNull
	protected Duration getRequestHandlerTimeout() {
		return this.requestHandlerTimeout;
	}

	private record EncodingPreference(@NonNull String coding,
																		@NonNull Integer q) {
		private EncodingPreference {
			requireNonNull(coding);
			requireNonNull(q);
		}

		@NonNull
		private static Optional<@NonNull EncodingPreference> fromHeaderValue(@Nullable String headerValue) {
			String trimmed = headerValue == null ? "" : Utilities.trimHeaderWhitespace(headerValue);

			if (trimmed.isEmpty())
				return Optional.empty();

			String[] parts = trimmed.split(";", -1);
			String coding = Utilities.trimHeaderWhitespace(parts[0]);

			if (coding.isEmpty())
				return Optional.empty();

			Integer q = 1000;

			for (int i = 1; i < parts.length; i++) {
				String part = Utilities.trimHeaderWhitespace(parts[i]);

				if (part.isEmpty())
					continue;

				int equalsIndex = part.indexOf('=');

				if (equalsIndex <= 0)
					continue;

				String name = Utilities.trimHeaderWhitespace(part.substring(0, equalsIndex));

				if (!"q".equalsIgnoreCase(name))
					continue;

				q = parseQ(part.substring(equalsIndex + 1));
			}

			return Optional.of(new EncodingPreference(coding.toLowerCase(ENGLISH), q));
		}

		@NonNull
		private static Integer parseQ(@Nullable String value) {
			String trimmed = value == null ? "" : Utilities.trimHeaderWhitespace(value);

			if (trimmed.isEmpty())
				return 0;

			try {
				double parsed = Double.parseDouble(trimmed);

				if (Double.isNaN(parsed) || parsed < 0.0D || parsed > 1.0D)
					return 0;

				return (int) Math.round(parsed * 1000.0D);
			} catch (NumberFormatException e) {
				return 0;
			}
		}
	}

	@NonNull
	protected Integer getRequestHandlerConcurrency() {
		return this.requestHandlerConcurrency;
	}

	@NonNull
	protected Integer getRequestHandlerQueueCapacity() {
		return this.requestHandlerQueueCapacity;
	}

	@NonNull
	protected Integer getStreamingLifecycleCapacity() {
		return this.streamingLifecycleCapacity;
	}

	@NonNull
	protected Integer getStreamingCallbackConcurrency() {
		return this.streamingCallbackConcurrency;
	}

	@NonNull
	protected Duration getStreamingCleanupTimeout() {
		return this.streamingCleanupTimeout;
	}

	@NonNull
	protected Integer getStreamingQueueCapacityInBytes() {
		return this.streamingQueueCapacityInBytes;
	}

	@NonNull
	protected Integer getStreamingChunkSizeInBytes() {
		return this.streamingChunkSizeInBytes;
	}

	@NonNull
	protected Duration getStreamingResponseTimeout() {
		return this.streamingResponseTimeout;
	}

	@NonNull
	protected Duration getStreamingResponseIdleTimeout() {
		return this.streamingResponseIdleTimeout;
	}

	@NonNull
	protected Duration getSocketSelectTimeout() {
		return this.socketSelectTimeout;
	}

	@NonNull
	protected Duration getGracefulShutdownTimeout() {
		return this.lifecyclePolicy.getGracefulShutdownTimeout();
	}

	@NonNull
	protected Duration getForcedShutdownTimeout() {
		return this.lifecyclePolicy.getForcedShutdownTimeout();
	}

	@NonNull
	protected Integer getMaximumRequestSizeInBytes() {
		return this.maximumRequestSizeInBytes;
	}

	@NonNull
	protected Integer getMaximumRequestBodySizeInBytes() {
		return this.maximumRequestBodySizeInBytes;
	}

	@NonNull
	protected Integer getMaximumHeaderCount() {
		return this.maximumHeaderCount;
	}

	@NonNull
	protected Integer getMaximumHeadersSizeInBytes() {
		return this.maximumHeadersSizeInBytes;
	}

	@NonNull
	protected Integer getMaximumRequestTargetLengthInBytes() {
		return this.maximumRequestTargetLengthInBytes;
	}

	@NonNull
	protected Integer getRequestReadBufferSizeInBytes() {
		return this.requestReadBufferSizeInBytes;
	}

	@NonNull
	protected Integer getSocketPendingConnectionLimit() {
		return this.socketPendingConnectionLimit;
	}

	@NonNull
	protected Integer getConcurrentConnectionLimit() {
		return this.concurrentConnectionLimit;
	}

	@NonNull
	protected MultipartParser getMultipartParser() {
		return this.multipartParser;
	}

	@NonNull
	protected IdGenerator<?> getIdGenerator() {
		return this.idGenerator;
	}

	@NonNull
	protected Optional<@NonNull ExecutorService> getRequestHandlerExecutorService() {
		return Optional.ofNullable(this.requestHandlerExecutorService);
	}

	@NonNull
	protected Optional<@NonNull ExecutorService> getStreamingExecutorService() {
		return Optional.ofNullable(this.streamingExecutorService);
	}

	@NonNull
	protected Optional<@NonNull ScheduledExecutorService> getStreamingTimeoutExecutorService() {
		return Optional.ofNullable(this.streamingTimeoutExecutorService);
	}

	@NonNull
	protected Optional<@NonNull TimeoutScheduler> getRequestHandlerTimeoutScheduler() {
		return Optional.ofNullable(this.requestHandlerTimeoutScheduler);
	}

	@NonNull
	protected ReentrantLock getLock() {
		return this.lock;
	}

	@NonNull
	protected Optional<@NonNull RequestHandler> getServerListener() {
		return Optional.ofNullable(this.requestHandler);
	}

	@NonNull
	protected Optional<@NonNull EventLoop> getEventLoop() {
		return Optional.ofNullable(this.eventLoop);
	}

	@NonNull
	protected Supplier<@NonNull ExecutorService> getRequestHandlerExecutorServiceSupplier() {
		return this.requestHandlerExecutorServiceSupplier;
	}

	@NonNull
	protected Supplier<@NonNull ExecutorService> getStreamingExecutorServiceSupplier() {
		return this.streamingExecutorServiceSupplier;
	}

	@NonNull
	protected LifecycleObserver getLifecycleObserver() {
		return this.lifecycleObserver;
	}

	@NonNull
	protected Optional<@NonNull RequestHandler> getRequestHandler() {
		return Optional.ofNullable(this.requestHandler);
	}

	@NonNull
	BuiltInTransportLifecycleAdapter getLifecycleAdapter() {
		return this.lifecycleAdapter;
	}

	void setStartSetupHookForTests(@NonNull Runnable startSetupHook) {
		this.startSetupHook = requireNonNull(startSetupHook);
	}

	void setStreamLifecycleCoordinatorFactoryForTests(@NonNull Supplier<@NonNull StreamLifecycleCoordinator> streamLifecycleCoordinatorFactory) {
		if (this.streamLifecycleCoordinator != null)
			throw new IllegalStateException("Streaming lifecycle coordinator is already initialized.");
		this.streamLifecycleCoordinatorFactoryForTests = requireNonNull(streamLifecycleCoordinatorFactory);
	}

	@NonNull
	Optional<@NonNull StreamLifecycleCoordinator> getStreamLifecycleCoordinatorForTests() {
		return Optional.ofNullable(this.streamLifecycleCoordinator);
	}

	@NonNull
	private HttpRuntimeSnapshot runtimeSnapshot() {
		return new HttpRuntimeSnapshot(this.eventLoop,
				this.requestHandlerExecutorService, this.streamingExecutorService,
				this.streamLifecycleCoordinator,
				this.streamingTimeoutExecutorService,
				this.streamingForcedShutdownStarted,
				this.requestHandlerTimeoutScheduler);
	}

	private void releaseRuntimeSnapshot(@NonNull HttpRuntimeSnapshot snapshot) {
		requireNonNull(snapshot);
		if (sameInstance(this.eventLoop, snapshot.eventLoop()))
			this.eventLoop = null;
		if (sameInstance(this.requestHandlerExecutorService, snapshot.requestHandlerExecutor()))
			this.requestHandlerExecutorService = null;
		if (sameInstance(this.streamingExecutorService, snapshot.streamingExecutor()))
			this.streamingExecutorService = null;
		if (sameInstance(this.streamLifecycleCoordinator, snapshot.streamLifecycleCoordinator()))
			this.streamLifecycleCoordinator = null;
		if (sameInstance(this.streamingTimeoutExecutorService, snapshot.streamingTimeoutExecutor()))
			this.streamingTimeoutExecutorService = null;
		if (sameInstance(this.streamingForcedShutdownStarted, snapshot.streamingForcedShutdownStarted()))
			this.streamingForcedShutdownStarted = null;
		if (this.requestHandlerTimeoutScheduler == snapshot.requestTimeoutScheduler())
			this.requestHandlerTimeoutScheduler = null;
	}

	private static boolean awaitExecutor(@Nullable ExecutorService executor,
			long absoluteDeadlineNanos) throws InterruptedException {
		if (executor == null || executor.isTerminated())
			return true;
		long remainingNanos = LifecycleDeadlines.remainingNanos(
				absoluteDeadlineNanos, System.nanoTime());
		return remainingNanos > 0L
				&& executor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS);
	}

	private static boolean awaitScheduler(@Nullable TimeoutScheduler scheduler,
			long absoluteDeadlineNanos) throws InterruptedException {
		if (scheduler == null)
			return true;
		return scheduler.awaitTerminationUntil(absoluteDeadlineNanos);
	}

	private record HttpRuntimeSnapshot(
			@Nullable EventLoop eventLoop,
			@Nullable ExecutorService requestHandlerExecutor,
			@Nullable ExecutorService streamingExecutor,
			@Nullable StreamLifecycleCoordinator streamLifecycleCoordinator,
			@Nullable ScheduledExecutorService streamingTimeoutExecutor,
			@Nullable AtomicBoolean streamingForcedShutdownStarted,
			@Nullable TimeoutScheduler requestTimeoutScheduler) {
	}

	private final class HttpLifecycleOperations
			implements BuiltInTransportLifecycleAdapter.Operations {
		@NonNull
		private final AtomicReference<@Nullable HttpRuntimeSnapshot> retainedSnapshot =
				new AtomicReference<>();

		@Override
		public void quiesce() {
			quiesce(false);
		}

		@Override
		public void shutdownGracefully(@NonNull ShutdownContext shutdownContext) {
			requireNonNull(shutdownContext);
			quiesce(true);
		}

		private void quiesce(boolean requestGracefulShutdown) {
			HttpRuntimeSnapshot snapshot = runtimeSnapshot();
			this.retainedSnapshot.compareAndSet(null, snapshot);
			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			if (streamLifecycleCoordinator != null) {
				if (requestGracefulShutdown)
					streamLifecycleCoordinator.requestGracefulShutdown();
				else
				streamLifecycleCoordinator.stopAdmission();
			}
			EventLoop eventLoop = snapshot.eventLoop();
			if (eventLoop != null) {
				eventLoop.stopAccepting();
				eventLoop.beginDrain();
			}
			ExecutorService requestHandlerExecutor = snapshot.requestHandlerExecutor();
			if (requestHandlerExecutor != null)
				requestHandlerExecutor.shutdown();
			ExecutorService streamingExecutor = snapshot.streamingExecutor();
			if (streamingExecutor != null)
				streamingExecutor.shutdown();
			// Admitted handlers retain their original deadlines during drain, including
			// queued work. Streams may also renew idle deadlines. Timer services close
			// after their work terminates, or when forced shutdown begins.
		}

		@Override
		public void force() {
			quiesce();
			HttpRuntimeSnapshot snapshot = retained();
			AtomicBoolean streamingForcedShutdownStarted = snapshot.streamingForcedShutdownStarted();
			if (streamingForcedShutdownStarted != null)
				streamingForcedShutdownStarted.set(true);
			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			if (streamLifecycleCoordinator != null)
				streamLifecycleCoordinator.force();
			EventLoop eventLoop = snapshot.eventLoop();
			if (eventLoop != null)
				eventLoop.stopConnections();
			ExecutorService requestHandlerExecutor = snapshot.requestHandlerExecutor();
			if (requestHandlerExecutor != null)
				requestHandlerExecutor.shutdownNow();
			ExecutorService streamingExecutor = snapshot.streamingExecutor();
			if (streamingExecutor != null) {
				List<Runnable> removedProducers = streamingExecutor.shutdownNow();
				if (streamLifecycleCoordinator != null)
					streamLifecycleCoordinator.retireQueuedTasks(removedProducers);
			}
			ScheduledExecutorService streamingTimeoutExecutor = snapshot.streamingTimeoutExecutor();
			if (streamingTimeoutExecutor != null)
				streamingTimeoutExecutor.shutdownNow();
			TimeoutScheduler requestTimeoutScheduler = snapshot.requestTimeoutScheduler();
			if (requestTimeoutScheduler != null)
				requestTimeoutScheduler.shutdownNow();
		}

		@Override
		public boolean awaitTermination(long absoluteDeadlineNanos)
				throws InterruptedException {
			HttpRuntimeSnapshot snapshot = retained();
			EventLoop eventLoop = snapshot.eventLoop();
			boolean eventLoopTerminated = eventLoop == null
					|| eventLoop.joinUntil(absoluteDeadlineNanos);
			boolean requestHandlersTerminated = awaitExecutor(
					snapshot.requestHandlerExecutor(), absoluteDeadlineNanos);
			TimeoutScheduler requestTimeoutScheduler = snapshot.requestTimeoutScheduler();
			if (requestHandlersTerminated && requestTimeoutScheduler != null)
				requestTimeoutScheduler.shutdown();
			boolean streamingTerminated = awaitExecutor(
					snapshot.streamingExecutor(), absoluteDeadlineNanos);
			ScheduledExecutorService streamingTimeoutExecutor = snapshot.streamingTimeoutExecutor();
			if (eventLoopTerminated && streamingTerminated && streamingTimeoutExecutor != null)
				streamingTimeoutExecutor.shutdown();
			boolean streamingTimeoutsTerminated = awaitExecutor(
					streamingTimeoutExecutor, absoluteDeadlineNanos);
			boolean requestTimeoutsTerminated = awaitScheduler(
					requestTimeoutScheduler, absoluteDeadlineNanos);
			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			boolean streamLifecycleTerminated = streamLifecycleCoordinator == null
					|| streamLifecycleCoordinator.awaitTermination(absoluteDeadlineNanos);
			return eventLoopTerminated && requestHandlersTerminated
					&& streamingTerminated && streamingTimeoutsTerminated
					&& requestTimeoutsTerminated && streamLifecycleTerminated;
		}

		@Override
		@NonNull
		public Set<@NonNull InternalResidualActivityType> residualActivity() {
			HttpRuntimeSnapshot snapshot = retained();
			Set<InternalResidualActivityType> kinds =
					EnumSet.noneOf(InternalResidualActivityType.class);
			EventLoop eventLoop = snapshot.eventLoop();
			if (eventLoop != null && !eventLoop.isTerminated())
				kinds.add(InternalResidualActivityType.EVENT_LOOP);
			if (eventLoop != null && eventLoop.numAdmittedConnections() > 0)
				kinds.add(InternalResidualActivityType.CONNECTION);
			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			if (streamLifecycleCoordinator != null) {
				StreamLifecycleCoordinator.Snapshot streamSnapshot = streamLifecycleCoordinator.snapshot();
				if (streamSnapshot.reservations() > 0)
					kinds.add(InternalResidualActivityType.STREAM);
				if (streamSnapshot.callbacks() > 0 || streamSnapshot.diagnostics() > 0
						|| streamSnapshot.publisherLifetimes() > 0)
					kinds.add(InternalResidualActivityType.CALLBACK);
			}
			if (!terminated(snapshot.requestHandlerExecutor())
					|| !terminated(snapshot.streamingExecutor())
					|| !terminated(snapshot.streamingTimeoutExecutor())
					|| !terminated(snapshot.requestTimeoutScheduler())
				|| (streamLifecycleCoordinator != null
							&& !streamLifecycleCoordinator.isTerminated()))
				kinds.add(InternalResidualActivityType.EXECUTOR_TASK);
			return Collections.unmodifiableSet(kinds);
		}

		@Override
		public void releaseTerminatedEvidence() {
			HttpRuntimeSnapshot snapshot = retained();
			releaseRuntimeSnapshot(snapshot);
			this.retainedSnapshot.compareAndSet(snapshot, null);
		}

		@NonNull
		private HttpRuntimeSnapshot retained() {
			HttpRuntimeSnapshot snapshot = this.retainedSnapshot.get();
			if (snapshot != null)
				return snapshot;
			snapshot = runtimeSnapshot();
			this.retainedSnapshot.compareAndSet(null, snapshot);
			return requireNonNull(this.retainedSnapshot.get());
		}

		private boolean terminated(@Nullable ExecutorService executor) {
			return executor == null || executor.isTerminated();
		}

		private boolean terminated(@Nullable TimeoutScheduler scheduler) {
			return scheduler == null || scheduler.isTerminated();
		}
	}

	@ThreadSafe
	protected static class NonvirtualThreadFactory implements ThreadFactory {
		@NonNull
		private final String namePrefix;
		@NonNull
		private final AtomicInteger idGenerator;

		public NonvirtualThreadFactory(@NonNull String namePrefix) {
			requireNonNull(namePrefix);

			this.namePrefix = namePrefix;
			this.idGenerator = new AtomicInteger(0);
		}

		@Override
		@NonNull
		public Thread newThread(@NonNull Runnable runnable) {
			String name = format("%s-%s", getNamePrefix(), getIdGenerator().incrementAndGet());
			Thread thread = HelperThreads.platform(runnable, name);
			// Listener threads retain process liveness; application/timeout workers
			// must remain daemon even when created by a non-daemon listener.
			thread.setDaemon(true);
			return thread;
		}

		@NonNull
		protected String getNamePrefix() {
			return this.namePrefix;
		}

		@NonNull
		protected AtomicInteger getIdGenerator() {
			return this.idGenerator;
		}
	}
}
