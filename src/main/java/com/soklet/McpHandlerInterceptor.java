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

import static java.util.Objects.requireNonNull;

/**
 * Thread-safe server-level interceptor for every application-owned MCP
 * handler invocation.
 * <p>
 * Soklet invokes the configured interceptor for tool calls, prompt gets,
 * resource reads, argument completion, and custom resource-list handling,
 * including handlers discovered from annotations. Framework-owned discovery
 * and static catalog generation do not invoke application handlers and
 * therefore do not traverse this hook.
 * <p>
 * Interception occurs after admission, rate limiting, handler-queue admission,
 * and handler-slot acquisition, but before complete application-input
 * validation and handler invocation. Applications that need an interceptor
 * chain compose it behind this one hook and own its ordering.
 * <p>
 * An interceptor may invoke the continuation and transform its result, or may
 * short-circuit by returning a method-compatible result without invoking it.
 * Either result still traverses Soklet's applicable result validation,
 * tool-output sanitization, output-schema validation, and response generation.
 * Argument-completion invocations require an
 * {@link McpArgumentCompletionResult}; a result for another MCP operation is
 * rejected even when returned by an interceptor.
 * Custom Skills-list handlers require a {@link McpSkillPage}; automatic
 * {@code skills/list} and {@code skills/get} responses remain framework-owned
 * and are not intercepted. Skills-file reads are intercepted only after fresh
 * owner authorization and canonical resource-result construction. Their
 * canonical URI, MIME type, contents and representation must remain unchanged;
 * result metadata may be added, and freshness may be shortened but not widened
 * beyond the shared-file cache policy and applicable security clamps.
 * A {@code null} return or an interceptor-authored exception fails closed
 * without exposing exception-derived data. The continuation exposes a
 * handler's intentional {@link McpJsonRpcException} as the original object.
 * Handlers returning {@link McpProtocolErrorResult} can be intercepted in the same way by
 * forwarding the exact result from this continuation.
 * An interceptor may inspect and rethrow that same exception to preserve the
 * handler error, or return a method-compatible recovery result. Replacing or
 * wrapping the exception, or throwing one retained from an earlier invocation,
 * is an interception failure and does not expose its error to the client.
 * <p>
 * Implementations must be safe for concurrent invocation. Each supplied
 * continuation remains synchronous, one-shot, and bound to the invoking
 * thread as documented by {@link McpHandlerContinuation}. The feature lookup
 * is the exact instance supplied to the downstream handler; its lookup and
 * feature-value contracts remain those documented by
 * {@link McpInvocationFeatures}.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
public interface McpHandlerInterceptor {
	/**
	 * Intercepts one application-owned MCP handler invocation.
	 *
	 * @param requestContext immutable request context
	 * @param invocationFeatures invocation features shared with the downstream handler
	 * @param continuation synchronous one-shot downstream continuation
	 * @return recognized, non-null, method-compatible handler result
	 * @throws Exception if application interception fails
	 */
	@NonNull
	McpOperationResult interceptHandler(@NonNull McpRequestContext requestContext,
			@NonNull McpInvocationFeatures invocationFeatures,
			@NonNull McpHandlerContinuation continuation) throws Exception;

	/**
	 * Returns the shared interceptor that invokes the downstream continuation
	 * without transforming its result.
	 *
	 * @return shared pass-through interceptor
	 */
	@NonNull
	static McpHandlerInterceptor passThroughInstance() {
		return DefaultMcpHandlerInterceptor.INSTANCE;
	}
}

/**
 * Thread-safe pass-through MCP handler interceptor.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class DefaultMcpHandlerInterceptor implements McpHandlerInterceptor {
	@NonNull
	static final DefaultMcpHandlerInterceptor INSTANCE =
			new DefaultMcpHandlerInterceptor();

	private DefaultMcpHandlerInterceptor() {
	}

	@Override
	@NonNull
	public McpOperationResult interceptHandler(
			@NonNull McpRequestContext requestContext,
			@NonNull McpInvocationFeatures invocationFeatures,
			@NonNull McpHandlerContinuation continuation) throws Exception {
		requireNonNull(requestContext);
		requireNonNull(invocationFeatures);
		return requireNonNull(requireNonNull(continuation).proceed(),
				"The MCP handler continuation returned null.");
	}
}
