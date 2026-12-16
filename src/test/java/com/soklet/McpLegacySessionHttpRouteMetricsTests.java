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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class McpLegacySessionHttpRouteMetricsTests {
	private static final List<McpProtocolVersion> LEGACY = List.of(
			McpProtocolVersion.V2025_06_18, McpProtocolVersion.V2025_11_25);
	private static final String SECRET = "request-value-must-not-be-a-route";

	@BeforeEach
	void beginRequestBudget() { McpLegacySessionTransportPublicRuntimeTests.RawClient.beginRequestBudget(); }

	@AfterEach
	void endRequestBudget() { McpLegacySessionTransportPublicRuntimeTests.RawClient.endRequestBudget(); }

	@Test
	void finishingOnTheDispatcherDoesNotRetainRequestsOnTheProtocolWorker() throws Exception {
		DefaultMetricsCollector collector = DefaultMetricsCollector.defaultInstance();
		// Inspect the starting worker directly. Both indexes and the gauge can be empty
		// while its thread-local still retains the request, even after a full GC.
		var field = DefaultMetricsCollector.class.getDeclaredField("requestStateByThread");
		field.setAccessible(true);
		ThreadLocal<?> local = (ThreadLocal<?>) field.get(collector);
		try (var dispatcher = Executors.newSingleThreadExecutor()) {
			for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.DELETE)) {
				Request request = Request.fromPath(method, "/mcp");
				collector.didStartMcpHttpRequestHandling(request, "/mcp");
				dispatcher.submit(() -> collector.didFinishRequestHandling(ServerType.HTTP, request, null,
						MarshaledResponse.fromStatusCode(200), Duration.ZERO, List.of())).get(5, TimeUnit.SECONDS);
				assertEquals(0, collector.getActiveRequests());
				assertEquals(0, collector.getRequestsInFlightByIdentityCount());
				assertEquals(0, collector.getRequestsInFlightByIdCount());
				assertCompletedPoint(collector, method, "/mcp", "2xx", 1L);
				assertNull(local.get(), "The protocol worker retained the completed " + method + " request");
			}
		} finally {
			local.remove();
		}
	}

	@Test
	void mcpCallbacksPreserveOrdinaryHttpInterceptorFallbacksOnBothWorkers() throws Exception {
		DefaultMetricsCollector collector = DefaultMetricsCollector.defaultInstance();
		Request first = Request.fromPath(HttpMethod.POST, "/first");
		Request second = Request.fromPath(HttpMethod.POST, "/second");
		Request control = Request.fromPath(HttpMethod.DELETE, "/mcp");
		MarshaledResponse response = MarshaledResponse.fromStatusCode(204);
		collector.didStartRequestHandling(ServerType.HTTP, first, null);
		collector.didStartMcpHttpRequestHandling(control, "/mcp");
		try (var dispatcher = Executors.newSingleThreadExecutor()) {
			dispatcher.submit(() -> {
				collector.didStartRequestHandling(ServerType.HTTP, second, null);
				collector.didFinishRequestHandling(ServerType.HTTP, control, null, response, Duration.ZERO, List.of());
				collector.didFinishRequestHandling(ServerType.HTTP, second.copy().id("changed-second").finish(),
						null, response, Duration.ZERO, List.of());
			}).get(5, TimeUnit.SECONDS);
		}
		collector.didFinishRequestHandling(ServerType.HTTP, first.copy().id("changed-first").finish(),
				null, response, Duration.ZERO, List.of());
		assertEquals(0, collector.getActiveRequests());
		assertCompletedPoint(collector, HttpMethod.DELETE, "/mcp", "2xx", 1L);
		var key = new MetricsCollector.HttpServerRouteStatusKey(HttpMethod.POST,
				MetricsCollector.RouteType.UNMATCHED, null, "2xx");
		assertEquals(2, collector.snapshot().orElseThrow().getHttpRequestDurations().get(key).getCount());
	}

	@Test
	void sameThreadMcpCallbacksDoNotDisplaceAnOrdinaryHttpObservation() {
		DefaultMetricsCollector collector = DefaultMetricsCollector.defaultInstance();
		Request ordinary = Request.fromPath(HttpMethod.POST, "/ordinary");
		Request control = Request.fromPath(HttpMethod.GET, "/mcp");
		MarshaledResponse response = MarshaledResponse.fromStatusCode(200);
		collector.didStartRequestHandling(ServerType.HTTP, ordinary, null);
		collector.didStartMcpHttpRequestHandling(control, "/mcp");
		collector.didStartMcpHttpRequestHandling(control, "/mcp");
		assertEquals(2, collector.getActiveRequests());
		collector.didFinishRequestHandling(ServerType.HTTP, control, null, response, Duration.ZERO, List.of());
		collector.didFinishRequestHandling(ServerType.HTTP, ordinary.copy().id("changed").finish(),
				null, response, Duration.ZERO, List.of());
		assertEquals(0, collector.getActiveRequests());
		assertCompletedPoint(collector, HttpMethod.GET, "/mcp", "2xx", 1L);
	}

	@Test
	@Timeout(90)
	void acceptedGetAndDeleteUseTheSelectedEndpointAndReleaseTheActiveGauge() throws Exception {
		for (McpProtocolVersion version : LEGACY) {
			MetricsCollector collector = MetricsCollector.defaultInstance();
			var fixture = new McpLegacySessionTransportPublicRuntimeTests.Fixture(true, builder -> {}, null, collector);
			Soklet.run(fixture.config, () -> {
				String id = fixture.initialize("/mcp", version);
				assertTrue(collector.snapshot().orElseThrow().getHttpRequestDurations().isEmpty(), "POST uses semantic MCP metrics");
				try (var get = fixture.openControl("GET", "/mcp?credential=" + SECRET, version, id, "alice", "", List.of())) {
					var head = get.readHead();
					assertEquals(200, head.status());
					assertEquals(1L, collector.snapshot().orElseThrow().getActiveRequests());
					assertRequestBodyPoint(collector, HttpMethod.GET, "/mcp", 1L);
					assertEquals(204, fixture.control("DELETE", "/mcp", version, id, "alice", "", List.of()).status());
					get.readBody(head);
				}
				awaitFinished(fixture, 2);
				assertEquals(0L, collector.snapshot().orElseThrow().getActiveRequests());
				assertCompletedPoint(collector, HttpMethod.GET, "/mcp", "2xx", 1L);
				assertCompletedPoint(collector, HttpMethod.DELETE, "/mcp", "2xx", 1L);
				assertSafeExports(collector, Set.of("/mcp"));
			});
		}
	}

	@Test
	@Timeout(90)
	void idleGetsDoNotConsumeTheTransientObservationBudget() throws Exception {
		MetricsCollector collector = MetricsCollector.defaultInstance();
		List<McpLegacySessionTransportPublicRuntimeTests.RawClient> gets = new ArrayList<>();
		var fixture = new McpLegacySessionTransportPublicRuntimeTests.Fixture(true,
				builder -> builder.requestHandlerConcurrency(1).requestHandlerQueueCapacity(1)
						.maximumSubscriptionDuration(Duration.ofSeconds(30)), null, collector);
		Soklet.run(fixture.config, () -> {
			List<String> ids = new ArrayList<>();
			try {
				for (int index = 0; index < 8; index++) {
					String id = fixture.initialize("/mcp", LEGACY.get(0)); ids.add(id);
					var get = fixture.openControl("GET", "/mcp", LEGACY.get(0), id, "alice", "", List.of());
					gets.add(get);
					assertEquals(200, get.readHead().status());
				}
				assertEquals(8, fixture.httpStarts.get(), "Every idle GET needs a paired observation despite a two-ticket transient budget.");
				assertEquals(8L, collector.snapshot().orElseThrow().getActiveRequests());
				// A DELETE pair holds bounded transient capacity through physical finish. Let each pair
				// finish before the next DELETE so the two-ticket budget never omits one. A single
				// absolute deadline bounds these waits, like the one wait it replaces.
				long finishDeadline = 0L;
				for (int index = 0; index < ids.size(); index++) {
					assertEquals(204, fixture.control("DELETE", "/mcp", LEGACY.get(0), ids.get(index), "alice", "", List.of()).status());
					if (index == 0) finishDeadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
					awaitFinished(fixture, 2 * (index + 1), finishDeadline);
				}
				assertEquals(16, fixture.httpStarts.get());
				assertEquals(0L, collector.snapshot().orElseThrow().getActiveRequests());
			} finally { for (var get : gets) get.close(); }
		});
	}

	@Test
	@Timeout(90)
	void rejectedControlsRetainMatchedRoutesAndSeparateEndpoints() throws Exception {
		for (McpProtocolVersion version : LEGACY) {
			MetricsCollector collector = MetricsCollector.defaultInstance();
			var fixture = new McpLegacySessionTransportPublicRuntimeTests.Fixture(true, builder -> {}, null, collector);
			Soklet.run(fixture.config, () -> {
				String id = fixture.initialize("/mcp", version);
				String otherId = fixture.initialize("/other", version);
				assertEquals(404, fixture.control("GET", "/mcp?credential=" + SECRET, version,
						"unknown-session", "alice", "", List.of()).status());
				assertEquals(400, fixture.control("DELETE", "/mcp", version, id, "alice", "x", List.of()).status());
				assertEquals(405, fixture.control("GET", "/stateless", version, id, "alice", "", List.of()).status());
				assertEquals(204, fixture.control("DELETE", "/other", version, otherId, "alice", "", List.of()).status());
				awaitFinished(fixture, 4);
				assertCompletedPoint(collector, HttpMethod.GET, "/mcp", "4xx", 1L);
				assertCompletedPoint(collector, HttpMethod.DELETE, "/mcp", "4xx", 1L);
				assertCompletedPoint(collector, HttpMethod.GET, "/stateless", "4xx", 1L);
				assertCompletedPoint(collector, HttpMethod.DELETE, "/other", "2xx", 1L);
				assertSafeExports(collector, Set.of("/mcp", "/stateless", "/other"));
			});
		}
	}

	@Test
	void ordinaryUnmatchedHttpRequestsKeepTheirOwnRouteEvenAtTheSamePath() throws Exception {
		MetricsCollector collector = MetricsCollector.defaultInstance();
		var fixture = new McpLegacySessionTransportPublicRuntimeTests.Fixture(true, builder -> {}, null, collector);
		Soklet.run(fixture.config, () -> {
			assertEquals(404, fixture.control("GET", "/mcp", LEGACY.get(0), "unknown", "alice", "", List.of()).status());
			awaitFinished(fixture, 1);
			Request request = Request.withPath(HttpMethod.GET, "/mcp")
					.queryParameters(Map.of("credential", List.of(SECRET))).build();
			MarshaledResponse response = MarshaledResponse.fromStatusCode(404);
			collector.didStartRequestHandling(ServerType.HTTP, request, null);
			collector.didFinishRequestHandling(ServerType.HTTP, request, null, response, Duration.ofMillis(1), List.of());
			assertCompletedPoint(collector, HttpMethod.GET, "/mcp", "4xx", 1L);
			var unmatched = new MetricsCollector.HttpServerRouteStatusKey(HttpMethod.GET,
					MetricsCollector.RouteType.UNMATCHED, null, "4xx");
			assertEquals(1L, collector.snapshot().orElseThrow().getHttpRequestDurations().get(unmatched).getCount());
			assertEquals(2, collector.snapshot().orElseThrow().getHttpRequestDurations().size());
			for (MetricsCollector.MetricsFormat format : MetricsCollector.MetricsFormat.values()) {
				String text = collector.snapshotText(MetricsCollector.SnapshotTextOptions.withMetricsFormat(format).build()).orElseThrow();
				assertTrue(text.contains("route=\"unmatched\""));
				assertFalse(text.contains(SECRET));
			}
		});
	}

	@Test
	void customCollectorsReceiveTheOriginalRequestWithNoInventedResourceMethod() throws Exception {
		List<Request> starts = new CopyOnWriteArrayList<>();
		List<Request> finishes = new CopyOnWriteArrayList<>();
		List<ResourceMethod> unexpectedMethods = new CopyOnWriteArrayList<>();
		List<ServerType> serverTypes = new CopyOnWriteArrayList<>();
		MetricsCollector collector = new MetricsCollector() {
			@Override public void didStartRequestHandling(ServerType serverType, Request request, ResourceMethod resourceMethod) {
				starts.add(request); serverTypes.add(serverType);
				if (resourceMethod != null) unexpectedMethods.add(resourceMethod);
			}
			@Override public void didFinishRequestHandling(ServerType serverType, Request request, ResourceMethod resourceMethod,
					MarshaledResponse response, Duration duration, List<Throwable> throwables) {
				finishes.add(request); serverTypes.add(serverType);
				if (resourceMethod != null) unexpectedMethods.add(resourceMethod);
			}
		};
		var fixture = new McpLegacySessionTransportPublicRuntimeTests.Fixture(true, builder -> {}, null, collector);
		Soklet.run(fixture.config, () -> {
			assertEquals(404, fixture.control("GET", "/mcp?credential=" + SECRET, LEGACY.get(0), "unknown", "alice", "", List.of()).status());
			awaitFinished(fixture, 1);
			assertEquals(1, starts.size()); assertEquals(1, finishes.size());
			assertSame(starts.get(0), finishes.get(0));
			assertEquals(SECRET, starts.get(0).getQueryParameter("credential").orElseThrow());
			assertTrue(unexpectedMethods.isEmpty());
			assertEquals(List.of(ServerType.HTTP, ServerType.HTTP), serverTypes);
			assertEquals(0, fixture.rpcAdmissions.get());
		});
	}

	private static void assertRequestBodyPoint(MetricsCollector collector, HttpMethod method, String route, long count) {
		var key = new MetricsCollector.HttpServerRouteKey(method, MetricsCollector.RouteType.MATCHED,
				ResourcePathDeclaration.fromPath(route));
		var point = collector.snapshot().orElseThrow().getHttpRequestBodyBytes().get(key);
		assertNotNull(point); assertEquals(count, point.getCount());
	}

	private static void assertCompletedPoint(MetricsCollector collector, HttpMethod method, String route, String statusClass, long count) {
		var key = new MetricsCollector.HttpServerRouteStatusKey(method, MetricsCollector.RouteType.MATCHED,
				ResourcePathDeclaration.fromPath(route), statusClass);
		var snapshot = collector.snapshot().orElseThrow();
		for (var points : List.of(snapshot.getHttpRequestDurations(), snapshot.getHttpResponseBodyBytes())) {
			var point = points.get(key);
			assertNotNull(point, method + " " + route + " " + statusClass);
			assertEquals(count, point.getCount());
		}
	}

	private static void assertSafeExports(MetricsCollector collector, Set<String> routes) {
		for (MetricsCollector.MetricsFormat format : MetricsCollector.MetricsFormat.values()) {
			String text = collector.snapshotText(MetricsCollector.SnapshotTextOptions.withMetricsFormat(format).build()).orElseThrow();
			for (String route : routes) assertTrue(text.contains("route=\"" + route + "\""));
			assertFalse(text.contains("route=\"unmatched\""));
			assertFalse(text.contains(SECRET));
			assertFalse(text.contains("unknown-session"));
		}
	}

	private static void awaitFinished(McpLegacySessionTransportPublicRuntimeTests.Fixture fixture, int count) throws InterruptedException {
		awaitFinished(fixture, count, System.nanoTime() + Duration.ofSeconds(3).toNanos());
	}

	private static void awaitFinished(McpLegacySessionTransportPublicRuntimeTests.Fixture fixture, int count, long until) throws InterruptedException {
		while (fixture.httpFinishes.get() < count && System.nanoTime() < until) Thread.sleep(5);
		assertEquals(count, fixture.httpFinishes.get());
	}
}
