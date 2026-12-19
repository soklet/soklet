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

import com.soklet.converter.TypeReference;
import com.soklet.internal.mcp.protocol.McpMirroredHeaderPlan;
import com.soklet.internal.mcp.schema.McpRuntimeToolInputSchemaBridge;
import com.soklet.internal.mcp.schema.McpRuntimeToolOutputSchemaBridge;
import com.soklet.internal.mcp.schema.McpRuntimeTypedSchemaBridge;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * Immutable programmatic registration for one MCP tool.
 *
 * <p>Registration is staged: choose a name, choose typed, fixed raw-JSON, or
 * authored-schema raw-JSON arguments, provide a handler, configure optional
 * metadata, and explicitly call {@code build()}. Typed and authored schemas
 * and their binding plans compile synchronously while the required inputs are
 * still in hand. A stage with a declared output schema can select an always-complete handler,
 * an inline advanced handler, or a statically task-required operation handler
 * while retaining the same output contract.
 *
 * @param <A> bound argument type
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpToolRegistration<A> {
	private static final int MAXIMUM_NAME_LENGTH = 128;
	@NonNull
	private static final Pattern NAME_PATTERN =
			Pattern.compile("[A-Za-z0-9_.-]+");
	@NonNull
	private static final McpToolSchema JSON_OBJECT_SCHEMA = new McpToolSchema(
			McpJsonObject.builder().put("type", "object").build());
	@NonNull
	private static final McpMirroredHeaderPlan EMPTY_MIRRORED_HEADER_PLAN =
			McpMirroredHeaderPlan.empty();

	@NonNull
	private final String name;
	@NonNull
	private final Set<@NonNull McpProtocolVersion> protocolVersions;
	@Nullable
	private final String title;
	@Nullable
	private final String description;
	@NonNull
	private final List<@NonNull McpIcon> icons;
	@NonNull
	private final Type argumentType;
	@NonNull
	private final McpToolSchema inputSchema;
	@NonNull
	private final McpMirroredHeaderPlan mirroredHeaderPlan;
	@Nullable
	private final Type outputType;
	@Nullable
	private final McpToolSchema outputSchema;
	@Nullable
	private final OutputValidator outputValidator;
	@Nullable
	private final McpToolAnnotations toolAnnotations;
	@Nullable
	private final McpAppToolMetadata appToolMetadata;
	@Nullable
	private final String rateLimiterName;
	@Nullable
	private final McpRateLimiter rateLimiter;
	private final boolean structuredContentMirroredAsText;
	private final boolean taskRequired;
	@NonNull
	private final List<@NonNull McpInputRequestDeclaration> inputRequestDeclarations;
	@NonNull
	private final McpRequestStateMode requestStateMode;
	@NonNull
	private final McpJsonObject metadata;
	@NonNull
	private final McpToolHandler<A> handler;
	@NonNull
	private final ArgumentDecoder<A> argumentDecoder;

	/**
	 * Begins a staged registration for a named tool.
	 *
	 * <p>The next stage selects typed, fixed raw-JSON, or authored-schema
	 * raw-JSON arguments. Supplying both
	 * argument and output types selects a typed-output path whose next stage
	 * chooses inline completion or a statically task-required operation;
	 * supplying only an argument type selects the untyped advanced
	 * {@link McpOperationResult} path. No stage exposes {@code build()} before
	 * a handler has been supplied.
	 *
	 * @param name published MCP tool name
	 * @param protocolVersions nonempty exact revisions serving this tool
	 * @return argument-shape selection stage
	 * @throws IllegalArgumentException if the name is not 1-128 characters
	 * from {@code A-Z}, {@code a-z}, {@code 0-9}, underscore, hyphen, and dot
	 */
	@NonNull
	public static ArgumentTypeStage withName(@NonNull String name,
			@NonNull Set<@NonNull McpProtocolVersion> protocolVersions) {
		return new ArgumentTypeStage(requireName(name),
				McpProtocolVersion.requiredSet(protocolVersions));
	}

	private McpToolRegistration(@NonNull RegistrationState<A> state) {
		this.name = state.name;
		this.protocolVersions = state.protocolVersions;
		this.title = state.title;
		this.description = state.description;
		this.icons = List.copyOf(state.icons);
		this.argumentType = state.argumentType;
		this.inputSchema = state.inputSchema;
		this.mirroredHeaderPlan = state.mirroredHeaderPlan;
		this.outputType = state.outputType;
		this.outputSchema = state.outputSchema;
		this.outputValidator = state.outputValidator;
		this.toolAnnotations = state.toolAnnotations;
		this.appToolMetadata = state.appToolMetadata;
		this.rateLimiterName = state.rateLimiterName;
		this.rateLimiter = state.rateLimiter;
		this.structuredContentMirroredAsText =
				state.structuredContentMirroredAsText;
		this.taskRequired = state.taskRequired;
		this.inputRequestDeclarations =
				List.copyOf(state.inputRequestDeclarations);
		this.requestStateMode = state.requestStateMode;
		this.metadata = state.metadata;
		this.handler = state.handler;
		this.argumentDecoder = state.argumentDecoder;
	}

	McpToolRegistration(@NonNull Class<?> receiverClass, @NonNull McpToolRegistration<A> source) {
		this.name = source.name;
		this.protocolVersions = source.protocolVersions;
		this.title = source.title;
		this.description = source.description;
		this.icons = source.icons;
		this.argumentType = source.argumentType;
		this.inputSchema = source.inputSchema;
		this.mirroredHeaderPlan = source.mirroredHeaderPlan;
		this.outputType = source.outputType;
		this.outputSchema = source.outputSchema;
		this.outputValidator = source.outputValidator;
		this.toolAnnotations = source.toolAnnotations;
		this.appToolMetadata = source.appToolMetadata;
		this.rateLimiterName = source.rateLimiterName;
		this.rateLimiter = source.rateLimiter;
		this.structuredContentMirroredAsText = source.structuredContentMirroredAsText;
		this.taskRequired = source.taskRequired;
		this.inputRequestDeclarations = source.inputRequestDeclarations;
		this.requestStateMode = source.requestStateMode;
		this.metadata = source.metadata;
		this.handler = McpGeneratedHandler.bind(receiverClass, source.handler,
				McpGeneratedHandler.Tool<A>::new);
		this.argumentDecoder = source.argumentDecoder;
	}

	/** @return published MCP tool name */
	@NonNull
	public String getName() {
		return this.name;
	}

	/** @return exact protocol revisions on which this tool is available */
	@NonNull
	public Set<@NonNull McpProtocolVersion> getProtocolVersions() {
		return this.protocolVersions;
	}

	/** @return human-readable title, if configured */
	@NonNull
	public Optional<@NonNull String> getTitle() {
		return Optional.ofNullable(this.title);
	}

	/** @return human-readable description, if configured */
	@NonNull
	public Optional<@NonNull String> getDescription() {
		return Optional.ofNullable(this.description);
	}

	/** @return immutable icon list in registration order */
	@NonNull
	public List<@NonNull McpIcon> getIcons() {
		return this.icons;
	}

	/** @return declared Java argument type */
	@NonNull
	public Type getArgumentType() {
		return this.argumentType;
	}

	/** @return derived, fixed, or application-authored input schema */
	@NonNull
	public McpToolSchema getInputSchema() {
		return this.inputSchema;
	}

	/**
	 * Returns the immutable internal custom-header validation plan retained from
	 * the compiled input schema.
	 */
	@NonNull
	McpMirroredHeaderPlan getMirroredHeaderPlan() {
		return this.mirroredHeaderPlan;
	}

	/** @return the authored or Java-derived output schema, when declared */
	@NonNull
	public Optional<@NonNull McpToolSchema> getOutputSchema() {
		return Optional.ofNullable(this.outputSchema);
	}

	/**
	 * Returns the Java output type from which Soklet derived a schema.
	 *
	 * @return declared Java output type, or empty for authored or absent output schemas
	 */
	@NonNull
	public Optional<@NonNull Type> getOutputType() {
		return Optional.ofNullable(this.outputType);
	}

	/** @return advisory tool annotations, if configured */
	@NonNull
	public Optional<@NonNull McpToolAnnotations> getToolAnnotations() {
		return Optional.ofNullable(this.toolAnnotations);
	}

	/**
	 * Returns typed Apps association and audience metadata, if configured.
	 *
	 * <p>Raw application metadata remains separately available from
	 * {@link #getMetadata()}; this accessor does not parse raw Apps fields.
	 *
	 * @return typed Apps tool metadata
	 */
	@NonNull
	public Optional<@NonNull McpAppToolMetadata> getAppToolMetadata() {
		return Optional.ofNullable(this.appToolMetadata);
	}

	/**
	 * Returns the named rate-limiter override.
	 *
	 * <p>At most one of this value and {@link #getRateLimiter()} is present.
	 *
	 * @return limiter name, or empty for a direct or inherited limiter
	 */
	@NonNull
	public Optional<@NonNull String> getRateLimiterName() {
		return Optional.ofNullable(this.rateLimiterName);
	}

	/**
	 * Returns the direct rate-limiter override.
	 *
	 * <p>At most one of this value and {@link #getRateLimiterName()} is
	 * present.
	 *
	 * @return direct limiter, or empty for a named or inherited limiter
	 */
	@NonNull
	public Optional<@NonNull McpRateLimiter> getRateLimiter() {
		return Optional.ofNullable(this.rateLimiter);
	}

	/**
	 * Indicates whether structured content is also mirrored as canonical JSON
	 * text in the tool's content array.
	 *
	 * @return {@code true} when mirroring is enabled
	 */
	@NonNull
	public Boolean isStructuredContentMirroredAsText() {
		return this.structuredContentMirroredAsText;
	}

	/**
	 * Returns the input requests this advanced operation may emit.
	 *
	 * @return immutable declarations in registration order
	 */
	@NonNull
	public List<@NonNull McpInputRequestDeclaration>
			getInputRequestDeclarations() {
		return this.inputRequestDeclarations;
	}

	/**
	 * Returns the request-state contract for this operation.
	 *
	 * @return request-state mode
	 */
	@NonNull
	public McpRequestStateMode getRequestStateMode() {
		return this.requestStateMode;
	}

	/** @return immutable protocol extension metadata */
	@NonNull
	public McpJsonObject getMetadata() {
		return this.metadata;
	}

	/**
	 * Returns the normalized advanced handler.
	 *
	 * <p>For an always-complete typed registration, Soklet supplies an adapter that
	 * converts the Java result with the same compiled binding that generated
	 * {@link #getOutputSchema()}.
	 *
	 * @return normalized handler
	 */
	@NonNull
	public McpToolHandler<@NonNull A> getHandler() {
		return this.handler;
	}

	/**
	 * Validates and decodes raw arguments, invokes the normalized handler, and
	 * returns a recognized result. This package-private seam keeps all
	 * type-erasure handling inside registration while exposing only public MCP
	 * values to Soklet's package-peer server implementation.
	 */
	@NonNull
	McpOperationResult invoke(@NonNull McpRequestContext request,
			@NonNull McpJsonObject rawArguments,
			@NonNull McpInvocationFeatures features) throws Exception {
		return invokeDecoded(request, decodeArguments(rawArguments), features);
	}

	/**
	 * Validates and decodes raw arguments without invoking the tool handler.
	 * Typed argument decoding may invoke application record constructors.
	 * This package-private seam lets the server lazily establish that a task
	 * origin is durable-safe and reuse the same decoded value when the handler
	 * continuation proceeds.
	 */
	@NonNull
	McpToolArguments<@NonNull A> decodeArguments(
			@NonNull McpJsonObject rawArguments) {
		requireNonNull(rawArguments);
		A arguments;
		try {
			arguments = requireNonNull(
					this.argumentDecoder.decode(rawArguments),
					"The MCP argument decoder returned null.");
		} catch (IllegalArgumentException exception) {
			throw new McpInvalidToolArgumentsException(exception);
		}
		return new DefaultToolArguments<>(arguments, rawArguments);
	}

	/**
	 * Invokes the normalized handler with arguments already validated and
	 * decoded by {@link #decodeArguments(McpJsonObject)}.
	 */
	@NonNull
	McpOperationResult invokeDecoded(@NonNull McpRequestContext request,
			@NonNull McpToolArguments<@NonNull A> toolArguments,
			@NonNull McpInvocationFeatures features) throws Exception {
		requireNonNull(request);
		requireNonNull(toolArguments);
		requireNonNull(features);
		return requireNonNull(this.handler.handle(request, toolArguments, features),
				"The MCP tool handler returned null.");
	}

	/**
	 * Validates structured output against the compiled schema retained by a
	 * registration. Advanced registrations without a declared output
	 * schema accept every structured JSON value here.
	 */
	boolean isStructuredOutputValid(@NonNull McpJsonValue structuredOutput) {
		return isStructuredOutputValid(structuredOutput, null);
	}

	boolean isStructuredOutputValid(@NonNull McpJsonValue structuredOutput,
			com.soklet.internal.mcp.protocol.@Nullable McpJsonValue retainedTree) {
		return validatedOutputBytes(structuredOutput, retainedTree) >= 0;
	}

	// Valid untyped and replaced results have no reusable byte count.
	int validatedOutputBytes(@NonNull McpJsonValue structuredOutput,
			com.soklet.internal.mcp.protocol.@Nullable McpJsonValue retainedTree) {
		requireNonNull(structuredOutput);
		return this.outputValidator == null ? 0
				: this.outputValidator.validatedBytes(structuredOutput, retainedTree);
	}

	@FunctionalInterface
	private interface OutputValidator {
		int validatedBytes(@NonNull McpJsonValue publicValue,
				com.soklet.internal.mcp.protocol.@Nullable McpJsonValue retainedTree);
	}

	/** Holds only the last binding from this operation. A retained feature handle cannot publish after detach. */
	@ThreadSafe
	static final class TypedResultCapture implements McpInvocationFeatures {
		private final @NonNull McpInvocationFeatures features;
		private McpRuntimeTypedSchemaBridge.@Nullable OutputProjection projection;
		private boolean detached;

		TypedResultCapture(@NonNull McpInvocationFeatures features) {
			this.features = requireNonNull(features);
		}

		@Override
		public <T> @NonNull Optional<@NonNull T> find(@NonNull Class<@NonNull T> featureType) {
			return features.find(featureType);
		}

		private synchronized void remember(McpRuntimeTypedSchemaBridge.@NonNull OutputProjection projection) {
			if (!detached) this.projection = projection;
		}

		synchronized McpRuntimeTypedSchemaBridge.@Nullable OutputProjection detach() {
			detached = true;
			var result = projection;
			projection = null;
			return result;
		}
	}

	/**
	 * Indicates whether Soklet must preflight the Tasks capability before
	 * invoking this registration's application handler.
	 */
	boolean isTaskRequired() {
		return this.taskRequired;
	}

	@NonNull
	private static String requireName(@NonNull String name) {
		McpContentValueSupport.requireWellFormedString(name);
		if (name.length() < 1 || name.length() > MAXIMUM_NAME_LENGTH
				|| !NAME_PATTERN.matcher(name).matches())
			throw new IllegalArgumentException(
					"MCP tool names must contain 1-128 characters from "
							+ "[A-Za-z0-9_.-].");
		return name;
	}

	/**
	 * Staged selection of a tool's argument and output shapes.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class ArgumentTypeStage {
		@NonNull
		private final String name;
		@NonNull
		private final Set<@NonNull McpProtocolVersion> protocolVersions;

		private ArgumentTypeStage(@NonNull String name,
				@NonNull Set<@NonNull McpProtocolVersion> protocolVersions) {
			this.name = McpContentValueSupport.requireWellFormedString(name);
			this.protocolVersions = requireNonNull(protocolVersions);
		}

		/**
		 * Selects class-token argument and output types.
		 *
		 * @param argumentType argument type
		 * @param outputType structured output type
		 * @param <T> argument type
		 * @param <R> output type
		 * @return typed handler-selection stage
		 */
		@NonNull
		public <T, R> CompleteHandlerStage<@NonNull T, @NonNull R> argumentAndOutputTypes(
				@NonNull Class<@NonNull T> argumentType,
				@NonNull Class<@NonNull R> outputType) {
			return typedStage(argumentType, outputType);
		}

		/**
		 * Selects a class-token argument type and generic output type.
		 *
		 * @param argumentType argument type
		 * @param outputType structured output type token
		 * @param <T> argument type
		 * @param <R> output type
		 * @return typed handler-selection stage
		 */
		@NonNull
		public <T, R> CompleteHandlerStage<@NonNull T, @NonNull R> argumentAndOutputTypes(
				@NonNull Class<@NonNull T> argumentType,
				@NonNull TypeReference<@NonNull R> outputType) {
			requireNonNull(outputType);
			return typedStage(argumentType, outputType.getType());
		}

		/**
		 * Selects a generic argument type and class-token output type.
		 *
		 * @param argumentType argument type token
		 * @param outputType structured output type
		 * @param <T> argument type
		 * @param <R> output type
		 * @return typed handler-selection stage
		 */
		@NonNull
		public <T, R> CompleteHandlerStage<@NonNull T, @NonNull R> argumentAndOutputTypes(
				@NonNull TypeReference<@NonNull T> argumentType,
				@NonNull Class<@NonNull R> outputType) {
			requireNonNull(argumentType);
			return typedStage(argumentType.getType(), outputType);
		}

		/**
		 * Selects generic argument and output types.
		 *
		 * @param argumentType argument type token
		 * @param outputType structured output type token
		 * @param <T> argument type
		 * @param <R> output type
		 * @return typed handler-selection stage
		 */
		@NonNull
		public <T, R> CompleteHandlerStage<@NonNull T, @NonNull R> argumentAndOutputTypes(
				@NonNull TypeReference<@NonNull T> argumentType,
				@NonNull TypeReference<@NonNull R> outputType) {
			requireNonNull(argumentType);
			requireNonNull(outputType);
			return typedStage(argumentType.getType(), outputType.getType());
		}

		/**
		 * Selects a class-token argument type for an advanced handler.
		 *
		 * @param argumentType argument type
		 * @param <T> argument type
		 * @return advanced handler-selection stage
		 */
		@NonNull
		public <T> OperationHandlerStage<@NonNull T> argumentType(
				@NonNull Class<@NonNull T> argumentType) {
			return operationStage(argumentType);
		}

		/**
		 * Selects a generic argument type for an advanced handler.
		 *
		 * @param argumentType argument type token
		 * @param <T> argument type
		 * @return advanced handler-selection stage
		 */
		@NonNull
		public <T> OperationHandlerStage<@NonNull T> argumentType(
				@NonNull TypeReference<@NonNull T> argumentType) {
			requireNonNull(argumentType);
			return operationStage(argumentType.getType());
		}

		/**
		 * Selects raw JSON-object arguments for an advanced handler.
		 *
		 * <p>The registration publishes and enforces the fixed
		 * {@code {"type":"object"}} schema.
		 *
		 * @return raw-JSON handler-selection stage
		 */
		@NonNull
		public OperationHandlerStage<@NonNull McpJsonObject>
				jsonObjectArguments() {
			return new OperationHandlerStage<>(this.name, this.protocolVersions, McpJsonObject.class,
					JSON_OBJECT_SCHEMA, EMPTY_MIRRORED_HEADER_PLAN,
					rawArguments -> rawArguments);
		}

		/**
		 * Selects raw JSON-object arguments governed by an authored Soklet MCP
		 * Tool Schema Profile 1 input schema.
		 *
		 * <p>The schema is compiled and validated synchronously. The exact
		 * immutable document is published for the tool, and every invocation is
		 * evaluated against the compiled schema before the handler receives its
		 * validated {@link McpJsonObject}. This path supports Profile 1 schema
		 * features that cannot be expressed by Soklet's Java-type derivation,
		 * including authored constraints and {@code x-mcp-header} declarations.
		 * Soklet never resolves network references.
		 *
		 * @param inputSchema authored Profile 1 input schema
		 * @return advanced handler-selection stage
		 * @throws NullPointerException if {@code inputSchema} is {@code null}
		 * @throws IllegalArgumentException if the document exceeds a production
		 * limit, is outside Profile 1, is not a direct object-root tool input, or
		 * has an invalid mirrored-header declaration
		 */
		@NonNull
		public OperationHandlerStage<@NonNull McpJsonObject> inputSchema(
				@NonNull McpJsonObject inputSchema) {
			McpRuntimeToolInputSchemaBridge bridge =
					McpRuntimeToolInputSchemaBridge.compileToolInput(
							requireNonNull(inputSchema));
			return new OperationHandlerStage<>(this.name, this.protocolVersions, McpJsonObject.class,
					new McpToolSchema(bridge.getSchemaDocument()),
					bridge.getMirroredHeaderPlan(), bridge::decode);
		}

		/**
		 * Selects authored input and output schemas for a JSON-first tool.
		 * Both documents compile synchronously under Soklet MCP Tool Schema
		 * Profile 1. The handler receives validated JSON-object arguments.
		 * Successful immediate and deferred results must contain structured
		 * content satisfying the output schema. Revisions from 2025 require
		 * the output schema to declare an object root.
		 *
		 * @param inputSchema authored object-root tool input schema
		 * @param outputSchema authored tool output schema
		 * @return handler-selection stage for JSON results
		 * @throws NullPointerException if either document is null
		 * @throws IllegalArgumentException if either schema exceeds a production
		 * limit, falls outside Profile 1, or is invalid for its use
		 */
		@NonNull
		public CompleteHandlerStage<@NonNull McpJsonObject, @NonNull McpJsonValue> inputAndOutputSchemas(
				@NonNull McpJsonObject inputSchema, @NonNull McpJsonObject outputSchema) {
			McpRuntimeToolInputSchemaBridge input =
					McpRuntimeToolInputSchemaBridge.compileToolInput(inputSchema);
			McpRuntimeToolOutputSchemaBridge output =
					McpRuntimeToolOutputSchemaBridge.compileToolOutput(outputSchema);
			return new CompleteHandlerStage<>(this.name, this.protocolVersions, McpJsonObject.class,
					new McpToolSchema(inputSchema), input.getMirroredHeaderPlan(), input::decode,
					null, new McpToolSchema(outputSchema), (value, retained) -> output.isValid(value) ? 0 : -1, (value, features) -> value);
		}

		@NonNull
		private <T, R> CompleteHandlerStage<T, R> typedStage(
				@NonNull Type argumentType, @NonNull Type outputType) {
			requireNonNull(argumentType);
			requireNonNull(outputType);
			McpRuntimeTypedSchemaBridge<T> inputBridge =
					McpRuntimeTypedSchemaBridge.compileToolInput(argumentType);
			McpRuntimeTypedSchemaBridge<R> outputBridge =
					McpRuntimeTypedSchemaBridge.compileToolOutput(outputType);
			return new CompleteHandlerStage<>(this.name, this.protocolVersions, argumentType,
					new McpToolSchema(inputBridge.getSchemaDocument()),
					inputBridge.getMirroredHeaderPlan(), inputBridge::decode,
					outputType, new McpToolSchema(outputBridge.getSchemaDocument()),
					outputBridge::validatedOutputBytes, (value, features) -> {
						if (features instanceof TypedResultCapture capture) {
							var projection = outputBridge.projectForDeferredValidation(value);
							capture.remember(projection);
							return projection.value();
						}
						return outputBridge.encodeForDeferredValidation(value);
					});
		}

		@NonNull
		private <T> OperationHandlerStage<T> operationStage(
				@NonNull Type argumentType) {
			requireNonNull(argumentType);
			McpRuntimeTypedSchemaBridge<T> inputBridge =
					McpRuntimeTypedSchemaBridge.compileToolInput(argumentType);
			McpToolSchema inputSchema =
					new McpToolSchema(inputBridge.getSchemaDocument());
			return new OperationHandlerStage<>(this.name, this.protocolVersions, argumentType,
					inputSchema, inputBridge.getMirroredHeaderPlan(),
					inputBridge::decode);
		}
	}

	/**
	 * Handler-selection stage for a tool with a declared output schema.
	 *
	 * <p>{@link #handler(McpCompleteToolHandler)} selects an operation that
	 * always completes inline with the declared Java or JSON value.
	 * {@link #inlineOperationHandler(McpToolHandler)} selects an inline advanced
	 * operation that may return explicit content or an {@code isError} tool
	 * result. {@link #operationHandler(McpToolHandler)} selects an advanced
	 * operation that retains the same eventual output schema and is statically
	 * known to require Tasks.
	 *
	 * @param <A> argument type
	 * @param <R> structured output type
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class CompleteHandlerStage<A, R> {
		@NonNull
		private final String name;
		@NonNull
		private final Set<@NonNull McpProtocolVersion> protocolVersions;
		@NonNull
		private final Type argumentType;
		@NonNull
		private final McpToolSchema inputSchema;
		@NonNull
		private final McpMirroredHeaderPlan mirroredHeaderPlan;
		@NonNull
		private final ArgumentDecoder<A> argumentDecoder;
		@Nullable
		private final Type outputType;
		@NonNull
		private final McpToolSchema outputSchema;
		@NonNull
		private final OutputValidator outputValidator;
		@NonNull
		private final BiFunction<@NonNull R, @NonNull McpInvocationFeatures, @NonNull McpJsonValue> outputEncoder;

		private CompleteHandlerStage(@NonNull String name,
				@NonNull Set<@NonNull McpProtocolVersion> protocolVersions,
				@NonNull Type argumentType, @NonNull McpToolSchema inputSchema,
				@NonNull McpMirroredHeaderPlan mirroredHeaderPlan, @NonNull ArgumentDecoder<A> argumentDecoder,
				@Nullable Type outputType, @NonNull McpToolSchema outputSchema,
				@NonNull OutputValidator outputValidator,
				@NonNull BiFunction<@NonNull R, @NonNull McpInvocationFeatures, @NonNull McpJsonValue> outputEncoder) {
			this.name = name;
			this.protocolVersions = protocolVersions;
			this.argumentType = argumentType;
			this.inputSchema = inputSchema;
			this.mirroredHeaderPlan = mirroredHeaderPlan;
			this.argumentDecoder = argumentDecoder;
			this.outputType = outputType;
			this.outputSchema = outputSchema;
			this.outputValidator = outputValidator;
			this.outputEncoder = outputEncoder;
		}

		/**
		 * Supplies the required complete handler.
		 *
		 * @param handler complete handler
		 * @return optional-metadata builder
		 */
		@NonNull
		public CompleteBuilder<@NonNull A> handler(
				@NonNull McpCompleteToolHandler<@NonNull A, @NonNull R> handler) {
			requireNonNull(handler);
			McpToolHandler<A> normalizedHandler = (request, arguments, features) -> {
				R result = requireNonNull(
						handler.handle(request, arguments, features),
						"The MCP complete tool handler returned null.");
				McpJsonValue structuredContent =
						this.outputEncoder.apply(result, features);
				return McpCompleteResult.fromToolStructuredContent(
						structuredContent);
			};
			return new CompleteBuilder<>(registrationState(normalizedHandler, false));
		}

		/**
		 * Supplies an inline advanced handler while retaining the declared output
		 * schema.
		 *
		 * <p>The handler returns the {@link McpOperationResult} spine directly,
		 * which permits explicit content and {@code isError} tool results. This
		 * path is not statically task-required; a successful result must include
		 * structured content satisfying the retained output schema.</p>
		 *
		 * @param handler inline advanced handler
		 * @return optional-metadata builder
		 */
		@NonNull
		public OperationBuilder<@NonNull A> inlineOperationHandler(
				@NonNull McpToolHandler<@NonNull A> handler) {
			return new OperationBuilder<>(registrationState(handler, false));
		}

		/**
		 * Supplies the required advanced handler for a task-required operation
		 * whose eventual structured output has type {@code R}.
		 *
		 * <p>Unlike {@link #handler(McpCompleteToolHandler)}, this handler returns
		 * the {@link McpOperationResult} spine directly, including
		 * {@link McpTaskCreatedResult}. Soklet retains the declared output schema
		 * for deferred completed-result validation and treats this as a
		 * task-required registration. A client that did not negotiate the Tasks
		 * extension is rejected before the application handler is invoked.
		 *
		 * @param handler advanced task-required handler
		 * @return optional-metadata builder
		 */
		@NonNull
		public OperationBuilder<@NonNull A> operationHandler(
				@NonNull McpToolHandler<@NonNull A> handler) {
			return new OperationBuilder<>(registrationState(handler, true));
		}

		@NonNull
		private RegistrationState<A> registrationState(
				@NonNull McpToolHandler<@NonNull A> handler,
				boolean taskRequired) {
			return new RegistrationState<>(this.name, this.protocolVersions,
					this.argumentType, this.inputSchema, this.mirroredHeaderPlan, this.outputType,
					this.outputSchema, this.outputValidator, handler, this.argumentDecoder, taskRequired);
		}
	}

	/**
	 * Handler-selection stage for the advanced operation-result path.
	 *
	 * <p>This path does not statically require Tasks because a handler may choose
	 * an inline result. A handler that conditionally creates a task must first
	 * check {@link McpInvocationFeatures#getTaskCreationContext()}. To declare that every
	 * invocation requires Tasks while retaining a typed eventual output schema,
	 * use {@link CompleteHandlerStage#operationHandler(McpToolHandler)}.
	 *
	 * @param <A> argument type
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class OperationHandlerStage<A> {
		@NonNull
		private final String name;
		@NonNull
		private final Set<@NonNull McpProtocolVersion> protocolVersions;
		@NonNull
		private final Type argumentType;
		@NonNull
		private final McpToolSchema inputSchema;
		@NonNull
		private final McpMirroredHeaderPlan mirroredHeaderPlan;
		@NonNull
		private final ArgumentDecoder<A> argumentDecoder;

		private OperationHandlerStage(@NonNull String name,
				@NonNull Set<@NonNull McpProtocolVersion> protocolVersions,
				@NonNull Type argumentType, @NonNull McpToolSchema inputSchema,
				@NonNull McpMirroredHeaderPlan mirroredHeaderPlan,
				@NonNull ArgumentDecoder<A> argumentDecoder) {
			this.name = McpContentValueSupport.requireWellFormedString(name);
			this.protocolVersions = requireNonNull(protocolVersions);
			this.argumentType = requireNonNull(argumentType);
			this.inputSchema = requireNonNull(inputSchema);
			this.mirroredHeaderPlan = requireNonNull(mirroredHeaderPlan);
			this.argumentDecoder = requireNonNull(argumentDecoder);
		}

		/**
		 * Supplies the required advanced handler.
		 *
		 * <p>This dynamic path is not preflighted as task-required. Before creating
		 * durable work, a handler that may return {@link McpTaskCreatedResult} must
		 * require or inspect {@link McpInvocationFeatures#getTaskCreationContext()}.
		 *
		 * @param handler advanced handler
		 * @return optional-metadata builder
		 */
		@NonNull
		public OperationBuilder<@NonNull A> handler(
				@NonNull McpToolHandler<@NonNull A> handler) {
			RegistrationState<A> state = new RegistrationState<>(this.name, this.protocolVersions,
					this.argumentType, this.inputSchema, this.mirroredHeaderPlan,
					null, null, null,
					requireNonNull(handler), this.argumentDecoder, false);
			return new OperationBuilder<>(state);
		}
	}

	/**
	 * Builder for an advanced handler that returns the
	 * {@link McpOperationResult} spine directly.
	 *
	 * @param <A> argument type
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class OperationBuilder<A> {
		@NonNull
		private final RegistrationState<A> state;

		private OperationBuilder(@NonNull RegistrationState<A> state) {
			this.state = requireNonNull(state);
		}

		/** @param title human-readable title
		 * @return this builder */
		@NonNull
		public OperationBuilder<@NonNull A> title(@NonNull String title) {
			this.state.title = McpContentValueSupport.requireWellFormedString(title);
			return this;
		}

		/** @param description human-readable description
		 * @return this builder */
		@NonNull
		public OperationBuilder<@NonNull A> description(@NonNull String description) {
			this.state.description = McpContentValueSupport.requireWellFormedString(description);
			return this;
		}

		/**
		 * Replaces icon descriptors in supplied order.
		 * Null or empty clears the property. The complete list is validated and
		 * snapshotted before replacing the prior value.
		 *
		 * @param icons icon descriptors, or null to clear
		 * @return this builder
		 * @throws NullPointerException if a list element is null
		 */
		@NonNull
		public OperationBuilder<@NonNull A> icons(
				@Nullable List<@NonNull McpIcon> icons) {
			this.state.icons = icons == null ? List.of()
					: List.copyOf(icons);
			return this;
		}

		/** @param toolAnnotations advisory tool annotations
		 * @return this builder */
		@NonNull
		public OperationBuilder<@NonNull A> toolAnnotations(
				@NonNull McpToolAnnotations toolAnnotations) {
			this.state.toolAnnotations = requireNonNull(toolAnnotations);
			return this;
		}

		/**
		 * Sets typed Apps association and audience metadata.
		 *
		 * <p>Typed configuration owns {@code ui.resourceUri} and
		 * {@code ui.visibility}; raw declarations of either field conflict even
		 * when their values agree. Unrelated raw metadata is retained. An
		 * associated UI resource is checked when the endpoint is built.
		 *
		 * @param appToolMetadata typed Apps metadata
		 * @return this builder
		 * @throws NullPointerException if the metadata is null
		 * @throws IllegalArgumentException if raw metadata declares an owned field
		 */
		@NonNull
		public OperationBuilder<@NonNull A> appToolMetadata(
				@NonNull McpAppToolMetadata appToolMetadata) {
			requireNonNull(appToolMetadata);
			if (!this.state.protocolVersions.containsAll(
					appToolMetadata.getProtocolVersions()))
				throw new IllegalArgumentException(
						"MCP Apps revisions must be a subset of tool revisions.");
			McpAppMetadataSupport.effectiveToolMetadata(this.state.metadata,
					appToolMetadata);
			this.state.appToolMetadata = appToolMetadata;
			return this;
		}

		/**
		 * Sets a named rate-limiter override.
		 *
		 * <p>Named and direct setter calls are last-call-wins.
		 *
		 * @param rateLimiterName nonblank name in the server limiter registry
		 * @return this builder
		 */
		@NonNull
		public OperationBuilder<@NonNull A> rateLimiterName(
				@NonNull String rateLimiterName) {
			this.state.rateLimiterName = requireNonBlank(rateLimiterName,
					"Rate-limiter name");
			this.state.rateLimiter = null;
			return this;
		}

		/**
		 * Sets a direct rate-limiter override.
		 *
		 * <p>Named and direct setter calls are last-call-wins.
		 *
		 * @param rateLimiter direct application limiter
		 * @return this builder
		 */
		@NonNull
		public OperationBuilder<@NonNull A> rateLimiter(
				@NonNull McpRateLimiter rateLimiter) {
			this.state.rateLimiter = requireNonNull(rateLimiter);
			this.state.rateLimiterName = null;
			return this;
		}

		/**
		 * Controls canonical JSON text mirroring for structured tool content.
		 *
		 * <p>Mirroring is enabled by default. Pass {@code false} to opt out.
		 * The default is defined by Soklet's supported MCP profile and does not
		 * automatically follow newer MCP revisions.
		 *
		 * @param structuredContentMirroredAsText whether mirroring is enabled
		 * @return this builder
		 * @throws NullPointerException if {@code structuredContentMirroredAsText}
		 *                              is null
		 */
		@NonNull
		public OperationBuilder<@NonNull A> structuredContentMirroredAsText(
				@NonNull Boolean structuredContentMirroredAsText) {
			this.state.structuredContentMirroredAsText =
					requireNonNull(structuredContentMirroredAsText);
			return this;
		}

		/**
		 * Replaces input-request declarations in supplied order.
		 * Null or empty clears the property. The complete list is validated and
		 * snapshotted before replacing the prior value.
		 *
		 * @param inputRequestDeclarations input-request declarations, or null to clear
		 * @return this builder
		 * @throws NullPointerException if a list element is null
		 */
		@NonNull
		public OperationBuilder<@NonNull A> inputRequestDeclarations(
				@Nullable List<@NonNull McpInputRequestDeclaration> inputRequestDeclarations) {
			this.state.inputRequestDeclarations = inputRequestDeclarations == null ? List.of()
					: List.copyOf(inputRequestDeclarations);
			return this;
		}

		/**
		 * Sets the request-state contract for this advanced operation.
		 *
		 * @param requestStateMode request-state mode
		 * @return this builder
		 */
		@NonNull
		public OperationBuilder<@NonNull A> requestStateMode(
				@NonNull McpRequestStateMode requestStateMode) {
			this.state.requestStateMode = requireNonNull(requestStateMode);
			return this;
		}

		/** @param metadata protocol extension metadata
		 * @return this builder
		 * @throws IllegalArgumentException if raw Apps metadata is malformed or
		 * conflicts with typed Apps metadata */
		@NonNull
		public OperationBuilder<@NonNull A> metadata(@NonNull McpJsonObject metadata) {
			requireNonNull(metadata);
			McpAppMetadataSupport.effectiveToolMetadata(metadata,
					this.state.appToolMetadata);
			this.state.metadata = metadata;
			return this;
		}

		/** @return immutable tool registration */
		@NonNull
		public McpToolRegistration<@NonNull A> build() {
			return new McpToolRegistration<>(this.state);
		}
	}

	/**
	 * Builder for a tool that always completes with a supported structured Java
	 * result.
	 *
	 * <p>The staged type declaration is the sole source for schema derivation
	 * and intrinsic conversion. This builder intentionally has no output-type,
	 * output-schema, or converter override.
	 *
	 * @param <A> argument type
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class CompleteBuilder<A> {
		@NonNull
		private final RegistrationState<A> state;

		private CompleteBuilder(@NonNull RegistrationState<A> state) {
			this.state = requireNonNull(state);
		}

		/** @param title human-readable title
		 * @return this builder */
		@NonNull
		public CompleteBuilder<@NonNull A> title(@NonNull String title) {
			this.state.title = McpContentValueSupport.requireWellFormedString(title);
			return this;
		}

		/** @param description human-readable description
		 * @return this builder */
		@NonNull
		public CompleteBuilder<@NonNull A> description(
				@NonNull String description) {
			this.state.description = McpContentValueSupport.requireWellFormedString(description);
			return this;
		}

		/**
		 * Replaces icon descriptors in supplied order.
		 * Null or empty clears the property. The complete list is validated and
		 * snapshotted before replacing the prior value.
		 *
		 * @param icons icon descriptors, or null to clear
		 * @return this builder
		 * @throws NullPointerException if a list element is null
		 */
		@NonNull
		public CompleteBuilder<@NonNull A> icons(
				@Nullable List<@NonNull McpIcon> icons) {
			this.state.icons = icons == null ? List.of()
					: List.copyOf(icons);
			return this;
		}

		/** @param toolAnnotations advisory tool annotations
		 * @return this builder */
		@NonNull
		public CompleteBuilder<@NonNull A> toolAnnotations(
				@NonNull McpToolAnnotations toolAnnotations) {
			this.state.toolAnnotations = requireNonNull(toolAnnotations);
			return this;
		}

		/**
		 * Sets typed Apps association and audience metadata.
		 *
		 * <p>Typed configuration owns {@code ui.resourceUri} and
		 * {@code ui.visibility}; raw declarations of either field conflict even
		 * when their values agree. Unrelated raw metadata is retained. An
		 * associated UI resource is checked when the endpoint is built.
		 *
		 * @param appToolMetadata typed Apps metadata
		 * @return this builder
		 * @throws NullPointerException if the metadata is null
		 * @throws IllegalArgumentException if raw metadata declares an owned field
		 */
		@NonNull
		public CompleteBuilder<@NonNull A> appToolMetadata(
				@NonNull McpAppToolMetadata appToolMetadata) {
			requireNonNull(appToolMetadata);
			if (!this.state.protocolVersions.containsAll(
					appToolMetadata.getProtocolVersions()))
				throw new IllegalArgumentException(
						"MCP Apps revisions must be a subset of tool revisions.");
			McpAppMetadataSupport.effectiveToolMetadata(this.state.metadata,
					appToolMetadata);
			this.state.appToolMetadata = appToolMetadata;
			return this;
		}

		/**
		 * Sets a named rate-limiter override.
		 *
		 * <p>Named and direct setter calls are last-call-wins.
		 *
		 * @param rateLimiterName nonblank name in the server limiter registry
		 * @return this builder
		 */
		@NonNull
		public CompleteBuilder<@NonNull A> rateLimiterName(
				@NonNull String rateLimiterName) {
			this.state.rateLimiterName = requireNonBlank(rateLimiterName,
					"Rate-limiter name");
			this.state.rateLimiter = null;
			return this;
		}

		/**
		 * Sets a direct rate-limiter override.
		 *
		 * <p>Named and direct setter calls are last-call-wins.
		 *
		 * @param rateLimiter direct application limiter
		 * @return this builder
		 */
		@NonNull
		public CompleteBuilder<@NonNull A> rateLimiter(
				@NonNull McpRateLimiter rateLimiter) {
			this.state.rateLimiter = requireNonNull(rateLimiter);
			this.state.rateLimiterName = null;
			return this;
		}

		/**
		 * Controls canonical JSON text mirroring for structured tool content.
		 *
		 * <p>Mirroring is enabled by default. Pass {@code false} to opt out.
		 * The default is defined by Soklet's supported MCP profile and does not
		 * automatically follow newer MCP revisions.
		 *
		 * @param structuredContentMirroredAsText whether mirroring is enabled
		 * @return this builder
		 * @throws NullPointerException if {@code structuredContentMirroredAsText}
		 *                              is null
		 */
		@NonNull
		public CompleteBuilder<@NonNull A> structuredContentMirroredAsText(
				@NonNull Boolean structuredContentMirroredAsText) {
			this.state.structuredContentMirroredAsText =
					requireNonNull(structuredContentMirroredAsText);
			return this;
		}

		/** @param metadata protocol extension metadata
		 * @return this builder
		 * @throws IllegalArgumentException if raw Apps metadata is malformed or
		 * conflicts with typed Apps metadata */
		@NonNull
		public CompleteBuilder<@NonNull A> metadata(
				@NonNull McpJsonObject metadata) {
			requireNonNull(metadata);
			McpAppMetadataSupport.effectiveToolMetadata(metadata,
					this.state.appToolMetadata);
			this.state.metadata = metadata;
			return this;
		}

		/** @return immutable tool registration */
		@NonNull
		public McpToolRegistration<@NonNull A> build() {
			return new McpToolRegistration<>(this.state);
		}
	}

	@NonNull
	private static String requireNonBlank(@NonNull String value,
			@NonNull String description) {
		requireNonNull(value);
		McpContentValueSupport.requireWellFormedString(value);
		if (value.isBlank())
			throw new IllegalArgumentException(
					description + " must not be blank.");
		return value;
	}

	@ThreadSafe
	@FunctionalInterface
	private interface ArgumentDecoder<A> {
		@NonNull
		A decode(@NonNull McpJsonObject rawArguments);
	}

	@ThreadSafe
	private static final class DefaultToolArguments<A>
			implements McpToolArguments<A> {
		@NonNull
		private final A arguments;
		@NonNull
		private final McpJsonObject rawArguments;

		private DefaultToolArguments(@NonNull A arguments,
				@NonNull McpJsonObject rawArguments) {
			this.arguments = requireNonNull(arguments);
			this.rawArguments = requireNonNull(rawArguments);
		}

		@Override
		@NonNull
		public A getConvertedArguments() {
			return this.arguments;
		}

		@Override
		@NonNull
		public McpJsonObject getRawArguments() {
			return this.rawArguments;
		}
	}

	@NotThreadSafe
	private static final class RegistrationState<A> {
		@NonNull
		private final String name;
		@NonNull
		private final Set<@NonNull McpProtocolVersion> protocolVersions;
		@NonNull
		private final Type argumentType;
		@NonNull
		private final McpToolSchema inputSchema;
		@NonNull
		private final McpMirroredHeaderPlan mirroredHeaderPlan;
		@Nullable
		private final Type outputType;
		@Nullable
		private final McpToolSchema outputSchema;
		@Nullable
		private final OutputValidator outputValidator;
		@NonNull
		private final McpToolHandler<A> handler;
		@NonNull
		private final ArgumentDecoder<A> argumentDecoder;
		@Nullable
		private String title;
		@Nullable
		private String description;
		@NonNull
		private List<@NonNull McpIcon> icons = List.of();
		@Nullable
		private McpToolAnnotations toolAnnotations;
		@Nullable
		private McpAppToolMetadata appToolMetadata;
		@Nullable
		private String rateLimiterName;
		@Nullable
		private McpRateLimiter rateLimiter;
		private boolean structuredContentMirroredAsText = true;
		private final boolean taskRequired;
		@NonNull
		private List<@NonNull McpInputRequestDeclaration>
				inputRequestDeclarations = List.of();
		@NonNull
		private McpRequestStateMode requestStateMode = McpRequestStateMode.NONE;
		@NonNull
		private McpJsonObject metadata = McpJsonObject.emptyInstance();

		private RegistrationState(@NonNull String name,
				@NonNull Set<@NonNull McpProtocolVersion> protocolVersions,
				@NonNull Type argumentType, @NonNull McpToolSchema inputSchema,
				@NonNull McpMirroredHeaderPlan mirroredHeaderPlan,
				@Nullable Type outputType, @Nullable McpToolSchema outputSchema,
				@Nullable OutputValidator outputValidator,
				@NonNull McpToolHandler<A> handler,
				@NonNull ArgumentDecoder<A> argumentDecoder,
				boolean taskRequired) {
			this.name = McpContentValueSupport.requireWellFormedString(name);
			this.protocolVersions = requireNonNull(protocolVersions);
			this.argumentType = requireNonNull(argumentType);
			this.inputSchema = requireNonNull(inputSchema);
			this.mirroredHeaderPlan = requireNonNull(mirroredHeaderPlan);
			this.outputType = outputType;
			this.outputSchema = outputSchema;
			this.outputValidator = outputValidator;
			this.handler = requireNonNull(handler);
			this.argumentDecoder = requireNonNull(argumentDecoder);
			this.taskRequired = taskRequired;
			if ((this.outputSchema == null) != (this.outputValidator == null)
					|| this.outputType != null && this.outputSchema == null)
				throw new IllegalArgumentException(
						"An output schema requires a validator, and a Java output type requires a schema.");
			if (this.taskRequired && this.outputSchema == null)
				throw new IllegalArgumentException(
						"A task-required registration must declare an output schema.");
		}
	}
}
