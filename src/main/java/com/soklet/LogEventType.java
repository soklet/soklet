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

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Kinds of {@link LogEvent} instances that Soklet can produce.
 *
 * <p>
 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
public enum LogEventType {
	/**
	 * Indicates that a Soklet configuration option was requested but isn't supported in the current runtime/environment; behavior may differ (perhaps ignored or degraded).
	 */
	CONFIGURATION_UNSUPPORTED,
	/**
	 * Indicates that a server lifecycle-transition callback on
	 * {@link LifecycleObserver} threw an exception. The event message names the
	 * callback and the event carries the original throwable.
	 */
	LIFECYCLE_OBSERVER_TRANSITION_FAILED,
	/**
	 * Indicates an MCP server configuration diagnostic, such as the use of the default reject-all CORS authorizer.
	 */
	MCP_SERVER_CONFIGURATION,
	/**
	 * An admitted MCP operation contained an unexpected processing failure.
	 * The fixed message retains no exception text, throwable, request, resource
	 * method, or response. Intentional application errors, policy rejections,
	 * capacity rejection, cancellation, and deadlines do not emit this event.
	 */
	MCP_REQUEST_PROCESSING_FAILED,
	/**
	 * Indicates that an MCP request carried an unregistered mirrored-header name
	 * and the server's bounded name-diagnostic opt-in was enabled. The event
	 * message contains only the registered endpoint path and the
	 * ASCII-token-sanitized header name truncated to 128 bytes. At most ten events
	 * are attempted per server in any monotonic 60-second window. The event's
	 * throwable, request, resource method, and marshaled response are all absent.
	 * See {@link McpServer.Builder#unknownMirroredHeaderNameDiagnostics(Boolean)}
	 * for the complete contract and exact message format.
	 */
	MCP_UNKNOWN_MIRRORED_HEADER,
	/**
	 * Indicates that an exception was thrown during core request processing operations.
	 */
	REQUEST_PROCESSING_FAILED,
	/**
	 * Indicates {@link RequestInterceptor#wrapRequest(ServerType, Request, Consumer)} threw an exception.
	 */
	REQUEST_INTERCEPTOR_WRAP_REQUEST_FAILED,
	/**
	 * Indicates {@link RequestInterceptor#interceptRequest(ServerType, Request, ResourceMethod, Function, Consumer)} threw an exception.
	 */
	REQUEST_INTERCEPTOR_INTERCEPT_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willAcceptConnection(ServerType, java.net.InetSocketAddress)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_ACCEPT_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didAcceptConnection(ServerType, java.net.InetSocketAddress)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_ACCEPT_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didFailToAcceptConnection(ServerType, java.net.InetSocketAddress, ConnectionRejectionReason, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_FAIL_TO_ACCEPT_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willAcceptRequest(ServerType, java.net.InetSocketAddress, String)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_ACCEPT_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didAcceptRequest(ServerType, java.net.InetSocketAddress, String)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_ACCEPT_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didFailToAcceptRequest(ServerType, java.net.InetSocketAddress, String, RequestRejectionReason, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_FAIL_TO_ACCEPT_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willReadRequest(ServerType, java.net.InetSocketAddress, String)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_READ_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didReadRequest(ServerType, java.net.InetSocketAddress, String)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_READ_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didFailToReadRequest(ServerType, java.net.InetSocketAddress, String, RequestReadFailureReason, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_FAIL_TO_READ_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didRejectUnparsedRequest(UnparsedRequest)}
	 * threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_REJECT_UNPARSED_REQUEST_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didStartRequestHandling(ServerType, Request, ResourceMethod)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_START_REQUEST_HANDLING_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didFinishRequestHandling(ServerType, Request, ResourceMethod, MarshaledResponse, Duration, List)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_FINISH_REQUEST_HANDLING_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didStartMcpRequestHandling(McpRequestContext)} threw an exception.
	 * Built-in MCP emission omits Throwable, request, resource-method and
	 * response attachments; see {@link LogEvent}'s privacy contract.
	 */
	LIFECYCLE_OBSERVER_DID_START_MCP_REQUEST_HANDLING_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didFinishMcpRequestHandling(McpRequestContext, McpRequestOutcome, McpJsonRpcError, Duration, List)} threw an exception.
	 * Built-in MCP emission omits Throwable, request, resource-method and
	 * response attachments; see {@link LogEvent}'s privacy contract.
	 */
	LIFECYCLE_OBSERVER_DID_FINISH_MCP_REQUEST_HANDLING_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willWriteResponse(ServerType, Request, ResourceMethod, MarshaledResponse)}  threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_WRITE_RESPONSE_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didWriteResponse(ServerType, Request, ResourceMethod, MarshaledResponse, Duration)}  or {@link LifecycleObserver#didFailToWriteResponse(ServerType, Request, ResourceMethod, MarshaledResponse, Duration, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_WRITE_RESPONSE_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willTerminateResponseStream(StreamingResponseHandle, StreamTermination)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_TERMINATE_RESPONSE_STREAM_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didTerminateResponseStream(StreamingResponseHandle, StreamTermination)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_TERMINATE_RESPONSE_STREAM_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willEstablishSseConnection(Request, ResourceMethod)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_ESTABLISH_SSE_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didEstablishSseConnection(SseConnection)} or {@link LifecycleObserver#didFailToEstablishSseConnection(Request, ResourceMethod, SseConnection.HandshakeFailureReason, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_ESTABLISH_SSE_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willTerminateSseConnection(SseConnection, StreamTermination)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_TERMINATE_SSE_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didTerminateSseConnection(SseConnection, StreamTermination)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_TERMINATE_SSE_CONNECTION_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willWriteSseEvent(SseConnection, SseEvent)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_WRITE_SSE_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didWriteSseEvent(SseConnection, SseEvent, Duration)} or {@link LifecycleObserver#didFailToWriteSseEvent(SseConnection, SseEvent, Duration, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_WRITE_SSE_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#willWriteSseComment(SseConnection, SseComment)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_WILL_WRITE_SSE_COMMENT_FAILED,
	/**
	 * Indicates {@link LifecycleObserver#didWriteSseComment(SseConnection, SseComment, Duration)} or {@link LifecycleObserver#didFailToWriteSseComment(SseConnection, SseComment, Duration, Throwable)} threw an exception.
	 */
	LIFECYCLE_OBSERVER_DID_WRITE_SSE_COMMENT_FAILED,
	/**
	 * Indicates a {@link MetricsCollector} invocation threw an exception.
	 * Built-in MCP semantic-metrics emission omits exception text and all
	 * attachments. HTTP/SSE emission may attach the original Throwable.
	 */
	METRICS_COLLECTOR_FAILED,
	/**
	 * Indicates {@link ResponseMarshaler#forThrowable(Request, Throwable, ResourceMethod)} threw an exception.
	 */
	RESPONSE_MARSHALER_FOR_THROWABLE_FAILED,
	/**
	 * Indicates
	 * {@link ResponseMarshaler#forUnparsedRequest(UnparsedRequest)} failed or
	 * returned an unusable response.
	 */
	RESPONSE_MARSHALER_FOR_UNPARSED_REQUEST_FAILED,
	/**
	 * Indicates <em>Resource Method</em> resolution via ({@link ResourceMethodResolver#resourceMethodForRequest(Request, ServerType)} threw an exception.
	 */
	RESOURCE_METHOD_RESOLUTION_FAILED,
	/**
	 * Indicates that the {@link HttpServer} received a request with an illegal structure, such as a missing or invalid HTTP verb or an unsupported HTTP/2.0 request.
	 */
	SERVER_UNPARSEABLE_REQUEST,
	/**
	 * Indicates a response stream failed while producing or writing bytes.
	 */
	RESPONSE_STREAM_FAILED,
	/**
	 * Indicates a response stream was canceled.
	 */
	RESPONSE_STREAM_CANCELED,
	/**
	 * Indicates a response stream failed while closing.
	 */
	RESPONSE_STREAM_CLOSE_FAILED,
	/**
	 * Indicates a response stream cancelation callback threw an exception.
	 */
	RESPONSE_STREAM_CANCELATION_CALLBACK_FAILED,
	/**
	 * Indicates an internal {@link HttpServer} error occurred.
	 */
	SERVER_INTERNAL_ERROR,
	/**
	 * Indicates an HTTP, SSE, or MCP transport encountered a low-level timeout, I/O error, or event-loop failure.
	 * Built-in MCP emission omits exception text and all attachments.
	 * HTTP/SSE emission may attach the original Throwable.
	 */
	SERVER_TRANSPORT_FAILURE,
	/**
	 * Indicates that the {@link SseServer} received a request with an illegal structure, such as a missing or invalid HTTP verb or an unsupported HTTP/2.0 request.
	 */
	SSE_SERVER_UNPARSEABLE_REQUEST,
	/**
	 * Indicates that the {@link SseServer} was unable to successfully write a handshake response.
	 */
	SSE_SERVER_WRITING_HANDSHAKE_RESPONSE_FAILED,
	/**
	 * Indicates a failure while selecting recipients or generating payloads for a broadcast
	 * via {@link SseBroadcaster#broadcastEventBy(Function, Function)} or
	 * {@link SseBroadcaster#broadcastCommentBy(Function, Function)}, including recipient selection in
	 * {@link SseBroadcaster#broadcastEvent(Predicate, SseEvent)} and {@link SseBroadcaster#broadcastComment(Predicate, SseComment)}.
	 */
	SSE_SERVER_BROADCAST_GENERATION_FAILED,
	/**
	 * Indicates that the {@link SseServer} rejected a connection, e.g. due to capacity limits.
	 */
	SSE_SERVER_CONNECTION_REJECTED,
	/**
	 * Indicates an SSE server error, including failures in an initializer, termination predicate, or simulated payload consumer.
	 */
	SSE_SERVER_INTERNAL_ERROR,
	/**
	 * Indicates that an admitted MCP request reached its exactly-once finish
	 * authority with enabled trace-correlation fields. Exactly one event is
	 * attempted when a pseudonymous correlation token or separately opted-in raw
	 * validated trace ID is available; no event is attempted otherwise.
	 *
	 * <p>The {@link LogEvent#getMessage()} value is bounded ASCII with one of
	 * these exact, stable field orders:</p>
	 * <pre>{@code
	 * tokenFormat=soklet-mcp-trace-correlation-v1;keyId=<key-id>;token=<token>
	 * tokenFormat=soklet-mcp-trace-correlation-v1;keyId=<key-id>;token=<token>;traceId=<trace-id>
	 * traceId=<trace-id>
	 * }</pre>
	 * The key ID is a 1-64-byte ASCII HTTP token, the pseudonymous token is 22
	 * unpadded Base64URL characters, and the trace ID is 32 lowercase hexadecimal
	 * characters. Those alphabets exclude the {@code ';'} and {@code '='}
	 * delimiters, so consumers may parse fields without an escaping convention.
	 * The maximum message length is 184 characters.
	 *
	 * <p>Correlation-token emission is controlled by
	 * {@link McpServer.Builder#traceCorrelationKey(McpTraceCorrelationKey)}. The
	 * raw trace ID is client-controlled, sensitive, and high-cardinality; it is
	 * present only under the independent
	 * {@link McpServer.Builder#logRawValidatedTraceIds(Boolean)} opt-in. Neither
	 * form is added to metric dimensions, exception messages, or conformance
	 * artifacts. The event never carries the full {@code traceparent}, parent/span
	 * ID, trace flags, {@code tracestate}, or {@code baggage}, and its throwable,
	 * request, resource method, and marshaled response are absent.</p>
	 */
	MCP_TRACE_CORRELATION,
	/**
	 * A startup-discovered Resource Method has an unannotated scalar or JDK
	 * collection/map parameter that will fall back to the default
	 * {@link InstanceProvider}. This warning is emitted only when the default
	 * parameter and instance providers handle the parameter. Unannotated optional wrappers around
	 * these value types require a binding annotation or a custom provider. This warning does not reject
	 * the configuration or change injection behavior. Dynamically selected
	 * methods absent from the startup snapshot are not scanned.
	 */
	RESOURCE_METHOD_UNANNOTATED_VALUE_PARAMETER
}
