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
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.util.List;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Prepares responses for each request scenario Soklet supports (<em>Resource Method</em>, exception, CORS preflight, etc.)
 * <p>
 * These methods prepare a {@link MarshaledResponse} for Soklet's remaining response processing. Interceptor selection,
 * CORS, {@link #postProcess(MarshaledResponse)}, HEAD/bodyless projection, and transport framing or compression may still
 * affect the response sent to the client; see {@link #postProcess(MarshaledResponse)} for phase ownership and exceptions.
 * <p>
 * A standard threadsafe implementation builder can be acquired via {@link #builder()} or {@link #withCharset(Charset)}.
 * This builder allows you to specify, for example, how to turn a <em>Resource Method</em> response object into a wire format (e.g. JSON) and is generally what you want.
 * <p>
 * A standard threadsafe implementation can be acquired via the {@link #defaultInstance()} factory method.
 * This is generally not needed unless your implementation requires dynamic "fall back to default" behavior that is not otherwise accessible.
 * <p>
 * Example implementation using {@link #builder()}:
 * <pre>{@code // Let's use Gson to write response body data
 * // See https://github.com/google/gson
 * final Gson GSON = new Gson();
 *
 * // The request was matched to a Resource Method and executed non-exceptionally
 * ResourceMethodHandler resourceMethodHandler = (
 *   @NonNull Request request,
 *   @NonNull Response response,
 *   @NonNull ResourceMethod resourceMethod
 * ) -> {
 *   // Turn response body into JSON bytes with Gson
 *   Object bodyObject = response.getBody().orElse(null);
 *   byte[] body = bodyObject == null
 *     ? null
 *     : GSON.toJson(bodyObject).getBytes(StandardCharsets.UTF_8);
 *
 *   // To be a good citizen, set the Content-Type header
 *   Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
 *   headers.putAll(response.getHeaders());
 *   headers.put("Content-Type", List.of("application/json;charset=UTF-8"));
 *
 *   // Supply the prepared body for Soklet's remaining response processing
 *   return MarshaledResponse.withResponse(response)
 *     .headers(headers)
 *     .body(body)
 *     .build();
 * };
 *
 * // Function to create responses for exceptions that bubble out
 * ThrowableHandler throwableHandler = (
 *   @NonNull Request request,
 *   @NonNull Throwable throwable,
 *   @Nullable ResourceMethod resourceMethod
 * ) -> {
 *   // Keep track of what to write to the response
 *   String message;
 *   int statusCode;
 *
 *   // Examine the exception that bubbled out and determine what
 *   // the HTTP status and a user-facing message should be.
 *   // Note: real systems should localize these messages
 *   switch (throwable) {
 *     // Soklet throws this exception, a specific subclass of BadRequestException
 *     case IllegalQueryParameterException e -> {
 *       message = String.format("Illegal value '%s' for parameter '%s'",
 *         e.getQueryParameterValue().orElse("[not provided]"),
 *         e.getQueryParameterName());
 *       statusCode = 400;
 *     }
 *
 *     // Generically handle other BadRequestExceptions
 *     case BadRequestException ignored -> {
 *       message = "Your request was improperly formatted.";
 *       statusCode = 400;
 *     }
 *
 *     // Something else?  Fall back to a 500
 *     default -> {
 *       message = "An unexpected error occurred.";
 *       statusCode = 500;
 *     }
 *   }
 *
 *   // Turn response body into JSON bytes with Gson.
 *   // Note: real systems should expose richer error constructs
 *   // than an object with a single message field
 *   byte[] body = GSON.toJson(Map.of("message", message))
 *     .getBytes(StandardCharsets.UTF_8);
 *
 *   // Specify our headers
 *   Map<String, List<String>> headers = new HashMap<>();
 *   headers.put("Content-Type", List.of("application/json;charset=UTF-8"));
 *
 *   return MarshaledResponse.withStatusCode(statusCode)
 *     .headers(headers)
 *     .body(body)
 *     .build();
 * };
 *
 * // Supply our custom handlers to the standard response marshaler
 * SokletConfig config = SokletConfig.withHttpServer(
 *   HttpServer.fromPort(8080)
 * ).responseMarshaler(ResponseMarshaler.builder()
 *   .resourceMethodHandler(resourceMethodHandler)
 *   .throwableHandler(throwableHandler)
 *   .build()
 * ).build();}</pre>
 * <p>
 * Full documentation is available at <a href="https://www.soklet.com/docs/response-writing">https://www.soklet.com/docs/response-writing</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface ResponseMarshaler {
	/**
	 * Finalizes the response selected by the interceptor after CORS customization and before HEAD/bodyless
	 * projection and transport framing. Soklet invokes this phase once per ordinary dispatch, after
	 * {@link RequestInterceptor#interceptRequest} returns. A response generator supplied to that interceptor
	 * returns an unfinalized response; rebuilding or copying it does not invoke this phase early.
	 * <p>
	 * Implementations without postprocessing return the supplied response. A forwarding decorator must
	 * explicitly delegate this method as well as the {@code forX} methods. An existing helper with the same
	 * signature now implements this phase and must obey its contract. The builder's configured
	 * {@link Builder.PostProcessor} is invoked by the standard implementation here. Custom code composing
	 * the ordinary {@code forX} methods directly should invoke this method once after composing the response.
	 * {@link #forUnparsedRequest(UnparsedRequest)} owns its own finalization because parser-owned failures
	 * bypass ordinary dispatch.
	 *
	 * @param response the composed response
	 * @return the finalized response
	 */
	@NonNull
	MarshaledResponse postProcess(@NonNull MarshaledResponse response);

	/**
	 * Prepares a response for incoming bytes that a transport has rejected before
	 * it can construct a valid {@link Request}.
	 * <p>
	 * This method is invoked at most once for each rejected request. It runs only
	 * if the rejection-detail task is accepted and timeout budget remains after
	 * {@link LifecycleObserver#didRejectUnparsedRequest(UnparsedRequest)}.
	 * Captured bytes are untrusted and may contain
	 * credentials or other sensitive values;
	 * applications should apply their own redaction and retention policies before
	 * logging or storing them.
	 * <p>
	 * The built-in HTTP and SSE transports dispatch this method to the
	 * configured request-handler executor and never invoke it inline on the
	 * selector thread. The framework-managed default executor has bounded
	 * concurrency and queue capacity; a custom executor controls its own capacity.
	 * The method should perform bounded work and must not block. The request-handler
	 * timeout bounds how long the transport waits for the combined observation and
	 * marshaling pipeline; cancellation interrupts the worker but remains
	 * cooperative if application code ignores interruption. If application capacity
	 * is unavailable, both callbacks may be skipped and the transport writes its
	 * built-in bodyless response instead. Later HTTP validation failures and SSE
	 * rejections use the remaining handler budget, including any earlier queue wait.
	 * Idle read timeouts and EOF before complete headers close quietly. Admission,
	 * shutdown and broken-socket failsafes do not call this method.
	 * <p>
	 * Transport-owned HTTP framing, including connection closure and message-body
	 * length, is applied after marshaling. A transport may reject a response-body
	 * representation that cannot be safely written on this pre-dispatch path.
	 * <p>
	 * The default implementation returns the conventional bodyless response for
	 * the rejection reason ({@code 400}, {@code 408}, {@code 413}, {@code 414}, {@code 415},
	 * {@code 417}, or {@code 431}), finalized through this implementation's
	 * {@link #postProcess(MarshaledResponse)} method.
	 * Custom implementations may return any final response status from {@code 200}
	 * through {@code 599}, consistent with this interface's other methods. This
	 * default method preserves
	 * compatibility for direct implementations of this interface; applications that use
	 * {@link #builder()} may customize the behavior with
	 * {@link Builder#unparsedRequestHandler(Builder.UnparsedRequestHandler)}.
	 * A forwarding decorator must delegate this method explicitly to preserve its
	 * delegate's unparsed-request handler and finalization. That delegated response
	 * is already finalized and must not be postprocessed a second time.
	 * <p>
	 * Detailed documentation is available at
	 * <a href="https://www.soklet.com/docs/response-writing#advanced-response-marshaling">https://www.soklet.com/docs/response-writing#advanced-response-marshaling</a>.
	 *
	 * @param request the rejected unparsed request
	 * @return the response to be sent over the wire
	 */
	@NonNull
	default MarshaledResponse forUnparsedRequest(
			@NonNull UnparsedRequest request) {
		requireNonNull(request);
		return ResponseBodyCleanup.transform(DefaultResponseMarshaler.defaultInstance()
				.forUnparsedRequest(request), this::postProcess);
	}

	/**
	 * Prepares a response for a request that was matched to a <em>Resource Method</em> and returned normally (i.e., without throwing an exception).
	 * <p>
	 * <strong>Note that the returned {@link Response} may represent any HTTP status (e.g., 200, 403, 404), and is not restricted to "successful" outcomes.</strong>
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#resource-method">https://www.soklet.com/docs/response-writing#resource-method</a>.
	 *
	 * @param request        the HTTP request
	 * @param response       the response provided by the <em>Resource Method</em> that handled the request
	 * @param resourceMethod the <em>Resource Method</em> that handled the request
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forResourceMethod(@NonNull Request request,
																			@NonNull Response response,
																			@NonNull ResourceMethod resourceMethod);

	/**
	 * Prepares a response for a request that does not have a matching <em>Resource Method</em>, which triggers an <a href="https://httpwg.org/specs/rfc9110.html#status.404">HTTP 404 Not Found</a>.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#404-not-found">https://www.soklet.com/docs/response-writing#404-not-found</a>.
	 *
	 * @param request the HTTP request
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forNotFound(@NonNull Request request);

	/**
	 * Prepares a response for a request that triggers an
	 * <a href="https://httpwg.org/specs/rfc9110.html#status.405">HTTP 405 Method Not Allowed</a>.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#405-method-not-allowed">https://www.soklet.com/docs/response-writing#405-method-not-allowed</a>.
	 *
	 * @param request            the HTTP request
	 * @param allowedHttpMethods appropriate HTTP methods to write to the {@code Allow} response header
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forMethodNotAllowed(@NonNull Request request,
																				@NonNull Set<@NonNull HttpMethod> allowedHttpMethods);

	/**
	 * Prepares a response for a request that triggers an <a href="https://httpwg.org/specs/rfc9110.html#status.413">HTTP 413 Content Too Large</a>.
	 * <p>
	 * This method is only invoked when the transport can parse enough request data to construct a {@link Request}.
	 * If the size limit is exceeded before a request target can be identified, the transport may close the connection instead.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#413-content-too-large">https://www.soklet.com/docs/response-writing#413-content-too-large</a>.
	 *
	 * @param request        the HTTP request
	 * @param resourceMethod the <em>Resource Method</em> that would have handled the request, if available
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forContentTooLarge(@NonNull Request request,
																			 @Nullable ResourceMethod resourceMethod);

	/**
	 * Prepares an application-dispatched overload response (for example, an SSE connection-limit rejection), triggering an <a href="https://httpwg.org/specs/rfc9110.html#status.503">HTTP 503 Service Unavailable</a>.
	 * <p>
	 * The built-in standard HTTP connection cap closes excess sockets without an HTTP response.
	 * Built-in HTTP executor/queue rejection, handler timeouts and shutdown-admission failsafes bypass
	 * this method, CORS and {@link #postProcess(MarshaledResponse)}. They must remain bounded when no
	 * application worker is available, and never invoke application callbacks on the selector or timer.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#503-service-unavailable">https://www.soklet.com/docs/response-writing#503-service-unavailable</a>.
	 *
	 * @param request        the HTTP request
	 * @param resourceMethod the <em>Resource Method</em> that would have handled the request, if available
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forServiceUnavailable(@NonNull Request request,
																					@Nullable ResourceMethod resourceMethod);

	/**
	 * Prepares a response for an HTTP {@code OPTIONS} request on a path with a
	 * matching route on that listener. Unknown paths use {@link #forNotFound(Request)}.
	 * <p>
	 * Note that CORS preflight responses are handled specially by {@link #forCorsPreflightAllowed(Request, CorsPreflight, CorsPreflightResponse)}
	 * and {@link #forCorsPreflightRejected(Request, CorsPreflight)} - not this method.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#http-options">https://www.soklet.com/docs/response-writing#http-options</a>.
	 *
	 * @param request            the HTTP request
	 * @param allowedHttpMethods appropriate HTTP methods to write to the {@code Allow} response header
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forOptions(@NonNull Request request,
															 @NonNull Set<@NonNull HttpMethod> allowedHttpMethods);

	/**
	 * Prepares a response for an HTTP {@code OPTIONS *} (colloquially, "{@code OPTIONS} Splat") request.
	 * <p>
	 * This is a special HTTP/1.1 request defined in RFC 7231 §4.3.7 which permits querying of server-wide capabilities, not the capabilities of a particular resource - e.g. a load balancer asking "is the system up?" without an explicit health-check URL.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#http-options">https://www.soklet.com/docs/response-writing#http-options</a>.
	 *
	 * @param request the HTTP request
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forOptionsSplat(@NonNull Request request);

	/**
	 * Prepares a response for scenarios in which an uncaught exception is encountered.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#uncaught-exceptions">https://www.soklet.com/docs/response-writing#uncaught-exceptions</a>.
	 *
	 * @param request        the HTTP request
	 * @param throwable      the exception that was thrown
	 * @param resourceMethod the <em>Resource Method</em> that would have handled the request, if available
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forThrowable(@NonNull Request request,
																 @NonNull Throwable throwable,
																 @Nullable ResourceMethod resourceMethod);

	/**
	 * Prepares a response for an HTTP {@code HEAD} request.
	 * <p>
	 * For an implicit {@code HEAD} match, the input is the equivalent {@code GET} method's marshaled response.
	 * For an explicit {@link com.soklet.annotation.HEAD} method, the input is that method's own marshaled response.
	 * This projection runs after CORS and {@link #postProcess(MarshaledResponse)}. Custom implementations
	 * should preserve finalized headers and cookies, normally by copying the supplied response.
	 * They are not postprocessed again. The default implementation removes the body and derives {@code Content-Length} from an actual finite
	 * representation body. For an already bodyless response it preserves a valid application-supplied length,
	 * or omits the header when unknown. It omits length for streaming bodies, never generates it for {@code 304},
	 * and enforces the bodyless status restrictions for {@code 1xx}, {@code 204} and {@code 205}.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#http-head">https://www.soklet.com/docs/response-writing#http-head</a>.
	 *
	 * @param request                    the HTTP request
	 * @param getMethodMarshaledResponse the equivalent {@code GET} response, or the explicit {@code HEAD} method's own marshaled response
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forHead(@NonNull Request request,
														@NonNull MarshaledResponse getMethodMarshaledResponse);

	/**
	 * Prepares a response for "CORS preflight allowed" scenario when your {@link CorsAuthorizer} approves a preflight request.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/cors#writing-cors-responses">https://www.soklet.com/docs/cors#writing-cors-responses</a>.
	 *
	 * @param request               the HTTP request
	 * @param corsPreflight         the CORS preflight request data
	 * @param corsPreflightResponse the data that should be included in this CORS preflight response
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forCorsPreflightAllowed(@NonNull Request request,
																						@NonNull CorsPreflight corsPreflight,
																						@NonNull CorsPreflightResponse corsPreflightResponse);

	/**
	 * Prepares a response for "CORS preflight rejected" scenario when your {@link CorsAuthorizer} denies a preflight request.
	 * <p>
	 * Detailed documentation is available at <a href="https://www.soklet.com/docs/cors#writing-cors-responses">https://www.soklet.com/docs/cors#writing-cors-responses</a>.
	 *
	 * @param request       the HTTP request
	 * @param corsPreflight the CORS preflight request data
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forCorsPreflightRejected(@NonNull Request request,
																						 @NonNull CorsPreflight corsPreflight);

	/**
	 * Applies "CORS is permitted for this request" data to a response.
	 * <p>
	 * Invoked for any non-preflight CORS request that your {@link CorsAuthorizer} approves.
	 * <p>
	 * This method will normally return a copy of the {@code marshaledResponse} with these headers applied
	 * based on the values of {@code corsResponse}:
	 * <ul>
	 *   <li>{@code Access-Control-Allow-Origin} (required)</li>
	 *   <li>{@code Access-Control-Allow-Credentials} (optional)</li>
	 *   <li>{@code Access-Control-Expose-Headers} (optional)</li>
	 * </ul>
	 *
	 * @param request           the HTTP request
	 * @param cors              the CORS request data
	 * @param corsResponse      CORS response data to write as specified by {@link CorsAuthorizer}
	 * @param marshaledResponse the existing response to which we should apply relevant CORS headers
	 * @return the response to be sent over the wire
	 */
	@NonNull
	MarshaledResponse forCorsAllowed(@NonNull Request request,
																	 @NonNull Cors cors,
																	 @NonNull CorsResponse corsResponse,
																	 @NonNull MarshaledResponse marshaledResponse);

	/**
	 * Acquires a threadsafe {@link ResponseMarshaler} with a reasonable "out of the box" configuration that uses UTF-8 to write character data.
	 * <p>
	 * The returned instance is guaranteed to be a JVM-wide singleton.
	 *
	 * @return a UTF-8 {@code ResponseMarshaler} with default settings
	 */
	@NonNull
	static ResponseMarshaler defaultInstance() {
		return DefaultResponseMarshaler.defaultInstance();
	}

	/**
	 * Acquires a builder for a default {@link ResponseMarshaler} implementation that uses {@link java.nio.charset.StandardCharsets#UTF_8} encoding.
	 *
	 * @return a {@code ResponseMarshaler} builder
	 */
	@NonNull
	static Builder builder() {
		return new Builder(StandardCharsets.UTF_8);
	}

	/**
	 * Acquires a builder for a default {@link ResponseMarshaler} implementation.
	 *
	 * @param charset the default charset to use when writing response data
	 * @return a {@code ResponseMarshaler} builder
	 */
	@NonNull
	static Builder withCharset(@NonNull Charset charset) {
		requireNonNull(charset);
		return new Builder(charset);
	}

	/**
	 * Builder used to construct a standard implementation of {@link ResponseMarshaler}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	final class Builder {
		/**
		 * Function used to support pluggable implementations of
		 * {@link ResponseMarshaler#forUnparsedRequest(UnparsedRequest)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface UnparsedRequestHandler {
			/**
			 * Prepares a response for incoming bytes rejected before a valid
			 * {@link Request} can be constructed.
			 * <p>
			 * This method is invoked at most once for each rejected request, only if
			 * the rejection-detail task is accepted and timeout budget remains after
			 * lifecycle observation. Captured bytes are untrusted and may contain
			 * sensitive values. The built-in HTTP and SSE transports dispatch it to
			 * the configured request-handler executor and never invoke it inline on
			 * the selector thread. The framework-managed default executor has bounded
			 * concurrency and queue capacity; a custom executor controls its own
			 * capacity. The handler should perform bounded work and must not block. The
			 * request-handler timeout bounds how long the transport waits; cancellation
			 * interrupts the worker but is cooperative if application code ignores
			 * interruption. When application capacity or timeout budget is unavailable,
			 * the handler may be skipped in favor of a built-in response.
			 * <p>
			 * Detailed documentation is available at
			 * <a href="https://www.soklet.com/docs/response-writing#advanced-response-marshaling">https://www.soklet.com/docs/response-writing#advanced-response-marshaling</a>.
			 *
			 * @param request the rejected unparsed request
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull UnparsedRequest request);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forResourceMethod(Request, Response, ResourceMethod)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface ResourceMethodHandler {
			/**
			 * Prepares a response for the scenario in which the request was matched to a <em>Resource Method</em> and executed non-exceptionally.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#resource-method">https://www.soklet.com/docs/response-writing#resource-method</a>.
			 *
			 * @param request        the HTTP request
			 * @param response       the response provided by the <em>Resource Method</em> that handled the request
			 * @param resourceMethod the <em>Resource Method</em> that handled the request
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull Response response,
															 @NonNull ResourceMethod resourceMethod);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forNotFound(Request)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface NotFoundHandler {
			/**
			 * Prepares a response for a request that triggers an
			 * <a href="https://httpwg.org/specs/rfc9110.html#status.404">HTTP 404 Not Found</a>.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#404-not-found">https://www.soklet.com/docs/response-writing#404-not-found</a>.
			 *
			 * @param request the HTTP request
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forMethodNotAllowed(Request, Set)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface MethodNotAllowedHandler {
			/**
			 * Prepares a response for a request that triggers an
			 * <a href="https://httpwg.org/specs/rfc9110.html#status.405">HTTP 405 Method Not Allowed</a>.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#405-method-not-allowed">https://www.soklet.com/docs/response-writing#405-method-not-allowed</a>.
			 *
			 * @param request            the HTTP request
			 * @param allowedHttpMethods appropriate HTTP methods to write to the {@code Allow} response header
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull Set<@NonNull HttpMethod> allowedHttpMethods);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forContentTooLarge(Request, ResourceMethod)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface ContentTooLargeHandler {
			/**
			 * Prepares a response for a request that triggers an <a href="https://httpwg.org/specs/rfc9110.html#status.413">HTTP 413 Content Too Large</a>.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#413-content-too-large">https://www.soklet.com/docs/response-writing#413-content-too-large</a>.
			 *
			 * @param request        the HTTP request
			 * @param resourceMethod the <em>Resource Method</em> that would have handled the request, if available
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @Nullable ResourceMethod resourceMethod);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forServiceUnavailable(Request, ResourceMethod)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface ServiceUnavailableHandler {
			/**
			 * Prepares a response for a request that triggers an <a href="https://httpwg.org/specs/rfc9110.html#status.503">HTTP 503 Service Unavailable</a>.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#503-service-unavailable">https://www.soklet.com/docs/response-writing#503-service-unavailable</a>.
			 *
			 * @param request        the HTTP request
			 * @param resourceMethod the <em>Resource Method</em> that would have handled the request, if available
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @Nullable ResourceMethod resourceMethod);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forOptions(Request, Set)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface OptionsHandler {
			/**
			 * Prepares a response for an HTTP {@code OPTIONS} request on a path with a
			 * matching route on that listener. Unknown paths use {@link #forNotFound(Request)}.
			 * <p>
			 * Note that CORS preflight responses are handled specially by {@link #forCorsPreflightAllowed(Request, CorsPreflight, CorsPreflightResponse)}
			 * and {@link #forCorsPreflightRejected(Request, CorsPreflight)} - not this method.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#http-options">https://www.soklet.com/docs/response-writing#http-options</a>.
			 *
			 * @param request            the HTTP request
			 * @param allowedHttpMethods appropriate HTTP methods to write to the {@code Allow} response header
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull Set<@NonNull HttpMethod> allowedHttpMethods);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forOptionsSplat(Request)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface OptionsSplatHandler {
			/**
			 * Prepares a response for an HTTP {@code OPTIONS *} (colloquially, "{@code OPTIONS} Splat") request.
			 * <p>
			 * This is a special HTTP/1.1 request defined in RFC 7231 §4.3.7 which permits querying of server-wide capabilities, not the capabilities of a particular resource - e.g. a load balancer asking "is the system up?" without an explicit health-check URL.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#http-options">https://www.soklet.com/docs/response-writing#http-options</a>.
			 *
			 * @param request the HTTP request
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forThrowable(Request, Throwable, ResourceMethod)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface ThrowableHandler {
			/**
			 * Prepares a response for scenarios in which an uncaught exception is encountered.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#uncaught-exceptions">https://www.soklet.com/docs/response-writing#uncaught-exceptions</a>.
			 *
			 * @param request        the HTTP request
			 * @param throwable      the exception that was thrown
			 * @param resourceMethod the <em>Resource Method</em> that would have handled the request, if available
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull Throwable throwable,
															 @Nullable ResourceMethod resourceMethod);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forHead(Request, MarshaledResponse)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface HeadHandler {
			/**
			 * Prepares a response for an HTTP {@code HEAD} request.
			 * <p>
			 * The input includes CORS and postprocessing. Preserve its finalized headers and cookies when
			 * projecting it, normally with {@link MarshaledResponse#copy()}; this hook is not postprocessed again.
			 * The input is the equivalent {@code GET} response for an implicit {@code HEAD} match,
			 * or the explicit {@link com.soklet.annotation.HEAD} method's own marshaled response.
			 * Return a response without either a finite or streaming body. To advertise an application-supplied
			 * representation length for an empty finite body, preserve its valid {@code Content-Length}
			 * instead of replacing it with zero. Omit that header when the representation length is unknown.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/response-writing#http-head">https://www.soklet.com/docs/response-writing#http-head</a>.
			 *
			 * @param request                    the HTTP request
			 * @param getMethodMarshaledResponse the equivalent {@code GET} response, or the explicit {@code HEAD} method's own marshaled response
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull MarshaledResponse getMethodMarshaledResponse);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forCorsPreflightAllowed(Request, CorsPreflight, CorsPreflightResponse)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface CorsPreflightAllowedHandler {
			/**
			 * Prepares a response for "CORS preflight allowed" scenario when your {@link CorsAuthorizer} approves a preflight request.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/cors#writing-cors-responses">https://www.soklet.com/docs/cors#writing-cors-responses</a>.
			 *
			 * @param request               the HTTP request
			 * @param corsPreflight         the CORS preflight request data
			 * @param corsPreflightResponse the data that should be included in this CORS preflight response
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull CorsPreflight corsPreflight,
															 @NonNull CorsPreflightResponse corsPreflightResponse);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forCorsPreflightRejected(Request, CorsPreflight)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface CorsPreflightRejectedHandler {
			/**
			 * Prepares a response for "CORS preflight rejected" scenario when your {@link CorsAuthorizer} denies a preflight request.
			 * <p>
			 * Detailed documentation is available at <a href="https://www.soklet.com/docs/cors#writing-cors-responses">https://www.soklet.com/docs/cors#writing-cors-responses</a>.
			 *
			 * @param request       the HTTP request
			 * @param corsPreflight the CORS preflight request data
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull CorsPreflight corsPreflight);
		}

		/**
		 * Function used to support pluggable implementations of {@link ResponseMarshaler#forCorsAllowed(Request, Cors, CorsResponse, MarshaledResponse)}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface CorsAllowedHandler {
			/**
			 * Applies "CORS is permitted for this request" data to a response.
			 * <p>
			 * Invoked for any non-preflight CORS request that your {@link CorsAuthorizer} approves.
			 * <p>
			 * This method will normally return a copy of the {@code marshaledResponse} with these headers applied
			 * based on the values of {@code corsResponse}:
			 * <ul>
			 *   <li>{@code Access-Control-Allow-Origin} (required)</li>
			 *   <li>{@code Access-Control-Allow-Credentials} (optional)</li>
			 *   <li>{@code Access-Control-Expose-Headers} (optional)</li>
			 * </ul>
			 *
			 * @param request           the HTTP request
			 * @param cors              the CORS request data
			 * @param corsResponse      CORS response data to write as specified by {@link CorsAuthorizer}
			 * @param marshaledResponse the existing response to which we should apply relevant CORS headers
			 * @return the response to be sent over the wire
			 */
			@NonNull
			MarshaledResponse handle(@NonNull Request request,
															 @NonNull Cors cors,
															 @NonNull CorsResponse corsResponse,
															 @NonNull MarshaledResponse marshaledResponse);
		}

		/**
		 * Function invoked once by {@link ResponseMarshaler#postProcess(MarshaledResponse)} for each
		 * selected response, after the interceptor returns and CORS customization, before all HEAD/bodyless
		 * projection and framing. Body changes contribute to the GET representation used for HEAD.
		 * Generating or rebuilding responses inside an interceptor does not invoke this hook early.
		 * The hook need not be idempotent.
		 * Owned predecessor channels remain available to replacement channels or streaming callbacks
		 * until the resulting response is completed or abandoned; see {@link MarshaledResponse#close()}.
		 */
		@FunctionalInterface
		@ThreadSafe
		public interface PostProcessor {
			/**
			 * Applies an optional "post-process" hook for any final customization or processing before data goes over the wire.
			 *
			 * @param marshaledResponse the response data generated by the appropriate handler function, but not yet sent over the wire
			 * @return the response data (possibly customized) to be sent over the wire
			 */
			@NonNull
			MarshaledResponse postProcess(@NonNull MarshaledResponse marshaledResponse);
		}

		@NonNull
		Charset charset;
		@Nullable
		UnparsedRequestHandler unparsedRequestHandler;
		@Nullable
		ResourceMethodHandler resourceMethodHandler;
		@Nullable
		NotFoundHandler notFoundHandler;
		@Nullable
		MethodNotAllowedHandler methodNotAllowedHandler;
		@Nullable
		ContentTooLargeHandler contentTooLargeHandler;
		@Nullable
		ServiceUnavailableHandler serviceUnavailableHandler;
		@Nullable
		OptionsHandler optionsHandler;
		@Nullable
		OptionsSplatHandler optionsSplatHandler;
		@Nullable
		ThrowableHandler throwableHandler;
		@Nullable
		HeadHandler headHandler;
		@Nullable
		CorsPreflightAllowedHandler corsPreflightAllowedHandler;
		@Nullable
		CorsPreflightRejectedHandler corsPreflightRejectedHandler;
		@Nullable
		CorsAllowedHandler corsAllowedHandler;
		@Nullable
		PostProcessor postProcessor;

		private Builder(@NonNull Charset charset) {
			requireNonNull(charset);
			this.charset = charset;
		}

		/**
		 * Sets the handler used when incoming bytes are rejected before a valid
		 * {@link Request} can be constructed. Passing {@code null} restores the
		 * built-in default response before any configured post-processing.
		 *
		 * @param unparsedRequestHandler the handler, or {@code null} for the
		 * built-in default response before post-processing
		 * @return this builder
		 */
		@NonNull
		public Builder unparsedRequestHandler(
				@Nullable UnparsedRequestHandler unparsedRequestHandler) {
			this.unparsedRequestHandler = unparsedRequestHandler;
			return this;
		}

		@NonNull
		public Builder charset(@NonNull Charset charset) {
			requireNonNull(charset);
			this.charset = charset;
			return this;
		}

		/**
		 * Sets the handler used to marshal successful <em>Resource Method</em>
		 * responses. Passing {@code null} restores the built-in marshaling behavior.
		 *
		 * @param resourceMethodHandler the handler, or {@code null} for the built-in behavior
		 * @return this builder
		 */
		@NonNull
		public Builder resourceMethodHandler(@Nullable ResourceMethodHandler resourceMethodHandler) {
			this.resourceMethodHandler = resourceMethodHandler;
			return this;
		}

		/**
		 * Sets the handler used for HTTP 404 Not Found responses. Passing
		 * {@code null} restores the built-in response.
		 *
		 * @param notFoundHandler the handler, or {@code null} for the built-in response
		 * @return this builder
		 */
		@NonNull
		public Builder notFoundHandler(@Nullable NotFoundHandler notFoundHandler) {
			this.notFoundHandler = notFoundHandler;
			return this;
		}

		/**
		 * Sets the handler used for HTTP 405 Method Not Allowed responses. Passing
		 * {@code null} restores the built-in response.
		 *
		 * @param methodNotAllowedHandler the handler, or {@code null} for the built-in response
		 * @return this builder
		 */
		@NonNull
		public Builder methodNotAllowedHandler(@Nullable MethodNotAllowedHandler methodNotAllowedHandler) {
			this.methodNotAllowedHandler = methodNotAllowedHandler;
			return this;
		}

		/**
		 * Sets the handler used for HTTP 413 Content Too Large responses. Passing
		 * {@code null} restores the built-in response.
		 *
		 * @param contentTooLargeHandler the handler, or {@code null} for the built-in response
		 * @return this builder
		 */
		@NonNull
		public Builder contentTooLargeHandler(@Nullable ContentTooLargeHandler contentTooLargeHandler) {
			this.contentTooLargeHandler = contentTooLargeHandler;
			return this;
		}

		/**
		 * Sets the handler used for HTTP 503 Service Unavailable responses. Passing
		 * {@code null} restores the built-in response.
		 *
		 * @param serviceUnavailableHandler the handler, or {@code null} for the built-in response
		 * @return this builder
		 */
		@NonNull
		public Builder serviceUnavailableHandler(@Nullable ServiceUnavailableHandler serviceUnavailableHandler) {
			this.serviceUnavailableHandler = serviceUnavailableHandler;
			return this;
		}

		/**
		 * Sets the handler used for path-specific HTTP {@code OPTIONS} responses.
		 * Passing {@code null} restores the built-in response.
		 *
		 * @param optionsHandler the handler, or {@code null} for the built-in response
		 * @return this builder
		 */
		@NonNull
		public Builder optionsHandler(@Nullable OptionsHandler optionsHandler) {
			this.optionsHandler = optionsHandler;
			return this;
		}

		/**
		 * Sets the handler used for HTTP {@code OPTIONS *} responses. Passing
		 * {@code null} restores the built-in response.
		 *
		 * @param optionsSplatHandler the handler, or {@code null} for the built-in response
		 * @return this builder
		 */
		@NonNull
		public Builder optionsSplatHandler(@Nullable OptionsSplatHandler optionsSplatHandler) {
			this.optionsSplatHandler = optionsSplatHandler;
			return this;
		}

		/**
		 * Sets the handler used for uncaught exceptions. Passing {@code null}
		 * restores the built-in response behavior.
		 *
		 * @param throwableHandler the handler, or {@code null} for the built-in behavior
		 * @return this builder
		 */
		@NonNull
		public Builder throwableHandler(@Nullable ThrowableHandler throwableHandler) {
			this.throwableHandler = throwableHandler;
			return this;
		}

		/**
		 * Sets the handler used to derive HTTP {@code HEAD} responses. Passing
		 * {@code null} restores the built-in response behavior.
		 *
		 * @param headHandler the handler, or {@code null} for the built-in behavior
		 * @return this builder
		 */
		@NonNull
		public Builder headHandler(@Nullable HeadHandler headHandler) {
			this.headHandler = headHandler;
			return this;
		}

		/**
		 * Sets the handler used for allowed CORS preflight requests. Passing
		 * {@code null} restores the built-in response behavior.
		 *
		 * @param corsPreflightAllowedHandler the handler, or {@code null} for the built-in behavior
		 * @return this builder
		 */
		@NonNull
		public Builder corsPreflightAllowedHandler(@Nullable CorsPreflightAllowedHandler corsPreflightAllowedHandler) {
			this.corsPreflightAllowedHandler = corsPreflightAllowedHandler;
			return this;
		}

		/**
		 * Sets the handler used for rejected CORS preflight requests. Passing
		 * {@code null} restores the built-in response behavior.
		 *
		 * @param corsPreflightRejectedHandler the handler, or {@code null} for the built-in behavior
		 * @return this builder
		 */
		@NonNull
		public Builder corsPreflightRejectedHandler(@Nullable CorsPreflightRejectedHandler corsPreflightRejectedHandler) {
			this.corsPreflightRejectedHandler = corsPreflightRejectedHandler;
			return this;
		}

		/**
		 * Sets the handler used to apply allowed CORS response data. Passing
		 * {@code null} restores the built-in response behavior.
		 *
		 * @param corsAllowedHandler the handler, or {@code null} for the built-in behavior
		 * @return this builder
		 */
		@NonNull
		public Builder corsAllowedHandler(@Nullable CorsAllowedHandler corsAllowedHandler) {
			this.corsAllowedHandler = corsAllowedHandler;
			return this;
		}

		/**
		 * Sets the optional final response post-processor. Passing {@code null}
		 * clears any previously configured post-processor.
		 *
		 * @param postProcessor the post-processor, or {@code null} to clear it
		 * @return this builder
		 */
		@NonNull
		public Builder postProcessor(@Nullable PostProcessor postProcessor) {
			this.postProcessor = postProcessor;
			return this;
		}

		@NonNull
		public ResponseMarshaler build() {
			return new DefaultResponseMarshaler(this);
		}
	}
}
