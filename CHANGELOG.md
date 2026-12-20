# Changelog

## 4.2.0-SNAPSHOT

### New features

- `LifecycleObserver.fromLogEventHandler(handler)` routes Soklet log events to an application callback. It runs on the emitting thread. Include `LifecycleObserver.defaultInstance()` explicitly to keep stderr logging alongside the handler.

- `SseBroadcaster.broadcastEvents(events)`, `broadcastEvents(predicate, events)`, and `SseUnicaster.unicastEvents(events)` publish ordered lists of SSE events. The built-in server can write up to eight frames or 16 KiB together. Each event retains its wire format, queue accounting, and callbacks. Termination may let one admitted group finish. Existing implementations inherit single-event defaults.

### Performance

- The built-in MCP handler executor lets each worker claim the oldest eligible request. The timer wakes early for nearer deadlines and retains its periodic maintenance interval.
- The built-in MCP server avoids taking the shared metrics lock when opening a new request transition. Nested transitions and cleanup on another thread still preserve metric order within each request.
- HTTP responses avoid temporary mutable lists for distinct header names. The built-in server can write a medium-sized byte-array body and its headers together without copying the payload.
- When a burst fills the MCP protocol queue, the built-in server gives a worker one scheduling opportunity and rechecks the queue once before returning HTTP 503. The configured worker and queue limits are unchanged.
- The default parameter provider reuses validated reflection metadata for each resource method. HTTP response preparation filters headers in place and can write small byte-buffer responses with their headers.
- MCP reuses validated JSON-RPC IDs and counts the bytes needed for a fallback error without allocating the encoded response. For large mirrored typed results, the encoder uses lengths measured during validation to size its buffers.
- When metrics are disabled, the built-in MCP server skips queueing metric records and reserving handler metric slots. Default and custom collectors retain ordered delivery.
- The built-in MCP server avoids scheduling redundant metrics delivery after successful transport operations.
- The MCP dispatcher reserves space for handler metrics without taking the delivery lock, reducing contention while preserving event order within each request.
- The built-in HTTP and MCP servers vary which ready connection they service first in each batch, improving fairness under sustained load.
- The built-in HTTP server reuses its response header buffer for small byte-array responses when the body fits, reducing allocation per response.
- HTTP responses with few headers use a compact representation that reduces allocation and preserves header order and case-insensitive lookup.
- MCP reduces CPU use and allocation by reusing encoded JSON for typed tool results and finite responses. For mirrored results, the encoder can reuse up to 256 KiB of structured JSON and quoted text combined. Response size limits and mirroring behavior are unchanged.
- Typed MCP tools reuse the result’s JSON tree for schema validation and response encoding when the output sanitizer retains the original structured value. This reduces CPU time and allocation for nested results.
- The HTTP server reduces copying for fragmented fixed-length uploads and chunked request bodies. Canceled timeouts release their references to requests immediately.
- MCP JSON parsing and encoding allocate less temporary storage for strings. Typed binding shares common path prefixes, and schema validation skips unnecessary reference tracking and property sorting.
- MCP tool registration builds a JSON Pointer index only for schemas that use local pointer references and skips mirrored-header checks when no headers are declared.
- Reading plain request cookies skips an unnecessary UTF-8 round trip. Percent-encoded values still use the full decoder.
- MCP Skills reuse the encoded binary content of registered files when the default handler interceptor is in use.
- The SSE simulator retains connection state only for paths with subscribers. Previously acquired broadcasters still reach clients that connect later.

### Fixes

- The default MCP metrics collector keeps activity gauges balanced when the bounded delivery queue drops a start or a finish. Counts for active requests, streams, subscriptions, running handlers, and queued handlers settle as pending records drain. Overflow can still leave gaps in counters and histograms.
- Built-in MCP handler threads use the context class loader captured at executor creation and no longer inherit the submitting thread’s `InheritableThreadLocal` values. Use `McpRequestContext` for per-request data.
- The built-in SSE server reports failures for announced writes if scheduling the write timeout fails.
- HTTP and SSE release owned file channels when a postprocessor replaces an unparsed-request response with bytes, a byte buffer, or an empty body. Borrowed channels stay open.
- HTTP and SSE send timeout responses and process other deadlines even if a handler's interrupt blocks or throws. Interrupt delivery is best effort and bounded by the configured request-handler concurrency.
- Built-in MCP metrics no longer retain the last completed GET or DELETE request on each protocol worker.
- When multiple lifecycle observers throw distinct exceptions, Soklet reports the first as the cause of a fresh exception and suppresses later failures on that report. Reused exceptions no longer accumulate failures across notifications.
- Interrupting simulator teardown no longer skips cancellation of outstanding streams. The simulator preserves the original shutdown deadlines and restores the caller's interrupt status.
- HTTP request handlers, SSE handshakes, and SSE writes now receive their full configured timeout even when scheduled partway through a timer tick.
- The built-in HTTP and SSE handler pools reclaim queue capacity when waiting requests time out. SSE keeps the handshake registered until both the handler and the timeout response writer finish.
- HTTP chunked uploads receive a 413 response as soon as a chunk declaration exceeds the remaining body or request budget, without waiting for the oversized payload.
- MCP restores valid task arguments containing long integers even when canonical scientific notation exceeds the numeric token limit. Existing persisted strings remain readable and retain their original canonical encoding.
- Built-in metrics release completed requests even if a custom request ID changes its hash code. An interceptor that replaces a request ID can no longer take another request's handler or time-to-first-byte sample.
- Explicit resource method discovery can invoke public routes declared on non-public classes and interfaces when the application supplies the instance and the module permits access. If Soklet cannot resolve access, discovery fails at startup. For these method handles, invalid arguments or receivers from custom providers can now raise `NullPointerException` or `ClassCastException` in place of `IllegalArgumentException`.
- Reusing a request copier after changing the headers now refreshes the inferred trace context. Explicit trace context overrides still take precedence.
- HTTP and MCP accept tabs around language preference separators and reject malformed ranges and weights consistently. HTTP counts empty list members toward its limit even across multiple header lines.
- Response cookie parsing preserves literal apostrophes in values and supports names starting with `$`. The builder also rejects empty names. The parser rejects a leading semicolon, a `Set-Cookie2:` prefix and single-quoted `Path` or `Domain` values. It treats `a=""` as an empty value and omits an empty `Domain`.

## 4.1.0 (2026-12-07)

[Migrating from Soklet 4.0.0 to 4.1.0](MIGRATING_TO_4_1.md)

### Breaking Changes

- Value converters return a sealed conversion result for a value, deliberate absence, or invalid input. Unexpected converter failures return HTTP 500, and the default lifecycle observer reports their binding and failure type without printing parser exception messages that may contain the submitted value. A `BadRequestException` thrown by a converter still returns HTTP 400. Throwable handlers and the default log now receive it unchanged; for `AbstractValueConverter` subclasses, 4.0 replaced it with Soklet's `Illegal…Exception` for the binding source.
- In-memory MCP worker mutations return atomic outcomes for success, expiry, races, and input rounds. Retrying an unchanged request for still-outstanding inputs succeeds even after a partial answer and emits no duplicate notification. Worker origin validation also offers result-bearing checks. Notification delivery failures are isolated from committed task mutations.
- MCP verification-key removal moved to `tryRemoveVerificationKey`. Handle its `REMOVED`, `ABSENT`, or `IN_USE` result before recording retirement. Soklet removed `McpProtectionKeyInUseException`. MCP operation handlers may return an intentional protocol error.
- The simulator exposes stream termination between handshake acceptance and activation. Live SSE admission honors the final transport response, the UTF-8 requirement and bodyless HEAD overload responses.

- **SSE audience selection.** Soklet replaced the two-function
  `SseBroadcaster.broadcastEvent` and `broadcastComment` overloads with
  `broadcastEventBy` and `broadcastCommentBy`. Recompile callers after
  migrating their selectors. Selectors receive an `SseConnection` and return an
  `Optional` key. Return `Optional.empty()` to leave out a connection, or wrap
  its group key in `Optional.of(...)`. Use `SseConnection.getClientContext(Class)`
  to look up the accepted handshake's typed context. Each group receives a
  shared payload, so use keys that capture the full authorized payload variant.
  Remove old casts and `instanceof` checks on the selector argument. A check
  against an application interface or non-final context class can still compile
  and inspect the connection itself. A negated check can then select everyone.
  Connections and accepted handshakes omit client values from diagnostic strings.
  Context lookup accepts reference types, including interfaces and superclasses.
  Primitive class literals throw `IllegalArgumentException`. The new overload
  makes the method reference `connection::getClientContext` ambiguous when
  passed to a method overloaded on functional interfaces, such as
  `ExecutorService.submit` or JUnit's `assertDoesNotThrow`; use a lambda.
  Custom broadcasters must implement both grouped methods. The event and
  comment methods that take a single payload send to the entire audience.
  The predicate overloads use the grouped methods to send one payload to
  selected connections. Connection equality is by identity.

- **SSE connection termination.** `SseServer.terminateConnections(predicate)`
  closes selected streams across the server, including handshakes that entered
  application handling before the call's cutoff. The operation elects
  `APPLICATION_CANCELED` when it wins. Custom transports supporting selective termination implement the
  cutoff for both accepted connections and handshakes already in application
  handling. Decorators must forward the new method to the delegate.

- **Bounded SSE replay.** `replayInitializer(cursor, initializer)` subscribes before reading history and delivers replay frames followed by matching live broadcasts. Exceeding the connection queue capacity during catch-up ends the stream with `BACKPRESSURE` and `SseReplayOverflowException`. The termination observer receives the overflow, and replay broadcasts can report drops before the establishment callback.
- **Accepted SSE responses.** The built-in HTTP/1.1 writer and simulator set `Connection: close` and omit `Keep-Alive` after application postprocessing and transport decoration. Closing the socket delimits the event stream. Unsupported content codings and `Connection` options naming other headers fail the handshake.
- **SSE admission rejections.** If preparing the error response for a parsed GET with a body fails, the built-in server and simulator return a finite HTTP 500 and log the preparation error. The handshake observer still receives the original admission rejection.
- **Simulator SSE initialization.** `performSseRequest` now waits for the
  initializer on a dedicated daemon platform thread. Release locks or monitors
  the initializer needs before calling. Ordinary thread-local and scoped-value
  bindings stay on the caller. The worker inherits inheritable thread-local
  values and the context class loader. Application cancellation can interrupt
  the initializer. When application cancellation wins, the caller receives an
  already-closed `HandshakeAccepted` with its accepted response. A caller
  interrupted while waiting for its initializer keeps its interrupt status.
  In 4.0.0, simulator teardown could interrupt a blocked establishment callback
  as soon as shutdown began. In 4.1.0, observers and metrics callbacks can finish
  during the graceful phase. A blocked callback can use the full graceful
  timeout (15 seconds by default). Forced shutdown interrupts the active callback
  and each subsequent establishment callback starts interrupted, even after an
  application cancellation. The caller normally returns interrupted unless
  the last callback consumes the interrupt. Backpressure or shutdown during
  establishment returns `SseRequestResult.TerminatedDuringEstablishment`
  with the accepted HTTP response and stream termination details.
- **Broadcast metrics.** The built-in SSE server counts each offer to an open
  connection's queue as one attempt. A successful offer counts as enqueued and
  a full queue counts as dropped. Excluded connections and connections that
  close before the offer contribute to neither count. In 4.0.0 a closed but
  still registered connection could count as attempted and dropped without a
  per-connection drop callback. Reported attempts and drops can fall after upgrading.
  Simulated broadcasts emit no broadcast metrics.

### HTTP and MCP

