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

import com.soklet.ByteRangeSelection.ByteRangeSelectionType;
import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Low-level helper for serving one already-resolved file path.
 * <p>
 * Uses the same conditional decisions as dynamic responses. An explicitly requested OPTIONS file response ignores
 * conditional values and returns its normal full representation; this is separate from framework-generated OPTIONS.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class FileResponse {
	@NonNull
	private static final Set<@NonNull String> CONTROLLED_HEADER_NAMES;

	static {
		CONTROLLED_HEADER_NAMES = Set.of(
				"content-length",
				"content-range",
				"accept-ranges",
				"content-type",
				"content-encoding",
				"cache-control",
				"etag",
				"last-modified",
				"transfer-encoding"
		);
	}

	@NonNull
	private final Path path;
	@Nullable
	private final String contentType;
	@Nullable
	private final String contentEncoding;
	@Nullable
	private final EntityTag entityTag;
	@Nullable
	private final Instant lastModified;
	private final boolean strongLastModified;
	@Nullable
	private final String cacheControl;
	@NonNull
	private final Map<@NonNull String, @NonNull List<@NonNull String>> headers;
	@NonNull
	private final Boolean rangeRequests;
	@Nullable
	private final BasicFileAttributes attributes;

	@NonNull
	static Builder withPath(@NonNull Path path) {
		requireNonNull(path);
		return new Builder(path);
	}

	private FileResponse(@NonNull Builder builder) {
		requireNonNull(builder);

		this.path = builder.path;
		this.contentType = builder.contentType;
		this.contentEncoding = builder.contentEncoding;
		this.entityTag = builder.entityTag;
		Instant now = Instant.now();
		this.lastModified = ConditionalRequestEvaluator.effectiveLastModified(builder.lastModified, now);
		this.strongLastModified = Boolean.TRUE.equals(builder.strongLastModified)
				&& builder.lastModified != null && !builder.lastModified.isAfter(now);
		this.cacheControl = builder.cacheControl;
		this.headers = copyHeaders(builder.headers == null ? Map.of() : builder.headers);
		this.rangeRequests = builder.rangeRequests == null ? true : builder.rangeRequests;
		this.attributes = builder.attributes;

		rejectControlledHeaderConflicts(this.headers, "file response headers");
	}

	@NonNull
	MarshaledResponse marshaledResponseFor(@NonNull RequestContext requestContext) {
		requireNonNull(requestContext);

		BasicFileAttributes attributes = getAttributes().orElseGet(this::readAttributes);
		Long fileLength = attributes.size();
		ConditionalRequestResult preconditionResult = evaluatePreconditions(requestContext);

		if (preconditionResult instanceof ConditionalRequestResult.NotModified)
			return bodylessResponse(304);

		if (preconditionResult instanceof ConditionalRequestResult.PreconditionFailed)
			return bodylessResponse(412);

		if (requestContext.httpMethod() == HttpMethod.GET && getRangeRequests()) {
			String rangeHeaderValue = requestContext.rangeHeaderValue();
			ByteRangeSelection rangeSelection = shouldApplyRange(requestContext)
					? ByteRangeSelection.fromHeaderValue(rangeHeaderValue, fileLength)
					: ByteRangeSelection.fromHeaderValue(null, fileLength);

			if (rangeSelection.getType() == ByteRangeSelectionType.UNSATISFIABLE)
				return bodylessResponse(416, Map.of("Content-Range", List.of("bytes */" + fileLength)));

			if (rangeSelection.getType() == ByteRangeSelectionType.SATISFIABLE) {
				ByteRange range = rangeSelection.getRange().orElseThrow();
				return response(206, Map.of(
								"Accept-Ranges", List.of("bytes"),
								"Content-Range", List.of(range.toContentRangeHeaderValue(fileLength))
						),
						new MarshaledResponseBody.File(getPath(), range.getStart(), range.getLength()));
			}
		}

		Map<String, List<String>> rangeHeaders = getRangeRequests()
				? Map.of("Accept-Ranges", List.of("bytes"))
				: Map.of();

		return response(200, rangeHeaders, new MarshaledResponseBody.File(getPath(), 0L, fileLength));
	}

	@NonNull
	private Path getPath() {
		return this.path;
	}

	@Nullable
	private String getContentType() {
		return this.contentType;
	}

	@Nullable
	private String getContentEncoding() {
		return this.contentEncoding;
	}

	@NonNull
	private Optional<@NonNull EntityTag> getEntityTag() {
		return Optional.ofNullable(this.entityTag);
	}

	@NonNull
	private Optional<@NonNull Instant> getLastModified() {
		return Optional.ofNullable(this.lastModified);
	}

	@NonNull
	private Optional<@NonNull String> getCacheControl() {
		return Optional.ofNullable(this.cacheControl);
	}

	@NonNull
	private Map<@NonNull String, @NonNull List<@NonNull String>> getHeaders() {
		return this.headers;
	}

	@NonNull
	private Boolean getRangeRequests() {
		return this.rangeRequests;
	}

	@NonNull
	private Optional<@NonNull BasicFileAttributes> getAttributes() {
		return Optional.ofNullable(this.attributes);
	}

	@NonNull
	private BasicFileAttributes readAttributes() {
		Path path = getPath();

		if (!Files.isRegularFile(path))
			throw new IllegalArgumentException(format("Path '%s' is not a regular file.", path));

		if (!Files.isReadable(path))
			throw new IllegalArgumentException(format("Path '%s' is not readable.", path));

		try {
			return Files.readAttributes(path, BasicFileAttributes.class);
		} catch (IOException e) {
			throw new UncheckedIOException(format("Unable to read attributes for file '%s'.", path), e);
		}
	}

	@NonNull
	private ConditionalRequestResult evaluatePreconditions(@NonNull RequestContext requestContext) {
		requireNonNull(requestContext);
		return ConditionalRequestEvaluator.evaluate(requestContext.toConditionalRequestContext(),
				getEntityTag().orElse(null), getLastModified().orElse(null), true);
	}

	@NonNull
	private Boolean shouldApplyRange(@NonNull RequestContext requestContext) {
		requireNonNull(requestContext);
		String rangeHeaderValue = Utilities.trimAggressivelyToNull(requestContext.rangeHeaderValue());

		if (rangeHeaderValue == null)
			return false;

		String ifRange = requestContext.ifRangeHeaderValue();
		return ifRange == null || ifRangeMatches(ifRange);
	}

	@NonNull
	private Boolean ifRangeMatches(@NonNull String ifRange) {
		requireNonNull(ifRange);

		EntityTag ifRangeEntityTag = EntityTag.fromHeaderValue(ifRange).orElse(null);

		if (ifRangeEntityTag != null) {
			EntityTag currentEntityTag = getEntityTag().orElse(null);
			return currentEntityTag != null
					&& !ifRangeEntityTag.isWeak()
					&& !currentEntityTag.isWeak()
					&& ifRangeEntityTag.stronglyMatches(currentEntityTag);
		}

		// A matching HTTP date alone cannot distinguish two versions published in one second.
		return this.strongLastModified && HttpDate.fromHeaderValue(ifRange)
				.filter(date -> date.equals(this.lastModified)).isPresent();
	}

	@NonNull
	private MarshaledResponse bodylessResponse(@NonNull Integer statusCode) {
		requireNonNull(statusCode);
		return bodylessResponse(statusCode, Map.of());
	}

	@NonNull
	private MarshaledResponse bodylessResponse(@NonNull Integer statusCode,
																						 @NonNull Map<@NonNull String, @NonNull List<@NonNull String>> protocolHeaders) {
		requireNonNull(statusCode);
		requireNonNull(protocolHeaders);
		return response(statusCode, protocolHeaders, null);
	}

	@NonNull
	private MarshaledResponse response(@NonNull Integer statusCode,
																		 @NonNull Map<@NonNull String, @NonNull List<@NonNull String>> protocolHeaders,
																		 @Nullable MarshaledResponseBody body) {
		requireNonNull(statusCode);
		requireNonNull(protocolHeaders);

		Map<String, List<String>> headers = headers(protocolHeaders, body != null);
		MarshaledResponse.Builder builder = MarshaledResponse.withStatusCode(statusCode)
				.headers(headers);

		if (body != null)
			builder.body(body);

		return builder.build();
	}

	@NonNull
	private Map<@NonNull String, @NonNull List<@NonNull String>> headers(
			@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> protocolHeaders,
			@NonNull Boolean includeRepresentationHeaders) {
		requireNonNull(protocolHeaders);
		requireNonNull(includeRepresentationHeaders);

		Map<String, List<String>> headers = new LinkedCaseInsensitiveMap<>();
		headers.putAll(getHeaders());

		if (includeRepresentationHeaders && getContentType() != null)
			headers.put("Content-Type", List.of(getContentType()));

		if (includeRepresentationHeaders && getContentEncoding() != null)
			headers.put("Content-Encoding", List.of(getContentEncoding()));

		getCacheControl().ifPresent(cacheControl -> headers.put("Cache-Control", List.of(cacheControl)));
		getEntityTag().ifPresent(entityTag -> headers.put("ETag", List.of(entityTag.toHeaderValue())));
		getLastModified().ifPresent(lastModified -> headers.put("Last-Modified", List.of(HttpDate.toHeaderValue(lastModified))));
		headers.putAll(protocolHeaders);

		return headers;
	}

	@NonNull
	private static Map<@NonNull String, @NonNull List<@NonNull String>> copyHeaders(
			@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		requireNonNull(headers);

		return Utilities.immutableValueLists(headers, true);
	}

	static void rejectControlledHeaderConflicts(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers,
			@NonNull String source) {
		requireNonNull(headers);
		requireNonNull(source);

		for (String headerName : headers.keySet()) {
			String normalizedHeaderName = headerName.toLowerCase(Locale.ROOT);

			if (CONTROLLED_HEADER_NAMES.contains(normalizedHeaderName))
				throw new IllegalArgumentException(format("Header '%s' is controlled by file responses; %s must use a dedicated file-response setting when available.", headerName, source));
		}
	}

	record RequestContext(@NonNull HttpMethod httpMethod,
												@Nullable String rangeHeaderValue,
												@Nullable String ifRangeHeaderValue,
												@Nullable String ifMatchHeaderValue,
												@Nullable String ifUnmodifiedSinceHeaderValue,
												@Nullable String ifNoneMatchHeaderValue,
												@Nullable String ifModifiedSinceHeaderValue) {
		RequestContext {
			requireNonNull(httpMethod);
		}

		@NonNull
		static RequestContext fromRequest(@NonNull Request request) {
			requireNonNull(request);
			return new RequestContext(
					request.getHttpMethod(),
					ConditionalRequestEvaluator.headerValueFor(request, "Range").orElse(null),
					ConditionalRequestEvaluator.headerValueFor(request, "If-Range").orElse(null),
					ConditionalRequestEvaluator.headerValueFor(request, "If-Match").orElse(null),
					ConditionalRequestEvaluator.headerValueFor(request, "If-Unmodified-Since").orElse(null),
					ConditionalRequestEvaluator.headerValueFor(request, "If-None-Match").orElse(null),
					ConditionalRequestEvaluator.headerValueFor(request, "If-Modified-Since").orElse(null)
			);
		}

		ConditionalRequestEvaluator.@NonNull RequestContext toConditionalRequestContext() {
			return new ConditionalRequestEvaluator.RequestContext(
					httpMethod(),
					ifMatchHeaderValue(),
					ifUnmodifiedSinceHeaderValue(),
					ifNoneMatchHeaderValue(),
					ifModifiedSinceHeaderValue()
			);
		}
	}

	@NotThreadSafe
	static final class Builder {
		@NonNull
		private final Path path;
		@Nullable
		private String contentType;
		@Nullable
		private String contentEncoding;
		@Nullable
		private EntityTag entityTag;
		@Nullable
		private Instant lastModified;
		@Nullable
		private Boolean strongLastModified;
		@Nullable
		private String cacheControl;
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> headers;
		@Nullable
		private Boolean rangeRequests;
		@Nullable
		private BasicFileAttributes attributes;

		private Builder(@NonNull Path path) {
			requireNonNull(path);
			this.path = path;
		}

		@NonNull
		Builder contentType(@Nullable String contentType) {
			this.contentType = Utilities.trimAggressivelyToNull(contentType);
			return this;
		}

		@NonNull
		Builder contentEncoding(@Nullable String contentEncoding) {
			this.contentEncoding = Utilities.trimAggressivelyToNull(contentEncoding);
			return this;
		}

		@NonNull
		Builder entityTag(@Nullable EntityTag entityTag) {
			this.entityTag = entityTag;
			return this;
		}

		@NonNull
		Builder lastModified(@Nullable Instant lastModified) {
			this.lastModified = lastModified;
			return this;
		}

		@NonNull
		Builder strongLastModified(@Nullable Boolean strongLastModified) {
			this.strongLastModified = strongLastModified;
			return this;
		}

		@NonNull
		Builder cacheControl(@Nullable String cacheControl) {
			this.cacheControl = Utilities.trimAggressivelyToNull(cacheControl);
			return this;
		}

		@NonNull
		Builder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.headers = headers;
			return this;
		}

		@NonNull
		Builder rangeRequests(@Nullable Boolean rangeRequests) {
			this.rangeRequests = rangeRequests;
			return this;
		}

		@NonNull
		Builder attributes(@Nullable BasicFileAttributes attributes) {
			this.attributes = attributes;
			return this;
		}

		@NonNull
		FileResponse build() {
			return new FileResponse(this);
		}
	}
}
