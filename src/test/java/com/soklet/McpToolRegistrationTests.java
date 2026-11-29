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

import com.soklet.annotation.McpHeader;
import com.soklet.converter.TypeReference;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the public staged MCP tool-registration surface.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
class McpToolRegistrationTests {
	@Test
	void typedRegistrationCompilesSchemasAndInvokesThroughOneBindingPlan()
			throws Exception {
		AtomicReference<McpJsonObject> rawArguments = new AtomicReference<>();
		McpToolRegistration<Arguments> registration =
				McpToolRegistration.withName("catalog.search", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.handler((request, arguments, features) -> {
							rawArguments.set(arguments.getRawArguments());
							assertEquals(" exact ", arguments.getConvertedArguments().query());
							assertEquals(List.of(2, 5),
									arguments.getConvertedArguments().pageSizes());
							return new Result(List.of(new Item("a", 7)));
						})
						.title("Catalog search")
						.description("Searches the catalog")
						.metadata(McpJsonObject.builder()
								.put("owner", "catalog")
								.build())
						.build();
		McpJsonObject input = McpJsonObject.builder()
				.put("query", " exact ")
				.put("pageSizes", McpJsonArray.fromElements(List.of(
						McpJsonNumber.fromValue(java.math.BigDecimal.valueOf(2)),
						McpJsonNumber.fromValue(java.math.BigDecimal.valueOf(5)))))
				.build();

		McpCompleteResult result = assertInstanceOf(McpCompleteResult.class,
				registration.invoke(requestContext(), input,
						McpInvocationFeatures.fromFeatures(Map.of())));
		McpToolOutput output = assertInstanceOf(McpToolOutput.class,
				result.getPayload());
		McpJsonObject structured = assertInstanceOf(McpJsonObject.class,
				output.getStructuredContent().orElseThrow());

		assertSame(input, rawArguments.get());
		assertEquals("catalog.search", registration.getName());
		assertEquals("Catalog search", registration.getTitle().orElseThrow());
		assertEquals("Searches the catalog",
				registration.getDescription().orElseThrow());
		assertEquals("catalog", ((McpJsonString) registration.getMetadata()
				.find("owner").orElseThrow()).getValue());
		assertEquals(Arguments.class, registration.getArgumentType());
		assertEquals(Result.class, registration.getOutputType().orElseThrow());
		assertEquals(McpJsonString.fromValue("object"), registration.getInputSchema()
				.getDocument().find("type").orElseThrow());
		assertEquals(McpJsonString.fromValue("object"), registration.getOutputSchema()
				.orElseThrow().getDocument().find("type").orElseThrow());
		assertTrue(registration.isStructuredContentMirroredAsText());
		McpJsonArray items = assertInstanceOf(McpJsonArray.class,
				structured.find("items").orElseThrow());
		McpJsonObject item = assertInstanceOf(McpJsonObject.class,
				items.getElements().get(0));
		assertEquals(McpJsonString.fromValue("a"),
				item.find("identifier").orElseThrow());
	}

	@Test
	void typedOperationRegistrationRetainsEventualOutputContractAndRequiresTasks()
			throws Exception {
		McpToolRegistration<Arguments> registration =
				McpToolRegistration.withName("reports.generate", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.operationHandler((request, arguments, features) -> {
							assertEquals("exact",
									arguments.getConvertedArguments().query());
							return McpTaskCreatedResult.<Result>fromTaskId("task-1");
						})
						.title("Generate report")
						.build();

		McpTaskCreatedResult<?> result = assertInstanceOf(
				McpTaskCreatedResult.class,
				registration.invoke(requestContext(), argumentsJson(),
						McpInvocationFeatures.fromFeatures(Map.of())));

		assertEquals("task-1", result.getTaskId());
		assertEquals(Result.class, registration.getOutputType().orElseThrow());
		assertEquals(McpJsonString.fromValue("object"), registration
				.getOutputSchema().orElseThrow().getDocument()
				.find("type").orElseThrow());
		assertFalse(registration.isStructuredOutputValid(McpJsonObject.emptyInstance()));
		assertTrue(registration.isTaskRequired());

		McpToolRegistration<Arguments> alwaysComplete =
				McpToolRegistration.withName("reports.inline", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.handler((request, arguments, features) ->
								new Result(List.of()))
						.build();
		McpToolRegistration<Arguments> dynamic =
				McpToolRegistration.withName("reports.dynamic", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(Arguments.class)
						.handler((request, arguments, features) ->
								McpTaskCreatedResult.<Result>fromTaskId("task-2"))
						.build();
		McpToolRegistration<Arguments> typedInlineOperation =
				McpToolRegistration.withName("reports.inline-operation", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.inlineOperationHandler((request, arguments, features) ->
								McpCompleteResult.fromToolErrorText(
										"report unavailable"))
						.build();

		assertFalse(alwaysComplete.isTaskRequired());
		assertFalse(dynamic.isTaskRequired());
		assertTrue(dynamic.getOutputType().isEmpty());
		assertFalse(typedInlineOperation.isTaskRequired());
		assertEquals(Result.class,
				typedInlineOperation.getOutputType().orElseThrow());
		assertTrue(typedInlineOperation.getOutputSchema().isPresent());
		McpCompleteResult inlineError = assertInstanceOf(McpCompleteResult.class,
				typedInlineOperation.invoke(requestContext(), argumentsJson(),
						McpInvocationFeatures.fromFeatures(Map.of())));
		assertTrue(assertInstanceOf(McpToolOutput.class,
				inlineError.getPayload()).isError());
		assertThrows(NullPointerException.class, () ->
				McpToolRegistration.withName("null-task-handler", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.operationHandler(null));
		assertThrows(NullPointerException.class, () ->
				McpToolRegistration.withName("null-inline-operation-handler", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.inlineOperationHandler(null));
	}

	@Test
	void mirroredHeadersArePublishedAndRejectedOutsideTheirInputContract() {
		McpToolRegistration<MirroredArguments> registration =
				McpToolRegistration.withName("mirrored", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(MirroredArguments.class)
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolText("done"))
						.build();
		McpJsonObject inputSchema = registration.getInputSchema().getDocument();

		assertEquals(McpJsonString.fromValue("Tenant"),
				property(inputSchema, "tenant").find("x-mcp-header")
						.orElseThrow());
		McpJsonObject routing = property(inputSchema, "routing");
		assertEquals(McpJsonString.fromValue("Dry-Run"),
				property(routing, "dryRun").find("x-mcp-header")
						.orElseThrow());
		assertEquals(McpJsonString.fromValue("Shard"),
				property(routing, "shard").find("x-mcp-header")
						.orElseThrow());
		assertTrue(property(inputSchema, "unmirrored")
				.find("x-mcp-header").isEmpty());

		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("invalid-header-name", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(InvalidHeaderName.class));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("duplicate-header-name", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(DuplicateHeaders.class));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("nonprimitive-header", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(NonprimitiveHeader.class));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("mirrored-output", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(MirroredArguments.class, MirroredOutput.class));
	}

	@Test
	void allClassAndTypeReferenceCombinationsAreAvailable() {
		TypeReference<Arguments> argumentType =
				new TypeReference<>() {};
		TypeReference<List<Item>> results =
				new TypeReference<>() {};

		assertEquals(Result.class, McpToolRegistration.withName("one", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(Arguments.class, Result.class)
				.handler((request, arguments, features) ->
						new Result(List.of()))
				.build().getOutputType().orElseThrow());
		assertEquals(results.getType(), McpToolRegistration.withName("two", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(Arguments.class, results)
				.handler((request, arguments, features) -> List.of())
				.build().getOutputType().orElseThrow());
		assertEquals(argumentType.getType(), McpToolRegistration.withName("three", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(argumentType, Result.class)
				.handler((request, arguments, features) ->
						new Result(List.of()))
				.build().getArgumentType());
		assertEquals(results.getType(), McpToolRegistration.withName("four", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(argumentType, results)
				.handler((request, arguments, features) -> List.of())
				.build().getOutputType().orElseThrow());
	}

	@Test
	void advancedAndRawRegistrationsUseTheirSelectedArgumentModels()
			throws Exception {
		McpToolRegistration<Arguments> advanced =
				McpToolRegistration.withName("advanced", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(Arguments.class)
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolText(
										arguments.getConvertedArguments().query()))
						.structuredContentMirroredAsText(false)
						.build();
		McpToolRegistration<McpJsonObject> raw =
				McpToolRegistration.withName("raw", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.jsonObjectArguments()
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolStructuredContent(
										arguments.getConvertedArguments()))
						.build();
		McpJsonObject input = argumentsJson();
		assertThrows(NullPointerException.class, () -> McpToolRegistration
				.withName("advanced-null-mirror", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentType(Arguments.class)
				.handler((request, arguments, features) ->
						McpCompleteResult.fromToolText("done"))
				.structuredContentMirroredAsText(null));
		assertThrows(NullPointerException.class, () -> McpToolRegistration
				.withName("typed-null-mirror", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(Arguments.class, Result.class)
				.handler((request, arguments, features) -> new Result(List.of()))
				.structuredContentMirroredAsText(null));

		McpCompleteResult advancedResult =
				assertInstanceOf(McpCompleteResult.class,
						advanced.invoke(requestContext(), input,
								McpInvocationFeatures.fromFeatures(Map.of())));
		McpCompleteResult rawResult = assertInstanceOf(McpCompleteResult.class,
				raw.invoke(requestContext(), input,
						McpInvocationFeatures.fromFeatures(Map.of())));

		assertEquals("exact", ((McpTextContent) ((McpToolOutput)
				advancedResult.getPayload()).getContent().get(0)).getText());
		assertSame(input, ((McpToolOutput) rawResult.getPayload())
				.getStructuredContent().orElseThrow());
		assertFalse(advanced.isStructuredContentMirroredAsText());
		assertTrue(raw.isStructuredContentMirroredAsText());
		assertEquals(McpJsonObject.class, raw.getArgumentType());
		assertEquals(McpJsonString.fromValue("object"),
				raw.getInputSchema().getDocument().find("type").orElseThrow());
		assertTrue(raw.getOutputType().isEmpty());
		assertTrue(raw.getOutputSchema().isEmpty());
	}

	@Test
	void validatesNamesTypesArgumentsAndHandlerResultsSynchronously() {
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28)));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("contains spaces", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28)));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("a".repeat(129), java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28)));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("bad-input", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(String.class));
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("bad-output", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, String.class));

		McpToolRegistration<Arguments> nullResult =
				McpToolRegistration.withName("null-result", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentAndOutputTypes(Arguments.class, Result.class)
						.handler((request, arguments, features) -> null)
						.build();
		assertThrows(NullPointerException.class, () -> nullResult.invoke(
				requestContext(), argumentsJson(),
				McpInvocationFeatures.fromFeatures(Map.of())));
	}

	@Test
	void distinguishesInvalidArgumentsFromApplicationHandlerFailures() {
		IllegalArgumentException expectedApplicationFailure =
				new IllegalArgumentException("application failure");
		McpToolRegistration<Arguments> registration =
				McpToolRegistration.withName("failure-classification", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(Arguments.class)
						.handler((request, arguments, features) -> {
							throw expectedApplicationFailure;
						})
						.build();
		McpJsonObject invalidArguments = McpJsonObject.builder()
				.put("query", "missing required pageSizes")
				.build();

		McpInvalidToolArgumentsException invalidFailure = assertThrows(
				McpInvalidToolArgumentsException.class,
				() -> registration.invoke(requestContext(), invalidArguments,
						McpInvocationFeatures.fromFeatures(Map.of())));
		assertInstanceOf(IllegalArgumentException.class,
				invalidFailure.getCause());

		IllegalArgumentException applicationFailure = assertThrows(
				IllegalArgumentException.class,
				() -> registration.invoke(requestContext(), argumentsJson(),
						McpInvocationFeatures.fromFeatures(Map.of())));
		assertSame(expectedApplicationFailure, applicationFailure);
		assertFalse(applicationFailure
				instanceof McpInvalidToolArgumentsException);
	}

	@Test
	void authoredInputSchemaPreservesEnforcesAndDerivesMirroredHeaders()
			throws Exception {
		McpJsonObject tenantSchema = McpJsonObject.builder()
				.put("type", "string")
				.put("x-mcp-header", "Tenant")
				.build();
		McpJsonObject emailSchema = McpJsonObject.builder()
				.put("type", "string")
				.build();
		McpJsonObject inputSchema = McpJsonObject.builder()
				.put("$schema",
						"https://json-schema.org/draft/2020-12/schema")
				.put("type", "object")
				.put("properties", McpJsonObject.builder()
						.put("tenant", tenantSchema)
						.put("email", emailSchema)
						.build())
				.put("required", McpJsonArray.fromElements(List.of(
						McpJsonString.fromValue("tenant"),
						McpJsonString.fromValue("email"))))
				.put("additionalProperties", false)
				.build();
		AtomicReference<McpJsonObject> decodedArguments = new AtomicReference<>();
		McpToolRegistration<McpJsonObject> registration =
				McpToolRegistration.withName("conformance_schema", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.inputSchema(inputSchema)
						.handler((request, arguments, features) -> {
							decodedArguments.set(arguments.getConvertedArguments());
							return McpCompleteResult.fromToolText("done");
						})
						.build();
		McpJsonObject validArguments = McpJsonObject.builder()
				.put("tenant", "tenant-a")
				.put("email", "a@example.test")
				.build();

		assertTrue(Modifier.isPublic(McpToolRegistration.ArgumentTypeStage.class
				.getDeclaredMethod("inputSchema", McpJsonObject.class)
				.getModifiers()));
		assertSame(inputSchema, registration.getInputSchema().getDocument());
		assertEquals(McpJsonObject.class, registration.getArgumentType());
		assertEquals(1,
				registration.getMirroredHeaderPlan().declarations().size());
		var declaration =
				registration.getMirroredHeaderPlan().declarations().get(0);
		assertEquals("Mcp-Param-Tenant", declaration.headerName());
		assertEquals(List.of("tenant"), declaration.argumentPropertyPath());

		registration.invoke(requestContext(), validArguments,
				McpInvocationFeatures.fromFeatures(Map.of()));
		assertSame(validArguments, decodedArguments.get());
		assertThrows(McpInvalidToolArgumentsException.class,
				() -> registration.invoke(requestContext(),
						McpJsonObject.builder()
								.put("tenant", "tenant-a")
								.build(),
						McpInvocationFeatures.fromFeatures(Map.of())));

		McpJsonObject unsupportedSchema = McpJsonObject.builder()
				.put("type", "object")
				.put("unknown-keyword", true)
				.build();
		assertThrows(IllegalArgumentException.class,
				() -> McpToolRegistration.withName("unsupported_schema", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.inputSchema(unsupportedSchema));
	}

	@Test
	void authoredOutputSchemasPreserveShapeAndValidateAtRegistration() {
		var stages = McpToolRegistration.withName("bounded", Set.of(McpProtocolVersion.V2026_07_28));
		McpJsonObject input = McpJsonObject.builder().put("type", "object").build();
		McpJsonObject output = McpJsonObject.builder().put("type", "array").put("minItems", 1)
				.put("maxItems", 2).put("items", McpJsonObject.builder().put("type", "string")
						.put("minLength", 1).put("maxLength", 1).build()).build();
		var stage = stages.inputAndOutputSchemas(input, output);
		var registration = stage.handler((request, arguments, features) -> McpJsonArray.builder().add("x").build()).build();
		assertSame(output, registration.getOutputSchema().orElseThrow().getDocument());
		assertTrue(registration.getOutputType().isEmpty());
		assertTrue(registration.isStructuredOutputValid(McpJsonArray.builder().add("🌲").build()));
		assertFalse(registration.isStructuredOutputValid(McpJsonArray.builder().add("ab").build()));
		assertFalse(registration.isStructuredOutputValid(McpJsonArray.builder().build()));
		assertTrue(stage.operationHandler((request, arguments, features) ->
				McpTaskCreatedResult.fromTaskId("pending")).build().isTaskRequired());
		assertFalse(stage.inlineOperationHandler((request, arguments, features) ->
				McpCompleteResult.fromToolErrorText("declined")).build().isTaskRequired());
		for (String keyword : List.of("minItems", "maxItems", "minLength", "maxLength")) {
			assertThrows(IllegalArgumentException.class, () -> stages.inputAndOutputSchemas(input,
					McpJsonObject.builder().put(keyword, -1).build()));
			assertThrows(IllegalArgumentException.class, () -> stages.inputAndOutputSchemas(input,
					McpJsonObject.builder().put(keyword, McpJsonNumber.fromValue(new java.math.BigDecimal("1.5"))).build()));
		}
		assertThrows(IllegalArgumentException.class, () -> stages.inputAndOutputSchemas(input,
				McpJsonObject.builder().put("type", "string").put("x-mcp-header", "Name").build()));
	}

	@Test
	void rateLimiterSelectionIsLastCallWins() {
		McpRateLimiter direct =
				context -> McpRateLimitDecision.allowed();
		McpToolRegistration<Arguments> named =
				McpToolRegistration.withName("named", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(Arguments.class)
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolText("done"))
						.rateLimiter(direct)
						.rateLimiterName("distributed")
						.build();
		McpToolRegistration<Arguments> directLast =
				McpToolRegistration.withName("direct", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(Arguments.class)
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolText("done"))
						.rateLimiterName("distributed")
						.rateLimiter(direct)
						.build();

		assertEquals("distributed",
				named.getRateLimiterName().orElseThrow());
		assertTrue(named.getRateLimiter().isEmpty());
		assertSame(direct, directLast.getRateLimiter().orElseThrow());
		assertTrue(directLast.getRateLimiterName().isEmpty());
		assertThrows(IllegalArgumentException.class, () ->
				McpToolRegistration.withName("blank-limiter", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.argumentType(Arguments.class)
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolText("done"))
						.rateLimiterName(" "));
	}

	@Test
	void invocationFeaturesCopyValidateAndUseExactClassLookup() {
		Feature feature = new Feature();
		Map<Class<?>, Object> mutable = new LinkedHashMap<>();
		mutable.put(FeatureContract.class, feature);
		McpInvocationFeatures features =
				McpInvocationFeatures.fromFeatures(mutable);
		mutable.clear();

		assertSame(feature,
				features.find(FeatureContract.class).orElseThrow());
		assertSame(feature, features.require(FeatureContract.class));
		assertTrue(features.find(Feature.class).isEmpty());
		assertThrows(IllegalStateException.class,
				() -> features.require(Runnable.class));
		Map<Class<?>, Object> invalid = new LinkedHashMap<>();
		invalid.put(Runnable.class, feature);
		assertThrows(IllegalArgumentException.class,
				() -> McpInvocationFeatures.fromFeatures(invalid));
	}

	private static McpJsonObject argumentsJson() {
		return McpJsonObject.builder()
				.put("query", "exact")
				.put("pageSizes", McpJsonArray.fromElements(List.of()))
				.build();
	}

	private static McpJsonObject property(McpJsonObject schema, String name) {
		McpJsonObject properties = assertInstanceOf(McpJsonObject.class,
				schema.find("properties").orElseThrow());
		return assertInstanceOf(McpJsonObject.class,
				properties.find(name).orElseThrow());
	}

	private static McpRequestContext requestContext() {
		return new McpRequestContext() {
			@Override
			public Request getRequest() {
				throw new UnsupportedOperationException();
			}

			@Override
			public McpEndpoint getEndpoint() {
				throw new UnsupportedOperationException();
			}

			@Override
			public Map<String, String> getEndpointPathParameters() {
				return Map.of();
			}

			@Override
			public String getJsonRpcMethod() {
				return "tools/call";
			}

			@Override
			public Optional<McpRequestId> getRequestId() {
				return Optional.of(McpRequestId.fromString("test"));
			}

			@Override
			public McpProtocolVersion getProtocolVersion() {
				return McpProtocolVersion.V2026_07_28;
			}

			@Override
			public Optional<String> getOperationName() {
				return Optional.empty();
			}

			@Override
			public Optional<McpImplementation> getClientInfo() {
				return Optional.empty();
			}

			@Override
			public McpClientCapabilities getClientCapabilities() {
				throw new UnsupportedOperationException();
			}

			@Override
			public McpJsonObject getRequestMetadata() {
				return McpJsonObject.emptyInstance();
			}

			@Override
			public McpInputResponses getInputResponses() {
				return McpInputResponses.emptyInstance();
			}

			@Override
			public Optional<McpJsonValue> getFrameworkRequestState() {
				return Optional.empty();
			}

			@Override
			public Optional<String> getApplicationRequestState() {
				return Optional.empty();
			}

			@Override
			public Optional<TraceContext> getTraceContext() {
				return Optional.empty();
			}

			@Override
			public Map<String, String> getBaggage() {
				return Map.of();
			}

			@Override
			public McpAdmissionIdentity getAdmissionIdentity() {
				return McpAdmissionIdentity.anonymousInstance();
			}
		};
	}

	private interface FeatureContract {
	}

	private static final class Feature implements FeatureContract {
	}

	private record Arguments(String query, List<Integer> pageSizes) {
	}

	private record Result(List<Item> items) {
	}

	private record Item(String identifier, int score) {
	}

	private record MirroredArguments(
			@McpHeader(name = "Tenant") String tenant, Routing routing,
			String unmirrored) {
	}

	private record Routing(@McpHeader(name = "Dry-Run") boolean dryRun,
			@McpHeader(name = "Shard") int shard) {
	}

	private record InvalidHeaderName(@McpHeader(name = "bad name") String value) {
	}

	private record DuplicateHeaders(@McpHeader(name = "Tenant") String first,
			@McpHeader(name = "tenant") boolean second) {
	}

	private record NonprimitiveHeader(@McpHeader(name = "Routing") Routing routing) {
	}

	private record MirroredOutput(@McpHeader(name = "Output") String value) {
	}
}
