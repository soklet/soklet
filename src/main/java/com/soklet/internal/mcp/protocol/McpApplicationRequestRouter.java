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

import com.soklet.internal.HelperThreads;

import com.soklet.CallbackRegistration;
import com.soklet.CancelationToken;
import com.soklet.McpRequestContext;
import com.soklet.McpRequestOutcome;
import com.soklet.McpRequestStateMode;
import com.soklet.Request;
import com.soklet.StreamTerminationReason;
import com.soklet.internal.microhttp.MicrohttpRequest;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.soklet.internal.ObjectIdentity.sameInstance;
import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationRequestHandler {
	@NonNull
	McpApplicationDispatchOutcome handle(@NonNull McpApplicationInvocation invocation) throws Exception;
}

/**
 * Internal control signal for an intentional application JSON-RPC error.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@NotThreadSafe
final class McpApplicationJsonRpcException extends Exception {
	@NonNull
	private final McpJsonRpcError error;

	McpApplicationJsonRpcException(@NonNull McpJsonRpcError error) {
		super(null, null, false, false);
		this.error = requireNonNull(error);
	}

	@NonNull
	McpJsonRpcError error() {
		return error;
	}
}

/**
 * Exact executable route for one registered tool.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationToolRoute(@NonNull McpApplicationRequestHandler handler,
		@NonNull McpRateLimiter rateLimiter,
		@NonNull McpInputRequestPlan inputRequestPlan,
		@NonNull McpRequestStateMode requestStateMode,
		boolean taskRequired) {
	McpApplicationToolRoute(@NonNull McpApplicationRequestHandler handler,
			@NonNull McpRateLimiter rateLimiter) {
		this(handler, rateLimiter, McpInputRequestPlan.empty(),
				McpRequestStateMode.NONE, false);
	}

	McpApplicationToolRoute(@NonNull McpApplicationRequestHandler handler,
			@NonNull McpRateLimiter rateLimiter,
			@NonNull McpInputRequestPlan inputRequestPlan) {
		this(handler, rateLimiter, inputRequestPlan, McpRequestStateMode.NONE,
				false);
	}

	McpApplicationToolRoute(@NonNull McpApplicationRequestHandler handler,
			@NonNull McpRateLimiter rateLimiter,
			@NonNull McpInputRequestPlan inputRequestPlan,
			@NonNull McpRequestStateMode requestStateMode) {
		this(handler, rateLimiter, inputRequestPlan, requestStateMode, false);
	}

	McpApplicationToolRoute {
		requireNonNull(handler);
		requireNonNull(rateLimiter);
		requireNonNull(inputRequestPlan);
		requireNonNull(requestStateMode);
	}
}

/**
 * Exact executable route for one registered prompt.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationPromptRoute(@NonNull McpApplicationRequestHandler handler,
		@NonNull McpInputRequestPlan inputRequestPlan,
		@NonNull McpRequestStateMode requestStateMode) {
	McpApplicationPromptRoute(@NonNull McpApplicationRequestHandler handler) {
		this(handler, McpInputRequestPlan.empty(), McpRequestStateMode.NONE);
	}

	McpApplicationPromptRoute(@NonNull McpApplicationRequestHandler handler,
			@NonNull McpInputRequestPlan inputRequestPlan) {
		this(handler, inputRequestPlan, McpRequestStateMode.NONE);
	}

	McpApplicationPromptRoute {
		requireNonNull(handler);
		requireNonNull(inputRequestPlan);
		requireNonNull(requestStateMode);
	}
}

/** Exact prompt-name or literal resource-template Completion route. */
@ThreadSafe
record McpApplicationCompletionRoute(
		@NonNull McpApplicationCompletionHandler handler,
		@NonNull Set<@NonNull String> argumentNames,
		@NonNull Set<@NonNull String> protocolVersions) {
	McpApplicationCompletionRoute {
		requireNonNull(handler);
		argumentNames = Set.copyOf(requireNonNull(argumentNames));
		protocolVersions = Set.copyOf(requireNonNull(protocolVersions));
	}

	@Override
	@NonNull
	public String toString() {
		return "McpApplicationCompletionRoute[handler=<redacted>, "
				+ "argumentNames=<redacted>]";
	}
}

@ThreadSafe
@FunctionalInterface
interface McpApplicationCompletionHandler {
	@NonNull McpApplicationDispatchOutcome handle(@NonNull McpApplicationInvocation invocation,
			@NonNull String argumentName, @NonNull String argumentValue,
			@NonNull Map<@NonNull String, @NonNull String> contextArguments)
			throws Exception;
}

