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

import com.google.errorprone.annotations.CheckReturnValue;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * A special HTTP server whose only purpose is to provide <a href="https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events/Using_server-sent_events">Server-Sent Event</a> functionality.
 * <p>
 * A Soklet application which supports Server-Sent Events will be configured with a {@link SseServer}.
 * A regular {@link HttpServer} is only required if the same application also serves ordinary HTTP <em>Resource Methods</em>.
 * <p>
 * Implementations must be thread-safe. Soklet owns lifecycle invocation of the
 * runtime returned by {@link #attach(SseTransportAttachmentContext,
 * StartupContext)}, while the transport remains responsible for the external
 * resources and activity represented by that runtime.
 * <p>
 * The built-in server treats a peer's input half-close (TCP FIN) as a disconnect,
 * even when the peer can still read. SSE clients must keep their request side open.
 * Surplus input after the handshake is discarded only up to the configured maximum
 * request size; exceeding that budget terminates the connection as
 * {@link StreamTerminationReason#CLIENT_DISCONNECTED}, with an input-limit cause.
 * {@code Last-Event-ID} is decoded as UTF-8; malformed UTF-8 is rejected. ASCII
 * event IDs offer the broadest interoperability with clients and intermediaries.
 * <p>
 * For example:
 * <pre>{@code // Set up our SSE server
 * SseServer sseServer = SseServer.fromPort(8081);
 *
 * // Wire the SSE server into our config
 * SokletConfig config = SokletConfig.withSseServer(sseServer)
 *   .build();
 *
 * // Add .httpServer(HttpServer.fromPort(8080)) if you also serve ordinary HTTP resources
 *
 * // Run the app with automatic JVM shutdown handling
 * Soklet soklet = Soklet.run(config);
 * ShutdownResult result = soklet.awaitShutdown();}</pre>
 * <p>
 * See <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a> for detailed documentation.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface SseServer extends ServerListener {
	/**
	 * Acquires the stable identity for this server's complete lifecycle graph.
	 * A decorator must return its delegate's exact identity object unchanged.
	 *
	 * @return the stable transport identity
	 */
	@NonNull
	TransportIdentity getTransportIdentity();

	/**
	 * Attaches this server to one Soklet lifecycle. If startup reaches attachment,
	 * the framework invokes this method at most once after claiming the transport
	 * identity. Attachment must remain in-memory and side-effect-free; external
	 * binding begins only when the runtime owner
	 * invokes {@link TransportRuntime#start(StartupContext)} on the returned
	 * runtime.
	 * <p>
	 * The attachment context is a framework-owned, dynamic-extent capability and
	 * must not be retained after this method returns. Values obtained from it may
	 * be retained according to their individual contracts, including its request
	 * handler and termination signal. Soklet invokes a configured outer runtime;
	 * a termination-owning enclosing transport invokes the child runtime it
	 * attached. This transport owns the work its runtime methods start and must
	 * report honest terminal evidence through the supplied signal.
	 *
	 * @param attachmentContext framework-owned composition and termination context
	 * @param startupContext startup timing and cancelation information
	 * @return this server's one-shot runtime
	 */
	@NonNull
	@CheckReturnValue
	TransportRuntime attach(@NonNull SseTransportAttachmentContext attachmentContext,
			@NonNull StartupContext startupContext);

	/**
	 * Given a {@link ResourcePath} that corresponds to a <em>Resource Method</em> annotated with {@link com.soklet.annotation.SseEventSource}, acquire a {@link SseBroadcaster} which is capable of "pushing" messages to all connected Server-Sent Event clients.
	 * <p>
	 * The default server manages one active internal broadcaster per {@link ResourcePath}
	 * while clients are connected. Each acquisition may return a distinct public
	 * handle for that path; callers must not rely on handle object identity.
	 * <p>
	 * A handle from the default server may be retained for the server's lifetime.
	 * It follows the current broadcaster across idle eviction and new connections;
	 * a broadcast while no clients are connected has no recipients.
	 * Acquisition is unavailable before startup and after transport termination.
	 * During graceful shutdown, the default server permits handle acquisition
	 * while it is still started, without admitting new connections. A sibling HTTP
	 * handler may still be draining after this SSE transport has terminated, so
	 * optional notifications should use {@code ifPresent} or a retained handle.
	 * <p>
	 * See <a href="https://www.soklet.com/docs/server-sent-events">https://www.soklet.com/docs/server-sent-events</a> for detailed documentation.
	 *
	 * @param resourcePath the {@link com.soklet.annotation.SseEventSource}-annotated <em>Resource Method</em> for which to acquire a broadcaster
	 * @return a broadcaster for the given {@link ResourcePath}, or {@link Optional#empty()} if there is no broadcaster available
	 */
	@NonNull
	Optional<? extends @NonNull SseBroadcaster> acquireBroadcaster(
			@Nullable ResourcePath resourcePath);

	/**
	 * Whether this transport subscribes before running a replay initializer and enforces the bounded
	 * replay-to-live ordering specified by {@link SseHandshakeResult.Accepted.Builder#replayInitializer}.
	 * Decorators can forward this capability to their delegate. Soklet rejects requests for replay
	 * initialization before acceptance on transports that return false.
	 *
	 * @return true when this transport implements replay initialization
	 */
	default @NonNull Boolean supportsReplayInitialization() {
		return false;
	}

	/**
	 * Terminates selected connections across this server's SSE endpoints. A decorator
	 * must forward the operation to its delegate.
	 * <p>
	 * When calling after a policy change, make that policy visible to new
	 * handshakes before calling so ordinary admission uses the current policy.
	 * <p>
	 * The call captures a cutoff when it begins. It covers accepted connections and
	 * handshakes that entered application request handling before that cutoff. A
	 * covered handshake that is still unresolved can finish the HTTP response. If
	 * accepted, Soklet checks it before initializing the stream. A connection
	 * canceled before it is admitted for activation closes without joining its
	 * broadcaster. Later handshakes go through ordinary admission. A call from an
	 * SSE resource method also covers that request if it is accepted. To exclude this handshake,
	 * pass a fresh context to {@link SseHandshakeResult#acceptWithClientContext(Object)} and exclude
	 * that exact instance by reference. Other matching handshakes can overlap and terminate each other.
	 * Use an endpoint-specific context or resource method to limit the scope. A native
	 * {@code EventSource} reconnects after its stream ends, so granting ownership on every handshake
	 * can let two clients repeatedly evict each other. For replacement, assign a fresh page ID when
	 * ownership changes, terminate the superseded ID, and check the current owner on every handshake.
	 * Reject superseded clients with HTTP {@code 204} to stop automatic reconnection.
	 * A predicate using {@link SseConnection#getClientContext(Class)} and {@link Optional#isPresent()}
	 * skips missing or incompatible contexts. Match those explicitly when the policy requires it.
	 * <p>
	 * By the time this method returns, a selected connection cannot admit another
	 * event, comment, or heartbeat. The built-in server admits a frame at the final
	 * open check after the write observers run and before the write deadline is
	 * scheduled. Its single writer may finish all or part of one already admitted
	 * frame. For events published together through {@link SseBroadcaster#broadcastEvents(java.util.List)}
	 * or {@link SseUnicaster#unicastEvents(java.util.List)}, the admitted unit is one group of at most
	 * 8 events and 16 KiB in place of one frame. Queued frames and groups are discarded. Bytes already
	 * accepted by the transport can still arrive.
	 * <p>
	 * The first termination reason wins. When this operation wins, observers and
	 * metrics collectors receive {@link StreamTerminationReason#APPLICATION_CANCELED}
	 * with an empty cause through the usual lifecycle callbacks. This method can
	 * be called from a callback and does not wait for establishment or termination
	 * callbacks, initializers, socket writers, or peers to finish. The built-in
	 * server requests interruption of an initializer running on another thread. Each canceled
	 * connection retains its lifecycle slot until outstanding work and termination callbacks finish.
	 * A reconnect during that interval can receive HTTP {@code 503} at capacity.
	 * <p>
	 * The predicate runs on the calling thread for accepted connections and can
	 * run later on a handshake thread for a covered handshake. Deferred predicates run after the
	 * handshake's request interceptor scope exits and before its initializer. Keep the predicate
	 * nonblocking. Capture the values it needs before calling, or read current in-memory state.
	 * The built-in server has already retired the handshake deadline and a peer disconnect does
	 * not interrupt a deferred predicate. Simulator teardown does not interrupt it either.
	 * The predicate runs outside framework locks and must be safe to call concurrently.
	 * If it throws, Soklet selects that
	 * connection for termination. Each scan that has failures logs one internal error
	 * with the failure count and the first exception as its cause, without rendering
	 * client contexts.
	 *
	 * @param connectionPredicate selects the connections to terminate
	 * @return the number of terminations this call elected during its scan, excluding
	 *         deferred handshake decisions. Returns zero before startup or after termination
	 * @throws UnsupportedOperationException if this transport lacks selective connection termination
	 */
	@NonNull
	default Long terminateConnections(@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate) {
		throw new UnsupportedOperationException("This SSE server does not support selective connection termination");
	}

	/**
	 * Request/response processing contract for {@link SseServer} implementations.
	 * <p>
	 * This is used internally by {@link com.soklet.Soklet} instances to "talk" to a {@link SseServer}.
	 * It's the responsibility of the {@link SseServer} to implement HTTP mechanics: read bytes from the request, write bytes to the response, and so forth.
	 * <p>
	 * <strong>Most Soklet applications will use Soklet's default {@link SseServer} implementation and therefore do not need to implement this interface directly.</strong>
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	interface RequestHandler {
		/**
		 * Callback to be invoked by a {@link SseServer} implementation after it has received a Server-Sent Event Source HTTP request but prior to writing initial data to the HTTP response.
		 * <p>
		 * <strong>Note: this method is only invoked during the initial request "handshake" - it is not called for subsequent Server-Sent Event stream writes performed via {@link SseBroadcaster#broadcastEvent(SseEvent)} invocations.</strong>
		 * <p>
		 * For example, when a Server-Sent Event Source HTTP request is received, you might immediately write an HTTP 200 OK response if all looks good, or reject with a 401 due to invalid credentials.
		 * That is the extent of the request-handling logic performed here.  The Server-Sent Event stream then remains open and can be written to via {@link SseBroadcaster#broadcastEvent(SseEvent)}.
		 * <p>
		 * The {@link SseServer} is responsible for converting its internal request representation into a {@link Request}, which a {@link com.soklet.Soklet} instance consumes and performs Soklet application request processing logic.
		 * <p>
		 * The {@link com.soklet.Soklet} instance hands an {@link HttpRequestResult} to the
		 * response consumer. Use {@link HttpRequestResult#getMarshaledResponse()} for the
		 * offered HTTP response and {@link HttpRequestResult#getSseHandshakeResult()} for
		 * the logical handshake decision. When that decision is absent, use
		 * {@link HttpRequestResult#getSseRequestHandlingFailure()} to report any original
		 * handling exception to failed-handshake observers. An absent or rejected handshake must not be
		 * inferred to be accepted from an HTTP status code alone. The transport owns
		 * terminal cleanup of the delivered handshake response: invoke
		 * {@link MarshaledResponse#close()} after response delivery or abandonment,
		 * including failure/cancelation. This releases owned channels and retained
		 * response predecessors while preserving borrowed channels. Custom transports
		 * must perform that terminal close themselves.
		 * <p>
		 * For an accepted connection, the transport preserves the
		 * {@link HttpRequestResult#getResourceMethod() routed resource method} and
		 * {@link SseHandshakeResult.Accepted#getClientContext() client context}. Decorators that
		 * retain the accepted decision must retain its resource method. After writing
		 * the accepted response and checking deferred termination predicates, it invokes any
		 * {@link SseHandshakeResult.Accepted#getClientInitializer() initializer} once if the stream
		 * is still open. Ordinary initialization finishes before broadcaster activation. When
		 * {@link SseHandshakeResult.Accepted#isReplayEnabled()} is true, subscribe first,
		 * retain selected broadcasts within the same capacity as replay writes, then deliver
		 * replay followed by retained broadcasts on success. Initializer failure,
		 * admission failure or prior termination prevents activation. The transport owns
		 * connection lifetime, queue bounds, shutdown and honest termination proof.
		 * Before reserving a stream, the transport checks the original HTTP method and the final
		 * marshaled response, including changes made by transport decorators. An accepted GET
		 * uses status 200, a single UTF-8 event-stream media type, and no finite or streaming body.
		 * A finite replacement such as a 503 is delivered and its initializer is skipped. The transport validates headers and EventSource
		 * framing and delivers establishment, failed-handshake and termination notifications
		 * to its lifecycle observer and metrics collector, containing callback failures.
		 * Establishment observation must precede termination observation even if
		 * initialization fails. See {@link SseClientInitializer} for the failure contract.
		 *
		 * @param request               a Soklet {@link Request} representation of the {@link SseServer}'s internal HTTP request data
		 * @param requestResultConsumer invoked by {@link com.soklet.Soklet} when it's time for the {@link SseServer} to write HTTP response data to the client
		 */
		void handleRequest(@NonNull Request request,
											 @NonNull Consumer<@NonNull HttpRequestResult>
													 requestResultConsumer);
	}

	/**
	 * Acquires a builder for {@link SseServer} instances.
	 *
	 * @param port the port number on which the server should listen
	 * @return the builder
	 */
	@NonNull
	static Builder withPort(@NonNull Integer port) {
		requireNonNull(port);
		validatePort(port);
		return new Builder(port);
	}

	private static void validatePort(@NonNull Integer port) {
		if (port < 0 || port > 65_535)
			throw new IllegalArgumentException("Port must be between 0 and 65535");
	}

	/**
	 * Creates a {@link SseServer} configured with the given port and default settings.
	 *
	 * @param port the port number on which the server should listen
	 * @return a {@link SseServer} instance
	 */
	@NonNull
	static SseServer fromPort(@NonNull Integer port) {
		return withPort(port).build();
	}

	/**
	 * Builder used to construct a standard implementation of {@link SseServer}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	final class Builder {
		@NonNull
		Integer port;
		@Nullable
		String host;
		@Nullable
		Duration requestHeaderTimeout;
		@Nullable
		Duration requestHandlerTimeout;
		@Nullable
		Integer requestHandlerConcurrency;
		@Nullable
		Integer requestHandlerQueueCapacity;
		@Nullable
		Duration writeTimeout;
		@Nullable
		Duration heartbeatInterval;
		@Nullable
		Integer maximumRequestSizeInBytes;
		@Nullable
		Integer maximumHeaderCount;
		@Nullable
		Integer maximumHeadersSizeInBytes;
		@Nullable
		Integer maximumRequestTargetLengthInBytes;
		@Nullable
		Integer requestReadBufferSizeInBytes;
		@Nullable
		Supplier<@NonNull ExecutorService> requestHandlerExecutorServiceSupplier;
		@Nullable
		Integer concurrentConnectionLimit;
		@Nullable
		Integer broadcasterCacheCapacity;
		@Nullable
		Integer resourcePathCacheCapacity;
		@Nullable
		Integer connectionQueueCapacity;
		@Nullable
		Integer streamingLifecycleCapacity;
		@Nullable
		Boolean verifyConnectionOnceEstablished;
		@Nullable
		IdGenerator<?> idGenerator;

		protected Builder(@NonNull Integer port) {
			requireNonNull(port);
			SseServer.validatePort(port);
			this.port = port;
		}

		/**
		 * Replaces the TCP port on which the server will listen.
		 *
		 * @param port port in the range supported by the server
		 * @return this builder
		 */
		@NonNull
		public Builder port(@NonNull Integer port) {
			requireNonNull(port);
			SseServer.validatePort(port);
			this.port = port;
			return this;
		}

		/**
		 * Sets the local host or address on which the server will listen. Passing
		 * {@code null} restores the built-in wildcard address, {@code 0.0.0.0}.
		 *
		 * @param host local host or address, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder host(@Nullable String host) {
			this.host = host;
			return this;
		}

		/**
		 * Sets the maximum duration for reading the SSE handshake request line and headers.
		 * This independent budget begins when header reading starts;
		 * header reading and parsing do not consume the request-handler budget.
		 * A read timeout after receiving bytes routes through
		 * {@link ResponseMarshaler#forUnparsedRequest(UnparsedRequest)}, whose default
		 * response is {@code 408}. An idle read timeout or EOF before complete headers
		 * closes quietly.
		 * <p>
		 * Passing {@code null} restores the built-in default of 60 seconds.
		 *
		 * @param requestHeaderTimeout the request header timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestHeaderTimeout(@Nullable Duration requestHeaderTimeout) {
			this.requestHeaderTimeout = requestHeaderTimeout;
			return this;
		}

		/**
		 * Sets the combined budget for handshake queue wait and application handling.
		 * The budget starts when the connection is accepted, pauses during request-line
		 * and header reading/parsing, and resumes with its remaining duration after
		 * successful parsing. An input rejection uses the same remaining budget for
		 * lifecycle observation and unparsed-request marshaling. Queue wait is not
		 * refunded. Queue or parsed application expiry produces a {@code 503}; expiry
		 * during rejection handling uses the original rejection's bodyless fallback.
		 * Cancellation requests interruption of a running application worker.
		 * Passing {@code null} restores the built-in timeout of 60 seconds.
		 * <p>
		 * Interruption is best effort and independent of the timeout response.
		 * The server limits simultaneous interrupt deliveries to the configured
		 * {@link #requestHandlerConcurrency(Integer) request-handler concurrency},
		 * even with a custom executor. If all delivery workers are busy, the handler
		 * may continue without receiving an interrupt.
		 *
		 * @param requestHandlerTimeout request-handler timeout, or {@code null} for
		 * the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestHandlerTimeout(@Nullable Duration requestHandlerTimeout) {
			this.requestHandlerTimeout = requestHandlerTimeout;
			return this;
		}

		/**
		 * Sets the maximum number of application handshake handlers that may
		 * execute concurrently. Passing {@code null} restores the
		 * processor-derived default of 16 times
		 * {@link Runtime#availableProcessors() available processors}, with a minimum
		 * of one.
		 * <p>
		 * Pending header-reading and parsed/queued handshake phases share an aggregate
		 * bound of this value plus {@link #requestHandlerQueueCapacity(Integer)}. Moving
		 * header reading to a separate executor does not add handshake admission capacity.
		 *
		 * @param requestHandlerConcurrency request-handler concurrency, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestHandlerConcurrency(@Nullable Integer requestHandlerConcurrency) {
			this.requestHandlerConcurrency = requestHandlerConcurrency;
			return this;
		}

		/**
		 * Sets the handshake-handler executor queue capacity. Passing {@code null}
		 * restores the default of 64 times the effective request-handler concurrency,
		 * with a minimum of one.
		 *
		 * @param requestHandlerQueueCapacity queue capacity, or {@code null} for the
		 * default
		 * @return this builder
		 */
		@NonNull
		public Builder requestHandlerQueueCapacity(@Nullable Integer requestHandlerQueueCapacity) {
			this.requestHandlerQueueCapacity = requestHandlerQueueCapacity;
			return this;
		}

		/**
		 * Sets the transport write timeout for SSE stream, handshake and rejection writes.
		 * <p>
		 * The timeout bounds each complete write, not a pause between bytes. An event
		 * that takes longer than this to deliver ends the stream even while the client
		 * is still reading, so allow for the largest event on the slowest connection.
		 * Events published together through {@link SseBroadcaster#broadcastEvents(java.util.List)} or
		 * {@link SseUnicaster#unicastEvents(java.util.List)} are written in units, and a unit that a connection's
		 * queue takes whole is one write. A unit of two or more events holds at most 8 events and 16 KiB; a larger
		 * event is written alone.
		 * <p>
		 * Passing {@code null} restores the built-in default of 30 seconds. Use
		 * {@link Duration#ZERO} to disable all of these write timeouts, including
		 * handshake and failsafe response writes.
		 *
		 * @param writeTimeout the write timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder writeTimeout(@Nullable Duration writeTimeout) {
			this.writeTimeout = writeTimeout;
			return this;
		}

		/**
		 * Sets the interval between SSE heartbeat comments. Passing {@code null}
		 * restores the built-in interval of 15 seconds.
		 * <p>
		 * At {@link #build()}, the interval must be at least one millisecond and its whole-millisecond
		 * value must fit in a {@code long}. Heartbeat waits discard fractional milliseconds.
		 * {@link Duration#ZERO} is not accepted.
		 *
		 * @param heartbeatInterval heartbeat interval, or {@code null} for the
		 * default
		 * @return this builder
		 */
		@NonNull
		public Builder heartbeatInterval(@Nullable Duration heartbeatInterval) {
			this.heartbeatInterval = heartbeatInterval;
			return this;
		}

		/**
		 * Sets the maximum accepted SSE handshake request size in bytes.
		 * <p>
		 * This limit applies to the whole received handshake request, including request line
		 * and headers. After the handshake, the same bound also limits accumulated
		 * unexpected client input; exceeding it terminates the connection.
		 * Established SSE stream writes are governed by the write timeout and
		 * connection queue capacity settings instead.
		 * Passing {@code null} restores the built-in default of 64 KiB.
		 *
		 * @param maximumRequestSizeInBytes the maximum handshake request size, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumRequestSizeInBytes(@Nullable Integer maximumRequestSizeInBytes) {
			this.maximumRequestSizeInBytes = maximumRequestSizeInBytes;
			return this;
		}

		/**
		 * Sets the maximum number of HTTP header fields accepted in one SSE handshake.
		 * Passing {@code null} restores the built-in default of 100 fields.
		 *
		 * @param maximumHeaderCount the maximum header count, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumHeaderCount(@Nullable Integer maximumHeaderCount) {
			this.maximumHeaderCount = maximumHeaderCount;
			return this;
		}

		/**
		 * Sets the maximum accepted SSE handshake header-section size in bytes.
		 * <p>
		 * This limit applies to the header bytes after the request line, including
		 * header-field line endings and the terminating blank line.
		 * Passing {@code null} restores the built-in default of 64 KiB.
		 *
		 * @param maximumHeadersSizeInBytes the maximum headers size, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumHeadersSizeInBytes(@Nullable Integer maximumHeadersSizeInBytes) {
			this.maximumHeadersSizeInBytes = maximumHeadersSizeInBytes;
			return this;
		}

		/**
		 * Sets the maximum SSE handshake request-target length accepted in bytes.
		 * Passing {@code null} restores the built-in default of 8,192 bytes.
		 *
		 * @param maximumRequestTargetLengthInBytes the maximum request-target length, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumRequestTargetLengthInBytes(@Nullable Integer maximumRequestTargetLengthInBytes) {
			this.maximumRequestTargetLengthInBytes = maximumRequestTargetLengthInBytes;
			return this;
		}

		/**
		 * Sets the socket handshake-read buffer size in bytes. Passing {@code null}
		 * restores the built-in default of 1,024 bytes.
		 *
		 * @param requestReadBufferSizeInBytes request-read buffer size, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestReadBufferSizeInBytes(@Nullable Integer requestReadBufferSizeInBytes) {
			this.requestReadBufferSizeInBytes = requestReadBufferSizeInBytes;
			return this;
		}

		/**
		 * Sets the supplier used to create the handshake-handler executor. The
		 * supplier must return a non-null, fresh, running executor for this one server
		 * lifecycle; it must not return a shared executor. The server owns the
		 * supplied executor and calls {@link ExecutorService#shutdown()} during
		 * graceful shutdown or {@link ExecutorService#shutdownNow()} during forced
		 * shutdown, which may interrupt its tasks. Passing {@code null} restores the
		 * framework-managed fixed-size executor with the effective
		 * request-handler concurrency and queue capacity.
		 * The executor must dispatch handshake work asynchronously; direct executors
		 * and caller-runs rejection policies can block connection admission.
		 * A custom executor controls its own worker and queue sizing. The configured request-handler
		 * concurrency plus queue capacity still bounds pending header-reading and application-handshake admission.
		 * <p>
		 * Event-source resource methods and {@link SseClientInitializer}s run on this executor's
		 * workers. The default executor uses virtual threads. Before a handshake or unparsed-rejection
		 * task returns its worker, Soklet clears any interrupt the task left pending, including one from
		 * a handshake timeout or application code. During forced shutdown it leaves the stop interrupt
		 * pending so the executor's workers can observe it.
		 *
		 * @param requestHandlerExecutorServiceSupplier executor supplier, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestHandlerExecutorServiceSupplier(
				@Nullable Supplier<@NonNull ExecutorService>
						requestHandlerExecutorServiceSupplier) {
			this.requestHandlerExecutorServiceSupplier = requestHandlerExecutorServiceSupplier;
			return this;
		}

		/**
		 * Sets the transport's maximum number of concurrent SSE connections. Zero disables this
		 * connection cap. Passing {@code null} restores the built-in default of 8,192.
		 * Connections above the cap can complete TCP acceptance and receive a finite
		 * HTTP 503 rejection when the request can be parsed. Early transport failures may close without a response.
		 * <p>
		 * {@link #streamingLifecycleCapacity(Integer)} separately bounds retained SSE lifetimes and
		 * defaults to 256. With both defaults, at most 256 SSE connections can be admitted.
		 * When this connection cap is positive, the ceiling is the smaller of the two limits;
		 * pending initialization or retained cleanup can reduce available lifecycle slots further.
		 * Zero leaves lifecycle admission bounded. Configure both limits when increasing client capacity.
		 *
		 * @param concurrentConnectionLimit concurrent connection limit, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder concurrentConnectionLimit(@Nullable Integer concurrentConnectionLimit) {
			this.concurrentConnectionLimit = concurrentConnectionLimit;
			return this;
		}

		/**
		 * Sets the initial active-broadcaster registry capacity. This is an
		 * allocation hint, not a maximum number of broadcaster routes, and must be greater than zero. Passing
		 * {@code null} restores the built-in default of 1,024 entries.
		 *
		 * @param broadcasterCacheCapacity broadcaster registry initial capacity, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder broadcasterCacheCapacity(@Nullable Integer broadcasterCacheCapacity) {
			this.broadcasterCacheCapacity = broadcasterCacheCapacity;
			return this;
		}

		/**
		 * Sets the Resource Path declaration cache capacity, which must be greater than zero. Passing {@code null}
		 * restores the built-in default of 8,192 entries.
		 *
		 * @param resourcePathCacheCapacity Resource Path cache capacity, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder resourcePathCacheCapacity(@Nullable Integer resourcePathCacheCapacity) {
			this.resourcePathCacheCapacity = resourcePathCacheCapacity;
			return this;
		}

		/**
		 * Sets each connection's pending application-write queue capacity. The same
		 * hard bound applies while client-initializer catch-up writes are buffered
		 * before connection activation. With replay initialization, held live broadcasts and
		 * replay writes together count toward this bound. An initializer may fill the capacity exactly;
		 * Soklet's optional one-time connection-verification heartbeat does not
		 * consume an application slot. Each event of a group published through
		 * {@link SseBroadcaster#broadcastEvents(java.util.List)} or
		 * {@link SseUnicaster#unicastEvents(java.util.List)} counts as one pending write.
		 * Passing {@code null} restores the built-in
		 * default of 128 pending application writes per connection.
		 * <p>
		 * A broadcast that finds a connection's queue full closes that connection
		 * with {@link StreamTerminationReason#BACKPRESSURE} and discards the writes
		 * still queued for it. Set the capacity above the largest burst the
		 * application broadcasts.
		 *
		 * @param connectionQueueCapacity connection queue capacity, or {@code null}
		 * for the default
		 * @return this builder
		 */
		@NonNull
		public Builder connectionQueueCapacity(@Nullable Integer connectionQueueCapacity) {
			this.connectionQueueCapacity = connectionQueueCapacity;
			return this;
		}

		/**
		 * Sets the maximum number of admitted SSE connection lifetimes, including pending initialization.
		 * <p>
		 * A terminated connection retains its lifecycle slot while admitted initializer or connection work remains
		 * physically outstanding. This bound is independent of {@link #concurrentConnectionLimit(Integer)}.
		 * Passing {@code null} restores the current default of 256.
		 * The two defaults together admit at most 256 SSE lifetimes.
		 * <p>
		 * Lifecycle admission occurs after application handshake handling, before writing an accepted response
		 * or invoking its initializer. The handshake method may therefore run before a capacity {@code 503}.
		 * Initializers should own work that requires an admitted connection.
		 * <p>
		 * At {@link #build()}, the effective capacity must be between 1 and {@code Integer.MAX_VALUE / 2}, inclusive.
		 *
		 * @param streamingLifecycleCapacity the lifecycle capacity, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingLifecycleCapacity(@Nullable Integer streamingLifecycleCapacity) {
			this.streamingLifecycleCapacity = streamingLifecycleCapacity;
			return this;
		}

		/**
		 * Sets whether Soklet verifies that an SSE connection remains usable after
		 * its handshake. Passing {@code null} restores the built-in default of
		 * {@code true} (verification enabled).
		 *
		 * @param verifyConnectionOnceEstablished whether to verify established
		 * connections, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder verifyConnectionOnceEstablished(@Nullable Boolean verifyConnectionOnceEstablished) {
			this.verifyConnectionOnceEstablished = verifyConnectionOnceEstablished;
			return this;
		}

		/**
		 * Sets the request ID generator. Passing {@code null} restores
		 * {@link IdGenerator#defaultInstance() the built-in default generator}.
		 *
		 * @param idGenerator request ID generator, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder idGenerator(@Nullable IdGenerator<?> idGenerator) {
			this.idGenerator = idGenerator;
			return this;
		}

		/**
		 * Builds one stopped, one-shot SSE transport.
		 *
		 * @return configured SSE server
		 * @throws IllegalArgumentException if the effective configuration is invalid
		 */
		@NonNull
		public SseServer build() {
			return new DefaultSseServer(this);
		}
	}
}
