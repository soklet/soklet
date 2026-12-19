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

import com.soklet.internal.mcp.protocol.McpCursorLimit;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * A dedicated MCP server managed by a core {@link Soklet} instance.
 * <p>
 * MCP always binds its own listener. It is never mounted inside Soklet's
 * ordinary {@link HttpServer} or {@link SseServer}.
 * Server diagnostics are safe to invoke concurrently. Lifecycle is owned by
 * the {@link Soklet} configured with this server.
 * <p>
 * The built-in transport defaults to a protocol pool of 32 workers with a 128-entry
 * queue. Admission, request/tool rate limiting, CORS, request-start observation and
 * request-state opening share this pool. Request-handler concurrency and executor
 * settings govern application dispatch. Configure the protocol budget with
 * {@link Builder#protocolExecutorConcurrency(Integer)} and
 * {@link Builder#protocolExecutorQueueCapacity(Integer)}. Keep shared-pool
 * callbacks bounded. Direct catalog work, initial session GET admission,
 * initial resource/subscription authorization and modern initial catalog
 * baselines hold their protocol worker while waiting for an application slot.
 * A quarter of the protocol pool, rounded down, bounds concurrent direct
 * invocations permitted to queue. Permission remains held until the bounded
 * invocation returns, including while running; it does not reserve a queue
 * entry. Other direct invocations need a free slot and an empty handler queue
 * or return HTTP 503. Active policy callbacks and other blocking protocol work
 * can still exhaust the pool; no protocol workers are reserved for control
 * requests.
 * Request-finish observation and its log events use a separate
 * bounded dispatcher on daemon platform threads; their physical execution remains
 * part of shutdown accounting. Full observation capacity omits the paired
 * observations with a rate-limited diagnostic while requests continue normally.
 *
 * <p>
 * This is a closed, framework-owned implementation domain; applications configure the server rather than switch over or implement its subtypes.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface McpServer permits DefaultMcpServer {
	/**
	 * Returns the immutable endpoint registry.
	 *
	 * @return endpoint registry
	 */
	@NonNull
	McpEndpointRegistry getEndpointRegistry();

	/**
	 * Returns the effective caller-aware tool and prompt catalog access policy.
	 * When omitted during construction this is
	 * {@link McpCatalogAccessPolicy#allowAllInstance()}.
	 *
	 * @return catalog access policy
	 */
	@NonNull
	McpCatalogAccessPolicy getCatalogAccessPolicy();

	/**
	 * Returns the effective independent Skills access and discovery policy.
	 * When omitted during construction this is
	 * {@link McpSkillAccessPolicy#allowAllInstance()}.
	 *
	 * @return Skills access and discovery policy
	 */
	@NonNull
	McpSkillAccessPolicy getSkillAccessPolicy();

	/**
	 * Returns the optional application-owned selector for explicit Skills groups.
	 * A declared group with multiple variants requires a selector; standalone
	 * registrations do not use it.
	 *
	 * @return the selector, or the empty optional when none was configured
	 */
	@NonNull
	Optional<@NonNull McpSkillVariantSelector> getSkillVariantSelector();

	/**
	 * Returns the effective subscription authorizer. When omitted during
	 * construction this is {@link McpSubscriptionAuthorizer#denyAllInstance()}.
	 * Subscription-capable servers nevertheless require an explicitly selected
	 * authorizer so enabling a subscription mechanism cannot silently inherit the
	 * default.
	 *
	 * @return subscription authorizer
	 */
	@NonNull
	McpSubscriptionAuthorizer getSubscriptionAuthorizer();

	/**
	 * Returns the effective admission controller. When omitted during
	 * construction this is {@link McpAdmissionController#acceptAllInstance()}
	 * and Soklet emits a startup configuration diagnostic.
	 *
	 * @return admission controller
	 */
	@NonNull
	McpAdmissionController getAdmissionController();

	/**
	 * Returns the server-level application-handler interceptor. When omitted
	 * during construction this is {@link McpHandlerInterceptor#passThroughInstance()}.
	 *
	 * @return handler interceptor
	 */
	@NonNull
	McpHandlerInterceptor getHandlerInterceptor();

	/**
	 * Returns the server-level complete tool-result sanitizer. When omitted during
	 * construction this is
	 * {@link McpToolResultSanitizer#nonSanitizingInstance()}.
	 *
	 * @return tool-result sanitizer
	 */
	@NonNull
	McpToolResultSanitizer getToolResultSanitizer();

	/**
	 * Returns the optional application-owned task manager.
	 * <p>
	 * A configured manager enables the MCP Tasks extension only on endpoints
	 * whose {@link McpEndpoint#getTaskProtocolVersions()} includes the selected
	 * {@link McpProtocolVersion#V2026_07_28} revision. Other endpoints do not
	 * inherit Tasks. Soklet neither starts nor closes the manager and does not
	 * own its worker runtime.
	 *
	 * @return configured task manager, or the empty optional when none is configured
	 */
	@NonNull
	Optional<@NonNull McpTaskManager> getTaskManager();

	/**
	 * Returns the optional server-wide session ownership and bounds. Only
	 * endpoints explicitly selecting MCP {@code 2025-06-18} or
	 * {@code 2025-11-25} session revisions use this configuration; Soklet's
	 * {@code 2026-07-28} implementation does not use it.
	 *
	 * @return session configuration, or the empty optional when sessions are disabled
	 */
	@NonNull
	Optional<@NonNull McpSessionConfig> getSessionConfig();

	/**
	 * Returns the optional limiter applied once to every admitted request or
	 * notification.
	 *
	 * @return request limiter, or the empty optional when request-wide limiting
	 * is disabled
	 */
	@NonNull
	Optional<@NonNull McpRateLimiter> getRequestRateLimiter();

	/**
	 * Returns the server-level fallback tool limiter.
	 * <p>
	 * Endpoint and tool overrides replace it according to the documented
	 * resolution order. A tool with no resolved limiter has no tool rate quota.
	 *
	 * @return configured fallback limiter, or the empty optional when absent
	 */
	@NonNull
	Optional<@NonNull McpRateLimiter> getToolRateLimiter();

	/**
	 * Returns the immutable registry used to resolve named limiter overrides.
	 *
	 * @return rate-limiter registry
	 */
	@NonNull
	McpRateLimiterRegistry getRateLimiterRegistry();

	/**
	 * Returns the Origin authorizer. When omitted during construction this is
	 * {@link CorsAuthorizer#rejectAllInstance()}.
	 * Soklet may invoke the authorizer concurrently for independent requests;
	 * custom implementations must therefore be thread-safe.
	 *
	 * @return CORS authorizer
	 */
	@NonNull
	CorsAuthorizer getCorsAuthorizer();

	/**
	 * Returns the maximum UTF-8 encoded size of an incoming or outgoing
	 * application cursor. The value is in the range {@code 1..174762}; the
	 * upper bound keeps every individually in-bound cursor representable after
	 * worst-case JSON escaping.
	 *
	 * @return cursor-size limit in bytes
	 */
	@NonNull Integer getMaximumCursorSizeInBytes();

	/**
	 * Returns this server's request-state protection keyring manager.
	 * <p>
	 * The manager never exposes configured key material. Mutation methods reject
	 * calls unless this server was built with a production keyring.
	 *
	 * @return server-owned protection keyring manager
	 */
	@NonNull
	McpProtectionKeyringManager getProtectionKeyringManager();

	/**
	 * Returns this server's trace-correlation key manager.
	 * <p>
	 * The manager reports disabled state when no trace-correlation key was
	 * supplied during construction.
	 *
	 * @return server-owned trace-correlation key manager
	 */
	@NonNull
	McpTraceCorrelationKeyManager getTraceCorrelationKeyManager();

	/**
	 * Returns this server's localization catalog invalidator.
	 * <p>
	 * The handle reports disabled state when no localizer was supplied.
	 * Catalog-change signaling is local to this server instance; distributed
	 * applications invoke it on every applicable instance after atomically
	 * installing a new immutable translation snapshot.
	 *
	 * @return this server's localization catalog invalidator
	 */
	@NonNull
	McpLocalizationCatalogInvalidator getLocalizationCatalogInvalidator();

	/**
	 * Returns this server's subscription reconciliation control plane.
	 * <p>
	 * The handle is server-owned and remains valid across listener generations.
	 *
	 * @return subscription reconciler
	 */
	@NonNull
	McpSubscriptionReconciler getSubscriptionReconciler();

	/**
	 * Captures immutable point-in-time server diagnostics.
	 *
	 * @return diagnostics snapshot
	 */
	@NonNull
	McpServerDiagnostics getDiagnostics();

	/**
	 * Vends a server builder for the given port. Port {@code 0} requests an
	 * operating-system-assigned port.
	 * <p>
	 * By default, {@link McpEndpointRegistry#fromClasspathIntrospection()}
	 * discovers generated endpoints when {@link Builder#build()} is invoked, and
	 * {@link McpAdmissionController#acceptAllInstance()} admits every request and
	 * notification anonymously. Applications can replace either default through
	 * the corresponding builder method.
	 *
	 * @param port port in the range 0 through 65535
	 * @return server builder
	 * @throws NullPointerException if {@code port} is null
	 * @throws IllegalArgumentException if {@code port} is outside the supported
	 *                                  range
	 */
	@NonNull
	static Builder withPort(@NonNull Integer port) {
		return new Builder(requirePort(requireNonNull(port)));
	}

	/**
	 * Single-threaded builder for Soklet's built-in MCP server.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	final class Builder {
		@NonNull
		private static final String DEFAULT_HOST = "127.0.0.1";
		private static final int DEFAULT_MAXIMUM_SUBSCRIPTIONS_PER_PARTITION = 32;
		private static final int DEFAULT_REQUEST_HANDLER_CONCURRENCY = 32;
		private static final int DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY = 128;
		private static final int DEFAULT_PROTOCOL_EXECUTOR_CONCURRENCY = 32;
		private static final int DEFAULT_PROTOCOL_EXECUTOR_QUEUE_CAPACITY = 128;
		private static final int DEFAULT_STREAM_QUEUE_CAPACITY = 128;
		private static final int DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES =
				10 * 1_024 * 1_024;
		private static final int MAXIMUM_SUPPORTED_REQUEST_SIZE_IN_BYTES =
				16 * 1_024 * 1_024;
		private static final int DEFAULT_MAXIMUM_HEADER_COUNT = 100;
		private static final int DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES = 64 * 1_024;
		private static final int DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES = 8_192;
		private static final int DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES = 64 * 1_024;
		private static final int DEFAULT_CONCURRENT_CONNECTION_LIMIT = 8_192;
		@NonNull
		private static final Duration DEFAULT_KEEP_ALIVE_INTERVAL =
				Duration.ofSeconds(15);
		@NonNull
		private static final Duration DEFAULT_MAXIMUM_SUBSCRIPTION_DURATION =
				Duration.ofHours(24);
		@NonNull
		private static final Duration DEFAULT_SUBSCRIPTION_CATALOG_PROJECTION_TIMEOUT =
				Duration.ofSeconds(5);
		@NonNull
		private static final Duration DEFAULT_SUBSCRIPTION_AUTHORIZATION_TIMEOUT =
				Duration.ofSeconds(5);
		@NonNull
		private static final Duration DEFAULT_MAXIMUM_SUBSCRIPTION_AUTHORIZATION_DURATION =
				Duration.ofMinutes(1);
		@NonNull
		private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(60);
		@NonNull
		private static final Duration DEFAULT_REQUEST_HEADER_TIMEOUT =
				Duration.ofSeconds(60);
		@NonNull
		private static final Duration DEFAULT_REQUEST_BODY_TIMEOUT =
				Duration.ofSeconds(60);
		private static final @NonNull Duration DEFAULT_WRITE_TIMEOUT =
				Duration.ofSeconds(30);
		private int port;
		private int maximumCursorSizeInBytes;
		private int maximumSubscriptionsPerPartition;
		private int requestHandlerConcurrency;
		private int requestHandlerQueueCapacity;
		private int protocolExecutorConcurrency;
		private int protocolExecutorQueueCapacity;
		private int streamQueueCapacity;
		private int maximumRequestSizeInBytes;
		private int maximumHeaderCount;
		private int maximumHeadersSizeInBytes;
		private int maximumRequestTargetLengthInBytes;
		private int requestReadBufferSizeInBytes;
		private int concurrentConnectionLimit;
		@NonNull
		private String host;
		@NonNull
		private Duration keepAliveInterval;
		@NonNull
		private Duration maximumSubscriptionDuration;
		@NonNull
		private Duration subscriptionCatalogProjectionTimeout;
		@NonNull
		private Duration subscriptionAuthorizationTimeout;
		@NonNull
		private Duration maximumSubscriptionAuthorizationDuration;
		@NonNull
		private Duration requestTimeout;
		@NonNull
		private Duration requestHeaderTimeout;
		@NonNull
		private Duration requestBodyTimeout;
		@NonNull
		private Duration writeTimeout;
		@Nullable
		private Supplier<@NonNull ExecutorService> requestHandlerExecutorServiceSupplier;
		@Nullable
		private McpEndpointRegistry endpointRegistry;
		@NonNull
		private McpAdmissionController admissionController;
		private boolean admissionControllerExplicitlyConfigured;
		@NonNull
		private McpCatalogAccessPolicy catalogAccessPolicy;
		private boolean catalogAccessPolicyExplicitlyConfigured;
		@NonNull
		private McpSkillAccessPolicy skillAccessPolicy;
		private boolean skillAccessPolicyExplicitlyConfigured;
		@Nullable
		private McpSkillVariantSelector skillVariantSelector;
		@NonNull
		private McpSubscriptionAuthorizer subscriptionAuthorizer;
		private boolean subscriptionAuthorizerExplicitlyConfigured;
		@NonNull
		private McpHandlerInterceptor handlerInterceptor;
		@NonNull
		private McpToolResultSanitizer toolResultSanitizer;
		@Nullable
		private McpTaskManager taskManager;
		@Nullable
		private McpSessionConfig sessionConfig;
		@Nullable
		private CorsAuthorizer corsAuthorizer;
		@Nullable
		private McpRateLimiter requestRateLimiter;
		@Nullable
		private McpRateLimiter toolRateLimiter;
		@NonNull
		private McpRateLimiterRegistry rateLimiterRegistry;
		@NonNull
		private McpAbsentOriginPolicy absentOriginPolicy;
		@NonNull
		private McpUnknownMirroredHeaderPolicy unknownMirroredHeaderPolicy;
		private boolean logRawValidatedTraceIds;
		private boolean unknownMirroredHeaderNameDiagnostics;
		@Nullable
		private McpProtectionConfig protectionConfig;
		@Nullable
		private McpTraceCorrelationKey traceCorrelationKey;
		@Nullable
		private McpLocalizer localizer;
		@NonNull
		private Set<@NonNull String> allowedHosts;
		@Nullable
		private SimulatorMcpBuildRegistrar simulatorBuildRegistrar;

		private Builder(int port) {
			this.port = port;
			this.admissionController =
					McpAdmissionController.acceptAllInstance();
			this.admissionControllerExplicitlyConfigured = false;
			this.catalogAccessPolicy =
					McpCatalogAccessPolicy.allowAllInstance();
			this.catalogAccessPolicyExplicitlyConfigured = false;
			this.skillAccessPolicy = McpSkillAccessPolicy.allowAllInstance();
			this.skillAccessPolicyExplicitlyConfigured = false;
			this.skillVariantSelector = null;
			this.subscriptionAuthorizer =
					McpSubscriptionAuthorizer.denyAllInstance();
			this.subscriptionAuthorizerExplicitlyConfigured = false;
			this.maximumCursorSizeInBytes =
					McpCursorLimit.DEFAULT_MAXIMUM_SIZE_IN_BYTES;
			this.maximumSubscriptionsPerPartition =
					DEFAULT_MAXIMUM_SUBSCRIPTIONS_PER_PARTITION;
			this.requestHandlerConcurrency = DEFAULT_REQUEST_HANDLER_CONCURRENCY;
			this.requestHandlerQueueCapacity =
					DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY;
			this.protocolExecutorConcurrency = DEFAULT_PROTOCOL_EXECUTOR_CONCURRENCY;
			this.protocolExecutorQueueCapacity = DEFAULT_PROTOCOL_EXECUTOR_QUEUE_CAPACITY;
			this.streamQueueCapacity = DEFAULT_STREAM_QUEUE_CAPACITY;
			this.maximumRequestSizeInBytes =
					DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES;
			this.maximumHeaderCount = DEFAULT_MAXIMUM_HEADER_COUNT;
			this.maximumHeadersSizeInBytes =
					DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES;
			this.maximumRequestTargetLengthInBytes =
					DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES;
			this.requestReadBufferSizeInBytes =
					DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES;
			this.concurrentConnectionLimit =
					DEFAULT_CONCURRENT_CONNECTION_LIMIT;
			this.host = DEFAULT_HOST;
			this.keepAliveInterval = DEFAULT_KEEP_ALIVE_INTERVAL;
			this.maximumSubscriptionDuration =
					DEFAULT_MAXIMUM_SUBSCRIPTION_DURATION;
			this.subscriptionCatalogProjectionTimeout =
					DEFAULT_SUBSCRIPTION_CATALOG_PROJECTION_TIMEOUT;
			this.subscriptionAuthorizationTimeout =
					DEFAULT_SUBSCRIPTION_AUTHORIZATION_TIMEOUT;
			this.maximumSubscriptionAuthorizationDuration =
					DEFAULT_MAXIMUM_SUBSCRIPTION_AUTHORIZATION_DURATION;
			this.requestTimeout = DEFAULT_REQUEST_TIMEOUT;
			this.requestHeaderTimeout = DEFAULT_REQUEST_HEADER_TIMEOUT;
			this.requestBodyTimeout = DEFAULT_REQUEST_BODY_TIMEOUT;
			this.writeTimeout = DEFAULT_WRITE_TIMEOUT;
			this.absentOriginPolicy = McpAbsentOriginPolicy.ALLOW;
			this.unknownMirroredHeaderPolicy =
					McpUnknownMirroredHeaderPolicy.IGNORE;
			this.logRawValidatedTraceIds = false;
			this.unknownMirroredHeaderNameDiagnostics = false;
			this.allowedHosts = Set.of();
			this.rateLimiterRegistry = McpRateLimiterRegistry.emptyInstance();
			this.handlerInterceptor = McpHandlerInterceptor.passThroughInstance();
			this.toolResultSanitizer =
					McpToolResultSanitizer.nonSanitizingInstance();
		}

		private Builder(@NonNull Builder source,
				@NonNull McpEndpointRegistry endpointRegistry) {
			Builder exactSource = requireNonNull(source);
			this.port = exactSource.port;
			this.maximumCursorSizeInBytes = exactSource.maximumCursorSizeInBytes;
			this.maximumSubscriptionsPerPartition =
					exactSource.maximumSubscriptionsPerPartition;
			this.requestHandlerConcurrency =
					exactSource.requestHandlerConcurrency;
			this.requestHandlerQueueCapacity =
					exactSource.requestHandlerQueueCapacity;
			this.protocolExecutorConcurrency = exactSource.protocolExecutorConcurrency;
			this.protocolExecutorQueueCapacity = exactSource.protocolExecutorQueueCapacity;
			this.streamQueueCapacity = exactSource.streamQueueCapacity;
			this.maximumRequestSizeInBytes = exactSource.maximumRequestSizeInBytes;
			this.maximumHeaderCount = exactSource.maximumHeaderCount;
			this.maximumHeadersSizeInBytes = exactSource.maximumHeadersSizeInBytes;
			this.maximumRequestTargetLengthInBytes =
					exactSource.maximumRequestTargetLengthInBytes;
			this.requestReadBufferSizeInBytes =
					exactSource.requestReadBufferSizeInBytes;
			this.concurrentConnectionLimit = exactSource.concurrentConnectionLimit;
			this.host = exactSource.host;
			this.keepAliveInterval = exactSource.keepAliveInterval;
			this.maximumSubscriptionDuration =
					exactSource.maximumSubscriptionDuration;
			this.subscriptionCatalogProjectionTimeout =
					exactSource.subscriptionCatalogProjectionTimeout;
			this.subscriptionAuthorizationTimeout =
					exactSource.subscriptionAuthorizationTimeout;
			this.maximumSubscriptionAuthorizationDuration =
					exactSource.maximumSubscriptionAuthorizationDuration;
			this.requestTimeout = exactSource.requestTimeout;
			this.requestHeaderTimeout = exactSource.requestHeaderTimeout;
			this.requestBodyTimeout = exactSource.requestBodyTimeout;
			this.writeTimeout = exactSource.writeTimeout;
			this.requestHandlerExecutorServiceSupplier =
					exactSource.requestHandlerExecutorServiceSupplier;
			this.endpointRegistry = requireNonNull(endpointRegistry);
			this.admissionController = exactSource.admissionController;
			this.admissionControllerExplicitlyConfigured =
					exactSource.admissionControllerExplicitlyConfigured;
			this.catalogAccessPolicy = exactSource.catalogAccessPolicy;
			this.catalogAccessPolicyExplicitlyConfigured =
					exactSource.catalogAccessPolicyExplicitlyConfigured;
			this.skillAccessPolicy = exactSource.skillAccessPolicy;
			this.skillAccessPolicyExplicitlyConfigured =
					exactSource.skillAccessPolicyExplicitlyConfigured;
			this.skillVariantSelector = exactSource.skillVariantSelector;
			this.subscriptionAuthorizer = exactSource.subscriptionAuthorizer;
			this.subscriptionAuthorizerExplicitlyConfigured =
					exactSource.subscriptionAuthorizerExplicitlyConfigured;
			this.handlerInterceptor = exactSource.handlerInterceptor;
			this.toolResultSanitizer = exactSource.toolResultSanitizer;
			this.taskManager = exactSource.taskManager;
			this.sessionConfig = exactSource.sessionConfig;
			this.corsAuthorizer = exactSource.corsAuthorizer;
			this.requestRateLimiter = exactSource.requestRateLimiter;
			this.toolRateLimiter = exactSource.toolRateLimiter;
			this.rateLimiterRegistry = exactSource.rateLimiterRegistry;
			this.absentOriginPolicy = exactSource.absentOriginPolicy;
			this.unknownMirroredHeaderPolicy =
					exactSource.unknownMirroredHeaderPolicy;
			this.logRawValidatedTraceIds = exactSource.logRawValidatedTraceIds;
			this.unknownMirroredHeaderNameDiagnostics =
					exactSource.unknownMirroredHeaderNameDiagnostics;
			this.protectionConfig = exactSource.protectionConfig;
			this.traceCorrelationKey = exactSource.traceCorrelationKey;
			this.localizer = exactSource.localizer;
			this.allowedHosts = exactSource.allowedHosts;
			this.simulatorBuildRegistrar = null;
		}

		@NonNull
		Builder copyForSimulator(
				@NonNull SimulatorMcpBuildRegistrar simulatorBuildRegistrar) {
			McpEndpointRegistry exactEndpointRegistry = requireNonNull(
					this.endpointRegistry,
					"The MCP server construction template has no endpoint registry");
			return new Builder(this, exactEndpointRegistry)
					.simulatorBuildRegistrar(requireNonNull(
							simulatorBuildRegistrar));
		}

		@NonNull
		Builder simulatorBuildRegistrar(
				@NonNull SimulatorMcpBuildRegistrar simulatorBuildRegistrar) {
			if (this.simulatorBuildRegistrar != null)
				throw new IllegalStateException(
						"The MCP builder is already assigned to a simulator scope");
			this.simulatorBuildRegistrar = requireNonNull(
					simulatorBuildRegistrar);
			return this;
		}

		/**
		 * Sets the dedicated TCP port. Port {@code 0} requests an
		 * operating-system-assigned port.
		 *
		 * @param port port in the range 0 through 65535
		 * @return this builder
		 * @throws NullPointerException if {@code port} is null
		 * @throws IllegalArgumentException if the port is outside the valid range
		 */
		@NonNull
		public Builder port(@NonNull Integer port) {
			this.port = requirePort(requireNonNull(port));
			return this;
		}

		/**
		 * Sets the dedicated bind host. The default is {@code 127.0.0.1}. A
		 * loopback literal or {@code localhost} may use the default empty Host
		 * allowlist; every other bind host requires at least one explicit
		 * {@link #allowedHosts(Set) allowed host}. Soklet parses literal spellings
		 * for this decision without resolving an arbitrary hostname.
		 *
		 * @param host nonblank bind host, or null to restore the default
		 * @return this builder
		 */
		@NonNull
		public Builder host(@Nullable String host) {
			if (host == null) {
				this.host = DEFAULT_HOST;
				return this;
			}
			if (host.isBlank())
				throw new IllegalArgumentException("MCP bind host must not be blank.");
			this.host = host;
			return this;
		}

		/**
		 * Sets the absolute duration for reading the HTTP request line and headers.
		 * On a persistent connection, this also bounds keep-alive idle time and starts
		 * again after the previous response completes. The next request shares the remaining
		 * idle/header budget; receiving a header byte does not reset it.
		 * <p>
		 * The default is 60 seconds, which is not above common proxy upstream idle defaults.
		 * Configure a budget comfortably above the proxy's idle reuse timeout with latency
		 * and scheduling margin, or configure the proxy to stop reusing connections earlier.
		 *
		 * @param requestHeaderTimeout positive finite timeout, or null to restore the
		 *                             default
		 * @return this builder
		 * @throws IllegalArgumentException if the timeout is not positive or cannot
		 *                                  be represented as signed nanoseconds
		 */
		@NonNull
		public Builder requestHeaderTimeout(
				@Nullable Duration requestHeaderTimeout) {
			this.requestHeaderTimeout = requestHeaderTimeout == null
					? DEFAULT_REQUEST_HEADER_TIMEOUT
					: requirePositiveDuration(requestHeaderTimeout,
							"MCP request-header timeout");
			return this;
		}

		/**
		 * Sets the maximum duration for reading the HTTP request body after its
		 * headers have been received. The default is 60 seconds.
		 *
		 * @param requestBodyTimeout positive finite timeout, or null to restore the
		 *                           default
		 * @return this builder
		 * @throws IllegalArgumentException if the timeout is not positive or cannot
		 *                                  be represented as signed nanoseconds
		 */
		@NonNull
		public Builder requestBodyTimeout(@Nullable Duration requestBodyTimeout) {
			this.requestBodyTimeout = requestBodyTimeout == null
					? DEFAULT_REQUEST_BODY_TIMEOUT
					: requirePositiveDuration(requestBodyTimeout,
							"MCP request-body timeout");
			return this;
		}

		/**
		 * Sets the maximum accepted MCP request-body size. The default is 10 MiB
		 * and the maximum supported value is 16 MiB. This aggregate byte limit does
		 * not change the independent limit of 1,048,576 characters for any single
		 * JSON string or token.
		 *
		 * @param maximumRequestSizeInBytes positive byte limit no greater than
		 *                                  16 MiB, or null to restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the limit is outside the supported range
		 */
		@NonNull
		public Builder maximumRequestSizeInBytes(
				@Nullable Integer maximumRequestSizeInBytes) {
			if (maximumRequestSizeInBytes == null) {
				this.maximumRequestSizeInBytes =
						DEFAULT_MAXIMUM_REQUEST_SIZE_IN_BYTES;
				return this;
			}
			if (maximumRequestSizeInBytes < 1
					|| maximumRequestSizeInBytes
					> MAXIMUM_SUPPORTED_REQUEST_SIZE_IN_BYTES)
				throw new IllegalArgumentException(
						"MCP maximum request size must be between 1 and "
								+ MAXIMUM_SUPPORTED_REQUEST_SIZE_IN_BYTES + " bytes.");
			this.maximumRequestSizeInBytes = maximumRequestSizeInBytes;
			return this;
		}

		/**
		 * Sets the maximum number of HTTP header fields in one MCP request. The
		 * default is 100.
		 *
		 * @param maximumHeaderCount positive header count, or null to restore the
		 *                           default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumHeaderCount(@Nullable Integer maximumHeaderCount) {
			this.maximumHeaderCount = maximumHeaderCount == null
					? DEFAULT_MAXIMUM_HEADER_COUNT
					: requirePositiveInteger(maximumHeaderCount,
							"MCP maximum header count");
			return this;
		}

		/**
		 * Sets the maximum accepted HTTP header-section size. The default is 64 KiB.
		 * At {@link #build()}, the body, header-section and request-target limits,
		 * plus 1024 bytes of framing allowance, must fit within
		 * {@link Integer#MAX_VALUE}.
		 *
		 * @param maximumHeadersSizeInBytes positive byte limit, or null to restore
		 *                                  the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumHeadersSizeInBytes(
				@Nullable Integer maximumHeadersSizeInBytes) {
			this.maximumHeadersSizeInBytes = maximumHeadersSizeInBytes == null
					? DEFAULT_MAXIMUM_HEADERS_SIZE_IN_BYTES
					: requirePositiveInteger(maximumHeadersSizeInBytes,
							"MCP maximum headers size");
			return this;
		}

		/**
		 * Sets the maximum accepted HTTP request-target length. The default is
		 * 8192 bytes.
		 * At {@link #build()}, the body, header-section and request-target limits,
		 * plus 1024 bytes of framing allowance, must fit within
		 * {@link Integer#MAX_VALUE}.
		 *
		 * @param maximumRequestTargetLengthInBytes positive byte limit, or null to
		 *                                          restore the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumRequestTargetLengthInBytes(
				@Nullable Integer maximumRequestTargetLengthInBytes) {
			this.maximumRequestTargetLengthInBytes =
					maximumRequestTargetLengthInBytes == null
							? DEFAULT_MAXIMUM_REQUEST_TARGET_LENGTH_IN_BYTES
							: requirePositiveInteger(
									maximumRequestTargetLengthInBytes,
									"MCP maximum request-target length");
			return this;
		}

		/**
		 * Sets the buffer size used while reading MCP requests. The default is
		 * 64 KiB.
		 *
		 * @param requestReadBufferSizeInBytes positive byte size, or null to restore
		 *                                     the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestReadBufferSizeInBytes(
				@Nullable Integer requestReadBufferSizeInBytes) {
			this.requestReadBufferSizeInBytes = requestReadBufferSizeInBytes == null
					? DEFAULT_REQUEST_READ_BUFFER_SIZE_IN_BYTES
					: requirePositiveInteger(requestReadBufferSizeInBytes,
							"MCP request read-buffer size");
			return this;
		}

		/**
		 * Sets the concurrent TCP connection limit. The default is 8192; zero
		 * disables Soklet's connection cap and should be used only when another
		 * deployment layer supplies an effective bound.
		 *
		 * @param concurrentConnectionLimit nonnegative connection limit, or null to
		 *                                  restore the default
		 * @return this builder
		 */
		@NonNull
		public Builder concurrentConnectionLimit(
				@Nullable Integer concurrentConnectionLimit) {
			if (concurrentConnectionLimit == null) {
				this.concurrentConnectionLimit = DEFAULT_CONCURRENT_CONNECTION_LIMIT;
				return this;
			}
			if (concurrentConnectionLimit < 0)
				throw new IllegalArgumentException(
						"MCP concurrent connection limit must not be negative.");
			this.concurrentConnectionLimit = concurrentConnectionLimit;
			return this;
		}

		/**
		 * Historical name for the per-stream outbound queue capacity. This setting
		 * and {@link #streamQueueCapacity(Integer)} address the same value; the most
		 * recent call wins. The default is 128.
		 *
		 * @param connectionQueueCapacity positive queue capacity, or null to restore
		 *                                the default
		 * @return this builder
		 */
		@NonNull
		public Builder connectionQueueCapacity(
				@Nullable Integer connectionQueueCapacity) {
			return streamQueueCapacity(connectionQueueCapacity);
		}

		/**
		 * Sets the maximum UTF-8 encoded size of an incoming or outgoing
		 * application cursor. The default is {@code 4096} bytes and the maximum
		 * supported value is {@code 174762} bytes. The hard ceiling accounts for
		 * worst-case JSON escaping so an individually in-bound cursor remains
		 * representable by Soklet's strict request and response JSON profiles.
		 *
		 * @param maximumCursorSizeInBytes positive cursor-size limit of at most
		 *                                 {@code 174762} bytes, or null to restore
		 *                                 the default
		 * @return this builder
		 * @throws IllegalArgumentException if the limit is outside the supported
		 *                                  range
		 */
		@NonNull
		public Builder maximumCursorSizeInBytes(
				@Nullable Integer maximumCursorSizeInBytes) {
			this.maximumCursorSizeInBytes = maximumCursorSizeInBytes == null
					? McpCursorLimit.DEFAULT_MAXIMUM_SIZE_IN_BYTES
					: McpCursorLimit.requireSupportedMaximumSizeInBytes(
							maximumCursorSizeInBytes);
			return this;
		}

		/**
		 * Sets the positive, finite number of concurrently live subscriptions for
		 * one admitted authorization/quota partition. The default is {@code 32}.
		 * All callers accepted without an explicit partition key at one endpoint
		 * share that endpoint's empty anonymous partition, so one anonymous client
		 * can exhaust the bucket for every other anonymous caller. This setting has
		 * neutral behavior until subscriptions are active.
		 *
		 * @param maximumSubscriptionsPerPartition subscription limit per endpoint
		 *                                          and authorization/quota partition,
		 *                                          or null to restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the value is not positive
		 */
		@NonNull
		public Builder maximumSubscriptionsPerPartition(
				@Nullable Integer maximumSubscriptionsPerPartition) {
			if (maximumSubscriptionsPerPartition == null) {
				this.maximumSubscriptionsPerPartition =
						DEFAULT_MAXIMUM_SUBSCRIPTIONS_PER_PARTITION;
				return this;
			}
			if (maximumSubscriptionsPerPartition < 1)
				throw new IllegalArgumentException(
						"MCP maximum subscriptions per partition must be positive.");
			this.maximumSubscriptionsPerPartition =
					maximumSubscriptionsPerPartition;
			return this;
		}

		/**
		 * Sets the positive finite lifetime of one subscription. The default is
		 * 24 hours. This setting has neutral behavior until subscriptions are
		 * active.
		 *
		 * @param maximumSubscriptionDuration maximum subscription lifetime, or
		 *                                    null to restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the duration is not positive and
		 *                                  representable as signed nanoseconds
		 */
		@NonNull
		public Builder maximumSubscriptionDuration(
				@Nullable Duration maximumSubscriptionDuration) {
			this.maximumSubscriptionDuration = maximumSubscriptionDuration == null
					? DEFAULT_MAXIMUM_SUBSCRIPTION_DURATION
					: requirePositiveDuration(maximumSubscriptionDuration,
							"MCP maximum subscription duration");
			return this;
		}

		/**
		 * Sets the queue-inclusive deadline for computing a current visible tool or
		 * prompt catalog during subscription maintenance. The default is five
		 * seconds.
		 *
		 * @param subscriptionCatalogProjectionTimeout positive finite projection
		 *                                             timeout, or null to restore the
		 *                                             default
		 * @return this builder
		 * @throws IllegalArgumentException if the timeout is not positive or is not
		 *                                  representable as signed nanoseconds
		 */
		@NonNull
		public Builder subscriptionCatalogProjectionTimeout(
				@Nullable Duration subscriptionCatalogProjectionTimeout) {
			this.subscriptionCatalogProjectionTimeout =
					subscriptionCatalogProjectionTimeout == null
							? DEFAULT_SUBSCRIPTION_CATALOG_PROJECTION_TIMEOUT
							: requirePositiveDuration(
									subscriptionCatalogProjectionTimeout,
									"MCP subscription catalog-projection timeout");
			return this;
		}

		/**
		 * Sets the queue-inclusive deadline for one subscription-authorization
		 * callback or task-notification projection. A task projection shares this
		 * budget across its manager lookup, current catalog-access policy and result
		 * sanitizer, bounded also by the remaining authorization lease and stream
		 * lifetime. The default is five seconds.
		 *
		 * @param subscriptionAuthorizationTimeout positive finite authorization
		 *                                         timeout, or null to restore the
		 *                                         default
		 * @return this builder
		 * @throws IllegalArgumentException if the timeout is not positive or is not
		 *                                  representable as signed nanoseconds
		 */
		@NonNull
		public Builder subscriptionAuthorizationTimeout(
				@Nullable Duration subscriptionAuthorizationTimeout) {
			this.subscriptionAuthorizationTimeout =
					subscriptionAuthorizationTimeout == null
							? DEFAULT_SUBSCRIPTION_AUTHORIZATION_TIMEOUT
							: requirePositiveDuration(
									subscriptionAuthorizationTimeout,
									"MCP subscription authorization timeout");
			return this;
		}

		/**
		 * Sets the maximum duration of a successful subscription-authorization
		 * lease. The default is one minute. A shorter application-supplied expiry or
		 * the remaining total subscription lifetime remains authoritative.
		 *
		 * @param maximumSubscriptionAuthorizationDuration positive finite lease
		 *                                                 duration, or null to
		 *                                                 restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the duration is not positive or is not
		 *                                  representable as signed nanoseconds
		 */
		@NonNull
		public Builder maximumSubscriptionAuthorizationDuration(
				@Nullable Duration maximumSubscriptionAuthorizationDuration) {
			this.maximumSubscriptionAuthorizationDuration =
					maximumSubscriptionAuthorizationDuration == null
							? DEFAULT_MAXIMUM_SUBSCRIPTION_AUTHORIZATION_DURATION
							: requirePositiveDuration(
									maximumSubscriptionAuthorizationDuration,
									"MCP maximum subscription authorization duration");
			return this;
		}

		/**
		 * Sets the absolute client-visible request deadline. The deadline does not
		 * forcibly terminate application code that ignores interruption.
		 * The default is 60 seconds.
		 *
		 * @param requestTimeout positive finite request timeout, or null to restore
		 *                       the default
		 * @return this builder
		 * @throws IllegalArgumentException if the timeout is zero, negative, below
		 *                                  one nanosecond, or too large to represent
		 *                                  as signed nanoseconds
		 */
		@NonNull
		public Builder requestTimeout(@Nullable Duration requestTimeout) {
			this.requestTimeout = requestTimeout == null ? DEFAULT_REQUEST_TIMEOUT
					: requirePositiveDuration(requestTimeout, "MCP request timeout");
			return this;
		}

		/**
		 * Sets the maximum concurrent protocol workers. Admission, rate limiters,
		 * CORS authorization, start observers, and request-state opening share this
		 * bounded pool independently of the application handler executor.
		 * Catalog/task subscription projections require at least two workers;
		 * incompatible singleton configurations fail when {@link #build()} is called.
		 * A quarter of this count, rounded down, also bounds concurrent direct
		 * catalog and initial subscription invocations permitted to queue for a
		 * handler slot, including initial session GET admission, resource/subscription
		 * authorization and modern catalog baselines. Permission is retained until the bounded invocation returns,
		 * including while running, and does not reserve a queue entry. The default
		 * count permits eight such invocations; a count below four permits none.
		 * Without permission, direct work needs a free slot and an empty handler
		 * queue or returns HTTP 503. No protocol workers are reserved for control
		 * requests.
		 *
		 * @param protocolExecutorConcurrency positive worker count, or null to restore 32
		 * @return this builder
		 * @throws IllegalArgumentException if the count is less than one
		 */
		@NonNull
		public Builder protocolExecutorConcurrency(@Nullable Integer protocolExecutorConcurrency) {
			if (protocolExecutorConcurrency != null && protocolExecutorConcurrency < 1)
				throw new IllegalArgumentException("Protocol executor concurrency must be positive.");
			this.protocolExecutorConcurrency = protocolExecutorConcurrency == null
					? DEFAULT_PROTOCOL_EXECUTOR_CONCURRENCY : protocolExecutorConcurrency;
			return this;
		}

		/**
		 * Sets the bounded, lazily growing waiting queue for protocol operations. Exhaustion sheds
		 * requests with HTTP 503 before semantic start; it never runs protocol work
		 * on the connection event loop.
		 *
		 * @param protocolExecutorQueueCapacity positive queue size, or null to restore 128
		 * @return this builder
		 * @throws IllegalArgumentException if the size is less than one
		 */
		@NonNull
		public Builder protocolExecutorQueueCapacity(@Nullable Integer protocolExecutorQueueCapacity) {
			if (protocolExecutorQueueCapacity != null && protocolExecutorQueueCapacity < 1)
				throw new IllegalArgumentException("Protocol executor queue capacity must be positive.");
			this.protocolExecutorQueueCapacity = protocolExecutorQueueCapacity == null
					? DEFAULT_PROTOCOL_EXECUTOR_QUEUE_CAPACITY : protocolExecutorQueueCapacity;
			return this;
		}

		/**
		 * Sets the positive, finite number of application handler dispatches that
		 * may hold server-wide execution slots. The default is {@code 32}.
		 *
		 * @param requestHandlerConcurrency maximum active handler dispatches, or
		 *                                  null to restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the value is not positive
		 */
		@NonNull
		public Builder requestHandlerConcurrency(
				@Nullable Integer requestHandlerConcurrency) {
			if (requestHandlerConcurrency == null) {
				this.requestHandlerConcurrency = DEFAULT_REQUEST_HANDLER_CONCURRENCY;
				return this;
			}
			if (requestHandlerConcurrency < 1)
				throw new IllegalArgumentException(
						"MCP request-handler concurrency must be positive.");
			this.requestHandlerConcurrency = requestHandlerConcurrency;
			return this;
		}

		/**
		 * Sets the positive, finite number of admitted requests that may wait for
		 * an application handler slot. The default is {@code 128}. Direct catalog,
		 * policy and initial subscription work is further limited by
		 * {@link #protocolExecutorConcurrency(Integer)}.
		 *
		 * @param requestHandlerQueueCapacity maximum queued handler dispatches, or
		 *                                    null to restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the value is not positive
		 */
		@NonNull
		public Builder requestHandlerQueueCapacity(
				@Nullable Integer requestHandlerQueueCapacity) {
			if (requestHandlerQueueCapacity == null) {
				this.requestHandlerQueueCapacity =
						DEFAULT_REQUEST_HANDLER_QUEUE_CAPACITY;
				return this;
			}
			if (requestHandlerQueueCapacity < 1)
				throw new IllegalArgumentException(
						"MCP request-handler queue capacity must be positive.");
			this.requestHandlerQueueCapacity = requestHandlerQueueCapacity;
			return this;
		}

		/**
		 * Sets a supplier for the application handler executor used by each
		 * listener generation. The supplier is invoked during {@link Soklet#run(SokletConfig)}
		 * and must return a fresh, running executor each time. Soklet owns and shuts
		 * down every returned executor. Its own handler-slot and queue bounds remain
		 * authoritative regardless of executor capacity.
		 * <p>
		 * The default executor uses virtual threads with the context class loader
		 * captured when the executor is created. Workers can claim a different
		 * request from the one that launched them and do not inherit the submitting
		 * thread's {@link InheritableThreadLocal} values. Use {@link McpRequestContext}
		 * for per-request data. A custom executor controls its own thread creation.
		 * <p>
		 * The executor must execute accepted work or throw on rejection; silent
		 * discard policies are unsupported. Soklet rejects inline execution on the
		 * submitting thread before application entry. Initial submission rejection
		 * produces the fixed capacity response. An exiting worker drains accepted queued
		 * tickets directly before returning to the executor, without resubmission. A
		 * fresh handoff can still reject during a direct-handoff executor's worker-return
		 * gap. If no worker remains, queued tickets fail immediately with the same fixed
		 * capacity response. Use a queueing executor or size a direct-handoff pool above
		 * the configured handler concurrency. This retains the configured bounds.
		 * Executor task boundaries therefore
		 * need not correspond one-to-one with application invocations. Soklet clears
		 * interrupt status between tickets and applies each ticket's own requested
		 * interruption; application-owned thread-local cleanup remains the application's
		 * responsibility.
		 *
		 * @param requestHandlerExecutorServiceSupplier executor supplier, or null
		 *                                              to use Soklet's default
		 * @return this builder
		 */
		@NonNull
		public Builder requestHandlerExecutorServiceSupplier(
				@Nullable Supplier<@NonNull ExecutorService>
						requestHandlerExecutorServiceSupplier) {
			this.requestHandlerExecutorServiceSupplier =
					requestHandlerExecutorServiceSupplier;
			return this;
		}

		/**
		 * Sets the positive, finite number of pending messages retained for one
		 * MCP response or subscription stream. The default is {@code 128}.
		 * Applies to request-scoped POST SSE, modern listen streams and configured
		 * 2025 GET notification streams. Regular frames also share an encoded-byte
		 * ceiling equal to one maximum outbound SSE frame; both limits apply.
		 * The terminal frame has a separate bounded reservation.
		 *
		 * @param streamQueueCapacity maximum pending messages per stream, or null
		 *                            to restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the value is not positive
		 */
		@NonNull
		public Builder streamQueueCapacity(@Nullable Integer streamQueueCapacity) {
			if (streamQueueCapacity == null) {
				this.streamQueueCapacity = DEFAULT_STREAM_QUEUE_CAPACITY;
				return this;
			}
			if (streamQueueCapacity < 1)
				throw new IllegalArgumentException(
						"MCP stream queue capacity must be positive.");
			this.streamQueueCapacity = streamQueueCapacity;
			return this;
		}

		/**
		 * Sets the positive finite interval for which a live response stream may
		 * write no bytes before Soklet closes it. The default is 30 seconds. The
		 * configured keep-alive interval must be shorter than this interval.
		 *
		 * @param writeTimeout maximum interval without a stream write, or null to
		 *                     restore the default
		 * @return this builder
		 * @throws IllegalArgumentException if the duration is not positive and
		 *                                  representable as signed nanoseconds
		 */
		@NonNull
		public Builder writeTimeout(@Nullable Duration writeTimeout) {
			this.writeTimeout = writeTimeout == null ? DEFAULT_WRITE_TIMEOUT
					: requirePositiveDuration(writeTimeout, "MCP write timeout");
			return this;
		}

		/**
		 * Sets the positive finite interval between idle SSE keep-alive comments.
		 * The default is 15 seconds. Applies to request-scoped POST SSE, modern
		 * listen streams and configured 2025 GET notification streams. Successful
		 * keep-alive writes reset the stream's write-idle clock; this interval must
		 * be strictly shorter than {@link #writeTimeout(Duration)}, or
		 * {@link #build()} rejects the configuration. Keep-alives do not renew
		 * subscription authorization or extend a fixed stream lifetime.
		 *
		 * @param keepAliveInterval SSE keep-alive interval, or null to restore the
		 *                          default
		 * @return this builder
		 * @throws IllegalArgumentException if the duration is not positive and
		 *                                  representable as signed nanoseconds
		 */
		@NonNull
		public Builder keepAliveInterval(@Nullable Duration keepAliveInterval) {
			this.keepAliveInterval = keepAliveInterval == null
					? DEFAULT_KEEP_ALIVE_INTERVAL
					: requirePositiveDuration(keepAliveInterval,
							"MCP keep-alive interval");
			return this;
		}

		/**
		 * Sets the endpoint registry. By default, generated endpoints visible
		 * through the current thread's context class loader are discovered when
		 * {@link #build()} is invoked.
		 *
		 * @param endpointRegistry registry containing at least one endpoint, or null
		 *                         to restore classpath discovery
		 * @return this builder
		 */
		@NonNull
		public Builder endpointRegistry(
				@Nullable McpEndpointRegistry endpointRegistry) {
			this.endpointRegistry = endpointRegistry;
			return this;
		}

		/**
		 * Enables request-scoped localization of framework-owned MCP presentation
		 * text. Omission preserves the canonical source text and existing wire
		 * behavior.
		 *
		 * @param localizer immutable localization behavior and policy, or null to
		 *                  disable localization
		 * @return this builder
		 */
		@NonNull
		public Builder localizer(@Nullable McpLocalizer localizer) {
			this.localizer = localizer;
			return this;
		}

		/**
		 * Sets the authentication, authorization, and admission controller. The
		 * default is {@link McpAdmissionController#acceptAllInstance()}; using the
		 * default emits a startup configuration diagnostic.
		 *
		 * @param admissionController admission controller, or null to restore the
		 *                            accept-all default
		 * @return this builder
		 */
		@NonNull
		public Builder admissionController(
				@Nullable McpAdmissionController admissionController) {
			this.admissionController = admissionController == null
					? McpAdmissionController.acceptAllInstance()
					: admissionController;
			this.admissionControllerExplicitlyConfigured =
					admissionController != null;
			return this;
		}

		/**
		 * Configures caller-aware tool and prompt availability for both discovery
		 * and direct access. Soklet may invoke one policy concurrently for
		 * independent requests.
		 *
		 * @param catalogAccessPolicy application-owned catalog access policy, or
		 *                            null to restore allow-all behavior
		 * @return this builder
		 */
		@NonNull
		public Builder catalogAccessPolicy(
				@Nullable McpCatalogAccessPolicy catalogAccessPolicy) {
			this.catalogAccessPolicy = catalogAccessPolicy == null
					? McpCatalogAccessPolicy.allowAllInstance()
					: catalogAccessPolicy;
			this.catalogAccessPolicyExplicitlyConfigured =
					catalogAccessPolicy != null;
			return this;
		}

		/**
		 * Configures independent Skills access and discovery decisions. The policy
		 * is application-owned and must support concurrent independent requests.
		 * Null restores the shared allow-all default and clears explicit policy
		 * configuration. This setting alone does not enable Skills routing.
		 *
		 * @param skillAccessPolicy Skills policy, or null to restore allow-all behavior
		 * @return this builder
		 */
		@NonNull
		public Builder skillAccessPolicy(@Nullable McpSkillAccessPolicy skillAccessPolicy) {
			this.skillAccessPolicy = skillAccessPolicy == null
					? McpSkillAccessPolicy.allowAllInstance() : skillAccessPolicy;
			this.skillAccessPolicyExplicitlyConfigured = skillAccessPolicy != null;
			return this;
		}

		/**
		 * Configures the application-owned selector for explicit Skills groups.
		 * Every declared group with multiple variants requires a selector, even
		 * when later access or discovery filtering might leave only one candidate.
		 * Standalone registrations do not use the selector. Null clears it.
		 * The selector must support concurrent independent requests; configuration
		 * does not invoke it or enable Skills runtime routing.
		 *
		 * @param skillVariantSelector Skills group selector, or null to clear
		 * @return this builder
		 */
		@NonNull
		public Builder skillVariantSelector(@Nullable McpSkillVariantSelector skillVariantSelector) {
			this.skillVariantSelector = skillVariantSelector;
			return this;
		}

		/**
		 * Configures whole-subscription authorization. Soklet invokes the authorizer
		 * on bounded application execution after initial request admission and before
		 * subscription acknowledgement, then again during maintenance. A
		 * subscription-capable server must select an authorizer explicitly; passing
		 * null restores deny-all behavior and clears that explicit selection.
		 *
		 * @param subscriptionAuthorizer application-owned authorizer, or null to
		 *                               restore the deny-all default
		 * @return this builder
		 */
		@NonNull
		public Builder subscriptionAuthorizer(
				@Nullable McpSubscriptionAuthorizer subscriptionAuthorizer) {
			this.subscriptionAuthorizer = subscriptionAuthorizer == null
					? McpSubscriptionAuthorizer.denyAllInstance()
					: subscriptionAuthorizer;
			this.subscriptionAuthorizerExplicitlyConfigured =
					subscriptionAuthorizer != null;
			return this;
		}

		/**
		 * Configures the server-level application-handler interceptor. The default
		 * invokes the downstream continuation without transforming its result. Soklet
		 * may invoke one interceptor instance concurrently for independent handlers.
		 *
		 * @param handlerInterceptor application-owned handler interceptor, or null
		 *                           to restore pass-through behavior
		 * @return this builder
		 */
		@NonNull
		public Builder handlerInterceptor(
				@Nullable McpHandlerInterceptor handlerInterceptor) {
			this.handlerInterceptor = handlerInterceptor == null
					? McpHandlerInterceptor.passThroughInstance()
					: handlerInterceptor;
			return this;
		}

		/**
		 * Configures the server-level complete tool-result sanitizer. The default
		 * preserves the payload and result metadata unchanged, without application
		 * redaction. Normal framework validation and output limits still apply.
		 * Soklet may invoke one sanitizer instance concurrently for independent
		 * tool calls and authorized completed-task reads.
		 *
		 * @param toolResultSanitizer application-owned tool-result sanitizer, or
		 *                            null to restore unchanged-result behavior
		 * @return this builder
		 */
		@NonNull
		public Builder toolResultSanitizer(
				@Nullable McpToolResultSanitizer toolResultSanitizer) {
			this.toolResultSanitizer = toolResultSanitizer == null
					? McpToolResultSanitizer.nonSanitizingInstance()
					: toolResultSanitizer;
			return this;
		}

		/**
		 * Configures the application-owned MCP task manager. A configured manager
		 * enables and advertises the MCP Tasks extension only on endpoints explicitly
		 * including {@link McpProtocolVersion#V2026_07_28} in
		 * {@link McpEndpoint.Builder#taskProtocolVersions(Set)}. The annotation
		 * {@link com.soklet.annotation.McpServerEndpoint#taskProtocolVersions()}
		 * supplies the equivalent endpoint gate. Other endpoints do not inherit Tasks.
		 * <p>
		 * Soklet invokes the manager concurrently but does not start it, close it, or
		 * own its workers. Passing {@code null} disables Tasks. An endpoint declaring
		 * Tasks requires a manager at construction; a statically task-required tool
		 * also requires Tasks to be enabled for each revision exposing that tool.
		 *
		 * @param taskManager application-owned task manager, or null to disable Tasks
		 * @return this builder
		 */
		@NonNull
		public Builder taskManager(@Nullable McpTaskManager taskManager) {
			this.taskManager = taskManager;
			return this;
		}

		/**
		 * Configures server-wide ownership and bounds for explicitly selected
		 * {@code 2025-06-18} and {@code 2025-11-25} endpoint sessions.
		 * {@code 2026-07-28} does not use this configuration. It does not enable
		 * sessions on an endpoint; use
		 * {@link McpEndpoint.Builder#sessionProtocolVersions(Set)} as well.
		 * A session-enabled endpoint requires this value, and an unused value
		 * is rejected during construction. Null clears the configuration.
		 *
		 * @param sessionConfig session ownership and bounds, or null to disable
		 * @return this builder
		 */
		@NonNull
		public Builder sessionConfig(@Nullable McpSessionConfig sessionConfig) {
			this.sessionConfig = sessionConfig;
			return this;
		}

		/**
		 * Configures the optional limiter applied once to admitted MCP requests
		 * and notifications, except the bounded verified 2025 session control path.
		 * Small, valid session ping, unsubscribe, initialized and cancellation messages
		 * use independent framework quotas after fresh admission and owner verification;
		 * ordinary quota exhaustion therefore cannot prevent session cleanup. Their
		 * bodies must be at most 16 KiB. HTTP GET/DELETE use transport admission instead.
		 * <p>
		 * A request limiter is required when any endpoint configures argument
		 * Completion. Server construction fails without one. This limiter covers
		 * the entire MCP server, including initialize, catalog, and other methods;
		 * it is not an endpoint-only Completion limiter. Applications own the
		 * budget, caller partitioning, and any fleet coordination. They may use
		 * {@link McpRateLimitContext#getOperationType()} to distinguish
		 * {@link McpOperationType#COMPLETION_COMPLETE} from other operations.
		 *
		 * @param requestRateLimiter application-owned request limiter, or null to
		 *                           disable request-wide limiting when no endpoint
		 *                           configures Completion
		 * @return this builder
		 */
		@NonNull
		public Builder requestRateLimiter(
				@Nullable McpRateLimiter requestRateLimiter) {
			this.requestRateLimiter = requestRateLimiter;
			return this;
		}

		/**
		 * Configures the optional server-level fallback tool limiter. Endpoint and
		 * tool overrides replace it instead of adding another charge. When no
		 * limiter resolves for a tool, no tool rate quota is applied; transport
		 * and execution bounds remain in effect.
		 *
		 * @param toolRateLimiter application-owned fallback tool limiter, or null
		 *                        to clear it
		 * @return this builder
		 */
		@NonNull
		public Builder toolRateLimiter(@Nullable McpRateLimiter toolRateLimiter) {
			this.toolRateLimiter = toolRateLimiter;
			return this;
		}

		/**
		 * Configures the immutable registry used to resolve named endpoint and tool
		 * limiter overrides.
		 *
		 * @param rateLimiterRegistry rate-limiter registry, or null to restore the
		 *                            empty registry
		 * @return this builder
		 */
		@NonNull
		public Builder rateLimiterRegistry(
				@Nullable McpRateLimiterRegistry rateLimiterRegistry) {
			this.rateLimiterRegistry = rateLimiterRegistry == null
					? McpRateLimiterRegistry.emptyInstance()
					: rateLimiterRegistry;
			return this;
		}

		/**
		 * Sets the authorizer used when a request carries an Origin. Omission uses
		 * the secure reject-all default and emits one startup diagnostic per
		 * successful listener generation. Soklet may invoke the authorizer
		 * concurrently for independent requests, so custom implementations must be
		 * thread-safe.
		 *
		 * @param corsAuthorizer Origin authorizer, or null to restore secure
		 *                       reject-all behavior
		 * @return this builder
		 */
		@NonNull
		public Builder corsAuthorizer(@Nullable CorsAuthorizer corsAuthorizer) {
			this.corsAuthorizer = corsAuthorizer;
			return this;
		}

		/**
		 * Sets the policy for requests that omit Origin. The default is
		 * {@link McpAbsentOriginPolicy#ALLOW}.
		 *
		 * @param absentOriginPolicy absent-Origin policy, or null to restore the
		 *                           default
		 * @return this builder
		 */
		@NonNull
		public Builder absentOriginPolicy(
				@Nullable McpAbsentOriginPolicy absentOriginPolicy) {
			this.absentOriginPolicy = absentOriginPolicy == null
					? McpAbsentOriginPolicy.ALLOW
					: absentOriginPolicy;
			return this;
		}

		/**
		 * Sets the handling policy for unregistered {@code Mcp-Param-*} headers on
		 * JSON-RPC requests. The default is
		 * {@link McpUnknownMirroredHeaderPolicy#IGNORE}.
		 * <p>
		 * Unknown headers are never trusted as tool arguments. Strict rejection is
		 * an origin-server policy for deployments whose upstream components make
		 * routing or authorization decisions from mirrored headers; it does not
		 * apply to MCP notifications.
		 *
		 * @param unknownMirroredHeaderPolicy unknown-header policy, or null to
		 *                                    restore the default
		 * @return this builder
		 */
		@NonNull
		public Builder unknownMirroredHeaderPolicy(
				@Nullable McpUnknownMirroredHeaderPolicy
						unknownMirroredHeaderPolicy) {
			this.unknownMirroredHeaderPolicy =
					unknownMirroredHeaderPolicy == null
							? McpUnknownMirroredHeaderPolicy.IGNORE
							: unknownMirroredHeaderPolicy;
			return this;
		}

		/**
		 * Enables or disables bounded diagnostics that identify unregistered
		 * {@code Mcp-Param-*} request-header names. The default is {@code false}.
		 * <p>
		 * When enabled, Soklet emits at most ten
		 * {@link LogEventType#MCP_UNKNOWN_MIRRORED_HEADER} events for this server in
		 * any monotonic 60-second window. Each event contains the registered endpoint
		 * path and only the request header's name. ASCII HTTP token characters and
		 * casing are preserved, every other displayed character is replaced with
		 * {@code _}, and the result is truncated to 128 bytes. Header values are never
		 * logged, no {@link Request} is attached, and Soklet retains no observed-name
		 * set or cache. Repeated names are not deduplicated: each occurrence is
		 * independently eligible for the shared bound, and a failed event delivery
		 * consumes its attempted slot. The configured {@link LifecycleObserver}
		 * controls external retention of delivered events.
		 * Diagnostics are independent of {@link #unknownMirroredHeaderPolicy(
		 * McpUnknownMirroredHeaderPolicy)} and therefore apply under both policies;
		 * MCP notifications never produce them. Enabling diagnostics changes neither
		 * client-visible responses nor metric dimensions. The exact message format is
		 * {@code Unknown MCP mirrored header: endpointPath=<path>,
		 * headerName=<name>}, where {@code <path>} is the registered endpoint path
		 * and {@code <name>} is the sanitized, truncated received field name.
		 *
		 * @param unknownMirroredHeaderNameDiagnostics whether bounded name-bearing
		 *                                             diagnostics are enabled, or
		 *                                             null to restore the default
		 * @return this builder
		 */
		@NonNull
		public Builder unknownMirroredHeaderNameDiagnostics(
				@Nullable Boolean unknownMirroredHeaderNameDiagnostics) {
			this.unknownMirroredHeaderNameDiagnostics =
					unknownMirroredHeaderNameDiagnostics == null ? false
							: unknownMirroredHeaderNameDiagnostics;
			return this;
		}

		/**
		 * Enables pseudonymous trace correlation with exactly one initial active
		 * key. Omission leaves correlation disabled. The configured key is copied
		 * into server-owned state. A request carrying validated MCP trace metadata
		 * then produces a bounded {@link LogEventType#MCP_TRACE_CORRELATION} event
		 * at its exactly-once finish authority. The event carries the non-secret key
		 * ID, token-format version, and pseudonymous token, but no raw trace ID unless
		 * {@link #logRawValidatedTraceIds(Boolean)} is enabled independently.
		 *
		 * @param traceCorrelationKey initial trace-correlation key, or null to
		 *                            disable trace correlation
		 * @return this builder
		 */
		@NonNull
		public Builder traceCorrelationKey(
				@Nullable McpTraceCorrelationKey traceCorrelationKey) {
			this.traceCorrelationKey = traceCorrelationKey;
			return this;
		}

		/**
		 * Enables or disables the separate high-cardinality, log-only opt-in for
		 * raw validated trace IDs. The default is {@code false}. When enabled, only
		 * the 32-character trace ID from validated MCP request metadata may appear in
		 * {@link LogEventType#MCP_TRACE_CORRELATION}; Soklet never falls back to the
		 * HTTP request trace context and never logs the full {@code traceparent},
		 * parent/span ID, trace flags, {@code tracestate}, or {@code baggage}. This
		 * never enables pseudonymous correlation and never controls metric dimensions.
		 *
		 * <p>A validated trace ID remains client-controlled, sensitive cross-system
		 * correlation data; validation does not establish trust. Operators must
		 * restrict log access and retention to the minimum required for the intended
		 * APM join and account for the identifier's high cardinality and correlation
		 * reach.</p>
		 *
		 * @param logRawValidatedTraceIds whether raw validated trace IDs may appear
		 *                                in logs, or null to restore the default
		 * @return this builder
		 */
		@NonNull
		public Builder logRawValidatedTraceIds(
				@Nullable Boolean logRawValidatedTraceIds) {
			this.logRawValidatedTraceIds = logRawValidatedTraceIds == null ? false
					: logRawValidatedTraceIds;
			return this;
		}

		/**
		 * Configures framework request-state protection. Omission leaves framework
		 * protection unconfigured. A production keyring is copied into independent
		 * server-owned live state; runtime rotation is available only through
		 * {@link McpServer#getProtectionKeyringManager()}.
		 *
		 * @param protectionConfig initial protection configuration, or null to
		 *                         disable framework request-state protection
		 * @return this builder
		 */
		@NonNull
		public Builder protectionConfig(
				@Nullable McpProtectionConfig protectionConfig) {
			this.protectionConfig = protectionConfig;
			return this;
		}

		/**
		 * Replaces the hostname-only values accepted by MCP Host validation.
		 * Explicitly allowed names accept any syntactically valid public port, or
		 * no port, so a proxy can preserve the external authority. Automatically
		 * allowed loopback aliases still require the effective listener port.
		 * Each invocation replaces,
		 * rather than appends to, the previous set. Soklet snapshots the supplied
		 * values during the call. The default is the empty set, which is valid only
		 * when the configured bind host is a loopback literal or {@code localhost}.
		 * A non-loopback bind host requires at least one explicit value. Hostname labels
		 * accept ASCII letters, digits and hyphens; underscores are rejected.
		 *
		 * @param allowedHosts allowed hostnames or IP literals, or null to restore
		 *                     the empty set
		 * @return this builder
		 */
		@NonNull
		public Builder allowedHosts(
				@Nullable Set<@NonNull String> allowedHosts) {
			if (allowedHosts == null) {
				this.allowedHosts = Set.of();
				return this;
			}
			LinkedHashSet<@NonNull String> copied = new LinkedHashSet<>();
			allowedHosts.forEach(host -> copied.add(requireNonNull(host)));
			this.allowedHosts = Set.copyOf(copied);
			return this;
		}

		/**
		 * Builds an unstarted MCP server for one Soklet lifecycle.
		 *
		 * @return configured server
		 * @throws IllegalStateException if default endpoint discovery finds no
		 *                               generated descriptor or encounters a malformed,
		 *                               conflicting, or unloadable index or provider; the
		 *                               keep-alive interval is not shorter than the write
		 *                               timeout; a configured limiter name is unknown;
		 *                               a task-required tool or an endpoint enabling Tasks
		 *                               exists without a task manager;
		 *                               Completion is enabled without a request limiter;
		 *                               framework-protected request state is declared
		 *                               without protection configuration;
		 *                               subscription support is enabled without an
		 *                               explicitly selected subscription authorizer;
		 *                               sessions are enabled without session configuration,
		 *                               or session configuration has no enabled endpoint;
		 *                               a declared multivariant Skills group lacks
		 *                               an explicit selector;
		 *                               or a configured localization response exceeds its
		 *                               provider-lookup limit
		 * @throws IllegalArgumentException if a configured allowed host is invalid or
		 *                                  a non-loopback bind host has no explicit
		 *                                  allowed host; or the combined body,
		 *                                  header-section and request-target byte limits,
		 *                                  plus 1024 bytes of framing allowance, exceed
		 *                                  {@link Integer#MAX_VALUE}
		 */
		@NonNull
		public McpServer build() {
			SimulatorMcpBuildRegistrar exactSimulatorBuildRegistrar =
					this.simulatorBuildRegistrar;
			if (exactSimulatorBuildRegistrar != null)
				exactSimulatorBuildRegistrar.verifyBuildAllowed();
			if (this.keepAliveInterval.compareTo(this.writeTimeout) >= 0)
				throw new IllegalStateException(
						"The MCP keep-alive interval must be shorter than the write timeout.");
			McpEndpointRegistry endpointRegistry = this.endpointRegistry == null
					? McpEndpointRegistry.fromClasspathIntrospection()
					: this.endpointRegistry;
			boolean sessionsEnabled = endpointRegistry.getEndpoints().stream()
					.anyMatch(endpoint -> !endpoint.getSessionProtocolVersions().isEmpty());
			if (sessionsEnabled && this.sessionConfig == null)
				throw new IllegalStateException(
						"An MCP session configuration must be supplied when endpoint sessions are enabled.");
			if (!sessionsEnabled && this.sessionConfig != null)
				throw new IllegalStateException(
						"An MCP session configuration requires at least one session-enabled endpoint.");
			if (this.skillVariantSelector == null && endpointRegistry.getEndpoints().stream()
					.flatMap(endpoint -> endpoint.getSkillGroups().stream())
					.anyMatch(group -> group.getSkillRegistrations().size() > 1))
				throw new IllegalStateException(
						"An MCP Skills variant selector must be explicitly configured for multivariant groups.");
			for (McpEndpoint endpoint : endpointRegistry.getEndpoints()) {
				endpoint.getToolRateLimiterName().ifPresent(name ->
						requireRegisteredLimiter(name,
								"endpoint " + endpoint.getPath()));
				for (McpToolRegistration<?> tool : endpoint.getToolRegistrations())
					tool.getRateLimiterName().ifPresent(name ->
							requireRegisteredLimiter(name,
									"tool " + tool.getName()));
			}
			Builder simulatorTemplate = new Builder(this, endpointRegistry);
			DefaultMcpServer server = new DefaultMcpServer(this.port, this.host,
					this.maximumCursorSizeInBytes,
					this.requestHandlerConcurrency,
					this.requestHandlerQueueCapacity, this.protocolExecutorConcurrency,
					this.protocolExecutorQueueCapacity, this.requestTimeout,
					this.requestHandlerExecutorServiceSupplier,
					this.requestHeaderTimeout, this.requestBodyTimeout,
					this.maximumRequestSizeInBytes,
					this.maximumHeaderCount,
					this.maximumHeadersSizeInBytes,
					this.maximumRequestTargetLengthInBytes,
					this.requestReadBufferSizeInBytes,
					this.concurrentConnectionLimit,
					this.streamQueueCapacity, this.writeTimeout,
					this.keepAliveInterval,
					this.maximumSubscriptionsPerPartition,
					this.maximumSubscriptionDuration,
					this.subscriptionCatalogProjectionTimeout,
					this.subscriptionAuthorizationTimeout,
					this.maximumSubscriptionAuthorizationDuration,
					endpointRegistry,
					this.admissionController,
					this.admissionControllerExplicitlyConfigured,
					this.catalogAccessPolicy,
					this.catalogAccessPolicyExplicitlyConfigured,
					this.skillAccessPolicy,
					this.skillAccessPolicyExplicitlyConfigured,
					this.skillVariantSelector,
					this.subscriptionAuthorizer,
					this.subscriptionAuthorizerExplicitlyConfigured,
					this.handlerInterceptor,
					this.toolResultSanitizer, this.taskManager, this.sessionConfig,
					this.corsAuthorizer,
					this.absentOriginPolicy, this.unknownMirroredHeaderPolicy,
					this.unknownMirroredHeaderNameDiagnostics,
					this.logRawValidatedTraceIds,
					this.allowedHosts,
					this.requestRateLimiter, this.toolRateLimiter,
					this.rateLimiterRegistry, this.protectionConfig,
					this.traceCorrelationKey, this.localizer,
					simulatorTemplate);
			if (exactSimulatorBuildRegistrar != null)
				exactSimulatorBuildRegistrar.register(server);
			return server;
		}

		private void requireRegisteredLimiter(@NonNull String name,
				@NonNull String owner) {
			if (this.rateLimiterRegistry.find(name).isEmpty())
				throw new IllegalStateException(
						"Unknown MCP rate limiter '" + name + "' for " + owner + ".");
		}

		@NonNull
		private static Duration requirePositiveDuration(@NonNull Duration value,
				@NonNull String description) {
			requireNonNull(value);
			if (value.isZero() || value.isNegative())
				throw new IllegalArgumentException(description + " must be positive.");
			try {
				if (value.toNanos() < 1L)
					throw new IllegalArgumentException(
							description + " must be positive.");
			} catch (ArithmeticException exception) {
				throw new IllegalArgumentException(
						description + " must fit in a signed nanosecond duration.",
						exception);
			}
			return value;
		}

		private static int requirePositiveInteger(int value,
				@NonNull String description) {
			if (value < 1)
				throw new IllegalArgumentException(description + " must be positive.");
			return value;
		}
	}

	private static int requirePort(int port) {
		if (port < 0 || port > 65_535)
			throw new IllegalArgumentException("port must be between 0 and 65535");
		return port;
	}
}
