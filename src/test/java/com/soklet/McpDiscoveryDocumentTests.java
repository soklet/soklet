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

import com.soklet.internal.mcp.protocol.McpJsonCodec;
import com.soklet.internal.mcp.protocol.McpJsonLimits;
import com.soklet.internal.mcp.protocol.McpJsonObject;
import com.soklet.internal.mcp.protocol.McpJsonString;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class McpDiscoveryDocumentTests {
	private static final URI ISSUER = URI.create("https://id.example/tenant");
	private static final McpJsonCodec JSON = new McpJsonCodec(McpJsonLimits.productionDefaults());

	@Test
	void cardAdvertisesOnlyPublicDeploymentIdentityAndSelectedVersions() {
		McpImplementation info = McpImplementation.withNameAndVersion("org.example/store", "4.1.0")
				.title("Toy store").description("Browse “toys”").websiteUrl(URI.create("https://shop.example")).build();
		McpEndpoint endpoint = endpoint(info);
		McpServerCard card = McpServerCard.fromEndpoint(endpoint, URI.create("HTTPS://public.example:8443/m%63p"));
		assertEquals(URI.create("https://public.example:8443/m%63p/server-card"), card.getCardUri());
		assertEquals(JSON.parse("""
				{"$schema":"https://static.modelcontextprotocol.io/schemas/v1/server-card.schema.json",
				 "name":"org.example/store", "version":"4.1.0", "description":"Browse “toys”",
				 "title":"Toy store", "websiteUrl":"https://shop.example",
				 "remotes":[{"type":"streamable-http", "url":"https://public.example:8443/m%63p",
				 "supportedProtocolVersions":["2025-11-25","2026-07-28"]}]}
				"""), JSON.parse(card.getJson()));
		assertResponse(card.getJson(), "application/mcp-server-card+json", card.toMarshaledResponse());
	}

	@Test
	void cardValidatesOnlyWhenOptedIn() {
		URI publicUri = URI.create("http://localhost:8080/");
		for (McpImplementation info : List.of(
				McpImplementation.withNameAndVersion("ordinary-name", "1").description("Valid").build(),
				McpImplementation.withNameAndVersion("org.example/store", "1").build(),
				McpImplementation.withNameAndVersion("org.example/store", "^1.2.3").description("Valid").build(),
				McpImplementation.withNameAndVersion("org.example/store", "1").description("x".repeat(101)).build())) {
			McpEndpoint ordinaryEndpoint = endpoint(info);
			assertThrows(IllegalArgumentException.class, () -> McpServerCard.fromEndpoint(ordinaryEndpoint, publicUri));
		}
		McpEndpoint valid = endpoint(McpImplementation.withNameAndVersion("org.example/store", "1")
				.description("🍎".repeat(100)).build());
		assertEquals(URI.create("http://localhost:8080/server-card"), McpServerCard.fromEndpoint(valid, publicUri).getCardUri());
		assertThrows(IllegalArgumentException.class, () -> McpServerCard.fromEndpoint(valid, URI.create("https://user@host/path")));
	}

	@Test
	void cardRejectsVersionRangesAndPreservesConcreteReleaseLabels() {
		URI publicUri = URI.create("https://example.org/mcp");
		for (String range : List.of("1.*", "v1.*", "V1.2.X", "1.x.3", "X.2.3", "v*", "vx", "Vx.*", "vX || 2",
				"  ^1.2.3", "~1.2 ", "~=1.2.3", "^=1.2.3", "~ =1.2.3", "^=1.2.3 || ~=2.0.0",
				"  *  ", ">=1.2.3 <2.0.0", "1.2.3-alpha.1 - 2.0.0",
				"1.2.3 || 2.0.0", "1.x || >=2.0.0-beta+build.1")) {
			McpEndpoint endpoint = endpoint(McpImplementation.withNameAndVersion("org.example/store", range)
					.description("Store").build());
			assertThrows(IllegalArgumentException.class, () -> McpServerCard.fromEndpoint(endpoint, publicUri), range);
		}

		for (String version : List.of("1", "2026.11", "v1.2.3", "2026.11-r2", "1.2.3-rc.x+build.4",
				"2026.11 - build 42", "November release", "November || December build", "^release",
				"vx-release", "vxpress-2026.11", "~=release", "  build-47  ")) {
			McpEndpoint endpoint = endpoint(McpImplementation.withNameAndVersion("org.example/store", version)
					.description("Store").build());
			McpJsonObject card = assertInstanceOf(McpJsonObject.class, JSON.parse(McpServerCard.fromEndpoint(endpoint, publicUri).getJson()));
			assertEquals(new McpJsonString(version), card.members().get("version"));
		}
	}

	@Test
	void metadataExportAndChallengeShareTheCanonicalResource() {
		URI resource = URI.create("https://[::1]:7443/tenant%2Fa/mcp/?aud=1%2F2");
		List<URI> issuers = new ArrayList<>(List.of(ISSUER));
		var builder = McpProtectedResourceMetadata.withResourceUriAndAuthorizationServers(resource, issuers);
		issuers.clear();
		var metadata = builder.supportedScopes(List.of("tools:read", "tools:read")).build();
		assertEquals(URI.create("https://[::1]:7443/.well-known/oauth-protected-resource/tenant%2Fa/mcp?aud=1%2F2"),
				metadata.getResourceMetadataUri());
		assertEquals(JSON.parse("""
				{"resource":"https://[::1]:7443/tenant%2Fa/mcp/?aud=1%2F2",
				 "authorization_servers":["https://id.example/tenant"], "scopes_supported":["tools:read"]}
				"""), JSON.parse(metadata.getJson()));
		assertEquals(metadata.getResourceMetadataUri(), metadata.bearerChallengeBuilder().build().getResourceMetadataUri());
		assertTrue(metadata.bearerChallengeBuilder().build().getRequiredScopes().isEmpty());
		assertEquals(403, metadata.bearerChallengeBuilder().error(BearerAuthenticationError.INSUFFICIENT_SCOPE)
				.requiredScopes(List.of("tools:read")).build().getRecommendedStatusCode());
		assertResponse(metadata.getJson(), "application/json", metadata.toMarshaledResponse());
		assertFalse(builder.supportedScopes(null).build().getJson().contains("scopes_supported"));
	}

	@Test
	void resourceMetadataSupportsOriginOnlyAndValidatesIssuerAndScopeSyntax() {
		for (String root : List.of("https://host", "https://host/")) {
			var metadata = McpProtectedResourceMetadata.fromResourceUriAndAuthorizationServers(URI.create(root), List.of(ISSUER));
			assertEquals(URI.create("https://host/.well-known/oauth-protected-resource"), metadata.getResourceMetadataUri());
			assertEquals(URI.create(root), metadata.getResourceUri());
		}
		for (String invalid : List.of("/mcp", "http://host/mcp", "https://user@host/mcp", "https://host/mcp#fragment"))
			assertThrows(IllegalArgumentException.class, () -> McpProtectedResourceMetadata
					.fromResourceUriAndAuthorizationServers(URI.create(invalid), List.of(ISSUER)));
		for (List<URI> invalid : List.of(List.<URI>of(), List.of(URI.create("http://issuer")), List.of(URI.create("https://issuer?x"))))
			assertThrows(IllegalArgumentException.class, () -> McpProtectedResourceMetadata
					.fromResourceUriAndAuthorizationServers(URI.create("https://host/mcp"), invalid));
		assertThrows(IllegalArgumentException.class, () -> McpProtectedResourceMetadata
				.withResourceUriAndAuthorizationServers(URI.create("https://host/mcp"), List.of(ISSUER))
				.supportedScopes(List.of("two scopes")));
	}

	private static McpEndpoint endpoint(McpImplementation info) {
		return McpEndpoint.withPath("/internal", info,
				Set.of(McpProtocolVersion.V2025_11_25, McpProtocolVersion.V2026_07_28)).build();
	}

	private static void assertResponse(String json, String mediaType, MarshaledResponse response) {
		assertEquals(200, response.getStatusCode());
		assertEquals(List.of(mediaType), response.getHeaders().get("Content-Type"));
		var body = assertInstanceOf(MarshaledResponseBody.Bytes.class, response.getBody().orElseThrow());
		assertEquals(json, new String(body.getBytes(), StandardCharsets.UTF_8));
	}
}
