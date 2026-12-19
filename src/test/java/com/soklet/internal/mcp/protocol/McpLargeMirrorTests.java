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

package com.soklet.internal.mcp.protocol;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class McpLargeMirrorTests {
	private static final McpJsonCodec JSON = new McpJsonCodec(McpJsonLimits.productionDefaults());
	private static final McpJsonRpcEnvelopeCodec ENVELOPE = new McpJsonRpcEnvelopeCodec(JSON);
	private static final McpJsonRpcId ID = new McpJsonRpcId.StringId("price\n\"海");
	private static final McpJsonObject EMPTY = McpJsonObject.empty();

	@Test
	public void outputSizeHintsNeverChangeBytesOrRelaxValidation() {
		var value = new McpJsonString("€\n\"\\海".repeat(20_000));
		byte[] expected = JSON.toUtf8Bytes(value);
		Assertions.assertEquals(expected.length, JSON.validatedByteCount(value));
		for (int hint : new int[]{-1, 0, 1, expected.length - 1, expected.length, expected.length + 1, Integer.MAX_VALUE})
			Assertions.assertArrayEquals(expected, JSON.toUtf8Bytes(value, hint));
		var small = new McpJsonCodec(new McpJsonLimits(65_536, 128, 16_384, 16_384, 512, 10_000, 16_384, 256));
		var tooLarge = new McpJsonString("x".repeat(255));
		Assertions.assertThrows(IllegalArgumentException.class, () -> small.toUtf8Bytes(tooLarge, 256));
		Assertions.assertThrows(IllegalArgumentException.class, () -> small.validatedByteCount(tooLarge));
	}

	@Test
	public void largeEnvelopesCountEscapedIdsAndMetadataAndDiscardStaleSizes() {
		var value = new McpJsonString("á".repeat(70_000));
		Map<String, McpJsonValue> original = new LinkedHashMap<>();
		original.put("content", new McpJsonArray(List.of()));
		original.put("structuredContent", value);
		var fallback = new McpJsonObject(original);
		var prepared = McpLargeMirror.prepare(fallback, JSON.validatedByteCount(value));
		Assertions.assertNotNull(prepared);
		Assertions.assertNull(prepared.large());
		var text = new McpJsonObject(Map.of("type", new McpJsonString("text"), "text", new McpJsonString(prepared.text())));
		var fields = new McpJsonObject(Map.of("structuredContent", value, "content", new McpJsonArray(List.of(text))));
		var result = McpWireResult.completeWithCompatibilityMirror(fields, fallback, Optional.empty(), JSON.validatedByteCount(fields));
		var merged = McpWireResult.withServerInformation(result, Optional.of(McpImplementationMetadata.withNameAndVersion("café", "1")));
		for (var candidate : List.of(result, merged)) {
			var response = new McpJsonRpcMessage.ResultResponse(ID, candidate, EMPTY);
			byte[] expected = JSON.toUtf8Bytes(response.toJsonObject());
			Assertions.assertEquals(expected.length, McpLargeMirror.envelopeBytes(response, JSON, candidate.fieldBytes()));
			Assertions.assertArrayEquals(expected, ENVELOPE.encode(response));
			var extended = new McpJsonRpcMessage.ResultResponse(ID, candidate, new McpJsonObject(Map.of("extra", McpJsonBoolean.TRUE)));
			Assertions.assertEquals(0, McpLargeMirror.envelopeBytes(extended, JSON, candidate.fieldBytes()));
			Assertions.assertArrayEquals(JSON.toUtf8Bytes(extended.toJsonObject()), ENVELOPE.encode(extended));
			Assertions.assertEquals(0, candidate.withoutCompatibilityMirror().orElseThrow().fieldBytes());
			Assertions.assertEquals(0, McpWireResult.withPrecomputedJsonObject(candidate, fallback).fieldBytes());
		}
	}

	@Test
	public void reuseDependsOnUtf8BytesAndIncludesTheQuotedSpellingInTheCap() {
		assertRetention("x".repeat(1_021), 1_023, 1_027, false);
		assertRetention("é".repeat(511), 1_024, 1_028, true);

		// The last two strings have the same UTF-8 length. Escaping the newline
		// in the mirror pushes only the second one past the combined 256 KiB cap.
		assertRetention("x".repeat(131_065) + "\n", 131_069, 131_074, true);
		assertRetention("x".repeat(131_068), 131_070, 131_074, true);
		assertRetention("x".repeat(131_066) + "\n", 131_070, 131_075, false);
		assertRetention("x".repeat(131_070), 131_072, 131_076, false);
	}

	@Test
	public void reusedBytesMatchTheOrdinaryWriterWithAndWithoutServerMetadata() {
		McpLargeMirror mirror = mirror();
		McpWireResult result = McpWireResult.withLargeMirror(mirror, Optional.empty());
		assertReusable(result, ID);

		McpResultMetadata metadata = new McpResultMetadata(Optional.empty(),
				new McpJsonObject(Map.of("example.com/tag", new McpJsonString("a\t\"b"))));
		McpWireResult merged = McpWireResult.withServerInformation(
				McpWireResult.withLargeMirror(mirror, Optional.of(metadata)),
				Optional.of(McpImplementationMetadata.withNameAndVersion("shop", "1")));
		assertReusable(merged, new McpJsonRpcId.IntegerId(new BigInteger("-12345678901234567890")));
	}

	@Test
	public void replacingOrOmittingTheMirrorDiscardsItsBytes() {
		McpLargeMirror mirror = mirror();
		McpWireResult result = McpWireResult.withLargeMirror(mirror, Optional.empty());
		McpWireResult unmirrored = result.withoutCompatibilityMirror().orElseThrow();
		Assertions.assertEquals(mirror.fallback(), unmirrored.fields());
		McpJsonObject replacement = new McpJsonObject(Map.of("localized", new McpJsonString("海")));
		McpWireResult localized = McpWireResult.withPrecomputedJsonObject(result, replacement);

		for (McpWireResult changed : List.of(unmirrored, localized)) {
			Assertions.assertNull(changed.largeMirror());
			assertOrdinary(mirror, new McpJsonRpcMessage.ResultResponse(ID, changed, EMPTY));
		}
	}

	@Test
	public void openEnvelopesAndLargeMetadataUseTheOrdinaryWriter() {
		McpLargeMirror mirror = mirror();
		McpWireResult result = McpWireResult.withLargeMirror(mirror, Optional.empty());
		McpJsonObject extensions = new McpJsonObject(Map.of("extra", McpJsonBoolean.TRUE));
		assertOrdinary(mirror, new McpJsonRpcMessage.ResultResponse(ID, result, extensions));

		// Valid for the whole envelope, but too many nodes for the metadata reservation.
		McpJsonObject values = new McpJsonObject(Map.of("example.com/items",
				new McpJsonArray(Collections.nCopies(1_024, McpJsonNull.INSTANCE))));
		McpWireResult withMetadata = McpWireResult.withLargeMirror(mirror,
				Optional.of(new McpResultMetadata(Optional.empty(), values)));
		assertOrdinary(mirror, new McpJsonRpcMessage.ResultResponse(ID, withMetadata, EMPTY));
	}

	@Test
	public void cachedFragmentsCannotBypassTheActiveOutputLimit() {
		McpLargeMirror mirror = mirror();
		McpWireResult result = McpWireResult.withLargeMirror(mirror, Optional.empty());
		McpJsonRpcMessage.ResultResponse response = new McpJsonRpcMessage.ResultResponse(ID, result, EMPTY);
		McpJsonCodec small = new McpJsonCodec(new McpJsonLimits(
				65_536, 128, 16_384, 16_384, 512, 10_000, 16_384, 256));
		Assertions.assertNull(mirror.tryEncode(response, small));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> new McpJsonRpcEnvelopeCodec(small).encode(response));
	}

	private static void assertRetention(String value, int rawBytes, int quotedBytes, boolean retained) {
		McpJsonString input = new McpJsonString(value);
		McpLargeMirror.Prepared prepared = prepare(input);
		Assertions.assertEquals(rawBytes, JSON.toUtf8Bytes(input).length);
		Assertions.assertEquals(JSON.toJson(input), prepared.text());
		Assertions.assertEquals(quotedBytes, JSON.toUtf8Bytes(new McpJsonString(prepared.text())).length);
		Assertions.assertEquals(retained, prepared.large() != null);
	}

	private static McpLargeMirror mirror() {
		McpJsonObject value = new McpJsonObject(Map.of("price",
				new McpJsonString("€\n\"\\海".repeat(256))));
		McpLargeMirror mirror = prepare(value).large();
		Assertions.assertNotNull(mirror);
		return mirror;
	}

	private static McpLargeMirror.Prepared prepare(McpJsonValue value) {
		Map<String, McpJsonValue> fields = new LinkedHashMap<>();
		fields.put("content", new McpJsonArray(List.of()));
		fields.put("structuredContent", value);
		McpLargeMirror.Prepared prepared = McpLargeMirror.prepare(new McpJsonObject(fields));
		Assertions.assertNotNull(prepared);
		return prepared;
	}

	private static void assertReusable(McpWireResult result, McpJsonRpcId id) {
		McpJsonRpcMessage.ResultResponse response = new McpJsonRpcMessage.ResultResponse(id, result, EMPTY);
		byte[] expected = JSON.toUtf8Bytes(response.toJsonObject());
		Assertions.assertArrayEquals(expected, result.largeMirror().tryEncode(response, JSON));
		byte[] first = ENVELOPE.encode(response);
		Assertions.assertArrayEquals(expected, first);
		java.util.Arrays.fill(first, (byte) 0);
		Assertions.assertArrayEquals(expected, ENVELOPE.encode(response));
	}

	private static void assertOrdinary(McpLargeMirror mirror, McpJsonRpcMessage.ResultResponse response) {
		Assertions.assertNull(mirror.tryEncode(response, JSON));
		Assertions.assertArrayEquals(JSON.toUtf8Bytes(response.toJsonObject()), ENVELOPE.encode(response));
	}
}
