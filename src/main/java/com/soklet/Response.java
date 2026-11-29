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
import java.util.Collections;
import java.util.ArrayList;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.function.Consumer;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Represents a logical HTTP response returned by a <em>Resource Method</em>.
 * <p>
 * Your application's {@link ResponseMarshaler} is responsible for taking the {@link Response} returned by a <em>Resource Method</em> as input
 * and creating a finalized binary representation ({@link MarshaledResponse}), suitable for sending to clients over the wire.
 * <p>
 * Instances can be acquired via these builder factory methods:
 * <ul>
 *   <li>{@link #withStatusCode(Integer)} (builder primed with status code)</li>
 *   <li>{@link #withRedirect(RedirectType, String)} (builder primed with redirect info)</li>
 * </ul>
 * Convenience instance factories are also available via {@link #fromStatusCode(Integer)} and {@link #fromRedirect(RedirectType, String)}.
 * <p>
 * Header and cookie collections are immutable snapshots, including the lists of header values.
 * <p>
 * The built-in HTTP transport requires final ordinary response statuses from {@code 200} through
 * {@code 599} and owns finite-response wire framing. For finite responses it controls {@code Connection}, {@code Content-Length} and
 * {@code Transfer-Encoding}, removes other hop-by-hop and Connection-nominated fields, and preserves
 * a valid explicit representation length supplied by final HEAD marshaling when its status allows it.
 * The default HEAD marshaler computes that length from the body, including for an explicit HEAD
 * resource method. A bodyless explicit HEAD method can use a custom
 * {@link ResponseMarshaler.Builder.HeadHandler} or final {@link ResponseMarshaler.Builder.PostProcessor}
 * to advertise a nonzero representation length.
 * A validated {@code 426} response may advertise {@code Upgrade}.
 * <p>
 * The default response marshaler passes {@code byte[]} bodies as binary data and renders other ordinary logical values
 * using {@link Object#toString()}. It rejects {@link java.nio.file.Path}, {@link java.io.File}, {@link java.nio.ByteBuffer},
 * {@link java.io.InputStream}, {@link java.nio.channels.FileChannel}, and {@link StreamingResponseBody} bodies instead of
 * rendering resource handles as text. Return a {@link MarshaledResponse} with its finite body or streaming body configured
 * instead. Use {@link MarshaledResponse.Builder#body(java.nio.file.Path)} for files (converting a {@code File} with
 * {@link java.io.File#toPath()}),
 * {@link MarshaledResponse.Builder#body(java.nio.ByteBuffer)} for buffers, and
 * {@link MarshaledResponse.Builder#body(java.nio.channels.FileChannel, Long, Long, Boolean)} for file channels.
 * For an input stream, use {@link StreamingResponseBody#fromInputStream(StreamResourceFactory)}
 * with a factory that opens a new stream when production starts.
 * Supplying a logical body does not transfer ownership of its resource or cause it to be closed, including when default
 * marshaling rejects it. A custom {@link ResponseMarshaler.Builder.ResourceMethodHandler} or {@link ResponseMarshaler}
 * can explicitly implement other serialization behavior.
 * <p>
 * Full documentation is available at <a href="https://www.soklet.com/docs/response-writing">https://www.soklet.com/docs/response-writing</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class Response {
	@NonNull
	private final Integer statusCode;
	@NonNull
	private final List<@NonNull ResponseCookie> cookies;
	@NonNull
	private final Map<@NonNull String, @NonNull List<@NonNull String>> headers;
	@Nullable
	private volatile Headers headerFields;
	@Nullable
	private final Object body;

	/**
	 * Acquires a builder for {@link Response} instances.
	 *
	 * @param statusCode the HTTP status code for this request ({@code 200, 201, etc.})
	 * @return the builder
	 */
	@NonNull
	public static Builder withStatusCode(@NonNull Integer statusCode) {
		requireNonNull(statusCode);
		return new Builder(statusCode);
	}

	/**
	 * Creates a {@link Response} with the given status code and no additional customization.
	 *
	 * @param statusCode the HTTP status code for this request ({@code 200, 201, etc.})
	 * @return a {@link Response} instance
	 */
	@NonNull
	public static Response fromStatusCode(@NonNull Integer statusCode) {
		return withStatusCode(statusCode).build();
	}

	/**
	 * Acquires a builder for {@link Response} instances that are intended to redirect the client.
	 * The location must be an already encoded ASCII URI reference, relative or absolute.
	 * Soklet copies it to {@code Location} without URI encoding. Encode non-ASCII components
	 * before calling this method, for example with {@link java.net.URI#toASCIIString()}.
	 *
	 * @param redirectType the kind of redirect to perform, for example {@link RedirectType#HTTP_307_TEMPORARY_REDIRECT}
	 * @param location     the encoded ASCII URI reference to redirect to
	 * @return the builder
	 */
	@NonNull
	public static Builder withRedirect(@NonNull RedirectType redirectType,
																		 @NonNull String location) {
		requireNonNull(redirectType);
		requireNonNull(location);
		return new Builder(redirectType, location);
	}

	/**
	 * Creates a redirect {@link Response} with no additional customization.
	 * The location has the same encoded ASCII URI-reference requirement as
	 * {@link #withRedirect(RedirectType, String)}.
	 *
	 * @param redirectType the kind of redirect to perform, for example {@link RedirectType#HTTP_307_TEMPORARY_REDIRECT}
	 * @param location     the encoded ASCII URI reference to redirect to
	 * @return a {@link Response} instance
	 */
	@NonNull
	public static Response fromRedirect(@NonNull RedirectType redirectType,
																			@NonNull String location) {
		return withRedirect(redirectType, location).build();
	}

	private Response(@NonNull Builder builder) {
		requireNonNull(builder);

		Map<String, List<String>> headers = Utilities.mutableValueLists(builder.headers, true);

		if (builder.location != null && !headers.containsKey("Location"))
			headers.put("Location", List.of(builder.location));

		// Verify headers are legal
		for (Entry<String, List<String>> entry : headers.entrySet()) {
			String headerName = entry.getKey();
			List<String> headerValues = entry.getValue();

			for (String headerValue : headerValues)
				Utilities.validateHeaderNameAndValue(headerName, headerValue);
		}

		headers.replaceAll((name, values) -> List.copyOf(values));
		this.statusCode = builder.statusCode;
		this.cookies = builder.cookies == null ? List.of() : List.copyOf(builder.cookies);
		this.headers = Collections.unmodifiableMap(headers);
		this.body = builder.body;
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{statusCode=%s, cookieCount=%d, headerCount=%d, bodyPresent=%s}",
				getClass().getSimpleName(), getStatusCode(), getCookies().size(),
				getHeaders().size(), getBody().isPresent());
	}

	@Override
	public boolean equals(@Nullable Object object) {
		if (this == object)
			return true;

		if (!(object instanceof Response response))
			return false;

		return Objects.equals(getStatusCode(), response.getStatusCode())
				&& Objects.equals(getCookies(), response.getCookies())
				&& Utilities.headersEqual(getHeaders(), response.getHeaders())
				&& Objects.equals(getBody(), response.getBody());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getStatusCode(), getCookies(), Utilities.headerHashCode(getHeaders()), getBody());
	}

	/**
	 * Vends a mutable copier seeded with this instance's data, suitable for building new instances.
	 *
	 * @return a copier for this instance
	 */
	@NonNull
	public Copier copy() {
		return new Copier(this);
	}

	/**
	 * The HTTP status code to be written to the client for this response.
	 * <p>
	 * See {@link StatusCode} for an enumeration of all HTTP status codes.
	 *
	 * @return the HTTP status code to write to the response
	 */
	@NonNull
	public Integer getStatusCode() {
		return this.statusCode;
	}

	/**
	 * The cookies to be written to the client for this response.
	 * <p>
	 * It is possible to send multiple {@code ResponseCookie} values with the same name to the client.
	 * <p>
	 * Cookie names are case-sensitive. The enclosing {@code Set-Cookie} header name is case-insensitive.
	 *
	 * @return the cookies to write to the response
	 */
	@NonNull
	public List<@NonNull ResponseCookie> getCookies() {
		return this.cookies;
	}

	/**
	 * The headers to be written to the client for this response.
	 * <p>
	 * The keys are the header names and the values are header values. Soklet writes one header line per value.
	 * Header values are written in list order, including repeated values. The map and its lists are immutable snapshots.
	 * <p>
	 * Lookup ignores field-name case. The map exposes the stored spelling in its entries and hash code.
	 * For case-independent comparisons and hash keys, use {@link #getHeaderFields()}.
	 * A differently cased ordinary map can compare equal to this map in only one direction.
	 *
	 * @return the headers to write to the response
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
	 * The "logical" body content to be written to the response, if present.
	 * <p>
	 * It is the responsibility of the {@link ResponseMarshaler} to take this object and convert it into bytes to send over the wire.
	 *
	 * @return the object representing the response body, or {@link Optional#empty()} if no response body should be written
	 */
	@NonNull
	public Optional<@NonNull Object> getBody() {
		return Optional.ofNullable(this.body);
	}

	/**
	 * Builder used to construct instances of {@link Response} via {@link Response#withStatusCode(Integer)}
	 * or {@link Response#withRedirect(RedirectType, String)}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Builder {
		@NonNull
		private Integer statusCode;
		@Nullable
		private String location;
		@Nullable
		private List<@NonNull ResponseCookie> cookies;
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> headers;
		@Nullable
		private Object body;

		protected Builder(@NonNull Integer statusCode) {
			requireNonNull(statusCode);

			this.statusCode = statusCode;
			this.location = null;
		}

		protected Builder(@NonNull RedirectType redirectType,
											@NonNull String location) {
			requireNonNull(redirectType);
			requireNonNull(location);

			this.statusCode = redirectType.getStatusCode().getStatusCode();
			this.location = location;
		}

		@NonNull
		public Builder statusCode(@NonNull Integer statusCode) {
			requireNonNull(statusCode);

			this.statusCode = statusCode;
			this.location = null;
			return this;
		}

		/**
		 * Configures a redirect using an already encoded ASCII URI reference.
		 * The location is copied to {@code Location} without URI encoding.
		 *
		 * @param redirectType the kind of redirect to perform
		 * @param location the encoded ASCII URI reference, relative or absolute
		 * @return this builder
		 */
		@NonNull
		public Builder redirect(@NonNull RedirectType redirectType,
														@NonNull String location) {
			requireNonNull(redirectType);
			requireNonNull(location);

			this.statusCode = redirectType.getStatusCode().getStatusCode();
			this.location = location;
			return this;
		}

		/**
		 * Replaces the configured response cookies.
		 *
		 * @param cookies cookies to write, or {@code null} or an empty list to configure no cookies
		 * @return this builder
		 */
		@NonNull
		public Builder cookies(@Nullable List<@NonNull ResponseCookie> cookies) {
			this.cookies = cookies;
			return this;
		}

		/**
		 * Replaces the configured response headers.
		 * <p>
		 * A redirect builder still supplies its {@code Location} header if the replacement does not include one.
		 *
		 * @param headers headers to write, or {@code null} or an empty map to configure no explicit headers
		 * @return this builder
		 */
		@NonNull
		public Builder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.headers = headers;
			return this;
		}

		/**
		 * Replaces the configured response body.
		 * <p>
		 * This is a logical value for the configured {@link ResponseMarshaler}; setting it does not read or take ownership
		 * of a file, buffer, stream, or channel. The default marshaler rejects those handle types as described by {@link Response}.
		 *
		 * @param body response body, or {@code null} to configure no body
		 * @return this builder
		 */
		@NonNull
		public Builder body(@Nullable Object body) {
			this.body = body;
			return this;
		}

		@NonNull
		public Response build() {
			return new Response(this);
		}
	}

	/**
	 * Builder used to copy instances of {@link Response} via {@link Response#copy()}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Copier {
		@NonNull
		private final Builder builder;

		Copier(@NonNull Response response) {
			requireNonNull(response);

			this.builder = new Builder(response.getStatusCode())
					.headers(Utilities.mutableValueLists(response.getHeaders(), true))
					.cookies(new ArrayList<>(response.getCookies()))
					.body(response.getBody().orElse(null));
		}

		@NonNull
		public Copier statusCode(@NonNull Integer statusCode) {
			requireNonNull(statusCode);
			this.builder.statusCode(statusCode);
			return this;
		}

		/**
		 * Replaces the copied response headers.
		 *
		 * @param headers headers to write, or {@code null} or an empty map to configure no headers
		 * @return this copier
		 */
		@NonNull
		public Copier headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.builder.headers(headers);
			return this;
		}

		/**
		 * Mutates the copied response headers in place.
		 * <p>
		 * The consumer receives a mutable empty map if the copied response currently has no headers, and may add, replace, remove, or clear entries.
		 *
		 * @param headersConsumer performs mutations on the copied response headers
		 * @return this copier
		 */
		@NonNull
		public Copier headers(
				@NonNull Consumer<@NonNull Map<@NonNull String,
						@NonNull List<@NonNull String>>> headersConsumer) {
			requireNonNull(headersConsumer);

			this.builder.headers(Utilities.mutableValueLists(this.builder.headers, true));

			headersConsumer.accept(this.builder.headers);
			return this;
		}

		/**
		 * Replaces the copied response cookies.
		 *
		 * @param cookies cookies to write, or {@code null} or an empty list to configure no cookies
		 * @return this copier
		 */
		@NonNull
		public Copier cookies(@Nullable List<@NonNull ResponseCookie> cookies) {
			this.builder.cookies(cookies);
			return this;
		}

		/**
		 * Mutates the copied response cookies in place.
		 * <p>
		 * The consumer receives a mutable empty list if the copied response currently has no cookies, and may add, remove, or clear entries.
		 *
		 * @param cookiesConsumer performs mutations on the copied response cookies
		 * @return this copier
		 */
		@NonNull
		public Copier cookies(
				@NonNull Consumer<@NonNull List<@NonNull ResponseCookie>>
						cookiesConsumer) {
			requireNonNull(cookiesConsumer);

			this.builder.cookies(new ArrayList<>(this.builder.cookies == null ? List.of() : this.builder.cookies));

			cookiesConsumer.accept(this.builder.cookies);
			return this;
		}

		/**
		 * Replaces the copied response body.
		 * <p>
		 * This has the same logical-value and ownership contract as {@link Builder#body(Object)}.
		 *
		 * @param body response body, or {@code null} to configure no body
		 * @return this copier
		 */
		@NonNull
		public Copier body(@Nullable Object body) {
			this.builder.body(body);
			return this;
		}

		@NonNull
		public Response finish() {
			return this.builder.build();
		}
	}
}
