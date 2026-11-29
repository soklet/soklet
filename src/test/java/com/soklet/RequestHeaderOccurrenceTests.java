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
import com.soklet.exception.IllegalRequestHeaderException;
import com.soklet.internal.microhttp.Header;
import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import org.junit.jupiter.api.Test;

import java.io.ObjectInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RequestHeaderOccurrenceTests {
	@Test
	void responseHeaderCopierCanSupplyAFallbackAfterAnUnsuccessfulComputation() {
		Response response = Response.fromStatusCode(200).copy().headers(headers -> {
			assertNull(headers.computeIfAbsent("X-Tag", name -> null));
			assertFalse(headers.containsKey("x-tag"));
			assertThrows(IllegalStateException.class, () -> headers.computeIfAbsent("X-Tag", name -> {
				throw new IllegalStateException("No tag available");
			}));
			assertTrue(headers.isEmpty());
			if (!headers.containsKey("x-tag"))
				headers.computeIfAbsent("X-TAG", name -> List.of("fallback"));
		}).finish();

		assertEquals(List.of("X-TAG"), List.copyOf(response.getHeaders().keySet()));
		assertEquals(List.of("fallback"), response.getHeaders().get("x-tag"));
	}

	@Test
	void computeIfAbsentPreservesAnExistingNullMappingAndItsSpelling() {
		LinkedCaseInsensitiveMap<String> headers = new LinkedCaseInsensitiveMap<>();
		headers.put("X-Tag", null);
		assertNull(headers.computeIfAbsent("x-tag", name -> null));
		assertThrows(IllegalStateException.class, () -> headers.computeIfAbsent("x-tag", name -> {
			throw new IllegalStateException("No tag available");
		}));
		assertTrue(headers.containsKey("X-TAG"));
		assertNull(headers.get("X-TAG"));
		assertEquals("value", headers.computeIfAbsent("x-tag", name -> "value"));
		assertEquals("value", headers.computeIfAbsent("X-TAG", name -> fail("Already present")));
		assertThrows(NullPointerException.class, () -> headers.computeIfAbsent("x-tag", null));
		assertEquals(List.of("X-Tag"), List.copyOf(headers.keySet()));
	}

	@Test
	void responseHeaderMapSerializedBySoklet400RetainsItsPublicBehavior() throws Exception {
		// Written by Response.withStatusCode(200).headers(...).build().getHeaders() on released 4.0.0.
		try (ObjectInputStream input = new ObjectInputStream(
				RequestHeaderOccurrenceTests.class.getResourceAsStream("response-headers-4.0.0.ser"))) {
			Map<?, ?> headers = (Map<?, ?>) input.readObject();
			Map<String, List<String>> expected = Map.of("Content-Type", List.of("text/plain"));
			assertEquals(expected, headers);
			assertEquals(expected.hashCode(), headers.hashCode());
			assertEquals(List.of("text/plain"), headers.get("content-type"));
			assertThrows(UnsupportedOperationException.class, headers::clear);
		}
	}

	@Test
	void headerMapHashMatchesTheExposedEntriesAndOrdinaryMaps() {
		Map<String, List<String>> standard = Map.of("Content-Type", List.of("text/plain"));
		for (Map<String, List<String>> actual : List.of(
				Request.withRawUrl(HttpMethod.GET, "/").microhttpHeaders(List.of(new Header("Content-Type", "text/plain"))).build().getHeaders(),
				Request.withPath(HttpMethod.GET, "/").headers(standard).build().getHeaders(),
				Response.withStatusCode(200).headers(standard).build().getHeaders(),
				MarshaledResponse.withStatusCode(200).headers(standard).build().getHeaders(),
				SseHandshakeResult.Accepted.builder().headers(standard).build().getHeaders())) {
			assertEquals(List.of("text/plain"), actual.get("CONTENT-type"));
			assertTrue(actual.containsKey("CONTENT-type"));
			assertEquals(standard.keySet(), actual.keySet());
			assertTrue(new HashSet<>(List.of(actual.keySet())).contains(standard.keySet()));
			assertEquals(standard, actual);
			assertEquals(actual, standard);
			assertEquals(actual.entrySet().hashCode(), actual.hashCode());
			assertTrue(new HashSet<>(List.of(standard)).contains(actual));
			assertTrue(new HashSet<>(List.of(actual)).contains(standard));

			Map<String, List<String>> lowercase = Response.withStatusCode(200)
					.headers(Map.of("content-type", List.of("text/plain"))).build().getHeaders();
			assertNotEquals(actual, lowercase);
			assertNotEquals(lowercase, actual);
			assertNotEquals(lowercase.keySet(), actual.keySet());
			assertNotEquals(actual.keySet(), lowercase.keySet());
			assertEquals(Utilities.normalizeHeaderNames(standard), Utilities.normalizeHeaderNames(lowercase));
		}
	}

	@Test
	void headerFieldsHaveSymmetricCaseInsensitiveEqualityAndKeepOccurrences() {
		List<String> occurrences = List.of("a,b", "a,b", "");
		Map<String, List<String>> input = Map.of("X-Test", occurrences);
		Request request = Request.withPath(HttpMethod.GET, "/").headers(input).build();
		Map<String, List<String>> ordinary = new LinkedHashMap<>(Map.of("x-test", occurrences));
		// AbstractMap.equals looks up each key in the other map; Soklet compares exposed entries.
		assertTrue(ordinary.equals(request.getHeaders()));
		assertFalse(request.getHeaders().equals(ordinary));
		assertEquals(List.of("X-Test"), List.copyOf(request.getHeaders().keySet()));

		Headers expected = Headers.fromMap(ordinary);
		ordinary.clear();
		List<Header> lines = List.of(new Header("X-Test", "a,b"), new Header("x-test", "a,b"), new Header("X-TEST", ""));
		for (Headers fields : List.of(request.getHeaderFields(),
				Request.withRawUrl(HttpMethod.GET, "/").microhttpHeaders(lines).build().getHeaderFields(),
				Response.withStatusCode(200).headers(input).build().getHeaderFields(),
				MarshaledResponse.withStatusCode(200).headers(input).build().getHeaderFields(),
				SseHandshakeResult.Accepted.builder().headers(input).build().getHeaderFields(),
				McpAdmissionRejection.withStatusCodeAndError(400, McpJsonRpcError.fromInvalidParameters("Invalid"))
						.headers(input).build().getHeaderFields())) {
			assertTrue(fields.contains("X-TEST"));
			assertFalse(fields.contains("absent"));
			assertEquals(List.of(), fields.get("absent"));
			assertEquals(occurrences, fields.get("X-tEsT"));
			assertEquals(List.of("x-test"), List.copyOf(fields.asMap().keySet()));
			assertEquals(expected, fields);
			assertEquals(fields, expected);
			assertTrue(Set.of(fields).contains(expected));
			assertEquals(Map.of("x-test", occurrences), fields.asMap());
			assertFalse(fields.asMap().containsKey("X-Test"));
			assertThrows(UnsupportedOperationException.class, fields.asMap()::clear);
			assertThrows(UnsupportedOperationException.class, () -> fields.get("x-test").clear());
		}
	}

	@Test
	void headerFieldsSnapshotCaseVariantsAndDistinguishAnEmptyFieldList() {
		var values = new ArrayList<>(List.of("first"));
		Map<String, List<String>> source = new LinkedHashMap<>();
		source.put("X-Example", values);
		source.put("X-Empty", List.of());
		source.put("x-example", List.of("second"));
		Headers fields = Headers.fromMap(source);
		values.clear();
		source.clear();
		assertEquals(List.of("x-example", "x-empty"), List.copyOf(fields.asMap().keySet()));
		assertEquals(List.of("first", "second"), fields.get("X-Example"));
		assertTrue(fields.contains("x-EMPTY"));
		assertEquals(List.of(), fields.get("X-Empty"));
		assertNotEquals(fields, Headers.fromMap(Map.of("x-example", List.of("second", "first"), "x-empty", List.of())));
	}

	@Test
	void normalizedHeaderKeysCombineCaseVariantsAndSnapshotOrderedValues() {
		Map<String, List<String>> source = new LinkedHashMap<>();
		List<String> first = new ArrayList<>(List.of("one", "one"));
		source.put("X-Test", first);
		source.put("x-test", List.of("TWO"));
		source.put("X-Empty", List.of());
		Map<String, List<String>> key = Utilities.normalizeHeaderNames(source);
		first.clear();
		source.clear();
		Map<String, List<String>> expected = Map.of("x-test", List.of("one", "one", "TWO"), "x-empty", List.of());
		assertEquals(expected, key);
		assertEquals(List.of("x-test", "x-empty"), List.copyOf(key.keySet()));
		assertTrue(new HashSet<>(List.of(key)).contains(expected));
		assertThrows(UnsupportedOperationException.class, key::clear);
		assertThrows(UnsupportedOperationException.class, () -> key.get("x-test").clear());
	}

	@Test
	void everyHeaderKeepsOneValuePerPhysicalFieldIncludingCommasAndEmptyValues() {
		for (String name : List.of("Accept", "Accept-Encoding", "Accept-Language", "Cache-Control", "Pragma", "Vary",
				"Connection", "Transfer-Encoding", "Upgrade", "Allow", "Via", "Warning", "Authorization", "Cookie", "Set-Cookie", "X-Custom")) {
			String value = "first, second=\"quoted,comma\", first";
			Map<String, List<String>> headers = Utilities.extractHeadersFromRawHeaderLines(List.of(
					name + ": " + value, name + ": " + value, name + ":\t "));
			assertEquals(List.of(value, value, ""), headers.get(name), name);
			assertThrows(UnsupportedOperationException.class, () -> headers.get(name).add("extra"));
			assertThrows(UnsupportedOperationException.class, headers::clear);
		}
	}

	@Test
	void repeatedFieldsKeepTheirFirstSpellingAndPosition() {
		List<Header> fields = List.of(new Header("X-First", "one"), new Header("X-Second", ""),
				new Header("x-first", "two"), new Header("X-Third", "three"), new Header("X-FIRST", ""));
		for (Map<String, List<String>> headers : List.of(
				Request.withRawUrl(HttpMethod.GET, "/").microhttpHeaders(fields).build().getHeaders(),
				Utilities.extractHeadersFromRawHeaderLines(List.of("X-First: one", "X-Second:", "x-first: two",
						"X-Third: three", "X-FIRST:")))) {
			assertEquals(List.of("X-First", "X-Second", "X-Third"), List.copyOf(headers.keySet()));
			assertEquals(List.of("one", "two", ""), headers.get("x-first"));
			assertEquals(List.of(""), headers.get("x-second"));
			assertThrows(UnsupportedOperationException.class, () -> headers.get("X-First").clear());
		}
	}

	@Test
	void lazyPhysicalAccessAndMaterializationAgreeWithBothMapBuildersAndCopies() {
		List<Header> physical = List.of(new Header("Accept-Language", "en-US,en;q=0.9"),
				new Header("X-Empty", ""), new Header("X-Repeat", "one,two"), new Header("x-repeat", "one,two"));
		Map<String, List<String>> mapped = new LinkedHashMap<>();
		mapped.put("Accept-Language", List.of("en-US,en;q=0.9"));
		mapped.put("X-Empty", List.of(""));
		mapped.put("X-Repeat", List.of("one,two"));
		mapped.put("x-repeat", List.of("one,two"));
		Request request = Request.withRawUrl(HttpMethod.GET, "/").microhttpHeaders(physical).build();
		assertEquals(Optional.of("en-US,en;q=0.9"), request.getHeader("Accept-Language"));
		assertEquals(Optional.of(""), request.getHeader("X-Empty"));
		assertThrows(IllegalRequestHeaderException.class, () -> request.getHeader("X-Repeat"));
		Map<String, List<String>> materialized = request.getHeaders();
		assertEquals(List.of("one,two", "one,two"), materialized.get("X-Repeat"));
		assertEquals(List.of("accept-language", "x-empty", "x-repeat"), materialized.keySet().stream().map(name -> name.toLowerCase(Locale.ROOT)).toList());
		assertEquals(materialized, Request.withPath(HttpMethod.GET, "/").headers(mapped).build().getHeaders());
		assertEquals(materialized, Request.withRawUrl(HttpMethod.GET, "/").headers(mapped).build().getHeaders());
		assertEquals(materialized, request.copy().finish().getHeaders());
		assertEquals(Optional.of("en-US,en;q=0.9"), request.getHeader("Accept-Language"));
		assertEquals(Optional.of(""), request.getHeader("X-Empty"));
	}

	@Test
	void optionalHeaderWhitespaceIsNormalizedWithoutDiscardingObsText() {
		String value = "\u00a0literal\u00a0";
		List<Header> physical = List.of(new Header("X-Value", " \t" + value + "\t "), new Header("X-Empty", "\t "));
		Request request = Request.withRawUrl(HttpMethod.GET, "/").microhttpHeaders(physical).build();
		Request mapped = Request.withPath(HttpMethod.GET, "/")
				.headers(Map.of("X-Value", List.of(" \t" + value + "\t "), "X-Empty", List.of("\t "))).build();
		assertEquals(Optional.of(value), request.getHeader("X-Value"));
		assertEquals(Optional.of(value), mapped.getHeader("X-Value"));
		assertEquals(Optional.of(""), request.getHeader("X-Empty"));
		assertEquals(Optional.of(""), mapped.getHeader("X-Empty"));
		assertEquals(mapped.getHeaders(), request.getHeaders());
		assertEquals(List.of(value), Utilities.extractHeadersFromRawHeaderLines(List.of("X-Value: \t" + value + "\t ")).get("X-Value"));
	}

	@Test
	void emptyOccurrencesCannotHideDuplicateAuthenticationOrFramingFields() {
		for (String name : List.of("Authorization", "Content-Length", "Transfer-Encoding", "traceparent")) {
			Request request = Request.withRawUrl(HttpMethod.GET, "/")
					.microhttpHeaders(List.of(new Header(name, ""), new Header(name, "value"))).build();
			assertThrows(IllegalRequestHeaderException.class, () -> request.getHeader(name), name);
			assertEquals(List.of("", "value"), request.getHeaders().get(name), name);
			if (name.equals("traceparent"))
				assertTrue(request.getTraceContext().isEmpty());
		}
	}

	@Test
	void fieldSpecificConsumersStillParseAcrossCommasAndOccurrences() {
		Request combined = Request.withRawUrl(HttpMethod.OPTIONS, "/")
				.microhttpHeaders(List.of(new Header("Accept", "text/plain;q=0.5, application/json"),
						new Header("Accept", "text/html;q=0.2"), new Header("Accept-Language", "en-US,en;q=0.9"),
						new Header("Accept-Language", "fr;q=0.5"), new Header("Origin", "https://example.com"),
						new Header("Access-Control-Request-Method", "POST"), new Header("Access-Control-Request-Headers", "X-First, X-Second"),
						new Header("Access-Control-Request-Headers", "X-Third"))).build();
		Request separated = Request.withPath(HttpMethod.OPTIONS, "/").headers(Map.of(
				"Accept", List.of("text/plain;q=0.5", "application/json", "text/html;q=0.2"),
				"Accept-Language", List.of("en-US", "en;q=0.9", "fr;q=0.5"), "Origin", List.of("https://example.com"),
				"Access-Control-Request-Method", List.of("POST"), "Access-Control-Request-Headers", List.of("X-First", "X-Second", "X-Third"))).build();
		assertFalse(combined.getMediaRanges().isEmpty());
		assertFalse(combined.getLocales().isEmpty());
		assertEquals(separated.getMediaRanges(), combined.getMediaRanges());
		assertEquals(separated.getLocales(), combined.getLocales());
		assertEquals(separated.getLanguageRanges(), combined.getLanguageRanges());
		assertEquals(Set.of("X-First", "X-Second", "X-Third"), combined.getCorsPreflight().orElseThrow().getAccessControlRequestHeaders());
	}

	@Test
	void mcpLanguagePreferencesIgnoreEmptyFieldsAndPreserveFirstOccurrenceWeights() {
		Request request = Request.withRawUrl(HttpMethod.GET, "/")
				.microhttpHeaders(List.of(new Header("Accept-Language", ""), new Header("Accept-Language", "en;q=0, fr;q=0.7"),
						new Header("Accept-Language", "\t "), new Header("Accept-Language", "en;q=1"))).build();
		List<Locale.LanguageRange> expected = List.of(new Locale.LanguageRange("fr", 0.7), new Locale.LanguageRange("en", 0));
		assertEquals(expected, McpLocaleSupport.boundedLanguageRanges(request.getHeaders().get("Accept-Language")));
		assertEquals(expected, McpLocaleSupport.boundedLanguageRanges(List.of("\t ", "en;q=0, fr;q=0.7", "", " en;q=1 \t")));
		assertEquals(List.of("", "en;q=0, fr;q=0.7", "", "en;q=1"), request.getHeaders().get("Accept-Language"));
	}

	@Test
	void sseParserAndOversizedRequestRecoveryPreservePhysicalOccurrences() throws Exception {
		DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
		String raw = "GET /events HTTP/1.1\r\nHost: example.com\r\nAccept: text/event-stream, */*\r\n"
				+ "Accept-Language: en-US,en;q=0.9\r\nX-Empty:\r\nX-Repeat: one,two\r\nX-Repeat: one,two\r\n\r\n";
		for (Request request : List.of(server.parseRequest(raw, null), server.parseTooLargeRequestForRawRequest(raw).orElseThrow())) {
			assertEquals(Optional.of("text/event-stream, */*"), request.getHeader("Accept"));
			assertEquals(Optional.of("en-US,en;q=0.9"), request.getHeader("Accept-Language"));
			assertEquals(Optional.of(""), request.getHeader("X-Empty"));
			assertEquals(List.of("one,two", "one,two"), request.getHeaders().get("X-Repeat"));
			assertThrows(IllegalRequestHeaderException.class, () -> request.getHeader("X-Repeat"));
		}
	}

	@Test
	void sseBodyHeaderValidationCannotIgnoreAnEmptyPhysicalFramingField() throws Exception {
		DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
		for (String fields : List.of("Content-Length:\r\n", "Transfer-Encoding:\r\n", "Content-Length:\r\nContent-Length: 0\r\n")) {
			Request request = server.parseRequest("GET /events HTTP/1.1\r\nHost: example.com\r\n" + fields + "\r\n", null);
			assertThrows(IllegalRequestException.class, () -> server.validateNoRequestBodyHeaders(request), fields);
		}
	}
}
