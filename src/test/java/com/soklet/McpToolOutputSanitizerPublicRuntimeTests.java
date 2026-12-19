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

import com.soklet.internal.mcp.protocol.McpJsonLimits;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Black-box real-listener coverage for MCP tool-result sanitization.
 * The historical class name is retained for release-evidence references.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@Timeout(60)
public class McpToolOutputSanitizerPublicRuntimeTests {
	private static final String LOOPBACK = "127.0.0.1";
	private static final String MCP_PATH = "/mcp";
	private static final String PROTOCOL_VERSION = "2026-07-28";
	private static final String JSON_MEDIA_TYPE = "application/json";
	private static final LifecyclePolicy TEST_LIFECYCLE_POLICY =
			LifecyclePolicy.builder()
					.startupTimeout(Duration.ofSeconds(5))
					.startupCancelationTimeout(Duration.ofSeconds(2))
					.gracefulShutdownTimeout(Duration.ofSeconds(2))
					.forcedShutdownTimeout(Duration.ofSeconds(1))
					.build();

	@Test
	public void toBuilderPreservesEveryFieldAcrossSanitizerTransformations()
			throws Exception {
		McpTextContent first = McpTextContent.fromText("first");
		McpTextContent second = McpTextContent.fromText("second");
		McpJsonObject structured = McpJsonObject.builder()
				.put("nested", McpJsonArray.builder()
						.add("one").add("two").build())
				.build();
		McpToolOutput original = McpToolOutput.builder()
				.content(java.util.List.of(first, second))
				.structuredContent(structured)
				.error(false)
				.build();

		McpToolOutput copy = original.toBuilder().build();
		Assertions.assertNotSame(original, copy);
		Assertions.assertEquals(List.of(first, second), copy.getContent());
		Assertions.assertSame(structured,
				copy.getStructuredContent().orElseThrow());
		Assertions.assertFalse(copy.isError());

		McpToolOutput errorOnly = copy.toBuilder().error(true).build();
		Assertions.assertEquals(copy.getContent(), errorOnly.getContent());
		Assertions.assertSame(structured,
				errorOnly.getStructuredContent().orElseThrow());
		Assertions.assertTrue(errorOnly.isError());

		McpJsonObject replacement = McpJsonObject.builder()
				.put("replacement", true).build();
		McpToolOutput chained = errorOnly.toBuilder()
				.structuredContent(replacement).build();
		Assertions.assertEquals(List.of(first, second), chained.getContent());
		Assertions.assertSame(replacement,
				chained.getStructuredContent().orElseThrow());
		Assertions.assertTrue(chained.isError());
	}

