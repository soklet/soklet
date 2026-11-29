# Migrating from Soklet 4.0.0 to 4.1.0

The Maven coordinate is `com.soklet:soklet:4.1.0`.

The servlet and OpenTelemetry adapters have independent versions. Use
`com.soklet:soklet-servlet-javax:2.1.0` or `com.soklet:soklet-servlet-jakarta:2.1.0`
for the session store handle, stable binding events, and error-response encoding fixes.
Use `com.soklet:soklet-otel:2.1.0` for application span scopes and encoded
finite response sizes from the 4.1 HTTP transport. The 2.0.0 adapters also
work with core 4.1.0.

## Breaking Java API changes

Recompile applications, libraries, and service providers that use these APIs. Old class files refer to the 4.0 JVM method descriptors and can fail at linkage even when the source ignores the return value.

* **Value conversion.** Return a `ValueConversionResult<T>` from `ValueConverter.convert` and `AbstractValueConverter.performConversion`. Translate `Optional.of(value)` to `converted(value)`, deliberate absence to `empty()`, and recognized input errors to `invalid(reason)`. Use a description of the expected format or range that omits submitted values. Remove imports, `throws` declarations, and catches for `ValueConversionException`. Convert expected parser exceptions locally. Unexpected failures and null returns follow the server-error path. Registry lookup still returns an optional converter. The HTTP binder applies the existing required, optional and list rules to explicit empty results.
* **In-memory task workers.** Switch on the result of `completeTask`, `failTask`, `cancelTask`, and `markTaskWorking`. `Applied` carries the updated task, `AlreadyTerminal` carries the winning task, and `NotFound` covers an unknown or expired ID. Remove catch blocks used to detect expiry or a lost race. Audit calls used as statements, since they still compile when their result is ignored. `requestTaskInput` has its own result for accepted or repeated rounds, pending responses, conflicting keys, terminal tasks, and absence. Use `McpTaskOrigin.checkCompletedResult` or `checkInputRequests` before storing worker-generated data.
* **Protection-key removal.** Soklet removed `McpProtectionKeyInUseException`. Remove its imports and catch blocks. Switch on `McpProtectionKeyringManager.removeVerificationKey` and handle `REMOVED`, `ABSENT`, and `IN_USE`. Retry `IN_USE` after outstanding sealing reservations drain.
* **Accepted SSE headers.** The built-in HTTP/1.1 server and simulator now return `Connection: close` on an accepted stream. Update assertions that expect `Connection: keep-alive`. Response postprocessing still runs. After transport decoration, the writer removes `Keep-Alive` and sets `Connection: close` because closing the socket delimits the body. Other `Connection` options besides `close` and `keep-alive` fail the accepted handshake.
* **SSE simulator.** `performSseRequest` can return `SseRequestResult.TerminatedDuringEstablishment` after accepting a handshake when replay overflows or shutdown prevents activation. Update switches and tests to inspect the accepted response and the termination reason. Application cancelation during establishment continues to return a closed `HandshakeAccepted`.
* **MCP handler errors.** Tool, prompt, and resource handlers returning `McpOperationResult` can return `McpProtocolErrorResult.fromError(error)`. Interceptors can forward that exact result or return a method-compatible recovery. Narrowly typed handlers can continue to throw `McpJsonRpcException`. Review exhaustive switches on the operation result family.

## Generic type tokens

`TypeReference<T>` now resolves type arguments through intermediate subclasses. If a type variable is still unbound, construction throws `IllegalStateException`. For example, given `class ListType<T> extends TypeReference<List<T>> {}`, use `new ListType<Long>() {}` to capture `List<Long>`. In a generic method, accept a token from the caller so the concrete type is available at runtime.

## Inherited HTTP and SSE handlers

`ResourceMethodResolver.fromClasses(Set.of(Child.class))` now asks the instance
provider for `Child` when an annotated handler is inherited. In 4.0 the provider
received the declaring superclass or interface. Update custom provider bindings
that selected the implementation via the declaring type. Register one receiver
for each inherited route. Registering multiple classes that expose the same
route now fails during discovery.

