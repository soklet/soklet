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

import com.soklet.internal.mcp.protocol.McpSubscriptionEventSource.Event;
import com.soklet.CallbackRegistration;
import com.soklet.CancelationToken;
import com.soklet.CorsAuthorizer;
import com.soklet.McpAdmissionDecision;
import com.soklet.McpAdmissionIdentity;
import com.soklet.McpClientCapability;
import com.soklet.McpEndpoint;
import com.soklet.McpImplementation;
import com.soklet.McpInputRequest;
import com.soklet.McpInputRequiredResult;
import com.soklet.McpInputResponses;
import com.soklet.McpJsonArray;
import com.soklet.McpJsonBoolean;
import com.soklet.McpJsonNull;
import com.soklet.McpJsonNumber;
import com.soklet.McpJsonObject;
import com.soklet.McpJsonString;
import com.soklet.McpJsonValue;
import com.soklet.McpLocalizationContext;
import com.soklet.McpInvocationFeatures;
import com.soklet.McpRequestContext;
import com.soklet.McpRequestId;
import com.soklet.McpRequestOutcome;
import com.soklet.McpProtocolVersion;
import com.soklet.McpTask;
import com.soklet.McpTaskEventPublisher;
import com.soklet.McpTaskNotFoundException;
import com.soklet.McpAdmissionRejection;
import com.soklet.McpRequestStateMode;
import com.soklet.McpRequestStateProtectionException;
import com.soklet.McpSimulation;
import com.soklet.McpSimulationOptions;
import com.soklet.McpSessionConfig;
import com.soklet.McpSessionTransportAdmissionContext;
import com.soklet.McpSessionTransportAdmissionController;
import com.soklet.McpSessionTransportAdmissionDecision;
import com.soklet.McpStreamTerminationReason;
import com.soklet.McpSubscriptionConfig;
import com.soklet.McpSubscriptionAuthorizer;
import com.soklet.McpSubscriptionEvent;
import com.soklet.McpSubscriptionEventPublisher;
import com.soklet.McpSubscriptionEventRegistration;
import com.soklet.McpSubscriptionNotificationType;
import com.soklet.Request;
import com.soklet.StreamTerminationReason;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Internal bridge between Soklet's public MCP server and the package-private
 * protocol runtime. This is not an application extension point.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpServerRuntimeBridge {
	/** Construction and transport share the same bounded policy-header validator. */
	public static void validateAdmissionRejectionHeaders(
			@NonNull Map<@NonNull String, ? extends @NonNull List<@NonNull String>> headers) {
		McpHttpServerRuntime.validateAdmissionRejectionHeaders(headers);
	}

	@NonNull
	private static final String TASKS_EXTENSION_IDENTIFIER =
			"io.modelcontextprotocol/tasks";
	private static final @NonNull String SKILLS_EXTENSION_IDENTIFIER =
			"io.modelcontextprotocol/skills";
	@NonNull
	private static final McpJsonCodec CANONICAL_JSON_CODEC =
			new McpJsonCodec(McpJsonLimits.productionDefaults());
	@NonNull
	private static final CancelationToken INACTIVE_CANCELATION_TOKEN =
			new CancelationToken() {
				@Override
				@NonNull
				public Boolean isCanceled() {
					return false;
				}

				@Override
				@NonNull
				public Optional<@NonNull StreamTerminationReason>
				getCancelationReason() {
					return Optional.empty();
				}

				@Override
				@NonNull
				public Optional<@NonNull Throwable> getCancelationCause() {
					return Optional.empty();
				}

				@Override
				@NonNull
				public CallbackRegistration onCancel(@NonNull Runnable callback) {
					requireNonNull(callback);
					return () -> {};
				}
			};
	@NonNull
	private final McpHttpServerRuntime runtime;
	@NonNull
	private final List<@NonNull LocalizedEndpointInvalidation>
			localizedEndpointInvalidations;
	@NonNull
	private final List<@NonNull EndpointPlan> executableEndpointPlans;

	/**
	 * Internal public-package projection of the legacy MCP listener hardening
	 * controls. It is carried as one value so compatibility constructors can keep
	 * using the reviewed transport defaults.
	 */
	public record HttpTransportPlan(@NonNull Duration requestHeaderTimeout,
			@NonNull Duration requestBodyTimeout, int readBufferSize,
			int maximumRequestBodyBytes, int maximumHeaderCount,
			int maximumHeaderBytes, int maximumRequestTargetBytes,
			int maximumConnections, int protocolExecutorConcurrency, int protocolExecutorQueueCapacity) {
		private static final int HTTP_FRAMING_ALLOWANCE_BYTES = 1_024;

		public HttpTransportPlan(@NonNull Duration requestHeaderTimeout,
				@NonNull Duration requestBodyTimeout, int readBufferSize,
				int maximumRequestBodyBytes, int maximumHeaderCount,
				int maximumHeaderBytes, int maximumRequestTargetBytes, int maximumConnections) {
			this(requestHeaderTimeout, requestBodyTimeout, readBufferSize, maximumRequestBodyBytes,
					maximumHeaderCount, maximumHeaderBytes, maximumRequestTargetBytes, maximumConnections, 32, 128);
		}

		public HttpTransportPlan {
			requireNonNull(requestHeaderTimeout);
			requireNonNull(requestBodyTimeout);
			if (requestHeaderTimeout.isZero() || requestHeaderTimeout.isNegative()
					|| requestBodyTimeout.isZero() || requestBodyTimeout.isNegative())
				throw new IllegalArgumentException(
						"MCP transport read timeouts must be positive.");
			try {
				if (requestHeaderTimeout.toNanos() < 1L
						|| requestBodyTimeout.toNanos() < 1L)
					throw new IllegalArgumentException(
							"MCP transport read timeouts must be positive.");
			} catch (ArithmeticException exception) {
				throw new IllegalArgumentException(
						"MCP transport read timeouts must fit in signed nanoseconds.",
						exception);
			}
			if (readBufferSize < 1 || maximumRequestBodyBytes < 1
					|| maximumHeaderCount < 1 || maximumHeaderBytes < 1
					|| maximumRequestTargetBytes < 1 || maximumConnections < 0)
				throw new IllegalArgumentException(
						"MCP transport byte and count limits must be positive; maximum connections may be zero.");
			if (protocolExecutorConcurrency < 1 || protocolExecutorQueueCapacity < 1)
				throw new IllegalArgumentException("MCP protocol executor limits must be positive.");
			if (maximumRequestBodyBytes
					> McpJsonLimits.maximumSupported().maximumInputBytes())
				throw new IllegalArgumentException(
						"MCP maximum request size exceeds the reviewed JSON input ceiling.");
			maximumAggregateRequestBytes(maximumRequestBodyBytes,
					maximumHeaderBytes, maximumRequestTargetBytes);
		}

		@NonNull
		static HttpTransportPlan productionDefaults() {
			McpHttpTransportConfiguration defaults =
					McpHttpTransportConfiguration.productionDefaults(0);
			return new HttpTransportPlan(defaults.requestHeaderTimeout(),
					defaults.requestBodyTimeout(), defaults.readBufferSize(),
					defaults.maximumRequestBodyBytes(), defaults.maximumHeaderCount(),
					defaults.maximumHeaderBytes(), defaults.maximumRequestTargetBytes(),
					defaults.maximumConnections());
		}

		int maximumAggregateRequestBytes() {
			return maximumAggregateRequestBytes(maximumRequestBodyBytes,
					maximumHeaderBytes, maximumRequestTargetBytes);
		}

		@NonNull
		McpJsonLimits jsonLimits() {
			McpJsonLimits defaults = McpJsonLimits.productionDefaults();
			return new McpJsonLimits(maximumRequestBodyBytes,
					defaults.maximumNestingDepth(),
					defaults.maximumTokenLengthInCharacters(),
					defaults.maximumStringLengthInCharacters(),
					defaults.maximumNumberLengthInCharacters(),
					defaults.maximumExponentMagnitude(),
					defaults.maximumNodeCount(), defaults.maximumOutputBytes());
		}

		private static int maximumAggregateRequestBytes(int requestBytes,
				int headerBytes, int requestTargetBytes) {
			long aggregate = (long) requestBytes + headerBytes
					+ requestTargetBytes + HTTP_FRAMING_ALLOWANCE_BYTES;
			if (aggregate > Integer.MAX_VALUE)
				throw new IllegalArgumentException(
						"The combined MCP request limits exceed the supported aggregate size.");
			return (int) aggregate;
		}
	}

	/**
	 * Internal public-package bridge for method-specific input-request parameter
	 * validation.
	 */
	public static void requireValidInputRequestParams(
			com.soklet.@NonNull McpInputRequestDeclaration declaration,
			com.soklet.@NonNull McpJsonObject params) {
		McpEmbeddedInputRequest.fromDeclaration(
				toInternal(requireNonNull(declaration)),
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(requireNonNull(params)));
	}

	/**
	 * Internal public-package bridge for correlating an input response with its
	 * declared MCP response-union branch.
	 */
	public static boolean matchesInputResponse(
			com.soklet.@NonNull McpInputRequestDeclaration declaration,
			com.soklet.@NonNull McpJsonValue inputResponse) {
		com.soklet.internal.mcp.protocol.McpJsonValue internalResponse;
		try {
			internalResponse = toInternal(requireNonNull(inputResponse));
		} catch (IllegalArgumentException exception) {
			return false;
		}
		return McpInputResponseValidator.matches(
				toInternal(requireNonNull(declaration)), internalResponse);
	}

	/**
	 * Creates a discovery-only listener projection.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer) {
		this(host, port, publicEndpoint, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured, admissionAdapter,
				startupDiagnosticConsumer, throwable -> {});
	}

	/**
	 * Creates a discovery-only listener projection with runtime-failure reporting.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer) {
		this(host, port,
				List.of(singletonEndpointPlan(publicEndpoint, List.of(), List.of(),
						List.of(), Optional.empty())),
				allowedHosts, requireOrigin, corsAuthorizer,
				corsAuthorizerExplicitlyConfigured, admissionAdapter, Optional.empty(),
				com.soklet.McpUnknownMirroredHeaderPolicy.IGNORE,
				Optional.empty(),
				McpApplicationExecutionConfiguration.productionDefaults()
						.handlerConcurrency(),
				McpApplicationExecutionConfiguration.productionDefaults()
						.handlerQueueCapacity(),
				McpApplicationExecutionConfiguration.productionDefaults()
						.requestDeadline(),
				Optional.empty(), startupDiagnosticConsumer,
				unexpectedTerminationConsumer, Optional.empty(), Optional.empty());
	}

	/**
	 * Creates a listener projection from immutable executable tool plans.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			@NonNull List<@NonNull ToolPlan> toolPlans,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port, publicEndpoint, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter, toolPlans, List.of(),
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter);
	}

	/**
	 * Creates a listener projection from immutable executable tool and prompt
	 * plans.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			@NonNull List<@NonNull ToolPlan> toolPlans,
			@NonNull List<@NonNull PromptPlan> promptPlans,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port, publicEndpoint, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured, admissionAdapter,
				requestRateLimitAdapter, toolPlans, promptPlans, List.of(),
				Optional.empty(), startupDiagnosticConsumer,
				unexpectedTerminationConsumer, requestObservationAdapter);
	}

	/**
	 * Creates a listener projection from all immutable Phase 4 operation plans.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			@NonNull List<@NonNull ToolPlan> toolPlans,
			@NonNull List<@NonNull PromptPlan> promptPlans,
			@NonNull List<@NonNull ResourcePlan> resourcePlans,
			@NonNull Optional<@NonNull ResourceListPlan> resourceListPlan,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port, publicEndpoint, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured, admissionAdapter,
				requestRateLimitAdapter, toolPlans, promptPlans, resourcePlans,
				resourceListPlan,
				McpApplicationExecutionConfiguration.productionDefaults()
						.handlerConcurrency(),
				McpApplicationExecutionConfiguration.productionDefaults()
						.handlerQueueCapacity(),
				McpApplicationExecutionConfiguration.productionDefaults()
						.requestDeadline(),
				Optional.empty(), startupDiagnosticConsumer,
				unexpectedTerminationConsumer, requestObservationAdapter);
	}

	/**
	 * Creates a listener projection with explicit application-execution bounds.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			@NonNull List<@NonNull ToolPlan> toolPlans,
			@NonNull List<@NonNull PromptPlan> promptPlans,
			@NonNull List<@NonNull ResourcePlan> resourcePlans,
			@NonNull Optional<@NonNull ResourceListPlan> resourceListPlan,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port,
				List.of(singletonEndpointPlan(publicEndpoint, toolPlans, promptPlans,
						resourcePlans, resourceListPlan)),
				allowedHosts, requireOrigin, corsAuthorizer,
				corsAuthorizerExplicitlyConfigured, admissionAdapter,
				requestRateLimitAdapter, requestHandlerConcurrency,
				requestHandlerQueueCapacity, requestTimeout,
				requestHandlerExecutorServiceSupplier, startupDiagnosticConsumer,
				unexpectedTerminationConsumer, requestObservationAdapter);
	}

	@NonNull
	private static EndpointPlan singletonEndpointPlan(
			@NonNull McpEndpoint publicEndpoint,
			@NonNull List<@NonNull ToolPlan> toolPlans,
			@NonNull List<@NonNull PromptPlan> promptPlans,
			@NonNull List<@NonNull ResourcePlan> resourcePlans,
			@NonNull Optional<@NonNull ResourceListPlan> resourceListPlan) {
		requireNonNull(resourceListPlan);
		return new EndpointPlan(publicEndpoint, toolPlans, promptPlans,
				resourcePlans,
				resourceListPlan.orElseGet(ResourceListPlan::staticDefaults));
	}

	/**
	 * Creates one listener projection from immutable endpoint plans with
	 * admitted-request context and observation.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				com.soklet.McpUnknownMirroredHeaderPolicy.IGNORE,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter);
	}

	/**
	 * Creates one listener projection from immutable endpoint plans with an
	 * explicit unknown mirrored-header policy.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy, Optional.empty(),
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				Optional.of(requireNonNull(requestObservationAdapter)),
				Optional.empty());
	}

	/**
	 * Creates one listener projection with explicit mirrored-header policy and
	 * bounded name diagnostics.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				nameDiagnosticConsumer(unknownMirroredHeaderNameDiagnostics,
						unknownMirroredHeaderNameDiagnosticConsumer),
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				Optional.of(requireNonNull(requestObservationAdapter)),
				Optional.empty());
	}

	/**
	 * Creates one production listener projection with protected request state.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				nameDiagnosticConsumer(unknownMirroredHeaderNameDiagnostics,
						unknownMirroredHeaderNameDiagnosticConsumer),
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				Optional.of(requireNonNull(requestObservationAdapter)),
				requireNonNull(requestStateProtectionPlan));
	}

	/**
	 * Creates one production listener projection with protected request state
	 * and the exact configured response-stream and subscription bounds.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			int streamQueueCapacity, @NonNull Duration writeTimeout,
			@NonNull Duration keepAliveInterval, @NonNull Duration shutdownTimeout,
			int maximumSubscriptionsPerPartition,
			@NonNull Duration maximumSubscriptionDuration) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				unknownMirroredHeaderNameDiagnostics,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter, requestStateProtectionPlan,
				streamQueueCapacity, writeTimeout, keepAliveInterval,
				shutdownTimeout, maximumSubscriptionsPerPartition,
				maximumSubscriptionDuration,
				McpApplicationExecutionObserver.disabledInstance());
	}

	/**
	 * Creates one production listener projection with application-execution
	 * observation.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			int streamQueueCapacity, @NonNull Duration writeTimeout,
			@NonNull Duration keepAliveInterval, @NonNull Duration shutdownTimeout,
			int maximumSubscriptionsPerPartition,
			@NonNull Duration maximumSubscriptionDuration,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				unknownMirroredHeaderNameDiagnostics,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter, requestStateProtectionPlan,
				streamQueueCapacity, writeTimeout, keepAliveInterval,
				shutdownTimeout, maximumSubscriptionsPerPartition,
				maximumSubscriptionDuration, applicationExecutionObserver,
				LifecycleAdapter.disabledInstance());
	}

	/**
	 * Creates one production listener projection with common lifecycle
	 * admission and termination signaling.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			int streamQueueCapacity, @NonNull Duration writeTimeout,
			@NonNull Duration keepAliveInterval,
			int maximumSubscriptionsPerPartition,
			@NonNull Duration maximumSubscriptionDuration,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver,
			@NonNull LifecycleAdapter lifecycleAdapter) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				unknownMirroredHeaderNameDiagnostics,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter, requestStateProtectionPlan,
				streamQueueCapacity, writeTimeout, keepAliveInterval,
				McpSubscriptionRuntimeConfiguration.productionDefaults()
						.shutdownTimeout(),
				maximumSubscriptionsPerPartition, maximumSubscriptionDuration,
				applicationExecutionObserver, lifecycleAdapter);
	}

	/**
	 * Creates one production listener projection with common lifecycle signaling
	 * and the exact public HTTP hardening controls.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			int streamQueueCapacity, @NonNull Duration writeTimeout,
			@NonNull Duration keepAliveInterval,
			int maximumSubscriptionsPerPartition,
			@NonNull Duration maximumSubscriptionDuration,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver,
			@NonNull LifecycleAdapter lifecycleAdapter,
			@NonNull HttpTransportPlan httpTransportPlan) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				nameDiagnosticConsumer(unknownMirroredHeaderNameDiagnostics,
						unknownMirroredHeaderNameDiagnosticConsumer),
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				Optional.of(requireNonNull(requestObservationAdapter)),
				requireNonNull(requestStateProtectionPlan),
				new McpSubscriptionRuntimeConfiguration(streamQueueCapacity,
						writeTimeout, keepAliveInterval,
						McpSubscriptionRuntimeConfiguration.productionDefaults()
								.shutdownTimeout(),
						maximumSubscriptionsPerPartition,
						maximumSubscriptionDuration),
				requireNonNull(applicationExecutionObserver),
				requireNonNull(lifecycleAdapter),
				requireNonNull(httpTransportPlan));
	}

	/**
	 * Creates one production listener projection with the exact public stream,
	 * subscription-authorization, lifecycle, and HTTP hardening controls.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			int streamQueueCapacity, @NonNull Duration writeTimeout,
			@NonNull Duration keepAliveInterval,
			int maximumSubscriptionsPerPartition,
			@NonNull Duration maximumSubscriptionDuration,
			@NonNull Duration subscriptionCatalogProjectionTimeout,
			@NonNull Duration subscriptionAuthorizationTimeout,
			@NonNull Duration maximumSubscriptionAuthorizationDuration,
			@NonNull McpSubscriptionAuthorizer subscriptionAuthorizer,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver,
			@NonNull LifecycleAdapter lifecycleAdapter,
			@NonNull HttpTransportPlan httpTransportPlan) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				nameDiagnosticConsumer(unknownMirroredHeaderNameDiagnostics,
						unknownMirroredHeaderNameDiagnosticConsumer),
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				Optional.of(requireNonNull(requestObservationAdapter)),
				requireNonNull(requestStateProtectionPlan),
				new McpSubscriptionRuntimeConfiguration(streamQueueCapacity,
						writeTimeout, keepAliveInterval,
						McpSubscriptionRuntimeConfiguration.productionDefaults()
								.shutdownTimeout(),
						maximumSubscriptionsPerPartition,
						maximumSubscriptionDuration,
						subscriptionCatalogProjectionTimeout,
						subscriptionAuthorizationTimeout,
						maximumSubscriptionAuthorizationDuration,
						Optional.of(requireNonNull(subscriptionAuthorizer))),
				requireNonNull(applicationExecutionObserver),
				requireNonNull(lifecycleAdapter),
				requireNonNull(httpTransportPlan));
	}

	/**
	 * Deterministic compatibility seam for direct internal runtime tests.  The
	 * explicit timeout is not consulted by common-lifecycle quiesce, force, or
	 * proof observation, which receive the owner's fixed absolute boundaries.
	 */
	public McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			boolean unknownMirroredHeaderNameDiagnostics,
			@NonNull BiConsumer<@NonNull String, @NonNull String>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull RequestObservationAdapter requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			int streamQueueCapacity, @NonNull Duration writeTimeout,
			@NonNull Duration keepAliveInterval, @NonNull Duration shutdownTimeout,
			int maximumSubscriptionsPerPartition,
			@NonNull Duration maximumSubscriptionDuration,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver,
			@NonNull LifecycleAdapter lifecycleAdapter) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				nameDiagnosticConsumer(unknownMirroredHeaderNameDiagnostics,
						unknownMirroredHeaderNameDiagnosticConsumer),
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				Optional.of(requireNonNull(requestObservationAdapter)),
				requireNonNull(requestStateProtectionPlan),
				new McpSubscriptionRuntimeConfiguration(streamQueueCapacity,
						writeTimeout, keepAliveInterval, shutdownTimeout,
						maximumSubscriptionsPerPartition,
						maximumSubscriptionDuration),
				requireNonNull(applicationExecutionObserver),
				requireNonNull(lifecycleAdapter),
				HttpTransportPlan.productionDefaults());
	}

	/** One localization-enabled endpoint's invalidation publication handle. */
	private record LocalizedEndpointInvalidation(
			@NonNull McpLocalizationCatalogEventPublisher publisher,
			McpSubscriptionEventSource.Event.@NonNull LocalizationCatalogsChanged
					event) {
		private LocalizedEndpointInvalidation {
			requireNonNull(publisher);
			requireNonNull(event);
		}
	}

	@NonNull
	private final Object localizationInvalidationLock = new Object();

	/**
	 * Publishes one coarse framework catalog invalidation per localized
	 * endpoint to the active runtime generation's eligible streams.
	 * <p>
	 * The lock is the control plane's single linearization point: the call
	 * returns once the current generation has accepted or coalesced the
	 * invalidation, not when clients observe it. With no active listener or
	 * simulator generation there are no subscribed listeners, so the call is a
	 * delivery no-op exactly as the reload contract requires.
	 */
	public void publishLocalizationCatalogInvalidation() {
		synchronized (localizationInvalidationLock) {
			for (LocalizedEndpointInvalidation invalidation
					: localizedEndpointInvalidations)
				invalidation.publisher().publish(invalidation.event());
		}
	}

	/**
	 * Fences local subscription delivery and schedules fresh authorization checks.
	 * Returning does not wait for application callbacks or client delivery.
	 */
	public void reconcileSubscriptions() {
		this.runtime.reconcileSubscriptions();
	}

	/** Signals metric delivery after a deferral or an in-flight collector ends. */
	public void scheduleTransportMetricsDrain() {
		this.runtime.scheduleTransportMetricsDrain();
	}

	@NonNull
	private static Optional<@NonNull BiConsumer<@NonNull String, @NonNull String>>
			nameDiagnosticConsumer(boolean enabled,
					@NonNull BiConsumer<@NonNull String, @NonNull String> consumer) {
		requireNonNull(consumer);
		return enabled ? Optional.of(consumer) : Optional.empty();
	}

	private McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			@NonNull Optional<@NonNull BiConsumer<@NonNull String, @NonNull String>>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull Optional<@NonNull RequestObservationAdapter>
					requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter, requestStateProtectionPlan,
				McpSubscriptionRuntimeConfiguration.productionDefaults());
	}

	private McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			@NonNull Optional<@NonNull BiConsumer<@NonNull String, @NonNull String>>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull Optional<@NonNull RequestObservationAdapter>
					requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			@NonNull McpSubscriptionRuntimeConfiguration
					subscriptionRuntimeConfiguration) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter, requestStateProtectionPlan,
				subscriptionRuntimeConfiguration,
				McpApplicationExecutionObserver.disabledInstance());
	}

	private McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			@NonNull Optional<@NonNull BiConsumer<@NonNull String, @NonNull String>>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull Optional<@NonNull RequestObservationAdapter>
					requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			@NonNull McpSubscriptionRuntimeConfiguration
					subscriptionRuntimeConfiguration,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver) {
		this(host, port, endpointPlans, allowedHosts, requireOrigin,
				corsAuthorizer, corsAuthorizerExplicitlyConfigured,
				admissionAdapter, requestRateLimitAdapter,
				unknownMirroredHeaderPolicy,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestHandlerConcurrency, requestHandlerQueueCapacity,
				requestTimeout, requestHandlerExecutorServiceSupplier,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				requestObservationAdapter, requestStateProtectionPlan,
				subscriptionRuntimeConfiguration, applicationExecutionObserver,
				LifecycleAdapter.disabledInstance(),
				HttpTransportPlan.productionDefaults());
	}

	private McpServerRuntimeBridge(@NonNull String host, int port,
			@NonNull List<@NonNull EndpointPlan> endpointPlans,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy
					unknownMirroredHeaderPolicy,
			@NonNull Optional<@NonNull BiConsumer<@NonNull String, @NonNull String>>
					unknownMirroredHeaderNameDiagnosticConsumer,
			int requestHandlerConcurrency, int requestHandlerQueueCapacity,
			@NonNull Duration requestTimeout,
			@NonNull Optional<@NonNull Supplier<@NonNull ExecutorService>>
					requestHandlerExecutorServiceSupplier,
			@NonNull Consumer<@NonNull String> startupDiagnosticConsumer,
			@NonNull Consumer<@NonNull Throwable> unexpectedTerminationConsumer,
			@NonNull Optional<@NonNull RequestObservationAdapter>
					requestObservationAdapter,
			@NonNull Optional<@NonNull RequestStateProtectionPlan>
					requestStateProtectionPlan,
			@NonNull McpSubscriptionRuntimeConfiguration
					subscriptionRuntimeConfiguration,
			@NonNull McpApplicationExecutionObserver applicationExecutionObserver,
			@NonNull LifecycleAdapter lifecycleAdapter,
			@NonNull HttpTransportPlan httpTransportPlan) {
		requireNonNull(host);
		List<EndpointPlan> immutableEndpointPlans =
				List.copyOf(requireNonNull(endpointPlans));
		this.executableEndpointPlans = immutableEndpointPlans;
		requireNonNull(allowedHosts);
		requireNonNull(corsAuthorizer);
		requireNonNull(admissionAdapter);
		requireNonNull(requestRateLimitAdapter);
		requireNonNull(unknownMirroredHeaderPolicy);
		requireNonNull(unknownMirroredHeaderNameDiagnosticConsumer);
		requireNonNull(requestTimeout);
		requireNonNull(requestHandlerExecutorServiceSupplier);
		requireNonNull(startupDiagnosticConsumer);
		requireNonNull(unexpectedTerminationConsumer);
		requireNonNull(requestObservationAdapter);
		requireNonNull(requestStateProtectionPlan);
		requireNonNull(subscriptionRuntimeConfiguration);
		requireNonNull(applicationExecutionObserver);
		requireNonNull(httpTransportPlan);
		McpFrameworkRequestStateRuntime requestStateRuntime =
				new McpFrameworkRequestStateRuntime(requestStateProtectionPlan,
						Clock.systemUTC());

		List<LocalizedEndpointInvalidation> localizedEndpointInvalidations =
				new ArrayList<>();
		List<McpHttpEndpointBinding> endpointBindings = immutableEndpointPlans.stream()
				.map(endpointPlan -> toEndpointBinding(endpointPlan, allowedHosts,
						requireOrigin, corsAuthorizer,
						corsAuthorizerExplicitlyConfigured, admissionAdapter,
						requestRateLimitAdapter,
						toInternal(unknownMirroredHeaderPolicy),
						requestObservationAdapter, requestStateRuntime,
						localizedEndpointInvalidations))
				.toList();
		this.localizedEndpointInvalidations =
				List.copyOf(localizedEndpointInvalidations);
		McpHttpTransportConfiguration defaults =
				McpHttpTransportConfiguration.productionDefaults(port);
		McpHttpTransportConfiguration transport = new McpHttpTransportConfiguration(
				host, port, defaults.selectorResolution(),
				httpTransportPlan.requestHeaderTimeout(),
				httpTransportPlan.requestBodyTimeout(),
				subscriptionRuntimeConfiguration.writeTimeout(),
				subscriptionRuntimeConfiguration.keepAliveInterval(),
				subscriptionRuntimeConfiguration.shutdownTimeout(),
				httpTransportPlan.readBufferSize(), defaults.acceptBacklog(),
				httpTransportPlan.maximumAggregateRequestBytes(),
				httpTransportPlan.maximumRequestBodyBytes(),
				httpTransportPlan.maximumHeaderCount(),
				httpTransportPlan.maximumHeaderBytes(),
				httpTransportPlan.maximumRequestTargetBytes(),
				httpTransportPlan.maximumConnections(),
				defaults.connectionWriterConcurrency(),
				httpTransportPlan.protocolExecutorConcurrency(),
				httpTransportPlan.protocolExecutorQueueCapacity(),
				subscriptionRuntimeConfiguration.streamQueueCapacity());
		McpApplicationExecutionConfiguration applicationConfiguration =
				new McpApplicationExecutionConfiguration(requestHandlerConcurrency,
						requestHandlerQueueCapacity, requestTimeout,
						McpApplicationExecutionConfiguration.productionDefaults()
								.timerResolution());
		McpApplicationHandlerExecutorFactory applicationExecutorFactory =
				requestHandlerExecutorServiceSupplier
						.<McpApplicationHandlerExecutorFactory>map(supplier ->
								ignoredConcurrency -> requireUsableExecutor(
										supplier.get()))
						.orElseGet(McpApplicationHandlerExecutorFactory::production);
		this.runtime = new McpHttpServerRuntime(transport, endpointBindings,
				httpTransportPlan.jsonLimits(), applicationConfiguration,
				McpApplicationClock.SYSTEM, applicationExecutorFactory,
				startupDiagnosticConsumer, unexpectedTerminationConsumer,
				unknownMirroredHeaderNameDiagnosticConsumer,
				requestStateRuntime, subscriptionRuntimeConfiguration,
				applicationExecutionObserver,
				requireNonNull(lifecycleAdapter));
	}

	/** Configures the explicitly selected 2025 session views before this listener starts. */
	public void configureLegacySessions(@NonNull Optional<com.soklet.@NonNull McpSessionConfig> sessionConfig) {
		requireNonNull(sessionConfig);
		Map<String, Set<String>> revisionsByPath = new LinkedHashMap<>();
		for (EndpointPlan endpointPlan : executableEndpointPlans) {
			Set<String> revisions = endpointPlan.endpoint().getSessionProtocolVersions().stream()
					.map(McpProtocolVersion::getWireValue).collect(java.util.stream.Collectors.toSet());
			if (!revisions.isEmpty())
				revisionsByPath.put(endpointPlan.endpoint().getPath(), Set.copyOf(revisions));
		}
		runtime.configureLegacySessions(sessionConfig, revisionsByPath,
				identity -> sessionConfig.orElseThrow().getOwnerKeyResolver().resolve(toPublic(identity)));
	}

	/** Configures HTTP-only legacy admission and the exact offered families before startup. */
	public void configureLegacySessionTransport(@NonNull Optional<@NonNull McpSessionConfig> sessionConfig) {
		requireNonNull(sessionConfig);
		Optional<McpSessionTransportAdmissionController> controller = sessionConfig
				.flatMap(McpSessionConfig::getTransportAdmissionController);
		Map<String, Map<String, Set<McpResourceNotificationType>>> familiesByPath = new LinkedHashMap<>();
		Map<String, McpEndpoint> endpointsByPath = new LinkedHashMap<>();
		for (EndpointPlan endpointPlan : this.executableEndpointPlans) {
			McpEndpoint endpoint = endpointPlan.endpoint();
			endpointsByPath.put(endpoint.getPath(), endpoint);
			Map<String, Set<McpResourceNotificationType>> familiesByRevision = new LinkedHashMap<>();
			for (McpProtocolVersion protocolVersion : endpoint.getSubscriptionProtocolVersions()) {
				if (protocolVersion == McpProtocolVersion.V2026_07_28)
					continue;
				if (sessionConfig.isEmpty() || controller.isEmpty()
						|| !endpoint.getSessionProtocolVersions().contains(protocolVersion))
					throw new IllegalStateException(
							"Legacy subscriptions require matching sessions and an HTTP admission controller "
									+ "(endpoint=" + endpoint.getPath() + ", revision=" + protocolVersion.getWireValue() + ").");
				Set<McpResourceNotificationType> families = legacySubscriptionFamilies(endpointPlan, protocolVersion);
				if (families.isEmpty())
					throw new IllegalStateException(
							"Legacy subscriptions require effective event-source notification families "
									+ "(endpoint=" + endpoint.getPath() + ", revision=" + protocolVersion.getWireValue() + ").");
				familiesByRevision.put(protocolVersion.getWireValue(), families);
			}
			if (!familiesByRevision.isEmpty())
				familiesByPath.put(endpoint.getPath(), Map.copyOf(familiesByRevision));
		}
		Optional<McpLegacySessionTransportAdmission> adapter = controller.map(configuredController ->
				(request, endpointPath, revision, offeredTypes, reauthorization, deadline, cancellation) -> {
					McpEndpoint endpoint = requireNonNull(endpointsByPath.get(endpointPath));
					McpProtocolVersion protocolVersion = McpProtocolVersion.fromWireValue(revision)
							.orElseThrow(() -> new IllegalArgumentException("Unsupported HTTP admission revision."));
					Set<McpSubscriptionNotificationType> publicTypes = EnumSet.noneOf(McpSubscriptionNotificationType.class);
					for (McpResourceNotificationType notificationType : offeredTypes)
						publicTypes.add(toPublicNotificationType(notificationType));
					McpSessionTransportAdmissionContext context = new DefaultSessionTransportAdmissionContext(
							request, endpoint, protocolVersion, Set.copyOf(publicTypes), reauthorization, deadline);
					McpInvocationFeatures features = McpInvocationFeatures.fromFeatures(Map.of(CancelationToken.class, cancellation));
					McpSessionTransportAdmissionDecision decision = requireNonNull(configuredController.admit(context, features),
							"The MCP HTTP admission controller returned null.");
					if (decision instanceof McpSessionTransportAdmissionDecision.Accepted accepted) {
						Set<McpResourceNotificationType> selectedTypes = EnumSet.noneOf(McpResourceNotificationType.class);
						for (McpSubscriptionNotificationType notificationType : accepted.getNotificationTypes())
							selectedTypes.add(toInternalNotificationType(notificationType));
						return new McpLegacySessionTransportAdmission.Accepted(toInternal(accepted.getIdentity()),
								accepted.getValidUntil(), selectedTypes);
					}
					McpAdmissionRejection rejection = ((McpSessionTransportAdmissionDecision.Rejected) decision).getRejection();
					return this.runtime.validatedLegacySessionTransportRejection(rejection.getStatusCode(), rejection.getHeaders());
				});
		this.runtime.configureLegacySessionTransport(adapter, familiesByPath);
	}

	@NonNull
	private static Set<@NonNull McpResourceNotificationType> legacySubscriptionFamilies(
			@NonNull EndpointPlan endpointPlan, @NonNull McpProtocolVersion protocolVersion) {
		McpEndpoint endpoint = endpointPlan.endpoint();
		Set<McpResourceNotificationType> families = EnumSet.noneOf(McpResourceNotificationType.class);
		endpoint.getSubscriptionConfig().ifPresent(config -> config.getNotificationTypes()
				.forEach(type -> families.add(toInternalNotificationType(type))));
		if ((families.contains(McpResourceNotificationType.RESOURCE_UPDATED)
				|| families.contains(McpResourceNotificationType.RESOURCES_LIST_CHANGED))
				&& !endpoint.getResourceListHandlerProtocolVersions().contains(protocolVersion)
				&& endpoint.getResourceRegistrations().stream().noneMatch(resource ->
						resource.getProtocolVersions().contains(protocolVersion)))
			throw new IllegalStateException(
					"Legacy resource notification families require a resource surface (endpoint="
							+ endpoint.getPath() + ", revision=" + protocolVersion.getWireValue() + ").");
		endpointPlan.catalogLocalizer().ifPresent(localizer -> {
			if (endpoint.getToolRegistrations().stream()
					.anyMatch(tool -> tool.getProtocolVersions().contains(protocolVersion)
							&& localizer.ownerSlotCount(McpRuntimeCatalogLocalizer.ResponseKind.TOOLS_LIST, tool.getName()) > 0))
				families.add(McpResourceNotificationType.TOOLS_LIST_CHANGED);
			if (endpoint.getPromptRegistrations().stream()
					.anyMatch(prompt -> prompt.getProtocolVersions().contains(protocolVersion)
							&& localizer.ownerSlotCount(McpRuntimeCatalogLocalizer.ResponseKind.PROMPTS_LIST, prompt.getName()) > 0))
				families.add(McpResourceNotificationType.PROMPTS_LIST_CHANGED);
			if (endpoint.getResourceRegistrations().stream().anyMatch(resource -> {
				if (!resource.getProtocolVersions().contains(protocolVersion))
					return false;
				if (resource.getAddressType() == com.soklet.McpResourceAddressType.URI)
					return !endpoint.getResourceListHandlerProtocolVersions().contains(protocolVersion)
							&& localizer.ownerSlotCount(McpRuntimeCatalogLocalizer.ResponseKind.RESOURCES_LIST,
									resource.getUri().orElseThrow().toString()) > 0;
				return localizer.ownerSlotCount(McpRuntimeCatalogLocalizer.ResponseKind.RESOURCE_TEMPLATES_LIST,
						resource.getUriTemplate().orElseThrow()) > 0;
			}))
				families.add(McpResourceNotificationType.RESOURCES_LIST_CHANGED);
		});
		return Set.copyOf(families);
	}

	private record DefaultSessionTransportAdmissionContext(@NonNull Request request, @NonNull McpEndpoint endpoint,
			@NonNull McpProtocolVersion protocolVersion, @NonNull Set<@NonNull McpSubscriptionNotificationType> notificationTypes,
			boolean reauthorization, @NonNull Instant deadline) implements McpSessionTransportAdmissionContext {
		private DefaultSessionTransportAdmissionContext {
			requireNonNull(request); requireNonNull(endpoint); requireNonNull(protocolVersion); requireNonNull(deadline);
			notificationTypes = Set.copyOf(requireNonNull(notificationTypes));
		}
		@Override @NonNull public Request getRequest() { return this.request; }
		@Override @NonNull public McpEndpoint getEndpoint() { return this.endpoint; }
		@Override @NonNull public McpProtocolVersion getProtocolVersion() { return this.protocolVersion; }
		@Override @NonNull public Set<@NonNull McpSubscriptionNotificationType> getNotificationTypes() { return this.notificationTypes; }
		@Override @NonNull public Boolean isReauthorization() { return this.reauthorization; }
		@Override @NonNull public Instant getDeadline() { return this.deadline; }
		@Override public @NonNull String toString() {
			return "DefaultSessionTransportAdmissionContext[request=<redacted>, endpoint=<redacted>, protocolVersion="
					+ protocolVersion.getWireValue() + ", notificationTypeCount=" + notificationTypes.size()
					+ ", reauthorization=" + reauthorization + ", deadline=<redacted>]";
		}
	}

	@NonNull
	private static McpResourceNotificationType toInternalNotificationType(@NonNull McpSubscriptionNotificationType notificationType) {
		return switch (notificationType) {
			case RESOURCES_LIST_CHANGED -> McpResourceNotificationType.RESOURCES_LIST_CHANGED;
			case RESOURCE_UPDATED -> McpResourceNotificationType.RESOURCE_UPDATED;
			case TOOLS_LIST_CHANGED -> McpResourceNotificationType.TOOLS_LIST_CHANGED;
			case PROMPTS_LIST_CHANGED -> McpResourceNotificationType.PROMPTS_LIST_CHANGED;
		};
	}

	@NonNull
	private static McpSubscriptionNotificationType toPublicNotificationType(@NonNull McpResourceNotificationType notificationType) {
		return switch (notificationType) {
			case RESOURCES_LIST_CHANGED -> McpSubscriptionNotificationType.RESOURCES_LIST_CHANGED;
			case RESOURCE_UPDATED -> McpSubscriptionNotificationType.RESOURCE_UPDATED;
			case TOOLS_LIST_CHANGED -> McpSubscriptionNotificationType.TOOLS_LIST_CHANGED;
			case PROMPTS_LIST_CHANGED -> McpSubscriptionNotificationType.PROMPTS_LIST_CHANGED;
		};
	}

	@NonNull
	private static McpHttpEndpointBinding toEndpointBinding(
			@NonNull EndpointPlan endpointPlan,
			@NonNull Set<@NonNull String> allowedHosts, boolean requireOrigin,
			@NonNull CorsAuthorizer corsAuthorizer,
			boolean corsAuthorizerExplicitlyConfigured,
			@NonNull AdmissionAdapter admissionAdapter,
			@NonNull Optional<@NonNull RateLimitAdapter> requestRateLimitAdapter,
			@NonNull McpUnknownMirroredHeaderPolicy unknownMirroredHeaderPolicy,
			@NonNull Optional<@NonNull RequestObservationAdapter>
					requestObservationAdapter,
			@NonNull McpFrameworkRequestStateRuntime requestStateRuntime,
			@NonNull List<@NonNull LocalizedEndpointInvalidation>
					localizedEndpointInvalidations) {
		requireNonNull(endpointPlan);
		requireNonNull(requestStateRuntime);
		McpEndpoint publicEndpoint = endpointPlan.endpoint();
		McpImplementation publicInformation = publicEndpoint.getServerInfo();
		McpImplementationMetadata implementation = new McpImplementationMetadata(
				publicInformation.getName(), publicInformation.getVersion(),
				publicInformation.getTitle(), publicInformation.getDescription(),
				publicInformation.getWebsiteUrl(), List.of(),
				com.soklet.internal.mcp.protocol.McpJsonObject.empty());
		McpNormalizedEndpoint.Builder endpointBuilder =
				McpNormalizedEndpoint.withServerInformation(implementation)
						.serverInformationIncluded(
								publicEndpoint.isServerInfoIncluded());
		endpointBuilder.completionSupported(
				!endpointPlan.completionPlans().isEmpty());
		if (endpointPlan.tasksSupported())
			endpointBuilder.serverExtension(TASKS_EXTENSION_IDENTIFIER,
					com.soklet.internal.mcp.protocol.McpJsonObject.empty());
		endpointPlan.skillsPlan().ifPresent(plan -> {
			endpointBuilder.skillsPlan(plan);
			endpointBuilder.serverExtension(SKILLS_EXTENSION_IDENTIFIER,
					com.soklet.internal.mcp.protocol.McpJsonObject.empty());
		});
		endpointPlan.catalogAccessAdapter()
				.ifPresent(endpointBuilder::catalogAccessAdapter);
		publicEndpoint.getInstructions().ifPresent(endpointBuilder::instructions);
		Set<McpResourceNotificationType> notificationTypes =
				EnumSet.noneOf(McpResourceNotificationType.class);
		boolean subscriptionsEnabled = !publicEndpoint
				.getSubscriptionProtocolVersions().isEmpty();
		Optional<McpSubscriptionEventSource> resourceSubscriptionEventSource =
				(subscriptionsEnabled ? publicEndpoint.getSubscriptionConfig()
						: Optional.<McpSubscriptionConfig>empty()).map(configuration -> {
					for (McpSubscriptionNotificationType notificationType
							: configuration.getNotificationTypes())
						notificationTypes.add(switch (notificationType) {
								case RESOURCES_LIST_CHANGED ->
										McpResourceNotificationType.RESOURCES_LIST_CHANGED;
								case RESOURCE_UPDATED ->
										McpResourceNotificationType.RESOURCE_UPDATED;
								case TOOLS_LIST_CHANGED ->
										McpResourceNotificationType.TOOLS_LIST_CHANGED;
								case PROMPTS_LIST_CHANGED ->
										McpResourceNotificationType.PROMPTS_LIST_CHANGED;
							});
					return toInternal(configuration);
				});
		Optional<McpSubscriptionEventSource> taskSubscriptionEventSource =
				(publicEndpoint.getSubscriptionProtocolVersions().contains(McpProtocolVersion.V2026_07_28)
						? endpointPlan.taskManagerAdapter()
						: Optional.<TaskManagerAdapter>empty())
						.flatMap(TaskManagerAdapter::taskEventPublisher)
						.map(McpServerRuntimeBridge::toInternal);
		List<McpSubscriptionEventSource> subscriptionEventSources =
				new ArrayList<>();
		resourceSubscriptionEventSource.ifPresent(
				subscriptionEventSources::add);
		taskSubscriptionEventSource.ifPresent(subscriptionEventSources::add);
		if (subscriptionsEnabled && endpointPlan.catalogLocalizer().isPresent()) {
			// The framework publisher is an endpoint-local supplemental source that
			// rides the same generation, filter, coalescing, and shutdown machinery as
			// application resource and task publishers.
			Set<McpRuntimeCatalogLocalizer.ResponseKind> localizedKinds =
					endpointPlan.catalogLocalizer().orElseThrow()
							.localizedResponseKinds();
			McpLocalizationCatalogEventPublisher frameworkPublisher =
					new McpLocalizationCatalogEventPublisher();
			subscriptionEventSources.add(new McpSubscriptionEventSource(
					frameworkPublisher,
					McpSubscriptionEventSource.SourceType.FRAMEWORK,
					frameworkPublisher::subscribe));
			localizedEndpointInvalidations.add(new LocalizedEndpointInvalidation(
					frameworkPublisher,
					new McpSubscriptionEventSource.Event.LocalizationCatalogsChanged(
							localizedKinds.contains(McpRuntimeCatalogLocalizer
									.ResponseKind.TOOLS_LIST),
							localizedKinds.contains(McpRuntimeCatalogLocalizer
									.ResponseKind.PROMPTS_LIST),
							localizedKinds.contains(McpRuntimeCatalogLocalizer
									.ResponseKind.RESOURCES_LIST)
									|| localizedKinds.contains(
											McpRuntimeCatalogLocalizer.ResponseKind
													.RESOURCE_TEMPLATES_LIST))));
		}
		if (!subscriptionEventSources.isEmpty())
			endpointBuilder.subscriptionConfig(
					new McpNormalizedSubscriptionConfiguration(notificationTypes,
							taskSubscriptionEventSource.isPresent(),
							endpointPlan.catalogLocalizer().isPresent()));

		Map<String, McpApplicationToolRoute> toolRoutes = new LinkedHashMap<>();
		for (ToolPlan toolPlan : endpointPlan.toolPlans()) {
			McpInputRequestPlan inputRequestPlan = toInternalInputRequestPlan(
					toolPlan.inputRequestDeclarations());
			McpNormalizedToolDescriptor descriptor = new McpNormalizedToolDescriptor(
					toolPlan.name(),
					(com.soklet.internal.mcp.protocol.McpJsonObject)
							toInternal(toolPlan.inputSchemaDocument()),
					toolPlan.outputSchemaDocument().map(value ->
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(value)),
					(com.soklet.internal.mcp.protocol.McpJsonObject)
							toInternal(toolPlan.descriptorFields()),
					(com.soklet.internal.mcp.protocol.McpJsonObject)
							toInternal(toolPlan.metadata()));
			endpointBuilder.tool(McpNormalizedOperation.tool(
					descriptor, inputRequestPlan, toolPlan.mirroredHeaderPlan()));
			McpRateLimiter internalToolRateLimiter = context ->
					toInternalRateLimitDecision(requireNonNull(
							toolPlan.toolRateLimitAdapter().acquire(
									toRateLimitInput(context, publicEndpoint)),
							"The MCP tool rate limiter returned null."));
			McpApplicationToolRoute route = new McpApplicationToolRoute(
					invocation -> invokeTool(toolPlan, inputRequestPlan, invocation,
							publicEndpoint, requestStateRuntime),
					internalToolRateLimiter, inputRequestPlan,
					toolPlan.requestStateMode(), toolPlan.taskRequired());
			if (toolRoutes.putIfAbsent(toolPlan.name(), route) != null)
				throw new IllegalArgumentException(
						"Duplicate tool plan '" + toolPlan.name() + "'.");
		}

		Map<String, McpApplicationPromptRoute> promptRoutes = new LinkedHashMap<>();
		for (PromptPlan promptPlan : endpointPlan.promptPlans()) {
			McpInputRequestPlan inputRequestPlan = toInternalInputRequestPlan(
					promptPlan.inputRequestDeclarations());
			List<McpNormalizedPromptArgumentDescriptor> arguments = promptPlan
					.arguments().stream()
					.map(argument -> new McpNormalizedPromptArgumentDescriptor(
							argument.name(), argument.required(),
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(argument.descriptorFields())))
					.toList();
			McpNormalizedPromptDescriptor descriptor =
					new McpNormalizedPromptDescriptor(promptPlan.name(), arguments,
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(promptPlan.descriptorFields()),
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(promptPlan.metadata()));
			endpointBuilder.prompt(McpNormalizedOperation.prompt(
					descriptor, inputRequestPlan));
			McpApplicationPromptRoute route = new McpApplicationPromptRoute(
					invocation -> invokePrompt(promptPlan, inputRequestPlan,
							invocation, publicEndpoint, requestStateRuntime),
					inputRequestPlan, promptPlan.requestStateMode());
			if (promptRoutes.putIfAbsent(promptPlan.name(), route) != null)
				throw new IllegalArgumentException(
						"Duplicate prompt plan '" + promptPlan.name() + "'.");
		}

		ResourceListPlan resourceListPlan = endpointPlan.resourceListPlan();
		endpointBuilder.resourceListCachePolicy(toInternal(
				resourceListPlan.resourceListCachePolicy()));
		endpointBuilder.resourceTemplateListCachePolicy(toInternal(
				resourceListPlan.resourceTemplateListCachePolicy()));
		endpointBuilder.maximumCursorSizeInBytes(
				resourceListPlan.maximumCursorSizeInBytes());
		Map<String, McpApplicationResourceReadRoute> exactResourceRoutes =
				new LinkedHashMap<>();
		List<McpApplicationResourceTemplateRoute> resourceTemplateRoutes =
				new ArrayList<>();
		int resourceTemplateCount = 0;
		for (ResourcePlan resourcePlan : endpointPlan.resourcePlans())
			if (resourcePlan.addressKind() == ResourceAddressKind.URI_TEMPLATE)
				++resourceTemplateCount;
		McpLevelOneUriTemplate.requireResourceTemplateCount(
				resourceTemplateCount);
		for (ResourcePlan resourcePlan : endpointPlan.resourcePlans()) {
			McpInputRequestPlan inputRequestPlan = toInternalInputRequestPlan(
					resourcePlan.inputRequestDeclarations());
			McpResourceCachePolicy internalCachePolicy =
					toInternal(resourcePlan.readCachePolicy());
			McpApplicationResourceReadRoute readRoute =
					new McpApplicationResourceReadRoute(
							invocation -> invokeResource(resourcePlan, inputRequestPlan,
									invocation,
									publicEndpoint, requestStateRuntime),
							internalCachePolicy,
							inputRequestPlan, resourcePlan.requestStateMode());
			if (resourcePlan.addressKind() == ResourceAddressKind.URI) {
				McpNormalizedResourceDescriptor descriptor =
						new McpNormalizedResourceDescriptor(resourcePlan.address(),
								resourcePlan.name(),
								(com.soklet.internal.mcp.protocol.McpJsonObject)
										toInternal(resourcePlan.descriptorFields()),
								(com.soklet.internal.mcp.protocol.McpJsonObject)
										toInternal(resourcePlan.metadata()),
								internalCachePolicy);
				endpointBuilder.exactResource(descriptor, inputRequestPlan);
				if (exactResourceRoutes.putIfAbsent(resourcePlan.address(), readRoute)
						!= null)
					throw new IllegalArgumentException(
							"Duplicate exact resource plan '"
									+ resourcePlan.address() + "'.");
			} else {
				McpNormalizedResourceTemplateDescriptor descriptor =
						new McpNormalizedResourceTemplateDescriptor(
								resourcePlan.address(), resourcePlan.name(),
								(com.soklet.internal.mcp.protocol.McpJsonObject)
										toInternal(resourcePlan.descriptorFields()),
								(com.soklet.internal.mcp.protocol.McpJsonObject)
										toInternal(resourcePlan.metadata()),
								internalCachePolicy);
				endpointBuilder.resourceTemplate(descriptor, inputRequestPlan);
				resourceTemplateRoutes.add(
						new McpApplicationResourceTemplateRoute(
								resourcePlan.address(), readRoute,
								descriptor.parsedTemplate()));
			}
		}
		Optional<McpApplicationResourceListRoute> internalResourceListRoute =
				resourceListPlan.invoker().map(invoker -> {
					endpointBuilder.customResourceListHandler();
					return new McpApplicationResourceListRoute(invocation ->
							invokeResourceList(resourceListPlan, invocation,
									publicEndpoint));
				});
		endpointPlan.skillsPlan().ifPresent(plan -> {
			for (SkillFilePlan file : plan.files()) {
				McpApplicationResourceReadRoute route = new McpApplicationResourceReadRoute(
						invocation -> invokeSkills(plan, invocation.invocation(), publicEndpoint),
						toInternal(file.cachePolicy()), McpInputRequestPlan.empty(), McpRequestStateMode.NONE);
				if (exactResourceRoutes.putIfAbsent(file.uri().toString(), route) != null)
					throw new IllegalArgumentException("Conflicting Skills resource route.");
			}
		});
		Map<String, McpApplicationCompletionRoute> promptCompletionRoutes =
				new LinkedHashMap<>();
		Map<String, McpApplicationCompletionRoute> resourceCompletionRoutes =
				new LinkedHashMap<>();
		for (CompletionPlan completionPlan : endpointPlan.completionPlans()) {
			McpApplicationCompletionRoute route = new McpApplicationCompletionRoute(
					(invocation, argumentName, argumentValue, contextArguments) ->
							invokeCompletion(completionPlan, invocation,
									publicEndpoint, argumentName, argumentValue,
									contextArguments),
					Set.copyOf(completionPlan.argumentNames()),
					completionPlan.protocolVersions().stream()
							.map(McpProtocolVersion::getWireValue)
							.collect(java.util.stream.Collectors.toUnmodifiableSet()));
			Map<String, McpApplicationCompletionRoute> routes =
					completionPlan.referenceType() == CompletionPlan.ReferenceType.PROMPT
							? promptCompletionRoutes : resourceCompletionRoutes;
			if (routes.putIfAbsent(completionPlan.reference(), route) != null)
				throw new IllegalArgumentException(
						"Duplicate MCP Completion reference.");
		}
		McpNormalizedEndpoint endpoint;
		try {
			endpoint = endpointBuilder.build();
		} catch (IllegalStateException exception) {
			throw new IllegalStateException(exception.getMessage() + " (endpoint " + publicEndpoint.getPath()
					+ "; revisions " + publicEndpoint.getProtocolVersions().stream()
							.map(McpProtocolVersion::getWireValue).sorted().toList() + ").", exception);
		}
		Map<String, McpNormalizedEndpoint> revisionEndpoints =
				revisionEndpoints(endpoint, endpointPlan);
		McpNormalizedEndpoint unpagedEndpoint = revisionEndpoints.get(
				McpProtocolVersion.V2026_07_28.getWireValue());
		if (unpagedEndpoint != null)
			requireUnpagedCatalogCollectionsFitJsonNodeBudget(unpagedEndpoint);

		McpProtocolAdmissionController protocolAdmissionController = context -> {
			AdmissionInput input = new AdmissionInput(context.request(), publicEndpoint,
					context.endpointPathParameters(), context.jsonRpcMethod(),
					context.notification(),
					context.requestId().map(McpServerRuntimeBridge::toPublic),
					context.protocolVersion(), context.operationName(),
					context.clientInformation().map(McpServerRuntimeBridge::toPublic),
					context.clientCapabilities().map(value ->
								(McpJsonObject) toPublic(value.toJsonObject())),
					context.toolsListChangedIncluded(),
					context.promptsListChangedIncluded(),
					context.resourcesListChangedIncluded(),
					context.resourceSubscriptionsIncluded(),
					context.requestedResourceSubscriptionUris(),
					context.taskIdsRequested(), context.requestedTaskIds(),
					context.requestMetadata().map(value ->
							(McpJsonObject) toPublic(value)));
			McpAdmissionDecision decision = requireNonNull(
					admissionAdapter.admit(input),
					"The MCP admission controller returned null.");
			return toInternal(decision);
		};

		McpHttpEndpointPolicy endpointPolicy = new McpHttpEndpointPolicy(
				publicEndpoint.getPath(), allowedHosts,
				requireOrigin ? McpAbsentOriginPolicy.REQUIRE_ORIGIN
						: McpAbsentOriginPolicy.ALLOW,
				corsAuthorizer, protocolAdmissionController, Optional.empty(),
				McpApplicationRequestInterceptor.passThroughInstance(),
				unknownMirroredHeaderPolicy,
				corsAuthorizerExplicitlyConfigured);
		if (endpointPlan.catalogLocalizer().isPresent())
			endpointPolicy = endpointPolicy.withCatalogLocalizer(
					endpointPlan.catalogLocalizer().orElseThrow());
		if (endpointPlan.localizationEnabled())
			endpointPolicy = endpointPolicy.withLocalizationEnabled();
		if (requestRateLimitAdapter.isPresent()) {
			RateLimitAdapter adapter = requestRateLimitAdapter.orElseThrow();
			endpointPolicy = endpointPolicy.withRequestRateLimiter(context ->
					toInternalRateLimitDecision(requireNonNull(
							adapter.acquire(toRateLimitInput(context, publicEndpoint)),
							"The MCP request rate limiter returned null.")));
		}

		Map<String, McpApplicationRequestHandler> frameworkHandlers =
				new LinkedHashMap<>();
		Optional<CatalogAccessAdapter> catalogAccessAdapter =
				endpointPlan.catalogAccessAdapter();
		endpointPlan.taskManagerAdapter().ifPresent(adapter -> {
			frameworkHandlers.put("tasks/get",
					invocation -> invokeTaskGet(adapter, catalogAccessAdapter,
							invocation));
			frameworkHandlers.put("tasks/update",
					invocation -> invokeTaskUpdate(adapter, invocation));
			frameworkHandlers.put("tasks/cancel",
					invocation -> invokeTaskCancel(adapter, invocation));
		});
		endpointPlan.skillsPlan().ifPresent(plan -> {
			McpApplicationRequestHandler handler = invocation -> invokeSkills(plan, invocation, publicEndpoint);
			frameworkHandlers.put("skills/list", handler);
			frameworkHandlers.put("skills/get", handler);
			// Unknown file reads reach the same neutral adapter as denied indexed
			// files, but only after ordinary exact/template routing has failed.
			frameworkHandlers.put("resources/read", handler);
		});
		McpApplicationRequestRouter applicationRouter =
				McpApplicationRequestRouter
						.fromFrameworkHandlersAndCompletionRoutes(
						frameworkHandlers, toolRoutes, promptRoutes, exactResourceRoutes,
						resourceTemplateRoutes, internalResourceListRoute,
						promptCompletionRoutes, resourceCompletionRoutes);
		if (requestObservationAdapter.isEmpty())
			return new McpHttpEndpointBinding(endpointPolicy, endpoint,
					applicationRouter,
					McpRuntimeObservationSink.disabledInstance(),
					subscriptionEventSources,
					endpointPlan.taskManagerAdapter(), revisionEndpoints);

		RequestObservationAdapter observationAdapter =
				requestObservationAdapter.orElseThrow();
		McpRuntimeObservationSink observationSink = new McpRuntimeObservationSink() {
			@Override
			public @NonNull McpRuntimeRequestObservation didStartRequest(@NonNull McpRuntimeRequestInput input) {
				RequestObservation publicObservation = requireNonNull(
						observationAdapter.didStartRequest(toObservationInput(input, publicEndpoint)),
						"The MCP request-observation adapter returned null.");
				return new McpRuntimeRequestObservation() {
					@Override
					@NonNull
					public Optional<@NonNull McpRequestContext> publicContext() {
						return Optional.of(requireNonNull(publicObservation.context(),
								"An MCP request observation returned a null context."));
					}

					@Override
					public void didFinish(@NonNull McpRequestOutcome outcome,
							com.soklet.internal.mcp.protocol.@Nullable McpJsonRpcError error,
							@NonNull Duration duration,
							@NonNull List<@NonNull Throwable> throwables) {
						publicObservation.didFinish(outcome,
								error == null ? null : new RequestError(
										error.code(), error.message(),
										error.data().map(McpServerRuntimeBridge::toPublic)),
								duration,
								throwables);
					}

					@Override
					public void didOpenRequestStream() {
						publicObservation.didOpenRequestStream();
					}

					@Override
					public void didCloseRequestStream(
							@NonNull StreamTerminationReason reason,
							@NonNull Duration duration) {
						publicObservation.didCloseRequestStream(
								toPublic(reason), duration);
					}

					@Override
					public void didCloseRequestStream(
							@NonNull StreamTerminationReason reason,
							@Nullable McpStreamTerminationReason exactReason,
							@NonNull Duration duration) {
						publicObservation.didCloseRequestStream(exactReason == null
								? toPublic(reason) : exactReason, duration);
					}

					@Override
					public void didOpenSubscription() {
						publicObservation.didOpenSubscription();
					}

					@Override
					public void didCloseSubscription(
							@NonNull StreamTerminationReason reason,
							@NonNull Duration duration) {
						publicObservation.didCloseSubscription(
								toPublic(reason), duration);
					}

					@Override
					public void didCloseSubscription(
							@NonNull StreamTerminationReason reason,
							@Nullable McpStreamTerminationReason exactReason,
							@NonNull Duration duration) {
						publicObservation.didCloseSubscription(exactReason == null
								? toPublic(reason) : exactReason, duration);
					}

					@Override
					public void didEmitKeepAlive() {
						publicObservation.didEmitKeepAlive();
					}
				};
			}

			@Override
			public @NonNull Optional<@NonNull McpRequestContext> contextForOmittedRequest(@NonNull McpRuntimeRequestInput input) {
				return requireNonNull(observationAdapter.contextForOmittedRequest(
						toObservationInput(input, publicEndpoint)),
						"The MCP request-context adapter returned null.");
			}
		};
		return new McpHttpEndpointBinding(endpointPolicy, endpoint,
				applicationRouter, observationSink, subscriptionEventSources,
				endpointPlan.taskManagerAdapter(), revisionEndpoints);
	}

	@NonNull
	private static RequestObservationInput toObservationInput(@NonNull McpRuntimeRequestInput input,
			@NonNull McpEndpoint publicEndpoint) {
		return new RequestObservationInput(
							input.request(), publicEndpoint,
							input.endpointPathParameters(), input.jsonRpcMethod(),
							input.requestId().map(McpServerRuntimeBridge::toPublic),
							input.protocolVersion(), input.operationName(),
							input.clientInformation().map(
									McpServerRuntimeBridge::toPublic),
							(McpJsonObject) toPublic(input.clientCapabilities()),
							(McpJsonObject) toPublic(input.requestMetadata()),
							toPublicInputResponses(input.inputResponses()),
							toPublicFrameworkRequestState(input.requestState()),
							toPublicApplicationRequestState(input.requestState()),
							input.acceptLanguageValues(),
							toPublic(input.admissionIdentity()), input.startedAt());
	}

	/** Retains the existing minimum collection guard for an unpaged projection. */
	private static void requireUnpagedCatalogCollectionsFitJsonNodeBudget(
			@NonNull McpNormalizedEndpoint endpoint) {
		// Counts belong to the selected unpaged projection. Paged-only owners on
		// a mixed endpoint must not inflate the modern aggregate startup guards.
		boolean appToolProjection = endpoint.tools().stream().anyMatch(operation ->
				operation.toolDescriptor().map(descriptor ->
						descriptor.metadata().members().get("ui")
								instanceof com.soklet.internal.mcp.protocol.McpJsonObject ui
								&& (ui.members().containsKey("resourceUri")
										|| ui.members().containsKey("visibility")))
						.orElse(false));
		if (!appToolProjection)
			McpPublicJsonValueConverter.requireCollectionCouldFitProductionNodeBudget(
					endpoint.tools().size(), 4, 8, "MCP tool catalog");
		McpPublicJsonValueConverter.requireCollectionCouldFitProductionNodeBudget(
				endpoint.prompts().size(), 2, 8, "MCP prompt catalog");
		if (!endpoint.customResourceListHandler())
			McpPublicJsonValueConverter.requireCollectionCouldFitProductionNodeBudget(
					endpoint.exactResources().size(), 3, 8, "MCP resource catalog");
	}

	/**
	 * Builds immutable exact-revision catalog views from one shared application
	 * router. The transport selects one view before admission or dispatch.
	 */
	@NonNull
	private static Map<@NonNull String, @NonNull McpNormalizedEndpoint> revisionEndpoints(
			@NonNull McpNormalizedEndpoint complete,
			@NonNull EndpointPlan endpointPlan) {
		McpEndpoint publicEndpoint = endpointPlan.endpoint();
		Map<String, McpNormalizedEndpoint> views = new LinkedHashMap<>();
		for (McpProtocolVersion version : publicEndpoint.getProtocolVersions()) {
			if (version == McpProtocolVersion.V2025_03_26)
				throw new IllegalArgumentException(
						"MCP 2025-03-26 is not implemented by the HTTP compatibility adapter.");
			McpNormalizedEndpoint.Builder view =
					McpNormalizedEndpoint.withServerInformation(
							complete.serverInformation())
							.serverInformationIncluded(
								complete.serverInformationIncluded())
							.discoveryCachePolicy(complete.discoveryCachePolicy())
							.discoveryMetadata(complete.discoveryMetadata())
							.resourceListCachePolicy(complete.resourceListCachePolicy())
							.resourceTemplateListCachePolicy(
								complete.resourceTemplateListCachePolicy())
							.maximumCursorSizeInBytes(
								complete.maximumCursorSizeInBytes());
			complete.instructions().ifPresent(view::instructions);
			complete.catalogAccessAdapter().ifPresent(view::catalogAccessAdapter);

			Map<String, com.soklet.McpToolRegistration<?>> toolsByName =
					new LinkedHashMap<>();
			for (com.soklet.McpToolRegistration<?> tool
					: publicEndpoint.getToolRegistrations())
				toolsByName.put(tool.getName(), tool);
			for (McpNormalizedOperation operation : complete.tools()) {
				com.soklet.McpToolRegistration<?> tool =
						toolsByName.get(operation.name());
				if (tool == null && version != McpProtocolVersion.V2026_07_28)
					continue;
				if (tool != null && !tool.getProtocolVersions().contains(version))
					continue;
				boolean appsOnRevision = tool != null && tool.getAppToolMetadata()
							.map(metadata -> metadata.getProtocolVersions()
									.contains(version)).orElse(false);
					if (appsOnRevision || operation.toolDescriptor().isEmpty())
						view.tool(operation);
					else
						view.tool(McpNormalizedOperation.tool(
								McpServerCapabilityRegistry.withoutAppPresentation(
										operation.toolDescriptor().orElseThrow()),
								operation.inputRequestPlan(),
								operation.mirroredHeaderPlan()));
				}

			List<com.soklet.McpPromptRegistration> prompts =
					publicEndpoint.getPromptRegistrations();
			Map<String, com.soklet.McpPromptRegistration> promptsByName =
					new LinkedHashMap<>();
			for (com.soklet.McpPromptRegistration prompt : prompts)
				promptsByName.put(prompt.getName(), prompt);
			for (McpNormalizedOperation prompt : complete.prompts()) {
				com.soklet.McpPromptRegistration registration =
						promptsByName.get(prompt.name());
				if (registration == null && version != McpProtocolVersion.V2026_07_28)
					continue;
				if (registration == null
						|| registration.getProtocolVersions().contains(version))
					view.prompt(prompt);
			}

			List<com.soklet.McpResourceRegistration> resources =
					publicEndpoint.getResourceRegistrations();
			Map<String, com.soklet.McpResourceRegistration> resourcesByAddress =
					new LinkedHashMap<>();
			for (com.soklet.McpResourceRegistration resource : resources)
				resourcesByAddress.put(resource.getAddressType()
						== com.soklet.McpResourceAddressType.URI
						? resource.getUri().orElseThrow().toString()
						: resource.getUriTemplate().orElseThrow(), resource);
			for (McpNormalizedOperation resource : complete.exactResources()) {
				com.soklet.McpResourceRegistration registration = resourcesByAddress.get(resource.name());
				if (registration == null && version != McpProtocolVersion.V2026_07_28)
					continue;
				if (registration == null || registration.getProtocolVersions().contains(version))
					view.exactResource(resource.resourceDescriptor().orElseThrow(),
							resource.inputRequestPlan());
			}
			for (McpNormalizedOperation resource : complete.resourceTemplates()) {
				com.soklet.McpResourceRegistration registration = resourcesByAddress.get(resource.name());
				if (registration == null && version != McpProtocolVersion.V2026_07_28)
					continue;
				if (registration == null || registration.getProtocolVersions().contains(version))
					view.resourceTemplate(
							resource.resourceTemplateDescriptor().orElseThrow(),
							resource.inputRequestPlan());
			}

			if (complete.customResourceListHandler()
					&& (publicEndpoint.getResourceListHandler().isEmpty()
							&& version == McpProtocolVersion.V2026_07_28
							|| publicEndpoint.getResourceListHandlerProtocolVersions()
									.contains(version)))
				view.customResourceListHandler();

			boolean completionSupported = prompts.stream().anyMatch(prompt ->
					prompt.getCompletionProtocolVersions().contains(version))
					|| resources.stream().anyMatch(resource ->
							resource.getCompletionProtocolVersions().contains(version))
					|| (version == McpProtocolVersion.V2026_07_28
							&& complete.completionSupported()
							&& prompts.isEmpty() && resources.isEmpty());
			view.completionSupported(completionSupported);
			if (version != McpProtocolVersion.V2026_07_28
					&& publicEndpoint.getSubscriptionProtocolVersions().contains(version)) {
				Set<McpResourceNotificationType> families = legacySubscriptionFamilies(endpointPlan, version);
				if (!families.isEmpty())
					view.subscriptionConfig(new McpNormalizedSubscriptionConfiguration(families));
			}
			// Extensions retain their 2026-only adapters.
			if (version == McpProtocolVersion.V2026_07_28) {
				if (publicEndpoint.getSubscriptionProtocolVersions().contains(version))
					complete.subscriptionConfig().ifPresent(view::subscriptionConfig);
				if (complete.skillsPlan().isPresent()) {
					view.skillsPlan(complete.skillsPlan().orElseThrow());
					view.serverExtension(SKILLS_EXTENSION_IDENTIFIER,
							com.soklet.internal.mcp.protocol.McpJsonObject.empty());
				}
				if (publicEndpoint.getTaskProtocolVersions().contains(version)
						&& complete.serverExtensions().containsKey(
								TASKS_EXTENSION_IDENTIFIER))
					view.serverExtension(TASKS_EXTENSION_IDENTIFIER,
							complete.serverExtensions().get(TASKS_EXTENSION_IDENTIFIER));
			}
			try {
				views.put(version.getWireValue(), view.build());
			} catch (IllegalStateException exception) {
				throw new IllegalStateException(exception.getMessage() + " (endpoint " + publicEndpoint.getPath()
						+ "; revision " + version.getWireValue() + ").", exception);
			}
		}
		return java.util.Collections.unmodifiableMap(views);
	}

	@NonNull
	private static McpSubscriptionEventSource toInternal(
			@NonNull McpSubscriptionConfig configuration) {
		requireNonNull(configuration);
		McpSubscriptionEventPublisher publisher = configuration.getEventPublisher();
		return new McpSubscriptionEventSource(publisher, listener -> {
			McpSubscriptionEventRegistration registration = requireNonNull(
					publisher.subscribe(event -> {
						try {
							listener.onEvent(toInternal(requireNonNull(event)));
						} catch (Throwable ignored) {
							// Publisher callbacks must never expose one stream's failure
							// or invalid application event to publisher callers.
						}
					}),
					"An MCP subscription event publisher returned a null registration.");
			return registration::close;
		});
	}

	@NonNull
	private static McpSubscriptionEventSource toInternal(
			@NonNull McpTaskEventPublisher publisher) {
		requireNonNull(publisher);
		return new McpSubscriptionEventSource(publisher,
				McpSubscriptionEventSource.SourceType.TASK, listener -> {
			McpSubscriptionEventRegistration registration = requireNonNull(
					publisher.subscribe(taskId -> {
						try {
							listener.onEvent(new McpSubscriptionEventSource.Event
									.TaskChanged(requireNonNull(taskId)));
						} catch (Throwable ignored) {
							// Publisher callbacks never expose one stream's failure or
							// an invalid application event to publisher callers.
						}
					}),
					"An MCP task event publisher returned a null registration.");
			return registration::close;
		});
	}

	@NonNull
	private static Event toInternal(
			@NonNull McpSubscriptionEvent event) {
		requireNonNull(event);
		if (event instanceof McpSubscriptionEvent.ResourcesListChanged)
			return new McpSubscriptionEventSource.Event.ResourcesListChanged();
		if (event instanceof McpSubscriptionEvent.ToolsListChanged)
			return new McpSubscriptionEventSource.Event.ToolsListChanged();
		if (event instanceof McpSubscriptionEvent.PromptsListChanged)
			return new McpSubscriptionEventSource.Event.PromptsListChanged();
		if (event instanceof McpSubscriptionEvent.ResourceUpdated updated) {
			String wireResourceUri = McpLevelOneUriTemplate.requireValidAbsoluteUri(
					updated.getResourceUri().toASCIIString(), "Subscription resource URI");
			return new McpSubscriptionEventSource.Event.ResourceUpdated(
					URI.create(wireResourceUri), wireResourceUri);
		}
		throw new IllegalArgumentException(
				"Unsupported MCP subscription event: " + event.getClass().getName());
	}

	@NonNull
	private static ExecutorService requireUsableExecutor(
			@NonNull ExecutorService executorService) {
		requireNonNull(executorService,
				"The MCP request-handler executor supplier returned null.");
		if (executorService.isShutdown() || executorService.isTerminated())
			throw new IllegalStateException(
					"The MCP request-handler executor supplier returned a shut-down executor.");
		return executorService;
	}

	@NonNull
	public InetSocketAddress start() throws IOException {
		return this.runtime.start();
	}

	@NonNull
	public InetSocketAddress start(
			LifecycleAdapter.@NonNull Generation lifecycleGeneration)
			throws IOException {
		return this.runtime.start(requireNonNull(lifecycleGeneration));
	}

	/**
	 * Publishes the never-bound state for the exact pending lifecycle generation.
	 */
	public void prepareLifecycleStart(
			LifecycleAdapter.@NonNull Generation lifecycleGeneration) {
		this.runtime.prepareLifecycleStart(requireNonNull(lifecycleGeneration));
	}

	/** Closes physical listener admission without delivering application phases. */
	public void stopStartupListener(LifecycleAdapter.@NonNull Generation lifecycleGeneration) {
		this.runtime.stopStartupListener(requireNonNull(lifecycleGeneration));
	}

	@NonNull
	public SimulationSession openSimulationSession() {
		return new SimulationSession(this.runtime.openSimulationSession());
	}

	@NonNull
	public SimulationSession openSimulationSession(
			@NonNull Consumer<@NonNull SimulationSession> sessionOwner) {
		Consumer<SimulationSession> requiredOwner = requireNonNull(sessionOwner);
		AtomicReference<SimulationSession> claimedSession = new AtomicReference<>();
		this.runtime.openSimulationSession(delegate -> {
			SimulationSession session = new SimulationSession(delegate);
			requiredOwner.accept(session);
			claimedSession.set(session);
		});
		return requireNonNull(claimedSession.get(),
				"The MCP simulation session was not claimed");
	}

	public void stop() {
		this.runtime.stop();
	}

	public void quiesceLifecycle() {
		this.runtime.quiesceLifecycle();
	}

	public void quiesceLifecycle(long absoluteDeadlineNanos) {
		this.runtime.quiesceLifecycle(absoluteDeadlineNanos);
	}

	public void forceLifecycle() {
		this.runtime.forceLifecycle();
	}

	public void forceLifecycle(long absoluteDeadlineNanos) {
		this.runtime.forceLifecycle(absoluteDeadlineNanos);
	}

	public boolean awaitLifecycleTermination(long absoluteDeadlineNanos)
			throws InterruptedException {
		return this.runtime.awaitLifecycleTermination(absoluteDeadlineNanos);
	}

	public boolean lifecycleWaitWouldSelfJoin() {
		return this.runtime.lifecycleWaitWouldSelfJoin();
	}

	@NonNull
	public LifecycleEvidence getLifecycleEvidence() {
		McpLifecycleEvidence evidence = this.runtime.lifecycleEvidence();
		return new LifecycleEvidence(evidence.eventLoop(), evidence.connection(),
				evidence.executorTask(), evidence.stream(), evidence.callback(),
				evidence.subscriptionRegistration());
	}

	public void releaseLifecycleEvidence() {
		this.runtime.releaseLifecycleEvidence();
	}

	/** Immutable executable source shared by live and fresh simulated graphs. */
	@NonNull
	List<@NonNull EndpointPlan> executableEndpointPlans() {
		return this.executableEndpointPlans;
	}

	public boolean stopAndReportResidualHandlers() {
		return this.runtime.stopAndReportResidualApplicationExecutions();
	}

	public boolean isStarted() {
		return getRuntimeState().started();
	}

	@NonNull
	public Optional<@NonNull InetSocketAddress> getBoundAddress() {
		return getRuntimeState().boundAddress();
	}

	public boolean hasResidualHandlers() {
		return getRuntimeState().residualHandlers();
	}

	@ThreadSafe
	public record LifecycleEvidence(boolean eventLoop, boolean connection,
			boolean executorTask, boolean stream, boolean callback,
			boolean subscriptionRegistration) {
	}

	/** Internal bridge for one off-network simulator scope. */
	@ThreadSafe
	public static final class SimulationSession implements AutoCloseable {
		private final McpHttpServerRuntime.@NonNull SimulationSession delegate;

		private SimulationSession(
				McpHttpServerRuntime.@NonNull SimulationSession delegate) {
			this.delegate = requireNonNull(delegate);
		}

		@NonNull
		public McpSimulation start(@NonNull Request request,
				@NonNull McpSimulationOptions options) {
			return this.delegate.start(requireNonNull(request),
					requireNonNull(options));
		}

		/** Fences new simulation requests and begins cooperative drain. */
		public void quiesce() {
			this.delegate.quiesce();
		}

		/** Applies the idempotent force phase to this simulation generation. */
		public void force() {
			this.delegate.force();
		}

		/** Observes this simulation generation against the owner's fixed deadline. */
		public boolean awaitTermination(long absoluteDeadlineNanos,
				@NonNull LongSupplier nanoTime) throws InterruptedException {
			return this.delegate.awaitTermination(absoluteDeadlineNanos,
					requireNonNull(nanoTime));
		}

		/** Nonblocking snapshot of the complete simulation runtime barrier. */
		public boolean terminationProven() {
			return this.delegate.terminationProven();
		}

		/** Captures positive residual evidence for this simulation generation. */
		@NonNull
		public LifecycleEvidence lifecycleEvidence() {
			McpLifecycleEvidence evidence = this.delegate.lifecycleEvidence();
			return new LifecycleEvidence(evidence.eventLoop(), evidence.connection(),
					evidence.executorTask(), evidence.stream(), evidence.callback(),
					evidence.subscriptionRegistration());
		}

		/** Releases proof-bearing references after complete termination. */
		public void releaseLifecycleEvidence() {
			this.delegate.releaseLifecycleEvidence();
		}

		@Override
		public void close() {
			this.delegate.close();
		}
	}

	/**
	 * Captures the listener state through one runtime lifecycle lock acquisition.
	 *
	 * @return atomic runtime state
	 */
	@NonNull
	public RuntimeState getRuntimeState() {
		McpHttpServerLifecycleSnapshot snapshot = this.runtime.lifecycleSnapshot();
		return new RuntimeState(snapshot.started(), snapshot.stopRequired(),
				snapshot.boundAddress(), snapshot.residualApplicationExecutions());
	}

	/**
	 * Atomic internal lifecycle projection used by the public server adapter.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record RuntimeState(boolean started, boolean stopRequired,
			@NonNull Optional<@NonNull InetSocketAddress> boundAddress,
			boolean residualHandlers) {
		public RuntimeState {
			requireNonNull(boundAddress);
			if (started && boundAddress.isEmpty())
				throw new IllegalArgumentException(
						"A started MCP listener must have a retained bound address.");
			if (started && !stopRequired)
				throw new IllegalArgumentException(
						"A started MCP listener must require a stop transition.");
		}
	}

	/**
	 * Captures lifecycle, handler-capacity, and live-stream diagnostics through
	 * one runtime lifecycle lock acquisition.
	 *
	 * @return atomic runtime diagnostics
	 */
	@NonNull
	public DiagnosticsState getDiagnosticsState() {
		McpHttpServerDiagnosticsSnapshot snapshot = this.runtime
				.diagnosticsSnapshot();
		return new DiagnosticsState(snapshot.started(), snapshot.stopRequired(),
				snapshot.boundAddress(), snapshot.residualApplicationExecutions(),
				snapshot.requestHandlerConcurrency(),
				snapshot.requestHandlerQueueCapacity(),
				snapshot.activeHandlerExecutions(), snapshot.queuedRequests(),
				snapshot.activeRequestStreams(), snapshot.activeSubscriptions());
	}

	/**
	 * Atomic internal diagnostics projection used by the public server adapter.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record DiagnosticsState(boolean started, boolean stopRequired,
			@NonNull Optional<@NonNull InetSocketAddress> boundAddress,
			boolean residualHandlers, int requestHandlerConcurrency,
			int requestHandlerQueueCapacity, int activeHandlerExecutions,
			int queuedRequests, int activeRequestStreams, int activeSubscriptions) {
		public DiagnosticsState {
			requireNonNull(boundAddress);
			if (started && boundAddress.isEmpty())
				throw new IllegalArgumentException(
						"A started MCP listener must have a retained bound address.");
			if (started && !stopRequired)
				throw new IllegalArgumentException(
						"A started MCP listener must require a stop transition.");
			if (requestHandlerConcurrency < 1)
				throw new IllegalArgumentException(
						"Request-handler concurrency must be positive.");
			if (requestHandlerQueueCapacity < 1)
				throw new IllegalArgumentException(
						"Request-handler queue capacity must be positive.");
			if (activeHandlerExecutions < 0
					|| activeHandlerExecutions > requestHandlerConcurrency)
				throw new IllegalArgumentException(
						"Active handler executions must be between zero and the configured concurrency.");
			if (queuedRequests < 0 || queuedRequests > requestHandlerQueueCapacity)
				throw new IllegalArgumentException(
						"Queued requests must be between zero and the configured queue capacity.");
			if (!started && !residualHandlers && activeHandlerExecutions != 0)
				throw new IllegalArgumentException(
						"A non-residual stopped MCP listener state cannot have active handler executions.");
			if (!started && !residualHandlers && queuedRequests != 0)
				throw new IllegalArgumentException(
						"A non-residual stopped MCP diagnostics state cannot have queued requests.");
			if (activeRequestStreams < 0)
				throw new IllegalArgumentException(
						"Active request streams must be nonnegative.");
			if (activeSubscriptions < 0
					|| activeSubscriptions > activeRequestStreams)
				throw new IllegalArgumentException(
						"Active subscriptions must be between zero and the active request-stream count.");
			if (!started && !residualHandlers && activeRequestStreams != 0)
				throw new IllegalArgumentException(
						"A non-residual stopped MCP diagnostics state cannot have active request streams.");
			if (!started && !residualHandlers && activeSubscriptions != 0)
				throw new IllegalArgumentException(
						"A non-residual stopped MCP diagnostics state cannot have active subscriptions.");
		}
	}

	/**
	 * Immutable public-to-internal operation plan for one fixed MCP endpoint.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record EndpointPlan(@NonNull McpEndpoint endpoint,
			@NonNull List<@NonNull ToolPlan> toolPlans,
			@NonNull List<@NonNull PromptPlan> promptPlans,
			@NonNull List<@NonNull ResourcePlan> resourcePlans,
			@NonNull ResourceListPlan resourceListPlan,
			@NonNull Optional<@NonNull McpRuntimeCatalogLocalizer> catalogLocalizer,
			boolean localizationEnabled,
			@NonNull Optional<@NonNull TaskManagerAdapter> taskManagerAdapter,
			@NonNull Optional<@NonNull CatalogAccessAdapter>
					catalogAccessAdapter,
			@NonNull List<@NonNull CompletionPlan> completionPlans,
			@NonNull Optional<@NonNull SkillsPlan> skillsPlan) {
		/** Validates and snapshots one endpoint plan. */
		public EndpointPlan {
			requireNonNull(endpoint);
			toolPlans = List.copyOf(requireNonNull(toolPlans));
			promptPlans = List.copyOf(requireNonNull(promptPlans));
			resourcePlans = List.copyOf(requireNonNull(resourcePlans));
			requireNonNull(resourceListPlan);
			requireNonNull(catalogLocalizer);
			requireNonNull(taskManagerAdapter);
			requireNonNull(catalogAccessAdapter);
			completionPlans = List.copyOf(requireNonNull(completionPlans));
			requireNonNull(skillsPlan);
		}

		/** Compatibility constructor without Skills plans. */
		public EndpointPlan(@NonNull McpEndpoint endpoint,
				@NonNull List<@NonNull ToolPlan> toolPlans,
				@NonNull List<@NonNull PromptPlan> promptPlans,
				@NonNull List<@NonNull ResourcePlan> resourcePlans,
				@NonNull ResourceListPlan resourceListPlan,
				@NonNull Optional<@NonNull McpRuntimeCatalogLocalizer> catalogLocalizer,
				boolean localizationEnabled,
				@NonNull Optional<@NonNull TaskManagerAdapter> taskManagerAdapter,
				@NonNull Optional<@NonNull CatalogAccessAdapter> catalogAccessAdapter,
				@NonNull List<@NonNull CompletionPlan> completionPlans) {
			this(endpoint, toolPlans, promptPlans, resourcePlans, resourceListPlan,
					catalogLocalizer, localizationEnabled, taskManagerAdapter,
					catalogAccessAdapter, completionPlans, Optional.empty());
		}

		/** @return whether this endpoint has the Tasks protocol extension */
		public boolean tasksSupported() {
			return taskManagerAdapter.isPresent();
		}

		/** Plans an endpoint with localization disabled. */
		public EndpointPlan(@NonNull McpEndpoint endpoint,
				@NonNull List<@NonNull ToolPlan> toolPlans,
				@NonNull List<@NonNull PromptPlan> promptPlans,
				@NonNull List<@NonNull ResourcePlan> resourcePlans,
				@NonNull ResourceListPlan resourceListPlan) {
			this(endpoint, toolPlans, promptPlans, resourcePlans, resourceListPlan,
					Optional.empty(), false, Optional.empty(), Optional.empty(), List.of());
		}

		/**
		 * Compatibility constructor for endpoint plans created before caller-aware
		 * catalog access was available.
		 */
		public EndpointPlan(@NonNull McpEndpoint endpoint,
				@NonNull List<@NonNull ToolPlan> toolPlans,
				@NonNull List<@NonNull PromptPlan> promptPlans,
				@NonNull List<@NonNull ResourcePlan> resourcePlans,
				@NonNull ResourceListPlan resourceListPlan,
				@NonNull Optional<@NonNull McpRuntimeCatalogLocalizer> catalogLocalizer,
				boolean localizationEnabled,
				@NonNull Optional<@NonNull TaskManagerAdapter> taskManagerAdapter) {
			this(endpoint, toolPlans, promptPlans, resourcePlans, resourceListPlan,
					catalogLocalizer, localizationEnabled, taskManagerAdapter,
					Optional.empty(), List.of());
		}

		/** Compatibility constructor without Completion plans. */
		public EndpointPlan(@NonNull McpEndpoint endpoint,
				@NonNull List<@NonNull ToolPlan> toolPlans,
				@NonNull List<@NonNull PromptPlan> promptPlans,
				@NonNull List<@NonNull ResourcePlan> resourcePlans,
				@NonNull ResourceListPlan resourceListPlan,
				@NonNull Optional<@NonNull McpRuntimeCatalogLocalizer> catalogLocalizer,
				boolean localizationEnabled,
				@NonNull Optional<@NonNull TaskManagerAdapter> taskManagerAdapter,
				@NonNull Optional<@NonNull CatalogAccessAdapter> catalogAccessAdapter) {
			this(endpoint, toolPlans, promptPlans, resourcePlans, resourceListPlan,
					catalogLocalizer, localizationEnabled, taskManagerAdapter,
					catalogAccessAdapter, List.of());
		}
	}

	/** Immutable Skills routing configuration; files are never ordinary list descriptors. */
	@ThreadSafe
	public record SkillsPlan(@NonNull List<@NonNull SkillFilePlan> files,
			boolean customListHandler, int maximumCursorSizeInBytes,
			boolean acceptLanguageVaryRequired, @NonNull SkillsInvoker invoker) {
		public SkillsPlan {
			files = List.copyOf(requireNonNull(files));
			maximumCursorSizeInBytes = McpCursorLimit.requireSupportedMaximumSizeInBytes(maximumCursorSizeInBytes);
			requireNonNull(invoker);
			Set<URI> identities = new java.util.HashSet<>();
			for (SkillFilePlan file : files)
				if (!identities.add(file.uri()))
					throw new IllegalArgumentException("Duplicate Skills file identity.");
		}
		@Override @NonNull public String toString() { return "SkillsPlan[redacted]"; }
	}

	/** Canonical indexed file and its already security-clamped shared cache policy. */
	@ThreadSafe
	public record SkillFilePlan(@NonNull URI uri, @NonNull CachePlan cachePolicy) {
		public SkillFilePlan {
			requireNonNull(uri);
			requireNonNull(cachePolicy);
			McpLevelOneUriTemplate.requireValidAbsoluteUri(uri.toString(), "Skills file URI");
		}
		@Override @NonNull public String toString() { return "SkillFilePlan[redacted]"; }
	}

	/** Validated Skills parameters with the admitted bounded invocation carrier. */
	@ThreadSafe
	public record SkillsInvocation(@NonNull PromptInvocation base,
			@NonNull Optional<@NonNull String> cursor, @NonNull Optional<@NonNull URI> uri) {
		public SkillsInvocation { requireNonNull(base); requireNonNull(cursor); requireNonNull(uri); }
		@Override @NonNull public String toString() { return "SkillsInvocation[redacted]"; }
	}

	/** Framework adapter for Skills list/get and indexed or unavailable file reads. */
	@ThreadSafe
	@FunctionalInterface
	public interface SkillsInvoker {
		@NonNull ResourceListInvocationResult invoke(@NonNull SkillsInvocation invocation) throws Exception;
	}

	/** Immutable route for one literal Completion reference. */
	@ThreadSafe
	public record CompletionPlan(@NonNull ReferenceType referenceType,
			@NonNull String reference,
			@NonNull List<@NonNull String> argumentNames,
			@NonNull Set<@NonNull McpProtocolVersion> protocolVersions,
			@NonNull CompletionInvoker invoker) {
		public enum ReferenceType { PROMPT, RESOURCE }
		public CompletionPlan(@NonNull ReferenceType referenceType,
				@NonNull String reference,
				@NonNull List<@NonNull String> argumentNames,
				@NonNull CompletionInvoker invoker) {
			this(referenceType, reference, argumentNames,
					Set.of(McpProtocolVersion.V2026_07_28), invoker);
		}

		public CompletionPlan {
			requireNonNull(referenceType);
			reference = McpProtocolSupport.requireNonBlank(reference,
					"Completion reference");
			argumentNames = List.copyOf(requireNonNull(argumentNames));
			protocolVersions = Set.copyOf(requireNonNull(protocolVersions));
			if (protocolVersions.isEmpty())
				throw new IllegalArgumentException(
						"An MCP Completion plan must declare at least one protocol version.");
			requireNonNull(invoker);
		}

		@Override
		@NonNull
		public String toString() {
			return "CompletionPlan[referenceType=" + referenceType
					+ ", reference=<redacted>, argumentCount="
					+ argumentNames.size() + ", invoker=<redacted>]";
		}
	}

	/** Application-facing input after exact Completion route resolution. */
	@ThreadSafe
	public record CompletionInvocation(@NonNull PromptInvocation base,
			@NonNull String argumentName, @NonNull String argumentValue,
			@NonNull Map<@NonNull String, @NonNull String> contextArguments) {
		public CompletionInvocation {
			requireNonNull(base);
			requireNonNull(argumentName);
			requireNonNull(argumentValue);
			contextArguments = Map.copyOf(requireNonNull(contextArguments));
		}

		@Override
		@NonNull
		public String toString() {
			return "CompletionInvocation[base=<redacted>, argumentName=<redacted>, "
					+ "argumentValue=<redacted>, contextArguments=<redacted>]";
		}
	}

	/** One terminal argument-completion callback. */
	@ThreadSafe
	@FunctionalInterface
	public interface CompletionInvoker {
		com.soklet.@NonNull McpArgumentCompletionResult invoke(
				@NonNull CompletionInvocation invocation) throws Exception;
	}

	/**
	 * Opens one request-scoped caller-aware catalog evaluator after admission.
	 * The returned session is reused for every candidate and the selected direct
	 * handler so localization negotiation occurs at most once.
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface CatalogAccessAdapter {
		/** @return one non-null request-scoped evaluator session */
		@NonNull
		CatalogAccessSession open(@NonNull CatalogAccessInput input)
				throws Exception;
	}

	/**
	 * Inputs needed to construct policy invocation features without exposing
	 * protocol-package implementation types to the public server layer.
	 */
	@ThreadSafe
	public record CatalogAccessInput(
			@NonNull McpRequestContext requestContext,
			@NonNull CancelationToken cancelationToken,
			@NonNull BooleanSupplier pastDeadline,
			@NonNull List<@NonNull String> acceptLanguageValues,
			@NonNull Optional<@NonNull String> continuationLocale,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot) {
		/** Validates one request-scoped access input. */
		public CatalogAccessInput {
			requireNonNull(requestContext);
			requireNonNull(cancelationToken);
			requireNonNull(pastDeadline);
			acceptLanguageValues = List.copyOf(
					requireNonNull(acceptLanguageValues));
			requireNonNull(continuationLocale);
			requireNonNull(selectedLocaleSlot);
		}

		/** @return rendering that does not expose language preferences or identity */
		@Override
		@NonNull
		public String toString() {
			return "CatalogAccessInput{acceptLanguageValueCount="
					+ acceptLanguageValues.size() + "}";
		}
	}

	/**
	 * Request-scoped caller-aware catalog decisions over stable registration
	 * names. Implementations retain the exact canonical registration objects.
	 */
	@ThreadSafe
	public interface CatalogAccessSession {
		/** @return whether the named canonical tool is available */
		boolean isToolAccessible(@NonNull String toolName) throws Exception;

		/** @return whether the named canonical prompt is available */
		boolean isPromptAccessible(@NonNull String promptName) throws Exception;

		/**
		 * @return the localization context already exposed to policy invocation
		 * features, if localization applies
		 */
		@NonNull
		Optional<@NonNull McpLocalizationContext> localizationContext();
	}

	/**
	 * Internal application-task adapter for one endpoint.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public interface TaskManagerAdapter {
		/** Returns the optional task-change publisher paired with this manager. */
		@NonNull
		default Optional<@NonNull McpTaskEventPublisher> taskEventPublisher() {
			return Optional.empty();
		}

		/** Finds and renders an authorized task snapshot. */
		@NonNull
		Optional<@NonNull TaskSnapshot> findTask(
				@NonNull McpRequestContext requestContext,
				@NonNull String taskId) throws Exception;

		/**
		 * Finds a task with access to the current request's already-created catalog
		 * policy session. The compatibility default preserves adapters that do not
		 * need caller-aware completed-result revocation.
		 */
		@NonNull
		default Optional<@NonNull TaskSnapshot> findTask(
				@NonNull McpRequestContext requestContext,
				@NonNull String taskId,
				@NonNull Optional<@NonNull CatalogAccessSession>
						catalogAccessView) throws Exception {
			requireNonNull(catalogAccessView);
			return findTask(requestContext, taskId);
		}

		/**
		 * Finds the authorized task state needed to decide whether a subscription
		 * may be acknowledged. Implementations may omit a completed result because
		 * authorization consumes only task identity, status, and input requests.
		 */
		@NonNull
		default Optional<@NonNull TaskSnapshot>
				findTaskForSubscriptionAuthorization(
						@NonNull McpRequestContext requestContext,
						@NonNull String taskId) throws Exception {
			return findTask(requestContext, taskId);
		}

		/** Delivers validated client input responses. */
		void updateTask(@NonNull McpRequestContext requestContext,
				@NonNull String taskId,
				@NonNull McpInputResponses inputResponses) throws Exception;

		/** Records durable cancelation intent. */
		void requestTaskCancelation(@NonNull McpRequestContext requestContext,
				@NonNull String taskId) throws Exception;
	}

	/**
	 * Public-JSON task projection whose origin has already been validated and
	 * whose completed output has already passed application-layer safeguards.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record TaskSnapshot(@NonNull McpTask task,
			@NonNull Optional<@NonNull McpJsonObject> completedResultFields,
			@NonNull Optional<@NonNull McpJsonObject> completedResultMetadata,
			boolean structuredContentMirroredAsText) {
		/** Validates one immutable task projection. */
		public TaskSnapshot {
			requireNonNull(task);
			requireNonNull(completedResultFields);
			requireNonNull(completedResultMetadata);
			if (completedResultFields.isPresent()
					!= completedResultMetadata.isPresent())
				throw new IllegalArgumentException(
						"MCP task result fields and metadata must be supplied together.");
			if (task.getTaskStatus() != com.soklet.McpTaskStatus.COMPLETED
					&& (completedResultFields.isPresent()
					|| completedResultMetadata.isPresent()
					|| structuredContentMirroredAsText))
				throw new IllegalArgumentException(
						"Only completed MCP task snapshots may carry rendered result fields and metadata.");
			if (structuredContentMirroredAsText
					&& completedResultFields.isEmpty())
				throw new IllegalArgumentException(
						"MCP structured-content mirroring requires rendered result fields.");
		}
	}

	/**
	 * Immutable catalog-and-execution source for one tool.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record ToolPlan(@NonNull String name,
			@NonNull McpJsonObject inputSchemaDocument,
			@NonNull McpMirroredHeaderPlan mirroredHeaderPlan,
			@NonNull Optional<@NonNull McpJsonObject> outputSchemaDocument,
			@NonNull McpJsonObject descriptorFields,
			@NonNull McpJsonObject metadata,
			boolean structuredContentMirroredAsText,
			@NonNull RateLimitAdapter toolRateLimitAdapter,
			@NonNull List<com.soklet.@NonNull McpInputRequestDeclaration>
					inputRequestDeclarations,
			@NonNull McpRequestStateMode requestStateMode,
			boolean taskRequired,
			@NonNull ToolInvoker invoker) {
		/**
		 * Creates a tool plan without multi-round-trip declarations.
		 */
		public ToolPlan(@NonNull String name,
				@NonNull McpJsonObject inputSchemaDocument,
				@NonNull McpMirroredHeaderPlan mirroredHeaderPlan,
				@NonNull Optional<@NonNull McpJsonObject> outputSchemaDocument,
				@NonNull McpJsonObject descriptorFields,
				@NonNull McpJsonObject metadata,
				boolean structuredContentMirroredAsText,
				@NonNull RateLimitAdapter toolRateLimitAdapter,
				@NonNull ToolInvoker invoker) {
			this(name, inputSchemaDocument, mirroredHeaderPlan,
					outputSchemaDocument, descriptorFields, metadata,
					structuredContentMirroredAsText, toolRateLimitAdapter,
					List.of(), McpRequestStateMode.NONE, false, invoker);
		}

		public ToolPlan {
			name = McpProtocolSupport.requireNonBlank(name, "Tool name");
			requireNonNull(inputSchemaDocument);
			requireNonNull(mirroredHeaderPlan);
			requireNonNull(outputSchemaDocument);
			requireNonNull(descriptorFields);
			requireNonNull(metadata);
			requireNonNull(toolRateLimitAdapter);
			inputRequestDeclarations = List.copyOf(
					requireNonNull(inputRequestDeclarations));
			for (com.soklet.McpInputRequestDeclaration declaration
					: inputRequestDeclarations)
				requireNonNull(declaration);
			requireNonNull(requestStateMode);
			requireNonNull(invoker);
		}

		@Override
		@NonNull
		public String toString() {
			return "ToolPlan[outputSchemaPresent=" + outputSchemaDocument.isPresent()
					+ ", descriptorFieldCount=" + descriptorFields.getMembers().size()
					+ ", metadataFieldCount=" + metadata.getMembers().size()
					+ ", structuredContentMirroredAsText="
					+ structuredContentMirroredAsText
					+ ", taskRequired=" + taskRequired + "]";
		}
	}

	/**
	 * Immutable catalog-and-execution source for one prompt.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record PromptPlan(@NonNull String name,
			@NonNull List<@NonNull PromptArgumentPlan> arguments,
			@NonNull McpJsonObject descriptorFields,
			@NonNull McpJsonObject metadata,
			@NonNull List<com.soklet.@NonNull McpInputRequestDeclaration>
					inputRequestDeclarations,
			@NonNull McpRequestStateMode requestStateMode,
			@NonNull PromptInvoker invoker) {
		/**
		 * Creates a prompt plan without multi-round-trip declarations.
		 */
		public PromptPlan(@NonNull String name,
				@NonNull List<@NonNull PromptArgumentPlan> arguments,
				@NonNull McpJsonObject descriptorFields,
				@NonNull McpJsonObject metadata,
				@NonNull PromptInvoker invoker) {
			this(name, arguments, descriptorFields, metadata, List.of(),
					McpRequestStateMode.NONE, invoker);
		}

		public PromptPlan {
			name = McpProtocolSupport.requireNonBlank(name, "Prompt name");
			arguments = List.copyOf(requireNonNull(arguments));
			requireNonNull(descriptorFields);
			requireNonNull(metadata);
			inputRequestDeclarations = List.copyOf(
					requireNonNull(inputRequestDeclarations));
			for (com.soklet.McpInputRequestDeclaration declaration
					: inputRequestDeclarations)
				requireNonNull(declaration);
			requireNonNull(requestStateMode);
			requireNonNull(invoker);
		}

		@Override
		@NonNull
		public String toString() {
			return "PromptPlan[descriptorFieldCount="
					+ descriptorFields.getMembers().size()
					+ ", argumentCount=" + arguments.size()
					+ ", metadataFieldCount=" + metadata.getMembers().size()
					+ "]";
		}
	}

	/**
	 * Immutable catalog declaration for one prompt argument.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record PromptArgumentPlan(@NonNull String name, boolean required,
			@NonNull McpJsonObject descriptorFields) {
		/** Validates the prompt argument declaration. */
		public PromptArgumentPlan {
			name = McpProtocolSupport.requireNonBlank(
					name, "Prompt argument name");
			requireNonNull(descriptorFields);
		}
	}

	/**
	 * Resource registration address form.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	public enum ResourceAddressKind {
		/** Exact absolute URI. */
		URI,
		/** Supported RFC 6570 URI template. */
		URI_TEMPLATE
	}

	/**
	 * Cache policy erased to bridge-owned scalar values.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record CachePlan(long timeToLiveMilliseconds,
			@NonNull CacheScope scope) {
		/** Validates a nonnegative whole-millisecond cache policy. */
		public CachePlan {
			if (timeToLiveMilliseconds < 0L)
				throw new IllegalArgumentException("Cache TTL must be nonnegative.");
			requireNonNull(scope);
		}

		/** @return shared-shape private zero-TTL plan */
		@NonNull
		public static CachePlan privateNoCache() {
			return new CachePlan(0L, CacheScope.PRIVATE);
		}
	}

	/**
	 * Bridge-owned cache visibility.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	public enum CacheScope {
		/** Authorization-partition-private cache entry. */
		PRIVATE,
		/** Cache entry that may be shared across callers. */
		PUBLIC
	}

	/**
	 * Immutable catalog-and-execution source for one resource-read route.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record ResourcePlan(@NonNull ResourceAddressKind addressKind,
			@NonNull String address, @NonNull String name,
			@NonNull McpJsonObject descriptorFields,
			@NonNull McpJsonObject metadata,
			@NonNull CachePlan readCachePolicy,
			@NonNull List<com.soklet.@NonNull McpInputRequestDeclaration>
					inputRequestDeclarations,
			@NonNull McpRequestStateMode requestStateMode,
			@NonNull ResourceInvoker invoker) {
		/**
		 * Creates a resource plan without multi-round-trip declarations.
		 */
		public ResourcePlan(@NonNull ResourceAddressKind addressKind,
				@NonNull String address, @NonNull String name,
				@NonNull McpJsonObject descriptorFields,
				@NonNull McpJsonObject metadata,
				@NonNull CachePlan readCachePolicy,
				@NonNull ResourceInvoker invoker) {
			this(addressKind, address, name, descriptorFields, metadata,
					readCachePolicy, List.of(), McpRequestStateMode.NONE, invoker);
		}

		/** Validates the erased resource plan. */
		public ResourcePlan {
			requireNonNull(addressKind);
			address = McpProtocolSupport.requireNonBlank(address,
					"Resource address");
			name = McpProtocolSupport.requireNonBlank(name, "Resource name");
			requireNonNull(descriptorFields);
			requireNonNull(metadata);
			requireNonNull(readCachePolicy);
			inputRequestDeclarations = List.copyOf(
					requireNonNull(inputRequestDeclarations));
			for (com.soklet.McpInputRequestDeclaration declaration
					: inputRequestDeclarations)
				requireNonNull(declaration);
			requireNonNull(requestStateMode);
			requireNonNull(invoker);
		}

		@Override
		@NonNull
		public String toString() {
			return "ResourcePlan[addressKind=" + addressKind
					+ ", descriptorFieldCount=" + descriptorFields.getMembers().size()
					+ ", metadataFieldCount=" + metadata.getMembers().size() + "]";
		}
	}

	/**
	 * Endpoint-wide resources/list and templates/list plan.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record ResourceListPlan(
			@NonNull CachePlan resourceListCachePolicy,
			@NonNull CachePlan resourceTemplateListCachePolicy,
			int maximumCursorSizeInBytes,
			@NonNull Optional<@NonNull ResourceListInvoker> invoker) {
		/** Validates the endpoint resource-list plan. */
		public ResourceListPlan {
			requireNonNull(resourceListCachePolicy);
			requireNonNull(resourceTemplateListCachePolicy);
			maximumCursorSizeInBytes =
					McpCursorLimit.requireSupportedMaximumSizeInBytes(
							maximumCursorSizeInBytes);
			requireNonNull(invoker);
		}

		/** @return framework-owned static-list defaults */
		@NonNull
		public static ResourceListPlan staticDefaults() {
			return new ResourceListPlan(CachePlan.privateNoCache(),
					CachePlan.privateNoCache(),
					McpCursorLimit.DEFAULT_MAXIMUM_SIZE_IN_BYTES,
					Optional.empty());
		}
	}

	/**
	 * Internal-only guard that commits entry into a public application handler.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface HandlerEntryGuard {
		/** Commits handler entry or fails when the request is no longer active. */
		void requireEntry() throws InterruptedException;
	}

	/**
	 * Internal bridge callback that emits one request-scoped MCP progress
	 * notification. The bridge retains ownership of the opaque progress token.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface ProgressEmitter {
		/** @return whether the initiating invocation still accepts progress */
		default boolean isActive() {
			return true;
		}

		/**
		 * Emits an update when the initiating request still owns its response.
		 *
		 * @return {@code true} when the notification was accepted
		 */
		boolean emit(double progress,
				@NonNull Optional<@NonNull Double> total,
				@NonNull Optional<@NonNull String> message)
				throws InterruptedException;
	}

	/**
	 * Erased invocation input for one resource read.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record ResourceInvocation(@NonNull Request request,
			@NonNull McpRequestContext requestContext,
			@NonNull McpEndpoint endpoint,
			@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
			@NonNull String jsonRpcMethod, @NonNull McpRequestId requestId,
			@NonNull String protocolVersion, @NonNull String operationName,
			@NonNull Optional<@NonNull McpImplementation> clientInformation,
			@NonNull McpJsonObject clientCapabilitiesJson,
			@NonNull McpJsonObject requestMetadata,
			@NonNull McpAdmissionIdentity admissionIdentity,
			@NonNull String uri,
			@NonNull Map<@NonNull String, @NonNull String> templateVariables,
			@NonNull CancelationToken cancelationToken,
			@NonNull Optional<@NonNull ProgressEmitter> progressEmitter,
			@NonNull HandlerEntryGuard handlerEntryGuard,
			@NonNull BooleanSupplier pastDeadline,
			@NonNull Optional<@NonNull String> continuationLocale,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot) {
		/**
		 * Creates a legacy internal invocation without transport-owned progress or
		 * mutable cancellation state.
		 */
		public ResourceInvocation(@NonNull Request request,
				@NonNull McpRequestContext requestContext,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod, @NonNull McpRequestId requestId,
				@NonNull String protocolVersion, @NonNull String operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilitiesJson,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity,
				@NonNull String uri,
				@NonNull Map<@NonNull String, @NonNull String> templateVariables,
				@NonNull HandlerEntryGuard handlerEntryGuard) {
			this(request, requestContext, endpoint, endpointPathParameters,
					jsonRpcMethod, requestId, protocolVersion, operationName,
					clientInformation, clientCapabilitiesJson, requestMetadata,
					admissionIdentity, uri, templateVariables,
					INACTIVE_CANCELATION_TOKEN, Optional.empty(), handlerEntryGuard, () -> false,
					Optional.empty(), new AtomicReference<>());
		}

		/** Validates and snapshots the erased invocation. */
		public ResourceInvocation {
			requireNonNull(request);
			requireNonNull(requestContext);
			requireNonNull(endpoint);
			endpointPathParameters = Map.copyOf(
					requireNonNull(endpointPathParameters));
			jsonRpcMethod = McpProtocolSupport.requireNonBlank(
					jsonRpcMethod, "JSON-RPC method");
			requireNonNull(requestId);
			protocolVersion = McpProtocolSupport.requireNonBlank(
					protocolVersion, "Protocol version");
			operationName = McpProtocolSupport.requireNonBlank(
					operationName, "Operation name");
			requireNonNull(clientInformation);
			requireNonNull(clientCapabilitiesJson);
			requireNonNull(requestMetadata);
			requireNonNull(admissionIdentity);
			uri = McpProtocolSupport.requireNonBlank(uri, "Resource URI");
			templateVariables = Map.copyOf(requireNonNull(templateVariables));
			requireNonNull(cancelationToken);
			requireNonNull(progressEmitter);
			requireNonNull(handlerEntryGuard);
			requireNonNull(pastDeadline);
			requireNonNull(continuationLocale);
			requireNonNull(selectedLocaleSlot);
		}

		@Override
		@NonNull
		public String toString() {
			return "ResourceInvocation[endpointPathParameterCount="
					+ endpointPathParameters.size()
					+ ", clientInformationPresent=" + clientInformation.isPresent()
					+ ", requestMetadataMemberCount="
					+ requestMetadata.getMembers().size()
					+ ", templateVariableCount=" + templateVariables.size()
					+ ", authenticated=" + admissionIdentity.isAuthenticated() + "]";
		}
	}

	/**
	 * Erased invocation input for one dynamic resources/list page.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record ResourceListInvocation(@NonNull Request request,
			@NonNull McpRequestContext requestContext,
			@NonNull McpEndpoint endpoint,
			@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
			@NonNull String jsonRpcMethod, @NonNull McpRequestId requestId,
			@NonNull String protocolVersion,
			@NonNull Optional<@NonNull McpImplementation> clientInformation,
			@NonNull McpJsonObject clientCapabilitiesJson,
			@NonNull McpJsonObject requestMetadata,
			@NonNull McpAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull String> cursor,
			@NonNull List<@NonNull McpJsonObject> registeredResourceDescriptors,
			@NonNull CancelationToken cancelationToken,
			@NonNull Optional<@NonNull ProgressEmitter> progressEmitter,
			@NonNull HandlerEntryGuard handlerEntryGuard,
			@NonNull BooleanSupplier pastDeadline,
			@NonNull Optional<@NonNull String> continuationLocale,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot) {
		/**
		 * Creates a legacy internal invocation without transport-owned progress or
		 * mutable cancellation state.
		 */
		public ResourceListInvocation(@NonNull Request request,
				@NonNull McpRequestContext requestContext,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod, @NonNull McpRequestId requestId,
				@NonNull String protocolVersion,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilitiesJson,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity,
				@NonNull Optional<@NonNull String> cursor,
				@NonNull List<@NonNull McpJsonObject> registeredResourceDescriptors,
				@NonNull HandlerEntryGuard handlerEntryGuard) {
			this(request, requestContext, endpoint, endpointPathParameters,
					jsonRpcMethod, requestId, protocolVersion, clientInformation,
					clientCapabilitiesJson, requestMetadata, admissionIdentity, cursor,
					registeredResourceDescriptors, INACTIVE_CANCELATION_TOKEN,
					Optional.empty(), handlerEntryGuard, () -> false,
					Optional.empty(), new AtomicReference<>());
		}

		/** Validates and snapshots the erased invocation. */
		public ResourceListInvocation {
			requireNonNull(request);
			requireNonNull(requestContext);
			requireNonNull(endpoint);
			endpointPathParameters = Map.copyOf(
					requireNonNull(endpointPathParameters));
			jsonRpcMethod = McpProtocolSupport.requireNonBlank(
					jsonRpcMethod, "JSON-RPC method");
			requireNonNull(requestId);
			protocolVersion = McpProtocolSupport.requireNonBlank(
					protocolVersion, "Protocol version");
			requireNonNull(clientInformation);
			requireNonNull(clientCapabilitiesJson);
			requireNonNull(requestMetadata);
			requireNonNull(admissionIdentity);
			requireNonNull(cursor);
			registeredResourceDescriptors = List.copyOf(
					requireNonNull(registeredResourceDescriptors));
			requireNonNull(cancelationToken);
			requireNonNull(progressEmitter);
			requireNonNull(handlerEntryGuard);
			requireNonNull(pastDeadline);
			requireNonNull(continuationLocale);
			requireNonNull(selectedLocaleSlot);
		}

		@Override
		@NonNull
		public String toString() {
			return "ResourceListInvocation[endpointPathParameterCount="
					+ endpointPathParameters.size()
					+ ", clientInformationPresent=" + clientInformation.isPresent()
					+ ", requestMetadataMemberCount="
					+ requestMetadata.getMembers().size()
					+ ", cursorPresent=" + cursor.isPresent()
					+ ", registeredResourceDescriptorCount="
					+ registeredResourceDescriptors.size()
					+ ", authenticated=" + admissionIdentity.isAuthenticated() + "]";
		}
	}

	/**
	 * Invokes one erased resource-read plan.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface ResourceInvoker {
		/** @return erased resource result */
		@NonNull
		ResourceInvocationResult invoke(@NonNull ResourceInvocation invocation)
				throws Exception;
	}

	/**
	 * Invokes the optional sole erased dynamic resource-list plan.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface ResourceListInvoker {
		/** @return erased resource-list result */
		@NonNull
		ResourceListInvocationResult invoke(
				@NonNull ResourceListInvocation invocation) throws Exception;
	}

	/**
	 * Bridge-owned erased resource-read result.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public sealed interface ResourceInvocationResult
			permits ResourceInvocationResult.Complete,
			ResourceInvocationResult.InputRequired,
			ResourceInvocationResult.InvalidInput,
			ResourceInvocationResult.ResourceNotFound,
			ResourceInvocationResult.JsonRpcError {
		/** @return completed resource result */
		@NonNull
		static Complete complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata) {
			return new Complete(resultFields, metadata);
		}

		/** @return input-required resource result */
		@NonNull
		static InputRequired inputRequired(@NonNull McpInputRequiredResult result) {
			return new InputRequired(result);
		}

		/** @return pre-handler input-binding failure */
		@NonNull
		static InvalidInput invalidInput() {
			return InvalidInput.INSTANCE;
		}

		/** @return resource-not-found intent awaiting revision projection */
		@NonNull
		static ResourceNotFound resourceNotFound(@NonNull URI resourceUri) {
			return new ResourceNotFound(resourceUri);
		}

		/** @return intentional client-visible JSON-RPC error */
		@NonNull
		static JsonRpcError jsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data) {
			return new JsonRpcError(code, message, data);
		}

		/**
		 * Completed resource-read fields and metadata.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata) implements ResourceInvocationResult {
			/** Validates result fields and metadata. */
			public Complete {
				requireNonNull(resultFields);
				requireNonNull(metadata);
			}
		}

		/**
		 * Input-required resource-read result awaiting a client request.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record InputRequired(@NonNull McpInputRequiredResult result)
				implements ResourceInvocationResult {
			/** Validates the input-required result. */
			public InputRequired {
				requireNonNull(result);
			}
		}

		/**
		 * Input validation or binding failed before the typed handler ran.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		enum InvalidInput implements ResourceInvocationResult {
			/** Shared invalid-input marker. */
			INSTANCE
		}

		/**
		 * Resource-not-found intent from a resource-read handler.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record ResourceNotFound(@NonNull URI resourceUri)
				implements ResourceInvocationResult {
			/** Validates the resource URI. */
			public ResourceNotFound {
				requireNonNull(resourceUri);
			}
		}

		/**
		 * Intentional client-visible JSON-RPC error.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record JsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data)
				implements ResourceInvocationResult {
			/** Validates the error projection. */
			public JsonRpcError {
				message = McpProtocolSupport.requireNonBlank(message,
						"JSON-RPC error message");
				requireNonNull(data);
			}
		}
	}

	/**
	 * Bridge-owned erased dynamic resource-list result.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public sealed interface ResourceListInvocationResult
			permits ResourceListInvocationResult.Complete,
			ResourceListInvocationResult.JsonRpcError {
		/** @return completed list-page result */
		@NonNull
		static Complete complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata) {
			return new Complete(resultFields, metadata);
		}

		/** @return intentional client-visible JSON-RPC error */
		@NonNull
		static JsonRpcError jsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data) {
			return new JsonRpcError(code, message, data);
		}

		/**
		 * Completed list-page fields and metadata.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata)
				implements ResourceListInvocationResult {
			/** Validates result fields and metadata. */
			public Complete {
				requireNonNull(resultFields);
				requireNonNull(metadata);
			}
		}

		/**
		 * Intentional client-visible JSON-RPC error.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record JsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data)
				implements ResourceListInvocationResult {
			/** Validates the error projection. */
			public JsonRpcError {
				message = McpProtocolSupport.requireNonBlank(message,
						"JSON-RPC error message");
				requireNonNull(data);
			}
		}
	}

	/**
	 * Erased invocation input whose public values require no package-private
	 * conversion in the public server adapter.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record ToolInvocation(@NonNull Request request,
			@NonNull McpRequestContext requestContext,
			@NonNull McpEndpoint endpoint,
			@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
			@NonNull String jsonRpcMethod,
			@NonNull McpRequestId requestId,
			@NonNull String protocolVersion,
			@NonNull String operationName,
			@NonNull Optional<@NonNull McpImplementation> clientInformation,
			@NonNull McpJsonObject clientCapabilitiesJson,
			@NonNull McpJsonObject requestMetadata,
			@NonNull McpAdmissionIdentity admissionIdentity,
			@NonNull McpJsonObject rawArguments,
			@NonNull CancelationToken cancelationToken,
			@NonNull Optional<@NonNull ProgressEmitter> progressEmitter,
			@NonNull HandlerEntryGuard handlerEntryGuard,
			@NonNull BooleanSupplier pastDeadline,
			@NonNull Optional<@NonNull String> continuationLocale,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot,
			@NonNull Optional<@NonNull McpLocalizationContext>
					localizationContext) {
		/**
		 * Creates an invocation without a catalog-policy-created localization
		 * context.
		 */
		public ToolInvocation(@NonNull Request request,
				@NonNull McpRequestContext requestContext,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod,
				@NonNull McpRequestId requestId,
				@NonNull String protocolVersion,
				@NonNull String operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilitiesJson,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity,
				@NonNull McpJsonObject rawArguments,
				@NonNull CancelationToken cancelationToken,
				@NonNull Optional<@NonNull ProgressEmitter> progressEmitter,
				@NonNull HandlerEntryGuard handlerEntryGuard,
				@NonNull BooleanSupplier pastDeadline,
				@NonNull Optional<@NonNull String> continuationLocale,
				@NonNull AtomicReference<@Nullable String> selectedLocaleSlot) {
			this(request, requestContext, endpoint, endpointPathParameters,
					jsonRpcMethod, requestId, protocolVersion, operationName,
					clientInformation, clientCapabilitiesJson, requestMetadata,
					admissionIdentity, rawArguments, cancelationToken, progressEmitter,
					handlerEntryGuard, pastDeadline, continuationLocale,
					selectedLocaleSlot, Optional.empty());
		}
		/**
		 * Creates a legacy internal invocation without transport-owned progress or
		 * mutable cancellation state.
		 */
		public ToolInvocation(@NonNull Request request,
				@NonNull McpRequestContext requestContext,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod, @NonNull McpRequestId requestId,
				@NonNull String protocolVersion, @NonNull String operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilitiesJson,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity,
				@NonNull McpJsonObject rawArguments,
				@NonNull HandlerEntryGuard handlerEntryGuard) {
			this(request, requestContext, endpoint, endpointPathParameters,
					jsonRpcMethod, requestId, protocolVersion, operationName,
					clientInformation, clientCapabilitiesJson, requestMetadata,
					admissionIdentity, rawArguments, INACTIVE_CANCELATION_TOKEN,
					Optional.empty(), handlerEntryGuard, () -> false,
					Optional.empty(), new AtomicReference<>(), Optional.empty());
		}

		public ToolInvocation {
			requireNonNull(request);
			requireNonNull(requestContext);
			requireNonNull(endpoint);
			endpointPathParameters = Map.copyOf(
					requireNonNull(endpointPathParameters));
			jsonRpcMethod = McpProtocolSupport.requireNonBlank(
					jsonRpcMethod, "JSON-RPC method");
			requireNonNull(requestId);
			protocolVersion = McpProtocolSupport.requireNonBlank(
					protocolVersion, "Protocol version");
			operationName = McpProtocolSupport.requireNonBlank(
					operationName, "Operation name");
			requireNonNull(clientInformation);
			requireNonNull(clientCapabilitiesJson);
			requireNonNull(requestMetadata);
			requireNonNull(admissionIdentity);
			requireNonNull(rawArguments);
			requireNonNull(cancelationToken);
			requireNonNull(progressEmitter);
			requireNonNull(handlerEntryGuard);
			requireNonNull(pastDeadline);
			requireNonNull(continuationLocale);
			requireNonNull(selectedLocaleSlot);
			requireNonNull(localizationContext);
		}

		@Override
		@NonNull
		public String toString() {
			return "ToolInvocation[endpointPathParameterCount="
					+ endpointPathParameters.size()
					+ ", clientInformationPresent=" + clientInformation.isPresent()
					+ ", rawArgumentMemberCount=" + rawArguments.getMembers().size()
					+ ", authenticated=" + admissionIdentity.isAuthenticated() + "]";
		}
	}

	/**
	 * Erased invocation input for one prompt request.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record PromptInvocation(@NonNull Request request,
			@NonNull McpRequestContext requestContext,
			@NonNull McpEndpoint endpoint,
			@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
			@NonNull String jsonRpcMethod,
			@NonNull McpRequestId requestId,
			@NonNull String protocolVersion,
			@NonNull String operationName,
			@NonNull Optional<@NonNull McpImplementation> clientInformation,
			@NonNull McpJsonObject clientCapabilitiesJson,
			@NonNull McpJsonObject requestMetadata,
			@NonNull McpAdmissionIdentity admissionIdentity,
			@NonNull McpJsonObject rawArguments,
			@NonNull CancelationToken cancelationToken,
			@NonNull Optional<@NonNull ProgressEmitter> progressEmitter,
			@NonNull HandlerEntryGuard handlerEntryGuard,
			@NonNull BooleanSupplier pastDeadline,
			@NonNull Optional<@NonNull String> continuationLocale,
			@NonNull AtomicReference<@Nullable String> selectedLocaleSlot,
			@NonNull Optional<@NonNull McpLocalizationContext>
					localizationContext) {
		/**
		 * Creates an invocation without a catalog-policy-created localization
		 * context.
		 */
		public PromptInvocation(@NonNull Request request,
				@NonNull McpRequestContext requestContext,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod,
				@NonNull McpRequestId requestId,
				@NonNull String protocolVersion,
				@NonNull String operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilitiesJson,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity,
				@NonNull McpJsonObject rawArguments,
				@NonNull CancelationToken cancelationToken,
				@NonNull Optional<@NonNull ProgressEmitter> progressEmitter,
				@NonNull HandlerEntryGuard handlerEntryGuard,
				@NonNull BooleanSupplier pastDeadline,
				@NonNull Optional<@NonNull String> continuationLocale,
				@NonNull AtomicReference<@Nullable String> selectedLocaleSlot) {
			this(request, requestContext, endpoint, endpointPathParameters,
					jsonRpcMethod, requestId, protocolVersion, operationName,
					clientInformation, clientCapabilitiesJson, requestMetadata,
					admissionIdentity, rawArguments, cancelationToken, progressEmitter,
					handlerEntryGuard, pastDeadline, continuationLocale,
					selectedLocaleSlot, Optional.empty());
		}
		/**
		 * Creates a legacy internal invocation without transport-owned progress or
		 * mutable cancellation state.
		 */
		public PromptInvocation(@NonNull Request request,
				@NonNull McpRequestContext requestContext,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod, @NonNull McpRequestId requestId,
				@NonNull String protocolVersion, @NonNull String operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilitiesJson,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity,
				@NonNull McpJsonObject rawArguments,
				@NonNull HandlerEntryGuard handlerEntryGuard) {
			this(request, requestContext, endpoint, endpointPathParameters,
					jsonRpcMethod, requestId, protocolVersion, operationName,
					clientInformation, clientCapabilitiesJson, requestMetadata,
					admissionIdentity, rawArguments, INACTIVE_CANCELATION_TOKEN,
					Optional.empty(), handlerEntryGuard, () -> false,
					Optional.empty(), new AtomicReference<>(), Optional.empty());
		}

		public PromptInvocation {
			requireNonNull(request);
			requireNonNull(requestContext);
			requireNonNull(endpoint);
			endpointPathParameters = Map.copyOf(
					requireNonNull(endpointPathParameters));
			jsonRpcMethod = McpProtocolSupport.requireNonBlank(
					jsonRpcMethod, "JSON-RPC method");
			requireNonNull(requestId);
			protocolVersion = McpProtocolSupport.requireNonBlank(
					protocolVersion, "Protocol version");
			operationName = McpProtocolSupport.requireNonBlank(
					operationName, "Operation name");
			requireNonNull(clientInformation);
			requireNonNull(clientCapabilitiesJson);
			requireNonNull(requestMetadata);
			requireNonNull(admissionIdentity);
			requireNonNull(rawArguments);
			requireNonNull(cancelationToken);
			requireNonNull(progressEmitter);
			requireNonNull(handlerEntryGuard);
			requireNonNull(pastDeadline);
			requireNonNull(continuationLocale);
			requireNonNull(selectedLocaleSlot);
			requireNonNull(localizationContext);
		}

		@Override
		@NonNull
		public String toString() {
			return "PromptInvocation[endpointPathParameterCount="
					+ endpointPathParameters.size()
					+ ", clientInformationPresent=" + clientInformation.isPresent()
					+ ", rawArgumentMemberCount=" + rawArguments.getMembers().size()
					+ ", authenticated=" + admissionIdentity.isAuthenticated() + "]";
		}
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface ToolInvoker {
		@NonNull
		ToolInvocationResult invoke(@NonNull ToolInvocation invocation)
				throws Exception;
	}

	/**
	 * Invokes one erased prompt plan.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface PromptInvoker {
		/**
		 * @param invocation prompt invocation
		 * @return erased prompt result
		 * @throws Exception if application handling fails
		 */
		@NonNull
		PromptInvocationResult invoke(@NonNull PromptInvocation invocation)
				throws Exception;
	}

	/**
	 * Bridge-owned erased tool result.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public sealed interface ToolInvocationResult permits ToolInvocationResult.Complete,
			ToolInvocationResult.Structured, ToolInvocationResult.InputRequired,
			ToolInvocationResult.TaskCreated,
			ToolInvocationResult.TaskCapabilityRequired,
			ToolInvocationResult.InvalidInput,
			ToolInvocationResult.JsonRpcError {
		@NonNull
		static Complete complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata) {
			return new Complete(resultFields, metadata);
		}

		@NonNull
		static Structured structured(@NonNull McpJsonValue structuredContent,
				@NonNull McpJsonObject metadata) {
			return new Structured(structuredContent, metadata);
		}

		/** @return input-required tool result */
		@NonNull
		static InputRequired inputRequired(@NonNull McpInputRequiredResult result) {
			return new InputRequired(result);
		}

		/** @return a durably verified task-creation result */
		@NonNull
		static TaskCreated taskCreated(@NonNull TaskSnapshot taskSnapshot) {
			return new TaskCreated(taskSnapshot);
		}

		/** @return a task result rejected for missing request capability */
		@NonNull
		static TaskCapabilityRequired taskCapabilityRequired() {
			return TaskCapabilityRequired.INSTANCE;
		}

		@NonNull
		static InvalidInput invalidInput() {
			return InvalidInput.INSTANCE;
		}

		/** @return intentional client-visible JSON-RPC error */
		@NonNull
		static JsonRpcError jsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data) {
			return new JsonRpcError(code, message, data);
		}

		/**
		 * Complete tool-result fields. The bridge may append the configured
		 * structured-content compatibility mirror before wire serialization.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata) implements ToolInvocationResult {
			public Complete {
				requireNonNull(resultFields);
				requireNonNull(metadata);
			}
		}

		/**
		 * Typed structured result whose compatibility mirror remains framework-owned.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Structured(@NonNull McpJsonValue structuredContent,
				@NonNull McpJsonObject metadata,
				com.soklet.internal.mcp.protocol.@Nullable McpJsonValue retainedTree,
				int validatedBytes) implements ToolInvocationResult {
			public Structured(@NonNull McpJsonValue structuredContent, @NonNull McpJsonObject metadata,
					com.soklet.internal.mcp.protocol.@Nullable McpJsonValue retainedTree) {
				this(structuredContent, metadata, retainedTree, 0);
			}

			public Structured(@NonNull McpJsonValue structuredContent, @NonNull McpJsonObject metadata) {
				this(structuredContent, metadata, null);
			}

			public Structured {
				requireNonNull(structuredContent);
				requireNonNull(metadata);
			}
		}

		/**
		 * Input-required tool result awaiting a client request.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record InputRequired(@NonNull McpInputRequiredResult result)
				implements ToolInvocationResult {
			/** Validates the input-required result. */
			public InputRequired {
				requireNonNull(result);
			}
		}

		/**
		 * Task creation whose durable snapshot was verified before response.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record TaskCreated(@NonNull TaskSnapshot taskSnapshot)
				implements ToolInvocationResult {
			/** Validates the task snapshot. */
			public TaskCreated {
				requireNonNull(taskSnapshot);
			}
		}

		/**
		 * Internal control value for a handler that attempted task creation
		 * without the per-request Tasks capability.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		enum TaskCapabilityRequired implements ToolInvocationResult {
			INSTANCE
		}

		/**
		 * Input validation or binding failed before the typed handler ran.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		enum InvalidInput implements ToolInvocationResult {
			INSTANCE
		}

		/**
		 * Intentional client-visible JSON-RPC error.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record JsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data)
				implements ToolInvocationResult {
			/** Validates the error projection. */
			public JsonRpcError {
				message = McpProtocolSupport.requireNonBlank(message,
						"JSON-RPC error message");
				requireNonNull(data);
			}
		}
	}

	/**
	 * Bridge-owned erased prompt result.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public sealed interface PromptInvocationResult
			permits PromptInvocationResult.Complete,
			PromptInvocationResult.InputRequired,
			PromptInvocationResult.InvalidInput,
			PromptInvocationResult.JsonRpcError {
		/**
		 * Creates a completed prompt result.
		 *
		 * @param resultFields operation-specific result fields
		 * @param metadata protocol result metadata
		 * @return completed result
		 */
		@NonNull
		static Complete complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata) {
			return new Complete(resultFields, metadata);
		}

		/** @return input-required prompt result */
		@NonNull
		static InputRequired inputRequired(@NonNull McpInputRequiredResult result) {
			return new InputRequired(result);
		}

		/** @return invalid-input marker */
		@NonNull
		static InvalidInput invalidInput() {
			return InvalidInput.INSTANCE;
		}

		/** @return intentional client-visible JSON-RPC error */
		@NonNull
		static JsonRpcError jsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data) {
			return new JsonRpcError(code, message, data);
		}

		/**
		 * Completed prompt result fields.
		 *
		 * @param resultFields operation-specific result fields
		 * @param metadata protocol result metadata
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Complete(@NonNull McpJsonObject resultFields,
				@NonNull McpJsonObject metadata)
				implements PromptInvocationResult {
			/** Validates completed prompt fields and metadata. */
			public Complete {
				requireNonNull(resultFields);
				requireNonNull(metadata);
			}
		}

		/**
		 * Input-required prompt result awaiting a client request.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record InputRequired(@NonNull McpInputRequiredResult result)
				implements PromptInvocationResult {
			/** Validates the input-required result. */
			public InputRequired {
				requireNonNull(result);
			}
		}

		/**
		 * Prompt argument validation failed before the handler ran.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		enum InvalidInput implements PromptInvocationResult {
			/** Shared invalid-input marker. */
			INSTANCE
		}

		/**
		 * Intentional client-visible JSON-RPC error.
		 *
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record JsonRpcError(int code, @NonNull String message,
				@NonNull Optional<@NonNull McpJsonValue> data)
				implements PromptInvocationResult {
			/** Validates the error projection. */
			public JsonRpcError {
				message = McpProtocolSupport.requireNonBlank(message,
						"JSON-RPC error message");
				requireNonNull(data);
			}
		}
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface RateLimitAdapter {
		@NonNull
		RateLimitResult acquire(@NonNull RateLimitInput input) throws Exception;
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record RateLimitInput(@NonNull Request request,
			@NonNull McpEndpoint endpoint,
			@NonNull String protocolVersion,
			@NonNull McpAdmissionIdentity admissionIdentity,
			@NonNull RateLimitTarget target,
			@NonNull String jsonRpcMethod,
			@NonNull Optional<@NonNull String> operationName) {
		public RateLimitInput {
			requireNonNull(request);
			requireNonNull(endpoint);
			requireNonNull(protocolVersion);
			requireNonNull(admissionIdentity);
			requireNonNull(target);
			jsonRpcMethod = McpProtocolSupport.requireNonBlank(
					jsonRpcMethod, "JSON-RPC method");
			requireNonNull(operationName);
		}

		@Override
		@NonNull
		public String toString() {
			return "RateLimitInput[target=" + target
					+ ", operationNamePresent=" + operationName.isPresent()
					+ ", authenticated=" + admissionIdentity.isAuthenticated() + "]";
		}
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public enum RateLimitTarget {
		REQUEST,
		TOOL
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public sealed interface RateLimitResult permits RateLimitResult.Allowed,
			RateLimitResult.Denied {
		@NonNull
		static Allowed allowed() {
			return new Allowed();
		}

		@NonNull
		static Denied denied(@NonNull Duration retryAfter) {
			return new Denied(retryAfter);
		}

		/**
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Allowed() implements RateLimitResult {
		}

		/**
		 * @author <a href="https://www.revetkn.com">Mark Allen</a>
		 */
		@ThreadSafe
		record Denied(@NonNull Duration retryAfter) implements RateLimitResult {
			public Denied {
				requireNonNull(retryAfter);
				if (retryAfter.isNegative())
					throw new IllegalArgumentException(
							"Retry-After must not be negative.");
			}
		}
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface AdmissionAdapter {
		@NonNull
		McpAdmissionDecision admit(@NonNull AdmissionInput input) throws Exception;
	}

	/**
	 * Descriptor-neutral bridge into the framework-owned lifecycle generation.
	 * One lease spans the complete protocol/application/stream exchange.
	 */
	@ThreadSafe
	public interface LifecycleAdapter {
		@NonNull
		Generation currentGeneration();

		interface Generation {
			@NonNull
			Optional<@NonNull Runnable> tryAdmit();

			boolean shutdownRequested();

			boolean tracksAdmissionLifetime();

			boolean coordinatorOwnsUnexpectedTermination();

			void signalTerminationFailure(@NonNull Throwable cause);

			/** Records a synchronous start throw, distinct from an independent listener failure. */
			default void signalStartupFailure(@NonNull Throwable cause) {
				signalTerminationFailure(cause);
			}
		}

		@NonNull
		static LifecycleAdapter disabledInstance() {
			return DisabledLifecycleAdapter.INSTANCE;
		}
	}

	private enum DisabledLifecycleAdapter implements LifecycleAdapter {
		INSTANCE;

		@Override
		@NonNull
		public Generation currentGeneration() {
			return DisabledLifecycleGeneration.INSTANCE;
		}
	}

	private enum DisabledLifecycleGeneration implements LifecycleAdapter.Generation {
		INSTANCE;

		@Override
		@NonNull
		public Optional<@NonNull Runnable> tryAdmit() {
			return Optional.of(() -> {});
		}

		@Override
		public boolean shutdownRequested() {
			return false;
		}

		@Override
		public boolean tracksAdmissionLifetime() {
			return false;
		}

		@Override
		public boolean coordinatorOwnsUnexpectedTermination() {
			return false;
		}

		@Override
		public void signalTerminationFailure(@NonNull Throwable cause) {
			requireNonNull(cause);
		}
	}

	/**
	 * Internal bridge callback for server-owned framework-state protection.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public interface RequestStateProtectionAdapter {
		/** Validates the cheap, identity-independent wire structure. */
		void validateStructure(@NonNull String protectedState)
				throws McpRequestStateProtectionException;

		/** Protects canonical plaintext for the supplied operation binding. */
		@NonNull
		String seal(@NonNull RequestStateProtectionInput input,
				byte @NonNull [] canonicalPlaintext)
				throws McpRequestStateProtectionException;

		/** Opens protected state for the supplied operation binding. */
		byte @NonNull [] open(@NonNull RequestStateProtectionInput input,
				@NonNull String protectedState)
				throws McpRequestStateProtectionException;
	}

	/**
	 * Immutable binding projection supplied to the protection adapter.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record RequestStateProtectionInput(@NonNull String endpointPath,
			@NonNull String protocolVersion, @NonNull String method,
			byte @NonNull [] associatedData) {
		/** Validates and defensively copies the exact associated data. */
		public RequestStateProtectionInput {
			endpointPath = McpProtocolSupport.requireNonBlank(
					endpointPath, "MCP endpoint path");
			protocolVersion = McpProtocolSupport.requireNonBlank(
					protocolVersion, "MCP protocol version");
			method = McpProtocolSupport.requireNonBlank(method, "MCP method");
			associatedData = requireNonNull(associatedData).clone();
		}

		@Override
		public byte @NonNull [] associatedData() {
			return associatedData.clone();
		}
	}

	/**
	 * Immutable server-wide limits and adapter for framework request state.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record RequestStateProtectionPlan(
			int maximumEncodedRequestStateSizeInBytes,
			int maximumDecodedRequestStateSizeInBytes,
			@NonNull Duration maximumRequestStateLifetime,
			int maximumRequestStateRounds,
			@NonNull RequestStateProtectionAdapter adapter) {
		/** Validates the protection limits and adapter. */
		public RequestStateProtectionPlan {
			if (maximumEncodedRequestStateSizeInBytes < 1)
				throw new IllegalArgumentException(
						"Maximum encoded request-state bytes must be positive.");
			if (maximumDecodedRequestStateSizeInBytes < 1
					|| maximumDecodedRequestStateSizeInBytes
					> maximumEncodedRequestStateSizeInBytes)
				throw new IllegalArgumentException(
						"Maximum decoded request-state bytes must be positive and no greater than the encoded limit.");
			requireNonNull(maximumRequestStateLifetime);
			if (maximumRequestStateLifetime.isZero()
					|| maximumRequestStateLifetime.isNegative())
				throw new IllegalArgumentException(
						"Maximum request-state lifetime must be positive.");
			if (maximumRequestStateRounds < 1)
				throw new IllegalArgumentException(
						"Maximum request-state rounds must be positive.");
			requireNonNull(adapter);
		}
	}

	/**
	 * Internal bridge callback for an admitted semantic request.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	public interface RequestObservationAdapter {
		/** @return one observation handle retaining the supplied context */
		@NonNull
		RequestObservation didStartRequest(
				@NonNull RequestObservationInput input);

		/** Returns execution context without starting observers or semantic request metrics. */
		@NonNull
		default Optional<@NonNull McpRequestContext> contextForOmittedRequest(
				@NonNull RequestObservationInput input) {
			requireNonNull(input);
			return Optional.empty();
		}
	}

	/**
	 * Internal bridge handle for one admitted semantic request.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public interface RequestObservation {
		/** @return the request context propagated to lifecycle and handlers */
		@NonNull
		McpRequestContext context();

		/** Delivers the exactly-once terminal observation. */
		void didFinish(@NonNull McpRequestOutcome outcome,
				@Nullable RequestError error,
				@NonNull Duration duration,
				@NonNull List<@NonNull Throwable> throwables);

		/** Delivers a request-stream-opened transition. */
		default void didOpenRequestStream() {
		}

		/** Delivers a request-stream-closed transition. */
		default void didCloseRequestStream(
				@NonNull McpStreamTerminationReason reason,
				@NonNull Duration duration) {
			requireNonNull(reason);
			requireNonNull(duration);
		}

		/** Delivers a subscription-opened transition. */
		default void didOpenSubscription() {
		}

		/** Delivers a subscription-closed transition. */
		default void didCloseSubscription(
				@NonNull McpStreamTerminationReason reason,
				@NonNull Duration duration) {
			requireNonNull(reason);
			requireNonNull(duration);
		}

		/** Delivers an accepted keep-alive transition. */
		default void didEmitKeepAlive() {
		}
	}

	/**
	 * Immutable bridge projection of a client-visible JSON-RPC error.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record RequestError(int code, @NonNull String message,
			@NonNull Optional<@NonNull McpJsonValue> data) {
		/** Validates the client-visible error projection. */
		public RequestError {
			requireNonNull(message);
			requireNonNull(data);
		}
	}

	/**
	 * Immutable public-value projection for one admitted semantic request.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record RequestObservationInput(@NonNull Request request,
			@NonNull McpEndpoint endpoint,
			@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
			@NonNull String jsonRpcMethod,
			@NonNull Optional<@NonNull McpRequestId> requestId,
			@NonNull String protocolVersion,
			@NonNull Optional<@NonNull String> operationName,
			@NonNull Optional<@NonNull McpImplementation> clientInformation,
			@NonNull McpJsonObject clientCapabilities,
			@NonNull McpJsonObject requestMetadata,
			@NonNull McpInputResponses inputResponses,
			@NonNull Optional<@NonNull McpJsonValue> frameworkRequestState,
			@NonNull Optional<@NonNull String> applicationRequestState,
			@NonNull List<@NonNull String> acceptLanguageValues,
			@NonNull McpAdmissionIdentity admissionIdentity,
			@NonNull Optional<@NonNull Instant> startedAt) {
		/** Creates an observation input without a captured semantic start. */
		public RequestObservationInput(@NonNull Request request,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod,
				@NonNull Optional<@NonNull McpRequestId> requestId,
				@NonNull String protocolVersion,
				@NonNull Optional<@NonNull String> operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilities,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpInputResponses inputResponses,
				@NonNull Optional<@NonNull McpJsonValue> frameworkRequestState,
				@NonNull Optional<@NonNull String> applicationRequestState,
				@NonNull List<@NonNull String> acceptLanguageValues,
				@NonNull McpAdmissionIdentity admissionIdentity) {
			this(request, endpoint, endpointPathParameters, jsonRpcMethod,
					requestId, protocolVersion, operationName, clientInformation,
					clientCapabilities, requestMetadata, inputResponses,
					frameworkRequestState, applicationRequestState,
					acceptLanguageValues, admissionIdentity, Optional.empty());
		}

		/** Creates an observation input without raw-header provenance. */
		public RequestObservationInput(@NonNull Request request,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod,
				@NonNull Optional<@NonNull McpRequestId> requestId,
				@NonNull String protocolVersion,
				@NonNull Optional<@NonNull String> operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilities,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpInputResponses inputResponses,
				@NonNull Optional<@NonNull McpJsonValue> frameworkRequestState,
				@NonNull Optional<@NonNull String> applicationRequestState,
				@NonNull McpAdmissionIdentity admissionIdentity) {
			this(request, endpoint, endpointPathParameters, jsonRpcMethod, requestId,
					protocolVersion, operationName, clientInformation,
					clientCapabilities, requestMetadata, inputResponses,
					frameworkRequestState, applicationRequestState,
					acceptLanguageValues(request), admissionIdentity);
		}

		/** Creates an observation input without request state. */
		public RequestObservationInput(@NonNull Request request,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod,
				@NonNull Optional<@NonNull McpRequestId> requestId,
				@NonNull String protocolVersion,
				@NonNull Optional<@NonNull String> operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilities,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpInputResponses inputResponses,
				@NonNull McpAdmissionIdentity admissionIdentity) {
			this(request, endpoint, endpointPathParameters, jsonRpcMethod, requestId,
					protocolVersion, operationName, clientInformation,
					clientCapabilities, requestMetadata, inputResponses,
					Optional.empty(), Optional.empty(), acceptLanguageValues(request),
					admissionIdentity);
		}

		/** Creates an observation input without multi-round-trip responses. */
		public RequestObservationInput(@NonNull Request request,
				@NonNull McpEndpoint endpoint,
				@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
				@NonNull String jsonRpcMethod,
				@NonNull Optional<@NonNull McpRequestId> requestId,
				@NonNull String protocolVersion,
				@NonNull Optional<@NonNull String> operationName,
				@NonNull Optional<@NonNull McpImplementation> clientInformation,
				@NonNull McpJsonObject clientCapabilities,
				@NonNull McpJsonObject requestMetadata,
				@NonNull McpAdmissionIdentity admissionIdentity) {
			this(request, endpoint, endpointPathParameters, jsonRpcMethod, requestId,
					protocolVersion, operationName, clientInformation,
					clientCapabilities, requestMetadata,
					McpInputResponses.emptyInstance(), Optional.empty(), Optional.empty(),
					acceptLanguageValues(request),
					admissionIdentity);
		}

		/** Validates and snapshots the admitted-request projection. */
		public RequestObservationInput {
			requireNonNull(request);
			requireNonNull(endpoint);
			endpointPathParameters = Map.copyOf(
					requireNonNull(endpointPathParameters));
			requireNonNull(jsonRpcMethod);
			requireNonNull(requestId);
			requireNonNull(protocolVersion);
			requireNonNull(operationName);
			requireNonNull(clientInformation);
			requireNonNull(clientCapabilities);
			requireNonNull(requestMetadata);
			requireNonNull(inputResponses);
			requireNonNull(frameworkRequestState);
			requireNonNull(applicationRequestState);
			if (frameworkRequestState.isPresent()
					&& applicationRequestState.isPresent())
				throw new IllegalArgumentException(
						"At most one MCP request-state value may be present.");
			acceptLanguageValues = List.copyOf(
					requireNonNull(acceptLanguageValues));
			requireNonNull(admissionIdentity);
			requireNonNull(startedAt);
		}

		@Override
		@NonNull
		public String toString() {
			return "RequestObservationInput[endpointPathParameterCount="
					+ endpointPathParameters.size() + ", requestIdPresent="
					+ requestId.isPresent() + ", operationNamePresent="
					+ operationName.isPresent() + ", clientInformationPresent="
					+ clientInformation.isPresent() + ", frameworkRequestStatePresent="
					+ frameworkRequestState.isPresent()
					+ ", applicationRequestStatePresent="
					+ applicationRequestState.isPresent()
					+ ", acceptLanguageValueCount=" + acceptLanguageValues.size()
					+ ", authenticated=" + admissionIdentity.isAuthenticated() + "]";
		}

		@NonNull
		private static List<@NonNull String> acceptLanguageValues(
				@NonNull Request request) {
			List<String> values = requireNonNull(request)
					.getHeaders().get("Accept-Language");
			return values == null ? List.of() : List.copyOf(values);
		}
	}

	/**
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	public record AdmissionInput(@NonNull Request request,
			@NonNull McpEndpoint endpoint,
			@NonNull Map<@NonNull String, @NonNull String> endpointPathParameters,
			@NonNull String jsonRpcMethod, boolean notification,
			@NonNull Optional<@NonNull McpRequestId> requestId,
			@NonNull String protocolVersion,
			@NonNull Optional<@NonNull String> operationName,
			@NonNull Optional<@NonNull McpImplementation> clientInformation,
			@NonNull Optional<@NonNull McpJsonObject> clientCapabilitiesJson,
			boolean toolsListChangedIncluded,
			boolean promptsListChangedIncluded,
			boolean resourcesListChangedIncluded,
			boolean resourceSubscriptionsIncluded,
			@NonNull List<@NonNull URI> requestedResourceSubscriptionUris,
			boolean taskIdsRequested,
			@NonNull List<@NonNull String> requestedTaskIds,
			@NonNull Optional<@NonNull McpJsonObject> requestMetadata) {
		public AdmissionInput {
			requireNonNull(request);
			requireNonNull(endpoint);
			endpointPathParameters = Map.copyOf(requireNonNull(endpointPathParameters));
			requireNonNull(jsonRpcMethod);
			requireNonNull(requestId);
			requireNonNull(protocolVersion);
			requireNonNull(operationName);
			requireNonNull(clientInformation);
			requireNonNull(clientCapabilitiesJson);
			requestedResourceSubscriptionUris = List.copyOf(
					requireNonNull(requestedResourceSubscriptionUris));
			requestedTaskIds = List.copyOf(requireNonNull(requestedTaskIds));
			requireNonNull(requestMetadata);
		}

		@Override
		@NonNull
		public String toString() {
			return "AdmissionInput[endpointPathParameterCount="
					+ endpointPathParameters.size() + ", notification=" + notification
					+ ", requestIdPresent=" + requestId.isPresent()
					+ ", operationNamePresent=" + operationName.isPresent()
					+ ", clientInformationPresent=" + clientInformation.isPresent()
					+ ", requestedResourceSubscriptionUriCount="
					+ requestedResourceSubscriptionUris.size()
					+ ", requestMetadataPresent=" + requestMetadata.isPresent() + "]";
		}
	}

	@NonNull
	private static McpRequestContext requirePublicRequestContext(
			@NonNull McpApplicationInvocation invocation) {
		return requireNonNull(invocation).publicRequestContext().orElseThrow(() ->
				new IllegalStateException(
						"A production MCP invocation requires its admitted request context."));
	}

	@NonNull
	static String selectedProtocolRevision(
			@NonNull McpApplicationInvocation invocation) {
		McpApplicationInvocation requiredInvocation = requireNonNull(invocation);
		String selectedRevision = requiredInvocation.protocolProfile().revision();
		String mappedRevision = requiredInvocation.request().params().metadata()
				.protocolVersion();
		if (!selectedRevision.equals(mappedRevision))
			throw new IllegalStateException(
					"The selected MCP profile and mapped request revision disagree.");
		return selectedRevision;
	}

	@NonNull
	static Optional<@NonNull ProgressEmitter> progressEmitterFor(
			@NonNull McpApplicationInvocation invocation,
			@NonNull McpInputRequestPlan inputRequestPlan) {
		requireNonNull(invocation);
		requireNonNull(inputRequestPlan);
		McpRequestMetadata requestMetadata = invocation.request().params().metadata();
		Optional<McpProgressToken> progressToken = requestMetadata.progressToken();
		if (progressToken.isEmpty()
				|| inputRequestPlan.requiresUncommittedResponse(
						requestMetadata.clientCapabilities()))
			return Optional.empty();

		McpProgressToken token = progressToken.orElseThrow();
		return Optional.of(new ProgressEmitter() {
			@Override
			public boolean isActive() {
				return invocation.isActive() && invocation.isNotificationDeliveryActive();
			}

			@Override
			public boolean emit(double progress,
					@NonNull Optional<@NonNull Double> total,
					@NonNull Optional<@NonNull String> message)
					throws InterruptedException {
				McpJsonRpcMessage.Notification canonical = progressNotification(
						token, progress, total, message);
				return invocation.sendNotification(invocation.protocolProfile()
						.renderFrameworkNotification(
								McpProfileFrameworkNotificationKind.PROGRESS,
								canonical));
			}
		});
	}

	private static McpJsonRpcMessage.@NonNull Notification progressNotification(
			@NonNull McpProgressToken progressToken, double progress,
			@NonNull Optional<@NonNull Double> total,
			@NonNull Optional<@NonNull String> message) {
		requireNonNull(progressToken);
		requireNonNull(total);
		requireNonNull(message);
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> fields =
				new LinkedHashMap<>();
		fields.put("progressToken", progressTokenValue(progressToken));
		fields.put("progress", progressNumber(progress, "Progress"));
		total.ifPresent(value -> fields.put("total",
				progressNumber(value, "Progress total")));
		message.ifPresent(value -> fields.put("message",
				new com.soklet.internal.mcp.protocol.McpJsonString(value)));
		return new McpJsonRpcMessage.Notification("notifications/progress",
				Optional.of(new com.soklet.internal.mcp.protocol.McpJsonObject(fields)),
				com.soklet.internal.mcp.protocol.McpJsonObject.empty());
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpJsonValue progressTokenValue(
			@NonNull McpProgressToken progressToken) {
		if (progressToken instanceof McpProgressToken.StringToken stringToken)
			return new com.soklet.internal.mcp.protocol.McpJsonString(
					stringToken.value());
		if (progressToken instanceof McpProgressToken.IntegerToken integerToken)
			return new com.soklet.internal.mcp.protocol.McpJsonNumber(
					new java.math.BigDecimal(integerToken.value()));
		throw new IllegalArgumentException("Unsupported MCP progress token type.");
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpJsonNumber progressNumber(
			double value, @NonNull String description) {
		if (!Double.isFinite(value))
			throw new IllegalArgumentException(description + " must be finite.");
		java.math.BigDecimal number = java.math.BigDecimal.valueOf(
				value == 0.0d ? 0.0d : value).stripTrailingZeros();
		if (number.scale() < 0)
			number = number.setScale(0);
		return new com.soklet.internal.mcp.protocol.McpJsonNumber(
				number);
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeTool(@NonNull ToolPlan toolPlan,
			@NonNull McpInputRequestPlan inputRequestPlan,
			@NonNull McpApplicationInvocation invocation,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull McpFrameworkRequestStateRuntime requestStateRuntime)
			throws Exception {
		McpJsonRpcMessage.Request request = invocation.request();
		com.soklet.internal.mcp.protocol.McpJsonValue argumentsValue =
				request.params().fields().members().get("arguments");
		com.soklet.internal.mcp.protocol.McpJsonObject arguments =
				argumentsValue instanceof com.soklet.internal.mcp.protocol.McpJsonObject object
						? object : com.soklet.internal.mcp.protocol.McpJsonObject.empty();
		McpRequestMetadata requestMetadata = request.params().metadata();
		ToolInvocation toolInvocation = new ToolInvocation(
				invocation.sokletRequest().orElseThrow(() ->
						new IllegalStateException(
								"A production MCP tool invocation requires its Soklet request.")),
				requirePublicRequestContext(invocation),
				publicEndpoint, Map.of(), request.method(), toPublic(request.id()),
				selectedProtocolRevision(invocation), toolPlan.name(),
				requestMetadata.clientInformation().map(McpServerRuntimeBridge::toPublic),
				(McpJsonObject) toPublic(
						requestMetadata.clientCapabilities().toJsonObject()),
				requirePublicRequestContext(invocation).getRequestMetadata(),
				toPublic(invocation.admissionIdentity().admittedIdentity()),
				(McpJsonObject) toPublic(arguments),
				invocation.cancelationToken(),
				progressEmitterFor(invocation, inputRequestPlan),
				invocation::requireHandlerEntry,
				invocation.pastDeadline(),
				invocation.frameworkRequestStateContinuation().flatMap(
						continuation -> Optional.ofNullable(
								continuation.selectedLocale())),
				invocation.selectedLocale(),
				invocation.catalogAccessView().flatMap(
						CatalogAccessSession::localizationContext));
		ToolInvocationResult result = requireNonNull(
				toolPlan.invoker().invoke(toolInvocation),
				"The MCP tool invoker returned null.");

		return switch (result) {
			case ToolInvocationResult.InvalidInput ignored ->
					McpApplicationDispatchOutcome.invalidInput();
			case ToolInvocationResult.JsonRpcError error ->
					McpApplicationDispatchOutcome.applicationError(toInternal(error));
			case ToolInvocationResult.TaskCapabilityRequired ignored ->
					McpApplicationDispatchOutcome.protocolError(
							McpJsonRpcError.missingRequiredClientExtension(
									TASKS_EXTENSION_IDENTIFIER));
			case ToolInvocationResult.TaskCreated taskCreated ->
					McpApplicationDispatchOutcome.completed(
							taskResult(taskCreated.taskSnapshot(), true));
			case ToolInvocationResult.InputRequired inputRequired ->
					inputRequiredResult(inputRequired.result(), inputRequestPlan,
							toolPlan.requestStateMode(), request.method(),
							requestMetadata.clientCapabilities(), invocation,
							publicEndpoint, requestStateRuntime);
			case ToolInvocationResult.Complete complete ->
					McpApplicationDispatchOutcome.completed(toolResult(toolPlan,
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(complete.resultFields()),
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(complete.metadata()), null, false, 0));
			case ToolInvocationResult.Structured structured -> {
				Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> fields =
						new LinkedHashMap<>();
				fields.put("content",
						new com.soklet.internal.mcp.protocol.McpJsonArray(List.of()));
				String mirrorText = null;
				if (structured.retainedTree() != null) {
					// The exact sanitized result already passed the writer and schema checks.
					fields.put("structuredContent", structured.retainedTree());
				} else if (toolPlan.structuredContentMirroredAsText()) {
					var projected = McpPublicJsonValueConverter.projectWithCanonicalText(structured.structuredContent());
					fields.put("structuredContent", projected.value());
					mirrorText = projected.text();
				} else {
					fields.put("structuredContent", toInternal(structured.structuredContent()));
				}
				yield McpApplicationDispatchOutcome.completed(toolResult(toolPlan,
						new com.soklet.internal.mcp.protocol.McpJsonObject(fields),
						(com.soklet.internal.mcp.protocol.McpJsonObject)
								toInternal(structured.metadata()), mirrorText, structured.retainedTree() != null,
						structured.validatedBytes()));
			}
		};
	}

	@NonNull
	private static McpWireResult toolResult(@NonNull ToolPlan toolPlan,
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject resultFields,
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject resultMetadata,
			@Nullable String mirrorText, boolean retained, int validatedBytes) {
		McpResultMetadata metadata = new McpResultMetadata(
				Optional.empty(), resultMetadata);
		Optional<McpResultMetadata> optionalMetadata = metadata.isEmpty()
				? Optional.empty() : Optional.of(metadata);
		if (!toolPlan.structuredContentMirroredAsText())
			return McpWireResult.complete(resultFields, optionalMetadata);
		if (retained) {
			// Only the unchanged typed result has a single framework-owned text block.
			var prepared = McpLargeMirror.prepare(resultFields, validatedBytes);
			if (prepared != null) {
				McpLargeMirror mirror = prepared.large();
				if (mirror != null)
					return McpWireResult.withLargeMirror(mirror, optionalMetadata);
				mirrorText = prepared.text();
			}
		}
		com.soklet.internal.mcp.protocol.McpJsonObject unmirroredFields =
				resultFields;
		var mirrored = projectMirror(unmirroredFields, mirrorText);
		if (mirrored == null)
			return McpWireResult.complete(unmirroredFields, optionalMetadata);
		int fieldBytes = retained && validatedBytes >= McpLargeMirror.MINIMUM_SIZED_BYTES
				? mirrored.bytes() : 0;
		return McpWireResult.completeWithCompatibilityMirror(mirrored.fields(),
				unmirroredFields, optionalMetadata, fieldBytes);
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeTaskGet(
			@NonNull TaskManagerAdapter taskManagerAdapter,
			@NonNull Optional<@NonNull CatalogAccessAdapter> catalogAccessAdapter,
			@NonNull McpApplicationInvocation invocation) throws Exception {
		Optional<String> validatedTaskId = taskId(invocation.request());
		if (validatedTaskId.isEmpty())
			return McpApplicationDispatchOutcome.invalidInput();
		String taskId = validatedTaskId.orElseThrow();
		Optional<CatalogAccessSession> catalogAccessView;
		if (requireNonNull(catalogAccessAdapter).isEmpty()) {
			catalogAccessView = Optional.empty();
		} else {
			Optional<String> continuationLocale = invocation
					.frameworkRequestStateContinuation().flatMap(continuation ->
							Optional.ofNullable(continuation.selectedLocale()));
			catalogAccessView = Optional.of(requireNonNull(
					catalogAccessAdapter.orElseThrow().open(new CatalogAccessInput(
							requirePublicRequestContext(invocation),
							invocation.cancelationToken(), invocation.pastDeadline(),
							RequestObservationInput.acceptLanguageValues(
									requirePublicRequestContext(invocation).getRequest()),
							continuationLocale, invocation.selectedLocale())),
					"The MCP catalog access adapter returned null."));
		}
		Optional<TaskSnapshot> taskSnapshot = requireNonNull(
				taskManagerAdapter.findTask(requirePublicRequestContext(invocation),
						taskId, catalogAccessView),
				"The MCP task manager adapter returned null.");
		if (taskSnapshot.isEmpty())
			return McpApplicationDispatchOutcome.invalidInput();
		TaskSnapshot snapshot = taskSnapshot.orElseThrow();
		Optional<McpJsonRpcError> capabilityError = taskInputCapabilityError(snapshot,
				invocation.request().params().metadata().clientCapabilities());
		if (capabilityError.isPresent())
			return McpApplicationDispatchOutcome.protocolError(capabilityError.orElseThrow());
		return McpApplicationDispatchOutcome.completed(taskResult(snapshot, false));
	}

	@NonNull
	static Optional<@NonNull McpJsonRpcError> taskInputCapabilityError(
			@NonNull TaskSnapshot taskSnapshot,
			@NonNull McpClientCapabilities clientCapabilities) {
		McpTask task = requireNonNull(taskSnapshot).task();
		if (task.getTaskStatus() != com.soklet.McpTaskStatus.INPUT_REQUIRED)
			return Optional.empty();
		Set<McpClientCapabilityRequirement> missingCapabilities =
				new LinkedHashSet<>();
		for (McpInputRequest inputRequest : task.getInputRequests().values()) {
			McpInputRequestDeclaration declaration = toInternal(
					requireNonNull(inputRequest).getDeclaration());
			for (McpClientCapabilityRequirement capability
					: declaration.capabilities())
				if (!requireNonNull(clientCapabilities).supports(capability))
					missingCapabilities.add(capability);
		}
		if (!missingCapabilities.isEmpty())
			return Optional.of(
					McpJsonRpcError.missingRequiredClientCapabilities(
							missingCapabilities));
		return Optional.empty();
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeTaskUpdate(
			@NonNull TaskManagerAdapter taskManagerAdapter,
			@NonNull McpApplicationInvocation invocation) throws Exception {
		Optional<String> validatedTaskId = taskId(invocation.request());
		if (validatedTaskId.isEmpty())
			return McpApplicationDispatchOutcome.invalidInput();
		String taskId = validatedTaskId.orElseThrow();
		com.soklet.internal.mcp.protocol.McpJsonValue inputResponsesValue =
				invocation.request().params().fields().members().get("inputResponses");
		if (!(inputResponsesValue
				instanceof com.soklet.internal.mcp.protocol.McpJsonObject inputResponses))
			return McpApplicationDispatchOutcome.invalidInput();
		McpRequestContext requestContext = requirePublicRequestContext(invocation);
		McpInputResponses publicInputResponses = requestContext.getInputResponses();
		if (!publicInputResponses.asMap().equals(
				toPublicInputResponses(inputResponses).asMap()))
			throw new IllegalStateException(
					"Validated MCP task input responses changed before dispatch.");
		try {
			taskManagerAdapter.updateTask(requestContext, taskId,
					publicInputResponses);
		} catch (McpTaskNotFoundException exception) {
			return McpApplicationDispatchOutcome.invalidInput();
		}
		return McpApplicationDispatchOutcome.completed(McpWireResult.complete(
				com.soklet.internal.mcp.protocol.McpJsonObject.empty()));
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeTaskCancel(
			@NonNull TaskManagerAdapter taskManagerAdapter,
			@NonNull McpApplicationInvocation invocation) throws Exception {
		Optional<String> validatedTaskId = taskId(invocation.request());
		if (validatedTaskId.isEmpty())
			return McpApplicationDispatchOutcome.invalidInput();
		String taskId = validatedTaskId.orElseThrow();
		try {
			taskManagerAdapter.requestTaskCancelation(
					requirePublicRequestContext(invocation), taskId);
		} catch (McpTaskNotFoundException exception) {
			return McpApplicationDispatchOutcome.invalidInput();
		}
		return McpApplicationDispatchOutcome.completed(McpWireResult.complete(
				com.soklet.internal.mcp.protocol.McpJsonObject.empty()));
	}

	@NonNull
	private static Optional<@NonNull String> taskId(
			McpJsonRpcMessage.@NonNull Request request) {
		com.soklet.internal.mcp.protocol.McpJsonValue taskIdValue =
				requireNonNull(request).params().fields().members().get("taskId");
		if (!(taskIdValue
				instanceof com.soklet.internal.mcp.protocol.McpJsonString string)
				|| string.value().isBlank()
				|| string.value().indexOf('\r') >= 0
				|| string.value().indexOf('\n') >= 0)
			return Optional.empty();
		return Optional.of(string.value());
	}

	@NonNull
	private static McpWireResult taskResult(@NonNull TaskSnapshot taskSnapshot,
			boolean creation) {
		TaskSnapshot snapshot = requireNonNull(taskSnapshot);
		McpJsonObject fields = taskFields(snapshot, !creation);
		com.soklet.internal.mcp.protocol.McpJsonObject internalFields =
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(fields);
		com.soklet.internal.mcp.protocol.McpJsonObject internalMetadata =
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(snapshot.task().getMetadata());
		McpResultMetadata metadata = new McpResultMetadata(
				Optional.empty(), internalMetadata);
		Optional<McpResultMetadata> optionalMetadata = metadata.isEmpty()
				? Optional.empty() : Optional.of(metadata);
		if (creation)
			return McpWireResult.extension(McpResultType.extension("task"),
					internalFields, optionalMetadata);
		if (snapshot.task().getTaskStatus() == com.soklet.McpTaskStatus.COMPLETED
				&& snapshot.structuredContentMirroredAsText()) {
			com.soklet.internal.mcp.protocol.McpJsonObject unmirroredFields =
					(com.soklet.internal.mcp.protocol.McpJsonObject) toInternal(
							taskFields(snapshot, true, false));
			if (!internalFields.equals(unmirroredFields))
				return McpWireResult.completeWithCompatibilityMirror(internalFields,
						unmirroredFields, optionalMetadata);
		}
		return McpWireResult.complete(internalFields, optionalMetadata);
	}

	static com.soklet.internal.mcp.protocol.@NonNull McpJsonObject
	taskNotificationParams(
			@NonNull TaskSnapshot taskSnapshot,
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject
					subscriptionMetadata) {
		return taskNotificationParams(taskSnapshot, subscriptionMetadata, true);
	}

	static com.soklet.internal.mcp.protocol.@NonNull McpJsonObject
	taskNotificationParams(
			@NonNull TaskSnapshot taskSnapshot,
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject
					subscriptionMetadata,
			boolean includeStructuredContentTextMirror) {
		TaskSnapshot snapshot = requireNonNull(taskSnapshot);
		com.soklet.internal.mcp.protocol.McpJsonObject taskFields =
				(com.soklet.internal.mcp.protocol.McpJsonObject) toInternal(
						taskFields(snapshot, true,
								includeStructuredContentTextMirror));
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> params =
				new LinkedHashMap<>(taskFields.members());
		com.soklet.internal.mcp.protocol.McpJsonObject taskMetadata =
				(com.soklet.internal.mcp.protocol.McpJsonObject) toInternal(
						snapshot.task().getMetadata());
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> metadata =
				new LinkedHashMap<>(taskMetadata.members());
		metadata.putAll(requireNonNull(subscriptionMetadata).members());
		params.put("_meta",
				new com.soklet.internal.mcp.protocol.McpJsonObject(metadata));
		return new com.soklet.internal.mcp.protocol.McpJsonObject(params);
	}

	@NonNull
	private static McpJsonObject taskFields(@NonNull TaskSnapshot taskSnapshot,
			boolean detailed) {
		return taskFields(taskSnapshot, detailed, true);
	}

	@NonNull
	private static McpJsonObject taskFields(@NonNull TaskSnapshot taskSnapshot,
			boolean detailed, boolean includeStructuredContentTextMirror) {
		TaskSnapshot snapshot = requireNonNull(taskSnapshot);
		McpTask task = snapshot.task();
		Map<String, McpJsonValue> fields = new LinkedHashMap<>();
		fields.put("taskId", McpJsonString.fromValue(task.getTaskId()));
		fields.put("status", McpJsonString.fromValue(switch (task.getTaskStatus()) {
			case WORKING -> "working";
			case INPUT_REQUIRED -> "input_required";
			case COMPLETED -> "completed";
			case FAILED -> "failed";
			case CANCELED -> "cancelled";
		}));
		task.getTaskStatusMessage().ifPresent(value ->
				fields.put("statusMessage", McpJsonString.fromValue(value)));
		fields.put("createdAt",
				McpJsonString.fromValue(task.getCreatedAt().toString()));
		fields.put("lastUpdatedAt",
				McpJsonString.fromValue(task.getLastUpdatedAt().toString()));
		if (task.getTimeToLive().isEmpty()) {
			fields.put("ttlMs", McpJsonNull.INSTANCE);
		} else {
			long milliseconds = task.getTimeToLive().orElseThrow().toMillis();
			if (milliseconds <= 0L)
				throw new IllegalArgumentException(
						"MCP task time to live must be positive when rendered.");
			fields.put("ttlMs", McpJsonNumber.fromValue(
					java.math.BigDecimal.valueOf(milliseconds)));
		}
		task.getPollInterval().ifPresent(value -> fields.put("pollIntervalMs",
				McpJsonNumber.fromValue(java.math.BigDecimal.valueOf(
						value.toMillis()))));
		if (!detailed)
			return McpJsonObject.fromMembers(fields);

		switch (task.getTaskStatus()) {
			case WORKING, CANCELED -> {
			}
			case INPUT_REQUIRED -> fields.put("inputRequests",
					inputRequests(task.getInputRequests()));
			case COMPLETED -> {
				// Detailed completion requires the authorized, rendered result.
				// Status-only snapshots remain valid for internal authorization and
				// task-creation handles, but cannot be emitted as DetailedTask.
				if (snapshot.completedResultFields().isEmpty())
					throw new IllegalStateException("The completed MCP task result is unavailable.");
				fields.put("result", completedTaskResult(snapshot,
						includeStructuredContentTextMirror));
			}
			case FAILED -> fields.put("error", taskFailure(
					task.getFailure().orElseThrow()));
		}
		return McpJsonObject.fromMembers(fields);
	}

	@NonNull
	private static McpJsonObject inputRequests(
			@NonNull Map<@NonNull String, @NonNull McpInputRequest> inputRequests) {
		Map<String, McpJsonValue> rendered = new LinkedHashMap<>();
		for (Map.Entry<String, McpInputRequest> entry
				: requireNonNull(inputRequests).entrySet()) {
			McpInputRequest request = requireNonNull(entry.getValue());
			McpInputRequestDeclaration declaration = toInternal(
					request.getDeclaration());
			McpEmbeddedInputRequest embedded =
					McpEmbeddedInputRequest.fromDeclaration(declaration,
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(request.getParams()));
			rendered.put(requireNonNull(entry.getKey()),
					toPublic(embedded.toJsonObject()));
		}
		return McpJsonObject.fromMembers(rendered);
	}

	@NonNull
	private static McpJsonObject completedTaskResult(
			@NonNull TaskSnapshot taskSnapshot,
			boolean includeStructuredContentTextMirror) {
		McpJsonObject publicResultFields = taskSnapshot.completedResultFields()
				.orElseThrow();
		if (includeStructuredContentTextMirror
				&& taskSnapshot.structuredContentMirroredAsText()) {
			com.soklet.internal.mcp.protocol.McpJsonObject internalResultFields =
					(com.soklet.internal.mcp.protocol.McpJsonObject)
							toInternal(publicResultFields);
			publicResultFields = (McpJsonObject) toPublic(
					withStructuredContentTextMirror(internalResultFields));
		}
		Map<String, McpJsonValue> fields = new LinkedHashMap<>(
				publicResultFields.getMembers());
		fields.put("resultType", McpJsonString.fromValue("complete"));
		McpJsonObject metadata = taskSnapshot.completedResultMetadata()
				.orElseThrow();
		if (!metadata.getMembers().isEmpty())
			fields.put("_meta", metadata);
		return McpJsonObject.fromMembers(fields);
	}

	@NonNull
	private static McpJsonObject taskFailure(
			com.soklet.@NonNull McpJsonRpcError failure) {
		Map<String, McpJsonValue> fields = new LinkedHashMap<>();
		fields.put("code", McpJsonNumber.fromValue(
				java.math.BigDecimal.valueOf(failure.getCode())));
		fields.put("message", McpJsonString.fromValue(failure.getMessage()));
		failure.getData().ifPresent(value -> fields.put("data", value));
		return McpJsonObject.fromMembers(fields);
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpJsonObject
	withStructuredContentTextMirror(
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject resultFields) {
		var projection = projectMirror(resultFields, null);
		return projection == null ? resultFields : projection.fields();
	}

	private record MirrorProjection(com.soklet.internal.mcp.protocol.@NonNull McpJsonObject fields, int bytes) {}

	@Nullable
	private static MirrorProjection projectMirror(
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject resultFields,
			@Nullable String canonicalText) {
		com.soklet.internal.mcp.protocol.McpJsonValue structuredContent =
				resultFields.members().get("structuredContent");
		if (structuredContent == null)
			return null;

		com.soklet.internal.mcp.protocol.McpJsonValue contentValue =
				resultFields.members().get("content");
		if (!(contentValue instanceof com.soklet.internal.mcp.protocol.McpJsonArray
				contentArray))
			throw new IllegalArgumentException(
					"MCP tool output content must be an array.");

		String mirrorText;
		try {
			mirrorText = canonicalText == null ? CANONICAL_JSON_CODEC.toJson(structuredContent) : canonicalText;
		} catch (IllegalArgumentException exception) {
			return null;
		}
		if (mirrorText.length() > CANONICAL_JSON_CODEC.limits()
				.maximumStringLengthInCharacters())
			return null;

		List<com.soklet.internal.mcp.protocol.McpJsonValue> content =
				new ArrayList<>(contentArray.values());
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> textBlock =
				new LinkedHashMap<>();
		textBlock.put("type",
				new com.soklet.internal.mcp.protocol.McpJsonString("text"));
		textBlock.put("text", new com.soklet.internal.mcp.protocol.McpJsonString(
				mirrorText));
		content.add(new com.soklet.internal.mcp.protocol.McpJsonObject(textBlock));

		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> fields =
				new LinkedHashMap<>(resultFields.members());
		fields.put("content",
				new com.soklet.internal.mcp.protocol.McpJsonArray(content));
		com.soklet.internal.mcp.protocol.McpJsonObject mirrored =
				new com.soklet.internal.mcp.protocol.McpJsonObject(fields);
		try {
			return new MirrorProjection(mirrored, CANONICAL_JSON_CODEC.validatedByteCount(mirrored));
		} catch (IllegalArgumentException exception) {
			return null;
		}
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeCompletion(
			@NonNull CompletionPlan completionPlan,
			@NonNull McpApplicationInvocation invocation,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull String argumentName, @NonNull String argumentValue,
			@NonNull Map<@NonNull String, @NonNull String> contextArguments) throws Exception {
		McpJsonRpcMessage.Request request = invocation.request();
		McpRequestMetadata requestMetadata = request.params().metadata();
		PromptInvocation base = new PromptInvocation(
				invocation.sokletRequest().orElseThrow(() ->
						new IllegalStateException(
								"A production MCP Completion invocation requires its Soklet request.")),
				requirePublicRequestContext(invocation), publicEndpoint, Map.of(),
				request.method(), toPublic(request.id()),
				selectedProtocolRevision(invocation), completionPlan.reference(),
				requestMetadata.clientInformation().map(McpServerRuntimeBridge::toPublic),
				(McpJsonObject) toPublic(requestMetadata.clientCapabilities().toJsonObject()),
				requirePublicRequestContext(invocation).getRequestMetadata(),
				toPublic(invocation.admissionIdentity().admittedIdentity()),
				McpJsonObject.emptyInstance(), invocation.cancelationToken(),
				progressEmitterFor(invocation, McpInputRequestPlan.empty()),
				invocation::requireHandlerEntry, invocation.pastDeadline(),
				Optional.empty(), invocation.selectedLocale(),
				invocation.catalogAccessView().flatMap(
						CatalogAccessSession::localizationContext));
		com.soklet.McpArgumentCompletionResult result;
		try {
			result = requireNonNull(completionPlan.invoker().invoke(
					new CompletionInvocation(base, argumentName, argumentValue, contextArguments)),
					"The MCP Completion invoker returned null.");
		} catch (McpApplicationJsonRpcException exception) {
			// The Completion callback retains its exception-compatible signature;
			// only the exact public handler boundary creates this trusted signal.
			return McpApplicationDispatchOutcome.applicationError(exception.error());
		}
		List<com.soklet.internal.mcp.protocol.McpJsonValue> values =
				result.getValues().stream()
						.map(com.soklet.internal.mcp.protocol.McpJsonString::new)
						.map(com.soklet.internal.mcp.protocol.McpJsonValue.class::cast)
						.toList();
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> completionFields =
				new LinkedHashMap<>();
		completionFields.put("values",
				new com.soklet.internal.mcp.protocol.McpJsonArray(values));
		result.getTotal().ifPresent(total -> completionFields.put("total",
				new com.soklet.internal.mcp.protocol.McpJsonNumber(total)));
		result.getHasMore().ifPresent(hasMore -> completionFields.put("hasMore",
				com.soklet.internal.mcp.protocol.McpJsonBoolean.fromBoolean(hasMore)));
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> resultFields = Map.of("completion",
				new com.soklet.internal.mcp.protocol.McpJsonObject(completionFields));
		com.soklet.internal.mcp.protocol.McpJsonObject metadata =
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(result.getMetadata());
		McpResultMetadata resultMetadata =
				new McpResultMetadata(Optional.empty(), metadata);
		return McpApplicationDispatchOutcome.completed(McpWireResult.complete(
				new com.soklet.internal.mcp.protocol.McpJsonObject(resultFields),
				resultMetadata.isEmpty() ? Optional.empty()
						: Optional.of(resultMetadata)));
	}

	private static @NonNull McpApplicationDispatchOutcome invokeSkills(@NonNull SkillsPlan plan,
			@NonNull McpApplicationInvocation invocation, @NonNull McpEndpoint publicEndpoint) throws Exception {
		McpJsonRpcMessage.Request request = invocation.request();
		McpRequestMetadata metadata = request.params().metadata();
		Map<String, com.soklet.internal.mcp.protocol.McpJsonValue> fields = request.params().fields().members();
		Optional<String> cursor = fields.get("cursor") instanceof com.soklet.internal.mcp.protocol.McpJsonString value
				? Optional.of(value.value()) : Optional.empty();
		Optional<URI> uri = fields.get("uri") instanceof com.soklet.internal.mcp.protocol.McpJsonString value
				? Optional.of(URI.create(value.value())) : Optional.empty();
		PromptInvocation base = new PromptInvocation(
				invocation.sokletRequest().orElseThrow(() -> new IllegalStateException(
						"A production MCP Skills invocation requires its Soklet request.")),
				requirePublicRequestContext(invocation), publicEndpoint, Map.of(), request.method(),
				toPublic(request.id()), selectedProtocolRevision(invocation),
				uri.map(URI::toString).orElse(request.method()),
				metadata.clientInformation().map(McpServerRuntimeBridge::toPublic),
				(McpJsonObject) toPublic(metadata.clientCapabilities().toJsonObject()),
				requirePublicRequestContext(invocation).getRequestMetadata(),
				toPublic(invocation.admissionIdentity().admittedIdentity()),
				McpJsonObject.emptyInstance(), invocation.cancelationToken(),
				progressEmitterFor(invocation, McpInputRequestPlan.empty()), invocation::requireHandlerEntry,
				invocation.pastDeadline(), Optional.empty(), invocation.selectedLocale(), Optional.empty());
		ResourceListInvocationResult result = requireNonNull(plan.invoker().invoke(
				new SkillsInvocation(base, cursor, uri)), "The MCP Skills invoker returned null.");
		return switch (result) {
			case ResourceListInvocationResult.JsonRpcError error ->
					McpApplicationDispatchOutcome.applicationError(toInternal(error));
			case ResourceListInvocationResult.Complete complete -> {
				McpJsonValue nextCursor = complete.resultFields().getMembers().get("nextCursor");
				if (nextCursor != null && (!(nextCursor instanceof McpJsonString string)
						|| !McpCursorValidator.fitsWithinUtf8ByteLimit(string.getValue(), plan.maximumCursorSizeInBytes())))
					throw new IllegalArgumentException("Invalid MCP Skills continuation cursor.");
				yield McpApplicationDispatchOutcome.completed(
						completeResult(complete.resultFields(), complete.metadata()));
			}
		};
	}

	private static @NonNull McpApplicationDispatchOutcome invokePrompt(@NonNull PromptPlan promptPlan,
			@NonNull McpInputRequestPlan inputRequestPlan,
			@NonNull McpApplicationInvocation invocation,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull McpFrameworkRequestStateRuntime requestStateRuntime)
			throws Exception {
		McpJsonRpcMessage.Request request = invocation.request();
		com.soklet.internal.mcp.protocol.McpJsonValue argumentsValue =
				request.params().fields().members().get("arguments");
		com.soklet.internal.mcp.protocol.McpJsonObject arguments =
				argumentsValue instanceof com.soklet.internal.mcp.protocol.McpJsonObject object
						? object : com.soklet.internal.mcp.protocol.McpJsonObject.empty();
		McpRequestMetadata requestMetadata = request.params().metadata();
		PromptInvocation promptInvocation = new PromptInvocation(
				invocation.sokletRequest().orElseThrow(() ->
						new IllegalStateException(
								"A production MCP prompt invocation requires its Soklet request.")),
				requirePublicRequestContext(invocation),
				publicEndpoint, Map.of(), request.method(), toPublic(request.id()),
				selectedProtocolRevision(invocation), promptPlan.name(),
				requestMetadata.clientInformation().map(McpServerRuntimeBridge::toPublic),
				(McpJsonObject) toPublic(
						requestMetadata.clientCapabilities().toJsonObject()),
				requirePublicRequestContext(invocation).getRequestMetadata(),
				toPublic(invocation.admissionIdentity().admittedIdentity()),
				(McpJsonObject) toPublic(arguments),
				invocation.cancelationToken(),
				progressEmitterFor(invocation, inputRequestPlan),
				invocation::requireHandlerEntry,
				invocation.pastDeadline(),
				invocation.frameworkRequestStateContinuation().flatMap(
						continuation -> Optional.ofNullable(
								continuation.selectedLocale())),
				invocation.selectedLocale(),
				invocation.catalogAccessView().flatMap(
						CatalogAccessSession::localizationContext));
		PromptInvocationResult result = requireNonNull(
				promptPlan.invoker().invoke(promptInvocation),
				"The MCP prompt invoker returned null.");

		return switch (result) {
			case PromptInvocationResult.InvalidInput ignored ->
					McpApplicationDispatchOutcome.invalidInput();
			case PromptInvocationResult.JsonRpcError error ->
					McpApplicationDispatchOutcome.applicationError(toInternal(error));
			case PromptInvocationResult.InputRequired inputRequired ->
					inputRequiredResult(inputRequired.result(), inputRequestPlan,
							promptPlan.requestStateMode(), request.method(),
							requestMetadata.clientCapabilities(), invocation,
							publicEndpoint, requestStateRuntime);
			case PromptInvocationResult.Complete complete ->
					McpApplicationDispatchOutcome.completed(
							completeResult(complete.resultFields(), complete.metadata()));
		};
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeResource(@NonNull ResourcePlan resourcePlan,
			@NonNull McpInputRequestPlan inputRequestPlan,
			@NonNull McpApplicationResourceReadInvocation internalInvocation,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull McpFrameworkRequestStateRuntime requestStateRuntime)
			throws Exception {
		McpApplicationInvocation invocation = internalInvocation.invocation();
		McpJsonRpcMessage.Request request = invocation.request();
		McpRequestMetadata requestMetadata = request.params().metadata();
		ResourceInvocation resourceInvocation = new ResourceInvocation(
				invocation.sokletRequest().orElseThrow(() ->
						new IllegalStateException(
								"A production MCP resource invocation requires its Soklet request.")),
				requirePublicRequestContext(invocation),
				publicEndpoint, Map.of(), request.method(), toPublic(request.id()),
				selectedProtocolRevision(invocation), internalInvocation.uri(),
				requestMetadata.clientInformation().map(McpServerRuntimeBridge::toPublic),
				(McpJsonObject) toPublic(
						requestMetadata.clientCapabilities().toJsonObject()),
				requirePublicRequestContext(invocation).getRequestMetadata(),
				toPublic(invocation.admissionIdentity().admittedIdentity()),
				internalInvocation.uri(), internalInvocation.templateVariables(),
				invocation.cancelationToken(),
				progressEmitterFor(invocation, inputRequestPlan),
				invocation::requireHandlerEntry,
				invocation.pastDeadline(),
				invocation.frameworkRequestStateContinuation().flatMap(
						continuation -> Optional.ofNullable(
								continuation.selectedLocale())),
				invocation.selectedLocale());
		ResourceInvocationResult result = requireNonNull(
				resourcePlan.invoker().invoke(resourceInvocation),
				"The MCP resource invoker returned null.");

		return switch (result) {
			case ResourceInvocationResult.InvalidInput ignored ->
					McpApplicationDispatchOutcome.invalidInput();
			case ResourceInvocationResult.ResourceNotFound missing -> {
				McpJsonRpcError canonicalError = new McpJsonRpcError(
						McpJsonRpcError.INVALID_PARAMS, "Resource not found",
						Optional.of(new com.soklet.internal.mcp.protocol.McpJsonObject(Map.of(
								"uri", new com.soklet.internal.mcp.protocol.McpJsonString(
										missing.resourceUri().toString())))));
				yield McpApplicationDispatchOutcome.applicationError(invocation.protocolProfile()
						.renderFrameworkError(McpProfileErrorKind.RESOURCE_NOT_FOUND,
								canonicalError));
			}
			case ResourceInvocationResult.JsonRpcError error ->
					McpApplicationDispatchOutcome.applicationError(toInternal(error));
			case ResourceInvocationResult.InputRequired inputRequired ->
					inputRequiredResult(inputRequired.result(), inputRequestPlan,
							resourcePlan.requestStateMode(), request.method(),
							requestMetadata.clientCapabilities(), invocation,
							publicEndpoint, requestStateRuntime);
			case ResourceInvocationResult.Complete complete ->
					McpApplicationDispatchOutcome.completed(
							completeResult(complete.resultFields(), complete.metadata()));
		};
	}

	@NonNull
	private static McpApplicationDispatchOutcome invokeResourceList(
			@NonNull ResourceListPlan resourceListPlan,
			@NonNull McpApplicationResourceListInvocation internalInvocation,
			@NonNull McpEndpoint publicEndpoint) throws Exception {
		McpApplicationInvocation invocation = internalInvocation.invocation();
		McpJsonRpcMessage.Request request = invocation.request();
		McpRequestMetadata requestMetadata = request.params().metadata();
		List<McpJsonObject> registeredDescriptors = internalInvocation
				.registeredResourceDescriptors().stream()
				.map(McpNormalizedResourceDescriptor::toJsonObject)
				.map(McpServerRuntimeBridge::toPublic)
				.map(McpJsonObject.class::cast)
				.toList();
		ResourceListInvocation listInvocation = new ResourceListInvocation(
				invocation.sokletRequest().orElseThrow(() ->
						new IllegalStateException(
								"A production MCP resource-list invocation requires its Soklet request.")),
				requirePublicRequestContext(invocation),
				publicEndpoint, Map.of(), request.method(), toPublic(request.id()),
				selectedProtocolRevision(invocation),
				requestMetadata.clientInformation().map(McpServerRuntimeBridge::toPublic),
				(McpJsonObject) toPublic(
						requestMetadata.clientCapabilities().toJsonObject()),
				requirePublicRequestContext(invocation).getRequestMetadata(),
				toPublic(invocation.admissionIdentity().admittedIdentity()),
				internalInvocation.cursor(), registeredDescriptors,
				invocation.cancelationToken(),
				progressEmitterFor(invocation, McpInputRequestPlan.empty()),
				invocation::requireHandlerEntry,
				invocation.pastDeadline(),
				invocation.frameworkRequestStateContinuation().flatMap(
						continuation -> Optional.ofNullable(
								continuation.selectedLocale())),
				invocation.selectedLocale());
		ResourceListInvocationResult result = requireNonNull(
				resourceListPlan.invoker().orElseThrow().invoke(listInvocation),
				"The MCP resource-list invoker returned null.");

		return switch (result) {
			case ResourceListInvocationResult.JsonRpcError error ->
					McpApplicationDispatchOutcome.applicationError(toInternal(error));
			case ResourceListInvocationResult.Complete complete ->
					McpApplicationDispatchOutcome.completed(
							completeResult(complete.resultFields(), complete.metadata()));
		};
	}

	@NonNull
	private static McpWireResult completeResult(@NonNull McpJsonObject resultFields,
			@NonNull McpJsonObject metadataFields) {
		com.soklet.internal.mcp.protocol.McpJsonObject internalResultFields =
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(requireNonNull(resultFields));
		com.soklet.internal.mcp.protocol.McpJsonObject internalMetadata =
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(requireNonNull(metadataFields));
		McpResultMetadata metadata = new McpResultMetadata(
				Optional.empty(), internalMetadata);
		return McpWireResult.complete(internalResultFields,
				metadata.isEmpty() ? Optional.empty() : Optional.of(metadata));
	}

	@NonNull
	private static McpApplicationDispatchOutcome inputRequiredResult(
			@NonNull McpInputRequiredResult publicResult,
			@NonNull McpInputRequestPlan inputRequestPlan,
			@NonNull McpRequestStateMode requestStateMode,
			@NonNull String clientRequestMethod,
			@NonNull McpClientCapabilities clientCapabilities,
			@NonNull McpApplicationInvocation invocation,
			@NonNull McpEndpoint publicEndpoint,
			@NonNull McpFrameworkRequestStateRuntime requestStateRuntime)
			throws McpRequestStateUnavailableException {
		requireNonNull(publicResult);
		requireNonNull(inputRequestPlan);
		requireNonNull(requestStateMode);
		requireNonNull(clientRequestMethod);
		requireNonNull(clientCapabilities);
		requireNonNull(invocation);
		requireNonNull(publicEndpoint);
		requireNonNull(requestStateRuntime);
		Set<McpClientCapabilityRequirement> missingCapabilities =
				new LinkedHashSet<>();
		Map<String, McpInputRequestDeclaration> internalDeclarations =
				new LinkedHashMap<>();

		for (Map.Entry<String, McpInputRequest> entry
				: publicResult.getInputRequests().entrySet()) {
			McpInputRequestDeclaration internalDeclaration =
					toInternal(entry.getValue().getDeclaration());
			internalDeclarations.put(entry.getKey(), internalDeclaration);
			for (McpClientCapabilityRequirement capability
					: internalDeclaration.capabilities())
				if (!clientCapabilities.supports(capability))
					missingCapabilities.add(capability);
		}

		if (!missingCapabilities.isEmpty())
			return McpApplicationDispatchOutcome.protocolError(
					McpJsonRpcError.missingRequiredClientCapabilities(
							missingCapabilities));

		for (McpInputRequestDeclaration internalDeclaration
				: internalDeclarations.values())
			inputRequestPlan.requireDeclared(internalDeclaration);
		requireInputRequiredResultFitsJsonNodeBudget(publicResult);

		com.soklet.internal.mcp.protocol.McpJsonObject internalMetadata =
				(com.soklet.internal.mcp.protocol.McpJsonObject)
						toInternal(publicResult.getMetadata());
		McpResultMetadata metadata = new McpResultMetadata(
				Optional.empty(), internalMetadata);
		McpInputRequests.Builder requests = McpInputRequests.builder();

		for (Map.Entry<String, McpInputRequest> entry
				: publicResult.getInputRequests().entrySet())
			requests.inputRequest(entry.getKey(),
					McpEmbeddedInputRequest.fromDeclaration(
							requireNonNull(internalDeclarations.get(
									entry.getKey())),
							(com.soklet.internal.mcp.protocol.McpJsonObject)
									toInternal(entry.getValue().getParams())));

		Optional<McpJsonValue> frameworkRequestState =
				publicResult.getFrameworkRequestState();
		Optional<String> applicationRequestState =
				publicResult.getApplicationRequestState();
		Optional<String> protectedRequestState = Optional.empty();
		if (frameworkRequestState.isPresent()
				|| applicationRequestState.isPresent()) {
			if (requestStateMode == McpRequestStateMode.NONE) {
				throw new IllegalArgumentException(
						"The operation does not declare request-state support.");
			} else if (requestStateMode
					== McpRequestStateMode.APPLICATION_PROTECTED) {
				if (frameworkRequestState.isPresent())
					throw new IllegalArgumentException(
							"The operation requires application-protected request state.");
				String state = applicationRequestState.orElseThrow();
				McpRequestStateCanonicalJson.strictUtf8(state, 65_536,
						"Application-protected MCP request state");
				protectedRequestState = Optional.of(state);
			} else if (requestStateMode
					== McpRequestStateMode.FRAMEWORK_PROTECTED) {
				if (applicationRequestState.isPresent())
					throw new IllegalArgumentException(
							"The operation requires framework-protected request state.");
				McpJsonValue state = frameworkRequestState.orElseThrow();
				McpJsonRpcMessage.Request request = invocation.request();
				protectedRequestState = Optional.of(requestStateRuntime.seal(
						publicEndpoint.getPath(),
						selectedProtocolRevision(invocation),
						request.method(),
						invocation.admissionIdentity().authorizationPartition()
								.applicationKey(),
						request.params().toJsonObject(), request.id(),
						toInternal(state),
						invocation.frameworkRequestStateContinuation(),
						Optional.ofNullable(invocation.selectedLocale().get())));
			} else {
				throw new IllegalArgumentException(
						"Unsupported MCP request-state mode.");
			}
		}

		return McpApplicationDispatchOutcome.completed(McpWireResult.inputRequired(clientRequestMethod,
				publicResult.getInputRequests().isEmpty()
						? Optional.empty() : Optional.of(requests.build()),
				protectedRequestState,
				metadata.isEmpty() ? Optional.empty() : Optional.of(metadata),
				com.soklet.internal.mcp.protocol.McpJsonObject.empty()));
	}

	@NonNull
	private static McpInputRequestPlan toInternalInputRequestPlan(
			@NonNull List<com.soklet.@NonNull McpInputRequestDeclaration>
					declarations) {
		requireNonNull(declarations);
		List<McpInputRequestDeclaration> internalDeclarations =
				new ArrayList<>(declarations.size());
		for (com.soklet.McpInputRequestDeclaration declaration : declarations)
			internalDeclarations.add(toInternal(requireNonNull(declaration)));
		return new McpInputRequestPlan(internalDeclarations);
	}

	@NonNull
	private static McpInputRequestDeclaration toInternal(
			com.soklet.@NonNull McpInputRequestDeclaration declaration) {
		Set<McpClientCapabilityRequirement> capabilities =
				new LinkedHashSet<>();
		for (McpClientCapability capability : declaration.getCapabilities())
			capabilities.add(toInternal(capability));
		return new McpInputRequestDeclaration(declaration.getJsonRpcMethod(), capabilities,
				toInternal(declaration.getRequirement()));
	}

	@NonNull
	private static McpCoreClientCapability toInternal(
			@NonNull McpClientCapability capability) {
		return switch (requireNonNull(capability)) {
			case ELICITATION_FORM -> McpCoreClientCapability.ELICITATION_FORM;
			case ELICITATION_URL -> McpCoreClientCapability.ELICITATION_URL;
		};
	}

	@NonNull
	private static McpInputRequirement toInternal(
			com.soklet.@NonNull McpInputRequirement requirement) {
		return switch (requireNonNull(requirement)) {
			case REQUIRED -> McpInputRequirement.REQUIRED;
			case CONDITIONAL -> McpInputRequirement.CONDITIONAL;
		};
	}

	@NonNull
	private static McpResourceCachePolicy toInternal(@NonNull CachePlan cachePlan) {
		return new McpResourceCachePolicy(cachePlan.timeToLiveMilliseconds(),
				cachePlan.scope() == CacheScope.PUBLIC
						? McpCacheScope.PUBLIC : McpCacheScope.PRIVATE);
	}

	@NonNull
	private static McpUnknownMirroredHeaderPolicy toInternal(
			com.soklet.@NonNull McpUnknownMirroredHeaderPolicy policy) {
		return switch (requireNonNull(policy)) {
			case IGNORE -> McpUnknownMirroredHeaderPolicy.IGNORE;
			case REJECT_REQUESTS ->
					McpUnknownMirroredHeaderPolicy.REJECT_REQUESTS;
		};
	}

	/**
	 * Converts an error already identified at the application handler boundary.
	 * Interceptor failures must not enter this path.
	 *
	 * @param error intentional handler error
	 * @return the internal dispatch control signal
	 */
	@NonNull
	public static Exception applicationHandlerJsonRpcFailure(
			com.soklet.@NonNull McpJsonRpcError error) {
		requireNonNull(error);
		return new McpApplicationJsonRpcException(new McpJsonRpcError(
				error.getCode(), error.getMessage(), error.getData().map(McpServerRuntimeBridge::toInternal)));
	}

	@NonNull
	private static McpJsonRpcError toInternal(
			ResourceInvocationResult.@NonNull JsonRpcError error) {
		return new McpJsonRpcError(
				error.code(), error.message(), error.data().map(
						McpServerRuntimeBridge::toInternal));
	}

	@NonNull
	private static McpJsonRpcError toInternal(
			ToolInvocationResult.@NonNull JsonRpcError error) {
		return new McpJsonRpcError(
				error.code(), error.message(), error.data().map(
						McpServerRuntimeBridge::toInternal));
	}

	@NonNull
	private static McpJsonRpcError toInternal(
			PromptInvocationResult.@NonNull JsonRpcError error) {
		return new McpJsonRpcError(
				error.code(), error.message(), error.data().map(
						McpServerRuntimeBridge::toInternal));
	}

	@NonNull
	private static McpJsonRpcError toInternal(
			ResourceListInvocationResult.@NonNull JsonRpcError error) {
		return new McpJsonRpcError(
				error.code(), error.message(), error.data().map(
						McpServerRuntimeBridge::toInternal));
	}

	@NonNull
	private static RateLimitInput toRateLimitInput(
			@NonNull McpRateLimitContext context,
			@NonNull McpEndpoint publicEndpoint) {
		RateLimitTarget target = switch (context.target()) {
			case REQUEST -> RateLimitTarget.REQUEST;
			case TOOL -> RateLimitTarget.TOOL;
		};
		return new RateLimitInput(context.request(), publicEndpoint,
				context.protocolVersion(),
				toPublic(context.admissionIdentity().admittedIdentity()), target,
				context.jsonRpcMethod(), context.operationName());
	}

	@NonNull
	private static McpRateLimitDecision toInternalRateLimitDecision(
			@NonNull RateLimitResult result) {
		if (result instanceof RateLimitResult.Allowed)
			return McpRateLimitDecision.allowed();
		if (result instanceof RateLimitResult.Denied denied)
			return McpRateLimitDecision.denied(denied.retryAfter());
		throw new IllegalArgumentException("Unsupported MCP rate-limit result.");
	}

	@NonNull
	private static McpStreamTerminationReason toPublic(
			@NonNull StreamTerminationReason reason) {
		return toPublicTerminationReason(reason);
	}

	@NonNull
	static McpStreamTerminationReason toPublicTerminationReason(
			@NonNull StreamTerminationReason reason) {
		return switch (requireNonNull(reason)) {
			case COMPLETED -> McpStreamTerminationReason.COMPLETED;
			case CLIENT_DISCONNECTED ->
					McpStreamTerminationReason.CLIENT_DISCONNECTED;
			case APPLICATION_CANCELED, CLIENT_CANCELED ->
					McpStreamTerminationReason.REQUEST_CANCELED;
			case RESPONSE_TIMEOUT ->
					McpStreamTerminationReason.DEADLINE_EXCEEDED;
			case RESPONSE_IDLE_TIMEOUT, WRITE_FAILED ->
					McpStreamTerminationReason.WRITE_FAILED;
			case BACKPRESSURE -> McpStreamTerminationReason.BACKPRESSURE;
			case SERVER_STOPPING -> McpStreamTerminationReason.SERVER_STOPPING;
			case CLEANUP_TIMEOUT, PROTOCOL_UNSUPPORTED, PRODUCER_FAILED, INTERNAL_ERROR,
					SIMULATOR_LIMIT_EXCEEDED, UNKNOWN ->
					McpStreamTerminationReason.INTERNAL_ERROR;
		};
	}

	@NonNull
	private static McpRequestId toPublic(@NonNull McpJsonRpcId requestId) {
		if (requestId instanceof McpJsonRpcId.StringId stringId)
			return McpRequestId.fromString(stringId.value());
		if (requestId instanceof McpJsonRpcId.IntegerId integerId)
			return McpRequestId.fromInteger(integerId.value());
		throw new IllegalArgumentException("Unsupported MCP request ID.");
	}

	@NonNull
	private static McpAdmissionIdentity toPublic(
			com.soklet.internal.mcp.protocol.@NonNull McpAdmissionIdentity identity) {
		com.soklet.McpAdmissionIdentity.Builder builder =
				com.soklet.McpAdmissionIdentity.withRateLimitPartitionKey(
						identity.rateLimitPartitionKey().orElseThrow());
		identity.authorizationPartitionKey().ifPresent(
				builder::authorizationPartitionKey);
		identity.principal().ifPresent(builder::principal);
		identity.applicationContext().ifPresent(builder::applicationContext);
		return builder.build();
	}

	@NonNull
	private static McpImplementation toPublic(
			@NonNull McpImplementationMetadata metadata) {
		McpImplementation.Builder builder = McpImplementation.withNameAndVersion(
				metadata.name(), metadata.version());
		metadata.title().ifPresent(builder::title);
		metadata.description().ifPresent(builder::description);
		metadata.websiteUrl().ifPresent(builder::websiteUrl);
		return builder.build();
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpAdmissionDecision toInternal(
			@NonNull McpAdmissionDecision decision) {
		if (decision instanceof McpAdmissionDecision.Accepted accepted)
			return com.soklet.internal.mcp.protocol.McpAdmissionDecision.accepted(
					toInternal(accepted.getIdentity()));
		if (decision instanceof McpAdmissionDecision.Rejected rejected)
			return com.soklet.internal.mcp.protocol.McpAdmissionDecision.rejected(
					toInternal(rejected.getRejection()));
		throw new IllegalArgumentException("Unsupported MCP admission decision.");
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpAdmissionIdentity toInternal(
			@NonNull McpAdmissionIdentity identity) {
		com.soklet.internal.mcp.protocol.McpAdmissionIdentity.Builder builder =
				com.soklet.internal.mcp.protocol.McpAdmissionIdentity
						.withRateLimitPartitionKey(identity.getRateLimitPartitionKey());
		identity.getAuthorizationPartitionKey().ifPresent(builder::authorizationPartitionKey);
		identity.getPrincipal().ifPresent(builder::principal);
		identity.getApplicationContext().ifPresent(builder::applicationContext);
		return builder.build();
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpAdmissionRejection toInternal(
			@NonNull McpAdmissionRejection rejection) {
		Map<String, List<String>> headers = new LinkedHashMap<>();
		rejection.getHeaders().forEach((name, values) ->
				headers.put(name, List.copyOf(values)));
		com.soklet.McpJsonRpcError error = rejection.getJsonRpcError();
		return new com.soklet.internal.mcp.protocol.McpAdmissionRejection(
				rejection.getStatusCode(),
				new com.soklet.internal.mcp.protocol.McpJsonRpcError(
						error.getCode(), error.getMessage(), error.getData().map(
								McpServerRuntimeBridge::toInternal)),
				headers);
	}

	@NonNull
	private static McpInputResponses toPublicInputResponses(
			com.soklet.internal.mcp.protocol.@NonNull McpJsonObject responses) {
		Map<String, McpJsonValue> publicResponses = new LinkedHashMap<>();
		responses.members().forEach((key, value) ->
				publicResponses.put(key, toPublic(value)));
		return McpInputResponses.fromResponses(publicResponses);
	}

	@NonNull
	private static Optional<@NonNull McpJsonValue> toPublicFrameworkRequestState(
			@NonNull Optional<@NonNull McpRuntimeRequestState> requestState) {
		return requireNonNull(requestState)
				.filter(McpRuntimeFrameworkRequestState.class::isInstance)
				.map(McpRuntimeFrameworkRequestState.class::cast)
				.map(McpRuntimeFrameworkRequestState::value)
				.map(McpServerRuntimeBridge::toPublic);
	}

	@NonNull
	private static Optional<@NonNull String> toPublicApplicationRequestState(
			@NonNull Optional<@NonNull McpRuntimeRequestState> requestState) {
		return requireNonNull(requestState)
				.filter(McpRuntimeApplicationRequestState.class::isInstance)
				.map(McpRuntimeApplicationRequestState.class::cast)
				.map(McpRuntimeApplicationRequestState::value);
	}

	@NonNull
	static McpJsonValue toPublic(
			com.soklet.internal.mcp.protocol.@NonNull McpJsonValue value) {
		if (value instanceof com.soklet.internal.mcp.protocol.McpJsonString string)
			return McpJsonString.fromValue(string.value());
		if (value instanceof com.soklet.internal.mcp.protocol.McpJsonNumber number)
			return McpJsonNumber.fromValue(number.value());
		if (value instanceof com.soklet.internal.mcp.protocol.McpJsonBoolean bool)
			return McpJsonBoolean.fromValue(
					bool == com.soklet.internal.mcp.protocol.McpJsonBoolean.TRUE);
		if (value instanceof com.soklet.internal.mcp.protocol.McpJsonNull)
			return McpJsonNull.INSTANCE;
		if (value instanceof com.soklet.internal.mcp.protocol.McpJsonArray array) {
			List<McpJsonValue> elements = new ArrayList<>();
			array.values().forEach(element -> elements.add(toPublic(element)));
			return McpJsonArray.fromElements(elements);
		}
		if (value instanceof com.soklet.internal.mcp.protocol.McpJsonObject object) {
			Map<String, McpJsonValue> members = new LinkedHashMap<>();
			object.members().forEach((name, member) -> members.put(name, toPublic(member)));
			return McpJsonObject.fromMembers(members);
		}
		throw new IllegalArgumentException("Unsupported internal MCP JSON value.");
	}

	private static com.soklet.internal.mcp.protocol.@NonNull McpJsonValue toInternal(
			@NonNull McpJsonValue value) {
		return McpPublicJsonValueConverter.toInternal(value);
	}

	private static void requireInputRequiredResultFitsJsonNodeBudget(
			@NonNull McpInputRequiredResult result) {
		requireNonNull(result);
		long nodeCount = 5L;
		if (!result.getInputRequests().isEmpty())
			nodeCount = addJsonNodeCount(nodeCount, 1L,
					"MCP input-required result");
		for (McpInputRequest request : result.getInputRequests().values()) {
			nodeCount = addJsonNodeCount(nodeCount, 2L,
					"MCP input-required result");
			nodeCount = addJsonNodeCount(nodeCount,
					McpPublicJsonValueConverter.productionNodeCount(
							request.getParams()),
					"MCP input-required result");
		}
		if (result.getFrameworkRequestState().isPresent()
				|| result.getApplicationRequestState().isPresent())
			nodeCount = addJsonNodeCount(nodeCount, 1L,
					"MCP input-required result");
		if (!result.getMetadata().getMembers().isEmpty())
			addJsonNodeCount(nodeCount,
					McpPublicJsonValueConverter.productionNodeCount(
							result.getMetadata()),
					"MCP input-required result");
	}

	private static long addJsonNodeCount(long currentCount, long additionalCount,
			@NonNull String description) {
		requireNonNull(description);
		if (currentCount < 0L || additionalCount < 0L
				|| currentCount > Long.MAX_VALUE - additionalCount)
			throw new IllegalArgumentException(
					"Invalid MCP JSON node-budget accounting.");
		long nodeCount = currentCount + additionalCount;
		McpPublicJsonValueConverter.requireProductionNodeCount(
				nodeCount, description);
		return nodeCount;
	}
}
