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

import javax.annotation.concurrent.ThreadSafe;
import java.net.URI;
import java.util.Map;

/**
 * Immutable routed input for one MCP resource-read invocation.
 *
 * <p>The URI and template variables remain application input. Routing does not
 * authorize the current principal, establish filesystem containment, or say
 * that the URI is safe for direct client loading. A handler must apply its own
 * delivery-intent URI allowlist and, for filesystem-backed resources,
 * canonicalize and contain the target before authorization and opening.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface McpResourceReadContext {
	/**
	 * Returns the exact routed resource URI supplied by the client.
	 *
	 * @return exact resource URI; not an authorization or dereference decision
	 */
	@NonNull
	URI getUri();

	/**
	 * Returns URI-template variables captured while routing this resource.
	 * Values are UTF-8 percent-decoded exactly once: an encoded slash
	 * ({@code %2F}) becomes {@code /}, while {@code %252F} becomes the literal
	 * string {@code %2F}. {@link #getUri()} retains the original client URI.
	 * Scheme and DNS hostname captures use lowercase. A registry-based host, one that is not a DNS name or IP
	 * literal (for example one containing {@code _}, {@code ~} or a percent escape), is matched and captured with the
	 * client's exact case. Captures inside IPv6
	 * literals retain the client's hexadecimal letter case.
	 * Captures can be empty and can contain decoded NUL, CR or LF; validate
	 * values for the intended application use before using them.
	 * Capturing a variable does not authorize filesystem access or establish
	 * that a decoded path is safe.
	 *
	 * @return immutable variable map, empty for an exact-URI registration. Omitted
	 * query fields have no entry and present empty query values have an empty string
	 */
	@NonNull
	Map<@NonNull String, @NonNull String> getUriTemplateVariables();
}