	@Test
	public void sanitizerRunsAfterInterceptionAndSanitizesShortCircuits()
			throws Exception {
		List<String> stages = new ArrayList<>();
		AtomicInteger shortCircuitedHandlerInvocations = new AtomicInteger();
		McpToolRegistration<McpJsonObject> ordinaryTool = McpToolRegistration
				.withName("ordinary", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.jsonObjectArguments()
				.handler((request, arguments, features) -> {
					stages.add("handler:ordinary");
					return McpCompleteResult.fromToolText("UNSANITIZED-ORDINARY");
				})
				.build();
		McpToolRegistration<McpJsonObject> shortCircuitedTool = McpToolRegistration
				.withName("short-circuited", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.jsonObjectArguments()
				.handler((request, arguments, features) -> {
					shortCircuitedHandlerInvocations.incrementAndGet();
					return McpCompleteResult.fromToolText("HANDLER-MUST-NOT-RUN");
				})
				.build();
		McpHandlerInterceptor interceptor = (context, features, continuation) -> {
			String operation = context.getOperationName().orElseThrow();
			stages.add("interceptor-before:" + operation);
			McpOperationResult result;
			if (operation.equals("short-circuited"))
				result = McpCompleteResult.fromToolText(
						"UNSANITIZED-SHORT-CIRCUIT");
			else
				result = continuation.proceed();
			stages.add("interceptor-after:" + operation);
			return result;
		};
		McpToolResultSanitizer sanitizer = (request, toolName, rawArguments,
				completeResult) -> {
			stages.add("sanitizer:" + toolName);
			return completeResult.toBuilder()
					.payload(McpToolOutput.fromText("SANITIZED-" + toolName)).build();
		};
		McpServer server = server(List.of(ordinaryTool, shortCircuitedTool),
				interceptor, sanitizer);
		Soklet.run(managedSokletConfig(server), () -> {
			int port = boundPort(server);

			HttpResponse<String> ordinary = call(port, "ordered-ordinary",
					"ordinary", "{}");
			assertSuccess(ordinary, "ordered-ordinary");
			assertContains(ordinary.body(), "SANITIZED-ordinary");
			Assertions.assertFalse(
					ordinary.body().contains("UNSANITIZED-ORDINARY"),
					ordinary.body());
			Assertions.assertEquals(List.of("interceptor-before:ordinary",
					"handler:ordinary", "interceptor-after:ordinary",
					"sanitizer:ordinary"), stages);

			stages.clear();
			HttpResponse<String> shortCircuited = call(port,
					"ordered-short-circuit", "short-circuited", "{}");
			assertSuccess(shortCircuited, "ordered-short-circuit");
			assertContains(shortCircuited.body(), "SANITIZED-short-circuited");
			Assertions.assertFalse(shortCircuited.body()
					.contains("UNSANITIZED-SHORT-CIRCUIT"),
					shortCircuited.body());
			Assertions.assertEquals(List.of(
					"interceptor-before:short-circuited",
					"interceptor-after:short-circuited",
					"sanitizer:short-circuited"), stages);
			Assertions.assertEquals(0,
					shortCircuitedHandlerInvocations.get());
		});
	}

	@Test
	public void sanitizerNullAndExceptionsFailClosedWithoutOutputLeaks()
			throws Exception {
		assertSanitizerFailure("null-result",
				(request, toolName, rawArguments, output) -> null);
		assertSanitizerFailure("thrown-exception",
				(request, toolName, rawArguments, output) -> {
					throw new IllegalStateException(
							"SANITIZER-EXCEPTION-MUST-NOT-LEAK");
				});
	}

	@Test
	public void applicationResultBoundsFailClosedWithoutLeaksAndServerRecovers()
			throws Exception {
		String deepHandlerCanary = "DEEP-HANDLER-RESULT-MUST-NOT-LEAK";
		String deepMetadataCanary = "DEEP-METADATA-MUST-NOT-LEAK";
		String sanitizerCanary = "DEEP-SANITIZER-RESULT-MUST-NOT-LEAK";
		String wideCanary = "WIDE-CONTENT-MUST-NOT-LEAK";
		McpJsonValue deepHandlerResult = deeplyNestedJson(deepHandlerCanary);
		McpJsonObject deepMetadata = deeplyNestedObject(deepMetadataCanary);
		McpJsonValue deepSanitizerResult = deeplyNestedJson(sanitizerCanary);
		int wideContentCount = (McpJsonLimits.productionDefaults()
				.maximumNodeCount() - 6) / 3 + 1;
		McpToolOutput wideOutput = McpToolOutput.builder()
				.content(Collections.nCopies(wideContentCount,
						McpTextContent.fromText(wideCanary)))
				.build();

		List<McpToolRegistration<?>> tools = List.of(
				jsonTool("deep-handler", () ->
						McpCompleteResult.fromToolStructuredContent(
								deepHandlerResult)),
				jsonTool("deep-metadata", () ->
						McpCompleteResult.fromToolText("safe")
								.toBuilder().metadata(deepMetadata).build()),
				jsonTool("deep-sanitizer", () ->
						McpCompleteResult.fromToolText("raw-safe")),
				jsonTool("wide-content", () ->
						McpCompleteResult.fromToolOutput(wideOutput)),
				jsonTool("healthy", () ->
						McpCompleteResult.fromToolText("HEALTHY-AFTER-BOUNDS")));
		McpToolResultSanitizer sanitizer = (request, toolName, rawArguments,
				completeResult) -> toolName.equals("deep-sanitizer")
						? completeResult.toBuilder().payload(McpToolOutput
								.fromStructuredContent(deepSanitizerResult)).build()
						: completeResult;
		McpServer server = server(tools,
				McpHandlerInterceptor.passThroughInstance(), sanitizer);
		Soklet.run(managedSokletConfig(server), () -> {
			int port = boundPort(server);
			for (String toolName : List.of("deep-handler", "deep-metadata",
					"deep-sanitizer", "wide-content")) {
				HttpResponse<String> response = call(port, "bounded-" + toolName,
						toolName, "{}");
				assertFixedInternalError(response, "bounded-" + toolName);
				for (String canary : List.of(deepHandlerCanary,
						deepMetadataCanary, sanitizerCanary, wideCanary))
					Assertions.assertFalse(response.body().contains(canary),
							response.body());
			}

			HttpResponse<String> healthy = call(port, "bounded-healthy",
					"healthy", "{}");
			assertSuccess(healthy, "bounded-healthy");
			assertContains(healthy.body(), "HEALTHY-AFTER-BOUNDS");
		});
	}

	@Test
	public void typedMirrorsUseOnlySanitizedContentOnBothSidesOfTheReuseLimit()
			throws Exception {
		String original = "original-" + "海".repeat(512);
		String replacement = "replacement-" + "海".repeat(512);
		String large = "海".repeat(50_000);
		McpToolRegistration<TypedArguments> tool = McpToolRegistration
				.withName("document", Set.of(McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(TypedArguments.class, TypedResult.class)
				.handler((request, arguments, features) -> new TypedResult(
						arguments.getConvertedArguments().mode().equals("large") ? large : original))
				.build();
		McpToolResultSanitizer sanitizer = (request, name, arguments, result) -> {
			if (!arguments.find("mode").orElseThrow().equals(McpJsonString.fromValue("replace")))
				return result;
			McpJsonObject sanitized = McpJsonObject.builder().put("value", replacement).build();
			return result.toBuilder().payload(McpToolOutput.fromStructuredContent(sanitized)).build();
		};
		McpServer server = server(List.of(tool), McpHandlerInterceptor.passThroughInstance(), sanitizer);
		Soklet.run(managedSokletConfig(server), () -> {
			int port = boundPort(server);
			for (String mode : List.of("keep", "replace", "large")) {
				HttpResponse<String> response = call(port, mode, "document", "{\"mode\":\"" + mode + "\"}");
				assertSuccess(response, mode);
				String expected = switch (mode) {
					case "replace" -> replacement;
					case "large" -> large;
					default -> original;
				};
				assertContains(response.body(), "\"structuredContent\":{\"value\":\"" + expected + "\"}");
				assertContains(response.body(), "\"text\":\"{\\\"value\\\":\\\"" + expected + "\\\"}\"");
				if (mode.equals("replace"))
					Assertions.assertFalse(response.body().contains(original));
			}
		});
	}

	@Test
	public void equalTypedReplacementPreservesSanitizedMemberOrderAndDecimalScale()
			throws Exception {
		List<McpToolRegistration<?>> tools = new ArrayList<>();
		for (boolean mirror : List.of(true, false)) {
			tools.add(McpToolRegistration
					.withName("quote-" + mirror, Set.of(McpProtocolVersion.V2026_07_28))
					.argumentAndOutputTypes(TypedArguments.class, Quote.class)
					.handler((request, arguments, features) ->
							new Quote(new BigDecimal("1.5"), "USD"))
					.structuredContentMirroredAsText(mirror)
					.build());
		}
		McpToolResultSanitizer sanitizer = (request, name, arguments, result) -> {
			McpToolOutput output = (McpToolOutput) result.getPayload();
			McpJsonObject original = (McpJsonObject) output.getStructuredContent().orElseThrow();
			Assertions.assertEquals(List.of("amount", "currency"),
					List.copyOf(original.getMembers().keySet()));
			McpJsonObject replacement = McpJsonObject.builder()
					.put("currency", "USD")
					.put("amount", new BigDecimal("1.500"))
					.build();
			Assertions.assertEquals(original, replacement);
			return result.toBuilder().payload(output.toBuilder()
					.structuredContent(replacement).build()).build();
		};
		McpServer server = server(tools, McpHandlerInterceptor.passThroughInstance(), sanitizer);
		Soklet.run(managedSokletConfig(server), () -> {
			int port = boundPort(server);
			for (boolean mirror : List.of(true, false)) {
				String name = "quote-" + mirror;
				HttpResponse<String> response = call(port, name, name, "{\"mode\":\"quote\"}");
				assertSuccess(response, name);
				assertContains(response.body(),
						"\"structuredContent\":{\"currency\":\"USD\",\"amount\":1.500}");
				if (mirror)
					assertContains(response.body(),
							"\"text\":\"{\\\"currency\\\":\\\"USD\\\",\\\"amount\\\":1.500}\"");
				else
					assertContains(response.body(), "\"content\":[]");
			}
		});
	}

	@Test
	public void typedValidationUsesSanitizedOutputAndRequiresSuccessfulStructuredContent()
			throws Exception {
		AtomicInteger sanitizerInvocations = new AtomicInteger();
		McpToolRegistration<TypedArguments> tool = McpToolRegistration
				.withName("typed", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(TypedArguments.class, TypedResult.class)
				.handler((request, arguments, features) ->
						new TypedResult("ORIGINAL-TYPED-VALUE"))
				.build();
		McpToolRegistration<TypedArguments> toolWithoutMirror = McpToolRegistration
				.withName("typed-without-mirror", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.argumentAndOutputTypes(TypedArguments.class, TypedResult.class)
				.handler((request, arguments, features) ->
						new TypedResult("ORIGINAL-TYPED-VALUE"))
				.structuredContentMirroredAsText(false)
				.build();
		McpToolResultSanitizer sanitizer = (request, toolName, rawArguments,
				completeResult) -> {
			sanitizerInvocations.incrementAndGet();
			McpJsonString mode = Assertions.assertInstanceOf(McpJsonString.class,
					rawArguments.find("mode").orElseThrow());
			McpJsonObject validReplacement = McpJsonObject.builder()
					.put("value", "SANITIZED-TYPED-VALUE")
					.build();
			McpJsonObject invalidReplacement = McpJsonObject.builder()
					.put("unexpected", "INVALID-SANITIZED-VALUE")
					.build();
			McpToolOutput sanitizedOutput = switch (mode.getValue()) {
				case "valid-replacement" -> McpToolOutput
						.fromStructuredContent(validReplacement);
				case "valid-with-content" -> McpToolOutput.builder()
						.content(java.util.List.of(McpTextContent.fromText("SANITIZED-PRIMARY-CONTENT")))
						.structuredContent(validReplacement)
						.build();
				case "valid-error" -> McpToolOutput.builder()
						.structuredContent(validReplacement)
						.error(true)
						.build();
				case "omit-success" -> McpToolOutput
						.fromText("SANITIZED-OMITTED-SUCCESS");
				case "omit-error" -> McpToolOutput
						.fromErrorText("SANITIZED-OMITTED-ERROR");
				case "invalid-success" -> McpToolOutput.builder()
						.structuredContent(invalidReplacement)
						.build();
				case "invalid-error" -> McpToolOutput.builder()
						.structuredContent(invalidReplacement)
						.error(true)
						.build();
				default -> throw new IllegalArgumentException("Unknown test mode.");
			};
			return completeResult.toBuilder().payload(sanitizedOutput).build();
		};
		McpServer server = server(List.of(tool, toolWithoutMirror),
				McpHandlerInterceptor.passThroughInstance(), sanitizer);
		Soklet.run(managedSokletConfig(server), () -> {
			int port = boundPort(server);

			HttpResponse<String> validReplacement = call(port,
					"typed-valid-replacement", "typed",
					"{\"mode\":\"valid-replacement\"}");
			assertSuccess(validReplacement, "typed-valid-replacement");
			assertContains(validReplacement.body(),
					"\"structuredContent\":{\"value\":"
							+ "\"SANITIZED-TYPED-VALUE\"}");
			assertContains(validReplacement.body(),
					"\"text\":\"{\\\"value\\\":\\\"SANITIZED-TYPED-VALUE\\\"}\"");
			Assertions.assertFalse(validReplacement.body()
					.contains("ORIGINAL-TYPED-VALUE"), validReplacement.body());

			HttpResponse<String> validWithContent = call(port,
					"typed-valid-with-content", "typed",
					"{\"mode\":\"valid-with-content\"}");
			assertSuccess(validWithContent, "typed-valid-with-content");
			assertContains(validWithContent.body(), "SANITIZED-PRIMARY-CONTENT");
			assertContains(validWithContent.body(),
					"\"text\":\"{\\\"value\\\":\\\"SANITIZED-TYPED-VALUE\\\"}\"");

			HttpResponse<String> validError = call(port,
					"typed-valid-error", "typed",
					"{\"mode\":\"valid-error\"}");
			assertSuccess(validError, "typed-valid-error");
			assertContains(validError.body(), "\"isError\":true");
			assertContains(validError.body(),
					"\"text\":\"{\\\"value\\\":\\\"SANITIZED-TYPED-VALUE\\\"}\"");

			HttpResponse<String> disabledMirror = call(port,
					"typed-disabled-mirror", "typed-without-mirror",
					"{\"mode\":\"valid-with-content\"}");
			assertSuccess(disabledMirror, "typed-disabled-mirror");
			assertContains(disabledMirror.body(),
					"\"structuredContent\":{\"value\":"
							+ "\"SANITIZED-TYPED-VALUE\"}");
			Assertions.assertFalse(disabledMirror.body().contains(
					"\"text\":\"{\\\"value\\\":"), disabledMirror.body());

			HttpResponse<String> omittedSuccess = call(port,
					"typed-omit-success", "typed",
					"{\"mode\":\"omit-success\"}");
			assertFixedInternalError(omittedSuccess, "typed-omit-success");
			Assertions.assertFalse(omittedSuccess.body().contains(
					"SANITIZED-OMITTED-SUCCESS"), omittedSuccess.body());

			HttpResponse<String> omittedError = call(port,
					"typed-omit-error", "typed",
					"{\"mode\":\"omit-error\"}");
			assertSuccess(omittedError, "typed-omit-error");
			assertContains(omittedError.body(), "SANITIZED-OMITTED-ERROR");
			assertContains(omittedError.body(), "\"isError\":true");
			Assertions.assertFalse(
					omittedError.body().contains("\"structuredContent\""),
					omittedError.body());

			HttpResponse<String> invalidSuccess = call(port,
					"typed-invalid-success", "typed",
					"{\"mode\":\"invalid-success\"}");
			assertFixedInternalError(invalidSuccess,
					"typed-invalid-success");
			Assertions.assertFalse(invalidSuccess.body()
					.contains("INVALID-SANITIZED-VALUE"), invalidSuccess.body());

			HttpResponse<String> invalidError = call(port,
					"typed-invalid-error", "typed",
					"{\"mode\":\"invalid-error\"}");
			assertFixedInternalError(invalidError, "typed-invalid-error");
			Assertions.assertFalse(invalidError.body()
					.contains("INVALID-SANITIZED-VALUE"), invalidError.body());

			Assertions.assertEquals(8, sanitizerInvocations.get());
		});
	}

	private static void assertSanitizerFailure(String suffix,
			McpToolResultSanitizer sanitizer) throws Exception {
		String toolName = "sanitizer-failure-" + suffix;
		String handlerSecret = "HANDLER-OUTPUT-MUST-NOT-LEAK-" + suffix;
		McpToolRegistration<McpJsonObject> tool = McpToolRegistration
				.withName(toolName, java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.jsonObjectArguments()
				.handler((request, arguments, features) ->
						McpCompleteResult.fromToolText(handlerSecret))
				.build();
		McpServer server = server(List.of(tool),
				McpHandlerInterceptor.passThroughInstance(), sanitizer);
		Soklet.run(managedSokletConfig(server), () -> {
			String requestId = "failure-" + suffix;
			HttpResponse<String> response = call(boundPort(server), requestId,
					toolName, "{}");
			assertFixedInternalError(response, requestId);
			Assertions.assertFalse(response.body().contains(handlerSecret),
					response.body());
			Assertions.assertFalse(response.body()
					.contains("SANITIZER-EXCEPTION-MUST-NOT-LEAK"),
					response.body());
		});
	}

	private static McpToolRegistration<McpJsonObject> jsonTool(String name,
			java.util.function.Supplier<McpCompleteResult> resultSupplier) {
		return McpToolRegistration.withName(name, java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.jsonObjectArguments()
				.handler((request, arguments, features) -> resultSupplier.get())
				.build();
	}

	private static McpJsonValue deeplyNestedJson(String canary) {
		McpJsonValue value = McpJsonString.fromValue(canary);
		for (int depth = 0; depth < 512; depth++)
			value = McpJsonArray.fromElements(List.of(value));
		return value;
	}

	private static McpJsonObject deeplyNestedObject(String canary) {
		McpJsonValue value = McpJsonString.fromValue(canary);
		for (int depth = 0; depth < 512; depth++)
			value = McpJsonObject.builder().put("next", value).build();
		return (McpJsonObject) value;
	}

	private static SokletConfig managedSokletConfig(McpServer server) {
		return SokletConfig.withMcpServer(server)
				.resourceMethodResolver(
						ResourceMethodResolver.fromMethods(Set.of()))
				.lifecyclePolicy(TEST_LIFECYCLE_POLICY)
				.build();
	}

	private static McpServer server(List<McpToolRegistration<?>> tools,
			McpHandlerInterceptor interceptor,
			McpToolResultSanitizer sanitizer) {
		McpEndpoint endpoint = McpEndpoint.withPath(MCP_PATH, McpImplementation.withNameAndVersion(
						"sanitizer-public-runtime-test",
						"4.0.0").build(), java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.toolRegistrations(tools)
				.build();
		return McpServer.withPort(0).endpointRegistry(McpEndpointRegistry.fromEndpoints(List.of(endpoint)))
				.host(LOOPBACK)
				.requestRateLimiter(
						context -> McpRateLimitDecision.allowed())
				.toolRateLimiter(
						context -> McpRateLimitDecision.allowed())
				.handlerInterceptor(interceptor)
				.toolResultSanitizer(sanitizer)
				.corsAuthorizer(CorsAuthorizer.rejectAllInstance())
				.allowedHosts(Set.of(LOOPBACK))
				.build();
	}

	private static int boundPort(McpServer server) {
		return server.getDiagnostics().getBoundAddress().orElseThrow().getPort();
	}

	private static HttpResponse<String> call(int port, String requestId,
			String toolName, String arguments) throws Exception {
		String body = "{\"jsonrpc\":\"2.0\",\"id\":\"" + requestId
				+ "\",\"method\":\"tools/call\",\"params\":{\"_meta\":{"
				+ "\"io.modelcontextprotocol/protocolVersion\":\""
				+ PROTOCOL_VERSION + "\","
				+ "\"io.modelcontextprotocol/clientCapabilities\":{}},"
				+ "\"name\":\"" + toolName + "\",\"arguments\":"
				+ arguments + "}}";
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://" + LOOPBACK + ":" + port + MCP_PATH))
				.timeout(Duration.ofSeconds(5))
				.header("Content-Type", JSON_MEDIA_TYPE + "; charset=UTF-8")
				.header("Accept", JSON_MEDIA_TYPE + ", text/event-stream")
				.header("MCP-Protocol-Version", PROTOCOL_VERSION)
				.header("Mcp-Method", "tools/call")
				.header("Mcp-Name", toolName)
				.POST(HttpRequest.BodyPublishers.ofString(
						body, StandardCharsets.UTF_8))
				.build();
		return httpClient().send(request,
				HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	private static HttpClient httpClient() {
		return HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(5))
				.version(HttpClient.Version.HTTP_1_1)
				.build();
	}

	private static void assertSuccess(HttpResponse<String> response,
			String expectedId) {
		Assertions.assertEquals(200, response.statusCode(), response.body());
		Assertions.assertEquals(JSON_MEDIA_TYPE,
				response.headers().firstValue("Content-Type").orElseThrow());
		Assertions.assertEquals("no-store",
				response.headers().firstValue("Cache-Control").orElseThrow());
		assertContains(response.body(), "\"id\":\"" + expectedId + "\"");
	}

	private static void assertFixedInternalError(HttpResponse<String> response,
			String expectedId) {
		Assertions.assertEquals(200, response.statusCode(), response.body());
		assertContains(response.body(), "\"id\":\"" + expectedId + "\"");
		assertContains(response.body(), "\"code\":-32603");
		assertContains(response.body(), "\"message\":\"Internal error\"");
		Assertions.assertFalse(response.body().contains("\"data\""),
				response.body());
	}

	private static void assertContains(String text, String expected) {
		Assertions.assertTrue(text.contains(expected), text);
	}

	private record TypedArguments(String mode) {
	}

	private record TypedResult(String value) {
	}

	private record Quote(BigDecimal amount, String currency) {
	}
}
