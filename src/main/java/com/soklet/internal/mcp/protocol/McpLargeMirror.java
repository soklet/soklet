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

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Request-local bytes for the closed, mirrored typed-result shape. Every
 * variable token comes from the stock bounded codec. No bytes from callers
 * are accepted or returned by reference.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpLargeMirror {
	private static final int MINIMUM_BYTES = 1_024;
	private static final int MAXIMUM_RETAINED_BYTES = 256 * 1_024;
	// Above this size the raw and quoted text can never both fit in the cap.
	static final int MINIMUM_SIZED_BYTES = MAXIMUM_RETAINED_BYTES / 2;
	private static final int WRAPPER_NODES = 1_024;
	@NonNull
	private static final McpJsonLimits LIMITS = McpJsonLimits.productionDefaults();
	// Both structuredContent and _meta have the response and result as ancestors.
	// Reserve nine nodes for the fixed envelope, ID and content block together.
	@NonNull
	private static final McpJsonCodec VALUE = bounded(LIMITS.maximumNodeCount() - WRAPPER_NODES);
	@NonNull
	private static final McpJsonCodec METADATA = bounded(WRAPPER_NODES - 9);
	private static final byte @NonNull [] START = ascii("{\"jsonrpc\":\"2.0\",\"id\":");
	private static final byte @NonNull [] RESULT = ascii(",\"result\":");
	private static final byte @NonNull [] CONTENT = ascii("{\"content\":[{\"type\":\"text\",\"text\":");
	private static final byte @NonNull [] STRUCTURED = ascii("}],\"structuredContent\":");
	private static final byte @NonNull [] COMPLETE = ascii(",\"resultType\":\"complete\"");
	private static final byte @NonNull [] META = ascii(",\"_meta\":");

	@NonNull
	private final McpJsonObject fields;
	@NonNull
	private final McpJsonObject fallback;
	private final byte @NonNull [] raw;
	private final byte @NonNull [] quoted;

	record Prepared(@NonNull String text, @Nullable McpLargeMirror large) {}

	private McpLargeMirror(@NonNull McpJsonObject fallback, @NonNull McpJsonString text,
			byte @NonNull [] raw, byte @NonNull [] quoted) {
		this.fallback = fallback;
		this.raw = raw;
		this.quoted = quoted;
		var block = new LinkedHashMap<String, McpJsonValue>();
		block.put("type", new McpJsonString("text"));
		block.put("text", text);
		var members = new LinkedHashMap<>(fallback.members());
		members.put("content", new McpJsonArray(List.of(new McpJsonObject(block))));
		this.fields = new McpJsonObject(members);
	}

	@NonNull
	McpJsonObject fields() {
		return fields;
	}

	@NonNull
	McpJsonObject fallback() {
		return fallback;
	}

	@Nullable
	static Prepared prepare(@NonNull McpJsonObject fields) {
		return prepare(fields, 0);
	}

	@Nullable
	static Prepared prepare(@NonNull McpJsonObject fields, int validatedBytes) {
		var members = fields.members();
		var value = members.get("structuredContent");
		if (value == null || members.size() != 2
				|| !(members.get("content") instanceof McpJsonArray blocks)
				|| !blocks.values().isEmpty()
				|| !members.keySet().iterator().next().equals("content"))
			return null;
		try {
			// The mirror needs this exact spelling even below the cutoff.
			byte[] raw = validatedBytes >= MINIMUM_SIZED_BYTES
					? VALUE.toUtf8Bytes(value, validatedBytes) : VALUE.toUtf8Bytes(value);
			String canonical = new String(raw, StandardCharsets.UTF_8);
			// Quoting the JSON adds at least the two surrounding quotes.
			if (raw.length < MINIMUM_BYTES || raw.length > (MAXIMUM_RETAINED_BYTES - 2) / 2)
				return new Prepared(canonical, null);
			var text = new McpJsonString(canonical);
			byte[] quoted = VALUE.toUtf8Bytes(text);
			if (quoted.length > MAXIMUM_RETAINED_BYTES - raw.length)
				return new Prepared(canonical, null);
			if (CONTENT.length + quoted.length + STRUCTURED.length + raw.length + 1
					> LIMITS.maximumOutputBytes())
				return new Prepared(canonical, null);
			return new Prepared(canonical, new McpLargeMirror(fields, text, raw, quoted));
		} catch (IllegalArgumentException tightBudget) {
			// Let the ordinary preflight decide whether the optional mirror fits.
			return null;
		}
	}

	byte @Nullable [] tryEncode(McpJsonRpcMessage.@NonNull ResultResponse response,
			@NonNull McpJsonCodec codec) {
		if (!com.soklet.internal.ObjectIdentity.sameInstance(response.result().largeMirror(), this)
				|| !response.extensionFields().members().isEmpty() || !compatible(codec.limits()))
			return null;
		try {
			var metadata = response.result().metadata().orElse(null);
			byte[] id = codec.toUtf8Bytes(response.id().toJsonValue());
			byte[] meta = metadata == null || metadata.isEmpty() ? null
					: METADATA.toUtf8Bytes(metadata.toJsonObject());
			int size = START.length + id.length + RESULT.length + CONTENT.length
					+ quoted.length + STRUCTURED.length + raw.length + COMPLETE.length
					+ (meta == null ? 0 : META.length + meta.length) + 2;
			if (size > LIMITS.maximumOutputBytes())
				return null;

			byte[] out = new byte[size];
			int at = copy(out, 0, START);
			at = copy(out, at, id);
			at = copy(out, at, RESULT);
			at = copy(out, at, CONTENT);
			at = copy(out, at, quoted);
			at = copy(out, at, STRUCTURED);
			at = copy(out, at, raw);
			at = copy(out, at, COMPLETE);
			if (meta != null) {
				at = copy(out, at, META);
				at = copy(out, at, meta);
			}
			out[at++] = '}';
			out[at] = '}';
			return out;
		} catch (IllegalArgumentException tightBudget) {
			return null;
		}
	}

	// The fields already include their object braces. Inserting resultType
	// and optional metadata changes only the bytes before the closing brace.
	static int envelopeBytes(McpJsonRpcMessage.@NonNull ResultResponse response,
			@NonNull McpJsonCodec codec, int fields) {
		if (!response.extensionFields().members().isEmpty() || !compatible(codec.limits()))
			return 0;
		try {
			var metadata = response.result().metadata().orElse(null);
			int meta = metadata == null || metadata.isEmpty() ? 0
					: META.length + METADATA.validatedByteCount(metadata.toJsonObject());
			int size = START.length + codec.validatedByteCount(response.id().toJsonValue())
					+ RESULT.length + fields + COMPLETE.length + meta + 1;
			return size <= LIMITS.maximumOutputBytes() ? size : 0;
		} catch (IllegalArgumentException tightBudget) {
			return 0;
		}
	}

	private static boolean compatible(@NonNull McpJsonLimits other) {
		return other.maximumNestingDepth() == LIMITS.maximumNestingDepth()
				&& other.maximumTokenLengthInCharacters() == LIMITS.maximumTokenLengthInCharacters()
				&& other.maximumStringLengthInCharacters() == LIMITS.maximumStringLengthInCharacters()
				&& other.maximumNumberLengthInCharacters() == LIMITS.maximumNumberLengthInCharacters()
				&& other.maximumExponentMagnitude() == LIMITS.maximumExponentMagnitude()
				&& other.maximumNodeCount() == LIMITS.maximumNodeCount()
				&& other.maximumOutputBytes() == LIMITS.maximumOutputBytes();
	}

	@NonNull
	private static McpJsonCodec bounded(int nodes) {
		return new McpJsonCodec(new McpJsonLimits(LIMITS.maximumInputBytes(),
				LIMITS.maximumNestingDepth() - 2, LIMITS.maximumTokenLengthInCharacters(),
				LIMITS.maximumStringLengthInCharacters(), LIMITS.maximumNumberLengthInCharacters(),
				LIMITS.maximumExponentMagnitude(), nodes, LIMITS.maximumOutputBytes()));
	}

	private static byte @NonNull [] ascii(@NonNull String s) {
		return s.getBytes(StandardCharsets.US_ASCII);
	}

	private static int copy(byte @NonNull [] out, int offset, byte @NonNull [] bytes) {
		System.arraycopy(bytes, 0, out, offset, bytes.length);
		return offset + bytes.length;
	}
}
