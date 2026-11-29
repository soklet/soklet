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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static java.util.Objects.requireNonNull;

/**
 * HTTP responses and URL handling for publicly served discovery documents.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
final class McpDiscoveryDocuments {
	private McpDiscoveryDocuments() {}

	static @NonNull MarshaledResponse response(@NonNull String json, @NonNull String mediaType) {
		return MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Content-Type", List.of(mediaType)))
				.body(json.getBytes(StandardCharsets.UTF_8)).build();
	}

	static @NonNull URI requireHttpUri(@NonNull URI uri) {
		requireNonNull(uri);
		if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
				|| !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())))
			throw new IllegalArgumentException("Expected an absolute HTTP(S) URL without user information or fragment.");
		return uri;
	}

	static @NonNull URI withRawPath(@NonNull URI uri, @NonNull String path) {
		String query = uri.getRawQuery();
		return URI.create(uri.getScheme() + "://" + uri.getRawAuthority() + path
				+ (query == null ? "" : "?" + query));
	}
}
