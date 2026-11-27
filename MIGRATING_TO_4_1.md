# Migrating from Soklet 4.0.0 to 4.1

The development coordinate is `com.soklet:soklet:4.1.0-SNAPSHOT`. Recompile applications and custom SSE transports against the same Soklet version. This minor release changes both source and binary compatibility.

## Grouped broadcasts

A 4.0.0 broadcaster given a locale as its handshake context could group events and comments like this.

```java
broadcaster.broadcastEvent(context -> (Locale) context, this::localizedEvent);
broadcaster.broadcastComment(context -> (Locale) context, this::localizedComment);
```

In 4.1 the selector receives the connection. The following calls skip connections with a missing or differently typed context. No frame is queued for those connections.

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

For an old two-function call, javac may report “SseEvent is not a functional interface”, “SseComment is not a functional interface”, “SseConnection cannot be converted to Locale”, or “bad return type in method reference”. A stored `Function` may also fail to convert to a `Predicate`. Use `broadcastEventBy` for grouped events and `broadcastCommentBy` for grouped comments, and adapt the selector as shown above. Calling the removed method from 4.0 bytecode produces `NoSuchMethodError`. Custom broadcasters must implement both new grouped methods. A precompiled implementation missing a new abstract method can throw `AbstractMethodError` when it is called.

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

## Simulator execution

`performSseRequest` waits for an accepted connection's initializer on a dedicated daemon platform thread. In 4.0.0 it ran on the caller. Release locks or monitors the initializer needs before calling. Pass application values explicitly or open a transaction in the initializer. Caller `ThreadLocal` and `ScopedValue` bindings are unavailable. The worker inherits inheritable thread-local values and the context class loader.

When application cancellation wins, the call returns an accepted, already closed connection. Application cancellation itself preserves the caller's interrupt status. Shutdown or queue overflow that prevents activation raises an exception. Simulated HTTP streaming producers still run directly on the caller.

In 4.0.0, simulator teardown could interrupt a blocked establishment callback as soon as shutdown began. In 4.1, graceful shutdown gives establishment callbacks time to finish. The default graceful shutdown timeout is 15 seconds. If the simulator reaches forced shutdown, it interrupts an active establishment callback even on a stream that the application already canceled. Every subsequent establishment observer and metrics callback starts interrupted, including default callbacks. When the last callback on the request caller leaves the interrupt pending, the caller sees it after `performSseRequest` exits, even if none of those callbacks blocked.

## Custom transports

Custom transports must implement termination for accepted connections and for handshakes that entered request handling before the call's cutoff. Track those handshakes starting before dispatch. If a covered request accepts after the scan, evaluate the predicate after request handling exits and before initialization. Retire tracking when a request completes or is abandoned. Handshakes entering after the cutoff use ordinary admission. A server decorator must forward the call.

```java
@Override
public Long terminateConnections(Predicate<? super SseConnection> predicate) {
    return delegate.terminateConnections(predicate);
}
```

See the [4.0 migration guide](MIGRATING_TO_4_0.md) for earlier changes.
