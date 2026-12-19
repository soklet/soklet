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

import com.soklet.exception.IllegalRequestException;
import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import com.soklet.internal.util.HostHeaderValidator;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.ByteArrayOutputStream;
import java.lang.Thread.UncaughtExceptionHandler;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Locale.LanguageRange;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * A non-instantiable collection of utility methods.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class Utilities {
	private static final byte @NonNull [] EMPTY_BYTE_ARRAY;

	@NonNull
	private static final Pattern HEADER_PERCENT_ENCODING_PATTERN;

	static {
		EMPTY_BYTE_ARRAY = new byte[0];

		HEADER_PERCENT_ENCODING_PATTERN = Pattern.compile("%([0-9A-Fa-f]{2})");
	}

	private Utilities() {
		// Non-instantiable
	}

	/**
	 * Provides a virtual thread factory.
	 *
	 * @param threadNamePrefix         thread name prefix for the virtual thread factory builder
	 * @param uncaughtExceptionHandler uncaught exception handler for the virtual thread factory builder
	 * @return a virtual thread factory
	 */
	@NonNull
	static ThreadFactory createVirtualThreadFactory(@NonNull String threadNamePrefix,
			@NonNull UncaughtExceptionHandler uncaughtExceptionHandler) {
		requireNonNull(threadNamePrefix);
		requireNonNull(uncaughtExceptionHandler);

		return Thread.ofVirtual()
				.name(threadNamePrefix, 1L)
				.uncaughtExceptionHandler(uncaughtExceptionHandler)
				.factory();
	}

	/**
	 * Provides a virtual-thread-per-task executor service.
	 *
	 * @param threadNamePrefix         thread name prefix for the virtual thread factory builder
	 * @param uncaughtExceptionHandler uncaught exception handler for the virtual thread factory builder
	 * @return a virtual-thread-per-task executor service
	 */
	@NonNull
	static ExecutorService createVirtualThreadsNewThreadPerTaskExecutor(@NonNull String threadNamePrefix,
			@NonNull UncaughtExceptionHandler uncaughtExceptionHandler) {
		return Executors.newThreadPerTaskExecutor(
				createVirtualThreadFactory(threadNamePrefix, uncaughtExceptionHandler));
	}

	/**
	 * Returns a shared zero-length {@code byte[]} instance.
	 * <p>
	 * Useful as a sentinel when you need a non-{@code null} byte array but have no content.
	 *
	 * @return a zero-length byte array (never {@code null})
	 */
	static byte @NonNull [] emptyByteArray() {
		return EMPTY_BYTE_ARRAY;
	}

	/**
	 * Parses a query string such as {@code "a=1&b=2&c=%20"} into a multimap of names to values.
	 * <p>
	 * Decodes percent-escapes using UTF-8, which is usually what you want (see {@link #extractQueryParametersFromQuery(String, QueryFormat, Charset)} if you need to specify a different charset).
	 * Raw pairs are parsed directly: literal {@code #} and whitespace are data, not URL syntax, and names and values are not trimmed.
	 * <p>
	 * Explicit empty names (e.g. {@code =value}) are retained under {@code ""}; empty separator segments are ignored.
	 * <p>
	 * Multiple occurrences of the same name are collected into an immutable {@link List} in occurrence order, including identical repeated values.
	 *
	 * @param query       a raw query string such as {@code "a=1&b=2&c=%20"}
	 * @param queryFormat how to decode: {@code application/x-www-form-urlencoded} or "strict" RFC 3986
	 * @return a map of parameter names to their ordered values, preserving first-seen name order; empty if none
	 * @throws IllegalRequestException if percent-encoding is malformed, decoded bytes are invalid for UTF-8, or literal text contains unpaired surrogates
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> extractQueryParametersFromQuery(@NonNull String query,
																																																		@NonNull QueryFormat queryFormat) {
		requireNonNull(query);
		requireNonNull(queryFormat);

		return extractQueryParametersFromQuery(query, queryFormat, StandardCharsets.UTF_8);
	}

	/**
	 * Parses a query string such as {@code "a=1&b=2&c=%20"} into a multimap of names to values.
	 * <p>
	 * Decodes percent-escapes using the specified charset.
	 * Raw pairs are parsed directly: literal {@code #} and whitespace are data, not URL syntax, and names and values are not trimmed.
	 * <p>
	 * Explicit empty names (e.g. {@code =value}) are retained under {@code ""}; empty separator segments are ignored.
	 * <p>
	 * Multiple occurrences of the same name are collected into an immutable {@link List} in occurrence order, including identical repeated values.
	 *
	 * @param query       a raw query string such as {@code "a=1&b=2&c=%20"}
	 * @param queryFormat how to decode: {@code application/x-www-form-urlencoded} or "strict" RFC 3986
	 * @param charset     the charset to use when decoding percent-escapes
	 * @return a map of parameter names to their ordered values, preserving first-seen name order; empty if none
	 * @throws IllegalRequestException if percent-encoding is malformed, decoded bytes are invalid for the selected charset, or literal text contains unpaired surrogates
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> extractQueryParametersFromQuery(@NonNull String query,
																																																		@NonNull QueryFormat queryFormat,
																																																		@NonNull Charset charset) {
		requireNonNull(query);
		requireNonNull(queryFormat);
		requireNonNull(charset);

		return extractQueryParametersFromQuery(query, queryFormat, charset, Integer.MAX_VALUE);
	}

	@NonNull
	static Map<@NonNull String, @NonNull List<@NonNull String>> extractQueryParametersFromQuery(
			@NonNull String query, @NonNull QueryFormat queryFormat, @NonNull Charset charset, int maximumPairs) {
		Map<String, List<String>> queryParameters = new LinkedHashMap<>();
		int pairCount = 0;
		for (int start = 0; start < query.length();) {
			int end = query.indexOf('&', start);
			if (end == -1)
				end = query.length();
			String pair = query.substring(start, end);
			start = end + 1;
			if (pair.isEmpty())
				continue;
			if (++pairCount > maximumPairs)
				throw new IllegalRequestException("Too many form parameters.");

			int separator = pair.indexOf('=');
			String rawName = separator == -1 ? pair : pair.substring(0, separator);

			String rawValue = separator == -1 ? "" : pair.substring(separator + 1);
			String name = decodeQueryComponent(rawName, queryFormat, charset);
			String value = decodeQueryComponent(rawValue, queryFormat, charset);
			addStringValue(queryParameters, name, value);
		}

		freezeStringValueLists(queryParameters);
		return Collections.unmodifiableMap(queryParameters);
	}

	@NonNull
	static Map<@NonNull String, @NonNull List<@NonNull String>> extractFormParametersFromBody(
			byte @NonNull [] body, @NonNull Charset charset, int maximumPairs) {
		requireNonNull(body);
		requireNonNull(charset);
		String charsetName = charset.name().toUpperCase(Locale.ROOT);
		boolean stateful = charsetName.contains("2022") || charsetName.startsWith("X-WINDOWS-5022");
		if (stateful)
			for (byte value : body)
				if ((value & 0xff) >= 0x80 || value == 0x1b || value == 0x0e || value == 0x0f)
					throw new IllegalRequestException("Stateful form charset requires percent-encoded non-ASCII and shift bytes.");
		// The wire carrier uses ASCII delimiters independently of the component charset.
		// A non-ASCII-compatible charset must escape every component byte, so raw
		// encoded characters cannot masquerade as '&', '=' or other carrier syntax.
		boolean fullyEncodedComponents = !stateful && (!charset.canEncode()
				|| !Arrays.equals("&=+%AZaz09".getBytes(StandardCharsets.US_ASCII), "&=+%AZaz09".getBytes(charset)));
		Map<String, List<String>> parameters = new LinkedHashMap<>();
		int pairCount = 0;
		for (int start = 0; start < body.length;) {
			int end = start;
			while (end < body.length && body[end] != '&')
				end++;
			if (end == start) {
				start = end + 1;
				continue;
			}
			if (++pairCount > maximumPairs)
				throw new IllegalRequestException("Too many form parameters.");
			int separator = start;
			while (separator < end && body[separator] != '=')
				separator++;
			String name = decodeFormComponent(body, start, separator, charset, fullyEncodedComponents);
			String value = decodeFormComponent(body, separator < end ? separator + 1 : end, end, charset, fullyEncodedComponents);
			addStringValue(parameters, name, value);
			start = end + 1;
		}
		freezeStringValueLists(parameters);
		return Collections.unmodifiableMap(parameters);
	}

	@NonNull
	private static String decodeFormComponent(byte @NonNull [] body, int start, int end, @NonNull Charset charset,
			boolean fullyEncoded) {
		byte[] bytes = Arrays.copyOfRange(body, start, end);
		int length = 0;
		boolean escaped = false;
		for (int index = 0; index < bytes.length; index++) {
			int value = bytes[index] & 0xff;
			if (value == '%') {
				if (index + 2 >= bytes.length)
					throw new IllegalRequestException("Invalid percent-encoding in form component.");
				int high = hex((char) (bytes[index + 1] & 0xff));
				int low = hex((char) (bytes[index + 2] & 0xff));
				if (high < 0 || low < 0)
					throw new IllegalRequestException("Invalid percent-encoding in form component.");
				value = high * 16 + low;
				index += 2;
				escaped = true;
			} else {
				if (fullyEncoded)
					throw new IllegalRequestException("Non-ASCII-compatible form charset requires percent-encoded component bytes.");
				if (value == '+')
					value = ' ';
			}
			bytes[length++] = (byte) value;
		}
		byte[] decodedBytes = length == bytes.length ? bytes : Arrays.copyOf(bytes, length);
		if (!escaped)
			return RequestTextDecoder.decodeBody(decodedBytes, charset);
		try {
			// Literal and escaped bytes may together make one character. Decode once,
			// after processing the complete component, rather than escape run by run.
			return RequestTextDecoder.decode(decodedBytes, charset);
		} catch (CharacterCodingException ignored) {
			throw new IllegalRequestException("Invalid character encoding in form component.");
		}
	}

	@NonNull
	static Optional<@NonNull List<@NonNull String>> extractQueryParameterValuesFromQuery(@NonNull String query,
																																						 @NonNull String name,
																																						 @NonNull QueryFormat queryFormat,
																																						 @NonNull Charset charset) {
		requireNonNull(query);
		requireNonNull(name);
		requireNonNull(queryFormat);
		requireNonNull(charset);

		if (query.isEmpty())
			return Optional.empty();

		String singleValue = null;
		List<String> values = null;
		boolean matched = false;
		int pairStart = 0;

		while (pairStart <= query.length()) {
			int pairEnd = query.indexOf('&', pairStart);
			if (pairEnd == -1)
				pairEnd = query.length();

			if (pairEnd > pairStart) {
				// Search only this pair: valueless pairs must not repeatedly scan
				// the entire remaining query looking for a later '='.
				int separator = query.indexOf('=', pairStart, pairEnd);
				if (separator == -1)
					separator = pairEnd;

				String rawName = query.substring(pairStart, separator);

				String decodedName = decodeQueryComponent(rawName, queryFormat, charset);

				if (decodedName.equals(name)) {
					String rawValue = separator < pairEnd ? query.substring(separator + 1, pairEnd) : "";

					String value = decodeQueryComponent(rawValue, queryFormat, charset);

					if (!matched) {
						singleValue = value;
						matched = true;
					} else {
						if (values == null) {
							values = new ArrayList<>();
							values.add(singleValue);
						}

						values.add(value);
					}
				}
			}

			if (pairEnd == query.length())
				break;

			pairStart = pairEnd + 1;
		}

		if (!matched)
			return Optional.empty();

		if (values == null)
			return Optional.of(List.of(singleValue));

		return Optional.of(Collections.unmodifiableList(values));
	}

	/**
	 * Parses query strings from relative or absolute URLs such as {@code "/example?a=a=1&b=2&c=%20"} or {@code "https://www.soklet.com/example?a=1&b=2&c=%20"} into a multimap of names to values.
	 * <p>
	 * Decodes percent-escapes using UTF-8, which is usually what you want (see {@link #extractQueryParametersFromUrl(String, QueryFormat, Charset)} if you need to specify a different charset).
	 * <p>
	 * Explicit empty names (e.g. {@code =value}) are retained under {@code ""}; empty separator segments are ignored.
	 * <p>
	 * Multiple occurrences of the same name are collected into an immutable {@link List} in occurrence order, including identical repeated values.
	 *
	 * @param url         a relative or absolute URL/URI string
	 * @param queryFormat how to decode: {@code application/x-www-form-urlencoded} or "strict" RFC 3986
	 * @return a map of parameter names to their ordered values, preserving first-seen name order; empty if none
	 * @throws IllegalRequestException if percent-encoding is malformed, decoded bytes are invalid for UTF-8, or literal text contains unpaired surrogates
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> extractQueryParametersFromUrl(@NonNull String url,
																																																	@NonNull QueryFormat queryFormat) {
		requireNonNull(url);
		requireNonNull(queryFormat);

		return extractQueryParametersFromUrl(url, queryFormat, StandardCharsets.UTF_8);
	}

	/**
	 * Parses query strings from relative or absolute URLs such as {@code "/example?a=a=1&b=2&c=%20"} or {@code "https://www.soklet.com/example?a=1&b=2&c=%20"} into a multimap of names to values.
	 * <p>
	 * Decodes percent-escapes using the specified charset.
	 * <p>
	 * Explicit empty names (e.g. {@code =value}) are retained under {@code ""}; empty separator segments are ignored.
	 * <p>
	 * Multiple occurrences of the same name are collected into an immutable {@link List} in occurrence order, including identical repeated values.
	 *
	 * @param url         a relative or absolute URL/URI string
	 * @param queryFormat how to decode: {@code application/x-www-form-urlencoded} or "strict" RFC 3986
	 * @param charset     the charset to use when decoding percent-escapes
	 * @return a map of parameter names to their ordered values, preserving first-seen name order; empty if none
	 * @throws IllegalRequestException if percent-encoding is malformed, decoded bytes are invalid for the selected charset, or literal text contains unpaired surrogates
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> extractQueryParametersFromUrl(@NonNull String url,
																																																	@NonNull QueryFormat queryFormat,
																																																	@NonNull Charset charset) {
		requireNonNull(url);
		requireNonNull(queryFormat);
		requireNonNull(charset);

		String query = extractRawQueryFromUrlStrict(url).orElse(null);

		if (query == null)
			return Map.of();

		return extractQueryParametersFromQuery(query, queryFormat, charset);
	}

	/**
	 * Decodes a single key or value using the given mode and charset.
	 */
	@NonNull
	private static String decodeQueryComponent(@NonNull String string,
																						 @NonNull QueryFormat queryFormat,
																						 @NonNull Charset charset) {
		requireNonNull(string);
		requireNonNull(queryFormat);
		requireNonNull(charset);

		if (string.isEmpty())
			return "";

		// Step 1: in form mode, '+' means space
		String prepped = (queryFormat == QueryFormat.X_WWW_FORM_URLENCODED) ? string.replace('+', ' ') : string;
		// Step 2: percent-decode bytes, then interpret bytes with the provided charset
		return percentDecode(prepped, charset);
	}

	/**
	 * Percent-decodes a string into bytes, then constructs a String using the provided charset.
	 * One pass only: invalid %xy sequences trigger an exception.
	 */
	@NonNull
	private static String percentDecode(@NonNull String s, @NonNull Charset charset) {
		return percentDecode(s, charset, true);
	}

	@NonNull
	private static String percentDecode(@NonNull String s, @NonNull Charset charset, boolean decodedValueRequired) {
		requireNonNull(s);
		requireNonNull(charset);

		if (s.isEmpty())
			return "";

		// Without escapes, decoding only checks surrogate pairing and copies the input.
		if (s.indexOf('%') < 0 && !containsUnpairedSurrogate(s))
			return decodedValueRequired ? s : "";

		StringBuilder sb = decodedValueRequired ? new StringBuilder(s.length()) : null;
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();

		for (int i = 0; i < s.length(); ) {
			char c = s.charAt(i);

			if (c == '%') {
				// Consume one or more consecutive %xx triplets into bytes
				bytes.reset();
				int j = i;

				while (j < s.length() && s.charAt(j) == '%') {
					if (j + 2 >= s.length())
						throw new IllegalRequestException("Invalid percent-encoding in URL component");

					int hi = hex(s.charAt(j + 1));
					int lo = hex(s.charAt(j + 2));
					if (hi < 0 || lo < 0)
						throw new IllegalRequestException("Invalid percent-encoding in URL component");

					bytes.write((hi << 4) | lo);
					j += 3;
				}

				try {
					String decoded = RequestTextDecoder.decode(bytes.toByteArray(), charset);
					if (sb != null)
						sb.append(decoded);
				} catch (CharacterCodingException ignored) {
					throw new IllegalRequestException("Invalid character encoding in URL component.");
				}
				i = j;
				continue;
			}

			if (Character.isSurrogate(c)) {
				if (!Character.isHighSurrogate(c) || i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1)))
					throw new IllegalRequestException("Invalid Unicode in URL component.");
				if (sb != null)
					sb.append(c).append(s.charAt(i + 1));
				i += 2;
				continue;
			}
			if (sb != null)
				sb.append(c);
			i++;
		}

		return sb == null ? "" : sb.toString();
	}

	static void validatePercentEncodingInUrlComponent(@NonNull String urlComponent) {
		// Validate all values before a lazy accessor can select just one parameter.
		percentDecode(urlComponent, StandardCharsets.UTF_8, false);
	}

	private static int hex(char c) {
		if (c >= '0' && c <= '9') return c - '0';
		if (c >= 'A' && c <= 'F') return c - 'A' + 10;
		if (c >= 'a' && c <= 'f') return c - 'a' + 10;
		return -1;
	}

	static boolean containsUnpairedSurrogate(@NonNull String value) {
		requireNonNull(value);
		for (int index = 0; index < value.length(); index++) {
			char character = value.charAt(index);
			if (Character.isHighSurrogate(character) && index + 1 < value.length()
					&& Character.isLowSurrogate(value.charAt(index + 1)))
				index++;
			else if (Character.isSurrogate(character))
				return true;
		}
		return false;
	}

	static void validateDecodedQueryComponent(@NonNull String value) {
		if (containsUnpairedSurrogate(value))
			throw new IllegalRequestException("Invalid Unicode in query parameter.");
	}

	/**
	 * Parses {@code Cookie} request headers into a map of cookie names to values.
	 * <p>
	 * Header name matching is case-insensitive ({@code "Cookie"} vs {@code "cookie"}), but <em>cookie names are case-sensitive</em>.
	 * Values are parsed per the following liberal rules:
	 * <ul>
	 *   <li>Components are split on {@code ';'} unless inside a quoted string.</li>
	 *   <li>Quoted values have surrounding quotes removed and common backslash escapes unescaped.</li>
	 *   <li>Percent-escapes are decoded strictly as UTF-8. {@code '+'} is <strong>not</strong> treated specially; malformed percent-escapes are preserved as literal text.</li>
	 * </ul>
	 * Multiple occurrences of the same cookie name are collected into an immutable {@link List} in occurrence order, including identical repeated values.
	 *
	 * @param headers request headers as a multimap of header name to values (must be non-{@code null})
	 * @return a map of cookie name to ordered values; empty if no valid cookies are present
	 * @throws IllegalRequestException if a cookie value contains invalid UTF-8 bytes or unpaired surrogates
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> extractCookiesFromHeaders(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		return extractCookiesFromHeaders(headers, null);
	}

	@NonNull
	static Map<@NonNull String, @NonNull List<@NonNull String>> extractCookiesFromHeaders(
			@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers, @Nullable String selectedName) {
		requireNonNull(headers);

		// Cookie *names* must be case-sensitive; keep LinkedHashMap (NOT case-insensitive)
		Map<String, List<String>> cookies = new LinkedHashMap<>();

		for (Entry<String, List<String>> entry : headers.entrySet()) {
			String headerName = entry.getKey();
			if (headerName == null || !"cookie".equalsIgnoreCase(headerName.trim()))
				continue;

			List<String> values = entry.getValue();
			if (values == null) continue;

			for (String headerValue : values) {
				headerValue = trimAggressivelyToNull(headerValue);
				if (headerValue == null) continue;

				// Split on ';' only when NOT inside a quoted string
				List<String> cookieComponents = splitCookieHeaderRespectingQuotes(headerValue);

				for (String cookieComponent : cookieComponents) {
					cookieComponent = trimAggressivelyToNull(cookieComponent);
					if (cookieComponent == null) continue;

					String[] cookiePair = cookieComponent.split("=", 2);
					String rawName = trimAggressivelyToNull(cookiePair[0]);
					String rawValue = (cookiePair.length == 2 ? trimAggressivelyToEmpty(cookiePair[1]) : null);

					if (rawName == null || (selectedName != null && !selectedName.equals(rawName))) continue;

					// DO NOT decode the name; cookie names are case-sensitive and rarely encoded
					String cookieName = rawName;

					String cookieValue = null;
					if (rawValue != null) {
						// If it's quoted, unquote+unescape first, then percent-decode (still no '+' -> space)
						String unquoted = unquoteDoubleQuotedValueIfNeeded(rawValue);
						cookieValue = percentDecodeCookieValue(unquoted);
					}

					cookies.putIfAbsent(cookieName, List.of());
					if (cookieValue != null)
						addStringValue(cookies, cookieName, cookieValue);
				}
			}
		}

		freezeStringValueLists(cookies);
		return Collections.unmodifiableMap(cookies);
	}

	/**
	 * Percent-decodes %HH to bytes->UTF-8. Does NOT treat '+' specially, and
	 * preserves literal percent signs that are not followed by two hex digits.
	 */
	@NonNull
	private static String percentDecodeCookieValue(@NonNull String cookieValue) {
		requireNonNull(cookieValue);

		if (cookieValue.indexOf('%') < 0 && !containsUnpairedSurrogate(cookieValue))
			return cookieValue;

		ByteArrayOutputStream out = new ByteArrayOutputStream(cookieValue.length());

		for (int i = 0; i < cookieValue.length(); ) {
			char c = cookieValue.charAt(i);
			if (c == '%' && i + 2 < cookieValue.length()) {
				int hi = Character.digit(cookieValue.charAt(i + 1), 16);
				int lo = Character.digit(cookieValue.charAt(i + 2), 16);
				if (hi >= 0 && lo >= 0) {
					out.write((hi << 4) + lo);
					i += 3;
					continue;
				}
			}

			String rawCharacter;

			if (Character.isHighSurrogate(c) && i + 1 < cookieValue.length() && Character.isLowSurrogate(cookieValue.charAt(i + 1))) {
				rawCharacter = cookieValue.substring(i, i + 2);
				i += 2;
			} else {
				if (Character.isSurrogate(c))
					throw new IllegalRequestException("Invalid Unicode in cookie value.");
				rawCharacter = Character.toString(c);
				i++;
			}

			byte[] encoded = rawCharacter.getBytes(StandardCharsets.UTF_8);
			out.write(encoded, 0, encoded.length);
		}

		try {
			return RequestTextDecoder.decode(out.toByteArray(), StandardCharsets.UTF_8);
		} catch (CharacterCodingException ignored) {
			throw new IllegalRequestException("Invalid character encoding in cookie value.");
		}
	}

	/**
	 * Splits a Cookie header string into components on ';' but ONLY when not inside a quoted value.
	 * Supports backslash-escaped quotes within quoted strings.
	 */
	private static @NonNull List<@NonNull String> splitCookieHeaderRespectingQuotes(@NonNull String headerValue) {
		List<@NonNull String> parts = new ArrayList<>();
		StringBuilder current = new StringBuilder(headerValue.length());
		boolean inQuotes = false;
		boolean escape = false;
		boolean seenEquals = false;
		boolean valueStarted = false;

		for (int i = 0; i < headerValue.length(); i++) {
			char c = headerValue.charAt(i);
			if (inQuotes && escape) {
				escape = false;
			} else if (inQuotes && c == '\\') {
				escape = true;
			} else if (c == '"' && inQuotes) {
				if (!isCookieValueTerminator(headerValue, i + 1) && current.indexOf(";") >= 0) {
					// A quote followed by more value text cannot close this quoted
					// value. Recover prior delimiters, then let it open the later
					// cookie's value (for example, bad="oops; session=x; pref="ok").
					String[] recovered = current.toString().split(";", -1);
					for (int part = 0; part < recovered.length - 1; part++)
						parts.add(recovered[part]);
					current.setLength(0);
					current.append(recovered[recovered.length - 1]);
					int equals = current.indexOf("=");
					seenEquals = equals >= 0;
					valueStarted = seenEquals && !current.substring(equals + 1).isBlank();
					inQuotes = seenEquals && !valueStarted;
				} else {
					inQuotes = false;
				}
			} else if (c == '"' && seenEquals && !valueStarted) {
				inQuotes = true;
			} else if (c == ';' && !inQuotes) {
				parts.add(current.toString());
				current.setLength(0);
				seenEquals = false;
				valueStarted = false;
				continue;
			}
			if (seenEquals && !Character.isWhitespace(c))
				valueStarted = true;
			if (c == '=' && !seenEquals)
				seenEquals = true;
			current.append(c);
		}

		// An unterminated quote is malformed; recover later cookies at their delimiters.
		if (inQuotes)
			Collections.addAll(parts, current.toString().split(";", -1));
		else if (current.length() > 0)
			parts.add(current.toString());
		return parts;
	}

	private static boolean isCookieValueTerminator(@NonNull String headerValue, int offset) {
		while (offset < headerValue.length() && Character.isWhitespace(headerValue.charAt(offset)))
			offset++;
		return offset == headerValue.length() || headerValue.charAt(offset) == ';';
	}

	/**
	 * If the value is a quoted-string, remove surrounding quotes and unescape quoted pairs.
	 * Otherwise returns the input as-is.
	 */
	@NonNull
	private static String unquoteDoubleQuotedValueIfNeeded(@NonNull String rawValue) {
		requireNonNull(rawValue);

		if (rawValue.length() >= 2 && rawValue.charAt(0) == '"' && rawValue.charAt(rawValue.length() - 1) == '"') {
			// Strip the surrounding quotes
			String inner = rawValue.substring(1, rawValue.length() - 1);

			// Unescape \" \\ and \; (common patterns seen in the wild)
			// Order matters: unescape backslash-escape sequences, then leave other chars intact.
			StringBuilder sb = new StringBuilder(inner.length());
			boolean escape = false;

			for (int i = 0; i < inner.length(); i++) {
				char c = inner.charAt(i);
				if (escape) {
					// Keep the escaped character literally (liberal in what we accept).
					sb.append(c);

					escape = false;
				} else if (c == '\\') {
					escape = true;
				} else {
					sb.append(c);
				}
			}

			// If string ended with a dangling backslash, keep it literally
			if (escape)
				sb.append('\\');

			return sb.toString();
		}

		return rawValue;
	}

	/**
	 * Normalizes a URL or path into a canonical request path and optionally performs percent-decoding on the path.
	 * <p>
	 * For example, {@code "https://www.soklet.com/ab%20c?one=two"} would be normalized to {@code "/ab c"}.
	 * <p>
	 * The {@code OPTIONS *} special case returns {@code "*"}.
	 * A leading {@code /} always denotes a path, including {@code //x/admin}; it is never interpreted as a URI authority.
	 * When decoding is disabled, repeated and trailing slashes in that raw path are preserved.
	 * <p>
	 * Behavior:
	 * <ul>
	 *   <li>If input starts with {@code http://} or {@code https://}, the path portion is extracted.</li>
	 *   <li>Ensures the result begins with {@code '/'}.</li>
	 *   <li>Removes any trailing {@code '/'} (except for the root path {@code '/'}).</li>
	 *   <li>Safely normalizes path traversals, e.g. path {@code '/a/../b'} would be normalized to {@code '/b'}</li>
	 *   <li>Strips any query string.</li>
	 *   <li>Applies aggressive trimming of Unicode whitespace.</li>
	 *   <li>Rejects malformed percent-encoding when decoding is enabled.</li>
	 * </ul>
	 *
	 * @param url             a URL or path to normalize
	 * @param performDecoding {@code true} if decoding should be performed on the path (e.g. replace {@code %20} with a space character), {@code false} otherwise
	 * @return the normalized path, {@code "/"} for empty input
	 */
	@NonNull
	public static String extractPathFromUrl(@NonNull String url,
																					@NonNull Boolean performDecoding) {
		requireNonNull(url);

		url = trimAggressivelyToEmpty(url);

		// Special case for OPTIONS * requests
		if (url.equals("*"))
			return "*";
		int queryStart = url.indexOf('?');
		int fragmentStart = url.indexOf('#');
		int pathEnd = queryStart < 0 ? url.length() : queryStart;
		if (fragmentStart >= 0)
			pathEnd = Math.min(pathEnd, fragmentStart);
		url = url.substring(0, pathEnd);

		// An origin-form target is already its raw path: parseUrl keeps every leading slash in the
		// URI path, and when URI rejects the target, the fallback below uses it unchanged too.
		if (url.startsWith("/"))
			return performDecoding ? decodeAndNormalizePath(url) : url;

		// Parse with java.net.URI to isolate raw path; then percent-decode only the path
		try {
			URI uri = parseUrl(url);

			String rawPath = uri.getRawPath(); // null => "/"

			if (rawPath == null || rawPath.isEmpty())
				rawPath = "/";

			if (!performDecoding)
				return rawPath;

			return decodeAndNormalizePath(rawPath);
		} catch (URISyntaxException e) {
			// If it's not an absolute URL, treat the whole string as a path and percent-decode
			String path = url;
			int q = path.indexOf('?');

			if (q != -1)
				path = path.substring(0, q);

			if (path.isEmpty())
				path = "/";

			if (!performDecoding)
				return path;

			return decodeAndNormalizePath(path);
		}
	}

	@NonNull
	private static URI parseUrl(@NonNull String url) throws URISyntaxException {
		requireNonNull(url);

		// An HTTP origin-form target may start with multiple slashes. Supply an authority
		// so URI keeps all of those components in the path instead of consuming the first as a host.
		return new URI(url.startsWith("/") ? "http://soklet.invalid" + url : url);
	}

	@NonNull
	private static String decodeAndNormalizePath(@NonNull String rawPath) {
		String decodedPath = percentDecode(rawPath, StandardCharsets.UTF_8);

		// Sanitize path traversal (e.g. /a/../b -> /b)
		decodedPath = removeDotSegments(decodedPath);

		// Normalize trailing slashes like normalizedPathForUrl currently does
		if (!decodedPath.startsWith("/"))
			decodedPath = "/" + decodedPath;

		if (!"/".equals(decodedPath))
			while (decodedPath.endsWith("/"))
				decodedPath = decodedPath.substring(0, decodedPath.length() - 1);

		return decodedPath;
	}

	/**
	 * Extracts the raw (un-decoded) query component from a URL.
	 * <p>
	 * For example, {@code "/path?a=b&c=d%20e"} yields {@code "a=b&c=d%20e"},
	 * and {@code "/path?"} yields a present empty string.
	 *
	 * @param url a raw URL or path
	 * @return the raw query component, or {@link Optional#empty()} if none
	 */
	@NonNull
	public static Optional<@NonNull String> extractRawQueryFromUrl(@NonNull String url) {
		requireNonNull(url);

		url = trimAggressivelyToEmpty(url);

		if ("*".equals(url))
			return Optional.empty();

		int q = url.indexOf('?');
		int fragment = url.indexOf('#');
		if (q < 0 || (fragment >= 0 && fragment < q))
			return Optional.empty();
		return Optional.of(url.substring(q + 1, fragment < 0 ? url.length() : fragment));
	}

	@NonNull
	static Optional<@NonNull String> extractRawQueryFromUrlStrict(@NonNull String url) {
		requireNonNull(url);

		url = trimAggressivelyToEmpty(url);

		if ("*".equals(url))
			return Optional.empty();

		// URI rejects browser-emitted query characters such as '|', '{', and '\\'.
		// Isolate the query first, retaining strict percent syntax and wire-text checks.
		int q = url.indexOf('?');
		int fragment = url.indexOf('#');
		int prefixEnd = q < 0 ? url.length() : q;
		if (fragment >= 0)
			prefixEnd = Math.min(prefixEnd, fragment);
		if (!url.startsWith("/")) {
			try {
				parseUrl(url.substring(0, prefixEnd));
			} catch (URISyntaxException ignored) {
				throw new IllegalRequestException("Invalid request URL.");
			}
		}
		String query = extractRawQueryFromUrl(url).orElse(null);
		if (query == null)
			return Optional.empty();
		for (int i = 0; i < query.length(); i++) {
			char character = query.charAt(i);
			if (character <= ' ' || character == 0x7f || character == '"' || character == '<' || character == '>')
				throw new IllegalRequestException("Invalid request URL.");
			if (character == '%') {
				if (i + 2 >= query.length() || hex(query.charAt(i + 1)) < 0 || hex(query.charAt(i + 2)) < 0)
					throw new IllegalRequestException("Invalid request URL.");
				i += 2;
			}
		}
		return Optional.of(query);
	}

	/**
	 * Encodes decoded query parameters into a raw query string.
	 * <p>
	 * For example, given {@code {a=[b], c=[d e]}} and {@link QueryFormat#RFC_3986_STRICT},
	 * returns {@code "a=b&c=d%20e"}.
	 *
	 * @param queryParameters the decoded query parameters
	 * @param queryFormat     the encoding strategy
	 * @return the encoded query string, or the empty string if no parameters
	 * @throws IllegalArgumentException if a parameter name or value contains an unpaired surrogate
	 */
	@NonNull
	public static String encodeQueryParameters(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> queryParameters,
																						 @NonNull QueryFormat queryFormat) {
		requireNonNull(queryParameters);
		requireNonNull(queryFormat);

		if (queryParameters.isEmpty())
			return "";

		StringBuilder sb = new StringBuilder();
		boolean first = true;

		for (Entry<String, List<String>> entry : queryParameters.entrySet()) {
			String encodedName = encodeQueryComponent(entry.getKey(), queryFormat);

			for (String value : entry.getValue()) {
				if (!first)
					sb.append('&');

				sb.append(encodedName);
				sb.append('=');
				sb.append(encodeQueryComponent(value, queryFormat));

				first = false;
			}
		}

		return sb.toString();
	}

	@NonNull
	static String encodeQueryComponent(@NonNull String queryComponent,
																		 @NonNull QueryFormat queryFormat) {
		requireNonNull(queryComponent);
		requireNonNull(queryFormat);
		if (containsUnpairedSurrogate(queryComponent))
			throw new IllegalArgumentException("Invalid Unicode in query parameter.");

		String encoded = URLEncoder.encode(queryComponent, StandardCharsets.UTF_8);

		if (queryFormat == QueryFormat.RFC_3986_STRICT)
			encoded = encoded.replace("+", "%20");

		return encoded;
	}

	@NonNull
	static String encodePath(@NonNull String path) {
		requireNonNull(path);

		if ("*".equals(path))
			return path;

		// Encode each path segment individually, preserving '/' separators.
		// RFC 3986 is used for path encoding (spaces as %20, not +).
		return Arrays.stream(path.split("/", -1))
				.map(segment -> URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20"))
				.collect(Collectors.joining("/"));
	}

	/**
	 * Parses an {@code Accept-Language} header value into a best-effort ordered list of {@link Locale}s.
	 * <p>
	 * Quality weights are honored by {@link Locale.LanguageRange#parse(String)}; results are then converted to
	 * {@link Locale} instances that represent the client-supplied language tags. Wildcard ranges are ignored unless
	 * they include a language component (e.g. {@code en-*} becomes {@code en}). On parse failure, an empty list is
	 * returned. Empty comma-separated members are ignored. Inputs exceeding 4,096 characters or
	 * 32 comma-separated members (including empty members) return an empty list, bounding parsing work
	 * for untrusted values.
	 *
	 * @param acceptLanguageHeaderValue the raw header value (must be non-{@code null})
	 * @return locales in descending preference order; empty if none could be resolved
	 */
	@NonNull
	public static List<@NonNull Locale> extractLocalesFromAcceptLanguageHeaderValue(@NonNull String acceptLanguageHeaderValue) {
		requireNonNull(acceptLanguageHeaderValue);

		return localesForLanguageRanges(extractLanguageRanges(List.of(acceptLanguageHeaderValue)));
	}

	@NonNull
	static List<@NonNull Locale> localesForLanguageRanges(@NonNull List<@NonNull LanguageRange> languageRanges) {
		List<Locale> locales = new ArrayList<>(languageRanges.size());

		for (LanguageRange languageRange : languageRanges) {
			if (!(languageRange.getWeight() > 0.0))
				continue;

			String range = languageRange.getRange();
			String languageTag = range;

			if (range.indexOf('*') != -1) {
				int wildcardIndex = range.indexOf('*');

				if (wildcardIndex == 0)
					continue;

				int languageEndIndex = range.indexOf('-');

				if (languageEndIndex == -1 || languageEndIndex > wildcardIndex)
					languageEndIndex = wildcardIndex;

				languageTag = range.substring(0, languageEndIndex);
			}

			if (languageTag.isBlank())
				continue;

			Locale locale = Locale.forLanguageTag(languageTag);

			if (!locale.getLanguage().isBlank() && !locales.contains(locale))
				locales.add(locale);
		}

		return Collections.unmodifiableList(locales);
	}

	@NonNull
	static List<@NonNull LanguageRange> extractLanguageRanges(@NonNull Collection<@NonNull String> values) {
		return extractLanguageRanges(values, 4_096, 32);
	}

	// Count physical field boundaries as commas, even for empty fields. HTTP
	// bounds raw members, while MCP applies its range bound after JDK expansion.
	@NonNull
	static List<@NonNull LanguageRange> extractLanguageRanges(@NonNull Collection<@NonNull String> values,
			int maximumCodeUnits, int maximumMembers) {
		StringBuilder normalized = new StringBuilder();
		int members = 0;
		long rawLength = 0;
		for (String value : values) {
			if (value == null)
				continue;
			rawLength += value.length() + (members == 0 ? 0L : 1L);
			if (rawLength > maximumCodeUnits)
				return List.of();

			int start = 0;
			for (int index = 0; index <= value.length(); index++) {
				if (index < value.length() && value.charAt(index) != ',')
					continue;
				if (++members > maximumMembers)
					return List.of();
				String member = trimHeaderWhitespace(value.substring(start, index));
				start = index + 1;
				if (member.isEmpty())
					continue;
				int separator = member.indexOf(';');
				String range = separator < 0 ? member : trimHeaderWhitespace(member.substring(0, separator));
				// LanguageRange.parse silently removes embedded spaces and accepts a
				// header-name prefix. Let it validate subtag structure only.
				if (range.isEmpty())
					return List.of();
				for (int i = 0; i < range.length(); ++i) {
					char ch = range.charAt(i);
					if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
							|| (ch >= '0' && ch <= '9') || ch == '-' || ch == '*'))
						return List.of();
				}
				if (!normalized.isEmpty())
					normalized.append(',');
				normalized.append(range);
				if (separator >= 0) {
					String weight = trimHeaderWhitespace(member.substring(separator + 1));
					if (!validLanguageWeight(weight))
						return List.of();
					normalized.append(';').append(weight);
				}
			}
		}
		try {
			return normalized.isEmpty() ? List.of() : List.copyOf(LanguageRange.parse(normalized.toString()));
		} catch (IllegalArgumentException ignored) {
			return List.of();
		}
	}

	// The JDK accepts Java floating-point literals here. HTTP weights have at
	// most three fractional digits, all zero for a weight of one.
	private static boolean validLanguageWeight(@NonNull String weight) {
		if (weight.length() < 3 || weight.length() > 7
				|| (weight.charAt(0) != 'q' && weight.charAt(0) != 'Q') || weight.charAt(1) != '=')
			return false;
		char whole = weight.charAt(2);
		if ((whole != '0' && whole != '1') || (weight.length() > 3 && weight.charAt(3) != '.'))
			return false;
		for (int index = 4; index < weight.length(); ++index) {
			char digit = weight.charAt(index);
			if (digit < '0' || digit > '9' || (whole == '1' && digit != '0'))
				return false;
		}
		return true;
	}

	/**
	 * Parses an {@code Accept} header value into a best-effort ordered list of {@link MediaRange}s.
	 * <p>
	 * Media ranges are ordered by descending {@code q} weight, then by descending specificity:
	 * a concrete {@code type/subtype} outranks {@code type/*}, which outranks {@code *}{@code /*};
	 * within the same wildcard specificity, ranges with more media-type parameters outrank ranges with fewer.
	 * When both are equal, original header order is preserved (the sort is stable). See
	 * <a href="https://www.rfc-editor.org/rfc/rfc9110.html#section-12.5.1">RFC 9110, Section 12.5.1</a>.
	 * Malformed media ranges are skipped.
	 *
	 * @param acceptHeaderValue the raw header value (must be non-{@code null})
	 * @return media ranges in descending preference order; empty if none could be resolved
	 */
	@NonNull
	public static List<@NonNull MediaRange> extractMediaRangesFromAcceptHeaderValue(@NonNull String acceptHeaderValue) {
		requireNonNull(acceptHeaderValue);

		List<MediaRange> mediaRanges = new ArrayList<>(4);

		for (String fragment : splitCommaAware(acceptHeaderValue)) {
			MediaRange mediaRange = MediaRange.fromHeaderRepresentation(fragment).orElse(null);

			if (mediaRange != null)
				mediaRanges.add(mediaRange);
		}

		// Stable sort: q weight descending, then specificity descending; original order breaks ties
		mediaRanges.sort(Comparator
				.comparing(MediaRange::getQuality, Comparator.reverseOrder())
				.thenComparing(Utilities::mediaRangeWildcardSpecificity, Comparator.reverseOrder())
				.thenComparing(Utilities::mediaRangeParameterSpecificity, Comparator.reverseOrder()));

		return Collections.unmodifiableList(mediaRanges);
	}

	@NonNull
	private static Integer mediaRangeWildcardSpecificity(@NonNull MediaRange mediaRange) {
		requireNonNull(mediaRange);

		if (mediaRange.isWildcardType())
			return 0;

		if (mediaRange.isWildcardSubtype())
			return 1;

		return 2;
	}

	@NonNull
	private static Integer mediaRangeParameterSpecificity(@NonNull MediaRange mediaRange) {
		requireNonNull(mediaRange);
		return mediaRange.getParameters().size();
	}

	@Nullable
	private static String firstHeaderValue(@Nullable List<@NonNull String> headerValues) {
		if (headerValues == null || headerValues.isEmpty())
			return null;

		for (String value : headerValues) {
			String trimmed = trimAggressivelyToNull(value);
			if (trimmed == null)
				continue;

			for (String part : splitCommaAware(trimmed)) {
				String candidate = trimAggressivelyToNull(part);
				if (candidate != null)
					return candidate;
			}
		}

		return null;
	}

	static void addVaryHeader(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers, @NonNull String fieldName) {
		List<String> values = headers.getOrDefault("Vary", List.of());
		for (String value : values) {
			for (String token : value.split(",", -1)) {
				String trimmed = trimHeaderWhitespace(token);
				if (trimmed.equals("*") || trimmed.equalsIgnoreCase(fieldName))
					return;
			}
		}
		List<String> updated = new ArrayList<>(values);
		updated.add(fieldName);
		headers.put("Vary", List.copyOf(updated));
	}

	/**
	 * Best-effort attempt to determine a client's effective origin by examining request headers.
	 * <p>
	 * An effective origin in this context is defined as {@code <scheme>://host<:optional port>}, but no path or query components.
	 * <p>
	 * Soklet is generally the "last hop" behind a load balancer/reverse proxy but may also be accessed directly by clients.
	 * <p>
	 * Normally a load balancer/reverse proxy/other upstream proxies will provide information about the true source of the
	 * request through headers like the following:
	 * <ul>
	 *   <li>{@code Host}</li>
	 *   <li>{@code Forwarded}</li>
	 *   <li>{@code Origin}</li>
	 *   <li>{@code X-Forwarded-Proto}</li>
	 *   <li>{@code X-Forwarded-Protocol}</li>
	 *   <li>{@code X-Url-Scheme}</li>
	 *   <li>{@code Front-End-Https}</li>
	 *   <li>{@code X-Forwarded-Ssl}</li>
	 *   <li>{@code X-Forwarded-Host}</li>
	 *   <li>{@code X-Forwarded-Port}</li>
	 * </ul>
	 * <p>
	 * This method may take these and other headers into account when determining an effective origin.
	 * <p>
	 * For example, the following would be legal effective origins returned from this method:
	 * <ul>
	 *   <li>{@code https://www.soklet.com}</li>
	 *   <li>{@code http://www.fake.com:1234}</li>
	 * </ul>
	 * <p>
	 * The following would NOT be legal effective origins:
	 * <ul>
	 *   <li>{@code www.soklet.com} (missing protocol) </li>
	 *   <li>{@code https://www.soklet.com/} (trailing slash)</li>
	 *   <li>{@code https://www.soklet.com/test} (trailing slash, path)</li>
	 *   <li>{@code https://www.soklet.com/test?abc=1234} (trailing slash, path, query)</li>
	 * </ul>
	 * <p>
	 * {@code Origin} is treated as a fallback signal only and will not override a conflicting {@code Host} or forwarded host value.
	 * <p>
	 * Forwarded headers are only used when permitted by {@link EffectiveOriginResolver.TrustPolicy}. When using
	 * {@link EffectiveOriginResolver.TrustPolicy#TRUST_PROXY_ALLOWLIST}, you must provide a trusted proxy predicate or allowlist.
	 * If the remote address is missing or not trusted, forwarded headers are ignored.
	 * <p>
	 * Extraction order is: trusted forwarded headers → {@code Host} → (optional) {@code Origin} fallback.
	 * If {@link EffectiveOriginResolver#allowOriginFallback(Boolean)} is unset, {@code Origin} fallback is enabled only for
	 * {@link EffectiveOriginResolver.TrustPolicy#TRUST_ALL}.
	 *
	 * @param effectiveOriginResolver request headers and trust settings
	 * @return the effective origin, or {@link Optional#empty()} if it could not be determined
	 */
	@NonNull
	static Optional<@NonNull String> extractEffectiveOrigin(@NonNull EffectiveOriginResolver effectiveOriginResolver) {
		requireNonNull(effectiveOriginResolver);
		requireNonNull(effectiveOriginResolver.getHeaders());
		requireNonNull(effectiveOriginResolver.getTrustPolicy());

		if (effectiveOriginResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST
				&& effectiveOriginResolver.getTrustedProxyPredicate() == null) {
			throw new IllegalStateException(format("%s policy requires a trusted proxy predicate or allowlist.",
					EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST));
		}

		Map<String, List<String>> headers = effectiveOriginResolver.getHeaders();
		boolean trustForwardedHeaders = shouldTrustForwardedHeaders(effectiveOriginResolver);
		Boolean configuredAllowOriginFallback = effectiveOriginResolver.getAllowOriginFallback();
		boolean allowOriginFallback = configuredAllowOriginFallback != null
				? configuredAllowOriginFallback
				: effectiveOriginResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_ALL;

		// Host                   developer.mozilla.org OR developer.mozilla.org:443 OR [2001:db8::1]:8443
		// Forwarded              by=<identifier>;for=<identifier>;host=<host>;proto=<http|https> (can be repeated if comma-separated, e.g. for=12.34.56.78;host=example.com;proto=https, for=23.45.67.89)
		// Origin                 null OR <scheme>://<hostname> OR <scheme>://<hostname>:<port>
		// X-Forwarded-Proto      https
		// X-Forwarded-Protocol   https (Microsoft's alternate name)
		// X-Url-Scheme           https (Microsoft's alternate name)
		// Front-End-Https        on (Microsoft's alternate name)
		// X-Forwarded-Ssl        on (Microsoft's alternate name)
		// X-Forwarded-Host       id42.example-cdn.com
		// X-Forwarded-Port       443

		String protocol = null;
		String host = null;
		String portAsString = null;
		Boolean portExplicit = false;

		// Forwarded: by=<identifier>;for=<identifier>;host=<host>;proto=<http|https>
		if (trustForwardedHeaders) {
			List<String> forwardedHeaders = headers.get("Forwarded");
			if (forwardedHeaders != null && effectiveOriginResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST) {
				String nearestEntry = nearestForwardedEntry(forwardedHeaders);
				forwardedHeaders = nearestEntry == null ? List.of() : List.of(nearestEntry);
			}
			if (forwardedHeaders != null) {
				forwardedHeaderLoop:
				for (String forwardedHeader : forwardedHeaders) {
					String trimmed = trimAggressivelyToNull(forwardedHeader);
					if (trimmed == null)
						continue;

					for (String forwardedEntry : splitCommaAware(trimmed)) {
						String entry = trimAggressivelyToNull(forwardedEntry);
						if (entry == null)
							continue;

						String entryHost = null;
						String entryProtocol = null;
						String entryPortAsString = null;
						Boolean entryPortExplicit = false;

						Map<String, String> parameters = decodedForwardedParameters(entry);
						if (parameters == null) {
							// A malformed nearest entry cannot authorize legacy forwarded fields.
							if (effectiveOriginResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST)
								trustForwardedHeaders = false;
							continue;
						}
						String forwardedHost = parameters.get("host");
						if (forwardedHost != null && forwardedHost.equals(trimHeaderWhitespace(forwardedHost))
								&& HostHeaderValidator.isValidHostHeaderValue(forwardedHost)) {
							HostPort hostPort = parseHostPort(forwardedHost, false).orElse(null);
							if (hostPort != null) {
								entryHost = hostPort.getHost();
								if (hostPort.getPort().isPresent()) {
									entryPortAsString = String.valueOf(hostPort.getPort().get());
									entryPortExplicit = true;
								}
							}
						}
						String forwardedProtocol = parameters.get("proto");
						if (forwardedProtocol != null && validForwardedScheme(forwardedProtocol))
							entryProtocol = forwardedProtocol;

						if (entryHost != null || entryProtocol != null) {
							host = entryHost;
							protocol = entryProtocol;
							if (entryPortAsString != null) {
								portAsString = entryPortAsString;
								portExplicit = entryPortExplicit;
							}
							break forwardedHeaderLoop;
						}
					}
				}
			}
		}

		// X-Forwarded-Proto: https
		if (trustForwardedHeaders && protocol == null) {
			String xForwardedProtoHeader = forwardedOriginValue(headers.get("X-Forwarded-Proto"), effectiveOriginResolver.getTrustPolicy());
			if (xForwardedProtoHeader != null) {
				String candidate = stripOptionalQuotes(xForwardedProtoHeader);
				if (validForwardedScheme(candidate))
					protocol = candidate;
			}
		}

		// X-Forwarded-Protocol: https (Microsoft's alternate name)
		if (trustForwardedHeaders && protocol == null) {
			String xForwardedProtocolHeader = forwardedOriginValue(headers.get("X-Forwarded-Protocol"), effectiveOriginResolver.getTrustPolicy());
			if (xForwardedProtocolHeader != null) {
				String candidate = stripOptionalQuotes(xForwardedProtocolHeader);
				if (validForwardedScheme(candidate))
					protocol = candidate;
			}
		}

		// X-Url-Scheme: https (Microsoft's alternate name)
		if (trustForwardedHeaders && protocol == null) {
			String xUrlSchemeHeader = forwardedOriginValue(headers.get("X-Url-Scheme"), effectiveOriginResolver.getTrustPolicy());
			if (xUrlSchemeHeader != null) {
				String candidate = stripOptionalQuotes(xUrlSchemeHeader);
				if (validForwardedScheme(candidate))
					protocol = candidate;
			}
		}

		// Front-End-Https: on (Microsoft's alternate name)
		if (trustForwardedHeaders && protocol == null) {
			String frontEndHttpsHeader = forwardedOriginValue(headers.get("Front-End-Https"), effectiveOriginResolver.getTrustPolicy());
			if (frontEndHttpsHeader != null)
				protocol = "on".equalsIgnoreCase(frontEndHttpsHeader) ? "https" : "http";
		}

		// X-Forwarded-Ssl: on (Microsoft's alternate name)
		if (trustForwardedHeaders && protocol == null) {
			String xForwardedSslHeader = forwardedOriginValue(headers.get("X-Forwarded-Ssl"), effectiveOriginResolver.getTrustPolicy());
			if (xForwardedSslHeader != null)
				protocol = "on".equalsIgnoreCase(xForwardedSslHeader) ? "https" : "http";
		}

		// X-Forwarded-Host: id42.example-cdn.com (or with port / IPv6)
		if (trustForwardedHeaders && host == null) {
			String xForwardedHostHeader = forwardedOriginValue(headers.get("X-Forwarded-Host"), effectiveOriginResolver.getTrustPolicy());
			if (xForwardedHostHeader != null) {
				HostPort hostPort = parseForwardedHostPort(xForwardedHostHeader).orElse(null);

				if (hostPort != null) {
					host = hostPort.getHost();

					if (hostPort.getPort().isPresent() && portAsString == null) {
						portAsString = String.valueOf(hostPort.getPort().get());
						portExplicit = true;
					}
				}
			}
		}

		// X-Forwarded-Port: 443
		if (trustForwardedHeaders && portAsString == null) {
			String xForwardedPortHeader = forwardedOriginValue(headers.get("X-Forwarded-Port"), effectiveOriginResolver.getTrustPolicy());
			if (xForwardedPortHeader != null) {
				portAsString = stripOptionalQuotes(xForwardedPortHeader);
				portExplicit = true;
			}
		}

		// Host: developer.mozilla.org OR developer.mozilla.org:443 OR [2001:db8::1]:8443
		if (host == null) {
			String hostHeader = firstHeaderValue(headers.get("Host"));

			if (hostHeader != null) {
				HostPort hostPort = parseHostPort(hostHeader).orElse(null);

				if (hostPort != null) {
					host = hostPort.getHost();

					if (hostPort.getPort().isPresent() && portAsString == null) {
						portAsString = String.valueOf(hostPort.getPort().get());
						portExplicit = true;
					}
				}
			}
		}

		if (protocol == null)
			protocol = effectiveOriginResolver.getRequestTargetScheme();

		// Origin: null OR <scheme>://<hostname> OR <scheme>://<hostname>:<port> (IPv6 supported)
		// Use Origin only when host is missing or when it matches the Host-derived value.
		if (allowOriginFallback && (protocol == null || host == null || portAsString == null)) {
			String originHeader = firstHeaderValue(headers.get("Origin"));

			if (originHeader != null) {
				try {
					URI o = new URI(originHeader);
					String originProtocol = trimAggressivelyToNull(o.getScheme());
					String originHost = o.getHost(); // may be bracketed already on some JDKs
					int originPort = o.getPort(); // -1 if absent

					if (originHost != null) {
						boolean alreadyBracketed = originHost.startsWith("[") && originHost.endsWith("]");
						boolean isIpv6Like = originHost.indexOf(':') >= 0; // contains colon(s)
						originHost = (isIpv6Like && !alreadyBracketed) ? "[" + originHost + "]" : originHost;
					}

					boolean hostMatchesOrigin = host != null && originHost != null && host.equalsIgnoreCase(originHost);

					if (host == null) {
						if (originHost != null)
							host = originHost;
						if (originProtocol != null)
							protocol = originProtocol;
						if (originPort >= 0) {
							portAsString = String.valueOf(originPort);
							portExplicit = true;
						}
					} else if (hostMatchesOrigin) {
						if (protocol == null && originProtocol != null)
							protocol = originProtocol;
						if (portAsString == null && originPort >= 0) {
							portAsString = String.valueOf(originPort);
							portExplicit = true;
						}
					}
				} catch (URISyntaxException ignored) {
					// no-op
				}
			}
		}

		Integer port = null;

		if (portAsString != null) {
			try {
				int parsedPort = Integer.parseInt(portAsString, 10);
				if (parsedPort >= 1 && parsedPort <= 65535)
					port = parsedPort;
			} catch (Exception ignored) {
				// Not an integer; ignore it
			}
		}

		if (protocol != null && host != null && port == null) {
			return Optional.of(format("%s://%s", protocol, host));
		}

		if (protocol != null && host != null && port != null) {
			boolean usingDefaultPort =
					("http".equalsIgnoreCase(protocol) && port.equals(80)) ||
							("https".equalsIgnoreCase(protocol) && port.equals(443));

			// Keep default ports if the client/proxy explicitly sent them
			String effectiveOrigin = (usingDefaultPort && !portExplicit)
					? format("%s://%s", protocol, host)
					: format("%s://%s:%s", protocol, host, port);

			return Optional.of(effectiveOrigin);
		}

		return Optional.empty();
	}

	@Nullable
	private static String forwardedOriginValue(@Nullable List<@NonNull String> values, EffectiveOriginResolver.@NonNull TrustPolicy trustPolicy) {
		return trustPolicy == EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST
				? nearestForwardedEntry(values) : firstHeaderValue(values);
	}

	@Nullable
	private static String nearestForwardedEntry(@Nullable List<@NonNull String> values) {
		if (values == null || values.isEmpty())
			return null;
		String lastValue = values.get(values.size() - 1);
		List<String> entries = splitCommaAware(lastValue);
		return entries.isEmpty() ? null : trimAggressivelyToNull(entries.get(entries.size() - 1));
	}

	/** Decode the complete RFC Forwarded entry before trusting any of its fields. */
	@Nullable
	private static Map<@NonNull String, @NonNull String> decodedForwardedParameters(@NonNull String entry) {
		Map<String, String> parameters = new LinkedHashMap<>();
		for (String component : splitSemicolonAware(entry)) {
			component = trimHeaderWhitespace(component);
			if (component.isEmpty())
				continue;
			int separator = component.indexOf('=');
			if (separator <= 0)
				return null;
			String name = trimHeaderWhitespace(component.substring(0, separator));
			if (!validForwardedParameterName(name))
				return null;
			String value = decodeForwardedParameterValue(trimHeaderWhitespace(component.substring(separator + 1)));
			if (value == null)
				return null;
			parameters.putIfAbsent(name.toLowerCase(Locale.ROOT), value);
		}
		return parameters;
	}

	private static boolean validForwardedParameterName(@NonNull String name) {
		if (name.isEmpty())
			return false;
		for (int index = 0; index < name.length(); index++) {
			char character = name.charAt(index);
			if (!((character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z')
					|| (character >= '0' && character <= '9') || "!#$%&'*+-.^_`|~".indexOf(character) >= 0))
				return false;
		}
		return true;
	}

	/** Quoted-pairs have meaning only in RFC Forwarded, not the legacy X-Forwarded fields. */
	@Nullable
	private static String decodeForwardedParameterValue(@NonNull String value) {
		if (value.isEmpty())
			return null;
		boolean quoted = value.charAt(0) == '"';
		if (quoted && (value.length() < 2 || value.charAt(value.length() - 1) != '"'))
			return null;
		StringBuilder decoded = new StringBuilder(value.length());
		int end = value.length() - (quoted ? 1 : 0);
		for (int index = quoted ? 1 : 0; index < end; index++) {
			char character = value.charAt(index);
			if (quoted && character == '\\') {
				if (++index == end)
					return null;
				character = value.charAt(index);
			} else if (character == '"' || character == '\\') {
				return null;
			}
			if ((character < (quoted ? 0x20 : 0x21) && !(quoted && character == '\t'))
					|| character == 0x7f || character > 0xff)
				return null;
			decoded.append(character);
		}
		return decoded.toString();
	}

	private static boolean validForwardedScheme(@NonNull String scheme) {
		if (scheme.isEmpty() || !asciiAlpha(scheme.charAt(0)))
			return false;
		for (int index = 1; index < scheme.length(); index++) {
			char character = scheme.charAt(index);
			if (!asciiAlpha(character) && !(character >= '0' && character <= '9')
					&& character != '+' && character != '-' && character != '.')
				return false;
		}
		return true;
	}

	private static boolean asciiAlpha(char character) {
		return (character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z');
	}

	/**
	 * Best-effort attempt to determine a client's effective IP address by examining request headers.
	 * <p>
	 * The socket peer is always used as the fallback. Forwarded headers are only used when permitted by
	 * {@link EffectiveOriginResolver.TrustPolicy}. When using
	 * {@link EffectiveOriginResolver.TrustPolicy#TRUST_PROXY_ALLOWLIST}, you must provide a trusted proxy predicate or allowlist.
	 * If the remote address is missing or not trusted, forwarded headers are ignored.
	 *
	 * @param effectiveClientIpResolver request headers and trust settings
	 * @return the effective client IP address, or {@link Optional#empty()} if it could not be determined
	 */
	@NonNull
	static Optional<@NonNull InetAddress> extractEffectiveClientIp(@NonNull EffectiveClientIpResolver effectiveClientIpResolver) {
		requireNonNull(effectiveClientIpResolver);
		requireNonNull(effectiveClientIpResolver.getHeaders());
		requireNonNull(effectiveClientIpResolver.getTrustPolicy());

		if (effectiveClientIpResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST
				&& effectiveClientIpResolver.getTrustedProxyPredicate() == null) {
			throw new IllegalStateException(format("%s policy requires a trusted proxy predicate or allowlist.",
					EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST));
		}

		InetSocketAddress remoteAddress = effectiveClientIpResolver.getRemoteAddress();
		InetAddress remoteInetAddress = remoteAddress == null ? null : remoteAddress.getAddress();

		if (!shouldTrustForwardedHeaders(effectiveClientIpResolver))
			return Optional.ofNullable(remoteInetAddress);

		List<Optional<InetAddress>> forwardedForAddresses = forwardedForAddresses(effectiveClientIpResolver.getHeaders());
		boolean allowlisted = effectiveClientIpResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_PROXY_ALLOWLIST;
		ClientIpSelection selection = allowlisted
				? firstUntrustedAddressFromRight(forwardedForAddresses, effectiveClientIpResolver.getTrustedProxyPredicate())
				: new ClientIpSelection(leftmostAddress(forwardedForAddresses), false);
		Optional<InetAddress> effectiveClientIp = selection.address();
		if (selection.blocked())
			return Optional.ofNullable(remoteInetAddress);

		if (effectiveClientIp.isPresent())
			return effectiveClientIp;

		List<Optional<InetAddress>> xForwardedForAddresses = xForwardedForAddresses(effectiveClientIpResolver.getHeaders());
		effectiveClientIp = allowlisted
				? firstUntrustedAddressFromRight(xForwardedForAddresses, effectiveClientIpResolver.getTrustedProxyPredicate()).address()
				: leftmostAddress(xForwardedForAddresses);

		if (effectiveClientIp.isPresent())
			return effectiveClientIp;

		return Optional.ofNullable(remoteInetAddress);
	}

	private static boolean shouldTrustForwardedHeaders(@NonNull EffectiveOriginResolver effectiveOriginResolver) {
		if (effectiveOriginResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_ALL)
			return true;

		if (effectiveOriginResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_NONE)
			return false;

		var remoteAddress = effectiveOriginResolver.getRemoteAddress();
		var trustedProxyPredicate = effectiveOriginResolver.getTrustedProxyPredicate();

		if (remoteAddress == null || trustedProxyPredicate == null)
			return false;

		return trustedProxyPredicate.test(remoteAddress);
	}

	private static boolean shouldTrustForwardedHeaders(@NonNull EffectiveClientIpResolver effectiveClientIpResolver) {
		if (effectiveClientIpResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_ALL)
			return true;

		if (effectiveClientIpResolver.getTrustPolicy() == EffectiveOriginResolver.TrustPolicy.TRUST_NONE)
			return false;

		var remoteAddress = effectiveClientIpResolver.getRemoteAddress();
		var trustedProxyPredicate = effectiveClientIpResolver.getTrustedProxyPredicate();

		if (remoteAddress == null || trustedProxyPredicate == null)
			return false;

		return trustedProxyPredicate.test(remoteAddress);
	}

	@NonNull
	private static Optional<@NonNull InetAddress> leftmostAddress(@NonNull List<@NonNull Optional<@NonNull InetAddress>> addresses) {
		requireNonNull(addresses);
		for (Optional<InetAddress> address : addresses)
			if (address.isPresent())
				return address;
		return Optional.empty();
	}

	private record ClientIpSelection(@NonNull Optional<@NonNull InetAddress> address, boolean blocked) {}

	@NonNull
	private static ClientIpSelection firstUntrustedAddressFromRight(@NonNull List<@NonNull Optional<@NonNull InetAddress>> addresses,
																																		 @Nullable Predicate<@NonNull InetSocketAddress> trustedProxyPredicate) {
		requireNonNull(addresses);

		if (trustedProxyPredicate == null)
			return new ClientIpSelection(Optional.empty(), false);

		InetAddress leftmostAddress = null;

		for (int i = addresses.size() - 1; i >= 0; i--) {
			InetAddress address = addresses.get(i).orElse(null);
			// An unknown or malformed hop is an untrusted boundary. Removing it
			// would let a client-controlled address farther left acquire trust.
			if (address == null)
				return new ClientIpSelection(Optional.empty(), true);
			leftmostAddress = address;

			if (!trustedProxyPredicate.test(new InetSocketAddress(address, 0)))
				return new ClientIpSelection(Optional.of(address), false);
		}

		return new ClientIpSelection(Optional.ofNullable(leftmostAddress), false);
	}

	@NonNull
	private static List<@NonNull Optional<@NonNull InetAddress>> forwardedForAddresses(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		requireNonNull(headers);
		List<String> forwardedHeaders = headers.get("Forwarded");

		if (forwardedHeaders == null || forwardedHeaders.isEmpty())
			return List.of();

		List<Optional<InetAddress>> addresses = new ArrayList<>();
		boolean hasForParameter = false;

		for (String forwardedHeader : forwardedHeaders) {
			String trimmed = trimAggressivelyToNull(forwardedHeader);
			if (trimmed == null) {
				addresses.add(Optional.empty());
				continue;
			}

			for (String forwardedEntry : splitCommaAware(trimmed)) {
				String entry = trimAggressivelyToNull(forwardedEntry);
				if (entry == null) {
					addresses.add(Optional.empty());
					continue;
				}

				Map<String, String> parameters = decodedForwardedParameters(entry);
				if (parameters == null) {
					// Malformed quotation can hide an appended proxy entry from the
					// list splitter. Preserve it as an unknown hop, never a usable prefix.
					hasForParameter = true;
					addresses.add(Optional.empty());
					continue;
				}
				Optional<InetAddress> address = Optional.empty();
				if (parameters.containsKey("for")) {
					hasForParameter = true;
					address = parseForwardedIpLiteral(parameters.get("for"), false);
				}
				addresses.add(address);
			}
		}

		// A proto/host-only Forwarded field provides no client-IP chain. If any
		// for parameter is present, retain every empty hop as an untrusted boundary.
		return !hasForParameter || addresses.isEmpty() ? List.of() : Collections.unmodifiableList(addresses);
	}

	@NonNull
	private static List<@NonNull Optional<@NonNull InetAddress>> xForwardedForAddresses(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		requireNonNull(headers);
		List<String> xForwardedForHeaders = headers.get("X-Forwarded-For");

		if (xForwardedForHeaders == null || xForwardedForHeaders.isEmpty())
			return List.of();

		List<Optional<InetAddress>> addresses = new ArrayList<>();

		for (String xForwardedForHeader : xForwardedForHeaders) {
			String trimmed = trimAggressivelyToNull(xForwardedForHeader);
			if (trimmed == null) {
				addresses.add(Optional.empty());
				continue;
			}

			for (String part : splitCommaAware(trimmed))
				addresses.add(parseForwardedIpLiteral(part));
		}

		return addresses.isEmpty() ? List.of() : Collections.unmodifiableList(addresses);
	}

	@NonNull
	private static Optional<@NonNull InetAddress> parseForwardedIpLiteral(@Nullable String value) {
		return parseForwardedIpLiteral(value, true);
	}

	@NonNull
	private static Optional<@NonNull InetAddress> parseForwardedIpLiteral(@Nullable String value, boolean stripQuotes) {
		if (!stripQuotes && value != null) {
			// Decoded RFC node identifiers cannot contain quotation or whitespace.
			// Do not let the legacy parser's trimming or unquoting reinterpret them.
			for (int index = 0; index < value.length(); index++) {
				char character = value.charAt(index);
				if (character <= 0x20 || character >= 0x7f || character == '"' || character == '\'' || character == '\\')
					return Optional.empty();
			}
		}
		String trimmed = trimAggressivelyToNull(value);

		if (trimmed == null)
			return Optional.empty();

		if (stripQuotes)
			trimmed = trimAggressivelyToNull(stripOptionalQuotes(trimmed));

		if (trimmed == null || "unknown".equalsIgnoreCase(trimmed) || trimmed.startsWith("_"))
			return Optional.empty();

		if (trimmed.startsWith("[")) {
			int closeIndex = trimmed.indexOf(']');

			if (closeIndex <= 1)
				return Optional.empty();

			String suffix = trimmed.substring(closeIndex + 1);

			if (!suffix.isEmpty()) {
				if (!suffix.startsWith(":") || !isValidPort(suffix.substring(1)))
					return Optional.empty();
			}

			return parseIpLiteral(trimmed.substring(1, closeIndex));
		}

		int colonCount = countOccurrences(trimmed, ':');

		if (colonCount == 1 && trimmed.contains(".")) {
			int colonIndex = trimmed.indexOf(':');
			String addressPart = trimmed.substring(0, colonIndex);
			String portPart = trimmed.substring(colonIndex + 1);

			if (isValidPort(portPart))
				return parseIpv4Literal(addressPart);

			return Optional.empty();
		}

		return parseIpLiteral(trimmed);
	}

	@NonNull
	static Optional<@NonNull InetAddress> parseIpLiteral(@Nullable String value) {
		String trimmed = trimAggressivelyToNull(value);

		if (trimmed == null)
			return Optional.empty();

		Optional<InetAddress> ipv4Address = parseIpv4Literal(trimmed);

		if (ipv4Address.isPresent())
			return ipv4Address;

		return parseIpv6Literal(trimmed);
	}

	@NonNull
	private static Optional<@NonNull InetAddress> parseIpv4Literal(@Nullable String value) {
		String trimmed = trimAggressivelyToNull(value);

		if (trimmed == null)
			return Optional.empty();

		String[] parts = trimmed.split(Pattern.quote("."), -1);

		if (parts.length != 4)
			return Optional.empty();

		byte[] bytes = new byte[4];

		for (int i = 0; i < parts.length; i++) {
			String part = parts[i];

			if (part.isEmpty() || part.length() > 3)
				return Optional.empty();

			if (part.length() > 1 && part.startsWith("0"))
				return Optional.empty();

			for (int j = 0; j < part.length(); j++) {
				if (!Character.isDigit(part.charAt(j)))
					return Optional.empty();
			}

			int octet;
			try {
				octet = Integer.parseInt(part, 10);
			} catch (NumberFormatException e) {
				return Optional.empty();
			}

			if (octet < 0 || octet > 255)
				return Optional.empty();

			bytes[i] = (byte) octet;
		}

		try {
			return Optional.of(InetAddress.getByAddress(bytes));
		} catch (UnknownHostException e) {
			return Optional.empty();
		}
	}

	@NonNull
	private static Optional<@NonNull InetAddress> parseIpv6Literal(@Nullable String value) {
		String trimmed = trimAggressivelyToNull(value);

		return HostHeaderValidator.parseIpv6AddressLiteral(trimmed);
	}

	private static boolean isValidPort(@Nullable String value) {
		String trimmed = trimAggressivelyToNull(value);

		if (trimmed == null)
			return false;

		try {
			int port = Integer.parseInt(trimmed, 10);
			return port >= 1 && port <= 65535;
		} catch (NumberFormatException e) {
			return false;
		}
	}

	private static int countOccurrences(@NonNull String value,
																			char character) {
		requireNonNull(value);
		int count = 0;

		for (int i = 0; i < value.length(); i++) {
			if (value.charAt(i) == character)
				count++;
		}

		return count;
	}

	/**
	 * Extracts the media type (without parameters) from the first {@code Content-Type} header.
	 * <p>
	 * For example, {@code "text/html; charset=UTF-8"} → {@code "text/html"}.
	 *
	 * @param headers request/response headers (must be non-{@code null})
	 * @return the media type if present; otherwise {@link Optional#empty()}
	 * @see #extractContentTypeFromHeaderValue(String)
	 */
	@NonNull
	public static Optional<@NonNull String> extractContentTypeFromHeaders(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		requireNonNull(headers);

		List<String> contentTypeHeaderValues = headers.get("Content-Type");

		if (contentTypeHeaderValues == null || contentTypeHeaderValues.size() == 0)
			return Optional.empty();

		return extractContentTypeFromHeaderValue(contentTypeHeaderValues.stream().findFirst().get());
	}

	/**
	 * Extracts the media type (without parameters) from a {@code Content-Type} header value.
	 * <p>
	 * For example, {@code "application/json; charset=UTF-8"} → {@code "application/json"}.
	 *
	 * @param contentTypeHeaderValue the raw header value; may be {@code null} or blank
	 * @return the media type if present; otherwise {@link Optional#empty()}
	 */
	@NonNull
	public static Optional<@NonNull String> extractContentTypeFromHeaderValue(@Nullable String contentTypeHeaderValue) {
		contentTypeHeaderValue = trimAggressivelyToNull(contentTypeHeaderValue);

		if (contentTypeHeaderValue == null)
			return Optional.empty();

		// Examples
		// Content-Type: text/html; charset=UTF-8
		// Content-Type: multipart/form-data; boundary=something

		int indexOfSemicolon = contentTypeHeaderValue.indexOf(";");

		// Simple case, e.g. "text/html"
		if (indexOfSemicolon == -1)
			return Optional.ofNullable(trimAggressivelyToNull(trimHeaderWhitespace(contentTypeHeaderValue)));

		// More complex case, e.g. "text/html; charset=UTF-8"
		return Optional.ofNullable(trimAggressivelyToNull(trimHeaderWhitespace(contentTypeHeaderValue.substring(0, indexOfSemicolon))));
	}

	/**
	 * Extracts the {@link Charset} from the first {@code Content-Type} header, if present and valid.
	 * <p>
	 * Tolerates additional parameters and arbitrary whitespace. Invalid or unknown charset tokens yield {@link Optional#empty()}.
	 *
	 * @param headers request/response headers (must be non-{@code null})
	 * @return the charset declared by the header; otherwise {@link Optional#empty()}
	 * @throws IllegalRequestException if the first Content-Type value contains multiple charset parameters
	 * @see #extractCharsetFromHeaderValue(String)
	 */
	@NonNull
	public static Optional<@NonNull Charset> extractCharsetFromHeaders(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		requireNonNull(headers);

		List<String> contentTypeHeaderValues = headers.get("Content-Type");

		if (contentTypeHeaderValues == null || contentTypeHeaderValues.size() == 0)
			return Optional.empty();

		return extractCharsetFromHeaderValue(contentTypeHeaderValues.stream().findFirst().get());
	}

	/**
	 * Extracts the {@code charset=...} parameter from a {@code Content-Type} header value.
	 * <p>
	 * Parsing is forgiving: parameters may appear in any order and with arbitrary spacing. If a charset is found,
	 * it is resolved from the installed charset and alias snapshot; invalid names result in {@link Optional#empty()}.
	 * Untrusted names never trigger repeated charset-provider discovery.
	 * Quoted strings and their escaped characters are respected when separating parameters.
	 * Multiple charset parameters are rejected, even when their values are identical.
	 *
	 * @param contentTypeHeaderValue the raw header value; may be {@code null} or blank
	 * @return the resolved charset if present and valid; otherwise {@link Optional#empty()}
	 * @throws IllegalRequestException if multiple charset parameters are present
	 */
	@NonNull
	public static Optional<@NonNull Charset> extractCharsetFromHeaderValue(@Nullable String contentTypeHeaderValue) {
		contentTypeHeaderValue = trimAggressivelyToNull(contentTypeHeaderValue);

		if (contentTypeHeaderValue == null)
			return Optional.empty();

		List<String> parameters = splitSemicolonAware(contentTypeHeaderValue);
		boolean charsetPresent = false;
		String charsetName = null;

		// The first component is the media type, not a parameter.
		for (int i = 1; i < parameters.size(); i++) {
			String parameter = parameters.get(i);
			int separator = parameter.indexOf('=');
			if (separator == -1 || !parameter.substring(0, separator).trim().equalsIgnoreCase("charset"))
				continue;

			if (charsetPresent)
				throw new IllegalRequestException("Multiple charset parameters in Content-Type.");

			charsetPresent = true;
			String rawValue = parameter.substring(separator + 1).trim();
			// Retain acceptance of single-quoted charset names in addition to HTTP quoted strings.
			String unquotedValue = rawValue.startsWith("'") ? stripOptionalQuotes(rawValue) : unquoteDoubleQuotedValueIfNeeded(rawValue);
			charsetName = trimAggressivelyToNull(unquotedValue);
		}

		if (charsetName == null)
			return Optional.empty();

		return Optional.ofNullable(HeaderCharsets.BY_NAME.get(charsetName.toLowerCase(Locale.ROOT)));
	}

	// Initialize once, on first use, rather than asking providers about each
	// client-supplied name. Include aliases to preserve installed-charset support.
	private static final class HeaderCharsets {
		private static final @NonNull Map<@NonNull String, @NonNull Charset> BY_NAME = byName();

		private static @NonNull Map<@NonNull String, @NonNull Charset> byName() {
			Map<String, Charset> result = new LinkedHashMap<>();
			for (Charset charset : Charset.availableCharsets().values()) {
				result.put(charset.name().toLowerCase(Locale.ROOT), charset);
				for (String alias : charset.aliases())
					result.put(alias.toLowerCase(Locale.ROOT), charset);
			}
			return Map.copyOf(result);
		}
	}

	/**
	 * A "stronger" version of {@link String#trim()} which discards leading and trailing Unicode space-separator characters ({@code \p{Z}}).
	 * <p>
	 * In a web environment with user-supplied inputs, this is the behavior we want the vast majority of the time.
	 * For example, users copy-paste URLs from Microsoft Word or Outlook and it's easy to accidentally include a {@code U+202F
	 * "Narrow No-Break Space (NNBSP)"} character at the end, which might break parsing.
	 * <p>
	 * Note that this does not remove other whitespace characters such as tabs, carriage returns, or line feeds.
	 * <p>
	 * See <a href="https://www.compart.com/en/unicode/U+202F">https://www.compart.com/en/unicode/U+202F</a> for details.
	 *
	 * @param string the string to trim
	 * @return the trimmed string (which may be empty), or {@code null} if the input string is {@code null}
	 */
	@Nullable
	public static String trimAggressively(@Nullable String string) {
		if (string == null)
			return null;

		int start = 0;
		int end = string.length();
		while (start < end && Character.isSpaceChar(string.charAt(start)))
			start++;
		while (end > start && Character.isSpaceChar(string.charAt(end - 1)))
			end--;
		return start == 0 && end == string.length() ? string : string.substring(start, end);
	}

	/**
	 * Aggressively trims leading and trailing Unicode space-separator characters from the given string and returns {@code null} if the result is empty.
	 * <p>
	 * See {@link #trimAggressively(String)} for details on which code points are removed.
	 *
	 * @param string the input string; may be {@code null}
	 * @return a trimmed, non-empty string; or {@code null} if input was {@code null} or trimmed to empty
	 */
	@Nullable
	public static String trimAggressivelyToNull(@Nullable String string) {
		if (string == null)
			return null;

		string = trimAggressively(string);
		if (string == null)
			return null;
		return string.length() == 0 ? null : string;
	}

	/**
	 * Aggressively trims leading and trailing Unicode space-separator characters from the given string and returns {@code ""} if the input is {@code null}.
	 * <p>
	 * See {@link #trimAggressively(String)} for details on which code points are removed.
	 *
	 * @param string the input string; may be {@code null}
	 * @return a trimmed string (never {@code null}); {@code ""} if input was {@code null}
	 */
	@NonNull
	public static String trimAggressivelyToEmpty(@Nullable String string) {
		if (string == null)
			return "";

		String trimmed = trimAggressively(string);
		return trimmed == null ? "" : trimmed;
	}

	static @NonNull Set<@NonNull String> closingResponseTransportHeaders(@NonNull MarshaledResponse response) {
		Set<String> names = new HashSet<>(Set.of("connection", "keep-alive", "content-length",
				"transfer-encoding", "te", "trailer", "upgrade", "proxy-connection"));
		for (String value : response.getHeaders().getOrDefault("Connection", List.of()))
			for (String name : value.split(",", -1))
				names.add(name.trim().toLowerCase(Locale.ROOT));
		if (response.getStatusCode() == 426) {
			requireUpgradeProtocols(response);
			names.remove("upgrade");
		}
		return names;
	}

	static @NonNull String closingResponseConnection(int statusCode) {
		return statusCode == 426 ? "Upgrade, close" : "close";
	}

	static void requireUpgradeProtocols(@NonNull MarshaledResponse response) {
		List<String> values = response.getHeaders().getOrDefault("Upgrade", List.of());
		if (values.isEmpty() || !values.stream().allMatch(Utilities::validUpgradeValue))
			throw new IllegalArgumentException("HTTP 426 requires a valid Upgrade protocol list.");
	}

	private static boolean validUpgradeValue(@NonNull String value) {
		for (String entry : value.split(",", -1)) {
			String protocol = entry.trim();
			if (protocol.isEmpty()) return false;
			int separator = protocol.indexOf('/');
			if (separator == 0 || separator == protocol.length() - 1) return false;
			for (int index = 0; index < protocol.length(); index++) {
				char character = protocol.charAt(index);
				if (character == '/' && index == separator) continue;
				if (!((character >= 'a' && character <= 'z') || (character >= 'A' && character <= 'Z')
						|| (character >= '0' && character <= '9') || "!#$%&'*+-.^_`|~".indexOf(character) >= 0)) return false;
			}
		}
		return true;
	}

	static void validateHeaderNameAndValue(@Nullable String name,
																 @Nullable String value) {
		// First, validate name:
		if (trimAggressivelyToNull(name) == null)
			throw new IllegalArgumentException("Header name is blank");
		String storedName = requireNonNull(name);

		// Validate the exact name that will be stored and serialized.  Trimming only
		// for the blank check would otherwise allow leading or trailing whitespace
		// through this boundary and fail much later in the transport.
		for (int i = 0; i < storedName.length(); i++) {
			char c = storedName.charAt(i);
			// RFC 9110 tchar: "!" / "#" / "$" / "%" / "&" / "'" / "*" / "+" / "-" / "." / "^" / "_" / "`" / "|" / "~" / DIGIT / ALPHA
			if (c > 0x7F || !(c == '!' || c == '#' || c == '$' || c == '%' || c == '&' || c == '\'' || c == '*' || c == '+' ||
					c == '-' || c == '.' || c == '^' || c == '_' || c == '`' || c == '|' || c == '~' ||
					Character.isLetterOrDigit(c))) {
				throw new IllegalArgumentException(format("Illegal header name '%s'. Offending character: '%s'", printableString(storedName), printableChar(c)));
			}
		}

		// Then, validate value:
		if (value == null)
			return;

		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '\r' || c == '\n' || c == 0x00 || c == 0x7F || c > 0xFF || (c < 0x20 && c != '\t')) {
				throw new IllegalArgumentException(format("Illegal header value '%s' for header name '%s'. Offending character: '%s'", printableString(value), printableString(storedName), printableChar(c)));
			}
		}

		// Percent-encoded control sequence checks
		if (value.indexOf('%') < 0)
			return;

		Matcher m = HEADER_PERCENT_ENCODING_PATTERN.matcher(value);

		while (m.find()) {
			int b = Integer.parseInt(m.group(1), 16);
			if (b == 0x0D || b == 0x0A || b == 0x00 || (b >= 0x00 && b < 0x20 && b != 0x09)) {
				throw new IllegalArgumentException(format(
						"Illegal (percent-encoded) header value '%s' for header name '%s'. Offending octet: 0x%02X",
						printableString(value), printableString(storedName), b));
			}
		}
	}

	@NonNull
	static String printableString(@NonNull String input) {
		requireNonNull(input);

		StringBuilder out = new StringBuilder(input.length() + 16);

		for (int i = 0; i < input.length(); i++)
			out.append(printableChar(input.charAt(i)));

		return out.toString();
	}

	@NonNull
	static String printableChar(char c) {
		if (c == '\r') return "\\r";
		if (c == '\n') return "\\n";
		if (c == '\t') return "\\t";
		if (c == '\f') return "\\f";
		if (c == '\b') return "\\b";
		if (c == '\\') return "\\\\";
		if (c == '\'') return "\\'";
		if (c == '\"') return "\\\"";
		if (c == 0) return "\\0";

		if (c < 0x20 || c == 0x7F)  // control chars
			return String.format("\\u%04X", (int) c);

		if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
				|| Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR)
			return String.format("\\u%04X", (int) c);

		return String.valueOf(c);
	}

	/**
	 * Returns an immutable header map with lowercase field names for use in comparisons
	 * and as a hash key. Fields with the same name ignoring case are combined in encounter
	 * order. Value spelling, order and duplicates are preserved.
	 *
	 * @param headers the source header fields
	 * @return an immutable snapshot with lowercase keys and immutable value lists
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> normalizeHeaderNames(
			@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		requireNonNull(headers);
		Map<String, List<String>> normalized = new LinkedHashMap<>();
		headers.forEach((name, values) -> normalized.computeIfAbsent(name.toLowerCase(Locale.ROOT),
				ignored -> new ArrayList<>()).addAll(values));
		normalized.replaceAll((name, values) -> List.copyOf(values));
		return Collections.unmodifiableMap(normalized);
	}

	// Both inputs are Soklet header maps with case-insensitive lookup and non-null value lists.
	static boolean headersEqual(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> first,
			@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> second) {
		if (first.size() != second.size())
			return false;
		for (Entry<String, List<String>> entry : first.entrySet())
			if (!entry.getValue().equals(second.get(entry.getKey())))
				return false;
		return true;
	}

	static int headerHashCode(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		int hash = 0;
		for (Entry<String, List<String>> entry : headers.entrySet())
			hash += entry.getKey().toLowerCase(Locale.ROOT).hashCode() ^ entry.getValue().hashCode();
		return hash;
	}

	/**
	 * Given a list of raw HTTP header lines, convert them into a case-insensitive, order-preserving map with one value per field occurrence.
	 * <p>
	 * For example, given these raw header lines:
	 * <pre>{@code List<String> lines = List.of(
	 *   "Cache-Control: no-cache, no-store",
	 *   "Set-Cookie: a=b; Path=/; HttpOnly",
	 *   "Set-Cookie: c=d; Expires=Wed, 21 Oct 2015 07:28:00 GMT; Path=/"
	 * );}</pre>
	 * The result of parsing would look like this:
	 * <pre>{@code result.get("cache-control") -> [
	 *   "no-cache, no-store"
	 * ]
	 * result.get("set-cookie") -> [
	 *   "a=b; Path=/; HttpOnly",
	 *   "c=d; Expires=Wed, 21 Oct 2015 07:28:00 GMT; Path=/"
	 * ]}</pre>
	 * <p>
	 * Keys in the returned map are case-insensitive and are guaranteed to be in the same order as encountered in {@code rawHeaderLines}.
	 * <p>
	 * Values in the returned map are guaranteed to be in the same order as encountered in {@code rawHeaderLines}.
	 * Commas remain part of each value; field-specific consumers are responsible for list parsing.
	 * Surrounding HTTP optional whitespace (SP/HTAB) is removed, and empty field values are retained.
	 * Obsolete folded lines are unfolded into their preceding field; the live HTTP and SSE parsers reject such folding.
	 *
	 * @param rawHeaderLines the raw HTTP header lines to parse
	 * @return a normalized mapping of header name keys to values
	 */
	@NonNull
	public static Map<@NonNull String, @NonNull List<@NonNull String>> extractHeadersFromRawHeaderLines(@NonNull List<@NonNull String> rawHeaderLines) {
		requireNonNull(rawHeaderLines);

		// 1) Unfold obsolete folded lines (obs-fold): lines beginning with SP/HT are continuations
		List<String> lines = unfold(rawHeaderLines);

		// 2) Parse into map
		Map<String, List<String>> headers = new LinkedCaseInsensitiveMap<>();

		for (String line : lines) {
			int idx = line.indexOf(':');

			if (idx <= 0)
				continue; // skip malformed

			addParsedHeader(headers, line.substring(0, idx), line.substring(idx + 1));
		}

		freezeStringValueLists(headers);
		return Collections.unmodifiableMap(headers);
	}

	static void addParsedHeader(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers,
															@Nullable String name,
															@Nullable String value) {
		requireNonNull(headers);

		String key = trimAggressivelyToEmpty(name); // keep original case for display
		if (key.isEmpty() || value == null)
			return;

		addStringValue(headers, key, trimHeaderWhitespace(value));
	}

	static void addParsedHeaderValues(@NonNull List<@NonNull String> values,
																		@Nullable String value) {
		requireNonNull(values);

		if (value != null)
			values.add(trimHeaderWhitespace(value));
	}

	@NonNull
	static String trimHeaderWhitespace(@NonNull String value) {
		requireNonNull(value);

		int start = 0;
		int end = value.length();
		while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t'))
			start++;
		while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t'))
			end--;
		return value.substring(start, end);
	}

	static void freezeStringValueLists(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> valuesByName) {
		requireNonNull(valuesByName);

		for (Entry<String, List<String>> entry : valuesByName.entrySet()) {
			List<String> values = entry.getValue();

			if (values == null || values.isEmpty()) {
				entry.setValue(List.of());
			} else {
				entry.setValue(List.copyOf(values));
			}
		}
	}

	private static void addStringValue(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> valuesByName,
																		 @NonNull String name,
																		 @NonNull String value) {
		requireNonNull(valuesByName);
		requireNonNull(name);
		requireNonNull(value);

		List<String> values = valuesByName.get(name);

		if (values == null || values.isEmpty()) {
			valuesByName.put(name, List.of(value));
			return;
		}

		if (values instanceof ArrayList) {
			values.add(value);
			return;
		}

		List<String> promotedValues = new ArrayList<>(values);
		promotedValues.add(value);
		valuesByName.replace(name, promotedValues);
	}

	@NonNull
	static Map<@NonNull String, @NonNull List<@NonNull String>> immutableResponseHeaders(
			@Nullable Map<@NonNull String, @NonNull List<@NonNull String>> headers, @Nullable String location) {
		Map<String, List<String>> copy = new LinkedCaseInsensitiveMap<>(headers == null ? 0 : headers.size());
		boolean merged = false;
		if (headers != null) {
			for (Entry<String, List<String>> entry : headers.entrySet()) {
				String name = requireNonNull(entry.getKey());
				List<String> values = List.copyOf(entry.getValue());
				List<String> previous = copy.putIfAbsent(name, values);
				if (previous == null || values.isEmpty())
					continue;

				// Only alternate spellings of the same name need a mutable accumulator.
				// replace retains the first spelling and its position in the map.
				if (!(previous instanceof ArrayList)) {
					previous = new ArrayList<>(previous);
					copy.replace(name, previous);
				}
				previous.addAll(values);
				merged = true;
			}
		}
		if (location != null)
			copy.putIfAbsent("Location", List.of(location));
		if (merged)
			freezeStringValueLists(copy);

		for (Entry<String, List<String>> entry : copy.entrySet())
			for (String value : entry.getValue())
				validateHeaderNameAndValue(entry.getKey(), value);
		return Collections.unmodifiableMap(copy);
	}

	@NonNull
	static <T> Map<@NonNull String, @NonNull List<T>> immutableValueLists(
			@Nullable Map<@NonNull String, @NonNull List<T>> valuesByName, boolean caseInsensitive) {
		Map<String, List<T>> copy = mutableValueLists(valuesByName, caseInsensitive);
		copy.replaceAll((name, values) -> List.copyOf(values));
		return Collections.unmodifiableMap(copy);
	}

	@NonNull
	static <T> Map<@NonNull String, @NonNull List<T>> mutableValueLists(
			@Nullable Map<@NonNull String, @NonNull List<T>> valuesByName, boolean caseInsensitive) {
		Map<String, List<T>> copy = caseInsensitive ? new LinkedCaseInsensitiveMap<>() : new LinkedHashMap<>();
		if (valuesByName == null || valuesByName.isEmpty())
			return copy;

		for (Entry<String, List<T>> entry : valuesByName.entrySet()) {
			String name = requireNonNull(entry.getKey());
			List<T> values = requireNonNull(entry.getValue());
			copy.computeIfAbsent(name, ignored -> new ArrayList<>()).addAll(values);
		}
		return copy;
	}

	/**
	 * Header parsing helper
	 */
	@NonNull
	private static List<@NonNull String> unfold(@NonNull List<@NonNull String> raw) {
		requireNonNull(raw);
		if (raw.isEmpty()) return List.of();

		List<String> out = new ArrayList<>(raw.size());
		StringBuilder cur = null;
		boolean curIsHeader = false;

		for (String line : raw) {
			if (line == null) continue;

			boolean isContinuation = !line.isEmpty() && (line.charAt(0) == ' ' || line.charAt(0) == '\t');
			if (isContinuation) {
				if (cur != null && curIsHeader) {
					cur.append(' ').append(line.trim());
				} else {
					// Do not fold into a non-header; flush previous and start anew
					if (cur != null) out.add(cur.toString());
					cur = new StringBuilder(line);
					curIsHeader = line.indexOf(':') > 0; // almost certainly false for leading-space lines
				}
			} else {
				if (cur != null) out.add(cur.toString());
				cur = new StringBuilder(line);
				curIsHeader = line.indexOf(':') > 0;
			}
		}
		if (cur != null) out.add(cur.toString());
		return out;
	}

	/**
	 * Header parsing helper: split on commas that are not inside a quoted-string; supports \" escapes inside quotes.
	 */
	@NonNull
	private static List<@NonNull String> splitCommaAware(@NonNull String string) {
		requireNonNull(string);

		List<String> out = new ArrayList<>(4);
		StringBuilder cur = new StringBuilder();
		boolean inQuotes = false;
		boolean escaped = false;

		for (int i = 0; i < string.length(); i++) {
			char c = string.charAt(i);

			if (escaped) {
				// Preserve the escaped char as-is
				cur.append(c);
				escaped = false;
			} else if (c == '\\') {
				if (inQuotes) {
					// Preserve the backslash itself, then mark next char as escaped
					cur.append('\\');       // ← keep the backslash
					escaped = true;
				} else {
					cur.append('\\');       // literal backslash outside quotes
				}
			} else if (c == '"') {
				inQuotes = !inQuotes;
				cur.append('"');
			} else if (c == ',' && !inQuotes) {
				out.add(cur.toString());
				cur.setLength(0);
			} else {
				cur.append(c);
			}
		}
		out.add(cur.toString());
		return out;
	}

	/**
	 * Header parsing helper: split on semicolons that are not inside a quoted-string; supports \" escapes inside quotes.
	 */
	@NonNull
	static List<@NonNull String> splitSemicolonAware(@NonNull String string) {
		requireNonNull(string);

		List<String> out = new ArrayList<>(4);
		StringBuilder cur = new StringBuilder();
		boolean inQuotes = false;
		boolean escaped = false;

		for (int i = 0; i < string.length(); i++) {
			char c = string.charAt(i);

			if (escaped) {
				cur.append(c);
				escaped = false;
			} else if (c == '\\') {
				if (inQuotes) {
					cur.append('\\');
					escaped = true;
				} else {
					cur.append('\\');
				}
			} else if (c == '"') {
				inQuotes = !inQuotes;
				cur.append('"');
			} else if (c == ';' && !inQuotes) {
				out.add(cur.toString());
				cur.setLength(0);
			} else {
				cur.append(c);
			}
		}

		out.add(cur.toString());
		return out;
	}

	/**
	 * Remove a single pair of surrounding quotes if present.
	 */
	@NonNull
	private static String stripOptionalQuotes(@NonNull String string) {
		requireNonNull(string);

		if (string.length() >= 2) {
			char first = string.charAt(0), last = string.charAt(string.length() - 1);

			if ((first == '"' && last == '"') || (first == '\'' && last == '\''))
				return string.substring(1, string.length() - 1);
		}

		return string;
	}

	/**
	 * Parse host[:port] with IPv6 support: "[v6](:port)?" or "host(:port)?".
	 * Returns host (with brackets for v6) and port (nullable).
	 */
	@ThreadSafe
	private static final class HostPort {
		@NonNull
		private final String host;
		@Nullable
		private final Integer port;

		HostPort(@NonNull String host,
						 @Nullable Integer port) {
			this.host = host;
			this.port = port;
		}

		@NonNull
		public String getHost() {
			return this.host;
		}

		@NonNull
		public Optional<@NonNull Integer> getPort() {
			return Optional.ofNullable(this.port);
		}
	}

	@NonNull
	private static Optional<@NonNull HostPort> parseForwardedHostPort(@Nullable String input) {
		input = trimAggressivelyToNull(input);

		if (input == null)
			return Optional.empty();

		input = stripOptionalQuotes(input);

		if (!HostHeaderValidator.isValidHostHeaderValue(input))
			return Optional.empty();

		return parseHostPort(input);
	}

	@NonNull
	private static Optional<@NonNull HostPort> parseHostPort(@Nullable String input) {
		return parseHostPort(input, true);
	}

	@NonNull
	private static Optional<@NonNull HostPort> parseHostPort(@Nullable String input, boolean stripQuotes) {
		input = trimAggressivelyToNull(input);

		if (input == null)
			return Optional.empty();

		if (stripQuotes)
			input = stripOptionalQuotes(input);

		if (input.startsWith("[")) {
			int close = input.indexOf(']');

			if (close > 0) {
				String core = input.substring(1, close); // IPv6 literal without brackets
				String rest = input.substring(close + 1); // maybe ":port"
				String host = "[" + core + "]";
				Integer port = null;

				if (rest.startsWith(":")) {
					String ps = trimAggressivelyToNull(rest.substring(1));
					if (ps != null) {
						try {
							port = Integer.parseInt(ps, 10);
						} catch (Exception ignored) {
							// Nothing to do
						}
					}
				}

				return Optional.of(new HostPort(host, port));
			}
		}

		int colon = input.indexOf(':');

		if (colon > 0 && input.indexOf(':', colon + 1) == -1) {
			// exactly one ':' -> host:port (IPv4/hostname)
			String h = trimAggressivelyToNull(input.substring(0, colon));
			String ps = trimAggressivelyToNull(input.substring(colon + 1));
			Integer p = null;

			if (ps != null) {
				try {
					p = Integer.parseInt(ps, 10);
				} catch (Exception ignored) {
					// Nothing to do
				}
			}
			if (h != null)
				return Optional.of(new HostPort(h, p));
		}

		// no port
		return Optional.of(new HostPort(input, null));
	}

	// Is path "/" or "/" followed by nonempty segments other than "." and ".."? Then removeDotSegments
	// would return it unchanged: no segment is dropped or popped, and there is no "//" or trailing '/'.
	private static boolean hasOnlyPlainSegments(@NonNull String path) {
		int length = path.length();

		if (length == 0 || path.charAt(0) != '/')
			return false;

		if (length == 1)
			return true;

		int segmentStart = 1;

		for (int i = 1; i <= length; i++) {
			if (i < length && path.charAt(i) != '/')
				continue;

			int segmentLength = i - segmentStart;

			if (segmentLength == 0)
				return false;

			if (path.charAt(segmentStart) == '.'
					&& (segmentLength == 1 || (segmentLength == 2 && path.charAt(segmentStart + 1) == '.')))
				return false;

			segmentStart = i + 1;
		}

		return true;
	}

	@NonNull
	private static String removeDotSegments(@NonNull String path) {
		requireNonNull(path);

		if (hasOnlyPlainSegments(path))
			return path;

		Deque<String> stack = new ArrayDeque<>();

		for (String seg : path.split("/", -1)) {
			if (seg.isEmpty() || ".".equals(seg))
				continue;

			if ("..".equals(seg)) {
				if (!stack.isEmpty())
					stack.removeLast();
			} else {
				stack.addLast(seg);
			}
		}

		return "/" + String.join("/", stack);
	}
}
