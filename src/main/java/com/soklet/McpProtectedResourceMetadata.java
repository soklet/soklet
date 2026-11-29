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
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.net.URI;
import java.util.List;

import static java.util.Objects.requireNonNull;

/**
 * Public OAuth protected-resource metadata for an MCP deployment using an
 * external authorization server. The resource identifier determines the
 * recommended well-known location and the URL used in Bearer challenges.
 *
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9728.html">RFC 9728</a>
 * @since 4.1.0
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpProtectedResourceMetadata {
	private final @NonNull URI resourceUri;
	private final @NonNull URI resourceMetadataUri;
	private final @NonNull List<@NonNull URI> authorizationServers;
	private final @NonNull List<@NonNull String> supportedScopes;
	private final @NonNull String json;

	/**
	 * @param resourceUri canonical HTTPS audience of the protected resource
	 * @param authorizationServers nonempty list of HTTPS issuer identifiers without queries
	 * @return a builder configured with the resource and its issuers
	 */
	public static @NonNull Builder withResourceUriAndAuthorizationServers(@NonNull URI resourceUri,
			@NonNull List<@NonNull URI> authorizationServers) {
		return new Builder(resourceUri, authorizationServers);
	}

	/**
	 * @param resourceUri canonical HTTPS audience of the protected resource
	 * @param authorizationServers nonempty list of HTTPS issuer identifiers without queries
	 * @return protected-resource metadata without a published scope list
	 */
	public static @NonNull McpProtectedResourceMetadata fromResourceUriAndAuthorizationServers(@NonNull URI resourceUri,
			@NonNull List<@NonNull URI> authorizationServers) {
		return withResourceUriAndAuthorizationServers(resourceUri, authorizationServers).build();
	}

	private McpProtectedResourceMetadata(@NonNull Builder builder) {
		this.resourceUri = builder.resourceUri;
		this.authorizationServers = builder.authorizationServers;
		this.supportedScopes = builder.supportedScopes;
		String path = this.resourceUri.getRawPath();
		if (path.endsWith("/"))
			path = path.substring(0, path.length() - 1);
		this.resourceMetadataUri = McpDiscoveryDocuments.withRawPath(this.resourceUri,
				"/.well-known/oauth-protected-resource" + path);
		McpJsonArray.Builder issuers = McpJsonArray.builder();
		this.authorizationServers.forEach(issuer -> issuers.add(issuer.toASCIIString()));
		McpJsonObject.Builder document = McpJsonObject.builder()
				.put("resource", this.resourceUri.toASCIIString())
				.put("authorization_servers", issuers.build());
		if (!this.supportedScopes.isEmpty()) {
			McpJsonArray.Builder scopes = McpJsonArray.builder();
			this.supportedScopes.forEach(scopes::add);
			document.put("scopes_supported", scopes.build());
		}
		this.json = McpPublicJsonValueConverter.toJson(document.build());
	}

	private static @NonNull URI requireHttpsUri(@NonNull URI uri) {
		McpDiscoveryDocuments.requireHttpUri(uri);
		if (!"https".equalsIgnoreCase(uri.getScheme()))
			throw new IllegalArgumentException("OAuth resource and issuer URLs require HTTPS.");
		return uri;
	}

	/** @return the configured public resource identifier */
	public @NonNull URI getResourceUri() {
		return this.resourceUri;
	}

	/** @return the RFC 9728 well-known URL for this resource */
	public @NonNull URI getResourceMetadataUri() {
		return this.resourceMetadataUri;
	}

	/** @return immutable list of authorization server issuer identifiers */
	public @NonNull List<@NonNull URI> getAuthorizationServers() {
		return this.authorizationServers;
	}

	/** @return immutable advertised scopes in encounter order */
	public @NonNull List<@NonNull String> getSupportedScopes() {
		return this.supportedScopes;
	}

	/** @return the serialized metadata for hosting or export */
	public @NonNull String getJson() {
		return this.json;
	}

	/** @return HTTP 200 with UTF-8 JSON metadata for the public discovery route */
	public @NonNull MarshaledResponse toMarshaledResponse() {
		return McpDiscoveryDocuments.response(this.json, "application/json");
	}

	/** @return a fresh Bearer challenge builder pointing at this metadata's public URL */
	public BearerAuthenticationChallenge.@NonNull Builder bearerChallengeBuilder() {
		return BearerAuthenticationChallenge.withResourceMetadataUri(this.resourceMetadataUri);
	}

	/**
	 * Single-threaded builder for immutable protected-resource metadata.
	 *
	 * @since 4.1.0
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Builder {
		private final @NonNull URI resourceUri;
		private final @NonNull List<@NonNull URI> authorizationServers;
		private @NonNull List<@NonNull String> supportedScopes = List.of();

		private Builder(@NonNull URI resourceUri, @NonNull List<@NonNull URI> authorizationServers) {
			this.resourceUri = requireHttpsUri(resourceUri);
			this.authorizationServers = List.copyOf(requireNonNull(authorizationServers));
			for (URI issuer : this.authorizationServers) {
				requireHttpsUri(issuer);
				if (issuer.getRawQuery() != null)
					throw new IllegalArgumentException("OAuth issuer URLs must not contain a query.");
			}
			if (this.authorizationServers.isEmpty())
				throw new IllegalArgumentException("MCP requires at least one authorization server.");
		}

		/**
		 * @param supportedScopes advertised OAuth scope tokens, or null or empty to omit the field
		 * @return this builder
		 */
		public @NonNull Builder supportedScopes(@Nullable List<@NonNull String> supportedScopes) {
			this.supportedScopes = supportedScopes == null ? List.of()
					: BearerAuthenticationChallenge.validatedScopes(supportedScopes);
			return this;
		}

		/** @return immutable protected-resource metadata */
		public @NonNull McpProtectedResourceMetadata build() {
			return new McpProtectedResourceMetadata(this);
		}
	}
}
