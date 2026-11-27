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

import javax.annotation.concurrent.ThreadSafe;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

/**
 * Broadcasts a <a href="https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events/Using_server-sent_events">Server-Sent Event</a> payload to all or selected clients listening on a {@link ResourcePath}.
 * <p>
 * For example:
 * <pre>{@code // Acquire our SSE broadcaster (sends to anyone listening to "/examples/123")
 * SseServer server = ...;
 * ResourcePath resourcePath = ResourcePath.fromPath("/examples/123");
 *
 * // Create our SSE payload
 * SseEvent event = SseEvent.withEvent("test")
 *   .data("example")
 *   .build();
 *
 * // Publish SSE payload to all listening clients
 * server.acquireBroadcaster(resourcePath)
 *   .ifPresent(broadcaster -> broadcaster.broadcastEvent(event));}</pre>
 * <p>
 * Soklet's default {@link SseServer} implementation guarantees at most one broadcaster is registered per {@link ResourcePath} at a time; instances may be recreated after becoming idle. That implementation is responsible for the creation and management of {@link SseBroadcaster} instances.
 * <p>
 * The built-in server queues broadcasts issued sequentially on one thread in call order for each
 * selected connection. Concurrent broadcasts can interleave differently on different connections.
 * Publish order-sensitive updates from one ordered feed or include a cursor so clients can detect gaps.
 * <p>
 * You may acquire a broadcaster via {@link SseServer#acquireBroadcaster(ResourcePath)}.
 * <p>
 * Soklet's default {@link SseServer} gives each connection a bounded queue of pending writes; see {@link SseServer.Builder#connectionQueueCapacity(Integer)}. A broadcast that finds a connection's queue full closes that connection with {@link StreamTerminationReason#BACKPRESSURE} and discards the writes still queued for it. Pace bursts larger than that capacity, or raise it.
 * <p>
 * See <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a> for detailed documentation.
 * <p>
 * Formal specification is available at <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events">https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface SseBroadcaster {
	/**
	 * The runtime Resource Path with which this broadcaster is associated.
	 * <p>
	 * The built-in server may return distinct handles for the same {@link ResourcePath};
	 * their object identity is not a connection or broadcaster identity.
	 * <p>
	 * For example, a client may register for SSE broadcasts for <em>Resource Method</em> {@code @SseEventSource("/examples/{exampleId}")} by making a request to {@code GET /examples/123}.
	 * <p>
	 * A handle for {@code /examples/123} can be used to send SSE payloads to all
	 * currently connected clients on that path via {@link #broadcastEvent(SseEvent)}.
	 *
	 * @return the runtime Resource Path instance with which this broadcaster is associated
	 */
	@NonNull
	ResourcePath getResourcePath();

	/**
	 * Approximately how many clients are listening to this broadcaster's {@link ResourcePath}?
	 * <p>
	 * For performance reasons, this number may be an estimate, or a snapshot of a recent moment-in-time.
	 * It's possible for some clients to have already disconnected, but we won't know until we attempt to broadcast to them.
	 * After {@link SseServer#terminateConnections(Predicate)} returns, the built-in server may still count
	 * a connection awaiting cleanup. The simulator removes a registered connection during termination.
	 *
	 * @return the approximate number of clients listening on this path
	 */
	@NonNull
	Long getClientCount();

	/**
	 * Broadcasts a Server-Sent Event payload to all clients listening to this broadcaster's {@link ResourcePath}.
	 * <p>
	 * In practice, implementations will generally return "immediately" and broadcast operation[s] will occur on separate threads of execution.
	 * <p>
	 * However, mock implementations may wish to block until broadcasts have completed - for example, to simplify automated testing.
	 *
	 * @param sseEvent the Server-Sent Event payload to broadcast
	 */
	void broadcastEvent(@NonNull SseEvent sseEvent);

	/**
	 * Broadcasts a single Server-Sent Event to connections that satisfy the predicate.
	 * Selection and failure handling follow {@link #broadcastEventBy(Function, Function)}.
	 *
	 * @param connectionPredicate selects the connections that receive the event
	 * @param sseEvent the event payload to broadcast
	 */
	default void broadcastEvent(@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate,
														 @NonNull SseEvent sseEvent) {
		requireNonNull(connectionPredicate);
		requireNonNull(sseEvent);
		Optional<Boolean> selected = Optional.of(Boolean.TRUE);
		broadcastEventBy(connection -> connectionPredicate.test(connection)
				? selected : Optional.empty(), key -> sseEvent);
	}

	/**
	 * Selects recipients and generates one Server-Sent Event per group.
	 * <p>
	 * Selection runs once per open connection encountered on the calling thread. A connection may
	 * be selected before {@link LifecycleObserver#didEstablishSseConnection(SseConnection)}
	 * runs. Use the connection's client context or other in-memory state for selection.
	 * A result of {@link Optional#empty()} skips the connection without queuing a
	 * payload, counting a delivery attempt, or reporting a failure.
	 * <p>
	 * When migrating a 4.0.0 selector, replace casts and {@code instanceof} checks on its argument
	 * with {@link SseConnection#getClientContext(Class)}. The argument is now the connection.
	 * A test against an application interface or non-final context class can still compile and
	 * return false for every connection. Negating that test can select every viewer.
	 * <p>
	 * The provider runs on the calling thread once per distinct selected key and is
	 * skipped for an empty audience. A transport that serializes events does so at most once
	 * per key. The cache lasts for this invocation only. Keys must have stable equality
	 * and hash codes during the call. Equal keys must identify the same authorized
	 * payload, including any differences in visibility and localization.
	 * A policy change during payload generation does not recheck earlier selections.
	 * Publish the new policy and call {@link SseServer#terminateConnections(Predicate)}
	 * to end affected streams and discard their queued frames.
	 * <p>
	 * A selector that throws or returns {@code null} excludes that connection and
	 * is reported as a per-connection failure. A provider that throws or returns
	 * {@code null}, or a payload serialization failure, is reported once per key.
	 * Other recipients continue. The built-in server normally queues selected
	 * payloads for delivery on separate threads.
	 *
	 * @param <T> the type of the grouping key
	 * @param keySelector selects a grouping key or returns empty to skip the connection
	 * @param eventProvider a function that provides the {@link SseEvent} for a given key
	 */
	<T> void broadcastEventBy(
			@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
			@NonNull Function<? super @NonNull T, ? extends @NonNull SseEvent> eventProvider);

	/**
	 * Broadcasts a single Server-Sent Event comment to all clients listening to this broadcaster's {@link ResourcePath}.
	 * <p>
	 * Use {@link SseComment#heartbeatInstance()} to emit a heartbeat comment.
	 * <p>
	 * In practice, implementations will generally return "immediately" and broadcast operation[s] will occur on separate threads of execution.
	 * <p>
	 * However, mock implementations may wish to block until broadcasts have completed - for example, to simplify automated testing.
	 *
	 * @param sseComment the comment payload to broadcast
	 */
	void broadcastComment(@NonNull SseComment sseComment);

	/**
	 * Broadcasts a single Server-Sent Event comment to connections that satisfy the predicate.
	 * Selection and failure handling follow {@link #broadcastCommentBy(Function, Function)}.
	 *
	 * @param connectionPredicate selects the connections that receive the comment
	 * @param sseComment the comment payload to broadcast
	 */
	default void broadcastComment(@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate,
															 @NonNull SseComment sseComment) {
		requireNonNull(connectionPredicate);
		requireNonNull(sseComment);
		Optional<Boolean> selected = Optional.of(Boolean.TRUE);
		broadcastCommentBy(connection -> connectionPredicate.test(connection)
				? selected : Optional.empty(), key -> sseComment);
	}

	/**
	 * Selects recipients and generates one Server-Sent Event comment per group.
	 * The selection, grouping, and failure rules of {@link #broadcastEventBy(Function, Function)}
	 * also apply here.
	 *
	 * @param <T> the type of the grouping key
	 * @param keySelector selects a grouping key or returns empty to skip the connection
	 * @param commentProvider a function that provides the comment payload for a given key
	 */
	<T> void broadcastCommentBy(
			@NonNull Function<? super @NonNull SseConnection, ? extends @NonNull Optional<? extends @NonNull T>> keySelector,
			@NonNull Function<? super @NonNull T, ? extends @NonNull SseComment> commentProvider);
}
