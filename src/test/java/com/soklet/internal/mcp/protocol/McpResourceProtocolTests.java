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

import com.soklet.CorsAuthorizer;
import com.soklet.McpRequestObservationTestSupport;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.annotation.concurrent.NotThreadSafe;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTimeout;

@NotThreadSafe
@Timeout(60)
public class McpResourceProtocolTests {
	private static final String PROTOCOL_VERSION = "2026-07-28";

	@Test
	public void static_resource_catalogs_are_separate_ordered_and_cache_owned()
			throws Exception {
		McpNormalizedResourceDescriptor first = new McpNormalizedResourceDescriptor(
				"catalog://items/1", "Item one",
				new McpJsonObject(Map.of(
						"title", new McpJsonString("First item"),
						"mimeType", new McpJsonString("application/json"),
						"size", new McpJsonNumber(12L))),
				new McpJsonObject(Map.of(
						"com.example/revision", new McpJsonString("7"))),
				new McpResourceCachePolicy(11L, McpCacheScope.PRIVATE));
		McpNormalizedResourceDescriptor second =
				McpNormalizedResourceDescriptor.minimal("catalog://items/2");
		McpNormalizedResourceTemplateDescriptor template =
				new McpNormalizedResourceTemplateDescriptor(
						"catalog://items/{itemId}", "Catalog item",
						new McpJsonObject(Map.of(
								"description", new McpJsonString("One catalog item"))),
						McpJsonObject.empty(),
						new McpResourceCachePolicy(13L, McpCacheScope.PRIVATE));
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.exactResource(first)
				.exactResource(second)
				.resourceTemplate(template)
				.resourceListCachePolicy(
						new McpResourceCachePolicy(1_000L, McpCacheScope.PUBLIC))
				.resourceTemplateListCachePolicy(
						new McpResourceCachePolicy(2_000L, McpCacheScope.PRIVATE))
				.build();
		McpServerCapabilityRegistry registry =
				McpServerCapabilityRegistry.fromEndpoint(endpoint);

		McpJsonObject resources = registry.resourcesListResult().toJsonObject();
		McpJsonObject templates = registry.resourceTemplatesListResult().toJsonObject();
		Assertions.assertEquals(new McpJsonNumber(1_000L),
				resources.members().get("ttlMs"));
		Assertions.assertEquals(new McpJsonString("public"),
				resources.members().get("cacheScope"));
		Assertions.assertEquals(new McpJsonNumber(2_000L),
				templates.members().get("ttlMs"));
		Assertions.assertEquals(new McpJsonString("private"),
				templates.members().get("cacheScope"));
		McpJsonArray listedResources =
				(McpJsonArray) resources.members().get("resources");
		Assertions.assertEquals(2, listedResources.values().size());
		Assertions.assertEquals(new McpJsonString("catalog://items/1"),
				((McpJsonObject) listedResources.values().get(0)).members().get("uri"));
		Assertions.assertTrue(((McpJsonObject) listedResources.values().get(0))
				.members().containsKey("_meta"));
		McpJsonArray listedTemplates =
				(McpJsonArray) templates.members().get("resourceTemplates");
		Assertions.assertEquals(1, listedTemplates.values().size());
		Assertions.assertEquals(new McpJsonString("catalog://items/{itemId}"),
				((McpJsonObject) listedTemplates.values().get(0))
						.members().get("uriTemplate"));
		Assertions.assertFalse(resources.members().containsKey("nextCursor"));
		Assertions.assertFalse(templates.members().containsKey("nextCursor"));
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> registry.exactResourceDescriptors().add(first));

