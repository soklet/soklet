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

import com.google.errorprone.annotations.CheckReturnValue;
import com.soklet.internal.mcp.protocol.McpTaskOriginPersistedStateCodec;
import com.soklet.internal.mcp.schema.McpRuntimeToolOutputSchemaBridge;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * Immutable, non-wire origin of one MCP task-augmented operation.
 *
 * <p>Soklet makes an invocation-scoped {@link McpTaskCreationContext} available before
 * invoking a task-capable handler and derives this value only if application
 * code requests it or the invocation produces a task handle. The persisted
 * state is versioned framework data that lets a later request, potentially
 * handled by another process or deployment generation, recover the original
 * endpoint, operation, validated arguments, and output contract. It is
 * intentionally opaque so later Tasks revisions can add origin data without
 * widening this Java API.
 *
 * <p>An application that returns a task handle must store this complete value
 * atomically with its durable work description. Its configured
 * {@link McpTaskManager} must return a semantically equal origin with every
 * snapshot of that task. Persist the exact text returned by
 * {@link #toPersistedString()} byte-for-byte in an opaque text or binary field
 * and restore it with {@link #fromPersistedString(String)}. Do not route it
 * through a database JSON type or another parse-and-render cycle that may
 * normalize or discard representation details. The parser accepts
 * insignificant whitespace, member reordering, and equivalent decimal scales,
 * but exact storage is the forward-compatible durability boundary. Soklet
 * compares the origin before returning the task handle and uses it to apply the
 * original tool's output protections when the task completes.
 *
 * <p>Origin state may contain tool arguments or other sensitive application
 * data. Store it with the same confidentiality and integrity protections as
 * the task itself, do not log it, and do not expose it to clients. It is not an
 * authorization decision or task-ownership binding; the task manager must
 * independently bind and authorize each task using the admitted request.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpTaskOrigin {
	@NonNull
	private static final String MCP_TASK_ORIGIN_PROTOCOL_VERSION =
			"2026-07-28";
	@NonNull
	private static final Pattern MCP_TOOL_NAME_PATTERN =
			Pattern.compile("[A-Za-z0-9_.-]+");
	@NonNull
	private final McpJsonObject persistedState;
	@NonNull
	private final String persistedString;
	@NonNull
	private final Object resolutionLock = new Object();
	@Nullable
	private volatile Resolved resolved;

	/**
	 * Reconstructs an origin from framework state previously supplied by Soklet.
	 *
	 * <p>Applications must preserve every member and value. Soklet canonicalizes
	 * object-member order and decimal scale for durable equality, then validates
	 * the supported version and semantics when the origin is used; construction
	 * establishes an immutable copy boundary.
	 *
	 * @param persistedState complete persisted origin state
	 * @return immutable task origin
	 * @throws NullPointerException if {@code persistedState} is null
	 * @throws IllegalArgumentException if the value cannot be represented by the
	 *                                  bounded canonical origin codec
	 */
	@NonNull
	public static McpTaskOrigin fromPersistedState(
			@NonNull McpJsonObject persistedState) {
		return new McpTaskOrigin(persistedState);
	}

	/**
	 * Reconstructs an origin from its bounded durable JSON representation.
	 *
	 * <p>Store the exact representation as an opaque, non-normalizing text or
	 * binary value. Parsing accepts equivalent JSON object representations,
	 * including insignificant whitespace, member reordering, and numerically
	 * equivalent decimal scales, but {@link #toPersistedString()} always returns
	 * Soklet's canonical form.</p>
	 *
	 * @param persistedString persisted origin JSON
	 * @return immutable task origin
	 * @throws NullPointerException if {@code persistedString} is null
	 * @throws IllegalArgumentException if the value is not a bounded JSON object
	 */
	@NonNull
	public static McpTaskOrigin fromPersistedString(
			@NonNull String persistedString) {
		McpTaskOriginPersistedStateCodec.DecodedState decoded =
				McpTaskOriginPersistedStateCodec.decode(
						requireNonNull(persistedString));
		return new McpTaskOrigin(decoded.persistedState(),
				decoded.persistedString());
	}

	private McpTaskOrigin(@NonNull McpJsonObject persistedState) {
		this(requireNonNull(persistedState),
				McpTaskOriginPersistedStateCodec.encode(persistedState));
	}

	private McpTaskOrigin(@NonNull McpJsonObject persistedState,
			@NonNull String persistedString) {
		this.persistedState = requireNonNull(persistedState);
		this.persistedString = requireNonNull(persistedString);
	}

	/**
	 * Returns the complete opaque state that must be durably preserved.
	 *
	 * <p>The returned object may contain sensitive operation arguments. It is
	 * not MCP response metadata and must never be sent to a client.
	 *
	 * @return immutable persisted origin state
	 */
	@NonNull
	public McpJsonObject getPersistedState() {
		return this.persistedState;
	}

	/**
	 * Returns the bounded canonical JSON form for durable storage.
	 *
	 * <p>The returned text may contain sensitive operation arguments. Store its
	 * exact UTF-8 representation in a non-normalizing text or binary field with
	 * the same confidentiality and integrity protections as the task. Do not
	 * parse and re-emit it, log it, or expose it to clients.</p>
	 *
	 * @return canonical persisted origin JSON
	 */
	@NonNull
	public String toPersistedString() {
		return this.persistedString;
	}

	/**
	 * Checks a worker's proposed completion against the originating tool's persisted
	 * output contract. A successful result requires structured content when the
	 * tool declared an output schema. All supplied structured content must satisfy
	 * that schema, including on error results. Delivery separately checks current
	 * access, sanitization and transport limits.
	 *
	 * @param completeResult proposed completed tool result
	 * @return validation outcome with a fixed reason on failure
	 * @throws NullPointerException if the result is null
	 */
	@CheckReturnValue
	@NonNull
	public McpTaskValidationResult checkCompletedResult(@NonNull McpCompleteResult completeResult) {
		if (!(requireNonNull(completeResult).getPayload() instanceof McpToolOutput output))
			return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.EXPECTED_TOOL_OUTPUT);
		Resolved origin;
		try {
			origin = resolve(null);
		} catch (IllegalArgumentException invalidOrigin) {
			return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.INVALID_ORIGIN);
		}
		return origin.checkToolOutput(output);
	}

	/**
	 * Checks a proposed input round against the originating tool's persisted input
	 * declarations. The task manager enforces key reuse across rounds. Delivery
	 * separately checks the polling client's current capabilities.
	 *
	 * @param inputRequests proposed input requests keyed by task input identifier
	 * @return validation outcome with a fixed reason on failure
	 * @throws NullPointerException if the map, a checked key, or a checked value is null
	 */
	@CheckReturnValue
	@NonNull
	public McpTaskValidationResult checkInputRequests(
			@NonNull Map<@NonNull String, ? extends @NonNull McpInputRequest> inputRequests) {
		requireNonNull(inputRequests);
		Resolved origin;
		try {
			origin = resolve(null);
		} catch (IllegalArgumentException invalidOrigin) {
			return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.INVALID_ORIGIN);
		}
		if (inputRequests.isEmpty())
			return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.EMPTY_INPUT_REQUESTS);
		for (var entry : inputRequests.entrySet()) {
			try {
				McpContentValueSupport.requireWellFormedString(entry.getKey());
			} catch (IllegalArgumentException invalidKey) {
				return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.INVALID_INPUT_KEY);
			}
			McpTaskValidationResult checked = origin.checkInputRequest(requireNonNull(entry.getValue()));
			if (checked instanceof McpTaskValidationResult.Invalid)
				return checked;
		}
		return McpTaskValidationResult.Valid.INSTANCE;
	}

	/**
	 * Requires a worker completion to pass {@link #checkCompletedResult(McpCompleteResult)}.
	 *
	 * @param completeResult proposed completed tool result
	 * @throws IllegalArgumentException if the validation fails
	 * @throws NullPointerException if the result is null
	 */
	public void validateCompletedResult(@NonNull McpCompleteResult completeResult) {
		requireValid(checkCompletedResult(completeResult));
	}

	/**
	 * Requires a proposed input round to pass {@link #checkInputRequests(Map)}.
	 *
	 * @param inputRequests proposed input requests keyed by task input identifier
	 * @throws IllegalArgumentException if the validation fails
	 * @throws NullPointerException if the map, a checked key, or a checked value is null
	 */
	public void validateInputRequests(
			@NonNull Map<@NonNull String, ? extends @NonNull McpInputRequest> inputRequests) {
		requireValid(checkInputRequests(inputRequests));
	}

	private static void requireValid(@NonNull McpTaskValidationResult validation) {
		if (validation instanceof McpTaskValidationResult.Invalid invalid)
			throw new IllegalArgumentException(invalid.getReason().message());
	}

	@NonNull
	Resolved resolve(@Nullable String expectedEndpointPath) {
		Map<String, McpJsonValue> fields = this.persistedState.getMembers();
		if (expectedEndpointPath != null && !expectedEndpointPath.equals(taskOriginString(fields, "endpointPath")))
			throw invalidTaskOrigin();

		Resolved result = this.resolved;
		if (result == null) {
			synchronized (this.resolutionLock) {
				result = this.resolved;
				if (result == null) {
					result = resolvePersistedState(fields);
					this.resolved = result;
				}
			}
		}
		return result;
	}

	@NonNull
	private static Resolved resolvePersistedState(@NonNull Map<@NonNull String, @NonNull McpJsonValue> fields) {
		McpJsonValue formatVersion = fields.get("formatVersion");
		if (!(formatVersion instanceof McpJsonNumber number)
				|| number.getValue().compareTo(java.math.BigDecimal.ONE) != 0)
			throw invalidTaskOrigin();
		McpEndpoint.normalizePath(taskOriginString(fields, "endpointPath"));
		if (!"tools_call".equals(taskOriginString(fields, "operationType")))
			throw invalidTaskOrigin();
		String toolName = taskOriginString(fields, "operationName");
		if (toolName.length() > 128
				|| !MCP_TOOL_NAME_PATTERN.matcher(toolName).matches())
			throw invalidTaskOrigin();
		if (!(fields.get("rawArguments") instanceof McpJsonObject rawArguments))
			throw invalidTaskOrigin();
		McpTaskOriginPersistedStateCodec.requireRestorableRawArguments(
				rawArguments);
		McpJsonValue persistedOutputSchema = fields.get("outputSchema");
		Optional<McpRuntimeToolOutputSchemaBridge> outputSchemaBridge;
		if (persistedOutputSchema == McpJsonNull.INSTANCE)
			outputSchemaBridge = Optional.empty();
		else if (persistedOutputSchema instanceof McpJsonObject outputSchema)
			outputSchemaBridge = Optional.of(
					McpRuntimeToolOutputSchemaBridge.compileToolOutput(outputSchema));
		else
			throw invalidTaskOrigin();
		McpJsonValue mirrorValue = fields.get(
				"structuredContentMirroredAsText");
		if (!(mirrorValue instanceof McpJsonBoolean mirror))
			throw invalidTaskOrigin();
		String protocolVersion = taskOriginString(fields, "protocolVersion");
		if (!MCP_TASK_ORIGIN_PROTOCOL_VERSION.equals(protocolVersion))
			throw invalidTaskOrigin();
		List<McpInputRequestDeclaration> inputRequestDeclarations =
				taskInputRequestDeclarations(fields);
		return new Resolved(toolName, rawArguments,
				outputSchemaBridge, mirror.getValue(), inputRequestDeclarations);
	}

	@NonNull
	private static List<@NonNull McpInputRequestDeclaration>
			taskInputRequestDeclarations(
					@NonNull Map<@NonNull String, @NonNull McpJsonValue> fields) {
		McpJsonValue value = requireNonNull(fields).get(
				"inputRequestDeclarations");
		if (!(value instanceof McpJsonArray array))
			throw invalidTaskOrigin();

		List<McpInputRequestDeclaration> declarations = new ArrayList<>();
		for (McpJsonValue element : array.getElements()) {
			if (!(element instanceof McpJsonObject object))
				throw invalidTaskOrigin();
			declarations.add(taskInputRequestDeclaration(object));
		}
		return List.copyOf(declarations);
	}

	@NonNull
	private static McpInputRequestDeclaration taskInputRequestDeclaration(
			@NonNull McpJsonObject persistedDeclaration) {
		Map<String, McpJsonValue> fields = requireNonNull(persistedDeclaration)
				.getMembers();
		McpInputRequestType inputRequestType = switch (taskOriginString(fields,
				"inputRequestType")) {
			case "elicitation_form" -> McpInputRequestType.ELICITATION_FORM;
			case "elicitation_url" -> McpInputRequestType.ELICITATION_URL;
			default -> throw invalidTaskOrigin();
		};
		McpInputRequirement requirement = switch (taskOriginString(fields,
				"requirement")) {
			case "required" -> McpInputRequirement.REQUIRED;
			case "conditional" -> McpInputRequirement.CONDITIONAL;
			default -> throw invalidTaskOrigin();
		};
		McpJsonValue capabilitiesValue = fields.get("capabilities");
		if (!(capabilitiesValue instanceof McpJsonArray capabilitiesArray))
			throw invalidTaskOrigin();
		Set<McpClientCapability> capabilities = new java.util.LinkedHashSet<>();
		for (McpJsonValue capabilityValue : capabilitiesArray.getElements()) {
			if (!(capabilityValue instanceof McpJsonString capabilityString)
					|| !capabilities.add(taskClientCapability(
							capabilityString.getValue())))
				throw invalidTaskOrigin();
		}

		McpInputRequestDeclaration declaration = switch (inputRequestType) {
			case ELICITATION_FORM -> McpInputRequestDeclaration
					.fromElicitationForm(requirement);
			case ELICITATION_URL -> McpInputRequestDeclaration
					.fromElicitationUrl(requirement);
		};
		if (!declaration.getCapabilities().equals(capabilities))
			throw invalidTaskOrigin();
		return declaration;
	}

	@NonNull
	private static McpClientCapability taskClientCapability(
			@NonNull String persistedCapability) {
		return switch (requireNonNull(persistedCapability)) {
			case "elicitation_form" -> McpClientCapability.ELICITATION_FORM;
			case "elicitation_url" -> McpClientCapability.ELICITATION_URL;
			default -> throw invalidTaskOrigin();
		};
	}

	@NonNull
	private static String taskOriginString(
			@NonNull Map<@NonNull String, @NonNull McpJsonValue> fields,
			@NonNull String name) {
		McpJsonValue value = requireNonNull(fields).get(requireNonNull(name));
		if (!(value instanceof McpJsonString string))
			throw invalidTaskOrigin();
		return string.getValue();
	}

	@NonNull
	private static IllegalArgumentException invalidTaskOrigin() {
		return new IllegalArgumentException(
				"The MCP task carries an invalid origin.");
	}

	record Resolved(
			@NonNull String toolName,
			@NonNull McpJsonObject rawArguments,
			@NonNull Optional<@NonNull McpRuntimeToolOutputSchemaBridge>
					outputSchemaBridge,
			boolean structuredContentMirroredAsText,
			@NonNull List<@NonNull McpInputRequestDeclaration>
					inputRequestDeclarations) {
		Resolved {
			requireNonNull(toolName);
			requireNonNull(rawArguments);
			requireNonNull(outputSchemaBridge);
			inputRequestDeclarations = List.copyOf(
					requireNonNull(inputRequestDeclarations));
		}

		void validateInputRequest(@NonNull McpInputRequest request) {
			requireValid(checkInputRequest(request));
		}

		@NonNull
		McpTaskValidationResult checkInputRequest(@NonNull McpInputRequest request) {
			try {
				request.requireValidParams();
			} catch (IllegalArgumentException invalidParams) {
				return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.INVALID_INPUT_PARAMS);
			}
			if (!this.inputRequestDeclarations.contains(request.getDeclaration()))
				return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.UNDECLARED_INPUT_REQUEST);
			return McpTaskValidationResult.Valid.INSTANCE;
		}

		void validateToolOutput(@NonNull McpToolOutput output) {
			requireValid(checkToolOutput(output));
		}

		@NonNull
		McpTaskValidationResult checkToolOutput(@NonNull McpToolOutput output) {
			if (this.outputSchemaBridge.isEmpty())
				return McpTaskValidationResult.Valid.INSTANCE;
			Optional<McpJsonValue> structuredContent = output.getStructuredContent();
			if (!output.isError() && structuredContent.isEmpty())
				return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.MISSING_STRUCTURED_CONTENT);
			if (structuredContent.isPresent() && !this.outputSchemaBridge.orElseThrow().isValid(structuredContent.orElseThrow()))
				return new McpTaskValidationResult.Invalid(McpTaskValidationResult.Reason.OUTPUT_SCHEMA_MISMATCH);
			return McpTaskValidationResult.Valid.INSTANCE;
		}
	}

	/** @return whether the other origin contains semantically equal JSON state */
	@Override
	public boolean equals(@Nullable Object other) {
		if (this == other)
			return true;
		if (!(other instanceof McpTaskOrigin origin))
			return false;
		return this.persistedString.equals(origin.persistedString);
	}

	/** @return semantic persisted-state hash code */
	@Override
	public int hashCode() {
		return this.persistedString.hashCode();
	}

	/** @return a diagnostic rendering that does not expose origin state */
	@Override
	@NonNull
	public String toString() {
		return "McpTaskOrigin{persistedState=<redacted>}";
	}
}
