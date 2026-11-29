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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Encapsulates a <a href="https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events/Using_server-sent_events">Server-Sent Event</a> payload that can be sent across the wire to a client.
 * <p>
 * For example:
 * <pre>{@code  SseEvent event = SseEvent.withEvent("example")
 *   .data("""
 *     {
 *       "testing": 123,
 *       "value": "abc"
 *     }
 *     """)
 *   .id(UUID.randomUUID().toString())
 *   .retry(Duration.ofSeconds(5))
 *   .build();}</pre>
 * <p>
 * Threadsafe instances can be acquired via these builder factory methods:
 * <ul>
 *   <li>{@link #withEvent(String)} (builder primed with an event value)</li>
 *   <li>{@link #withData(String)} (builder primed with a data value)</li>
 *   <li>{@link #builder()} ("empty" builder suitable for constructing special cases like {@code retry}-only or {@code id}-only events.)</li>
 * </ul>
 * <p>
 * Browser {@code EventSource} dispatches a message only when the payload includes a {@code data} field.
 * An event name alone does not dispatch a message. Use {@code .data("")} to dispatch an event with empty data.
 * {@code id}-only and {@code retry}-only payloads update the client's reconnect state without dispatching a message.
 * <p>
 * See <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a> for detailed documentation.
 * <p>
 * Formal specification is available at <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events">https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class SseEvent {
	@Nullable
	private final String id;
	@Nullable
	private final String event;
	@Nullable
	private final String data;
	@Nullable
	private final Duration retry;

	/**
	 * Acquires a builder for {@link SseEvent} instances, seeded with an {@code event} value.
	 * <p>
	 * Include {@code .data(...)} for browser {@code EventSource} message delivery;
	 * {@code .data("")} delivers an event with empty data. An event name without data does not dispatch a message.
	 *
	 * @param event the {@code event} value for the instance
	 * @return the builder
	 */
	@NonNull
	public static Builder withEvent(@Nullable String event) {
		return new Builder().event(event);
	}

	/**
	 * Acquires a builder for {@link SseEvent} instances, seeded with a {@code data} value.
	 *
	 * @param data the {@code data} value for the instance
	 * @return the builder
	 */
	@NonNull
	public static Builder withData(@Nullable String data) {
		return new Builder().data(data);
	}

	/**
	 * Acquires an "empty" builder for {@link SseEvent} instances, useful for creating special cases like {@code retry}-only or {@code id}-only events.
	 * <p>
	 * Payloads without data do not dispatch a browser {@code EventSource} message.
	 * {@code id}-only and {@code retry}-only payloads can still update the client's reconnect state.
	 *
	 * @return the builder
	 */
	@NonNull
	public static Builder builder() {
		return new Builder();
	}

	protected SseEvent(@NonNull Builder builder) {
		requireNonNull(builder);

		this.id = builder.id;
		this.event = builder.event;
		this.data = builder.data;
		this.retry = builder.retry;

		// Ensure legal construction
		if (this.id == null && this.event == null && this.data == null
				&& this.retry == null)
			throw new IllegalArgumentException(format(
					"%s must specify at least one of 'id', 'event', 'data', or 'retry'.",
					SseEvent.class.getSimpleName()));

		if (this.retry != null) {
			try {
				// Validate the whole-millisecond wire value and negative fractions that would truncate to zero.
				if (this.retry.toMillis() < 0 || this.retry.isNegative())
					throw new IllegalArgumentException(format("%s 'retry' values must be non-negative. You supplied '%s'",
							SseEvent.class.getSimpleName(), this.retry));
			} catch (ArithmeticException overflow) {
				throw new IllegalArgumentException("Server-Sent Event retry must be representable in milliseconds", overflow);
			}
		}

		if (this.event != null && containsLineBreaks(this.event))
			throw new IllegalArgumentException(format("%s 'event' values must not contain CR or LF characters. You supplied '%s'",
					SseEvent.class.getSimpleName(), Utilities.printableString(this.event)));

		if (this.id != null && (containsLineBreaks(this.id) || this.id.contains("\u0000")))
			throw new IllegalArgumentException(format("%s 'id' values must not contain NUL (\\u0000), CR, or LF characters. You supplied '%s'",
					SseEvent.class.getSimpleName(), Utilities.printableString(this.id)));
	}

	@NonNull
	private Boolean containsLineBreaks(@NonNull String string) {
		requireNonNull(string);
		return string.indexOf('\n') >= 0 || string.indexOf('\r') >= 0;
	}

	/**
	 * Builder used to construct instances of {@link SseEvent} via {@link SseEvent#withEvent(String)}, {@link SseEvent#withData(String)}, or {@link SseEvent#builder()}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Builder {
		@Nullable
		private String id;
		@Nullable
		private String event;
		@Nullable
		private String data;
		@Nullable
		private Duration retry;

		protected Builder() {
			// Nothing to do
		}

		/**
		 * Sets this event's {@code id} value. Passing {@code null} clears any
		 * previously configured value. A non-null value must not contain NUL, CR, or
		 * LF characters. For replay, use an ID that survives HTTP header parsing,
		 * such as a UUID or a base64url-encoded key. Leading and trailing spaces
		 * and tabs can disappear from the reconnecting client's {@code Last-Event-ID}.
		 *
		 * @param id the event ID, or {@code null} to clear it
		 * @return this builder
		 */
		@NonNull
		public Builder id(@Nullable String id) {
			this.id = id;
			return this;
		}

		/**
		 * Sets this event's {@code event} value. Passing {@code null} clears any
		 * previously configured value. A non-null value must not contain CR or LF
		 * characters.
		 *
		 * @param event the event value, or {@code null} to clear it
		 * @return this builder
		 */
		@NonNull
		public Builder event(@Nullable String event) {
			this.event = event;
			return this;
		}

		/**
		 * Sets this event's {@code data} payload. Passing {@code null} clears any
		 * previously configured payload.
		 *
		 * @param data the data payload, or {@code null} to clear it
		 * @return this builder
		 */
		@NonNull
		public Builder data(@Nullable String data) {
			this.data = data;
			return this;
		}

		/**
		 * Sets this event's non-negative {@code retry} duration. Passing {@code null}
		 * clears any previously configured duration.
		 * <p>
		 * At {@link #build()}, the whole-millisecond value must fit in a {@code long}.
		 * The wire value discards fractional milliseconds; a non-negative duration below one millisecond
		 * writes {@code retry: 0}. The supplied duration is retained by {@link SseEvent#getRetry()}.
		 *
		 * @param retry the retry duration, or {@code null} to clear it
		 * @return this builder
		 */
		@NonNull
		public Builder retry(@Nullable Duration retry) {
			this.retry = retry;
			return this;
		}

		@NonNull
		public SseEvent build() {
			return new SseEvent(this);
		}
	}

	@Override
	@NonNull
	public String toString() {
		List<String> components = new ArrayList<>(4);

		if (this.event != null)
			components.add("event=<redacted>");
		if (this.id != null)
			components.add("id=<redacted>");
		if (this.retry != null)
			components.add(format("retry=%s", this.retry));
		if (this.data != null)
			components.add(format("data=[%d characters]", this.data.length()));

		return format("%s{%s}", getClass().getSimpleName(), components.stream().collect(Collectors.joining(", ")));
	}

	/**
	 * The {@code id} for this Server-Sent Event, used by clients to populate the {@code Last-Event-ID} request header should a reconnect occur.
	 * <p>
	 * Formal specification is available at <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events">https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events</a>.
	 *
	 * @return the optional {@code id} for this Server-Sent Event
	 */
	@NonNull
	public Optional<@NonNull String> getId() {
		return Optional.ofNullable(this.id);
	}

	/**
	 * The {@code event} value for this Server-Sent Event.
	 * <p>
	 * Formal specification is available at <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events">https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events</a>.
	 *
	 * @return the optional {@code event} value for this Server-Sent Event
	 */
	@NonNull
	public Optional<@NonNull String> getEvent() {
		return Optional.ofNullable(this.event);
	}

	/**
	 * The {@code data} payload for this Server-Sent Event.
	 * <p>
	 * Formal specification is available at <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events">https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events</a>.
	 *
	 * @return the optional {@code data} payload for this Server-Sent Event
	 */
	@NonNull
	public Optional<@NonNull String> getData() {
		return Optional.ofNullable(this.data);
	}

	/**
	 * The {@code retry} duration for this Server-Sent Event.
	 * <p>
	 * Returns the supplied duration. Its non-negative whole-millisecond value fits in a {@code long};
	 * wire serialization discards fractional milliseconds.
	 * <p>
	 * Formal specification is available at <a href="https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events">https://html.spec.whatwg.org/multipage/server-sent-events.html#server-sent-events</a>.
	 *
	 * @return the optional {@code retry} duration for this Server-Sent Event
	 */
	@NonNull
	public Optional<@NonNull Duration> getRetry() {
		return Optional.ofNullable(this.retry);
	}
}
