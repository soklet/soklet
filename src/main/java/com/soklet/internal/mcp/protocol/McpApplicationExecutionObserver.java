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

import com.soklet.MetricsCollector;
import com.soklet.McpMetricsEvent;
import com.soklet.McpRequestContext;
import com.soklet.McpStreamTerminationReason;
import com.soklet.Request;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Internal two-phase observation boundary for semantic MCP metrics. Record
 * methods may be invoked while runtime transition locks are held and must only
 * enqueue immutable transition state. {@link #drain()} is invoked after those
 * locks are released and may deliver the queued transitions.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface McpApplicationExecutionObserver {
	/** Thread-bound self-wait context for owned application work, independent of metric ordering. */
	interface LifecycleScope extends AutoCloseable {
		@Override
		void close();
	}

	/** Carries the lifecycle owner into policy and cancellation workers; restores the previous binding on close. */
	@NonNull
	default LifecycleScope enterLifecycleExecution() {
		return () -> {};
	}

	/** Opaque identity for a provisionally recorded metric transition. */
	interface PendingMetricRecord {
	}

	/** Opaque request ordering identity. Implementations must not retain request data. */
	interface MetricSequence {
	}

	/** A thread-bound ordering context; entering it does not defer delivery. */
	interface MetricScope extends AutoCloseable {
		@Override
		void close();
	}

	/** Allocates an independent identity before request submission or publication. */
	@NonNull
	default MetricSequence newRequestMetricSequence() {
		return DisabledMetricSequence.INSTANCE;
	}

	/** Captures the identity for work or observation that will continue on another thread. */
	@Nullable
	default MetricSequence currentMetricSequence() {
		return null;
	}

	/** Restores the previous binding on close; null represents request-independent work. */
	@NonNull
	default MetricScope useMetricSequence(@Nullable MetricSequence sequence) {
		return () -> {};
	}

	/** Physical HTTP observation without a fabricated MCP request context. */
	interface HttpRequestObservation {
		void didFinish(int statusCode, @NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers,
				@NonNull Duration duration, @NonNull List<@NonNull Throwable> throwables);
	}

	/** Reports an application admission failure without retaining wire credentials. */
	default void didFailAdmission(@NonNull String endpointPath, @NonNull Throwable failure) {
		if (endpointPath == null || failure == null)
			throw new NullPointerException("admission failure property");
	}

	/** Reports unaccepted cancellation callback delivery after transition locks are released. */
	default void didFailCancellationDispatch(@NonNull Throwable failure) {
		if (failure == null)
			throw new NullPointerException("cancellation dispatch failure");
	}

	/** Begins HTTP observation after selection of a configured MCP endpoint path. */
	@NonNull
	default HttpRequestObservation didStartHttpRequest(@NonNull Request request, @NonNull String endpointPath) {
		if (request == null || endpointPath == null)
			throw new NullPointerException("HTTP observation property");
		return (statusCode, headers, duration, throwables) -> {};
	}

	/** Both HTTP callbacks are omitted when the paired observation budget is full. */
	default void didSkipHttpRequestObservation() {}

	/** Records one successfully opened HTTP legacy subscription channel. */
	default void recordSubscriptionOpened(@NonNull String endpointPath) {
		if (endpointPath == null)
			throw new NullPointerException("endpointPath");
	}

	/** Records one terminal HTTP legacy subscription channel. */
	default void recordSubscriptionClosed(@NonNull String endpointPath,
			@NonNull McpStreamTerminationReason reason, @NonNull Duration duration) {
		if (endpointPath == null || reason == null || duration == null)
			throw new NullPointerException("subscription close metric property");
	}

	void beginDeferral();

	/**
	 * Begins provisional metric observation for a short runtime transition. The
	 * built-in observer withholds this transition's records and later retained
	 * records in the same request sequence until its token closes, then signals
	 * asynchronous delivery. Unrelated requests remain eligible. Any cleanup
	 * thread may close that token, and repeated close is harmless.
	 */
	@NonNull
	default MetricDeferral beginRequestTransitionDeferral() {
		beginDeferral();
		return this::endDeferral;
	}

	/** Internal scope for provisional metrics produced by one runtime transition. */
	interface MetricDeferral extends AutoCloseable {
		@Override
		void close();
	}

	/** The outermost close signals asynchronous delivery for any pending events. */
	interface SelfSignalingMetricDeferral extends MetricDeferral {
	}

	@NonNull
	default PendingMetricRecord recordRequestAccepted() {
		return DisabledPendingMetricRecord.INSTANCE;
	}

	default void discardPendingMetric(
			@NonNull PendingMetricRecord pendingMetricRecord) {
		if (pendingMetricRecord == null)
			throw new NullPointerException("pendingMetricRecord");
	}

	default void recordRequestRejected() {
	}

	default void recordConnectionAccepted() {
	}

	default void recordConnectionRejected() {
	}

	@NonNull
	default PendingMetricRecord recordTransportFailure(
			MetricsCollector.@NonNull TransportFailureReason reason) {
		if (reason == null)
			throw new NullPointerException("reason");
		return DisabledPendingMetricRecord.INSTANCE;
	}

	@NonNull
	default PendingMetricRecord recordProtocolError(int code,
			@Nullable McpRequestContext requestContext) {
		return DisabledPendingMetricRecord.INSTANCE;
	}

	default void recordUnknownMirroredHeader(@NonNull String endpointPath,
			@NonNull String jsonRpcMethod) {
		if (endpointPath == null)
			throw new NullPointerException("endpointPath");
		if (jsonRpcMethod == null)
			throw new NullPointerException("jsonRpcMethod");
	}

	/** Records one bounded subscription-maintenance outcome. */
	default void recordSubscriptionMaintenance(@NonNull String endpointPath,
			McpMetricsEvent.SubscriptionMaintenance.@NonNull Work work,
			McpMetricsEvent.SubscriptionMaintenance.@NonNull Outcome outcome) {
		if (endpointPath == null)
			throw new NullPointerException("endpointPath");
		if (work == null)
			throw new NullPointerException("work");
		if (outcome == null)
			throw new NullPointerException("outcome");
	}

	/** Internal capability for dispatchers that already know the ticket identity. */
	interface Reserving extends McpApplicationExecutionObserver {
		void reserveHandlerMetric(@NonNull HandlerEvent kind, @Nullable MetricSequence sequence);
	}

	enum HandlerEvent {
		STARTED(McpMetricsEvent::handlerExecutionStarted),
		FINISHED(McpMetricsEvent::handlerExecutionFinished),
		QUEUED(McpMetricsEvent::handlerQueued),
		DEQUEUED(McpMetricsEvent::handlerDequeued),
		REJECTED(McpMetricsEvent::handlerCapacityRejected);

		private final @NonNull Supplier<@NonNull McpMetricsEvent> factory;

		HandlerEvent(@NonNull Supplier<@NonNull McpMetricsEvent> factory) {
			this.factory = factory;
		}

		@NonNull
		public McpMetricsEvent event() {
			return this.factory.get();
		}
	}

	void recordHandlerExecutionStarted();

	void recordHandlerExecutionFinished();

	void recordHandlerQueued();

	void recordHandlerDequeued();

	void recordHandlerCapacityRejected();

	void drain();

	void endDeferral();

	default void endDeferralForAsynchronousDrain() {
		endDeferral();
	}

	default void drainAsynchronously() {
		drain();
	}

	@NonNull
	static McpApplicationExecutionObserver disabledInstance() {
		return DisabledMcpApplicationExecutionObserver.INSTANCE;
	}
}

/** Shared no-op provisional metric identity. */
enum DisabledPendingMetricRecord
		implements McpApplicationExecutionObserver.PendingMetricRecord {
	INSTANCE
}

enum DisabledMetricSequence implements McpApplicationExecutionObserver.MetricSequence {
	INSTANCE
}

/**
 * Shared no-op application-execution observer.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
enum DisabledMcpApplicationExecutionObserver
		implements McpApplicationExecutionObserver {
	INSTANCE;

	@Override
	public void beginDeferral() {
	}

	@Override
	public void recordHandlerExecutionStarted() {
	}

	@Override
	public void recordHandlerExecutionFinished() {
	}

	@Override
	public void recordHandlerQueued() {
	}

	@Override
	public void recordHandlerDequeued() {
	}

	@Override
	public void recordHandlerCapacityRejected() {
	}

	@Override
	public void drain() {
	}

	@Override
	public void endDeferral() {
	}
}
