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

import com.soklet.internal.mcp.protocol.McpPublicJsonValueConverter;
import org.jspecify.annotations.NonNull;

import javax.annotation.concurrent.ThreadSafe;
import java.net.URI;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * A public Server Card describing a single Streamable HTTP endpoint using the
 * experimental MCP Server Cards extension. Constructing a
 * card opts into publishing the endpoint's identity, external URL and exact supported
 * protocol revisions. Serve its response from an ordinary HTTP resource, or export
 * its JSON to a gateway or catalog.
 *
 * @see <a href="https://github.com/modelcontextprotocol/ext-server-card">MCP Server Cards</a>
 * @since 4.1.0
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpServerCard {
	private static final @NonNull Pattern NAME = Pattern.compile("[a-zA-Z0-9.-]+/[a-zA-Z0-9._-]+");
	private static final @NonNull String IDENTIFIERS = "[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*";
	private static final @NonNull String PRERELEASE = "(?:-" + IDENTIFIERS + ")?";
	private static final @NonNull String BUILD_METADATA = "(?:\\+" + IDENTIFIERS + ")?";
	private static final @NonNull String COMPONENT = "(?:[0-9]+|[xX*])";
	private static final @NonNull String OPERAND = "[vV]?" + COMPONENT + "(?:\\." + COMPONENT
			+ "(?:\\." + COMPONENT + PRERELEASE + ")?)?" + BUILD_METADATA;
	private static final @NonNull String COMPARATOR = "(?:(?:(?:~>?|\\^)\\s*=?|[<>]=?|=)\\s*)?" + OPERAND;
	private static final @NonNull Pattern CONCRETE_VERSION = Pattern.compile("[vV]?[0-9]+(?:\\.[0-9]+){0,2}" + PRERELEASE + BUILD_METADATA);
	private static final @NonNull Pattern RANGE_CLAUSE = Pattern.compile(OPERAND + "\\s+-\\s+" + OPERAND
			+ "|" + COMPARATOR + "(?:\\s+" + COMPARATOR + ")*");
	private final @NonNull URI cardUri;
	private final @NonNull String json;

	/**
	 * Uses the endpoint's configured server name, description, version and optional title
	 * and website. The external URL may differ from the listener address behind a proxy.
	 *
	 * @param endpoint endpoint whose public identity is to be advertised
	 * @param publicEndpointUri externally accessible HTTP(S) URL for protocol requests
	 * @return a card with a recommended hosting URI derived from the external URL
	 * @throws IllegalArgumentException if the endpoint identity cannot be represented
	 *         by the Server Card schema or the URL is unsuitable
	 */
	public static @NonNull McpServerCard fromEndpoint(@NonNull McpEndpoint endpoint,
			@NonNull URI publicEndpointUri) {
		return new McpServerCard(requireNonNull(endpoint), McpDiscoveryDocuments.requireHttpUri(publicEndpointUri));
	}

	private McpServerCard(@NonNull McpEndpoint endpoint, @NonNull URI publicEndpointUri) {
		McpImplementation info = endpoint.getServerInfo();
		String name = info.getName();
		if (name.length() > 200 || !NAME.matcher(name).matches())
			throw new IllegalArgumentException("Server Card name must be namespace/name, up to 200 ASCII characters.");
		String description = info.getDescription().orElseThrow(() ->
				new IllegalArgumentException("Server Card requires an endpoint description."));
		checkLength(description, 100, "description");
		String version = info.getVersion();
		checkLength(version, 255, "version");
		if (isVersionRange(version.strip()))
			throw new IllegalArgumentException("Server Card version must identify one release.");
		McpJsonArray.Builder versions = McpJsonArray.builder();
		endpoint.getProtocolVersions().forEach(value -> versions.add(value.getWireValue()));
		// The Server Card schema requires the lowercase HTTP(S) scheme spelling.
		String externalUrl = publicEndpointUri.toASCIIString();
		externalUrl = publicEndpointUri.getScheme().toLowerCase(java.util.Locale.ROOT)
				+ externalUrl.substring(publicEndpointUri.getScheme().length());
		McpJsonObject remote = McpJsonObject.builder().put("type", "streamable-http")
				.put("url", externalUrl).put("supportedProtocolVersions", versions.build()).build();
		McpJsonObject.Builder document = McpJsonObject.builder()
				.put("$schema", "https://static.modelcontextprotocol.io/schemas/v1/server-card.schema.json")
				.put("name", name).put("description", description).put("version", version)
				.put("remotes", McpJsonArray.builder().add(remote).build());
		info.getTitle().ifPresent(title -> {
			checkLength(title, 100, "title");
			document.put("title", title);
		});
		info.getWebsiteUrl().ifPresent(uri -> document.put("websiteUrl", uri.toASCIIString()));
		this.json = McpPublicJsonValueConverter.toJson(document.build());
		String path = publicEndpointUri.getRawPath();
		this.cardUri = McpDiscoveryDocuments.withRawPath(publicEndpointUri,
				path + (path.endsWith("/") ? "server-card" : "/server-card"));
	}

	private static boolean isVersionRange(@NonNull String version) {
		// Numeric release labels such as "1" and "2026.11" are also valid concrete versions.
		if (CONCRETE_VERSION.matcher(version).matches())
			return false;
		for (String alternative : version.split("\\|\\|", -1)) {
			String clause = alternative.strip();
			if (!clause.isEmpty() && !RANGE_CLAUSE.matcher(clause).matches())
				return false;
		}
		return true;
	}

	private static void checkLength(@NonNull String value, int maximum, @NonNull String field) {
		if (value.codePointCount(0, value.length()) > maximum)
			throw new IllegalArgumentException("Server Card " + field + " exceeds " + maximum + " characters.");
	}

	/** @return recommended public hosting URL ending in {@code /server-card} */
	public @NonNull URI getCardUri() {
		return this.cardUri;
	}

	/** @return the serialized Server Card for publication or export */
	public @NonNull String getJson() {
		return this.json;
	}

	/** @return HTTP 200 with the Server Card JSON and its registered media type */
	public @NonNull MarshaledResponse toMarshaledResponse() {
		return McpDiscoveryDocuments.response(this.json, "application/mcp-server-card+json");
	}
}
