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

import com.soklet.annotation.SseEventSource;
import com.soklet.exception.IllegalRequestException;
import com.soklet.internal.HelperThreads;
import com.soklet.internal.microhttp.StreamLifecycleCoordinator;
import com.soklet.internal.streaming.ManagedSseLifecycle;
import com.soklet.internal.util.AcceptLoopBackoff;
import com.soklet.internal.util.ConcurrentLruMap;
import com.soklet.internal.util.HostHeaderValidator;
import com.soklet.MetricsCollector.SseEventDropReason;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardSocketOptions;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.soklet.internal.ObjectIdentity.sameInstance;
import static com.soklet.Utilities.trimAggressivelyToNull;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class DefaultSseServer implements SseServer {
	@NonNull
	private static final String DEFAULT_HOST;
	@NonNull
	private static final Duration DEFAULT_REQUEST_HEADER_TIMEOUT;
	@NonNull
	private static final Duration DEFAULT_REQUEST_HANDLER_TIMEOUT;
	@NonNull
	private static final Integer DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY_MULTIPLIER;
	@NonNull
	private static final Integer DEFAULT_VIRTUAL_REQUEST_HANDLER_CONCURRENCY_MULTIPLIER;
	@NonNull
	private static final Duration DEFAULT_WRITE_TIMEOUT;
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
	private static final Duration DEFAULT_HEARTBEAT_INTERVAL;
	@NonNull
	private static final Duration REQUEST_READ_PROGRESS_SETTLE;
	@NonNull
	private static final Integer DEFAULT_CONNECTION_QUEUE_CAPACITY;
	@NonNull
	static final Integer DEFAULT_STREAMING_LIFECYCLE_CAPACITY;
	@NonNull
	static final Integer STREAMING_COORDINATOR_CALLBACK_CONCURRENCY;
	@NonNull
	static final Duration STREAMING_COORDINATOR_CLEANUP_GRACE;
	@NonNull
	private static final Integer DEFAULT_CONCURRENT_CONNECTION_LIMIT;
	@NonNull
	private static final Integer DEFAULT_BROADCASTER_CACHE_CAPACITY;
	@NonNull
	private static final Integer DEFAULT_BROADCASTER_CONNECTION_SET_CAPACITY;
	@NonNull
	private static final Integer DEFAULT_RESOURCE_PATH_CACHE_CAPACITY;
	@NonNull
	private static final Boolean DEFAULT_VERIFY_CONNECTION_ONCE_ESTABLISHED;
	@NonNull
	private static final ResourcePathDeclaration NO_MATCH_SENTINEL;
	@NonNull
	private static final String HEARTBEAT_COMMENT_PAYLOAD;

	private static final byte @NonNull [] HEARTBEAT_COMMENT_PAYLOAD_BYTES;
	@NonNull
	private static final SseComment HEARTBEAT_COMMENT;
	@NonNull
	private static final Integer DEFAULT_SSE_BUILDER_CAPACITY;
	private static final DefaultSseConnection.@NonNull PreSerializedPayload HEARTBEAT_PRE_SERIALIZED_COMMENT;
	// The most frames and bytes that one admitted write unit of a caller-declared event group may carry.
	// One unit shares one final open check, one write deadline and one socket write.
	private static final int EVENT_GROUP_MAXIMUM_FRAMES = 8;
	private static final int EVENT_GROUP_MAXIMUM_BYTES = 16 * 1_024;

	static {
		DEFAULT_HOST = "0.0.0.0";
		DEFAULT_REQUEST_HEADER_TIMEOUT = Duration.ofSeconds(60);
		DEFAULT_REQUEST_HANDLER_TIMEOUT = Duration.ofSeconds(60);
		DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY_MULTIPLIER = 64;
		DEFAULT_VIRTUAL_REQUEST_HANDLER_CONCURRENCY_MULTIPLIER = 16;
		DEFAULT_WRITE_TIMEOUT = Duration.ofSeconds(30);
		DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES = 64 * 1_024;
		DEFAULT_MAXIMUM_HEADER_COUNT = 100;
		DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES = 64 * 1_024;
		DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES = 8_192;
		DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES = 1_024;
		DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
		REQUEST_READ_PROGRESS_SETTLE = Duration.ofMillis(5);
		DEFAULT_CONNECTION_QUEUE_CAPACITY = 128;
		// Finite initial SSE defaults; connection-lifetime qualification is separate from HTTP qualification.
		DEFAULT_STREAMING_LIFECYCLE_CAPACITY = 256;
		STREAMING_COORDINATOR_CALLBACK_CONCURRENCY = 1;
		STREAMING_COORDINATOR_CLEANUP_GRACE = Duration.ofSeconds(5);
		DEFAULT_CONCURRENT_CONNECTION_LIMIT = 8_192;
		DEFAULT_BROADCASTER_CACHE_CAPACITY = 1_024;
		DEFAULT_BROADCASTER_CONNECTION_SET_CAPACITY = 1_024;
		DEFAULT_RESOURCE_PATH_CACHE_CAPACITY = 8_192;
		DEFAULT_VERIFY_CONNECTION_ONCE_ESTABLISHED = true;

		// Create a sentinel ResourcePathDeclaration that represents "no match found".
		// This allows us to cache negative lookups and avoid repeated O(n) scans.
		NO_MATCH_SENTINEL = ResourcePathDeclaration.fromPath("/__soklet_internal_no_match_sentinel__");

		HEARTBEAT_COMMENT_PAYLOAD = ":\n\n";
		HEARTBEAT_COMMENT_PAYLOAD_BYTES = HEARTBEAT_COMMENT_PAYLOAD.getBytes(StandardCharsets.UTF_8);
		HEARTBEAT_COMMENT = SseComment.heartbeatInstance();
		HEARTBEAT_PRE_SERIALIZED_COMMENT = new DefaultSseConnection.PreSerializedPayload(null, HEARTBEAT_COMMENT, HEARTBEAT_COMMENT_PAYLOAD_BYTES);
		DEFAULT_SSE_BUILDER_CAPACITY = 256;
	}

	/**
	 * Strategy/callback for handling backpressure on a single connection's write queue.
	 * Implemented by the server; injected into broadcasters. Avoids a broadcaster holding a server reference explicitly.
	 */
	@FunctionalInterface
	private interface BackpressureHandler {
		void onBackpressure(@NonNull DefaultSseBroadcaster owner,
												@NonNull DefaultSseConnection connection,
												@NonNull String cause);
	}

	@ThreadSafe
	private enum HandshakeResponseOwner {
		UNCLAIMED,
		HANDLER,
		TIMEOUT,
		UNPARSED_RESPONSE,
		QUIESCE
	}

	/** The reader publishes only an attributed header prefix, capped independently of request size. */
	@ThreadSafe
	private static final class HandshakeRequestCapture {
		private byte @Nullable [] prefix;
		private int capturedLength;
		private int observedLength;
		private boolean frozen;

		synchronized void record(@NonNull CharSequence rawRequest, int endExclusive) {
			if (this.frozen)
				return;
			int end = Math.min(endExclusive, UnparsedRequestResponseSupport.CAPTURE_LIMIT_IN_BYTES);
			if (end > 0 && (this.prefix == null || this.prefix.length < end)) {
				int capacity = Math.min(UnparsedRequestResponseSupport.CAPTURE_LIMIT_IN_BYTES,
						Math.max(end, this.prefix == null ? 512 : this.prefix.length * 2));
				this.prefix = this.prefix == null ? new byte[capacity] : java.util.Arrays.copyOf(this.prefix, capacity);
			}
			for (int i = this.capturedLength; i < end; i++)
				requireNonNull(this.prefix)[i] = (byte) rawRequest.charAt(i);
			this.capturedLength = end;
			this.observedLength = endExclusive;
		}

		synchronized @NonNull CapturedHandshakeBytes freeze() {
			this.frozen = true;
			return new CapturedHandshakeBytes(this.prefix == null ? new byte[0]
					: java.util.Arrays.copyOf(this.prefix, this.capturedLength), this.observedLength);
		}
	}

	private record CapturedHandshakeBytes(byte @NonNull [] bytes, long observedLength) {
	}

	private static final class SseInitializerQueueCapacityExceededException
			extends IllegalStateException {
		private SseInitializerQueueCapacityExceededException() {
			super("SSE connection write queue is at capacity");
		}
	}

	@ThreadSafe
	private static final class HandshakeContext {
		// Deadline transitions contain only framework bookkeeping; no application
		// callback, channel write or interruption runs under this monitor.
		@NonNull
		private final Object deadlineLock;
		private long deadlineGeneration;
		private long handlerDeadlineNanos;
		private long remainingHandlerBudgetNanos;
		private boolean handlerBudgetStarted;
		private boolean readingHeaders;
		private boolean timeoutParticipantFinished;
		private boolean dispatchApplicationPhase;
		@NonNull
		private final ReentrantLock channelLock;
		@NonNull
		private final AtomicReference<@NonNull HandshakeResponseOwner> handshakeResponseOwner;
		@NonNull
		private final AtomicBoolean acceptanceFinalized;
		@NonNull
		private final AtomicBoolean establishmentFailureNotified;
		@NonNull
		private final AtomicReference<TimeoutScheduler.@Nullable ScheduledTask> handshakeTimeoutFutureRef;
		@NonNull
		private final AtomicReference<@Nullable Thread> handlerThreadRef;
		private final RequestHandlerPool.@NonNull Submission handlerSubmission;
		@NonNull
		private final AtomicReference<@Nullable Request> requestRef;
		@NonNull
		private final AtomicReference<@Nullable ResourceMethod> resourceMethodRef;
		@NonNull
		private final AtomicReference<@Nullable InetSocketAddress> remoteAddressRef;
		private final @NonNull AtomicReference<SseTerminationRegistry.@Nullable Handshake> terminationHandshake =
				new AtomicReference<>();

		private final @NonNull Runnable clearHandlerTaskInterrupt;

		private HandshakeContext(@NonNull Runnable clearHandlerTaskInterrupt) {
			this.clearHandlerTaskInterrupt = requireNonNull(clearHandlerTaskInterrupt);
			this.deadlineLock = new Object();
			this.channelLock = new ReentrantLock();
			this.handshakeResponseOwner = new AtomicReference<>(HandshakeResponseOwner.UNCLAIMED);
			this.acceptanceFinalized = new AtomicBoolean(false);
			this.establishmentFailureNotified = new AtomicBoolean(false);
			this.handshakeTimeoutFutureRef = new AtomicReference<>();
			this.handlerThreadRef = new AtomicReference<>();
			this.handlerSubmission = new RequestHandlerPool.Submission();
			this.requestRef = new AtomicReference<>();
			this.resourceMethodRef = new AtomicReference<>();
			this.remoteAddressRef = new AtomicReference<>();
		}
	}

	@NonNull
	private final Integer port;
	@NonNull
	private final String host;
	@NonNull
	private final Duration requestHeaderTimeout;
	@NonNull
	private final Duration requestHandlerTimeout;
	@NonNull
	private final Integer requestHandlerConcurrency;
	@NonNull
	private final Integer requestHandlerQueueCapacity;
	@NonNull
	private final Duration writeTimeout;
	@NonNull
	private final Duration heartbeatInterval;
	@NonNull
	private final Integer maximumRequestSizeInBytes;
	@NonNull
	private final Integer maximumHeaderCount;
	@NonNull
	private final Integer maximumHeadersSizeInBytes;
	@NonNull
	private final Integer maximumRequestTargetLengthInBytes;
	@NonNull
	private final Integer requestReadBufferSizeInBytes;
	@NonNull
	private final Boolean verifyConnectionOnceEstablished;
	@NonNull
	private final ConcurrentHashMap<@NonNull ResourcePath, @NonNull DefaultSseBroadcaster> broadcastersByResourcePath;
	@NonNull
	private final ConcurrentLruMap<@NonNull ResourcePath, @NonNull ResourcePathDeclaration> resourcePathDeclarationsByResourcePathCache;
	@NonNull
	private final ConcurrentHashMap<@NonNull DefaultSseConnection, @NonNull DefaultSseBroadcaster> globalConnections;
	@NonNull
	private final ConcurrentHashMap<@NonNull SocketChannel,
			@NonNull SseHandshakeAdmission> activeHandshakes;
	private final @NonNull SseTerminationRegistry terminationRegistry = new SseTerminationRegistry(this::safelyLog);
	@NonNull
	private final AtomicInteger activeConnectionCount;
	@NonNull
	private final ConcurrentLruMap<@NonNull ResourcePath, @NonNull DefaultSseBroadcaster> idleBroadcastersByResourcePath;
	@NonNull
	private final ReentrantLock lock;
	@NonNull
	private final Supplier<@NonNull ExecutorService> requestHandlerExecutorServiceSupplier;
	@NonNull
	private final Supplier<@NonNull ExecutorService> requestReaderExecutorServiceSupplier;
	@NonNull
	private final Supplier<@NonNull ExecutorService> connectionExecutorServiceSupplier;
	@NonNull
	private final BuiltInTransportLifecycleAdapter lifecycleAdapter;
	@NonNull
	private final Integer concurrentConnectionLimit;
	@NonNull
	private final Integer connectionQueueCapacity;
	@NonNull
	private final Integer streamingLifecycleCapacity;
	@NonNull
	private final AtomicBoolean stopPoisonPill;
	@Nullable
	private volatile ExecutorService requestHandlerExecutorService;
	@Nullable
	private volatile Supplier<@NonNull Optional<AdmissionFence.@NonNull Admission>> outerRequestAdmissionSupplier;
	@Nullable
	private volatile TimeoutScheduler requestHandlerTimeoutScheduler;
	@Nullable
	private volatile ExecutorService requestReaderExecutorService;
	@Nullable
	private volatile ExecutorService connectionExecutorService;
	private final @NonNull Object handshakeTimeoutDeliveryMonitor = new Object();
	// Guarded by handshakeTimeoutDeliveryMonitor. Separates deadline delivery
	// submissions from write deadlines, which must remain live until writers exit.
	private boolean handshakeTimeoutDeliveryClosed;
	private final @NonNull Object headerPhaseMonitor = new Object();
	// Guarded by headerPhaseMonitor. Admission and service retirement share this
	// fence so quiesce can close unparsed sockets without racing parsed admission.
	private int activeHeaderPhases;
	@Nullable
	private volatile StreamLifecycleCoordinator streamLifecycleCoordinator;
	@NonNull
	private volatile Boolean started;
	@NonNull
	private volatile Boolean stopping = false;
	@NonNull
	private volatile LifecyclePolicy lifecyclePolicy = LifecyclePolicy.defaultInstance();
	@Nullable
	private volatile Thread eventLoopThread;
	@Nullable
	private volatile ServerSocketChannel serverSocketChannel;
	@Nullable
	private volatile InetSocketAddress boundAddress;
	@NonNull
	private final AtomicLong lifecycleGeneration = new AtomicLong();
	// Tracks back-to-back accept() failures so the loop escalates backoff and coalesces logging
	// instead of storming. Touched on the sse-event-loop thread; AtomicLong for safe publication on restart.
	private final @NonNull AtomicLong consecutiveAcceptFailures = new AtomicLong();
	private final @NonNull AtomicLong consecutivePendingHandshakeRejections = new AtomicLong();
	// Does not need to be concurrent because it's calculated just once at initialization time and is never modified after
	@NonNull
	private volatile Map<@NonNull ResourcePathDeclaration, @NonNull ResourceMethod> resourceMethodsByResourcePathDeclaration;
	@Nullable
	private RequestHandler requestHandler;
	@NonNull
	private volatile LifecycleObserver lifecycleObserver = LifecycleObserver.defaultInstance();
	private volatile @NonNull List<@NonNull LifecycleObserver> lifecycleObservers = List.of(this.lifecycleObserver);
	@Nullable
	private MetricsCollector metricsCollector;
	@Nullable
	private ResponseMarshaler responseMarshaler;
	@Nullable
	private IdGenerator<?> idGenerator;

	@ThreadSafe
	private static class DefaultSseBroadcaster implements SseBroadcaster {
		@NonNull
		private final ResourceMethod resourceMethod;
		@NonNull
		private final ResourcePath resourcePath;
		@Nullable
		private final MetricsCollector metricsCollector;
		@NonNull
		private final BackpressureHandler backpressureHandler;
		@NonNull
		private final Consumer<@NonNull DefaultSseConnection> connectionUnregisteredListener;
		@NonNull
		private final Consumer<@NonNull LogEvent> logEventConsumer;
		// This must be threadsafe, e.g. via ConcurrentHashMap#newKeySet
		@NonNull
		private final Set<@NonNull DefaultSseConnection> sseConnections;

		public DefaultSseBroadcaster(@NonNull ResourceMethod resourceMethod,
																						 @NonNull ResourcePath resourcePath,
																						 @Nullable MetricsCollector metricsCollector,
																						 @NonNull BackpressureHandler backpressureHandler,
																						 @NonNull Consumer<@NonNull DefaultSseConnection> connectionUnregisteredListener,
																						 @NonNull Consumer<@NonNull LogEvent> logEventConsumer,
																						 int connectionSetInitialCapacity) {
			requireNonNull(resourceMethod);
			requireNonNull(resourcePath);
			requireNonNull(backpressureHandler);
			requireNonNull(connectionUnregisteredListener);
			requireNonNull(logEventConsumer);

			this.resourceMethod = resourceMethod;
			this.resourcePath = resourcePath;
			this.metricsCollector = metricsCollector;
			this.backpressureHandler = backpressureHandler;
			this.connectionUnregisteredListener = connectionUnregisteredListener;
			this.logEventConsumer = logEventConsumer;
			this.sseConnections = ConcurrentHashMap.newKeySet(Math.max(1, connectionSetInitialCapacity));
		}

		@NonNull
		public ResourceMethod getResourceMethod() {
			return this.resourceMethod;
		}

		@NonNull
		@Override
		public ResourcePath getResourcePath() {
			return this.resourcePath;
		}

		@NonNull
		@Override
		public Long getClientCount() {
			return (long) getSseConnections().size();
		}

		private void safelyCollectMetrics(@NonNull String message,
																			@NonNull Consumer<@NonNull MetricsCollector> metricsConsumer) {
			requireNonNull(message);
			requireNonNull(metricsConsumer);

			MetricsCollector collector = this.metricsCollector;

			if (collector == null)
				return;

			try {
				metricsConsumer.accept(collector);
			} catch (Throwable throwable) {
				this.logEventConsumer.accept(LogEvent.with(LogEventType.METRICS_COLLECTOR_FAILED, message)
						.throwable(throwable)
						.resourceMethod(getResourceMethod())
						.build());
			}
		}

		@Override
		public void broadcastEvent(@NonNull SseEvent sseEvent) {
			broadcast(preSerializeSseEvent(requireNonNull(sseEvent)), null);
		}

		@Override
		public void broadcastComment(@NonNull SseComment sseComment) {
			broadcast(preSerializeSseComment(requireNonNull(sseComment)), sseComment.getCommentType());
		}

		private void broadcast(DefaultSseConnection.@NonNull PreSerializedPayload payload,
				SseComment.@Nullable CommentType commentType) {
			BroadcastCounts counts = new BroadcastCounts();
			for (DefaultSseConnection connection : getSseConnections()) {
				if (connection.lifecycle.isOpen())
					enqueueForBroadcast(connection, payload, counts);
			}
			recordBroadcastOutcome(counts, commentType);
		}

		@Override
		public void broadcastEvents(@NonNull List<@NonNull SseEvent> sseEvents) {
			// Units are the outer loop, so a long list reaches each connection one unit at a time,
			// as consecutive broadcastEvent calls reach it one event at a time.
			SseEventUnits units = new SseEventUnits(List.copyOf(requireNonNull(sseEvents)));
			for (DefaultSseConnection.PreSerializedPayload[] unit = units.next(); unit != null; unit = units.next())
				broadcastUnit(getSseConnections(), unit);
		}

		@Override
		public void broadcastEvents(@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate,
				@NonNull List<@NonNull SseEvent> sseEvents) {
			requireNonNull(connectionPredicate);
			List<SseEvent> events = List.copyOf(requireNonNull(sseEvents));
			if (events.isEmpty())
				return;

			// The predicate is evaluated once for each connection, before anything is queued. A connection that
			// registers during this scan receives the whole list or none of it, and a later one none.
			List<DefaultSseConnection> selected = new ArrayList<>();
			for (DefaultSseConnection connection : getSseConnections()) {
				if (!connection.lifecycle.isOpen()) continue;
				try {
					if (connectionPredicate.test(connection.getSnapshot()))
						selected.add(connection);
				} catch (Throwable failure) {
					getLogEventConsumer().accept(LogEvent.with(LogEventType.SSE_SERVER_BROADCAST_GENERATION_FAILED,
							format("Failed to select a connection for broadcast on %s", getResourcePath()))
							.throwable(failure).build());
				}
			}

			// With nobody selected nothing is encoded, as for a single event.
			if (selected.isEmpty())
				return;

			SseEventUnits units = new SseEventUnits(events);
			for (DefaultSseConnection.PreSerializedPayload[] unit = units.next(); unit != null; unit = units.next())
				broadcastUnit(selected, unit);
		}

		private void broadcastUnit(@NonNull Iterable<@NonNull DefaultSseConnection> connections,
				DefaultSseConnection.@NonNull PreSerializedPayload @NonNull [] unit) {
			if (unit.length == 1) {
				BroadcastCounts counts = new BroadcastCounts();
				for (DefaultSseConnection connection : connections) {
					if (connection.lifecycle.isOpen())
						enqueueForBroadcast(connection, unit[0], counts);
				}
				recordBroadcastOutcome(counts, null);
				return;
			}

			DefaultSseConnection.PreSerializedGroup group = new DefaultSseConnection.PreSerializedGroup(unit);
			int enqueuedAsGroup = 0;
			List<DefaultSseConnection> refused = null;

			for (DefaultSseConnection connection : connections) {
				if (!connection.lifecycle.isOpen()) continue;
				EnqueueResult outcome;
				try {
					DefaultSseConnection.WriteQueueElement element =
							DefaultSseConnection.WriteQueueElement.withPreSerializedGroup(group, System.nanoTime());
					outcome = offerIfOpen(connection, element);
				} catch (SseReplayOverflowException overflow) {
					// A replay that has already overflowed is reported by the per-event path below.
					outcome = EnqueueResult.QUEUE_FULL;
				} catch (Throwable failure) {
					getLogEventConsumer().accept(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
							format("Failed to enqueue an SSE broadcast on %s", getResourcePath()))
							.throwable(failure).build());
					continue;
				}
				if (outcome == EnqueueResult.CLOSED) continue;
				if (outcome == EnqueueResult.ENQUEUED) {
					enqueuedAsGroup++;
					continue;
				}
				// The whole group does not fit this connection.
				if (refused == null)
					refused = new ArrayList<>();
				refused.add(connection);
			}

			// Each event is offered by itself to the connections that refused the group, and then reported.
			// On those connections the events that fit, the event that is dropped, the termination and the
			// order of the reports are those of separate broadcasts. The connections that took the group
			// already hold all of its events, and each event's totals count them.
			for (int i = 0; i < unit.length; i++) {
				BroadcastCounts counts = new BroadcastCounts();
				counts.enqueued = enqueuedAsGroup;
				if (refused != null) {
					for (DefaultSseConnection connection : refused) {
						if (connection.lifecycle.isOpen())
							enqueueForBroadcast(connection, unit[i], counts);
					}
				}
				recordBroadcastOutcome(counts, null);
			}
		}

		@Override
		public <T> void broadcastEventBy(
				@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
				@NonNull Function<? super @NonNull T, ? extends @NonNull SseEvent> eventProvider) {
			requireNonNull(eventProvider);
			broadcastBy(requireNonNull(keySelector), key -> preSerializeSseEvent(eventProvider.apply(key)), false);
		}

		@Override
		public <T> void broadcastCommentBy(
				@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
				@NonNull Function<? super @NonNull T, ? extends @NonNull SseComment> commentProvider) {
			requireNonNull(commentProvider);
			broadcastBy(requireNonNull(keySelector), key -> preSerializeSseComment(commentProvider.apply(key)), true);
		}

		private <T> void broadcastBy(
				@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
				@NonNull Function<@NonNull T, DefaultSseConnection.@NonNull PreSerializedPayload> provider, boolean comment) {
			Map<T, SseBroadcastPayload<DefaultSseConnection.PreSerializedPayload>> cache = new HashMap<>();
			BroadcastCounts events = new BroadcastCounts();
			EnumMap<SseComment.CommentType, BroadcastCounts> comments = new EnumMap<>(SseComment.CommentType.class);
			for (DefaultSseConnection connection : getSseConnections()) {
				if (!connection.lifecycle.isOpen()) continue;
				DefaultSseConnection.PreSerializedPayload payload;
				try {
					payload = SseBroadcastPayload.select(connection.getSnapshot(), keySelector, provider, cache);
				} catch (Throwable failure) {
					getLogEventConsumer().accept(LogEvent.with(LogEventType.SSE_SERVER_BROADCAST_GENERATION_FAILED,
							format("Failed to select a connection for broadcast on %s", getResourcePath()))
							.throwable(failure).build());
					continue;
				}
				if (payload == null) continue;
				SseComment sseComment = payload.getSseComment();
				BroadcastCounts counts = sseComment == null ? events :
						comments.computeIfAbsent(sseComment.getCommentType(), ignored -> new BroadcastCounts());
				enqueueForBroadcast(connection, payload, counts);
			}
			cache.values().forEach(generation -> logGenerationFailure(generation, comment));
			recordBroadcastOutcome(events, null);
			comments.forEach((type, counts) -> recordBroadcastOutcome(counts, type));
		}

		private static final class BroadcastCounts {
			private int enqueued;
			private int dropped;
		}

		private enum EnqueueResult { ENQUEUED, QUEUE_FULL, CLOSED }

		@NonNull
		private static EnqueueResult offerIfOpen(@NonNull DefaultSseConnection connection,
				DefaultSseConnection.@NonNull WriteQueueElement element) {
			return connection.lifecycle.runIfOpen(
					() -> connection.offer(element, true) ? EnqueueResult.ENQUEUED : EnqueueResult.QUEUE_FULL,
					EnqueueResult.CLOSED);
		}

		private void enqueueForBroadcast(@NonNull DefaultSseConnection connection,
				DefaultSseConnection.@NonNull PreSerializedPayload payload, @NonNull BroadcastCounts counts) {
			try {
				DefaultSseConnection.WriteQueueElement element =
						DefaultSseConnection.WriteQueueElement.withPreSerializedPayload(payload, System.nanoTime());
				EnqueueResult outcome = offerIfOpen(connection, element);
				switch (outcome) {
					case ENQUEUED -> counts.enqueued++;
					case QUEUE_FULL -> {
						counts.dropped++;
						handleFullQueue(connection, payload, connection.getPendingWriteCount(), null);
					}
					case CLOSED -> { /* No queue offer occurred. */ }
				}
			} catch (SseReplayOverflowException overflow) {
				counts.dropped++;
				handleFullQueue(connection, payload, connection.queueCapacity, overflow);
			} catch (Throwable failure) {
				getLogEventConsumer().accept(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
						format("Failed to enqueue an SSE broadcast on %s", getResourcePath()))
						.throwable(failure).build());
			}
		}

		private void handleFullQueue(@NonNull DefaultSseConnection connection,
				DefaultSseConnection.@NonNull PreSerializedPayload payload, int queueDepth, @Nullable Throwable cause) {
			connection.lifecycle.terminate(StreamTerminationReason.BACKPRESSURE, cause);
			if (payload.getSseEvent() != null) {
				recordDroppedEvent(connection, payload, queueDepth);
				getBackpressureHandler().onBackpressure(this, connection, "event");
			} else {
				recordDroppedComment(connection, payload, queueDepth);
				getBackpressureHandler().onBackpressure(this, connection, "comment");
			}
		}

		private void logGenerationFailure(@NonNull SseBroadcastPayload<?> generation, boolean comment) {
			generation.getFailure().ifPresent(failure -> getLogEventConsumer().accept(
					LogEvent.with(LogEventType.SSE_SERVER_BROADCAST_GENERATION_FAILED,
							format("Failed to generate %s for %d connections on %s",
									comment ? "Server-Sent Event comment" : "Server-Sent Event",
									generation.getFailedClientCount(), getResourcePath()))
							.throwable(failure).build()));
		}

		@NonNull
		public Boolean registerSseConnection(@Nullable DefaultSseConnection sseConnection) {
			if (sseConnection == null)
				return false;

			// Underlying set is threadsafe so this is OK
			return getSseConnections().add(sseConnection);
		}

		@NonNull
		public Boolean unregisterSseConnection(@Nullable DefaultSseConnection sseConnection,
																											 @NonNull Boolean sendPoisonPill) {
			requireNonNull(sendPoisonPill);

			if (sseConnection == null)
				return false;

			// Underlying set is threadsafe so this is OK
			boolean unregistered = getSseConnections().remove(sseConnection);

			if (unregistered)
				getConnectionUnregisteredListener().accept(sseConnection);

			// Send poison pill regardless of whether we were registered, if requested.
			// This handles the edge case where eviction happens before registration completes.
			if (sendPoisonPill)
				enqueuePoisonPill(this, sseConnection, getBackpressureHandler());

			return unregistered;
		}

		public void unregisterAllSseConnections(@NonNull Boolean sendPoisonPill) {
			requireNonNull(sendPoisonPill);

			// Snapshot list for consistency during unregister process
			for (DefaultSseConnection sseConnection : new ArrayList<>(getSseConnections()))
				unregisterSseConnection(sseConnection, sendPoisonPill);
		}

		private void recordBroadcastOutcome(@NonNull BroadcastCounts counts, SseComment.@Nullable CommentType commentType) {
			int enqueued = counts.enqueued;
			int dropped = counts.dropped;
			int attempted = enqueued + dropped;
			if (attempted == 0)
				return;

			ResourcePathDeclaration route = getResourceMethod().getResourcePathDeclaration();
			SseComment.CommentType commentTypeSnapshot = commentType;

			if (commentTypeSnapshot == null) {
				safelyCollectMetrics(
						"An exception occurred while invoking MetricsCollector::didBroadcastSseEvent",
						(metricsCollector) -> metricsCollector.didBroadcastSseEvent(route, attempted, enqueued, dropped));
			} else {
				safelyCollectMetrics(
						"An exception occurred while invoking MetricsCollector::didBroadcastSseComment",
						(metricsCollector) -> metricsCollector.didBroadcastSseComment(route, commentTypeSnapshot, attempted, enqueued, dropped));
			}
		}

		private void recordDroppedEvent(@NonNull DefaultSseConnection connection,
																		DefaultSseConnection.@NonNull PreSerializedPayload preSerializedPayload,
																		@Nullable Integer queueDepth) {
			requireNonNull(connection);
			requireNonNull(preSerializedPayload);

			SseConnection connectionSnapshot = connection.getSnapshot();
			SseEvent sseEvent = preSerializedPayload.getSseEvent();
			if (sseEvent == null)
				throw new IllegalStateException("Server-Sent Event payload missing");

			Integer payloadBytes = preSerializedPayload.getPayloadBytes().length;
			Integer queueDepthSnapshot = queueDepth;

			safelyCollectMetrics(
					"An exception occurred while invoking MetricsCollector::didDropSseEvent",
					(metricsCollector) -> metricsCollector.didDropSseEvent(
							connectionSnapshot,
							sseEvent,
							SseEventDropReason.QUEUE_FULL,
							payloadBytes,
							queueDepthSnapshot));
		}

		private void recordDroppedComment(@NonNull DefaultSseConnection connection,
																			DefaultSseConnection.@NonNull PreSerializedPayload preSerializedPayload,
																			@Nullable Integer queueDepth) {
			requireNonNull(connection);
			requireNonNull(preSerializedPayload);

			SseConnection connectionSnapshot = connection.getSnapshot();
			SseComment sseComment = preSerializedPayload.getSseComment();
			if (sseComment == null)
				throw new IllegalStateException("Server-Sent Event comment payload missing");

			Integer payloadBytes = preSerializedPayload.getPayloadBytes().length;
			Integer queueDepthSnapshot = queueDepth;

			safelyCollectMetrics(
					"An exception occurred while invoking MetricsCollector::didDropSseComment",
					(metricsCollector) -> metricsCollector.didDropSseComment(
							connectionSnapshot,
							sseComment,
							SseEventDropReason.QUEUE_FULL,
							payloadBytes,
							queueDepthSnapshot));
		}

		@NonNull
		private BackpressureHandler getBackpressureHandler() {
			return this.backpressureHandler;
		}

		@NonNull
		private Set<@NonNull DefaultSseConnection> getSseConnections() {
			return this.sseConnections;
		}

		@NonNull
		private Consumer<@NonNull DefaultSseConnection> getConnectionUnregisteredListener() {
			return this.connectionUnregisteredListener;
		}

		@NonNull
		private Consumer<@NonNull LogEvent> getLogEventConsumer() {
			return this.logEventConsumer;
		}
	}

	/**
	 * Instead of returning an actual DefaultSseBroadcaster instance to client code, we return this lightweight object that:
	 * <ul>
	 * <li>stores only ResourcePath (and optionally ResourceMethod)</li>
	 * <li>looks up the current broadcaster in broadcastersByResourcePath on every call</li>
	 * <li>no-ops if no broadcaster exists (i.e. no clients currently connected)</li>
	 * </ul>
	 * <p>
	 * This makes retained broadcaster handles safe for this server's lifetime,
	 * while keeping idle eviction working as expected.
	 */
	@ThreadSafe
	private final class StableBroadcasterHandle implements SseBroadcaster {
		@NonNull
		private final ResourcePath resourcePath;

		private StableBroadcasterHandle(@NonNull ResourcePath resourcePath) {
			this.resourcePath = requireNonNull(resourcePath);
		}

		@Override
		@NonNull
		public ResourcePath getResourcePath() {
			return this.resourcePath;
		}

		@Override
		@NonNull
		public Long getClientCount() {
			DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
			return b != null ? b.getClientCount() : 0L;
		}

		@Override
		public void broadcastEvent(@NonNull SseEvent sseEvent) {
			requireNonNull(sseEvent);
			DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
			if (b != null) b.broadcastEvent(sseEvent);
		}

		@Override
		public void broadcastEvents(@NonNull List<@NonNull SseEvent> sseEvents) {
			List<SseEvent> events = List.copyOf(requireNonNull(sseEvents));
			// Separate calls look the broadcaster up for each event. Here it is looked up for each unit, so a
			// long list follows an audience that leaves and returns during the call. While there is no
			// audience, events are passed over one at a time and not encoded, as a separate call does nothing.
			SseEventUnits units = new SseEventUnits(events);
			while (true) {
				DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
				if (b == null) {
					if (!units.skip())
						return;
					continue;
				}
				DefaultSseConnection.PreSerializedPayload[] unit = units.next();
				if (unit == null)
					return;
				b.broadcastUnit(b.getSseConnections(), unit);
			}
		}

		@Override
		public void broadcastEvents(@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate,
				@NonNull List<@NonNull SseEvent> sseEvents) {
			requireNonNull(connectionPredicate);
			List<SseEvent> events = List.copyOf(requireNonNull(sseEvents));
			DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
			if (b != null) b.broadcastEvents(connectionPredicate, events);
		}

		@Override
		public void broadcastComment(@NonNull SseComment sseComment) {
			requireNonNull(sseComment);
			DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
			if (b != null) b.broadcastComment(sseComment);
		}

		@Override
		public <T> void broadcastEventBy(
				@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
				@NonNull Function<? super @NonNull T, ? extends @NonNull SseEvent> eventProvider) {
			requireNonNull(keySelector);
			requireNonNull(eventProvider);
			DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
			if (b != null) b.broadcastEventBy(keySelector, eventProvider);
		}

		@Override
		public <T> void broadcastCommentBy(
				@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
				@NonNull Function<? super @NonNull T, ? extends @NonNull SseComment> commentProvider) {
			requireNonNull(keySelector);
			requireNonNull(commentProvider);
			DefaultSseBroadcaster b = getBroadcastersByResourcePath().get(resourcePath);
			if (b != null) b.broadcastCommentBy(keySelector, commentProvider);
		}
	}

	DefaultSseServer(@NonNull Builder builder) {
		requireNonNull(builder);

		this.stopPoisonPill = new AtomicBoolean(false);
		this.started = false;
		this.stopping = false;
		this.lock = new ReentrantLock();
		this.port = builder.port;
		this.host = builder.host != null ? builder.host : DEFAULT_HOST;
		this.maximumRequestSizeInBytes = builder.maximumRequestSizeInBytes != null ? builder.maximumRequestSizeInBytes : DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES;
		this.maximumHeaderCount = builder.maximumHeaderCount != null ? builder.maximumHeaderCount : DEFAULT_MAXIMUM_HEADER_COUNT;
		this.maximumHeadersSizeInBytes = builder.maximumHeadersSizeInBytes != null ? builder.maximumHeadersSizeInBytes : DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES;
		this.maximumRequestTargetLengthInBytes = builder.maximumRequestTargetLengthInBytes != null ? builder.maximumRequestTargetLengthInBytes : DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES;
		this.requestReadBufferSizeInBytes = builder.requestReadBufferSizeInBytes != null ? builder.requestReadBufferSizeInBytes : DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES;
		this.verifyConnectionOnceEstablished = builder.verifyConnectionOnceEstablished != null ? builder.verifyConnectionOnceEstablished : DEFAULT_VERIFY_CONNECTION_ONCE_ESTABLISHED;
		this.idGenerator = builder.idGenerator != null ? builder.idGenerator : IdGenerator.defaultInstance();
		this.requestHeaderTimeout = builder.requestHeaderTimeout != null ? builder.requestHeaderTimeout : DEFAULT_REQUEST_HEADER_TIMEOUT;
		this.requestHandlerTimeout = builder.requestHandlerTimeout != null ? builder.requestHandlerTimeout : DEFAULT_REQUEST_HANDLER_TIMEOUT;
		int defaultRequestHandlerConcurrency = Math.max(1, Runtime.getRuntime().availableProcessors() * DEFAULT_VIRTUAL_REQUEST_HANDLER_CONCURRENCY_MULTIPLIER);
		this.requestHandlerConcurrency = builder.requestHandlerConcurrency != null ? builder.requestHandlerConcurrency : defaultRequestHandlerConcurrency;
		this.requestHandlerQueueCapacity = builder.requestHandlerQueueCapacity != null
				? builder.requestHandlerQueueCapacity
				: Math.max(1, this.requestHandlerConcurrency * DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY_MULTIPLIER);
		this.writeTimeout = builder.writeTimeout != null ? builder.writeTimeout : DEFAULT_WRITE_TIMEOUT;
		this.heartbeatInterval = builder.heartbeatInterval != null ? builder.heartbeatInterval : DEFAULT_HEARTBEAT_INTERVAL;
		this.streamingLifecycleCapacity = builder.streamingLifecycleCapacity != null
				? builder.streamingLifecycleCapacity : DEFAULT_STREAMING_LIFECYCLE_CAPACITY;
		this.resourceMethodsByResourcePathDeclaration = Map.of(); // Temporary to remain non-null; will be overridden by Soklet via #initialize

		if (this.port < 0 || this.port > 65_535)
			throw new IllegalArgumentException("Port must be between 0 and 65535");

		if (this.maximumRequestSizeInBytes <= 0)
			throw new IllegalArgumentException("Maximum request size must be > 0");

		if (this.maximumHeaderCount <= 0)
			throw new IllegalArgumentException("Maximum header count must be > 0");

		if (this.maximumHeadersSizeInBytes <= 0)
			throw new IllegalArgumentException("Maximum headers size must be > 0");

		if (this.maximumRequestTargetLengthInBytes <= 0)
			throw new IllegalArgumentException("Maximum request target length must be > 0");

		if (this.requestReadBufferSizeInBytes <= 0)
			throw new IllegalArgumentException("Request read buffer size must be > 0");

		if (this.requestHeaderTimeout.isNegative() || this.requestHeaderTimeout.isZero())
			throw new IllegalArgumentException("Request header timeout must be > 0");

		if (this.requestHandlerTimeout.isNegative() || this.requestHandlerTimeout.isZero())
			throw new IllegalArgumentException("Request handler timeout must be > 0");

		if (this.requestHandlerConcurrency < 1)
			throw new IllegalArgumentException("Request handler concurrency must be > 0");

		if (this.requestHandlerQueueCapacity < 1)
			throw new IllegalArgumentException("Request handler queue capacity must be > 0");

		if (this.writeTimeout.isNegative())
			throw new IllegalArgumentException("Write timeout must be >= 0");

		try {
			// Validate the writer's millisecond conversion before accepting any connections.
			if (this.heartbeatInterval.toMillis() < 1)
				throw new IllegalArgumentException("Heartbeat interval must be at least 1 millisecond");
		} catch (ArithmeticException overflow) {
			throw new IllegalArgumentException("Heartbeat interval must be representable in milliseconds", overflow);
		}

		if (this.streamingLifecycleCapacity < 1 || this.streamingLifecycleCapacity > Integer.MAX_VALUE / 2)
			throw new IllegalArgumentException("Streaming lifecycle capacity must be between 1 and Integer.MAX_VALUE / 2");

		int broadcasterInitialCapacity = builder.broadcasterCacheCapacity != null
				? builder.broadcasterCacheCapacity
				: DEFAULT_BROADCASTER_CACHE_CAPACITY;

		if (broadcasterInitialCapacity < 1)
			throw new IllegalArgumentException("The value for broadcasterCacheCapacity must be > 0");
		if (builder.resourcePathCacheCapacity != null && builder.resourcePathCacheCapacity < 1)
			throw new IllegalArgumentException("The value for resourcePathCacheCapacity must be > 0");

		// Important: broadcaster registry must not evict live broadcasters, or active clients can become orphaned.
		// We rely on maybeCleanupBroadcaster(...) to remove empty broadcasters safely.
		this.broadcastersByResourcePath = new ConcurrentHashMap<>(broadcasterInitialCapacity);

		this.resourcePathDeclarationsByResourcePathCache = new ConcurrentLruMap<>(builder.resourcePathCacheCapacity != null ? builder.resourcePathCacheCapacity : DEFAULT_RESOURCE_PATH_CACHE_CAPACITY, (resourcePath, broadcaster) -> { /* nothing to do for now */});

		int idleBroadcasterCacheCapacity = builder.broadcasterCacheCapacity != null
				? builder.broadcasterCacheCapacity
				: DEFAULT_BROADCASTER_CACHE_CAPACITY;

		// LRU of *idle* (zero-connection) broadcasters.
		// When an idle broadcaster is evicted here, we attempt to remove it from the main registry,
		// but only if it is still mapped and still idle. This avoids orphaning active connections.
		this.idleBroadcastersByResourcePath = new ConcurrentLruMap<>(idleBroadcasterCacheCapacity, (resourcePath, broadcaster) -> {
			try {
				this.broadcastersByResourcePath.computeIfPresent(resourcePath, (rp, existing) -> {
					if (sameInstance(existing, broadcaster) && existing.getSseConnections().isEmpty())
						return null; // remove from main registry -> eligible for GC
					return existing;
				});
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
								"Failed to evict idle SSE broadcaster")
						.throwable(t)
						.build());
			}
		});

		this.requestHandlerExecutorServiceSupplier = builder.requestHandlerExecutorServiceSupplier != null ? builder.requestHandlerExecutorServiceSupplier : () -> {
			String threadNamePrefix = "sse-request-handler-";
			int threadPoolSize = getRequestHandlerConcurrency();
			int queueCapacity = getRequestHandlerQueueCapacity();

			ThreadFactory threadFactory = Utilities.createVirtualThreadFactory(threadNamePrefix, (Thread thread, Throwable throwable) -> {
				try {
					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unexpected exception occurred during server Server-Sent Event processing")
							.throwable(throwable)
							.build());
				} catch (Throwable loggingThrowable) {
					// No safe fallback sink is available from an uncaught exception handler.
				}
			});

			return new RequestHandlerPool(threadPoolSize, queueCapacity, threadFactory);
		};

		this.requestReaderExecutorServiceSupplier = () ->
				Utilities.createVirtualThreadsNewThreadPerTaskExecutor("sse-request-reader-", (Thread thread, Throwable throwable) -> {
			try {
				safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
						"Unexpected exception occurred during Server-Sent Event request reading")
						.throwable(throwable).build());
			} catch (Throwable loggingThrowable) {
				// No safe fallback sink is available from an uncaught exception handler.
			}
		});

		this.connectionExecutorServiceSupplier = () ->
				Utilities.createVirtualThreadsNewThreadPerTaskExecutor("sse-connection-", (Thread thread, Throwable throwable) -> {
					try {
						safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
										"Unexpected exception occurred during Server-Sent Event connection processing")
								.throwable(throwable)
								.build());
					} catch (Throwable loggingThrowable) {
						// No safe fallback sink is available from an uncaught exception handler.
					}
				});

		this.concurrentConnectionLimit = builder.concurrentConnectionLimit != null ? builder.concurrentConnectionLimit : DEFAULT_CONCURRENT_CONNECTION_LIMIT;

		if (this.concurrentConnectionLimit < 0)
			throw new IllegalArgumentException("The value for concurrentConnectionLimit must be >= 0 (0 disables the cap)");

		this.connectionQueueCapacity = builder.connectionQueueCapacity != null ? builder.connectionQueueCapacity : DEFAULT_CONNECTION_QUEUE_CAPACITY;

		if (this.connectionQueueCapacity < 1)
			throw new IllegalArgumentException("The value for connectionQueueCapacity must be > 0");

		// A limit is an admission bound, not an eager allocation request.
		this.globalConnections = new ConcurrentHashMap<>(Math.min(8192,
				getConcurrentConnectionLimit() > 0 ? getConcurrentConnectionLimit() : DEFAULT_CONCURRENT_CONNECTION_LIMIT));
		this.activeHandshakes = new ConcurrentHashMap<>();
		this.activeConnectionCount = new AtomicInteger(0);
		this.lifecycleAdapter = new BuiltInTransportLifecycleAdapter(
				InternalLifecycleComponentType.SSE, new SseLifecycleOperations(),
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
			@NonNull SseTransportAttachmentContext attachmentContext,
			@NonNull StartupContext startupContext) {
		requireNonNull(startupContext);
		SseTransportAttachmentContext exactContext = requireNonNull(
				attachmentContext);
		initialize(exactContext.getSokletConfig(),
				exactContext.getAdmissionFencedRequestHandler());
		this.outerRequestAdmissionSupplier = exactContext.builtInDispatchAdmissionSupplier();
		return getLifecycleAdapter().delegatedRuntime(
				exactContext.getTransportTerminationSignal(), exactContext.executionOwnerToken(),
				DefaultSseServer.this::start);
	}

	public void initialize(@NonNull SokletConfig sokletConfig,
												 @NonNull RequestHandler requestHandler) {
		requireNonNull(sokletConfig);
		requireNonNull(requestHandler);

		this.lifecycleObserver = sokletConfig.getAggregateLifecycleObserver();
		this.lifecycleObservers = sokletConfig.getLifecycleObservers();
		this.lifecyclePolicy = sokletConfig.getLifecyclePolicy();
		this.metricsCollector = sokletConfig.getMetricsCollector();
		this.responseMarshaler = sokletConfig.getResponseMarshaler();
		this.requestHandler = requestHandler;
		this.outerRequestAdmissionSupplier = null;

		// Pick out all the @SseEventSource resource methods and store off keyed on resource path for ease of lookup.
		// This is computed just once here and will never change.
		// Fail fast if there are duplicates for the same declaration.
		this.resourceMethodsByResourcePathDeclaration =
				sokletConfig.getResourceMethodResolver().getResourceMethods().stream()
						.filter(ResourceMethod::isSseEventSource)
						.collect(Collectors.toMap(
								ResourceMethod::getResourcePathDeclaration,
								Function.identity(),
								(resourceMethod1, resourceMethod2) -> {
									throw new IllegalStateException(format("Multiple @%s methods mapped to the same resource path: %s",
											SseEventSource.class.getSimpleName(), resourceMethod1.getResourcePathDeclaration()));
								}
						));
	}

	public void start() {
		BuiltInTransportLifecycleAdapter.Generation adapterGeneration = null;
		getLock().lock();

		try {
			if (getLifecycleAdapter().shutdownInProgress())
				throw new IllegalStateException(
						"Cannot start SSE server while shutdown is in progress");
			if (isStarted())
				return;

			// Should never happen, this would already be set by the Soklet instance
			if (getRequestHandler().isEmpty())
				throw new IllegalStateException(format("No %s was registered for %s", RequestHandler.class, getClass()));

			adapterGeneration = getLifecycleAdapter().beginStart();
			BuiltInTransportLifecycleAdapter.Generation startedAdapterGeneration = adapterGeneration;

			ServerSocketChannel serverSocketChannel = ServerSocketChannel.open();
			this.serverSocketChannel = serverSocketChannel;

			serverSocketChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
			serverSocketChannel.bind(new InetSocketAddress(getHost(), getPort()));
			InetSocketAddress address = (InetSocketAddress) serverSocketChannel.getLocalAddress();

			this.requestHandlerExecutorService = getRequestHandlerExecutorServiceSupplier().get();
			this.requestHandlerTimeoutScheduler = new TimeoutScheduler(runnable -> {
				Thread thread = HelperThreads.platform(runnable, "sse-request-handler-timeout");
				thread.setDaemon(true);
				return thread;
			}, getRequestHandlerConcurrency(), getLifecycleAdapter()::runCallback);
			this.requestReaderExecutorService = getRequestReaderExecutorServiceSupplier().get();
			this.connectionExecutorService = getConnectionExecutorServiceSupplier().get();
			synchronized (this.handshakeTimeoutDeliveryMonitor) {
				this.handshakeTimeoutDeliveryClosed = false;
			}
			this.streamLifecycleCoordinator = StreamLifecycleCoordinator.withCallbackExecution(
					getStreamingLifecycleCapacity(), STREAMING_COORDINATOR_CALLBACK_CONCURRENCY,
					STREAMING_COORDINATOR_CLEANUP_GRACE, failure -> safelyLog(LogEvent.with(
							LogEventType.SSE_SERVER_INTERNAL_ERROR, "SSE lifecycle cleanup failed")
							.throwable(failure).build()), getLifecycleAdapter()::runCallback);
			this.stopping = false;
			getStopPoisonPill().set(false);
			getGlobalConnections().clear();
			this.activeHandshakes.clear();
			getBroadcastersByResourcePath().clear();
			getIdleBroadcastersByResourcePath().clear();
			getResourcePathDeclarationsByResourcePathCache().clear();
			this.activeConnectionCount.set(0);
			this.consecutiveAcceptFailures.set(0);
			this.consecutivePendingHandshakeRejections.set(0);
			this.lifecycleGeneration.incrementAndGet();
			this.started = true; // set before thread starts to avoid early exit races
			this.eventLoopThread = HelperThreads.platform(() -> startInternal(
					startedAdapterGeneration), "sse-event-loop");
			this.eventLoopThread.setDaemon(false);
			this.eventLoopThread.start();
			this.boundAddress = address;
			getLifecycleAdapter().markReady(startedAdapterGeneration);
		} catch (RuntimeException e) {
			if (adapterGeneration != null)
				getLifecycleAdapter().failedStart(adapterGeneration, e, false);
			throw e;
		} catch (IOException e) {
			if (adapterGeneration != null)
				getLifecycleAdapter().failedStart(adapterGeneration, e, false);
			if (e instanceof BindException)
				throw new IllegalStateException(format("Soklet was unable to start the SSE server - port %d is already in use.", getPort()), e);
			throw new IllegalStateException("Unable to start SSE server", e);
		} catch (Error error) {
			if (adapterGeneration != null) {
				try {
					getLifecycleAdapter().failedStart(adapterGeneration, error, false);
				} catch (Throwable cleanupFailure) {
					if (!sameInstance(cleanupFailure, error))
						error.addSuppressed(cleanupFailure);
				}
			}
			throw error;
		} finally {
			getLock().unlock();
		}
	}

	@SuppressWarnings("ReferenceEquality")
	private static DefaultSseConnection.@NonNull PreSerializedPayload preSerializeSseEvent(@NonNull SseEvent sseEvent) {
		requireNonNull(sseEvent);

		StringBuilder stringBuilder = new StringBuilder(DEFAULT_SSE_BUILDER_CAPACITY);
		String formatted = formatSseEventForResponse(sseEvent, stringBuilder);
		// formatSseEventForResponse returns this shared sentinel for heartbeat events.
		byte[] payloadBytes = formatted == HEARTBEAT_COMMENT_PAYLOAD
				? HEARTBEAT_COMMENT_PAYLOAD_BYTES
				: formatted.getBytes(StandardCharsets.UTF_8);

		return new DefaultSseConnection.PreSerializedPayload(sseEvent, null, payloadBytes);
	}

	/**
	 * Splits a list of events into consecutive write units, encoding each event once and one unit at a time.
	 * A unit holds at most {@link #EVENT_GROUP_MAXIMUM_FRAMES} frames and {@link #EVENT_GROUP_MAXIMUM_BYTES}
	 * bytes; an event larger than the byte limit is a unit by itself.
	 */
	@NotThreadSafe
	private static final class SseEventUnits {
		private final @NonNull List<@NonNull SseEvent> sseEvents;
		private int nextIndex;
		// The encoded event that did not fit the previous unit and starts the next one.
		private DefaultSseConnection.@Nullable PreSerializedPayload carried;

		private SseEventUnits(@NonNull List<@NonNull SseEvent> sseEvents) {
			this.sseEvents = requireNonNull(sseEvents);
		}

		/** @return the next unit, or {@code null} after the last one */
		private DefaultSseConnection.@NonNull PreSerializedPayload @Nullable [] next() {
			List<DefaultSseConnection.PreSerializedPayload> unit = new ArrayList<>(EVENT_GROUP_MAXIMUM_FRAMES);
			int unitBytes = 0;

			while (true) {
				DefaultSseConnection.PreSerializedPayload payload = this.carried;
				this.carried = null;
				if (payload == null) {
					if (this.nextIndex == this.sseEvents.size())
						break;
					payload = preSerializeSseEvent(this.sseEvents.get(this.nextIndex++));
				}

				int payloadBytes = payload.getPayloadBytes().length;
				if (!unit.isEmpty() && (unit.size() == EVENT_GROUP_MAXIMUM_FRAMES
						|| payloadBytes > EVENT_GROUP_MAXIMUM_BYTES - unitBytes)) {
					this.carried = payload;
					break;
				}

				unit.add(payload);
				unitBytes += payloadBytes;
			}

			return unit.isEmpty() ? null : unit.toArray(new DefaultSseConnection.PreSerializedPayload[0]);
		}

		/**
		 * Passes over the next event without encoding it.
		 *
		 * @return {@code false} if no event was left
		 */
		private boolean skip() {
			if (this.carried != null) {
				this.carried = null;
				return true;
			}
			if (this.nextIndex == this.sseEvents.size())
				return false;
			this.nextIndex++;
			return true;
		}
	}

	private static DefaultSseConnection.@NonNull PreSerializedPayload preSerializeSseComment(@NonNull SseComment sseComment) {
		requireNonNull(sseComment);

		if (sseComment.getCommentType() == SseComment.CommentType.HEARTBEAT)
			return HEARTBEAT_PRE_SERIALIZED_COMMENT;

		String commentValue = sseComment.getComment()
				.orElseThrow(() -> new IllegalStateException("Server-Sent Event comment payload missing"));
		byte[] payloadBytes = formatCommentForResponse(commentValue).getBytes(StandardCharsets.UTF_8);

		return new DefaultSseConnection.PreSerializedPayload(null, sseComment, payloadBytes);
	}

	private static boolean isRemoteClose(@Nullable Throwable throwable) {
		if (throwable == null)
			return false;

		Throwable current = throwable;

		for (int depth = 0; current != null && depth < 64; depth++) {
			if (current instanceof SseSocketIoException) return true;
			current = current.getCause();
		}

		return false;
	}

	private static final class SseSocketIoException extends IOException {
		private static final long serialVersionUID = 1L;
		private SseSocketIoException(@NonNull IOException cause) { super("The SSE connection could not complete socket IO", cause); }
	}

	private static final class HandshakeWriterStoppedException extends IOException {
		private static final long serialVersionUID = 1L;
		private HandshakeWriterStoppedException(@NonNull IOException cause) {
			super("The SSE handshake writer stopped before response delivery", cause);
		}
	}

	private static int readSocket(@NonNull SocketChannel channel, @NonNull ByteBuffer buffer) throws IOException {
		try { return channel.read(buffer); }
		catch (IOException failure) { throw new SseSocketIoException(failure); }
	}

	private static void writeFully(@NonNull SocketChannel channel, @NonNull ByteBuffer buffer) throws IOException {
		try {
			while (buffer.hasRemaining())
				channel.write(buffer);
		} catch (IOException failure) {
			throw new SseSocketIoException(failure);
		}
	}

	/**
	 * Writes a whole event group, as {@link #writeFully(SocketChannel, ByteBuffer)} does. Each time the socket
	 * has accepted a complete frame, the frame after it stops counting as a pending write.
	 */
	private static void writeGroupFully(@NonNull SocketChannel channel, @NonNull ByteBuffer buffer,
			@NonNull DefaultSseConnection connection, DefaultSseConnection.@NonNull PreSerializedGroup group,
			int @NonNull [] pendingEventsHeld) throws IOException {
		int eventCount = group.getEventCount();
		try {
			while (buffer.hasRemaining()) {
				channel.write(buffer);
				int accepted = buffer.position();
				int taken = 0;
				// Frames held are the last pendingEventsHeld[0] of the group; the first of them is the next to take.
				while (taken < pendingEventsHeld[0]
						&& group.getFrameEndOffset(eventCount - 1 - pendingEventsHeld[0] + taken) <= accepted)
					taken++;
				if (taken > 0) {
					pendingEventsHeld[0] -= taken;
					connection.releaseGroupSurplus(taken);
				}
			}
		} catch (IOException failure) {
			throw new SseSocketIoException(failure);
		}
	}

	private static @Nullable Throwable socketFailureCause(@Nullable Throwable failure) {
		return failure instanceof SseSocketIoException || failure instanceof HandshakeWriterStoppedException
				? requireNonNull(failure.getCause()) : failure;
	}

	private static boolean peerClosedAfterSocketSetupFailure(@NonNull SocketChannel channel) {
		try {
			// An option failure alone is not evidence of a peer disconnect. Probe
			// only that failure path, without blocking the sole accept-loop thread.
			channel.configureBlocking(false);
		} catch (IOException | RuntimeException failure) {
			return false;
		}
		try {
			// BSD may report buffered request bytes before exposing a reset. The
			// failed setup already owns closure. At most sixteen nonblocking reads
			// discard at most 64 KiB; the EOF/reset read also consumes an attempt.
			// A zero read or exhausted attempt budget leaves the original setup
			// failure diagnostic, without waiting for data or draining indefinitely.
			ByteBuffer discard = ByteBuffer.allocate(4096);
			for (int attempt = 0; attempt < 16; attempt++) {
				discard.clear();
				int read = readSocket(channel, discard);
				if (read < 0) return true;
				if (read == 0) return false;
			}
			return false;
		} catch (SseSocketIoException peerFailure) {
			return true;
		} catch (IOException | RuntimeException failure) {
			return false;
		}
	}


	@NonNull
	private static Boolean enqueuePoisonPill(@NonNull DefaultSseBroadcaster owner,
																					 @NonNull DefaultSseConnection connection,
																					 @NonNull BackpressureHandler handler) {
		requireNonNull(owner);
		requireNonNull(connection);
		requireNonNull(handler);

		BlockingQueue<DefaultSseConnection.WriteQueueElement> writeQueue = connection.getWriteQueue();

		if (writeQueue.offer(DefaultSseConnection.WriteQueueElement.poisonPill()))
			return true;

		handler.onBackpressure(owner, connection, "poison-pill");
		return false;
	}

	protected void startInternal() {
		BuiltInTransportLifecycleAdapter.Generation adapterGeneration =
				getLifecycleAdapter().generation().orElse(null);
		if (adapterGeneration != null)
			startInternal(adapterGeneration);
	}

	private void startInternal(
			BuiltInTransportLifecycleAdapter.@NonNull Generation adapterGeneration) {
		if (!isStarted() || isStopping())
			return;

		ServerSocketChannel serverSocketChannel = this.serverSocketChannel;

		if (serverSocketChannel == null)
			return;

		Throwable unexpectedTermination = null;

		try {
			ExecutorService executorService = getRequestHandlerExecutorService().orElse(null);

			if (executorService == null || executorService.isShutdown() || isStopping())
				// We started while a stop was underway; exit quietly
				return;

			while (!getStopPoisonPill().get()) {
				try {
					SocketChannel clientSocketChannel = serverSocketChannel.accept();

					// accept() returned without throwing, so the accept path is healthy again
					noteAcceptRecovery();

					if (clientSocketChannel == null)
						continue;

					handleAcceptedSocketChannel(clientSocketChannel, executorService,
							adapterGeneration);
				} catch (IOException e) {
					if (getStopPoisonPill().get() || isStopping())
						break;

					if (!serverSocketChannel.isOpen()) {
						unexpectedTermination = e;
						break;
					}

					handleAcceptLoopIOException(e);
				} catch (RuntimeException e) {
					handleAcceptLoopRuntimeException(e);
				} catch (Throwable t) {
					if (getStopPoisonPill().get() || isStopping())
						break;

					unexpectedTermination = t;
					break;
				}
			}
		} catch (Throwable failure) {
			// Failures raised while handling an accept error are outside the loop's
			// sibling catch clauses, and must still reach lifecycle supervision.
			if (!getStopPoisonPill().get() && !isStopping())
				unexpectedTermination = failure;
		} finally {
			// The failed loop may close only the listener it captured for its own
			// generation.  It must not clear the retained reference or touch a
			// later generation's listener.
			try {
				serverSocketChannel.close();
			} catch (IOException ignored) {
				// Nothing to do
			}

			if (unexpectedTermination != null) {
				// Signal before logging/metrics and before coordinator-owned transport teardown.
				getLifecycleAdapter().signalUnexpectedFailure(adapterGeneration,
						unexpectedTermination);
				notifyDidFailToAcceptConnection(null,
						ConnectionRejectionReason.INTERNAL_ERROR, unexpectedTermination);
				safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
								"SSE event loop terminated unexpectedly")
						.throwable(unexpectedTermination)
						.build());
				recordTransportFailure(MetricsCollector.TransportFailureReason.EVENT_LOOP_TERMINATED,
						unexpectedTermination, "event_loop_terminate");
			}
		}
	}

	private void handleAcceptLoopIOException(@NonNull IOException e) {
		requireNonNull(e);

		long failures = this.consecutiveAcceptFailures.incrementAndGet();
		notifyDidFailToAcceptConnection(null, ConnectionRejectionReason.INTERNAL_ERROR, e);

		// Coalesce log volume during a sustained failure (e.g. file-descriptor exhaustion):
		// log the first failure and then only at exponentially-spaced milestones.
		if (AcceptLoopBackoff.shouldLogFailure(failures))
			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
					"SSE event loop encountered an IO error").throwable(e).build());

		recordTransportFailure(MetricsCollector.TransportFailureReason.ACCEPT_LOOP_ERROR, e, "accept_loop_error",
				AcceptLoopBackoff.shouldLogFailure(failures));
		backoffAfterAcceptFailure(failures);
	}

	private void handleAcceptLoopRuntimeException(@NonNull RuntimeException e) {
		requireNonNull(e);

		long failures = this.consecutiveAcceptFailures.incrementAndGet();
		notifyDidFailToAcceptConnection(null, ConnectionRejectionReason.INTERNAL_ERROR, e);

		// Coalesce log volume during a sustained failure:
		// log the first failure and then only at exponentially-spaced milestones.
		if (AcceptLoopBackoff.shouldLogFailure(failures))
			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
							"SSE event loop encountered an unexpected error")
					.throwable(e)
					.build());

		recordTransportFailure(MetricsCollector.TransportFailureReason.CONNECTION_SETUP_ERROR, e, "connection_setup_error",
				AcceptLoopBackoff.shouldLogFailure(failures));
		backoffAfterAcceptFailure(failures);
	}

	// Escalating backoff: a persistent accept() failure (e.g. EMFILE) would otherwise spin the
	// accept loop ~20x/sec. Double the delay per consecutive failure up to a 1s ceiling.
	private void backoffAfterAcceptFailure(long consecutiveFailures) {
		sleepBeforeAcceptRetry(AcceptLoopBackoff.backoffMillis(consecutiveFailures));
	}

	// Visible for testing.
	void sleepBeforeAcceptRetry(long millis) {
		boolean interrupted = AcceptLoopBackoff.sleepBeforeRetry(millis,
				() -> getStopPoisonPill().get() || isStopping());

		if (interrupted)
			getStopPoisonPill().set(true);
	}

	private void noteAcceptRecovery() {
		this.consecutiveAcceptFailures.set(0);
	}

	private void handleAcceptedSocketChannel(@NonNull SocketChannel clientSocketChannel,
																				 @NonNull ExecutorService executorService,
																				 BuiltInTransportLifecycleAdapter.@NonNull Generation adapterGeneration) {
		requireNonNull(clientSocketChannel);
		requireNonNull(executorService);
		requireNonNull(adapterGeneration);

		HandshakeContext handshakeContext = new HandshakeContext(adapterGeneration::clearHandlerTaskInterrupt);
		InetSocketAddress remoteAddress = null;
		boolean submitted = false;
		synchronized (this.headerPhaseMonitor) {
			if (this.stopping) {
				closeAcceptedSocketChannel(clientSocketChannel);
				return;
			}
			AdmissionFence.Admission builtInAdmission = getLifecycleAdapter()
					.tryAdmit(adapterGeneration).orElse(null);
			SseHandshakeAdmission admission = builtInAdmission == null ? null
					: SseHandshakeAdmission.acquire(builtInAdmission, this.outerRequestAdmissionSupplier, handshakeContext);
			if (admission == null) {
				closeAcceptedSocketChannel(clientSocketChannel);
				return;
			}
			SseHandshakeAdmission existingAdmission = this.activeHandshakes.putIfAbsent(
					clientSocketChannel, admission);
			if (existingAdmission != null) {
				admission.close();
				closeAcceptedSocketChannel(clientSocketChannel);
				return;
			}
			this.activeHeaderPhases++;
		}

		try {
			if (handshakeContext.handshakeResponseOwner.get() == HandshakeResponseOwner.QUIESCE)
				return;
			Socket socket = clientSocketChannel.socket();
			try {
				socket.setKeepAlive(true);
				socket.setTcpNoDelay(true);
			} catch (IOException setupFailure) {
				if (peerClosedAfterSocketSetupFailure(clientSocketChannel)) {
					handshakeContext.acceptanceFinalized.compareAndSet(false, true);
					return;
				}
				throw setupFailure;
			}

			remoteAddress = remoteAddress(clientSocketChannel);
			handshakeContext.remoteAddressRef.set(remoteAddress);
			notifyWillAcceptConnection(remoteAddress);
			notifyDidAcceptConnection(remoteAddress);
			notifyWillAcceptRequest(remoteAddress, null);

			scheduleHandshakeTimeout(clientSocketChannel, handshakeContext, true);

			// Preserve the former bounded handler admission limit while moving the
			// blocking header phase off the application handshake workers. The accept
			// loop is the sole producer; removals can only lower this count.
			long pendingLimit = (long) getRequestHandlerConcurrency() + getRequestHandlerQueueCapacity();
			if (this.activeHandshakes.size() > pendingLimit) {
				RejectedExecutionException rejection = new RejectedExecutionException("Pending SSE handshake capacity exhausted");
				notifyDidFailToAcceptRequest(remoteAddress, null, RequestRejectionReason.REQUEST_HANDLER_QUEUE_FULL, rejection);
				finalizeFailedAcceptedHandshake(handshakeContext, remoteAddress, ConnectionRejectionReason.MAX_CONNECTIONS, rejection);
				long failures = this.consecutivePendingHandshakeRejections.incrementAndGet();
				if (AcceptLoopBackoff.shouldLogFailure(failures))
					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_CONNECTION_REJECTED,
							"Pending SSE handshake capacity exhausted").throwable(rejection).build());
				writeFailsafeHandshakeAndClose(clientSocketChannel, createFailsafeHandshakeHttpResponse(StatusCode.HTTP_503));
				return;
			}
			this.consecutivePendingHandshakeRejections.set(0);
			ExecutorService readerExecutor = getRequestReaderExecutorService()
					.orElseThrow(() -> new RejectedExecutionException("SSE request reader unavailable"));
			HandshakeContext handshakeContextSnapshot = handshakeContext;
			handshakeContextSnapshot.dispatchApplicationPhase = true;
			readerExecutor.submit(() -> {
				try { handleClientSocketChannel(clientSocketChannel, handshakeContextSnapshot); }
				finally { finishHeaderPhase(); }
			});
			submitted = true;
			notifyDidAcceptRequest(remoteAddress, null);
		} catch (RejectedExecutionException e) {
			if (handshakeContext.handshakeResponseOwner.get() == HandshakeResponseOwner.QUIESCE)
				return;
			RequestRejectionReason rejectionReason = rejectionReasonFor(executorService);
			notifyDidFailToAcceptRequest(remoteAddress, null, rejectionReason, e);
			finalizeFailedAcceptedHandshake(handshakeContext, remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, e);

			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Request handler executor rejected task")
					.throwable(e)
					.build());

			writeFailsafeHandshakeAndClose(clientSocketChannel, createFailsafeHandshakeHttpResponse(StatusCode.HTTP_503));
		} catch (Throwable t) {
			if (handshakeContext.handshakeResponseOwner.get() == HandshakeResponseOwner.QUIESCE)
				return;
			if (!submitted) {
				notifyDidFailToAcceptRequest(remoteAddress, null, RequestRejectionReason.INTERNAL_ERROR, t);
				finalizeFailedAcceptedHandshake(handshakeContext, remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, t);
			}

			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
							"Unable to prepare accepted Server-Sent Event connection")
					.throwable(t)
					.build());
			recordTransportFailure(MetricsCollector.TransportFailureReason.CONNECTION_SETUP_ERROR, t, "connection_setup_error");
		} finally {
			if (!submitted) {
				closeAcceptedSocketChannel(clientSocketChannel);
				completeHandshake(clientSocketChannel);
				finishHeaderPhase();
			}
		}
	}

	private void finishHeaderPhase() {
		synchronized (this.headerPhaseMonitor) {
			if (--this.activeHeaderPhases < 0)
				throw new IllegalStateException("SSE header phase accounting underflow");
			retireHandshakeAdmissionServicesIfDrained();
		}
	}

	// Caller holds headerPhaseMonitor. Existing admitted readers may submit
	// parsed or unparsed application work until the last header phase finishes.
	private void retireHandshakeAdmissionServicesIfDrained() {
		// Read the published flag directly: a failed start may hold the server
		// lock while awaiting this rollback worker's termination proof.
		if (!this.stopping || this.activeHeaderPhases != 0)
			return;
		ExecutorService reader = getRequestReaderExecutorService().orElse(null);
		if (reader != null && !reader.isShutdown()) reader.shutdown();
		ExecutorService handler = getRequestHandlerExecutorService().orElse(null);
		if (handler != null && !handler.isShutdown()) handler.shutdown();
	}

	@Nullable
	private InetSocketAddress remoteAddress(@NonNull SocketChannel socketChannel) {
		requireNonNull(socketChannel);

		try {
			SocketAddress socketAddress = socketChannel.getRemoteAddress();
			return socketAddress instanceof InetSocketAddress inetSocketAddress ? inetSocketAddress : null;
		} catch (IOException ignored) {
			return null;
		}
	}

	private void finalizeFailedAcceptedHandshake(@NonNull HandshakeContext handshakeContext,
																							 @Nullable InetSocketAddress remoteAddress,
			@NonNull ConnectionRejectionReason rejectionReason, @NonNull Throwable throwable) {
		requireNonNull(handshakeContext);
		requireNonNull(rejectionReason);
		requireNonNull(throwable);

		cancelTimeout(handshakeContext.handshakeTimeoutFutureRef.getAndSet(null));
		handshakeContext.handshakeResponseOwner.compareAndSet(
				HandshakeResponseOwner.UNCLAIMED, HandshakeResponseOwner.HANDLER);
		handshakeContext.acceptanceFinalized.compareAndSet(false, true);
		notifyDidFailToAcceptConnection(remoteAddress, rejectionReason, throwable);
	}

	private void writeFailsafeHandshakeAndClose(@NonNull SocketChannel clientSocketChannel,
																							 byte @NonNull [] responseBytes) {
		requireNonNull(clientSocketChannel);
		requireNonNull(responseBytes);

		try {
			writeHandshakeFully(clientSocketChannel, responseBytes);
		} catch (Throwable t) {
			// best effort
		} finally {
			closeAcceptedSocketChannel(clientSocketChannel);
		}
	}

	private void closeAcceptedSocketChannel(@NonNull SocketChannel clientSocketChannel) {
		requireNonNull(clientSocketChannel);

		try {
			clientSocketChannel.close();
		} catch (IOException ignored) {
			// Nothing to do
		}
	}

	private void closePendingHandshake(@NonNull SocketChannel clientSocketChannel) {
		requireNonNull(clientSocketChannel);
		closeAcceptedSocketChannel(clientSocketChannel);
		if (!clientSocketChannel.isOpen())
			completeHandshake(clientSocketChannel);
	}

	private void completeHandshake(@NonNull SocketChannel clientSocketChannel) {
		SseHandshakeAdmission admission = this.activeHandshakes.remove(
				requireNonNull(clientSocketChannel));
		if (admission != null)
			admission.close();
	}

	private record SseHandshakeAdmission(AdmissionFence.@NonNull Admission builtIn,
			AdmissionFence.@Nullable Admission outer, @NonNull HandshakeContext context) implements AutoCloseable {
		@Nullable
		static SseHandshakeAdmission acquire(AdmissionFence.@NonNull Admission builtIn,
				@Nullable Supplier<@NonNull Optional<AdmissionFence.@NonNull Admission>> outerSupplier, @NonNull HandshakeContext context) {
			if (outerSupplier == null)
				return new SseHandshakeAdmission(builtIn, null, context);
			try {
				AdmissionFence.Admission outer = outerSupplier.get().orElse(null);
				if (outer != null)
					return new SseHandshakeAdmission(builtIn, outer, context);
				builtIn.close();
				return null;
			} catch (RuntimeException | Error failure) {
				builtIn.close();
				throw failure;
			}
		}

		@Override public void close() {
			// Forced closure retires admission even when the resource handler ignores interruption.
			SseTerminationRegistry.Handshake token = this.context.terminationHandshake.getAndSet(null);
			if (token != null)
				token.close();
			try {
				if (this.outer != null) this.outer.close();
			} finally {
				this.builtIn.close();
			}
		}
	}

	private void scheduleHandshakeTimeout(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext, boolean startBudget) {
		TimeoutScheduler scheduler = getRequestHandlerTimeoutScheduler().orElse(null);
		if (scheduler == null || scheduler.isShutdown())
			return;
		synchronized (handshakeContext.deadlineLock) {
			if (handshakeContext.handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED)
				return;
			long now = System.nanoTime();
			long budgetNanos = handshakeContext.remainingHandlerBudgetNanos;
			if (startBudget || !handshakeContext.handlerBudgetStarted) {
				try {
					budgetNanos = getRequestHandlerTimeout().toNanos();
				} catch (ArithmeticException ignored) {
					// Preserve the timeout scheduler's saturation for very large durations.
					budgetNanos = Long.MAX_VALUE;
				}
			}
			handshakeContext.handlerDeadlineNanos = LifecycleDeadlines.after(now, Duration.ofNanos(budgetNanos));
			handshakeContext.remainingHandlerBudgetNanos = LifecycleDeadlines.remainingNanos(
					handshakeContext.handlerDeadlineNanos, now);
			handshakeContext.handlerBudgetStarted = true;
			handshakeContext.readingHeaders = false;
			long generation = ++handshakeContext.deadlineGeneration;
			cancelTimeout(handshakeContext.handshakeTimeoutFutureRef.getAndSet(scheduler.schedule(
					() -> handleHandshakeTimeout(clientSocketChannel, handshakeContext, generation),
					Duration.ofNanos(handshakeContext.remainingHandlerBudgetNanos))));
		}
	}

	private boolean pauseHandshakeTimeoutForHeaderRead(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext) {
		synchronized (handshakeContext.deadlineLock) {
			if (handshakeContext.handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED)
				return false;
			long remaining = handshakeContext.handlerBudgetStarted
					? LifecycleDeadlines.remainingNanos(handshakeContext.handlerDeadlineNanos, System.nanoTime())
					: Long.MAX_VALUE;
			if (remaining > 0L) {
				handshakeContext.remainingHandlerBudgetNanos = remaining;
				handshakeContext.readingHeaders = true;
				++handshakeContext.deadlineGeneration;
				cancelTimeout(handshakeContext.handshakeTimeoutFutureRef.getAndSet(null));
				return true;
			}
		}
		// Queue budget already expired even if the wheel has not delivered it yet.
		handleHandshakeTimeout(clientSocketChannel, handshakeContext);
		return false;
	}

	private void handleHandshakeTimeout(@NonNull SocketChannel clientSocketChannel,
															@NonNull HandshakeContext handshakeContext) {
		long generation;
		synchronized (handshakeContext.deadlineLock) {
			generation = handshakeContext.deadlineGeneration;
		}
		handleHandshakeTimeout(clientSocketChannel, handshakeContext, generation);
	}

	private void handleHandshakeTimeout(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext, long generation) {
		synchronized (this.handshakeTimeoutDeliveryMonitor) {
			if (!this.handshakeTimeoutDeliveryClosed)
				deliverHandshakeTimeout(clientSocketChannel, handshakeContext, generation);
		}
	}

	private void deliverHandshakeTimeout(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext, long generation) {
		requireNonNull(clientSocketChannel);
		requireNonNull(handshakeContext);

		// Response and channel ownership are one indivisible transition. A losing
		// timeout must never publish speculative ownership that can make the
		// handler abandon an accepted connection.
		synchronized (handshakeContext.deadlineLock) {
			if (generation != handshakeContext.deadlineGeneration || handshakeContext.readingHeaders)
				return;
			if (!handshakeContext.handshakeResponseOwner.compareAndSet(
					HandshakeResponseOwner.UNCLAIMED, HandshakeResponseOwner.TIMEOUT))
				return;
		}
		SseTerminationRegistry.Handshake terminationHandshake = handshakeContext.terminationHandshake.getAndSet(null);
		if (terminationHandshake != null)
			terminationHandshake.close();

		// Publish timeout classification before interrupting the handler. If the
		// interrupt makes application code fail immediately, the handler must see
		// that the timeout already owns both the response and its classification.
		handshakeContext.acceptanceFinalized.compareAndSet(false, true);

		// The queued application phase normally retires admission. A discarded
		// phase will never enter handleClientSocketChannel to perform that cleanup.
		if (handshakeContext.handlerSubmission.expire())
			finishHandshakeWork(clientSocketChannel, handshakeContext);

		TimeoutScheduler scheduler = this.requestHandlerTimeoutScheduler;
		if (scheduler != null)
			handshakeContext.handlerSubmission.interruptHandler(scheduler, handshakeContext.handlerThreadRef);

		Request request = handshakeContext.requestRef.get();
		ResourceMethod resourceMethod = handshakeContext.resourceMethodRef.get();
		InetSocketAddress remoteAddress = handshakeContext.remoteAddressRef.get();
		ExecutorService timeoutExecutor = getConnectionExecutorService().orElse(null);

		boolean submitted = false;
		try {
			if (timeoutExecutor == null || timeoutExecutor.isShutdown()) return;
			timeoutExecutor.submit(() -> {
				try {
					finishTimedOutHandshake(clientSocketChannel, handshakeContext, request, resourceMethod, remoteAddress);
				} finally {
					closeSocketChannel(clientSocketChannel, handshakeContext.channelLock);
					finishHandshakeWork(clientSocketChannel, handshakeContext);
				}
			});
			submitted = true;
		} catch (RejectedExecutionException ignored) {
			// The timeout still owns channel closure when the writer cannot start.
		} finally {
			if (!submitted) {
				closeSocketChannel(clientSocketChannel, handshakeContext.channelLock);
				finishHandshakeWork(clientSocketChannel, handshakeContext);
			}
		}
	}

	// A timeout has two independent participants: the handler (or its queue
	// cancellation) and the timeout writer. Keep the socket in the pending limit
	// and force-close registry until both have finished, in either order.
	private void finishHandshakeWork(@NonNull SocketChannel channel, @NonNull HandshakeContext context) {
		synchronized (context.deadlineLock) {
			if (context.handshakeResponseOwner.get() == HandshakeResponseOwner.TIMEOUT
					&& !context.timeoutParticipantFinished) {
				context.timeoutParticipantFinished = true;
				return;
			}
		}
		completeHandshake(channel);
	}

	private void finishTimedOutHandshake(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext,
			@Nullable Request request,
			@Nullable ResourceMethod resourceMethod,
			@Nullable InetSocketAddress remoteAddress) {
		requireNonNull(clientSocketChannel);
		requireNonNull(handshakeContext);

		if (request == null) {
			notifyDidFailToAcceptRequest(remoteAddress, null, RequestRejectionReason.REQUEST_HANDLER_QUEUE_FULL,
					new TimeoutException("SSE handshake queue wait timed out"));
		} else if (handshakeContext.establishmentFailureNotified.compareAndSet(false, true)) {
			TimeoutException timeoutException = new TimeoutException("SSE handshake timed out");
			notifyDidFailToEstablishSseConnection(request,
					resourceMethod,
					SseConnection.HandshakeFailureReason.HANDSHAKE_TIMEOUT,
					timeoutException);
		}

		boolean headRequest = request != null && request.getHttpMethod() == HttpMethod.HEAD;
		byte[] responseBytes = createFailsafeHandshakeHttpResponse(StatusCode.HTTP_503, headRequest);

		try {
			ResponseMarshaler responseMarshaler = getResponseMarshaler().orElse(null);
			if (request != null && responseMarshaler != null) {
				MarshaledResponse response = serviceUnavailableHandshakeResponse(responseMarshaler, request, resourceMethod);
				responseBytes = createHandshakeHttpResponse(HttpRequestResult.withMarshaledResponse(response).build(), headRequest);
			}
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to prepare SSE handshake timeout response")
					.throwable(t)
					.build());
			recordTransportFailure(MetricsCollector.TransportFailureReason.RESPONSE_READY_ERROR, t, "response_ready_error");
		}

		try {
			handshakeContext.channelLock.lock();
			try {
				writeHandshakeFully(clientSocketChannel, responseBytes);
			} finally {
				handshakeContext.channelLock.unlock();
			}
		} catch (Throwable t) {
			if (!isRemoteClose(t) && !(t instanceof HandshakeWriterStoppedException))
				safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to write SSE handshake timeout response")
						.throwable(socketFailureCause(t))
						.build());
			recordWriteTransportFailure(t);
		}
	}

	protected void handleClientSocketChannel(@NonNull SocketChannel clientSocketChannel,
																					@NonNull HandshakeContext handshakeContext) {
		requireNonNull(clientSocketChannel);
		requireNonNull(handshakeContext);

		ClientSocketChannelRegistration clientSocketChannelRegistration = null;
		Request request = handshakeContext.requestRef.get();
		SseHandshakeAdmission dispatchAdmission = this.activeHandshakes.get(clientSocketChannel);
		AdmissionFence.Admission outerAdmission = dispatchAdmission == null ? null : dispatchAdmission.outer();
		boolean applicationPhase = request != null;
		boolean applicationPhaseQueued = false;
		ResourceMethod resourceMethod = null;

		AtomicReference<SseHandshakeResult.Accepted> handshakeAcceptedReference = new AtomicReference<>();
		AtomicReference<DefaultSseConnection> pendingConnection = new AtomicReference<>();
		AtomicReference<StreamLifecycleCoordinator.Reservation> pendingReservation = new AtomicReference<>();
		AtomicReference<StreamLifecycleCoordinator.Reservation.Work> handshakeWork = new AtomicReference<>();
		AtomicBoolean connectionSlotReserved = new AtomicBoolean(false);
		AtomicBoolean acceptedResponseWritten = new AtomicBoolean(false);
		AtomicReference<SseConnection.HandshakeFailureReason> handshakeFailureReason =
				new AtomicReference<>(SseConnection.HandshakeFailureReason.HANDSHAKE_REJECTED);
		AtomicReference<Throwable> handshakeFailureCause = new AtomicReference<>();
		AtomicReference<Runnable> deferredTermination = new AtomicReference<>();
		boolean connectionProcessingStarted = false;
		HandshakeRequestCapture requestCapture = new HandshakeRequestCapture();

		synchronized (handshakeContext.handlerSubmission) {
			if (handshakeContext.handshakeResponseOwner.get() == HandshakeResponseOwner.UNCLAIMED)
				handshakeContext.handlerThreadRef.set(Thread.currentThread());
		}

		ReentrantLock channelLock = handshakeContext.channelLock;
		AtomicReference<HandshakeResponseOwner> handshakeResponseOwner =
				handshakeContext.handshakeResponseOwner;
		AtomicBoolean acceptanceFinalized = handshakeContext.acceptanceFinalized;
		AtomicBoolean establishmentFailureNotified = handshakeContext.establishmentFailureNotified;

		InetSocketAddress remoteAddress = handshakeContext.remoteAddressRef.get();

		if (handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED) {
			synchronized (handshakeContext.handlerSubmission) {
				handshakeContext.handlerThreadRef.compareAndSet(Thread.currentThread(), null);
			}
			closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
					handshakeContext);
			finishHandshakeWork(clientSocketChannel, handshakeContext);
			return;
		}

		try {
			if (remoteAddress == null) {
				try {
					SocketAddress socketAddress = clientSocketChannel.getRemoteAddress();
					if (socketAddress instanceof InetSocketAddress) {
						remoteAddress = (InetSocketAddress) socketAddress;
						handshakeContext.remoteAddressRef.set(remoteAddress);
					}
				} catch (IOException ignored) {
					// Best effort
				}
			}

			if (!applicationPhase) {
				try {
					notifyWillReadRequest(remoteAddress, null);
					if (!pauseHandshakeTimeoutForHeaderRead(clientSocketChannel, handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel, handshakeContext);
						return;
					}

					String rawRequest = readRequest(clientSocketChannel, requestCapture);
					request = parseRequest(rawRequest, remoteAddress, outerAdmission);
				} catch (RequestHeadersTooLargeIOException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.REQUEST_READ_REJECTED, e);

					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.UNPARSEABLE_REQUEST, e);

					recordTransportFailure(MetricsCollector.TransportFailureReason.REQUEST_TOO_LARGE, e, "exceed_request_headers_max_close");

					respondToUnparsedHandshake(clientSocketChannel, handshakeContext, requestCapture,
							UnparsedRequestReason.REQUEST_HEADERS_TOO_LARGE, StatusCode.HTTP_431);
					return;
				} catch (RequestTargetTooLongIOException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.REQUEST_READ_REJECTED, e);

					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.UNPARSEABLE_REQUEST, e);

					recordTransportFailure(MetricsCollector.TransportFailureReason.REQUEST_TOO_LARGE, e, "exceed_request_target_max_close");

					respondToUnparsedHandshake(clientSocketChannel, handshakeContext, requestCapture,
							UnparsedRequestReason.REQUEST_TARGET_TOO_LONG, StatusCode.HTTP_414);
					return;
				} catch (RequestTooLargeIOException e) {
					if (handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					// Exception provides a "too large"-flagged request with whatever data we could pull out of it
					request = e.getTooLargeRequest();
					if (remoteAddress != null || outerAdmission != null)
						request = request.copy().remoteAddress(remoteAddress)
								.lifecycleAdmission(outerAdmission).finish();
					recordTransportFailure(MetricsCollector.TransportFailureReason.REQUEST_TOO_LARGE, e, "exceed_request_max_close");
				} catch (UnparsedRequestTooLargeIOException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel, handshakeContext);
						return;
					}
					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.REQUEST_READ_REJECTED, e);
					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.UNPARSEABLE_REQUEST, e);
					recordTransportFailure(MetricsCollector.TransportFailureReason.REQUEST_TOO_LARGE, e, "exceed_request_max_close");
					respondToUnparsedHandshake(clientSocketChannel, handshakeContext, requestCapture,
							UnparsedRequestReason.REQUEST_TOO_LARGE, StatusCode.HTTP_413);
					return;
				} catch (RequestReadRejectedException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.REQUEST_READ_REJECTED, e);

					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, e);

					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
									"Request reader executor rejected task")
							.throwable(e)
							.build());
					recordTransportFailure(MetricsCollector.TransportFailureReason.TASK_ERROR, e, "task_error");

					try {
						channelLock.lock();
						try {
							writeHandshakeFully(clientSocketChannel, createFailsafeHandshakeHttpResponse(StatusCode.HTTP_503));
						} finally {
							channelLock.unlock();
						}
					} catch (Throwable t) {
						// best effort
					}

					closeSocketChannel(clientSocketChannel, channelLock);
					return;
				} catch (IllegalRequestException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.UNPARSEABLE_REQUEST, e);

					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.UNPARSEABLE_REQUEST, e);

					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_UNPARSEABLE_REQUEST, "Unable to parse Server-Sent Event request")
							.throwable(e)
							.build());
					recordTransportFailure(MetricsCollector.TransportFailureReason.MALFORMED_REQUEST, e, "malformed_request");

					respondToUnparsedHandshake(clientSocketChannel, handshakeContext, requestCapture,
							UnparsedRequestReason.MALFORMED_REQUEST, StatusCode.HTTP_400);
					return;
				} catch (EOFException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel, handshakeContext);
						return;
					}
					// EOF before complete headers is a client disconnect, including ordinary
					// zero-byte TCP health checks. Do not fabricate a 500 or internal failure.
					closeSocketChannel(clientSocketChannel, channelLock);
					return;
				} catch (SocketTimeoutException e) {
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					if (!requestReadTimeoutMadeProgress(e)) {
						closeSocketChannel(clientSocketChannel, channelLock);
						return;
					}

					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.REQUEST_READ_TIMEOUT, e);
					recordTransportFailure(MetricsCollector.TransportFailureReason.REQUEST_READ_TIMEOUT, e, "request_timeout");

					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.REQUEST_READ_TIMEOUT, e);

					// Request read timed out before we could parse a handshake, return 408 and close.
					respondToUnparsedHandshake(clientSocketChannel, handshakeContext, requestCapture,
							UnparsedRequestReason.REQUEST_READ_TIMEOUT, StatusCode.HTTP_408);
					return;
				} catch (Exception e) {
					if (isRemoteClose(e)) {
						acceptanceFinalized.set(true);
						closeSocketChannel(clientSocketChannel, channelLock);
						return;
					}
					if (!claimHandshakeResponseForHandler(handshakeContext)) {
						closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
								handshakeContext);
						return;
					}

					notifyDidFailToReadRequest(remoteAddress, null, RequestReadFailureReason.INTERNAL_ERROR, e);

					if (acceptanceFinalized.compareAndSet(false, true))
						notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, e);

					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_UNPARSEABLE_REQUEST, "Unable to parse Server-Sent Event request")
							.throwable(e)
							.build());
					recordTransportFailure(MetricsCollector.TransportFailureReason.READ_ERROR, e, "read_error");

					try {
						channelLock.lock();
						try {
							writeHandshakeFully(clientSocketChannel, createFailsafeHandshakeHttpResponse(StatusCode.HTTP_500));
						} finally {
							channelLock.unlock();
						}
					} catch (Throwable t) {
						// best effort
					}

					throw e;
				}

				synchronized (this.headerPhaseMonitor) {
					if (this.stopping || handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED)
						return;
					handshakeContext.requestRef.set(request);
				}
				scheduleHandshakeTimeout(clientSocketChannel, handshakeContext, false);
				notifyDidReadRequest(remoteAddress, request.getRawPathAndQuery());
				if (handshakeContext.dispatchApplicationPhase) {
					try {
						ExecutorService handlerExecutor = getRequestHandlerExecutorService()
								.orElseThrow(() -> new RejectedExecutionException("SSE request handler unavailable"));
						applicationPhaseQueued = handshakeContext.handlerSubmission.submit(handlerExecutor, () -> {
							try {
								handleClientSocketChannel(clientSocketChannel, handshakeContext);
							} finally {
								// This server owns the task. Its initializer, observers and timeout
								// delivery have finished before the worker can run another handshake.
								handshakeContext.clearHandlerTaskInterrupt.run();
							}
						});
						return;
					} catch (RejectedExecutionException rejected) {
						if (claimHandshakeResponseForHandler(handshakeContext)) {
							if (establishmentFailureNotified.compareAndSet(false, true))
								notifyDidFailToEstablishSseConnection(request, null,
										SseConnection.HandshakeFailureReason.CAPACITY_EXCEEDED, rejected);
							try {
								channelLock.lock();
								try {
									writeHandshakeFully(clientSocketChannel, createFailsafeHandshakeHttpResponse(StatusCode.HTTP_503,
											request.getHttpMethod() == HttpMethod.HEAD));
								} finally {
									channelLock.unlock();
								}
							} catch (IOException ignored) { /* Best effort. */ }
						}
						return;
					}
				}
			}

			if (handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED) {
				closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
						handshakeContext);
				return;
			}

			try {
				if (request.getHttpMethod() == HttpMethod.GET)
					validateNoRequestBodyHeaders(request);
			} catch (IllegalRequestException e) {
				if (!claimHandshakeResponseForHandler(handshakeContext)) {
					closeHandshakeChannelUnlessTimeoutOwned(clientSocketChannel,
							handshakeContext);
					return;
				}

				acceptanceFinalized.compareAndSet(false, true);
				if (establishmentFailureNotified.compareAndSet(false, true))
					notifyDidFailToEstablishSseConnection(request, resourceMethod,
							SseConnection.HandshakeFailureReason.HANDSHAKE_REJECTED, e);

				byte[] responseBytes;
				try {
					MarshaledResponse response = failedHandshakeResponse(requiredResponseMarshaler(), request, e);
					responseBytes = createHandshakeHttpResponse(HttpRequestResult.withMarshaledResponse(response).build());
				} catch (Throwable preparationFailure) {
					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to prepare SSE admission rejection response")
							.request(request).throwable(preparationFailure).build());
					recordTransportFailure(MetricsCollector.TransportFailureReason.RESPONSE_READY_ERROR, preparationFailure, "response_ready_error");
					responseBytes = createFailsafeHandshakeHttpResponse(StatusCode.HTTP_500);
				}

				channelLock.lock();
				try {
					writeHandshakeFully(clientSocketChannel, responseBytes);
				} catch (Throwable writeFailure) {
					if (!isRemoteClose(writeFailure) && !(writeFailure instanceof HandshakeWriterStoppedException))
						safelyLog(LogEvent.with(LogEventType.SSE_SERVER_WRITING_HANDSHAKE_RESPONSE_FAILED, "Unable to write SSE admission rejection response")
								.request(request).throwable(socketFailureCause(writeFailure)).build());
					recordWriteTransportFailure(writeFailure);
				} finally {
					channelLock.unlock();
					closeSocketChannel(clientSocketChannel, channelLock);
				}
				return;
			}

			// OK, we've successfully parsed the SSE handshake request - now, determine the resource path
			ResourcePathDeclaration resourcePathDeclaration = matchingResourcePath(request.getResourcePath()).orElse(null);

			if (resourcePathDeclaration != null)
				resourceMethod = getResourceMethodsByResourcePathDeclaration().get(resourcePathDeclaration);

			handshakeContext.resourceMethodRef.set(resourceMethod);

			// Skip application dispatch when the connection limit is already full. The shared writer
			// still owns marshaling, file materialization, fallback, and failure reporting.
			boolean connectionLimitReached = request.getHttpMethod() == HttpMethod.GET && resourcePathDeclaration != null
					&& getConcurrentConnectionLimit() > 0 && getActiveConnectionCount() >= getConcurrentConnectionLimit();

			// We're now ready to write the handshake response - and then we keep the socket open for subsequent writes if handshake was accepted (otherwise we write the body and close).
			// To write the handshake response, we delegate to the Soklet instance, handing it the request we just parsed
			// and receiving a MarshaledResponse to write.  This lets the normal Soklet request processing flow occur.
			// Subsequent writes to the open socket (those following successful transmission of the "accepted" handshake response) are done via a SseBroadcaster and sidestep the Soklet request processing flow.
			SseTerminationRegistry.Handshake terminationHandshake = this.terminationRegistry.beginHandshake();
			handshakeContext.terminationHandshake.set(terminationHandshake);
			try (terminationHandshake; HttpTransportResponseFeedback feedback = HttpTransportResponseFeedback.create()) {
				// Timeout or forced socket closure can win before this invocation publishes its tracking token.
				if (handshakeResponseOwner.get() != HandshakeResponseOwner.UNCLAIMED)
					return;
				if (!clientSocketChannel.isOpen()) {
					// Forced closure leaves the parsed handshake for this worker to report.
					// A timeout that claims it first delivers its own failure instead.
					if (claimHandshakeResponseForHandler(handshakeContext)) {
						acceptanceFinalized.set(true);
						if (establishmentFailureNotified.compareAndSet(false, true))
							notifyDidFailToEstablishSseConnection(request, resourceMethod,
									SseConnection.HandshakeFailureReason.HANDSHAKE_REJECTED, null);
					}
					return;
				}
				final Request requestForHandler = request;
				InetSocketAddress remoteAddressSnapshotForHandler = remoteAddress;
				Function<HttpRequestResult, HttpTransportResponseOutcome> writeResponse = requestResult -> {
					if (!handshakeResponseOwner.compareAndSet(
							HandshakeResponseOwner.UNCLAIMED, HandshakeResponseOwner.HANDLER)) {
						HandshakeResponseOwner owner = handshakeResponseOwner.get();
						if (owner == HandshakeResponseOwner.TIMEOUT || owner == HandshakeResponseOwner.QUIESCE)
							// Discard only owned, already-open bodies. Do not open a lazy
							// source or close a body belonging to a duplicate handler offer.
							requestResult.getMarshaledResponse().close();
						// A timeout's own handshake callback is authoritative. Its custom
						// response may still be in preparation, so neither wait for it nor
						// describe the late handler's suppressed response as written.
						return HttpTransportResponseOutcome.notWritten();
					}

					cancelTimeout(handshakeContext.handshakeTimeoutFutureRef.getAndSet(null));
					// Failure observers must use the same wrapped request and routed method
					// as dispatch, including an intentionally unmatched method.
					Request effectiveRequest = requestResult.getEffectiveSseRequest().orElse(requestForHandler);
					handshakeContext.requestRef.set(effectiveRequest);
					handshakeContext.resourceMethodRef.set(requestResult.getResourceMethod().orElse(null));
					Throwable requestHandlingFailure = requestResult.getSseRequestHandlingFailure().orElse(null);
					if (requestHandlingFailure != null) {
						handshakeFailureReason.set(SseConnection.HandshakeFailureReason.INTERNAL_ERROR);
						handshakeFailureCause.set(requestHandlingFailure);
					}

					HttpRequestResult effectiveRequestResult = requestResult;
					HttpRequestResult normalizedOffer = requestResult;

					byte[] handshakeHttpResponse;
					Throwable preparationFailure = null;

					try {
						normalizedOffer = Soklet.builtinSseHandshakeOffer(requestResult);
						effectiveRequestResult = normalizedOffer;
						SseHandshakeResult sseHandshakeResult = effectiveRequestResult.getSseHandshakeResult().orElse(null);
						// A transport decorator can rewrite the request before the framework sees it.
						// Only the original wire GET may reserve a slot or publish an accepted stream.
						boolean wireGet = requestForHandler.getHttpMethod() == HttpMethod.GET;
						if (wireGet && !connectionLimitReached && sseHandshakeResult instanceof SseHandshakeResult.Accepted accepted) {
							StreamLifecycleCoordinator coordinator = this.streamLifecycleCoordinator;
							StreamLifecycleCoordinator.Reservation reservation = coordinator == null ? null : coordinator.tryReserve();
							if (reservation != null) {
								if (reserveConnectionSlot()) {
									connectionSlotReserved.set(true);
									pendingReservation.set(reservation);
									handshakeWork.set(reservation.retainWork());
									handshakeAcceptedReference.set(accepted);
								} else {
									reservation.abandon();
								}
							}
						}
						if (handshakeAcceptedReference.get() == null) {
							terminationHandshake.close();
							if (connectionLimitReached || sseHandshakeResult instanceof SseHandshakeResult.Accepted) {
								if (wireGet && !isStopping()) {
									handshakeFailureReason.set(SseConnection.HandshakeFailureReason.CAPACITY_EXCEEDED);
									if (acceptanceFinalized.compareAndSet(false, true))
										notifyDidFailToAcceptConnection(remoteAddressSnapshotForHandler, ConnectionRejectionReason.MAX_CONNECTIONS, null);
									safelyLog(LogEvent.with(LogEventType.SSE_SERVER_CONNECTION_REJECTED,
											"Rejecting request: SSE connection or lifecycle capacity reached").build());
								}
								try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
									effectiveRequestResult = Soklet.rejectSseStreamAdmission(requestForHandler, requestResult, requiredResponseMarshaler());
								}
							}
						}

						handshakeHttpResponse = createHandshakeHttpResponse(effectiveRequestResult,
								requestForHandler.getHttpMethod() == HttpMethod.HEAD);
						SseHandshakeResult.Accepted accepted = handshakeAcceptedReference.get();
						if (accepted != null) {
							StreamLifecycleCoordinator.Reservation reservation = requireNonNull(pendingReservation.get());
							ResourceMethod acceptedMethod = requestResult.getResourceMethod().orElseThrow();
							reservation.bindProducerFailureObserver(failure -> safelyLog(LogEvent.with(
									LogEventType.SSE_SERVER_INTERNAL_ERROR, "SSE initializer failed after stream termination")
									.throwable(failure).request(effectiveRequest).resourceMethod(acceptedMethod).build()));
							pendingConnection.set(new DefaultSseConnection(
									effectiveRequest, acceptedMethod,
									accepted.getClientContext().orElse(null), getConnectionQueueCapacity(),
									clientSocketChannel, reservation, this.terminationRegistry));
						}
					} catch (Throwable t) {
						terminationHandshake.close();
						preparationFailure = t;
						// Preparation may fail before materialization takes ownership, including
						// while generating a late capacity replacement. Retire the selected
						// descriptor without replacing the primary preparation failure.
						try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
							ResponseBodyCleanup.discard(effectiveRequestResult.getMarshaledResponse(), null, t);
						}
						handshakeFailureReason.set(SseConnection.HandshakeFailureReason.INTERNAL_ERROR);
						handshakeFailureCause.set(t);
						if (pendingReservation.get() != null) {
							pendingReservation.get().cancel(StreamTerminationReason.INTERNAL_ERROR, t);
							pendingReservation.get().complete();
						}
						// Should not happen, but if it does, we fall back to "rejected" handshake mode and write a failsafe 500 response
						safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to generate SSE handshake response")
								.throwable(t)
								.build());
						recordTransportFailure(MetricsCollector.TransportFailureReason.RESPONSE_READY_ERROR, t, "response_ready_error");

						// Clear the accepted handshake reference in case it was set
						handshakeAcceptedReference.set(null);
						releaseReservedSlot(connectionSlotReserved);
						if (acceptanceFinalized.compareAndSet(false, true))
							notifyDidFailToAcceptConnection(remoteAddressSnapshotForHandler, ConnectionRejectionReason.INTERNAL_ERROR, t);
						handshakeHttpResponse = createFailsafeHandshakeHttpResponse(StatusCode.HTTP_500,
								requestForHandler.getHttpMethod() == HttpMethod.HEAD);
						effectiveRequestResult = requestResult.copy().sseHandshakeResult(null)
								.marshaledResponse(describeFailsafeHandshakeResponse(StatusCode.HTTP_500,
										requestForHandler.getHttpMethod() == HttpMethod.HEAD)).finish();
					}

					Throwable responseWriteFailure = null;
					try {
						channelLock.lock();
						try {
							writeHandshakeFully(clientSocketChannel, handshakeHttpResponse);
						} finally {
							channelLock.unlock();
						}
						acceptedResponseWritten.set(handshakeAcceptedReference.get() != null);
					} catch (Throwable t) {
						terminationHandshake.close();
						Throwable failureCause = socketFailureCause(t);
						boolean routineClose = isRemoteClose(t) || t instanceof HandshakeWriterStoppedException;
						responseWriteFailure = failureCause;
						if (!routineClose || handshakeAcceptedReference.get() != null)
							handshakeFailureReason.set(SseConnection.HandshakeFailureReason.INTERNAL_ERROR);
						handshakeFailureCause.set(failureCause);
						if (pendingConnection.get() != null)
							terminateAfterWriteFailure(pendingConnection.get(), t);
						// We couldn't write a response to the client (maybe they disconnected).
						// Go through the rejected flow and close out the connection
						if (!routineClose)
							safelyLog(LogEvent.with(LogEventType.SSE_SERVER_WRITING_HANDSHAKE_RESPONSE_FAILED, "Unable to write SSE handshake response")
									.throwable(failureCause)
									.build());
						recordWriteTransportFailure(t);

						// Clear the accepted handshake reference in case it was set
						handshakeAcceptedReference.set(null);
						releaseReservedSlot(connectionSlotReserved);
						if (acceptanceFinalized.compareAndSet(false, true) && !routineClose)
							notifyDidFailToAcceptConnection(remoteAddressSnapshotForHandler, ConnectionRejectionReason.INTERNAL_ERROR, failureCause);
					}
					if (acceptedResponseWritten.get()) {
						DefaultSseConnection connection = requireNonNull(pendingConnection.get());
						try {
							startClientDisconnectMonitor(connection);
							deferredTermination.set(terminationHandshake.accept(connection.getSnapshot(), connection.lifecycle));
						} catch (RuntimeException | Error failure) {
							// The 200 is already on the wire. Stop the stream here even if a
							// post-write observer blocks or request handling absorbs the failure.
							connection.lifecycle.terminate(StreamTerminationReason.INTERNAL_ERROR, failure);
							safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
									"Unable to publish accepted SSE connection").throwable(failure).build());
						}
					}
					if (!sameInstance(effectiveRequestResult, normalizedOffer) || preparationFailure != null || responseWriteFailure != null)
						return HttpTransportResponseOutcome.replaced(effectiveRequestResult.getMarshaledResponse(),
								preparationFailure, responseWriteFailure);
					return HttpTransportResponseOutcome.writtenSseHandshake(requestResult, effectiveRequestResult.getMarshaledResponse());
				};
				if (connectionLimitReached) {
					// No application request lifecycle is waiting for replacement feedback. If another
					// owner won, it also owns the failure notification.
					HttpTransportResponseOutcome outcome = writeResponse.apply(HttpRequestResult.withMarshaledResponse(MarshaledResponse.fromStatusCode(503))
							.resourceMethod(resourceMethod).build());
					if (outcome instanceof HttpTransportResponseOutcome.NotWritten)
						return;
				} else {
					requiredRequestHandler().handleRequest(requestForHandler, HttpTransportResponseFeedback.fromWriter(feedback, writeResponse));
				}

				Runnable replay = deferredTermination.get();
				if (replay != null) {
					// Application predicates must run outside the handshake's interceptor scope.
					// Preserve lifecycle ownership so a predicate cannot wait for its own worker.
					try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
						replay.run();
					}
				}
			} catch (Throwable t) {
				HandshakeResponseOwner responseOwner = handshakeResponseOwner.get();
				boolean writeFailsafeResponse = false;
				if (responseOwner == HandshakeResponseOwner.UNCLAIMED) {
					if (!claimHandshakeResponseForHandler(handshakeContext))
						return;
					writeFailsafeResponse = true;
				} else if (responseOwner == HandshakeResponseOwner.TIMEOUT) {
					return;
				}

				recordTransportFailure(MetricsCollector.TransportFailureReason.TASK_ERROR, t, "task_error");

				if (writeFailsafeResponse) {
					try {
						channelLock.lock();
						try {
							writeHandshakeFully(clientSocketChannel, createFailsafeHandshakeHttpResponse(StatusCode.HTTP_500,
									request.getHttpMethod() == HttpMethod.HEAD));
						} finally {
							channelLock.unlock();
						}
					} catch (Throwable t2) {
						// best effort
					}
				}

				if (acceptanceFinalized.compareAndSet(false, true))
					notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, t);

				throw t;
			} finally {
				handshakeContext.terminationHandshake.compareAndSet(terminationHandshake, null);
			}

			// Happy path: register the channel for future SseEvent writes and keep it open.
			// Otherwise, we're done immediately now that initial data has been written - shut it all down.
			// A timeout winner owns both the response and the establishment-failure
			// classification.  The interrupted handler may return before the timeout's
			// offloaded completion runs; do not let that return misclassify the timeout
			// as an ordinary HANDSHAKE_REJECTED event.
			if (handshakeContext.handshakeResponseOwner.get()
					== HandshakeResponseOwner.TIMEOUT)
				return;

			request = handshakeContext.requestRef.get();
			resourceMethod = handshakeContext.resourceMethodRef.get();
			SseHandshakeResult.Accepted handshakeAccepted = handshakeAcceptedReference.get();

			if (handshakeAccepted != null) {
				DefaultSseConnection connection = requireNonNull(pendingConnection.get());
				notifyWillEstablishSseConnection(connection);
				if (deferredTermination.get() == null)
					return; // A failed publication never authorizes initializer entry or activation.
				try {
					clientSocketChannelRegistration = registerClientSocketChannel(connection, handshakeAccepted, connectionSlotReserved)
							.orElse(null);
				} catch (Throwable failure) {
					// The accepted response is already on the wire. An initializer or
					// shutdown winner supplies a stream termination, not a rejected handshake.
					StreamTermination termination = connection.lifecycle.termination().orElse(null);
					if (termination != null)
						return;
					throw failure;
				}
				if (clientSocketChannelRegistration == null) {
					if (connection.lifecycle.termination().isPresent())
						return;
					IllegalStateException exception = new IllegalStateException("SSE handshake accepted but connection could not be registered");
					recordTransportFailure(MetricsCollector.TransportFailureReason.REGISTER_ERROR, exception, "register_error");
					throw exception;
				}

				if (startConnectionProcessing(clientSocketChannelRegistration, channelLock)) {
					connectionProcessingStarted = true;
					return;
				}
			} else {
				acceptanceFinalized.compareAndSet(false, true);
				if (establishmentFailureNotified.compareAndSet(false, true))
					notifyDidFailToEstablishSseConnection(request, resourceMethod,
							requireNonNull(handshakeFailureReason.get()), handshakeFailureCause.get());
			}
		} catch (Throwable t) {
			request = handshakeContext.requestRef.get();
			resourceMethod = handshakeContext.resourceMethodRef.get();
			DefaultSseConnection connection = pendingConnection.get();
			if (acceptedResponseWritten.get() && connection != null) {
				connection.lifecycle.terminate(StreamTerminationReason.INTERNAL_ERROR, t);
			} else {
				if (acceptanceFinalized.compareAndSet(false, true))
					notifyDidFailToAcceptConnection(remoteAddress, ConnectionRejectionReason.INTERNAL_ERROR, t);
				if (request != null && establishmentFailureNotified.compareAndSet(false, true))
					notifyDidFailToEstablishSseConnection(request, resourceMethod,
							SseConnection.HandshakeFailureReason.INTERNAL_ERROR, t);
			}

			if (t instanceof InterruptedException)
				Thread.currentThread().interrupt();
		} finally {
			// Javac copies a finally block to every exit of the try, so the cleanup lives in its own method.
			cleanUpAfterHandshakeAttempt(clientSocketChannel, handshakeContext, applicationPhaseQueued,
					connectionProcessingStarted, clientSocketChannelRegistration, pendingConnection,
					acceptedResponseWritten, connectionSlotReserved, pendingReservation, handshakeWork);
		}
	}

	private void cleanUpAfterHandshakeAttempt(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext, boolean applicationPhaseQueued, boolean connectionProcessingStarted,
			@Nullable ClientSocketChannelRegistration clientSocketChannelRegistration,
			@NonNull AtomicReference<@Nullable DefaultSseConnection> pendingConnection, @NonNull AtomicBoolean acceptedResponseWritten,
			@NonNull AtomicBoolean connectionSlotReserved,
			@NonNull AtomicReference<StreamLifecycleCoordinator.@Nullable Reservation> pendingReservation,
			@NonNull AtomicReference<StreamLifecycleCoordinator.Reservation.@Nullable Work> handshakeWork) {
		synchronized (handshakeContext.handlerSubmission) {
			handshakeContext.handlerThreadRef.compareAndSet(Thread.currentThread(), null);
		}
		if (applicationPhaseQueued)
			return;
		ReentrantLock channelLock = handshakeContext.channelLock;
		cancelTimeout(handshakeContext.handshakeTimeoutFutureRef.getAndSet(null));

		if (!connectionProcessingStarted) {
			DefaultSseConnection connection = pendingConnection.get();
			if (connection != null) {
				connection.lifecycle.terminate(isStopping()
						? StreamTerminationReason.SERVER_STOPPING : StreamTerminationReason.INTERNAL_ERROR, null);
				if (acceptedResponseWritten.get()) {
					notifyDidEstablishSseConnection(connection);
					terminateConnection(connection, clientSocketChannelRegistration, channelLock, null);
					clientSocketChannelRegistration = null;
				}
			}
			// If a connection was registered but not handed off, unregister and release it.
			if (clientSocketChannelRegistration != null) {
				try {
					clientSocketChannelRegistration.broadcaster().unregisterSseConnection(
							clientSocketChannelRegistration.sseConnection(),
							false);
				} catch (Throwable t) {
					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to de-register Server-Sent Event connection")
							.throwable(t)
							.build());
				}

				// Cleanup empty broadcaster
				maybeCleanupBroadcaster(clientSocketChannelRegistration.broadcaster());
			}

			HandshakeResponseOwner responseOwner = handshakeContext.handshakeResponseOwner.get();
			if (responseOwner != HandshakeResponseOwner.TIMEOUT
					&& responseOwner != HandshakeResponseOwner.UNPARSED_RESPONSE)
				closeSocketChannel(clientSocketChannel, channelLock);
			releaseReservedSlot(connectionSlotReserved);
		}
		if (handshakeContext.handshakeResponseOwner.get() != HandshakeResponseOwner.UNPARSED_RESPONSE)
			finishHandshakeWork(clientSocketChannel, handshakeContext);
		if (pendingConnection.get() == null && pendingReservation.get() != null) {
			pendingReservation.get().cancel(isStopping() ? StreamTerminationReason.SERVER_STOPPING
					: StreamTerminationReason.INTERNAL_ERROR, null);
			pendingReservation.get().complete();
		}
		if (handshakeWork.get() != null)
			handshakeWork.get().close();
	}

	private void respondToUnparsedHandshake(@NonNull SocketChannel channel,
			@NonNull HandshakeContext context, @NonNull HandshakeRequestCapture capture,
			@NonNull UnparsedRequestReason reason, @NonNull StatusCode fallbackStatus) {
		if (!context.handshakeResponseOwner.compareAndSet(
				HandshakeResponseOwner.HANDLER, HandshakeResponseOwner.UNPARSED_RESPONSE))
			return;
		CapturedHandshakeBytes captured = capture.freeze();
		Duration budget;
		synchronized (context.deadlineLock) {
			budget = context.handlerBudgetStarted ? Duration.ofNanos(context.remainingHandlerBudgetNanos)
					: getRequestHandlerTimeout();
		}
		byte[] fallback = UnparsedRequestResponseSupport.prepare(
				MarshaledResponse.fromStatusCode(fallbackStatus.getStatusCode())).serializedBytes();
		AtomicBoolean responseQueued = new AtomicBoolean();
		Consumer<byte[]> responseConsumer = response -> {
			if (responseQueued.compareAndSet(false, true))
				queueUnparsedHandshakeResponse(channel, context, response == null ? fallback : response);
		};
		boolean accepted = false;
		try {
			accepted = UnparsedRequestResponseSupport.submit(getRequestHandlerExecutorService().orElse(null),
					getRequestHandlerTimeoutScheduler().orElse(null), budget,
					() -> UnparsedRequest.withServerTypeAndReason(ServerType.SSE, reason)
							.remoteAddress(context.remoteAddressRef.get()).capturedBytes(captured.bytes())
							.observedByteCount(captured.observedLength())
							.captureTruncated(captured.observedLength() > captured.bytes().length).build(),
					getResponseMarshaler().orElse(null), getLifecycleObserver(), this::safelyLog,
					responseConsumer, () -> { /* Channel delivery owns admission retirement. */ },
					getLifecycleAdapter()::enterCallbackExecution, context.clearHandlerTaskInterrupt);
		} finally {
			if (!accepted && responseQueued.compareAndSet(false, true)) {
				// No application task was admitted. The existing handshake worker can
				// deliver the fixed fallback without scheduling another application callback.
				try {
					context.channelLock.lock();
					try { writeHandshakeFully(channel, fallback); } finally { context.channelLock.unlock(); }
				} catch (Throwable ignored) {
					// Best effort, including shutdown races and disconnected peers.
				} finally {
					closeSocketChannel(channel, context.channelLock);
					completeHandshake(channel);
				}
			}
		}
	}

	private void queueUnparsedHandshakeResponse(@NonNull SocketChannel channel,
			@NonNull HandshakeContext context, byte @NonNull [] response) {
		ExecutorService executor = getConnectionExecutorService().orElse(null);
		if (executor == null || executor.isShutdown()) {
			closeSocketChannel(channel, context.channelLock);
			completeHandshake(channel);
			return;
		}
		try {
			executor.execute(() -> {
				try {
					context.channelLock.lock();
					try { writeHandshakeFully(channel, response); } finally { context.channelLock.unlock(); }
				} catch (Throwable ignored) {
					// Best effort: the peer may have gone away during rejection marshaling.
				} finally {
					closeSocketChannel(channel, context.channelLock);
					completeHandshake(channel);
				}
			});
		} catch (RejectedExecutionException ignored) {
			closeSocketChannel(channel, context.channelLock);
			completeHandshake(channel);
		}
	}

	private void closeHandshakeChannelUnlessTimeoutOwned(
			@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeContext handshakeContext) {
		if (requireNonNull(handshakeContext).handshakeResponseOwner.get()
				!= HandshakeResponseOwner.TIMEOUT)
			closeSocketChannel(requireNonNull(clientSocketChannel),
					handshakeContext.channelLock);
	}

	private boolean claimHandshakeResponseForHandler(
			@NonNull HandshakeContext handshakeContext) {
		requireNonNull(handshakeContext);
		if (!handshakeContext.handshakeResponseOwner.compareAndSet(
				HandshakeResponseOwner.UNCLAIMED, HandshakeResponseOwner.HANDLER))
			return false;
		cancelTimeout(handshakeContext.handshakeTimeoutFutureRef.getAndSet(null));
		return true;
	}

	private boolean startConnectionProcessing(@NonNull ClientSocketChannelRegistration registration,
																						@NonNull ReentrantLock channelLock) {
		requireNonNull(registration);
		requireNonNull(channelLock);

		ExecutorService connectionExecutorService = getConnectionExecutorService().orElse(null);

		if (connectionExecutorService == null || connectionExecutorService.isShutdown())
			return false;

		StreamLifecycleCoordinator.Reservation.Work work = registration.sseConnection().lifecycle.retainWork();
		if (work == null)
			return false;
		ConnectionTask task = new ConnectionTask(registration, channelLock, work);
		try {
			connectionExecutorService.execute(task);
			return true;
		} catch (RejectedExecutionException e) {
			task.discard(StreamTerminationReason.INTERNAL_ERROR);
			if (!connectionExecutorService.isShutdown()) {
				safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Connection executor rejected task")
						.throwable(e)
						.build());
				recordTransportFailure(MetricsCollector.TransportFailureReason.TASK_ERROR, e, "task_error");
			}
			return false;
		} catch (RuntimeException | Error failure) {
			task.discard(StreamTerminationReason.INTERNAL_ERROR);
			throw failure;
		}
	}

	private final class ConnectionTask implements Runnable {
		private final @NonNull ClientSocketChannelRegistration registration;
		private final @NonNull ReentrantLock channelLock;
		private final StreamLifecycleCoordinator.Reservation.@NonNull Work work;
		private final @NonNull AtomicBoolean claimed = new AtomicBoolean();

		private ConnectionTask(@NonNull ClientSocketChannelRegistration registration, @NonNull ReentrantLock channelLock,
				StreamLifecycleCoordinator.Reservation.@NonNull Work work) {
			this.registration = registration;
			this.channelLock = channelLock;
			this.work = work;
		}

		@Override public void run() {
			if (!this.claimed.compareAndSet(false, true))
				return;
			try {
				startClientDisconnectMonitor(this.registration.sseConnection());
				if (this.registration.sseConnection().lifecycle.isOpen())
					processEstablishedConnection(this.registration, this.channelLock);
				else
					terminateConnection(this.registration, this.channelLock, null);
			} finally {
				this.work.close();
			}
		}

		// Only rejection or exact removal from shutdownNow proves this envelope
		// will never run. Canceling a Future would not establish physical exit.
		private void discard(@NonNull StreamTerminationReason reason) {
			if (!this.claimed.compareAndSet(false, true))
				return;
			try {
				DefaultSseConnection connection = this.registration.sseConnection();
				connection.lifecycle.terminate(reason, null);
				this.registration.broadcaster().unregisterSseConnection(connection, false);
				maybeCleanupBroadcaster(this.registration.broadcaster());
			} finally {
				this.work.close();
			}
		}
	}

	private void startClientDisconnectMonitor(@NonNull DefaultSseConnection connection) {
		if (!connection.disconnectMonitorStarted.compareAndSet(false, true)) return;
		StreamLifecycleCoordinator.Reservation.Work work = connection.lifecycle.retainWork();
		if (work == null) return;
		try {
			// A writer executor may be bounded or use CallerRunsPolicy. The reader
			// must neither occupy its workers nor run inline ahead of the writer.
			Thread monitor = HelperThreads.virtual(() -> {
				try {
					monitorClientDisconnect(connection);
				} finally {
					work.close();
				}
			}, "soklet-sse-peer-close");
			monitor.start();
		} catch (RuntimeException | Error failure) {
			try {
				connection.lifecycle.terminate(isStopping() ? StreamTerminationReason.SERVER_STOPPING
						: StreamTerminationReason.INTERNAL_ERROR, failure);
			} finally {
				// Thread.start failed, proving that the retained read never entered.
				work.close();
			}
		}
	}

	private void monitorClientDisconnect(@NonNull DefaultSseConnection connection) {
		// A blocking read parks this virtual thread without consuming a carrier.
		// Termination closes the channel and releases the read even when no event
		// is pending. The monitor retains physical lifecycle work until it exits.
		ByteBuffer discard = ByteBuffer.allocate(1024);
		long discardedBytes = 0;
		try {
			while (connection.lifecycle.isOpen()) {
				discard.clear();
				// A peer may half-close or reset; bounded surplus input must not turn
				// this monitor into an unlimited drain that monopolizes a carrier.
				discard.limit((int) Math.min(discard.capacity(),
						(long) getMaximumRequestSizeInBytes() - discardedBytes + 1));
				int read = readSocket(connection.getSocketChannel(), discard);
				if (read < 0) {
					connection.lifecycle.terminate(StreamTerminationReason.CLIENT_DISCONNECTED, null);
					return;
				}
				discardedBytes += read;
				if (discardedBytes > getMaximumRequestSizeInBytes()) {
					connection.lifecycle.terminate(StreamTerminationReason.CLIENT_DISCONNECTED,
							new IOException("SSE peer exceeded the post-handshake input limit"));
					return;
				}
			}
		} catch (IOException failure) {
			connection.lifecycle.terminate(StreamTerminationReason.CLIENT_DISCONNECTED, socketFailureCause(failure));
		} catch (Throwable failure) {
			connection.lifecycle.terminate(StreamTerminationReason.INTERNAL_ERROR, failure);
		}
	}

	private void notifyWillEstablishSseConnection(@NonNull DefaultSseConnection connection) {
		Request request = connection.getSnapshot().getRequest();
		ResourceMethod resourceMethod = connection.getSnapshot().getResourceMethod();
		notifyEstablishmentCallbacks(connection, LogEventType.LIFECYCLE_OBSERVER_WILL_ESTABLISH_SSE_CONNECTION_FAILED,
				"willEstablishSseConnection", observer -> observer.willEstablishSseConnection(request, resourceMethod),
				metrics -> metrics.willEstablishSseConnection(request, resourceMethod));
	}

	private void notifyDidEstablishSseConnection(@NonNull DefaultSseConnection connection) {
		if (!connection.establishmentNotified.compareAndSet(false, true))
			return;
		SseConnection connectionSnapshot = connection.getSnapshot();
		notifyEstablishmentCallbacks(connection, LogEventType.LIFECYCLE_OBSERVER_DID_ESTABLISH_SSE_CONNECTION_FAILED,
				"didEstablishSseConnection", observer -> observer.didEstablishSseConnection(connectionSnapshot),
				metrics -> metrics.didEstablishSseConnection(connectionSnapshot));
	}

	private void notifyEstablishmentCallbacks(@NonNull DefaultSseConnection connection,
			@NonNull LogEventType failureType, @NonNull String callbackName,
			@NonNull Consumer<@NonNull LifecycleObserver> notifyObserver,
			@NonNull Consumer<@NonNull MetricsCollector> notifyMetrics) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			LifecycleObservers.notifyEach(this.lifecycleObservers, observer -> {
				connection.lifecycle.restoreForcedEstablishmentInterrupt();
				notifyObserver.accept(observer);
			});
		} catch (Throwable t) {
			safelyLog(LogEvent.with(failureType, "An exception occurred while invoking LifecycleObserver::" + callbackName)
					.throwable(t).build());
		}

		safelyCollectMetrics("An exception occurred while invoking MetricsCollector::" + callbackName,
				connection.getSnapshot().getRequest(), connection.getSnapshot().getResourceMethod(), metrics -> {
					connection.lifecycle.restoreForcedEstablishmentInterrupt();
					notifyMetrics.accept(metrics);
				});
	}

	private record SseWriteOutcome(@Nullable SocketTimeoutException timeoutFailure) {
		private static final @NonNull SseWriteOutcome COMPLETED = new SseWriteOutcome(null);

		private static @NonNull SseWriteOutcome completed() { return COMPLETED; }
		private static @NonNull SseWriteOutcome timedOut() {
			return new SseWriteOutcome(new SocketTimeoutException("SSE write timed out"));
		}
	}

	// Called inside the write's try/finally so even a scheduler rejection pairs every
	// will-write notification with an outcome. Never issue an unprotected timed write.
	private TimeoutScheduler.@Nullable ScheduledTask scheduleWriteDeadline(
			@NonNull DefaultSseConnection connection, @Nullable TimeoutScheduler scheduler,
			@NonNull AtomicReference<@Nullable SseWriteOutcome> outcome) throws ClosedChannelException {
		if (getWriteTimeout().isZero() || scheduler == null)
			return null;
		try {
			return scheduler.schedule(() -> {
				// Cancellation cannot retract an already selected callback. Elect the
				// timeout before closing the socket so the peer reader cannot win.
				if (outcome.get() != null)
					return;
				SseWriteOutcome timeout = SseWriteOutcome.timedOut();
				if (outcome.compareAndSet(null, timeout))
					terminateAfterWriteFailure(connection, requireNonNull(timeout.timeoutFailure()));
			}, getWriteTimeout());
		} catch (RejectedExecutionException rejected) {
			if (scheduler.isShutdown())
				throw new ClosedChannelException();
			throw rejected;
		}
	}

	private void processEstablishedConnection(@NonNull ClientSocketChannelRegistration registration,
																						@NonNull ReentrantLock channelLock) {
		requireNonNull(registration);
		requireNonNull(channelLock);

		DefaultSseConnection sseConnection = registration.sseConnection();
		SocketChannel clientSocketChannel = sseConnection.getSocketChannel();
		SseConnection connectionSnapshot = sseConnection.getSnapshot();
		Request connectionRequest = connectionSnapshot.getRequest();
		ResourceMethod connectionResourceMethod = connectionSnapshot.getResourceMethod();
		TimeoutScheduler requestHandlerTimeoutScheduler = getRequestHandlerTimeoutScheduler().orElse(null);

		notifyDidEstablishSseConnection(sseConnection);

		Throwable throwable = null;

		try {
			BlockingQueue<DefaultSseConnection.WriteQueueElement> writeQueue =
					sseConnection.getWriteQueue();
			int initialApplicationWritesRemaining =
					registration.initialApplicationWriteCount();
			boolean connectionVerificationPending =
					registration.connectionVerificationRequired();

			while (true) {
				DefaultSseConnection.WriteQueueElement writeQueueElement;

				if (initialApplicationWritesRemaining == 0
						&& connectionVerificationPending) {
					// The one-time framework verification write is deliberately held
					// outside the application queue. It therefore cannot reduce the
					// configured application capacity, but still follows every
					// initializer write and precedes any later broadcast.
					writeQueueElement = DefaultSseConnection.WriteQueueElement
							.withPreSerializedPayload(HEARTBEAT_PRE_SERIALIZED_COMMENT,
									System.nanoTime());
					connectionVerificationPending = false;
				} else {
					try {
						// Wait for an event/comment; if idle for heartbeatInterval, emit a heartbeat comment.
						writeQueueElement = writeQueue.poll(getHeartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);
					} catch (InterruptedException e) {
						// Interrupted during shutdown - exit cleanly
						Thread.currentThread().interrupt();
						break;
					}

					if (writeQueueElement != null
							&& initialApplicationWritesRemaining > 0)
						initialApplicationWritesRemaining--;
				}

				// Idle heartbeat
				if (writeQueueElement == null)
					writeQueueElement = DefaultSseConnection.WriteQueueElement.withPreSerializedPayload(HEARTBEAT_PRE_SERIALIZED_COMMENT, System.nanoTime());

				if (writeQueueElement.isPoisonPill() || !sseConnection.lifecycle.isOpen())
					break;

				DefaultSseConnection.PreSerializedGroup preSerializedGroup =
						writeQueueElement.getPreSerializedGroup();
				if (preSerializedGroup != null) {
					Throwable groupWriteThrowable = writeSseEventGroup(sseConnection, clientSocketChannel, preSerializedGroup,
							writeQueueElement.getEnqueuedAtNanos(), requestHandlerTimeoutScheduler);
					if (groupWriteThrowable == null)
						continue;
					throwable = groupWriteThrowable;
					if (groupWriteThrowable instanceof InterruptedException)
						Thread.currentThread().interrupt();
					break;
				}

				DefaultSseConnection.PreSerializedPayload preSerializedPayload =
						writeQueueElement.getPreSerializedPayload();
				if (preSerializedPayload == null)
					throw new IllegalStateException("Not sure what to do; no Server-Sent Event or comment available");

				SseComment sseComment = preSerializedPayload.getSseComment();
				SseEvent sseEvent = preSerializedPayload.getSseEvent();
				byte[] payloadBytes = preSerializedPayload.getPayloadBytes();
				ByteBuffer byteBuffer = ByteBuffer.wrap(payloadBytes);

				if (sseComment != null) {
					try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
						getLifecycleObserver().willWriteSseComment(connectionSnapshot, sseComment);
					} catch (Throwable t) {
						safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_WRITE_SSE_COMMENT_FAILED, format("An exception occurred while invoking %s::willWriteSseComment", LifecycleObserver.class.getSimpleName()))
								.throwable(t)
								.build());
					}

					safelyCollectMetrics(
							"An exception occurred while invoking MetricsCollector::willWriteSseComment",
							connectionRequest,
							connectionResourceMethod,
							(metricsCollector) -> metricsCollector.willWriteSseComment(connectionSnapshot, sseComment));
				}

				if (sseEvent != null) {
					try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
						getLifecycleObserver().willWriteSseEvent(connectionSnapshot, sseEvent);
					} catch (Throwable t) {
						safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_WRITE_SSE_FAILED, format("An exception occurred while invoking %s::willWriteSseEvent", LifecycleObserver.class.getSimpleName()))
								.throwable(t)
								.build());
					}

					safelyCollectMetrics(
							"An exception occurred while invoking MetricsCollector::willWriteSseEvent",
							connectionRequest,
							connectionResourceMethod,
							(metricsCollector) -> metricsCollector.willWriteSseEvent(connectionSnapshot, sseEvent));
				}

				Duration deliveryLag = null;
				Integer payloadByteCount;
				Integer queueDepth;

				long enqueuedAtNanos = writeQueueElement.getEnqueuedAtNanos();
				long nowNanos = System.nanoTime();

				if (enqueuedAtNanos > 0L)
					deliveryLag = Duration.ofNanos(Math.max(0L, nowNanos - enqueuedAtNanos));

				payloadByteCount = payloadBytes.length;

				queueDepth = sseConnection.getPendingWriteCount();

				long writeStartedNanos = System.nanoTime();
				Throwable writeThrowable = null;
				AtomicReference<@Nullable SseWriteOutcome> writeOutcome = new AtomicReference<>();
				TimeoutScheduler.ScheduledTask writeTimeoutTask = null;

				// The final open check orders frame admission with terminal election.
				// Only an admitted frame can start a write deadline or reach the socket.
				boolean frameAdmitted = sseConnection.lifecycle.isOpen();
				try {
					if (frameAdmitted) {
						writeTimeoutTask = scheduleWriteDeadline(sseConnection, requestHandlerTimeoutScheduler, writeOutcome);
						writeFully(clientSocketChannel, byteBuffer);
					} else
						writeThrowable = new ClosedChannelException();
				} catch (Throwable t) {
					writeThrowable = t;
				} finally {
					writeOutcome.compareAndSet(null, SseWriteOutcome.completed());
					cancelTimeout(writeTimeoutTask);
					SocketTimeoutException timeoutFailure = requireNonNull(writeOutcome.get()).timeoutFailure();
					if (timeoutFailure != null
							&& (writeThrowable == null || socketFailureCause(writeThrowable) instanceof ClosedChannelException)) {
						writeThrowable = timeoutFailure;
					}

					Duration writeDuration = Duration.ofNanos(Math.max(0L,
							System.nanoTime() - writeStartedNanos));
					Throwable writeThrowableSnapshot = socketFailureCause(writeThrowable);
					if (frameAdmitted && writeThrowableSnapshot != null)
						terminateAfterWriteFailure(sseConnection, requireNonNull(writeThrowable));
					Duration deliveryLagSnapshot = deliveryLag;
					Integer payloadByteCountSnapshot = payloadByteCount;
					Integer queueDepthSnapshot = queueDepth;

					if (sseEvent != null) {
						if (writeThrowableSnapshot != null) {
							try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
								getLifecycleObserver().didFailToWriteSseEvent(connectionSnapshot, sseEvent, writeDuration, writeThrowableSnapshot);
							} catch (Throwable t) {
								safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_WRITE_SSE_FAILED, format("An exception occurred while invoking %s::didFailToWriteSseEvent", LifecycleObserver.class.getSimpleName()))
										.throwable(t)
										.build());
							}

							safelyCollectMetrics(
									"An exception occurred while invoking MetricsCollector::didFailToWriteSseEvent",
									connectionRequest,
									connectionResourceMethod,
									(metricsCollector) -> metricsCollector.didFailToWriteSseEvent(
											connectionSnapshot,
											sseEvent,
											writeDuration,
											writeThrowableSnapshot,
											deliveryLagSnapshot,
											payloadByteCountSnapshot,
											queueDepthSnapshot));
						} else {
							try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
								getLifecycleObserver().didWriteSseEvent(connectionSnapshot, sseEvent, writeDuration);
							} catch (Throwable t) {
								safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_WRITE_SSE_FAILED, format("An exception occurred while invoking %s::didWriteSseEvent", LifecycleObserver.class.getSimpleName()))
										.throwable(t)
										.build());
							}

							safelyCollectMetrics(
									"An exception occurred while invoking MetricsCollector::didWriteSseEvent",
									connectionRequest,
									connectionResourceMethod,
									(metricsCollector) -> metricsCollector.didWriteSseEvent(
											connectionSnapshot,
											sseEvent,
											writeDuration,
											deliveryLagSnapshot,
											payloadByteCountSnapshot,
											queueDepthSnapshot));
						}
					} else if (sseComment != null) {
						if (writeThrowableSnapshot != null) {
							try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
								getLifecycleObserver().didFailToWriteSseComment(connectionSnapshot, sseComment, writeDuration, writeThrowableSnapshot);
							} catch (Throwable t) {
								safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_WRITE_SSE_COMMENT_FAILED, format("An exception occurred while invoking %s::didFailToWriteSseComment", LifecycleObserver.class.getSimpleName()))
										.throwable(t)
										.build());
							}

							safelyCollectMetrics(
									"An exception occurred while invoking MetricsCollector::didFailToWriteSseComment",
									connectionRequest,
									connectionResourceMethod,
									(metricsCollector) -> metricsCollector.didFailToWriteSseComment(
											connectionSnapshot,
											sseComment,
											writeDuration,
											writeThrowableSnapshot,
											deliveryLagSnapshot,
											payloadByteCountSnapshot,
											queueDepthSnapshot));
						} else {
							try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
								getLifecycleObserver().didWriteSseComment(connectionSnapshot, sseComment, writeDuration);
							} catch (Throwable t) {
								safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_WRITE_SSE_COMMENT_FAILED, format("An exception occurred while invoking %s::didWriteSseComment", LifecycleObserver.class.getSimpleName()))
										.throwable(t)
										.build());
							}

							safelyCollectMetrics(
									"An exception occurred while invoking MetricsCollector::didWriteSseComment",
									connectionRequest,
									connectionResourceMethod,
									(metricsCollector) -> metricsCollector.didWriteSseComment(
											connectionSnapshot,
											sseComment,
											writeDuration,
											deliveryLagSnapshot,
											payloadByteCountSnapshot,
											queueDepthSnapshot));
						}
					}

					if (frameAdmitted && writeThrowableSnapshot != null)
						recordWriteTransportFailure(requireNonNull(writeThrowable));
				}

				if (writeThrowable != null) {
					throwable = writeThrowable;
					if (writeThrowable instanceof InterruptedException)
						Thread.currentThread().interrupt();
					break;
				}
			}
		} catch (Throwable t) {
			throwable = t;
			if (t instanceof InterruptedException)
				Thread.currentThread().interrupt();
		} finally {
			terminateConnection(registration, channelLock, throwable);
		}
	}

	/**
	 * Writes one event group that the writer has taken from the queue: one final open check, one write
	 * deadline and one socket write for all of its frames. Lifecycle and metrics callbacks still run once
	 * for each event.
	 *
	 * @return the write failure that ends this connection's writer, or {@code null} if every frame was written
	 */
	private @Nullable Throwable writeSseEventGroup(@NonNull DefaultSseConnection sseConnection,
			@NonNull SocketChannel clientSocketChannel,
			DefaultSseConnection.@NonNull PreSerializedGroup preSerializedGroup,
			long enqueuedAtNanos,
			@Nullable TimeoutScheduler requestHandlerTimeoutScheduler) {
		requireNonNull(sseConnection);
		requireNonNull(preSerializedGroup);

		SseConnection connectionSnapshot = sseConnection.getSnapshot();
		Request connectionRequest = connectionSnapshot.getRequest();
		ResourceMethod connectionResourceMethod = connectionSnapshot.getResourceMethod();
		int eventCount = preSerializedGroup.getEventCount();
		// The group left the queue as one element, but its events after the first still count as pending
		// writes, as they would if queued separately. Each stops counting when the frame before it has been
		// accepted by the socket, which is when the writer would have taken it from the queue.
		int[] pendingEventsHeld = {eventCount - 1};
		// The events whose will-write callbacks ran. Each of them gets one did-write or failed-write callback.
		int announcedCount = eventCount;

		for (int i = 0; i < eventCount; i++) {
			// A connection that closed during an earlier callback will not admit the group. As for events
			// queued separately behind a failed write, the rest report nothing.
			if (i > 0 && !sseConnection.lifecycle.isOpen()) {
				announcedCount = i;
				break;
			}

			SseEvent sseEvent = preSerializedGroup.getSseEvent(i);

			try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
				getLifecycleObserver().willWriteSseEvent(connectionSnapshot, sseEvent);
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_WRITE_SSE_FAILED, format("An exception occurred while invoking %s::willWriteSseEvent", LifecycleObserver.class.getSimpleName()))
						.throwable(t)
						.build());
			}

			safelyCollectMetrics(
					"An exception occurred while invoking MetricsCollector::willWriteSseEvent",
					connectionRequest,
					connectionResourceMethod,
					(metricsCollector) -> metricsCollector.willWriteSseEvent(connectionSnapshot, sseEvent));
		}

		Duration deliveryLag = enqueuedAtNanos > 0L
				? Duration.ofNanos(Math.max(0L, System.nanoTime() - enqueuedAtNanos)) : null;
		int pendingWrites = sseConnection.getPendingWriteCount();
		int queueDepthBehindGroup = Math.max(0, pendingWrites - pendingEventsHeld[0]);
		ByteBuffer byteBuffer = ByteBuffer.wrap(preSerializedGroup.getPayloadBytes());

		long writeStartedNanos = System.nanoTime();
		Throwable writeThrowable = null;
		AtomicReference<@Nullable SseWriteOutcome> writeOutcome = new AtomicReference<>();
		TimeoutScheduler.ScheduledTask writeTimeoutTask = null;

		// The final open check orders admission of the whole group with terminal election.
		// Only an admitted group can start its one write deadline or reach the socket.
		boolean groupAdmitted = sseConnection.lifecycle.isOpen();

		try {
			if (groupAdmitted) {
				writeTimeoutTask = scheduleWriteDeadline(sseConnection, requestHandlerTimeoutScheduler, writeOutcome);
				writeGroupFully(clientSocketChannel, byteBuffer, sseConnection, preSerializedGroup, pendingEventsHeld);
			} else
				writeThrowable = new ClosedChannelException();
		} catch (Throwable t) {
			writeThrowable = t;
		} finally {
			// Whatever the outcome, nothing of this group is pending any longer.
			sseConnection.releaseGroupSurplus(pendingEventsHeld[0]);
			pendingEventsHeld[0] = 0;
			writeOutcome.compareAndSet(null, SseWriteOutcome.completed());
			cancelTimeout(writeTimeoutTask);
			SocketTimeoutException timeoutFailure = requireNonNull(writeOutcome.get()).timeoutFailure();
			if (timeoutFailure != null
					&& (writeThrowable == null || socketFailureCause(writeThrowable) instanceof ClosedChannelException)) {
				writeThrowable = timeoutFailure;
			}

			Duration writeDuration = Duration.ofNanos(Math.max(0L,
					System.nanoTime() - writeStartedNanos));
			Throwable writeThrowableSnapshot = socketFailureCause(writeThrowable);
			if (groupAdmitted && writeThrowableSnapshot != null)
				terminateAfterWriteFailure(sseConnection, requireNonNull(writeThrowable));

			// On failure, the frame in flight is the first one the socket did not accept in full, or the
			// last frame when the failure was elected after every byte was accepted. Earlier frames were
			// written; the frame in flight and those after it were not.
			int firstFailedIndex = eventCount;
			if (writeThrowableSnapshot != null) {
				int acceptedBytes = byteBuffer.position();
				firstFailedIndex = eventCount - 1;
				for (int i = 0; i < eventCount; i++) {
					if (preSerializedGroup.getFrameEndOffset(i) > acceptedBytes) {
						firstFailedIndex = i;
						break;
					}
				}
			}

			for (int i = 0; i < announcedCount; i++) {
				SseEvent sseEvent = preSerializedGroup.getSseEvent(i);
				Duration deliveryLagSnapshot = deliveryLag;
				Integer payloadByteCountSnapshot = preSerializedGroup.getFrameByteCount(i);
				// As for separately queued events, the events still to be written count as pending. A group
				// that was not admitted reports the count as read, as a single event in that position does.
				Integer queueDepthSnapshot = groupAdmitted ? queueDepthBehindGroup + (eventCount - 1 - i) : pendingWrites;

				if (i >= firstFailedIndex) {
					Throwable frameFailure = requireNonNull(writeThrowableSnapshot);

					try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
						getLifecycleObserver().didFailToWriteSseEvent(connectionSnapshot, sseEvent, writeDuration, frameFailure);
					} catch (Throwable t) {
						safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_WRITE_SSE_FAILED, format("An exception occurred while invoking %s::didFailToWriteSseEvent", LifecycleObserver.class.getSimpleName()))
								.throwable(t)
								.build());
					}

					safelyCollectMetrics(
							"An exception occurred while invoking MetricsCollector::didFailToWriteSseEvent",
							connectionRequest,
							connectionResourceMethod,
							(metricsCollector) -> metricsCollector.didFailToWriteSseEvent(
									connectionSnapshot,
									sseEvent,
									writeDuration,
									frameFailure,
									deliveryLagSnapshot,
									payloadByteCountSnapshot,
									queueDepthSnapshot));
				} else {
					try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
						getLifecycleObserver().didWriteSseEvent(connectionSnapshot, sseEvent, writeDuration);
					} catch (Throwable t) {
						safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_WRITE_SSE_FAILED, format("An exception occurred while invoking %s::didWriteSseEvent", LifecycleObserver.class.getSimpleName()))
								.throwable(t)
								.build());
					}

					safelyCollectMetrics(
							"An exception occurred while invoking MetricsCollector::didWriteSseEvent",
							connectionRequest,
							connectionResourceMethod,
							(metricsCollector) -> metricsCollector.didWriteSseEvent(
									connectionSnapshot,
									sseEvent,
									writeDuration,
									deliveryLagSnapshot,
									payloadByteCountSnapshot,
									queueDepthSnapshot));
				}
			}

			if (groupAdmitted && writeThrowableSnapshot != null)
				recordWriteTransportFailure(requireNonNull(writeThrowable));
		}

		return writeThrowable;
	}

	private void terminateAfterWriteFailure(@NonNull DefaultSseConnection connection, @NonNull Throwable failure) {
		connection.lifecycle.terminate(isStopping() ? StreamTerminationReason.SERVER_STOPPING
				: isRemoteClose(failure) ? StreamTerminationReason.CLIENT_DISCONNECTED
				: StreamTerminationReason.WRITE_FAILED, socketFailureCause(failure));
	}

	private void terminateConnection(@NonNull ClientSocketChannelRegistration registration,
			@NonNull ReentrantLock channelLock, @Nullable Throwable throwable) {
		terminateConnection(registration.sseConnection(), registration, channelLock, throwable);
	}

	private void terminateConnection(@NonNull DefaultSseConnection sseConnection,
			@Nullable ClientSocketChannelRegistration registration,
			@NonNull ReentrantLock channelLock, @Nullable Throwable throwable) {
		requireNonNull(sseConnection);
		requireNonNull(channelLock);
		if (!sseConnection.terminationNotified.compareAndSet(false, true))
			return;
		// This path is also used when shutdown wins before a connection worker starts.
		// Every stream termination delivered here has a matching establishment event.
		notifyDidEstablishSseConnection(sseConnection);

		SseConnection connectionSnapshot = sseConnection.getSnapshot();
		Request connectionRequest = connectionSnapshot.getRequest();
		ResourceMethod connectionResourceMethod = connectionSnapshot.getResourceMethod();
		SocketChannel clientSocketChannel = sseConnection.getSocketChannel();

		StreamTerminationReason terminationReason =
				sseConnection.getTerminationReason().orElse(null);

		if (terminationReason == null) {
			if (isStopping())
				terminationReason = StreamTerminationReason.SERVER_STOPPING;
			else if (isRemoteClose(throwable))
				terminationReason = StreamTerminationReason.CLIENT_DISCONNECTED;
			else if (throwable != null)
				terminationReason = StreamTerminationReason.WRITE_FAILED;
			else
				terminationReason = StreamTerminationReason.UNKNOWN;

			sseConnection.setTerminationReason(terminationReason);
		}

		sseConnection.lifecycle.terminate(terminationReason, socketFailureCause(throwable));
		// Publish the outcome before the fallback close wakes the peer-close reader.
		try {
			channelLock.lock();
			try {
				clientSocketChannel.close();
			} finally {
				channelLock.unlock();
			}
		} catch (Exception exception) {
			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to close Server-Sent Event connection socket channel")
					.throwable(exception)
					.build());
		}

		StreamTermination electedTermination = sseConnection.lifecycle.termination().orElseThrow();
		StreamTerminationReason effectiveTerminationReason = electedTermination.getReason();
		Throwable terminationThrowable = electedTermination.getCause().orElse(null);
		StreamTermination willTermination = StreamTermination
				.with(effectiveTerminationReason, Duration.between(sseConnection.getEstablishedAt(), Instant.now()))
				.cause(terminationThrowable)
				.build();

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().willTerminateSseConnection(
					connectionSnapshot,
					willTermination);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_TERMINATE_SSE_CONNECTION_FAILED, format("An exception occurred while invoking %s::willTerminateSseConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::willTerminateSseConnection",
				connectionRequest,
				connectionResourceMethod,
				(metricsCollector) -> metricsCollector.willTerminateSseConnection(
						connectionSnapshot,
						willTermination));

		if (registration != null) {
			try {
				registration.broadcaster().unregisterSseConnection(sseConnection, false);
			} catch (Throwable t) {
				safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Unable to de-register Server-Sent Event connection")
						.throwable(t)
						.build());
			}

			// Cleanup empty broadcaster
			maybeCleanupBroadcaster(registration.broadcaster());
		}

		Instant connectionFinished = Instant.now();
		Duration connectionDuration = Duration.between(
				sseConnection.getEstablishedAt(),
				connectionFinished);
		StreamTermination didTermination = StreamTermination
				.with(effectiveTerminationReason, connectionDuration)
				.cause(terminationThrowable)
				.build();

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didTerminateSseConnection(
					connectionSnapshot,
					didTermination);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_TERMINATE_SSE_CONNECTION_FAILED, format("An exception occurred while invoking %s::didTerminateSseConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didTerminateSseConnection",
				connectionRequest,
				connectionResourceMethod,
				(metricsCollector) -> metricsCollector.didTerminateSseConnection(
						connectionSnapshot,
						didTermination));
	}

	private void closeSocketChannel(@NonNull SocketChannel clientSocketChannel,
																	@NonNull ReentrantLock channelLock) {
		requireNonNull(clientSocketChannel);
		requireNonNull(channelLock);

		try {
			channelLock.lock();
			try {
				clientSocketChannel.close();
			} finally {
				channelLock.unlock();
			}
		} catch (IOException ignored) {
			// Nothing to do
		}
	}


	private byte @NonNull [] createHandshakeHttpResponse(@NonNull HttpRequestResult requestResult) throws IOException {
		return createHandshakeHttpResponse(requestResult, false);
	}


	private byte @NonNull [] createHandshakeHttpResponse(@NonNull HttpRequestResult requestResult,
			boolean headRequest) throws IOException {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			return materializeHandshakeHttpResponse(requestResult, headRequest);
		}
	}


	private byte @NonNull [] materializeHandshakeHttpResponse(@NonNull HttpRequestResult requestResult,
			boolean headRequest) throws IOException {
		requireNonNull(requestResult);

		MarshaledResponse marshaledResponse = requestResult.getMarshaledResponse();
		SseHandshakeResult sseHandshakeResult = requestResult.getSseHandshakeResult().orElse(null);
		boolean hasDate = !marshaledResponse.getHeaders().getOrDefault("Date", List.of()).isEmpty();
		boolean bodyMaterializationStarted = false;
		byte[] serializedResponse;

		// Shared buffer for building the header section
		try (ByteArrayOutputStream outputStream = new ByteArrayOutputStream(1024);
				 OutputStreamWriter outputStreamWriter = new OutputStreamWriter(outputStream, StandardCharsets.ISO_8859_1);
				 PrintWriter printWriter = new PrintWriter(outputStreamWriter, false)) {
			if (marshaledResponse.getStatusCode() < 200 || marshaledResponse.getStatusCode() > 599)
				throw new IllegalStateException("Final HTTP response status code must be between 200 and 599.");
			if (!(sseHandshakeResult instanceof SseHandshakeResult.Accepted) && marshaledResponse.isStreaming())
				throw new IllegalArgumentException("SSE handshake rejection responses require a finite body");

			if (sseHandshakeResult instanceof SseHandshakeResult.Accepted accepted) {
				Soklet.validateAcceptedSseHeaders(accepted.getHeaders());
				Soklet.validateAcceptedSseHeaders(marshaledResponse.getHeaders());

				// HTTP status line
				printWriter.print("HTTP/1.1 200 OK\r\n");

					// Write headers, ignoring illegal ones
					for (Entry<String, List<String>> entry : marshaledResponse.getHeaders().entrySet()) {
						String headerName = entry.getKey();

						if (headerName == null)
							continue;

						List<String> values = entry.getValue();
						if (values == null || values.isEmpty())
							continue;

						List<String> normalizedValues = normalizeHeaderValues(values);
						if (normalizedValues.isEmpty())
							continue;

						for (String value : normalizedValues)
							printWriter.printf("%s: %s\r\n", headerName, value);
					}

				// Emit cookies (one header per cookie)
				for (ResponseCookie cookie : marshaledResponse.getCookies())
					printWriter.printf("Set-Cookie: %s\r\n", cookie.toSetCookieHeaderRepresentation());

				// Terminate header section
				if (!hasDate)
					printWriter.print("Date: " + HttpDate.currentSecondHeaderValue() + "\r\n");
				printWriter.print("\r\n");
				printWriter.flush();

				// No body for SSE handshakes
				serializedResponse = outputStream.toByteArray();
			} else if (sseHandshakeResult == null || sseHandshakeResult instanceof SseHandshakeResult.Rejected) {
				// Status line
				int statusCode = marshaledResponse.getStatusCode();
				String reasonPhrase = StatusCode.fromStatusCode(statusCode).map(StatusCode::getReasonPhrase).orElse("");

				printWriter.print("HTTP/1.1 " + statusCode + " " + reasonPhrase + "\r\n");

				// This transport writes one finite body and closes the connection.
				Set<String> transportOwnedHeaderNames = Utilities.closingResponseTransportHeaders(marshaledResponse);
				boolean hasResponseDate = hasDate && !transportOwnedHeaderNames.contains("date");

					for (Entry<String, List<String>> entry : marshaledResponse.getHeaders().entrySet()) {
						String headerName = entry.getKey();

						if (headerName == null)
							continue;

					String lowercaseHeaderName = headerName.toLowerCase(Locale.ENGLISH);

					if (transportOwnedHeaderNames.contains(lowercaseHeaderName))
						continue;

						List<String> headerValues = entry.getValue();
						if (headerValues == null || headerValues.isEmpty())
							continue;

						List<String> normalizedValues = normalizeHeaderValues(headerValues);
						if (normalizedValues.isEmpty())
							continue;

						for (String headerValue : normalizedValues)
							printWriter.printf("%s: %s\r\n", headerName, headerValue);
					}

				if (!transportOwnedHeaderNames.contains("set-cookie")) {
					for (ResponseCookie cookie : marshaledResponse.getCookies())
						printWriter.printf("Set-Cookie: %s\r\n", cookie.toSetCookieHeaderRepresentation());
				}

				boolean bodyAllowed = !headRequest && statusCode >= 200 && statusCode != 204 && statusCode != 205 && statusCode != 304;
				// Materialization closes owned channels even when reading fails. All
				// other exits below release an unconsumed owned body.
				bodyMaterializationStarted = bodyAllowed;
				byte[] body = bodyAllowed ? marshaledResponse.bodyBytesOrNull() : null;
				int bodyLength = (body == null ? 0 : body.length);

				// Replace application framing with the actual length, including empty bodies.
				if (!headRequest && statusCode >= 200 && statusCode != 204 && statusCode != 304)
					printWriter.print("Content-Length: " + bodyLength + "\r\n");

				printWriter.printf("Connection: %s\r\n", Utilities.closingResponseConnection(statusCode));

				// End headers
				if (!hasResponseDate)
					printWriter.print("Date: " + HttpDate.currentSecondHeaderValue() + "\r\n");
				printWriter.print("\r\n");
				printWriter.flush();

				// Write headers + body
				if (body != null && body.length > 0)
					outputStream.write(body);

				serializedResponse = outputStream.toByteArray();
			} else {
				throw new IllegalStateException(format("Unsupported %s: %s", SseHandshakeResult.class.getSimpleName(), sseHandshakeResult));
			}
		} catch (IOException | RuntimeException | Error failure) {
			if (!bodyMaterializationStarted) {
				try {
					marshaledResponse.close();
				} catch (RuntimeException | Error cleanupFailure) {
					if (!sameInstance(failure, cleanupFailure))
						failure.addSuppressed(cleanupFailure);
				}
			}
			throw failure;
		}
		if (!bodyMaterializationStarted)
			marshaledResponse.close();
		return serializedResponse;
	}

	@NonNull
	private static List<@NonNull String> normalizeHeaderValues(@NonNull List<@NonNull String> values) {
		return List.copyOf(requireNonNull(values));
	}


	private static byte @NonNull [] createFailsafeHandshakeHttpResponse(@NonNull StatusCode statusCode) {
		return createFailsafeHandshakeHttpResponse(statusCode, false);
	}


	private static byte @NonNull [] createFailsafeHandshakeHttpResponse(@NonNull StatusCode statusCode,
			boolean headRequest) {
		requireNonNull(statusCode);

		String reasonPhrase = statusCode.getReasonPhrase();
		String body = format("HTTP %s: %s", statusCode.getStatusCode(), reasonPhrase);
		byte[] bodyBytes = headRequest ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);

		String response =
				"HTTP/1.1 " + statusCode.getStatusCode() + " " + reasonPhrase + "\r\n" +
						"Content-Type: text/plain; charset=UTF-8\r\n" +
						(headRequest ? "" : "Content-Length: " + bodyBytes.length + "\r\n") +
						"Connection: close\r\n" +
						"Date: " + HttpDate.currentSecondHeaderValue() + "\r\n" +
						"\r\n";

		byte[] headerBytes = response.getBytes(StandardCharsets.UTF_8);

		// Combine headers + body into a single byte array
		byte[] combined = new byte[headerBytes.length + bodyBytes.length];
		System.arraycopy(headerBytes, 0, combined, 0, headerBytes.length);
		System.arraycopy(bodyBytes, 0, combined, headerBytes.length, bodyBytes.length);
		return combined;
	}

	static @NonNull MarshaledResponse describeFailsafeHandshakeResponse(@NonNull StatusCode statusCode, boolean headRequest) {
		byte[] body = headRequest ? new byte[0] : format("HTTP %s: %s", statusCode.getStatusCode(), statusCode.getReasonPhrase())
				.getBytes(StandardCharsets.UTF_8);
		return MarshaledResponse.withStatusCode(statusCode.getStatusCode()).body(body)
				.headers(Map.of("Content-Type", List.of("text/plain; charset=UTF-8"), "Connection", List.of("close"))).build();
	}

	private void writeHandshakeFully(@NonNull SocketChannel channel, byte @NonNull [] bytes) throws IOException {
		if (getWriteTimeout().isZero()) {
			writeFully(channel, bytes);
			return;
		}
		TimeoutScheduler scheduler = getRequestHandlerTimeoutScheduler().orElse(null);
		if (scheduler == null || scheduler.isShutdown()) {
			closeAcceptedSocketChannel(channel);
			ClosedChannelException refusal = new ClosedChannelException();
			if (this.stopping)
				throw new HandshakeWriterStoppedException(refusal);
			throw refusal;
		}
		TimeoutScheduler.ScheduledTask timeout;
		// The writer and deadline atomically elect completion. A timer that
		// loses cannot close a successfully handed-off connection.
		AtomicInteger writeOutcome = new AtomicInteger(0); // active, finished, timed out
		try {
			timeout = scheduler.schedule(() -> {
				if (writeOutcome.compareAndSet(0, 2)) closeAcceptedSocketChannel(channel);
			}, getWriteTimeout());
		} catch (RejectedExecutionException shutdownRace) {
			closeAcceptedSocketChannel(channel);
			IOException refusal = new IOException("The SSE handshake writer stopped before response delivery", shutdownRace);
			if (this.stopping)
				throw new HandshakeWriterStoppedException(refusal);
			throw refusal;
		}
		IOException writeFailure = null;
		try { writeFully(channel, bytes); }
		catch (IOException failure) { writeFailure = failure; }
		finally {
			writeOutcome.compareAndSet(0, 1);
			cancelTimeout(timeout);
		}
		Throwable failureCause = socketFailureCause(writeFailure);
		if (writeOutcome.get() == 2 && (writeFailure == null || failureCause instanceof ClosedChannelException)) {
			SocketTimeoutException timeoutFailure = new SocketTimeoutException("SSE handshake response write timed out");
			if (failureCause != null) timeoutFailure.initCause(failureCause);
			throw timeoutFailure;
		}
		if (writeFailure != null) throw writeFailure;
	}

	private static boolean isLineBreakChar(char c) {
		// The EventSource wire grammar recognizes only CR, LF and CRLF as line
		// endings.  Java's broader notion of a line separator would corrupt valid
		// payload characters such as U+0085, U+2028 and U+2029.
		return c == '\n' || c == '\r';
	}

	private static void writeFully(@NonNull SocketChannel socketChannel,
																  byte @NonNull [] bytes) throws IOException {
		requireNonNull(socketChannel);
		requireNonNull(bytes);

		writeFully(socketChannel, ByteBuffer.wrap(bytes));
	}

	private void cancelTimeout(TimeoutScheduler.@Nullable ScheduledTask timeoutTask) {
		if (timeoutTask != null)
			timeoutTask.cancel();
	}

	@NonNull
	protected static String formatCommentForResponse(@NonNull String comment) {
		requireNonNull(comment);

		if (comment.isEmpty())
			return HEARTBEAT_COMMENT_PAYLOAD;

		StringBuilder stringBuilder = new StringBuilder(DEFAULT_SSE_BUILDER_CAPACITY);
		int len = comment.length();
		int start = 0;

		for (int i = 0; i < len; i++) {
			char c = comment.charAt(i);

			if (isLineBreakChar(c)) {
				appendCommentLine(stringBuilder, comment, start, i);

				if (c == '\r' && (i + 1) < len && comment.charAt(i + 1) == '\n')
					i++;

				start = i + 1;
			}
		}

		appendCommentLine(stringBuilder, comment, start, len);
		stringBuilder.append('\n');

		return stringBuilder.toString();
	}

	private static void appendCommentLine(@NonNull StringBuilder stringBuilder,
																				@NonNull String comment,
																				int start,
																				int end) {
		stringBuilder.append(':');

		if (end > start)
			stringBuilder.append(' ').append(comment, start, end);

		stringBuilder.append('\n');
	}

	@NonNull
	private static String formatSseEventForResponse(@NonNull SseEvent sseEvent,
																												 @NonNull StringBuilder sb) {
		requireNonNull(sseEvent);
		requireNonNull(sb);

		sb.setLength(0);
		boolean hasField = false;

		// 1. Event Name
		String event = sseEvent.getEvent().orElse(null);
		if (event != null) {
			sb.append("event: ").append(event).append('\n');
			hasField = true;
		}

		// 2. ID
		String id = sseEvent.getId().orElse(null);
		if (id != null) {
			sb.append("id: ").append(id).append('\n');
			hasField = true;
		}

		// 3. Retry
		Duration retry = sseEvent.getRetry().orElse(null);

		if (retry != null) {
			sb.append("retry: ").append(retry.toMillis()).append('\n');
			hasField = true;
		}

		// 4. Data
		// We perform a manual scan to avoid Regex compilation and array allocation.
		String data = sseEvent.getData().orElse(null);

		if (data != null) {
			hasField = true;
			int len = data.length();

			if (len == 0) {
				// Emulates split behavior on empty string: produces one empty "data:" line
				sb.append("data: \n");
			} else {
				int start = 0;

				for (int i = 0; i < len; i++) {
					char c = data.charAt(i);

					if (isLineBreakChar(c)) {
						// Append the current segment
						sb.append("data: ").append(data, start, i).append('\n');

						// Handle CRLF (\r\n) by skipping the next char if it is \n
						if (c == '\r' && (i + 1) < len && data.charAt(i + 1) == '\n') {
							i++;
						}
						start = i + 1;
					}
				}

				// Append the final segment.
				// If the string ended with a newline, 'start' will equal 'len'.
				// string.substring(len, len) returns "", so we get "data: \n".
				// This emulates the behavior of data.split("\\R", -1) which
				// preserves trailing empty strings.
				sb.append("data: ").append(data, start, len).append('\n');
			}
		}

		// Per SSE spec, an event with no fields is a keep-alive comment.
		if (!hasField)
			return HEARTBEAT_COMMENT_PAYLOAD;

		// Terminate the block
		sb.append('\n');

		return sb.toString();
	}

	// We deliberately don't explicitly implement the SseConnection interface - we never want a direct ref to this to leak out to clients.
	@ThreadSafe
	private static final class DefaultSseConnection /* implements SseConnection */ {
		@NonNull
		private final BlockingQueue<@NonNull WriteQueueElement> writeQueue;
		private final int queueCapacity;
		// Written while holding the lifecycle's open-state lock or after termination has excluded all writers.
		private @Nullable ArrayDeque<@NonNull WriteQueueElement> replayBroadcasts;
		// Events held in replayBroadcasts beyond one for each of its elements. Guarded as replayBroadcasts is.
		private int replayGroupSurplus;
		// Pending writes beyond one for each element of writeQueue: an event group is one element but each of
		// its events counts as one pending write. Raised under the open-state lock before the group is offered.
		// The writer lowers it as the group's frames are accepted by the socket, so pending writes are counted
		// as they are for the same events queued separately.
		private final @NonNull AtomicInteger groupSurplus = new AtomicInteger();
		private @Nullable SseReplayOverflowException replayOverflow;
		private @Nullable Runnable replayRegistrationCleanup;
		@NonNull
		private final Instant establishedAt;
		@NonNull
		private final SocketChannel socketChannel;
		@NonNull
		private final AtomicBoolean closing;
		@NonNull
		private final AtomicReference<@Nullable StreamTerminationReason> terminationReason;
		@NonNull
		private final SseConnectionSnapshot snapshot;
		private final @NonNull AtomicBoolean establishmentNotified = new AtomicBoolean();
		private final @NonNull AtomicBoolean terminationNotified = new AtomicBoolean();
		private final @NonNull AtomicBoolean disconnectMonitorStarted = new AtomicBoolean();
		private final @NonNull ManagedSseLifecycle lifecycle;

		@ThreadSafe
		static final class PreSerializedPayload {
			@Nullable
			private final SseEvent sseEvent;
			@Nullable
			private final SseComment sseComment;

			private final byte @NonNull [] payloadBytes;

			PreSerializedPayload(@Nullable SseEvent sseEvent,
													 @Nullable SseComment sseComment,
													  byte @NonNull [] payloadBytes) {
				if (sseEvent == null && sseComment == null)
					throw new IllegalStateException("Must provide either a server-sent event or a comment");

				if (sseEvent != null && sseComment != null)
					throw new IllegalStateException("Must provide either a server-sent event or a comment; not both");

				this.sseEvent = sseEvent;
				this.sseComment = sseComment;
				this.payloadBytes = requireNonNull(payloadBytes);
			}

			@Nullable
			public SseEvent getSseEvent() {
				return this.sseEvent;
			}

			@Nullable
			public SseComment getSseComment() {
				return this.sseComment;
			}


			public byte @NonNull [] getPayloadBytes() {
				return this.payloadBytes;
			}
		}

		/** Two or more encoded events that are admitted and written as one unit. */
		@ThreadSafe
		static final class PreSerializedGroup {
			private final @NonNull SseEvent @NonNull [] sseEvents;
			private final int @NonNull [] frameEndOffsets;
			private final @NonNull Integer @NonNull [] frameByteCounts;
			private final byte @NonNull [] payloadBytes;

			PreSerializedGroup(@NonNull PreSerializedPayload @NonNull [] payloads) {
				requireNonNull(payloads);
				if (payloads.length < 2)
					throw new IllegalStateException("An event group must hold at least two events");

				SseEvent[] sseEvents = new SseEvent[payloads.length];
				int[] frameEndOffsets = new int[payloads.length];
				Integer[] frameByteCounts = new Integer[payloads.length];
				int totalBytes = 0;

				for (int i = 0; i < payloads.length; i++) {
					SseEvent sseEvent = payloads[i].getSseEvent();
					if (sseEvent == null)
						throw new IllegalStateException("An event group can hold only server-sent events");
					sseEvents[i] = sseEvent;
					totalBytes = Math.addExact(totalBytes, payloads[i].getPayloadBytes().length);
					frameEndOffsets[i] = totalBytes;
					frameByteCounts[i] = payloads[i].getPayloadBytes().length;
				}

				byte[] payloadBytes = new byte[totalBytes];
				for (int i = 0; i < payloads.length; i++) {
					byte[] frame = payloads[i].getPayloadBytes();
					System.arraycopy(frame, 0, payloadBytes, frameEndOffsets[i] - frame.length, frame.length);
				}

				this.sseEvents = sseEvents;
				this.frameEndOffsets = frameEndOffsets;
				this.frameByteCounts = frameByteCounts;
				this.payloadBytes = payloadBytes;
			}

			int getEventCount() {
				return this.sseEvents.length;
			}

			@NonNull
			SseEvent getSseEvent(int index) {
				return this.sseEvents[index];
			}

			/** The offset in {@link #getPayloadBytes()} just past the frame at {@code index}. */
			int getFrameEndOffset(int index) {
				return this.frameEndOffsets[index];
			}

			@NonNull
			Integer getFrameByteCount(int index) {
				return this.frameByteCounts[index];
			}

			byte @NonNull [] getPayloadBytes() {
				return this.payloadBytes;
			}
		}

		@ThreadSafe
		static final class WriteQueueElement {
			@Nullable
			private final PreSerializedPayload preSerializedPayload;
			@Nullable
			private final PreSerializedGroup preSerializedGroup;
			private final boolean poisonPill;
			private final long enqueuedAtNanos;

			private static final @NonNull WriteQueueElement POISON_PILL = new WriteQueueElement(null, true, -1L);

			@NonNull
			public static WriteQueueElement withPreSerializedPayload(@NonNull PreSerializedPayload preSerializedPayload,
																															 long enqueuedAtNanos) {
				requireNonNull(preSerializedPayload);
				return new WriteQueueElement(preSerializedPayload, false, enqueuedAtNanos);
			}

			@NonNull
			public static WriteQueueElement withPreSerializedGroup(@NonNull PreSerializedGroup preSerializedGroup,
																														 long enqueuedAtNanos) {
				return new WriteQueueElement(requireNonNull(preSerializedGroup), enqueuedAtNanos);
			}

			private WriteQueueElement(@NonNull PreSerializedGroup preSerializedGroup,
																long enqueuedAtNanos) {
				this.preSerializedPayload = null;
				this.preSerializedGroup = preSerializedGroup;
				this.poisonPill = false;
				this.enqueuedAtNanos = enqueuedAtNanos;
			}

			@NonNull
			public static WriteQueueElement poisonPill() {
				return POISON_PILL;
			}

			private WriteQueueElement(@Nullable PreSerializedPayload preSerializedPayload,
																boolean poisonPill,
																long enqueuedAtNanos) {
				if (poisonPill) {
					if (preSerializedPayload != null)
						throw new IllegalStateException("Poison pill cannot include a payload");
				} else {
					if (preSerializedPayload == null)
						throw new IllegalStateException("Must provide a server-sent event or comment payload");
				}

				this.preSerializedPayload = preSerializedPayload;
				this.preSerializedGroup = null;
				this.poisonPill = poisonPill;
				this.enqueuedAtNanos = enqueuedAtNanos;
			}

			@Nullable
			public PreSerializedPayload getPreSerializedPayload() {
				return this.preSerializedPayload;
			}

			@Nullable
			public PreSerializedGroup getPreSerializedGroup() {
				return this.preSerializedGroup;
			}

			/** How many pending writes this element counts as: one for each event it carries. */
			int getPendingWriteCount() {
				PreSerializedGroup group = this.preSerializedGroup;
				return group == null ? 1 : group.getEventCount();
			}

			public long getEnqueuedAtNanos() {
				return this.enqueuedAtNanos;
			}

			public boolean isPoisonPill() {
				return this.poisonPill;
			}
		}

		public DefaultSseConnection(@NonNull Request request,
																						@NonNull ResourceMethod resourceMethod,
																						@Nullable Object clientContext,
																						@NonNull Integer connectionQueueCapacity,
																						@NonNull SocketChannel socketChannel,
																	StreamLifecycleCoordinator.@NonNull Reservation reservation,
																	@NonNull SseTerminationRegistry terminationRegistry) {
			requireNonNull(request);
			requireNonNull(resourceMethod);
			requireNonNull(connectionQueueCapacity);
			requireNonNull(socketChannel);

			this.queueCapacity = connectionQueueCapacity;
			this.writeQueue = connectionQueueCapacity <= 8192
					? new ArrayBlockingQueue<>(connectionQueueCapacity)
					: new LinkedBlockingQueue<>(connectionQueueCapacity);
			this.establishedAt = Instant.now();
			this.socketChannel = socketChannel;
			this.closing = new AtomicBoolean(false);
			this.terminationReason = new AtomicReference<>();
			// Cache off an immutable data-only snapshot.
			// This can be safely exposed to client code without worrying about holding onto internal state (e.g. write queue)
			this.snapshot = new SseConnectionSnapshot(request, resourceMethod, establishedAt, clientContext);
			this.lifecycle = new ManagedSseLifecycle(reservation, () -> {
				// No application code, channel lock, or wait for an initializer/finalizer.
				this.closing.set(true);
				terminationRegistry.remove(this.snapshot);
				this.replayBroadcasts = null;
				if (this.replayRegistrationCleanup != null) {
					this.replayRegistrationCleanup.run();
					this.replayRegistrationCleanup = null;
				}
				this.writeQueue.clear();
				// The events of the groups just discarded are no longer pending either.
				this.groupSurplus.set(0);
				this.replayGroupSurplus = 0;
				boolean poisonQueued = this.writeQueue.offer(WriteQueueElement.poisonPill());
				try {
					this.socketChannel.close();
				} catch (IOException exception) {
					throw new UncheckedIOException("Unable to close terminated SSE connection", exception);
				}
				if (!poisonQueued)
					throw new IllegalStateException("Unable to signal terminated SSE connection writer");
			});
		}

		// Called under lifecycle.whileOpen/runIfOpen. A replay overflow forbids activation,
		// even if a publisher has not yet completed termination outside the lock.
		//
		// Each event of an event group counts as one pending write. A group that does not fit is refused
		// without marking a replay overflow: the caller then offers its events one at a time, which applies
		// the single-event rules below to the event that does not fit.
		private boolean offer(@NonNull WriteQueueElement element, boolean broadcast) {
			int surplus = element.getPendingWriteCount() - 1;
			if (this.replayBroadcasts == null) {
				// A single write with no group ahead of it takes the queue's own bound.
				if (surplus == 0 && this.groupSurplus.get() == 0)
					return this.writeQueue.offer(element);
				return offerCountingEvents(element, surplus);
			}
			if (this.replayOverflow != null)
				throw this.replayOverflow;
			int free = this.writeQueue.remainingCapacity() - this.groupSurplus.get()
					- this.replayBroadcasts.size() - this.replayGroupSurplus;
			if (free <= surplus) {
				if (surplus > 0)
					return false;
				this.replayOverflow = new SseReplayOverflowException();
				throw this.replayOverflow;
			}
			if (broadcast) {
				this.replayBroadcasts.addLast(element);
				this.replayGroupSurplus += surplus;
			} else {
				// Room was proved above under the open-state lock, and the writer only removes.
				if (surplus > 0)
					this.groupSurplus.addAndGet(surplus);
				this.writeQueue.add(element);
			}
			return true;
		}

		private boolean offerCountingEvents(@NonNull WriteQueueElement element, int surplus) {
			if (this.writeQueue.remainingCapacity() - this.groupSurplus.get() <= surplus)
				return false;
			// Publish the surplus first, so that the writer's release can never precede it.
			if (surplus > 0)
				this.groupSurplus.addAndGet(surplus);
			if (this.writeQueue.offer(element))
				return true;
			if (surplus > 0)
				this.groupSurplus.addAndGet(-surplus);
			return false;
		}

		// Called by the writer for events of a group it has taken from the queue.
		private void releaseGroupSurplus(int surplus) {
			// Termination clears the count together with the queue, so a later release stops at zero.
			if (surplus > 0)
				this.groupSurplus.accumulateAndGet(surplus, (held, released) -> Math.max(0, held - released));
		}

		/** Pending application writes, with each event of a queued event group counted separately. */
		private int getPendingWriteCount() {
			return this.writeQueue.size() + this.groupSurplus.get();
		}

		private void finishReplay() {
			if (this.replayOverflow != null)
				throw this.replayOverflow;
			this.groupSurplus.addAndGet(this.replayGroupSurplus);
			this.replayGroupSurplus = 0;
			this.writeQueue.addAll(requireNonNull(this.replayBroadcasts));
			this.replayBroadcasts = null;
			this.replayRegistrationCleanup = null;
		}

		@NonNull
		public Instant getEstablishedAt() {
			return this.establishedAt;
		}

		@NonNull
		public BlockingQueue<@NonNull WriteQueueElement> getWriteQueue() {
			return this.writeQueue;
		}

		@NonNull
		public SocketChannel getSocketChannel() {
			return this.socketChannel;
		}

		@NonNull
		public AtomicBoolean getClosing() {
			return this.closing;
		}

		public void setTerminationReason(@NonNull StreamTerminationReason reason) {
			requireNonNull(reason);
			this.terminationReason.compareAndSet(null, reason);
		}

		@NonNull
		public Optional<@NonNull StreamTerminationReason> getTerminationReason() {
			return Optional.ofNullable(this.terminationReason.get());
		}

		@NonNull
		public SseConnectionSnapshot getSnapshot() {
			return this.snapshot;
		}
	}

	private record ClientSocketChannelRegistration(@NonNull DefaultSseConnection sseConnection,
																	 @NonNull DefaultSseBroadcaster broadcaster,
																	 int initialApplicationWriteCount,
																	 boolean connectionVerificationRequired) {
		public ClientSocketChannelRegistration {
			requireNonNull(sseConnection);
			requireNonNull(broadcaster);
			if (initialApplicationWriteCount < 0)
				throw new IllegalArgumentException(
						"initialApplicationWriteCount must not be negative");
		}
	}

	@NonNull
	private Optional<@NonNull ClientSocketChannelRegistration> registerClientSocketChannel(
			@NonNull DefaultSseConnection sseConnection,
			SseHandshakeResult.@NonNull Accepted handshakeAccepted,
			@NonNull AtomicBoolean connectionSlotReserved) throws Exception {
		Request request = sseConnection.getSnapshot().getRequest();
		ResourcePath resourcePath = request.getResourcePath();
		ResourceMethod resourceMethod = sseConnection.getSnapshot().getResourceMethod();
		ManagedSseLifecycle lifecycle = sseConnection.lifecycle;
		DefaultSseUnicaster sseUnicaster = new DefaultSseUnicaster(
				request, element -> sseConnection.offer(element, false), lifecycle);

		DefaultSseBroadcaster replayBroadcaster = handshakeAccepted.isReplayEnabled() ? lifecycle.whileOpen(() -> {
			sseConnection.replayBroadcasts = new ArrayDeque<>();
			DefaultSseBroadcaster broadcaster = registerConnectionWithBroadcaster(resourcePath, resourceMethod, sseConnection);
			sseConnection.replayRegistrationCleanup = () -> {
				broadcaster.unregisterSseConnection(sseConnection, false);
				maybeCleanupBroadcaster(broadcaster);
			};
			connectionSlotReserved.set(false);
			return broadcaster;
		}) : null;

		boolean initialized;
		try {
			initialized = lifecycle.executeInitializer(() -> {
				sseUnicaster.beginInitializer();
				try {
					SseClientInitializer clientInitializer = handshakeAccepted.getClientInitializer().orElse(null);
					if (clientInitializer != null)
						clientInitializer.initialize(sseUnicaster);
				} finally {
					sseUnicaster.finishInitializer();
				}
			});
		} finally {
			// The stream's interrupt delivery has been fenced by executeInitializer.
			// The termination log can call application code before establishment callbacks run.
			Thread.interrupted();
			lifecycle.restoreForcedEstablishmentInterrupt();
			if (!lifecycle.isOpen())
				logInitializerTermination(sseConnection);
		}
		if (!initialized)
			return Optional.empty();

		// Admit activation only while open. Broadcasts skip any connection
		// canceled concurrently with registration.
		ClientSocketChannelRegistration registration;
		try {
			registration = lifecycle.whileOpen(() -> {
				int initialApplicationWriteCount = sseConnection.getWriteQueue().size();
				DefaultSseBroadcaster broadcaster = replayBroadcaster;
				if (broadcaster == null) {
					broadcaster = registerConnectionWithBroadcaster(resourcePath, resourceMethod, sseConnection);
					connectionSlotReserved.set(false);
				} else {
					sseConnection.finishReplay();
				}
				return new ClientSocketChannelRegistration(sseConnection, broadcaster,
						initialApplicationWriteCount, getVerifyConnectionOnceEstablished());
			});
		} catch (SseReplayOverflowException overflow) {
			lifecycle.terminate(StreamTerminationReason.BACKPRESSURE, overflow);
			throw overflow;
		}
		getIdleBroadcastersByResourcePath().remove(resourcePath, registration.broadcaster());
		return Optional.of(registration);
	}

	private void logInitializerTermination(@NonNull DefaultSseConnection connection) {
		StreamTermination termination = connection.lifecycle.termination().orElse(null);
		if (termination == null || (termination.getReason() != StreamTerminationReason.PRODUCER_FAILED
				&& termination.getReason() != StreamTerminationReason.BACKPRESSURE))
			return;
		if (termination.getReason() == StreamTerminationReason.BACKPRESSURE
				&& termination.getCause().orElse(null) instanceof SseReplayOverflowException)
			return;
		safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
					format("Server-Sent Event initialization terminated: %s", termination.getReason()))
				.throwable(termination.getCause().orElse(null)).request(connection.getSnapshot().getRequest())
				.resourceMethod(connection.getSnapshot().getResourceMethod()).build());
	}

	@ThreadSafe
	protected static class DefaultSseUnicaster implements SseUnicaster {
		private final @NonNull Request request;
		private final @NonNull Predicate<DefaultSseConnection.@NonNull WriteQueueElement> queueOffer;
		private final @NonNull ManagedSseLifecycle lifecycle;
		private final @NonNull Object initializerLock = new Object();
		private boolean initializing;

		DefaultSseUnicaster(@NonNull Request request,
				@NonNull BlockingQueue<DefaultSseConnection.@NonNull WriteQueueElement> writeQueue,
				@NonNull ManagedSseLifecycle lifecycle) {
			// A bare queue counts elements, not events. Refusing groups makes unicastEvents offer each event.
			this(request, element -> element.getPreSerializedGroup() == null && writeQueue.offer(element), lifecycle);
		}

		private DefaultSseUnicaster(@NonNull Request request,
				@NonNull Predicate<DefaultSseConnection.@NonNull WriteQueueElement> queueOffer,
				@NonNull ManagedSseLifecycle lifecycle) {
			this.request = requireNonNull(request);
			this.queueOffer = requireNonNull(queueOffer);
			this.lifecycle = requireNonNull(lifecycle);
		}

		void beginInitializer() {
			synchronized (this.initializerLock) { this.initializing = true; }
		}
		void finishInitializer() {
			synchronized (this.initializerLock) { this.initializing = false; }
		}

		@Override public void unicastEvent(@NonNull SseEvent sseEvent) {
			requireNonNull(sseEvent);
			synchronized (this.initializerLock) { requireInitializingUnderLock(); }
			enqueue(DefaultSseConnection.WriteQueueElement.withPreSerializedPayload(
					preSerializeSseEvent(sseEvent), System.nanoTime()));
		}

		@Override public void unicastEvents(@NonNull List<@NonNull SseEvent> sseEvents) {
			List<SseEvent> events = List.copyOf(requireNonNull(sseEvents));
			if (events.isEmpty())
				return;
			synchronized (this.initializerLock) { requireInitializingUnderLock(); }
			SseEventUnits units = new SseEventUnits(events);
			for (DefaultSseConnection.PreSerializedPayload[] unit = units.next(); unit != null; unit = units.next()) {
				long enqueuedAtNanos = System.nanoTime();
				if (unit.length > 1 && offerGroup(DefaultSseConnection.WriteQueueElement.withPreSerializedGroup(
						new DefaultSseConnection.PreSerializedGroup(unit), enqueuedAtNanos)))
					continue;
				// A single event, or a group that does not fit: the per-event path applies the capacity
				// rules and the failure handling of unicastEvent to the event that does not fit.
				for (DefaultSseConnection.PreSerializedPayload payload : unit)
					enqueue(DefaultSseConnection.WriteQueueElement.withPreSerializedPayload(payload, enqueuedAtNanos));
			}
		}

		private boolean offerGroup(DefaultSseConnection.@NonNull WriteQueueElement element) {
			try {
				synchronized (this.initializerLock) {
					requireInitializingUnderLock();
					return this.lifecycle.whileOpen(() -> this.queueOffer.test(element));
				}
			} catch (SseReplayOverflowException overflow) {
				this.lifecycle.terminate(StreamTerminationReason.BACKPRESSURE, overflow);
				throw overflow;
			}
		}

		@Override public void unicastComment(@NonNull SseComment sseComment) {
			requireNonNull(sseComment);
			synchronized (this.initializerLock) { requireInitializingUnderLock(); }
			enqueue(DefaultSseConnection.WriteQueueElement.withPreSerializedPayload(
					preSerializeSseComment(sseComment), System.nanoTime()));
		}

		@Override @NonNull public ResourcePath getResourcePath() { return this.request.getResourcePath(); }

		private void enqueue(DefaultSseConnection.@NonNull WriteQueueElement element) {
			try {
				synchronized (this.initializerLock) {
					requireInitializingUnderLock();
					if (!this.lifecycle.whileOpen(() -> this.queueOffer.test(element)))
						throw new SseInitializerQueueCapacityExceededException();
				}
			} catch (SseInitializerQueueCapacityExceededException | SseReplayOverflowException overflow) {
				this.lifecycle.terminate(StreamTerminationReason.BACKPRESSURE, overflow);
				throw overflow;
			}
		}

		private void requireInitializingUnderLock() {
			if (!this.initializing)
				throw new IllegalStateException("The SSE unicaster is available only during client initialization");
		}
	}

	protected void maybeCleanupBroadcaster(@NonNull DefaultSseBroadcaster broadcaster) {
		requireNonNull(broadcaster);

		try {
			getBroadcastersByResourcePath().computeIfPresent(broadcaster.getResourcePath(), (path, existingBroadcaster) -> {
						// Only remove if it's the same instance AND empty
						if (sameInstance(existingBroadcaster, broadcaster) && existingBroadcaster.getSseConnections().isEmpty())
							return null;  // Remove the mapping

						return existingBroadcaster; // Keep the mapping
					}
			);
		} catch (Exception e) {
			safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Failed to clean up empty broadcaster")
					.throwable(e)
					.build());
		} finally {
			// Best-effort: ensure idle cache doesn't keep a strong ref to a broadcaster that is (or is about to be) unmapped.
			try {
				getIdleBroadcastersByResourcePath().remove(broadcaster.getResourcePath(), broadcaster);
			} catch (Throwable ignored) {
				// ignore
			}
		}
	}

	@NonNull
	protected Request parseRequest(@NonNull String rawRequest,
																 @Nullable InetSocketAddress remoteAddress)
			throws RequestHeadersTooLargeIOException, RequestTargetTooLongIOException {
		return parseRequest(rawRequest, remoteAddress, null);
	}

	@NonNull
	private Request parseRequest(@NonNull String rawRequest, @Nullable InetSocketAddress remoteAddress,
			AdmissionFence.@Nullable Admission outerAdmission)
			throws RequestHeadersTooLargeIOException, RequestTargetTooLongIOException {
		requireNonNull(rawRequest);

		if (rawRequest.isEmpty())
			throw new IllegalRequestException("Server-Sent Event HTTP request has no data");

		rejectHeadersTooLarge(rawRequest);

		// Example request structure:
		//
		// GET /testing?one=two HTTP/1.1
		// Host: localhost:8081
		// Connection: keep-alive
		// sec-ch-ua-platform: "macOS"
		// Cache-Control: no-cache
		// User-Agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36
		// Accept: text/event-stream
		// sec-ch-ua: "Chromium";v="130", "Google Chrome";v="130", "Not?A_Brand";v="99"
		// sec-ch-ua-mobile: ?0
		// Origin: null
		// Sec-Fetch-Site: cross-site
		// Sec-Fetch-Mode: cors
		// Sec-Fetch-Dest: empty
		// Accept-Encoding: gzip, deflate, br, zstd
		// Accept-Language: en-US,en;q=0.9,fr-CA;q=0.8,fr;q=0.7

		// Server-Sent Event handshakes are GET requests. We only read headers and let Soklet
		// generate a 405 for non-GET methods.

		// First line is the URL and the rest are headers.
		// Line 1: GET /testing?one=two HTTP/1.1
		// Line 2: Accept-Encoding: gzip, deflate, br, zstd
		// ...and so forth.

		Request.RawBuilder requestBuilder = null;
		List<String> headerLines = new ArrayList<>();
		int hostHeaderCount = 0;
		int headerCount = 0;
		String hostHeaderValue = null;

		// Preserve empty lines so we can detect the end-of-headers
		List<String> lines = splitRequestLines(rawRequest);

		for (int i = 0; i < lines.size(); i++) {
			String rawLine = lines.get(i);

			// First line: request line
			if (requestBuilder == null) {
				ParsedRequestLine parsed = parseRequestLine(rawLine);
				String rawUrl = parsed.target();

				if (rawUrl.length() > getMaximumRequestTargetLengthInBytes())
					throw new RequestTargetTooLongIOException(format("Request target exceeds maximum length of %d bytes", getMaximumRequestTargetLengthInBytes()));

				requestBuilder = Request.withRawUrl(parsed.method(), rawUrl);
				continue;
			}

			// Only an empty line ends the header section; whitespace is obs-fold.
			if (rawLine.isEmpty())
				break;

			if (rawLine.charAt(0) == ' ' || rawLine.charAt(0) == '\t')
				throw new IllegalRequestException("Header folding is not supported for Server-Sent Event requests");

			if (++headerCount > getMaximumHeaderCount())
				throw new RequestHeadersTooLargeIOException(format("Too many Server-Sent Event request headers. Maximum allowed is %d", getMaximumHeaderCount()));

			// Header line
			int indexOfFirstColon = rawLine.indexOf(':');

			if (indexOfFirstColon <= 0)
				throw new IllegalRequestException(format("Malformed Server-Sent Event request header line (%d characters). Expected 'Header-Name: Value'", rawLine.length()));

			String headerName = rawLine.substring(0, indexOfFirstColon);
			validateHeaderName(headerName);

			String headerValue = rawLine.substring(indexOfFirstColon + 1);
			validateHeaderValue(headerValue);

			if ("Host".equalsIgnoreCase(headerName)) {
				hostHeaderCount++;
				if (hostHeaderCount == 1)
					hostHeaderValue = headerValue;
			}

			if ("Expect".equalsIgnoreCase(headerName))
				throw new IllegalRequestException("Expect header is not supported for Server-Sent Event requests");

			headerLines.add(decodeLastEventIdHeaderLine(rawLine));
		}

		if (hostHeaderCount == 0)
			throw new IllegalRequestException("Missing Host header");

		if (hostHeaderCount > 1)
			throw new IllegalRequestException("Multiple Host headers are not allowed");

		if (!HostHeaderValidator.isValidHostHeaderValue(hostHeaderValue))
			throw new IllegalRequestException("Invalid Host header value");

		Map<String, List<String>> headers = Utilities.extractHeadersFromRawHeaderLines(headerLines);

		return requestBuilder.idGenerator(getIdGenerator()).headers(headers).remoteAddress(remoteAddress)
				.lifecycleAdmission(outerAdmission).build();
	}

	private static final class ParsedRequestLine {
		private final @NonNull HttpMethod method;
		private final @NonNull String target;

		private ParsedRequestLine(@NonNull HttpMethod method, @NonNull String target) {
			this.method = method;
			this.target = target;
		}

		private @NonNull HttpMethod method() {
			return method;
		}

		private @NonNull String target() {
			return target;
		}
	}

	private static @NonNull ParsedRequestLine parseRequestLine(@NonNull String line) {
		int firstSpace = line.indexOf(' ');
		if (firstSpace <= 0)
			throw new IllegalRequestException(format("Malformed Server-Sent Event request line (%d characters). Expected '<METHOD> <request-target> HTTP/1.1'", line.length()));

		int targetStart = firstSpace;
		while (targetStart < line.length() && line.charAt(targetStart) == ' ')
			targetStart++;
		int secondSpace = line.indexOf(' ', targetStart);
		if (secondSpace <= targetStart)
			throw new IllegalRequestException(format("Malformed Server-Sent Event request line (%d characters). Expected '<METHOD> <request-target> HTTP/1.1'", line.length()));

		int versionStart = secondSpace;
		while (versionStart < line.length() && line.charAt(versionStart) == ' ')
			versionStart++;
		if (!line.substring(versionStart).equals("HTTP/1.1"))
			throw new IllegalRequestException(format("Malformed Server-Sent Event request line (%d characters). Expected '<METHOD> <request-target> HTTP/1.1'", line.length()));

		String rawMethod = line.substring(0, firstSpace);
		String rawTarget = line.substring(targetStart, secondSpace);
		for (int i = 0; i < rawTarget.length(); i++) {
			char character = rawTarget.charAt(i);
			if (character < 0x21 || character > 0x7E)
				throw new IllegalRequestException(format("Illegal request target character at index %d (target length %d)", i, rawTarget.length()));
		}

		try {
			// HTTP method tokens are case-sensitive (RFC 9110 section 9.1).
			return new ParsedRequestLine(HttpMethod.valueOf(rawMethod), rawTarget);
		} catch (IllegalArgumentException e) {
			// Enum.valueOf includes the rejected method in its exception message.
			throw new IllegalRequestException(format("Unable to parse HTTP method in Server-Sent Event request line (%d characters)", rawMethod.length()));
		}
	}

	private static @NonNull String decodeLastEventIdHeaderLine(@NonNull String rawLine) {
		String headerName = "Last-Event-ID";
		int nameLength = headerName.length();
		if (rawLine.length() <= nameLength || rawLine.charAt(nameLength) != ':'
				|| !rawLine.regionMatches(true, 0, headerName, 0, nameLength))
			return rawLine;

		// EventSource reconnects encode this specific field as UTF-8. The raw
		// reader preserves every byte as ISO-8859-1; restore those bytes only here,
		// after wire-size limits and header framing checks, before map normalization.
		String rawValue = rawLine.substring(nameLength + 1);
		for (int i = 0; i < rawValue.length(); i++)
			if (rawValue.charAt(i) > 0xFF)
				throw new IllegalRequestException("Invalid byte representation in Last-Event-ID header");
		try {
			String decoded = RequestTextDecoder.decode(rawValue.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
			return rawLine.substring(0, nameLength + 1) + decoded;
		} catch (CharacterCodingException ignored) {
			// Keep malformed client bytes out of exception causes and diagnostics.
			throw new IllegalRequestException("Invalid UTF-8 in Last-Event-ID header");
		}
	}

	private static void validateHeaderName(@NonNull String name) {
		if (name.isEmpty())
			throw new IllegalRequestException("Header name is blank");

		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			if (c > 0x7F || !isTchar(c))
				throw new IllegalRequestException(format("Illegal Server-Sent Event request header name character at index %d (name length %d)", i, name.length()));
		}
	}

	private static boolean isTchar(char c) {
		return c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\'' || c == '*' || c == '+' ||
				c == '-' || c == '.' || c == '^' || c == '_' || c == '`' || c == '|' || c == '~' ||
				Character.isLetterOrDigit(c);
	}

	private static void validateHeaderValue(@NonNull String value) {
		requireNonNull(value);

		// Reject control characters; obs-text (0x80-0xFF) is allowed.
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\r' || c == '\n' || c == 0x00 || (c < 0x20 && c != '\t') || c == 0x7F)
				throw new IllegalRequestException(format("Illegal Server-Sent Event request header value character at index %d (value length %d)", i, value.length()));
		}
	}

	@NonNull
	private static List<@NonNull String> splitRequestLines(@NonNull String rawRequest) {
		requireNonNull(rawRequest);

		List<String> lines = new ArrayList<>();
		StringBuilder current = new StringBuilder();

		for (int i = 0; i < rawRequest.length(); i++) {
			char c = rawRequest.charAt(i);

			if (c == '\r') {
				if (i + 1 == rawRequest.length() || rawRequest.charAt(i + 1) != '\n')
					throw new IllegalRequestException("Bare carriage returns are not allowed for Server-Sent Event requests");
				lines.add(current.toString());
				current.setLength(0);
				i++;
				continue;
			}

			if (c == '\n') {
				lines.add(current.toString());
				current.setLength(0);
				continue;
			}

			current.append(c);
		}

		lines.add(current.toString());
		return lines;
	}

	private void rejectHeadersTooLarge(@NonNull String rawRequest) throws RequestHeadersTooLargeIOException {
		requireNonNull(rawRequest);

		int end = endOfHeaders(rawRequest);
		if (end == -1)
			end = rawRequest.length();

		if (headerSectionLengthInBytes(rawRequest, end) > getMaximumHeadersSizeInBytes())
			throw new RequestHeadersTooLargeIOException(format("Server-Sent Event request headers exceed maximum length of %d bytes", getMaximumHeadersSizeInBytes()));
	}

	protected void validateNoRequestBodyHeaders(@NonNull Request request) {
		validateSseRequestBody(request);
	}

	static void validateSseRequestBody(@NonNull Request request) {
		requireNonNull(request);

		Map<String, List<String>> headers = request.getHeaders();
		for (String headerName : headers.keySet()) {
			if (headerName == null)
				continue;
			for (int i = 0; i < headerName.length(); i++) {
				if (headerName.charAt(i) > 0x7F)
					throw new IllegalRequestException("Non-ASCII header names are not allowed for Server-Sent Event requests");
			}
		}

		List<String> transferEncodingValues = headers.get("Transfer-Encoding");

		if (transferEncodingValues != null && !transferEncodingValues.isEmpty())
			throw new IllegalRequestException("Transfer-Encoding is not allowed for Server-Sent Event requests");

		List<String> contentLengthValues = headers.get("Content-Length");

		if (contentLengthValues != null && !contentLengthValues.isEmpty()) {
			if (contentLengthValues.size() != 1)
				throw new IllegalRequestException("Multiple Content-Length headers are not allowed for Server-Sent Event requests");

			String contentLengthValue = Utilities.trimHeaderWhitespace(contentLengthValues.iterator().next());

			if (contentLengthValue.isEmpty())
				throw new IllegalRequestException("Invalid Content-Length header value");

			for (int i = 0; i < contentLengthValue.length(); i++) {
				char value = contentLengthValue.charAt(i);
				if (value < '0' || value > '9')
					throw new IllegalRequestException("Invalid Content-Length header value");
			}

			long contentLength;

			try {
				contentLength = Long.parseLong(contentLengthValue);
			} catch (NumberFormatException e) {
				throw new IllegalRequestException("Invalid Content-Length header value", e);
			}

			if (contentLength != 0)
				throw new IllegalRequestException("Non-zero Content-Length is not allowed for Server-Sent Event requests");
		}
		if (request.getBody().filter(body -> body.length != 0).isPresent())
			throw new IllegalRequestException("Request bodies are not allowed for Server-Sent Event requests");
	}

	@NonNull
	protected String readRequest(@NonNull SocketChannel clientSocketChannel) throws IOException {
		return readRequest(clientSocketChannel, new HandshakeRequestCapture());
	}

	@NonNull
	private String readRequest(@NonNull SocketChannel clientSocketChannel,
			@NonNull HandshakeRequestCapture requestCapture) throws IOException {
		requireNonNull(clientSocketChannel);

		// Because reads from the socket channel are blocking, there is no way to specify a timeout for it.
		// We work around this by performing the read in another thread and using Future timeouts to detect
		// when the read exceeds the limit; the caller closes the channel to terminate the read.
		Future<String> readFuture = null;

		// How long to wait for the request to be read (minimum of 1 millisecond)
		long timeoutMillis;
		try { timeoutMillis = Math.max(1L, getRequestHeaderTimeout().toMillis()); }
		catch (ArithmeticException overflow) { timeoutMillis = Long.MAX_VALUE; }
		AtomicBoolean requestMadeProgress = new AtomicBoolean(false);

		try {
			ExecutorService requestReaderExecutorService = getRequestReaderExecutorService().orElse(null);

			if (requestReaderExecutorService == null || requestReaderExecutorService.isShutdown())
				throw new IOException("SseServer is shutting down");

			try {
				readFuture = requestReaderExecutorService.submit(() -> {
					ByteBuffer buffer = ByteBuffer.allocate(getRequestReadBufferSizeInBytes());

					// Use ISO-8859-1 so HTTP header bytes map 1:1 while remaining deterministic across hosts.
					CharsetDecoder decoder = StandardCharsets.ISO_8859_1.newDecoder()
						.onMalformedInput(CodingErrorAction.REPLACE)
						.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE);

				CharBuffer charBuffer = CharBuffer.allocate(getRequestReadBufferSizeInBytes());

				StringBuilder requestBuilder = new StringBuilder();
				HandshakeHeaderScanner headerScanner = new HandshakeHeaderScanner();
				boolean headersComplete = false;

				while (!headersComplete) {
					int bytesRead = readSocket(clientSocketChannel, buffer);

					// Standard interruption/EOF checks
					if (Thread.interrupted())
						throw new InterruptedIOException("Thread interrupted while reading request data");
					if (bytesRead == -1)
						throw new EOFException("Client closed the connection before request was complete");

					if (bytesRead > 0)
						requestMadeProgress.set(true);

					// Flip the buffer to "read mode" so the decoder can consume bytes
					buffer.flip();

					// Decode bytes into chars. 'false' indicates we are not yet at the end of the input stream.
					// If the buffer ends with a partial multi-byte sequence, the decoder stops before it
					// and leaves those bytes in 'buffer' to be handled in the next iteration.
					decoder.decode(buffer, charBuffer, false);

					// Flip charBuffer to read the decoded characters out and append to builder
					charBuffer.flip();
					requestBuilder.append(charBuffer);

					// Reset charBuffer for the next pass
					charBuffer.clear();

					// Compact the buffer.
					// If the decoder didn't consume all bytes (because of a split character at the end),
					// compact() moves those remaining bytes to the start of the buffer and prepares
					// the rest of the buffer for the next socket read.
					buffer.compact();

					int end = headerScanner.scan(requestBuilder);
					int attributedLength = end == -1 ? requestBuilder.length() : end;
					requestCapture.record(requestBuilder, attributedLength);

					// A header-only overflow can also exceed the aggregate request limit.
					// Classify it before the aggregate check so malformed oversized
					// headers cannot enter application code as a content-too-large request.
					if (headerScanner.headerSectionLength() > getMaximumHeadersSizeInBytes())
						throw new RequestHeadersTooLargeIOException(format("Request headers too large (exceeded %d bytes)", getMaximumHeadersSizeInBytes()));

					// Bytes beyond the first header terminator are not this handshake.
					if (attributedLength > getMaximumRequestSizeInBytes()) {
						String rawRequest = requestBuilder.toString();

						// Given our partial raw request, try to parse it into a request...
						Request tooLargeRequest = parseTooLargeRequestForRawRequest(rawRequest).orElse(null);

						// ...if unable to parse into a request, bail
						if (tooLargeRequest == null)
							throw new UnparsedRequestTooLargeIOException();

						throw new RequestTooLargeIOException(format("Request too large (exceeded %d bytes)", getMaximumRequestSizeInBytes()), tooLargeRequest);
					}

					// Stop at the first complete CRLFCRLF or LFLF header terminator.
					// IMPORTANT: we may have read beyond the header terminator in the same read(),
					// so truncate to exactly the end of headers.
					if (end != -1) {
						requestBuilder.setLength(end);
						headersComplete = true;
					}
				}

					return requestBuilder.toString();
				});
			} catch (RejectedExecutionException e) {
				throw new RequestReadRejectedException("Request reader executor rejected task", e);
			}

			// Wait up to the specified timeout for reading to complete
			return readFuture.get(timeoutMillis, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			// Time's up; cancel without interrupt so we can still write a 408 response before closing
			if (readFuture != null)
				readFuture.cancel(false);

			// The reader task publishes the progress flag from its own thread. First bytes that arrived
			// just before the deadline may not be visible here yet, which would misclassify a partial
			// request as a zero-progress idle reap and skip transport-failure recording. If no progress
			// is visible, give publication one brief bounded settle and re-check before deciding.
			boolean madeProgress = requestMadeProgress.get();

			if (!madeProgress) {
				try {
					Thread.sleep(REQUEST_READ_PROGRESS_SETTLE.toMillis());
				} catch (InterruptedException interruptedException) {
					Thread.currentThread().interrupt();
				}

				madeProgress = requestMadeProgress.get();
			}

			throw new RequestReadTimeoutException(format("Reading request took longer than %d ms", timeoutMillis), madeProgress);
		} catch (InterruptedException e) {
			if (readFuture != null)
				readFuture.cancel(true);

			// Current thread interrupted while waiting
			Thread.currentThread().interrupt(); // restore interrupt status
			throw new IOException("Interrupted while awaiting request data", e);
		} catch (ExecutionException e) {
			if (readFuture != null)
				readFuture.cancel(true);

			// The task itself threw an exception
			if (e.getCause() instanceof IOException)
				throw (IOException) e.getCause();

			throw new IOException("Unexpected exception while reading request", e.getCause());
		}
	}

	private boolean requestReadTimeoutMadeProgress(@NonNull SocketTimeoutException socketTimeoutException) {
		requireNonNull(socketTimeoutException);

		if (socketTimeoutException instanceof RequestReadTimeoutException requestReadTimeoutException)
			return requestReadTimeoutException.requestMadeProgress();

		return true;
	}

	/** Incremental boundary detection for an append-only ISO-8859-1 request buffer. */
	static final class HandshakeHeaderScanner {
		private int scannedLength;
		private int requestLineEnd = -1;
		private boolean requestLineEndedWithCarriageReturn;
		private int headerEnd = -1;

		int scan(@NonNull CharSequence request) {
			if (this.headerEnd != -1)
				return this.headerEnd;
			for (int index = this.scannedLength; index < request.length(); index++) {
				char character = request.charAt(index);
				this.scannedLength = index + 1;
				if (this.requestLineEndedWithCarriageReturn) {
					if (character == '\n') this.requestLineEnd++;
					this.requestLineEndedWithCarriageReturn = false;
				} else if (this.requestLineEnd == -1 && (character == '\r' || character == '\n')) {
					this.requestLineEnd = index + 1;
					this.requestLineEndedWithCarriageReturn = character == '\r';
				}
				if (character == '\n' && ((index > 0 && request.charAt(index - 1) == '\n')
						|| (index > 1 && request.charAt(index - 1) == '\r'
						&& request.charAt(index - 2) == '\n'))) {
					this.headerEnd = index + 1;
					return this.headerEnd;
				}
			}
			return -1;
		}

		int headerSectionLength() {
			return this.requestLineEnd == -1 ? 0 : this.scannedLength - this.requestLineEnd;
		}
	}

	private static int endOfHeaders(@NonNull CharSequence rawRequest) {
		requireNonNull(rawRequest);

		int crlf = indexOf(rawRequest, "\n\r\n");
		int lf = indexOf(rawRequest, "\n\n");
		if (crlf == -1)
			return lf == -1 ? -1 : lf + 2;
		return lf == -1 ? crlf + 3 : Math.min(crlf + 3, lf + 2);
	}

	private static int headerSectionLengthInBytes(@NonNull CharSequence rawRequest,
																								int endExclusive) {
		requireNonNull(rawRequest);

		int requestLineEndIndex = requestLineEndIndex(rawRequest, endExclusive);
		if (requestLineEndIndex == -1)
			return 0;

		return endExclusive - requestLineEndIndex;
	}

	private static int requestLineEndIndex(@NonNull CharSequence rawRequest,
																				 int endExclusive) {
		requireNonNull(rawRequest);

		for (int i = 0; i < endExclusive; i++) {
			char c = rawRequest.charAt(i);
			if (c == '\n')
				return i + 1;
			if (c == '\r') {
				if (i + 1 < endExclusive && rawRequest.charAt(i + 1) == '\n')
					return i + 2;

				return i + 1;
			}
		}

		return -1;
	}

	private static int indexOf(@NonNull CharSequence rawRequest,
														 @NonNull String needle) {
		requireNonNull(rawRequest);
		requireNonNull(needle);

		int max = rawRequest.length() - needle.length();
		for (int i = 0; i <= max; i++) {
			boolean matches = true;
			for (int j = 0; j < needle.length(); j++) {
				if (rawRequest.charAt(i + j) != needle.charAt(j)) {
					matches = false;
					break;
				}
			}

			if (matches)
				return i;
		}

		return -1;
	}

	/**
	 * Given partial raw request data (once we hit max size threshold, we stop collecting it), parse out what we have as
	 * best we can into a request that is marked "too large".
	 * <p>
	 * If there isn't sufficient data to parse into a request (or if the data is malformed), then return the empty value.
	 */
	@NonNull
	protected Optional<@NonNull Request> parseTooLargeRequestForRawRequest(@NonNull String rawRequest) {
		requireNonNull(rawRequest);
		int lastCompleteLine = rawRequest.lastIndexOf('\n');
		if (lastCompleteLine < 0)
			return Optional.empty();
		try {
			// Attribute only complete, normally validated header lines. In particular,
			// oversize input must not bypass Host, control-byte or folding checks.
			String completePrefix = rawRequest.substring(0, lastCompleteLine + 1);
			return Optional.of(parseRequest(completePrefix + "\r\n", null).copy()
					.contentTooLarge(true).finish());
		} catch (IllegalRequestException | RequestHeadersTooLargeIOException | RequestTargetTooLongIOException malformed) {
			return Optional.empty();
		}
	}

	private static final class UnparsedRequestTooLargeIOException extends IOException {
		private UnparsedRequestTooLargeIOException() {
			super("SSE handshake exceeds the configured aggregate request size");
		}
	}

	@NotThreadSafe
	protected static class RequestReadRejectedException extends IOException {
		public RequestReadRejectedException(@Nullable String message,
																				@Nullable Throwable cause) {
			super(message, cause);
		}
	}

	@NotThreadSafe
	protected static class RequestReadTimeoutException extends SocketTimeoutException {
		private static final long serialVersionUID = 1L;

		private final boolean requestMadeProgress;

		public RequestReadTimeoutException(@Nullable String message,
																			 boolean requestMadeProgress) {
			super(message);
			this.requestMadeProgress = requestMadeProgress;
		}

		public boolean requestMadeProgress() {
			return this.requestMadeProgress;
		}
	}

	@NotThreadSafe
	protected static class RequestHeadersTooLargeIOException extends IOException {
		private static final long serialVersionUID = 1L;

		public RequestHeadersTooLargeIOException(@Nullable String message) {
			super(message);
		}
	}

	@NotThreadSafe
	protected static class RequestTargetTooLongIOException extends IOException {
		private static final long serialVersionUID = 1L;

		public RequestTargetTooLongIOException(@Nullable String message) {
			super(message);
		}
	}

	@NotThreadSafe
	protected static class RequestTooLargeIOException extends IOException {
		@NonNull
		private final Request tooLargeRequest;

		public RequestTooLargeIOException(@Nullable String message,
																			@NonNull Request tooLargeRequest) {
			super(message);
			this.tooLargeRequest = requireNonNull(tooLargeRequest);
		}

		@NonNull
		public Request getTooLargeRequest() {
			return this.tooLargeRequest;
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

	private void forceCloseConnections(@NonNull List<@NonNull DefaultSseConnection> connections) {
		requireNonNull(connections);

		for (DefaultSseConnection connection : connections) {
			try {
				connection.getClosing().compareAndSet(false, true);

				DefaultSseBroadcaster broadcaster = getGlobalConnections().get(connection);
				if (broadcaster != null)
					broadcaster.unregisterSseConnection(connection, true);

				connection.getSocketChannel().close();
			} catch (Throwable ignored) {
				// Nothing to do
			}
		}

		// Do not erase unresolved connection evidence.  Successful unregister
		// removes individual entries; anything left is retained for classification.
	}

	@NonNull
	BuiltInTransportLifecycleAdapter getLifecycleAdapter() {
		return this.lifecycleAdapter;
	}

	@NonNull
	Optional<@NonNull StreamLifecycleCoordinator> getStreamLifecycleCoordinatorForTests() {
		return Optional.ofNullable(this.streamLifecycleCoordinator);
	}

	@NonNull
	private SseRuntimeSnapshot runtimeSnapshot() {
		return new SseRuntimeSnapshot(this.lifecycleGeneration.get(), this.eventLoopThread,
				this.serverSocketChannel, this.requestHandlerExecutorService,
				this.requestHandlerTimeoutScheduler, this.requestReaderExecutorService,
				this.connectionExecutorService, this.streamLifecycleCoordinator,
				List.copyOf(new ArrayList<>(getGlobalConnections().keySet())));
	}

	private static boolean joinUntil(@Nullable Thread thread,
			long absoluteDeadlineNanos) throws InterruptedException {
		if (thread == null || !thread.isAlive())
			return true;
		if (sameInstance(thread, Thread.currentThread()))
			return false;
		while (thread.isAlive()) {
			long remainingNanos = LifecycleDeadlines.remainingNanos(
					absoluteDeadlineNanos, System.nanoTime());
			if (remainingNanos == 0L)
				return false;
			long millis = remainingNanos / 1_000_000L;
			int nanos = (int) (remainingNanos % 1_000_000L);
			thread.join(millis, nanos);
		}
		return true;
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

	private record SseRuntimeSnapshot(long lifecycleGeneration,
			@Nullable Thread eventLoopThread,
			@Nullable ServerSocketChannel serverSocketChannel,
			@Nullable ExecutorService requestHandlerExecutor,
			@Nullable TimeoutScheduler requestTimeoutScheduler,
			@Nullable ExecutorService requestReaderExecutor,
			@Nullable ExecutorService connectionExecutor,
			@Nullable StreamLifecycleCoordinator streamLifecycleCoordinator,
			@NonNull List<@NonNull DefaultSseConnection> establishedConnections) {
		private SseRuntimeSnapshot {
			establishedConnections = List.copyOf(establishedConnections);
		}
	}

	private final class SseLifecycleOperations
			implements BuiltInTransportLifecycleAdapter.Operations {
		@NonNull
		private final AtomicReference<@Nullable SseRuntimeSnapshot> retainedSnapshot =
				new AtomicReference<>();

		@Override
		public void quiesce() {
			SseRuntimeSnapshot snapshot = runtimeSnapshot();
			this.retainedSnapshot.compareAndSet(null, snapshot);
			List<Map.Entry<SocketChannel, SseHandshakeAdmission>> unparsedHandshakes = new ArrayList<>();
			synchronized (headerPhaseMonitor) {
				if (DefaultSseServer.this.lifecycleGeneration.get() == snapshot.lifecycleGeneration()) {
					DefaultSseServer.this.stopping = true;
					getStopPoisonPill().set(true);
					for (Map.Entry<SocketChannel, SseHandshakeAdmission> entry : activeHandshakes.entrySet()) {
						HandshakeContext context = entry.getValue().context();
						if (context.requestRef.get() != null)
							continue;
						synchronized (context.deadlineLock) {
							if (context.handshakeResponseOwner.compareAndSet(
									HandshakeResponseOwner.UNCLAIMED, HandshakeResponseOwner.QUIESCE)) {
								++context.deadlineGeneration;
								context.acceptanceFinalized.compareAndSet(false, true);
								unparsedHandshakes.add(entry);
							}
						}
					}
				}
			}
			// Channel closure wakes both the nested socket reader and its waiting
			// header worker. No application callback or channel operation holds the
			// admission/deadline fences. Parsed handshakes keep their deadlines.
			for (Map.Entry<SocketChannel, SseHandshakeAdmission> entry : unparsedHandshakes) {
				cancelTimeout(entry.getValue().context().handshakeTimeoutFutureRef.getAndSet(null));
				closePendingHandshake(entry.getKey());
			}

			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			if (streamLifecycleCoordinator != null)
				streamLifecycleCoordinator.force();

			ServerSocketChannel serverSocketChannel = snapshot.serverSocketChannel();
			if (serverSocketChannel != null) {
				try {
					serverSocketChannel.close();
				} catch (IOException exception) {
					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
								"Unable to close Server-Sent Event listener during quiesce")
						.throwable(exception).build());
				}
			}
			for (DefaultSseConnection connection : snapshot.establishedConnections())
				connection.setTerminationReason(StreamTerminationReason.SERVER_STOPPING);
			for (DefaultSseBroadcaster broadcaster :
					new ArrayList<>(getBroadcastersByResourcePath().values())) {
				try {
					broadcaster.unregisterAllSseConnections(true);
				} catch (RuntimeException exception) {
					safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
								"Unable to quiesce open Server-Sent Event connections")
						.throwable(exception).build());
				}
			}
			synchronized (headerPhaseMonitor) {
				retireHandshakeAdmissionServicesIfDrained();
			}
			// Parsed work and already-elected unparsed rejection responses still
			// need the application queue, deadline delivery and response writers.
			// Retire each service after its producers physically return.
		}

		@Override
		public void force() {
			quiesce();
			SseRuntimeSnapshot snapshot = retained();
			// A callback entering after executor interruption must still see the forced phase,
			// even if the initializer or a preceding callback already consumed the interrupt.
			StreamLifecycleCoordinator coordinator = snapshot.streamLifecycleCoordinator();
			if (coordinator != null)
				coordinator.interruptEstablishmentCallbacks();
			for (SocketChannel pendingHandshake : new ArrayList<>(DefaultSseServer.this.activeHandshakes.keySet()))
				closePendingHandshake(pendingHandshake);
			forceCloseConnections(snapshot.establishedConnections());
			Thread eventLoopThread = snapshot.eventLoopThread();
			if (eventLoopThread != null)
				eventLoopThread.interrupt();
			ExecutorService requestHandlerExecutor = snapshot.requestHandlerExecutor();
			if (requestHandlerExecutor != null)
				requestHandlerExecutor.shutdownNow();
			TimeoutScheduler requestTimeoutScheduler = snapshot.requestTimeoutScheduler();
			if (requestTimeoutScheduler != null)
				requestTimeoutScheduler.shutdownNow();
			ExecutorService requestReaderExecutor = snapshot.requestReaderExecutor();
			if (requestReaderExecutor != null)
				requestReaderExecutor.shutdownNow();
			ExecutorService connectionExecutor = snapshot.connectionExecutor();
			List<Runnable> removedConnectionTasks = List.of();
			// Close timeout delivery under the same fence as awaitTermination: a timeout
			// either submits its writer before this shutdown or never claims the response.
			synchronized (handshakeTimeoutDeliveryMonitor) {
				handshakeTimeoutDeliveryClosed = true;
				if (connectionExecutor != null)
					removedConnectionTasks = connectionExecutor.shutdownNow();
			}
			for (Runnable removed : removedConnectionTasks) {
				if (removed instanceof DefaultSseServer.ConnectionTask task)
					task.discard(StreamTerminationReason.SERVER_STOPPING);
			}
		}

		@Override
		public boolean awaitTermination(long absoluteDeadlineNanos)
				throws InterruptedException {
			SseRuntimeSnapshot snapshot = retained();
			boolean eventLoopTerminated = joinUntil(snapshot.eventLoopThread(),
					absoluteDeadlineNanos);
			boolean readersTerminated = awaitExecutor(snapshot.requestReaderExecutor(),
					absoluteDeadlineNanos);
			boolean requestHandlersTerminated = awaitExecutor(
					snapshot.requestHandlerExecutor(), absoluteDeadlineNanos);
			ExecutorService connectionExecutor = snapshot.connectionExecutor();
			if (requestHandlersTerminated && readersTerminated) {
				// Deadline ownership, handler interruption and timeout-writer submission
				// share this fence. A winning callback submits before this shutdown;
				// canceled callbacks after the fence cannot enqueue new writers.
				synchronized (handshakeTimeoutDeliveryMonitor) {
					handshakeTimeoutDeliveryClosed = true;
					if (connectionExecutor != null)
						connectionExecutor.shutdown();
				}
			}
			boolean connectionsTerminated = awaitExecutor(connectionExecutor,
					absoluteDeadlineNanos);
			// Keep write deadlines active throughout the final timeout/unparsed
			// response writes, then retire their shared scheduler.
			TimeoutScheduler requestTimeoutScheduler = snapshot.requestTimeoutScheduler();
			if (requestHandlersTerminated && readersTerminated && connectionsTerminated
					&& requestTimeoutScheduler != null)
				requestTimeoutScheduler.shutdown();
			boolean requestTimeoutsTerminated = awaitScheduler(
					requestTimeoutScheduler, absoluteDeadlineNanos);
			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			boolean streamingTerminated = streamLifecycleCoordinator == null
					|| streamLifecycleCoordinator.awaitTermination(absoluteDeadlineNanos);
			ServerSocketChannel serverSocketChannel = snapshot.serverSocketChannel();
			boolean listenerClosed = serverSocketChannel == null
					|| !serverSocketChannel.isOpen();
			return eventLoopTerminated && requestHandlersTerminated
					&& requestTimeoutsTerminated && readersTerminated
					&& connectionsTerminated && streamingTerminated && listenerClosed
					&& DefaultSseServer.this.activeHandshakes.isEmpty()
					&& getGlobalConnections().isEmpty()
					&& DefaultSseServer.this.activeConnectionCount.get() == 0;
		}

		@Override
		@NonNull
		public Set<@NonNull InternalResidualActivityType> residualActivity() {
			SseRuntimeSnapshot snapshot = retained();
			Set<InternalResidualActivityType> kinds =
					EnumSet.noneOf(InternalResidualActivityType.class);
			Thread eventLoopThread = snapshot.eventLoopThread();
			if (eventLoopThread != null && eventLoopThread.isAlive())
				kinds.add(InternalResidualActivityType.EVENT_LOOP);
			if (!DefaultSseServer.this.activeHandshakes.isEmpty()
					|| !getGlobalConnections().isEmpty()
					|| DefaultSseServer.this.activeConnectionCount.get() > 0)
				kinds.add(InternalResidualActivityType.CONNECTION);
			StreamLifecycleCoordinator streamLifecycleCoordinator = snapshot.streamLifecycleCoordinator();
			if (streamLifecycleCoordinator != null) {
				StreamLifecycleCoordinator.Snapshot streaming = streamLifecycleCoordinator.snapshot();
				if (streaming.reservations() > 0)
					kinds.add(InternalResidualActivityType.STREAM);
				if (streaming.callbacks() > 0 || streaming.diagnostics() > 0)
					kinds.add(InternalResidualActivityType.CALLBACK);
			}
			if (!terminated(snapshot.requestHandlerExecutor())
					|| !terminated(snapshot.requestTimeoutScheduler())
					|| !terminated(snapshot.requestReaderExecutor())
					|| !terminated(snapshot.connectionExecutor())
					|| (streamLifecycleCoordinator != null && !streamLifecycleCoordinator.isTerminated()))
				kinds.add(InternalResidualActivityType.EXECUTOR_TASK);
			return Collections.unmodifiableSet(kinds);
		}

		@Override
		public void releaseTerminatedEvidence() {
			SseRuntimeSnapshot snapshot = retained();
			if (DefaultSseServer.this.lifecycleGeneration.get()
					!= snapshot.lifecycleGeneration())
				return;
			DefaultSseServer.this.started = false;
			DefaultSseServer.this.stopping = false;
			DefaultSseServer.this.eventLoopThread = null;
			DefaultSseServer.this.serverSocketChannel = null;
			DefaultSseServer.this.requestHandlerExecutorService = null;
			DefaultSseServer.this.requestHandlerTimeoutScheduler = null;
			DefaultSseServer.this.requestReaderExecutorService = null;
			DefaultSseServer.this.connectionExecutorService = null;
			DefaultSseServer.this.streamLifecycleCoordinator = null;
			getBroadcastersByResourcePath().clear();
			getIdleBroadcastersByResourcePath().clear();
			getResourcePathDeclarationsByResourcePathCache().clear();
			DefaultSseServer.this.activeConnectionCount.set(0);
			getStopPoisonPill().set(false);
			this.retainedSnapshot.compareAndSet(snapshot, null);
		}

		@NonNull
		private SseRuntimeSnapshot retained() {
			SseRuntimeSnapshot snapshot = this.retainedSnapshot.get();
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

	@NonNull
	public Boolean isStarted() {
		getLock().lock();

		try {
			// Preserve the temporary public-adapter projection until the
			// coordinator has affirmative termination proof and releases the
			// retained generation.  Entering quiesce must not make the transport
			// appear stopped while loops or executors remain live.
			return this.started;
		} finally {
			getLock().unlock();
		}
	}

	@NonNull
	protected Boolean isStopping() {
		getLock().lock();

		try {
			return this.stopping;
		} finally {
			getLock().unlock();
		}
	}

	@NonNull
	@Override
	public Optional<? extends @NonNull SseBroadcaster> acquireBroadcaster(
			@Nullable ResourcePath resourcePath) {
		if (resourcePath == null)
			return Optional.empty();

		if (!isStarted())
			return Optional.empty();

		ResourceMethod resourceMethod = resourceMethodForResourcePath(resourcePath).orElse(null);

		if (resourceMethod == null)
			return Optional.empty();

		return Optional.of(new StableBroadcasterHandle(resourcePath));
	}

	@Override
	public @NonNull Boolean supportsReplayInitialization() {
		return true;
	}

	@Override
	public @NonNull Long terminateConnections(@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate) {
		requireNonNull(connectionPredicate);
		return this.started ? this.terminationRegistry.terminateConnections(connectionPredicate) : 0L;
	}

	@NonNull
	protected Optional<@NonNull ResourceMethod> resourceMethodForResourcePath(@NonNull ResourcePath resourcePath) {
		requireNonNull(resourcePath);

		ResourcePathDeclaration resourcePathDeclaration = matchingResourcePath(resourcePath).orElse(null);

		if (resourcePathDeclaration == null)
			return Optional.empty();

		ResourceMethod resourceMethod = getResourceMethodsByResourcePathDeclaration().get(resourcePathDeclaration);

		// Internal sanity guard
		if (resourceMethod == null)
			throw new IllegalStateException(format("Internal error: unable to find %s instance that matches %s", ResourceMethod.class, resourcePathDeclaration));

		return Optional.of(resourceMethod);
	}

	@NonNull
	private DefaultSseBroadcaster newBroadcaster(@NonNull ResourceMethod resourceMethod,
																													 @NonNull ResourcePath resourcePath) {
		requireNonNull(resourceMethod);
		requireNonNull(resourcePath);

		BackpressureHandler handler = (owner, connection, cause) ->
				closeConnectionDueToBackpressure(owner, connection, cause);

		// Scale initial capacity with connection limit, but cap to avoid large per-route allocations.
		int connectionSetInitialCapacity = getConcurrentConnectionLimit() > 0
				? Math.max(1, Math.min(getConcurrentConnectionLimit(), DEFAULT_BROADCASTER_CONNECTION_SET_CAPACITY))
				: DEFAULT_BROADCASTER_CONNECTION_SET_CAPACITY;

		return new DefaultSseBroadcaster(
				resourceMethod,
				resourcePath,
				this.metricsCollector,
				handler,
				(sseConnection) -> {
					// When the broadcaster unregisters a connection it manages, remove it from the global set as well
					DefaultSseBroadcaster removed = getGlobalConnections().remove(sseConnection);
					if (removed != null)
						releaseConnectionSlot();
				},
				this::safelyLog,
				connectionSetInitialCapacity
		);
	}

	@NonNull
	private DefaultSseBroadcaster registerConnectionWithBroadcaster(
			@NonNull ResourcePath resourcePath,
			@NonNull ResourceMethod resourceMethod,
			@NonNull DefaultSseConnection connection) {
		requireNonNull(resourcePath);
		requireNonNull(resourceMethod);
		requireNonNull(connection);

		return getBroadcastersByResourcePath().compute(resourcePath, (rp, existing) -> {
			DefaultSseBroadcaster broadcaster =
					(existing != null) ? existing : newBroadcaster(resourceMethod, rp);

			// 1) Claim global slot FIRST (prevents "unregister before put" ghost entries)
			getGlobalConnections().put(connection, broadcaster);

			// 2) Only then make it visible to broadcasts
			boolean registered = broadcaster.registerSseConnection(connection);

			if (!registered) {
				// rollback global bookkeeping
				getGlobalConnections().remove(connection, broadcaster); // conditional remove is safer
				throw new IllegalStateException(format("Unable to register Server-Sent Event connection for %s", resourcePath));
			}

			return broadcaster;
		});
	}

	private boolean reserveConnectionSlot() {
		while (true) {
			int current = this.activeConnectionCount.get();

			if (getConcurrentConnectionLimit() > 0 && current >= getConcurrentConnectionLimit())
				return false;

			if (this.activeConnectionCount.compareAndSet(current, current + 1))
				return true;
		}
	}

	private void releaseConnectionSlot() {
		this.activeConnectionCount.updateAndGet(current -> Math.max(0, current - 1));
	}

	private void releaseReservedSlot(@NonNull AtomicBoolean slotReserved) {
		requireNonNull(slotReserved);

		if (slotReserved.getAndSet(false))
			releaseConnectionSlot();
	}

	@NonNull
	protected Optional<@NonNull DefaultSseBroadcaster> acquireBroadcasterInternal(@NonNull ResourcePath resourcePath,
																																									 @NonNull ResourceMethod resourceMethod) {
		requireNonNull(resourcePath);
		requireNonNull(resourceMethod);

		DefaultSseBroadcaster broadcaster = getBroadcastersByResourcePath()
				.computeIfAbsent(resourcePath, (rp) -> newBroadcaster(resourceMethod, rp));

		// If no active connections, treat it as idle and put it in the idle LRU.
		// If it later becomes active, registration removes it from idle LRU.
		try {
			if (broadcaster.getSseConnections().isEmpty())
				getIdleBroadcastersByResourcePath().put(resourcePath, broadcaster);
			else
				getIdleBroadcastersByResourcePath().remove(resourcePath, broadcaster);
		} catch (Throwable ignored) {
			// best-effort; never fail acquire due to cache bookkeeping
		}

		return Optional.of(broadcaster);
	}

	protected void closeConnectionDueToBackpressure(@NonNull DefaultSseBroadcaster owner,
																									@NonNull DefaultSseConnection connection,
																									@NonNull String cause) {
		requireNonNull(owner);
		requireNonNull(connection);
		requireNonNull(cause);

		// The lifecycle owns first-winner election; bookkeeping below is idempotent
		// even if its terminal hook has already marked the connection closing.
		connection.getClosing().set(true);
		connection.setTerminationReason(StreamTerminationReason.BACKPRESSURE);
		connection.lifecycle.terminate(StreamTerminationReason.BACKPRESSURE, null);

		// String message = format("Closing Server-Sent Event connection due to backpressure (write queue at capacity) while enqueuing %s. {resourcePath=%s, queueSize=%d, remainingCapacity=%d}",
		//					cause, owner.getResourcePath(), writeQueue.size(), writeQueue.remainingCapacity());

		// Unregister from broadcaster (avoid enqueueing further)
		try {
			owner.unregisterSseConnection(connection, false);
		} catch (Throwable ignored) { /* best-effort */ }

		// Best effort to wake the consumer loop
		try {
			BlockingQueue<DefaultSseConnection.WriteQueueElement> writeQueue = connection.getWriteQueue();
			writeQueue.clear();
			writeQueue.offer(DefaultSseConnection.WriteQueueElement.poisonPill());
		} catch (Throwable ignored) { /* best-effort */ }

		// Force-close the channel to break any pending I/O
		try {
			SocketChannel socketChannel = connection.getSocketChannel();

			if (socketChannel != null)
				socketChannel.close();

		} catch (Throwable ignored) { /* channel may already be closed */ }
	}

	@NonNull
	@SuppressWarnings("ReferenceEquality")
	protected Optional<@NonNull ResourcePathDeclaration> matchingResourcePath(@Nullable ResourcePath resourcePath) {
		if (resourcePath == null)
			return Optional.empty();

		ResourcePathDeclaration resourcePathDeclaration = getResourcePathDeclarationsByResourcePathCache()
				.computeIfAbsent(resourcePath, rp -> {
					return getResourceMethodsByResourcePathDeclaration().keySet().stream()
							.filter(declaration -> declaration.matches(rp))
							.min(Comparator.comparing(ResourcePathSpecificity::from))
							.orElse(NO_MATCH_SENTINEL);
				});

		// Convert sentinel back to empty Optional.
		if (resourcePathDeclaration == NO_MATCH_SENTINEL)
			return Optional.empty();

		return Optional.of(resourcePathDeclaration);
	}

	protected void safelyLog(@NonNull LogEvent logEvent) {
		requireNonNull(logEvent);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didReceiveLogEvent(logEvent);
		} catch (Throwable throwable) {
			LifecycleObserverLogFallback.report(throwable);
		}
	}

	private void recordTransportFailure(MetricsCollector.@NonNull TransportFailureReason reason,
																			@Nullable Throwable throwable,
																			@NonNull String event) {
		recordTransportFailure(reason, throwable, event, true);
	}

	private void recordTransportFailure(MetricsCollector.@NonNull TransportFailureReason reason,
			@Nullable Throwable throwable, @NonNull String event, boolean logFailure) {
		requireNonNull(reason);
		requireNonNull(event);

		if (logFailure)
			safelyLog(LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE,
							format("SSE transport failure: %s", event))
					.throwable(throwable)
					.build());
		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didRecordTransportFailure",
				null,
				null,
				(metricsCollector) -> metricsCollector.didRecordTransportFailure(ServerType.SSE, reason, throwable));
	}

	private void recordWriteTransportFailure(@NonNull Throwable throwable) {
		requireNonNull(throwable);

		if (throwable instanceof HandshakeWriterStoppedException
				|| isRemoteClose(throwable) && !(throwable instanceof SocketTimeoutException))
			return;

		recordTransportFailure(
				transportFailureReasonForWrite(throwable),
				throwable,
				throwable instanceof SocketTimeoutException ? "write_timeout" : "write_error");
	}

	private static MetricsCollector.@NonNull TransportFailureReason transportFailureReasonForWrite(@NonNull Throwable throwable) {
		requireNonNull(throwable);

		if (throwable instanceof SocketTimeoutException)
			return MetricsCollector.TransportFailureReason.WRITE_TIMEOUT;

		return MetricsCollector.TransportFailureReason.WRITE_ERROR;
	}

	private void notifyWillAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().willAcceptConnection(ServerType.SSE, remoteAddress);
		} catch (Throwable throwable) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_ACCEPT_CONNECTION_FAILED,
							format("An exception occurred while invoking %s::willAcceptConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(throwable)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::willAcceptConnection",
				null,
				null,
				(metricsCollector) -> metricsCollector.willAcceptConnection(ServerType.SSE, remoteAddressSnapshot));
	}

	private void notifyDidAcceptConnection(@Nullable InetSocketAddress remoteAddress) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didAcceptConnection(ServerType.SSE, remoteAddress);
		} catch (Throwable throwable) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_ACCEPT_CONNECTION_FAILED,
							format("An exception occurred while invoking %s::didAcceptConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(throwable)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didAcceptConnection",
				null,
				null,
				(metricsCollector) -> metricsCollector.didAcceptConnection(ServerType.SSE, remoteAddressSnapshot));
	}

	private void notifyDidFailToAcceptConnection(@Nullable InetSocketAddress remoteAddress,
																							 @NonNull ConnectionRejectionReason reason,
																							 @Nullable Throwable throwable) {
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToAcceptConnection(ServerType.SSE, remoteAddress, reason, throwable);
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
				null,
				null,
				(metricsCollector) -> metricsCollector.didFailToAcceptConnection(ServerType.SSE,
						remoteAddressSnapshot,
						reasonSnapshot,
						throwableSnapshot));
	}

	private void notifyWillAcceptRequest(@Nullable InetSocketAddress remoteAddress,
																			 @Nullable String requestTarget) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().willAcceptRequest(ServerType.SSE, remoteAddress, requestTarget);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_ACCEPT_REQUEST_FAILED,
							format("An exception occurred while invoking %s::willAcceptRequest", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::willAcceptRequest",
				null,
				null,
				(metricsCollector) -> metricsCollector.willAcceptRequest(ServerType.SSE,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidAcceptRequest(@Nullable InetSocketAddress remoteAddress,
																			@Nullable String requestTarget) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didAcceptRequest(ServerType.SSE, remoteAddress, requestTarget);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_ACCEPT_REQUEST_FAILED,
							format("An exception occurred while invoking %s::didAcceptRequest", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didAcceptRequest",
				null,
				null,
				(metricsCollector) -> metricsCollector.didAcceptRequest(ServerType.SSE,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidFailToAcceptRequest(@Nullable InetSocketAddress remoteAddress,
																						@Nullable String requestTarget,
																						@NonNull RequestRejectionReason reason,
																						@Nullable Throwable throwable) {
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToAcceptRequest(ServerType.SSE, remoteAddress, requestTarget, reason, throwable);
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
				null,
				null,
				(metricsCollector) -> metricsCollector.didFailToAcceptRequest(ServerType.SSE,
						remoteAddressSnapshot,
						requestTargetSnapshot,
						reasonSnapshot,
						throwableSnapshot));
	}

	private void notifyWillReadRequest(@Nullable InetSocketAddress remoteAddress,
																		 @Nullable String requestTarget) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().willReadRequest(ServerType.SSE, remoteAddress, requestTarget);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_WILL_READ_REQUEST_FAILED,
							format("An exception occurred while invoking %s::willReadRequest", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::willReadRequest",
				null,
				null,
				(metricsCollector) -> metricsCollector.willReadRequest(ServerType.SSE,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidReadRequest(@Nullable InetSocketAddress remoteAddress,
																		@Nullable String requestTarget) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didReadRequest(ServerType.SSE, remoteAddress, requestTarget);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_READ_REQUEST_FAILED,
							format("An exception occurred while invoking %s::didReadRequest", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		InetSocketAddress remoteAddressSnapshot = remoteAddress;
		String requestTargetSnapshot = requestTarget;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didReadRequest",
				null,
				null,
				(metricsCollector) -> metricsCollector.didReadRequest(ServerType.SSE,
						remoteAddressSnapshot,
						requestTargetSnapshot));
	}

	private void notifyDidFailToReadRequest(@Nullable InetSocketAddress remoteAddress,
																					@Nullable String requestTarget,
																					@NonNull RequestReadFailureReason reason,
																					@Nullable Throwable throwable) {
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToReadRequest(ServerType.SSE, remoteAddress, requestTarget, reason, throwable);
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
				null,
				null,
				(metricsCollector) -> metricsCollector.didFailToReadRequest(ServerType.SSE,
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

	private void notifyDidFailToEstablishSseConnection(@NonNull Request request,
																																 @Nullable ResourceMethod resourceMethod,
																																 SseConnection.@NonNull HandshakeFailureReason reason,
																																 @Nullable Throwable throwable) {
		requireNonNull(request);
		requireNonNull(reason);

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			getLifecycleObserver().didFailToEstablishSseConnection(request, resourceMethod, reason, throwable);
		} catch (Throwable t) {
			safelyLog(LogEvent.with(LogEventType.LIFECYCLE_OBSERVER_DID_ESTABLISH_SSE_CONNECTION_FAILED,
							format("An exception occurred while invoking %s::didFailToEstablishSseConnection", LifecycleObserver.class.getSimpleName()))
					.throwable(t)
					.build());
		}

		Request failedRequest = request;
		ResourceMethod failedResourceMethod = resourceMethod;
		SseConnection.HandshakeFailureReason reasonSnapshot = reason;
		Throwable throwableSnapshot = throwable;

		safelyCollectMetrics(
				"An exception occurred while invoking MetricsCollector::didFailToEstablishSseConnection",
				failedRequest,
				failedResourceMethod,
				(metricsCollector) -> metricsCollector.didFailToEstablishSseConnection(
						failedRequest,
						failedResourceMethod,
						reasonSnapshot,
						throwableSnapshot));
	}

	protected void safelyCollectMetrics(@NonNull String message,
																			@Nullable Request request,
																			@Nullable ResourceMethod resourceMethod,
																			@NonNull Consumer<@NonNull MetricsCollector> metricsConsumer) {
		requireNonNull(message);
		requireNonNull(metricsConsumer);

		MetricsCollector metricsCollector = this.metricsCollector;

		if (metricsCollector == null)
			return;

		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			metricsConsumer.accept(metricsCollector);
		} catch (Throwable throwable) {
			safelyLog(LogEvent.with(LogEventType.METRICS_COLLECTOR_FAILED, message)
					.throwable(throwable)
					.request(request)
					.resourceMethod(resourceMethod)
					.build());
		}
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
	protected String getHost() {
		return this.host;
	}

	@NonNull
	protected Duration getRequestHeaderTimeout() {
		return this.requestHeaderTimeout;
	}

	@NonNull
	protected Duration getRequestHandlerTimeout() {
		return this.requestHandlerTimeout;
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
	protected Duration getWriteTimeout() {
		return this.writeTimeout;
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
	protected Duration getHeartbeatInterval() {
		return this.heartbeatInterval;
	}

	@NonNull
	protected Integer getMaximumRequestSizeInBytes() {
		return this.maximumRequestSizeInBytes;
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
	public Map<@NonNull ResourcePathDeclaration, @NonNull ResourceMethod> getResourceMethodsByResourcePathDeclaration() {
		return this.resourceMethodsByResourcePathDeclaration;
	}

	// Package-private for test hook
	@NonNull
	ConcurrentHashMap<@NonNull ResourcePath, @NonNull DefaultSseBroadcaster> getBroadcastersByResourcePath() {
		return this.broadcastersByResourcePath;
	}

	@NonNull
	protected ConcurrentLruMap<@NonNull ResourcePath, @NonNull ResourcePathDeclaration> getResourcePathDeclarationsByResourcePathCache() {
		return this.resourcePathDeclarationsByResourcePathCache;
	}

	@NonNull
	protected Optional<@NonNull ExecutorService> getRequestHandlerExecutorService() {
		return Optional.ofNullable(this.requestHandlerExecutorService);
	}

	@NonNull
	protected Optional<@NonNull TimeoutScheduler> getRequestHandlerTimeoutScheduler() {
		return Optional.ofNullable(this.requestHandlerTimeoutScheduler);
	}

	@NonNull
	protected Optional<@NonNull ExecutorService> getRequestReaderExecutorService() {
		return Optional.ofNullable(this.requestReaderExecutorService);
	}

	@NonNull
	protected ReentrantLock getLock() {
		return this.lock;
	}

	@NonNull
	protected Supplier<@NonNull ExecutorService> getRequestHandlerExecutorServiceSupplier() {
		return this.requestHandlerExecutorServiceSupplier;
	}

	@NonNull
	protected Supplier<@NonNull ExecutorService> getRequestReaderExecutorServiceSupplier() {
		return this.requestReaderExecutorServiceSupplier;
	}

	@NonNull
	protected Supplier<@NonNull ExecutorService> getConnectionExecutorServiceSupplier() {
		return this.connectionExecutorServiceSupplier;
	}

	@NonNull
	protected Optional<@NonNull ExecutorService> getConnectionExecutorService() {
		return Optional.ofNullable(this.connectionExecutorService);
	}

	@NonNull
	protected Integer getConcurrentConnectionLimit() {
		return this.concurrentConnectionLimit;
	}

	@NonNull
	protected Integer getConnectionQueueCapacity() {
		return this.connectionQueueCapacity;
	}

	@NonNull
	protected Boolean getVerifyConnectionOnceEstablished() {
		return this.verifyConnectionOnceEstablished;
	}

	@NonNull
	protected ConcurrentHashMap<@NonNull DefaultSseConnection, @NonNull DefaultSseBroadcaster> getGlobalConnections() {
		return this.globalConnections;
	}

	@NonNull
	protected Integer getActiveConnectionCount() {
		return this.activeConnectionCount.get();
	}

	@NonNull
	protected ConcurrentLruMap<@NonNull ResourcePath, @NonNull DefaultSseBroadcaster> getIdleBroadcastersByResourcePath() {
		return this.idleBroadcastersByResourcePath;
	}

	@NonNull
	protected AtomicBoolean getStopPoisonPill() {
		return this.stopPoisonPill;
	}

	@NonNull
	protected Optional<@NonNull Thread> getEventLoopThread() {
		return Optional.ofNullable(this.eventLoopThread);
	}

	@NonNull
	protected Optional<@NonNull RequestHandler> getRequestHandler() {
		return Optional.ofNullable(this.requestHandler);
	}

	@NonNull
	private RequestHandler requiredRequestHandler() {
		return getRequestHandler().orElseThrow(() ->
				new IllegalStateException(format("No %s was registered for %s",
						RequestHandler.class.getSimpleName(), getClass().getSimpleName())));
	}

	@NonNull
	protected LifecycleObserver getLifecycleObserver() {
		return this.lifecycleObserver;
	}

	@NonNull
	protected Optional<@NonNull MetricsCollector> getMetricsCollector() {
		return Optional.ofNullable(this.metricsCollector);
	}

	@NonNull
	protected Optional<@NonNull ResponseMarshaler> getResponseMarshaler() {
		return Optional.ofNullable(this.responseMarshaler);
	}

	@NonNull
	private MarshaledResponse serviceUnavailableHandshakeResponse(@NonNull ResponseMarshaler marshaler,
			@NonNull Request request, @Nullable ResourceMethod resourceMethod) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			return ResponseBodyCleanup.transform(marshaler.forServiceUnavailable(request, resourceMethod), marshaler::postProcess);
		}
	}

	@NonNull
	private MarshaledResponse failedHandshakeResponse(@NonNull ResponseMarshaler marshaler,
			@NonNull Request request, @NonNull Throwable failure) {
		try (LifecycleExecutionContext.Scope ignored = getLifecycleAdapter().enterCallbackExecution()) {
			return ResponseBodyCleanup.transform(marshaler.forThrowable(request, failure, null), marshaler::postProcess);
		}
	}

	@NonNull
	private ResponseMarshaler requiredResponseMarshaler() {
		return getResponseMarshaler().orElseThrow(() ->
				new IllegalStateException(format("No %s was registered for %s",
						ResponseMarshaler.class.getSimpleName(), getClass().getSimpleName())));
	}

	@Nullable
	private IdGenerator<?> getIdGenerator() {
		return this.idGenerator;
	}
}