`ResourceMethod.getResourceClass()` identifies the receiver. Use
`withResourcePathDeclaration(...)` to create an alias that keeps that receiver.
`getMethod()` returns the method selected for invocation. For parameter names
and annotations, use `getBindingMethod()`, which can return the inherited
declaration behind a compiler-generated visibility bridge. Pass a parameter from
that declaration to `getBindingParameterType(parameter)` for its type on the
registered receiver. For example, a handler declared on `Base<T>` binds a valid
numeric ID to a `Long` when `Routes extends Base<Long>`.
`fromMethods(...)` and generated route indexes continue to use the declaring class.
Built-in registration requires annotated handlers to be public instance methods.

## Raw request targets

A request for `/page?` now returns `Optional.of("")` from `getRawQuery()` and
keeps the trailing `?` in `getRawPathAndQuery()`. A request for `/page` still
returns `Optional.empty()`. Both have an empty decoded query-parameter map.
If you only need to know whether there are parameters, use
`request.getQueryParameters().isEmpty()`.

## Static-file cache revalidation

The default weak ETag now includes the subsecond portion of a file's modification
time. Clients revalidating a 4.0 ETag receive the current representation once and
can then revalidate using its new ETag. If a deployment assigns the same timestamp
to different files of equal size, configure a content-hash or manifest-based ETag.

## Grouped broadcasts

A 4.0.0 broadcaster given a locale as its handshake context could group events and comments like this.

```java
broadcaster.broadcastEvent(context -> (Locale) context, this::localizedEvent);
broadcaster.broadcastComment(context -> (Locale) context, this::localizedComment);
```

4.1.0 removes both of the above overloads. Migrate grouped calls to `broadcastEventBy` and `broadcastCommentBy`, then recompile. Their selectors receive the connection. The following calls skip connections with a missing or differently typed context.

```java
broadcaster.broadcastEventBy(c -> c.getClientContext(Locale.class), this::localizedEvent);
broadcaster.broadcastCommentBy(c -> c.getClientContext(Locale.class), this::localizedComment);
```

Typed lookup accepts interfaces and superclasses. Use a reference type such as `Long.class` for a boxed context. A primitive class literal such as `long.class` throws `IllegalArgumentException`.

**Review every cast and `instanceof` check on the old selector argument.** A cast such as `(Viewer) c` or a test such as `c instanceof Viewer` can still compile when `Viewer` is an interface or non-final class. The cast then fails for each connection and the type test returns false, on the built-in server and in the simulator alike, so a negated test can send restricted data to everyone. A leftover cast is reported as a broadcast failure for each connection, by default as an `SSE_SERVER_BROADCAST_GENERATION_FAILED` log event, so a test can catch it. A negated type test fails silently. Read the handshake context with `c.getClientContext(Viewer.class)` in selectors and predicates. For example, `c -> c.getClientContext(Viewer.class).filter(Viewer::canRead).isPresent()` selects only recognized viewers with read access.

Adding the typed overload can make `executor.submit(connection::getClientContext)` ambiguous. Use `executor.submit(() -> connection.getClientContext())` to call the original zero-argument method.

If the old null key represented a group that should receive a default payload, give it an explicit key. In particular, `c.getClientContext(Viewer.class).map(Viewer::locale)` skips the connection when `locale()` returns null.

```java
broadcaster.broadcastEventBy(
    c -> Optional.of(c.getClientContext(Locale.class).orElse(Locale.ROOT)),
    this::localizedEvent);
```

Equal keys share a payload. Include every difference that changes what the viewer may receive, including visible records and locale. One-argument broadcasts still send one payload to the entire path. For a single payload shared by selected connections, use `broadcastEvent(predicate, event)` or `broadcastComment(predicate, comment)`.

