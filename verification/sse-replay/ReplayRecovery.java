/*
 * Copyright 2026 Revetware LLC.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at https://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 */
import com.soklet.CorsAuthorizer;
import com.soklet.HttpServer;
import com.soklet.LifecycleObserver;
import com.soklet.Request;
import com.soklet.ResourceMethodResolver;
import com.soklet.ResourcePath;
import com.soklet.Response;
import com.soklet.ResponseCookie;
import com.soklet.Soklet;
import com.soklet.SokletConfig;
import com.soklet.SseComment;
import com.soklet.SseConnection;
import com.soklet.SseEvent;
import com.soklet.SseHandshakeResult;
import com.soklet.SseReplayOverflowException;
import com.soklet.SseServer;
import com.soklet.StreamTermination;
import com.soklet.StreamTerminationReason;
import com.soklet.annotation.GET;
import com.soklet.annotation.POST;
import com.soklet.annotation.QueryParameter;
import com.soklet.annotation.SseEventSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class ReplayRecovery implements LifecycleObserver {
	private static final HttpServer http = HttpServer.withPort(0).host("127.0.0.1").build();
	private static final SseServer sse = SseServer.withPort(0).host("127.0.0.1").connectionQueueCapacity(2).build();
	private static final String viewer = UUID.randomUUID().toString();
	private static final CompletableFuture<String> browserResult = new CompletableFuture<>();
	private static final AtomicInteger revision = new AtomicInteger(4);
	private static final AtomicInteger overflows = new AtomicInteger();
	private static final AtomicInteger staleHandshakes = new AtomicInteger();
	private static final AtomicInteger resumedHandshakes = new AtomicInteger();
	private static final AtomicInteger resyncAttempts = new AtomicInteger();
	private static final AtomicInteger snapshotAttempts = new AtomicInteger();
	private static final AtomicInteger acknowledgementAttempts = new AtomicInteger();
	private static final AtomicInteger clearedResets = new AtomicInteger();
	private static final AtomicInteger activeReset = new AtomicInteger();
	private static int lastResetId;
	private static boolean loseResync;
	private static boolean unchangedCursor;
	private static String staleCursor;
	private static String page;

	public static void main(String[] args) throws Exception {
		page = Files.readString(Path.of(args[0]));
		switch (args[1]) {
			case "delivered" -> {}
			case "dropped" -> loseResync = true;
			case "unchanged" -> unchangedCursor = true;
			default -> throw new IllegalArgumentException("Unknown resync scenario: " + args[1]);
		}
		staleCursor = unchangedCursor ? "4" : "1";
		Soklet app = Soklet.run(SokletConfig.withHttpServer(http).sseServer(sse)
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(ReplayRecovery.class)))
				.lifecycleObservers(List.of(new ReplayRecovery()))
				.corsAuthorizer(CorsAuthorizer.fromWhitelistAuthorizer(
						origin -> http.getBoundAddress().map(address -> origin.equals("http://127.0.0.1:" + address.getPort())).orElse(false),
						origin -> true))
				.build());
		try {
			System.out.println("OPEN http://127.0.0.1:" + http.getBoundAddress().orElseThrow().getPort() + "/");
			String result = browserResult.get(30, TimeUnit.SECONDS);
			String expected = loseResync ? "PASS after disconnects" : "PASS after resync";
			int expectedOverflows = loseResync ? 2 : 1;
			int recoveries = unchangedCursor ? 2 : 1;
			if (!expected.equals(result) || overflows.get() != expectedOverflows || staleHandshakes.get() != recoveries + 1
					|| resyncAttempts.get() != recoveries || snapshotAttempts.get() != recoveries + 1
					|| acknowledgementAttempts.get() != recoveries + 1 || clearedResets.get() != recoveries
					|| activeReset.get() != 0 || resumedHandshakes.get() != 1)
				throw new AssertionError(result + "; overflows=" + overflows + ", stale=" + staleHandshakes
						+ ", resync=" + resyncAttempts + ", snapshots=" + snapshotAttempts + ", acks=" + acknowledgementAttempts
						+ ", cleared=" + clearedResets + ", active=" + activeReset + ", resumed=" + resumedHandshakes);
		} finally {
			app.requestShutdown();
			app.awaitShutdown();
		}
	}

	@GET("/")
	public Response page() {
		return Response.withStatusCode(200)
				.headers(Map.of("Content-Type", List.of("text/html; charset=UTF-8")))
				.cookies(List.of(ResponseCookie.with("viewer", viewer).httpOnly(true).build()))
				.body(page.replace("SSE_PORT", String.valueOf(sse.getBoundAddress().orElseThrow().getPort()))
						.replace("START_CURSOR", staleCursor)).build();
	}

	@SseEventSource("/events")
	public SseHandshakeResult events(Request request, @QueryParameter(name = "after") String after) {
		if (!authorized(request))
			return SseHandshakeResult.rejectWithResponse(Response.fromStatusCode(403));
		if ("stopped".equals(after))
			return SseHandshakeResult.rejectWithResponse(Response.fromStatusCode(204));
		String start = request.getHeader("Last-Event-ID").orElse(after);
		return SseHandshakeResult.Accepted.builder().clientContext(viewer).replayInitializer(start, (cursor, client) -> {
			if (staleCursor.equals(cursor) && activeReset.get() != 0) {
				staleHandshakes.incrementAndGet();
				resyncAttempts.incrementAndGet();
				if (loseResync) {
					publishNextUpdate();
					publishNextUpdate();
				}
				client.unicastEvent(SseEvent.withEvent("resync").data("snapshot required").build());
			} else if (staleCursor.equals(cursor) && staleHandshakes.compareAndSet(0, 1)) {
				// Two matching live writes occupy both slots before the initializer can queue its snapshot.
				int snapshotCursor = revision.get();
				if (unchangedCursor) {
					var broadcaster = sse.acquireBroadcaster(ResourcePath.fromPath("/events")).orElseThrow();
					broadcaster.broadcastComment(SseComment.fromComment("keepalive"));
					broadcaster.broadcastComment(SseComment.fromComment("keepalive"));
				} else {
					publishNextUpdate();
					publishNextUpdate();
				}
				client.unicastEvent(SseEvent.withEvent("snapshot").id(Integer.toString(snapshotCursor)).data("update-" + snapshotCursor).build());
			} else if (Integer.toString(revision.get()).equals(cursor)) {
				resumedHandshakes.incrementAndGet();
				client.unicastEvent(SseEvent.withEvent("ready").data(cursor).build());
			} else {
				throw new AssertionError("Unexpected client cursor " + cursor);
			}
		}).build();
	}

	@Override
	public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
		if (termination.getReason() == StreamTerminationReason.BACKPRESSURE
				&& termination.getCause().orElse(null) instanceof SseReplayOverflowException
				&& connection.getClientContext(String.class).filter(viewer::equals).isPresent()) {
			requireSnapshot();
			overflows.incrementAndGet();
		}
	}

	private static synchronized void requireSnapshot() {
		activeReset.set(++lastResetId);
	}

	@GET("/snapshot")
	public Response snapshot(Request request, @QueryParameter(name = "after") String after) {
		if (!authorized(request)) return Response.fromStatusCode(403);
		if (snapshotAttempts.incrementAndGet() == 1) return Response.fromStatusCode(503);
		int resetId = staleCursor.equals(after) ? activeReset.get() : 0;
		int cursor = revision.get();
		return Response.withStatusCode(200).headers(Map.of("Content-Type", List.of("application/json")))
				.body("{\"cursor\":" + cursor + ",\"state\":\"update-" + cursor + "\",\"resetId\":" + (resetId == 0 ? "null" : resetId) + "}").build();
	}

	@POST("/acknowledge")
	public Response acknowledge(Request request, @QueryParameter(name = "after") String after, @QueryParameter(name = "resetId") int resetId) {
		if (!authorized(request)) return Response.fromStatusCode(403);
		if (staleCursor.equals(after) && resetId > 0) {
			boolean cleared = activeReset.compareAndSet(resetId, 0);
			if (cleared) clearedResets.incrementAndGet();
			if (acknowledgementAttempts.incrementAndGet() == 1) {
				// The first acknowledgement took effect, but its success response was lost.
				// In the idle stream, a new reset for the same cursor arrives before the retry.
				if (unchangedCursor) requireSnapshot();
				return Response.fromStatusCode(503);
			}
		}
		return Response.fromStatusCode(204);
	}

	@POST("/publish")
	public Response publishNext(Request request) {
		if (!authorized(request)) return Response.fromStatusCode(403);
		publishNextUpdate();
		return Response.fromStatusCode(204);
	}

	@POST("/result")
	public Response result(Request request) {
		if (!authorized(request)) return Response.fromStatusCode(403);
		browserResult.complete(request.getBodyAsString().orElse(""));
		return Response.fromStatusCode(204);
	}

	private static boolean authorized(Request request) {
		return request.getCookie("viewer").filter(viewer::equals).isPresent();
	}

	private static void publishNextUpdate() {
		int id = revision.incrementAndGet();
		sse.acquireBroadcaster(ResourcePath.fromPath("/events")).orElseThrow()
				.broadcastEvent(connection -> connection.getClientContext(String.class).filter(viewer::equals).isPresent(),
						SseEvent.withData("update-" + id).id(Integer.toString(id)).build());
	}
}
