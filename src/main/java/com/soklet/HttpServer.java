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
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Contract for HTTP server implementations that are designed to be managed by a {@link com.soklet.Soklet} instance.
 * <p>
 * <strong>Most Soklet applications will use the default {@link HttpServer} (constructed via the {@link #withPort(Integer)} builder factory method) and therefore do not need to implement this interface directly.</strong>
 * <p>
 * Implementations must be thread-safe. Soklet owns lifecycle invocation of the
 * runtime returned by {@link #attach(HttpTransportAttachmentContext,
 * StartupContext)}, while the transport remains responsible for the external
 * resources and activity represented by that runtime.
 * <p>
 * For example:
 * <pre>{@code  SokletConfig config = SokletConfig.withHttpServer(
 *   HttpServer.fromPort(8080)
 * ).build();
 *
 * System.out.println("Soklet starting");
 * Soklet soklet = Soklet.run(config);
 * ShutdownResult result = soklet.awaitShutdown();}</pre>
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface HttpServer extends ServerListener {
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
	TransportRuntime attach(@NonNull HttpTransportAttachmentContext attachmentContext,
			@NonNull StartupContext startupContext);

	/**
	 * Request/response processing contract for {@link HttpServer} implementations.
	 * <p>
	 * This is used internally by {@link com.soklet.Soklet} instances to "talk" to a {@link HttpServer}. It's the responsibility of the {@link HttpServer} to implement HTTP mechanics: read bytes from the request, write bytes to the response, and so forth.
	 * <p>
	 * <strong>Most Soklet applications will use Soklet's default {@link HttpServer} implementation and therefore do not need to implement this interface directly.</strong>
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	@FunctionalInterface
	interface RequestHandler {
		/**
		 * Callback to be invoked by a {@link HttpServer} implementation after it has received an HTTP request but prior to writing an HTTP response.
		 * <p>
		 * The {@link HttpServer} is responsible for converting its internal request representation into a {@link Request}, which a {@link com.soklet.Soklet} instance consumes and performs Soklet application request processing logic.
		 * <p>
		 * The {@link com.soklet.Soklet} instance will generate a {@link MarshaledResponse} for the request, which it "hands back" to the {@link HttpServer} to be sent over the wire to the client.
		 * The receiving transport owns delivery and terminal cleanup. Call {@link MarshaledResponse#close()}
		 * after delivery completes or is abandoned, including write failure and streaming cancelation.
		 * This closes owned file-channel bodies and predecessor channels retained by response transformations;
		 * borrowed channels and unopened path-backed bodies are unaffected. Soklet does not perform that
		 * terminal cleanup on a custom transport's behalf.
		 *
		 * @param request               a Soklet {@link Request} representation of the {@link HttpServer}'s internal HTTP request data
		 * @param requestResultConsumer invoked by {@link com.soklet.Soklet} when it's time for the {@link HttpServer} to write HTTP response data to the client
		 */
		void handleRequest(@NonNull Request request,
											 @NonNull Consumer<@NonNull HttpRequestResult>
													 requestResultConsumer);
	}

	/**
	 * Acquires a builder for {@link HttpServer} instances.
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
	 * Creates a {@link HttpServer} configured with the given port and default settings.
	 *
	 * @param port the port number on which the server should listen
	 * @return a {@link HttpServer} instance
	 */
	@NonNull
	static HttpServer fromPort(@NonNull Integer port) {
		return withPort(port).build();
	}

	/**
	 * Builder used to construct a standard implementation of {@link HttpServer}.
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
		Integer concurrency;
		@Nullable
		Duration requestHeaderTimeout;
		@Nullable
		Duration requestBodyTimeout;
		@Nullable
		Duration responseWriteIdleTimeout;
		@Nullable
		ResponseCompressor responseCompressor;
		@Nullable
		RequestDecompressionPolicy requestDecompressionPolicy;
		@Nullable
		Duration requestHandlerTimeout;
		@Nullable
		Integer requestHandlerConcurrency;
		@Nullable
		Integer requestHandlerQueueCapacity;
		@Nullable
		Duration socketSelectTimeout;
		@Nullable
		Integer maximumRequestSizeInBytes;
		@Nullable
		Integer maximumRequestBodySizeInBytes;
		@Nullable
		Integer maximumHeaderCount;
		@Nullable
		Integer maximumHeadersSizeInBytes;
		@Nullable
		Integer maximumRequestTargetLengthInBytes;
		@Nullable
		Integer requestReadBufferSizeInBytes;
		@Nullable
		Integer socketPendingConnectionLimit;
		@Nullable
		Integer concurrentConnectionLimit;
		@Nullable
		MultipartParser multipartParser;
		@Nullable
		Supplier<@NonNull ExecutorService> requestHandlerExecutorServiceSupplier;
		@Nullable
		Supplier<@NonNull ExecutorService> streamingExecutorServiceSupplier;
		@Nullable
		Integer streamingLifecycleCapacity;
		@Nullable
		Integer streamingCallbackConcurrency;
		@Nullable
		Duration streamingCleanupTimeout;
		@Nullable
		Integer streamingQueueCapacityInBytes;
		@Nullable
		Integer streamingChunkSizeInBytes;
		@Nullable
		Duration streamingResponseTimeout;
		@Nullable
		Duration streamingResponseIdleTimeout;
		@Nullable
		IdGenerator<?> idGenerator;

		private Builder(@NonNull Integer port) {
			requireNonNull(port);
			HttpServer.validatePort(port);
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
			HttpServer.validatePort(port);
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
		 * Sets the transport event-loop concurrency. Passing {@code null} restores
		 * the built-in default of
		 * {@link Runtime#availableProcessors() available processors}.
		 *
		 * @param concurrency event-loop concurrency, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder concurrency(@Nullable Integer concurrency) {
			this.concurrency = concurrency;
			return this;
		}

		/**
		 * Sets the absolute duration for reading the HTTP request line and headers.
		 * On a persistent connection, this timer also bounds keep-alive idle time and starts
		 * again after the previous response completes. The next request shares that remaining
		 * idle/header budget; receiving a header byte does not reset it. Coordinate this value
		 * with upstream connection-reuse timeouts.
		 * An in-progress read timeout routes through
		 * {@link ResponseMarshaler#forUnparsedRequest(UnparsedRequest)}, whose default
		 * response is {@code 408}. A timeout without request bytes closes quietly.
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
		 * Sets the maximum duration for reading the HTTP request body after the request
		 * line and headers have been received. A read timeout routes through
		 * {@link ResponseMarshaler#forUnparsedRequest(UnparsedRequest)}, whose default
		 * response is {@code 408}.
		 * <p>
		 * Passing {@code null} restores the built-in default of 60 seconds.
		 *
		 * @param requestBodyTimeout the request body timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestBodyTimeout(@Nullable Duration requestBodyTimeout) {
			this.requestBodyTimeout = requestBodyTimeout;
			return this;
		}

		/**
		 * Sets the maximum idle duration while writing a non-streaming HTTP response.
		 * <p>
		 * The timeout is reset each time response bytes are written to the socket.
		 * Use {@link Duration#ZERO} to disable this timeout.
		 * <p>
		 * Passing {@code null} restores the built-in default of 60 seconds.
		 *
		 * @param responseWriteIdleTimeout the response write idle timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder responseWriteIdleTimeout(@Nullable Duration responseWriteIdleTimeout) {
			this.responseWriteIdleTimeout = responseWriteIdleTimeout;
			return this;
		}

		/**
		 * Sets the response compressor used by the standard HTTP server to plan compression of eligible
		 * finalized in-memory byte-array and byte-buffer responses.
		 * <p>
		 * The compressor chooses a {@link ResponseCompressionPlan}, including its codec and optional
		 * application-owned cache callback. Soklet enforces HTTP eligibility and client acceptance of
		 * the selected content coding, and manages response headers. File, streaming, range, already-encoded,
		 * transfer-encoded, and otherwise bodyless responses are excluded. For {@code HEAD}, planning
		 * can inspect the corresponding uncompressed representation, but no compression or cache callback runs.
		 * <p>
		 * Passing {@code null} restores {@link ResponseCompressor#disabledInstance() disabled compression}.
		 * Request-body decompression is configured separately by {@link #requestDecompressionPolicy(RequestDecompressionPolicy)}.
		 *
		 * @param responseCompressor the response compressor, or {@code null} for the disabled default
		 * @return this builder
		 */
		@NonNull
		public Builder responseCompressor(@Nullable ResponseCompressor responseCompressor) {
			this.responseCompressor = responseCompressor;
			return this;
		}

		/**
		 * Sets the policy used by the standard HTTP server to decide whether and how gzip-compressed
		 * request bodies are transparently decompressed before request handling.
		 * <p>
		 * Passing {@code null} restores
		 * {@link RequestDecompressionPolicy#disabledInstance() the built-in disabled policy},
		 * under which request bodies are passed to handlers exactly as received. See
		 * {@link RequestDecompressionPolicy} for enabled-mode behavior, including
		 * decompression-bomb limits and rejection status codes.
		 *
		 * @param requestDecompressionPolicy the request decompression policy to use, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder requestDecompressionPolicy(@Nullable RequestDecompressionPolicy requestDecompressionPolicy) {
			this.requestDecompressionPolicy = requestDecompressionPolicy;
			return this;
		}

		/**
		 * Sets the maximum duration of application request handling, including time
		 * queued on the request-handler executor. Admitted requests keep their
		 * original deadlines during graceful shutdown. Expiry claims a 503 response
		 * and requests interruption of a running handler. Passing {@code null}
		 * restores the built-in timeout of 60 seconds.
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
		 * Sets the maximum number of application request handlers that may execute
		 * concurrently. Passing {@code null} restores the transport-derived default:
		 * 16 times the effective event-loop concurrency, with a minimum of one.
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
		 * Sets the request-handler executor queue capacity. Passing {@code null}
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
		 * Sets the maximum idle duration of one socket-selection wait. Passing
		 * {@code null} restores the built-in default of 100 milliseconds.
		 * The duration must be positive. The selection loop shortens this maximum
		 * wait to the earliest pending transport timer. Timer enforcement still
		 * depends on the worker returning to the loop; this setting does not guarantee
		 * exact deadline execution when the worker is busy.
		 *
		 * @param socketSelectTimeout socket-selection timeout, or {@code null} for
		 * the default
		 * @return this builder
		 */
		@NonNull
		public Builder socketSelectTimeout(@Nullable Duration socketSelectTimeout) {
			this.socketSelectTimeout = socketSelectTimeout;
			return this;
		}

		/**
		 * Sets the pending TCP connection limit supplied to the listening socket.
		 * Passing {@code null} restores the built-in value {@code 0}, which requests
		 * the platform's implementation-specific default backlog.
		 *
		 * @param socketPendingConnectionLimit pending connection limit, or
		 * {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder socketPendingConnectionLimit(@Nullable Integer socketPendingConnectionLimit) {
			this.socketPendingConnectionLimit = socketPendingConnectionLimit;
			return this;
		}

		/**
		 * Sets the maximum number of concurrent client connections. Passing
		 * {@code null} restores the built-in default of 8,192. An explicit value of
		 * {@code 0} disables Soklet's connection cap. A connection above the cap can
		 * complete TCP acceptance and is then closed without an HTTP response.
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
		 * Sets the maximum accepted HTTP request size in bytes.
		 * <p>
		 * This limit applies to the whole received HTTP request, including request line,
		 * headers, transfer framing, and body bytes. Applications that think in terms of
		 * payload size should leave room for request metadata and protocol framing.
		 * Passing {@code null} restores the built-in default of 10 MiB.
		 * The standard parser also limits method tokens to 64 bytes and chunk-size lines
		 * (including extensions, excluding CRLF) to 8,192 bytes. Exceeding either bound
		 * is a malformed request, independent of this aggregate limit.
		 *
		 * @param maximumRequestSizeInBytes the maximum request size, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder maximumRequestSizeInBytes(@Nullable Integer maximumRequestSizeInBytes) {
			this.maximumRequestSizeInBytes = maximumRequestSizeInBytes;
			return this;
		}

		/**
		 * Sets the maximum accepted HTTP request-body size in bytes, independently
		 * from the aggregate request-size limit.
		 * <p>
		 * This limit is measured on the received body payload after HTTP transfer
		 * framing has been removed and before optional {@code Content-Encoding}
		 * decompression. Transfer-framing bytes remain subject to the aggregate limit.
		 * <p>
		 * The body-only limit must not exceed the effective
		 * {@link #maximumRequestSizeInBytes(Integer) aggregate request limit}.
		 * Passing {@code null} makes it track that aggregate limit, whose built-in
		 * default is 10 MiB. Setter order does not affect either configured value.
		 *
		 * @param maximumRequestBodySizeInBytes the maximum request-body size, or
		 * {@code null} to track the aggregate request limit
		 * @return this builder
		 */
		@NonNull
		public Builder maximumRequestBodySizeInBytes(
				@Nullable Integer maximumRequestBodySizeInBytes) {
			this.maximumRequestBodySizeInBytes = maximumRequestBodySizeInBytes;
			return this;
		}

		/**
		 * Sets the maximum number of HTTP header fields accepted in one request.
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
		 * Sets the maximum accepted HTTP header-section size in bytes.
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
		 * Sets the maximum request-target length accepted in bytes.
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
		 * Sets the socket request-read buffer size in bytes. Passing {@code null}
		 * restores the built-in default of 64 KiB.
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
		 * Sets the multipart parser. Passing {@code null} restores
		 * {@link MultipartParser#defaultInstance() the built-in default parser}.
		 *
		 * @param multipartParser multipart parser, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder multipartParser(@Nullable MultipartParser multipartParser) {
			this.multipartParser = multipartParser;
			return this;
		}

		/**
		 * Sets the supplier used to create the request-handler executor. The
		 * supplier must return a non-null, fresh, running executor for this one server
		 * lifecycle; it must not return a shared executor. The server owns the
		 * supplied executor and calls {@link ExecutorService#shutdown()} during
		 * graceful shutdown or {@link ExecutorService#shutdownNow()} during forced
		 * shutdown, which may interrupt its tasks. Passing {@code null} restores the
		 * framework-managed fixed-size executor with the effective
		 * request-handler concurrency and queue capacity.
		 * <p>
		 * The executor must dispatch asynchronously. Direct or caller-runs execution
		 * is rejected before application entry with a 503 response and connection
		 * closure. Use a throwing rejection policy when executor capacity is
		 * exhausted. Custom executor concurrency and queue
		 * limits remain the application's responsibility.
		 * <p>
		 * Before a request-handler or unparsed-rejection task returns its worker to this
		 * executor, Soklet clears any interrupt the task left pending, including one from a
		 * handler timeout or application code. During forced shutdown it leaves the stop
		 * interrupt pending so the executor's workers can observe it.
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
		 * Sets the executor service supplier used to run streaming response producers.
		 *
		 * The supplier must return a non-null, fresh, running executor for this one
		 * server lifecycle; it must not return a shared executor. The server owns the
		 * supplied executor and calls {@link ExecutorService#shutdown()} during
		 * graceful shutdown or {@link ExecutorService#shutdownNow()} during forced
		 * shutdown, which may interrupt its tasks. Passing {@code null} restores a
		 * framework-managed virtual-thread-per-task executor. Each admitted streaming
		 * producer gets its own thread, bounded by streaming lifecycle admission.
		 * <p>
		 * The executor must dispatch tasks asynchronously and reject unavailable work
		 * with {@link java.util.concurrent.RejectedExecutionException}. Running a task
		 * inline, including through a caller-runs rejection policy, is rejected before
		 * invoking the streaming producer. Soklet submits a framework execution envelope
		 * before committing streaming headers; application production waits for transport
		 * activation. Admission or executor rejection yields a failsafe {@code 503} response.
		 * A custom executor must have capacity to start accepted producer work promptly;
		 * queueing behind long-lived producers delays an already accepted response.
		 * Before returning a producer task to this executor, Soklet retires its
		 * interrupt-delivery fence and clears the worker's interrupt status so it
		 * cannot carry over to the next task.
		 *
		 * @param streamingExecutorServiceSupplier the executor service supplier, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingExecutorServiceSupplier(
				@Nullable Supplier<@NonNull ExecutorService>
						streamingExecutorServiceSupplier) {
			this.streamingExecutorServiceSupplier = streamingExecutorServiceSupplier;
			return this;
		}

		/**
		 * Sets the maximum number of admitted streaming response lifetimes.
		 * <p>
		 * A lifetime includes production, transport delivery, and outstanding managed cleanup or callbacks.
		 * A cleanup deadline does not release its slot while physical work remains. Exhausted admission yields
		 * a failsafe {@code 503} response before streaming headers are committed or the producer is invoked.
		 * Passing {@code null} restores the built-in default of 256.
		 * <p>
		 * At {@link #build()}, the effective capacity must be between 1 and {@code Integer.MAX_VALUE / 2}, inclusive,
		 * and must be at least the effective {@link #streamingCallbackConcurrency(Integer) callback concurrency}.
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
		 * Sets the worker concurrency for streaming cancelation batches and unadmitted rejection observers.
		 * <p>
		 * These workers are separate from response producers and transport event loops. Normal resource finalization
		 * still runs on the producer thread. Precommit rejection observers are offered to these same workers after the finite response is offered,
		 * using a separately bounded allowance that does not consume admitted streams' reserved jobs.
		 * Capacity exhaustion while accepting omits that observation and logs
		 * {@link LogEventType#RESPONSE_STREAM_CANCELED}; omissions during graceful drain or forced shutdown
		 * are not logged.
		 * Accepted observer work remains retained through shutdown; request handling never waits for it.
		 * Admitted termination observers and diagnostics use separate executors, each with at most
		 * {@link #streamingLifecycleCapacity(Integer) lifecycle capacity} workers and one prepaid observation per
		 * lifetime. These workers grow with outstanding observation work and are reused; idle workers expire.
		 * Observations can therefore run more concurrently than this setting. A blocked observer retains its own
		 * lifetime without queuing another admitted stream's observation behind it. Blocking all cancelation workers
		 * can still queue later cancelation batches and unadmitted rejection observers. Keep application hooks short;
		 * no deadline forcibly stops them or releases their slots before physical exit.
		 * Passing {@code null} restores the built-in default of four workers.
		 * <p>
		 * At {@link #build()}, the effective concurrency must be positive and no greater than the effective
		 * {@link #streamingLifecycleCapacity(Integer) lifecycle capacity}. When configuring a capacity below four,
		 * also configure a callback concurrency that fits that capacity.
		 *
		 * @param streamingCallbackConcurrency the callback concurrency, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingCallbackConcurrency(@Nullable Integer streamingCallbackConcurrency) {
			this.streamingCallbackConcurrency = streamingCallbackConcurrency;
			return this;
		}

		/**
		 * Sets the finite timeout for streaming cleanup supervision.
		 * <p>
		 * Passing {@code null} restores the built-in default of five seconds. At {@link #build()}, the effective
		 * duration must be positive and representable in nanoseconds; zero does not disable supervision.
		 * No ordering relative to response or shutdown timeouts is required.
		 * <p>
		 * Expiry bounds the supervisor's wait and permits failure reporting; it cannot make blocking application
		 * cleanup return. Outstanding physical work remains accounted for and retains its lifecycle slot until it
		 * exits. Cleanup supervision does not replace the response or idle timeout during healthy transport delivery.
		 * Healthy queue backpressure during encoder finalization pauses the remaining cleanup budget; cancelation
		 * starts a finite cleanup budget even if an output wait remains active. Successful socket writes refresh
		 * response idle activity during or after production. Progress means bytes accepted
		 * by a socket write, not bytes consumed by the peer: a slow reader can therefore
		 * reach an idle timeout while draining already-buffered data.
		 * <p>
		 * Owned-resource close/abort and publisher cancel failures use {@link LogEventType#RESPONSE_STREAM_CLOSE_FAILED} with the original
		 * exception, request, optional resource method and streaming response. Framework supervision failures and
		 * deadline expiry use {@link LogEventType#SERVER_INTERNAL_ERROR}. Built-in HTTP simulation uses the same
		 * classification. Diagnostic delivery is asynchronous and limited to the first diagnostic claimed for an
		 * admitted lifetime; a blocked log observer remains physical work through shutdown.
		 *
		 * @param streamingCleanupTimeout the cleanup timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingCleanupTimeout(@Nullable Duration streamingCleanupTimeout) {
			this.streamingCleanupTimeout = streamingCleanupTimeout;
			return this;
		}

		/**
		 * Sets the maximum queued payload bytes per stream.
		 * Passing {@code null} restores the built-in default of 1 MiB per stream.
		 * <p>
		 * Pending small writes may be coalesced up to the configured chunk size.
		 * Framing metadata is bounded separately: at most {@code max(16, capacity / 256)}
		 * payload chunks may be retained, including the chunk currently being written.
		 * Either limit applies backpressure. These limits exclude producer-owned data
		 * and are not an exact JVM heap-size guarantee.
		 *
		 * @param streamingQueueCapacityInBytes the queue capacity, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingQueueCapacityInBytes(@Nullable Integer streamingQueueCapacityInBytes) {
			this.streamingQueueCapacityInBytes = streamingQueueCapacityInBytes;
			return this;
		}

		/**
		 * Sets the maximum payload chunk size used for HTTP/1.1 chunked streaming.
		 * Passing {@code null} restores the built-in default of 16 KiB.
		 *
		 * @param streamingChunkSizeInBytes the payload chunk size, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingChunkSizeInBytes(@Nullable Integer streamingChunkSizeInBytes) {
			this.streamingChunkSizeInBytes = streamingChunkSizeInBytes;
			return this;
		}

		/**
		 * Sets the maximum total duration for a streaming response.
		 * <p>
		 * Use {@link Duration#ZERO} to disable the timeout. Passing {@code null}
		 * restores that built-in disabled default.
		 * The effective duration must be nonnegative and representable in nanoseconds;
		 * {@link #build()} rejects larger durations instead of failing during response preparation.
		 *
		 * @param streamingResponseTimeout the streaming response timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingResponseTimeout(@Nullable Duration streamingResponseTimeout) {
			this.streamingResponseTimeout = streamingResponseTimeout;
			return this;
		}

		/**
		 * Sets the maximum idle duration with neither producer output nor socket write progress for a streaming response.
		 * <p>
		 * Use {@link Duration#ZERO} to disable the timeout. Passing {@code null}
		 * derives the default from the effective request-body timeout, which is 60
		 * seconds when that setting is also left at its default.
		 * The effective duration, including an inherited default, must be nonnegative
		 * and representable in nanoseconds; {@link #build()} rejects larger durations.
		 * <p>
		 * Ordinary HTTP preserves input half-close so clients can continue reading
		 * their responses. TCP FIN alone cannot distinguish that from a full peer
		 * close. An idle response with no further write can therefore retain its
		 * lifetime until an idle or total timeout; disabling both timeouts removes
		 * that bound. A reset or recognized remote write failure cancels delivery.
		 *
		 * @param streamingResponseIdleTimeout the streaming response idle timeout, or {@code null} for the default
		 * @return this builder
		 */
		@NonNull
		public Builder streamingResponseIdleTimeout(@Nullable Duration streamingResponseIdleTimeout) {
			this.streamingResponseIdleTimeout = streamingResponseIdleTimeout;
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
		 * Builds one stopped, one-shot HTTP transport.
		 *
		 * @return configured HTTP server
		 * @throws IllegalArgumentException if the effective configuration is invalid
		 */
		@NonNull
		public HttpServer build() {
			return new DefaultHttpServer(this);
		}
	}
}