/**
 * Bridge-neutral resource-read handler. Public model adaptation remains
 * outside the protocol package.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationResourceReadHandler {
	@NonNull
	McpApplicationDispatchOutcome handle(@NonNull McpApplicationResourceReadInvocation invocation)
			throws Exception;
}

/**
 * Immutable resource-read invocation after exact/template route resolution.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResourceReadInvocation(
		@NonNull McpApplicationInvocation invocation, @NonNull String uri,
		@NonNull Map<@NonNull String, @NonNull String> templateVariables,
		@NonNull McpResourceCachePolicy cachePolicy) {
	McpApplicationResourceReadInvocation {
		requireNonNull(invocation);
		uri = McpLevelOneUriTemplate.requireValidAbsoluteUri(uri, "Resource URI");
		requireNonNull(templateVariables);
		Map<String, String> copiedVariables = new LinkedHashMap<>();
		for (Map.Entry<String, String> entry : templateVariables.entrySet())
			copiedVariables.put(requireNonNull(entry.getKey()),
					requireNonNull(entry.getValue()));
		templateVariables = Collections.unmodifiableMap(copiedVariables);
		requireNonNull(cachePolicy);
	}
}

/**
 * Exact resource-read route and its fixed cache owner.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResourceReadRoute(
		@NonNull McpApplicationResourceReadHandler handler,
		@NonNull McpResourceCachePolicy cachePolicy,
		@NonNull McpInputRequestPlan inputRequestPlan,
		@NonNull McpRequestStateMode requestStateMode) {
	McpApplicationResourceReadRoute(@NonNull McpApplicationResourceReadHandler handler) {
		this(handler, McpResourceCachePolicy.privateNoCache(),
				McpInputRequestPlan.empty(), McpRequestStateMode.NONE);
	}

	McpApplicationResourceReadRoute(
			@NonNull McpApplicationResourceReadHandler handler,
			@NonNull McpResourceCachePolicy cachePolicy) {
		this(handler, cachePolicy, McpInputRequestPlan.empty(),
				McpRequestStateMode.NONE);
	}

	McpApplicationResourceReadRoute(
			@NonNull McpApplicationResourceReadHandler handler,
			@NonNull McpResourceCachePolicy cachePolicy,
			@NonNull McpInputRequestPlan inputRequestPlan) {
		this(handler, cachePolicy, inputRequestPlan, McpRequestStateMode.NONE);
	}

	McpApplicationResourceReadRoute {
		requireNonNull(handler);
		requireNonNull(cachePolicy);
		requireNonNull(inputRequestPlan);
		requireNonNull(requestStateMode);
	}
}

/**
 * Ordered resource-template route. The two-argument constructor is the bridge
 * seam; parsing is an internal normalization concern.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResourceTemplateRoute(@NonNull String uriTemplate,
		@NonNull McpApplicationResourceReadRoute readRoute,
		@NonNull McpLevelOneUriTemplate parsedTemplate) {
	McpApplicationResourceTemplateRoute(@NonNull String uriTemplate,
			@NonNull McpApplicationResourceReadRoute readRoute) {
		this(uriTemplate, readRoute, McpLevelOneUriTemplate.parse(uriTemplate));
	}

	McpApplicationResourceTemplateRoute {
		uriTemplate = McpProtocolSupport.requireNonBlank(uriTemplate,
				"Resource URI template route");
		requireNonNull(readRoute);
		requireNonNull(parsedTemplate);
		if (!uriTemplate.equals(parsedTemplate.template()))
			throw new IllegalArgumentException(
					"Parsed resource URI-template route does not match its identity.");
	}
}

/**
 * One resolved URI-template route and its strictly decoded values.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResourceTemplateMatch(@NonNull String uriTemplate,
		@NonNull McpApplicationResourceReadRoute readRoute,
		@NonNull Map<@NonNull String, @NonNull String> templateVariables) {
	McpApplicationResourceTemplateMatch {
		requireNonNull(uriTemplate);
		requireNonNull(readRoute);
		templateVariables = Collections.unmodifiableMap(
				new LinkedHashMap<>(requireNonNull(templateVariables)));
	}
}

/**
 * Bridge-neutral dynamic resources/list handler.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationResourceListHandler {
	@NonNull
	McpApplicationDispatchOutcome handle(@NonNull McpApplicationResourceListInvocation invocation)
			throws Exception;
}

/**
 * Immutable dynamic-list invocation. The exact descriptor snapshot is a
 * convenience input only and is never merged into the returned page.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResourceListInvocation(
		@NonNull McpApplicationInvocation invocation,
		@NonNull Optional<@NonNull String> cursor,
		@NonNull List<@NonNull McpNormalizedResourceDescriptor>
				registeredResourceDescriptors,
		@NonNull McpResourceCachePolicy cachePolicy) {
	McpApplicationResourceListInvocation {
		requireNonNull(invocation);
		requireNonNull(cursor);
		registeredResourceDescriptors = List.copyOf(
				requireNonNull(registeredResourceDescriptors));
		requireNonNull(cachePolicy);
	}
}

/**
 * Sole dynamic resources/list authority for an endpoint.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResourceListRoute(
		@NonNull McpApplicationResourceListHandler handler) {
	McpApplicationResourceListRoute {
		requireNonNull(handler);
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpApplicationRequestRouter {
	@NonNull
	private final Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod;
	@NonNull
	private final Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName;
	@NonNull
	private final Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName;
	@NonNull
	private final Map<@NonNull String, @NonNull McpApplicationCompletionRoute> promptCompletionRoutes;
	@NonNull
	private final Map<@NonNull String, @NonNull McpApplicationCompletionRoute> resourceCompletionRoutes;
	@NonNull
	private final Map<@NonNull URI, @NonNull McpApplicationResourceReadRoute>
			exactResourceRoutesByUri;
	@NonNull
	private final List<@NonNull McpApplicationResourceTemplateRoute>
			resourceTemplateRoutes;
	@NonNull
	private final Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute;

	private McpApplicationRequestRouter(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod,
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationCompletionRoute> promptCompletionRoutes,
			@NonNull Map<@NonNull String, @NonNull McpApplicationCompletionRoute> resourceCompletionRoutes,
			@NonNull Map<@NonNull URI, @NonNull McpApplicationResourceReadRoute>
					exactResourceRoutesByUri,
			@NonNull List<@NonNull McpApplicationResourceTemplateRoute>
					resourceTemplateRoutes,
			@NonNull Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute) {
		this.handlersByMethod = handlersByMethod;
		this.toolRoutesByName = toolRoutesByName;
		this.promptRoutesByName = promptRoutesByName;
		this.promptCompletionRoutes = promptCompletionRoutes;
		this.resourceCompletionRoutes = resourceCompletionRoutes;
		this.exactResourceRoutesByUri = exactResourceRoutesByUri;
		this.resourceTemplateRoutes = resourceTemplateRoutes;
		this.resourceListRoute = resourceListRoute;
	}

	@NonNull
	static McpApplicationRequestRouter empty() {
		return new McpApplicationRequestRouter(Map.of(), Map.of(), Map.of(),
				Map.of(), Map.of(),
				Map.of(), List.of(), Optional.empty());
	}

	@NonNull
	static McpApplicationRequestRouter fromHandlers(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod) {
		return fromHandlersAndToolAndPromptRoutes(handlersByMethod, Map.of(), Map.of());
	}

	@NonNull
	static McpApplicationRequestRouter fromToolRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName) {
		return fromHandlersAndToolAndPromptRoutes(Map.of(), toolRoutesByName, Map.of());
	}

	@NonNull
	static McpApplicationRequestRouter fromPromptRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName) {
		return fromHandlersAndToolAndPromptRoutes(Map.of(), Map.of(), promptRoutesByName);
	}

	@NonNull
	static McpApplicationRequestRouter fromToolAndPromptRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName) {
		return fromHandlersAndToolAndPromptRoutes(
				Map.of(), toolRoutesByName, promptRoutesByName);
	}

	@NonNull
	static McpApplicationRequestRouter fromHandlersAndToolRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod,
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName) {
		return fromHandlersAndToolAndPromptRoutes(
				handlersByMethod, toolRoutesByName, Map.of());
	}

	@NonNull
	static McpApplicationRequestRouter fromHandlersAndToolAndPromptRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod,
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName) {
		return fromHandlersAndOperationRoutes(handlersByMethod, toolRoutesByName,
				promptRoutesByName, Map.of(), List.of(), Optional.empty());
	}

	@NonNull
	static McpApplicationRequestRouter fromResourceRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationResourceReadRoute>
					exactResourceRoutesByUri,
			@NonNull List<@NonNull McpApplicationResourceTemplateRoute>
					resourceTemplateRoutes,
			@NonNull Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute) {
		return fromHandlersAndOperationRoutes(Map.of(), Map.of(), Map.of(),
				exactResourceRoutesByUri, resourceTemplateRoutes, resourceListRoute);
	}

	@NonNull
	static McpApplicationRequestRouter fromHandlersAndOperationRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod,
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationResourceReadRoute>
					exactResourceRoutesByUri,
			@NonNull List<@NonNull McpApplicationResourceTemplateRoute>
					resourceTemplateRoutes,
			@NonNull Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute) {
		return fromHandlersAndOperationRoutes(handlersByMethod, toolRoutesByName,
				promptRoutesByName, exactResourceRoutesByUri,
				resourceTemplateRoutes, resourceListRoute, true, false);
	}

	@NonNull
	static McpApplicationRequestRouter fromHandlersAndValidatedOperationRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod,
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationResourceReadRoute>
					exactResourceRoutesByUri,
			@NonNull List<@NonNull McpApplicationResourceTemplateRoute>
					resourceTemplateRoutes,
			@NonNull Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute) {
		// The normalized endpoint built by the public bridge has already checked
		// every template pair against one endpoint-scoped overlap budget.
		return fromHandlersAndOperationRoutes(handlersByMethod, toolRoutesByName,
				promptRoutesByName, exactResourceRoutesByUri,
				resourceTemplateRoutes, resourceListRoute, false, false);
	}

	@NonNull
	static McpApplicationRequestRouter
			fromFrameworkHandlersAndValidatedOperationRoutes(
					@NonNull Map<@NonNull String,
							@NonNull McpApplicationRequestHandler> frameworkHandlersByMethod,
					@NonNull Map<@NonNull String,
							@NonNull McpApplicationToolRoute> toolRoutesByName,
					@NonNull Map<@NonNull String,
							@NonNull McpApplicationPromptRoute> promptRoutesByName,
					@NonNull Map<@NonNull String,
							@NonNull McpApplicationResourceReadRoute>
							exactResourceRoutesByUri,
					@NonNull List<@NonNull McpApplicationResourceTemplateRoute>
							resourceTemplateRoutes,
					@NonNull Optional<@NonNull McpApplicationResourceListRoute>
							resourceListRoute) {
		// This bridge-only path installs exact Tasks/Skills methods and the Skills
		// unavailable-file fallback. Application-handler factories retain their
		// ordinary reservation checks; arbitrary methods remain unsupported here.
		return fromHandlersAndOperationRoutes(frameworkHandlersByMethod,
				toolRoutesByName, promptRoutesByName, exactResourceRoutesByUri,
				resourceTemplateRoutes, resourceListRoute, false, true);
	}

	@NonNull
	static McpApplicationRequestRouter
			fromFrameworkHandlersAndCompletionRoutes(
				@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> frameworkHandlersByMethod,
				@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
				@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName,
				@NonNull Map<@NonNull String, @NonNull McpApplicationResourceReadRoute> exactResourceRoutesByUri,
				@NonNull List<@NonNull McpApplicationResourceTemplateRoute> resourceTemplateRoutes,
				@NonNull Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute,
				@NonNull Map<@NonNull String, @NonNull McpApplicationCompletionRoute> promptCompletionRoutes,
				@NonNull Map<@NonNull String, @NonNull McpApplicationCompletionRoute> resourceCompletionRoutes) {
		McpApplicationRequestRouter ordinary = fromFrameworkHandlersAndValidatedOperationRoutes(
				frameworkHandlersByMethod, toolRoutesByName, promptRoutesByName,
				exactResourceRoutesByUri, resourceTemplateRoutes, resourceListRoute);
		return new McpApplicationRequestRouter(ordinary.handlersByMethod,
				ordinary.toolRoutesByName, ordinary.promptRoutesByName,
				Map.copyOf(promptCompletionRoutes), Map.copyOf(resourceCompletionRoutes),
				ordinary.exactResourceRoutesByUri, ordinary.resourceTemplateRoutes,
				ordinary.resourceListRoute);
	}

	@NonNull
	private static McpApplicationRequestRouter fromHandlersAndOperationRoutes(
			@NonNull Map<@NonNull String, @NonNull McpApplicationRequestHandler> handlersByMethod,
			@NonNull Map<@NonNull String, @NonNull McpApplicationToolRoute> toolRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationPromptRoute> promptRoutesByName,
			@NonNull Map<@NonNull String, @NonNull McpApplicationResourceReadRoute>
					exactResourceRoutesByUri,
			@NonNull List<@NonNull McpApplicationResourceTemplateRoute>
					resourceTemplateRoutes,
			@NonNull Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute,
			boolean validateResourceTemplateOverlap,
			boolean frameworkTaskHandlers) {
		requireNonNull(handlersByMethod);
		requireNonNull(toolRoutesByName);
		requireNonNull(promptRoutesByName);
		requireNonNull(exactResourceRoutesByUri);
		requireNonNull(resourceTemplateRoutes);
		requireNonNull(resourceListRoute);
		Map<String, McpApplicationRequestHandler> copied =
				new LinkedHashMap<>(handlersByMethod.size());

		for (Map.Entry<String, McpApplicationRequestHandler> entry : handlersByMethod.entrySet()) {
			String method = requireNonNull(entry.getKey());
			if (method.isBlank())
				throw new IllegalArgumentException("Application MCP methods must not be blank.");
			if (frameworkTaskHandlers && !isFrameworkRoutedMethod(method))
				throw new IllegalArgumentException(
						"Only supported framework-owned MCP methods may be installed by the framework handler factory.");
			if (!frameworkTaskHandlers && isFrameworkOwnedMethod(method))
				throw new IllegalArgumentException(
						"Framework-owned MCP methods cannot be replaced by an application handler.");
			copied.put(method, requireNonNull(entry.getValue()));
		}

		Map<String, McpApplicationToolRoute> copiedToolRoutes =
				new LinkedHashMap<>(toolRoutesByName.size());
		for (Map.Entry<String, McpApplicationToolRoute> entry
				: toolRoutesByName.entrySet()) {
			String name = McpProtocolSupport.requireNonBlank(
					requireNonNull(entry.getKey()), "Tool route name");
			copiedToolRoutes.put(name, requireNonNull(entry.getValue()));
		}

		Map<String, McpApplicationPromptRoute> copiedPromptRoutes =
				new LinkedHashMap<>(promptRoutesByName.size());
		for (Map.Entry<String, McpApplicationPromptRoute> entry
				: promptRoutesByName.entrySet()) {
			String name = McpProtocolSupport.requireNonBlank(
					requireNonNull(entry.getKey()), "Prompt route name");
			copiedPromptRoutes.put(name, requireNonNull(entry.getValue()));
		}

		Map<URI, McpApplicationResourceReadRoute> copiedExactResourceRoutes =
				new LinkedHashMap<>(exactResourceRoutesByUri.size());
		for (Map.Entry<String, McpApplicationResourceReadRoute> entry
				: exactResourceRoutesByUri.entrySet()) {
			String wireUri = McpLevelOneUriTemplate.requireValidAbsoluteUri(
					requireNonNull(entry.getKey()), "Exact resource route URI");
			URI uri = URI.create(wireUri);
			if (copiedExactResourceRoutes.putIfAbsent(uri,
					requireNonNull(entry.getValue())) != null)
				throw new IllegalArgumentException(
						"Equivalent exact resource route URIs are not permitted: "
								+ wireUri);
		}

		McpLevelOneUriTemplate.requireResourceTemplateCount(
				resourceTemplateRoutes.size());
		List<McpApplicationResourceTemplateRoute> copiedResourceTemplateRoutes =
				List.copyOf(resourceTemplateRoutes);
		if (validateResourceTemplateOverlap) {
			McpLevelOneUriTemplate.OverlapComparisonBudget overlapBudget =
					McpLevelOneUriTemplate.endpointOverlapComparisonBudget();
			for (int left = 0;
					left < copiedResourceTemplateRoutes.size(); ++left) {
				McpApplicationResourceTemplateRoute leftRoute = requireNonNull(
						copiedResourceTemplateRoutes.get(left));
				for (int right = left + 1;
						right < copiedResourceTemplateRoutes.size(); ++right) {
					McpApplicationResourceTemplateRoute rightRoute = requireNonNull(
							copiedResourceTemplateRoutes.get(right));
					if (leftRoute.parsedTemplate().potentiallyOverlaps(
							rightRoute.parsedTemplate(), overlapBudget))
						throw new IllegalArgumentException(
								"Potentially overlapping resource URI-template routes '"
										+ leftRoute.uriTemplate() + "' and '"
										+ rightRoute.uriTemplate() + "'.");
				}
			}
		}

		return new McpApplicationRequestRouter(
				Collections.unmodifiableMap(copied),
				Collections.unmodifiableMap(copiedToolRoutes),
				Collections.unmodifiableMap(copiedPromptRoutes),
				Map.of(), Map.of(),
				Collections.unmodifiableMap(copiedExactResourceRoutes),
				copiedResourceTemplateRoutes, resourceListRoute);
	}

	private static boolean isFrameworkOwnedMethod(@NonNull String method) {
		return method.startsWith("tasks/") || method.startsWith("skills/") || switch (method) {
			case "server/discover", "tools/list", "prompts/list", "resources/list",
					"completion/complete", "resources/subscribe", "resources/unsubscribe",
					"resources/templates/list" -> true;
			default -> false;
		};
	}

	private static boolean isFrameworkRoutedMethod(@NonNull String method) {
		return switch (method) {
			case "tasks/get", "tasks/update", "tasks/cancel", "skills/list", "skills/get", "resources/read" -> true;
			default -> false;
		};
	}

	@NonNull
	Optional<@NonNull McpApplicationRequestHandler> resolve(@NonNull String method) {
		return Optional.ofNullable(handlersByMethod.get(requireNonNull(method)));
	}

	@NonNull
	Optional<@NonNull McpApplicationToolRoute> resolveTool(@NonNull String name) {
		return Optional.ofNullable(toolRoutesByName.get(requireNonNull(name)));
	}

	@NonNull
	Optional<@NonNull McpApplicationPromptRoute> resolvePrompt(@NonNull String name) {
		return Optional.ofNullable(promptRoutesByName.get(requireNonNull(name)));
	}

	@NonNull
	Optional<@NonNull McpApplicationCompletionRoute> resolvePromptCompletion(
			@NonNull String name) {
		return Optional.ofNullable(promptCompletionRoutes.get(requireNonNull(name)));
	}

	@NonNull
	Optional<@NonNull McpApplicationCompletionRoute> resolveResourceCompletion(
			@NonNull String literalTemplate) {
		return Optional.ofNullable(resourceCompletionRoutes.get(requireNonNull(literalTemplate)));
	}

	@NonNull
	Optional<@NonNull McpApplicationResourceReadRoute> resolveExactResource(
			@NonNull String uri) {
		String wireUri = McpLevelOneUriTemplate.requireValidAbsoluteUri(
				requireNonNull(uri), "Exact resource route URI");
		return Optional.ofNullable(exactResourceRoutesByUri.get(URI.create(wireUri)));
	}

	/** Resolves only a readable exact/template route in this selected revision. */
	boolean resolvesResourceSubscription(@NonNull String uri) {
		return resolveExactResource(requireNonNull(uri)).isPresent()
				|| resolveResourceTemplate(uri).isPresent();
	}

	@NonNull
	McpApplicationRequestRouter completionView(@NonNull McpNormalizedEndpoint endpoint,
			@NonNull String protocolVersion) {
		requireNonNull(endpoint);
		requireNonNull(protocolVersion);
		Set<String> promptNames = endpoint.prompts().stream()
				.map(McpNormalizedOperation::name)
				.collect(java.util.stream.Collectors.toUnmodifiableSet());
		Set<String> templates = endpoint.resourceTemplates().stream()
				.map(operation -> operation.resourceTemplateDescriptor().orElseThrow().uriTemplate())
				.collect(java.util.stream.Collectors.toUnmodifiableSet());
		return new McpApplicationRequestRouter(handlersByMethod, toolRoutesByName,
				promptRoutesByName,
				completionView(promptCompletionRoutes, promptNames, protocolVersion),
				completionView(resourceCompletionRoutes, templates, protocolVersion),
				exactResourceRoutesByUri, resourceTemplateRoutes, resourceListRoute);
	}

	/** Selects resource and Completion routes using the same revision as the catalog. */
	@NonNull
	McpApplicationRequestRouter resourceView(@NonNull McpNormalizedEndpoint endpoint,
			@NonNull String protocolVersion) {
		requireNonNull(endpoint);
		McpApplicationRequestRouter completions = completionView(endpoint, protocolVersion);
		Set<URI> exactUris = endpoint.exactResources().stream()
				.map(operation -> URI.create(operation.resourceDescriptor().orElseThrow().uri()))
				.collect(java.util.stream.Collectors.toUnmodifiableSet());
		Set<String> templates = endpoint.resourceTemplates().stream()
				.map(operation -> operation.resourceTemplateDescriptor().orElseThrow().uriTemplate())
				.collect(java.util.stream.Collectors.toUnmodifiableSet());
		Map<URI, McpApplicationResourceReadRoute> exactRoutes = new LinkedHashMap<>();
		exactResourceRoutesByUri.forEach((uri, route) -> {
			if (exactUris.contains(uri))
				exactRoutes.put(uri, route);
		});
		Map<String, McpApplicationRequestHandler> handlers = new LinkedHashMap<>(handlersByMethod);
		if (endpoint.skillsPlan().isEmpty())
			handlers.remove("resources/read");
		return new McpApplicationRequestRouter(Collections.unmodifiableMap(handlers), toolRoutesByName,
				promptRoutesByName, completions.promptCompletionRoutes,
				completions.resourceCompletionRoutes,
				Collections.unmodifiableMap(exactRoutes), resourceTemplateRoutes.stream()
						.filter(route -> templates.contains(route.uriTemplate())).toList(),
				endpoint.customResourceListHandler() ? resourceListRoute : Optional.empty());
	}

	@NonNull
	private static Map<@NonNull String, @NonNull McpApplicationCompletionRoute> completionView(
			@NonNull Map<@NonNull String, @NonNull McpApplicationCompletionRoute> routes,
			@NonNull Set<@NonNull String> references,
			@NonNull String protocolVersion) {
		Map<String, McpApplicationCompletionRoute> selected = new LinkedHashMap<>();
		routes.forEach((reference, route) -> {
			if (references.contains(reference)
					&& route.protocolVersions().contains(protocolVersion))
				selected.put(reference, route);
		});
		return Collections.unmodifiableMap(selected);
	}

	@NonNull
	Optional<@NonNull McpApplicationResourceTemplateMatch> resolveResourceTemplate(
			@NonNull String uri) {
		requireNonNull(uri);
		if (resourceTemplateRoutes.isEmpty()) {
			McpLevelOneUriTemplate.requireValidAbsoluteUri(uri, "Resource URI");
			return Optional.empty();
		}
		McpLevelOneUriTemplate.NormalizedResourceUri normalized =
				McpLevelOneUriTemplate.normalizeResourceUriForTemplateMatching(
						uri);
		List<McpApplicationResourceTemplateRoute> candidates = new ArrayList<>();
		long dynamicProgrammingCells = 0L;
		for (McpApplicationResourceTemplateRoute route : resourceTemplateRoutes) {
			McpLevelOneUriTemplate parsedTemplate = route.parsedTemplate();
			if (!parsedTemplate.couldMatch(normalized))
				continue;
			dynamicProgrammingCells += parsedTemplate
					.dynamicProgrammingCellCount(normalized);
			McpLevelOneUriTemplate.requireTemplateMatchDynamicProgrammingCellBudget(
					dynamicProgrammingCells);
			candidates.add(route);
		}
		if (candidates.isEmpty())
			return Optional.empty();
		McpLevelOneUriTemplate.PreparedResourceUri prepared =
				McpLevelOneUriTemplate.prepareResourceUriForTemplateMatching(normalized);
		McpApplicationResourceTemplateMatch match = null;
		for (McpApplicationResourceTemplateRoute route : candidates) {
			Optional<Map<String, String>> variables =
					route.parsedTemplate().match(prepared);
			if (variables.isEmpty())
				continue;
			if (match != null)
				throw new IllegalStateException(
						"A resource URI matched more than one normalized template route.");
			match = new McpApplicationResourceTemplateMatch(route.uriTemplate(),
					route.readRoute(), variables.orElseThrow());
		}
		return Optional.ofNullable(match);
	}

	@NonNull
	Optional<@NonNull McpApplicationResourceListRoute> resourceListRoute() {
		return resourceListRoute;
	}

	boolean hasToolRoutes() {
		return !toolRoutesByName.isEmpty();
	}

	boolean hasPromptRoutes() {
		return !promptRoutesByName.isEmpty();
	}

	boolean hasResourceReadRoutes() {
		return !exactResourceRoutesByUri.isEmpty() || !resourceTemplateRoutes.isEmpty();
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationExecutionConfiguration(int handlerConcurrency,
		int handlerQueueCapacity, @NonNull Duration requestDeadline,
		@NonNull Duration timerResolution) {
	McpApplicationExecutionConfiguration {
		if (handlerConcurrency < 1)
			throw new IllegalArgumentException("Handler concurrency must be positive.");
		if (handlerQueueCapacity < 1)
			throw new IllegalArgumentException("Handler queue capacity must be positive.");
		positiveDuration(requestDeadline, "Request deadline");
		positiveDuration(timerResolution, "Timer resolution");
	}

	@NonNull
	static McpApplicationExecutionConfiguration productionDefaults() {
		return new McpApplicationExecutionConfiguration(
				32, 128, Duration.ofSeconds(60), Duration.ofMillis(10));
	}

	private static void positiveDuration(@NonNull Duration value,
			@NonNull String description) {
		requireNonNull(value);
		if (value.isZero() || value.isNegative())
			throw new IllegalArgumentException(description + " must be positive.");
		try {
			if (value.toNanos() < 1L)
				throw new IllegalArgumentException(description + " must be positive.");
		} catch (ArithmeticException exception) {
			throw new IllegalArgumentException(
					description + " must fit in a signed nanosecond duration.", exception);
		}
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationClock {
	@NonNull
	McpApplicationClock SYSTEM = System::nanoTime;

	long nanoTime();

	/**
	 * Returns the wall-clock value paired with monotonic deadline accounting.
	 * A default keeps this interface functional for existing test clocks.
	 */
	@NonNull
	default Instant instant() {
		return Instant.now();
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@FunctionalInterface
interface McpProtocolDeadlineCycle {
	void run(long nowNanos);
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
interface McpApplicationCancellation extends CancelationToken {
	boolean isActive();

	boolean isCancellationRequested();

	@NonNull
	Optional<@NonNull StreamTerminationReason> reason();

	@Override
	@NonNull
	default Boolean isCanceled() {
		return isCancellationRequested();
	}

	@Override
	@NonNull
	default Optional<@NonNull StreamTerminationReason> getCancelationReason() {
		return reason();
	}

	@Override
	@NonNull
	default Optional<@NonNull Throwable> getCancelationCause() {
		return Optional.empty();
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpApplicationCancellationState implements McpApplicationCancellation {
	@NonNull
	private final AtomicReference<@Nullable StreamTerminationReason> reason;
	@NonNull
	private final Object callbacksLock;
	@NonNull
	private final List<@NonNull CancelationCallbackRegistration> callbackRegistrations;
	private boolean callbacksReleased;

	McpApplicationCancellationState() {
		this.reason = new AtomicReference<>();
		this.callbacksLock = new Object();
		this.callbackRegistrations = new ArrayList<>();
		this.callbacksReleased = false;
	}

	@Override
	public boolean isActive() {
		synchronized (callbacksLock) {
			return !callbacksReleased && reason.get() == null;
		}
	}

	@Override
	public boolean isCancellationRequested() {
		return reason.get() != null;
	}

	@Override
	@NonNull
	public Optional<@NonNull StreamTerminationReason> reason() {
		return Optional.ofNullable(reason.get());
	}

	@Override
	@NonNull
	public CallbackRegistration onCancel(@NonNull Runnable callback) {
		CancelationCallbackRegistration registration = new CancelationCallbackRegistration(
				requireNonNull(callback));
		boolean runImmediately;
		boolean completed;
		synchronized (callbacksLock) {
			runImmediately = callbacksReleased && reason.get() != null;
			completed = callbacksReleased && reason.get() == null;
			if (!runImmediately && !completed)
				callbackRegistrations.add(registration);
		}
		if (runImmediately)
			registration.runIfOpen();
		else if (completed)
			registration.close();
		return registration;
	}

	boolean cancel(@NonNull StreamTerminationReason reason) {
		boolean fixed = fixReason(reason);
		// A stop reservation may fix the reason before dispatcher interruption so
		// arbitrary callbacks cannot delay signaling other tickets. The eventual
		// request cleanup still owns releasing those callbacks exactly once.
		if (fixed || isCancellationRequested())
			releaseCallbacks();
		return fixed;
	}

	boolean fixReason(@NonNull StreamTerminationReason reason) {
		StreamTerminationReason requiredReason = requireNonNull(reason);
		if (requiredReason == StreamTerminationReason.COMPLETED)
			throw new IllegalArgumentException(
					"Cancellation reason cannot be COMPLETED.");
		synchronized (callbacksLock) {
			if (callbacksReleased || this.reason.get() != null)
				return false;
			this.reason.set(requiredReason);
			return true;
		}
	}

	void complete() {
		List<CancelationCallbackRegistration> registrations;
		synchronized (callbacksLock) {
			if (reason.get() != null)
				throw new IllegalStateException(
						"A canceled invocation cannot complete normally.");
			if (callbacksReleased)
				return;
			callbacksReleased = true;
			registrations = List.copyOf(callbackRegistrations);
			callbackRegistrations.clear();
		}
		for (CancelationCallbackRegistration registration : registrations)
			registration.close();
	}

	void releaseCallbacks() {
		List<CancelationCallbackRegistration> registrations;
		synchronized (callbacksLock) {
			if (callbacksReleased)
				return;
			if (reason.get() == null)
				throw new IllegalStateException(
						"Cancellation callbacks require a fixed reason.");
			callbacksReleased = true;
			registrations = List.copyOf(callbackRegistrations);
			callbackRegistrations.clear();
		}
		for (CancelationCallbackRegistration registration : registrations)
			registration.runIfOpen();
	}

	/**
	 * Drops callback delivery after a bounded cancellation sidecar can no longer
	 * be admitted. The cancellation reason remains visible through the token,
	 * while closing registrations avoids retaining application objects during
	 * executor teardown.
	 */
	void discardCallbacks() {
		List<CancelationCallbackRegistration> registrations;
		synchronized (callbacksLock) {
			if (callbacksReleased)
				return;
			if (reason.get() == null)
				throw new IllegalStateException(
						"Cancellation callbacks require a fixed reason.");
			callbacksReleased = true;
			registrations = List.copyOf(callbackRegistrations);
			callbackRegistrations.clear();
		}
		for (CancelationCallbackRegistration registration : registrations)
			registration.close();
	}

	/**
	 * One independently removable callback registration.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	private final class CancelationCallbackRegistration implements CallbackRegistration {
		@NonNull
		private final AtomicReference<@Nullable Runnable> callback;

		private CancelationCallbackRegistration(@NonNull Runnable callback) {
			this.callback = new AtomicReference<>(requireNonNull(callback));
		}

		@Override
		public void close() {
			if (this.callback.getAndSet(null) == null)
				return;
			synchronized (callbacksLock) {
				callbackRegistrations.remove(this);
			}
		}

		private void runIfOpen() {
			Runnable callback = this.callback.getAndSet(null);
			if (callback == null)
				return;
			try {
				callback.run();
			} catch (Throwable ignored) {
				// Application callback failures cannot escape the cancellation path.
			}
		}
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpApplicationInvocation {
	private final @Nullable Request sokletRequest;
	private final @Nullable McpRequestContext publicRequestContext;
	private final McpJsonRpcMessage.@NonNull Request request;
	@NonNull
	private final McpProtocolProfile protocolProfile;
	@NonNull
	private final McpEffectiveAdmissionIdentity admissionIdentity;
	@NonNull
	private final Optional<@NonNull McpFrameworkRequestStateContinuation>
			frameworkRequestStateContinuation;
	@NonNull
	private final Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
			catalogAccessView;
	@NonNull
	private final McpApplicationCancellation cancellation;
	@NonNull
	private final McpApplicationNotificationWriter notificationWriter;
	@NonNull
	private final McpApplicationHandlerEntryGuard handlerEntryGuard;
	@NonNull
	private final BooleanSupplier pastDeadline;
	@NonNull
	private final AtomicReference<@Nullable String> selectedLocale;

	McpApplicationInvocation(@Nullable Request sokletRequest,
			@Nullable McpRequestContext publicRequestContext,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationCancellation cancellation,
			@NonNull McpApplicationNotificationWriter notificationWriter,
			@NonNull McpApplicationHandlerEntryGuard handlerEntryGuard) {
		this(sokletRequest, publicRequestContext, request, protocolProfile,
				admissionIdentity,
				Optional.empty(), Optional.empty(), cancellation, notificationWriter,
				handlerEntryGuard, () -> false, new AtomicReference<>());
	}

	McpApplicationInvocation(@Nullable Request sokletRequest,
			@Nullable McpRequestContext publicRequestContext,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
					frameworkRequestStateContinuation,
			@NonNull Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
					catalogAccessView,
			@NonNull McpApplicationCancellation cancellation,
			@NonNull McpApplicationNotificationWriter notificationWriter,
			@NonNull McpApplicationHandlerEntryGuard handlerEntryGuard,
			@NonNull BooleanSupplier pastDeadline,
			@NonNull AtomicReference<@Nullable String> selectedLocale) {
		this.sokletRequest = sokletRequest;
		this.publicRequestContext = publicRequestContext;
		this.request = requireNonNull(request);
		this.protocolProfile = requireNonNull(protocolProfile);
		this.admissionIdentity = requireNonNull(admissionIdentity);
		this.frameworkRequestStateContinuation = requireNonNull(
				frameworkRequestStateContinuation);
		this.catalogAccessView = requireNonNull(catalogAccessView);
		this.cancellation = requireNonNull(cancellation);
		this.notificationWriter = requireNonNull(notificationWriter);
		this.handlerEntryGuard = requireNonNull(handlerEntryGuard);
		this.pastDeadline = requireNonNull(pastDeadline);
		this.selectedLocale = requireNonNull(selectedLocale);
	}

	/** @return whether the request's absolute deadline has already passed */
	@NonNull
	BooleanSupplier pastDeadline() {
		return pastDeadline;
	}

	/**
	 * Invocation-scoped slot for the validated canonical selected language tag.
	 * The public layer writes it exactly once at localization-context creation;
	 * framework-protected sealing reads it to mint version-2 state.
	 */
	@NonNull
	AtomicReference<@Nullable String> selectedLocale() {
		return selectedLocale;
	}

	McpJsonRpcMessage.@NonNull Request request() {
		return request;
	}

	/** @return exact profile selected once by common bootstrap */
	@NonNull
	McpProtocolProfile protocolProfile() {
		return protocolProfile;
	}

	@NonNull
	Optional<@NonNull Request> sokletRequest() {
		return Optional.ofNullable(sokletRequest);
	}

	@NonNull
	Optional<@NonNull McpRequestContext> publicRequestContext() {
		return Optional.ofNullable(publicRequestContext);
	}

	@NonNull
	McpEffectiveAdmissionIdentity admissionIdentity() {
		return admissionIdentity;
	}

	@NonNull
	Optional<@NonNull McpFrameworkRequestStateContinuation>
	frameworkRequestStateContinuation() {
		return frameworkRequestStateContinuation;
	}

	@NonNull
	Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
			catalogAccessView() {
		return catalogAccessView;
	}

	boolean isCancellationRequested() {
		return cancellation.isCancellationRequested();
	}

	@NonNull
	Optional<@NonNull StreamTerminationReason> cancellationReason() {
		return cancellation.reason();
	}

	boolean isActive() {
		return cancellation.isActive();
	}

	boolean isNotificationDeliveryActive() {
		return notificationWriter.isActive();
	}

	@NonNull
	CancelationToken cancelationToken() {
		return cancellation;
	}

	boolean sendNotification(McpJsonRpcMessage.@NonNull Notification notification)
			throws InterruptedException {
		return notificationWriter.write(requireNonNull(notification));
	}

	void requireHandlerEntry() throws InterruptedException {
		handlerEntryGuard.requireEntry();
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationNotificationWriter {
	boolean write(McpJsonRpcMessage.@NonNull Notification notification)
			throws InterruptedException;

	default boolean isActive() {
		return true;
	}
}

/**
 * Commits entry into the public application handler at the request's current
 * cancellation and deadline boundary.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationHandlerEntryGuard {
	void requireEntry() throws InterruptedException;
}

/**
 * Prevents application dispatch from entering an interceptor after transport
 * ownership has already been canceled during registration.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationEntryGate {
	boolean allowsEntry();

	@NonNull
	static McpApplicationEntryGate alwaysInstance() {
		return () -> true;
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationResponse(int status, @NonNull String reason,
		@NonNull Optional<@NonNull McpJsonRpcMessage> message,
		@NonNull McpRequestOutcome outcome,
		@NonNull List<@NonNull Throwable> throwables, boolean transportFailure) {
	McpApplicationResponse(int status, @NonNull String reason,
			@NonNull Optional<@NonNull McpJsonRpcMessage> message,
			@NonNull McpRequestOutcome outcome,
			@NonNull List<@NonNull Throwable> throwables) {
		this(status, reason, message, outcome, throwables, false);
	}

	McpApplicationResponse {
		if (status < 100 || status > 599)
			throw new IllegalArgumentException("HTTP status must be between 100 and 599.");
		requireNonNull(reason);
		requireNonNull(message);
		message.ifPresent(McpProtocolSupport::requireServerOutboundMessage);
		requireNonNull(outcome);
		throwables = List.copyOf(requireNonNull(throwables));
	}

	/** An executor integration failure is not an application protocol outcome. */
	@NonNull
	McpApplicationResponse asTransportFailure() {
		return new McpApplicationResponse(status, reason, message, outcome, throwables, true);
	}

	@NonNull
	static McpApplicationResponse success(@NonNull McpJsonRpcId id,
			@NonNull McpWireResult result) {
		McpWireResult requiredResult = requireNonNull(result);
		McpRequestOutcome outcome = McpResultType.INPUT_REQUIRED.equals(
				requiredResult.resultType())
				? McpRequestOutcome.INPUT_REQUIRED : McpRequestOutcome.COMPLETE;
		return new McpApplicationResponse(200, "OK", Optional.of(
				new McpJsonRpcMessage.ResultResponse(requireNonNull(id), requiredResult,
						McpJsonObject.empty())), outcome, List.of());
	}

	/** Returns this response with framework-owned server identity on a result. */
	@NonNull
	McpApplicationResponse withServerInformation(
			@NonNull Optional<@NonNull McpImplementationMetadata>
					serverInformation) {
		requireNonNull(serverInformation);
		if (message.orElse(null)
				instanceof McpJsonRpcMessage.ResultResponse resultResponse) {
			McpJsonRpcMessage.ResultResponse identified =
					new McpJsonRpcMessage.ResultResponse(resultResponse.id(),
							McpWireResult.withServerInformation(
									resultResponse.result(), serverInformation),
							resultResponse.extensionFields());
			return new McpApplicationResponse(status, reason,
					Optional.of(identified), outcome, throwables, transportFailure);
		}
		return this;
	}

	/** Returns this response without an optional structured-content text mirror. */
	@NonNull
	Optional<@NonNull McpApplicationResponse> withoutCompatibilityMirror() {
		if (!(message.orElse(null)
				instanceof McpJsonRpcMessage.ResultResponse resultResponse))
			return Optional.empty();
		Optional<McpWireResult> fallback = resultResponse.result()
				.withoutCompatibilityMirror();
		if (fallback.isEmpty())
			return Optional.empty();
		McpJsonRpcMessage.ResultResponse unmirrored =
				new McpJsonRpcMessage.ResultResponse(resultResponse.id(),
						fallback.orElseThrow(), resultResponse.extensionFields());
		return Optional.of(new McpApplicationResponse(status, reason,
				Optional.of(unmirrored), outcome, throwables, transportFailure));
	}

	@NonNull
	static McpApplicationResponse internalError(@NonNull McpJsonRpcId id,
			int status, @NonNull String reason) {
		return error(id, status, reason, McpJsonRpcError.INTERNAL_ERROR,
				"Internal error", McpRequestOutcome.INTERNAL_ERROR, List.of());
	}

	@NonNull
	static McpApplicationResponse internalError(@NonNull McpJsonRpcId id,
			int status, @NonNull String reason, @NonNull Throwable throwable) {
		return error(id, status, reason, McpJsonRpcError.INTERNAL_ERROR,
				"Internal error", McpRequestOutcome.INTERNAL_ERROR,
				List.of(requireNonNull(throwable)));
	}

	@NonNull
	static McpApplicationResponse capacityRejected(@NonNull McpJsonRpcId id) {
		return error(id, 503, "Service Unavailable", McpJsonRpcError.INTERNAL_ERROR,
				"Internal error", McpRequestOutcome.REJECTED, List.of());
	}

	@NonNull
	static McpApplicationResponse capacityRejected(@NonNull McpJsonRpcId id,
			@NonNull Throwable throwable) {
		return error(id, 503, "Service Unavailable", McpJsonRpcError.INTERNAL_ERROR,
				"Internal error", McpRequestOutcome.REJECTED, List.of(requireNonNull(throwable)));
	}

	@NonNull
	static McpApplicationResponse queuedDeadline(@NonNull McpJsonRpcId id) {
		return error(id, 503, "Service Unavailable", McpJsonRpcError.INTERNAL_ERROR,
				"Internal error", McpRequestOutcome.DEADLINE_EXCEEDED, List.of());
	}

	@NonNull
	static McpApplicationResponse invalidParams(@NonNull McpJsonRpcId id) {
		return error(id, 400, "Bad Request", McpJsonRpcError.INVALID_PARAMS,
				"Invalid params", McpRequestOutcome.PROTOCOL_ERROR, List.of());
	}

	@NonNull
	static McpApplicationResponse applicationJsonRpcError(
			@NonNull McpJsonRpcId id, @NonNull McpJsonRpcError error) {
		return new McpApplicationResponse(400, "Bad Request", Optional.of(
				new McpJsonRpcMessage.ErrorResponse(Optional.of(requireNonNull(id)),
						requireNonNull(error), McpJsonObject.empty())),
				McpRequestOutcome.APPLICATION_ERROR, List.of());
	}

	@NonNull
	static McpApplicationResponse protocolJsonRpcError(
			@NonNull McpJsonRpcId id, @NonNull McpJsonRpcError error) {
		return new McpApplicationResponse(400, "Bad Request", Optional.of(
				new McpJsonRpcMessage.ErrorResponse(Optional.of(requireNonNull(id)),
						requireNonNull(error), McpJsonObject.empty())),
				McpRequestOutcome.PROTOCOL_ERROR, List.of());
	}

	@NonNull
	static McpApplicationResponse activeDeadline(@NonNull McpJsonRpcId id) {
		return error(id, 504, "Gateway Timeout", McpJsonRpcError.INTERNAL_ERROR,
				"Internal error", McpRequestOutcome.DEADLINE_EXCEEDED, List.of());
	}

	@NonNull
	private static McpApplicationResponse error(@NonNull McpJsonRpcId id,
			int status, @NonNull String reason, int code, @NonNull String message,
			@NonNull McpRequestOutcome outcome,
			@NonNull List<@NonNull Throwable> throwables) {
		McpJsonRpcError error = new McpJsonRpcError(code, message, Optional.empty());
		return new McpApplicationResponse(status, reason, Optional.of(
				new McpJsonRpcMessage.ErrorResponse(Optional.of(requireNonNull(id)), error,
						McpJsonObject.empty())), outcome, throwables);
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
interface McpApplicationResponseWriter {
	default void didFinishPhysicalWork() {}
	boolean write(@NonNull McpApplicationResponse response);

	default boolean isNotificationDeliveryActive() {
		return true;
	}

	default boolean writeNotification(McpJsonRpcMessage.@NonNull Notification notification)
			throws InterruptedException {
		return false;
	}
}

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationExecutionSnapshot(int configuredHandlerConcurrency,
		int configuredHandlerQueueCapacity, int activeHandlerSlots, int queuedRequests,
		int maximumObservedActiveHandlerSlots, int maximumObservedQueuedRequests,
		int activeIdentifiedRequestExchanges, int retainedExchanges,
		int retainedTransportLeases,
		long admittedRequests,
		long capacityRejections, long deadlineExpirations,
		long protocolDeadlineExpirations,
		long terminalResponses, long abandonedResponses, long responseCleanups,
		boolean accepting, boolean terminated) {
}

/** Internal control signal for bounded application-policy capacity. */
@NotThreadSafe
final class McpApplicationPolicyCapacityException extends Exception {
	private static final long serialVersionUID = 1L;

	McpApplicationPolicyCapacityException() {
		super(null, null, false, false);
	}
}

/** Internal control signal for a bounded application-policy deadline. */
@NotThreadSafe
final class McpApplicationPolicyDeadlineException extends Exception {
	private static final long serialVersionUID = 1L;
	private final boolean queued;

	McpApplicationPolicyDeadlineException(boolean queued) {
		super(null, null, false, false);
		this.queued = queued;
	}

	boolean queued() {
		return queued;
	}
}

/** Internal control signal for bounded policy work canceled before completion. */
@NotThreadSafe
final class McpApplicationPolicyCanceledException extends Exception {
	private static final long serialVersionUID = 1L;

	McpApplicationPolicyCanceledException() {
		super(null, null, false, false);
	}
}

/** Internal control signal for dispatcher-owned work canceled by stop. */
@NotThreadSafe
final class McpApplicationExecutionStoppedException extends Exception {
	private static final long serialVersionUID = 1L;

	McpApplicationExecutionStoppedException() {
		super(null, null, false, false);
	}
}

/**
 * Atomic ownership result for a cancellation racing an application response.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
record McpApplicationCancellationReservation(boolean registered, boolean won, @NonNull Runnable complete) {
	@Override public @NonNull String toString() { return "McpApplicationCancellationReservation{<redacted>}"; }
}

/**
 * One listener-generation's application execution state. Protocol parsing is
 * deliberately outside this type; handler admission returns immediately and
 * never consumes a protocol request-processing thread while application work
 * is queued or running.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpApplicationExecution {
	private static final int MAXIMUM_SESSION_OWNER_POLICY_CONCURRENCY = 4;
	private static final @NonNull AtomicLong CANCELLATION_CALLBACK_THREAD_SEQUENCE =
			new AtomicLong();

	@ThreadSafe
	private record TransportLease(@NonNull MicrohttpRequest transportRequest,
			@NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		private TransportLease {
			requireNonNull(transportRequest);
			requireNonNull(responseWriter);
			requireNonNull(terminalCleanup);
		}
	}

	private enum TerminalState {
		OPEN,
		RESPONSE_OFFERED,
		ABANDONED
	}

	private enum BoundedPolicyState {
		WAITING_TO_ENTER,
		ACTIVE,
		SUPPRESSED_BEFORE_ENTRY,
		EXPIRED_BEFORE_ENTRY
	}

	@NonNull
	private final McpApplicationExecutionConfiguration configuration;
	@NonNull
	private final McpApplicationClock clock;
	private final @Nullable McpProtocolDeadlineCycle protocolDeadlineCycle;
	@NonNull
	private final McpApplicationRequestInterceptor defaultRequestInterceptor;
	@NonNull
	private final McpApplicationExecutionObserver executionObserver;
	@NonNull
	private final ExecutorService handlerExecutor;
	@NonNull
	private final ExecutorService cancellationCallbackExecutor;
	@NonNull
	private final ExecutorService sessionOwnerPolicyExecutor;
	@NonNull
	private final McpLegacyHttpObservationDispatcher legacyHttpObservations;
	@NonNull
	private final McpLegacyHttpObservationDispatcher semanticRequestObservations;
	@NonNull
	private final McpApplicationHandlerDispatcher dispatcher;
	@NonNull
	private final McpApplicationHandlerDispatcher sessionOwnerPolicyDispatcher;
	@NonNull
	private final Object executionBoundaryLock;
	// Guarded by executionBoundaryLock. A cancellation election can precede
	// its sidecar submission on another thread, including during stop().
	private int pendingPolicyCancellationSubmissions;
	private boolean cancellationCallbackShutdownRequested;
	@NonNull
	private final Map<@NonNull MicrohttpRequest, @NonNull Exchange> requestsByIdentity;
	@NonNull
	private final ConcurrentHashMap<@NonNull Long, @NonNull Exchange> retainedExchanges;
	@NonNull
	private final AtomicLong exchangeSequence;
	@NonNull
	private final AtomicLong admittedRequests;
	@NonNull
	private final AtomicLong capacityRejections;
	@NonNull
	private final AtomicLong deadlineExpirations;
	@NonNull
	private final AtomicLong protocolDeadlineExpirations;
	@NonNull
	private final AtomicLong terminalResponses;
	@NonNull
	private final AtomicLong abandonedResponses;
	@NonNull
	private final AtomicLong responseCleanups;
	@NonNull
	private final AtomicBoolean started;
	@NonNull
	private final AtomicBoolean stopped;
	/**
	 * Direct protocol callers that may wait in the handler queue while holding
	 * their protocol worker. Subscription maintenance may hold up to another
	 * half of a protocol pool of at least four workers. These two waiting
	 * categories alone cannot exhaust that pool; other protocol work can still
	 * use the remaining workers.
	 */
	@NonNull
	private final Semaphore directPolicyQueuePermits;
	@NonNull
	private final AtomicBoolean quiescing;
	@NonNull
	private final AtomicReference<@Nullable StreamTerminationReason> stoppingReason;
	@NonNull
	private final Thread timerThread;
	private volatile @Nullable TimerWindow timerWindow;

	// One shared minimum per scan. All offsets are relative to the same
	// nanoTime sample so absolute deadlines can wrap through Long.MAX_VALUE.
	@ThreadSafe
	private static final class TimerWindow {
		private final long started;
		@NonNull
		private final AtomicLong delay;

		private TimerWindow(long started, long interval) {
			this.started = started;
			this.delay = new AtomicLong(interval);
		}

		private boolean advance(long offset) {
			long current = delay.get();
			while (offset < current) {
				if (delay.compareAndSet(current, offset))
					return true;
				current = delay.get();
			}
			return false;
		}

		private long remaining(long now) {
			return delay.get() - (now - started);
		}
	}

	// Called after insertion. Either the next scan sees this request or
	// we shorten its published window. Never move the wake time later.
	void requestDeadlineAdded(long deadlineNanos) {
		TimerWindow window = timerWindow;
		if (window == null)
			return;
		long offset = deadlineNanos - window.started;
		if (offset <= 0L) {
			// A newly added, extremely distant deadline can be more than
			// Long.MAX_VALUE nanoseconds past the start of the current scan.
			if (deadlineNanos - clock.nanoTime() > 0L)
				return;
			offset = 0L;
		}
		if (window.advance(offset))
			signalDeadlineTimer();
	}

	// Expired requests can stay physically owned after timeout. Process
	// those normally, but never schedule another immediate scan for them.
	void observeRequestDeadline(long now, long deadlineNanos) {
		TimerWindow window = timerWindow;
		long offset = deadlineNanos - now;
		if (window != null && window.started == now && offset > 0L)
			window.advance(offset);
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock) {
		this(configuration, clock, McpApplicationHandlerExecutorFactory.production());
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory) {
		this(configuration, clock, executorFactory, null);
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				McpApplicationRequestInterceptor.passThroughInstance(),
				McpApplicationExecutionObserver.disabledInstance());
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationExecutionObserver observer) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				McpApplicationRequestInterceptor.passThroughInstance(), observer);
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationExecutionObserver observer,
			long maximumLegacyGetObservationReservations) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				McpApplicationRequestInterceptor.passThroughInstance(), observer,
				maximumLegacyGetObservationReservations);
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationExecutionObserver observer,
			long maximumLegacyGetObservationReservations,
			long maximumSemanticSubscriptionObservationReservations) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				McpApplicationRequestInterceptor.passThroughInstance(), observer,
				maximumLegacyGetObservationReservations, maximumSemanticSubscriptionObservationReservations);
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationExecutionObserver observer,
			long maximumLegacyGetObservationReservations,
			long maximumSemanticSubscriptionObservationReservations,
			int protocolObservationHeadroom) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				McpApplicationRequestInterceptor.passThroughInstance(), observer,
				maximumLegacyGetObservationReservations, maximumSemanticSubscriptionObservationReservations,
				protocolObservationHeadroom);
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationRequestInterceptor requestInterceptor) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				requestInterceptor,
				McpApplicationExecutionObserver.disabledInstance());
	}

	McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationExecutionObserver observer) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle,
				requestInterceptor, observer, 0L);
	}

	private McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationExecutionObserver observer,
			long maximumLegacyGetObservationReservations) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle, requestInterceptor,
				observer, maximumLegacyGetObservationReservations, 0L);
	}

	private McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationExecutionObserver observer,
			long maximumLegacyGetObservationReservations,
			long maximumSemanticSubscriptionObservationReservations) {
		this(configuration, clock, executorFactory, protocolDeadlineCycle, requestInterceptor, observer,
				maximumLegacyGetObservationReservations, maximumSemanticSubscriptionObservationReservations, 0);
	}

	private McpApplicationExecution(
			@NonNull McpApplicationExecutionConfiguration configuration,
			@NonNull McpApplicationClock clock,
			@NonNull McpApplicationHandlerExecutorFactory executorFactory,
			@Nullable McpProtocolDeadlineCycle protocolDeadlineCycle,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationExecutionObserver observer,
			long maximumLegacyGetObservationReservations,
			long maximumSemanticSubscriptionObservationReservations,
			int protocolObservationHeadroom) {
		if (protocolObservationHeadroom < 0)
			throw new IllegalArgumentException("Protocol observation headroom must be nonnegative.");
		this.configuration = requireNonNull(configuration);
		// The headroom is the protocol worker count; pools under four never wait.
		this.directPolicyQueuePermits = new Semaphore(protocolObservationHeadroom / 4);
		this.clock = requireNonNull(clock);
		this.protocolDeadlineCycle = protocolDeadlineCycle;
		this.defaultRequestInterceptor = requireNonNull(requestInterceptor);
		this.executionObserver = requireNonNull(observer);
		this.handlerExecutor = requireNonNull(requireNonNull(executorFactory).create(
				configuration.handlerConcurrency()),
				"The application handler executor factory returned null.");
		ThreadFactory cancellationCallbackThreadFactory = runnable -> {
			Thread thread = HelperThreads.platform(requireNonNull(runnable),
					"soklet-mcp-cancellation-"
							+ CANCELLATION_CALLBACK_THREAD_SEQUENCE.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		};
		this.cancellationCallbackExecutor = new ThreadPoolExecutor(
				configuration.handlerConcurrency(),
				configuration.handlerConcurrency(),
				0L,
				TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(configuration.handlerConcurrency()),
				cancellationCallbackThreadFactory,
				new ThreadPoolExecutor.AbortPolicy());
		// Every running cancellation sidecar retains the dispatcher slot of the
		// callback it is canceling. Running submissions therefore cannot exceed
		// handlerConcurrency; the equally bounded queue provides lifecycle-race
		// headroom without creating an unbounded replacement-worker path.
		this.dispatcher = new McpApplicationHandlerDispatcher(
				configuration.handlerConcurrency(), configuration.handlerQueueCapacity(),
				handlerExecutor, observer, this::signalDrainIfQuiescing,
				sameInstance(executorFactory, McpApplicationHandlerExecutorFactory.production()));
		int sessionOwnerConcurrency = Math.min(MAXIMUM_SESSION_OWNER_POLICY_CONCURRENCY,
				configuration.handlerConcurrency());
		// Session authorization must remain available while every tool-handler slot
		// or cancellation sidecar is occupied. This hidden dispatcher retains its
		// own physical slots and never invokes the user's executor supplier twice.
		@Nullable ExecutorService ownerExecutor = null;
		@Nullable McpLegacyHttpObservationDispatcher createdHttpObservations = null;
		try {
			ownerExecutor = McpApplicationHandlerExecutorFactory.production().create(sessionOwnerConcurrency);
			this.sessionOwnerPolicyDispatcher = new McpApplicationHandlerDispatcher(
					sessionOwnerConcurrency, configuration.handlerQueueCapacity(), ownerExecutor,
					McpApplicationExecutionObserver.disabledInstance(), this::signalDrainIfQuiescing);
			this.sessionOwnerPolicyExecutor = ownerExecutor;
			this.legacyHttpObservations = createdHttpObservations = new McpLegacyHttpObservationDispatcher(
					sessionOwnerConcurrency, configuration.handlerQueueCapacity(),
					maximumLegacyGetObservationReservations, this::signalDrainIfQuiescing);
			// Protocol workers must still be able to observe a correlated handler
			// capacity rejection while active and queued handlers retain their pairs.
			int observationQueueCapacity = (int) Math.min(Integer.MAX_VALUE,
					(long) configuration.handlerQueueCapacity() + protocolObservationHeadroom);
			this.semanticRequestObservations = new McpLegacyHttpObservationDispatcher(
					configuration.handlerConcurrency(), observationQueueCapacity,
					maximumSemanticSubscriptionObservationReservations, this::signalDrainIfQuiescing,
					"soklet-mcp-observer-");
		} catch (RuntimeException | Error failure) {
			if (createdHttpObservations != null) createdHttpObservations.stop(true);
			shutdownFailedConstructionExecutor(ownerExecutor, failure);
			shutdownFailedConstructionExecutor(handlerExecutor, failure);
			shutdownFailedConstructionExecutor(cancellationCallbackExecutor, failure);
			throw failure;
		}
		this.executionBoundaryLock = new Object();
		this.requestsByIdentity = Collections.synchronizedMap(new IdentityHashMap<>());
		this.retainedExchanges = new ConcurrentHashMap<>();
		this.exchangeSequence = new AtomicLong();
		this.admittedRequests = new AtomicLong();
		this.capacityRejections = new AtomicLong();
		this.deadlineExpirations = new AtomicLong();
		this.protocolDeadlineExpirations = new AtomicLong();
		this.terminalResponses = new AtomicLong();
		this.abandonedResponses = new AtomicLong();
		this.responseCleanups = new AtomicLong();
		this.started = new AtomicBoolean();
		this.stopped = new AtomicBoolean();
		this.quiescing = new AtomicBoolean();
		this.stoppingReason = new AtomicReference<>();
		this.timerThread = HelperThreads.platform(this::runTimerLoop, "soklet-mcp-deadline");
		this.timerThread.setDaemon(true);
	}

	// Throwable identity is required to avoid illegal self-suppression.
	@SuppressWarnings("ReferenceEquality")
	private static void shutdownFailedConstructionExecutor(@Nullable ExecutorService executor,
			@NonNull Throwable failure) {
		if (executor == null) return;
		try { executor.shutdown(); }
		catch (Throwable cleanupFailure) {
			if (cleanupFailure != failure) {
				try { failure.addSuppressed(cleanupFailure); }
				catch (Throwable ignored) { /* Cleanup cannot replace the construction failure. */ }
			}
		}
	}

	void start() {
		if (stopped.get() || !started.compareAndSet(false, true))
			throw new IllegalStateException("Application execution has already been started.");
		timerThread.start();
	}

	void dispatch(@NonNull MicrohttpRequest transportRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationRequestHandler handler,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, null, request, protocolProfile,
				admissionIdentity,
				Optional.empty(), handler, null,
				this.defaultRequestInterceptor, McpApplicationEntryGate.alwaysInstance(),
				deadlineNanos, responseWriter,
				terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationRequestHandler handler,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, Optional.empty(), handler, null,
				this.defaultRequestInterceptor,
				McpApplicationEntryGate.alwaysInstance(), deadlineNanos,
				responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, Optional.empty(), handler, null, requestInterceptor,
				McpApplicationEntryGate.alwaysInstance(), deadlineNanos,
				responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, Optional.empty(), handler, null, requestInterceptor,
				requireNonNull(applicationEntryGate), deadlineNanos,
				responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
					frameworkRequestStateContinuation,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, frameworkRequestStateContinuation, handler, null,
				requestInterceptor, requireNonNull(applicationEntryGate),
				deadlineNanos, responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			@NonNull McpRequestContext publicRequestContext,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, Optional.empty(), handler,
				requireNonNull(publicRequestContext),
				requestInterceptor, McpApplicationEntryGate.alwaysInstance(),
				deadlineNanos, responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			@NonNull McpRequestContext publicRequestContext,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, Optional.empty(), handler,
				requireNonNull(publicRequestContext),
				requestInterceptor, requireNonNull(applicationEntryGate),
				deadlineNanos, responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			@NonNull McpRequestContext publicRequestContext,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
					frameworkRequestStateContinuation,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternal(transportRequest, requireNonNull(sokletRequest), request,
				protocolProfile,
				admissionIdentity, frameworkRequestStateContinuation, handler,
				requireNonNull(publicRequestContext), requestInterceptor,
				requireNonNull(applicationEntryGate), deadlineNanos,
				responseWriter, terminalCleanup);
	}

	void dispatchWithSokletRequest(@NonNull MicrohttpRequest transportRequest,
			@NonNull Request sokletRequest,
			@NonNull McpRequestContext publicRequestContext,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
					frameworkRequestStateContinuation,
			@NonNull Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
					catalogAccessView,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot,
			@NonNull McpApplicationRequestHandler handler,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternalWithCatalogAccess(transportRequest,
				requireNonNull(sokletRequest), request, protocolProfile,
				admissionIdentity, frameworkRequestStateContinuation,
				requireNonNull(catalogAccessView),
				requireNonNull(selectedLocaleSlot), handler,
				requireNonNull(publicRequestContext), requestInterceptor,
				requireNonNull(applicationEntryGate), deadlineNanos,
				responseWriter, terminalCleanup);
	}

	private void dispatchInternal(@NonNull MicrohttpRequest transportRequest,
			@Nullable Request sokletRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
					frameworkRequestStateContinuation,
			@NonNull McpApplicationRequestHandler handler,
			@Nullable McpRequestContext publicRequestContext,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		dispatchInternalWithCatalogAccess(transportRequest, sokletRequest, request,
				protocolProfile, admissionIdentity, frameworkRequestStateContinuation,
				Optional.empty(), new AtomicReference<>(), handler,
				publicRequestContext, requestInterceptor,
				applicationEntryGate, deadlineNanos, responseWriter, terminalCleanup);
	}

	private void dispatchInternalWithCatalogAccess(
			@NonNull MicrohttpRequest transportRequest,
			@Nullable Request sokletRequest,
			McpJsonRpcMessage.@NonNull Request request,
			@NonNull McpProtocolProfile protocolProfile,
			@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
					frameworkRequestStateContinuation,
			@NonNull Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
					catalogAccessView,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot,
			@NonNull McpApplicationRequestHandler handler,
			@Nullable McpRequestContext publicRequestContext,
			@NonNull McpApplicationRequestInterceptor requestInterceptor,
			@NonNull McpApplicationEntryGate applicationEntryGate,
			long deadlineNanos, @NonNull McpApplicationResponseWriter responseWriter,
			@NonNull Runnable terminalCleanup) {
		requireNonNull(transportRequest);
		requireNonNull(request);
		requireNonNull(protocolProfile);
		requireNonNull(admissionIdentity);
		requireNonNull(frameworkRequestStateContinuation);
		requireNonNull(catalogAccessView);
		requireNonNull(selectedLocaleSlot);
		requireNonNull(handler);
		requireNonNull(requestInterceptor);
		requireNonNull(applicationEntryGate);
		requireNonNull(responseWriter);
		requireNonNull(terminalCleanup);

		if (stopped.get() || quiescing.get()) {
			terminalCleanup.run();
			responseWriter.didFinishPhysicalWork();
			return;
		}

		long exchangeId = exchangeSequence.incrementAndGet();
		Exchange exchange = new Exchange(exchangeId, transportRequest, sokletRequest,
				request, protocolProfile,
				publicRequestContext, admissionIdentity,
				frameworkRequestStateContinuation, catalogAccessView,
				selectedLocaleSlot, handler,
				requestInterceptor,
				applicationEntryGate, deadlineNanos, responseWriter,
				terminalCleanup);

		McpApplicationHandlerDispatcher.Ticket ticket = dispatcher.newTicket(
				exchange::runHandler, exchange::submissionFailed, ignored -> {},
				exchange::handlerPhysicalExited);
		exchange.bindTicket(ticket);
		requestsByIdentity.put(transportRequest, exchange);
		retainedExchanges.put(exchangeId, exchange);
		requestDeadlineAdded(deadlineNanos);
		if (clock.nanoTime() - deadlineNanos >= 0L) {
			exchange.onDeadline();
			return;
		}

		McpApplicationHandlerDispatcher.Admission admission = dispatcher.admit(ticket);
		switch (admission) {
			case DISPATCHED, QUEUED -> {
				admittedRequests.incrementAndGet();
			}
			case REJECTED -> {
				capacityRejections.incrementAndGet();
				exchange.respond(exchange.profiledFrameworkError(
						McpProfileErrorKind.CONTROL,
						McpApplicationResponse.capacityRejected(request.id())));
			}
			case CLOSED -> exchange.releaseAfterClosure();
			case CANCELED -> exchange.cleanupRetainedExchange();
		}
	}

	void recordProtocolDeadlineExpiration() {
		protocolDeadlineExpirations.incrementAndGet();
		deadlineExpirations.incrementAndGet();
	}

	void recordStreamDeadlineExpiration() {
		deadlineExpirations.incrementAndGet();
	}

	/*
	 * Linearizes a bounded protocol-state mutation with this listener
	 * generation's stop boundary. Production reservations must not invoke user
	 * code or perform blocking work while the boundary is held.
	 */
	@NonNull
	<T extends @NonNull Object> Optional<@NonNull T> reserveProtocolOperationIfRunning(
			@NonNull Supplier<@NonNull T> reservation) {
		requireNonNull(reservation);
		synchronized (executionBoundaryLock) {
			if (stopped.get() || quiescing.get())
				return Optional.empty();
			return Optional.of(requireNonNull(reservation.get()));
		}
	}

	void cancel(@NonNull MicrohttpRequest request,
			@NonNull StreamTerminationReason reason,
			@Nullable Throwable cause) {
		reserveCancellation(request, reason, cause).run();
	}

	/**
	 * Fixes application cancellation ownership without invoking application
	 * callbacks or transport cleanup. The returned action completes those effects
	 * exactly once and may safely run after a caller releases its own lock.
	 */
	@NonNull
	Runnable reserveCancellation(@NonNull MicrohttpRequest request,
			@NonNull StreamTerminationReason reason,
			@Nullable Throwable cause) {
		Exchange exchange = requestsByIdentity.get(requireNonNull(request));
		return exchange == null ? () -> {}
				: exchange.reserveCancellation(reason, cause);
	}

	/** Distinguishes a lost terminal race from dispatch that has not registered yet. */
	@NonNull McpApplicationCancellationReservation tryReserveCancellation(
			@NonNull MicrohttpRequest request, @NonNull StreamTerminationReason reason) {
		Exchange exchange = requestsByIdentity.get(requireNonNull(request));
		if (exchange == null)
			return new McpApplicationCancellationReservation(false, false, () -> {});
		Optional<Runnable> action;
		synchronized (executionBoundaryLock) {
			action = stopped.get() ? Optional.empty() : exchange.tryReserveCancellation(reason);
		}
		return new McpApplicationCancellationReservation(true, action.isPresent(),
				action.orElseGet(() -> () -> {}));
	}

	void runTimerCycle() {
		runTimerCycle(clock.nanoTime());
	}

	private void runTimerCycle(long now) {
		if (protocolDeadlineCycle != null)
			protocolDeadlineCycle.run(now);
		for (Exchange exchange : retainedExchanges.values()) {
			try {
				observeRequestDeadline(now, exchange.deadlineNanos);
				exchange.onTimer(now);
			} catch (Throwable throwable) {
				exchange.cancel(StreamTerminationReason.INTERNAL_ERROR, throwable);
			}
		}
	}

	/**
	 * One cancellation lease for bounded policy work. Application cancellation
	 * callbacks run on a bounded sidecar, while the dispatcher ticket retains its
	 * physical slot until both the policy callback and callback delivery exit.
	 */
	@ThreadSafe
	final class BoundedPolicyCancellation implements McpApplicationCancellation {
		private final boolean applicationCallbacksAllowed;
		@NonNull
		private final McpApplicationCancellationState state;
		@NonNull
		private final CountDownLatch callbackChainReleased;
		@NonNull
		private final AtomicBoolean physicalWorkStarted;
		@NonNull
		private final CountDownLatch physicalExitObserved;
		@NonNull
		private final Object lock;
		private @Nullable BooleanSupplier cancellationTarget;
		private boolean cancellationDispatched;

		private BoundedPolicyCancellation(boolean applicationCallbacksAllowed) {
			this.applicationCallbacksAllowed = applicationCallbacksAllowed;
			this.state = new McpApplicationCancellationState();
			this.callbackChainReleased = new CountDownLatch(1);
			this.physicalWorkStarted = new AtomicBoolean();
			this.physicalExitObserved = new CountDownLatch(1);
			this.lock = new Object();
		}

		@Override
		public boolean isActive() {
			return this.state.isActive();
		}

		@Override
		public boolean isCancellationRequested() {
			return this.state.isCancellationRequested();
		}

		@Override
		@NonNull
		public Optional<@NonNull StreamTerminationReason> reason() {
			return this.state.reason();
		}

		@Override
		@NonNull
		public CallbackRegistration onCancel(@NonNull Runnable callback) {
			if (!applicationCallbacksAllowed)
				throw new IllegalStateException("Session-owner policy cancellation has no application callback surface.");
			return this.state.onCancel(requireNonNull(callback));
		}

		private void bindCancellationTarget(
				@NonNull BooleanSupplier cancellationTarget) {
			synchronized (this.lock) {
				if (this.cancellationTarget != null)
					throw new IllegalStateException(
							"Bounded policy cancellation is already bound.");
				this.cancellationTarget = requireNonNull(cancellationTarget);
			}
			dispatchCancellationIfReady();
		}

		void cancel(@NonNull StreamTerminationReason reason) {
			this.state.fixReason(requireNonNull(reason));
			dispatchCancellationIfReady();
		}

		void complete() {
			try {
				this.state.complete();
				this.callbackChainReleased.countDown();
			} catch (IllegalStateException ignored) {
				// A concurrent cancellation owns sidecar delivery and the gate.
				dispatchCancellationIfReady();
			}
		}

		boolean canceledPhysicalWorkOutstanding() {
			return this.state.isCancellationRequested()
					&& this.physicalWorkStarted.get()
					&& this.physicalExitObserved.getCount() != 0L;
		}

		private void completeWithoutInvocation() {
			try {
				this.state.complete();
			} catch (IllegalStateException ignored) {
				// Cancellation won the atomic state election before callback entry.
				this.state.discardCallbacks();
			} finally {
				this.callbackChainReleased.countDown();
			}
		}

		private void dispatchCancellationIfReady() {
			BooleanSupplier target;
			synchronized (executionBoundaryLock) {
				synchronized (this.lock) {
					if (this.cancellationDispatched
							|| !this.state.isCancellationRequested()
							|| this.cancellationTarget == null)
						return;
					this.cancellationDispatched = true;
					target = this.cancellationTarget;
				}
				pendingPolicyCancellationSubmissions++;
			}

			RejectedExecutionException dispatchFailure = null;
			try {
				boolean callbackCannotRun;
				try {
					// The reason is fixed before this action interrupts or suppresses entry.
					callbackCannotRun = requireNonNull(target).getAsBoolean();
				} catch (Throwable ignored) {
					// Preserve application callbacks when the internal ticket action fails.
					// Sidecar delivery opens the gate without guessing that callback entry
					// was impossible.
					callbackCannotRun = false;
				}

				if (callbackCannotRun || !applicationCallbacksAllowed) {
					this.state.discardCallbacks();
					this.callbackChainReleased.countDown();
					return;
				}

				try {
					cancellationCallbackExecutor.execute(() -> {
						try (McpApplicationExecutionObserver.LifecycleScope ignored = executionObserver.enterLifecycleExecution()) {
							this.state.releaseCallbacks();
						} catch (Throwable ignored) {
							// One application hook cannot strand the ticket's release gate.
						} finally {
							this.callbackChainReleased.countDown();
						}
					});
				} catch (RejectedExecutionException failure) {
					// A rejected task cannot deliver callbacks. Do not run application
					// code inline or retain the physical ticket behind a gate no worker
					// can open. Preserve cancellation and release unclaimed registrations.
					try { this.state.discardCallbacks(); }
					finally { this.callbackChainReleased.countDown(); }
					dispatchFailure = failure;
				}
			} finally {
				synchronized (executionBoundaryLock) {
					pendingPolicyCancellationSubmissions--;
					if (cancellationCallbackShutdownRequested
							&& pendingPolicyCancellationSubmissions == 0)
						cancellationCallbackExecutor.shutdown();
				}
			}
			if (dispatchFailure != null)
				reportCancellationDispatchFailure(dispatchFailure);
		}

		private void awaitCallbackChainRelease() {
			boolean interrupted = false;
			while (true) {
				try {
					this.callbackChainReleased.await();
					break;
				} catch (InterruptedException ignored) {
					interrupted = true;
				}
			}
			if (interrupted)
				Thread.currentThread().interrupt();
		}

		private void markPhysicalWorkStarted() {
			this.physicalWorkStarted.set(true);
		}

		private void markPhysicalExit() {
			this.physicalExitObserved.countDown();
		}
	}

	@NonNull
	BoundedPolicyCancellation newBoundedPolicyCancellation() {
		return new BoundedPolicyCancellation(true);
	}

	/** Fresh session ownership runs independently of handlers and their cancel hooks. */
	@NonNull
	<T extends @NonNull Object> T invokeBoundedSessionOwnerPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos) throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos,
				new BoundedPolicyCancellation(false), () -> {}, sessionOwnerPolicyDispatcher);
	}

	<T extends @NonNull Object> T invokeBoundedSessionOwnerPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull Runnable physicalExitObserver) throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos,
				new BoundedPolicyCancellation(false), physicalExitObserver, sessionOwnerPolicyDispatcher);
	}

	/** Transport termination policy shares the independent, physically bounded owner dispatcher. */
	<T extends @NonNull Object> T invokeBoundedSessionOwnerPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull BoundedPolicyCancellation cancellation,
			@NonNull Runnable physicalExitObserver) throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos, cancellation, physicalExitObserver, sessionOwnerPolicyDispatcher);
	}

	/**
	 * Runs a policy/localization projection on the same bounded application
	 * dispatcher used by handlers. The protocol worker waits only for this
	 * bounded callback so framework-owned catalogs can retain their exact
	 * transport rendering and header path.
	 */
	@NonNull
	<T extends @NonNull Object> T invokeBoundedPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos)
			throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos,
				newBoundedPolicyCancellation());
	}

	/**
	 * Runs bounded policy work with one cancellation lease that reserves the
	 * winning reason, interrupts or suppresses callback entry, and retains the
	 * dispatcher slot through cancellation-callback delivery.
	 */
	@NonNull
	<T extends @NonNull Object> T invokeBoundedPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull BoundedPolicyCancellation cancellation)
			throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos,
				cancellation, () -> {});
	}

	/**
	 * Runs bounded policy work and reports when its dispatcher slot physically
	 * exits, which can be later than a logical timeout when application code
	 * resists interruption.
	 */
	@NonNull
	<T extends @NonNull Object> T invokeBoundedPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull BoundedPolicyCancellation cancellation,
			@NonNull Runnable physicalExitObserver)
			throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos, cancellation, physicalExitObserver, dispatcher);
	}

	/**
	 * Direct protocol callers hold their protocol worker while this work waits
	 * or runs. A bounded number may wait in the handler queue; the rest need an
	 * immediately free slot. A queue permit is retained until this invocation
	 * returns, including while its callback runs; other protocol work does not
	 * receive reserved workers from this allowance.
	 */
	@NonNull
	<T extends @NonNull Object> T invokeBoundedPolicyIfAvailable(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull BoundedPolicyCancellation cancellation,
			@NonNull Runnable physicalExitObserver) throws Exception {
		boolean mayQueue = directPolicyQueuePermits.tryAcquire();
		try {
			return invokeBoundedPolicy(callback, deadlineNanos, cancellation,
					physicalExitObserver, dispatcher, mayQueue);
		} finally {
			if (mayQueue)
				directPolicyQueuePermits.release();
		}
	}

	@NonNull
	private <T extends @NonNull Object> T invokeBoundedPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull BoundedPolicyCancellation cancellation,
			@NonNull Runnable physicalExitObserver,
			@NonNull McpApplicationHandlerDispatcher policyDispatcher) throws Exception {
		return invokeBoundedPolicy(callback, deadlineNanos, cancellation,
				physicalExitObserver, policyDispatcher, true);
	}

	@NonNull
	private <T extends @NonNull Object> T invokeBoundedPolicy(
			@NonNull Callable<@NonNull T> callback, long deadlineNanos,
			@NonNull BoundedPolicyCancellation cancellation,
			@NonNull Runnable physicalExitObserver,
			@NonNull McpApplicationHandlerDispatcher policyDispatcher,
			boolean allowQueue) throws Exception {
		requireNonNull(callback);
		requireNonNull(cancellation);
		requireNonNull(physicalExitObserver);
		AtomicBoolean exitDelivered = new AtomicBoolean();
		Runnable physicalExit = () -> {
			if (exitDelivered.compareAndSet(false, true)) physicalExitObserver.run();
		};
		if (deadlineNanos - clock.nanoTime() <= 0L) {
			cancellation.completeWithoutInvocation();
			physicalExit.run();
			throw new McpApplicationPolicyDeadlineException(true);
		}
		AtomicReference<T> result = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		AtomicReference<BoundedPolicyState> state = new AtomicReference<>(
				BoundedPolicyState.WAITING_TO_ENTER);
		CountDownLatch completed = new CountDownLatch(1);
		AtomicReference<McpApplicationHandlerDispatcher.Ticket> ticketReference =
				new AtomicReference<>();
		McpApplicationHandlerDispatcher.Ticket ticket = policyDispatcher.newTicket(() -> {
			try {
				cancellation.markPhysicalWorkStarted();
				if (deadlineNanos - clock.nanoTime() <= 0L) {
					state.compareAndSet(BoundedPolicyState.WAITING_TO_ENTER,
							BoundedPolicyState.EXPIRED_BEFORE_ENTRY);
					failure.compareAndSet(null,
							new McpApplicationPolicyDeadlineException(false));
					return;
				}
				if (!state.compareAndSet(BoundedPolicyState.WAITING_TO_ENTER,
						BoundedPolicyState.ACTIVE))
					return;
				try (McpApplicationExecutionObserver.LifecycleScope ignored = executionObserver.enterLifecycleExecution()) {
					result.set(requireNonNull(callback.call(),
							"The bounded MCP policy callback returned null."));
				}
			} catch (Throwable throwable) {
				failure.compareAndSet(null, throwable);
			} finally {
				completed.countDown();
				cancellation.awaitCallbackChainRelease();
			}
		}, throwable -> {
			failure.compareAndSet(null, throwable);
			completed.countDown();
		}, throwable -> {
			try {
				failure.compareAndSet(null, throwable);
				cancellation.cancel(stoppingReason());
			} finally {
				completed.countDown();
			}
		}, () -> {
			cancellation.markPhysicalExit();
			physicalExit.run();
		});
		ticketReference.set(ticket);
		cancellation.bindCancellationTarget(() -> {
			McpApplicationHandlerDispatcher.Ticket boundTicket = requireNonNull(
					ticketReference.get(), "Bounded policy ticket is not bound.");
			boolean suppressed = state.compareAndSet(
					BoundedPolicyState.WAITING_TO_ENTER,
					BoundedPolicyState.SUPPRESSED_BEFORE_ENTRY);
			boolean canceledBeforeDispatch = policyDispatcher.cancelBeforeDispatch(
					boundTicket);
			if (!canceledBeforeDispatch)
				boundTicket.requestInterrupt();
			boolean callbackCannotRun = suppressed || canceledBeforeDispatch
					|| state.get() != BoundedPolicyState.ACTIVE;
			if (callbackCannotRun) {
				failure.compareAndSet(null,
						new McpApplicationPolicyCanceledException());
				completed.countDown();
			}
			return callbackCannotRun;
		});
		McpApplicationHandlerDispatcher.Admission admission;
		if (policyDispatcher == sessionOwnerPolicyDispatcher) {
			// The internal executor cannot inline application work. Admission under
			// this boundary prevents an empty graceful check from racing a new owner
			// ticket into an executor that is already being shut down.
			synchronized (executionBoundaryLock) {
				admission = stopped.get() || quiescing.get()
						? McpApplicationHandlerDispatcher.Admission.CLOSED : policyDispatcher.admit(ticket);
			}
		} else {
			admission = allowQueue ? policyDispatcher.admit(ticket)
					: policyDispatcher.admitIfAvailable(ticket);
		}
		if (admission == McpApplicationHandlerDispatcher.Admission.REJECTED
				|| admission == McpApplicationHandlerDispatcher.Admission.CLOSED) {
			cancellation.completeWithoutInvocation();
			physicalExit.run();
			throw new McpApplicationPolicyCapacityException();
		}
		if (admission == McpApplicationHandlerDispatcher.Admission.CANCELED) {
			cancellation.completeWithoutInvocation();
			physicalExit.run();
			Throwable canceledFailure = failure.get();
			if (canceledFailure instanceof Exception exception)
				throw exception;
			throw new McpApplicationPolicyCanceledException();
		}
		long remainingNanos = deadlineNanos - clock.nanoTime();
		boolean finished;
		try {
			finished = remainingNanos > 0L
					&& completed.await(remainingNanos, TimeUnit.NANOSECONDS);
		} catch (InterruptedException exception) {
			state.compareAndSet(BoundedPolicyState.WAITING_TO_ENTER,
					BoundedPolicyState.SUPPRESSED_BEFORE_ENTRY);
			cancellation.cancel(StreamTerminationReason.APPLICATION_CANCELED);
			throw exception;
		}
		if (!finished) {
			boolean canceledBeforeDispatch = policyDispatcher.cancelBeforeDispatch(ticket);
			state.compareAndSet(BoundedPolicyState.WAITING_TO_ENTER,
					BoundedPolicyState.SUPPRESSED_BEFORE_ENTRY);
			cancellation.cancel(StreamTerminationReason.RESPONSE_TIMEOUT);
			throw new McpApplicationPolicyDeadlineException(
					canceledBeforeDispatch);
		}
		// Completion of the latch is not itself proof that the callback finished
		// before the absolute boundary. A callback may cross the deadline and count
		// down before the waiting protocol worker is rescheduled. As with an ordinary
		// active handler response, the deadline wins when the completed result cannot
		// be accepted until the boundary has passed.
		if (deadlineNanos - clock.nanoTime() <= 0L) {
			cancellation.cancel(StreamTerminationReason.RESPONSE_TIMEOUT);
			throw new McpApplicationPolicyDeadlineException(false);
		}
		cancellation.complete();
		Throwable throwable = failure.get();
		if (throwable instanceof RejectedExecutionException
				&& ticket.state() == McpApplicationHandlerDispatcher.TicketState.REJECTED)
			throw new McpApplicationPolicyCapacityException();
		if (throwable instanceof Exception exception)
			throw exception;
		if (throwable instanceof Error error)
			throw error;
		if (throwable != null)
			throw new IllegalStateException(
					"The MCP policy callback failed.", throwable);
		return requireNonNull(result.get(),
				"The bounded MCP policy callback produced no result.");
	}

	/** Framework accounting only, without consulting application executor status. */
	int activeHandlerSlots() {
		return dispatcher.snapshot().activeSlots();
	}

	@NonNull
	McpApplicationExecutionSnapshot snapshot() {
		return snapshot(0);
	}

	@NonNull
	McpApplicationExecutionSnapshot snapshot(
			int activeIdentifiedRequestExchanges) {
		McpApplicationHandlerDispatcher.Snapshot dispatcherSnapshot = dispatcher.snapshot();
		return new McpApplicationExecutionSnapshot(
				dispatcherSnapshot.concurrency(),
				dispatcherSnapshot.queueCapacity(),
				dispatcherSnapshot.activeSlots(),
				dispatcherSnapshot.queueDepth(),
				dispatcherSnapshot.maximumObservedActiveSlots(),
				dispatcherSnapshot.maximumObservedQueueDepth(),
				activeIdentifiedRequestExchanges,
				retainedExchanges.size(),
				(int) retainedExchanges.values().stream()
						.filter(Exchange::hasTransportLease).count(),
				admittedRequests.get(),
				capacityRejections.get(),
				deadlineExpirations.get(),
				protocolDeadlineExpirations.get(),
				terminalResponses.get(),
				abandonedResponses.get(),
				responseCleanups.get(),
				dispatcherSnapshot.accepting(),
				isTerminated());
	}

	/** Internal physical accounting; these slots are not public handler executions. */
	McpApplicationHandlerDispatcher.@NonNull Snapshot sessionOwnerPolicySnapshot() {
		return sessionOwnerPolicyDispatcher.snapshot();
	}

	McpLegacyHttpObservationDispatcher.@Nullable Reservation reserveLegacyHttpObservation(boolean get) {
		return legacyHttpObservations.reserve(get);
	}

	boolean legacyHttpObservationAccepting() { return legacyHttpObservations.isAccepting(); }

	boolean legacyHttpObservationOutstanding() {
		return legacyHttpObservations.outstanding() != 0 || semanticRequestObservations.outstanding() != 0;
	}

	McpLegacyHttpObservationDispatcher.@Nullable Reservation reserveSemanticRequestObservation(boolean subscription) {
		return semanticRequestObservations.reserve(subscription);
	}

	void stop() {
		stop(StreamTerminationReason.SERVER_STOPPING);
	}

	void beginGracefulDrain() {
		synchronized (executionBoundaryLock) {
			if (stopped.get() || quiescing.get())
				return;
			stoppingReason.set(StreamTerminationReason.SERVER_STOPPING);
			quiescing.set(true);
		}
		dispatcher.beginGracefulDrain();
		sessionOwnerPolicyDispatcher.beginGracefulDrain();
		legacyHttpObservations.quiesce();
		semanticRequestObservations.quiesce();
		finishGracefulDrainIfComplete();
		signalDeadlineTimer();
	}

	void stop(@NonNull StreamTerminationReason reason) {
		requireNonNull(reason);
		synchronized (executionBoundaryLock) {
			if (stopped.get())
				return;
			stoppingReason.set(reason);
			stopped.set(true);
		}

		Runnable dispatcherCancellation =
				dispatcher.stopAcceptingAndReserveCancellation(
						new McpApplicationExecutionStoppedException());
		Runnable sessionOwnerCancellation = sessionOwnerPolicyDispatcher.stopAcceptingAndReserveCancellation(
				new McpApplicationExecutionStoppedException());
		List<Runnable> exchangeCancellations = new ArrayList<>();
		try {
			for (Exchange exchange : List.copyOf(retainedExchanges.values()))
				exchangeCancellations.add(
						exchange.reserveCancellation(reason, null));
		} finally {
			// Every Exchange reason is fixed before dispatcher interruption, but
			// application onCancel callbacks run only after dispatcher-owned policy
			// waiters have been woken and every active ticket has been interrupted.
			dispatcherCancellation.run();
			sessionOwnerCancellation.run();
		}
		for (Runnable exchangeCancellation : exchangeCancellations)
			exchangeCancellation.run();
		// All dispatched tickets have been signaled explicitly. Graceful executor
		// shutdown is essential here: shutdownNow may discard a dispatcher-owned
		// runnable promoted while its current worker is still returning, leaving
		// the logical handler slot charged forever.
		handlerExecutor.shutdown();
		sessionOwnerPolicyExecutor.shutdown();
		legacyHttpObservations.stop(true);
		semanticRequestObservations.stop(true);
		requestCancellationCallbackShutdown();
		LockSupport.unpark(timerThread);
	}

	private void requestCancellationCallbackShutdown() {
		synchronized (executionBoundaryLock) {
			cancellationCallbackShutdownRequested = true;
			if (pendingPolicyCancellationSubmissions == 0)
				cancellationCallbackExecutor.shutdown();
		}
	}

	private void reportCancellationDispatchFailure(@NonNull Throwable failure) {
		try { executionObserver.didFailCancellationDispatch(failure); }
		catch (Throwable ignored) { /* Diagnostics cannot replace completed cancellation effects. */ }
	}

	private void finishGracefulDrainIfComplete() {
		if (!quiescing.get() || stopped.get())
			return;
		McpApplicationHandlerDispatcher.Snapshot snapshot = dispatcher.snapshot();
		McpApplicationHandlerDispatcher.Snapshot ownerSnapshot = sessionOwnerPolicyDispatcher.snapshot();
		if (snapshot.activeSlots() != 0 || snapshot.queueDepth() != 0
				|| ownerSnapshot.activeSlots() != 0 || ownerSnapshot.queueDepth() != 0
				|| legacyHttpObservationOutstanding()
				|| !retainedExchanges.isEmpty() || !requestsByIdentity.isEmpty())
			return;
		synchronized (executionBoundaryLock) {
			if (!quiescing.get() || stopped.get())
				return;
			McpApplicationHandlerDispatcher.Snapshot confirmed = dispatcher.snapshot();
			McpApplicationHandlerDispatcher.Snapshot confirmedOwner = sessionOwnerPolicyDispatcher.snapshot();
			if (confirmed.activeSlots() != 0 || confirmed.queueDepth() != 0
					|| confirmedOwner.activeSlots() != 0 || confirmedOwner.queueDepth() != 0
					|| legacyHttpObservationOutstanding()
					|| !retainedExchanges.isEmpty() || !requestsByIdentity.isEmpty())
				return;
			stopped.set(true);
		}
		handlerExecutor.shutdown();
		sessionOwnerPolicyExecutor.shutdown();
		legacyHttpObservations.stop(false);
		semanticRequestObservations.stop(false);
		requestCancellationCallbackShutdown();
		LockSupport.unpark(timerThread);
	}

	boolean awaitTermination(@NonNull Duration timeout) throws InterruptedException {
		requireNonNull(timeout);
		if (timeout.isNegative())
			throw new IllegalArgumentException("Termination timeout must not be negative.");
		long timeoutNanos = timeout.toNanos();
		if (timeoutNanos == 0L)
			return isTerminated();
		long startedAt = System.nanoTime();

		if (timerThread.isAlive()) {
			long milliseconds = TimeUnit.NANOSECONDS.toMillis(timeoutNanos);
			int nanoseconds = (int) (timeoutNanos
					- TimeUnit.MILLISECONDS.toNanos(milliseconds));
			timerThread.join(milliseconds, nanoseconds);
		}

		long elapsed = System.nanoTime() - startedAt;
		long remaining = Math.max(0L, timeoutNanos - Math.max(0L, elapsed));
		if (!handlerExecutor.isTerminated() && remaining > 0L)
			handlerExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
		elapsed = System.nanoTime() - startedAt;
		remaining = Math.max(0L, timeoutNanos - Math.max(0L, elapsed));
		if (!sessionOwnerPolicyExecutor.isTerminated() && remaining > 0L)
			sessionOwnerPolicyExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
		elapsed = System.nanoTime() - startedAt;
		remaining = Math.max(0L, timeoutNanos - Math.max(0L, elapsed));
		if (!cancellationCallbackExecutor.isTerminated() && remaining > 0L)
			cancellationCallbackExecutor.awaitTermination(
					remaining, TimeUnit.NANOSECONDS);
		elapsed = System.nanoTime() - startedAt;
		remaining = Math.max(0L, timeoutNanos - Math.max(0L, elapsed));
		if (!legacyHttpObservations.isTerminated() && remaining > 0L)
			legacyHttpObservations.awaitTermination(Duration.ofNanos(remaining));
		elapsed = System.nanoTime() - startedAt;
		remaining = Math.max(0L, timeoutNanos - Math.max(0L, elapsed));
		if (!semanticRequestObservations.isTerminated() && remaining > 0L)
			semanticRequestObservations.awaitTermination(Duration.ofNanos(remaining));
		return isTerminated();
	}

	boolean isTerminated() {
		McpApplicationHandlerDispatcher.Snapshot dispatcherSnapshot =
				dispatcher.snapshot();
		McpApplicationHandlerDispatcher.Snapshot ownerSnapshot = sessionOwnerPolicyDispatcher.snapshot();
		return stopped.get() && !timerThread.isAlive() && handlerExecutor.isTerminated()
				&& sessionOwnerPolicyExecutor.isTerminated()
				&& legacyHttpObservations.isTerminated() && semanticRequestObservations.isTerminated()
				&& cancellationCallbackExecutor.isTerminated()
				&& dispatcherSnapshot.activeSlots() == 0
				&& dispatcherSnapshot.queueDepth() == 0
				&& ownerSnapshot.activeSlots() == 0 && ownerSnapshot.queueDepth() == 0
				&& retainedExchanges.isEmpty()
				&& requestsByIdentity.isEmpty();
	}

	private void runTimerLoop() {
		// Only the system clock advances in step with parkNanos. Injected
		// clocks may be stationary or advanced explicitly between cycles.
		if (!sameInstance(clock, McpApplicationClock.SYSTEM)) {
			runPeriodicTimerLoop();
			return;
		}
		runScheduledTimerLoop();
	}

	private void runPeriodicTimerLoop() {
		while (!stopped.get()) {
			try {
				runTimerCycle();
			} catch (Throwable ignored) {
				// One cycle failure must not permanently disable request deadlines.
			}
			finishGracefulDrainIfComplete();

			if (!stopped.get())
				LockSupport.parkNanos(configuration.timerResolution().toNanos());
		}
	}

	private void runScheduledTimerLoop() {
		long interval = configuration.timerResolution().toNanos();
		while (!stopped.get()) {
			long sleep = interval;
			try {
				// Publish before either collection is scanned. An admission
				// racing with the scan may shorten the same window.
				TimerWindow window = new TimerWindow(clock.nanoTime(), interval);
				timerWindow = window;
				try {
					runTimerCycle(window.started);
				} finally {
					finishGracefulDrainIfComplete();
				}
				sleep = window.remaining(clock.nanoTime());
			} catch (Throwable ignored) {
				// One cycle failure must not permanently disable request deadlines.
			}
			if (!stopped.get() && sleep > 0L)
				LockSupport.parkNanos(sleep);
		}
	}

	// A freed execution slot is relevant to graceful drain. The periodic
	// maintenance tick remains responsible for stream and legacy work.
	private void signalDrainIfQuiescing() {
		if (quiescing.get())
			signalDeadlineTimer();
	}

	void signalDeadlineTimer() {
		LockSupport.unpark(timerThread);
	}

	@NonNull
	StreamTerminationReason stoppingReason() {
		return requireNonNull(stoppingReason.get(),
				"A stopped application execution must have a stopping reason.");
	}

	@ThreadSafe
	private final class Exchange {
		private final long exchangeId;
		private final @Nullable Request sokletRequest;
		private final @Nullable McpRequestContext publicRequestContext;
		private final McpJsonRpcMessage.@NonNull Request request;
		@NonNull
		private final McpProtocolProfile protocolProfile;
		@NonNull
		private final McpEffectiveAdmissionIdentity admissionIdentity;
		@NonNull
		private final Optional<@NonNull McpFrameworkRequestStateContinuation>
				frameworkRequestStateContinuation;
		@NonNull
		private final Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
				catalogAccessView;
		@NonNull
		private final AtomicReference<@Nullable String> selectedLocaleSlot;
		@NonNull
		private final McpApplicationRequestHandler handler;
		@NonNull
		private final McpApplicationRequestInterceptor requestInterceptor;
		@NonNull
		private final McpApplicationEntryGate applicationEntryGate;
		private final long deadlineNanos;
		@NonNull
		private final AtomicReference<@Nullable TransportLease> transportLease;
		@NonNull
		private final Object terminalLock;
		@NonNull
		private final McpApplicationCancellationState cancellation;
		@NonNull
		private final AtomicBoolean handlerRunning;
		@NonNull
		private final AtomicBoolean handlerFinished;
		private final @NonNull AtomicBoolean physicalWorkFinished;
		private final @NonNull Runnable physicalExitObserver;
		private final @NonNull CountDownLatch cancellationCallbacksFinished = new CountDownLatch(1);
		private final @NonNull CountDownLatch cancellationEffectsReady = new CountDownLatch(1);
		private volatile boolean cancellationCallbacksOutstanding;
		private @Nullable RejectedExecutionException cancellationDispatchFailure;
		@NonNull
		private TerminalState terminalState;
		private boolean handlerEntryCommitted;
		private boolean publicHandlerEntryCommitted;
		private McpApplicationHandlerDispatcher.@Nullable Ticket ticket;

		private Exchange(long exchangeId, @NonNull MicrohttpRequest transportRequest,
				@Nullable Request sokletRequest,
				McpJsonRpcMessage.@NonNull Request request,
				@NonNull McpProtocolProfile protocolProfile,
				@Nullable McpRequestContext publicRequestContext,
				@NonNull McpEffectiveAdmissionIdentity admissionIdentity,
				@NonNull Optional<@NonNull McpFrameworkRequestStateContinuation>
						frameworkRequestStateContinuation,
				@NonNull Optional<McpServerRuntimeBridge.@NonNull CatalogAccessSession>
						catalogAccessView,
				@NonNull AtomicReference<@Nullable String> selectedLocaleSlot,
				@NonNull McpApplicationRequestHandler handler,
				@NonNull McpApplicationRequestInterceptor requestInterceptor,
				@NonNull McpApplicationEntryGate applicationEntryGate,
				long deadlineNanos,
				@NonNull McpApplicationResponseWriter responseWriter,
				@NonNull Runnable terminalCleanup) {
			this.exchangeId = exchangeId;
			this.sokletRequest = sokletRequest;
			this.publicRequestContext = publicRequestContext;
			this.request = requireNonNull(request);
			this.protocolProfile = requireNonNull(protocolProfile);
			this.admissionIdentity = admissionIdentity;
			this.frameworkRequestStateContinuation = requireNonNull(
					frameworkRequestStateContinuation);
			this.catalogAccessView = requireNonNull(catalogAccessView);
			this.selectedLocaleSlot = requireNonNull(selectedLocaleSlot);
			this.handler = handler;
			this.requestInterceptor = requireNonNull(requestInterceptor);
			this.applicationEntryGate = requireNonNull(applicationEntryGate);
			this.deadlineNanos = deadlineNanos;
			this.transportLease = new AtomicReference<>(new TransportLease(
					transportRequest, responseWriter, terminalCleanup));
			this.terminalLock = new Object();
			this.cancellation = new McpApplicationCancellationState();
			this.handlerRunning = new AtomicBoolean();
			this.handlerFinished = new AtomicBoolean();
			this.physicalWorkFinished = new AtomicBoolean();
			this.physicalExitObserver = responseWriter::didFinishPhysicalWork;
			this.terminalState = TerminalState.OPEN;
			this.handlerEntryCommitted = false;
			this.publicHandlerEntryCommitted = false;
		}

		private void bindTicket(
				McpApplicationHandlerDispatcher.@NonNull Ticket ticket) {
			this.ticket = requireNonNull(ticket);
		}

		private void runHandler() {
			if (!handlerRunning.compareAndSet(false, true))
				throw new IllegalStateException("An MCP exchange cannot run twice.");

			try {
				if (clock.nanoTime() - deadlineNanos >= 0L) {
					onDeadline(false);
					return;
				}
				if (!beginApplicationInvocation())
					return;

				McpApplicationInvocation invocation = new McpApplicationInvocation(
						sokletRequest, publicRequestContext, request, protocolProfile,
						admissionIdentity, frameworkRequestStateContinuation,
						catalogAccessView,
						cancellation,
						new McpApplicationNotificationWriter() {
							@Override
							public boolean write(McpJsonRpcMessage.@NonNull Notification notification)
									throws InterruptedException {
								return Exchange.this.writeNotification(notification);
							}

							@Override
							public boolean isActive() {
								TransportLease lease = transportLease.get();
								return lease != null && lease.responseWriter()
										.isNotificationDeliveryActive();
								}
						}, this::requirePublicHandlerEntry,
						() -> clock.nanoTime() - deadlineNanos >= 0,
						selectedLocaleSlot);
				AtomicBoolean handlerInvoked = new AtomicBoolean();
				AtomicBoolean interceptorActive = new AtomicBoolean(true);
				Thread interceptorThread = Thread.currentThread();
				McpApplicationDispatchOutcome result;
				try {
					result = this.requestInterceptor.intercept(invocation, () -> {
						if (!interceptorActive.get())
							throw new IllegalStateException(
									"An MCP interceptor continuation cannot be invoked after interception returns.");
						if (!sameInstance(Thread.currentThread(), interceptorThread))
							throw new IllegalStateException(
									"An MCP interceptor continuation must be invoked on the interceptor thread.");
						if (!handlerInvoked.compareAndSet(false, true))
							throw new IllegalStateException(
									"An MCP interceptor continuation may be invoked only once.");
						if (!commitDownstreamInvocation())
							throw new InterruptedException(
									"The MCP request was canceled before handler invocation.");
						return handler.handle(invocation);
					});
				} finally {
					interceptorActive.set(false);
				}
				if (result == null)
					throw new IllegalStateException(
							"An MCP application interceptor or handler returned null.");
				if (!cancellation.isCancellationRequested())
					respond(switch (result) {
						case McpApplicationDispatchOutcome.Completed completed ->
								McpApplicationResponse.success(request.id(),
										renderApplicationResult(completed.getValue()));
						case McpApplicationDispatchOutcome.InvalidInput ignored ->
								profiledFrameworkError(McpProfileErrorKind.OPERATION,
										McpApplicationResponse.invalidParams(request.id()));
						case McpApplicationDispatchOutcome.ApplicationError error ->
								McpApplicationResponse.applicationJsonRpcError(
										request.id(), error.getError());
						case McpApplicationDispatchOutcome.ProtocolError error ->
								profiledFrameworkError(McpProfileErrorKind.OPERATION,
										McpApplicationResponse.protocolJsonRpcError(
												request.id(), error.getError()));
					});
			} catch (McpRequestStateUnavailableException exception) {
				if (!cancellation.isCancellationRequested())
					respond(profiledFrameworkError(McpProfileErrorKind.CONTROL,
							McpApplicationResponse.internalError(
									request.id(), 503, "Service Unavailable")));
			} catch (McpLocalizationContextUnavailableException exception) {
				// Context-creation failure uses the fixed internal error with an
				// EMPTY throwable list: the underlying provider throwable is
				// untrusted localization data and was already discarded.
				if (!cancellation.isCancellationRequested())
					respond(profiledFrameworkError(McpProfileErrorKind.CONTROL,
							McpApplicationResponse.internalError(
									request.id(), 500, "Internal Server Error")));
			} catch (InterruptedException exception) {
				Thread.currentThread().interrupt();
				if (!cancellation.isCancellationRequested())
					respond(profiledFrameworkError(McpProfileErrorKind.CONTROL,
							McpApplicationResponse.internalError(request.id(), 500,
									"Internal Server Error", exception)));
			} catch (Throwable throwable) {
				if (!cancellation.isCancellationRequested())
					respond(profiledFrameworkError(McpProfileErrorKind.CONTROL,
							McpApplicationResponse.internalError(request.id(), 500,
									"Internal Server Error", throwable)));
			} finally {
				awaitCancellationCallbacks();
				handlerRunning.set(false);
			}
		}

		private void handlerPhysicalExited() {
			// The dispatcher also owns any outstanding interrupt delivery.
			// Keep exchange/session physical evidence until that tail has exited.
			handlerFinished.set(true);
			// Cancel-before-dispatch reports physical exit during the terminal election.
			// That election's completion releases response ownership after its locks,
			// before cleanup can enter a transport RequestControl's ownership lock.
			if (!Thread.holdsLock(terminalLock))
				cleanupRetainedExchange();
		}

		@NonNull
		private McpWireResult renderApplicationResult(
				@NonNull McpWireResult canonicalResult) {
			Optional<McpProfileApplicationResultKind> kind = switch (request.method()) {
				case "tools/call" -> Optional.of(McpProfileApplicationResultKind.TOOL);
				case "prompts/get" -> Optional.of(McpProfileApplicationResultKind.PROMPT);
				case "resources/read" -> Optional.of(
						McpProfileApplicationResultKind.RESOURCE_READ);
				case "resources/list" -> Optional.of(
						McpProfileApplicationResultKind.RESOURCE_LIST);
				case "skills/list" -> Optional.of(McpProfileApplicationResultKind.SKILL_LIST);
				case "skills/get" -> Optional.of(McpProfileApplicationResultKind.SKILL_GET);
				case "completion/complete" -> Optional.of(
						McpProfileApplicationResultKind.COMPLETION);
				default -> Optional.empty();
			};
			if (kind.isEmpty())
				return requireNonNull(canonicalResult);
			return requireNonNull(protocolProfile.renderApplicationResult(
					kind.orElseThrow(),
					requireNonNull(canonicalResult)));
		}

		private boolean beginApplicationInvocation() {
			if (!applicationEntryGate.allowsEntry())
				return false;

			boolean shutdown;
			synchronized (executionBoundaryLock) {
				shutdown = stopped.get();
				if (!shutdown) {
					synchronized (terminalLock) {
						if (terminalState != TerminalState.OPEN
								|| cancellation.isCancellationRequested())
							return false;
					}
				}
			}

			if (shutdown)
				cancel(stoppingReason(), null);
			return !shutdown;
		}

		private boolean commitDownstreamInvocation() {
			if (clock.nanoTime() - deadlineNanos >= 0L) {
				onDeadline(false);
				return false;
			}

			boolean shutdown;
			synchronized (executionBoundaryLock) {
				shutdown = stopped.get();
				if (!shutdown) {
					synchronized (terminalLock) {
						if (terminalState != TerminalState.OPEN
								|| cancellation.isCancellationRequested())
							return false;
						if (handlerEntryCommitted)
							throw new IllegalStateException(
									"An MCP handler entry cannot be committed twice.");
						handlerEntryCommitted = true;
					}
				}
			}

			if (shutdown)
				cancel(stoppingReason(), null);
			return !shutdown;
		}

		private void requirePublicHandlerEntry() throws InterruptedException {
			if (clock.nanoTime() - deadlineNanos >= 0L) {
				onDeadline(false);
				throw new InterruptedException(
						"The MCP request deadline expired before public handler entry.");
			}

			boolean shutdown;
			synchronized (executionBoundaryLock) {
				shutdown = stopped.get();
				if (!shutdown) {
					synchronized (terminalLock) {
						if (terminalState != TerminalState.OPEN
								|| cancellation.isCancellationRequested())
							throw new InterruptedException(
									"The MCP request was canceled before public handler entry.");
						if (!handlerEntryCommitted)
							throw new IllegalStateException(
									"Public MCP handler entry requires a committed downstream invocation.");
						if (publicHandlerEntryCommitted)
							throw new IllegalStateException(
									"Public MCP handler entry cannot be committed twice.");
						publicHandlerEntryCommitted = true;
					}
				}
			}

			if (shutdown) {
				cancel(stoppingReason(), null);
				throw new InterruptedException(
						"The MCP server stopped before public handler entry.");
			}
		}

		private void submissionFailed(@NonNull Throwable throwable) {
			try {
				if (!cancellation.isCancellationRequested()) {
					if (throwable instanceof RejectedExecutionException
							&& ticket().state() == McpApplicationHandlerDispatcher.TicketState.REJECTED) {
						capacityRejections.incrementAndGet();
						respond(profiledFrameworkError(McpProfileErrorKind.CONTROL,
								McpApplicationResponse.capacityRejected(request.id(), throwable)));
					} else
						respond(profiledFrameworkError(McpProfileErrorKind.CONTROL,
								McpApplicationResponse.internalError(request.id(), 500,
										"Internal Server Error", throwable).asTransportFailure()));
				}
			} finally {
				// The dispatcher has already changed the ticket to REJECTED and
				// released its slot. Cancellation may also have detached the lease.
				cleanupRetainedExchange();
			}
		}

		@NonNull
		private McpApplicationResponse profiledFrameworkError(
				@NonNull McpProfileErrorKind kind,
				@NonNull McpApplicationResponse canonicalResponse) {
			McpJsonRpcMessage.ErrorResponse canonicalErrorResponse =
					(McpJsonRpcMessage.ErrorResponse) requireNonNull(canonicalResponse)
							.message().orElseThrow();
			McpJsonRpcError renderedError = requireNonNull(this.protocolProfile
					.renderFrameworkError(requireNonNull(kind),
							canonicalErrorResponse.error()));
			return new McpApplicationResponse(canonicalResponse.status(),
					canonicalResponse.reason(), Optional.of(
							new McpJsonRpcMessage.ErrorResponse(
									canonicalErrorResponse.id(), renderedError,
									canonicalErrorResponse.extensionFields())),
					canonicalResponse.outcome(), canonicalResponse.throwables(), canonicalResponse.transportFailure());
		}

		private boolean respond(@NonNull McpApplicationResponse response) {
			TransportLease lease;
			boolean shutdown;
			boolean deadlineExpired;
			synchronized (executionBoundaryLock) {
				shutdown = stopped.get();
				if (!shutdown) {
					deadlineExpired = clock.nanoTime() - deadlineNanos >= 0L;
					if (!deadlineExpired) {
						synchronized (terminalLock) {
							if (terminalState != TerminalState.OPEN
									|| cancellation.isCancellationRequested())
								return false;
							lease = requireNonNull(transportLease.get(),
									"An open exchange must retain its transport lease.");
							terminalState = TerminalState.RESPONSE_OFFERED;
							cancellation.complete();
						}
					} else {
						lease = null;
					}
				} else {
					deadlineExpired = false;
					lease = null;
				}
			}
			if (shutdown) {
				cancel(stoppingReason(), null);
				return false;
			}
			if (deadlineExpired) {
				onDeadline(false);
				return false;
			}

			boolean accepted = false;
			try {
				accepted = requireNonNull(lease).responseWriter().write(response);
			} catch (Throwable ignored) {
				// The terminal reservation still wins when the transport callback fails.
			} finally {
				if (accepted)
					terminalResponses.incrementAndGet();
				else
					abandonedResponses.incrementAndGet();
				releaseResponseOwnership();
			}
			return accepted;
		}

		private boolean writeNotification(
				McpJsonRpcMessage.@NonNull Notification notification)
				throws InterruptedException {
			requireNonNull(notification);
			TransportLease lease;
			boolean shutdown;
			boolean deadlineExpired;
			synchronized (executionBoundaryLock) {
				shutdown = stopped.get();
				if (!shutdown) {
					deadlineExpired = clock.nanoTime() - deadlineNanos >= 0L;
					if (!deadlineExpired) {
						synchronized (terminalLock) {
							if (terminalState != TerminalState.OPEN
									|| cancellation.isCancellationRequested())
								return false;
							lease = requireNonNull(transportLease.get(),
									"An open exchange must retain its transport lease.");
						}
					} else {
						lease = null;
					}
				} else {
					deadlineExpired = false;
					lease = null;
				}
			}
			if (shutdown) {
				cancel(stoppingReason(), null);
				return false;
			}
			if (deadlineExpired) {
				onDeadline(false);
				return false;
			}

			return requireNonNull(lease).responseWriter()
					.writeNotification(notification);
		}

		private void cancel(@NonNull StreamTerminationReason reason,
				@Nullable Throwable ignored) {
			reserveCancellation(reason, ignored).run();
		}

		@NonNull
		private Runnable reserveCancellation(
				@NonNull StreamTerminationReason reason,
				@Nullable Throwable ignored) {
			return tryReserveCancellation(reason).orElseGet(() -> () -> {});
		}

		private @NonNull Optional<@NonNull Runnable> tryReserveCancellation(
				@NonNull StreamTerminationReason reason) {
			boolean cancelBeforeDispatch;
			McpApplicationExecutionObserver.MetricDeferral metricDeferral =
					dispatcher.beginObserverDeferral();
			try {
				synchronized (executionBoundaryLock) {
					synchronized (terminalLock) {
						if (terminalState != TerminalState.OPEN)
							return Optional.empty();
						// Fix the reason and reserve callback retention before the handler
						// can leave or stop can shut down the sidecar executor.
						boolean releaseCallbacks = cancellation.fixReason(requireNonNull(reason));
						terminalState = TerminalState.ABANDONED;
						cancelBeforeDispatch = dispatcher.cancelBeforeDispatch(ticket());
						if (releaseCallbacks) {
							// Stop may already have canceled queued tickets. They cannot
							// register callbacks and must not consume a running sidecar.
							McpApplicationHandlerDispatcher.TicketState ticketState = ticket().state();
							reserveCancellationCallbacks(cancelBeforeDispatch
									|| ticketState == McpApplicationHandlerDispatcher.TicketState.CANCELED
									|| ticketState == McpApplicationHandlerDispatcher.TicketState.REJECTED);
						}
					}
				}
			} finally {
				metricDeferral.close();
			}

			AtomicBoolean completionClaimed = new AtomicBoolean();
			return Optional.of(() -> {
				if (!completionClaimed.compareAndSet(false, true))
					return;
				try {
					if (!cancelBeforeDispatch) ticket().requestInterrupt();
					abandonedResponses.incrementAndGet();
					releaseResponseOwnership();
				} finally {
					cancellationEffectsReady.countDown();
					reportCancellationDispatchFailure();
				}
			});
		}

		// Called under terminalLock, at the cancellation election. A running
		// handler retains its dispatcher slot until this sidecar physically exits.
		private void reserveCancellationCallbacks(boolean handlerCannotRun) {
			if (handlerCannotRun) {
				cancellation.discardCallbacks();
				return;
			}
			cancellationCallbacksOutstanding = true;
			try {
				cancellationCallbackExecutor.execute(() -> {
					awaitCancellationLatch(cancellationEffectsReady);
					try (McpApplicationExecutionObserver.LifecycleScope ignored = executionObserver.enterLifecycleExecution()) {
						cancellation.releaseCallbacks();
					}
					finally { cancellationCallbacksFinished.countDown(); }
				});
			} catch (RejectedExecutionException failure) {
				try { cancellation.discardCallbacks(); }
				finally { cancellationCallbacksFinished.countDown(); }
				cancellationDispatchFailure = failure;
			}
		}

		private void awaitCancellationCallbacks() {
			synchronized (terminalLock) {
				// Cancellation publishes its reason before submitting the sidecar.
				// Join that election before deciding no callback work was reserved.
				if (!cancellationCallbacksOutstanding) return;
			}
			awaitCancellationLatch(cancellationCallbacksFinished);
		}

		private void reportCancellationDispatchFailure() {
			RejectedExecutionException failure;
			synchronized (terminalLock) {
				failure = cancellationDispatchFailure;
				cancellationDispatchFailure = null;
			}
			if (failure != null)
				McpApplicationExecution.this.reportCancellationDispatchFailure(failure);
		}

		private void awaitCancellationLatch(@NonNull CountDownLatch latch) {
			boolean interrupted = false;
			while (true) {
				try { latch.await(); break; }
				catch (InterruptedException ignored) { interrupted = true; }
			}
			if (interrupted) Thread.currentThread().interrupt();
		}

		private void onTimer(long now) {
			if (now - deadlineNanos >= 0L)
				onDeadline();
		}

		private void onDeadline() {
			onDeadline(true);
		}

		private void onDeadline(boolean requestInterrupt) {
			boolean canceledBeforeDispatch;
			boolean releaseCancellationCallbacks = false;
			McpApplicationResponse response;
			TransportLease lease;
			boolean shutdown;
			McpApplicationExecutionObserver.MetricDeferral metricDeferral =
					dispatcher.beginObserverDeferral();
			try {
				synchronized (executionBoundaryLock) {
					shutdown = stopped.get();
					if (!shutdown) {
						synchronized (terminalLock) {
							if (terminalState != TerminalState.OPEN)
								return;
							releaseCancellationCallbacks = cancellation.fixReason(
									StreamTerminationReason.RESPONSE_TIMEOUT);
							canceledBeforeDispatch = dispatcher.cancelBeforeDispatch(ticket());
							if (releaseCancellationCallbacks)
								reserveCancellationCallbacks(canceledBeforeDispatch);
							lease = requireNonNull(transportLease.get(),
									"An open exchange must retain its transport lease.");
							terminalState = TerminalState.RESPONSE_OFFERED;
							response = profiledFrameworkError(
									McpProfileErrorKind.CONTROL,
									canceledBeforeDispatch
											? McpApplicationResponse.queuedDeadline(
													request.id())
											: McpApplicationResponse.activeDeadline(
													request.id()));
						}
					} else {
						canceledBeforeDispatch = false;
						response = null;
						lease = null;
					}
				}
			} finally {
				metricDeferral.close();
			}
			if (shutdown) {
				cancel(stoppingReason(), null);
				return;
			}

			deadlineExpirations.incrementAndGet();
			if (!canceledBeforeDispatch && requestInterrupt)
				ticket().requestInterrupt();
			boolean accepted = false;
			try {
				accepted = requireNonNull(lease).responseWriter().write(
						requireNonNull(response));
			} catch (Throwable ignored) {
				// A deadline still owns the terminal outcome when its write fails.
			} finally {
				if (accepted)
					terminalResponses.incrementAndGet();
				else
					abandonedResponses.incrementAndGet();
				try { releaseResponseOwnership(); }
				finally {
					cancellationEffectsReady.countDown();
					reportCancellationDispatchFailure();
				}
			}
		}

		private void releaseAfterClosure() {
			boolean releaseCancellationCallbacks = false;
			synchronized (terminalLock) {
				if (terminalState == TerminalState.OPEN) {
					releaseCancellationCallbacks = cancellation.fixReason(
							stoppingReason());
					terminalState = TerminalState.ABANDONED;
					abandonedResponses.incrementAndGet();
				}
			}
			if (releaseCancellationCallbacks)
				cancellation.discardCallbacks();
			releaseResponseOwnership();
		}

		private void releaseResponseOwnership() {
			TransportLease lease = transportLease.getAndSet(null);
			if (lease == null)
				return;

			requestsByIdentity.remove(lease.transportRequest(), this);
			responseCleanups.incrementAndGet();
			try {
				try {
					lease.terminalCleanup().run();
				} catch (Throwable ignored) {
					// Cleanup failures must not retain the exchange indefinitely.
				}
			} finally {
				cleanupRetainedExchange();
			}
		}

		private void cleanupRetainedExchange() {
			McpApplicationHandlerDispatcher.TicketState ticketState = ticket().state();
			boolean handlerCannotRun = ticketState ==
					McpApplicationHandlerDispatcher.TicketState.CANCELED
					|| ticketState == McpApplicationHandlerDispatcher.TicketState.REJECTED;
			if (handlerFinished.get() || handlerCannotRun)
				finishPhysicalWork();
			if (transportLease.get() == null && (handlerFinished.get() || handlerCannotRun)) {
				retainedExchanges.remove(exchangeId, this);
				if (quiescing.get())
					signalDeadlineTimer();
			}
		}

		private void finishPhysicalWork() {
			if (physicalWorkFinished.compareAndSet(false, true)) {
				try {
					physicalExitObserver.run();
				} catch (Throwable ignored) {
					// A cleanup observer cannot retain the execution or prevent its barrier.
				}
			}
		}

		private boolean hasTransportLease() {
			return transportLease.get() != null;
		}

		private McpApplicationHandlerDispatcher.@NonNull Ticket ticket() {
			return requireNonNull(ticket, "Application handler ticket has not been bound.");
		}
	}
}