- JSON-first MCP tools can publish authored input and output schemas. Tool schemas accept Unicode string length and array item-count bounds.
- Resource templates support trailing reserved paths such as `repo://tree/{+path}`, optional query parameters such as `catalog://items{?q,limit}`, and variables in IPv6 addresses such as `http://[2001:db8::{node}]/status`. A reserved path capture starts within the concrete URI’s path. An endpoint can register both `archive:{+path}` and `archive://main/{+path}` and route each URI to its own handler. Scheme and DNS hostname captures retain their 4.0 lowercase spelling. As in 4.0, a registry-based host, one that is not a DNS name or IP literal (for example one containing `_`, `~` or a percent escape), is matched and captured with the client's exact case. Hexadecimal letters captured from an IPv6 address keep the case used by the client.
- MCP Apps can negotiate UI support during initialization on session-enabled November 2025 endpoints.
- Applications can serve an experimental MCP Server Card from their endpoint identity and public URL. The card accepts concrete release labels and rejects version ranges such as `v1.*`, `vx`, `~=1.2.3`, and `^=1.2.3`. OAuth deployments can generate their RFC 9728 metadata and matching Bearer challenges from one configuration.

- Use `getBoundAddress()` on a built-in HTTP or SSE server to discover the port assigned by `withPort(0)` after startup.
- A durable MCP worker can validate a result before recording completion with `task.getTaskOrigin().checkCompletedResult(result)`. The check works without a running server. Repeated validations and polls on the same task origin reuse its compiled output contract.
- Workers can validate an input round before storing it with `task.getTaskOrigin().checkInputRequests(requests)`. This checks request parameters and the originating tool's declarations.
- The built-in HTTP transport supplies encoded finite response sizes to metrics collectors at handoff, including dynamic gzip. A HEAD request records zero payload bytes even when a transport decorator dispatches it as GET. Existing collectors continue to receive their completion callback.

### Fixes

- HTTP and SSE handlers registered through `ResourceMethodResolver.fromClasses` resolve inherited generic parameter types through superclasses and interfaces. The default binder and class-based instance providers use those concrete types.
- A successful SSE response returns normally through a forwarding transport decorator after the built-in writer finalizes its headers. Finite responses apply the same connection-header filtering to structured cookies and raw cookie headers. Simulated SSE responses generate a date for an empty `Date` value list, as the live writer does. Both transports omit `Content-Encoding` for an empty value list and reject a single blank encoding.
- A finite HTTP 426 response on the SSE listener preserves the advertised `Upgrade` protocols and sends `Connection: Upgrade, close`. The HTTP and SSE listeners and the simulator return 500 if a 426 response has a missing or malformed `Upgrade` field.
- Raw request targets preserve an explicitly empty query. For `/page?`, `Request.getRawQuery()` returns `Optional.of("")` and path-only copies retain the delimiter.
- `AbstractValueConverter(Type fromType)` uses the supplied source type and infers only the target. A generic source can now be supplied at construction time.
- Path parameters with a generic type use the converter registered for the declared type first, with the raw class registration as a fallback.
- If several listeners fail during one in-memory MCP task or subscription publication, the publisher reports a fresh exception with the first failure as its cause and the remaining failures suppressed in delivery order. Reusing a listener exception across publications no longer mixes their diagnostics.
- Legacy `resources/subscribe` now returns JSON-RPC −32602, as `resources/read` does, for a URI that matches two templates or exceeds the template-routing budget. 4.0 returned HTTP 500 with an empty body.
- Reflective HTTP and SSE routes discovered through `ResourceMethodResolver.fromClasses` use the registered class for inherited handlers. Startup and dispatch request the same class from the instance provider. Registering two classes for the same inherited route reports an ambiguity.
- `ResourceMethod.withResourcePathDeclaration(...)` preserves the original receiver when creating route aliases. Parameter binding uses the inherited declaration's names, annotations, and generic types when javac supplies a visibility bridge. An unrelated overload on the registered class no longer hides that route. A concrete override of a method whose type parameter is bounded by a class type variable registers once. Reflective registration diagnoses annotated handlers with invalid modifiers at startup.
- The annotation processor and reflective registration both accept unused route placeholders and reject explicitly bound names missing from the template. They trim explicit path parameter names consistently, including for varargs routes.

