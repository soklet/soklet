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
import java.time.Instant;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * Represents characteristics of a long-running connection that has been established with a {@link SseServer}.
 * <p>
 * Implementations use identity equality. A given connection is represented by the same
 * instance in broadcast selectors, termination predicates,
 * {@link LifecycleObserver lifecycle observers}, and {@link MetricsCollector metrics collectors}.
 * <p>
 * See <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a> for general Server-Sent Event documentation and <a href="https://www.soklet.com/docs/request-lifecycle#server-sent-events">https://www.soklet.com/docs/request-lifecycle#server-sent-events</a> for lifecycle-specific documentation.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface SseConnection {
	/**
	 * The request made by the client to the <em>Event Source Method</em> which accepted the SSE handshake and established the connection.
	 *
	 * @return the request made by the client to the <em>Event Source Method</em>
	 */
	@NonNull
	Request getRequest();

	/**
	 * Returns the <em>Event Source Method</em> that provided the accepted handshake for this connection.
	 *
	 * @return the <em>Event Source Method</em> that provided the accepted handshake for this connection
	 */
	@NonNull
	ResourceMethod getResourceMethod();

	/**
	 * Returns the moment at which this connection was established.
	 *
	 * @return the moment at which this connection was established.
	 */
	@NonNull
	Instant getEstablishedAt();

	/**
	 * Returns the connection-specific context as provided by an accepted handshake.
	 * <p>
	 * This is the same object instance supplied to the accepted handshake. The application owns its state.
	 *
	 * @return the connection-specific context, or {@link Optional#empty()} if none was specified
	 */
	@NonNull
	Optional<@NonNull Object> getClientContext();

	/**
	 * Returns the accepted handshake's client context if it is an instance of the requested type.
	 *
	 * @param <T> the requested context type
	 * @param contextType the reference type to check, including a superclass or interface of the context
	 * @return the typed context, or empty if absent or not an instance of the requested type
	 * @throws IllegalArgumentException if the class represents a primitive type or {@code void}
	 */
	@NonNull
	default <T> Optional<@NonNull T> getClientContext(@NonNull Class<@NonNull T> contextType) {
		requireNonNull(contextType);
		if (contextType.isPrimitive())
			throw new IllegalArgumentException("Use a reference type for SSE client context: " + contextType.getTypeName());
		return getClientContext().filter(contextType::isInstance).map(contextType::cast);
	}

	/**
	 * Categorizes why a Server-Sent Event handshake failed.
	 * <p>
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 */
	enum HandshakeFailureReason {
		/**
		 * The SSE handshake did not complete in time.
		 */
		HANDSHAKE_TIMEOUT,
		/**
		 * The SSE handshake completed with a non-accepted result, or shutdown prevented an
		 * accepted handshake from establishing a stream. Shutdown cases include an accepted result
		 * that could not reserve a connection while the server was stopping, and a handshake worker
		 * that found forced shutdown had already closed the connection of its parsed request before
		 * resource invocation.
		 */
		HANDSHAKE_REJECTED,
		/**
		 * An unexpected error occurred while establishing the SSE connection, or an
		 * accepted handshake response could not be written (including a peer disconnect).
		 * A routine disconnect while writing a rejection preserves its original
		 * {@link #HANDSHAKE_REJECTED} or {@link #CAPACITY_EXCEEDED} classification.
		 */
		INTERNAL_ERROR,
		/**
		 * The server could not admit the stream because its connection or lifecycle capacity was
		 * reached, or because the handshake-handler executor rejected the handshake's dispatch.
		 * A dispatch rejection has no resource method, including during forced shutdown when a
		 * parsed request reaches dispatch after that executor has stopped.
		 */
		CAPACITY_EXCEEDED
	}

}
