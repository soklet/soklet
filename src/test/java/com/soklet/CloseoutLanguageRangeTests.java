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

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloseoutLanguageRangeTests {

	@Test
	void emptyListMembersDoNotDiscardValidPreferences() {
		for (String value : List.of("en,,fr", ",en, \t,fr,", " \t,en,fr, \t"))
			assertEquals(List.of(Locale.ENGLISH, Locale.FRENCH),
					Utilities.extractLocalesFromAcceptLanguageHeaderValue(value), value);
		assertEquals(List.of(Locale.FRENCH, Locale.ENGLISH),
				Utilities.extractLocalesFromAcceptLanguageHeaderValue(",en;q=0.5,,fr;q=1,"));
	}

	@Test
	void emptyMembersPreserveWeightsAndDeduplication() {
		assertEquals(List.of(Locale.FRENCH),
				Utilities.extractLocalesFromAcceptLanguageHeaderValue("en;q=0,,fr,fr;q=0.5,"));
		assertTrue(Utilities.extractLocalesFromAcceptLanguageHeaderValue(", \t,,").isEmpty());
		assertTrue(Utilities.extractLocalesFromAcceptLanguageHeaderValue("fr,,x_bad,en").isEmpty());
	}

	@Test
	void repeatedPhysicalHeadersPreserveBothRequestViews() {
		Request request = Request.withPath(HttpMethod.GET, "/")
				.headers(Map.of("Accept-Language", List.of("en,", " \t", ",fr"))).build();
		assertEquals(List.of(Locale.ENGLISH, Locale.FRENCH), request.getLocales());
		assertEquals(List.of("en", "fr"), request.getLanguageRanges().stream()
				.map(Locale.LanguageRange::getRange).toList());
	}

	@Test
	void emptyMembersCannotBypassExistingWorkBounds() {
		assertEquals(List.of(Locale.ENGLISH),
				Utilities.extractLocalesFromAcceptLanguageHeaderValue(",".repeat(31) + "en"));
		assertTrue(Utilities.extractLocalesFromAcceptLanguageHeaderValue(",".repeat(32) + "en").isEmpty());
		assertTrue(Utilities.extractLocalesFromAcceptLanguageHeaderValue(" ".repeat(4_096) + "en").isEmpty());
	}

	@Test
	void blankPhysicalFieldsCountTowardBothHttpBounds() {
		List<String> fields = new java.util.ArrayList<>(java.util.Collections.nCopies(31, ""));
		fields.add("en");
		Request accepted = request(fields);
		assertEquals(List.of(new Locale.LanguageRange("en")), accepted.getLanguageRanges());
		assertEquals(List.of(Locale.ENGLISH), accepted.getLocales());
		fields.add("");
		for (List<String> tooMany : List.of(fields, List.of(String.join(",", fields)),
				List.of("", "en" + " ".repeat(4_090) + ";q=1"))) {
			Request request = request(tooMany);
			assertTrue(request.getLocales().isEmpty());
			assertTrue(request.getLanguageRanges().isEmpty());
		}
		assertEquals(List.of(Locale.ENGLISH), request(List.of("", "en" + " ".repeat(4_089) + ";q=1")).getLocales());
	}

	@Test
	void optionalWhitespaceAndWeightsAreHandledConsistentlyAcrossTransports() {
		List<String> fields = List.of("fr\t;\tq=0.75, de; Q=1.000", "en;q=0.");
		Request request = request(fields);
		assertEquals(List.of(Locale.GERMAN, Locale.FRENCH), request.getLocales());
		assertEquals(List.of(new Locale.LanguageRange("de"), new Locale.LanguageRange("fr", 0.75),
				new Locale.LanguageRange("en", 0)), request.getLanguageRanges());
		assertEquals(request.getLanguageRanges(), McpLocaleSupport.boundedLanguageRanges(fields));

		for (String malformed : List.of("e n", "e\tn", "en;q=0 1", "en; q= 1", "en;q =0.5",
				"en;q=1.001", "en;q=0.0000", "en;q=.5", "en;q=0.1e1", "en;q=0x1.0p0")) {
			List<String> values = List.of("fr", malformed);
			assertTrue(request(values).getLanguageRanges().isEmpty(), malformed);
			assertTrue(request(values).getLocales().isEmpty(), malformed);
			assertTrue(McpLocaleSupport.boundedLanguageRanges(values).isEmpty(), malformed);
			assertTrue(Utilities.extractLocalesFromAcceptLanguageHeaderValue(String.join(",", values)).isEmpty(), malformed);
		}
	}

	private static Request request(List<String> values) {
		return Request.withPath(HttpMethod.GET, "/").headers(Map.of("Accept-Language", values)).build();
	}
}
