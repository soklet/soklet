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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class ConditionalRequestsTests {
	@Test
	void futureLastModifiedUsesTheEffectiveResponseTimeForEvaluationAndHeaders() {
		Instant before = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		Instant future = before.plusSeconds(86_400);
		Request request = Request.withPath(HttpMethod.GET, "/report")
				.headers(Map.of("If-Modified-Since", List.of(HttpDate.toHeaderValue(before.plusSeconds(600))))).build();
		Assertions.assertInstanceOf(ConditionalRequestResult.NotModified.class, ConditionalRequests.evaluate(request, null, future));
		Response response = ConditionalRequests.responseFor(request, null, future).orElseThrow();
		Assertions.assertEquals(304, response.getStatusCode());
		for (Map<String, List<String>> headers : List.of(response.getHeaders(), ConditionalRequests.validatorHeaders(null, future),
				ConditionalRequests.validatorHeaders(null, future, Map.of()))) {
			Instant emitted = HttpDate.fromHeaderValue(headers.get("Last-Modified").getFirst()).orElseThrow();
			Assertions.assertFalse(emitted.isBefore(before));
			Assertions.assertFalse(emitted.isAfter(Instant.now()));
		}
	}

	@Test
	void validatorsRoundTripAcrossRequestsWhileStorageClockIsAhead() throws InterruptedException {
		Instant unchangedModifiedTime = Instant.now().plus(Duration.ofDays(1));
		Map<String, List<String>> sent = ConditionalRequests.validatorHeaders(ENTITY_TAG, unchangedModifiedTime);
		List<String> date = sent.get("Last-Modified");
		List<String> tag = sent.get("ETag");

		// Replay the exact emitted headers after the HTTP date has advanced by a whole second.
		Thread.sleep(Duration.ofSeconds(1));
		Request getByDate = request(HttpMethod.GET, Map.of("If-Modified-Since", date));
		Request putByDate = request(HttpMethod.PUT, Map.of("If-Unmodified-Since", date));
		Assertions.assertTrue(ConditionalRequests.responseFor(getByDate, ENTITY_TAG, unchangedModifiedTime).isEmpty());
		Assertions.assertEquals(412, ConditionalRequests.responseFor(putByDate, ENTITY_TAG, unchangedModifiedTime)
				.orElseThrow().getStatusCode());

		Request getByTag = request(HttpMethod.GET, Map.of("If-None-Match", tag, "If-Modified-Since", date));
		Request putByTag = request(HttpMethod.PUT, Map.of("If-Match", tag, "If-Unmodified-Since", date));
		Assertions.assertEquals(304, ConditionalRequests.responseFor(getByTag, ENTITY_TAG, unchangedModifiedTime)
				.orElseThrow().getStatusCode());
		Assertions.assertTrue(ConditionalRequests.responseFor(putByTag, ENTITY_TAG, unchangedModifiedTime).isEmpty());
	}

	@Test
	public void entityTagListsAcceptHttpOptionalWhitespace() {
		for (String value : List.of("\"v1\",\t\"other\"", "\"other\"\t,\tW/\"v1\"", ",\t,\t\"v1\"\t,")) {
			Request request = request(HttpMethod.GET, Map.of("If-None-Match", List.of(value)));
			Assertions.assertEquals(304, ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED)
					.orElseThrow().getStatusCode(), value);
		}
		Request matching = request(HttpMethod.PUT, Map.of("If-Match", List.of("\"v1\",\t\"other\"")));
		Assertions.assertTrue(ConditionalRequests.responseFor(matching, ENTITY_TAG, LAST_MODIFIED).isEmpty());
		Request empty = request(HttpMethod.PUT, Map.of("If-None-Match", List.of(",\t,\t")));
		Assertions.assertTrue(ConditionalRequests.responseFor(empty, ENTITY_TAG, LAST_MODIFIED).isEmpty());
	}

	private static final EntityTag ENTITY_TAG = EntityTag.fromStrongValue("v1");
	private static final Instant LAST_MODIFIED = Instant.parse("2026-05-04T01:02:03.456Z");
	private static final String LAST_MODIFIED_HEADER_VALUE = "Mon, 04 May 2026 01:02:03 GMT";

	@Test
	public void validatorHeadersIncludeSuppliedValidators() {
		Map<String, List<String>> headers = ConditionalRequests.validatorHeaders(ENTITY_TAG, LAST_MODIFIED);

		Assertions.assertEquals(List.of("\"v1\""), headers.get("ETag"));
		Assertions.assertEquals(List.of(LAST_MODIFIED_HEADER_VALUE), headers.get("Last-Modified"));
		Assertions.assertThrows(UnsupportedOperationException.class, () -> headers.put("Cache-Control", List.of("no-cache")));
	}

	@Test
	public void validatorHeadersCanIncludeExtraMetadataHeaders() {
		Map<String, List<String>> headers = ConditionalRequests.validatorHeaders(
				ENTITY_TAG,
				LAST_MODIFIED,
				Map.of(
						"Cache-Control", List.of("private, max-age=60"),
						"Vary", List.of("Accept-Language")
				)
		);

		Assertions.assertEquals(List.of("\"v1\""), headers.get("ETag"));
		Assertions.assertEquals(List.of(LAST_MODIFIED_HEADER_VALUE), headers.get("Last-Modified"));
		Assertions.assertEquals(List.of("private, max-age=60"), headers.get("Cache-Control"));
		Assertions.assertEquals(List.of("Accept-Language"), headers.get("Vary"));
		Assertions.assertThrows(UnsupportedOperationException.class, () -> headers.put("X-Test", List.of("value")));
	}

	@Test
	public void validatorHeadersRejectControlledExtraHeaderNames() {
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.validatorHeaders(ENTITY_TAG, LAST_MODIFIED, Map.of("eTaG", List.of("\"bad\""))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.validatorHeaders(ENTITY_TAG, LAST_MODIFIED, Map.of("Last-Modified", List.of(LAST_MODIFIED_HEADER_VALUE))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.validatorHeaders(ENTITY_TAG, LAST_MODIFIED, Map.of("Content-Type", List.of("application/json"))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.validatorHeaders(ENTITY_TAG, LAST_MODIFIED, Map.of("Content-Length", List.of("0"))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.validatorHeaders(ENTITY_TAG, LAST_MODIFIED, Map.of("Transfer-Encoding", List.of("chunked"))));
	}

	@Test
	public void emptyIfMatchDoesNotBypassThePrecondition() {
		for (String value : List.of("", " ", ",", " , , ")) {
			Request request = request(HttpMethod.PUT, Map.of("If-Match", List.of(value)));
			Assertions.assertEquals(412, ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED)
					.orElseThrow().getStatusCode(), value);
		}
	}

	@Test
	public void emptyIfNoneMatchSuppressesDateFallbackWithoutBlockingMutations() {
		for (String value : List.of("", " ", ",", " , , ")) {
			for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT)) {
				Request request = request(method, Map.of("If-None-Match", List.of(value),
						"If-Modified-Since", List.of(HttpDate.toHeaderValue(LAST_MODIFIED))));
				Assertions.assertTrue(ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).isEmpty(),
						method + " " + value);
			}
		}
	}

	@Test
	public void entityTagListsIgnoreBoundedEmptyElementsAndPreserveQuotedCommas() {
		for (String value : List.of(", \"v1\", ,", "\"other,tag\",, \"v1\"", ",,\"v1\"")) {
			Request matching = request(HttpMethod.PUT, Map.of("If-Match", List.of(value)));
			Assertions.assertTrue(ConditionalRequests.responseFor(matching, ENTITY_TAG, LAST_MODIFIED).isEmpty(), value);
			Request cached = request(HttpMethod.GET, Map.of("If-None-Match", List.of(value)));
			Assertions.assertEquals(304, ConditionalRequests.responseFor(cached, ENTITY_TAG, LAST_MODIFIED)
					.orElseThrow().getStatusCode(), value);
		}
		Request excessive = request(HttpMethod.PUT,
				Map.of("If-Match", List.of(",".repeat(256) + "\"v1\"")));
		Assertions.assertEquals(412, ConditionalRequests.responseFor(excessive, ENTITY_TAG, LAST_MODIFIED)
				.orElseThrow().getStatusCode());
	}

	@Test
	public void ifNoneMatchWeakMatchForGetReturnsNotModified() {
		Request request = request(HttpMethod.GET, Map.of(
				"If-None-Match", List.of("W/\"v1\"")
		));
		Map<String, List<String>> extraHeaders = Map.of(
				"Cache-Control", List.of("private, max-age=60"),
				"Vary", List.of("Accept-Language")
		);

		Response response = ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED, extraHeaders).orElseThrow();

		Assertions.assertEquals(304, response.getStatusCode());
		Assertions.assertEquals(Optional.empty(), response.getBody());
		Assertions.assertEquals(List.of("\"v1\""), response.getHeaders().get("ETag"));
		Assertions.assertEquals(List.of(LAST_MODIFIED_HEADER_VALUE), response.getHeaders().get("Last-Modified"));
		Assertions.assertEquals(List.of("private, max-age=60"), response.getHeaders().get("Cache-Control"));
		Assertions.assertEquals(List.of("Accept-Language"), response.getHeaders().get("Vary"));
		Assertions.assertFalse(response.getHeaders().containsKey("Content-Type"));
	}

	@Test
	public void ifNoneMatchWeakMatchForMutatingMethodReturnsPreconditionFailed() {
		Request request = request(HttpMethod.PUT, Map.of(
				"If-None-Match", List.of("W/\"v1\"")
		));

		Response response = ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).orElseThrow();

		Assertions.assertEquals(412, response.getStatusCode());
		Assertions.assertEquals(Optional.empty(), response.getBody());
	}

	@Test
	public void ifMatchUsesStrongComparison() {
		Request staleRequest = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of("\"other\"")
		));
		Request weakRequest = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of("W/\"v1\"")
		));
		Request matchingRequest = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of("\"v1\"")
		));

		Assertions.assertEquals(412, ConditionalRequests.responseFor(staleRequest, ENTITY_TAG, LAST_MODIFIED).orElseThrow().getStatusCode());
		Assertions.assertEquals(412, ConditionalRequests.responseFor(weakRequest, ENTITY_TAG, LAST_MODIFIED).orElseThrow().getStatusCode());
		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(matchingRequest, ENTITY_TAG, LAST_MODIFIED));
	}

	@Test
	public void ifUnmodifiedSinceCanFailPrecondition() {
		Request request = request(HttpMethod.PUT, Map.of(
				"If-Unmodified-Since", List.of("Mon, 04 May 2026 01:02:02 GMT")
		));

		Response response = ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).orElseThrow();

		Assertions.assertEquals(412, response.getStatusCode());
	}

	@Test
	public void ifModifiedSinceCanReturnNotModifiedForGet() {
		Request request = request(HttpMethod.GET, Map.of(
				"If-Modified-Since", List.of(LAST_MODIFIED_HEADER_VALUE)
		));

		Response response = ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).orElseThrow();

		Assertions.assertEquals(304, response.getStatusCode());
	}

	@Test
	public void entityTagPreconditionsTakePrecedenceOverDatePreconditions() {
		Request ifMatchRequest = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of("\"v1\""),
				"If-Unmodified-Since", List.of("Mon, 04 May 2026 01:02:02 GMT")
		));
		Request ifNoneMatchRequest = request(HttpMethod.GET, Map.of(
				"If-None-Match", List.of("\"other\""),
				"If-Modified-Since", List.of("Mon, 04 May 2026 01:02:04 GMT")
		));

		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(ifMatchRequest, ENTITY_TAG, LAST_MODIFIED));
		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(ifNoneMatchRequest, ENTITY_TAG, LAST_MODIFIED));
	}

	@Test
	public void wildcardEntityTagConditionsAssumeRepresentationExists() {
		Request ifMatchRequest = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of("*")
		));
		Request getIfNoneMatchRequest = request(HttpMethod.GET, Map.of(
				"If-None-Match", List.of("*")
		));
		Request putIfNoneMatchRequest = request(HttpMethod.PUT, Map.of(
				"If-None-Match", List.of("*")
		));

		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(ifMatchRequest, null, null));
		Assertions.assertEquals(304, ConditionalRequests.responseFor(getIfNoneMatchRequest, null, null).orElseThrow().getStatusCode());
		Assertions.assertEquals(412, ConditionalRequests.responseFor(putIfNoneMatchRequest, null, null).orElseThrow().getStatusCode());
	}

	@Test
	public void malformedDateConditionalHeadersAreIgnored() {
		Request request = request(HttpMethod.GET, Map.of(
				"If-Modified-Since", List.of("not a date")
		));

		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED));
	}

	@Test
	public void malformedIfMatchFailsClosed() {
		Request request = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of("\"unterminated"),
				"If-Unmodified-Since", List.of("Mon, 04 May 2026 01:02:04 GMT")
		));

		Assertions.assertEquals(412, ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).orElseThrow().getStatusCode());
	}

	@Test
	public void malformedIfNoneMatchFailsClosedForUnsafeMethods() {
		Request request = request(HttpMethod.PUT, Map.of(
				"If-None-Match", List.of("\"unterminated")
		));

		Assertions.assertEquals(412, ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).orElseThrow().getStatusCode());
	}

	@Test
	public void malformedIfNoneMatchForGetSuppressesDateConditionals() {
		Request request = request(HttpMethod.GET, Map.of(
				"If-None-Match", List.of("\"unterminated"),
				"If-Modified-Since", List.of("Mon, 04 May 2026 01:02:04 GMT")
		));

		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED));
	}

	@Test
	public void repeatedEntityTagHeaderValuesAreEvaluatedAsOneConditionList() {
		List<String> headerValues = new ArrayList<>();
		headerValues.add("\"other\"");
		headerValues.add("\"v1\"");
		Request request = request(HttpMethod.GET, Map.of(
				"If-None-Match", headerValues
		));

		Response response = ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED).orElseThrow();

		Assertions.assertEquals(304, response.getStatusCode());
	}

	@Test
	public void oversizedEntityTagListsAreIgnoredForGetCacheValidation() {
		String headerValue = IntStream.rangeClosed(0, 256)
				.mapToObj(index -> "\"v" + index + "\"")
				.collect(Collectors.joining(","));
		Request request = request(HttpMethod.GET, Map.of(
				"If-None-Match", List.of(headerValue)
		));

		Assertions.assertEquals(Optional.empty(), ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED));
	}

	@Test
	public void oversizedEntityTagListsFailClosedForUnsafePreconditions() {
		String headerValue = IntStream.rangeClosed(0, 256)
				.mapToObj(index -> "\"v" + index + "\"")
				.collect(Collectors.joining(","));
		Request ifMatchRequest = request(HttpMethod.PUT, Map.of(
				"If-Match", List.of(headerValue)
		));
		Request ifNoneMatchRequest = request(HttpMethod.PUT, Map.of(
				"If-None-Match", List.of(headerValue)
		));

		Assertions.assertEquals(412, ConditionalRequests.responseFor(ifMatchRequest, ENTITY_TAG, LAST_MODIFIED).orElseThrow().getStatusCode());
		Assertions.assertEquals(412, ConditionalRequests.responseFor(ifNoneMatchRequest, ENTITY_TAG, LAST_MODIFIED).orElseThrow().getStatusCode());
	}

	@Test
	public void extraHeadersRejectControlledHeaderNames() {
		Request request = request(HttpMethod.GET, Map.of(
				"If-None-Match", List.of("\"v1\"")
		));

		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED, Map.of("eTaG", List.of("\"bad\""))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED, Map.of("Last-Modified", List.of(LAST_MODIFIED_HEADER_VALUE))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED, Map.of("Content-Type", List.of("application/json"))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED, Map.of("Content-Length", List.of("0"))));
		Assertions.assertThrows(IllegalArgumentException.class, () ->
				ConditionalRequests.responseFor(request, ENTITY_TAG, LAST_MODIFIED, Map.of("Transfer-Encoding", List.of("chunked"))));
	}

	private static Request request(HttpMethod httpMethod,
																 Map<String, List<String>> headers) {
		return Request.withPath(httpMethod, "/conditional")
				.headers(headers)
				.build();
	}
}