		// A template-only endpoint still owns a valid empty resources/list page.
		McpNormalizedEndpoint templateOnly = endpointBuilder()
				.resourceTemplate("catalog://other/{id}")
				.build();
		McpApplicationRequestRouter router = McpApplicationRequestRouter.fromResourceRoutes(
				Map.of(), List.of(new McpApplicationResourceTemplateRoute(
						"catalog://other/{id}", new McpApplicationResourceReadRoute(
								ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult())))), Optional.empty());
		try (McpHttpServerRuntime runtime = runtime(templateOnly, router,
				ignored -> McpAdmissionDecision.acceptedAnonymous(), Optional.empty())) {
			int port = runtime.start().getPort();
			FixedResponse response = send(port,
					request("empty-list", "resources/list", ""),
					headers("resources/list", null));
			Assertions.assertEquals(200, response.head().status(), response.body());
			Assertions.assertTrue(response.body().contains("\"resources\":[]"),
					response.body());
		}
	}

	@Test
	public void static_catalogs_reject_every_present_cursor_before_admission()
			throws Exception {
		AtomicInteger admissions = new AtomicInteger();
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.exactResource("catalog://items/1")
				.build();
		try (McpHttpServerRuntime runtime = runtime(endpoint,
				McpApplicationRequestRouter.fromResourceRoutes(
						Map.of("catalog://items/1", new McpApplicationResourceReadRoute(
								ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()))),
						List.of(), Optional.empty()), ignored -> {
					admissions.incrementAndGet();
					return McpAdmissionDecision.acceptedAnonymous();
				}, Optional.empty())) {
			int port = runtime.start().getPort();
			for (String method : List.of("resources/list", "resources/templates/list")) {
				FixedResponse response = send(port,
						request(method, method, ",\"cursor\":\"\""),
						headers(method, null));
				assertError(response, 400, -32602, method);
			}
			Assertions.assertEquals(0, admissions.get());
		}
	}

	@Test
	public void dynamic_list_preserves_opaque_cursors_and_bounds_utf8_before_admission()
			throws Exception {
		AtomicInteger admissions = new AtomicInteger();
		AtomicInteger rateLimits = new AtomicInteger();
		List<Optional<String>> observedCursors =
				Collections.synchronizedList(new ArrayList<>());
		AtomicInteger handlerInvocations = new AtomicInteger();
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.exactResource("catalog://items/1")
				.customResourceListHandler()
				.maximumCursorSizeInBytes(8)
				.resourceListCachePolicy(
						new McpResourceCachePolicy(99L, McpCacheScope.PRIVATE))
				.build();
		McpApplicationResourceListRoute listRoute = new McpApplicationResourceListRoute(
				invocation -> {
					handlerInvocations.incrementAndGet();
					observedCursors.add(invocation.cursor());
					Assertions.assertEquals(List.of("catalog://items/1"),
							invocation.registeredResourceDescriptors().stream()
									.map(McpNormalizedResourceDescriptor::uri).toList());
					Assertions.assertThrows(UnsupportedOperationException.class,
							() -> invocation.registeredResourceDescriptors().clear());
					Map<String, McpJsonValue> fields = new java.util.LinkedHashMap<>();
					fields.put("resources", new McpJsonArray(List.of()));
					if (invocation.cursor().isEmpty()) {
						fields.put("nextCursor", new McpJsonString("世界"));
						fields.put("ttlMs", new McpJsonNumber(123L));
					} else if (invocation.cursor().orElseThrow().equals("big")) {
						fields.put("nextCursor", new McpJsonString("世界語"));
					}
					return McpApplicationDispatchOutcome.completed(McpWireResult.complete(new McpJsonObject(fields)));
				});
		McpApplicationRequestRouter router = McpApplicationRequestRouter.fromResourceRoutes(
				Map.of("catalog://items/1", new McpApplicationResourceReadRoute(
						ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()))), List.of(), Optional.of(listRoute));

		try (McpHttpServerRuntime runtime = runtime(endpoint, router, ignored -> {
			admissions.incrementAndGet();
			return McpAdmissionDecision.acceptedAnonymous();
		}, Optional.of(ignored -> {
			rateLimits.incrementAndGet();
			return McpRateLimitDecision.allowed();
		}))) {
			int port = runtime.start().getPort();
			FixedResponse omitted = send(port,
					request("omitted", "resources/list", ""),
					headers("resources/list", null));
			Assertions.assertEquals(200, omitted.head().status(), omitted.body());
			Assertions.assertTrue(omitted.body().contains("\"ttlMs\":123"),
					omitted.body());
			Assertions.assertTrue(omitted.body().contains("\"cacheScope\":\"private\""),
					omitted.body());
			Assertions.assertTrue(omitted.body().contains("\"nextCursor\":\"世界\""),
					omitted.body());

			FixedResponse empty = send(port,
					request("empty", "resources/list", ",\"cursor\":\"\""),
					headers("resources/list", null));
			Assertions.assertEquals(200, empty.head().status(), empty.body());
			FixedResponse unicode = send(port,
					request("unicode", "resources/list", ",\"cursor\":\"世界\""),
					headers("resources/list", null));
			Assertions.assertEquals(200, unicode.head().status(), unicode.body());
			Assertions.assertEquals(List.of(Optional.empty(), Optional.of(""),
					Optional.of("世界")), observedCursors);
			Assertions.assertEquals(3, admissions.get());
			Assertions.assertEquals(3, rateLimits.get());
			Assertions.assertEquals(3, handlerInvocations.get());

			FixedResponse oversizedOutput = send(port,
					request("oversized-output", "resources/list",
							",\"cursor\":\"big\""),
					headers("resources/list", null));
			assertError(oversizedOutput, 200, -32603, "oversized-output");
			Assertions.assertFalse(oversizedOutput.body().contains("世界語"),
					oversizedOutput.body());
			Assertions.assertEquals(4, admissions.get());
			Assertions.assertEquals(4, rateLimits.get());
			Assertions.assertEquals(4, handlerInvocations.get());

			FixedResponse oversized = send(port,
					request("oversized", "resources/list", ",\"cursor\":\"世界語\""),
					headers("resources/list", null));
			assertError(oversized, 400, -32602, "oversized");
			FixedResponse wrongType = send(port,
					request("wrong-type", "resources/list", ",\"cursor\":7"),
					headers("resources/list", null));
			assertError(wrongType, 400, -32602, "wrong-type");
			Assertions.assertEquals(4, admissions.get());
			Assertions.assertEquals(4, rateLimits.get());
			Assertions.assertEquals(4, handlerInvocations.get());
		}
	}

	@Test
	public void localized_cache_clamp_validates_application_cache_fields_first()
			throws Exception {
		McpResourceCachePolicy publicCache =
				new McpResourceCachePolicy(100L, McpCacheScope.PUBLIC);
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.exactResource(new McpNormalizedResourceDescriptor(
						"catalog://items/1", "Item", McpJsonObject.empty(),
						McpJsonObject.empty(), publicCache))
				.customResourceListHandler()
				.resourceListCachePolicy(publicCache)
				.build();
		McpApplicationResourceListRoute listRoute =
				new McpApplicationResourceListRoute(ignored ->
						McpApplicationDispatchOutcome.completed(McpWireResult.complete(new McpJsonObject(Map.of(
								"resources", new McpJsonArray(List.of()),
								"cacheScope", new McpJsonString("private"))))));
		McpApplicationResourceReadRoute readRoute =
				new McpApplicationResourceReadRoute(ignored -> {
					Map<String, McpJsonValue> fields = new java.util.LinkedHashMap<>(
							emptyReadResult().fields().members());
					fields.put("ttlMs", new McpJsonNumber(-1L));
					return McpApplicationDispatchOutcome.completed(McpWireResult.complete(new McpJsonObject(fields)));
				}, publicCache);
		McpApplicationRequestRouter router =
				McpApplicationRequestRouter.fromResourceRoutes(
						Map.of("catalog://items/1", readRoute), List.of(),
						Optional.of(listRoute));
		McpHttpEndpointPolicy endpointPolicy = McpHttpEndpointPolicy
				.forDiscovery(CorsAuthorizer.rejectAllInstance(),
						ignored -> McpAdmissionDecision.acceptedAnonymous())
				.withLocalizationEnabled();

		try (McpHttpServerRuntime runtime = new McpHttpServerRuntime(
				McpHttpTransportConfiguration.productionDefaults(0), endpointPolicy,
				endpoint, router,
				McpApplicationExecutionConfiguration.productionDefaults(),
				McpApplicationClock.SYSTEM)) {
			int port = runtime.start().getPort();
			FixedResponse invalidScope = send(port,
					request("invalid-scope", "resources/list", ""),
					headers("resources/list", null));
			assertError(invalidScope, 200, -32603, "invalid-scope");

			FixedResponse invalidTtl = read(port, "invalid-ttl",
					"catalog://items/1");
			assertError(invalidTtl, 200, -32603, "invalid-ttl");
		}
	}

	@Test
	public void dynamic_list_rejects_semantically_equivalent_resource_uris()
			throws Exception {
		String registeredUri = "CATALOG://ITEMS/a%2Fb";
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.exactResource(registeredUri)
				.customResourceListHandler()
				.build();
		McpApplicationResourceListRoute listRoute =
				new McpApplicationResourceListRoute(ignored -> McpApplicationDispatchOutcome.completed(McpWireResult.complete(
						new McpJsonObject(Map.of("resources", new McpJsonArray(List.of(
								new McpJsonObject(Map.of(
										"uri", new McpJsonString(registeredUri),
										"name", new McpJsonString("Uppercase"))),
								new McpJsonObject(Map.of(
										"uri", new McpJsonString(
												"catalog://items/a%2fb"),
										"name", new McpJsonString("Lowercase"))))))))));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of(registeredUri,
						new McpApplicationResourceReadRoute(
								ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()))),
						List.of(), Optional.of(listRoute));

		try (McpHttpServerRuntime runtime = runtime(endpoint, router,
				ignored -> McpAdmissionDecision.acceptedAnonymous(), Optional.empty())) {
			FixedResponse response = send(runtime.start().getPort(),
					request("equivalent-uris", "resources/list", ""),
					headers("resources/list", null));
			assertError(response, 200, -32603, "equivalent-uris");
			Assertions.assertFalse(response.body().contains(registeredUri),
					response.body());
		}
	}

	@Test
	public void custom_list_only_surface_rejects_resource_reads_as_invalid_params()
			throws Exception {
		AtomicInteger admissions = new AtomicInteger();
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.customResourceListHandler()
				.build();
		McpApplicationRequestRouter router = McpApplicationRequestRouter.fromResourceRoutes(
				Map.of(), List.of(), Optional.of(new McpApplicationResourceListRoute(
						ignored -> McpApplicationDispatchOutcome.completed(McpWireResult.complete(new McpJsonObject(Map.of(
								"resources", new McpJsonArray(List.of()))))))));
		try (McpHttpServerRuntime runtime = runtime(endpoint, router, ignored -> {
			admissions.incrementAndGet();
			return McpAdmissionDecision.acceptedAnonymous();
		}, Optional.empty())) {
			FixedResponse response = read(runtime.start().getPort(), "list-only-read",
					"catalog://items/1");
			assertError(response, 400, -32602, "list-only-read");
			Assertions.assertTrue(response.body().contains(
					"\"data\":{\"uri\":\"catalog://items/1\"}"), response.body());
			Assertions.assertEquals(1, admissions.get(),
					"Admission precedes resource existence checks.");
		}
	}

	@Test
	public void erased_bridge_maps_intentional_resource_errors_without_internal_failure()
			throws Exception {
		com.soklet.McpEndpoint publicEndpoint = com.soklet.McpEndpoint.withPath("/mcp", com.soklet.McpImplementation.withNameAndVersion(
						"resource-bridge-test", "4.0.0").build(), java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.build();
		McpServerRuntimeBridge.CachePlan cache =
				McpServerRuntimeBridge.CachePlan.privateNoCache();
		McpServerRuntimeBridge.ResourcePlan resourcePlan =
				new McpServerRuntimeBridge.ResourcePlan(
						McpServerRuntimeBridge.ResourceAddressKind.URI,
						"catalog://items/1", "Item one",
						com.soklet.McpJsonObject.emptyInstance(),
						com.soklet.McpJsonObject.emptyInstance(), cache,
						ignored -> McpServerRuntimeBridge.ResourceInvocationResult
								.jsonRpcError(-32602, "Application rejected resource",
										Optional.of(com.soklet.McpJsonString.fromValue(
												"read-data"))));
		McpServerRuntimeBridge.ResourceListPlan listPlan =
				new McpServerRuntimeBridge.ResourceListPlan(cache, cache, 4_096,
						Optional.of(ignored -> McpServerRuntimeBridge
								.ResourceListInvocationResult.jsonRpcError(
										700, "Application rejected cursor",
										Optional.of(com.soklet.McpJsonString.fromValue(
												"list-data")))));
		McpServerRuntimeBridge bridge = new McpServerRuntimeBridge(
				"127.0.0.1", 0, publicEndpoint, Set.of("127.0.0.1"), false,
				CorsAuthorizer.rejectAllInstance(), true,
				ignored -> com.soklet.McpAdmissionDecision.accepted(),
				Optional.empty(), List.of(), List.of(), List.of(resourcePlan),
				Optional.of(listPlan), ignored -> {}, ignored -> {},
				McpRequestObservationTestSupport.noOpAdapter());

		try {
			int port = bridge.start().getPort();
			FixedResponse read = read(port, "bridge-read", "catalog://items/1");
			assertError(read, 400, -32602, "bridge-read");
			Assertions.assertTrue(read.body().contains("Application rejected resource"),
					read.body());
			Assertions.assertTrue(read.body().contains("\"data\":\"read-data\""),
					read.body());

			FixedResponse list = send(port,
					request("bridge-list", "resources/list", ""),
					headers("resources/list", null));
			assertError(list, 400, 700, "bridge-list");
			Assertions.assertTrue(list.body().contains("Application rejected cursor"),
					list.body());
			Assertions.assertTrue(list.body().contains("\"data\":\"list-data\""),
					list.body());
		} finally {
			bridge.stop();
		}
	}

	@Test
	public void reads_prefer_exact_routes_decode_template_values_and_reject_safely()
			throws Exception {
		AtomicInteger admissions = new AtomicInteger();
		AtomicInteger rateLimits = new AtomicInteger();
		AtomicInteger exactInvocations = new AtomicInteger();
		AtomicInteger templateInvocations = new AtomicInteger();
		AtomicReference<Map<String, String>> templateVariables = new AtomicReference<>();
		McpResourceCachePolicy exactCache =
				new McpResourceCachePolicy(50L, McpCacheScope.PUBLIC);
		McpResourceCachePolicy templateCache =
				new McpResourceCachePolicy(75L, McpCacheScope.PRIVATE);
		McpNormalizedEndpoint endpoint = endpointBuilder()
				.exactResource(new McpNormalizedResourceDescriptor(
						"catalog://items/special", "Special", McpJsonObject.empty(),
						McpJsonObject.empty(), exactCache))
				.resourceTemplate(new McpNormalizedResourceTemplateDescriptor(
						"catalog://items/{itemId}", "Item", McpJsonObject.empty(),
						McpJsonObject.empty(), templateCache))
				.build();
		McpApplicationResourceReadRoute exactRoute =
				new McpApplicationResourceReadRoute(invocation -> {
					exactInvocations.incrementAndGet();
					Assertions.assertTrue(invocation.templateVariables().isEmpty());
					return McpApplicationDispatchOutcome.completed(emptyReadResult());
				}, exactCache);
		McpApplicationResourceReadRoute templateRoute =
				new McpApplicationResourceReadRoute(invocation -> {
					templateInvocations.incrementAndGet();
					templateVariables.set(invocation.templateVariables());
					return McpApplicationDispatchOutcome.completed(emptyReadResult());
				}, templateCache);
		McpApplicationRequestRouter router = McpApplicationRequestRouter.fromResourceRoutes(
				Map.of("catalog://items/special", exactRoute),
				List.of(new McpApplicationResourceTemplateRoute(
						"catalog://items/{itemId}", templateRoute)), Optional.empty());

		try (McpHttpServerRuntime runtime = runtime(endpoint, router, ignored -> {
			admissions.incrementAndGet();
			return McpAdmissionDecision.acceptedAnonymous();
		}, Optional.of(ignored -> {
			rateLimits.incrementAndGet();
			return McpRateLimitDecision.allowed();
		}))) {
			int port = runtime.start().getPort();
			FixedResponse exact = read(port, "exact", "catalog://items/special");
			Assertions.assertEquals(200, exact.head().status(), exact.body());
			Assertions.assertEquals(1, exactInvocations.get());
			Assertions.assertTrue(exact.body().contains("\"ttlMs\":50"), exact.body());
			Assertions.assertTrue(exact.body().contains("\"cacheScope\":\"public\""),
					exact.body());

			FixedResponse decoded = read(port, "decoded", "catalog://items/caf%C3%A9");
			Assertions.assertEquals(200, decoded.head().status(), decoded.body());
			Assertions.assertEquals(Map.of("itemId", "café"), templateVariables.get());
			Assertions.assertTrue(decoded.body().contains("\"ttlMs\":75"), decoded.body());
			Assertions.assertEquals(2, admissions.get());
			Assertions.assertEquals(2, rateLimits.get());

			FixedResponse unknown = read(port, "unknown", "catalog://other/1");
			assertError(unknown, 400, -32602, "unknown");
			Assertions.assertTrue(unknown.body().contains(
					"\"data\":{\"uri\":\"catalog://other/1\"}"), unknown.body());
			Assertions.assertEquals(3, admissions.get(), "Unknown routes are checked after admission.");
			FixedResponse malformed = read(port, "malformed", "catalog://items/%ZZ");
			assertError(malformed, 400, -32602, "malformed");
			Assertions.assertEquals(3, admissions.get(), "Malformed URI syntax still fails before admission.");
			FixedResponse malformedUtf8 = read(port, "malformed-utf8",
					"catalog://items/%C3%28");
			assertError(malformedUtf8, 400, -32602, "malformed-utf8");
			Assertions.assertEquals(4, admissions.get(), "Template decoding follows admission.");
			Assertions.assertEquals(2, rateLimits.get());
			Assertions.assertEquals(1, exactInvocations.get());
			Assertions.assertEquals(1, templateInvocations.get(), "Rejected reads cannot enter either handler.");
		}
	}

	@Test
	public void level_one_templates_reject_unsupported_or_overlapping_routes() {
		McpLevelOneUriTemplate parsed =
				McpLevelOneUriTemplate.parse("catalog://items/{itemId}/details");
		Assertions.assertEquals(Optional.of(Map.of("itemId", "café")),
				parsed.match("catalog://items/caf%C3%A9/details"));
		Assertions.assertEquals(Optional.of(Map.of("value", "ab")),
				McpLevelOneUriTemplate.parse("catalog://items/{value}b")
						.match("catalog://items/abb"));
		McpLevelOneUriTemplate terminal =
				McpLevelOneUriTemplate.parse("catalog://items/{value}");
		Assertions.assertEquals(Optional.of(Map.of("value", "?")),
				terminal.match("catalog://items/%3F"));
		Assertions.assertEquals(Optional.of(Map.of("value", "/%€😀")),
				terminal.match("catalog://items/%2F%25%E2%82%AC%F0%9F%98%80"));
		Assertions.assertTrue(terminal.match("catalog://items/%41").isEmpty());
		Assertions.assertTrue(terminal.match("catalog://items/%7E").isEmpty());
		for (String invalidUtf8 : List.of("%C0%AF", "%ED%A0%80", "%F4%90%80%80"))
			Assertions.assertTrue(
					terminal.match("catalog://items/" + invalidUtf8).isEmpty(),
					invalidUtf8);
		Assertions.assertTrue(terminal.match("catalog://items/value?query").isEmpty());
		Assertions.assertTrue(terminal.match("catalog://items/value#fragment").isEmpty());
		Assertions.assertEquals(Optional.of(Map.of("value", "a")),
				McpLevelOneUriTemplate.parse("test://h/café/{value}")
						.match("test://h/caf%C3%A9/a"));
		Assertions.assertEquals(Optional.of(Map.of("value", "a")),
				McpLevelOneUriTemplate.parse("test://h/café/{value}")
						.match("test://h/caf%c3%a9/a"));
		Assertions.assertEquals(Optional.of(Map.of("value", "a")),
				McpLevelOneUriTemplate.parse("test://h/%FF/{value}")
						.match("test://h/%FF/a"));
		Assertions.assertEquals(Optional.of(Map.of("value", "a")),
				McpLevelOneUriTemplate.parse("test://h/%2F/{value}")
						.match("test://h/%2f/a"));
		String excludedPlaneFourteen = new String(Character.toChars(0xE0FFF));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse(
						"test://h/" + excludedPlaneFourteen + "/{value}"));
		String includedPlaneFourteen = new String(Character.toChars(0xE1000));
		Assertions.assertDoesNotThrow(() -> McpLevelOneUriTemplate.parse(
				"test://h/" + includedPlaneFourteen + "/{value}"));
		Assertions.assertEquals(Optional.of(Map.of("value", "")),
				terminal.match("catalog://items/"));
		Assertions.assertEquals(Optional.of(Map.of("a", "ax", "b", "b")),
				McpLevelOneUriTemplate.parse("test:///{a}x{b}")
						.match("test:///axxb"));
		Assertions.assertTrue(
				parsed.match("catalog://items/%C3%28/details").isEmpty());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> parsed.match("catalog://items/café/details"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse("catalog://items/{+itemId}/details"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse("catalog://items/static"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse("test://h/it's/{value}"));
		StringBuilder maximumVariableTemplate = new StringBuilder("test://h");
		for (int index = 0; index < 32; ++index)
			maximumVariableTemplate.append("/{value").append(index).append('}');
		Assertions.assertDoesNotThrow(() -> McpLevelOneUriTemplate.parse(
				maximumVariableTemplate.toString()));
		String excessiveVariableTemplate = maximumVariableTemplate
				.append("/{value32}").toString();
		IllegalArgumentException excessiveVariables = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse(excessiveVariableTemplate));
		Assertions.assertTrue(excessiveVariables.getMessage().contains(
				"at most 32 variables"), excessiveVariables.getMessage());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> endpointBuilder()
						.resourceTemplate("catalog://items/{itemId}")
						.resourceTemplate("catalog://items/{slug}")
						.build());
		Assertions.assertDoesNotThrow(() -> endpointBuilder()
				.resourceTemplate("catalog://items/{itemId}")
				.resourceTemplate("catalog://users/{userId}")
				.build());
		Assertions.assertDoesNotThrow(() -> endpointBuilder()
				.resourceTemplate("catalog://items/{itemId}")
				.resourceTemplate("catalog://items/{slug}/details")
				.build());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> endpointBuilder()
						.resourceTemplate("test://h/%2F/{itemId}")
						.resourceTemplate("test://h/%2f/{slug}")
						.build());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpApplicationRequestRouter.fromResourceRoutes(Map.of(), List.of(
						new McpApplicationResourceTemplateRoute(
								"catalog://items/{itemId}",
								new McpApplicationResourceReadRoute(
										ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()))),
						new McpApplicationResourceTemplateRoute(
								"catalog://items/{slug}",
								new McpApplicationResourceReadRoute(
										ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult())))), Optional.empty()));
	}

	@Test
	public void variable_ports_preserve_case_insensitive_hosts_and_exact_registry_authorities() {
		McpLevelOneUriTemplate template = McpLevelOneUriTemplate.parse("HTTP://User:Secret@Example.COM:{port}/Item/{id}");
		for (String host : List.of("Example.COM", "example.com", "EXAMPLE.COM"))
			Assertions.assertEquals(Optional.of(Map.of("port", "8080", "id", "Case")),
					template.match("http://User:Secret@" + host + ":8080/Item/Case"));
		Assertions.assertTrue(template.match("http://user:Secret@example.com:8080/Item/Case").isEmpty());
		Assertions.assertTrue(template.match("http://User:Secret@example.com:8080/item/Case").isEmpty());
		Assertions.assertEquals(Optional.of(Map.of("port", "opaque", "id", "Case")),
				template.match("http://User:Secret@Example.COM:opaque/Item/Case"));
		Assertions.assertTrue(template.match("http://User:Secret@example.com:opaque/Item/Case").isEmpty(),
				"A registry-based authority remains case-sensitive.");
	}

	@Test
	public void variable_ports_support_ipv6_and_partial_numeric_port_literals() {
		Assertions.assertEquals(Optional.of(Map.of("port", "8080", "id", "x")),
				McpLevelOneUriTemplate.parse("http://[ABCD::1]:{port}/{id}")
						.match("http://[abcd::1]:8080/x"));
		Assertions.assertEquals(Optional.of(Map.of("suffix", "80", "id", "x")),
				McpLevelOneUriTemplate.parse("http://Example.COM:80{suffix}/{id}")
						.match("http://example.com:8080/x"));
	}

	@Test
	public void ipv6AddressVariablesPreserveTheirWireSpelling() {
		Assertions.assertEquals(Map.of("scheme", "http", "network", "Ab12", "node", "Cd", "port", "443"),
				McpLevelOneUriTemplate.parse("{scheme}://[{network}::AB{node}]:{port}/resource")
						.match("HTTP://[Ab12::abCd]:443/resource").orElseThrow());
		Assertions.assertEquals(Map.of("octet", "42"),
				McpLevelOneUriTemplate.parse("http://[::FFFF:192.0.2.{octet}]/resource")
						.match("http://[::ffff:192.0.2.42]/resource").orElseThrow());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse("http://[ZZ::{node}]/resource"));
	}

	@Test
	public void schemeAndDnsHostVariablesUseCanonicalCase() {
		McpLevelOneUriTemplate template = McpLevelOneUriTemplate.parse("http{suffix}://{user}@{tenant}.Example.COM/{id}{?q}");
		Map<String, String> expected = Map.of("suffix", "s", "user", "User", "tenant", "acme",
				"id", "Case/One", "q", "Blue");
		Assertions.assertEquals(expected, template.match("HTTPS://User@AcMe.example.com/Case%2fOne?q=Blue").orElseThrow());
		Assertions.assertEquals(expected, template.match("https://User@acme.example.com/Case%2FOne?q=Blue").orElseThrow());
	}

	@Test
	public void reservedExpansionBeginsInTheConcreteResourcePath() {
		McpLevelOneUriTemplate rootless = McpLevelOneUriTemplate.parse("archive:{+path}");
		McpLevelOneUriTemplate absolute = McpLevelOneUriTemplate.parse("archive:/{+path}");
		McpLevelOneUriTemplate localTree = McpLevelOneUriTemplate.parse("archive:///{+path}");
		McpLevelOneUriTemplate namedTree = McpLevelOneUriTemplate.parse("archive://{library}/{+path}");

		Assertions.assertEquals(Map.of("path", "docs/index?rev=1#top"),
				rootless.match("archive:docs/index?rev=1#top").orElseThrow());
		Assertions.assertEquals(Map.of("path", "/docs/index"), rootless.match("archive:/docs/index").orElseThrow());
		Assertions.assertEquals(Map.of("path", "docs/index"), absolute.match("archive:/docs/index").orElseThrow());
		Assertions.assertEquals(Map.of("path", "docs/index"), localTree.match("archive:///docs/index").orElseThrow());
		Assertions.assertEquals(Map.of("library", "main", "path", "docs/index?rev=1#top"),
				namedTree.match("archive://main/docs/index?rev=1#top").orElseThrow());
		for (McpLevelOneUriTemplate template : List.of(rootless, absolute)) {
			Assertions.assertTrue(template.match("archive://main/docs/index").isEmpty());
			Assertions.assertTrue(template.match("archive:///docs/index").isEmpty());
			for (McpLevelOneUriTemplate withAuthority : List.of(localTree, namedTree)) {
				Assertions.assertFalse(template.potentiallyOverlaps(withAuthority));
				Assertions.assertFalse(withAuthority.potentiallyOverlaps(template));
			}
		}
		Assertions.assertTrue(rootless.potentiallyOverlaps(absolute));
	}

	@Test
	public void emptySimpleExpansionsCanExposeAnAuthorityDelimiter() {
		McpLevelOneUriTemplate mixed = McpLevelOneUriTemplate.parse("archive:{segment}//{+path}");
		McpLevelOneUriTemplate localTree = McpLevelOneUriTemplate.parse("archive:///{+entry}");
		McpLevelOneUriTemplate rootless = McpLevelOneUriTemplate.parse("archive:{+entry}");
		Assertions.assertEquals(Map.of("segment", "", "path", "/docs"),
				mixed.match("archive:///docs").orElseThrow());
		Assertions.assertTrue(localTree.match("archive:///docs").isPresent());
		Assertions.assertTrue(mixed.potentiallyOverlaps(localTree));
		Assertions.assertEquals(Map.of("segment", "catalog", "path", "docs"),
				mixed.match("archive:catalog//docs").orElseThrow());
		Assertions.assertTrue(rootless.match("archive:catalog//docs").isPresent());
		Assertions.assertTrue(mixed.potentiallyOverlaps(rootless));
		McpLevelOneUriTemplate namedTree = McpLevelOneUriTemplate.parse("archive://main/{+entry}");
		McpLevelOneUriTemplate splitSlashes = McpLevelOneUriTemplate.parse("archive:/{section}/{+path}");
		for (McpLevelOneUriTemplate optional : List.of(mixed, splitSlashes)) {
			Assertions.assertFalse(optional.potentiallyOverlaps(namedTree));
			Assertions.assertFalse(namedTree.potentiallyOverlaps(optional));
			Assertions.assertTrue(optional.potentiallyOverlaps(localTree));
		}
		McpLevelOneUriTemplate sharedSegment = McpLevelOneUriTemplate.parse("archive:{part}//main/{+entry}");
		Assertions.assertTrue(sharedSegment.match("archive:catalog//main/docs").isPresent());
		Assertions.assertTrue(mixed.match("archive:catalog//main/docs").isPresent());
		Assertions.assertTrue(sharedSegment.potentiallyOverlaps(mixed));
	}

	@Test
	public void reservedCaptureCanStartAtTheEndOfAnAuthority() {
		McpLevelOneUriTemplate mixed = McpLevelOneUriTemplate.parse("archive:{segment}//main{+path}");
		for (Map.Entry<String, String> example : Map.of(
				"archive://main{?q}", "", "archive://main?q={value}", "?q=blue",
				"archive://main#{value}", "#top", "archive://main/{+entry}", "/src;v=2/@user").entrySet()) {
			String uri = "archive://main" + example.getValue();
			McpLevelOneUriTemplate other = McpLevelOneUriTemplate.parse(example.getKey());
			Assertions.assertEquals(Map.of("segment", "", "path", example.getValue()), mixed.match(uri).orElseThrow());
			Assertions.assertTrue(other.match(uri).isPresent(), uri);
			Assertions.assertTrue(other.potentiallyOverlaps(mixed), example.getKey());
			Assertions.assertTrue(mixed.potentiallyOverlaps(other), example.getKey());
		}
		for (String differentHost : List.of("archive://mainland/{+entry}", "archive://main%2Ftree/{+entry}")) {
			McpLevelOneUriTemplate other = McpLevelOneUriTemplate.parse(differentHost);
			Assertions.assertFalse(other.potentiallyOverlaps(mixed), differentHost);
			Assertions.assertFalse(mixed.potentiallyOverlaps(other), differentHost);
		}
	}

	@Test
	public void reservedAndQueryExpansionsMatchDecodedScalarValues() {
		McpLevelOneUriTemplate tree = McpLevelOneUriTemplate.parse("repo://tree/{+path}");
		Assertions.assertEquals(Map.of("path", "src/café/README.md?ref=main#top"),
				tree.match("repo://tree/src/caf%C3%A9/%52EADME.md?ref=main#top").orElseThrow());
		Assertions.assertEquals(Map.of("path", "%2F"), tree.match("repo://tree/%252F").orElseThrow());
		Assertions.assertTrue(tree.match("repo://tree/%FF").isEmpty());

		McpLevelOneUriTemplate query = McpLevelOneUriTemplate.parse("catalog://items/{id}{?q,limit}");
		Assertions.assertEquals(Set.of("id", "q", "limit"), query.variableNames());
		Assertions.assertEquals(Map.of("id", "1"), query.match("catalog://items/1").orElseThrow());
		Assertions.assertEquals(Map.of("id", "1", "limit", ""), query.match("catalog://items/1?limit=").orElseThrow());
		Assertions.assertEquals(Map.of("id", "1", "q", "+ &= /", "limit", "10"),
				query.match("catalog://items/1?q=%2B%20%26%3D%20%2F&limit=10").orElseThrow());
		for (String suffix : List.of("?", "?q", "?q=first&q=last", "?q=a&", "?limit=1&q=z",
				"?q=unescaped+", "?x=1", "?q=%FF", "?q=a#fragment"))
			Assertions.assertTrue(query.match("catalog://items/1" + suffix).isEmpty(), suffix);
		for (String invalid : List.of("catalog://{+host}", "repo://tree/{+path}/tail",
				"classpath:templates?q={+q}", "classpath:templates#{+fragment}",
				"repo://tree/path?q={+q}", "repo://tree/path#{+fragment}",
				"catalog://items?x=1{?q}", "catalog://items#f{?q}", "catalog://items{?q}/tail",
				"catalog://items{?q,q}", "catalog://items/{q}{?q}", "catalog://items{?q,}"))
			Assertions.assertThrows(IllegalArgumentException.class, () -> McpLevelOneUriTemplate.parse(invalid), invalid);

		String fields = java.util.stream.IntStream.range(0, 33)
				.mapToObj(index -> "q" + index).collect(java.util.stream.Collectors.joining(","));
		Assertions.assertThrows(IllegalArgumentException.class, () -> McpLevelOneUriTemplate.parse("test://h{?" + fields + "}"));
		Assertions.assertThrows(IllegalArgumentException.class, () -> McpLevelOneUriTemplate.parse(
				"test://h/" + "é".repeat(1_350) + "{?" + "q".repeat(128) + "}"));

		Assertions.assertTrue(tree.potentiallyOverlaps(McpLevelOneUriTemplate.parse("repo://tree/src/{name}")));
		Assertions.assertTrue(tree.potentiallyOverlaps(McpLevelOneUriTemplate.parse("repo://tree/%41/{name}")));
		Assertions.assertTrue(query.potentiallyOverlaps(McpLevelOneUriTemplate.parse("catalog://items/{id}")));
		Assertions.assertTrue(query.potentiallyOverlaps(McpLevelOneUriTemplate.parse("catalog://items/{id}?limit=2")));
		Assertions.assertTrue(query.potentiallyOverlaps(McpLevelOneUriTemplate.parse("catalog://items/{id}?q=ok&limit=2")));
		Assertions.assertFalse(query.potentiallyOverlaps(McpLevelOneUriTemplate.parse("catalog://items/{id}?unknown=2")));
	}

	@Test
	public void variable_port_routes_cannot_hide_overlaps_behind_host_case() {
		McpLevelOneUriTemplate upper = McpLevelOneUriTemplate.parse("http://Example.COM:{port}/x");
		McpLevelOneUriTemplate lower = McpLevelOneUriTemplate.parse("http://example.com:{other}/x");
		Assertions.assertTrue(upper.potentiallyOverlaps(lower));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> endpointBuilder().resourceTemplate(upper.template()).resourceTemplate(lower.template()).build());
	}

	@Test
	public void overlap_search_accepts_exact_state_budget_and_fails_closed_one_over() {
		McpLevelOneUriTemplate left = McpLevelOneUriTemplate.parse(
				"x:{left}" + "a".repeat(252) + "X");
		McpLevelOneUriTemplate exact = McpLevelOneUriTemplate.parse(
				"x:{right}" + "a".repeat(256) + "Y");
		McpLevelOneUriTemplate oneOver = McpLevelOneUriTemplate.parse(
				"x:{right}" + "a".repeat(257) + "Y");

		Assertions.assertEquals(65_536,
				McpLevelOneUriTemplate.MAXIMUM_OVERLAP_COMPARISON_STATES);
		Assertions.assertFalse(left.potentiallyOverlaps(exact));
		Assertions.assertTrue(left.potentiallyOverlaps(oneOver));
	}

	@Test
	public void endpoint_overlap_search_accepts_exact_total_budget_and_fails_closed_one_over() {
		int[] literalLengths = {186, 201, 228, 233, 233, 235, 235};
		McpNormalizedEndpoint.Builder endpoint = endpointBuilder();
		for (int index = 0; index < literalLengths.length; ++index)
			endpoint.resourceTemplate("x:{value" + index + "}"
					+ "a".repeat(literalLengths[index])
					+ (char) ('A' + index));

		Assertions.assertEquals(1_048_576,
				McpLevelOneUriTemplate.MAXIMUM_ENDPOINT_OVERLAP_COMPARISON_STATES);
		Assertions.assertDoesNotThrow(endpoint::build);
		endpoint.resourceTemplate("x:{value7}Z");
		Assertions.assertThrows(IllegalArgumentException.class, endpoint::build);
	}

	@Test
	public void resource_uri_and_template_bounds_accept_exact_limits_and_reject_one_over() {
		String templatePrefix = "test:///";
		String variable = "{value}";
		String boundaryTemplate = templatePrefix + "a".repeat(
				McpLevelOneUriTemplate.MAXIMUM_TEMPLATE_UTF_8_BYTES
						- templatePrefix.length() - variable.length()) + variable;
		Assertions.assertEquals(
				McpLevelOneUriTemplate.MAXIMUM_TEMPLATE_UTF_8_BYTES,
				boundaryTemplate.getBytes(StandardCharsets.UTF_8).length);
		Assertions.assertDoesNotThrow(
				() -> McpLevelOneUriTemplate.parse(boundaryTemplate));
		IllegalArgumentException oversizedTemplate = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse(boundaryTemplate + "a"));
		Assertions.assertTrue(oversizedTemplate.getMessage().contains(
				"at most 8192 UTF-8 bytes"), oversizedTemplate.getMessage());
		IllegalArgumentException expandedTemplate = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse(
						"test:///" + "é".repeat(1_400) + "{value}"));
		Assertions.assertTrue(expandedTemplate.getMessage().contains(
				"Expanded resource URI template may contain at most 8192 UTF-8 bytes"),
				expandedTemplate.getMessage());

		String boundaryVariableName = "v".repeat(
				McpLevelOneUriTemplate.MAXIMUM_VARIABLE_NAME_UTF_8_BYTES);
		Assertions.assertDoesNotThrow(() -> McpLevelOneUriTemplate.parse(
				"test:///{" + boundaryVariableName + "}"));
		IllegalArgumentException oversizedVariableName = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.parse("test:///{"
						+ boundaryVariableName + "v}"));
		Assertions.assertTrue(oversizedVariableName.getMessage().contains(
				"at most 128 UTF-8 bytes"), oversizedVariableName.getMessage());

		String boundaryUri = templatePrefix + "a".repeat(
				McpLevelOneUriTemplate.MAXIMUM_RESOURCE_URI_UTF_8_BYTES
						- templatePrefix.length());
		Assertions.assertEquals(boundaryUri,
				McpLevelOneUriTemplate.requireValidAbsoluteUri(
						boundaryUri, "Resource URI"));
		IllegalArgumentException oversizedUri = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> McpLevelOneUriTemplate.requireValidAbsoluteUri(
						boundaryUri + "a", "Resource URI"));
		Assertions.assertTrue(oversizedUri.getMessage().contains(
				"at most 1048576 UTF-8 bytes"), oversizedUri.getMessage());
		String templateBoundaryUri = templatePrefix + "a".repeat(
				McpLevelOneUriTemplate
						.MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES
						- templatePrefix.length());
		McpLevelOneUriTemplate singleVariableTemplate =
				McpLevelOneUriTemplate.parse("test:///{value}");
		Assertions.assertTrue(singleVariableTemplate.match(
				templateBoundaryUri).isPresent());
		IllegalArgumentException oversizedTemplateRoute = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> singleVariableTemplate.match(templateBoundaryUri + "a"));
		Assertions.assertTrue(oversizedTemplateRoute.getMessage().contains(
				"at most 65535 UTF-8 bytes"),
				oversizedTemplateRoute.getMessage());

		McpNormalizedEndpoint.Builder endpoint = endpointBuilder();
		for (int index = 0;
				index < McpLevelOneUriTemplate.MAXIMUM_TEMPLATE_COUNT_PER_ENDPOINT;
				++index)
			endpoint.resourceTemplate("test:///route-" + index + "/{value}");
		Assertions.assertDoesNotThrow(endpoint::build);
		endpoint.resourceTemplate("test:///route-overflow/{value}");
		IllegalArgumentException excessiveRoutes = Assertions.assertThrows(
				IllegalArgumentException.class, endpoint::build);
		Assertions.assertTrue(excessiveRoutes.getMessage().contains(
				"at most 256 resource URI templates"), excessiveRoutes.getMessage());

		McpApplicationResourceReadRoute route =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		List<McpApplicationResourceTemplateRoute> routes = new java.util.ArrayList<>();
		for (int index = 0;
				index <= McpLevelOneUriTemplate.MAXIMUM_TEMPLATE_COUNT_PER_ENDPOINT;
				++index)
			routes.add(new McpApplicationResourceTemplateRoute(
					"test:///router-" + index + "/{value}", route));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpApplicationRequestRouter.fromResourceRoutes(
						Map.of(), routes, Optional.empty()));
	}

	@Test
	public void exact_resource_routes_use_rfc3986_syntax_equivalence() {
		McpApplicationResourceReadRoute route =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of("CATALOG://ITEMS/a%2Fb", route),
						List.of(), Optional.empty());

		Assertions.assertSame(route, router.resolveExactResource(
				"catalog://items/a%2fb").orElseThrow());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpApplicationRequestRouter.fromResourceRoutes(Map.of(
						"CATALOG://ITEMS/a%2Fb", route,
						"catalog://items/a%2fb", route), List.of(), Optional.empty()));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> endpointBuilder()
						.exactResource("CATALOG://ITEMS/a%2Fb")
						.exactResource("catalog://items/a%2fb")
						.build());
	}

	@Test
	public void template_resource_routes_use_rfc3986_syntax_equivalence() {
		McpApplicationResourceReadRoute route =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of(), List.of(
						new McpApplicationResourceTemplateRoute(
								"CATALOG://ITEMS/Reports/{itemId}", route)),
						Optional.empty());

		McpApplicationResourceTemplateMatch match = router
				.resolveResourceTemplate("catalog://items/Reports/42")
				.orElseThrow();
		Assertions.assertSame(route, match.readRoute());
		Assertions.assertEquals(Map.of("itemId", "42"),
				match.templateVariables());
		Assertions.assertEquals(Optional.empty(),
				router.resolveResourceTemplate("catalog://items/reports/42"),
				"RFC 3986 case folding must not extend from the host into the path.");
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> McpApplicationRequestRouter.fromResourceRoutes(Map.of(),
						List.of(new McpApplicationResourceTemplateRoute(
								"CATALOG://ITEMS/Reports/{itemId}", route),
								new McpApplicationResourceTemplateRoute(
										"catalog://items/Reports/{value}", route)),
						Optional.empty()));
	}

	@Test
	public void exact_resource_routes_preserve_large_uri_compatibility_beyond_template_limit() {
		String largeUri = "test:///exact/" + "a".repeat(900_000);
		McpApplicationResourceReadRoute exactRoute =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of(largeUri, exactRoute), List.of(
						new McpApplicationResourceTemplateRoute(
								"test:///{value}", exactRoute)), Optional.empty());

		Assertions.assertSame(exactRoute,
				router.resolveExactResource(largeUri).orElseThrow());
		IllegalArgumentException templateLimit = Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> router.resolveResourceTemplate(largeUri));
		Assertions.assertTrue(templateLimit.getMessage().contains(
				"at most 65535 UTF-8 bytes"), templateLimit.getMessage());
	}

	@Test
	public void exact_only_router_skips_template_limit_for_large_unknown_uri() {
		String largeUnknownUri = "test:///unknown/" + "a".repeat(70_000);
		McpApplicationResourceReadRoute exactRoute =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of("test:///known", exactRoute), List.of(),
						Optional.empty());

		Assertions.assertEquals(Optional.empty(),
				router.resolveResourceTemplate(largeUnknownUri));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> router.resolveResourceTemplate("relative"));
		String oversizedUnknownUri = "test:///unknown/" + "a".repeat(
				McpLevelOneUriTemplate.MAXIMUM_RESOURCE_URI_UTF_8_BYTES);
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> router.resolveResourceTemplate(oversizedUnknownUri));
	}

	@Test
	public void maximum_shape_template_route_remains_within_runtime_work_budget() {
		StringBuilder template = new StringBuilder("test:///");
		for (int index = 0; index < 32; ++index)
			template.append("{value").append(index).append("}a");
		String templateWire = template.append('Z').toString();
		McpLevelOneUriTemplate parsedTemplate =
				McpLevelOneUriTemplate.parse(templateWire);
		McpApplicationResourceReadRoute route =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of(), List.of(
						new McpApplicationResourceTemplateRoute(
								templateWire, route, parsedTemplate)),
						Optional.empty());
		String suffix = "a".repeat(32) + "Z";
		String uri = "test:///" + "b".repeat(
				McpLevelOneUriTemplate
						.MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES
						- "test:///".length() - suffix.length()) + suffix;
		McpLevelOneUriTemplate.NormalizedResourceUri normalized =
				McpLevelOneUriTemplate
						.normalizeResourceUriForTemplateMatching(uri);
		Assertions.assertEquals(4_325_376L,
				parsedTemplate.dynamicProgrammingCellCount(normalized));
		Assertions.assertTrue(parsedTemplate.dynamicProgrammingCellCount(normalized)
				< McpLevelOneUriTemplate
						.MAXIMUM_TEMPLATE_MATCH_DYNAMIC_PROGRAMMING_CELLS);

		McpApplicationResourceTemplateMatch match = assertTimeout(
				java.time.Duration.ofSeconds(5),
				() -> router.resolveResourceTemplate(uri).orElseThrow());
		Assertions.assertSame(route, match.readRoute());
		Assertions.assertEquals(32, match.templateVariables().size());
	}

	@Test
	public void shared_prefix_routes_fail_before_exceeding_aggregate_match_work() {
		McpApplicationResourceReadRoute route =
				new McpApplicationResourceReadRoute(ignored -> McpApplicationDispatchOutcome.completed(emptyReadResult()));
		List<McpApplicationResourceTemplateRoute> routes = new ArrayList<>();
		for (int index = 0;
				index < McpLevelOneUriTemplate.MAXIMUM_TEMPLATE_COUNT_PER_ENDPOINT;
				++index)
			routes.add(new McpApplicationResourceTemplateRoute(
					"test:///{first}/marker-" + index + "/{second}", route));
		McpApplicationRequestRouter router = McpApplicationRequestRouter
				.fromResourceRoutes(Map.of(), routes, Optional.empty());
		String prefix = "test:///value/marker-0/";
		String uri = prefix + "a".repeat(
				McpLevelOneUriTemplate
						.MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES
						- prefix.length());

		IllegalArgumentException budgetFailure = assertTimeout(
				java.time.Duration.ofSeconds(2),
				() -> Assertions.assertThrows(IllegalArgumentException.class,
						() -> router.resolveResourceTemplate(uri)));
		Assertions.assertTrue(budgetFailure.getMessage().contains(
				"at most 8388608 dynamic-programming cells"),
				budgetFailure.getMessage());
	}

	@Test
	public void level_one_template_matching_is_linear_for_failed_long_values() {
		McpLevelOneUriTemplate template =
				McpLevelOneUriTemplate.parse("test:///{value}Z");
		String uri = "test:///" + "a".repeat(
				McpLevelOneUriTemplate
						.MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES
						- "test:///".length() - 1) + "Y";

		assertTimeout(java.time.Duration.ofSeconds(2),
				() -> Assertions.assertTrue(template.match(uri).isEmpty()));
	}

	@Test
	public void maximum_shape_level_one_template_matching_is_bounded() {
		StringBuilder template = new StringBuilder("test:///");
		for (int index = 0; index < 32; ++index)
			template.append("{value").append(index).append("}a");
		McpLevelOneUriTemplate parsed = McpLevelOneUriTemplate.parse(
				template.append('Z').toString());
		String uri = "test:///" + "a".repeat(
				McpLevelOneUriTemplate
						.MAXIMUM_TEMPLATE_ROUTED_RESOURCE_URI_UTF_8_BYTES
						- "test:///".length() - 1) + "Y";

		assertTimeout(java.time.Duration.ofSeconds(5),
				() -> Assertions.assertTrue(parsed.match(uri).isEmpty()));
	}

	private static McpNormalizedEndpoint.Builder endpointBuilder() {
		return McpNormalizedEndpoint.withServerInformation(
				McpImplementationMetadata.withNameAndVersion(
						"resource-protocol-test", "4.0.0"));
	}

	private static McpHttpServerRuntime runtime(McpNormalizedEndpoint endpoint,
			McpApplicationRequestRouter router,
			McpProtocolAdmissionController protocolAdmissionController,
			Optional<McpRateLimiter> requestRateLimiter) {
		McpHttpEndpointPolicy policy = McpHttpEndpointPolicy.forDiscovery(
				CorsAuthorizer.rejectAllInstance(), protocolAdmissionController);
		if (requestRateLimiter.isPresent())
			policy = policy.withRequestRateLimiter(requestRateLimiter.orElseThrow());
		return new McpHttpServerRuntime(
				McpHttpTransportConfiguration.productionDefaults(0), policy, endpoint,
				router, McpApplicationExecutionConfiguration.productionDefaults(),
				McpApplicationClock.SYSTEM);
	}

	private static McpWireResult emptyReadResult() {
		return McpWireResult.complete(new McpJsonObject(
				Map.of("contents", new McpJsonArray(List.of(new McpJsonObject(Map.of(
						"uri", new McpJsonString("test://result"),
						"text", new McpJsonString(""))))))));
	}

	private static FixedResponse read(int port, String id, String uri)
			throws Exception {
		return send(port, request(id, "resources/read",
				",\"uri\":\"" + uri + "\""), headers("resources/read", uri));
	}

	private static FixedResponse send(int port, String body,
			List<McpChunkedHttpClient.RequestHeader> headers) throws Exception {
		try (McpChunkedHttpClient client =
					McpChunkedHttpClient.postMcpMessage(port, body, headers)) {
			McpChunkedHttpClient.HttpResponseHead head = client.readHead();
			return new FixedResponse(head, client.readFixedBody(head));
		}
	}

	private static List<McpChunkedHttpClient.RequestHeader> headers(
			String method, String name) {
		List<McpChunkedHttpClient.RequestHeader> headers = new ArrayList<>();
		headers.add(new McpChunkedHttpClient.RequestHeader(
				"MCP-Protocol-Version", PROTOCOL_VERSION));
		headers.add(new McpChunkedHttpClient.RequestHeader("Mcp-Method", method));
		if (name != null)
			headers.add(new McpChunkedHttpClient.RequestHeader("Mcp-Name", name));
		return List.copyOf(headers);
	}

	private static String request(String id, String method,
			String additionalParameters) {
		return "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
				+ "\",\"method\":\"" + method + "\",\"params\":{\"_meta\":{"
				+ "\"io.modelcontextprotocol/protocolVersion\":\""
				+ PROTOCOL_VERSION + "\","
				+ "\"io.modelcontextprotocol/clientCapabilities\":{}}"
				+ additionalParameters + "}}";
	}

	private static void assertError(FixedResponse response, int status,
			int code, String id) {
		Assertions.assertEquals(status, response.head().status(), response.body());
		Assertions.assertTrue(response.body().contains("\"code\":" + code),
				response.body());
		Assertions.assertTrue(response.body().contains("\"id\":\"" + id + "\""),
				response.body());
	}

	private record FixedResponse(McpChunkedHttpClient.HttpResponseHead head,
			String body) {
	}
}