Custom `SseBroadcaster` implementations must implement both grouped methods. Pass each `SseConnection` to the selector, skip empty keys, and call the payload provider once per distinct selected key. Broadcaster decorators can forward both calls to their delegate. The default predicate overloads use these grouped methods.

## Broadcast metrics

In 4.0.0 a closed connection still registered with the broadcaster could count as both attempted and dropped without a per-connection drop callback. In 4.1.0 the built-in server counts offers to open connection queues for all broadcast forms. `attempted = enqueued + dropped`, and each full queue produces one `QUEUE_FULL` drop for that connection. Skipped connections, failed payload generation, and connections closed before the offer contribute zero. If there are no offers, Soklet omits the broadcast callback. Dashboards can therefore show fewer attempts and drops after upgrading even under the same load. Simulated broadcasts emit no broadcast or per-connection drop metrics.

## Ending connections

Publish the new policy first, then call `terminateConnections` on each server that owns streams. Without termination, a broadcast already generating a payload can still deliver it to a viewer selected under the old policy. Terminating that viewer prevents delivery of any payload not yet admitted to its writer: termination discards queued frames and refuses new admissions. One frame already admitted by the writer can still finish, and transport buffers can hold earlier frames. Accepted connections are visible to a call from `didWriteResponse`. The return value counts only terminations elected by the immediate scan.

Keep the predicate nonblocking and thread-safe. Capture the identifiers or policy snapshot it needs before calling, or consult current in-memory state. For an earlier unresolved request, the server retains the predicate and, if the handshake is accepted, runs it after request handling exits and before initialization. The built-in server has already retired the handshake deadline at that point. A peer disconnect does not interrupt a blocked predicate, and simulator teardown does not interrupt it either.

If opening a page should replace the session's previous viewer, assign ownership when the user opens the new page. A native `EventSource` retries an ended stream. Giving ownership to each new handshake lets two pages repeatedly disconnect each other.

For example, keep an `AtomicReference<UUID>` on the authenticated session. Give the new page its own ID, send it in the stream URL, and keep it across retries. These two application methods show the page-open operation and the stream's admission check on one server.

```java
record PageStream(String sessionId, UUID pageId) {}

UUID claimPage(Session session, SseServer sseServer) {
    UUID pageId = UUID.randomUUID();
    UUID previous = session.streamOwner().getAndSet(pageId);
    if (previous != null) {
        PageStream superseded = new PageStream(session.id(), previous);
        sseServer.terminateConnections(c -> c.getClientContext(PageStream.class)
            .filter(superseded::equals).isPresent());
    }
    return pageId;
}

SseHandshakeResult connect(Session session, UUID pageId) {
    if (pageId == null || !pageId.equals(session.streamOwner().get()))
        return SseHandshakeResult.rejectWithResponse(Response.fromStatusCode(204));
    return SseHandshakeResult.acceptWithClientContext(new PageStream(session.id(), pageId));
}
```

Each transfer closes only the page it replaced. When the old source reconnects, HTTP 204 stops its automatic retries. A final “replaced” event can be discarded with the queue. In a cluster, use a shared atomic ownership store and send the superseded ID to every serving node.

A call from an SSE resource method covers its own handshake and all endpoints on that server. To exempt one handshake, give it a fresh context and compare by reference. To limit a predicate to one endpoint, use a distinct context type or compare resource methods. Decide explicitly whether missing or incompatible contexts belong in a revocation. Custom transports must preserve connection identity across selectors, termination predicates, observers, and metrics collectors, even for connections with equal contexts.

One frame already admitted by the live writer can still finish. An accepted handshake can deliver its HTTP headers and cookies before the stream ends. The lifecycle slot stays occupied until callbacks and other outstanding work finish. At capacity, a reconnect can receive HTTP 503.

