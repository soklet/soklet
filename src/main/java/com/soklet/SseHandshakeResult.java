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

import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.function.Function;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Represents the result of a {@link com.soklet.annotation.SseEventSource} "handshake".
 * <p>
 * Return an explicit acceptance or rejection. With the default marshaler, a
 * {@code null} result sends HTTP 204 without an internal-error diagnostic;
 * browser {@code EventSource} clients then stop reconnecting.
 * <p>
 * Once a handshake has been accepted, you may acquire a broadcaster via {@link SseServer#acquireBroadcaster(ResourcePath)}. After any configured client initializer returns successfully and the connection joins that broadcaster, it can receive subsequently broadcast Server-Sent Events. Broadcasts published before the connection joins are not buffered for it.
 * <p>
 * You might have a JavaScript Server-Sent Event client that looks like this:
 * <pre>{@code // Register an event source
 * let eventSourceUrl =
 *   'https://sse.example.com/chats/123/event-source?signingToken=xxx';
 *
 * let eventSource = new EventSource(eventSourceUrl);
 *
 * // Listen for Server-Sent Events
 * eventSource.addEventListener('chat-message', (e) => {
 *   console.log(`Chat message: ${e.data}`);
 * });}</pre>
 * <p>
 * And then a Soklet Server-Sent Event Source that looks like this, which performs the handshake:
 * <pre>{@code // Resource Method that acts as a Server-Sent Event Source
 * @SseEventSource("/chats/{chatId}/event-source")
 * public SseHandshakeResult chatEventSource(
 *   @PathParameter Long chatId,
 *   @QueryParameter String signingToken
 * ) {
 *   Chat chat = myChatService.find(chatId);
 *
 *   // Exceptions that bubble out will reject the handshake and go through the
 *   // ResponseMarshaler.forThrowable(...) path, same as non-SSE Resource Methods
 *   if (chat == null)
 *     throw new NotFoundException();
 *
 *   // You'll normally want to use a transient signing token for SSE authorization
 *   myAuthorizationService.verify(signingToken);
 *
 *   // Accept the handshake with no additional data
 *   // (or use a variant to send headers/cookies).
 *   // Can also reject via SseHandshakeResult.rejectWithResponse(...)
 *   return SseHandshakeResult.accept();
 * }}</pre>
 * <p>
 * Finally, broadcast to all clients who had their handshakes accepted:
 * <pre>{@code // Sometime later, acquire a broadcaster...
 * ResourcePath resourcePath = ResourcePath.fromPath("/chats/123/event-source");
 *
 * // ...construct the payload...
 * SseEvent event = SseEvent.withEvent("chat-message")
 *   .data("Hello, world") // often JSON
 *   .retry(Duration.ofSeconds(5))
 *   .build();
 *
 * // ...and send it to all connected clients.
 * sseServer.acquireBroadcaster(resourcePath)
 *   .ifPresent(broadcaster -> broadcaster.broadcastEvent(event));}</pre>
 * <p>
 * Full documentation is available at <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a>.
 *
 * <p>
 * This is a closed domain; exhaustive switches are supported, and any new alternative requires an explicit reviewed contract amendment.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface SseHandshakeResult permits SseHandshakeResult.Accepted, SseHandshakeResult.Rejected {
	/**
	 * Vends an instance that indicates a successful handshake, with no additional information provided.
	 * <p>
	 * For a customizable acceptance result, use {@link SseHandshakeResult.Accepted#builder()}.
	 *
	 * @return an instance that indicates a successful handshake
	 */
	@NonNull
	static Accepted accept() {
		return Accepted.DEFAULT_INSTANCE;
	}

	/**
	 * Vends an instance that indicates a successful handshake with a custom client context.
	 * <p>
	 * This is a convenience method equivalent to {@link SseHandshakeResult.Accepted#builder()}
	 * {@code .clientContext(clientContext).build()}.
	 *
	 * @param clientContext custom context to preserve for the lifetime of the SSE connection (may be {@code null})
	 * @return an instance that indicates a successful handshake with the specified client context
	 */
	@NonNull
	static Accepted acceptWithClientContext(@Nullable Object clientContext) {
		return Accepted.builder()
			.clientContext(clientContext)
			.build();
	}

	/**
	 * Vends an instance that indicates a rejected handshake along with a logical response to send to the client.
	 *
	 * @param response the response to send to the client
	 * @return an instance that indicates a rejected handshake
	 */
	@NonNull
	static Rejected rejectWithResponse(@NonNull Response response) {
		requireNonNull(response);
		return new Rejected(response);
	}

	/**
	 * Type which indicates a successful Server-Sent Event handshake.
	 * <p>
	 * A default, no-customization-permitted instance can be acquired via {@link SseHandshakeResult#accept()} and a builder which enables customization can be acquired via {@link SseHandshakeResult.Accepted#builder()}.
	 * <p>
	 * Full documentation is available at <a href="https://www.soklet.com/docs/server-sent-events#accepting-handshakes">https://www.soklet.com/docs/server-sent-events#accepting-handshakes</a>.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Accepted implements SseHandshakeResult {
		@NonNull
		static final Accepted DEFAULT_INSTANCE;

		static {
			DEFAULT_INSTANCE = new Builder().build();
		}

		/**
		 * Vends a builder for an instance that indicates a successful handshake.
		 * <p>
		 * The builder supports specifying optional response headers, cookies, and a post-handshake client initialization hook, which is useful to "catch up" in a {@code Last-Event-ID} handshake scenario.
		 *
		 * @return a builder for an instance that indicates a successful handshake
		 */
		@NonNull
		public static Builder builder() {
			return new Builder();
		}

		/**
		 * Builder used to construct instances of {@link Accepted}.
		 * <p>
		 * This class is intended for use by a single thread.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@NotThreadSafe
		public static final class Builder {
			@Nullable
			private Map<@NonNull String, @NonNull List<@NonNull String>> headers;
			@Nullable
			private List<@NonNull ResponseCookie> cookies;
			@Nullable
			private Object clientContext;
			@Nullable
			private SseClientInitializer clientInitializer;
			private boolean replayEnabled;

			private Builder() {
				// Only permit construction through Handshake builder methods
			}

			/**
			 * Replaces the custom response headers to be sent with the handshake.
			 * <p>
			 * The built-in HTTP/1.1 writer sets {@code Connection: close} and removes
			 * {@code Keep-Alive} after response postprocessing and transport decoration.
			 * Closing the socket marks the end of the event stream. A {@code Connection}
			 * option other than {@code close} or {@code keep-alive} fails the handshake.
			 * Framing headers such as {@code Content-Length} and
			 * {@code Transfer-Encoding}, and other unsupported hop-by-hop headers,
			 * cause the accepted handshake to fail closed. Accepted event streams support only
			 * absent or identity {@code Content-Encoding}. A supplied {@code text/event-stream}
			 * media type may omit the charset or declare UTF-8 once.
			 *
			 * @param headers custom response headers to send, or {@code null} or an empty map to configure no custom headers
			 * @return this builder, for chaining
			 */
			@NonNull
			public Builder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
				this.headers = headers;
				return this;
			}

			/**
			 * Replaces the custom response cookies to be sent with the handshake.
			 *
			 * @param cookies custom response cookies to send, or {@code null} or an empty list to configure no custom cookies
			 * @return this builder, for chaining
			 */
			@NonNull
			public Builder cookies(@Nullable List<@NonNull ResponseCookie> cookies) {
				this.cookies = cookies;
				return this;
			}

			/**
			 * Specifies an application-specific custom context to be preserved over the lifetime of the SSE connection.
			 * <p>
			 * For example, an application might want to broadcast differently-formatted payloads based on the client's locale - a {@link java.util.Locale} object could be specified as client context.
			 * <p>
			 * Use {@link SseConnection#getClientContext(Class)} to select recipients and
			 * group them by locale in {@link SseBroadcaster#broadcastEventBy(Function, Function)}.
			 *
			 * @param clientContext custom context, or {@code null} to configure no client context
			 * @return this builder, for chaining
			 */
			@NonNull
			public Builder clientContext(@Nullable Object clientContext) {
				this.clientContext = clientContext;
				return this;
			}

			/**
			 * Specifies custom "client initializer" function to run immediately after the handshake succeeds - useful for performing "catch-up" logic if the client had provided a {@code Last-Event-ID} request header.
			 * <p>
			 * The function is provided with a {@link SseUnicaster}, which permits sending Server-Sent Events and comments directly to the client that accepted the handshake (as opposed to a {@link SseBroadcaster}, which would send to all clients listening on the same {@link ResourcePath}).
			 * Application writes made by this initializer count against the server's
			 * per-connection queue capacity. The initializer may fill that capacity
			 * exactly; Soklet's optional connection-verification heartbeat uses no
			 * application queue slot. An initializer that exceeds the configured
			 * capacity fails with {@link IllegalStateException}, so larger catch-up
			 * histories must be paginated or otherwise limited before returning the
			 * accepted result. Overflow terminates the connection with
			 * {@link StreamTerminationReason#BACKPRESSURE}, even if the initializer catches
			 * the exception. Buffered writes may be discarded.
			 * <p>
			 * The checked initializer supports bounded setup and catch-up before connection activation; it must not
			 * run an indefinite upstream loop. Queued writes are delivered only after it returns successfully.
			 * The unicaster is for this one-time initialization and must not be retained.
			 * Broadcasts published before this client joins the broadcaster are not
			 * buffered for it; gap-free replay-to-live handoff requires application
			 * coordination beyond initializer ordering. Use {@link #replayInitializer(String, SseReplayInitializer)}
			 * to retain matching broadcasts while reading history.
			 * Passing {@code null} clears a previously configured initializer.
			 * <p>
			 * Full documentation is available at <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a>.
			 *
			 * @param clientInitializer custom function to run to initialize the client, or {@code null} to configure no client initializer
			 * @return this builder, for chaining
			 */
			@NonNull
			public Builder clientInitializer(@Nullable SseClientInitializer clientInitializer) {
				this.clientInitializer = clientInitializer;
				this.replayEnabled = false;
				return this;
			}

			/**
			 * Subscribes the client before reading application history. Broadcasts selected while the
			 * initializer runs are held until all replay writes can be sent first. Both sets of
			 * writes share the configured connection queue capacity. Overflow closes the connection
			 * with {@link StreamTerminationReason#BACKPRESSURE} and {@link SseReplayOverflowException}.
			 * Applications should persist before broadcasting and use stable event IDs to handle
			 * overlap between history and held broadcasts. A snapshot should carry the stream
			 * position it covers so clients can skip all updates already represented in its state.
			 * A browser can reconnect with the same cursor after overflow. See the
			 * <a href="https://www.soklet.com/docs/server-sent-events#client-initialization">bounded replay and snapshot recovery example</a>.
			 * This replaces any previous initializer.
			 *
			 * @param cursor application-defined starting position, or null for a fresh subscription
			 * @param initializer reads history after subscription and unicasts its events
			 * @return this builder
			 */
			public @NonNull Builder replayInitializer(@Nullable String cursor, @NonNull SseReplayInitializer initializer) {
				requireNonNull(initializer);
				this.clientInitializer = unicaster -> initializer.initialize(cursor, unicaster);
				this.replayEnabled = true;
				return this;
			}

			@NonNull
			public Accepted build() {
				return new Accepted(this);
			}
		}

		@NonNull
		private final Map<@NonNull String, @NonNull List<@NonNull String>> headers;
		@Nullable
		private volatile Headers headerFields;
		@NonNull
		private final List<@NonNull ResponseCookie> cookies;
		@Nullable
		private final Object clientContext;
		@Nullable
		private final SseClientInitializer clientInitializer;
		private final boolean replayEnabled;

		private Accepted(@NonNull Builder builder) {
			requireNonNull(builder);

			// Defensive copies
			Map<String, List<String>> headers = Utilities.immutableValueLists(builder.headers, true);
			List<ResponseCookie> cookies = builder.cookies == null ? List.of() : List.copyOf(builder.cookies);

			this.headers = headers;
			this.cookies = cookies;
			this.clientContext = builder.clientContext;
			this.clientInitializer = builder.clientInitializer;
			this.replayEnabled = builder.replayEnabled;
		}

		/**
		 * Returns the headers explicitly specified when this handshake was accepted (which may be different from the finalized map of headers sent to the client).
		 * Lookup ignores field-name case. The map exposes the stored spelling in its entries and hash code.
		 * For case-independent comparisons and hash keys, use {@link #getHeaderFields()}.
		 * A differently cased ordinary map can compare equal to this map in only one direction.
		 *
		 * @return the headers explicitly specified when this handshake was accepted
		 */
		@NonNull
		public Map<@NonNull String, @NonNull List<@NonNull String>> getHeaders() {
			return this.headers;
		}

		/**
		 * Returns immutable header fields for case-insensitive lookup and comparison.
		 * {@link Headers#asMap()} exposes the same occurrences under lowercase names.
		 *
		 * @return the header fields
		 */
		@NonNull
		public Headers getHeaderFields() {
			Headers result = this.headerFields;
			if (result == null) {
				result = Headers.fromMap(getHeaders());
				this.headerFields = result;
			}
			return result;
		}

		/**
		 * Returns the cookies explicitly specified when this handshake was accepted (which may be different from the finalized map of headers sent to the client).
		 *
		 * @return the cookies explicitly specified when this handshake was accepted
		 */
		@NonNull
		public List<@NonNull ResponseCookie> getCookies() {
			return this.cookies;
		}

		/**
		 * Returns the client context, if specified, for this accepted Server-Sent Event handshake.
		 * <p>
		 * Available through {@link SseConnection#getClientContext(Class)} when
		 * selecting recipients for {@link SseBroadcaster#broadcastEventBy(Function, Function)}.
		 *
		 * @return the client context, or {@link Optional#empty()} if none was specified
		 */
		@NonNull
		public Optional<@NonNull Object> getClientContext() {
			return Optional.ofNullable(this.clientContext);
		}

		/**
		 * Returns the client initialization function, if specified, for this accepted Server-Sent Event handshake.
		 *
		 * @return the client initialization function, or {@link Optional#empty()} if none was specified
		 */
		@NonNull
		public Optional<@NonNull SseClientInitializer> getClientInitializer() {
			return Optional.ofNullable(this.clientInitializer);
		}

		/** @return whether matching broadcasts must be retained during initialization */
		public @NonNull Boolean isReplayEnabled() {
			return this.replayEnabled;
		}

		@Override
		@NonNull
		public String toString() {
			return format("Accepted{headerCount=%d, cookieCount=%d, clientContextType=%s, hasInitializer=%s}",
					getHeaders().size(), getCookies().size(),
					this.clientContext == null ? "none" : this.clientContext.getClass().getTypeName(),
					this.clientInitializer != null);
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (this == object)
				return true;

			if (!(object instanceof Accepted accepted))
				return false;

			return Utilities.headersEqual(getHeaders(), accepted.getHeaders())
					&& Objects.equals(getCookies(), accepted.getCookies())
					&& Objects.equals(getClientContext(), accepted.getClientContext())
					&& this.replayEnabled == accepted.replayEnabled
					&& Objects.equals(getClientInitializer(), accepted.getClientInitializer());
		}

		@Override
		public int hashCode() {
			return Objects.hash(Utilities.headerHashCode(getHeaders()), getCookies(), getClientContext(), getClientInitializer(), this.replayEnabled);
		}
	}

	/**
	 * Type which indicates a rejected Server-Sent Event handshake.
	 * <p>
	 * Instances can be acquired via the {@link SseHandshakeResult#rejectWithResponse(Response)} factory method.
	 * <p>
	 * The standard SSE transport closes the connection after writing a rejected handshake.
	 * It sets {@code Connection: close} and computes the finite body length where the status permits it.
	 * A 426 response must specify valid protocols in {@code Upgrade}. The transport preserves that field
	 * and sets {@code Connection: Upgrade, close}. It removes other hop-by-hop fields and fields nominated
	 * by the application in {@code Connection}.
	 * <p>
	 * Full documentation is available at <a href="https://www.soklet.com/docs/server-sent-events#rejecting-handshakes">https://www.soklet.com/docs/server-sent-events#rejecting-handshakes</a>.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Rejected implements SseHandshakeResult {
		@NonNull
		private final Response response;

		private Rejected(@NonNull Response response) {
			requireNonNull(response);
			this.response = response;
		}

		/**
		 * The logical response to send to the client for this handshake rejection.
		 *
		 * @return the logical response for this handshake rejection
		 */
		@NonNull
		public Response getResponse() {
			return this.response;
		}

		@Override
		@NonNull
		public String toString() {
			return format("%s{response=%s}", Rejected.class.getSimpleName(), getResponse());
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (this == object)
				return true;

			if (!(object instanceof Rejected rejected))
				return false;

			return Objects.equals(getResponse(), rejected.getResponse());
		}

		@Override
		public int hashCode() {
			return Objects.hash(getResponse());
		}
	}
}
