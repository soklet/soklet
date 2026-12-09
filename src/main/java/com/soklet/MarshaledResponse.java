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
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Collections;
import java.util.ArrayList;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.List;
import java.util.function.Consumer;

import static java.lang.String.format;
import static java.nio.file.StandardOpenOption.READ;
import static java.util.Objects.requireNonNull;
import static com.soklet.internal.ObjectIdentity.sameInstance;

/**
 * A prepared HTTP response representation, with a transport-ready body descriptor rather than an arbitrary logical body.
 * <p>
 * This value does not bypass the remaining response pipeline. Soklet may create replacement responses while applying
 * interceptor selection, CORS, {@link ResponseMarshaler#postProcess(MarshaledResponse)}, HEAD/bodyless projection,
 * and transport framing or compression. The original instance is not mutated by these transformations.
 * <p>
 * Your application's {@link ResponseMarshaler} is responsible for taking the {@link Response} returned by a <em>Resource Method</em> as input
 * and converting its {@link Response#getBody()} to a {@link MarshaledResponseBody}.
 * <p>
 * For example, if a {@link Response} were to specify a body of {@code List.of("one", "two")}, a {@link ResponseMarshaler} might
 * convert it to the JSON string {@code ["one", "two"]} and provide as output a corresponding {@link MarshaledResponse} with a byte-array-backed body containing UTF-8 bytes that represent {@code ["one", "two"]}.
 * <p>
 * Alternatively, a <em>Resource Method</em> can return a {@link MarshaledResponse}
 * directly to supply a prepared body, such as an image or PDF, without ordinary
 * body serialization. Configured {@link ResponseMarshaler#postProcess(MarshaledResponse)}
 * and HEAD/bodyless/transport finalization still apply during Soklet dispatch.
 * <p>
 * Instances can be acquired via the {@link #withResponse(Response)}, {@link #withStatusCode(Integer)}, or {@link #withFile(Path, Request)} builder factory methods.
 * Convenience instance factories are also available via {@link #fromResponse(Response)} and {@link #fromStatusCode(Integer)}.
 * <p>
 * Header and cookie collections are immutable snapshots. Response-body descriptors retain caller-supplied backing
 * resources; callers must honor the ownership and mutation requirements documented by {@link MarshaledResponseBody}
 * and {@link StreamingResponseBody}.
 * <p>
 * The built-in HTTP transport requires final ordinary response statuses from {@code 200} through
 * {@code 599}. For finite responses it owns {@code Connection}, {@code Content-Length} and
 * {@code Transfer-Encoding} framing and removes other hop-by-hop and Connection-nominated fields.
 * A valid explicit length supplied by final HEAD marshaling is preserved when its status allows it.
 * The default HEAD marshaler derives length from a supplied GET body, preserves an explicit length
 * on an already bodyless HEAD response, and omits length when unknown. It does not invent a length
 * for {@code 304} responses. A {@code 426} response must advertise valid protocols in
 * {@code Upgrade}. A missing or malformed advertisement produces a failsafe response.
 * For the JDK's standard file-channel implementation,
 * file-backed delivery passes the real socket to
 * {@link FileChannel#transferTo(long, long, java.nio.channels.WritableByteChannel)}, allowing
 * native transfer when supported. Custom and other provider file channels instead write through
 * a socket adapter that distinguishes target failures without a retry or probe write after uncertain progress.
 * Zero-copy is not a cross-platform guarantee.
 * <p>
 * Full documentation is available at <a href="https://www.soklet.com/docs/response-writing">https://www.soklet.com/docs/response-writing</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class MarshaledResponse {
	@NonNull
	private final Integer statusCode;
	@NonNull
	private final Map<@NonNull String, @NonNull List<@NonNull String>> headers;
	@Nullable
	private volatile Headers headerFields;
	@NonNull
	private final List<@NonNull ResponseCookie> cookies;
	@Nullable
	private final MarshaledResponseBody body;
	@Nullable
	private final StreamingResponseBody streamingResponseBody;
	@NonNull
	private final List<@NonNull FileChannel> retainedChannels;
	@Nullable
	private final Object postProcessingToken;

	/**
	 * Copies a logical response's status, headers, cookies, and existing {@code byte[]} body into a builder.
	 * <p>
	 * This method does not invoke a {@link ResponseMarshaler} or serialize the body. A body of any other type is omitted,
	 * including {@link String}, {@link MarshaledResponseBody}, and {@link StreamingResponseBody}. Serialize logical data
	 * explicitly, or configure the returned builder's body or streaming response body before building it.
	 *
	 * @param response the logical response whose values are used to prime this builder
	 * @return the builder
	 */
	@NonNull
	public static Builder withResponse(@NonNull Response response) {
		requireNonNull(response);

		Object rawBody = response.getBody().orElse(null);
		MarshaledResponseBody body = null;

		if (rawBody != null && rawBody instanceof byte[] byteArrayBody)
			body = new MarshaledResponseBody.Bytes(byteArrayBody);

		Builder builder = new Builder(response.getStatusCode())
				.headers(response.getHeaders())
				.cookies(response.getCookies());

		if (body != null)
			builder.body(body);

		return builder;
	}

	/**
	 * Copies a logical response's status, headers, cookies, and existing {@code byte[]} body without serialization.
	 * Bodies of other types are omitted, as specified by {@link #withResponse(Response)}.
	 *
	 * @param response the logical response whose values are used to construct this instance
	 * @return a {@link MarshaledResponse} instance
	 */
	@NonNull
	public static MarshaledResponse fromResponse(@NonNull Response response) {
		return withResponse(response).build();
	}

	/**
	 * Acquires a builder for {@link MarshaledResponse} instances.
	 *
	 * @param statusCode the HTTP status code for this response
	 * @return the builder
	 */
	@NonNull
	public static Builder withStatusCode(@NonNull Integer statusCode) {
		requireNonNull(statusCode);
		return new Builder(statusCode);
	}

	/**
	 * Creates a {@link MarshaledResponse} with the given status code and no additional customization.
	 *
	 * @param statusCode the HTTP status code for this response
	 * @return a {@link MarshaledResponse} instance
	 */
	@NonNull
	public static MarshaledResponse fromStatusCode(@NonNull Integer statusCode) {
		return withStatusCode(statusCode).build();
	}

	/**
	 * Acquires a file-specific builder for {@link MarshaledResponse} instances.
	 * <p>
	 * Files are special among known-length response bodies: correct file responses can depend on request
	 * headers such as {@code Range}, {@code If-Range}, {@code If-Match}, and {@code If-None-Match}, plus
	 * filesystem metadata such as length and last-modified time. This custom factory keeps that behavior
	 * in one place. Other known-length body types should use {@link Builder#body(MarshaledResponseBody)}
	 * or one of its overloads.
	 *
	 * @param path the file path to write
	 * @param request the incoming request whose method and conditional/range headers should be honored
	 * @return a file-specific builder
	 */
	@NonNull
	public static FileBuilder withFile(@NonNull Path path,
																		 @NonNull Request request) {
		requireNonNull(path);
		requireNonNull(request);
		return new FileBuilder(path, request);
	}

	@NonNull
	static FileBuilder withFile(@NonNull Path path,
															@NonNull Request request,
															@NonNull BasicFileAttributes attributes) {
		requireNonNull(path);
		requireNonNull(request);
		requireNonNull(attributes);
		return new FileBuilder(path, request).attributes(attributes);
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

	MarshaledResponse(@NonNull Builder builder) {
		requireNonNull(builder);

		this.statusCode = builder.statusCode;
		Map<String, List<String>> builderHeaders = builder.headers;
		// A snapshot taken from a response, or appended to one, is immutable and already validated.
		this.headers = builderHeaders != null && sameInstance(builderHeaders, builder.validatedHeaders)
				? builderHeaders : immutableHeaders(builderHeaders);
		this.cookies = builder.cookies == null ? List.of() : List.copyOf(builder.cookies);
		this.body = builder.body;
		this.streamingResponseBody = builder.streamingResponseBody;
		this.postProcessingToken = builder.postProcessingToken;

		if (getBody().isPresent() && getStreamingResponseBody().isPresent())
			throw new IllegalStateException("A MarshaledResponse may not specify both a known-length body and a streaming response body.");

		if (getStreamingResponseBody().isPresent()) {
			if (isBodylessStatusCode(getStatusCode()))
				throw new IllegalStateException(format("HTTP status code %d must not include a streaming response body.", getStatusCode()));

			if (this.headers.containsKey("Content-Length"))
				throw new IllegalStateException("Streaming responses must not specify Content-Length.");

			if (this.headers.containsKey("Transfer-Encoding"))
				throw new IllegalStateException("Streaming responses must not specify Transfer-Encoding.");
		}
		this.retainedChannels = retainedChannels(builder.retainedChannels, this.body);
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{statusCode=%s, headers=<redacted>, cookies=<redacted>, body=%s}",
				getClass().getSimpleName(), getStatusCode(),
				getStreamingResponseBody().isPresent() ? "<streaming>" : format("%d bytes", getBodyLength()));
	}

	/**
	 * The HTTP status code for this response.
	 *
	 * @return the status code
	 */
	@NonNull
	public Integer getStatusCode() {
		return this.statusCode;
	}

	/**
	 * The HTTP headers to write for this response.
	 * <p>
	 * Soklet writes one header line per value, preserving list order and repeated values.
	 * <p>
	 * The returned map and its value lists are immutable snapshots.
	 * Lookup ignores field-name case. The map exposes the stored spelling in its entries and hash code.
	 * For case-independent comparisons and hash keys, use {@link #getHeaderFields()}.
	 * A differently cased ordinary map can compare equal to this map in only one direction.
	 *
	 * @return the headers to write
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
	 * The HTTP cookies to write for this response.
	 * <p>
	 * The returned list is an immutable snapshot and preserves cookie order and repeated cookies.
	 *
	 * @return the cookies to write
	 */
	@NonNull
	public List<@NonNull ResponseCookie> getCookies() {
		return this.cookies;
	}

	@NonNull
	private static Map<@NonNull String, @NonNull List<@NonNull String>> immutableHeaders(
			@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		if (headers == null || headers.isEmpty())
			return Map.of();

		Map<String, List<String>> compact = SmallResponseHeaders.snapshot(headers);
		if (compact != null) return compact;

		Map<String, List<String>> copiedHeaders = Utilities.immutableValueLists(headers, true);

		for (Entry<String, List<String>> entry : copiedHeaders.entrySet()) {
			String headerName = entry.getKey();
			for (String headerValue : entry.getValue())
				Utilities.validateHeaderNameAndValue(headerName, headerValue);
		}

		return copiedHeaders;
	}


	/**
	 * The finalized HTTP response body to write, if available.
	 *
	 * @return the response body to write, or {@link Optional#empty()}) if no body should be written
	 */
	@NonNull
	public Optional<@NonNull MarshaledResponseBody> getBody() {
		return Optional.ofNullable(this.body);
	}

	/**
	 * The finalized streaming HTTP response body to write, if available.
	 *
	 * @return the streaming response body to write, or {@link Optional#empty()} if no stream should be written
	 */
	@NonNull
	public Optional<@NonNull StreamingResponseBody> getStreamingResponseBody() {
		return Optional.ofNullable(this.streamingResponseBody);
	}

	/**
	 * Whether this response has a streaming response body.
	 *
	 * @return {@code true} if this response is streaming
	 */
	@NonNull
	public Boolean isStreaming() {
		return getStreamingResponseBody().isPresent();
	}

	/**
	 * The number of bytes this response body will write.
	 *
	 * @return the body length, or {@code 0} if no body is present
	 */
	@NonNull
	public Long getBodyLength() {
		MarshaledResponseBody body = getBody().orElse(null);
		return body == null ? 0L : body.getLength();
	}

	/**
	 * Releases this response's owned channels after delivery completes or is abandoned.
	 * <p>
	 * Built-in transports perform this cleanup automatically. Custom transports must call this method
	 * after completing or abandoning delivery, including streaming responses. It also releases owned
	 * predecessor channels retained by response transformations. Borrowed channels and unopened
	 * path-backed bodies are unaffected. Repeated calls are safe.
	 *
	 * Do not call this method from a response interceptor that is returning the response for delivery,
	 * or use an application cleanup scope that ends before delivery.
	 *
	 * @throws UncheckedIOException if an owned channel cannot be closed
	 */
	public void close() {
		closeChannels(ownedChannels(), null);
	}

	boolean isPostProcessedFor(@NonNull Object token) { return sameInstance(this.postProcessingToken, token); }

	@NonNull MarshaledResponse markPostProcessed(@NonNull Object token) {
		requireNonNull(token);
		if (isPostProcessedFor(token)) return this;
		Copier copier = copy();
		copier.builder.postProcessingToken = token;
		return copier.finish();
	}

	boolean hasOwnedChannels() {
		return !this.retainedChannels.isEmpty() || this.body instanceof MarshaledResponseBody.FileChannel channel
				&& channel.getCloseOnComplete();
	}

	@NonNull List<@NonNull FileChannel> ownedChannels() {
		if (!(this.body instanceof MarshaledResponseBody.FileChannel channel) || !channel.getCloseOnComplete())
			return this.retainedChannels;
		List<FileChannel> channels = new ArrayList<>(this.retainedChannels);
		channels.add(channel.getChannel());
		return channels;
	}

	@NonNull MarshaledResponse retainingChannels(@NonNull List<@NonNull FileChannel> channels) {
		if (channels.isEmpty()) return this;
		Copier copier = copy();
		copier.builder.retainChannels(channels);
		return copier.finish();
	}

	// For distinct names this response lacks: the same result as copy().headers(headers -> headers.put(name,
	// List.of(value))).finish() for each non-null value, in order. Only the appended fields need validation.
	@NonNull MarshaledResponse appendingHeaders(@Nullable String firstName, @Nullable String firstValue,
			@Nullable String secondName, @Nullable String secondValue) {
		if (firstValue == null && secondValue == null) return this;
		Map<String, List<String>> current = getHeaders();
		Map<String, List<String>> snapshot = SmallResponseHeaders.append(current, firstName, firstValue, secondName, secondValue);
		if (snapshot == null) {
			Map<String, List<String>> appended = new LinkedCaseInsensitiveMap<>(current.size() + 2);
			appended.putAll(current);
			if (firstValue != null) appendHeader(appended, requireNonNull(firstName), firstValue);
			if (secondValue != null) appendHeader(appended, requireNonNull(secondName), secondValue);
			snapshot = Collections.unmodifiableMap(appended);
		}
		Copier copier = copy();
		copier.builder.headers = snapshot;
		copier.builder.validatedHeaders = snapshot;
		return copier.finish();
	}

	private static void appendHeader(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers,
			@NonNull String name, @NonNull String value) {
		headers.put(name, List.of(value));
		Utilities.validateHeaderNameAndValue(name, value);
	}

	private static @NonNull List<@NonNull FileChannel> retainedChannels(@NonNull List<@NonNull FileChannel> candidates,
			@Nullable MarshaledResponseBody body) {
		if (candidates.isEmpty()) return List.of();
		java.util.Set<FileChannel> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		List<FileChannel> retained = new ArrayList<>();
		for (FileChannel channel : candidates) {
			if (body instanceof MarshaledResponseBody.FileChannel current && sameInstance(current.getChannel(), channel))
				continue; // The final descriptor decides whether its own channel is owned or borrowed.
			if (seen.add(channel)) retained.add(channel);
		}
		// Copying a descriptor never releases resources belonging to the original.
		// The selected response's terminal owner releases all retained predecessors.
		return List.copyOf(retained);
	}

	static void closeChannels(@NonNull List<@NonNull FileChannel> channels, @Nullable Throwable primaryFailure) {
		if (channels.isEmpty()) return;
		Throwable failure = primaryFailure;
		java.util.Set<FileChannel> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (FileChannel channel : channels) {
			if (!seen.add(channel)) continue;
			try { channel.close(); }
			catch (IOException | RuntimeException | Error closeFailure) {
				Throwable reported = closeFailure instanceof IOException io
						? new UncheckedIOException("Unable to close file-channel response body.", io) : closeFailure;
				if (failure == null) failure = reported;
				else if (!sameInstance(failure, reported)) failure.addSuppressed(reported);
			}
		}
		if (primaryFailure == null) {
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
		}
	}

	byte @Nullable [] bodyBytesOrNull() {
		Throwable failure = null;
		try { return materializeBodyBytes(); }
		catch (RuntimeException | Error thrown) { failure = thrown; throw thrown; }
		finally { closeChannels(this.retainedChannels, failure); }
	}

	private byte @Nullable [] materializeBodyBytes() {
		MarshaledResponseBody body = getBody().orElse(null);

		if (body == null)
			return null;

		if (body instanceof MarshaledResponseBody.Bytes bytes)
			return bytes.getBytes();

		if (body instanceof MarshaledResponseBody.File file)
			return materializeFile(file.getPath(), file.getOffset(), file.getCount());

		if (body instanceof MarshaledResponseBody.FileChannel fileChannel)
			return materializeFileChannel(fileChannel.getChannel(), fileChannel.getOffset(), fileChannel.getCount(), fileChannel.getCloseOnComplete());

		if (body instanceof MarshaledResponseBody.SecureFile secureFile)
			return materializeSecureFile(secureFile);

		if (body instanceof MarshaledResponseBody.ByteBuffer byteBuffer)
			return materializeByteBuffer(byteBuffer.getBuffer());

		throw new IllegalStateException(format("Unsupported marshaled response body type: %s", body.getClass().getName()));
	}

	byte @NonNull [] bodyBytesOrEmpty() {
		byte[] bytes = bodyBytesOrNull();
		return bytes == null ? Utilities.emptyByteArray() : bytes;
	}

	/**
	 * Builder used to construct instances of {@link MarshaledResponse} via {@link MarshaledResponse#withResponse(Response)} or {@link MarshaledResponse#withStatusCode(Integer)}.
	 * <p>
	 * Known-length bodies and streaming bodies are mutually exclusive. This builder does not automatically clear one
	 * when the other is set; use {@link #withoutBody()} or {@link #withoutStreamingResponseBody()} before {@link #build()} when
	 * switching body modes.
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
		private List<@NonNull ResponseCookie> cookies;
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> headers;
		// An immutable, already validated snapshot; build() keeps it without copying while headers is that same map.
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> validatedHeaders;
		@Nullable
		private MarshaledResponseBody body;
		@Nullable
		private StreamingResponseBody streamingResponseBody;
		@NonNull
		private List<@NonNull FileChannel> retainedChannels = List.of();
		@Nullable
		private Object postProcessingToken;

		private void retainChannels(@NonNull List<@NonNull FileChannel> channels) {
			if (channels.isEmpty()) return;
			if (this.retainedChannels.isEmpty()) this.retainedChannels = new ArrayList<>();
			this.retainedChannels.addAll(channels);
		}

		Builder(@NonNull Integer statusCode) {
			requireNonNull(statusCode);
			this.statusCode = statusCode;
		}

		@NonNull
		public Builder statusCode(@NonNull Integer statusCode) {
			requireNonNull(statusCode);
			this.statusCode = statusCode;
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
		 *
		 * @param headers headers to write, or {@code null} or an empty map to configure no headers
		 * @return this builder
		 */
		@NonNull
		public Builder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.headers = headers;
			return this;
		}

		/**
		 * Sets a byte-array-backed response body, or removes any current body if {@code bytes} is {@code null}.
		 *
		 * @param bytes the response bytes to write, or {@code null} for no body
		 * @return this builder
		 */
		@NonNull
		public Builder body(byte @Nullable [] bytes) {
			return bytes == null
					? withoutBody()
					: body(new MarshaledResponseBody.Bytes(bytes));
		}

		/**
		 * Sets a response body descriptor, or removes any current body if {@code body} is {@code null}.
		 *
		 * @param body the response body descriptor to write, or {@code null} for no body
		 * @return this builder
		 */
		@NonNull
		public Builder body(@Nullable MarshaledResponseBody body) {
			if (body == null)
				return withoutBody();

			this.body = body;
			return this;
		}

		/**
		 * Sets a path-backed response body, or removes any current body if {@code path} is {@code null}.
		 *
		 * @param path the file path to write, or {@code null} for no body
		 * @return this builder
		 */
		@NonNull
		public Builder body(@Nullable Path path) {
			if (path == null)
				return withoutBody();

			this.body = fileBody(path);
			return this;
		}

		/**
		 * Sets a ranged path-backed response body.
		 *
		 * @param path   the file path to write
		 * @param offset the zero-based file offset from which response bytes should be written
		 * @param count  the number of file bytes to write
		 * @return this builder
		 */
		@NonNull
		public Builder body(@NonNull Path path, @NonNull Long offset, @NonNull Long count) {
			requireNonNull(path);
			this.body = fileBody(path, offset, count);
			return this;
		}

		/**
		 * Sets a file-channel-backed response body.
		 *
		 * @param fileChannel     the file channel to write
		 * @param offset          the zero-based channel offset from which response bytes should be written
		 * @param count           the number of channel bytes to write
		 * @param closeOnComplete whether Soklet should close the channel after response completion
		 * @return this builder
		 */
		@NonNull
		public Builder body(@NonNull FileChannel fileChannel,
												@NonNull Long offset,
												@NonNull Long count,
												@NonNull Boolean closeOnComplete) {
			requireNonNull(fileChannel);
			this.body = fileChannelBody(fileChannel, offset, count, closeOnComplete);
			return this;
		}

		/**
		 * Sets a byte-buffer-backed response body, or removes any current body if {@code byteBuffer} is {@code null}.
		 *
		 * @param byteBuffer the byte buffer to write, or {@code null} for no body
		 * @return this builder
		 */
		@NonNull
		public Builder body(@Nullable ByteBuffer byteBuffer) {
			if (byteBuffer == null)
				return withoutBody();

			this.body = new MarshaledResponseBody.ByteBuffer(byteBuffer);
			return this;
		}

		/**
		 * Sets a streaming response body, or removes any current stream if {@code streamingResponseBody} is {@code null}.
		 * <p>
		 * A response may have a known-length body or a stream, but not both. Setting a stream does not remove any
		 * current known-length body; call {@link #withoutBody()} first if replacing a known-length body with a stream.
		 * {@link #build()} rejects responses that still specify both.
		 *
		 * @param streamingResponseBody the streaming response body to write, or {@code null} for no stream
		 * @return this builder
		 */
		@NonNull
		public Builder streamingResponseBody(@Nullable StreamingResponseBody streamingResponseBody) {
			if (streamingResponseBody == null)
				return withoutStreamingResponseBody();

			this.streamingResponseBody = streamingResponseBody;
			return this;
		}

		/**
		 * Sets a streaming response body backed by the given writer callback.
		 * <p>
		 * The callback is retained for response production and is not invoked while building the response.
		 * This follows the body-selection rules of {@link #streamingResponseBody(StreamingResponseBody)}:
		 * a current known-length body is not removed, and {@link #build()} rejects a response that specifies both.
		 * Use {@link #withoutStreamingResponseBody()} to remove the stream.
		 *
		 * @param streamingResponseWriter the callback that writes the response
		 * @return this builder
		 */
		@NonNull
		public Builder stream(@NonNull StreamingResponseWriter streamingResponseWriter) {
			return streamingResponseBody(StreamingResponseBody.fromWriter(streamingResponseWriter));
		}

		/**
		 * Removes the response body from this builder.
		 * <p>
		 * If the current body owns a caller-supplied {@link FileChannel}, the channel is closed before it is
		 * removed. Path-backed file bodies are lazy and do not hold open resources at this point.
		 *
		 * @return this builder
		 */
		@NonNull
		public Builder withoutBody() {
			releaseBodyResources(this.body);
			this.body = null;
			return this;
		}

		/**
		 * Removes the streaming response body from this builder.
		 *
		 * @return this builder
		 */
		@NonNull
		public Builder withoutStreamingResponseBody() {
			this.streamingResponseBody = null;
			return this;
		}

		@NonNull
		public MarshaledResponse build() {
			return new MarshaledResponse(this);
		}
	}

	/**
	 * File-specific builder used by {@link MarshaledResponse#withFile(Path, Request)}.
	 * <p>
	 * Files are special among known-length response bodies because validators, byte ranges, and
	 * {@code HEAD} behavior depend on the current request and filesystem metadata. This builder produces
	 * the final {@link MarshaledResponse} directly from those inputs; for ordinary precomputed bytes,
	 * buffers, channels, or path-backed bodies without HTTP file semantics, use {@link Builder#body(byte[])},
	 * {@link Builder#body(ByteBuffer)}, {@link Builder#body(FileChannel, Long, Long, Boolean)}, or
	 * {@link Builder#body(Path)} instead.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class FileBuilder {
		private final FileResponse.@NonNull Builder builder;
		private final FileResponse.@NonNull RequestContext requestContext;

		private FileBuilder(@NonNull Path path,
												@NonNull Request request) {
			requireNonNull(path);
			requireNonNull(request);
			this.builder = FileResponse.withPath(path);
			this.requestContext = FileResponse.RequestContext.fromRequest(request);
		}

		/**
		 * Sets the {@code Content-Type} header for the file representation.
		 *
		 * @param contentType the content type, or {@code null} or a blank string to clear the configured value and omit the
		 *                    header
		 * @return this builder
		 */
		@NonNull
		public FileBuilder contentType(@Nullable String contentType) {
			this.builder.contentType(contentType);
			return this;
		}

		/**
		 * Sets the {@code Content-Encoding} header for the file representation.
		 *
		 * @param contentEncoding the content encoding, or {@code null} or a blank string to clear the configured value and
		 *                        omit the header
		 * @return this builder
		 */
		@NonNull
		public FileBuilder contentEncoding(@Nullable String contentEncoding) {
			this.builder.contentEncoding(contentEncoding);
			return this;
		}

		/**
		 * Sets the entity tag used for conditional requests and the {@code ETag} header.
		 *
		 * @param entityTag the entity tag, or {@code null} to clear the configured value and omit the header
		 * @return this builder
		 */
		@NonNull
		public FileBuilder entityTag(@Nullable EntityTag entityTag) {
			this.builder.entityTag(entityTag);
			return this;
		}

		/**
		 * Sets the last-modified time used for conditional requests and the {@code Last-Modified} header.
		 *
		 * @param lastModified the last-modified time, or {@code null} to clear the configured value and omit the header
		 * @return this builder
		 */
		@NonNull
		public FileBuilder lastModified(@Nullable Instant lastModified) {
			this.builder.lastModified(lastModified);
			return this;
		}

		/**
		 * Allows a matching HTTP date in {@code If-Range} to select a partial response.
		 * Enable this only when distinct versions of this representation always have distinct
		 * whole-second last-modified times. A timestamp capped because it lies in the future
		 * is treated as weak. Strong ETag matching is always available independently.
		 *
		 * @param strongLastModified {@code true} to declare that guarantee, or {@code false} or
		 *                           {@code null} to use the default weak date
		 * @return this builder
		 */
		@NonNull
		public FileBuilder strongLastModified(@Nullable Boolean strongLastModified) {
			this.builder.strongLastModified(strongLastModified);
			return this;
		}

		/**
		 * Sets the {@code Cache-Control} header.
		 *
		 * @param cacheControl the cache-control value, or {@code null} or a blank string to clear the configured value and
		 *                     omit the header
		 * @return this builder
		 */
		@NonNull
		public FileBuilder cacheControl(@Nullable String cacheControl) {
			this.builder.cacheControl(cacheControl);
			return this;
		}

		/**
		 * Replaces the additional response headers.
		 * <p>
		 * Headers controlled by the file response are rejected during {@link #build()}; use the corresponding dedicated
		 * builder methods where available.
		 *
		 * @param headers additional headers to write, or {@code null} or an empty map to configure no additional headers
		 * @return this builder
		 */
		@NonNull
		public FileBuilder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.builder.headers(headers);
			return this;
		}

		/**
		 * Controls whether byte-range requests are honored.
		 *
		 * @param rangeRequests {@code true} to honor byte-range requests, {@code false} to ignore them, or {@code null} to
		 *                      restore the default of {@code true}
		 * @return this builder
		 */
		@NonNull
		public FileBuilder rangeRequests(@Nullable Boolean rangeRequests) {
			this.builder.rangeRequests(rangeRequests);
			return this;
		}

		@NonNull
		FileBuilder attributes(@Nullable BasicFileAttributes attributes) {
			this.builder.attributes(attributes);
			return this;
		}

		@NonNull
		public MarshaledResponse build() {
			return this.builder.build().marshaledResponseFor(this.requestContext);
		}
	}

	/**
	 * Builder used to copy instances of {@link MarshaledResponse} via {@link MarshaledResponse#copy()}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Copier {
		@NonNull
		private final Builder builder;

		Copier(@NonNull MarshaledResponse marshaledResponse) {
			requireNonNull(marshaledResponse);

			// Start from the response's immutable snapshots; each mutating entry point below copies before mutating.
			this.builder = new Builder(marshaledResponse.getStatusCode())
					.headers(marshaledResponse.getHeaders())
					.cookies(marshaledResponse.getCookies());

			this.builder.validatedHeaders = marshaledResponse.getHeaders();
			this.builder.postProcessingToken = marshaledResponse.postProcessingToken;
			this.builder.retainChannels(marshaledResponse.ownedChannels());
			marshaledResponse.getBody().ifPresent(this.builder::body);
			marshaledResponse.getStreamingResponseBody().ifPresent(this.builder::streamingResponseBody);
		}

		private void retainCurrentBody() {
			if (this.builder.body instanceof MarshaledResponseBody.FileChannel channel && channel.getCloseOnComplete())
				this.builder.retainChannels(List.of(channel.getChannel()));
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
		 * @param headers headers to write
		 * @return this copier
		 */
		@NonNull
		public Copier headers(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.builder.headers(headers);
			return this;
		}

		/**
		 * Mutates the currently configured response headers in place.
		 * <p>
		 * The consumer may add, replace, remove, or clear header entries. If no header map is configured, the consumer
		 * receives a new mutable, empty map.
		 *
		 * @param headersConsumer consumer that mutates the response headers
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
		 * Mutates the currently configured response cookies in place.
		 * <p>
		 * The consumer may add, remove, or clear cookies. If no cookie list is configured, the consumer receives a new
		 * mutable, empty list.
		 *
		 * @param cookiesConsumer consumer that mutates the response cookies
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
		 * Replaces the known-length response body with a byte-array-backed body, or removes the current known-length body
		 * if {@code bytes} is {@code null}.
		 *
		 * @param bytes the response bytes to write, or {@code null} for no known-length body
		 * @return this copier
		 */
		@NonNull
		public Copier body(byte @Nullable [] bytes) {
			if (bytes == null) return withoutBody();
			retainCurrentBody();
			this.builder.body(bytes);
			return this;
		}

		/**
		 * Replaces the known-length response body, or removes the current known-length body if {@code body} is
		 * {@code null}.
		 *
		 * @param body the response body descriptor to write, or {@code null} for no known-length body
		 * @return this copier
		 */
		@NonNull
		public Copier body(@Nullable MarshaledResponseBody body) {
			if (body == null) return withoutBody();
			retainCurrentBody();
			this.builder.body(body);
			return this;
		}

		/**
		 * Replaces the known-length response body with a path-backed body, or removes the current known-length body if
		 * {@code path} is {@code null}.
		 *
		 * @param path the file path to write, or {@code null} for no known-length body
		 * @return this copier
		 */
		@NonNull
		public Copier body(@Nullable Path path) {
			if (path == null) return withoutBody();
			retainCurrentBody();
			this.builder.body(path);
			return this;
		}

		@NonNull
		public Copier body(@NonNull Path path, @NonNull Long offset, @NonNull Long count) {
			retainCurrentBody();
			this.builder.body(path, offset, count);
			return this;
		}

		@NonNull
		public Copier body(@NonNull FileChannel fileChannel,
											 @NonNull Long offset,
											 @NonNull Long count,
											 @NonNull Boolean closeOnComplete) {
			retainCurrentBody();
			this.builder.body(fileChannel, offset, count, closeOnComplete);
			return this;
		}

		/**
		 * Replaces the known-length response body with a byte-buffer-backed body, or removes the current known-length body
		 * if {@code byteBuffer} is {@code null}.
		 *
		 * @param byteBuffer the byte buffer to write, or {@code null} for no known-length body
		 * @return this copier
		 */
		@NonNull
		public Copier body(@Nullable ByteBuffer byteBuffer) {
			if (byteBuffer == null) return withoutBody();
			retainCurrentBody();
			this.builder.body(byteBuffer);
			return this;
		}

		/**
		 * Replaces the streaming response body, or removes the current stream if {@code streamingResponseBody} is {@code null}.
		 * <p>
		 * This does not remove a known-length response body; {@link #finish()} rejects a response that still specifies
		 * both body modes.
		 *
		 * @param streamingResponseBody the streaming response body to write, or {@code null} for no stream
		 * @return this copier
		 */
		@NonNull
		public Copier streamingResponseBody(@Nullable StreamingResponseBody streamingResponseBody) {
			this.builder.streamingResponseBody(streamingResponseBody);
			return this;
		}

		/**
		 * Replaces the streaming response body with one backed by the given writer callback.
		 * <p>
		 * The callback is retained for response production and is not invoked while copying the response.
		 * This follows the body-selection rules of {@link #streamingResponseBody(StreamingResponseBody)}:
		 * a current known-length body is not removed, and {@link #finish()} rejects a response that specifies both.
		 * Use {@link #withoutStreamingResponseBody()} to remove the stream.
		 *
		 * @param streamingResponseWriter the callback that writes the response
		 * @return this copier
		 */
		@NonNull
		public Copier stream(@NonNull StreamingResponseWriter streamingResponseWriter) {
			return streamingResponseBody(StreamingResponseBody.fromWriter(streamingResponseWriter));
		}

		/**
		 * Removes the response body from this copier.
		 * <p>
		 * An owned channel remains open while copying, including when the replacement is bodyless or
		 * independent bytes. The completed response retains that predecessor until its terminal owner invokes
		 * {@link MarshaledResponse#close()}. A replacement channel or stream may still use it.
		 * Path-backed bodies do not hold open resources.
		 *
		 * @return this copier
		 */
		@NonNull
		public Copier withoutBody() {
			retainCurrentBody();
			this.builder.body = null;
			return this;
		}

		/**
		 * Removes the streaming response body from this copier.
		 *
		 * @return this copier
		 */
		@NonNull
		public Copier withoutStreamingResponseBody() {
			this.builder.withoutStreamingResponseBody();
			return this;
		}

		@NonNull
		public MarshaledResponse finish() {
			return this.builder.build();
		}
	}

	private static MarshaledResponseBody.@NonNull File fileBody(@NonNull Path path) {
		Long size = fileSize(path);
		return new MarshaledResponseBody.File(path, 0L, size);
	}

	private static MarshaledResponseBody.@NonNull File fileBody(@NonNull Path path, @NonNull Long offset, @NonNull Long count) {
		Long size = fileSize(path);
		validateRangeWithinLength(offset, count, size);
		return new MarshaledResponseBody.File(path, offset, count);
	}

	private static MarshaledResponseBody.@NonNull FileChannel fileChannelBody(@NonNull FileChannel fileChannel,
																																	 @NonNull Long offset,
																																	 @NonNull Long count,
																																	 @NonNull Boolean closeOnComplete) {
		requireNonNull(fileChannel);
		requireNonNull(closeOnComplete);
		validateRangeWithinLength(offset, count, fileChannelSize(fileChannel));
		return new MarshaledResponseBody.FileChannel(fileChannel, offset, count, closeOnComplete);
	}

	private static void releaseBodyResources(@Nullable MarshaledResponseBody body) {
		if (!(body instanceof MarshaledResponseBody.FileChannel fileChannelBody) || !fileChannelBody.getCloseOnComplete())
			return;

		try {
			fileChannelBody.getChannel().close();
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to close file-channel response body.", e);
		}
	}

	@NonNull
	private static Long fileSize(@NonNull Path path) {
		requireNonNull(path);

		if (!Files.isRegularFile(path))
			throw new IllegalArgumentException(format("File body path must reference a regular file: %s", path));

		if (!Files.isReadable(path))
			throw new IllegalArgumentException(format("File body path must be readable: %s", path));

		try {
			return Files.size(path);
		} catch (IOException e) {
			throw new UncheckedIOException(format("Unable to determine file body length for path: %s", path), e);
		}
	}

	@NonNull
	private static Long fileChannelSize(@NonNull FileChannel fileChannel) {
		requireNonNull(fileChannel);

		try {
			return fileChannel.size();
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to determine file-channel body length.", e);
		}
	}

	private static void validateRangeWithinLength(@NonNull Long offset, @NonNull Long count, @NonNull Long length) {
		requireNonNull(offset);
		requireNonNull(count);
		requireNonNull(length);

		if (offset < 0)
			throw new IllegalArgumentException("Offset must be >= 0.");

		if (count < 0)
			throw new IllegalArgumentException("Count must be >= 0.");

		if (Long.MAX_VALUE - offset < count)
			throw new IllegalArgumentException("Offset plus count exceeds maximum supported file position.");

		if (offset + count > length)
			throw new IllegalArgumentException(format("Offset plus count must be <= body length %d.", length));
	}

	private static boolean isBodylessStatusCode(@NonNull Integer statusCode) {
		requireNonNull(statusCode);
		return (statusCode >= 100 && statusCode < 200) || statusCode == 204 || statusCode == 205 || statusCode == 304;
	}

	private static byte @NonNull [] materializeFile(@NonNull Path path, @NonNull Long offset, @NonNull Long count) {
		try (FileChannel fileChannel = FileChannel.open(path, READ)) {
			return materializeFileChannel(fileChannel, offset, count, false);
		} catch (IOException e) {
			throw new UncheckedIOException(format("Unable to read file response body: %s", path), e);
		}
	}

	private static byte @NonNull [] materializeSecureFile(MarshaledResponseBody.@NonNull SecureFile file) {
		if (file.getCount() > Integer.MAX_VALUE)
			throw new IllegalStateException("Response body is too large to materialize as a byte array.");
		byte[] bytes = new byte[Math.toIntExact(file.getCount())];
		try (SeekableByteChannel channel = file.openChannel()) {
			channel.position(file.getOffset());
			ByteBuffer buffer = ByteBuffer.wrap(bytes);
			while (buffer.hasRemaining()) {
				int read = channel.read(buffer);
				if (read <= 0)
					throw new EOFException("File ended before the expected response body length was read.");
			}
			return bytes;
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to materialize secure static-file response body.", e);
		}
	}

	private static byte @NonNull [] materializeFileChannel(@NonNull FileChannel fileChannel,
																							 @NonNull Long offset,
																							 @NonNull Long count,
																							 @NonNull Boolean closeOnComplete) {
		requireNonNull(fileChannel);
		requireNonNull(offset);
		requireNonNull(count);
		requireNonNull(closeOnComplete);

		if (closeOnComplete) {
			try (FileChannel managedFileChannel = fileChannel) {
				return materializeFileChannel(managedFileChannel, offset, count, false);
			} catch (IOException e) {
				throw new UncheckedIOException("Unable to close file-channel response body.", e);
			}
		}

		if (count > Integer.MAX_VALUE)
			throw new IllegalStateException("Response body is too large to materialize as a byte array.");

		byte[] bytes = new byte[Math.toIntExact(count)];
		ByteBuffer buffer = ByteBuffer.wrap(bytes);
		long position = offset;

		try {
			while (buffer.hasRemaining()) {
				int read = fileChannel.read(buffer, position);
				if (read < 0)
					throw new EOFException("File ended before the expected response body length was read.");
				if (read == 0)
					throw new EOFException("File did not provide the expected response body length.");
				position += read;
			}
			return bytes;
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to materialize file-channel response body.", e);
		}
	}


	private static byte @NonNull [] materializeByteBuffer(@NonNull ByteBuffer byteBuffer) {
		requireNonNull(byteBuffer);

		ByteBuffer duplicate = byteBuffer.asReadOnlyBuffer();
		byte[] bytes = new byte[duplicate.remaining()];
		duplicate.get(bytes);
		return bytes;
	}
}