- Date-valued `If-Range` on file responses now yields the full representation by default. Use a strong entity tag to resume, or set `strongLastModified(true)` when different versions at a URL always have different whole-second timestamps. Static files retain the full modification timestamp when deciding whether the validator is strong enough for a range request. Dynamic conditional responses cap future modification times at evaluation time. See [conditional requests and clock skew](MIGRATING_TO_4_1.md#conditional-requests-and-clock-skew) for date and ETag round trips.
- The default weak static-file ETag uses the full filesystem modification timestamp, so a same-size file with a different subsecond timestamp receives a new tag.
- A file range request with an empty or whitespace-only `If-Range` now receives the entire current file. A request that omits `If-Range` can still receive the requested byte range.
- With the default providers, HTTP/SSE setup rejects an unannotated `Optional<String>` or another optional value of a known scalar, enum, JDK collection or map type. Declare the binding source, for example `@QueryParameter`. Dynamically discovered handlers receive the same check before invocation.
- An unannotated optional application service, such as `Optional<MyService>`, is now injected by the default providers. In 4.0.0 it failed every request with 500.
- Startup reports missing implicit HTTP/SSE binding names, the binding name and declared route for an unmatched `@PathParameter`, and generated MCP handler classes the default provider cannot construct. Framework-injected parameters such as `Request` keep their type-based binding when annotated with `@PathParameter`. Custom providers retain control of their bindings and instances.
- Routes declaring only an explicit OPTIONS handler return 405 with `Allow: OPTIONS` for other methods.
- Header maps preserve field-name spelling for entry equality and hashing, with case-insensitive lookup. Use `getHeaderFields()` for case-independent comparisons and `asMap()` for a conventional lowercase-key map. The new `Utilities.normalizeHeaderNames(headers)` accepts ordinary header maps. Request, response, and accepted SSE handshake value objects compare and hash header names case-insensitively.

- SSE overload responses generated after routing use the intercepted request and its matched resource method. An unreadable finite rejection body produces a 500 and a failed-handshake callback in both built-in transports.
- An incoming HEAD request cannot establish an SSE stream, even if an interceptor changes its method to GET. At the connection limit, failure to prepare a custom overload response now attempts a 500 and reports the cause. Failed response post-processing releases owned file channels even when a callback throws a checked exception.
- Custom SSE transports can retrieve the original request-handling exception through `HttpRequestResult.getSseRequestHandlingFailure()` and pass it to failed-handshake observers.
- Live SSE handshake workers clear an initializer's interrupt on ordinary
  completion. During forced shutdown the worker restores the interrupt before
  initializer cleanup logging and on entry to each establishment observer and
  metrics callback, even if an earlier callback consumed it.
  The stream retains its first termination reason and cause.
- A live SSE stream whose registry publication fails after the accepted response
  closes before initialization or delivery. Unexpected initializer failures
  after termination use bounded diagnostics and preserve the original outcome.
- HTTP request handlers, parsed SSE handshakes, and both servers' unparsed
  rejection handlers clear any pending interrupt, including one set by
  application code, before returning a worker for reuse. During forced shutdown
  they preserve the stop interrupt for the executor.
- A forced stop that closes a parsed SSE handshake before its worker invokes
  the application no longer runs the resource method or its request-handling
  callbacks. It still reports one `HANDSHAKE_REJECTED` failure, now without a
  cause; 4.0.0 reported the `ClosedChannelException` from writing to the
  closed socket.
- A handshake timeout that fires during forced shutdown no longer retires a
  parsed SSE handshake with no establishment callback. Forced shutdown closes
  timeout delivery before stopping the timeout writers, so either the timeout
  or the handshake worker reports one failure to lifecycle observers and
  metrics. In 4.0.0 such a handshake could report neither outcome.
- A late SSE initializer failure can log `SSE_SERVER_INTERNAL_ERROR` with its
  request and resource method. An independent socket timeout is reportable.
  Wrapping the cause that already terminated the stream produces no duplicate
  failure report. Streamed HTTP responses use the same classification for
  `RESPONSE_STREAM_FAILED`. Using a closed SSE unicaster can throw a subtype
  of `IllegalStateException`. Catch the public base type.
- Without a simulator broadcast error handler, a selector failure now produces
  `SSE_SERVER_BROADCAST_GENERATION_FAILED`, as on the live server. Selection
  failures identify the connection-selection stage.
- The timeout scheduler no longer wakes its worker thread each time a request
  or an SSE write schedules a deadline. This lowers server CPU per HTTP request
  and per SSE frame. Deadlines still fire on the same 10 ms tick.
- CORS response headers list their values in a fixed order. Before, the order
  could change from one JVM run to the next. `Access-Control-Allow-Methods`
  follows `HttpMethod` declaration order. `Access-Control-Allow-Headers` and
  `Access-Control-Expose-Headers` keep the iteration order of the supplied set;
  the built-in authorizers echo the request's header names in the order
  received. Authorizers also see the available methods in declaration order.
  Order doesn't affect equality.
- MCP request processing and SSE handshake handling are split into smaller
  methods so HotSpot can JIT-compile them. Their main methods had exceeded the
  JIT's 8,000-byte limit, so they ran in the interpreter on every MCP request
  and every SSE handshake.
- The built-in HTTP server does less work per request. Responses are
  byte-for-byte the same.
  - It attempts to write the response head and a byte-array body together
    when they fit in 32 KiB, reducing separate writes for small responses.
  - Request paths that start with `/` are normalized without `java.net.URI`.
    Percent-decoding and header validation skip their percent-escape work
    for values with no `%`. With the built-in resolver, routing no longer
    copies HEAD and unmatched requests, except for the `OPTIONS` lookup of a
    cross-origin request.
  - Response headers are copied less often, and metrics messages and the
    default request ID no longer call `String.format`.
  - The event loop reuses one request-read timer per connection instead of
    creating and queueing one for each request, keeps read interest registered
    while a request is handled, and schedules the write-idle timer only when
    output remains after the first write. Timeout deadlines are unchanged.
  - `MetricsCollector.defaultInstance()` no longer creates two sets per request.
- Response write durations passed to `didWriteResponse` and
  `didFailToWriteResponse` now come from `System.nanoTime()`, so a wall-clock
  adjustment can no longer make one negative or very large.
- The built-in HTTP server no longer calls `willAcceptRequest`,
  `didAcceptRequest`, `willReadRequest` and `didReadRequest` on Soklet's own
  lifecycle observer and metrics collectors, which do nothing in them. Custom
  observers and collectors receive every call, as before. A Mockito spy of the
  default collector no longer sees these four calls for HTTP requests.

## 4.0.0 (2026-11-13)

### Breaking Changes

- **Internal helper context:** lifecycle/process coordination, finalization,
  built-in HTTP/SSE listeners and timeouts, SSE peer monitoring, and MCP
  cancellation, deadlines, observation, subscription cleanup and metric helpers
  do not copy application `InheritableThreadLocal` values. They preserve the
  creator's context class loader and explicit Soklet ownership context.
  In the default standalone startup path, values set on the thread calling
  `Soklet.run(...)` no longer reach request handlers through the startup/listener
  thread chain. Application handler and protocol-request factories and custom
  executors retain their own inheritance settings, but cannot recover values
  discarded earlier in that chain. Bind request context explicitly in
  `RequestInterceptor.wrapRequest`, restoring or clearing it in `finally`;
  streaming producers need their own context binding. JVM-internal carrier-thread
  creation remains a separate runtime boundary.

- **HTTP method casing:** method names are case-sensitive. Lowercase methods
  such as `get` that were previously accepted now receive HTTP `400`; send canonical
  methods such as `GET` and `POST`.

- **Explicit rate-limit policy:** tool rate limiting is optional. A tool with
  no configured tool, endpoint, or server limiter has no tool rate quota;
  existing transport and execution bounds remain. Removed
  `McpRateLimiter.fromInMemoryDefaults()` and
  `McpTokenBucketConfig.fromDefaults()`. Built-in token buckets require explicit
  capacity, refill quantity, and refill interval. Refill setters reject null
  instead of restoring hidden defaults, and incomplete configurations fail at
  `build()`. Configured limiter precedence and fail-closed behavior are unchanged.

- **Reference scalar APIs:** exported scalar fields and signatures use reference
  types, including the three MCP numeric constants (`@NonNull Integer`) and
  `MetricsCollector.Histogram.record(@NonNull Long)`. Servlet context builder
  session timeouts and print-writer event components use non-null reference
  values; Jakarta's deprecated `isRequestedSessionIdFromUrl()` alias returns
  `Boolean`. Numeric values and runtime behavior are unchanged; recompile callers and
  overrides. Primitive exceptions are limited to `void`, language-required
  annotation elements, and external Java/Servlet overrides.

- **Final response phase and cleanup:** `ResponseMarshaler.postProcess(...)` is
  an abstract phase, applied once after the interceptor selects the final response
  and after CORS. Decorators must forward this method. HEAD hooks receive the
  processed GET representation and project it once; recovery does not reenter
  failed head handlers. Public response copies never close original channels.
  `MarshaledResponse.close()` remains explicit terminal cleanup; the descriptor
  does not implement `AutoCloseable`. Finite simulator results capture bytes and
  release owned channels before returning. Emergency HTTP 503s bypass application
  hooks. See [response processing and ownership](MIGRATING_TO_4_0.md#final-response-processing-and-channel-ownership).
- **MCP observation isolation:** terminal outcomes during start observation now
  release their reservations and preserve callback ordering. Observation
  saturation omits a complete pair with a rate-limited diagnostic instead of
  rejecting requests or cancellation. Finish callbacks use bounded daemon
  platform workers on Java 21, avoiding carrier pinning from those callbacks.
  Guarded catalog hints discarded before writing restore their baseline so an
  allowed reconcile catches clients up.
- **Request metadata and interoperability:** core cookies recover valid
  neighbors after malformed quotes; multipart metadata and CORS preflight
  header names have finite counts. Unsupported charset lookup and malformed
  encoded words avoid repeated provider scans and stack allocation. HTTP-date
  parsing accepts only serializable years; static-file traversal past a file
  remains 404 after long symlink expansion on Java 21. OTel switches handle future
  enum values conservatively.
- **Modern MCP application errors:** admitted application-execution/output
  failures and active-handler deadlines return correlated JSON-RPC `-32603`
  in HTTP 200. Capacity/queued deadlines remain 503; framework policy/protocol,
  rate and transport errors retain their HTTP failure statuses. Intentional
  JSON-RPC errors and tool `isError` results retain their separate mappings.
- **Metric-key status classes:** `HttpServerRouteStatusKey` accepts only `1xx`
  through `5xx` and `unknown`. Existing key constructors and nullable route
  getters remain available. Public enum/sealed evolution policies are now
  stated in each type's Javadoc and checked against reviewed inventories.

- **Multipart input:** a nonempty body without a valid opening delimiter now
  fails with HTTP 400 when parsed. Empty bodies have no fields and preambles require a valid opening delimiter; malformed delimiter candidates are rejected. Named HTML entities in filenames remain literal; numeric
  references retain legacy compatibility with invalid-character checks. Encoded
  parameter text supports UTF-8, ISO-8859-1, US-ASCII and UTF-16 variants (and their
  standard aliases); unsupported charset names remain literal instead of invoking
  charset providers on untrusted input.

- **MCP body encoding:** unsupported request content codings now receive HTTP
  415 before JSON parsing or admission. Send uncompressed JSON. Authorized
  browser clients can read `Retry-After` on rate-limit responses.

- **CORS preflight authorization:** preflight requests always use the configured
  `CorsAuthorizer`, including when an explicit `@OPTIONS` method matches.
  The default rejects all origins. Move preflight policy into the authorizer;
  ordinary `OPTIONS` requests still use explicit handlers.

- **Bounded request parsing:** default `BigInteger`, `BigDecimal`, and `Number`
  converters accept at most 4,096 trimmed characters. Decimal conversions also
  bound absolute scale and adjusted exponent to 4,096; Accept quality values
  are limited to 16 decoded characters. URL-encoded forms accept
  at most 1,000 nonempty pairs, including repeated names. Excess values produce
  HTTP 400 when bound or parsed. Locale helpers ignore combined Accept-Language
  values exceeding 4,096 characters or 32 comma-separated members, including
  empty members; empty members within those bounds are ignored. Runtime paths preserve
  trailing Unicode spaces as path data rather than routing to a trimmed route.

- **Java 21 minimum:** Soklet and its Servlet and OpenTelemetry adapters now
  require Java 21 or newer to compile and run. Default virtual-thread executors
  use the standard JDK APIs directly; Java 17 compatibility fallbacks are removed.
  Custom executor support and admission/lifecycle bounds remain in place. See
  [Java 21 minimum](MIGRATING_TO_4_0.md#java-21-minimum).

- **HTTP occurrence lists and strict text:** HTTP multi-value collections now
  use `List`, preserving duplicates, order and empty values. Headers retain
  physical occurrences rather than splitting comma lists. Malformed text is
  rejected instead of silently replacing invalid characters. See
  [HTTP values preserve every occurrence](MIGRATING_TO_4_0.md#http-values-preserve-every-occurrence).
- **Observer logging:** a custom observer replaces the default stderr logger;
  `didReceiveLogEvent` defaults to a no-op. Explicitly configure a logging sink.
  The default logger and failed-observer fallback use one daemon console worker
  with a shared 128-record queue; they never perform formatting or stderr I/O
  on the emitting thread. Default event messages are capped at 4,096 UTF-16
  characters. The worker retires after one idle second and restarts on demand,
  releasing its class-loader reference when no logging work is active. The
  timeout does not interrupt active formatting or writes.
  Logging is best effort: overflow/start failures discard records,
  and application shutdown/JVM exit does not flush pending records. Custom
  observers retain synchronous delivery of the original event and Throwable.
  See [Log-event routing](MIGRATING_TO_4_0.md#log-event-routing-with-custom-observers).
- **Finite response framing:** the built-in HTTP transport owns framing and
  removes application hop-by-hop headers. Valid bodyless HEAD representation
  lengths supplied by final HEAD marshaling and validated `426` Upgrade
  advertisements are preserved. The default HEAD marshaler derives length
  from a supplied representation body, preserves a prepared bodyless HEAD
  response's explicit length, and omits unknown lengths. Conditional HEAD
  `304` responses no longer acquire an invented zero length. Ordinary
  final statuses must be `200`–`599`, and the default marshaler rejects a
  `StreamingResponseBody` in `Response.body(...)`. Use a marshaled streaming
  response. Expected typed streaming cancelation is quiet; independent failures
  remain observable. Client disconnect and shutdown no longer produce routine
  `RESPONSE_STREAM_CANCELED` events. See [HTTP and SSE framing](MIGRATING_TO_4_0.md#http-and-sse-framing).
- **Forwarded client IP:** under `TRUST_PROXY_ALLOWLIST`, an unusable
  `Forwarded: for=` value stops the trusted-chain walk and falls back to the
  socket peer. Trusted proxies must emit IP literals; `Forwarded` without
  `for=` still permits `X-Forwarded-For` fallback. See
  [Forwarded origin and servlet client addresses](MIGRATING_TO_4_0.md#forwarded-origin-and-servlet-client-addresses).
- **Transfer coding and bodyless responses:** a request such as
  `Transfer-Encoding: chunked;foo=bar` now receives HTTP 400 before its resource
  method runs; valid chunk-size extensions remain supported. The built-in
  transport always emits an empty `205 Reset Content` with `Content-Length: 0`,
  including for HEAD. Resource methods may return an absent or zero-length
  finite body for 205; a nonempty body or stream fails with HTTP 500. The
  existing resource-method rule requiring absent bodies for 204 and 304 is
  unchanged. Custom framework-response marshaler hooks retain their body
  omission behavior for these statuses. See
  [HTTP and SSE framing](MIGRATING_TO_4_0.md#http-and-sse-framing).
- **HTTP dates and cookie expiry:** obsolete two-digit HTTP years use the
  moving fifty-year window before calendar and weekday validation. Invalid
  HTTP dates, including `24:00:00`, are rejected. Imported cookie `Expires`
  values use the fixed cookie-year rule instead: 00–69 means 2000–2069 and
  70–99 means 1970–1999, with weekday text ignored. Only an explicitly supplied
  `Max-Age` is retained; nonpositive values normalize to zero. See
  [HTTP dates and cookie expiry](MIGRATING_TO_4_0.md#http-dates-and-cookie-expiry).
- **MCP resource addresses:** scoped IPv6 literals containing a zone identifier
  are rejected in exact URIs, templates, annotations, and client resource
  requests. Ordinary IPv6 resources remain supported, and template captures
  retain their spelling before once-only UTF-8 decoding. See
  [MCP resource addresses](MIGRATING_TO_4_0.md#mcp-resource-addresses).
- **Servlet form decoding and binding listeners:** both 2.0.0 adapters reject
  malformed query/form bytes in the selected charset instead of replacing
  them. Concurrent setters of an identical session attribute share one binding
  callback; a waiting setter returns after at most 200 milliseconds or on
  interruption, without invoking another callback. See
  [Servlet adapters](MIGRATING_TO_4_0.md#servlet-adapters).
- **Static roots require explicit trust:** `StaticFiles` now requires
  `.trustedImmutableRoot(true)`. The operator must control the root, ancestors,
  links, and files and keep them immutable while the helper or its responses
  are in use. Mutable or attacker-writable trees are unsupported. Public NIO
  replaces the private JDK/Unsafe bridge, restoring macOS Java 21 and Windows
  compatibility without an architecture allowlist or `jdk.unsupported`.
  Rebuild the helper when switching deployment roots. See
  [Static-file identity and cache metadata](MIGRATING_TO_4_0.md#static-file-identity-and-cache-metadata).
- **Static-file body type:** `MarshaledResponseBody.SecureFile` is a new permitted
  subtype produced by `StaticFiles`. Update exhaustive switches and file-body
  assertions, and recompile callers. Custom transports must open and close its
  channel through the descriptor. See
  [Static-file identity and cache metadata](MIGRATING_TO_4_0.md#static-file-identity-and-cache-metadata).
- **File delivery:** the standard HTTP transport retains the real-socket
  `FileChannel.transferTo` path for the JDK's standard file channels, allowing
  native transfer when supported. Custom/provider channels use a typed socket
  adapter without retrying or probe-writing after uncertain partial progress.
  This can disable zero-copy for delegating and provider channels, reducing
  throughput and increasing CPU use; standard JDK channels retain native transfer.
  Failed native transfers use bounded file/socket probes to identify peer loss;
  ambiguous errors remain observable, and delivery ends after failure.
- **Histogram snapshots:** snapshot values are boxed and histogram sums are
  floating point. See [Histogram sums and snapshot values](MIGRATING_TO_4_0.md#histogram-sums-and-snapshot-values).
- **Graceful HTTP feeds:** implementations of `ResponseStream` must implement
  `isGracefulShutdownRequested()`. Indefinite feeds use that advisory signal to
  complete during graceful shutdown. See
  [HTTP streaming callbacks and sources](MIGRATING_TO_4_0.md#http-streaming-callbacks-and-sources).
- **Route ambiguity:** conflicting HTTP and SSE declarations are rejected at
  compilation or resolver construction instead of selecting a winner. See
  [HTTP and SSE route precedence](MIGRATING_TO_4_0.md#http-and-sse-route-precedence).
- **HTTP streaming API:** writers now receive one `ResponseStream` with output,
  request, cancelation-token, and timing access; the separate
  `StreamingResponseContext` is removed. Response builders and copiers add
  `stream(StreamingResponseWriter)`. Cancelation registrations use unchecked
  `CallbackRegistration.close()`, and input-stream/reader descriptors use
  checked `StreamResourceFactory` acquisition with renamed factory getters.
  `ResponseStream` adds `open`, `own`, and `using` with producer-thread ownership,
  coordinated abort/final close, lexical cleanup, and supervised resource lifetimes
  in HTTP and simulation. Retained output is invalid after managed finalization;
  unclassified producer interruption reports `APPLICATION_CANCELED`.
  Publisher adapters now retain asynchronous subscription acquisition and entered
  provider calls through physical completion, including late cancelation and
  synchronous completion followed by a blocked provider return.
  Added array-slice writes and independently closeable
  `OutputStream` views with shared scalar buffering, accepted-prefix interruption
  accounting, and owned encoder finalization before response completion.
  HTTP builders expose lifecycle capacity, callback concurrency, and cleanup
  timeout with defaults of 256, four, and five seconds; nullable resets and
  cross-setting validation apply at build time. Derived simulators inherit the
  built-in HTTP server's effective settings without reusing its transport.
  See [HTTP streaming callbacks and sources](MIGRATING_TO_4_0.md#http-streaming-callbacks-and-sources).
- **SSE initialization and admission:** replaced
  `Consumer<SseUnicaster>` initialization with checked `SseClientInitializer`,
  without compatibility overloads. The initializer remains a one-time,
  synchronous, bounded setup/catch-up step; ongoing delivery uses
  `SseBroadcaster`. Queue overflow is terminal even when caught. Lifecycle
  admission precedes accepted headers and returns HTTP 503 when exhausted.
  The SSE builder adds `streamingLifecycleCapacity` (default 256), separate from
  the 128-write connection queue. Derived simulators inherit both settings;
  simulated accepted results are `AutoCloseable`, with client-disconnect close
  and server-stopping teardown even without consumers. The first termination
  outcome wins, and admitted work remains accounted for through physical exit.
  See [SSE client initialization and connection admission](MIGRATING_TO_4_0.md#sse-client-initialization-and-connection-admission).
- **SSE write deadlines:** `writeTimeout` applies to stream, handshake and
  rejection-response writes. `Duration.ZERO` disables all of those deadlines,
  including failsafe responses. Keep a finite deadline when clients can stall.
- **Naming and collection APIs:** completed the scoped 4.0 renames for streaming
  bodies, transport attachment signals, metric route properties, servlet response
  factories, and MCP role types. MCP endpoint/registration/output/page builders
  now use whole-list replacement properties without additive aliases. See
  [Naming and collection replacements](MIGRATING_TO_4_0.md#naming-and-collection-replacements).
- **Response compression:** replaced `ResponseGzipPolicy` and
  `HttpServer.Builder.responseGzipPolicy(...)` with `ResponseCompressor` and
  the sole `responseCompressor(...)` setting, without deprecated aliases.
  A compressor returns `ResponseCompressionPlan.none()` or a plan selecting
  a `ResponseCompressionCodec`, optionally with an application-owned cache
  callback. Gzip remains the only built-in codec, and compression remains
  disabled by default. See [Response compression](MIGRATING_TO_4_0.md#response-compression).
- **HTTP server type:** `ServerType.STANDARD_HTTP` is now `ServerType.HTTP`,
  with no deprecated alias, and `ServerType.MCP` is removed in favor of the
  dedicated MCP lifecycle and metrics APIs. Update source references, switch cases, and stored
  enum names, then recompile integrations. The built-in Prometheus/OpenMetrics
  `soklet_transport_failures_total` label changes from
  `server_type="STANDARD_HTTP"` to `server_type="HTTP"`; update metric queries,
  dashboards, and alerts. The explicit OpenTelemetry `soklet.server.type`
  vocabulary remains `http`, `sse`, and `mcp`. See
  [HTTP server type](MIGRATING_TO_4_0.md#http-server-type).
- **Metric snapshot keys:** thirteen public HTTP/SSE/transport
  `MetricsCollector` key records are now final classes with getter accessors;
  for example, `method()` becomes `getHttpMethod()` and `route()` becomes
  `getResourcePathDeclaration()`. Record deconstruction no longer applies. See
  [Metric snapshot keys](MIGRATING_TO_4_0.md#metric-snapshot-keys).
- **Servlet integrations:** both javax and Jakarta adapters move to 2.0.0
  and require Soklet 4.0.0. The former 3.x compatibility baseline is removed;
  applications must declare their core dependency explicitly because the
  adapters retain provided scope. See
  [Servlet adapters](MIGRATING_TO_4_0.md#servlet-adapters).
- **Aggregate lifecycle:** `Soklet.run(...)` starts the one-shot owner of every
  configured transport and returns after readiness. By default each instance owns
  a JVM shutdown hook. `SokletConfig.Builder.jvmShutdownHookEnabled(Boolean)`
  defaults to true (null restores true); false lets an embedding host own JVM
  shutdown timing. Every run overload honors it without changing programmatic
  shutdown, cleanup, scoped teardown, or lifecycle-owner liveness. The host must
  fence new runs, then request and synchronously await shutdown before its own
  hook returns. `requestShutdown()` requests termination promptly;
  `awaitShutdown()` and `awaitShutdownAsync()` observe full finalization,
  including configured cleanup, synchronously or through a read-only stage.
  The blocking `awaitShutdown()` result may be ignored under Error Prone.
  Removed `SokletApplication`, public `fromConfig`, `start`, `shutdown`, status
  and terminal-result getters, and `AutoCloseable`/`close`. The five aggregate
  `LifecycleObserver` callbacks no longer receive a `Soklet` parameter; startup
  failures and terminal results remain their typed arguments. Transport objects
  no longer expose direct start/stop/status/close ownership. See
  [Lifecycle and process ownership](MIGRATING_TO_4_0.md#lifecycle-and-process-ownership).
  The JVM hook no longer waits indefinitely for a process owner blocked in
  startup-warning logging. Completion handoff is reserved before transport claims,
  keeping callback dispatch off that owner when shutdown-time thread creation fails.
  Startup now recognizes a `READY` terminal result when readiness and immediate
  shutdown complete between its observations, preserving the real lifecycle
  outcome instead of constructing an invalid startup exception.
  Startup cancellation now reaches the core lifecycle without interrupting its
  process owner, and denied worker interruption cannot bypass bounded teardown.
  Startup cancellation and cleanup timeouts reserve independent daemon interrupt
  delivery before starting application work, so blocking NIO channel-close code
  cannot trap lifecycle owners or JVM shutdown hooks. In-flight interrupt delivery
  remains tracked as shutdown work.
  Setup and attachment accounting now retain that work after the original action
  returns, keeping shutdown incomplete and skipping cleanup while delivery is live.
  Late-start catch-up failures are retained as separate shutdown-result errors
  without locking or modifying application exceptions, preserving shutdown
  deadlines when another thread holds an exception's monitor.
- **Scoped execution and console ownership:** `Soklet.run(config, action)` and
  `Soklet.run(config, cleanup, action)` accept a no-argument `Soklet.RunAction<E>`.
  The callback runs once on the caller after readiness; returning or throwing
  requests shutdown and joins full finalization. Callback failures retain their
  exact identity with teardown failures suppressed; otherwise lifecycle failures
  are thrown. Scoped teardown preserves interruption while completing its join.
  Removed `ShutdownTrigger`, its varargs parameters, and framework console-input
  listeners. Every run honors the default-enabled JVM shutdown hook option.
  Applications handle Enter-key input themselves; tests can use scoped execution without
  `AutoCloseable` or manual `finally` cleanup.
- **Shared deadlines:** transport-specific shutdown-deadline setters are
  replaced by one `LifecyclePolicy`. The defaults are 30 seconds for normal
  startup, 2 seconds for cancellation of live startup, 15 seconds graceful,
  and 3 seconds forced. This lengthens the old HTTP, SSE, and MCP defaults;
  deployments must recalculate their termination grace. See
  [changed defaults](MIGRATING_TO_4_0.md#shared-lifecycle-policy-and-changed-defaults).
- **Unified process ownership:** the terminal report and optional bounded
  application cleanup are part of the `Soklet.run` lifecycle.
  Tests and embedders use the same ready-returning API, then request and await
  shutdown before releasing shared dependencies. JVM hooks remain automatic by
  default; independent hook ordering must be coordinated by the host. See
  [standalone and embedded applications](MIGRATING_TO_4_0.md#standalone-applications-tests-and-embedders-use-the-same-api).
- **Transport SPI and injection:** custom HTTP/SSE implementations migrate
  to stable transport identity, attachment/runtime, lifecycle context, and
  termination-proof contracts. `HttpServer` is no longer injectable into
  resource methods; `SseServer` broadcaster access remains supported.
  `McpServer` is now sealed to Soklet's built-in HTTP/1.1 implementation and
  has no custom transport SPI, so a 3.5.1 custom `McpServer` implementation has
  no direct 4.0.0 replacement. See
  [HTTP, SSE, and custom transports](MIGRATING_TO_4_0.md#http-sse-and-custom-transports).
- **MCP listener hardening controls:** restored all nine 3.5.1
  `McpServer.Builder` transport-limit setters on the sealed built-in listener.
  Existing defaults remain 10 MiB per request body, 60 seconds per header/body
  read phase, 100 headers, 64 KiB aggregate headers, an 8,192-byte request
  target, a 64 KiB read buffer, 8,192 concurrent connections, and a 128-item
  stream queue. Configured request bodies are bounded by the 16 MiB
  production-JSON ceiling, while any single JSON string or token remains
  capped at 1,048,576 characters; `connectionQueueCapacity` is an alias of
  `streamQueueCapacity`. A loopback bind literal or `localhost` seeds its
  effective Host authority; every non-loopback bind now requires at least one
  explicit `allowedHosts(...)` entry or server construction fails.
- **Fixed MCP endpoint paths:** templated endpoint HTTP paths and
  `@McpEndpointPathParameter` have no 4.0.0 replacement. Register separate fixed
  endpoints for a bounded tenant set, or use application-authenticated
  admission/header tenancy. Resource URI templates remain supported; the
  retained request/admission endpoint-path-parameter maps are always empty.
- **Simulator:** the static `Soklet.runSimulator` entry points are removed.
  `Simulator.performMcpRequest` is replaced by `startMcpRequest`, returning
  `McpSimulation`; inspect its completion instead of the removed
  `onMcpStreamError` callback.
  `SokletSimulator.run` now accepts either an existing `SokletConfig` or a
  single-use `SimulatorConfig`, supplies a scope-bound `Simulator` to the
  simulation body, and returns the simulation's shutdown result. Build a fresh
  off-network HTTP, SSE, and MCP graph separately with `SimulatorConfig.Builder`.
  See
  [Simulator migration](MIGRATING_TO_4_0.md#simulator-migration).
- **MCP wire/profile:** the 3.5.1 session and GET/SSE replay design is removed.
  The `2026-07-28` profile uses direct requests or `server/discover`, with
  per-request version/capabilities and no session lifecycle. An explicitly
  selected `2025-06-18` or `2025-11-25` stateless compatibility adapter accepts
  `initialize`, `notifications/initialized`, `ping`, synchronous
  `tools/list`/`tools/call`, ordinary prompts/resources, argument completion,
  and request-scoped POST progress.
  Sessions remain disabled unless both endpoint revisions and server
  ownership/bounds are configured. Optional HTTP admission enables leased GET
  opening, verified DELETE, and authorized resource/catalog invalidations. Applications declare exact revisions
  on endpoints and tools; there is no implicit profile fallback. See
  [current MCP compatibility](MCP.md#compatibility-and-unsupported-features).
  Client feature support varies; verify the features and protocol revision
  you intend to deploy.
- **2025 argument completion:** prompt and URI-template completers now select
  `2025-06-18`, `2025-11-25`, and `2026-07-28` independently within their
  owning operation's revisions. Annotation and programmatic declarations use
  the same handlers, fresh admission, request limiting, and bounded results.
  Capabilities and dispatch use the selected revision; modern-only completers
  stay hidden from 2025 requests. On a Completion-enabled legacy view, a
  visible target with a declared argument and no enabled completer returns
  empty suggestions.
- **2025 POST progress:** the existing reporter now supports explicitly selected
  `2025-06-18` and `2025-11-25` operations with valid progress tokens. The first
  accepted update commits SSE; no update returns JSON. Progress and the whole
  terminal result/error use the selected legacy projection through the existing
  bounded stream. A committed legacy SSE disconnect or lost-writer write failure
  detaches delivery and makes
  later reports inert without itself canceling work; deadlines and physical
  worker ownership remain. Finite/uncommitted and queued legacy disconnects
  still cancel, as do modern disconnects. Simulation follows the same distinction.
  Legacy streams omit event IDs and November's recommended empty priming event
  because they are persistent and nonresumable; no replay or recovery is added.
- **2025 static catalog pagination:** framework `tools/list`, `prompts/list`,
  static `resources/list`, and `resources/templates/list` use bounded pages
  when the selected catalog exceeds existing response or localization limits.
  A fitting catalog remains one page; continuations use current admission,
  request limits, and applicable catalog policy. Framework cursors have a
  separate 2,048-byte ceiling and neutral `-32602` mismatch handling; they are
  unsigned navigation data with no retained session or snapshot. Custom-list
  cursors and modern static catalog behavior are unchanged. No public API is
  added.
- **2025 minimum sessions:** `McpSessionConfig` and its required stable owner
  resolver configure bounded node-local sessions for explicitly selected June
  and November endpoint revisions. Every use is freshly admitted and owner,
  path, revision, and lifecycle-bound before remembered public client metadata
  is supplied. Anonymous allocation requires explicit opt-in. Active-request
  cancellation now targets only the verified session and preserves a terminal
  response whose reservation won first; physical work/evidence accounting
  survives logical cancellation or expiry. Default/modern paths remain
  stateless.
  `CLIENT_CANCELED` is a
  neutral shared token reason; MCP adds `SESSION_EXPIRED`/`SESSION_CLOSED`.
  Recompile exhaustive enum switches and update downstream mappings. The
  removed 3.5.1 store/context/ID-generator APIs are not restored.
- **2025 session HTTP transport:** an optional provisional admission controller
  authorizes real GET/DELETE requests with a fresh identity, explicit expiry,
  and a subset of offered families. GET requires selected legacy subscriptions
  and effective sources, opens bounded leased SSE with keepalives, and renews
  against the original credentials. Verified DELETE returns `204` and retires
  the session with `SESSION_CLOSED`. Modern and session-disabled views keep
  `405`. These paths add no fabricated RPC context or RPC metrics/limiter call.
- **2025 GET notifications:** session-owned `resources/subscribe` and
  `resources/unsubscribe` use fresh admission, request limiting, readable-route
  checks, and independent URI authorization; success returns `result: {}`.
  Duplicate subscribe replaces historical evidence under a new generation;
  unsubscribe/reconciliation fence establishing and active grants. URI grants
  and bounded catalog/URI dirty bits survive GET gaps. The newest eligible GET
  receives coalesced resource/catalog hints with authorization checked at every
  socket write; revoked unwritten frames are purged and partially written frames
  close before further bytes. Grant, URI-byte, encoded-output, and aggregate
  maintenance caps retain physical ownership through callback exit. Due GET and
  URI renewals share deadline priority so longer-lived grants cannot take every
  maintenance slot ahead of an urgent renewal. This does not interrupt running
  callbacks or extend authorization deadlines. Delayed fence cancellation only
  targets older-generation checks, preserving fresh GET and URI renewals under
  the fenced generation. Refreshed GET credentials do not replace URI grant
  credentials; each URI needs a fresh or duplicate subscribe. No Tasks,
  event history, replay, or POST result recovery is added. `McpOperationType`
  adds `RESOURCES_SUBSCRIBE`/`RESOURCES_UNSUBSCRIBE`; update exhaustive switches.
  Client refresh behavior and limitations are described in
  [client compatibility](https://soklet.com/docs/mcp-compatibility).
- **MCP Java API:** the old sessions, initialization contexts, handlers,
  schemas, request results, and value carriers are removed. Applications use
  immutable `McpJson*` values, operation-specific contexts and registrations,
  Java-derived Tool Schema Profile 1 schemas, per-request admission identity,
  explicit invocation features/interceptor continuation, and aggregate
  lifecycle results. See
  [current MCP endpoint authoring](MCP.md#endpoint-authoring).
- **MCP logging metadata:** removed `McpLogLevel` and
  `McpRequestContext.getLogLevel()`. Soklet does not implement MCP Logging.
  The request metadata field remains internally validated and available through
  `McpRequestContext.getRequestMetadata()`; applications use their own logging
  and Soklet's observability/OpenTelemetry integrations.
- **MCP client input:** removed the Roots and Sampling request types,
  declarations, capabilities, and annotation configuration before release.
  Multi-round input supports form and URL elicitation; applications pass file
  information through tool parameters or resource URIs and call model providers
  directly when needed.
- **Public naming pass:** `CorsPreflight.with(...)` is now
  `fromOrigin(...)`; MCP input requests expose `getJsonRpcMethod()`; HTTP route
  metric keys expose `getHttpMethod()`; and the `McpEndpoint` server-information
  getter/builder family consistently uses `ServerInfo`/`serverInfo`. These are
  hard renames with no deprecated aliases. See
  [the naming migration](MIGRATING_TO_4_0.md#public-api-naming-pass).
- **Annotation processing:** MCP endpoints and operations are generated at
  compile time; runtime handler-method scanning is not a fallback. Builds must
  enable `SokletProcessor`, retain `-parameters`, and preserve generated
  resources. `@McpArgument`/`@McpListResources` and the old URI parameter
  annotations are replaced by the current tool/property/resource-list/resource-
  URI annotations. See
  [Annotation-processing migration](MIGRATING_TO_4_0.md#annotation-processing-migration).
- **Request diagnostics:** framework-created failures no longer embed request-
  controlled values or retain input-bearing URL/conversion causes. Code that
  parsed messages, `Request.toString()`, or cause chains must use typed
  accessors and application-owned redaction. See
  [Request diagnostics and privacy](MIGRATING_TO_4_0.md#request-diagnostics-and-privacy).
  Custom request-body marshalers must translate expected malformed-input
  failures to `IllegalRequestBodyException`; unexpected runtime failures remain
  HTTP 500 server faults.

Soklet 3.x reaches end of life when 4.0.0 is published; it receives no promised
maintenance or security fixes afterward. See the explicit
[supported-release policy](MIGRATING_TO_4_0.md#supported-release-lines).

### Release Highlights

- Added `ConditionalRequests.evaluate(...)` and
  `evaluateWithoutRepresentation(...)`, returning immutable sealed
  `ConditionalRequestResult` values. Applications can inspect evaluated true
  preconditions and distinguish false, malformed, and over-limit tag conditions
  while building their own responses. `Precondition.getHeaderName()` supplies
  the request header name, such as `If-Match`, for those responses and for
  logs. The bodyless `responseFor(...)` wrapper remains available. Missing
  representations now have an explicit conditional creation path; null
  validators still mean an existing representation.
- Conditional headers are ignored for `OPTIONS`, including direct file-response
  use of the shared evaluator. Existing GET/HEAD, mutation, and range semantics
  are unchanged. Updated write examples re-evaluate after storage races instead
  of treating every failed internal version check as a client `412`.
- **MCP Apps CSP convenience:** `McpAppResourceMetadata.ContentSecurityPolicy.defaultInstance()`
  returns the immutable policy with empty origin allowlists. The metadata getter
  remains optional, preserving omitted versus explicitly supplied CSP metadata.
- Response compression now supports application-provided codecs and caching
  of compressed body bytes through lazy `ResponseCompressionPlan` providers.
  Soklet retains encoding acceptance, `Vary`, validator, and framing handling;
  there is no shared compression cache in core. Eligible `HEAD` responses
  select a plan from the uncompressed representation without invoking its
  body provider or codec.
- Added a dedicated, zero-runtime-dependency MCP `2026-07-28` server with
  annotated and programmatic tools, prompts, exact/template resources,
  Java-derived typed schemas, multi-round-trip input, progress, cooperative
  cancellation, resource subscriptions, localization, simulation, admission,
  limiting, interception, sanitization, and bounded diagnostics.
- Added the `io.modelcontextprotocol/tasks` extension with application-owned
  durable state through
  [`McpTaskManager`](https://javadoc.soklet.com/com/soklet/McpTaskManager.html),
  typed task creation, `tasks/get`, `tasks/update`, `tasks/cancel`, optional
  task-status subscriptions, cross-node recovery when backed by a shared
  application-provided manager, and simulator parity. The
  explicit in-memory manager is bounded and process-local; it is intended for
  development, tests, and deliberately ephemeral single-process use, not as a
  production durability or worker system. The Tasks extension retains a
  provisional protocol/API maturity label.
- Added Skills bundles with immutable files and generated manifests,
  `skills/list`, `skills/get`, authorized `resources/read`, locale groups,
  and independent access and discovery policies.
- Added one lifecycle coordinator and immutable result model across HTTP, SSE,
  MCP, direct embedders, the standalone runner, and the off-network simulator.
- Added a copy/paste [MCP quickstart](MCP_QUICKSTART.md), prose
  [3.5.1 migration guide](MIGRATING_TO_4_0.md),
  [client compatibility guide](https://soklet.com/docs/mcp-compatibility), and
  worked [application-owned OAuth resource-server pattern](release/MCP_OAUTH_RESOURCE_SERVER.md).
- Added explicit license/NOTICE packaging and a tracked
  [third-party audit](release/THIRD_PARTY_AUDIT.md).

### Correctness Fixes

- Ordinary non-preflight OPTIONS requests now return 404 for paths with no
  matching route on that listener. Known routes, explicit OPTIONS methods,
  OPTIONS * and CORS preflight retain their separate behavior.
- Decoded path rewrites through `Request.Copier.path(...)` preserve literal
  question marks without treating them as query strings.
- Streaming observation workers repair missing delivery capacity after idle
  worker expiry, while retaining finite queues and idle-worker retirement.
- MCP cancellation reserves callback retention before a handler can release
  its slot. Rejected sidecar submissions open completion gates and finish
  terminal effects without running application callbacks inline.
- Shared metrics collectors retain enabled MCP families when another
  configuration has only HTTP or SSE listeners.
- Framework stream helpers capture their context class loader when their
  thread factory is created, rather than retaining the first request's loader.
- The annotation processor removes redundant named annotation registrations
  while retaining universal processing and cooperation with other processors.
- Both Servlet adapters reject invalid classpath resource prefixes and lookup
  paths before class-loader access or directory listing, including backslashes,
  NUL, traversal segments, extra leading slashes and Windows drive qualifiers.
- Bound direct MCP catalog work and initial session/subscription admission,
  authorization and catalog baselines that wait for a handler slot while
  holding a protocol worker. A quarter of `protocolExecutorConcurrency`,
  rounded down, bounds concurrent direct invocations permitted to queue;
  permission remains held until the bounded invocation returns, including
  while running. These are not reserved handler-queue entries. Without
  permission a request needs an immediately free slot and an empty queue or
  receives the existing capacity `503`. This prevents this queued catalog
  work from occupying every protocol worker. Active policy callbacks and
  other blocking protocol work can still exhaust the pool; no workers are
  reserved for control requests. This covers built-in paged lists on both
  2025 revisions, direct catalog-access-policy evaluation, initial 2025 GET and
  resource-subscription authorization, and modern initial subscription work.
  They share one allowance; scheduled maintenance, renewal and DELETE cleanup
  retain their existing dispatchers.
- Elect interrupted-startup cancellation atomically against readiness. A
  cancellation that loses to readiness preserves the running lifecycle and
  restores the caller's interrupt flag instead of shutting down a ready server.
- Streaming callback, cleanup, supervision, diagnostic, and interrupt workers
  no longer inherit application `InheritableThreadLocal` values. Application
  `childValue` code cannot disrupt their creation or lifecycle finalization;
  explicit Soklet callback ownership context is unchanged.
- The annotation processor qualifies generated Java infrastructure types so
  application classes named `Class` or `String` do not break MCP providers.
- Multipart MIME part headers unfold CRLF plus leading space/tab continuations
  before parsing names, filenames, and content types. Existing raw header and
  parameter limits remain enforced; malformed continuations fail with HTTP 400.
- `MarshaledResponse` documentation distinguishes prepared representations
  from final wire output and documents that response-copy factories retain only
  existing `byte[]` bodies, without serializing other logical body values.

- Publish completed startup-action state before its termination proof, preventing
  a concurrent shutdown from reporting an incomplete result for finished work.
- Complete queued MCP deadline cleanup outside terminal-election locks, avoiding
  a lock-order cycle with disconnect and legacy cancellation. During shutdown,
  finish canceled queued requests without overflowing the cancellation executor.
- Avoid interrupting all idle stream-termination observation workers after every
  completion; surplus workers still retire through their existing idle timeout.
- Bypass the JDK's shared JAR URL cache when reading generated HTTP/SSE route and
  MCP provider indexes, so same-path replacements use fresh metadata and closed
  index readers do not retain cached archive handles.
- Withhold unsafe CORS origin reflection and explicitly reject preflights whose
  origin or requested header names cannot safely be reflected. Preserve the
  original request data, valid credentialed responses, and outgoing-header checks.
- Escape untrusted header and cookie data in validation diagnostics, including
  terminal controls and Unicode line separators, without relaxing validation.

- Deliver elected forced-shutdown cleanup even when a zero or very short proof
  budget has already frozen the shutdown result. Retain once-only delivery,
  startup compensation, and physical-work accounting.
- Remove allocations from timeout-bucket expiration and retain pending deadlines
  across transient housekeeping allocation failures. Retry the affected tick;
  an unexpectedly terminated scheduler rejects new deadlines instead of silently
  accepting work it cannot deliver.
- Preserve MCP subscription catalog-policy capacity and deadline outcomes,
  including queued versus active timeouts, instead of reporting them as generic
  internal errors. Retain the original cause for genuine policy failures.
- Reject duplicate custom value-converter registrations after primitive/wrapper
  normalization, rather than choosing a winner from set iteration order. A
  single custom converter still overrides its built-in counterpart.
- Isolate MCP handler interrupt delivery from timeout responses and the shared
  deadline timer. Retain the exact handler and its capacity until interrupt
  delivery finishes, preventing late interrupts from reaching a reused worker.
- Classify HTTP/SSE shutdown using framework-owned termination evidence rather
  than calling custom executor status methods on the shutdown coordinator.
  Unproven termination remains incomplete and physically retained.
- Preserve application execution context through HTTP/SSE server decorators so
  pending callback self-waits fail immediately, while child shutdown proofs
  remain independent.
- Report HTTP requests refused by shutdown admission to rejection observers and
  metrics exactly once, retaining the 503 response and connection-close policy.
- Isolate MCP publisher-registration interrupt delivery from lifecycle phase
  delivery. Pending interruption remains tracked through physical completion,
  allowing simulator shutdown to report incomplete cleanup within its budgets.
- Select a finite failsafe response before final request callbacks when error
  recovery fails to produce a response, preserving once-only delivery and
  request metrics even when application error handling is broken.
- Honor explicitly registered value converters before same-type conversion
  shortcuts, including custom String conversion, and normalize primitive and
  wrapper registration keys consistently with lookup.
- Preserve bounded HTTP close protection when graceful shutdown begins during
  the final response write, before the queued connection-drain task runs.
  Already buffered or queued input follows the same terminal discard policy;
  fully consumed requests without surplus input still close promptly.
- Check for input already queued on the socket before otherwise closing a
  completed HTTP request. A single bounded nonblocking read detects pipelined
  input that arrived while the handler ran; any byte read counts toward the
  existing terminal discard limit and activates bounded lingering.
- Publish default classpath resolver context-loader capture failures to waiting
  callers instead of leaving the shared resolver stuck loading. Preserve failure
  memoization and recursive-access detection.
- Serialize pending `100 Continue` responses with final request-timeout responses
  under socket backpressure, retaining write readiness until the final bytes are
  flushed.
- Isolate stream-producer interruption from lifecycle locks so blocking
  interruptible-resource cleanup cannot stall shutdown beyond its budgets.
  In-flight interrupt delivery remains tracked until it returns.
- Clear a finished streaming producer's interrupt status before returning its
  pooled worker, preventing cancelation from interrupting a later stream on
  executors that retain task interrupt status. Inline callers retain their status.
- Preserve completed closing HTTP responses while unread upload bytes remain by
  half-closing output and draining terminal input within time and byte bounds.
  Fully consumed requests with no observed surplus input close promptly; early
  rejections, uncertain framing, and observed trailing input retain bounded
  lingering. Where needed, the one-second lingering-input window consumes the
  graceful shutdown budget and can trigger forced shutdown with short budgets.
  Pending transport deadlines now shorten otherwise longer selector waits.
- Emit startup-only warnings for suspicious unannotated value parameters handled
  by the default parameter and instance providers. Warnings identify likely
  missing request-binding annotations and do not reject configurations.
- Reject Path, File, ByteBuffer, InputStream, and FileChannel objects mistakenly
  supplied to logical Response.body in the default response marshaler, with
  guidance to the finite and streaming response APIs.
- Apply default text-converter space-separator trimming to generated enum
  converters, including empty results for all-space input, while retaining
  case-sensitive names and explicitly registered converter behavior.
- Reject an accepted SSE handshake's invalid Content-Type and align simulated
  SSE request-body admission with the standard server before application handling.
- Stop legacy forwarded-origin fallback after a malformed nearest Forwarded entry
  under the trusted-proxy allowlist. Validate legacy forwarded protocol values as
  URI schemes so they cannot inject a host, path, or query into the effective origin.
- Unwind MCP publisher startup after every JVM callback failure, including checked
  exceptions, fencing failed listeners and releasing partial generations.
- Accept valid HTTP quoted-pairs and empty list/parameter elements during MCP
  media negotiation while preserving malformed-header and unacceptable-media checks.
- Serialize assignable reference arrays in typed MCP output, including arrays of
  List/Map implementations, while retaining recursive element validation.
- Preserve literal multipart boundaries that resemble MIME encoded words, and
  decode HTTP quoted-pairs in Content-Type parameters without changing legacy
  Content-Disposition filename decoding. Reject malformed boundary quoting.
- Decode RFC Forwarded quoted-pairs once and validate the complete selected entry
  before using its origin or client-IP fields. Malformed quoting cannot promote
  retained client fields into trusted proxy metadata; unknown IP hops remain
  trust boundaries, and legacy X-Forwarded quoted-pair interpretation is retained.
- Apply core's form-carrier charset validation in both Servlet adapters. Reject
  ambiguous raw stateful/non-ASCII-compatible form bytes with HTTP 400 while
  preserving fully percent-encoded components and query-first parameter merging.
- Preserve an untouched raw query when changing a copied request's path, including
  escaping, bare flags and interleaved duplicate parameters. Explicit query edits
  still regenerate the raw query from the new decoded values.
- Preserve custom HEAD replacement status, length and encoding without borrowing
  metadata from the discarded GET body. Default and copied projections retain
  GET/HEAD compression parity. The inherited unparsed-request marshaler now
  invokes the implementation's postprocessor once, including forwarding decorators.
- Coordinate HTTP and SSE timeout interrupts with handler retirement so a
  delayed interrupt cannot reach the next request on a pooled worker.
- Release owned response channels after late SSE capacity rejection and accepted
  simulated handshakes, including preparation and initializer failures. Finite
  HTTP channel cleanup carries the lifecycle owner guard; borrowed channels
  remain caller-owned.
- Decode URL-encoded forms from component bytes, supporting fully percent-encoded
  UTF-16 components and mixed literal/escaped text in ASCII-compatible stateless
  charsets. Reject raw ISO-2022 escape/shift and non-ASCII bytes before delimiter
  parsing. Apply the
  128-name CORS preflight bound to normal request parsing before deduplication.
- Reject literal `#` in raw HTTP request targets before routing; percent-encoded
  `%23` and decoded path/query builders continue to support hash characters.
- Ignore generic/covariant type-adaptation bridges during automatic reflective
  route discovery while retaining visibility bridges for public routes inherited
  from non-public bases. Explicit `fromMethods(...)` selection remains unchanged.
- Extend lifecycle self-wait guards to MCP request-state protection, Skills
  policy callbacks and publisher release, plus SSE fallback response callbacks,
  materialization and owned-body cleanup.
- Servlet response `getWriter()` reports a charset without encoder support as
  `UnsupportedEncodingException` without locking the output method. Before
  commitment, a supported encoding override can recover; raw output remains available.
- Finalize fresh interceptor responses with the default marshaler, including
  CORS and HEAD/bodyless handling. Preserve empty cookie occurrences so scalar
  access and binding reject duplicates consistently.
- Reject unpaired UTF-16 surrogates in decoded query names/values, request
  copier updates and RFC 8187 header parameters. Preserve valid supplementary
  Unicode and explicit replacement characters. The outbound query encoder throws
  `IllegalArgumentException`; request parsers retain `IllegalRequestException`.
  Report duplicate charset
  parameters in multipart part metadata as redacted request-body errors.
- Guard lifecycle self-waits inside MCP catalog, access-policy and localization
  callbacks. `McpRequestContext.getStartedAt()` exposes the semantic request's
  wall-clock start when known; finish durations exclude observation delivery
  delay, and custom contexts retain an empty default.
- Refresh HEAD compression planning from fresh interceptor responses after
  post-processing, preserving GET/HEAD encoding negotiation without running a
  codec for HEAD. Preserve executor-availability wake-ups racing rejected MCP
  projection submissions, and guard task-manager/sanitizer lifecycle self-waits.
- Validate SSE return types for repeated annotations and candidates resolved in
  later processing rounds. Reject unpaired UTF-16 route declarations before
  index serialization. Preserve browser FormData's literal backslashes in
  multipart field names and filenames, including trailing backslashes.
- Servlet request readers preserve unsupported charset declarations and report
  decoding errors instead of substituting a default. HTTP-date parsing rejects
  invalid calendar dates and uses locale-independent weekday/month text.
- Preserve accepted SSE framing when an interceptor builds a fresh response,
  and finalize framework-generated admission, timeout and capacity responses.
  Unparsed-response fallback releases retained predecessor channels, including
  when post-processing selects an unsupported stream or borrowed wrapper.
- Validate both HTTP/SSE and MCP routing-index snapshots before publishing
  either, and use actual top-level ownership when replacing incremental routes.
  Legal dollar signs in unrelated top-level class names no longer cause route loss.
- Servlet date headers use the core's stable HTTP formatter, and malformed
  quoted-cookie recovery preserves subsequent cookies. The Toy Store demo
  ignores superseded sign-in responses so pending authentication cannot undo logout.
- Bound HTTP tracestate work and MCP propagation metadata before admission;
  multipart parameter decoding no longer scans charset providers for unknown
  client-selected names. Empty multipart bodies behave consistently in simulation.
- Preserve new HTTP/SSE routes during annotation-processor pruning and avoid
  inspecting transitive record components when deferring HTTP DTO signatures.
  MCP URI validation preserves repeated slashes, and comparison-budget failures
  are distinguished from confirmed template overlap.
- Retry legacy MCP GET admission after reconciliation within the original
  deadline, preserve partially written hints during ordinary lease renewal,
  and fence queued catalog notifications. Simulator completion reports the
  exact server-owned reason.
- Align finite simulator framing and rejected SSE request observation with the
  transport. Expose the effective SSE request for custom transports. Excessive
  ancestor symlink traversal resolves as a missing static file, and unsupported
  index filenames fail during construction.
- Metrics snapshots retain observed entries across concurrent eviction/reset.
  Header value objects hash names without case, HTTP dates use fixed English
  text, and lifecycle callback scopes reuse their empty per-thread depth maps.

- MCP annotation processing shares runtime URI-template validation and rejects
  malformed UTF-16 metadata during compilation.
- Built-in transport, MCP, streaming, and simulator callbacks detect attempts
  to wait for their own lifecycle shutdown. Request shutdown without blocking
  from callbacks and wait from an independent control thread.
- MCP shutdown preserves cancellation callbacks that have been claimed but
  not yet submitted, preventing lost delivery and stranded policy workers.
- Response transformations retain owned predecessor channels through delegating
  and streaming replacements until terminal delivery or abandonment. Built-in
  transports and simulation perform the terminal response close; borrowed
  channels remain open. Post-processing runs once per dispatch, including CORS
  and HEAD, while later requests reusing a response get their own phase.
- MCP finish observation and its trace/failure logs use separately reserved
  worker capacity. Admission, limiting, CORS, start observation and state opening
  use a configurable protocol pool (32 workers/128 queued jobs by default).
  Unexpected admitted execution failures emit one sanitized
  `MCP_REQUEST_PROCESSING_FAILED` log without application attachments.
- Public MCP identifiers and descriptive/error text reject unpaired UTF-16 at
  construction or the setter, before mutating state. Default stderr logging
  avoids stack rendering for routine interruption, socket close/timeout and
  known executor shedding while retaining unexpected/nested diagnostics.
- Release tooling uses the durable Maven archive URL. Javadoc enables reference
  and syntax checks, and API freeze XML preserves generic-parameter order.
- Finite HTTP response write-idle timeouts report `WRITE_FAILED` with a timeout
  cause, so MCP observation does not mistake them for client cancelation.
- Typed MCP task argument constructors can block without pinning Java 21
  virtual-thread carriers; decoded arguments and task origins remain memoized.
- Both Servlet adapters preserve committed `Content-Type` headers when a writer
  is obtained later and retain the response encoding selected at commitment.

- Start newly scheduled timeouts from the current monotonic clock even when the
  scheduler is catching up after a pause. Preserve SSE write-timeout and server
  termination reasons before socket closure wakes the peer-close monitor.
- Decode SSE reconnect `Last-Event-ID` headers as UTF-8, preserving non-ASCII
  event IDs and rejecting malformed encodings before dispatch.
- Match MCP URI templates with variable ports using case-insensitive server
  hosts, including IPv6, while retaining exact user-info and registry-authority
  casing. Honor default-text localization fallback when one legacy catalog
  entry cannot fit after translation.
- Bound valueless query-parameter scans to each pair, reuse the duplicate-slash
  pattern only when needed, and avoid an extra response-body copy in both
  servlet adapters.
- Avoid pinning Java 21 virtual-thread carriers while application MCP
  localization providers or text lookups block.
- Detect closed SSE peers promptly, register rewritten SSE paths, and avoid
  blocking handshake I/O under monitors on Java 21. Abort unfinished legacy MCP
  notification streams when pressure or a grace deadline terminates them.
- Support static-file providers without file keys using metadata snapshots under
  the immutable-root contract; propagate transient filesystem failures rather
  than treating them as absent assets. Clamp future Last-Modified timestamps.
- Keep concurrent LRU maintenance bounded and preserve eviction tracking across
  concurrent clear/put operations. Correct CORS preflight dispatch, HEAD method
  discovery, and simulator HEAD/bodyless response projection.

- Preserve binary multipart uploads without eager text decoding; skip empty
  converter results in list bindings and reject required lists with no values.
- Replace aggressive whitespace regex trimming with a linear scan and coalesce
  tiny HTTP chunk payloads to bound retained fragment overhead.
- Pair lifecycle start/finish callbacks and record HTTP metrics when request
  wrapping fails before dispatch.
- Preserve HTTP annotation method/path pairs during runtime discovery; reject
  malformed packaged route indexes with their URL and line number.
- Allow named subclasses of common public base classes without a jsr305
  classpath dependency, and emit ASCII generated MCP source for legacy encodings.



- Established SSE writes now arbitrate completion against their timeout callback,
  so a stale callback cannot close a healthy connection after a successful write.
  SSE request methods are case-sensitive, matching ordinary HTTP handling.
- Empty conversion results cannot inject null into required scalar query, form,
  header, or cookie bindings. Optional primitive request bodies use their Java
  default when marshaling returns no value; malformed bodies still fail with 400.
- Both servlet adapters safely snapshot concurrently changed default character
  encodings. OpenTelemetry HTTP/SSE metrics accept large custom durations without
  overflowing nanosecond conversion or dropping the measurement.
- Conditional entity-tag lists, `Accept-Encoding` parameters, and CORS fields
  accept HTTP space/tab whitespace consistently. Malformed multipart extended
  parameters now fail with a redacted bad-request error instead of silently
  corrupting their decoded values.
- Automatic response compression preserves application-supplied content and
  representation digests by retaining identity bytes, or returning `406` when
  the client excludes identity encoding.
- SSE capacity-response preparation failures now write the failsafe response
  and retain their original cause. Finite SSE handshake responses reject
  informational final statuses and release owned channels for suppressed bodies
  and serialization failures.
- Buffered file delivery safely retries zero-byte seekable-channel reads without
  sending unfilled or stale buffer contents.
- Lifecycle policies reject combined shutdown budgets that exceed the signed
  nanosecond clock horizon instead of allowing a later phase to expire early.
- Both servlet adapters recognize URL session identifiers after bare or empty
  matrix parameters, preserve quoted media-type parameters when managing
  character encodings, and match `PrintWriter` formatting of null varargs.
- OpenTelemetry ends spans and releases request state even when a custom stream
  termination duration overflows its timestamp calculation.
- Positive sub-millisecond HTTP selector timeouts now wake the transport instead
  of becoming an indefinite wait. Large accepted HTTP read/write timeout values
  saturate safely. Transport, startup, shutdown, and cleanup deadlines survive
  monotonic clock wraparound without losing or extending their time budgets.
- HTTP response header sorting preserves occurrence order across differently
  cased names, including raw and structured `Set-Cookie` values. Both servlet
  adapters also preserve mixed cookie API call order and honor `setHeader`
  replacement of earlier cookies; Jakarta extension attributes remain intact.
- Multipart `Content-Disposition` parameter names are case-insensitive while
  field-name and filename values retain their original case.
- Empty `If-Match` lists fail their precondition, and empty `If-None-Match`
  lists retain precedence over date validators. Entity-tag lists ignore a
  bounded number of empty elements while preserving quoted commas.
- OpenTelemetry shutdown still ends an SSE span if recording its terminal
  attribute fails.
- A late SSE handshake response that loses to timeout now reports a failed
  write instead of a successful write. Request completion retains the failed
  attempted response; the SSE handshake timeout callback remains authoritative,
  including while a custom timeout response is still being prepared.
- HTTP and SSE responses discarded after timeout release owned file channels
  without opening lazy body sources or closing borrowed channels. HTTP response
  ownership distinguishes timeout winners from duplicate handler offers.
- Both servlet adapters validate array ranges even for zero-length output
  writes, preserving the standard `OutputStream` contract.

- MCP semantic metric delivery preserves enqueue order for retained records from
  the same request across submission, execution, timeout, and cancellation.
  Deferred acceptance can no longer be overtaken by that request's protocol
  error or rejection. Independent requests still progress, and the existing
  4,096-record queue bound and overflow behavior are unchanged.
- Internal MCP dispatch, deferred operation validation, and transport response
  replacement use sealed outcomes with exhaustive switches and named factories.
  Public handler exceptions and callback signatures retain their contracts;
  admission precedence, error privacy, and response ownership remain enforced.
- Response-write failure observers and metrics receive the actual write failure
  when writing a fallback response fails, and observe the effective replacement
  response when an HTTP/1.0 streaming rejection cannot be written.
- Transport replacement feedback stays bound to its request when decorators
  forward handlers or callbacks to another thread and wait for completion.
  Nested admission-rejected requests keep their response and failure feedback
  separate from the outer request, including HTTP and SSE dispatch.

- Response replacements remain visible to lifecycle observers and metrics when
  a transport decorator hands work to another thread without joining it.
  Bodyless marshaler-hook responses now omit content and normalize framing in
  shared processing, keeping Simulator results consistent with the wire and
  releasing owned channels. Deferred socket failures remain correctly classified
  after more than eight retries without unbounded retention.
- Imported cookies tolerate attribute whitespace and malformed `Max-Age`
  without losing valid expiry metadata. Later servlet session sets/removals
  supersede a slow pending binding, preventing stale publication.
- Rejected response statuses now release owned file channels, including invalid
  bodyless resource responses and invalid final statuses from marshaler hooks or
  interceptors. Borrowed channels stay open, and cleanup failures preserve the
  original validation error. Internal file-response factories validate ranges
  before opening files.
- The standard HTTP listener now enables `TCP_NODELAY` on accepted connections,
  avoiding Linux delayed-ACK stalls for small keep-alive HTTP and MCP responses.
  Failure to apply this optional tuning leaves normal socket I/O handling intact.
  HTTP streaming chunks and MCP SSE chunks use gathering writes to reduce
  framing packet overhead while retaining partial-write accounting.
- Peer disconnects during MCP output retain their original causes without
  becoming application write errors. Custom file channels that defer or retry
  a failed socket write retain the first typed failure for the same
  classification. File metadata failures remain source errors even when a
  provider wraps a prior socket exception. OTel stream errors without a cause
  now receive a bounded `error.type`; routine client disconnects remain non-errors.
- Protocol numbers no longer depend on the JVM's default formatting locale:
  file Content-Range values, default weak ETags, cookie Max-Age, SSE error
  status/length fields, and servlet request/redirect ports use ASCII decimal
  digits. Arabic/Persian formatting locales previously caused response
  validation failures or malformed wire output. Application-selected display
  formatting is unchanged.
- EntityTag factories now reject characters above `0xFF`, including surrogate
  code units, and parsing returns empty for those invalid values. Legal
  `0x80–0xFF` obs-text remains accepted; ETags are not restricted to ASCII.

### Security Hardening

- Static-file responses validate observed root/file identity, size, and
  modification-time changes before resolver callbacks, after callbacks, and
  before delivery. Both symlink policies require the explicit immutable-root
  contract above; public APIs do not secure attacker-writable trees against
  every replacement race. Helpers no longer retain directory descriptors.
- Completed HTTP requests now release oversized parser input buffers before
  the connection returns to keep-alive idle. Previously, a large request could
  leave a request-sized allocation retained by each idle connection, allowing
  repeated large requests across connections to exhaust heap memory.
- Fixed a configured request-header and trailer size-limit bypass when a
  pipelined input buffer was compacted after a section began. Section sizes
  could be undercounted by the discarded buffer prefix, allowing requests to
  exceed their configured limits and weakening resource-exhaustion defenses.
  Accounting now stays request-relative across compaction, and rejected-input
  capture remains confined to the offending request.
- Content-Length now requires ASCII digits before numeric conversion, rejecting
  signed forms such as `+5` and `-0` as malformed requests. Numeric overflow
  continues to follow the malformed-request response path. These changes
  harden HTTP framing; no request-smuggling exploit chain is claimed.

### Known Limitations

- **JSON benchmark regression:** the reviewed single-thread JDK 21 run of
  a 274-byte JSON-RPC request measured parsing throughput 23.4% lower and writing
  throughput 7.3% lower than Soklet 3.5.1. These fixed-payload results do not
  measure end-to-end server performance. Strict UTF-8 handling and JSON resource
  bounds are retained.
- Persisted output schemas are compiled eagerly during task lookup, including
  subscription authorization. This introduces bounded additional CPU work.

## 3.5.1 (2026-07-13)

### Fixes

- Fixed an MCP shutdown race that could leave an established SSE stream registered when its connection processor could not be started.

## 3.5.0 (2026-07-13)

### Features

- Standard HTTP requests can now opt into transparent gzip request-body decompression with `HttpServer.Builder.requestDecompressionPolicy(...)` per RFC 9110 §8.4. When enabled, single-coding `Content-Encoding: gzip`/`x-gzip` bodies are decompressed before request handling (with `Content-Encoding`/`Transfer-Encoding` removed and `Content-Length` updated so handlers observe a self-consistent request); unsupported codings — including multi-coding chains — are rejected with `415 Unsupported Media Type` (RFC 9110 §15.5.16), undecodable bodies with `400 Bad Request`, and decompression-bomb protection rejects bodies exceeding a configurable absolute size (default: the server's `maximumRequestSizeInBytes`) or compression ratio (default `100:1`) with `413 Content Too Large` through the usual content-too-large marshaling path. `Request.getEncodedBodySizeInBytes()` retains the pre-decompression payload size for wire-oriented telemetry while `Request.getBody()` exposes the handler-visible bytes. Unsupported/undecodable decompression failures surface to `LifecycleObserver` consumers as the new `RequestReadFailureReason.REQUEST_BODY_DECOMPRESSION_FAILED`. Decompression remains disabled by default; the SSE and MCP servers are unaffected.
- Added `Request.getMediaRanges()` for parsed `Accept` header content negotiation input. Returns an ordered list of the new `MediaRange` type (type/subtype, `q` weight, media-type parameters) sorted by weight then specificity per RFC 9110 §12.5.1, with lenient handling of malformed media ranges. Per RFC 9110, the `q` weight is recognized at any parameter position and all non-`q` parameters are retained as media-type parameters (the obsolete RFC 7231 `accept-ext` grammar is not implemented). `MediaRange.fromHeaderRepresentation(...)` and `Utilities.extractMediaRangesFromAcceptHeaderValue(...)` are available for standalone parsing.

### Fixes

- Responses to `HEAD` requests that bypass normal HEAD marshaling, including canned failsafe and exceptional error paths, no longer include response content. Per RFC 9110 §9.3.2 the hypothetical `Content-Length` is preserved while the body bytes are omitted, so keep-alive clients can no longer desync by reading error content as the start of the next response.
- MCP `Accept` header evaluation now uses the shared quote-aware media range parser, so quoted commas or semicolons inside parameter values can no longer manufacture spurious acceptable media ranges (for example, overriding an explicit `q=0`). Specificity-first matching behavior is unchanged.
- Hardened multipart header parsing so malformed RFC 2047 Base64 encoded-word values are treated as literal text instead of escaping as unexpected runtime exceptions.
- Accept-loop retry backoff sleeps (up to 1 second during a sustained accept failure such as file-descriptor exhaustion) now observe `stop()` within ~50ms across standard HTTP, SSE, and MCP servers, instead of delaying shutdown by up to the full backoff delay.
- Standard HTTP connection-setup failures (e.g. a connection listener that throws on every accepted connection) now use the same escalating retry backoff and coalesced logging as accept-loop I/O failures, instead of a fixed 50ms delay with per-iteration logging. SSE runtime failures escaping the accept iteration itself now do the same; SSE per-connection setup failures continue to be handled per-connection (logged, recorded, and the connection closed) without delaying the accept loop. The escalating backoff schedule is now shared across all three servers.

### Documentation

- `McpSessionStore.Builder.idleTimeout(...)` now documents that disabling idle expiry with a finite concurrent-session limit requires explicit session lifecycle cleanup to avoid exhausting session slots.
- `RequestInterceptor.interceptRequest(...)` now documents its synchronous, same-thread contract explicitly.

### Tooling

- Added startup/memory benchmarking support for local measurement and future managed-runner release baselines. This release does not publish public benchmark numbers.

## 3.4.0

### Breaking Changes

- MCP session creation is now owned by `McpSessionStore`. Custom stores must implement `create(Request, Class<? extends McpEndpoint>)`, generate valid `MCP-Session-Id` values themselves, and make admission decisions atomically with persistence. `McpServer.Builder.sessionIdGenerator(...)`, `McpServer.Builder.concurrentSessionLimit(...)`, and the old `McpSessionStore.fromInMemory(Duration)` shortcut were removed; use `McpSessionStore.builder()` for the default in-memory store.

### Features

- Added `ConditionalRequests` for dynamic-resource HTTP conditionals. Applications can now evaluate `If-Match`, `If-None-Match`, `If-Modified-Since`, and `If-Unmodified-Since` against application-supplied `EntityTag` and `Last-Modified` validators, use `validatorHeaders(...)` for successful responses, and return bodyless `304 Not Modified` or `412 Precondition Failed` responses when preconditions short-circuit.
- Added `EffectiveClientIpResolver` for deriving a trusted client IP from the raw socket peer plus trusted `Forwarded: for=` or `X-Forwarded-For` headers. It reuses `EffectiveOriginResolver.TrustPolicy`, supports trusted proxy predicates or IP allowlists, prefers standardized `Forwarded` values, accepts only IP literals, and falls back to the socket peer when forwarded headers are untrusted or unavailable.
- MCP now recognizes `notifications/cancelled` as a framework-managed JSON-RPC notification. Soklet validates the session, exposes `McpOperationType.NOTIFICATIONS_CANCELED` to MCP admission/interceptor/lifecycle/metrics hooks, accepts the notification without a response body, and signals matching in-flight handlers through `McpCancelationToken`.
- Standard HTTP responses can now opt into dynamic gzip compression for eligible finalized in-memory byte-array and `ByteBuffer` responses with `HttpServer.Builder.responseGzipPolicy(...)`. Compression is negotiated with `Accept-Encoding`, updates `Vary: Accept-Encoding`, skips already-encoded, range, streaming, and file responses, and includes `ResponseGzipPolicy.fromDefaultsWithMinimumBodySizeInBytes(...)` for common text-like response media types.
- Standard HTTP now supports `Expect: 100-continue` for fixed-length and chunked request bodies by sending an interim `100 Continue` response before reading the body. Unsupported expectations now return `417 Expectation Failed` instead of being treated as malformed requests.
- `MarshaledResponse.withFile(...).contentEncoding(...)` now provides a dedicated way to set `Content-Encoding` for already-compressed file responses while preserving file-response validators and range behavior.

### Behavior Changes

- The default in-memory MCP session store now has `McpSessionStore.builder()` options for idle timeout, session ID generation, and a default `8_192` active-session cap. Reaching that cap rejects new `initialize` requests with HTTP 503 before endpoint initialization runs.
- SSE and MCP event streams now default to a 30 second write timeout so stalled stream readers are disconnected by default. Set `SseServer.Builder.writeTimeout(Duration.ZERO)` or `McpServer.Builder.writeTimeout(Duration.ZERO)` to disable stream write timeouts.
- Standard HTTP, SSE handshakes, and MCP transport requests now enforce a separate 64 KB `maximumHeadersSizeInBytes` default in addition to header-count, request-target, and total request-size limits. Use `HttpServer.Builder.maximumHeadersSizeInBytes(...)`, `SseServer.Builder.maximumHeadersSizeInBytes(...)`, or `McpServer.Builder.maximumHeadersSizeInBytes(...)` to tune it.
- `ShutdownTrigger.ENTER_KEY` now treats stdin EOF as unsupported instead of stopping servers unexpectedly. IDE consoles such as IntelliJ are supported even when `System.console()` is unavailable.

### Packaging

- Added `Automatic-Module-Name: com.soklet` to the core JAR manifest for stable JPMS module naming.

### Fixes

- Standard HTTP shutdown now stops accepting new connections, closes idle keep-alives, and lets already-dispatched handlers flush their responses before force-closing remaining connections at `shutdownTimeout`. Responses produced during drain include `Connection: close`.
- HTTP and SSE accept-loop failures are now contained and surfaced instead of silently leaving dead or partially started servers behind.
- SSE startup bind failures now participate in normal start failure rollback semantics.
- `DefaultMetricsCollector` no longer leaks in-flight request state when a `RequestInterceptor` substitutes the `Request`.
- MCP GET stream rejection paths no longer leak active stream or session-pinning state.
- MCP internal session messages now route to the newest live GET stream by stream registration time, so out-of-order stream header completion cannot make an older stream receive new session messages.
- MCP tool progress notifications now publish immediately to the session's active same-node GET stream when one exists, instead of always buffering progress until the tool call completes. The existing progress-upgraded POST event-stream response remains the fallback when no live GET stream is available.
- Timeout scheduler callbacks are now isolated so one failing timeout task cannot terminate the scheduler worker and silently disable later timeouts.
- HTTP request-handler and SSE handshake timeout tasks no longer retain stale handler-thread references after the handler task returns, preventing late timeouts from interrupting unrelated work on a reused executor thread.
- Standard HTTP responses no longer synthesize `Content-Length: 0` for `1xx`, `204`, `304`, or empty `HEAD` responses where no length was explicitly set.
- SSE shutdown now gives established streams the configured `shutdownTimeout` window to flush already-queued events before force-closing stragglers, and SSE listen sockets now enable address reuse before bind.

## 3.3.0 (2026-06-10)

### Behavior Changes

- Standard HTTP non-streaming responses now have a 60 second write-idle timeout by default. This protects fixed-length and file responses from stalled readers after request handling completes. Set `HttpServer.Builder.responseWriteIdleTimeout(Duration.ZERO)` to restore the previous no-timeout behavior.
- Standard HTTP now defaults to a maximum of 8192 concurrent connections, and MCP live GET streams now default to the same 8192 concurrent-connection cap as SSE. Reaching the limit rejects new connections gracefully (logged, and counted via `MetricsCollector` connection-rejection metrics). Standard HTTP's builder method was renamed from `maximumConnections(...)` to `concurrentConnectionLimit(...)` to match SSE and MCP. Set `concurrentConnectionLimit(0)` on the `HttpServer`, `SseServer`, or `McpServer` builder to disable the cap entirely; `SseServer` previously rejected `0`.
- On virtual-thread runtimes, MCP live GET streams are now processed with one virtual-thread task per established stream so long-lived streams are not limited by MCP request-handler concurrency. On runtimes without virtual threads, MCP live stream processing continues to use the bounded fallback executor, so large live-stream deployments should run on JDK 21+ or provide their own external connection cap. If `McpServer.Builder.concurrentConnectionLimit(0)` is used on a virtual-thread runtime, Soklet no longer has an internal stream-count backstop; use it only when a proxy, load balancer, or OS-level limit provides one.
- Idle MCP sessions reclaimed by the opportunistic expiry sweep now emit MCP session-termination lifecycle callbacks and metrics with reason `IDLE_TIMEOUT` instead of being removed silently.
- MCP transport requests with an `Origin` header are now rejected with HTTP 403 unless the configured `McpCorsAuthorizer` authorizes that origin. This turns the MCP CORS policy into an explicit Origin-validation gate for DNS-rebinding defense.
- MCP JSON-RPC messages with unknown id-less methods are treated as notifications: after normal MCP session/protocol validation, admission, interception, lifecycle, and metrics handling, Soklet returns `202 Accepted` without a JSON-RPC error body. Admission and interceptor contexts see `McpOperationType.UNKNOWN` for these messages. Unknown methods with an `id` still receive `-32601 Method not found`; an explicit JSON-RPC `"id": null` is treated as a request id, not as an absent-id notification.
- Trusted `Forwarded host=` and `X-Forwarded-Host` values used for effective-origin resolution now use the same strict host grammar as the `Host` header; invalid forwarded host values are ignored.
- Chunked request parsing is stricter: chunk data must be followed immediately by `CRLF`, chunk-size tokens may not include a leading sign, and chunk trailers must use valid HTTP header-field syntax.
- Hardened MCP JSON parsing with nesting-depth, number-token length, and exponent-magnitude limits.
- Hardened MCP JSON round-tripping: unpaired surrogate code units are rejected instead of being replaced during UTF-8 encoding, duplicate object keys and leading BOMs are rejected, U+2028/U+2029 are escaped on output, numbers serialize in compact canonical form, and the parser rejects any number whose canonical serialized form would exceed the configured number-length or exponent-magnitude caps. As a result parse and serialize stay self-consistent - anything Soklet parses, it can serialize and parse again.
- `SseServer` now requires virtual threads only to **start**, not to construct. An SSE-configured `SokletConfig` can now be built and exercised with the off-network simulator on JDK 17-20; starting a *live* SSE server still requires JDK 21+. Previously, merely constructing an `SseServer` threw on a non-virtual-thread runtime.

### Observability

- Standard HTTP, SSE, and MCP transport failures such as response write-idle timeouts, write timeouts, event-loop task failures, selection-key failures, accept-loop failures, socket write errors, and socket read errors with request data in flight now emit `LogEventType.SERVER_TRANSPORT_FAILURE` and increment `MetricsCollector` transport-failure counters.
- Zero-progress HTTP, SSE, and MCP request-read timeouts, such as idle keep-alive reaps and browser/LB preconnects that never send bytes, close quietly instead of emitting `SERVER_TRANSPORT_FAILURE` or incrementing transport-failure counters.
- Standard HTTP remote socket resets with no request data in flight, such as browser/static-asset keep-alive churn, close quietly instead of emitting `SERVER_TRANSPORT_FAILURE` or incrementing transport-failure counters. Resets after partial request bytes are still recorded as read failures.
- MCP live-stream writes interrupted by intentional session termination no longer emit false `SERVER_TRANSPORT_FAILURE` events or transport-failure metric increments.

### Fixes

- Fixed `HttpDate.toHeaderValue(Instant)` so it rejects instants outside the four-digit IMF-fixdate year range instead of rendering invalid header values or leaking formatter exceptions.
- Hardened the low-level HTTP event loop so unchecked task failures are contained to the affected connection instead of terminating the event loop thread.
- Fixed multipart parsing for unnamed parts and made multipart header decoding explicitly UTF-8.
- Closed accepted SSE socket channels on pre-submit setup failures.
- Hardened the low-level HTTP worker loop so unchecked loop-skeleton failures stop the server instead of leaving a dead worker loop that can attract new connections.
