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

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

/**
 * Contract for collecting operational metrics from Soklet.
 * <p>
 * Soklet's standard implementation, available via {@link #defaultInstance()}, supports detailed histogram collection,
 * connection accept/reject counters, immutable snapshots (via {@link #snapshot()}), and provides Prometheus
 * (text format v0.0.4) / OpenMetrics (1.0) export helpers for convenience.
 * To disable metrics collection without a custom implementation, use {@link #disabledInstance()}.
 * <p>
 * For observed HTTP GET/DELETE requests on 2025 MCP session endpoints, the default
 * collector uses the selected configured endpoint path for the HTTP route, including
 * rejected requests. It never uses query values or session IDs as route labels.
 * Custom HTTP callbacks receive the original request and a null {@link ResourceMethod},
 * because these operations are handled by the MCP transport.
 * <p>
 * Snapshot dimension keys retain nullable route accessors: a route is present exactly
 * when {@link RouteType#MATCHED} applies. This keeps these frequently used keys as
 * simple dimension carriers without allocating an Optional for each lookup. Their
 * public constructors preserve the direct-construction contract of earlier record
 * keys. The newer {@link HttpResponseStreamTerminationKey#fromDimensions(HttpServerRouteStatusKey, StreamTerminationReason)}
 * factory composes an existing route/status key with a terminal reason; it does not
 * replace the constructors of the established dimension keys.
 * <p>
 * If you prefer OpenTelemetry, Micrometer, or another metrics system for monitoring, you might choose to create your own
 * implementation of this interface.
 * <p>
 * Example configuration:
 * <pre><code>
 * SokletConfig config = SokletConfig.withHttpServer(HttpServer.fromPort(8080))
 *   // This is already the default; specifying it here is optional
 *   .metricsCollector(MetricsCollector.defaultInstance())
 *   .build();
 * </code></pre>
 * <p>
 * To disable metrics collection entirely, specify Soklet's no-op implementation:
 * <pre><code>
 * SokletConfig config = SokletConfig.withHttpServer(HttpServer.fromPort(8080))
 *   // Use this instead of null to disable metrics collection
 *   .metricsCollector(MetricsCollector.disabledInstance())
 *   .build();
 * </code></pre>
 * <p>
 * <p>All methods must be:
 * <ul>
 *   <li><strong>Thread-safe</strong> — called concurrently from multiple request threads</li>
 *   <li><strong>Non-blocking</strong> — should not perform I/O or acquire locks that might contend</li>
 *   <li><strong>Failure-tolerant</strong> — exceptions are caught and logged, never break request handling</li>
 * </ul>
 * <p>
 * Example usage:
 * <pre><code>
 * {@literal @}GET("/metrics")
 * public MarshaledResponse getMetrics(@NonNull MetricsCollector metricsCollector) {
 *   SnapshotTextOptions options = SnapshotTextOptions
 *     .fromMetricsFormat(MetricsFormat.PROMETHEUS);
 *
 *   String body = metricsCollector.snapshotText(options).orElse(null);
 *
 *   if (body == null)
 *     return MarshaledResponse.fromStatusCode(204);
 *
 *   return MarshaledResponse.withStatusCode(200)
 *     .headers(Map.of("Content-Type", List.of("text/plain; charset=UTF-8")))
 *     .body(body.getBytes(StandardCharsets.UTF_8))
 *     .build();
 * }
 * </code></pre>
 * <p>
 * See <a href="https://www.soklet.com/docs/metrics-collection">https://www.soklet.com/docs/metrics-collection</a> for detailed documentation.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface MetricsCollector {
	/**
	 * Called when a server is about to accept a new TCP connection.
	 *
	 * @param serverType    the server type that is accepting the connection
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 */
	default void willAcceptConnection(@NonNull ServerType serverType,
																		@Nullable InetSocketAddress remoteAddress) {
		// No-op by default
	}

	/**
	 * Called after a server accepts a new TCP connection.
	 *
	 * @param serverType    the server type that accepted the connection
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 */
	default void didAcceptConnection(@NonNull ServerType serverType,
																	 @Nullable InetSocketAddress remoteAddress) {
		// No-op by default
	}

	/**
	 * Called after a server fails to accept a new TCP connection.
	 *
	 * @param serverType    the server type that failed to accept the connection
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param reason        the failure reason
	 * @param throwable     an optional underlying cause, or {@code null} if not applicable
	 */
	default void didFailToAcceptConnection(@NonNull ServerType serverType,
																				 @Nullable InetSocketAddress remoteAddress,
																				 @NonNull ConnectionRejectionReason reason,
																				 @Nullable Throwable throwable) {
		// No-op by default
	}

	/**
	 * Called when a request is about to be accepted for application-level handling.
	 *
	 * @param serverType    the server type that received the request
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param requestTarget the raw request target (path + query) if known, or {@code null} if unavailable
	 */
	default void willAcceptRequest(@NonNull ServerType serverType,
																 @Nullable InetSocketAddress remoteAddress,
																 @Nullable String requestTarget) {
		// No-op by default
	}

	/**
	 * Called after a request is accepted for application-level handling.
	 *
	 * @param serverType    the server type that received the request
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param requestTarget the raw request target (path + query) if known, or {@code null} if unavailable
	 */
	default void didAcceptRequest(@NonNull ServerType serverType,
																@Nullable InetSocketAddress remoteAddress,
																@Nullable String requestTarget) {
		// No-op by default
	}

	/**
	 * Called when a request fails to be accepted before application-level handling begins.
	 * SSE request acceptance/rejection counts are not mutually exclusive: a parsed
	 * request can be accepted for handling and later rejected at handshake admission.
	 * Do not derive a request total by adding those counters.
	 *
	 * @param serverType    the server type that received the request
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param requestTarget the raw request target (path + query) if known, or {@code null} if unavailable
	 * @param reason        the rejection reason
	 * @param throwable     an optional underlying cause, or {@code null} if not applicable
	 */
	default void didFailToAcceptRequest(@NonNull ServerType serverType,
																			@Nullable InetSocketAddress remoteAddress,
																			@Nullable String requestTarget,
																			@NonNull RequestRejectionReason reason,
																			@Nullable Throwable throwable) {
		// No-op by default
	}

	/**
	 * Called when a server transport records a low-level failure or timeout outside normal application request handling.
	 *
	 * @param serverType the server type whose transport recorded the failure
	 * @param reason     the transport failure reason
	 * @param throwable  an optional underlying cause, or {@code null} if not applicable
	 */
	default void didRecordTransportFailure(@NonNull ServerType serverType,
																 @NonNull TransportFailureReason reason,
																 @Nullable Throwable throwable) {
		// No-op by default
	}

	/**
	 * Called after Soklet records an immutable semantic MCP metrics event.
	 * <p>
	 * Events expose only dimensions valid for their transition. Implementations
	 * must not block and must be safe for concurrent invocation. Exceptions are
	 * contained and surfaced through {@link LogEventType#METRICS_COLLECTOR_FAILED};
	 * they never alter MCP request handling or its wire result.
	 * <p>
	 * The built-in MCP server retains at most 4,096 pending semantic records.
	 * At capacity it omits new ordinary records, while server lifecycle records
	 * reclaim an ordinary record. Withheld transition records share that bound.
	 * Eligible records keep their enqueue order; an independent operation may
	 * deliver while another transition is withheld. Records within a transition
	 * retain their order. On overflow the default collector still accounts for changes
	 * in active requests, streams, subscriptions, handler executions and queued
	 * handlers. Those gauges can lag while retained records drain. Counters and
	 * histograms can be incomplete. Other collectors see only delivered records.
	 * Collector delivery must remain nonblocking. Final records, including ServerStopped,
	 * may arrive after run()/close() returns and after application shutdown cleanup;
	 * lifecycle completion is not a semantic-metrics flush barrier.
	 * <p>
	 * The default collector counts delivered
	 * {@link McpMetricsEvent.SubscriptionMaintenance} records by endpoint, work
	 * and outcome in {@link McpMetricsSnapshot#getSubscriptionMaintenance()}.
	 * These counts include coalescing and stale-result discards, rather than
	 * measuring unique subscriptions or started maintenance attempts.
	 *
	 * @param event immutable MCP metrics event
	 */
	default void didRecordMcpMetricsEvent(@NonNull McpMetricsEvent event) {
		// No-op by default
	}

	/**
	 * Called when Soklet is about to read or parse a request into a valid {@link Request}.
	 *
	 * @param serverType    the server type that received the request
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param requestTarget the raw request target (path + query) if known, or {@code null} if unavailable
	 */
	default void willReadRequest(@NonNull ServerType serverType,
															 @Nullable InetSocketAddress remoteAddress,
															 @Nullable String requestTarget) {
		// No-op by default
	}

	/**
	 * Called when a request was successfully read or parsed into a valid {@link Request}.
	 *
	 * @param serverType    the server type that received the request
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param requestTarget the raw request target (path + query) if known, or {@code null} if unavailable
	 */
	default void didReadRequest(@NonNull ServerType serverType,
															@Nullable InetSocketAddress remoteAddress,
															@Nullable String requestTarget) {
		// No-op by default
	}

	/**
	 * Called when a request could not be read or parsed into a valid {@link Request}.
	 *
	 * @param serverType    the server type that received the request
	 * @param remoteAddress the best-effort remote address, or {@code null} if unavailable
	 * @param requestTarget the raw request target (path + query) if known, or {@code null} if unavailable
	 * @param reason        the failure reason
	 * @param throwable     an optional underlying cause, or {@code null} if not applicable
	 */
	default void didFailToReadRequest(@NonNull ServerType serverType,
																		@Nullable InetSocketAddress remoteAddress,
																		@Nullable String requestTarget,
																		@NonNull RequestReadFailureReason reason,
																		@Nullable Throwable throwable) {
		// No-op by default
	}

	/**
	 * Called when request handling begins. The resource method may be null, including
	 * for HTTP GET/DELETE requests handled by a 2025 MCP session endpoint.
	 *
	 * @param serverType the server type that received the request
	 * @param request the actual request
	 * @param resourceMethod the resolved HTTP resource method, or null when none applies
	 */
	default void didStartRequestHandling(@NonNull ServerType serverType,
																			 @NonNull Request request,
																			 @Nullable ResourceMethod resourceMethod) {
		// No-op by default
	}

	/**
	 * Called after application request processing and response handoff. Admitted HTTP streams
	 * continue asynchronously; their terminal observations arrive through {@link #didTerminateResponseStream}.
	 */
	default void didFinishRequestHandling(@NonNull ServerType serverType,
																				@NonNull Request request,
																				@Nullable ResourceMethod resourceMethod,
																				@NonNull MarshaledResponse marshaledResponse,
																				@NonNull Duration duration,
																				@NonNull List<@NonNull Throwable> throwables) {
		// No-op by default
	}

	/**
	 * Called at handoff of a finite HTTP response when the transport knows the encoded payload length.
	 * The count excludes headers and transfer framing. HEAD contributes zero even when the response
	 * advertises the length of a GET representation. Handoff can precede socket delivery.
	 * The default implementation forwards once to {@link #didFinishRequestHandling}.
	 *
	 * @param request the original dispatched request
	 * @param resourceMethod the resolved resource method, when available
	 * @param marshaledResponse the finalized application response or its transport replacement
	 * @param duration elapsed request handling time
	 * @param throwables failures observed during processing
	 * @param encodedResponseBodySizeInBytes encoded payload length offered to the transport
	 */
	default void didFinishFiniteHttpRequestHandling(@NonNull Request request, @Nullable ResourceMethod resourceMethod,
			@NonNull MarshaledResponse marshaledResponse, @NonNull Duration duration,
			@NonNull List<@NonNull Throwable> throwables, @NonNull Long encodedResponseBodySizeInBytes) {
		didFinishRequestHandling(ServerType.HTTP, request, resourceMethod, marshaledResponse, duration, throwables);
	}

	/**
	 * Called once before an admitted HTTP response stream is offered for writing, before
	 * its producer starts and before {@link #didFinishRequestHandling}. This enrolls the original
	 * dispatched {@link Request} object by identity for a paired
	 * {@link #didTerminateResponseStream} callback; it does not mean headers or body bytes
	 * have reached the client. Finite replacements and suppressed bodies are not enrolled.
	 * <p>
	 * A custom transport that invokes this method must report one terminal callback with
	 * the exact same handle instance and original dispatched request, including failures before body production. Record elapsed
	 * request time from entry into the framework request handler using a monotonic clock.
	 * If termination occurs before handling finish, collectors must retain at most one pending
	 * terminal observation and return without waiting. Unenrolled streams are accounted at
	 * handling handoff by the default collector. Collector decorators must forward this callback
	 * to retain accounting through stream termination. Callback failures are contained by the transport.
	 *
	 * @param streamingResponseHandle the admitted HTTP response stream
	 */
	default void willWriteResponseStream(@NonNull StreamingResponseHandle streamingResponseHandle) {
		// No-op by default
	}

	/**
	 * Called once after an admitted HTTP response stream terminates. The built-in transport delivers
	 * this after metrics handling finish and before lifecycle stream observers; custom transports may
	 * report an early terminal outcome as described by {@link #willWriteResponseStream}.
	 * Finite replacements and suppressed bodies do not invoke it.
	 * The handle retains the original dispatch request. Failures are isolated from transport completion.
	 *
	 * @param streamingResponseHandle the admitted HTTP response stream
	 * @param streamTermination its logical terminal outcome; its duration covers the stream only
	 * @param requestDuration monotonic duration from request processing entry to logical transport termination,
	 *                        excluding observer queue delay and subsequent resource cleanup
	 * @param responseBodySizeInBytes payload bytes accepted by socket writes (including partial writes),
	 *                                excluding HTTP framing; simulator values count accepted materialized bytes
	 */
	default void didTerminateResponseStream(@NonNull StreamingResponseHandle streamingResponseHandle,
			@NonNull StreamTermination streamTermination, @NonNull Duration requestDuration,
			@NonNull Long responseBodySizeInBytes) {
		// No-op by default
	}

	/**
	 * Called before response data is written.
	 */
	default void willWriteResponse(@NonNull ServerType serverType,
																 @NonNull Request request,
																 @Nullable ResourceMethod resourceMethod,
																 @NonNull MarshaledResponse marshaledResponse) {
		// No-op by default
	}

	/**
	 * Called after the response is handed to transport. For streaming HTTP responses this is
	 * not body completion; use {@link #didTerminateResponseStream} for terminal observations.
	 */
	default void didWriteResponse(@NonNull ServerType serverType,
																@NonNull Request request,
																@Nullable ResourceMethod resourceMethod,
																@NonNull MarshaledResponse marshaledResponse,
																@NonNull Duration responseWriteDuration) {
		// No-op by default
	}

	/**
	 * Called after response data fails to write.
	 */
	default void didFailToWriteResponse(@NonNull ServerType serverType,
																			@NonNull Request request,
																			@Nullable ResourceMethod resourceMethod,
																			@NonNull MarshaledResponse marshaledResponse,
																			@NonNull Duration responseWriteDuration,
																			@NonNull Throwable throwable) {
		// No-op by default
	}


	/**
	 * Called before an SSE connection is established.
	 */
	default void willEstablishSseConnection(@NonNull Request request,
																											@Nullable ResourceMethod resourceMethod) {
		// No-op by default
	}

	/**
	 * Called after an SSE connection is established.
	 * <p>
	 * If client initialization fails after the accepted response has been written, the built-in SSE server
	 * invokes this callback immediately before the paired termination callbacks. The termination retains its
	 * elected reason and cause. A replaying connection joins its broadcaster before initialization, so
	 * broadcasts can select it and report drops before this callback. An ordinary initializer runs before
	 * the connection joins its broadcaster.
	 */
	default void didEstablishSseConnection(@NonNull SseConnection sseConnection) {
		// No-op by default
	}

	/**
	 * Called if an SSE connection fails to establish before an accepted response has been written.
	 * <p>
	 * Capacity rejection is {@link SseConnection.HandshakeFailureReason#CAPACITY_EXCEEDED}; request processing,
	 * response preparation and accepted-handshake response writing failures use
	 * {@link SseConnection.HandshakeFailureReason#INTERNAL_ERROR} with their cause.
	 * A routine peer disconnect while writing a rejection retains its rejection reason and records the write cause.
	 * {@link SseConnection.HandshakeFailureReason#HANDSHAKE_REJECTED}
	 * also covers finite route/method mismatch responses on the SSE listener,
	 * including HEAD and OPTIONS; an event-source method need not have run.
	 * Failure during client initialization after acceptance uses the stream-termination callbacks.
	 * <p>
	 * On the built-in SSE server, timing decides how forced shutdown classifies a parsed handshake:
	 * {@link SseConnection.HandshakeFailureReason#HANDSHAKE_REJECTED},
	 * {@link SseConnection.HandshakeFailureReason#HANDSHAKE_TIMEOUT}, or
	 * {@link SseConnection.HandshakeFailureReason#CAPACITY_EXCEEDED} with no resource method.
	 * An application failure caused by the stop interrupt keeps its usual classification. A handshake
	 * still queued for a handshake-handler worker when forced shutdown stops that executor receives
	 * no establishment callback.
	 *
	 * @param connectionHandshakeFailureReason    the handshake failure reason
	 * @param throwable an optional underlying cause, or {@code null} if not applicable
	 */
	default void didFailToEstablishSseConnection(@NonNull Request request,
																													 @Nullable ResourceMethod resourceMethod,
																													 SseConnection.@NonNull HandshakeFailureReason connectionHandshakeFailureReason,
																													 @Nullable Throwable throwable) {
		// No-op by default
	}

	/**
	 * Called before an SSE connection is terminated.
	 */
	default void willTerminateSseConnection(@NonNull SseConnection sseConnection,
																											@NonNull StreamTermination streamTermination) {
		// No-op by default
	}

	/**
	 * Called after an SSE connection is terminated.
	 */
	default void didTerminateSseConnection(@NonNull SseConnection sseConnection,
																										 @NonNull StreamTermination streamTermination) {
		// No-op by default
	}

	/**
	 * Called before an SSE event is written.
	 */
	default void willWriteSseEvent(@NonNull SseConnection sseConnection,
																				@NonNull SseEvent sseEvent) {
		// No-op by default
	}

	/**
	 * Called after an SSE event is written.
	 *
	 * @param sseConnection the connection the event was written to
	 * @param sseEvent           the event that was written
	 * @param writeDuration             how long it took to write the event; events written as one unit
	 *                                  (see {@link SseBroadcaster#broadcastEvents(java.util.List)}) each report the
	 *                                  unit's write duration and delivery lag
	 * @param deliveryLag               elapsed time between enqueue and write start, or {@code null} if unknown
	 * @param payloadBytes              size of the serialized payload in bytes, or {@code null} if unknown
	 * @param queueDepth                number of pending writes remaining at write time, or {@code null} if unknown.
	 *                                  Each event in a group counts separately, as does each comment.
	 */
	default void didWriteSseEvent(@NonNull SseConnection sseConnection,
																			 @NonNull SseEvent sseEvent,
																			 @NonNull Duration writeDuration,
																			 @Nullable Duration deliveryLag,
																			 @Nullable Integer payloadBytes,
																			 @Nullable Integer queueDepth) {
		// No-op by default
	}

	/**
	 * Called after an SSE event fails to write.
	 *
	 * @param sseConnection the connection the event was written to
	 * @param sseEvent           the event that was written
	 * @param writeDuration             how long it took to attempt the write; events written as one unit
	 *                                  (see {@link SseBroadcaster#broadcastEvents(java.util.List)}) each report the
	 *                                  unit's write duration and delivery lag
	 * @param throwable                 the failure cause
	 * @param deliveryLag               elapsed time between enqueue and write start, or {@code null} if unknown
	 * @param payloadBytes              size of the serialized payload in bytes, or {@code null} if unknown
	 * @param queueDepth                number of pending writes remaining at write time, or {@code null} if unknown.
	 *                                  Each event in a group counts separately, as does each comment.
	 */
	default void didFailToWriteSseEvent(@NonNull SseConnection sseConnection,
																						 @NonNull SseEvent sseEvent,
																						 @NonNull Duration writeDuration,
																						 @NonNull Throwable throwable,
																						 @Nullable Duration deliveryLag,
																						 @Nullable Integer payloadBytes,
																						 @Nullable Integer queueDepth) {
		// No-op by default
	}

	/**
	 * Called before an SSE comment is written.
	 */
	default void willWriteSseComment(@NonNull SseConnection sseConnection,
																							 @NonNull SseComment sseComment) {
		// No-op by default
	}

	/**
	 * Called after an SSE comment is written.
	 *
	 * @param sseConnection the connection the comment was written to
	 * @param sseComment    the comment that was written
	 * @param writeDuration             how long it took to write the comment
	 * @param deliveryLag               elapsed time between enqueue and write start, or {@code null} if unknown
	 * @param payloadBytes              size of the serialized payload in bytes, or {@code null} if unknown
	 * @param queueDepth                number of pending writes remaining at write time, or {@code null} if unknown.
	 *                                  Each event in a group counts separately, as does each comment.
	 */
	default void didWriteSseComment(@NonNull SseConnection sseConnection,
																							@NonNull SseComment sseComment,
																							@NonNull Duration writeDuration,
																							@Nullable Duration deliveryLag,
																							@Nullable Integer payloadBytes,
																							@Nullable Integer queueDepth) {
		// No-op by default
	}

	/**
	 * Called after an SSE comment fails to write.
	 *
	 * @param sseConnection the connection the comment was written to
	 * @param sseComment    the comment that was written
	 * @param writeDuration             how long it took to attempt the write
	 * @param throwable                 the failure cause
	 * @param deliveryLag               elapsed time between enqueue and write start, or {@code null} if unknown
	 * @param payloadBytes              size of the serialized payload in bytes, or {@code null} if unknown
	 * @param queueDepth                number of pending writes remaining at write time, or {@code null} if unknown.
	 *                                  Each event in a group counts separately, as does each comment.
	 */
	default void didFailToWriteSseComment(@NonNull SseConnection sseConnection,
																										@NonNull SseComment sseComment,
																										@NonNull Duration writeDuration,
																										@NonNull Throwable throwable,
																										@Nullable Duration deliveryLag,
																										@Nullable Integer payloadBytes,
																										@Nullable Integer queueDepth) {
		// No-op by default
	}

	/**
	 * Called after an SSE event is dropped before it can be enqueued for delivery.
	 * During replay initialization this can occur before {@link #didEstablishSseConnection(SseConnection)}.
	 *
	 * @param sseConnection the connection the event was targeting
	 * @param sseEvent           the event that was dropped
	 * @param reason                    the drop reason
	 * @param payloadBytes              size of the serialized payload in bytes, or {@code null} if unknown
	 * @param queueDepth                number of pending writes at drop time, or {@code null} if unknown.
	 *                                  Each event in a group counts separately, as does each comment.
	 */
	default void didDropSseEvent(@NonNull SseConnection sseConnection,
																			@NonNull SseEvent sseEvent,
																			@NonNull SseEventDropReason reason,
																			@Nullable Integer payloadBytes,
																			@Nullable Integer queueDepth) {
		// No-op by default
	}

	/**
	 * Called after an SSE comment is dropped before it can be enqueued for delivery.
	 * During replay initialization this can occur before {@link #didEstablishSseConnection(SseConnection)}.
	 *
	 * @param sseConnection the connection the comment was targeting
	 * @param sseComment    the comment that was dropped
	 * @param reason                    the drop reason
	 * @param payloadBytes              size of the serialized payload in bytes, or {@code null} if unknown
	 * @param queueDepth                number of pending writes at drop time, or {@code null} if unknown.
	 *                                  Each event in a group counts separately, as does each comment.
	 */
	default void didDropSseComment(@NonNull SseConnection sseConnection,
																						 @NonNull SseComment sseComment,
																						 @NonNull SseEventDropReason reason,
																						 @Nullable Integer payloadBytes,
																						 @Nullable Integer queueDepth) {
		// No-op by default
	}

	/**
	 * Called after a broadcast that attempts to enqueue a Server-Sent Event payload
	 * for at least one connection.
	 *
	 * @param resourcePathDeclaration     the route declaration that was broadcast to
	 * @param attempted number of offers to open connection queues, equal to enqueued plus dropped
	 * @param enqueued  number of offers accepted by the queue
	 * @param dropped   number of offers refused because the queue was full
	 */
	default void didBroadcastSseEvent(@NonNull ResourcePathDeclaration resourcePathDeclaration,
																					 @NonNull Integer attempted,
																					 @NonNull Integer enqueued,
																					 @NonNull Integer dropped) {
		// No-op by default
	}

	/**
	 * Called after a broadcast that attempts to enqueue a Server-Sent Event comment
	 * of this type for at least one connection.
	 *
	 * @param resourcePathDeclaration       the route declaration that was broadcast to
	 * @param commentType the comment type
	 * @param attempted   number of offers to open connection queues, equal to enqueued plus dropped
	 * @param enqueued    number of offers accepted by the queue
	 * @param dropped     number of offers refused because the queue was full
	 */
	default void didBroadcastSseComment(@NonNull ResourcePathDeclaration resourcePathDeclaration,
																									SseComment.@NonNull CommentType commentType,
																									@NonNull Integer attempted,
																									@NonNull Integer enqueued,
																									@NonNull Integer dropped) {
		// No-op by default
	}

	/**
	 * Returns a snapshot of metrics collected so far, if supported.
	 *
	 * @return an optional metrics snapshot
	 */
	@NonNull
	default Optional<@NonNull Snapshot> snapshot() {
		return Optional.empty();
	}

	/**
	 * Returns a text snapshot of metrics collected so far, if supported.
	 * <p>
	 * The default collector supports Prometheus (text format v0.0.4) and OpenMetrics (1.0) text exposition formats.
	 * Its OpenMetrics histogram {@code le} labels use canonical floating-point
	 * formatting (for example, {@code 128.0} and {@code 1e+06}); Prometheus
	 * retains integer finite-boundary labels. Both formats use {@code +Inf}
	 * for the overflow bucket. Thresholds and units are unchanged.
	 *
	 * @param options the snapshot rendering options
	 * @return a textual metrics snapshot, or {@link Optional#empty()} if unsupported
	 */
	@NonNull
	default Optional<@NonNull String> snapshotText(@NonNull SnapshotTextOptions options) {
		requireNonNull(options);
		return Optional.empty();
	}

	/**
	 * Resets cumulative in-memory metrics for a new observation window, if
	 * supported.
	 * <p>
	 * Implementations that track live work must preserve current gauge values
	 * and any request or connection identity state needed to match later
	 * lifecycle callbacks. A reset must not cause a matching terminal callback
	 * to underflow a live gauge. The default collector follows this contract;
	 * this default implementation is a no-op.
	 */
	default void reset() {
		// No-op by default
	}

	/**
	 * Text format to use for {@link #snapshotText(SnapshotTextOptions)}.
	 * <p>
	 * This controls serialization only; the underlying metrics data is unchanged.
	 * <p>
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 */
	enum MetricsFormat {
		/**
		 * Prometheus text exposition format (v0.0.4).
		 */
		PROMETHEUS,
		/**
		 * OpenMetrics text exposition format (1.0), including OpenMetrics
		 * counter-family naming, structurally complete histogram points,
		 * canonical floating-point {@code le} labels, and the {@code # EOF} trailer.
		 */
		OPEN_METRICS_1_0
	}

	/**
	 * Options for rendering a textual metrics snapshot.
	 * <p>
	 * Use {@link #withMetricsFormat(MetricsFormat)} to obtain a builder and customize output.
	 * <p>
	 * Key options:
	 * <ul>
	 *   <li>{@code metricFilter} allows per-sample filtering by name and labels</li>
	 *   <li>{@code histogramFormat} controls bucket vs count/sum output</li>
	 *   <li>{@code includeZeroBuckets} drops empty bucket samples when false</li>
	 * </ul>
	 * The default collector supplies {@code metricFilter} with the exact
	 * serialized label values for the selected format. A finite histogram
	 * boundary can therefore have an integer {@code le} value in Prometheus
	 * and a canonical floating-point value in OpenMetrics.
	 */
	@ThreadSafe
	final class SnapshotTextOptions {
		@NonNull
		private final MetricsFormat metricsFormat;
		@Nullable
		private final Predicate<@NonNull MetricSample> metricFilter;
		@NonNull
		private final HistogramFormat histogramFormat;
		@NonNull
		private final Boolean includeZeroBuckets;

		private SnapshotTextOptions(@NonNull Builder builder) {
			requireNonNull(builder);

			this.metricsFormat = requireNonNull(builder.metricsFormat);
			this.metricFilter = builder.metricFilter;
			this.histogramFormat = requireNonNull(builder.histogramFormat);
			this.includeZeroBuckets = builder.includeZeroBuckets == null ? true : builder.includeZeroBuckets;
		}

		/**
		 * Begins building options with the specified format.
		 *
		 * @param metricsFormat the text exposition format
		 * @return a builder seeded with the format
		 */
		@NonNull
		public static Builder withMetricsFormat(@NonNull MetricsFormat metricsFormat) {
			return new Builder(metricsFormat);
		}

		/**
		 * Creates options with the specified format and defaults for all other fields.
		 *
		 * @param metricsFormat the text exposition format
		 * @return a {@link SnapshotTextOptions} instance
		 */
		@NonNull
		public static SnapshotTextOptions fromMetricsFormat(@NonNull MetricsFormat metricsFormat) {
			return withMetricsFormat(metricsFormat).build();
		}

		/**
		 * The text exposition format to emit.
		 *
		 * @return the metrics format
		 */
		@NonNull
		public MetricsFormat getMetricsFormat() {
			return this.metricsFormat;
		}

		/**
		 * Optional filter for rendered samples.
		 *
		 * @return the filter, if present
		 */
		@NonNull
		public Optional<@NonNull Predicate<@NonNull MetricSample>> getMetricFilter() {
			return Optional.ofNullable(this.metricFilter);
		}

		/**
		 * The histogram rendering strategy.
		 *
		 * @return the histogram format
		 */
		@NonNull
		public HistogramFormat getHistogramFormat() {
			return this.histogramFormat;
		}

		/**
		 * Whether zero-count buckets should be emitted.
		 *
		 * @return {@code true} if zero-count buckets are included
		 */
		@NonNull
		public Boolean getIncludeZeroBuckets() {
			return this.includeZeroBuckets;
		}

		/**
		 * Supported histogram rendering strategies.
		 * <p>
		 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
		 *
		 */
		public enum HistogramFormat {
			/**
			 * Emit full histogram series (buckets, count, and sum).
			 */
			FULL_BUCKETS,
			/**
			 * Emit only {@code _count} and {@code _sum} samples. OpenMetrics
			 * output additionally retains the required {@code le="+Inf"} bucket.
			 */
			COUNT_SUM_ONLY,
			/**
			 * Suppress histogram output entirely.
			 */
			NONE
		}

		/**
		 * A single text-format sample with its label set.
		 * <p>
		 * Filters receive these instances for each rendered sample. For histogram buckets,
		 * the sample name includes {@code _bucket} and the labels include {@code le}.
		 * Label maps are immutable and preserve insertion order.
		 * When rendering OpenMetrics, rejecting a histogram's required
		 * {@code le="+Inf"} bucket omits that label-set's entire histogram point;
		 * rejecting exactly one of its {@code _count}/{@code _sum} pair omits both.
		 */
		@ThreadSafe
		public static final class MetricSample {
			@NonNull
			private final String name;
			@NonNull
			private final Map<@NonNull String, @NonNull String> labels;

			/**
			 * Creates a metrics sample definition.
			 *
			 * @param name   the sample name (e.g. {@code soklet_http_request_duration_nanos_bucket})
			 * @param labels the sample labels
			 */
			public MetricSample(@NonNull String name,
													@NonNull Map<@NonNull String, @NonNull String> labels) {
				this.name = requireNonNull(name);
				this.labels = Collections.unmodifiableMap(new LinkedHashMap<>(requireNonNull(labels)));
			}

			/**
			 * The name for this sample.
			 *
			 * @return the sample name
			 */
			@NonNull
			public String getName() {
				return this.name;
			}

			/**
			 * The label set for this sample.
			 *
			 * @return immutable labels
			 */
			@NonNull
			public Map<@NonNull String, @NonNull String> getLabels() {
				return this.labels;
			}
		}

		/**
		 * Builder for {@link SnapshotTextOptions}.
		 * <p>
		 * Defaults are {@link HistogramFormat#FULL_BUCKETS} and {@code includeZeroBuckets=true}.
		 */
		@NotThreadSafe
		public static final class Builder {
			@NonNull
			private final MetricsFormat metricsFormat;
			@Nullable
			private Predicate<@NonNull MetricSample> metricFilter;
			@NonNull
			private HistogramFormat histogramFormat;
			@Nullable
			private Boolean includeZeroBuckets;

			private Builder(@NonNull MetricsFormat metricsFormat) {
				this.metricsFormat = requireNonNull(metricsFormat);
				this.histogramFormat = HistogramFormat.FULL_BUCKETS;
				this.includeZeroBuckets = true;
			}

			/**
			 * Sets an optional per-sample filter.
			 *
			 * @param metricFilter the filter to apply, or {@code null} to disable filtering (the default)
			 * @return this builder
			 */
			@NonNull
			public Builder metricFilter(
					@Nullable Predicate<@NonNull MetricSample> metricFilter) {
				this.metricFilter = metricFilter;
				return this;
			}

			/**
			 * Sets how histograms are rendered in the text snapshot.
			 *
			 * @param histogramFormat the histogram format
			 * @return this builder
			 */
			@NonNull
			public Builder histogramFormat(@NonNull HistogramFormat histogramFormat) {
				this.histogramFormat = requireNonNull(histogramFormat);
				return this;
			}

			/**
			 * Controls whether zero-count buckets are emitted.
			 *
			 * @param includeZeroBuckets {@code true} to include zero-count buckets, {@code false} to omit them,
			 *                           or {@code null} to restore the default of {@code true}
			 * @return this builder
			 */
			@NonNull
			public Builder includeZeroBuckets(@Nullable Boolean includeZeroBuckets) {
				this.includeZeroBuckets = includeZeroBuckets;
				return this;
			}

			/**
			 * Builds a {@link SnapshotTextOptions} instance.
			 *
			 * @return the built options
			 */
			@NonNull
			public SnapshotTextOptions build() {
				return new SnapshotTextOptions(this);
			}
		}
	}

	/**
	 * Immutable snapshot of collected metrics.
	 * <p>
	 * Durations are in nanoseconds, sizes are in bytes, and queue depths are raw counts.
	 * Histogram values are captured as {@link HistogramSnapshot} instances.
	 * Connection counts report total accepted/rejected connections for the HTTP and SSE servers.
	 * Transport failures are reported by server type and low-level failure reason.
	 * Request read failures and request rejections are reported separately for HTTP and SSE traffic.
	 * Instances are typically produced by {@link MetricsCollector#snapshot()} but can also be built
	 * manually via {@link #builder()}.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Snapshot {
		@NonNull
		private final Long activeRequests;
		@NonNull
		private final Long activeSseStreams;
		@NonNull
		private final McpMetricsSnapshot mcpMetrics;
		@NonNull
		private final Long httpConnectionsAccepted;
		@NonNull
		private final Long httpConnectionsRejected;
		@NonNull
		private final Long sseConnectionsAccepted;
		@NonNull
		private final Long sseConnectionsRejected;
		@NonNull
		private final Map<@NonNull TransportFailureKey, @NonNull Long> transportFailures;
		@NonNull
		private final Map<@NonNull RequestReadFailureKey, @NonNull Long> httpRequestReadFailures;
		@NonNull
		private final Map<@NonNull RequestRejectionKey, @NonNull Long> httpRequestRejections;
		@NonNull
		private final Map<@NonNull RequestReadFailureKey, @NonNull Long> sseRequestReadFailures;
		@NonNull
		private final Map<@NonNull RequestRejectionKey, @NonNull Long> sseRequestRejections;
		@NonNull
		private final Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpRequestDurations;
		@NonNull
		private final Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpHandlerDurations;
		@NonNull
		private final Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpTimeToFirstByte;
		@NonNull
		private final Map<@NonNull HttpServerRouteKey, @NonNull HistogramSnapshot> httpRequestBodyBytes;
		@NonNull
		private final Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpResponseBodyBytes;
		@NonNull
		private final Map<@NonNull HttpResponseStreamTerminationKey, @NonNull Long> httpResponseStreamTerminations;
		@NonNull
		private final Map<@NonNull SseEventRouteKey, @NonNull Long> sseHandshakesAccepted;
		@NonNull
		private final Map<@NonNull SseEventRouteHandshakeFailureKey, @NonNull Long> sseHandshakesRejected;
		@NonNull
		private final Map<@NonNull SseEventRouteEnqueueOutcomeKey, @NonNull Long> sseEventEnqueueOutcomes;
		@NonNull
		private final Map<@NonNull SseCommentRouteEnqueueOutcomeKey, @NonNull Long> sseCommentEnqueueOutcomes;
		@NonNull
		private final Map<@NonNull SseEventRouteDropKey, @NonNull Long> sseEventDrops;
		@NonNull
		private final Map<@NonNull SseCommentRouteDropKey, @NonNull Long> sseCommentDrops;
		@NonNull
		private final Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseTimeToFirstEvent;
		@NonNull
		private final Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventWriteDurations;
		@NonNull
		private final Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventDeliveryLag;
		@NonNull
		private final Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventSizes;
		@NonNull
		private final Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseQueueDepth;
		@NonNull
		private final Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentDeliveryLag;
		@NonNull
		private final Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentSizes;
		@NonNull
		private final Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentQueueDepth;
		@NonNull
		private final Map<@NonNull SseStreamRouteTerminationKey, @NonNull HistogramSnapshot> sseStreamDurations;

		/**
		 * Acquires an "empty" builder for {@link Snapshot} instances.
		 *
		 * @return the builder
		 */
		@NonNull
		public static Builder builder() {
			return new Builder();
		}

		private Snapshot(@NonNull Builder builder) {
			requireNonNull(builder);

			this.activeRequests = requireNonNull(builder.activeRequests);
			this.activeSseStreams = requireNonNull(builder.activeSseStreams);
			this.mcpMetrics = requireNonNull(builder.mcpMetrics);
			this.httpConnectionsAccepted = requireNonNull(builder.httpConnectionsAccepted);
			this.httpConnectionsRejected = requireNonNull(builder.httpConnectionsRejected);
			this.sseConnectionsAccepted = requireNonNull(builder.sseConnectionsAccepted);
			this.sseConnectionsRejected = requireNonNull(builder.sseConnectionsRejected);
			this.transportFailures = copyOrEmpty(builder.transportFailures);
			this.httpRequestReadFailures = copyOrEmpty(builder.httpRequestReadFailures);
			this.httpRequestRejections = copyOrEmpty(builder.httpRequestRejections);
			this.sseRequestReadFailures = copyOrEmpty(builder.sseRequestReadFailures);
			this.sseRequestRejections = copyOrEmpty(builder.sseRequestRejections);
			this.httpRequestDurations = copyOrEmpty(builder.httpRequestDurations);
			this.httpHandlerDurations = copyOrEmpty(builder.httpHandlerDurations);
			this.httpTimeToFirstByte = copyOrEmpty(builder.httpTimeToFirstByte);
			this.httpRequestBodyBytes = copyOrEmpty(builder.httpRequestBodyBytes);
			this.httpResponseBodyBytes = copyOrEmpty(builder.httpResponseBodyBytes);
			this.httpResponseStreamTerminations = copyStreamTerminations(builder.httpResponseStreamTerminations);
			this.sseHandshakesAccepted = copyOrEmpty(builder.sseHandshakesAccepted);
			this.sseHandshakesRejected = copyOrEmpty(builder.sseHandshakesRejected);
			this.sseEventEnqueueOutcomes = copyOrEmpty(builder.sseEventEnqueueOutcomes);
			this.sseCommentEnqueueOutcomes = copyOrEmpty(builder.sseCommentEnqueueOutcomes);
			this.sseEventDrops = copyOrEmpty(builder.sseEventDrops);
			this.sseCommentDrops = copyOrEmpty(builder.sseCommentDrops);
			this.sseTimeToFirstEvent = copyOrEmpty(builder.sseTimeToFirstEvent);
			this.sseEventWriteDurations = copyOrEmpty(builder.sseEventWriteDurations);
			this.sseEventDeliveryLag = copyOrEmpty(builder.sseEventDeliveryLag);
			this.sseEventSizes = copyOrEmpty(builder.sseEventSizes);
			this.sseQueueDepth = copyOrEmpty(builder.sseQueueDepth);
			this.sseCommentDeliveryLag = copyOrEmpty(builder.sseCommentDeliveryLag);
			this.sseCommentSizes = copyOrEmpty(builder.sseCommentSizes);
			this.sseCommentQueueDepth = copyOrEmpty(builder.sseCommentQueueDepth);
			this.sseStreamDurations = copyOrEmpty(builder.sseStreamDurations);
		}

		/**
		 * Returns the number of active HTTP requests.
		 *
		 * @return the active HTTP request count
		 */
		@NonNull
		public Long getActiveRequests() {
			return this.activeRequests;
		}

		/**
		 * Returns the number of active server-sent event streams.
		 *
		 * @return the active SSE stream count
		 */
		@NonNull
		public Long getActiveSseStreams() {
			return this.activeSseStreams;
		}

		/**
		 * Returns the immutable MCP metrics aggregate.
		 * <p>
		 * This value is non-null and contains zero or empty values when no MCP
		 * metrics have been recorded.
		 *
		 * @return MCP metrics aggregate
		 */
		@NonNull
		public McpMetricsSnapshot getMcpMetrics() {
			return this.mcpMetrics;
		}


		/**
		 * Returns the total number of accepted HTTP connections.
		 *
		 * @return total accepted HTTP connections
		 */
		@NonNull
		public Long getHttpConnectionsAccepted() {
			return this.httpConnectionsAccepted;
		}

		/**
		 * Returns the total number of rejected HTTP connections.
		 *
		 * @return total rejected HTTP connections
		 */
		@NonNull
		public Long getHttpConnectionsRejected() {
			return this.httpConnectionsRejected;
		}

		/**
		 * Returns the total number of accepted SSE connections.
		 *
		 * @return total accepted SSE connections
		 */
		@NonNull
		public Long getSseConnectionsAccepted() {
			return this.sseConnectionsAccepted;
		}

		/**
		 * Returns the total number of rejected SSE connections.
		 *
		 * @return total rejected SSE connections
		 */
		@NonNull
		public Long getSseConnectionsRejected() {
			return this.sseConnectionsRejected;
		}


		/**
		 * Returns transport failure counters keyed by server type and failure reason.
		 *
		 * @return transport failure counters
		 */
		@NonNull
		public Map<@NonNull TransportFailureKey, @NonNull Long> getTransportFailures() {
			return this.transportFailures;
		}

		/**
		 * Returns HTTP request read failure counters keyed by failure reason.
		 *
		 * @return HTTP request read failure counters
		 */
		@NonNull
		public Map<@NonNull RequestReadFailureKey, @NonNull Long> getHttpRequestReadFailures() {
			return this.httpRequestReadFailures;
		}

		/**
		 * Returns HTTP request rejection counters keyed by rejection reason.
		 *
		 * @return HTTP request rejection counters
		 */
		@NonNull
		public Map<@NonNull RequestRejectionKey, @NonNull Long> getHttpRequestRejections() {
			return this.httpRequestRejections;
		}

		/**
		 * Returns SSE request read failure counters keyed by failure reason.
		 *
		 * @return SSE request read failure counters
		 */
		@NonNull
		public Map<@NonNull RequestReadFailureKey, @NonNull Long> getSseRequestReadFailures() {
			return this.sseRequestReadFailures;
		}

		/**
		 * Returns SSE request rejection counters keyed by rejection reason.
		 *
		 * @return SSE request rejection counters
		 */
		@NonNull
		public Map<@NonNull RequestRejectionKey, @NonNull Long> getSseRequestRejections() {
			return this.sseRequestRejections;
		}


		/**
		 * Returns HTTP request duration histograms keyed by server route and status class.
		 *
		 * @return HTTP request duration histograms
		 */
		@NonNull
		public Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> getHttpRequestDurations() {
			return this.httpRequestDurations;
		}

		/**
		 * Returns HTTP handler duration histograms keyed by server route and status class.
		 *
		 * @return HTTP handler duration histograms
		 */
		@NonNull
		public Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> getHttpHandlerDurations() {
			return this.httpHandlerDurations;
		}

		/**
		 * Returns HTTP time-to-first-byte approximation histograms keyed by server
		 * route and status class.
		 * <p>
		 * The default collector measures from handler start until Soklet begins the
		 * response-write path. It does not measure the instant at which the first byte
		 * reaches the network.
		 *
		 * @return HTTP response-write-start latency histograms
		 */
		@NonNull
		public Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> getHttpTimeToFirstByte() {
			return this.httpTimeToFirstByte;
		}

		/**
		 * Returns HTTP request body size histograms keyed by server route.
		 * <p>
		 * Sizes reflect the body as handlers observe it: with request decompression enabled (see
		 * {@link RequestDecompressionPolicy}), that is the decompressed size, not the wire-compressed size.
		 * Custom collectors that require the encoded payload size can use
		 * {@link Request#getEncodedBodySizeInBytes()} from request lifecycle callbacks.
		 *
		 * @return HTTP request body size histograms
		 */
		@NonNull
		public Map<@NonNull HttpServerRouteKey, @NonNull HistogramSnapshot> getHttpRequestBodyBytes() {
			return this.httpRequestBodyBytes;
		}

		/**
		 * Returns HTTP response body size histograms keyed by server route and status class.
		 *
		 * @return HTTP response body size histograms
		 */
		@NonNull
		public Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> getHttpResponseBodyBytes() {
			return this.httpResponseBodyBytes;
		}

		/** @return immutable cumulative admitted HTTP stream counts by route, wire status class and reason */
		@NonNull
		public Map<@NonNull HttpResponseStreamTerminationKey, @NonNull Long> getHttpResponseStreamTerminations() {
			return this.httpResponseStreamTerminations;
		}

		@NonNull
		private static Map<@NonNull HttpResponseStreamTerminationKey, @NonNull Long> copyStreamTerminations(
				@Nullable Map<@NonNull HttpResponseStreamTerminationKey, @NonNull Long> counts) {
			if (counts == null || counts.isEmpty()) return Collections.emptyMap();
			Map<HttpResponseStreamTerminationKey, Long> copy = new LinkedHashMap<>();
			counts.forEach((key, value) -> {
				requireNonNull(key, "HTTP stream termination key is required.");
				requireNonNull(value, "HTTP stream termination count is required.");
				if (value < 0L) throw new IllegalArgumentException("HTTP stream termination count must be nonnegative.");
				copy.put(key, value);
			});
			return Collections.unmodifiableMap(copy);
		}

		/**
		 * Returns SSE handshake acceptance counters keyed by route.
		 *
		 * @return SSE handshake acceptance counters
		 */
		@NonNull
		public Map<@NonNull SseEventRouteKey, @NonNull Long> getSseHandshakesAccepted() {
			return this.sseHandshakesAccepted;
		}

		/**
		 * Returns SSE handshake rejection counters keyed by route and failure reason.
		 *
		 * @return SSE handshake rejection counters
		 */
		@NonNull
		public Map<@NonNull SseEventRouteHandshakeFailureKey, @NonNull Long> getSseHandshakesRejected() {
			return this.sseHandshakesRejected;
		}

		/**
		 * Returns SSE event enqueue outcome counters keyed by route and outcome.
		 *
		 * @return SSE event enqueue outcome counters
		 */
		@NonNull
		public Map<@NonNull SseEventRouteEnqueueOutcomeKey, @NonNull Long> getSseEventEnqueueOutcomes() {
			return this.sseEventEnqueueOutcomes;
		}

		/**
		 * Returns SSE comment enqueue outcome counters keyed by route, comment type, and outcome.
		 *
		 * @return SSE comment enqueue outcome counters
		 */
		@NonNull
		public Map<@NonNull SseCommentRouteEnqueueOutcomeKey, @NonNull Long> getSseCommentEnqueueOutcomes() {
			return this.sseCommentEnqueueOutcomes;
		}

		/**
		 * Returns SSE event drop counters keyed by route and drop reason.
		 *
		 * @return SSE event drop counters
		 */
		@NonNull
		public Map<@NonNull SseEventRouteDropKey, @NonNull Long> getSseEventDrops() {
			return this.sseEventDrops;
		}

		/**
		 * Returns SSE comment drop counters keyed by route, comment type, and drop reason.
		 *
		 * @return SSE comment drop counters
		 */
		@NonNull
		public Map<@NonNull SseCommentRouteDropKey, @NonNull Long> getSseCommentDrops() {
			return this.sseCommentDrops;
		}

		/**
		 * Returns SSE time-to-first-event histograms keyed by route.
		 *
		 * @return SSE time-to-first-event histograms
		 */
		@NonNull
		public Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> getSseTimeToFirstEvent() {
			return this.sseTimeToFirstEvent;
		}

		/**
		 * Returns SSE event write duration histograms keyed by route.
		 *
		 * @return SSE event write duration histograms
		 */
		@NonNull
		public Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> getSseEventWriteDurations() {
			return this.sseEventWriteDurations;
		}

		/**
		 * Returns SSE event delivery lag histograms keyed by route.
		 *
		 * @return SSE event delivery lag histograms
		 */
		@NonNull
		public Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> getSseEventDeliveryLag() {
			return this.sseEventDeliveryLag;
		}

		/**
		 * Returns SSE event size histograms keyed by route.
		 *
		 * @return SSE event size histograms
		 */
		@NonNull
		public Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> getSseEventSizes() {
			return this.sseEventSizes;
		}

		/**
		 * Returns SSE queue depth histograms keyed by route.
		 *
		 * @return SSE queue depth histograms
		 */
		@NonNull
		public Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> getSseQueueDepth() {
			return this.sseQueueDepth;
		}

		/**
		 * Returns SSE comment delivery lag histograms keyed by route and comment type.
		 *
		 * @return SSE comment delivery lag histograms
		 */
		@NonNull
		public Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> getSseCommentDeliveryLag() {
			return this.sseCommentDeliveryLag;
		}

		/**
		 * Returns SSE comment size histograms keyed by route and comment type.
		 *
		 * @return SSE comment size histograms
		 */
		@NonNull
		public Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> getSseCommentSizes() {
			return this.sseCommentSizes;
		}

		/**
		 * Returns SSE comment queue depth histograms keyed by route and comment type.
		 *
		 * @return SSE comment queue depth histograms
		 */
		@NonNull
		public Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> getSseCommentQueueDepth() {
			return this.sseCommentQueueDepth;
		}

		/**
		 * Returns SSE stream duration histograms keyed by route and termination reason.
		 *
		 * @return SSE stream duration histograms
		 */
		@NonNull
		public Map<@NonNull SseStreamRouteTerminationKey, @NonNull HistogramSnapshot> getSseStreamDurations() {
			return this.sseStreamDurations;
		}


		@NonNull
		private static <K, V> Map<K, V> copyOrEmpty(@Nullable Map<K, V> map) {
			return map == null ? Map.of() : Map.copyOf(map);
		}

		/**
		 * Builder used to construct instances of {@link Snapshot}.
		 * <p>
		 * This class is intended for use by a single thread.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@NotThreadSafe
		public static final class Builder {
			@NonNull
			private Long activeRequests;
			@NonNull
			private Long activeSseStreams;
			@NonNull
			private McpMetricsSnapshot mcpMetrics;
			@NonNull
			private Long httpConnectionsAccepted;
			@NonNull
			private Long httpConnectionsRejected;
			@NonNull
			private Long sseConnectionsAccepted;
			@NonNull
			private Long sseConnectionsRejected;
			@Nullable
			private Map<@NonNull TransportFailureKey, @NonNull Long> transportFailures;
			@Nullable
			private Map<@NonNull RequestReadFailureKey, @NonNull Long> httpRequestReadFailures;
			@Nullable
			private Map<@NonNull RequestRejectionKey, @NonNull Long> httpRequestRejections;
			@Nullable
			private Map<@NonNull RequestReadFailureKey, @NonNull Long> sseRequestReadFailures;
			@Nullable
			private Map<@NonNull RequestRejectionKey, @NonNull Long> sseRequestRejections;
			@Nullable
			private Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpRequestDurations;
			@Nullable
			private Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpHandlerDurations;
			@Nullable
			private Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpTimeToFirstByte;
			@Nullable
			private Map<@NonNull HttpServerRouteKey, @NonNull HistogramSnapshot> httpRequestBodyBytes;
			@Nullable
			private Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpResponseBodyBytes;
			@Nullable
			private Map<@NonNull HttpResponseStreamTerminationKey, @NonNull Long> httpResponseStreamTerminations;
			@Nullable
			private Map<@NonNull SseEventRouteKey, @NonNull Long> sseHandshakesAccepted;
			@Nullable
			private Map<@NonNull SseEventRouteHandshakeFailureKey, @NonNull Long> sseHandshakesRejected;
			@Nullable
			private Map<@NonNull SseEventRouteEnqueueOutcomeKey, @NonNull Long> sseEventEnqueueOutcomes;
			@Nullable
			private Map<@NonNull SseCommentRouteEnqueueOutcomeKey, @NonNull Long> sseCommentEnqueueOutcomes;
			@Nullable
			private Map<@NonNull SseEventRouteDropKey, @NonNull Long> sseEventDrops;
			@Nullable
			private Map<@NonNull SseCommentRouteDropKey, @NonNull Long> sseCommentDrops;
			@Nullable
			private Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseTimeToFirstEvent;
			@Nullable
			private Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventWriteDurations;
			@Nullable
			private Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventDeliveryLag;
			@Nullable
			private Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventSizes;
			@Nullable
			private Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseQueueDepth;
			@Nullable
			private Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentDeliveryLag;
			@Nullable
			private Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentSizes;
			@Nullable
			private Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentQueueDepth;
			@Nullable
			private Map<@NonNull SseStreamRouteTerminationKey, @NonNull HistogramSnapshot> sseStreamDurations;

			private Builder() {
				this.activeRequests = 0L;
				this.activeSseStreams = 0L;
				this.mcpMetrics = McpMetricsSnapshot.emptyInstance();
				this.httpConnectionsAccepted = 0L;
				this.httpConnectionsRejected = 0L;
				this.sseConnectionsAccepted = 0L;
				this.sseConnectionsRejected = 0L;
			}

			/**
			 * Sets the active HTTP request count.
			 *
			 * @param activeRequests the active HTTP request count
			 * @return this builder
			 */
			@NonNull
			public Builder activeRequests(@NonNull Long activeRequests) {
				this.activeRequests = requireNonNull(activeRequests);
				return this;
			}

			/**
			 * Sets the active server-sent event stream count.
			 *
			 * @param activeSseStreams the active SSE stream count
			 * @return this builder
			 */
			@NonNull
			public Builder activeSseStreams(@NonNull Long activeSseStreams) {
				this.activeSseStreams = requireNonNull(activeSseStreams);
				return this;
			}

			/**
			 * Sets the immutable MCP metrics aggregate.
			 *
			 * @param mcpMetrics MCP metrics aggregate
			 * @return this builder
			 */
			@NonNull
			public Builder mcpMetrics(@NonNull McpMetricsSnapshot mcpMetrics) {
				this.mcpMetrics = requireNonNull(mcpMetrics);
				return this;
			}


			/**
			 * Sets the total number of accepted HTTP connections.
			 *
			 * @param httpConnectionsAccepted total accepted HTTP connections
			 * @return this builder
			 */
			@NonNull
			public Builder httpConnectionsAccepted(@NonNull Long httpConnectionsAccepted) {
				this.httpConnectionsAccepted = requireNonNull(httpConnectionsAccepted);
				return this;
			}

			/**
			 * Sets the total number of rejected HTTP connections.
			 *
			 * @param httpConnectionsRejected total rejected HTTP connections
			 * @return this builder
			 */
			@NonNull
			public Builder httpConnectionsRejected(@NonNull Long httpConnectionsRejected) {
				this.httpConnectionsRejected = requireNonNull(httpConnectionsRejected);
				return this;
			}

			/**
			 * Sets the total number of accepted SSE connections.
			 *
			 * @param sseConnectionsAccepted total accepted SSE connections
			 * @return this builder
			 */
			@NonNull
			public Builder sseConnectionsAccepted(@NonNull Long sseConnectionsAccepted) {
				this.sseConnectionsAccepted = requireNonNull(sseConnectionsAccepted);
				return this;
			}

			/**
			 * Sets the total number of rejected SSE connections.
			 *
			 * @param sseConnectionsRejected total rejected SSE connections
			 * @return this builder
			 */
			@NonNull
			public Builder sseConnectionsRejected(@NonNull Long sseConnectionsRejected) {
				this.sseConnectionsRejected = requireNonNull(sseConnectionsRejected);
				return this;
			}


			/**
			 * Replaces all previously configured transport failure counters keyed by server type and failure reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param transportFailures the replacement transport failure counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder transportFailures(
					@Nullable Map<@NonNull TransportFailureKey, @NonNull Long> transportFailures) {
				this.transportFailures = transportFailures;
				return this;
			}

			/**
			 * Replaces all previously configured HTTP request read failure counters keyed by failure reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param httpRequestReadFailures the replacement HTTP request read failure counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpRequestReadFailures(
					@Nullable Map<@NonNull RequestReadFailureKey, @NonNull Long> httpRequestReadFailures) {
				this.httpRequestReadFailures = httpRequestReadFailures;
				return this;
			}

			/**
			 * Replaces all previously configured HTTP request rejection counters keyed by rejection reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param httpRequestRejections the replacement HTTP request rejection counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpRequestRejections(
					@Nullable Map<@NonNull RequestRejectionKey, @NonNull Long> httpRequestRejections) {
				this.httpRequestRejections = httpRequestRejections;
				return this;
			}

			/**
			 * Replaces all previously configured SSE request read failure counters keyed by failure reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseRequestReadFailures the replacement SSE request read failure counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseRequestReadFailures(
					@Nullable Map<@NonNull RequestReadFailureKey, @NonNull Long> sseRequestReadFailures) {
				this.sseRequestReadFailures = sseRequestReadFailures;
				return this;
			}

			/**
			 * Replaces all previously configured SSE request rejection counters keyed by rejection reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseRequestRejections the replacement SSE request rejection counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseRequestRejections(
					@Nullable Map<@NonNull RequestRejectionKey, @NonNull Long> sseRequestRejections) {
				this.sseRequestRejections = sseRequestRejections;
				return this;
			}


			/**
			 * Replaces all previously configured HTTP request duration histograms keyed by server route and status class.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param httpRequestDurations the replacement HTTP request duration histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpRequestDurations(
					@Nullable Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpRequestDurations) {
				this.httpRequestDurations = httpRequestDurations;
				return this;
			}

			/**
			 * Replaces all previously configured HTTP handler duration histograms keyed by server route and status class.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param httpHandlerDurations the replacement HTTP handler duration histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpHandlerDurations(
					@Nullable Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpHandlerDurations) {
				this.httpHandlerDurations = httpHandlerDurations;
				return this;
			}

			/**
			 * Replaces all previously configured HTTP time-to-first-byte approximation
			 * histograms keyed by server route and status class. The default collector
			 * measures from handler start until Soklet begins the response-write path,
			 * not until the first byte reaches the network.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param httpTimeToFirstByte the replacement HTTP time-to-first-byte histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpTimeToFirstByte(
					@Nullable Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpTimeToFirstByte) {
				this.httpTimeToFirstByte = httpTimeToFirstByte;
				return this;
			}

			/**
			 * Replaces all previously configured HTTP request body size histograms keyed by server route.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param httpRequestBodyBytes the replacement HTTP request body size histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpRequestBodyBytes(
					@Nullable Map<@NonNull HttpServerRouteKey, @NonNull HistogramSnapshot> httpRequestBodyBytes) {
				this.httpRequestBodyBytes = httpRequestBodyBytes;
				return this;
			}

			/**
			 * Replaces all previously configured HTTP response body size histograms keyed by server route and status class.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param httpResponseBodyBytes the replacement HTTP response body size histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder httpResponseBodyBytes(
					@Nullable Map<@NonNull HttpServerRouteStatusKey, @NonNull HistogramSnapshot> httpResponseBodyBytes) {
				this.httpResponseBodyBytes = httpResponseBodyBytes;
				return this;
			}

			/**
			 * Replaces admitted HTTP stream termination counts with a defensive copy. Zero counts are retained.
			 * @param httpResponseStreamTerminations counts, or {@code null} or empty to clear; keys and values
			 *                                      must be nonnull and counts nonnegative
			 * @return this builder
			 */
			@NonNull
			public Builder httpResponseStreamTerminations(
					@Nullable Map<@NonNull HttpResponseStreamTerminationKey, @NonNull Long> httpResponseStreamTerminations) {
				this.httpResponseStreamTerminations = copyStreamTerminations(httpResponseStreamTerminations);
				return this;
			}

			/**
			 * Replaces all previously configured SSE handshake acceptance counters keyed by route.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseHandshakesAccepted the replacement SSE handshake acceptance counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseHandshakesAccepted(
					@Nullable Map<@NonNull SseEventRouteKey, @NonNull Long> sseHandshakesAccepted) {
				this.sseHandshakesAccepted = sseHandshakesAccepted;
				return this;
			}

			/**
			 * Replaces all previously configured SSE handshake rejection counters keyed by route and failure reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseHandshakesRejected the replacement SSE handshake rejection counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseHandshakesRejected(
					@Nullable Map<@NonNull SseEventRouteHandshakeFailureKey, @NonNull Long> sseHandshakesRejected) {
				this.sseHandshakesRejected = sseHandshakesRejected;
				return this;
			}

			/**
			 * Replaces all previously configured SSE event enqueue outcome counters keyed by route and outcome.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseEventEnqueueOutcomes the replacement SSE event enqueue outcome counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseEventEnqueueOutcomes(
					@Nullable Map<@NonNull SseEventRouteEnqueueOutcomeKey, @NonNull Long> sseEventEnqueueOutcomes) {
				this.sseEventEnqueueOutcomes = sseEventEnqueueOutcomes;
				return this;
			}

			/**
			 * Replaces all previously configured SSE comment enqueue outcome counters keyed by route, comment type, and outcome.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseCommentEnqueueOutcomes the replacement SSE comment enqueue outcome counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseCommentEnqueueOutcomes(
					@Nullable Map<@NonNull SseCommentRouteEnqueueOutcomeKey, @NonNull Long> sseCommentEnqueueOutcomes) {
				this.sseCommentEnqueueOutcomes = sseCommentEnqueueOutcomes;
				return this;
			}

			/**
			 * Replaces all previously configured SSE event drop counters keyed by route and drop reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseEventDrops the replacement SSE event drop counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseEventDrops(
					@Nullable Map<@NonNull SseEventRouteDropKey, @NonNull Long> sseEventDrops) {
				this.sseEventDrops = sseEventDrops;
				return this;
			}

			/**
			 * Replaces all previously configured SSE comment drop counters keyed by route, comment type, and drop reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these counters; the default is an empty map.
			 *
			 * @param sseCommentDrops the replacement SSE comment drop counters, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseCommentDrops(
					@Nullable Map<@NonNull SseCommentRouteDropKey, @NonNull Long> sseCommentDrops) {
				this.sseCommentDrops = sseCommentDrops;
				return this;
			}

			/**
			 * Replaces all previously configured SSE time-to-first-event histograms keyed by route.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseTimeToFirstEvent the replacement SSE time-to-first-event histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseTimeToFirstEvent(
					@Nullable Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseTimeToFirstEvent) {
				this.sseTimeToFirstEvent = sseTimeToFirstEvent;
				return this;
			}

			/**
			 * Replaces all previously configured SSE event write duration histograms keyed by route.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseEventWriteDurations the replacement SSE event write duration histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseEventWriteDurations(
					@Nullable Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventWriteDurations) {
				this.sseEventWriteDurations = sseEventWriteDurations;
				return this;
			}

			/**
			 * Replaces all previously configured SSE event delivery lag histograms keyed by route.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseEventDeliveryLag the replacement SSE event delivery lag histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseEventDeliveryLag(
					@Nullable Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventDeliveryLag) {
				this.sseEventDeliveryLag = sseEventDeliveryLag;
				return this;
			}

			/**
			 * Replaces all previously configured SSE event size histograms keyed by route.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseEventSizes the replacement SSE event size histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseEventSizes(
					@Nullable Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseEventSizes) {
				this.sseEventSizes = sseEventSizes;
				return this;
			}

			/**
			 * Replaces all previously configured SSE queue depth histograms keyed by route.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseQueueDepth the replacement SSE queue depth histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseQueueDepth(
					@Nullable Map<@NonNull SseEventRouteKey, @NonNull HistogramSnapshot> sseQueueDepth) {
				this.sseQueueDepth = sseQueueDepth;
				return this;
			}

			/**
			 * Replaces all previously configured SSE comment delivery lag histograms keyed by route and comment type.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseCommentDeliveryLag the replacement SSE comment delivery lag histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseCommentDeliveryLag(
					@Nullable Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentDeliveryLag) {
				this.sseCommentDeliveryLag = sseCommentDeliveryLag;
				return this;
			}

			/**
			 * Replaces all previously configured SSE comment size histograms keyed by route and comment type.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseCommentSizes the replacement SSE comment size histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseCommentSizes(
					@Nullable Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentSizes) {
				this.sseCommentSizes = sseCommentSizes;
				return this;
			}

			/**
			 * Replaces all previously configured SSE comment queue depth histograms keyed by route and comment type.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseCommentQueueDepth the replacement SSE comment queue depth histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseCommentQueueDepth(
					@Nullable Map<@NonNull SseCommentRouteKey, @NonNull HistogramSnapshot> sseCommentQueueDepth) {
				this.sseCommentQueueDepth = sseCommentQueueDepth;
				return this;
			}

			/**
			 * Replaces all previously configured SSE stream duration histograms keyed by route and termination reason.
			 * <p>
			 * Passing {@code null} or an empty map clears these histograms; the default is an empty map.
			 *
			 * @param sseStreamDurations the replacement SSE stream duration histograms, or {@code null} to clear them
			 * @return this builder
			 */
			@NonNull
			public Builder sseStreamDurations(
					@Nullable Map<@NonNull SseStreamRouteTerminationKey, @NonNull HistogramSnapshot> sseStreamDurations) {
				this.sseStreamDurations = sseStreamDurations;
				return this;
			}


			/**
			 * Builds a {@link Snapshot} instance.
			 *
			 * @return the built snapshot
			 */
			@NonNull
			public Snapshot build() {
				return new Snapshot(this);
			}
		}
	}

	/**
	 * A thread-safe histogram with fixed bucket boundaries.
	 * <p>
	 * Negative values are ignored. Buckets use inclusive upper bounds, and snapshots include
	 * an overflow bucket represented by a {@link HistogramSnapshot#getBucketBoundary(Integer)} of
	 * {@link Long#MAX_VALUE}.
	 * The sum uses floating-point accumulation and can grow beyond the signed
	 * {@code long} range. Rounding depends on magnitude and accumulation order;
	 * very small additions to a large total can be rounded away.
	 * <p>
	 * A captured snapshot's sample count equals its final cumulative bucket.
	 * Recording, snapshot reads and reset remain concurrent observations:
	 * buckets, sum and min/max do not form an atomic transaction. Records
	 * overlapping reset may be discarded or represented partly across those
	 * fields. Coordinate writers with reset for an exact observation-window
	 * boundary; previously captured snapshots remain immutable.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Histogram {
		private final long @NonNull [] bucketBoundaries;
		@NonNull
		private final LongAdder @NonNull [] bucketCounts;
		@NonNull
		private final DoubleAdder sum;
		@NonNull
		private final AtomicLong min;
		@NonNull
		private final AtomicLong max;

		/**
		 * Creates a histogram with the provided bucket boundaries.
		 *
		 * @param bucketBoundaries inclusive upper bounds for buckets
		 */
		public Histogram(long @NonNull [] bucketBoundaries) {
			requireNonNull(bucketBoundaries);

			this.bucketBoundaries = bucketBoundaries.clone();
			Arrays.sort(this.bucketBoundaries);
			this.bucketCounts = new LongAdder[this.bucketBoundaries.length + 1];
			for (int i = 0; i < this.bucketCounts.length; i++)
				this.bucketCounts[i] = new LongAdder();
			this.sum = new DoubleAdder();
			this.min = new AtomicLong(Long.MAX_VALUE);
			this.max = new AtomicLong(Long.MIN_VALUE);
		}

		/**
		 * Records a value into the histogram.
		 *
		 * @param value the value to record
		 */
		public void record(@NonNull Long value) {
			record(requireNonNull(value).longValue());
		}

		// Internal collectors retain the allocation-free primitive path.
		void record(long value) {
			if (value < 0)
				return;

			this.sum.add((double) value);
			updateMin(value);
			updateMax(value);

			int bucketIndex = bucketIndex(value);
			this.bucketCounts[bucketIndex].increment();
		}

		/**
		 * Captures an immutable snapshot of the histogram.
		 * Its count equals the final captured cumulative bucket, including
		 * during concurrent recording or reset. Other fields may reflect
		 * different instants; see the class concurrency contract.
		 *
		 * @return the histogram snapshot
		 */
		@NonNull
		public HistogramSnapshot snapshot() {
			long[] boundariesWithOverflow = Arrays.copyOf(this.bucketBoundaries, this.bucketBoundaries.length + 1);
			boundariesWithOverflow[boundariesWithOverflow.length - 1] = Long.MAX_VALUE;

			long[] cumulativeCounts = new long[this.bucketCounts.length];
			long cumulative = 0;
			for (int i = 0; i < this.bucketCounts.length; i++) {
				cumulative += this.bucketCounts[i].sum();
				cumulativeCounts[i] = cumulative;
			}

			long countSnapshot = cumulative;
			double sumSnapshot = this.sum.sum();
			long minSnapshot = this.min.get();
			long maxSnapshot = this.max.get();

			// Long.MAX_VALUE is both the empty sentinel and a valid sample.
			if (minSnapshot == Long.MAX_VALUE && countSnapshot == 0)
				minSnapshot = 0;
			if (maxSnapshot == Long.MIN_VALUE)
				maxSnapshot = 0;

			return new HistogramSnapshot(boundariesWithOverflow, cumulativeCounts, countSnapshot, sumSnapshot, minSnapshot, maxSnapshot);
		}

		/**
		 * Resets all bucket counts, the sum and min/max values.
		 * This does not establish an atomic boundary with concurrent records
		 * or snapshots. With writers quiescent, all histogram state is cleared.
		 */
		public void reset() {
			this.sum.reset();
			this.min.set(Long.MAX_VALUE);
			this.max.set(Long.MIN_VALUE);
			for (LongAdder bucket : this.bucketCounts)
				bucket.reset();
		}

		private int bucketIndex(long value) {
			for (int i = 0; i < this.bucketBoundaries.length; i++)
				if (value <= this.bucketBoundaries[i])
					return i;

			return this.bucketBoundaries.length;
		}

		private void updateMin(long value) {
			long current;
			while (value < (current = this.min.get())) {
				if (this.min.compareAndSet(current, value))
					break;
			}
		}

		private void updateMax(long value) {
			long current;
			while (value > (current = this.max.get())) {
				if (this.max.compareAndSet(current, value))
					break;
			}
		}
	}

	/**
	 * Immutable snapshot of a {@link Histogram}.
	 * <p>
	 * Bucket counts are cumulative. Boundaries are inclusive upper bounds, and the final
	 * boundary is {@link Long#MAX_VALUE} to represent the overflow bucket. Units are the same
	 * as values passed to {@link Histogram#record(Long)}.
	 * The sum is an approximate floating-point total; counts, boundaries and
	 * min/max remain integer values. All public scalar values and inputs are
	 * nonnull references. Constructor bucket lists are defensively copied.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class HistogramSnapshot {
		private final long @NonNull [] bucketBoundaries;
		private final long @NonNull [] bucketCumulativeCounts;
		private final long count;
		private final double sum;
		private final long min;
		private final long max;

		/**
		 * Creates an immutable histogram snapshot.
		 *
		 * @param bucketBoundaries       inclusive upper bounds for buckets, including overflow
		 * @param bucketCumulativeCounts cumulative counts for each bucket
		 * @param count                  total number of samples recorded
		 * @param sum                    finite, nonnegative floating-point sum of recorded values
		 * @param min                    smallest recorded value (or 0 if none)
		 * @param max                    largest recorded value (or 0 if none)
		 * @throws NullPointerException if an argument or bucket-list element is null
		 * @throws IllegalArgumentException if the bucket lists differ in size, or the sum is not finite and nonnegative
		 */
		public HistogramSnapshot(@NonNull List<@NonNull Long> bucketBoundaries,
				@NonNull List<@NonNull Long> bucketCumulativeCounts,
				@NonNull Long count, @NonNull Double sum,
				@NonNull Long min, @NonNull Long max) {
			this(primitiveValues(bucketBoundaries), primitiveValues(bucketCumulativeCounts),
					requireNonNull(count), requireNonNull(sum), requireNonNull(min), requireNonNull(max));
		}

		// Owns arrays captured by Histogram or copied from the public constructor's lists.
		private HistogramSnapshot(long @NonNull [] bucketBoundaries,
				long @NonNull [] bucketCumulativeCounts,
				long count, double sum, long min, long max) {
			requireNonNull(bucketBoundaries);
			requireNonNull(bucketCumulativeCounts);

			if (bucketBoundaries.length != bucketCumulativeCounts.length)
				throw new IllegalArgumentException("Bucket boundaries and cumulative counts must be the same length");
			if (!Double.isFinite(sum) || sum < 0D)
				throw new IllegalArgumentException("Histogram sum must be finite and nonnegative");

			this.bucketBoundaries = bucketBoundaries;
			this.bucketCumulativeCounts = bucketCumulativeCounts;
			this.count = count;
			this.sum = sum == 0D ? 0D : sum;
			this.min = min;
			this.max = max;
		}

		private static long @NonNull [] primitiveValues(@NonNull List<@NonNull Long> values) {
			requireNonNull(values);
			long[] result = new long[values.size()];
			for (int index = 0; index < result.length; index++)
				result[index] = requireNonNull(values.get(index));
			return result;
		}

		/**
		 * Number of histogram buckets, including the overflow bucket.
		 *
		 * @return the bucket count
		 */
		@NonNull
		public Integer getBucketCount() {
			return this.bucketBoundaries.length;
		}

		/**
		 * The inclusive upper bound for the bucket at the given index.
		 *
		 * @param index the bucket index
		 * @return the bucket boundary
		 */
		@NonNull
		public Long getBucketBoundary(@NonNull Integer index) {
			return this.bucketBoundaries[requireNonNull(index)];
		}

		/**
		 * The cumulative count for the bucket at the given index.
		 *
		 * @param index the bucket index
		 * @return the cumulative count
		 */
		@NonNull
		public Long getBucketCumulativeCount(@NonNull Integer index) {
			return this.bucketCumulativeCounts[requireNonNull(index)];
		}

		/**
		 * Total number of recorded values.
		 * For snapshots captured by {@link Histogram#snapshot()}, this equals
		 * the final cumulative bucket. Independently constructed snapshots
		 * retain the count supplied to their constructor.
		 *
		 * @return the count
		 */
		@NonNull
		public Long getCount() {
			return this.count;
		}

		/**
		 * Approximate floating-point sum of recorded values, in their original units.
		 * Rounding can lose small additions to a large total and can depend on
		 * concurrent accumulation order. This is an operational metric, not
		 * an exact-accounting total. Empty histograms return {@code 0.0}.
		 *
		 * @return the finite, nonnegative sum without signed-long saturation
		 */
		@NonNull
		public Double getSum() {
			return this.sum;
		}

		/**
		 * Smallest recorded value, or 0 if no values were recorded.
		 *
		 * @return the minimum value
		 */
		@NonNull
		public Long getMin() {
			return this.min;
		}

		/**
		 * Largest recorded value, or 0 if no values were recorded.
		 *
		 * @return the maximum value
		 */
		@NonNull
		public Long getMax() {
			return this.max;
		}

		/**
		 * Returns an approximate percentile based on bucket boundaries.
		 *
		 * @param percentile percentile between 0 and 100
		 * @return the approximated percentile value
		 */
		@NonNull
		public Long getPercentile(@NonNull Double percentile) {
			requireNonNull(percentile);
			if (percentile <= 0.0)
				return this.min;
			if (percentile >= 100.0)
				return this.max;
			if (this.count == 0)
				return 0L;

			long threshold = (long) Math.ceil((percentile / 100.0) * this.count);

			for (int i = 0; i < this.bucketCumulativeCounts.length; i++) {
				if (this.bucketCumulativeCounts[i] < threshold)
					continue;

				long boundary = this.bucketBoundaries[i];
				return boundary == Long.MAX_VALUE ? this.max : boundary;
			}

			return this.bucketBoundaries[this.bucketBoundaries.length - 1];
		}

		/**
		 * Returns a diagnostic summary of this histogram snapshot.
		 *
		 * @return histogram summary
		 */
		@Override
		@NonNull
		public String toString() {
			return String.format(Locale.ROOT, "%s{count=%d, min=%d, max=%d, sum=%s, bucketBoundaries=%s}",
					getClass().getSimpleName(), this.count, this.min, this.max, this.sum, Arrays.toString(this.bucketBoundaries));
		}
	}

	/**
	 * Low-level server transport failure reasons.
	 *
	 * <p>
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	enum TransportFailureReason {
		/**
		 * A request header/body read timed out.
		 */
		REQUEST_READ_TIMEOUT,
		/**
		 * A request exceeded configured transport limits.
		 */
		REQUEST_TOO_LARGE,
		/**
		 * A request could not be parsed by the transport.
		 */
		MALFORMED_REQUEST,
		/**
		 * A socket read failed.
		 */
		READ_ERROR,
		/**
		 * A response write failed.
		 */
		WRITE_ERROR,
		/**
		 * A non-streaming response made no write progress before its idle timeout.
		 */
		RESPONSE_WRITE_IDLE_TIMEOUT,
		/**
		 * A response-ready callback failed before the response could be written.
		 */
		RESPONSE_READY_ERROR,
		/**
		 * A request-timeout callback failed.
		 */
		REQUEST_READ_TIMEOUT_ERROR,
		/**
		 * A response-write-idle-timeout callback failed.
		 */
		RESPONSE_WRITE_IDLE_TIMEOUT_ERROR,
		/**
		 * The listening socket failed while attempting to accept a connection.
		 */
		ACCEPT_LOOP_ERROR,
		/**
		 * A successfully accepted socket could not be handed off to a connection event loop before request handling began.
		 */
		CONNECTION_SETUP_ERROR,
		/**
		 * A transport event-loop task failed.
		 */
		TASK_ERROR,
		/**
		 * A timeout scheduler task failed.
		 */
		TIMEOUT_TASK_ERROR,
		/**
		 * A selection-key dispatch failed.
		 */
		SELECTION_KEY_ERROR,
		/**
		 * A connection registration failed.
		 */
		REGISTER_ERROR,
		/**
		 * A socket write made no progress before its timeout.
		 */
		WRITE_TIMEOUT,
		/**
		 * A transport event-loop terminated after an unrecoverable error.
		 */
		EVENT_LOOP_TERMINATED,
		/**
		 * The transport reported a failure that Soklet does not classify.
		 */
		UNKNOWN
	}

	/**
	 * Indicates whether a request was matched to a {@link ResourcePathDeclaration}.
	 *
	 * <p>
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	enum RouteType {
		/**
		 * The request matched a {@link ResourcePathDeclaration}.
		 */
		MATCHED,
		/**
		 * The request did not match any {@link ResourcePathDeclaration}.
		 */
		UNMATCHED
	}

	/**
	 * Outcomes for a Server-Sent Event enqueue attempt.
	 *
	 * <p>
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	enum SseEventEnqueueOutcome {
		/**
		 * An enqueue attempt to a connection was made.
		 */
		ATTEMPTED,
		/**
		 * An enqueue attempt succeeded.
		 */
		ENQUEUED,
		/**
		 * An enqueue attempt failed because the payload was dropped.
		 */
		DROPPED
	}

	/**
	 * Reasons a Server-Sent Event payload or comment was dropped before it could be written.
	 *
	 * <p>
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	enum SseEventDropReason {
		/**
		 * The per-connection write queue was full.
		 */
		QUEUE_FULL
	}

	/**
	 * Key for transport failures grouped by server type and reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class TransportFailureKey {
		@NonNull
		private final ServerType serverType;
		@NonNull
		private final TransportFailureReason reason;

		/**
		 * Creates a transport failure key.
		 *
		 * @param serverType server that recorded the failure
		 * @param reason fixed transport failure reason
		 */
		public TransportFailureKey(@NonNull ServerType serverType,
				@NonNull TransportFailureReason reason) {
			this.serverType = requireNonNull(serverType);
			this.reason = requireNonNull(reason);
		}

		/** @return server that recorded the failure */
		@NonNull
		public ServerType getServerType() {
			return this.serverType;
		}

		/** @return fixed transport failure reason */
		@NonNull
		public TransportFailureReason getReason() {
			return this.reason;
		}

		/** @return whether both transport-failure dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof TransportFailureKey key))
				return false;
			return this.serverType == key.serverType && this.reason == key.reason;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.serverType, this.reason);
		}

		/** @return diagnostic rendering of the transport-failure dimensions */
		@Override
		@NonNull
		public String toString() {
			return "TransportFailureKey{serverType=" + this.serverType
					+ ", reason=" + this.reason + "}";
		}
	}

	/**
	 * Key for request read failures grouped by reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class RequestReadFailureKey {
		@NonNull
		private final RequestReadFailureReason reason;

		/**
		 * Creates a request read failure key.
		 *
		 * @param reason fixed request read failure reason
		 */
		public RequestReadFailureKey(@NonNull RequestReadFailureReason reason) {
			this.reason = requireNonNull(reason);
		}

		/** @return fixed request read failure reason */
		@NonNull
		public RequestReadFailureReason getReason() {
			return this.reason;
		}

		/** @return whether both keys have the same reason */
		@Override
		public boolean equals(@Nullable Object other) {
			return this == other || (other instanceof RequestReadFailureKey key
					&& this.reason == key.reason);
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return this.reason.hashCode();
		}

		/** @return diagnostic rendering of the request-read failure reason */
		@Override
		@NonNull
		public String toString() {
			return "RequestReadFailureKey{reason=" + this.reason + "}";
		}
	}

	/**
	 * Key for request rejections grouped by reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class RequestRejectionKey {
		@NonNull
		private final RequestRejectionReason reason;

		/**
		 * Creates a request rejection key.
		 *
		 * @param reason fixed request rejection reason
		 */
		public RequestRejectionKey(@NonNull RequestRejectionReason reason) {
			this.reason = requireNonNull(reason);
		}

		/** @return fixed request rejection reason */
		@NonNull
		public RequestRejectionReason getReason() {
			return this.reason;
		}

		/** @return whether both keys have the same reason */
		@Override
		public boolean equals(@Nullable Object other) {
			return this == other || (other instanceof RequestRejectionKey key
					&& this.reason == key.reason);
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return this.reason.hashCode();
		}

		/** @return diagnostic rendering of the request-rejection reason */
		@Override
		@NonNull
		public String toString() {
			return "RequestRejectionKey{reason=" + this.reason + "}";
		}
	}

	/**
	 * Key for metrics grouped by HTTP method and route match information.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class HttpServerRouteKey {
		@NonNull
		private final HttpMethod method;
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		private final int hash;

		/**
		 * Creates an HTTP route key.
		 *
		 * @param method HTTP method
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 */
		public HttpServerRouteKey(@NonNull HttpMethod method,
				@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration) {
			this.method = requireNonNull(method);
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.hash = Objects.hash(this.method, this.routeType, this.resourcePathDeclaration);
		}

		/** @return HTTP method */
		@NonNull
		public HttpMethod getHttpMethod() {
			return this.method;
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return whether all HTTP route dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof HttpServerRouteKey key))
				return false;
			return this.method == key.method && this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration);
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return this.hash;
		}

		/** @return diagnostic rendering of the HTTP route dimensions */
		@Override
		@NonNull
		public String toString() {
			return "HttpServerRouteKey{method=" + this.method + ", routeType="
					+ this.routeType + ", route=" + this.resourcePathDeclaration + "}";
		}
	}

	/** Immutable admitted HTTP response stream termination dimensions. Diagnostics redact application dimensions. */
	@ThreadSafe
	final class HttpResponseStreamTerminationKey {
		@NonNull private final HttpServerRouteStatusKey httpServerRouteStatusKey;
		@NonNull private final StreamTerminationReason reason;

		private HttpResponseStreamTerminationKey(@NonNull HttpServerRouteStatusKey httpServerRouteStatusKey,
				@NonNull StreamTerminationReason streamTerminationReason) {
			this.httpServerRouteStatusKey = requireNonNull(httpServerRouteStatusKey);
			this.reason = requireNonNull(streamTerminationReason);
		}

		/**
		 * @param httpServerRouteStatusKey HTTP method, route and actual wire status class
		 * @param streamTerminationReason logical terminal reason
		 * @return immutable dimensions
		 */
		@NonNull
		public static HttpResponseStreamTerminationKey fromDimensions(@NonNull HttpServerRouteStatusKey httpServerRouteStatusKey,
				@NonNull StreamTerminationReason streamTerminationReason) {
			return new HttpResponseStreamTerminationKey(httpServerRouteStatusKey, streamTerminationReason);
		}

		/** @return HTTP method, route and actual wire status class */
		@NonNull public HttpServerRouteStatusKey getHttpServerRouteStatusKey() { return this.httpServerRouteStatusKey; }
		/** @return logical terminal reason */
		@NonNull public StreamTerminationReason getReason() { return this.reason; }
		/** @return whether both dimensions are equal */
		@Override public boolean equals(@Nullable Object other) {
			return this == other || (other instanceof HttpResponseStreamTerminationKey key
					&& this.httpServerRouteStatusKey.equals(key.httpServerRouteStatusKey) && this.reason == key.reason);
		}
		/** @return value based hash code */
		@Override public int hashCode() { return Objects.hash(this.httpServerRouteStatusKey, this.reason); }
		/** @return diagnostic rendering with application dimensions redacted */
		@Override @NonNull public String toString() {
			return "HttpResponseStreamTerminationKey{httpServerRouteStatusKey=<redacted>, reason=" + this.reason + "}";
		}
	}

	/**
	 * Key for metrics grouped by HTTP method, route match information, and status class (e.g. 2xx).
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class HttpServerRouteStatusKey {
		@NonNull
		private final HttpMethod method;
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		@NonNull
		private final String statusClass;
		private final int hash;

		/**
		 * Creates an HTTP route and status key.
		 *
		 * @param method HTTP method
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param statusClass one of {@code 1xx}, {@code 2xx}, {@code 3xx}, {@code 4xx},
		 *                    {@code 5xx}, or {@code unknown}
		 * @throws IllegalArgumentException if the route dimensions disagree or the
		 *                                  status class is outside this bounded vocabulary
		 */
		public HttpServerRouteStatusKey(@NonNull HttpMethod method,
				@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				@NonNull String statusClass) {
			this.method = requireNonNull(method);
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.statusClass = requireStatusClass(statusClass);
			this.hash = Objects.hash(this.method, this.routeType, this.resourcePathDeclaration,
					this.statusClass);
		}

		/** @return HTTP method */
		@NonNull
		public HttpMethod getHttpMethod() {
			return this.method;
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return HTTP status class */
		@NonNull
		public String getStatusClass() {
			return this.statusClass;
		}

		/** @return whether all HTTP route and status dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof HttpServerRouteStatusKey key))
				return false;
			return this.method == key.method && this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.statusClass.equals(key.statusClass);
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return this.hash;
		}

		/** @return diagnostic rendering of the HTTP route and status dimensions */
		@Override
		@NonNull
		public String toString() {
			return "HttpServerRouteStatusKey{method=" + this.method
					+ ", routeType=" + this.routeType + ", route=" + this.resourcePathDeclaration
					+ ", statusClass=" + this.statusClass + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event comment type and route match information.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseCommentRouteKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		private final SseComment.@NonNull CommentType commentType;

		/**
		 * Creates an SSE comment route key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param commentType SSE comment type
		 */
		public SseCommentRouteKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				SseComment.@NonNull CommentType commentType) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.commentType = requireNonNull(commentType);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return SSE comment type */
		public SseComment.@NonNull CommentType getCommentType() {
			return this.commentType;
		}

		/** @return whether all SSE comment route dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseCommentRouteKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.commentType == key.commentType;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration, this.commentType);
		}

		/** @return diagnostic rendering of the SSE comment route dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseCommentRouteKey{routeType=" + this.routeType + ", route="
					+ this.resourcePathDeclaration + ", commentType=" + this.commentType + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event route match information.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseEventRouteKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;

		/**
		 * Creates an SSE event route key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 */
		public SseEventRouteKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return whether both SSE event route dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseEventRouteKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration);
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration);
		}

		/** @return diagnostic rendering of the SSE event route dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseEventRouteKey{routeType=" + this.routeType + ", route="
					+ this.resourcePathDeclaration + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event route match information and handshake failure reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseEventRouteHandshakeFailureKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		private final SseConnection.@NonNull HandshakeFailureReason
				handshakeFailureReason;

		/**
		 * Creates an SSE handshake failure key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param handshakeFailureReason fixed handshake failure reason
		 */
		public SseEventRouteHandshakeFailureKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				SseConnection.@NonNull HandshakeFailureReason
						handshakeFailureReason) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.handshakeFailureReason = requireNonNull(handshakeFailureReason);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return fixed handshake failure reason */
		public SseConnection.@NonNull HandshakeFailureReason
		getHandshakeFailureReason() {
			return this.handshakeFailureReason;
		}

		/** @return whether all SSE handshake-failure dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseEventRouteHandshakeFailureKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.handshakeFailureReason == key.handshakeFailureReason;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration,
					this.handshakeFailureReason);
		}

		/** @return diagnostic rendering of the SSE handshake-failure dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseEventRouteHandshakeFailureKey{routeType="
					+ this.routeType + ", route=" + this.resourcePathDeclaration
					+ ", handshakeFailureReason=" + this.handshakeFailureReason
					+ "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event route match information and enqueue outcome.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseEventRouteEnqueueOutcomeKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		@NonNull
		private final SseEventEnqueueOutcome outcome;

		/**
		 * Creates an SSE enqueue outcome key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param outcome fixed enqueue outcome
		 */
		public SseEventRouteEnqueueOutcomeKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				@NonNull SseEventEnqueueOutcome outcome) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.outcome = requireNonNull(outcome);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return fixed enqueue outcome */
		@NonNull
		public SseEventEnqueueOutcome getOutcome() {
			return this.outcome;
		}

		/** @return whether all SSE enqueue-outcome dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseEventRouteEnqueueOutcomeKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.outcome == key.outcome;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration, this.outcome);
		}

		/** @return diagnostic rendering of the SSE enqueue-outcome dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseEventRouteEnqueueOutcomeKey{routeType="
					+ this.routeType + ", route=" + this.resourcePathDeclaration + ", outcome="
					+ this.outcome + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event comment type, route match information, and enqueue outcome.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseCommentRouteEnqueueOutcomeKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		private final SseComment.@NonNull CommentType commentType;
		@NonNull
		private final SseEventEnqueueOutcome eventEnqueueOutcome;

		/**
		 * Creates an SSE comment enqueue outcome key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param commentType SSE comment type
		 * @param eventEnqueueOutcome fixed enqueue outcome
		 */
		public SseCommentRouteEnqueueOutcomeKey(
				@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				SseComment.@NonNull CommentType commentType,
				@NonNull SseEventEnqueueOutcome eventEnqueueOutcome) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.commentType = requireNonNull(commentType);
			this.eventEnqueueOutcome = requireNonNull(eventEnqueueOutcome);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return SSE comment type */
		public SseComment.@NonNull CommentType getCommentType() {
			return this.commentType;
		}

		/** @return fixed enqueue outcome */
		@NonNull
		public SseEventEnqueueOutcome getEventEnqueueOutcome() {
			return this.eventEnqueueOutcome;
		}

		/** @return whether all SSE comment enqueue dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseCommentRouteEnqueueOutcomeKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.commentType == key.commentType
					&& this.eventEnqueueOutcome == key.eventEnqueueOutcome;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration, this.commentType,
					this.eventEnqueueOutcome);
		}

		/** @return diagnostic rendering of the SSE comment enqueue dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseCommentRouteEnqueueOutcomeKey{routeType="
					+ this.routeType + ", route=" + this.resourcePathDeclaration + ", commentType="
					+ this.commentType + ", outcome=" + this.eventEnqueueOutcome + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event route match information and drop reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseEventRouteDropKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		@NonNull
		private final SseEventDropReason dropReason;

		/**
		 * Creates an SSE event drop key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param dropReason fixed drop reason
		 */
		public SseEventRouteDropKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				@NonNull SseEventDropReason dropReason) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.dropReason = requireNonNull(dropReason);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return fixed drop reason */
		@NonNull
		public SseEventDropReason getDropReason() {
			return this.dropReason;
		}

		/** @return whether all SSE event-drop dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseEventRouteDropKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.dropReason == key.dropReason;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration, this.dropReason);
		}

		/** @return diagnostic rendering of the SSE event-drop dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseEventRouteDropKey{routeType=" + this.routeType
					+ ", route=" + this.resourcePathDeclaration + ", dropReason="
					+ this.dropReason + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event comment type, route match information, and drop reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseCommentRouteDropKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		private final SseComment.@NonNull CommentType commentType;
		@NonNull
		private final SseEventDropReason eventDropReason;

		/**
		 * Creates an SSE comment drop key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param commentType SSE comment type
		 * @param eventDropReason fixed drop reason
		 */
		public SseCommentRouteDropKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				SseComment.@NonNull CommentType commentType,
				@NonNull SseEventDropReason eventDropReason) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.commentType = requireNonNull(commentType);
			this.eventDropReason = requireNonNull(eventDropReason);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return SSE comment type */
		public SseComment.@NonNull CommentType getCommentType() {
			return this.commentType;
		}

		/** @return fixed drop reason */
		@NonNull
		public SseEventDropReason getEventDropReason() {
			return this.eventDropReason;
		}

		/** @return whether all SSE comment-drop dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseCommentRouteDropKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.commentType == key.commentType
					&& this.eventDropReason == key.eventDropReason;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration, this.commentType,
					this.eventDropReason);
		}

		/** @return diagnostic rendering of the SSE comment-drop dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseCommentRouteDropKey{routeType=" + this.routeType
					+ ", route=" + this.resourcePathDeclaration + ", commentType="
					+ this.commentType + ", dropReason=" + this.eventDropReason + "}";
		}
	}

	/**
	 * Key for metrics grouped by Server-Sent Event stream route match information and termination reason.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class SseStreamRouteTerminationKey {
		@NonNull
		private final RouteType routeType;
		@Nullable
		private final ResourcePathDeclaration resourcePathDeclaration;
		@NonNull
		private final StreamTerminationReason terminationReason;

		/**
		 * Creates an SSE stream termination key.
		 *
		 * @param routeType whether a route matched
		 * @param resourcePathDeclaration matched route, or {@code null} when unmatched
		 * @param terminationReason fixed stream termination reason
		 */
		public SseStreamRouteTerminationKey(@NonNull RouteType routeType,
				@Nullable ResourcePathDeclaration resourcePathDeclaration,
				@NonNull StreamTerminationReason terminationReason) {
			validateRouteDimensions(routeType, resourcePathDeclaration);
			this.routeType = routeType;
			this.resourcePathDeclaration = resourcePathDeclaration;
			this.terminationReason = requireNonNull(terminationReason);
		}

		/** @return whether a route matched */
		@NonNull
		public RouteType getRouteType() {
			return this.routeType;
		}

		/** @return matched route, or {@code null} when unmatched */
		@Nullable
		public ResourcePathDeclaration getResourcePathDeclaration() {
			return this.resourcePathDeclaration;
		}

		/** @return fixed stream termination reason */
		@NonNull
		public StreamTerminationReason getTerminationReason() {
			return this.terminationReason;
		}

		/** @return whether all SSE stream-termination dimensions are equal */
		@Override
		public boolean equals(@Nullable Object other) {
			if (this == other)
				return true;
			if (!(other instanceof SseStreamRouteTerminationKey key))
				return false;
			return this.routeType == key.routeType
					&& Objects.equals(this.resourcePathDeclaration, key.resourcePathDeclaration)
					&& this.terminationReason == key.terminationReason;
		}

		/** @return value-based hash code */
		@Override
		public int hashCode() {
			return Objects.hash(this.routeType, this.resourcePathDeclaration,
					this.terminationReason);
		}

		/** @return diagnostic rendering of the SSE termination dimensions */
		@Override
		@NonNull
		public String toString() {
			return "SseStreamRouteTerminationKey{routeType=" + this.routeType
					+ ", route=" + this.resourcePathDeclaration + ", terminationReason="
					+ this.terminationReason + "}";
		}
	}

	@NonNull
	private static String requireStatusClass(@NonNull String statusClass) {
		requireNonNull(statusClass);
		return switch (statusClass) {
			case "1xx", "2xx", "3xx", "4xx", "5xx", "unknown" -> statusClass;
			default -> throw new IllegalArgumentException("Unsupported HTTP status class.");
		};
	}

	private static void validateRouteDimensions(@NonNull RouteType routeType,
			@Nullable ResourcePathDeclaration resourcePathDeclaration) {
		requireNonNull(routeType);
		if (routeType == RouteType.MATCHED && resourcePathDeclaration == null)
			throw new IllegalArgumentException(
					"Route must be provided when RouteType is MATCHED");
		if (routeType == RouteType.UNMATCHED && resourcePathDeclaration != null)
			throw new IllegalArgumentException(
					"Route must be null when RouteType is UNMATCHED");
	}


	/**
	 * Acquires a threadsafe {@link MetricsCollector} instance with sensible defaults.
	 * <p>
	 * This method is guaranteed to return a new instance.
	 *
	 * Each aggregate map retains at most 8,192 keys in approximate least-recently-used order.
	 * Evicted keys restart their cumulative counts from zero on the next observation.
	 *
	 * @return a {@code MetricsCollector} with default settings
	 */
	@NonNull
	static MetricsCollector defaultInstance() {
		return DefaultMetricsCollector.defaultInstance();
	}

	/**
	 * Acquires a threadsafe {@link MetricsCollector} instance that performs no work.
	 * <p>
	 * This method is useful when you want to explicitly disable metrics collection without writing your own implementation.
	 * <p>
	 * The returned instance is guaranteed to be a JVM-wide singleton.
	 *
	 * @return a no-op {@code MetricsCollector}
	 */
	@NonNull
	static MetricsCollector disabledInstance() {
		return DisabledMetricsCollector.defaultInstance();
	}
}
