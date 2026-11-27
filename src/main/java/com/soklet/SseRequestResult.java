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

import com.soklet.internal.microhttp.StreamLifecycleCoordinator;
import com.soklet.internal.streaming.ManagedSseLifecycle;
import com.soklet.Soklet.MockSseUnicaster;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Sealed interface used by {@link Simulator#performSseRequest(Request)} during integration tests, which encapsulates the 3 logical outcomes for SSE connections: accepted handshake, rejected handshake, and general request failure.
 * <p>
 * See <a href="https://www.soklet.com/docs/testing#integration-testing">https://www.soklet.com/docs/testing#integration-testing</a> for detailed documentation.
 *
 * <p>
 * This type may gain reviewed permitted subtypes in Soklet 4.x; use a forward-compatible default when switching over its values.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface SseRequestResult permits SseRequestResult.HandshakeAccepted, SseRequestResult.HandshakeRejected, SseRequestResult.RequestFailed {
	/**
	 * Represents the result of an SSE accepted handshake when simulated by {@link Simulator#performSseRequest(Request)}.
	 * If the application terminates the stream during establishment, this result is returned with the connection
	 * already closed. The accepted response remains available, and consumer registration fails.
	 * <p>
	 * The {@link #registerEventConsumer(Consumer)} and {@link #registerCommentConsumer(Consumer)} methods can be used to "listen" for Server-Sent Events and Comments, respectively.
	 * <p>
	 * Before the first consumer registers, initializer and broadcast payloads are captured up to one combined
	 * {@link SseServer.Builder#connectionQueueCapacity(Integer) connection queue capacity}. The first registration
	 * starts simulated client reading. Thereafter, new payloads of types without a consumer are discarded;
	 * already-captured payloads remain available when that type's consumer later registers.
	 * <p>
	 * Pending deliveries to registered consumers share a separate queue-capacity bound. Captured payloads and
	 * pending deliveries can each retain at most that many payloads, excluding consumer calls already in progress.
	 * Neither limit bounds payload bytes. Overflow before reading or in pending delivery terminates the connection.
	 * Closing releases both buffers; unfinished consumer calls remain tracked through physical return.
	 * <p>
	 * The configured {@link LifecycleObserver} and {@link MetricsCollector} receive connection establishment
	 * and termination callbacks with the same immutable {@link SseConnection} metadata snapshot. Accepted
	 * connections whose initializer fails still receive the establishment pair followed by termination.
	 * The termination pair shares the first elected {@link StreamTermination}, including its original cause
	 * and duration measured at election. Terminal observation runs asynchronously after framework state is
	 * released and establishment observation finishes; {@link #close()} does not wait for application observers.
	 * Observer work remains counted until it returns, including after an incomplete simulator teardown.
	 * Consumer delivery runs synchronously on the broadcasting or registration thread; a slow
	 * consumer delays that caller and other clients in the same broadcast. Reentrant/concurrent
	 * pending deliveries have the bounded queue described above. Typed payload delivery does not
	 * produce broadcast/drop metrics, socket-write callbacks or byte/write-duration metrics.
	 * <p>
	 * The data provided when the handshake was accepted is available via {@link #getSseHandshakeResult()}, and the final data sent to the client is available via {@link #getHttpRequestResult()}.
	 */
	@ThreadSafe
	final class HandshakeAccepted implements SseRequestResult, AutoCloseable {
		private final SseHandshakeResult.@NonNull Accepted sseHandshakeResult;
		private final @NonNull Request request;
		private final @NonNull HttpRequestResult requestResult;
		private final Soklet.@NonNull MockSseServer server;
		private final @NonNull Object lock = new Object();
		private final @NonNull Channel<@NonNull SseEvent> events = new Channel<>();
		private final @NonNull Channel<@NonNull SseComment> comments = new Channel<>();
		private final @NonNull ManagedSseLifecycle lifecycle;
		private final @NonNull MockSseUnicaster unicaster;
		private final StreamLifecycleCoordinator.@NonNull Reservation reservation;
		private final @NonNull SseConnection connectionSnapshot;
		private final @NonNull CountDownLatch establishmentFinished = new CountDownLatch(1);
		private boolean establishmentEntered;
		private boolean active;
		private boolean reading;
		private int capturedPayloadCount;
		private int pendingDeliveryCount;

		HandshakeAccepted(SseHandshakeResult.@NonNull Accepted sseHandshakeResult,
				@NonNull Request request, @NonNull HttpRequestResult requestResult,
				Soklet.@NonNull MockSseServer server,
				StreamLifecycleCoordinator.@NonNull Reservation reservation) {
			this.sseHandshakeResult = requireNonNull(sseHandshakeResult);
			this.request = requireNonNull(requestResult).getEffectiveSseRequest().orElse(requireNonNull(request));
			this.requestResult = requestResult;
			this.server = requireNonNull(server);
			this.reservation = requireNonNull(reservation);
			this.connectionSnapshot = new SseConnectionSnapshot(this.request,
					requestResult.getResourceMethod().orElseThrow(), Instant.now(),
					sseHandshakeResult.getClientContext().orElse(null));
			this.unicaster = new MockSseUnicaster(this.request,
					event -> enqueue(this.events, event, false), comment -> enqueue(this.comments, comment, false));
			// Binding may immediately publish a shutdown elected before construction.
			// Terminal observation waits for initialization before reading this lifecycle.
			reservation.bindProducerFailureObserver(failure -> server.safelyLog(LogEvent.with(
					LogEventType.SSE_SERVER_INTERNAL_ERROR, "SSE initializer failed after stream termination")
					.throwable(failure).request(this.request).resourceMethod(this.connectionSnapshot.getResourceMethod()).build()));
			this.lifecycle = new ManagedSseLifecycle(reservation, this::releaseConnection);
		}

		@NonNull
		Runnable publishAcceptance(SseTerminationRegistry.@NonNull Handshake handshake) {
			return handshake.accept(this.connectionSnapshot, this.lifecycle);
		}

		void failEstablishment(@NonNull Throwable failure) {
			this.lifecycle.terminate(StreamTerminationReason.INTERNAL_ERROR, failure);
			this.establishmentFinished.countDown();
		}

		void initializeAfterAcceptance(@NonNull Runnable replay) throws Exception {
			try (var establishmentWork = this.lifecycle.retainWork()) {
				// Replay after request handling releases its interceptor/transaction scope.
				this.reservation.runProviderCallback(replay);
				this.establishmentEntered = true;
				notifyWillEstablish();
				try {
					SseClientInitializer initializer = this.sseHandshakeResult.getClientInitializer().orElse(null);
					if (this.lifecycle.isOpen() && initializer != null)
						runInitializer(initializer);
					this.lifecycle.runIfOpen(() -> {
						synchronized (this.lock) {
							this.server.registerConnection(this, this.request.getResourcePath());
							this.active = true;
						}
					});
				} finally {
					notifyDidEstablish();
				}
			} catch (Exception | Error failure) {
				if (this.reservation.reason().orElse(null) != StreamTerminationReason.APPLICATION_CANCELED)
					throw failure;
				// Cancellation won. Keep the accepted response and its original termination reason.
			} finally {
				this.establishmentFinished.countDown();
			}
			if (!this.lifecycle.isOpen() && this.reservation.reason().orElse(null) != StreamTerminationReason.APPLICATION_CANCELED)
				throw new IllegalStateException("The simulated SSE connection terminated during establishment");
		}

		private void runInitializer(@NonNull SseClientInitializer initializer) throws Exception {
			FutureTask<Boolean> task = new FutureTask<>(() -> this.lifecycle.executeInitializer(() -> {
				this.unicaster.beginInitializer();
				try {
					initializer.initialize(this.unicaster);
				} finally {
					this.unicaster.finishInitializer();
				}
			}));
			// Interrupting the initializer for stream cancellation targets this worker.
			// Forced teardown can separately interrupt establishment callbacks on the caller.
			Thread worker = Thread.ofPlatform().daemon(true).name("soklet-simulated-sse-initializer").start(task);
			boolean interrupted = false;
			try {
				for (;;) {
					try {
						task.get();
						return;
					} catch (InterruptedException hostInterrupt) {
						interrupted = true;
						worker.interrupt();
					} catch (ExecutionException failure) {
						Throwable cause = failure.getCause();
						if (cause instanceof Exception exception)
							throw exception;
						if (cause instanceof Error error)
							throw error;
						throw new IllegalStateException(cause);
					}
				}
			} finally {
				if (interrupted)
					Thread.currentThread().interrupt();
			}
		}

		private void notifyWillEstablish() {
			this.server.notifyConnectionLifecycle(this.request, this.connectionSnapshot.getResourceMethod(),
					LogEventType.LIFECYCLE_OBSERVER_WILL_ESTABLISH_SSE_CONNECTION_FAILED, "willEstablishSseConnection",
					observer -> observer.willEstablishSseConnection(this.request, this.connectionSnapshot.getResourceMethod()),
					metrics -> metrics.willEstablishSseConnection(this.request, this.connectionSnapshot.getResourceMethod()),
					this.reservation::runEstablishmentCallback);
		}

		private void notifyDidEstablish() {
			this.server.notifyConnectionLifecycle(this.request, this.connectionSnapshot.getResourceMethod(),
					LogEventType.LIFECYCLE_OBSERVER_DID_ESTABLISH_SSE_CONNECTION_FAILED, "didEstablishSseConnection",
					observer -> observer.didEstablishSseConnection(this.connectionSnapshot),
					metrics -> metrics.didEstablishSseConnection(this.connectionSnapshot), this.reservation::runEstablishmentCallback);
		}

		private void notifyTermination() {
			boolean interrupted = false;
			try {
				for (;;) {
					try { this.establishmentFinished.await(); break; }
					catch (InterruptedException ignored) { interrupted = true; }
				}
				if (!this.establishmentEntered) {
					// Termination suppressed initializer entry after the accepted response.
					notifyWillEstablish();
					notifyDidEstablish();
				}
				StreamTermination termination = this.lifecycle.termination().orElseThrow();
				this.server.notifyConnectionLifecycle(this.request, this.connectionSnapshot.getResourceMethod(),
						LogEventType.LIFECYCLE_OBSERVER_WILL_TERMINATE_SSE_CONNECTION_FAILED, "willTerminateSseConnection",
						observer -> observer.willTerminateSseConnection(this.connectionSnapshot, termination),
						metrics -> metrics.willTerminateSseConnection(this.connectionSnapshot, termination));
				this.server.notifyConnectionLifecycle(this.request, this.connectionSnapshot.getResourceMethod(),
						LogEventType.LIFECYCLE_OBSERVER_DID_TERMINATE_SSE_CONNECTION_FAILED, "didTerminateSseConnection",
						observer -> observer.didTerminateSseConnection(this.connectionSnapshot, termination),
						metrics -> metrics.didTerminateSseConnection(this.connectionSnapshot, termination));
			} finally {
				if (interrupted) Thread.currentThread().interrupt();
			}
		}

		/**
		 * Disconnects this simulated client. Repeated calls are harmless.
		 * Handshake metadata remains available. Terminal callbacks are asynchronous;
		 * this method does not wait for lifecycle observers or metrics collectors.
		 */
		@Override
		public void close() {
			this.lifecycle.terminate(StreamTerminationReason.CLIENT_DISCONNECTED, null);
		}

		/**
		 * Registers the sole event consumer and delivers buffered events in order.
		 * <p>
		 * The first event or comment consumer starts reading. New events received while only a comment consumer
		 * is registered are discarded; events captured before reading remain available to this consumer.
		 * @throws IllegalStateException if a consumer is already registered or this connection has terminated
		 */
		public void registerEventConsumer(@NonNull Consumer<@NonNull SseEvent> eventConsumer) {
			register(this.events, requireNonNull(eventConsumer));
		}

		/**
		 * Registers the sole comment consumer and delivers buffered comments in order.
		 * <p>
		 * The first event or comment consumer starts reading. New comments received while only an event consumer
		 * is registered are discarded; comments captured before reading remain available to this consumer.
		 * @throws IllegalStateException if a consumer is already registered or this connection has terminated
		 */
		public void registerCommentConsumer(@NonNull Consumer<@NonNull SseComment> commentConsumer) {
			register(this.comments, requireNonNull(commentConsumer));
		}

		private <T> void register(@NonNull Channel<T> channel, @NonNull Consumer<T> consumer) {
			boolean drain = this.lifecycle.whileOpen(() -> {
				synchronized (this.lock) {
					if (channel.consumer != null)
						throw new IllegalStateException("This simulated SSE connection already has a consumer of this type");
					channel.consumer = consumer;
					this.reading = true;
					return claimDrain(channel);
				}
			});
			if (drain)
				drain(channel);
		}

		@NonNull
		SseConnection getConnectionSnapshot() {
			return this.connectionSnapshot;
		}

		boolean isOpen() {
			return this.lifecycle.isOpen();
		}

		void broadcastEvent(@NonNull SseEvent event) {
			broadcast(this.events, event);
		}

		void broadcastComment(@NonNull SseComment comment) {
			broadcast(this.comments, comment);
		}

		private <T> void broadcast(@NonNull Channel<T> channel, T payload) {
			try {
				enqueue(channel, payload, true);
			} catch (IllegalStateException failure) {
				// A broadcaster may have snapshotted this connection just before it
				// disconnected. The terminal hook has already released its state.
				if (this.lifecycle.isOpen())
					throw failure;
			}
		}

		private <T> void enqueue(@NonNull Channel<T> channel, T payload, boolean broadcast) {
			requireNonNull(payload);
			boolean drain;
			try {
				drain = this.lifecycle.whileOpen(() -> {
					synchronized (this.lock) {
						// A reading client consumes one stream, even when the test only observes one payload type.
						if (this.reading && channel.consumer == null)
							return false;
						boolean capturedBeforeReading = !this.reading;
						int pendingCount = capturedBeforeReading ? this.capturedPayloadCount : this.pendingDeliveryCount;
						if (pendingCount >= this.server.connectionQueueCapacity)
							throw new QueueCapacityExceededException();
						channel.pending.addLast(new Pending<>(payload, broadcast, capturedBeforeReading));
						if (capturedBeforeReading)
							this.capturedPayloadCount++;
						else
							this.pendingDeliveryCount++;
						return claimDrain(channel);
					}
				});
			} catch (QueueCapacityExceededException overflow) {
				this.lifecycle.terminate(StreamTerminationReason.BACKPRESSURE, overflow);
				throw overflow;
			}
			if (drain)
				drain(channel);
		}

		private <T> boolean claimDrain(@NonNull Channel<T> channel) {
			if (channel.draining || channel.consumer == null || channel.pending.isEmpty())
				return false;
			channel.draining = true;
			return true;
		}

		private <T> void drain(@NonNull Channel<T> channel) {
			StreamLifecycleCoordinator.Reservation.Work work = this.lifecycle.retainWork();
			if (work == null)
				return;
			try (work) {
				for (;;) {
					Delivery<T> delivery;
					try {
						delivery = this.lifecycle.whileOpen(() -> {
							synchronized (this.lock) {
								if (channel.consumer == null || channel.pending.isEmpty()) {
									channel.draining = false;
									return null;
								}
								Pending<T> pending = channel.pending.removeFirst();
								if (pending.capturedBeforeReading)
									this.capturedPayloadCount--;
								else
									this.pendingDeliveryCount--;
								return new Delivery<>(channel.consumer, pending.payload, pending.broadcast);
							}
						});
					} catch (IllegalStateException terminated) {
						return;
					}
					if (delivery == null || !this.lifecycle.isOpen())
						return;
					try {
						delivery.consumer.accept(delivery.payload);
					} catch (Throwable failure) {
						handleConsumerError(failure, delivery.broadcast);
					}
				}
			}
		}

		private void releaseConnection() {
			this.server.removeTerminatedConnection(this.connectionSnapshot);
			synchronized (this.lock) {
				this.events.clear();
				this.comments.clear();
				this.capturedPayloadCount = 0;
				this.pendingDeliveryCount = 0;
				if (this.active) {
					this.server.unregisterConnection(this, this.request.getResourcePath());
					this.active = false;
				}
			}
			// Release framework state first. Application observers run independently,
			// outside both locks, and retain their physical lifetime until return.
			this.reservation.dispatchTermination(this::notifyTermination);
		}

		private void handleConsumerError(@NonNull Throwable throwable, boolean broadcast) {
			Consumer<Throwable> handler = (broadcast ? this.server.getBroadcastErrorHandler()
					: this.server.getUnicastErrorHandler()).get();
			if (handler != null) {
				try {
					handler.accept(throwable);
					return;
				} catch (Throwable ignored) {
					// Fall through to the lifecycle log sink.
				}
			}
			this.server.safelyLog(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
					"SSE simulator consumer failed").throwable(throwable).build());
		}

		/** Returns the original accepted handshake, including its headers and cookies. */
		public SseHandshakeResult.@NonNull Accepted getSseHandshakeResult() { return this.sseHandshakeResult; }

		/** Returns the initial handshake response; remains available after {@link #close()}. */
		public @NonNull HttpRequestResult getHttpRequestResult() { return this.requestResult; }

		@Override public @NonNull String toString() {
			return format("%s{sseHandshakeResult=%s}", HandshakeAccepted.class.getSimpleName(), this.sseHandshakeResult);
		}

		private static final class Channel<T> {
			private final java.util.@NonNull ArrayDeque<@NonNull Pending<T>> pending = new java.util.ArrayDeque<>();
			private @Nullable Consumer<T> consumer;
			private boolean draining;
			private void clear() { this.pending.clear(); this.consumer = null; this.draining = false; }
		}

		private record Pending<T>(T payload, boolean broadcast, boolean capturedBeforeReading) {}
		private record Delivery<T>(@NonNull Consumer<T> consumer, T payload, boolean broadcast) {}
		private static final class QueueCapacityExceededException extends IllegalStateException {
			private QueueCapacityExceededException() { super("The simulated SSE connection queue is full"); }
		}
	}
	/**
	 * Represents the result of an SSE rejected handshake (explicit rejection; connection closed) when simulated by {@link Simulator#performSseRequest(Request)}.
	 * <p>
	 * The data provided when the handshake was rejected is available via {@link #getSseHandshakeResult()}, and the final data sent to the client is available via {@link #getHttpRequestResult()}.
	 */
	@ThreadSafe
	final class HandshakeRejected implements SseRequestResult {
		private final SseHandshakeResult.@NonNull Rejected sseHandshakeResult;
		@NonNull
		private final HttpRequestResult requestResult;

		HandshakeRejected(SseHandshakeResult.@NonNull Rejected sseHandshakeResult,
											@NonNull HttpRequestResult requestResult) {
			requireNonNull(sseHandshakeResult);
			requireNonNull(requestResult);

			this.sseHandshakeResult = sseHandshakeResult;
			this.requestResult = requestResult;
		}

		/**
		 * Gets the data provided when the handshake was explicitly rejected by the {@link com.soklet.annotation.SseEventSource}-annotated <em>Resource Method</em>.
		 *
		 * @return the data provided when the handshake was rejected
		 */
		public SseHandshakeResult.@NonNull Rejected getSseHandshakeResult() {
			return this.sseHandshakeResult;
		}

		/**
		 * The result of the handshake, as written back to the client (the connection is then closed).
		 *
		 * @return the result of this request
		 */
		@NonNull
		public HttpRequestResult getHttpRequestResult() {
			return this.requestResult;
		}

		@Override
		@NonNull
		public String toString() {
			return format("%s{sseHandshakeResult=%s, requestResult=%s}", HandshakeRejected.class.getSimpleName(), getSseHandshakeResult(), getHttpRequestResult());
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (this == object)
				return true;

			if (!(object instanceof HandshakeRejected handshakeRejected))
				return false;

			return Objects.equals(getSseHandshakeResult(), handshakeRejected.getSseHandshakeResult())
					&& Objects.equals(getHttpRequestResult(), handshakeRejected.getHttpRequestResult());
		}

		@Override
		public int hashCode() {
			return Objects.hash(getSseHandshakeResult(), getHttpRequestResult());
		}
	}

	/**
	 * Represents the result of an SSE request failure (implicit rejection, e.g. an exception occurred; connection closed) when simulated by {@link Simulator#performSseRequest(Request)}.
	 * <p>
	 * The final data sent to the client is available via {@link #getHttpRequestResult()}.
	 */
	@ThreadSafe
	final class RequestFailed implements SseRequestResult {
		@NonNull
		private final HttpRequestResult requestResult;

		RequestFailed(@NonNull HttpRequestResult requestResult) {
			requireNonNull(requestResult);
			this.requestResult = requestResult;
		}

		/**
		 * The result of the handshake, as written back to the client (the connection is then closed).
		 *
		 * @return the result of this request
		 */
		@NonNull
		public HttpRequestResult getHttpRequestResult() {
			return this.requestResult;
		}

		@Override
		@NonNull
		public String toString() {
			return format("%s{requestResult=%s}", RequestFailed.class.getSimpleName(), getHttpRequestResult());
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (this == object)
				return true;

			if (!(object instanceof RequestFailed requestFailed))
				return false;

			return Objects.equals(getHttpRequestResult(), requestFailed.getHttpRequestResult());
		}

		@Override
		public int hashCode() {
			return Objects.hash(getHttpRequestResult());
		}
	}
}