A native `EventSource` receiving a 503 enters `CLOSED`. If retrying is appropriate, create a new source after jittered backoff. Its first request omits `Last-Event-ID` because each instance starts with an empty event ID. To resume, save the last event ID your application applied and pass it in a query parameter the endpoint accepts. If replay is unavailable or the viewer's access changed, load a fresh authorized snapshot and resume from its cursor. A fetch-based SSE reader manages its own cursor and retries. [HTML Standard on SSE reconnection](https://html.spec.whatwg.org/multipage/server-sent-events.html#reestablish-the-connection)

## Replay during subscription

Use `SseHandshakeResult.Accepted.builder().replayInitializer(cursor, (after, client) -> ...)` to join the broadcaster before reading durable history. The callback receives the application's starting cursor and queues history through the unicaster. Matching broadcasts arriving during the read follow those replay frames. Both share the connection queue capacity. Overflow closes the stream with `BACKPRESSURE` and `SseReplayOverflowException`. The simulator returns `SseRequestResult.TerminatedDuringEstablishment`. Its `getStreamTermination()` carries the overflow cause.

Persist before publishing, use stable IDs for overlapping history and broadcasts, and resume from the last applied cursor or fetch a fresh snapshot when the backlog exceeds capacity. Save a snapshot's stream position with its state and skip every buffered update covered by that position, even if the client has never seen that update's ID separately. The existing `clientInitializer` continues to join its broadcaster after initialization.

A native `EventSource` advances its reconnect ID on receipt, even while an asynchronous write is pending. Serialize updates and commit each update with its cursor. If a write fails, close the source and skip later queued updates. After outstanding work settles, open a fresh source with the committed cursor in the endpoint's query parameter so the failed update is replayed. [Client recovery example](https://www.soklet.com/docs/server-sent-events#recovering-from-a-failed-client-update)

## Simulator execution

`performSseRequest` waits for an accepted connection's initializer on a dedicated daemon platform thread. In 4.0.0 it ran on the caller. Release locks or monitors the initializer needs before calling. Pass application values explicitly or open a transaction in the initializer. Caller `ThreadLocal` and `ScopedValue` bindings are unavailable. The worker inherits inheritable thread-local values and the context class loader.

When application cancellation wins, the call returns an accepted, already closed connection. Application cancellation itself preserves the caller's interrupt status. Shutdown or queue overflow that prevents activation returns `SseRequestResult.TerminatedDuringEstablishment`. Independent initializer failures still propagate. Simulated HTTP streaming producers still run directly on the caller.

In 4.0.0, simulator teardown could interrupt a blocked establishment callback as soon as shutdown began. In 4.1.0, graceful shutdown gives establishment callbacks time to finish. The default graceful shutdown timeout is 15 seconds. If the simulator reaches forced shutdown, it interrupts an active establishment callback even on a stream that the application already canceled. Every subsequent establishment observer and metrics callback starts interrupted, including default callbacks. When the last callback on the request caller leaves the interrupt pending, the caller sees it after `performSseRequest` exits, even if none of those callbacks blocked.

## Custom transports

Implement `supportsReplayInitialization()` to return true only when the transport honors bounded replay-to-live handoff. If a decorator preserves that guarantee, forward the capability to its delegate. Soklet rejects replay requests before accepting the stream on other transports. Simulators derived via `SimulatorConfig.fromSokletConfig(...)` or `withSokletConfig(...)` honor the configured transport's capability. A standalone SSE simulator supports replay.

The default implementation of `terminateConnections` throws `UnsupportedOperationException`. To support selective termination, custom transports must implement it for accepted connections and for handshakes that entered request handling before the call's cutoff. Track those handshakes starting before dispatch. If a covered request accepts after the scan, evaluate the predicate after request handling exits and before initialization. Retire tracking when a request completes or is abandoned. Handshakes entering after the cutoff use ordinary admission. A server decorator must forward the call.

```java
@Override
public Long terminateConnections(Predicate<? super SseConnection> predicate) {
    return delegate.terminateConnections(predicate);
}
```

See the [4.0 migration guide](MIGRATING_TO_4_0.md) for earlier changes.
