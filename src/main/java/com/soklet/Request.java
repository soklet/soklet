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

import com.soklet.exception.IllegalFormParameterException;
import com.soklet.exception.IllegalMultipartFieldException;
import com.soklet.exception.IllegalQueryParameterException;
import com.soklet.exception.IllegalRequestBodyException;
import com.soklet.exception.IllegalRequestCookieException;
import com.soklet.exception.IllegalRequestException;
import com.soklet.exception.IllegalRequestHeaderException;
import com.soklet.internal.microhttp.Header;
import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import com.soklet.internal.util.HostHeaderValidator;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Locale.LanguageRange;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.soklet.Utilities.trimAggressivelyToEmpty;
import static com.soklet.Utilities.trimAggressivelyToNull;
import static java.lang.String.format;
import static java.util.Collections.unmodifiableList;
import static java.util.Objects.requireNonNull;

/**
 * Encapsulates information specified in an HTTP request.
 * <p>
 * Instances can be acquired via the {@link #withRawUrl(HttpMethod, String)} (e.g. provided by clients on a "raw" HTTP/1.1 request line, un-decoded) and {@link #withPath(HttpMethod, String)} (e.g. manually-constructed during integration testing, understood to be already-decoded) builder factory methods.
 * Convenience instance factories are also available via {@link #fromRawUrl(HttpMethod, String)} and {@link #fromPath(HttpMethod, String)}.
 * <p>
 * Any necessary decoding (path, URL parameter, {@code Content-Type: application/x-www-form-urlencoded}, etc.) will be automatically performed.  Unless otherwise indicated, all accessor methods will return decoded data.
 * <p>
 * Collection values (headers, query parameters, form parameters, cookies, multipart fields) are immutable snapshots. Lists preserve per-name occurrence order, including identical repeated values.
 * <p>
 * Detailed documentation available at <a href="https://www.soklet.com/docs/request-handling">https://www.soklet.com/docs/request-handling</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class Request {
	@NonNull
	private static final Charset DEFAULT_CHARSET;
	@NonNull
	private static final IdGenerator<?> DEFAULT_ID_GENERATOR;

	static {
		DEFAULT_CHARSET = StandardCharsets.UTF_8;
		DEFAULT_ID_GENERATOR = DefaultIdGenerator.defaultInstance();
	}

	@NonNull
	private final Object id;
	private final AdmissionFence.@Nullable Admission lifecycleAdmission;

	AdmissionFence.@Nullable Admission claimLifecycleAdmission(@NonNull AdmissionFence fence) {
		AdmissionFence.Admission admission = this.lifecycleAdmission;
		return admission != null && admission.claimForHandling(fence) ? admission : null;
	}

	@NonNull
	private final HttpMethod httpMethod;
	@NonNull
	private final String rawPath;
	@Nullable
	private final String rawQuery;
	@Nullable
	private final String requestTargetScheme;
	@NonNull
	private final String path;
	@NonNull
	private final ResourcePath resourcePath;
	@NonNull
	private final Boolean lazyQueryParameters;
	@Nullable
	private final String rawQueryForLazyParameters;
	@Nullable
	private volatile Map<@NonNull String, @NonNull List<@NonNull String>> queryParameters;
	@Nullable
	private final String contentType;
	@Nullable
	private final Charset charset;
	@NonNull
	private final RequestHeaders headers;
	@Nullable
	private volatile Headers headerFields;
	@Nullable
	private final TraceContext traceContext;
	@Nullable
	private final InetSocketAddress remoteAddress;
	@Nullable
	private final Cors cors;
	@Nullable
	private final CorsPreflight corsPreflight;
	private final byte @Nullable [] body;
	@NonNull
	private final Integer encodedBodySizeInBytes;
	@NonNull
	private final Boolean multipart;
	@NonNull
	private final Boolean contentTooLarge;
	@NonNull
	private final MultipartParser multipartParser;
	@NonNull
	private final IdGenerator<?> idGenerator;
	@NonNull
	private final ReentrantLock lock;
	@Nullable
	private volatile String bodyAsString = null;
	@Nullable
	private volatile List<@NonNull Locale> locales = null;
	@Nullable
	private volatile List<@NonNull LanguageRange> languageRanges = null;
	@Nullable
	private volatile List<@NonNull MediaRange> mediaRanges = null;
	@Nullable
	private volatile Map<@NonNull String, @NonNull List<@NonNull String>> cookies = null;
	@Nullable
	private volatile Map<@NonNull String, @NonNull List<@NonNull MultipartField>> multipartFields = null;
	@Nullable
	private volatile Map<@NonNull String, @NonNull List<@NonNull String>> formParameters = null;

	/**
	 * Acquires a builder for {@link Request} instances from the URL provided by clients on a "raw" HTTP/1.1 request line.
	 * <p>
	 * The provided {@code rawUrl} must be un-decoded and in either "path-and-query" form (i.e. starts with a {@code /} character) or an absolute URL (i.e. starts with {@code http://} or {@code https://}).
	 * It might include un-decoded query parameters, e.g. {@code https://www.example.com/one?two=thr%20ee} or {@code /one?two=thr%20ee}.  An exception to this rule is {@code OPTIONS *} requests, where the URL is the {@code *} "splat" symbol.
	 * <p>
	 * Absolute-form targets retain their path and query, and their authority replaces any supplied {@code Host} field.
	 * {@link EffectiveOriginResolver#withRequest(Request, EffectiveOriginResolver.TrustPolicy)} also retains their scheme;
	 * forwarded headers still require the configured proxy trust policy.
	 * <p>
	 * Paths will be percent-decoded. Percent-encoded slashes (e.g. {@code %2F}) are rejected.
	 * Malformed percent-encoding and invalid UTF-8 are rejected without substituting replacement characters.
	 * <p>
	 * Query parameters are parsed and decoded using RFC 3986 semantics - see {@link QueryFormat#RFC_3986_STRICT}.
	 * Query decoding always uses UTF-8, regardless of any {@code Content-Type} charset.
	 * <p>
	 * Request body form parameters with {@code Content-Type: application/x-www-form-urlencoded} are parsed and decoded by using {@link QueryFormat#X_WWW_FORM_URLENCODED}.
	 *
	 * @param httpMethod the HTTP method for this request ({@code GET, POST, etc.})
	 * @param rawUrl     the raw (un-decoded) URL for this request
	 * @return the builder
	 */
	@NonNull
	public static RawBuilder withRawUrl(@NonNull HttpMethod httpMethod,
																			@NonNull String rawUrl) {
		requireNonNull(httpMethod);
		requireNonNull(rawUrl);

		return new RawBuilder(httpMethod, rawUrl);
	}

	/**
	 * Creates a {@link Request} from a raw request target without additional customization.
	 *
	 * @param httpMethod the HTTP method
	 * @param rawUrl     a raw HTTP/1.1 request target (not URL-decoded)
	 * @return a {@link Request} instance
	 */
	@NonNull
	public static Request fromRawUrl(@NonNull HttpMethod httpMethod,
																	 @NonNull String rawUrl) {
		return withRawUrl(httpMethod, rawUrl).build();
	}

	/**
	 * Acquires a builder for {@link Request} instances from already-decoded path and query components - useful for manual construction, e.g. integration tests.
	 * <p>
	 * The provided {@code path} must start with the {@code /} character and already be decoded (e.g. {@code "/my path"}, not {@code "/my%20path"}).  It must not include query parameters. For {@code OPTIONS *} requests, the {@code path} must be {@code *} - the "splat" symbol.
	 * <p>
	 * Query parameters must be specified via {@link PathBuilder#queryParameters(Map)} and are assumed to be already-decoded.
	 * Building the request rejects unpaired UTF-16 surrogates in every query name and value,
	 * including values that no handler selects. Valid supplementary characters remain supported.
	 * <p>
	 * Request body form parameters with {@code Content-Type: application/x-www-form-urlencoded} are parsed and decoded by using {@link QueryFormat#X_WWW_FORM_URLENCODED}.
	 *
	 * @param httpMethod the HTTP method for this request ({@code GET, POST, etc.})
	 * @param path       the decoded URL path for this request
	 * @return the builder
	 */
	@NonNull
	public static PathBuilder withPath(@NonNull HttpMethod httpMethod,
																		 @NonNull String path) {
		requireNonNull(httpMethod);
		requireNonNull(path);

		return new PathBuilder(httpMethod, path);
	}

	/**
	 * Creates a {@link Request} from a path without additional customization.
	 *
	 * @param httpMethod the HTTP method
	 * @param path       a decoded request path (e.g. {@code /widgets/123})
	 * @return a {@link Request} instance
	 */
	@NonNull
	public static Request fromPath(@NonNull HttpMethod httpMethod,
																 @NonNull String path) {
		return withPath(httpMethod, path).build();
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

	private Request(@Nullable RawBuilder rawBuilder,
									@Nullable PathBuilder pathBuilder) {
		// Should never occur
		if (rawBuilder == null && pathBuilder == null)
			throw new IllegalStateException(format("Neither %s nor %s were specified", RawBuilder.class.getSimpleName(), PathBuilder.class.getSimpleName()));

		IdGenerator<?> builderIdGenerator;
		Object builderId;
		HttpMethod builderHttpMethod;
		byte[] builderBody;
		Integer builderEncodedBodySizeInBytes;
		MultipartParser builderMultipartParser;
		Boolean builderContentTooLarge;
		RequestHeaders builderHeaders;
		InetSocketAddress builderRemoteAddress;
		Boolean builderTraceContextSpecified;
		TraceContext builderTraceContext;

		if (rawBuilder == null) {
			PathBuilder activePathBuilder = requireNonNull(pathBuilder);
			builderIdGenerator = activePathBuilder.idGenerator;
			builderId = activePathBuilder.id;
			builderHttpMethod = activePathBuilder.httpMethod;
			builderBody = activePathBuilder.body;
			builderEncodedBodySizeInBytes = activePathBuilder.encodedBodySizeInBytes;
			builderMultipartParser = activePathBuilder.multipartParser;
			builderContentTooLarge = activePathBuilder.contentTooLarge;
			builderHeaders = new MapRequestHeaders(activePathBuilder.headers);
			builderRemoteAddress = activePathBuilder.remoteAddress;
			builderTraceContextSpecified = activePathBuilder.traceContextSpecified;
			builderTraceContext = activePathBuilder.traceContext;
		} else {
			RawBuilder activeRawBuilder = rawBuilder;
			builderIdGenerator = activeRawBuilder.idGenerator;
			builderId = activeRawBuilder.id;
			builderHttpMethod = activeRawBuilder.httpMethod;
			builderBody = activeRawBuilder.body;
			builderEncodedBodySizeInBytes = activeRawBuilder.encodedBodySizeInBytes;
			builderMultipartParser = activeRawBuilder.multipartParser;
			builderContentTooLarge = activeRawBuilder.contentTooLarge;
			builderHeaders = activeRawBuilder.requestHeaders();
			builderRemoteAddress = activeRawBuilder.remoteAddress;
			builderTraceContextSpecified = activeRawBuilder.traceContextSpecified;
			builderTraceContext = activeRawBuilder.traceContext;
		}

		this.idGenerator = builderIdGenerator == null ? DEFAULT_ID_GENERATOR : builderIdGenerator;
		this.lifecycleAdmission = pathBuilder != null ? pathBuilder.lifecycleAdmission
				: requireNonNull(rawBuilder).lifecycleAdmission;
		this.multipartParser = builderMultipartParser == null ? DefaultMultipartParser.defaultInstance() : builderMultipartParser;

		URI absoluteRequestTarget = rawBuilder == null ? null : absoluteRequestTarget(rawBuilder.rawUrl);
		if (absoluteRequestTarget != null) {
			Map<String, List<String>> effectiveHeaders = new LinkedCaseInsensitiveMap<>();
			effectiveHeaders.putAll(builderHeaders.asMap());
			effectiveHeaders.put("Host", List.of(absoluteRequestTarget.getRawAuthority()));
			builderHeaders = new MapRequestHeaders(effectiveHeaders);
		}
		this.requestTargetScheme = absoluteRequestTarget == null
				? (pathBuilder == null ? null : pathBuilder.requestTargetScheme)
				: absoluteRequestTarget.getScheme().toLowerCase(Locale.ROOT);
		this.headers = builderHeaders;
		this.traceContext = builderTraceContextSpecified ? builderTraceContext : extractTraceContext(builderHeaders).orElse(null);
		String contentTypeHeaderValue = firstHeaderValue(this.headers, "Content-Type").orElse(null);
		this.contentType = Utilities.extractContentTypeFromHeaderValue(contentTypeHeaderValue).orElse(null);
		this.charset = Utilities.extractCharsetFromHeaderValue(contentTypeHeaderValue).orElse(null);
		this.remoteAddress = builderRemoteAddress;

		String path;
		String rawBuilderRawQuery = null;
		String rawQueryForLazyParameters = null;
		Boolean lazyQueryParameters = false;
		@Nullable
		Map<String, List<String>> initialQueryParameters;

		// If we use PathBuilder, use its path directly.
		// If we use RawBuilder, parse and decode its path.
		if (pathBuilder != null) {
			path = pathBuilder.path;

			// Validate path
			if (!path.startsWith("/") && !path.equals("*"))
				throw new IllegalRequestException("Path must start with '/' or be '*'");

			if (path.contains("?") && !pathBuilder.preserveDecodedPath)
				throw new IllegalRequestException(format("Path should not contain a query string. Use %s.withPath(...).queryParameters(...) to specify query parameters as a %s.",
						Request.class.getSimpleName(), Map.class.getSimpleName()));

			// Use already-decoded query parameters as provided by the path builder
			initialQueryParameters = pathBuilder.queryParameters == null ? Map.of() : Utilities.immutableValueLists(pathBuilder.queryParameters, false);
			for (Map.Entry<String, List<String>> entry : initialQueryParameters.entrySet()) {
				Utilities.validateDecodedQueryComponent(entry.getKey());
				for (String value : entry.getValue())
					Utilities.validateDecodedQueryComponent(value);
			}
		} else {
			// RawBuilder scenario
			String rawUrl = trimAggressivelyToEmpty(requireNonNull(rawBuilder).rawUrl);

			// Special handling for OPTIONS *
			if ("*".equals(rawUrl)) {
				path = "*";
				initialQueryParameters = Map.of();
			} else {
				// First, parse and decode the path...
				path = Utilities.extractPathFromUrl(rawUrl, true);

				// ...then, retain raw query parameters for lazy decoding.
				rawBuilderRawQuery = rawUrl.contains("?") ? Utilities.extractRawQueryFromUrlStrict(rawUrl).orElse(null) : null;
				if (rawBuilderRawQuery != null && !rawBuilderRawQuery.isEmpty()) {
					// We always assume RFC_3986_STRICT for query parameters because Soklet is for modern systems - HTML Form "GET" submissions are rare/legacy.
					// This means we leave "+" as "+" (not decode to " ") and then apply any percent-decoding rules.
					// Query parameters are decoded as UTF-8 regardless of Content-Type.
					// In the future, we might expose a way to let applications prefer QueryFormat.X_WWW_FORM_URLENCODED instead, which treats "+" as a space
					Utilities.validatePercentEncodingInUrlComponent(rawBuilderRawQuery);
					initialQueryParameters = null;
					lazyQueryParameters = true;
					rawQueryForLazyParameters = rawBuilderRawQuery;
				} else {
					initialQueryParameters = Map.of();
				}
			}
		}

		if (path.equals("*") && builderHttpMethod != HttpMethod.OPTIONS)
			throw new IllegalRequestException(format("Path '*' is only legal for HTTP %s", HttpMethod.OPTIONS.name()));

		if (path.contains("\u0000") || path.contains("%00"))
			throw new IllegalRequestException("Illegal null byte in request path.");

		this.path = path;

		String rawPath;
		String rawQuery;

		if (pathBuilder != null) {
			// Preserve raw components independently: replacing the path must not
			// regenerate an untouched query's escaping, flags, or parameter order.
			if (pathBuilder.rawPath != null) {
				rawPath = pathBuilder.rawPath;
			} else {
				if (path.equals("*")) {
					rawPath = "*";
				} else {
					rawPath = Utilities.encodePath(path);
				}
			}

			if (pathBuilder.rawQuery != null) {
				rawQuery = pathBuilder.rawQuery;
			} else {
				Map<String, List<String>> queryParameters = requireNonNull(initialQueryParameters);
				if (queryParameters.isEmpty()) {
					rawQuery = null;
				} else {
					rawQuery = Utilities.encodeQueryParameters(queryParameters, QueryFormat.RFC_3986_STRICT);
				}
			}
		} else {
			// RawBuilder scenario: extract raw components from rawUrl
			String rawUrl = trimAggressivelyToEmpty(requireNonNull(rawBuilder).rawUrl);

			if ("*".equals(rawUrl)) {
				rawPath = "*";
				rawQuery = null;
			} else {
				rawPath = Utilities.extractPathFromUrl(rawUrl, false);
				if (containsEncodedSlash(rawPath))
					throw new IllegalRequestException("Encoded slashes are not allowed in request paths");
				rawQuery = rawBuilderRawQuery;
			}
		}

		this.rawPath = rawPath;
		this.rawQuery = rawQuery;
		this.queryParameters = initialQueryParameters;
		this.lazyQueryParameters = lazyQueryParameters;
		this.rawQueryForLazyParameters = rawQueryForLazyParameters;

		this.lock = new ReentrantLock();
		this.httpMethod = builderHttpMethod;
		this.corsPreflight = this.httpMethod == HttpMethod.OPTIONS ? extractCorsPreflight(this.headers).orElse(null) : null;
		this.cors = this.corsPreflight == null ? extractCors(this.httpMethod, this.headers).orElse(null) : null;
		this.resourcePath = this.path.equals("*") ? ResourcePath.OPTIONS_SPLAT_RESOURCE_PATH : ResourcePath.fromPath(this.path);
		this.multipart = this.contentType != null && this.contentType.toLowerCase(Locale.ENGLISH).startsWith("multipart/");
		this.contentTooLarge = builderContentTooLarge == null ? false : builderContentTooLarge;

		// It's illegal to specify a body if the request is marked "content too large"
		this.body = this.contentTooLarge ? null : builderBody;
		this.encodedBodySizeInBytes = builderEncodedBodySizeInBytes == null
				? (builderBody == null ? 0 : builderBody.length)
				: builderEncodedBodySizeInBytes;

		if (this.encodedBodySizeInBytes < 0)
			throw new IllegalArgumentException("Encoded body size must be >= 0");

		// Last step of ctor: generate an ID (if necessary) using this fully-constructed Request
		this.id = builderId == null ? this.idGenerator.generateId(this) : builderId;

		// Note that cookies, form parameters, and multipart data are lazily parsed/instantiated when callers try to access them
	}

	@Nullable
	private static URI absoluteRequestTarget(@NonNull String rawUrl) {
		String target = trimAggressivelyToEmpty(rawUrl);
		boolean pathTarget = target.startsWith("/") || target.equals("*");
		if (target.indexOf('#') >= 0)
			throw new IllegalRequestException(pathTarget ? "Invalid request URL." : "Invalid absolute request URL.");
		if (pathTarget)
			return null;

		try {
			int queryStart = target.indexOf('?');
			URI uri = new URI(queryStart < 0 ? target : target.substring(0, queryStart));
			if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
					|| uri.getRawUserInfo() != null || uri.getRawFragment() != null
					|| !HostHeaderValidator.isValidHostHeaderValue(uri.getRawAuthority()))
				throw new IllegalRequestException("Invalid absolute request URL.");
			return uri;
		} catch (URISyntaxException ignored) {
			throw new IllegalRequestException("Invalid absolute request URL.");
		}
	}

	@Nullable
	String getRequestTargetScheme() {
		return this.requestTargetScheme;
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{id=<redacted>, httpMethod=%s, path=<redacted>, cookies=<redacted>, "
					+ "queryParameters=<redacted>, headers=<redacted>, body=%d bytes}",
				getClass().getSimpleName(), getHttpMethod(),
				getBody().map(body -> body.length).orElse(0));
	}

	@Override
	public boolean equals(@Nullable Object object) {
		if (this == object)
			return true;

		if (!(object instanceof Request request))
			return false;

		return Objects.equals(getId(), request.getId())
				&& Objects.equals(getHttpMethod(), request.getHttpMethod())
				&& Objects.equals(getPath(), request.getPath())
				&& Objects.equals(getQueryParameters(), request.getQueryParameters())
				&& Utilities.headersEqual(getHeaders(), request.getHeaders())
				&& Objects.equals(getTraceContext(), request.getTraceContext())
				&& Arrays.equals(this.body, request.body)
				&& Objects.equals(isContentTooLarge(), request.isContentTooLarge());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getId(), getHttpMethod(), getPath(), getQueryParameters(), Utilities.headerHashCode(getHeaders()), getTraceContext(), Arrays.hashCode(this.body), isContentTooLarge());
	}

	private static boolean containsEncodedSlash(@NonNull String rawPath) {
		requireNonNull(rawPath);
		return rawPath.toLowerCase(Locale.ROOT).contains("%2f");
	}

	/**
	 * An application-specific identifier for this request.
	 * <p>
	 * The identifier is not necessarily unique (for example, numbers that "wrap around" if they get too large).
	 *
	 * @return the request's identifier
	 */
	@NonNull
	public Object getId() {
		return this.id;
	}

	/**
	 * The <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Methods">HTTP method</a> for this request.
	 *
	 * @return the request's HTTP method
	 */
	@NonNull
	public HttpMethod getHttpMethod() {
		return this.httpMethod;
	}

	/**
	 * The percent-decoded path component of this request (no query string).
	 *
	 * @return the path for this request
	 */
	@NonNull
	public String getPath() {
		return this.path;
	}

	/**
	 * Convenience method to acquire a {@link ResourcePath} representation of {@link #getPath()}.
	 *
	 * @return the resource path for this request
	 */
	@NonNull
	public ResourcePath getResourcePath() {
		return this.resourcePath;
	}

	/**
	 * The cookies provided by the client for this request.
	 * <p>
	 * The keys are case-sensitive cookie names and the values are their decoded values.
	 * Repeated occurrences of the same cookie name are retained in the value list.
	 * <p>
	 * Cookie names are case-sensitive. The enclosing {@code Cookie} header name is case-insensitive.
	 * <p>
	 * Use {@link #getCookie(String)} for a convenience method to access cookie values when only one is expected.
	 *
	 * @return the request's cookies
	 * @throws IllegalRequestException if a cookie value contains invalid UTF-8 bytes or unpaired surrogates
	 */
	@NonNull
	public Map<@NonNull String, @NonNull List<@NonNull String>> getCookies() {
		Map<String, List<String>> result = this.cookies;

		if (result == null) {
			getLock().lock();

			try {
				result = this.cookies;

				if (result == null) {
					List<String> cookieHeaderValues = getHeaderValues("Cookie").orElse(List.of());
					result = cookieHeaderValues.isEmpty()
							? Map.of()
							: Collections.unmodifiableMap(Utilities.extractCookiesFromHeaders(Map.of("Cookie", cookieHeaderValues)));
					this.cookies = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result;
	}

	@NonNull
	List<@NonNull String> cookieValuesForName(@NonNull String name) {
		requireNonNull(name);
		Map<String, List<String>> parsed = this.cookies;
		if (parsed != null)
			return parsed.getOrDefault(name, List.of());
		List<String> cookieHeaderValues = getHeaderValues("Cookie").orElse(List.of());
		if (cookieHeaderValues.isEmpty())
			return List.of();
		return Utilities.extractCookiesFromHeaders(Map.of("Cookie", cookieHeaderValues), name).getOrDefault(name, List.of());
	}

	/**
	 * The decoded query parameters provided by the client for this request.
	 * <p>
	 * The keys are the query parameter names and the values are query parameter values
	 * (it is possible for a client to send multiple query parameters with the same name, e.g. {@code ?test=1&test=2}).
	 * <p>
	 * <em>Note that query parameters have case-sensitive names per the HTTP spec.</em>
	 * <p>
	 * Use {@link #getQueryParameter(String)} for a convenience method to access query parameter values when only one is expected.
	 *
	 * @return the request's query parameters
	 */
	@NonNull
	public Map<@NonNull String, @NonNull List<@NonNull String>> getQueryParameters() {
		Map<String, List<String>> result = this.queryParameters;

		if (result == null && this.lazyQueryParameters) {
			getLock().lock();

			try {
				result = this.queryParameters;

				if (result == null) {
					result = Collections.unmodifiableMap(Utilities.extractQueryParametersFromQuery(requireNonNull(this.rawQueryForLazyParameters), QueryFormat.RFC_3986_STRICT, DEFAULT_CHARSET));
					this.queryParameters = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result == null ? Map.of() : result;
	}

	/**
	 * The decoded HTML {@code application/x-www-form-urlencoded} form parameters provided by the client for this request.
	 * <p>
	 * The keys are the form parameter names and the values are form parameter values
	 * (it is possible for a client to send multiple form parameters with the same name, e.g. {@code ?test=1&test=2}).
	 * <p>
	 * Form pairs are parsed directly, so literal {@code #} and spaces are retained as data.
	 * Names and values are not trimmed. A bare name and a name followed by {@code =} each yield one empty value;
	 * repeated empty values remain separate occurrences. Explicit empty names ({@code =value})
	 * are retained under {@code ""}; empty separator segments are ignored.
	 * At most 1,000 nonempty form pairs are accepted, including repeated names.
	 * Delimiters and percent escapes are parsed from the original bytes, then each
	 * component is decoded using the selected charset.
	 * Non-ASCII-compatible charsets such as UTF-16 require percent-encoding every
	 * component byte. Stateful ISO-2022 charsets require percent-encoding non-ASCII
	 * bytes and escape/shift bytes; raw stateful text is rejected before delimiters
	 * are parsed. ASCII-compatible stateless charsets may mix raw and escaped bytes.
	 * <p>
	 * <em>Note that form parameters have case-sensitive names per the HTTP spec.</em>
	 * <p>
	 * Use {@link #getFormParameter(String)} for a convenience method to access form parameter values when only one is expected.
	 *
	 * @return the request's form parameters
	 * @throws IllegalRequestBodyException if an unescaped form component is invalid for its selected charset
	 * @throws IllegalRequestException if there are more than 1,000 pairs, the raw carrier violates the charset restrictions above, or a form component contains malformed percent-encoding or text invalid for its selected charset
	 */
	@NonNull
	public Map<@NonNull String, @NonNull List<@NonNull String>> getFormParameters() {
		Map<String, List<String>> result = this.formParameters;

		if (result == null) {
			getLock().lock();
			try {
				result = this.formParameters;

				if (result == null) {
					if (this.body != null && this.contentType != null && this.contentType.equalsIgnoreCase("application/x-www-form-urlencoded")) {
						result = Utilities.extractFormParametersFromBody(this.body, getCharset().orElse(DEFAULT_CHARSET), 1_000);
					} else {
						result = Map.of();
					}

					this.formParameters = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result;
	}

	/**
	 * The raw (un-decoded) path component of this request exactly as the client specified.
	 * <p>
	 * For example, {@code "/a%20b"} (never decoded).
	 * Repeated slashes are retained, including leading slashes such as {@code "//x/admin"}.
	 * <p>
	 * <em>Note: For requests constructed via {@link #withPath(HttpMethod, String)}, this value is
	 * generated by encoding the decoded path, which may not exactly match the original wire format.</em>
	 *
	 * @return the raw path for this request
	 */
	@NonNull
	public String getRawPath() {
		return this.rawPath;
	}

	/**
	 * The raw (un-decoded) query component of this request exactly as the client specified.
	 * <p>
	 * For example, {@code "a=b&c=d+e"} (never decoded). A target ending in {@code ?}
	 * yields a present empty string. An absent query yields {@link Optional#empty()}.
	 * <p>
	 * This is useful for special cases like HMAC signature verification, which relies on the exact client format.
	 * <p>
	 * <em>Note: For requests constructed via {@link #withPath(HttpMethod, String)}, this value is
	 * generated by encoding the decoded query parameters, which may not exactly match the original wire format.</em>
	 *
	 * @return the raw query for this request, or {@link Optional#empty()} if none was specified
	 */
	@NonNull
	public Optional<@NonNull String> getRawQuery() {
		return Optional.ofNullable(this.rawQuery);
	}

	/**
	 * The raw (un-decoded) path and query components of this request exactly as the client specified.
	 * <p>
	 * For example, {@code "/my%20path?a=b&c=d%20e"} (never decoded).
	 * <p>
	 * <em>Note: For requests constructed via {@link #withPath(HttpMethod, String)}, this value is
	 * generated by encoding the decoded path and query parameters, which may not exactly match the original wire format.</em>
	 *
	 * @return the raw path and query for this request
	 */
	@NonNull
	public String getRawPathAndQuery() {
		if (this.rawQuery == null)
			return this.rawPath;

		return this.rawPath + "?" + this.rawQuery;
	}

	/**
	 * The remote network address for the client connection, if available.
	 *
	 * @return the remote address for this request, or {@link Optional#empty()} if unavailable
	 */
	@NonNull
	public Optional<@NonNull InetSocketAddress> getRemoteAddress() {
		return Optional.ofNullable(this.remoteAddress);
	}

	/**
	 * The headers provided by the client for this request.
	 * <p>
	 * The keys are the header names and the values are header values
	 * (it is possible for a client to send multiple headers with the same name).
	 * Each list entry is one complete field occurrence. Commas are retained within that entry,
	 * and empty field values are retained. Surrounding HTTP optional whitespace (SP/HTAB) is removed
	 * for both physical and map-backed requests.
	 * <p>
	 * {@code get} and {@code containsKey} ignore field-name case. The key set, entries and hash code use the stored spelling.
	 * For case-independent comparisons and hash keys, use {@link #getHeaderFields()}.
	 * A differently cased ordinary map can compare equal to this map in only one direction.
	 * <p>
	 * Use {@link #getHeader(String)} for a convenience method to access header values when only one is expected.
	 *
	 * @return the request's headers
	 */
	@NonNull
	public Map<@NonNull String, @NonNull List<@NonNull String>> getHeaders() {
		return this.headers.asMap();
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
	 * The W3C trace context for this request, if one was supplied by the client or explicitly specified.
	 *
	 * @return the trace context, or {@link Optional#empty()} if unavailable
	 */
	@NonNull
	public Optional<@NonNull TraceContext> getTraceContext() {
		return Optional.ofNullable(this.traceContext);
	}

	/**
	 * The {@code Content-Type} header value, as specified by the client.
	 *
	 * @return the request's {@code Content-Type} header value, or {@link Optional#empty()} if not specified
	 */
	@NonNull
	public Optional<@NonNull String> getContentType() {
		return Optional.ofNullable(this.contentType);
	}

	/**
	 * The request's character encoding, as specified by the client in the {@code Content-Type} header value.
	 * <p>
	 * The charset parameter may occur in any order and may be quoted. Multiple charset parameters, including identical ones,
	 * are rejected with {@link IllegalRequestException} when the request is constructed.
	 *
	 * @return the request's character encoding, or {@link Optional#empty()} if not specified
	 */
	@NonNull
	public Optional<@NonNull Charset> getCharset() {
		return Optional.ofNullable(this.charset);
	}

	/**
	 * Is this a request with {@code Content-Type} of {@code multipart/form-data}?
	 *
	 * @return {@code true} if this is a {@code multipart/form-data} request, {@code false} otherwise
	 */
	@NonNull
	public Boolean isMultipart() {
		return this.multipart;
	}

	/**
	 * The decoded HTML {@code multipart/form-data} fields provided by the client for this request.
	 * <p>
	 * The keys are the multipart field names and the values are multipart field values
	 * (it is possible for a client to send multiple multipart fields with the same name).
	 * <p>
	 * <em>Note that multipart fields have case-sensitive names per the HTTP spec.</em>
	 * <p>
	 * Use {@link #getMultipartField(String)} for a convenience method to access a multipart parameter field value when only one is expected.
	 * <p>
	 * When using Soklet's default {@link HttpServer}, multipart fields are parsed using the {@link MultipartParser} as configured by {@link HttpServer.Builder#multipartParser(MultipartParser)}.
	 *
	 * @return the request's multipart fields, or the empty map if none are present
	 */
	@NonNull
	public Map<@NonNull String, @NonNull List<@NonNull MultipartField>> getMultipartFields() {
		if (!isMultipart())
			return Map.of();

		Map<String, List<MultipartField>> result = this.multipartFields;

		if (result == null) {
			getLock().lock();
			try {
				result = this.multipartFields;

				if (result == null) {
					result = Utilities.immutableValueLists(getMultipartParser().extractMultipartFields(this), false);
					this.multipartFields = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result;
	}

	/**
	 * The size of the request payload body before any transparent {@code Content-Encoding} decompression.
	 * <p>
	 * This excludes the request line, headers, and transfer framing. For example, when the standard HTTP
	 * server transparently decompresses a gzip request body, this is the compressed payload size while
	 * {@link #getBody()} exposes the decompressed bytes. For complete requests that are not transparently
	 * decompressed, including manually constructed requests, this is the size of {@link #getBody()}.
	 * <p>
	 * If the server rejects a request before retaining its complete encoded payload, this value is {@code 0}
	 * and {@link #isContentTooLarge()} is {@code true}.
	 * <p>
	 * Copies created through {@link #copy()} preserve this value even if the copy replaces the handler-visible
	 * body, because the value describes the original inbound payload.
	 *
	 * @return the encoded request payload body size in bytes
	 */
	@NonNull
	public Integer getEncodedBodySizeInBytes() {
		return this.encodedBodySizeInBytes;
	}

	/**
	 * The request body bytes exposed to handlers - <strong>callers should not modify this array; it is not defensively copied for performance reasons</strong>.
	 * <p>
	 * When the standard HTTP server transparently decompresses a request body, these are the decompressed
	 * bytes. The encoded payload size remains available through {@link #getEncodedBodySizeInBytes()}.
	 * <p>
	 * For convenience, {@link #getBodyAsString()} is available if you expect your request body to be of type {@link String}.
	 *
	 * @return the request body bytes, or {@link Optional#empty()} if none was supplied
	 */
	@NonNull
	public Optional<byte @NonNull []> getBody() {
		return Optional.ofNullable(this.body);

		// Note: it would be nice to defensively copy, but it's inefficient
		// return Optional.ofNullable(this.body == null ? null : Arrays.copyOf(this.body, this.body.length));
	}

	/**
	 * Was this request too large for the server to handle?
	 * <p>
	 * <em>If so, this request might have incomplete sets of headers/cookies. It will always have a zero-length body.</em>
	 * <p>
	 * Soklet is designed to power systems that exchange small "transactional" payloads that live entirely in memory. It is not appropriate for handling multipart files at scale, buffering uploads to disk, streaming, etc.
	 * <p>
	 * When using Soklet's default {@link HttpServer}, maximum request size is configured by {@link HttpServer.Builder#maximumRequestSizeInBytes(Integer)}.
	 * That limit applies to the whole received HTTP request, including request line, headers, transfer framing, and body bytes.
	 * Applications that think in terms of payload size should leave room for request metadata and protocol framing.
	 *
	 * @return {@code true} if this request is larger than the server is able to handle, {@code false} otherwise
	 */
	@NonNull
	public Boolean isContentTooLarge() {
		return this.contentTooLarge;
	}

	/**
	 * Convenience method that provides the {@link #getBody()} bytes as a {@link String} decoded using the client-specified character set per {@link #getCharset()}.
	 * <p>
	 * If no character set is specified, {@link StandardCharsets#UTF_8} is used to perform the decoding.
	 * Malformed or unmappable byte sequences are rejected without substituting replacement characters.
	 * Use {@link #getBody()} when the payload is binary or requires application-defined decoding.
	 * <p>
	 * This method will lazily convert the raw bytes as specified by {@link #getBody()} to an instance of {@link String} when first invoked.  The {@link String} representation is then cached and re-used for subsequent invocations.
	 * <p>
	 * This method is threadsafe.
	 *
	 * @return a {@link String} representation of this request's body, or {@link Optional#empty()} if no request body was specified by the client
	 * @throws IllegalRequestBodyException if the body cannot be decoded using its selected charset
	 */
	@NonNull
	public Optional<@NonNull String> getBodyAsString() {
		// Lazily instantiate a string instance using double-checked locking
		String result = this.bodyAsString;

		if (this.body != null && result == null) {
			getLock().lock();

			try {
				result = this.bodyAsString;

				if (result == null) {
					result = RequestTextDecoder.decodeBody(this.body, getCharset().orElse(DEFAULT_CHARSET));
					this.bodyAsString = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return Optional.ofNullable(result);
	}

	/**
	 * <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/CORS">Non-preflight CORS</a> request data.
	 * <p>
	 * See <a href="https://www.soklet.com/docs/cors">https://www.soklet.com/docs/cors</a> for details.
	 *
	 * @return non-preflight CORS request data, or {@link Optional#empty()} if none was specified
	 */
	@NonNull
	public Optional<@NonNull Cors> getCors() {
		return Optional.ofNullable(this.cors);
	}

	/**
	 * <a href="https://developer.mozilla.org/en-US/docs/Glossary/Preflight_request">CORS preflight</a>-related request data.
	 * <p>
	 * See <a href="https://www.soklet.com/docs/cors">https://www.soklet.com/docs/cors</a> for details.
	 *
	 * @return preflight CORS request data, or {@link Optional#empty()} if none was specified
	 */
	@NonNull
	public Optional<@NonNull CorsPreflight> getCorsPreflight() {
		return Optional.ofNullable(this.corsPreflight);
	}

	/**
	 * Locale information for this request as specified by {@code Accept-Language} header value[s] and ordered by weight as defined by <a href="https://www.rfc-editor.org/rfc/rfc7231#section-5.3.5">RFC 7231, Section 5.3.5</a>.
	 * <p>
	 * This method will lazily parse {@code Accept-Language} header values into to an ordered {@link List} of {@link Locale} when first invoked.  This representation is then cached and re-used for subsequent invocations.
	 * <p>
	 * This method is threadsafe.
	 * <p>
	 * Malformed combined {@code Accept-Language} input produces an empty list. Input exceeding
	 * 4,096 characters or 32 comma-separated members (including empty members) also produces an empty list.
	 * Empty members within those bounds are ignored.
	 * <p>
	 * See {@link #getLanguageRanges()} for a variant that pulls {@link LanguageRange} values.
	 *
	 * @return locale information for this request, or the empty list if none was specified
	 */
	@NonNull
	public List<@NonNull Locale> getLocales() {
		// Lazily instantiate our parsed locales using double-checked locking
		List<Locale> result = this.locales;

		if (result == null) {
			getLock().lock();

			try {
				result = this.locales;

				if (result == null) {
					List<String> acceptLanguageHeaderValues = getHeaderValues("Accept-Language").orElse(null);

					if (acceptLanguageHeaderValues != null && !acceptLanguageHeaderValues.isEmpty()) {
						// Support data spread across multiple header lines, which spec allows
						String acceptLanguageHeaderValue = acceptLanguageHeaderValues.stream()
								.filter(value -> trimAggressivelyToEmpty(value).length() > 0)
								.collect(Collectors.joining(","));

						try {
							result = unmodifiableList(Utilities.extractLocalesFromAcceptLanguageHeaderValue(acceptLanguageHeaderValue));
						} catch (Exception ignored) {
							// Malformed Accept-Language header; ignore it
							result = List.of();
						}
					} else {
						result = List.of();
					}

					this.locales = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result;
	}

	/**
	 * {@link LanguageRange} information for this request as specified by {@code Accept-Language} header value[s].
	 * <p>
	 * This method will lazily parse {@code Accept-Language} header values into to an ordered {@link List} of {@link LanguageRange} when first invoked.  This representation is then cached and re-used for subsequent invocations.
	 * <p>
	 * This method is threadsafe.
	 * <p>
	 * Malformed combined {@code Accept-Language} input produces an empty list. Input exceeding
	 * 4,096 characters or 32 comma-separated members (including empty members) also produces an empty list.
	 * Empty members within those bounds are ignored.
	 * <p>
	 * See {@link #getLocales()} for a variant that pulls {@link Locale} values.
	 *
	 * @return language range information for this request, or the empty list if none was specified
	 */
	@NonNull
	public List<@NonNull LanguageRange> getLanguageRanges() {
		// Lazily instantiate our parsed language ranges using double-checked locking
		List<LanguageRange> result = this.languageRanges;

		if (result == null) {
			getLock().lock();
			try {
				result = this.languageRanges;

				if (result == null) {
					List<String> acceptLanguageHeaderValues = getHeaderValues("Accept-Language").orElse(null);

					if (acceptLanguageHeaderValues != null && !acceptLanguageHeaderValues.isEmpty()) {
						// Support data spread across multiple header lines, which spec allows
						String acceptLanguageHeaderValue = acceptLanguageHeaderValues.stream()
								.filter(value -> trimAggressivelyToEmpty(value).length() > 0)
								.collect(Collectors.joining(","));

						try {
							result = Utilities.extractLanguageRangesFromAcceptLanguageHeaderValue(acceptLanguageHeaderValue);
						} catch (Exception ignored) {
							// Malformed Accept-Language header; ignore it
							result = List.of();
						}
					} else {
						result = List.of();
					}

					this.languageRanges = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result;
	}

	/**
	 * {@link MediaRange} information for this request as specified by {@code Accept} header value[s], ordered by
	 * {@code q} weight and specificity (including media-type parameters) as defined by
	 * <a href="https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1">RFC 9110, Section 12.5.1</a>.
	 * <p>
	 * This method will lazily parse {@code Accept} header values into an ordered {@link List} of {@link MediaRange}
	 * when first invoked.  This representation is then cached and re-used for subsequent invocations.
	 * Multiple {@code Accept} header lines are joined in their original request order, and malformed media
	 * ranges are skipped.
	 * <p>
	 * This method is threadsafe.
	 * <p>
	 * Note: an empty list means the client expressed no {@code Accept} preference — per
	 * <a href="https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1">RFC 9110</a> that implies any
	 * media type is acceptable, not that none are.
	 *
	 * @return media range information for this request in descending preference order, or the empty list if none was specified
	 */
	@NonNull
	public List<@NonNull MediaRange> getMediaRanges() {
		// Lazily instantiate our parsed media ranges using double-checked locking
		List<MediaRange> result = this.mediaRanges;

		if (result == null) {
			getLock().lock();
			try {
				result = this.mediaRanges;

				if (result == null) {
					List<String> acceptHeaderValues = getHeaderValues("Accept").orElse(null);

					if (acceptHeaderValues != null && !acceptHeaderValues.isEmpty()) {
						// Support data spread across multiple header lines, which spec allows
						String acceptHeaderValue = acceptHeaderValues.stream()
								.filter(value -> trimAggressivelyToEmpty(value).length() > 0)
								.collect(Collectors.joining(","));

						try {
							result = Utilities.extractMediaRangesFromAcceptHeaderValue(acceptHeaderValue);
						} catch (Exception ignored) {
							// Malformed Accept header; ignore it
							result = List.of();
						}
					} else {
						result = List.of();
					}

					this.mediaRanges = result;
				}
			} finally {
				getLock().unlock();
			}
		}

		return result;
	}

	/**
	 * Convenience method to access a decoded query parameter's value when at most one is expected for the given {@code name}.
	 * <p>
	 * If a query parameter {@code name} can support multiple values, {@link #getQueryParameters()} should be used instead of this method.
	 * <p>
	 * If this method is invoked for a query parameter {@code name} with multiple values, Soklet will throw {@link IllegalQueryParameterException}.
	 * <p>
	 * <em>Note that query parameters have case-sensitive names per the HTTP spec.</em>
	 *
	 * @param name the name of the query parameter
	 * @return the value for the query parameter, or {@link Optional#empty()} if none is present
	 * @throws IllegalQueryParameterException if the query parameter with the given {@code name} has multiple values
	 */
	@NonNull
	public Optional<@NonNull String> getQueryParameter(@NonNull String name) {
		requireNonNull(name);

		try {
			Map<String, List<String>> queryParameters = this.queryParameters;

			if (queryParameters == null && this.lazyQueryParameters)
				return singleValueForName(name, Utilities.extractQueryParameterValuesFromQuery(requireNonNull(this.rawQueryForLazyParameters), name, QueryFormat.RFC_3986_STRICT, DEFAULT_CHARSET).orElse(null));

			return singleValueForName(name, getQueryParameters());
		} catch (MultipleValuesException e) {
			@SuppressWarnings("unchecked")
			String valuesAsString = format("[%s]", ((List<String>) e.getValues()).stream().collect(Collectors.joining(", ")));
			throw new IllegalQueryParameterException(
					"Multiple values specified for a query parameter (but expected a single value).",
					name, valuesAsString);
		}
	}

	/**
	 * Convenience method to access a decoded form parameter's value when at most one is expected for the given {@code name}.
	 * <p>
	 * If a form parameter {@code name} can support multiple values, {@link #getFormParameters()} should be used instead of this method.
	 * <p>
	 * If this method is invoked for a form parameter {@code name} with multiple values, Soklet will throw {@link IllegalFormParameterException}.
	 * <p>
	 * <em>Note that form parameters have case-sensitive names per the HTTP spec.</em>
	 *
	 * @param name the name of the form parameter
	 * @return the value for the form parameter, or {@link Optional#empty()} if none is present
	 * @throws IllegalFormParameterException if the form parameter with the given {@code name} has multiple values
	 */
	@NonNull
	public Optional<@NonNull String> getFormParameter(@NonNull String name) {
		requireNonNull(name);

		try {
			return singleValueForName(name, getFormParameters());
		} catch (MultipleValuesException e) {
			@SuppressWarnings("unchecked")
			String valuesAsString = format("[%s]", ((List<String>) e.getValues()).stream().collect(Collectors.joining(", ")));
			throw new IllegalFormParameterException(
					"Multiple values specified for a form parameter (but expected a single value).",
					name, valuesAsString);
		}
	}

	/**
	 * Convenience method to access a header's value when at most one is expected for the given {@code name}.
	 * <p>
	 * If a header {@code name} can support multiple values, {@link #getHeaders()} should be used instead of this method.
	 * <p>
	 * If this method is invoked for a header {@code name} with multiple values, Soklet will throw {@link IllegalRequestHeaderException}.
	 * Comma-separated components of a single field remain one string. An empty field value returns {@code Optional.of("")}.
	 * <p>
	 * Header lookup ignores field-name case.
	 *
	 * @param name the name of the header
	 * @return the value for the header, or {@link Optional#empty()} if none is present
	 * @throws IllegalRequestHeaderException if the header with the given {@code name} has multiple values
	 */
	@NonNull
	public Optional<@NonNull String> getHeader(@NonNull String name) {
		requireNonNull(name);

		try {
			return singleValueForName(name, getHeaderValues(name).orElse(null));
		} catch (MultipleValuesException e) {
			@SuppressWarnings("unchecked")
			String valuesAsString = format("[%s]", ((List<String>) e.getValues()).stream().collect(Collectors.joining(", ")));
			throw new IllegalRequestHeaderException(
					"Multiple values specified for a request header (but expected a single value).",
					name, valuesAsString);
		}
	}

	@NonNull
	Optional<@NonNull List<@NonNull String>> getHeaderValues(@NonNull String name) {
		requireNonNull(name);
		return this.headers.get(name);
	}

	/**
	 * Convenience method to access a cookie's value when at most one is expected for the given {@code name}.
	 * <p>
	 * If a cookie {@code name} can support multiple values, {@link #getCookies()} should be used instead of this method.
	 * <p>
	 * If this method is invoked for a cookie {@code name} with multiple values, Soklet will throw {@link IllegalRequestCookieException}.
	 * <p>
	 * Cookie names are case-sensitive. The enclosing {@code Cookie} header name is case-insensitive.
	 *
	 * @param name the name of the cookie
	 * @return the value for the cookie, or {@link Optional#empty()} if none is present
	 * @throws IllegalRequestCookieException if the cookie with the given {@code name} has multiple values
	 */
	@NonNull
	public Optional<@NonNull String> getCookie(@NonNull String name) {
		requireNonNull(name);

		try {
			return singleValueForName(name, Map.of(name, cookieValuesForName(name)));
		} catch (MultipleValuesException e) {
			@SuppressWarnings("unchecked")
			String valuesAsString = format("[%s]", ((List<String>) e.getValues()).stream().collect(Collectors.joining(", ")));
			throw new IllegalRequestCookieException(
					"Multiple values specified for a request cookie (but expected a single value).",
					name, valuesAsString);
		}
	}

	/**
	 * Convenience method to access a decoded multipart field when at most one is expected for the given {@code name}.
	 * <p>
	 * If a {@code name} can support multiple multipart fields, {@link #getMultipartFields()} should be used instead of this method.
	 * <p>
	 * If this method is invoked for a {@code name} with multiple multipart field values, Soklet will throw {@link IllegalMultipartFieldException}.
	 * <p>
	 * <em>Note that multipart fields have case-sensitive names per the HTTP spec.</em>
	 *
	 * @param name the name of the multipart field
	 * @return the multipart field value, or {@link Optional#empty()} if none is present
	 * @throws IllegalMultipartFieldException if the multipart field with the given {@code name} has multiple values
	 */
	@NonNull
	public Optional<@NonNull MultipartField> getMultipartField(@NonNull String name) {
		requireNonNull(name);

		try {
			return singleValueForName(name, getMultipartFields());
		} catch (MultipleValuesException e) {
			@SuppressWarnings("unchecked")
			MultipartField firstMultipartField = requireNonNull(getMultipartFields().get(name)).stream().findFirst().get();
			throw new IllegalMultipartFieldException(
					"Multiple values specified for a multipart field (but expected a single value).",
					firstMultipartField);
		}
	}

	@NonNull
	private MultipartParser getMultipartParser() {
		return this.multipartParser;
	}

	@NonNull
	private IdGenerator<?> getIdGenerator() {
		return this.idGenerator;
	}

	@NonNull
	private ReentrantLock getLock() {
		return this.lock;
	}

	@NonNull
	private <T> Optional<T> singleValueForName(@NonNull String name,
																						 @Nullable Map<@NonNull String, @NonNull List<T>> valuesByName) throws MultipleValuesException {
		if (valuesByName == null)
			return Optional.empty();

		List<T> values = valuesByName.get(name);

		if (values == null)
			return Optional.empty();

		if (values.size() > 1)
			throw new MultipleValuesException(name, values);

		return values.stream().findFirst();
	}

	@NonNull
	private <T> Optional<T> singleValueForName(@NonNull String name,
																						 @Nullable List<T> values) throws MultipleValuesException {
		requireNonNull(name);

		if (values == null)
			return Optional.empty();

		if (values.size() > 1)
			throw new MultipleValuesException(name, values);

		return values.stream().findFirst();
	}

	@NonNull
	private static Optional<@NonNull Cors> extractCors(@NonNull HttpMethod httpMethod,
																						@NonNull RequestHeaders headers) {
		requireNonNull(httpMethod);
		requireNonNull(headers);

		return firstHeaderValue(headers, "Origin").map(origin -> Cors.fromOrigin(httpMethod, origin));
	}

	@NonNull
	private static Optional<@NonNull CorsPreflight> extractCorsPreflight(@NonNull RequestHeaders headers) {
		requireNonNull(headers);

		String origin = firstHeaderValue(headers, "Origin").orElse(null);

		if (origin == null)
			return Optional.empty();

		List<String> accessControlRequestMethodHeaderValues = headers.get("Access-Control-Request-Method").orElse(List.of());
		HttpMethod accessControlRequestMethod = null;

		for (String headerValue : accessControlRequestMethodHeaderValues) {
			headerValue = trimAggressivelyToEmpty(headerValue);

			try {
				accessControlRequestMethod = HttpMethod.valueOf(headerValue);
				break;
			} catch (Exception ignored) {
				// Ignore invalid method values.
			}
		}

		if (accessControlRequestMethod == null)
			return Optional.empty();

		Set<String> accessControlRequestHeaders = CorsPreflight.extractRequestHeaderNames(
				headers.get("Access-Control-Request-Headers").orElse(List.of()));

		return Optional.of(CorsPreflight.fromOrigin(origin,
				accessControlRequestMethod, accessControlRequestHeaders));
	}

	@NonNull
	private static Optional<@NonNull String> firstHeaderValue(@NonNull RequestHeaders headers,
																									@NonNull String name) {
		requireNonNull(headers);
		requireNonNull(name);

		List<String> values = headers.get(name).orElse(null);

		if (values == null || values.isEmpty())
			return Optional.empty();

		return Optional.ofNullable(trimAggressivelyToNull(values.stream().findFirst().orElse(null)));
	}

	@NonNull
	private static Optional<@NonNull TraceContext> extractTraceContext(@NonNull RequestHeaders headers) {
		requireNonNull(headers);

		// Preserve duplicate traceparent occurrences for both physical and map-backed requests.
		List<String> traceparentHeaderValues = headers.values("traceparent");

		// TraceContext ignores tracestate unless there is exactly one traceparent, so skip that lookup.
		if (traceparentHeaderValues.size() != 1)
			return Optional.empty();

		return TraceContext.fromHeaderValues(traceparentHeaderValues, headers.values("tracestate"));
	}

	private interface RequestHeaders {
		@NonNull
		Optional<@NonNull List<@NonNull String>> get(@NonNull String name);

		@NonNull
		List<@NonNull String> values(@NonNull String name);

		@NonNull
		Map<@NonNull String, @NonNull List<@NonNull String>> asMap();
	}

	@ThreadSafe
	private static final class MapRequestHeaders implements RequestHeaders {
		@NonNull
		private final Map<@NonNull String, @NonNull List<@NonNull String>> headers;

		private MapRequestHeaders(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			if (headers == null || headers.isEmpty()) {
				this.headers = Map.of();
			} else {
				Map<String, List<String>> copy = Utilities.mutableValueLists(headers, true);
				copy.replaceAll((name, values) -> values.stream().map(Utilities::trimHeaderWhitespace).toList());
				this.headers = Collections.unmodifiableMap(copy);
			}
		}

		@Override
		@NonNull
		public Optional<@NonNull List<@NonNull String>> get(@NonNull String name) {
			requireNonNull(name);
			return Optional.ofNullable(this.headers.get(name));
		}

		@Override
		@NonNull
		public List<@NonNull String> values(@NonNull String name) {
			requireNonNull(name);

			List<String> values = this.headers.get(name);

			if (values == null || values.isEmpty())
				return List.of();

			return List.copyOf(values);
		}

		@Override
		@NonNull
		public Map<@NonNull String, @NonNull List<@NonNull String>> asMap() {
			return this.headers;
		}
	}

	@ThreadSafe
	private static final class MicrohttpRequestHeaders implements RequestHeaders {
		@NonNull
		private final List<@NonNull Header> headers;
		@Nullable
		private volatile Map<@NonNull String, @NonNull List<@NonNull String>> materializedHeaders;

		private MicrohttpRequestHeaders(@Nullable List<@NonNull Header> headers) {
			this.headers = headers == null ? List.of() : List.copyOf(headers);
		}

		@Override
		@NonNull
		public Optional<@NonNull List<@NonNull String>> get(@NonNull String name) {
			requireNonNull(name);

			List<String> matchingValues = null;

			for (Header header : this.headers) {
				if (header == null || !name.equalsIgnoreCase(trimAggressivelyToEmpty(header.name())))
					continue;

				if (matchingValues == null)
					matchingValues = new ArrayList<>();

				Utilities.addParsedHeaderValues(matchingValues, header.value());
			}

			if (matchingValues == null || matchingValues.isEmpty())
				return Optional.empty();

			return Optional.of(Collections.unmodifiableList(matchingValues));
		}

		@Override
		@NonNull
		public List<@NonNull String> values(@NonNull String name) {
			requireNonNull(name);

			return get(name).orElse(List.of());
		}

		@Override
		@NonNull
		public Map<@NonNull String, @NonNull List<@NonNull String>> asMap() {
			Map<String, List<String>> result = this.materializedHeaders;

			if (result == null) {
				Map<String, List<String>> headers = new LinkedCaseInsensitiveMap<>();

				for (Header header : this.headers) {
					if (header == null)
						continue;

					Utilities.addParsedHeader(headers, header.name(), header.value());
				}

				Utilities.freezeStringValueLists(headers);
				result = Collections.unmodifiableMap(headers);
				this.materializedHeaders = result;
			}

			return result;
		}
	}

	@NotThreadSafe
	private static class MultipleValuesException extends Exception {
		@NonNull
		private final List<?> values;

		private MultipleValuesException(@NonNull String name,
																@NonNull List<?> values) {
			super(format("Expected a single value but found %d values.", values.size()));

			requireNonNull(name);
			requireNonNull(values);

			this.values = Collections.unmodifiableList(new ArrayList<>(values));
		}

		@NonNull
		public List<?> getValues() {
			return this.values;
		}
	}

	/**
	 * Builder used to construct instances of {@link Request} via {@link Request#withRawUrl(HttpMethod, String)}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class RawBuilder {
		private AdmissionFence.@Nullable Admission lifecycleAdmission;
		@NonNull
		private HttpMethod httpMethod;
		@NonNull
		private String rawUrl;
		@Nullable
		private Object id;
		@Nullable
		private IdGenerator<?> idGenerator;
		@Nullable
		private MultipartParser multipartParser;
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> headers;
		@Nullable
		private List<@NonNull Header> microhttpHeaders;
		@Nullable
		private TraceContext traceContext;
		@NonNull
		private Boolean traceContextSpecified = false;
		@Nullable
		private InetSocketAddress remoteAddress;
		private byte @Nullable [] body;
		@Nullable
		private Integer encodedBodySizeInBytes;
		@Nullable
		private Boolean contentTooLarge;

		RawBuilder(@NonNull HttpMethod httpMethod,
												 @NonNull String rawUrl) {
			requireNonNull(httpMethod);
			requireNonNull(rawUrl);

			this.httpMethod = httpMethod;
			this.rawUrl = rawUrl;
		}

		@NonNull
		public RawBuilder httpMethod(@NonNull HttpMethod httpMethod) {
			requireNonNull(httpMethod);
			this.httpMethod = httpMethod;
			return this;
		}

		@NonNull
		public RawBuilder rawUrl(@NonNull String rawUrl) {
			requireNonNull(rawUrl);
			this.rawUrl = rawUrl;
			return this;
		}

		/**
		 * Configures the request identifier.
		 *
		 * @param id request identifier, or {@code null} to generate one when the request is built
		 * @return this builder
		 */
		@NonNull
		public RawBuilder id(@Nullable Object id) {
			this.id = id;
			return this;
		}

		/**
		 * Configures the request identifier generator.
		 *
		 * @param idGenerator identifier generator, or {@code null} to use Soklet's default generator
		 * @return this builder
		 */
		@NonNull
		public RawBuilder idGenerator(@Nullable IdGenerator<?> idGenerator) {
			this.idGenerator = idGenerator;
			return this;
		}

		/**
		 * Configures the multipart request-body parser.
		 *
		 * @param multipartParser multipart parser, or {@code null} to use Soklet's default parser
		 * @return this builder
		 */
		@NonNull
		public RawBuilder multipartParser(@Nullable MultipartParser multipartParser) {
			this.multipartParser = multipartParser;
			return this;
		}

		/**
		 * Replaces the request headers.
		 *
		 * @param headers request headers, or {@code null} or an empty map to configure no headers
		 * @return this builder
		 */
		@NonNull
		public RawBuilder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.headers = headers;
			this.microhttpHeaders = null;
			return this;
		}

		@NonNull
		RawBuilder lifecycleAdmission(AdmissionFence.@Nullable Admission admission) {
			this.lifecycleAdmission = admission;
			return this;
		}

		/**
		 * Configures the request's trace context explicitly.
		 * <p>
		 * Passing {@code null} configures no trace context and disables inference from request headers.
		 *
		 * @param traceContext trace context, or {@code null} to configure none
		 * @return this builder
		 */
		@NonNull
		public RawBuilder traceContext(@Nullable TraceContext traceContext) {
			this.traceContext = traceContext;
			this.traceContextSpecified = true;
			return this;
		}

		@NonNull
		RawBuilder microhttpHeaders(@Nullable List<@NonNull Header> headers) {
			this.headers = null;
			this.microhttpHeaders = headers;
			return this;
		}

		/**
		 * Configures the remote network address associated with the request.
		 *
		 * @param remoteAddress remote address, or {@code null} if it is unavailable
		 * @return this builder
		 */
		@NonNull
		public RawBuilder remoteAddress(@Nullable InetSocketAddress remoteAddress) {
			this.remoteAddress = remoteAddress;
			return this;
		}

		/**
		 * Configures the retained request-body bytes.
		 *
		 * @param body request-body bytes, or {@code null} to configure no retained body
		 * @return this builder
		 */
		@NonNull
		public RawBuilder body(byte @Nullable [] body) {
			this.body = body;
			return this;
		}

		@NonNull
		RawBuilder encodedBodySizeInBytes(@Nullable Integer encodedBodySizeInBytes) {
			this.encodedBodySizeInBytes = encodedBodySizeInBytes;
			return this;
		}

		/**
		 * Configures whether the request body exceeded the permitted size.
		 * <p>
		 * A value of {@code true} discards any retained body bytes.
		 *
		 * @param contentTooLarge whether the body was too large, or {@code null} to use the default of {@code false}
		 * @return this builder
		 */
		@NonNull
		public RawBuilder contentTooLarge(@Nullable Boolean contentTooLarge) {
			this.contentTooLarge = contentTooLarge;
			return this;
		}

		@NonNull
		public Request build() {
			return new Request(this, null);
		}

		@NonNull
		private RequestHeaders requestHeaders() {
			if (this.microhttpHeaders != null)
				return new MicrohttpRequestHeaders(this.microhttpHeaders);

			return new MapRequestHeaders(this.headers);
		}
	}

	/**
	 * Builder used to construct instances of {@link Request} via {@link Request#withPath(HttpMethod, String)}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class PathBuilder {
		private AdmissionFence.@Nullable Admission lifecycleAdmission;
		@Nullable
		private String requestTargetScheme;
		@NonNull
		private HttpMethod httpMethod;
		@NonNull
		private String path;
		@Nullable
		private String rawPath;
		@Nullable
		private String rawQuery;
		private boolean preserveDecodedPath;
		@Nullable
		private Object id;
		@Nullable
		private IdGenerator<?> idGenerator;
		@Nullable
		private MultipartParser multipartParser;
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> queryParameters;
		@Nullable
		private Map<@NonNull String, @NonNull List<@NonNull String>> headers;
		@Nullable
		private TraceContext traceContext;
		@NonNull
		private Boolean traceContextSpecified = false;
		@Nullable
		private InetSocketAddress remoteAddress;
		private byte @Nullable [] body;
		@Nullable
		private Integer encodedBodySizeInBytes;
		@Nullable
		private Boolean contentTooLarge;

		PathBuilder(@NonNull HttpMethod httpMethod,
													@NonNull String path) {
			requireNonNull(httpMethod);
			requireNonNull(path);

			this.httpMethod = httpMethod;
			this.path = path;
		}

		@NonNull
		public PathBuilder httpMethod(@NonNull HttpMethod httpMethod) {
			requireNonNull(httpMethod);
			this.httpMethod = httpMethod;
			return this;
		}

		@NonNull
		public PathBuilder path(@NonNull String path) {
			requireNonNull(path);
			this.path = path;
			return this;
		}

		// Package-private setter for raw value (used by Copier)
		@NonNull
		PathBuilder rawPath(@Nullable String rawPath) {
			this.rawPath = rawPath;
			return this;
		}

		// Package-private setter for raw value (used by Copier)
		@NonNull
		PathBuilder rawQuery(@Nullable String rawQuery) {
			this.rawQuery = rawQuery;
			return this;
		}

		/**
		 * Configures the request identifier.
		 *
		 * @param id request identifier, or {@code null} to generate one when the request is built
		 * @return this builder
		 */
		@NonNull
		public PathBuilder id(@Nullable Object id) {
			this.id = id;
			return this;
		}

		/**
		 * Configures the request identifier generator.
		 *
		 * @param idGenerator identifier generator, or {@code null} to use Soklet's default generator
		 * @return this builder
		 */
		@NonNull
		public PathBuilder idGenerator(@Nullable IdGenerator<?> idGenerator) {
			this.idGenerator = idGenerator;
			return this;
		}

		/**
		 * Configures the multipart request-body parser.
		 *
		 * @param multipartParser multipart parser, or {@code null} to use Soklet's default parser
		 * @return this builder
		 */
		@NonNull
		public PathBuilder multipartParser(@Nullable MultipartParser multipartParser) {
			this.multipartParser = multipartParser;
			return this;
		}

		/**
		 * Replaces the decoded query parameters.
		 *
		 * @param queryParameters decoded query parameters, or {@code null} or an empty map to configure no query parameters
		 * @return this builder
		 */
		@NonNull
		public PathBuilder queryParameters(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> queryParameters) {
			this.queryParameters = queryParameters;
			return this;
		}

		/**
		 * Replaces the request headers.
		 *
		 * @param headers request headers, or {@code null} or an empty map to configure no headers
		 * @return this builder
		 */
		@NonNull
		public PathBuilder headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.headers = headers;
			return this;
		}

		/**
		 * Configures the request's trace context explicitly.
		 * <p>
		 * Passing {@code null} configures no trace context and disables inference from request headers.
		 *
		 * @param traceContext trace context, or {@code null} to configure none
		 * @return this builder
		 */
		@NonNull
		public PathBuilder traceContext(@Nullable TraceContext traceContext) {
			this.traceContext = traceContext;
			this.traceContextSpecified = true;
			return this;
		}

		/**
		 * Configures the remote network address associated with the request.
		 *
		 * @param remoteAddress remote address, or {@code null} if it is unavailable
		 * @return this builder
		 */
		@NonNull
		public PathBuilder remoteAddress(@Nullable InetSocketAddress remoteAddress) {
			this.remoteAddress = remoteAddress;
			return this;
		}

		/**
		 * Configures the retained request-body bytes.
		 *
		 * @param body request-body bytes, or {@code null} to configure no retained body
		 * @return this builder
		 */
		@NonNull
		public PathBuilder body(byte @Nullable [] body) {
			this.body = body;
			return this;
		}

		@NonNull
		PathBuilder encodedBodySizeInBytes(@Nullable Integer encodedBodySizeInBytes) {
			this.encodedBodySizeInBytes = encodedBodySizeInBytes;
			return this;
		}

		/**
		 * Configures whether the request body exceeded the permitted size.
		 * <p>
		 * A value of {@code true} discards any retained body bytes.
		 *
		 * @param contentTooLarge whether the body was too large, or {@code null} to use the default of {@code false}
		 * @return this builder
		 */
		@NonNull
		public PathBuilder contentTooLarge(@Nullable Boolean contentTooLarge) {
			this.contentTooLarge = contentTooLarge;
			return this;
		}

		@NonNull
		public Request build() {
			return new Request(null, this);
		}
	}

	/**
	 * Builder used to copy instances of {@link Request} via {@link Request#copy()}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Copier {
		@NonNull
		private final PathBuilder builder;

		// Track original raw values and modification state
		@Nullable
		private String originalRawPath;
		@Nullable
		private String originalRawQuery;
		@Nullable
		private InetSocketAddress originalRemoteAddress;
		@Nullable
		private TraceContext originalTraceContext;
		@NonNull
		private Boolean queryParametersModified = false;
		@NonNull
		private Boolean headersModified = false;
		@NonNull
		private Boolean traceContextModified = false;

		Copier(@NonNull Request request) {
			requireNonNull(request);

			this.originalRawPath = request.getRawPath();
			this.originalRawQuery = request.rawQuery; // Direct field access
			this.originalRemoteAddress = request.getRemoteAddress().orElse(null);
			this.originalTraceContext = request.getTraceContext().orElse(null);

			this.builder = new PathBuilder(request.getHttpMethod(), request.getPath())
					.id(request.getId())
					.queryParameters(mutableLinkedCopy(request.getQueryParameters()))
					.headers(mutableCaseInsensitiveCopy(request.getHeaders()))
					.body(request.body) // Direct field access to avoid array copy
					.encodedBodySizeInBytes(request.getEncodedBodySizeInBytes())
					.multipartParser(request.getMultipartParser())
					.idGenerator(request.getIdGenerator())
					.contentTooLarge(request.isContentTooLarge())
					.remoteAddress(this.originalRemoteAddress)
					// Preserve original raw values initially
					.rawPath(this.originalRawPath)
					.rawQuery(this.originalRawQuery);
			this.builder.requestTargetScheme = request.requestTargetScheme;
			this.builder.preserveDecodedPath = true;
			this.builder.lifecycleAdmission = request.lifecycleAdmission;
		}

		@NonNull
		Copier lifecycleAdmission(AdmissionFence.@Nullable Admission admission) {
			this.builder.lifecycleAdmission = admission;
			return this;
		}

		@NonNull
		public Copier httpMethod(@NonNull HttpMethod httpMethod) {
			requireNonNull(httpMethod);
			this.builder.httpMethod(httpMethod);
			return this;
		}

		/**
		 * Replaces the copied request's decoded path. A literal {@code ?} is
		 * path data and is encoded as {@code %3F} in the raw path; use
		 * {@link #queryParameters(Map)} to replace query parameters.
		 *
		 * @param path decoded path
		 * @return this copier
		 */
		@NonNull
		public Copier path(@NonNull String path) {
			requireNonNull(path);
			this.builder.path(path);
			// Clear preserved raw path since decoded path changed
			this.builder.rawPath(null);
			return this;
		}

		/**
		 * Replaces the copied request identifier.
		 *
		 * @param id request identifier, or {@code null} to generate a new one when the copy is finished
		 * @return this copier
		 */
		@NonNull
		public Copier id(@Nullable Object id) {
			this.builder.id(id);
			return this;
		}

		/**
		 * Replaces the copied request's decoded query parameters.
		 * <p>
		 * Finishing the copy regenerates its raw query representation from these values.
		 *
		 * @param queryParameters decoded query parameters, or {@code null} or an empty map to clear them
		 * @return this copier
		 */
		@NonNull
		public Copier queryParameters(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> queryParameters) {
			this.builder.queryParameters(queryParameters);
			this.queryParametersModified = true;
			// Clear preserved raw query since decoded query parameters changed
			this.builder.rawQuery(null);
			return this;
		}

		/**
		 * Mutates the copied request's decoded query parameters in place.
		 * <p>
		 * The consumer receives a mutable empty map if no query parameters are currently configured, and may add, replace, remove, or clear entries. Finishing the copy regenerates the raw query representation from the resulting values.
		 *
		 * @param queryParametersConsumer performs mutations on the decoded query parameters
		 * @return this copier
		 */
		@NonNull
		public Copier queryParameters(
				@NonNull Consumer<@NonNull Map<@NonNull String,
						@NonNull List<@NonNull String>>> queryParametersConsumer) {
			requireNonNull(queryParametersConsumer);

			this.builder.queryParameters(Utilities.mutableValueLists(this.builder.queryParameters, false));

			queryParametersConsumer.accept(this.builder.queryParameters);
			this.queryParametersModified = true;
			// Clear preserved raw query since decoded query parameters changed
			this.builder.rawQuery(null);
			return this;
		}

		/**
		 * Replaces the copied request headers.
		 *
		 * @param headers request headers, or {@code null} or an empty map to clear them
		 * @return this copier
		 */
		@NonNull
		public Copier headers(@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
			this.builder.headers(headers);
			this.headersModified = true;
			return this;
		}

		/**
		 * Replaces the copied request's trace context explicitly.
		 * <p>
		 * Passing {@code null} configures no trace context and disables inference from request headers.
		 *
		 * @param traceContext trace context, or {@code null} to configure none
		 * @return this copier
		 */
		@NonNull
		public Copier traceContext(@Nullable TraceContext traceContext) {
			this.builder.traceContext(traceContext);
			this.traceContextModified = true;
			return this;
		}

		/**
		 * Replaces the copied request's remote network address.
		 *
		 * @param remoteAddress remote address, or {@code null} if it is unavailable
		 * @return this copier
		 */
		@NonNull
		public Copier remoteAddress(@Nullable InetSocketAddress remoteAddress) {
			this.builder.remoteAddress(remoteAddress);
			return this;
		}

		/**
		 * Mutates the copied request headers in place.
		 * <p>
		 * The consumer receives a mutable empty map if no headers are currently configured, and may add, replace, remove, or clear entries.
		 *
		 * @param headersConsumer performs mutations on the request headers
		 * @return this copier
		 */
		@NonNull
		public Copier headers(
				@NonNull Consumer<@NonNull Map<@NonNull String,
						@NonNull List<@NonNull String>>> headersConsumer) {
			requireNonNull(headersConsumer);

			this.builder.headers(Utilities.mutableValueLists(this.builder.headers, true));

			headersConsumer.accept(this.builder.headers);
			this.headersModified = true;
			return this;
		}

		/**
		 * Replaces the copied request's retained body bytes.
		 * <p>
		 * Passing {@code null} removes the retained body but preserves the copied request's encoded body size.
		 *
		 * @param body request-body bytes, or {@code null} to configure no retained body
		 * @return this copier
		 */
		@NonNull
		public Copier body(byte @Nullable [] body) {
			this.builder.body(body);
			return this;
		}

		/**
		 * Replaces whether the copied request body exceeded the permitted size.
		 * <p>
		 * A value of {@code true} discards any retained body bytes.
		 *
		 * @param contentTooLarge whether the body was too large, or {@code null} to use the default of {@code false}
		 * @return this copier
		 */
		@NonNull
		public Copier contentTooLarge(@Nullable Boolean contentTooLarge) {
			this.builder.contentTooLarge(contentTooLarge);
			return this;
		}

		@NonNull
		public Request finish() {
			if (this.queryParametersModified) {
				Map<String, List<String>> queryParameters = this.builder.queryParameters;

				if (queryParameters == null || queryParameters.isEmpty()) {
					this.builder.rawQuery(null);
				} else {
					// Request construction retains request-validation exceptions even though
					// the public outbound encoder reports invalid arguments to its callers.
					for (Map.Entry<String, List<String>> entry : queryParameters.entrySet()) {
						Utilities.validateDecodedQueryComponent(entry.getKey());
						for (String value : entry.getValue())
							Utilities.validateDecodedQueryComponent(value);
					}
					this.builder.rawQuery(Utilities.encodeQueryParameters(queryParameters, QueryFormat.RFC_3986_STRICT));
				}
			}

			if (!this.headersModified && !this.traceContextModified)
				this.builder.traceContext(this.originalTraceContext);

			return this.builder.build();
		}

		@NonNull
		private static Map<@NonNull String, @NonNull List<@NonNull String>> mutableLinkedCopy(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> valuesByName) {
			requireNonNull(valuesByName);

			Map<String, List<String>> copy = new LinkedHashMap<>();
			for (Map.Entry<String, List<String>> entry : valuesByName.entrySet())
				copy.put(entry.getKey(), entry.getValue() == null ? new ArrayList<>() : new ArrayList<>(entry.getValue()));

			return copy;
		}

		@NonNull
		private static Map<@NonNull String, @NonNull List<@NonNull String>> mutableCaseInsensitiveCopy(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> valuesByName) {
			requireNonNull(valuesByName);

			Map<String, List<String>> copy = new LinkedCaseInsensitiveMap<>();
			for (Map.Entry<String, List<String>> entry : valuesByName.entrySet())
				copy.put(entry.getKey(), entry.getValue() == null ? new ArrayList<>() : new ArrayList<>(entry.getValue()));

			return copy;
		}
	}
}
