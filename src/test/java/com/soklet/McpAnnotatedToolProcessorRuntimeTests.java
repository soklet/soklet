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

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.concurrent.ThreadSafe;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end coverage from annotated source through the generated provider and
 * the public typed-tool runtime.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class McpAnnotatedToolProcessorRuntimeTests {
	@NonNull
	private static final String LOOPBACK = "127.0.0.1";
	@NonNull
	private static final String PROTOCOL_VERSION = "2026-07-28";
	@NonNull
	private static final String INITIALIZED_PROPERTY =
			"com.soklet.tests.generated-endpoint-initialized";
	private static final LifecyclePolicy TEST_LIFECYCLE_POLICY =
			LifecyclePolicy.builder()
					.startupTimeout(Duration.ofSeconds(5))
					.startupCancelationTimeout(Duration.ofSeconds(2))
					.gracefulShutdownTimeout(Duration.ofSeconds(2))
					.forcedShutdownTimeout(Duration.ofSeconds(1))
					.build();

	@Test
	void generatedProviderUsesOnlyPublicApisAndDefersInstancesUntilInvocation(
			@TempDir Path temporaryDirectory) throws Exception {
		Path sourceDirectory = temporaryDirectory.resolve("src/example");
		Path classDirectory = temporaryDirectory.resolve("classes");
		Path generatedDirectory = temporaryDirectory.resolve("generated");
		Files.createDirectories(sourceDirectory);
		Files.createDirectories(classDirectory);
		Files.createDirectories(generatedDirectory);
		Path endpointSource = sourceDirectory.resolve("CatalogEndpoint.java");
		Files.writeString(endpointSource, endpointSource(),
				StandardCharsets.UTF_8);

		String previousProperty = System.clearProperty(INITIALIZED_PROPERTY);
		try {
			compile(endpointSource, classDirectory, generatedDirectory);
			String generatedSource;
			try (var paths = Files.walk(generatedDirectory)) {
				Path generatedProvider = paths.filter(Files::isRegularFile)
						.filter(path -> path.getFileName().toString()
								.startsWith("SokletMcpEndpointProvider_"))
						.findFirst().orElseThrow();
				generatedSource = Files.readString(generatedProvider,
						StandardCharsets.UTF_8);
			}
			Assertions.assertFalse(generatedSource.contains("com.soklet.internal"),
					generatedSource);
			Assertions.assertFalse(generatedSource.contains(
					"com.soklet.InstanceProvider"), generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"java.util.function.Function<com.soklet.McpRequestContext, example.CatalogEndpoint> instanceResolver"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"instanceResolver.apply(requestContext).search("), generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"public java.lang.String[] schemaDigests()"), generatedSource);
			Assertions.assertFalse(generatedSource.contains("InternalMarker"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains("argument0"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains("promptBuilder0"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"McpPromptArgumentDeclaration.withName(\"subject\")"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					".argumentAndOutputTypes(Tool0Arguments.class"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"endpointBuilder.toolRateLimiterName(\"catalog-endpoint\")"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"toolBuilder0.rateLimiterName(\"catalog-tool\")"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"toolBuilder0.structuredContentMirroredAsText(false)"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"@com.soklet.annotation.McpHeader(name = \"Tenant\")"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"search(requestContext, invocationFeatures.getCancelationToken(), arguments.getConvertedArguments().argument0(), arguments.getConvertedArguments().argument1(), invocationFeatures.getProgressReporter(), invocationFeatures)"),
					generatedSource);
			Assertions.assertTrue(generatedSource.contains(
					"compose(requestContext, invocationFeatures.getCancelationToken(), promptGetContext.findArgument(\"subject\").orElseThrow(), promptGetContext.findArgument(\"tone\"), invocationFeatures.getProgressReporter(), invocationFeatures)"),
					generatedSource);

			try (URLClassLoader classLoader = new URLClassLoader(
					new URL[] { classDirectory.toUri().toURL() },
					McpAnnotatedToolProcessorRuntimeTests.class.getClassLoader())) {
				Class<?> endpointClass = Class.forName("example.CatalogEndpoint",
						false, classLoader);
				AtomicInteger providedInstances = new AtomicInteger();
				InstanceProvider instanceProvider = new InstanceProvider() {
					@Override
					@NonNull
					public <T> T provide(@NonNull Class<T> instanceClass) {
						Assertions.assertSame(endpointClass, instanceClass);
						providedInstances.incrementAndGet();
						try {
							return instanceClass.cast(instanceClass.getConstructor(String.class)
									.newInstance("injected"));
						} catch (ReflectiveOperationException exception) {
							throw new IllegalStateException(exception);
						}
					}
				};

				McpEndpointRegistry registry = McpEndpointRegistry.fromClasses(
						endpointClass);
				Assertions.assertNull(System.getProperty(INITIALIZED_PROPERTY));
				Assertions.assertEquals(0, providedInstances.get());
				McpEndpoint endpoint = registry.getEndpoints().get(0);
				McpPromptRegistration prompt = endpoint.getPromptRegistrations().get(0);
				Assertions.assertEquals("catalog.compose", prompt.getName());
				Assertions.assertEquals("Catalog composer",
						prompt.getTitle().orElseThrow());
				Assertions.assertEquals(2, prompt.getArguments().size());
				Assertions.assertEquals("subject",
						prompt.getArguments().get(0).getName());
				Assertions.assertTrue(prompt.getArguments().get(0).isRequired());
				Assertions.assertEquals("tone",
						prompt.getArguments().get(1).getName());
				Assertions.assertFalse(prompt.getArguments().get(1).isRequired());
				Assertions.assertEquals("/catalog/mcp", endpoint.getPath());
				Assertions.assertEquals("catalog", endpoint.getServerInfo()
						.getName());
				Assertions.assertEquals("Catalog server", endpoint
						.getServerInfo().getTitle().orElseThrow());
				Assertions.assertEquals("Use catalog.search", endpoint
						.getInstructions().orElseThrow());
				Assertions.assertEquals("catalog-endpoint", endpoint
						.getToolRateLimiterName().orElseThrow());

				McpToolRegistration<?> tool = endpoint.getToolRegistrations().get(0);
				Assertions.assertEquals("catalog.search", tool.getName());
				Assertions.assertEquals("Catalog search",
						tool.getTitle().orElseThrow());
				Assertions.assertEquals("catalog-tool",
						tool.getRateLimiterName().orElseThrow());
				Assertions.assertFalse(
						tool.isStructuredContentMirroredAsText());
				McpJsonObject properties = Assertions.assertInstanceOf(
						McpJsonObject.class, tool.getInputSchema().getDocument()
								.find("properties").orElseThrow());
				McpJsonObject querySchema = Assertions.assertInstanceOf(
						McpJsonObject.class,
						properties.find("query-text").orElseThrow());
				Assertions.assertEquals(McpJsonString.fromValue("Search query"),
						querySchema.find("title").orElseThrow());
				Assertions.assertEquals(McpJsonString.fromValue("Text to search for"),
						querySchema.find("description").orElseThrow());
				Assertions.assertEquals(McpJsonString.fromValue("Tenant"),
						querySchema.find("x-mcp-header").orElseThrow());
				Assertions.assertEquals(0, providedInstances.get());

				McpRateLimiter allow = context ->
						McpRateLimitDecision.allowed();
				Assertions.assertThrows(IllegalStateException.class,
						() -> serverBuilder(registry, allow,
								McpAdmissionController.acceptAllInstance()).build());
				AtomicInteger admissionInvocations = new AtomicInteger();
				AtomicInteger endpointLimiterInvocations = new AtomicInteger();
				AtomicInteger toolLimiterInvocations = new AtomicInteger();
				AtomicInteger fallbackLimiterInvocations = new AtomicInteger();
				AtomicInteger handlerInterceptorInvocations = new AtomicInteger();
					McpRateLimiterRegistry rateLimiterRegistry =
							McpRateLimiterRegistry.builder()
						.addRateLimiter("catalog-endpoint", context -> {
							endpointLimiterInvocations.incrementAndGet();
							return McpRateLimitDecision.allowed();
						})
						.addRateLimiter("catalog-tool", context -> {
							toolLimiterInvocations.incrementAndGet();
							return McpRateLimitDecision.allowed();
						})
						.build();
				McpEndpoint copiedTools = McpEndpoint.withPath("/copy/tools", endpoint.getServerInfo(), endpoint.getProtocolVersions())
						.toolRegistrations(endpoint.getToolRegistrations()).build();
				McpEndpoint copiedPrompts = McpEndpoint.withPath("/copy/prompts", endpoint.getServerInfo(), endpoint.getProtocolVersions())
						.promptRegistrations(endpoint.getPromptRegistrations()).build();
				McpPromptRegistration renamedPrompt = McpPromptRegistration.withName("renamed", prompt.getProtocolVersions())
						.handler(prompt.getHandler()).build();
				McpEndpoint copiedHandler = McpEndpoint.withPath("/copy/handler", endpoint.getServerInfo(), endpoint.getProtocolVersions())
						.promptRegistrations(List.of(renamedPrompt)).build();
				for (McpEndpoint candidate : List.of(endpoint, copiedTools, copiedPrompts, copiedHandler)) {
					McpEndpointRegistry rebuilt = McpEndpointRegistry.fromEndpoints(List.of(candidate));
					McpServer invalidServer = serverBuilder(rebuilt, allow, McpAdmissionController.acceptAllInstance())
							.rateLimiterRegistry(rateLimiterRegistry).build();
					SokletStartupException startupFailure = Assertions.assertThrows(SokletStartupException.class,
							() -> Soklet.run(managedSokletConfig(invalidServer, InstanceProvider.defaultInstance()),
									() -> Assertions.fail("Invalid endpoint reached the application callback")));
					Assertions.assertTrue(startupFailure.getCause().getMessage().contains(endpointClass.getName()));
					Assertions.assertTrue(startupFailure.getCause().getMessage().contains("InstanceProvider"));
					Assertions.assertTrue(invalidServer.getDiagnostics().getBoundAddress().isEmpty());
					Assertions.assertNull(System.getProperty(INITIALIZED_PROPERTY));
				}

				McpServer server = serverBuilder(registry, context -> {
					fallbackLimiterInvocations.incrementAndGet();
					return McpRateLimitDecision.allowed();
				}, context -> {
					admissionInvocations.incrementAndGet();
					return McpAdmissionDecision.accepted();
					}).rateLimiterRegistry(rateLimiterRegistry)
						.handlerInterceptor((context, features, continuation) -> {
							handlerInterceptorInvocations.incrementAndGet();
							return continuation.proceed();
						})
						.build();
				SokletConfig sokletConfig = managedSokletConfig(server,
						instanceProvider);
				Assertions.assertSame(instanceProvider,
						sokletConfig.getInstanceProvider());
				Soklet.run(sokletConfig, () -> {
					int port = server.getDiagnostics().getBoundAddress()
							.orElseThrow().getPort();
					HttpResponse<String> listResponse = send(port, "tools/list",
							"{\"jsonrpc\":\"2.0\",\"id\":\"annotated-list\","
									+ "\"method\":\"tools/list\",\"params\":{\"_meta\":{"
									+ "\"io.modelcontextprotocol/protocolVersion\":\""
									+ PROTOCOL_VERSION + "\","
										+ "\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
					Assertions.assertEquals(200, listResponse.statusCode(),
							listResponse.body());
					Assertions.assertTrue(listResponse.body().contains(
							"\"name\":\"catalog.search\""), listResponse.body());
					Assertions.assertTrue(listResponse.body().contains(
							"\"query-text\""), listResponse.body());
					Assertions.assertTrue(listResponse.body().contains(
							"\"x-mcp-header\":\"Tenant\""),
							listResponse.body());
					Assertions.assertEquals(0, providedInstances.get());
					Assertions.assertEquals(0,
							handlerInterceptorInvocations.get());

					HttpResponse<String> promptListResponse = send(port,
							"prompts/list",
							"{\"jsonrpc\":\"2.0\",\"id\":\"annotated-prompt-list\","
									+ "\"method\":\"prompts/list\",\"params\":{\"_meta\":{"
									+ "\"io.modelcontextprotocol/protocolVersion\":\""
									+ PROTOCOL_VERSION + "\","
									+ "\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
					Assertions.assertEquals(200, promptListResponse.statusCode(),
							promptListResponse.body());
					Assertions.assertTrue(promptListResponse.body().contains(
							"\"name\":\"catalog.compose\""),
							promptListResponse.body());
					Assertions.assertTrue(promptListResponse.body().contains(
							"\"name\":\"subject\""),
							promptListResponse.body());
					Assertions.assertEquals(0, providedInstances.get());
					Assertions.assertEquals(0,
							handlerInterceptorInvocations.get());

					int admissionsBeforeMismatch = admissionInvocations.get();
					Assertions.assertEquals(2, admissionsBeforeMismatch);
					HttpResponse<String> mismatchResponse = sendToolCall(port,
							"other", toolCallBody("annotated-mismatch"));
					Assertions.assertEquals(400, mismatchResponse.statusCode(),
							mismatchResponse.body());
					Assertions.assertTrue(mismatchResponse.body().contains(
							"\"id\":\"annotated-mismatch\""),
							mismatchResponse.body());
					Assertions.assertTrue(mismatchResponse.body().contains(
							"\"code\":-32020"), mismatchResponse.body());
					Assertions.assertEquals(admissionsBeforeMismatch + 1,
							admissionInvocations.get());
					Assertions.assertEquals(0, providedInstances.get());
					Assertions.assertNull(System.getProperty(INITIALIZED_PROPERTY));
					Assertions.assertEquals(0,
							endpointLimiterInvocations.get());
					Assertions.assertEquals(0, toolLimiterInvocations.get());
					Assertions.assertEquals(0, fallbackLimiterInvocations.get());
					Assertions.assertEquals(0,
							handlerInterceptorInvocations.get());

					HttpResponse<String> callResponse = sendToolCall(port,
							"needle", toolCallBody("annotated-call"));
					Assertions.assertEquals(200, callResponse.statusCode(),
							callResponse.body());
					Assertions.assertTrue(callResponse.body().contains(
							"\"identifier\":\"needle\""), callResponse.body());
					Assertions.assertTrue(callResponse.body().contains(
							"\"limit\":3"), callResponse.body());
					Assertions.assertTrue(callResponse.body().contains(
							"\"contextsPresent\":true"), callResponse.body());
					Assertions.assertEquals(1, providedInstances.get());
					Assertions.assertEquals("true",
							System.getProperty(INITIALIZED_PROPERTY));
					Assertions.assertEquals(0,
							endpointLimiterInvocations.get());
					Assertions.assertEquals(1, toolLimiterInvocations.get());
					Assertions.assertEquals(0,
							fallbackLimiterInvocations.get());
					Assertions.assertEquals(1,
							handlerInterceptorInvocations.get());
					Assertions.assertEquals(admissionsBeforeMismatch + 2,
							admissionInvocations.get());

					HttpResponse<String> promptResponse = send(port, "prompts/get",
							"{\"jsonrpc\":\"2.0\",\"id\":\"annotated-prompt\","
									+ "\"method\":\"prompts/get\",\"params\":{\"_meta\":{"
									+ "\"io.modelcontextprotocol/protocolVersion\":\""
									+ PROTOCOL_VERSION + "\","
									+ "\"io.modelcontextprotocol/clientCapabilities\":{}},"
									+ "\"name\":\"catalog.compose\",\"arguments\":{"
									+ "\"subject\":\"needle\"}}}");
					Assertions.assertEquals(200, promptResponse.statusCode(),
							promptResponse.body());
					Assertions.assertTrue(promptResponse.body().contains(
							"\"text\":\"needle|default|true\""),
							promptResponse.body());
					Assertions.assertEquals(2, providedInstances.get());
					Assertions.assertEquals(1, toolLimiterInvocations.get());
					Assertions.assertEquals(0,
							fallbackLimiterInvocations.get());
					Assertions.assertEquals(2,
							handlerInterceptorInvocations.get());
					Assertions.assertEquals(admissionsBeforeMismatch + 3,
							admissionInvocations.get());
					for (String revision : List.of("2025-06-18", "2025-11-25")) {
						HttpRequest legacyRequest = HttpRequest.newBuilder()
								.uri(URI.create("http://" + LOOPBACK + ":" + port + "/catalog/mcp"))
								.timeout(Duration.ofSeconds(5))
								.header("Content-Type", "application/json")
								.header("Accept", "application/json, text/event-stream")
								.header("MCP-Protocol-Version", revision)
								.POST(HttpRequest.BodyPublishers.ofString("""
										{"jsonrpc":"2.0","id":"annotated-legacy-prompt","method":"prompts/get",
										"params":{"name":"catalog.compose","arguments":{"subject":"legacy"}}}
										""")).build();
						HttpResponse<String> legacyResponse = HttpClient.newBuilder()
								.connectTimeout(Duration.ofSeconds(5)).build()
								.send(legacyRequest, HttpResponse.BodyHandlers.ofString());
						Assertions.assertEquals(200, legacyResponse.statusCode(), legacyResponse.body());
						Assertions.assertTrue(legacyResponse.body().contains(
								"\"text\":\"legacy|default|true\""), legacyResponse.body());
						Assertions.assertFalse(legacyResponse.body().contains("resultType"), legacyResponse.body());
					}
					Assertions.assertEquals(4, providedInstances.get());
					Assertions.assertEquals(4, handlerInterceptorInvocations.get());
					HttpResponse<String> invalidInput = sendToolCall(port, "needle",
							toolCallBody("annotated-invalid-input").replace("\"limit\":3",
									"\"limit\":\"private-invalid-limit\""));
					Assertions.assertEquals(200, invalidInput.statusCode(), invalidInput.body());
					Assertions.assertTrue(invalidInput.body().contains("\"isError\":true"), invalidInput.body());
					Assertions.assertTrue(invalidInput.body().contains(
							"\"text\":\"Arguments do not match the tool's inputSchema.\""), invalidInput.body());
					Assertions.assertFalse(invalidInput.body().contains("private-invalid-limit"), invalidInput.body());
					Assertions.assertEquals(4, providedInstances.get(),
							"Invalid arguments must not resolve the annotated handler instance.");
					Assertions.assertEquals(5, handlerInterceptorInvocations.get());
				});

				AtomicInteger failedProviderInvocations = new AtomicInteger();
				IllegalStateException providerFailure = new IllegalStateException(
						"Provider failure must remain private");
				InstanceProvider failingProvider = new InstanceProvider() {
					@Override
					@NonNull
					public <T> T provide(@NonNull Class<T> instanceClass) {
						Assertions.assertSame(endpointClass, instanceClass);
						failedProviderInvocations.incrementAndGet();
						throw providerFailure;
					}
				};
				McpServer failingServer = serverBuilder(registry, allow,
						McpAdmissionController.acceptAllInstance())
						.rateLimiterRegistry(rateLimiterRegistry)
						.build();
				SokletConfig failingConfig = managedSokletConfig(failingServer,
						failingProvider);
				Assertions.assertSame(failingProvider,
						failingConfig.getInstanceProvider());
				Soklet.run(failingConfig, () -> {
					int failingPort = failingServer.getDiagnostics().getBoundAddress()
							.orElseThrow().getPort();
					HttpResponse<String> failureResponse = sendToolCall(failingPort,
							"needle", toolCallBody("annotated-provider-failure"));
					Assertions.assertEquals(200, failureResponse.statusCode(),
							failureResponse.body());
					Assertions.assertTrue(failureResponse.body().contains(
							"\"code\":-32603"), failureResponse.body());
					Assertions.assertTrue(failureResponse.body().contains(
							"\"message\":\"Internal error\""),
							failureResponse.body());
					Assertions.assertFalse(failureResponse.body().contains(
							providerFailure.getMessage()), failureResponse.body());
					Assertions.assertEquals(1, failedProviderInvocations.get());

					HttpResponse<String> promptFailureResponse = send(failingPort,
							"prompts/get",
							"{\"jsonrpc\":\"2.0\",\"id\":\"annotated-prompt-provider-failure\","
									+ "\"method\":\"prompts/get\",\"params\":{\"_meta\":{"
									+ "\"io.modelcontextprotocol/protocolVersion\":\""
									+ PROTOCOL_VERSION + "\","
									+ "\"io.modelcontextprotocol/clientCapabilities\":{}},"
									+ "\"name\":\"catalog.compose\",\"arguments\":{"
									+ "\"subject\":\"needle\"}}}");
					Assertions.assertEquals(200,
							promptFailureResponse.statusCode(),
							promptFailureResponse.body());
					Assertions.assertTrue(promptFailureResponse.body().contains(
							"\"code\":-32603"), promptFailureResponse.body());
					Assertions.assertTrue(promptFailureResponse.body().contains(
							"\"message\":\"Internal error\""),
							promptFailureResponse.body());
					Assertions.assertFalse(promptFailureResponse.body().contains(
							providerFailure.getMessage()),
							promptFailureResponse.body());
					Assertions.assertEquals(2, failedProviderInvocations.get());
				});
			}
		} finally {
			if (previousProperty == null)
				System.clearProperty(INITIALIZED_PROPERTY);
			else
				System.setProperty(INITIALIZED_PROPERTY, previousProperty);
		}
	}

	@Test
	void programmaticToolInitializedByGeneratedSchemaHasNoGeneratedReceiver(@TempDir Path directory) throws Exception {
		Path source = directory.resolve("AnnotatedEndpoint.java");
		Files.writeString(source, """
				package example;
				import com.soklet.*;
				import com.soklet.annotation.*;
				import java.lang.annotation.*;
				import java.util.Set;
				@McpServerEndpoint(path = "/generated", name = "example", version = "1",
				    protocolVersions = McpProtocolVersion.V2026_07_28)
				public final class AnnotatedEndpoint {
				  public AnnotatedEndpoint(String dependency) { throw new AssertionError(); }
				  @McpTool(name = "hello", protocolVersions = McpProtocolVersion.V2026_07_28)
				  public Value hello() { return new Value("hello"); }
				  public record Value(@Tag(Catalog.HEALTH) String value) {}
				  @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.RECORD_COMPONENT)
				  public @interface Tag { Catalog value(); }
				  public enum Catalog {
				    HEALTH;
				    public final McpToolRegistration<McpJsonObject> registration =
				        McpToolRegistration.withName("health", Set.of(McpProtocolVersion.V2026_07_28))
				            .jsonObjectArguments().handler((ctx, args, features) -> McpCompleteResult.fromToolText("ok")).build();
				  }
				}
				""");
		Path classes = Files.createDirectory(directory.resolve("classes"));
		compile(source, classes, Files.createDirectory(directory.resolve("generated")));
		for (boolean initializeCatalogFirst : List.of(false, true)) {
			try (URLClassLoader loader = new URLClassLoader(new URL[] { classes.toUri().toURL() }, getClass().getClassLoader())) {
				Class<?> catalog = Class.forName("example.AnnotatedEndpoint$Catalog", initializeCatalogFirst, loader);
				Class<?> annotated = Class.forName("example.AnnotatedEndpoint", false, loader);
				McpEndpoint generated = McpEndpointRegistry.fromClasses(annotated).getEndpoints().get(0);
				McpToolRegistration<?> health = (McpToolRegistration<?>) catalog.getField("registration").get(catalog.getField("HEALTH").get(null));
				McpEndpoint standalone = McpEndpoint.withPath("/catalog/mcp", generated.getServerInfo(), generated.getProtocolVersions())
						.toolRegistrations(List.of(health)).build();
				McpServer server = serverBuilder(McpEndpointRegistry.fromEndpoints(List.of(standalone)),
						context -> McpRateLimitDecision.allowed(), McpAdmissionController.acceptAllInstance()).build();
				SokletConfig config = managedSokletConfig(server, InstanceProvider.defaultInstance());
				SokletSimulator.run(SimulatorConfig.fromSokletConfig(config), simulator -> {});
				Soklet.run(config, () -> {
					int port = server.getDiagnostics().getBoundAddress().orElseThrow().getPort();
					HttpResponse<String> response = send(port, "tools/call", """
							{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"health","arguments":{},
							"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
							""", Map.of("Mcp-Name", "health"));
					Assertions.assertEquals(200, response.statusCode(), response.body());
					Assertions.assertTrue(response.body().contains("\"text\":\"ok\""), response.body());
				});
			}
		}
	}

	@Test
	void defaultProviderAllowsGeneratedEndpointWithoutInstanceHandlers(@TempDir Path directory) throws Exception {
		Path source = directory.resolve("CatalogOnly.java");
		Files.writeString(source, """
				package example;
				import com.soklet.McpProtocolVersion;
				import com.soklet.annotation.McpServerEndpoint;
				@McpServerEndpoint(path = "/catalog", name = "catalog", version = "1",
				    protocolVersions = McpProtocolVersion.V2026_07_28)
				public final class CatalogOnly {
				  private CatalogOnly(String unused) { throw new AssertionError(); }
				}
				""");
		Path classes = Files.createDirectory(directory.resolve("classes"));
		compile(source, classes, Files.createDirectory(directory.resolve("generated")));
		try (URLClassLoader loader = new URLClassLoader(new URL[] { classes.toUri().toURL() },
				getClass().getClassLoader())) {
			Class<?> type = Class.forName("example.CatalogOnly", false, loader);
			McpServer server = serverBuilder(McpEndpointRegistry.fromClasses(type),
					context -> McpRateLimitDecision.allowed(), McpAdmissionController.acceptAllInstance()).build();
			Soklet.run(managedSokletConfig(server, InstanceProvider.defaultInstance()),
					() -> Assertions.assertTrue(server.getDiagnostics().getBoundAddress().isPresent()));
		}
	}

	private static SokletConfig managedSokletConfig(McpServer server,
			InstanceProvider instanceProvider) {
		return SokletConfig.withMcpServer(server)
				.resourceMethodResolver(
						ResourceMethodResolver.fromMethods(Set.of()))
				.instanceProvider(instanceProvider)
				.lifecyclePolicy(TEST_LIFECYCLE_POLICY)
				.build();
	}

	private static void compile(@NonNull Path source,
			@NonNull Path classes, @NonNull Path generated) throws IOException {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		Assertions.assertNotNull(compiler);
		StringWriter diagnostics = new StringWriter();
		try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
				null, null, StandardCharsets.UTF_8)) {
			String classpath = classes + System.getProperty("path.separator")
					+ System.getProperty("java.class.path");
			JavaCompiler.CompilationTask task = compiler.getTask(diagnostics,
					fileManager, null, List.of("--release", "21", "-parameters",
						"-Asoklet.cacheMode=none", "-classpath", classpath,
						"-d", classes.toString(), "-s", generated.toString()),
					null, fileManager.getJavaFileObjects(source));
			task.setProcessors(List.of(new SokletProcessor()));
			Assertions.assertTrue(Boolean.TRUE.equals(task.call()),
					diagnostics.toString());
		}
	}

	private static McpServer.@NonNull Builder serverBuilder(
			@NonNull McpEndpointRegistry registry,
			@NonNull McpRateLimiter fallbackToolLimiter,
			@NonNull McpAdmissionController admissionController) {
		return McpServer.withPort(0).endpointRegistry(registry).admissionController(admissionController)
				.host(LOOPBACK)
				.toolRateLimiter(fallbackToolLimiter)
				.corsAuthorizer(CorsAuthorizer.rejectAllInstance())
				.allowedHosts(Set.of(LOOPBACK));
	}

	@NonNull
	private static HttpResponse<String> send(int port, @NonNull String method,
			@NonNull String body) throws IOException, InterruptedException {
		return send(port, method, body, Map.of());
	}

	@NonNull
	private static HttpResponse<String> sendToolCall(int port,
			@NonNull String tenant, @NonNull String body)
			throws IOException, InterruptedException {
		return send(port, "tools/call", body, Map.of(
				"Mcp-Name", "catalog.search",
				"Mcp-Param-Tenant", tenant));
	}

	@NonNull
	private static HttpResponse<String> send(int port, @NonNull String method,
			@NonNull String body,
			@NonNull Map<@NonNull String, @NonNull String> additionalHeaders)
			throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder()
				.uri(URI.create("http://" + LOOPBACK + ":" + port
						+ "/catalog/mcp"))
				.timeout(Duration.ofSeconds(5))
				.header("Content-Type", "application/json; charset=UTF-8")
				.header("Accept", "application/json, text/event-stream")
				.header("MCP-Protocol-Version", PROTOCOL_VERSION)
				.header("Mcp-Method", method);
		if (method.equals("prompts/get"))
			request.header("Mcp-Name", "catalog.compose");
		additionalHeaders.forEach(request::header);
		return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
				.build().send(request.POST(HttpRequest.BodyPublishers.ofString(body,
						StandardCharsets.UTF_8)).build(),
						HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
	}

	@NonNull
	private static String toolCallBody(@NonNull String requestId) {
		return "{\"jsonrpc\":\"2.0\",\"id\":\"" + requestId + "\","
				+ "\"method\":\"tools/call\",\"params\":{\"_meta\":{"
				+ "\"io.modelcontextprotocol/protocolVersion\":\""
				+ PROTOCOL_VERSION + "\","
				+ "\"io.modelcontextprotocol/clientCapabilities\":{}},"
				+ "\"name\":\"catalog.search\",\"arguments\":{"
				+ "\"query-text\":\"needle\",\"limit\":3}}}";
	}

	@NonNull
	private static String endpointSource() {
		return """
				package example;

				import com.soklet.CancelationToken;
				import com.soklet.McpInvocationFeatures;
				import com.soklet.McpProgressReporter;
				import com.soklet.McpPromptMessage;
				import com.soklet.McpPromptOutput;
				import com.soklet.McpRequestContext;
				import com.soklet.McpTextContent;
				import com.soklet.annotation.McpHeader;
				import com.soklet.annotation.McpPrompt;
				import com.soklet.annotation.McpPromptArgument;
				import com.soklet.annotation.McpServerEndpoint;
				import com.soklet.annotation.McpTool;
				import com.soklet.annotation.McpToolArgument;
				import java.lang.annotation.ElementType;
				import java.lang.annotation.Target;
				import java.util.List;
				import java.util.Optional;

				@McpServerEndpoint(protocolVersions = {com.soklet.McpProtocolVersion.V2026_07_28,
				    com.soklet.McpProtocolVersion.V2025_06_18, com.soklet.McpProtocolVersion.V2025_11_25},
				    path = "/catalog/mcp",
				    name = "catalog",
				    version = "4.0.0",
				    title = "Catalog server",
				    description = "Generated endpoint",
				    websiteUrl = "https://example.com/catalog",
				    instructions = "Use catalog.search",
				    toolRateLimiterName = "catalog-endpoint")
				public final class CatalogEndpoint {
				  @Target(ElementType.TYPE_USE)
				  private @interface InternalMarker {}

				  static {
				    System.setProperty(
				        "com.soklet.tests.generated-endpoint-initialized", "true");
				  }

				  public CatalogEndpoint(String dependency) {}

				  @McpTool(protocolVersions = com.soklet.McpProtocolVersion.V2026_07_28,
				      name = "catalog.search",
				      title = "Catalog search",
				      description = "Searches the catalog",
				      rateLimiterName = "catalog-tool",
				      structuredContentMirroredAsText = false)
				  public SearchResult search(
				      McpRequestContext request,
				      CancelationToken cancelationToken,
				      @McpToolArgument(
				          name = "query-text",
				          title = "Search query",
				          description = "Text to search for")
				      @McpHeader(name = "Tenant") @InternalMarker String toString,
				      @McpToolArgument Optional<Integer> limit,
				      Optional<McpProgressReporter> progressReporter,
				      McpInvocationFeatures features) {
					return new SearchResult(
					    List.of(new SearchItem(toString, limit.orElse(-1))),
					    request != null && features != null
					        && cancelationToken
					            == features.require(CancelationToken.class)
					        && progressReporter.equals(
					            features.find(McpProgressReporter.class)));
				  }

				  @McpPrompt(protocolVersions = {com.soklet.McpProtocolVersion.V2026_07_28,
				      com.soklet.McpProtocolVersion.V2025_06_18, com.soklet.McpProtocolVersion.V2025_11_25},
				      name = "catalog.compose",
				      title = "Catalog composer",
				      description = "Builds a catalog prompt")
				  public McpPromptOutput compose(
				      McpRequestContext request,
				      CancelationToken cancelationToken,
				      @McpPromptArgument(
				          name = "subject",
				          title = "Prompt subject",
				          description = "Subject to discuss") String subject,
				      @McpPromptArgument Optional<String> tone,
				      Optional<McpProgressReporter> progressReporter,
				      McpInvocationFeatures features) {
				    return McpPromptOutput.fromMessages(
				        McpPromptMessage.fromUserContent(
				            McpTextContent.fromText(subject + "|"
				                + tone.orElse("default") + "|"
				                + (request != null && features != null
				                    && cancelationToken
				                        == features.require(CancelationToken.class)
				                    && progressReporter.equals(
				                        features.find(McpProgressReporter.class))))));
				  }

				  public record SearchResult(
				      List<SearchItem> items, boolean contextsPresent) {}
				  public record SearchItem(String identifier, int limit) {}
				}
				""";
	}
}
