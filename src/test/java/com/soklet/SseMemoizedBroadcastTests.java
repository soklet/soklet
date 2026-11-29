/*
 * Copyright 2022-2026 Revetware LLC.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.soklet;

import com.soklet.annotation.SseEventSource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.soklet.TestSupport.connectWithRetry;
import static com.soklet.TestSupport.findFreePort;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class SseMemoizedBroadcastTests {
	private static final ResourcePath PATH = ResourcePath.fromPath("/memoized");
	// Two clients per group, including a default key for clients with no context.
	private static final String[] GROUPS = {"bad", "bad", null, null, "ok", "ok"};
	private static final String[] AUDIENCE = {"north", "north", "north-south", "north-south", "east", "untyped", null};
	private static final GroupKey DEFAULT_KEY = new GroupKey("no context");

	@Test
	void storedSelectorsAndProvidersCanUseSupertypes() {
		AtomicReference<SseServer> server = new AtomicReference<>();
		SokletSimulator.run(simulatorConfig(server), simulator -> {
			List<String> deliveries = new ArrayList<>();
			var result = assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
					simulator.performSseRequest(Request.withPath(HttpMethod.GET, "/memoized").build()));
			result.registerEventConsumer(event -> deliveries.add("event " + event.getData().orElseThrow()));
			result.registerCommentConsumer(comment -> deliveries.add("comment " + comment.getComment().orElseThrow()));
			SseBroadcaster broadcaster = server.get().acquireBroadcaster(PATH).orElseThrow();
			Function<Object, Optional<Integer>> selector = connection -> Optional.of(42);
			Function<Number, SseEvent> event = key -> SseEvent.withData(key.toString()).build();
			Function<Number, SseComment> comment = key -> SseComment.fromComment(key.toString());
			Predicate<Object> nobody = ignored -> false;
			broadcaster.<Number>broadcastEventBy(selector, event);
			broadcaster.broadcastEvent(nobody, SseEvent.withData("excluded").build());
			broadcaster.broadcastComment(nobody, SseComment.heartbeatInstance());
			broadcaster.<Number>broadcastCommentBy(selector, comment);
			assertEquals(List.of("event 42", "comment 42"), deliveries);
			assertEquals(0L, server.get().terminateConnections(nobody));
		});
	}

	@Test
	void groupingByTypedContextSkipsMissingContextsAndGeneratesEachPayloadOnce() {
		for (boolean comments : List.of(false, true)) {
			AtomicReference<SseServer> server = new AtomicReference<>();
			SokletSimulator.run(simulatorConfig(server), simulator -> {
				List<List<String>> deliveries = connectSimulation(simulator, comments, false);
				SseBroadcaster broadcaster = server.get().acquireBroadcaster(PATH).orElseThrow();
				Map<String, Integer> calls = new HashMap<>();
				broadcast(broadcaster, comments, connection -> connection.getClientContext(String.class), key -> {
					calls.merge(key, 1, Integer::sum);
					return key;
				});
				assertEquals(Map.of("bad", 1, "ok", 1), calls);
				for (int i = 0; i < GROUPS.length; i++)
					assertEquals(GROUPS[i] == null ? List.of() : List.of(GROUPS[i]), deliveries.get(i));
			});
		}
	}

	@Test
	void connectionAndHandshakeSummariesOmitClientValues() {
		Object context = new Object() {
			@Override public String toString() { throw new AssertionError("Rendered the client context"); }
		};
		SseHandshakeResult.Accepted handshake = SseHandshakeResult.Accepted.builder()
				.headers(Map.of("Private-Header", List.of("private-value")))
				.cookies(List.of(ResponseCookie.with("private-cookie", "private-value").build()))
				.clientContext(context).build();
		String summary = handshake.toString();
		assertTrue(summary.contains(context.getClass().getTypeName()));
		assertFalse(summary.contains("private-value"));
		assertFalse(summary.contains("private-cookie"));

		AtomicReference<SseServer> server = new AtomicReference<>();
		SokletSimulator.run(simulatorConfig(server), simulator -> {
			SseRequestResult.HandshakeAccepted result = assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
					simulator.performSseRequest(Request.withPath(HttpMethod.GET, "/memoized")
							.queryParameters(Map.of("group", List.of("private-value"))).build()));
			SseConnection connection = result.getConnectionSnapshot();
			assertSame(connection.getClientContext().orElseThrow(), connection.getClientContext(CharSequence.class).orElseThrow());
			assertThrows(IllegalArgumentException.class, () -> connection.getClientContext(long.class));
			assertThrows(IllegalArgumentException.class, () -> connection.getClientContext(void.class));
			assertTrue(connection.toString().contains("/memoized"));
			assertFalse(connection.toString().contains("private-value"));
		});
	}

	@TestFactory
	Stream<DynamicTest> simulationCachesProviderFailuresAndNullResultsOnlyForOneBroadcast() {
		return cases().map(testCase -> DynamicTest.dynamicTest(testCase.toString(), () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			AtomicReference<SseServer> server = new AtomicReference<>();
			SokletSimulator.run(simulatorConfig(server), simulator -> {
				List<Throwable> failures = new ArrayList<>();
				simulator.onBroadcastError(failures::add);
				List<List<String>> deliveries = connectSimulation(simulator, testCase.comments(), false);
				SseBroadcaster broadcaster = server.get().acquireBroadcaster(PATH).orElseThrow();
				Map<GroupKey, Integer> calls = new HashMap<>();
				RuntimeException failure = new IllegalStateException("controlled provider failure");
				broadcast(broadcaster, testCase.comments(), SseMemoizedBroadcastTests::key, groupKey -> {
					calls.merge(groupKey, 1, Integer::sum);
					if (failedGroup(groupKey)) {
						if (testCase.nullResult()) return null;
						throw failure;
					}
					return "first";
				});
				assertOncePerKey(calls);
				assertEquals(2, failures.size(), "One failure notification per key, even when both keys throw the same instance");
				for (Throwable actual : failures) {
					if (testCase.nullResult()) assertInstanceOf(NullPointerException.class, actual);
					else assertSame(failure, actual);
				}
				assertDeliveries(deliveries, "first", false);
				calls.clear();
				broadcast(broadcaster, testCase.comments(), SseMemoizedBroadcastTests::key, groupKey -> {
					calls.merge(groupKey, 1, Integer::sum);
					return "recovered";
				});
				assertOncePerKey(calls);
				assertDeliveries(deliveries, "recovered", true);
				assertEquals(2, failures.size());
			});
		})));
	}

	@TestFactory
	Stream<DynamicTest> broadcastsCountOnlyOffersToOpenQueues() {
		return Stream.of(false, true).map(comments -> DynamicTest.dynamicTest(comments ? "comments" : "events", () -> {
			LiveFixture fixture = new LiveFixture();
			CountDownLatch writing = new CountDownLatch(1), release = new CountDownLatch(1);
			fixture.audit.beforeWrite = () -> {
				writing.countDown();
				try {
					release.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
				}
			};
			ShutdownResult shutdown = Soklet.run(fixture.config, () -> {
				try {
					fixture.connect(new String[]{"slow", "gone", "keep"});
					SseBroadcaster broadcaster = fixture.server.acquireBroadcaster(PATH).orElseThrow();
					Predicate<SseConnection> slow = c -> c.getClientContext(String.class).filter("slow"::equals).isPresent();
					broadcast(broadcaster, false, slow, "hold writer");
					assertTrue(writing.await(3, TimeUnit.SECONDS));
					for (int i = 0; i < 8; i++) broadcast(broadcaster, false, slow, "fill queue");

					fixture.audit.outcomes.clear();
					broadcast(broadcaster, comments, c -> c.getClientContext(String.class), group -> {
						if (group.equals("gone"))
							assertEquals(1L, fixture.server.terminateConnections(c -> c.getClientContext(String.class).filter("gone"::equals).isPresent()));
						return "payload";
					});
					assertEquals(List.of(new Outcome(comments, 2, 1, 1)), fixture.audit.outcomes);
					assertEquals(List.of(MetricsCollector.SseEventDropReason.QUEUE_FULL), fixture.audit.drops);
					assertEquals(frame(comments, "payload"), readThrough(fixture.sockets.get(2), "\n\n"));

					fixture.audit.outcomes.clear();
					broadcast(broadcaster, comments, c -> c.getClientContext(String.class).filter("keep"::equals), group -> {
						assertEquals(1L, fixture.server.terminateConnections(c -> true));
						return "already closed";
					});
					assertTrue(fixture.audit.outcomes.isEmpty(), "No callback without a queue offer");
					assertEquals(1, fixture.audit.drops.size());
					assertTrue(fixture.generationFailures().isEmpty());
				} finally {
					release.countDown();
					fixture.closeSockets();
				}
			});
			fixture.verifyShutdown(shutdown);
			assertTrue(fixture.audit.logs.stream().noneMatch(log -> log.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR),
					() -> fixture.audit.logs.toString());
		}));
	}

	@TestFactory
	Stream<DynamicTest> liveBroadcastCachesProviderFailuresAndNullResultsAndRecoversOnTheNextCall() {
		return cases().map(testCase -> DynamicTest.dynamicTest(testCase.toString(), () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			LiveFixture fixture = new LiveFixture();
			ShutdownResult result = Soklet.run(fixture.config, () -> {
				try {
					SseBroadcaster broadcaster = fixture.server.acquireBroadcaster(PATH).orElseThrow();
					broadcast(broadcaster, testCase.comments(), connection -> { fail("No key selection without clients"); return Optional.empty(); },
							groupKey -> { fail("No generation without clients"); return null; });
					fixture.connect();
					Map<GroupKey, Integer> calls = new HashMap<>();
					RuntimeException failure = new IllegalStateException("controlled provider failure");
					broadcast(broadcaster, testCase.comments(), SseMemoizedBroadcastTests::key, groupKey -> {
						calls.merge(groupKey, 1, Integer::sum);
						if (failedGroup(groupKey)) {
							if (testCase.nullResult()) return null;
							throw failure;
						}
						return "first";
					});
					assertOncePerKey(calls);
					List<LogEvent> failures = fixture.generationFailures();
					assertEquals(2, failures.size());
					for (LogEvent log : failures) {
						assertTrue(log.getMessage().contains("2 connections"), log.getMessage());
						if (testCase.nullResult()) assertInstanceOf(NullPointerException.class, log.getThrowable().orElseThrow());
						else assertSame(failure, log.getThrowable().orElseThrow());
					}
					assertEquals(List.of(new Outcome(testCase.comments(), 2, 2, 0)), fixture.audit.outcomes);
					for (int i = 4; i < GROUPS.length; i++)
						assertEquals(frame(testCase.comments(), "first"), readThrough(fixture.sockets.get(i), "\n\n"));
					calls.clear();
					broadcast(broadcaster, testCase.comments(), SseMemoizedBroadcastTests::key, groupKey -> {
						calls.merge(groupKey, 1, Integer::sum);
						return "recovered";
					});
					assertOncePerKey(calls);
					for (Socket socket : fixture.sockets)
						assertEquals(frame(testCase.comments(), "recovered"), readThrough(socket, "\n\n"));
					assertEquals(2, fixture.generationFailures().size());
					assertEquals(new Outcome(testCase.comments(), 6, 6, 0), fixture.audit.outcomes.get(1));
					assertEquals(6, broadcaster.getClientCount());
				} finally {
					fixture.closeSockets();
				}
			});
			fixture.verifyShutdown(result);
		})));
	}

	@TestFactory
	Stream<DynamicTest> simulationLogsGenerationAndSelectionFailuresWhenTheHandlerIsAbsentOrFails() {
		return Stream.of(false, true).flatMap(comments -> Stream.of(false, true).map(failingHandler ->
				DynamicTest.dynamicTest((comments ? "comments" : "events") + (failingHandler ? " failing handler" : " default log"), () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
					AtomicReference<SseServer> server = new AtomicReference<>();
					List<LogEvent> logs = new ArrayList<>();
					SimulatorConfig config = SimulatorConfig.builder().sseServer(server::set)
							.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
							.lifecycleObserver(new LifecycleObserver() {
								@Override public void didReceiveLogEvent(LogEvent event) { logs.add(event); }
							}).build();
					SokletSimulator.run(config, simulator -> {
						if (failingHandler) simulator.onBroadcastError(failure -> { throw new IllegalStateException("failed error handler"); });
						List<List<String>> deliveries = connectSimulation(simulator, comments, false);
						RuntimeException failure = new IllegalStateException("controlled provider failure");
						broadcast(server.get().acquireBroadcaster(PATH).orElseThrow(), comments, SseMemoizedBroadcastTests::key,
								groupKey -> { if (failedGroup(groupKey)) throw failure; return "payload"; });
						List<LogEvent> generationFailures = logs.stream()
								.filter(log -> log.getLogEventType() == LogEventType.SSE_SERVER_BROADCAST_GENERATION_FAILED).toList();
						assertEquals(2, generationFailures.size());
						for (LogEvent log : generationFailures) {
							assertTrue(log.getMessage().contains("2 connections"), log.getMessage());
							assertSame(failure, log.getThrowable().orElseThrow());
						}
						assertDeliveries(deliveries, "payload", false);
						logs.clear();
						broadcast(server.get().acquireBroadcaster(PATH).orElseThrow(), comments,
								connection -> failingKey(connection, failure), key -> "after selection");
						assertTrue(logs.stream().allMatch(log -> log.getLogEventType() == LogEventType.SSE_SERVER_BROADCAST_GENERATION_FAILED));
						assertTrue(logs.stream().allMatch(log -> log.getMessage().contains("Failed to select a connection")));
						assertSelectionFailures(logs.stream().map(log -> log.getThrowable().orElseThrow()).toList(), failure);
					});
				}))));
	}

	@TestFactory
	Stream<DynamicTest> simulationConsumerFailuresDoNotInvalidateTheSharedPayload() {
		return Stream.of(false, true).map(comments -> DynamicTest.dynamicTest(comments ? "comments" : "events", () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			AtomicReference<SseServer> server = new AtomicReference<>();
			SokletSimulator.run(simulatorConfig(server), simulator -> {
				List<Throwable> failures = new ArrayList<>();
				simulator.onBroadcastError(failures::add);
				List<List<String>> deliveries = connectSimulation(simulator, comments, true);
				Map<GroupKey, Integer> calls = new HashMap<>();
				broadcast(server.get().acquireBroadcaster(PATH).orElseThrow(), comments, SseMemoizedBroadcastTests::key, groupKey -> {
					calls.merge(groupKey, 1, Integer::sum);
					return "payload";
				});
				assertOncePerKey(calls);
				assertEquals(4, failures.size(), "Consumer failures remain per client");
				assertDeliveries(deliveries, "payload", false);
			});
		})));
	}

	@TestFactory
	Stream<DynamicTest> simulationKeySelectionFailureRemainsPerClient() {
		return Stream.of(false, true).map(comments -> DynamicTest.dynamicTest(comments ? "comments" : "events", () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			AtomicReference<SseServer> server = new AtomicReference<>();
			SokletSimulator.run(simulatorConfig(server), simulator -> {
				List<Throwable> failures = new ArrayList<>();
				simulator.onBroadcastError(failures::add);
				List<List<String>> deliveries = connectSimulation(simulator, comments, false);
				Map<GroupKey, Integer> calls = new HashMap<>();
				RuntimeException failure = new IllegalStateException("controlled key selection failure");
				SseBroadcaster broadcaster = server.get().acquireBroadcaster(PATH).orElseThrow();
				broadcast(broadcaster, comments, connection -> failingKey(connection, failure), groupKey -> {
							calls.merge(groupKey, 1, Integer::sum);
							return "payload";
						});
				assertSelectionFailures(failures, failure);
				assertEquals(Map.of(new GroupKey("ok"), 1), calls);
				assertDeliveries(deliveries, "payload", false);
				failures.clear();
				broadcast(broadcaster, comments, connection -> failingPredicate(connection, failure), "predicate");
				assertEquals(List.of(failure, failure), failures);
				for (int i = 0; i < GROUPS.length; i++)
					assertEquals(i < 4 ? List.of() : List.of("payload", "predicate"), deliveries.get(i));
			});
		})));
	}

	@TestFactory
	Stream<DynamicTest> liveKeySelectionFailureDoesNotAffectOtherClients() {
		return Stream.of(false, true).map(comments -> DynamicTest.dynamicTest(comments ? "comments" : "events", () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			LiveFixture fixture = new LiveFixture();
			ShutdownResult result = Soklet.run(fixture.config, () -> {
				try {
					fixture.connect();
					RuntimeException failure = new IllegalStateException("controlled key selection failure");
					Map<GroupKey, Integer> calls = new HashMap<>();
					SseBroadcaster broadcaster = fixture.server.acquireBroadcaster(PATH).orElseThrow();
					broadcast(broadcaster, comments, connection -> failingKey(connection, failure), groupKey -> {
								calls.merge(groupKey, 1, Integer::sum);
								return "payload";
							});
					assertTrue(fixture.generationFailures().stream().allMatch(log -> log.getMessage().contains("Failed to select a connection")));
					assertSelectionFailures(fixture.generationFailures().stream().map(log -> log.getThrowable().orElseThrow()).toList(), failure);
					assertEquals(Map.of(new GroupKey("ok"), 1), calls);
					fixture.audit.logs.clear();
					broadcast(broadcaster, comments, connection -> failingPredicate(connection, failure), "predicate");
					assertEquals(2, fixture.generationFailures().size());
					fixture.generationFailures().forEach(log -> assertSame(failure, log.getThrowable().orElseThrow()));
					broadcast(broadcaster, comments, connection -> true, "marker");
					for (int i = 0; i < GROUPS.length; i++) {
						Socket socket = fixture.sockets.get(i);
						if (i >= 4) {
							assertEquals(frame(comments, "payload"), readThrough(socket, "\n\n"));
							assertEquals(frame(comments, "predicate"), readThrough(socket, "\n\n"));
						}
						assertEquals(frame(comments, "marker"), readThrough(socket, "\n\n"));
					}
				} finally {
					fixture.closeSockets();
				}
			});
			fixture.verifyShutdown(result);
		})));
	}

	@TestFactory
	Stream<DynamicTest> simulationSkipsExcludedViewersAndGroupsByVisibleSubset() {
		return Stream.of(false, true).map(comments -> DynamicTest.dynamicTest(comments ? "comments" : "events", () -> {
			AtomicReference<SseServer> server = new AtomicReference<>();
			BroadcastAudit audit = new BroadcastAudit();
			SimulatorConfig config = SimulatorConfig.builder().sseServer(server::set)
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
					.lifecycleObserver(audit.observer())
					.metricsCollector(audit.metricsCollector()).build();
			SokletSimulator.run(config, simulator -> {
				List<Throwable> failures = new ArrayList<>();
				simulator.onBroadcastError(failures::add);
				List<List<String>> deliveries = connectSimulation(simulator, comments, false, AUDIENCE);
				SseBroadcaster broadcaster = server.get().acquireBroadcaster(PATH).orElseThrow();
				broadcastToAudience(broadcaster, comments, audit);
				assertEquals(List.of(
						List.of("north", "marker"), List.of("north", "marker"),
						List.of("north,south", "marker"), List.of("north,south", "marker"),
						List.of("marker"), List.of("marker"), List.of("marker")), deliveries);
				assertTrue(failures.isEmpty(), failures::toString);
				assertTrue(audit.outcomes.isEmpty(), audit.outcomes::toString);
				assertTrue(audit.logs.isEmpty(), audit.logs::toString);
			});
		}));
	}

	@TestFactory
	Stream<DynamicTest> liveBroadcastSkipsExcludedViewersAndGroupsByVisibleSubset() {
		return Stream.of(false, true).map(comments -> DynamicTest.dynamicTest(comments ? "comments" : "events", () -> {
			LiveFixture fixture = new LiveFixture();
			ShutdownResult result = Soklet.run(fixture.config, () -> {
				try {
					fixture.connect(AUDIENCE);
					await(() -> fixture.audit.collected.size() == AUDIENCE.length);
					SseBroadcaster broadcaster = fixture.server.acquireBroadcaster(PATH).orElseThrow();
					broadcastToAudience(broadcaster, comments, fixture.audit);
					for (int i = 0; i < AUDIENCE.length; i++) {
						Socket socket = fixture.sockets.get(i);
						if (i < 4) {
							String payload = i < 2 ? "north" : "north,south";
							assertEquals(frame(comments, payload), readThrough(socket, "\n\n"));
						}
						assertEquals(frame(comments, "marker"), readThrough(socket, "\n\n"));
					}
					assertEquals(List.of(new Outcome(comments, 4, 4, 0),
							new Outcome(comments, AUDIENCE.length, AUDIENCE.length, 0)), fixture.audit.outcomes);
					assertTrue(fixture.audit.logs.isEmpty(), fixture.audit.logs::toString);
				} finally {
					fixture.closeSockets();
				}
			});
			fixture.verifyShutdown(result);
		}));
	}

	private static void broadcastToAudience(SseBroadcaster broadcaster, boolean comments, BroadcastAudit audit) {
		AtomicInteger emptyAudienceCalls = new AtomicInteger();
		broadcast(broadcaster, comments, connection -> Optional.<String>empty(), group -> {
			emptyAudienceCalls.incrementAndGet();
			return "unexpected";
		});
		broadcast(broadcaster, comments, connection -> false, "unexpected");
		assertEquals(0, emptyAudienceCalls.get());
		assertTrue(audit.outcomes.isEmpty(), audit.outcomes::toString);

		List<SseConnection> selected = new ArrayList<>();
		Map<Set<String>, Integer> calls = new HashMap<>();
		Set<String> changed = Set.of("north", "south");
		broadcast(broadcaster, comments, connection -> {
			selected.add(connection);
			return connection.getClientContext(Viewer.class)
					.map(viewer -> viewer.visibleLocations().stream().filter(changed::contains).collect(Collectors.toUnmodifiableSet()))
					.filter(locations -> !locations.isEmpty());
		}, locations -> {
			calls.merge(locations, 1, Integer::sum);
			return locations.stream().sorted().collect(Collectors.joining(","));
		});
		assertEquals(Map.of(Set.of("north"), 1, Set.of("north", "south"), 1), calls);

		List<SseConnection> predicated = new ArrayList<>();
		// The next call reaches every client. Any unwanted frame would precede this marker.
		broadcast(broadcaster, comments, connection -> {
			predicated.add(connection);
			return true;
		}, "marker");
		assertEquals(AUDIENCE.length, selected.size());
		assertSameConnections(selected, predicated);
		assertSameConnections(selected, audit.observed);
		assertSameConnections(selected, audit.collected);
		Set<SseConnection> connections = new HashSet<>(selected);
		assertEquals(AUDIENCE.length, connections.size());
		for (SseConnection connection : selected) {
			connection.getClientContext(Viewer.class).ifPresent(viewer -> viewer.visibleLocations().add("west"));
			assertTrue(connections.contains(connection), "Connection identity must survive a context change");
		}
	}

	private static void assertSameConnections(List<SseConnection> selected, List<SseConnection> received) {
		assertEquals(selected.size(), received.size());
		for (SseConnection connection : selected)
			assertTrue(received.stream().anyMatch(candidate -> candidate == connection), "Expected the same connection instance");
	}

	private record Viewer(Set<String> visibleLocations) {}

	private record Case(boolean comments, boolean nullResult) {
		@Override public String toString() { return (comments ? "comments" : "events") + (nullResult ? " null result" : " thrown failure"); }
	}
	private record GroupKey(String value) {
		@Override public String toString() { throw new AssertionError("Grouping keys must not be rendered"); }
	}
	private record Outcome(boolean comments, int attempted, int enqueued, int dropped) {}
	private static Stream<Case> cases() {
		return Stream.of(new Case(false, false), new Case(false, true), new Case(true, false), new Case(true, true));
	}
	private static Optional<GroupKey> key(SseConnection connection) {
		return Optional.of(connection.getClientContext(String.class).map(GroupKey::new).orElse(DEFAULT_KEY));
	}
	private static boolean failedGroup(GroupKey key) { return key.equals(DEFAULT_KEY) || key.value().equals("bad"); }
	private static void assertOncePerKey(Map<GroupKey, Integer> calls) {
		assertEquals(3, calls.size());
		assertEquals(1, calls.get(DEFAULT_KEY));
		assertEquals(1, calls.get(new GroupKey("bad")));
		assertEquals(1, calls.get(new GroupKey("ok")));
	}
	private static Optional<GroupKey> failingKey(SseConnection connection, RuntimeException failure) {
		String group = connection.getClientContext(String.class).orElse(null);
		if (group == null) return null;
		if (group.equals("bad")) throw failure;
		return key(connection);
	}
	private static boolean failingPredicate(SseConnection connection, RuntimeException failure) {
		String group = connection.getClientContext(String.class).orElse("");
		if (group.equals("bad")) throw failure;
		return group.equals("ok");
	}
	private static void assertSelectionFailures(List<Throwable> failures, RuntimeException failure) {
		assertEquals(4, failures.size());
		assertEquals(2, failures.stream().filter(actual -> actual == failure).count());
		assertEquals(2, failures.stream().filter(NullPointerException.class::isInstance).count());
	}
	private static <T> void broadcast(SseBroadcaster broadcaster, boolean comments,
			Function<SseConnection, Optional<T>> keySelector, Function<T, String> generator) {
		if (comments) {
			broadcaster.broadcastCommentBy(keySelector, key -> {
				String payload = generator.apply(key);
				return payload == null ? null : SseComment.fromComment(payload);
			});
		} else {
			broadcaster.broadcastEventBy(keySelector, key -> {
				String payload = generator.apply(key);
				return payload == null ? null : SseEvent.withData(payload).build();
			});
		}
	}
	private static void broadcast(SseBroadcaster broadcaster, boolean comments, Predicate<SseConnection> predicate, String payload) {
		if (comments) broadcaster.broadcastComment(predicate, SseComment.fromComment(payload));
		else broadcaster.broadcastEvent(predicate, SseEvent.withData(payload).build());
	}
	private static SimulatorConfig simulatorConfig(AtomicReference<SseServer> server) {
		return SimulatorConfig.builder().sseServer(server::set)
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class))).build();
	}
	private static List<List<String>> connectSimulation(Simulator simulator, boolean comments, boolean failingConsumers) {
		return connectSimulation(simulator, comments, failingConsumers, GROUPS);
	}

	private static List<List<String>> connectSimulation(Simulator simulator, boolean comments, boolean failingConsumers, String[] groups) {
		List<List<String>> deliveries = new ArrayList<>();
		for (String group : groups) {
			List<String> client = new ArrayList<>();
			deliveries.add(client);
			SseRequestResult.HandshakeAccepted accepted = assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
					simulator.performSseRequest(Request.withPath(HttpMethod.GET, "/memoized")
							.queryParameters(group == null ? Map.of() : Map.of("group", List.of(group))).build()));
			accepted.registerEventConsumer(event -> {
				if (failingConsumers && !"ok".equals(group)) throw new IllegalStateException("controlled client failure");
				client.add(comments ? "unexpected event" : event.getData().orElse("unexpected empty event"));
			});
			accepted.registerCommentConsumer(comment -> {
				if (failingConsumers && !"ok".equals(group)) throw new IllegalStateException("controlled client failure");
				client.add(comments ? comment.getComment().orElse("unexpected heartbeat") : "unexpected comment");
			});
		}
		return deliveries;
	}
	private static void assertDeliveries(List<List<String>> deliveries, String payload, boolean recovered) {
		for (int i = 0; i < GROUPS.length; i++)
			assertEquals(i < 4 ? (recovered ? List.of(payload) : List.of())
					: (recovered ? List.of("first", payload) : List.of(payload)), deliveries.get(i), "client " + i);
	}
	private static String path(String group) { return "/memoized" + (group == null ? "" : "?group=" + group); }
	private static String frame(boolean comments, String payload) { return (comments ? ": " : "data: ") + payload + "\n\n"; }
	private static String readThrough(Socket socket, String delimiter) throws Exception {
		StringBuilder bytes = new StringBuilder();
		int value;
		while ((value = socket.getInputStream().read()) >= 0) {
			bytes.append((char) value);
			if (bytes.toString().endsWith(delimiter)) return bytes.toString();
		}
		fail("Socket closed before " + delimiter);
		return bytes.toString();
	}
	private static void await(BooleanSupplier condition) throws Exception {
		long deadline = System.nanoTime() + 3_000_000_000L;
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
		assertTrue(condition.getAsBoolean());
	}
	private static final class LiveFixture {
		final int port = findFreePort();
		final DefaultSseServer server;
		final SokletConfig config;
		final List<Socket> sockets = new ArrayList<>();
		final BroadcastAudit audit = new BroadcastAudit();
		LiveFixture() throws Exception {
			server = (DefaultSseServer) SseServer.withPort(port).host("127.0.0.1")
					.heartbeatInterval(Duration.ofMinutes(10)).verifyConnectionOnceEstablished(false)
					.connectionQueueCapacity(8).build();
			config = SokletConfig.withSseServer(server)
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
					.lifecyclePolicy(LifecyclePolicy.builder().gracefulShutdownTimeout(Duration.ofMillis(300))
							.forcedShutdownTimeout(Duration.ofSeconds(1)).build())
					.lifecycleObserver(audit.observer())
					.metricsCollector(audit.metricsCollector()).build();
		}
		void connect() throws Exception {
			connect(GROUPS);
		}
		void connect(String[] groups) throws Exception {
			for (String group : groups) {
				Socket socket = connectWithRetry("127.0.0.1", port, 2000);
				sockets.add(socket);
				socket.setSoTimeout(3000);
				socket.getOutputStream().write(("GET " + path(group) + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
						.getBytes(StandardCharsets.ISO_8859_1));
				assertTrue(readThrough(socket, "\r\n\r\n").startsWith("HTTP/1.1 200"));
			}
			await(() -> server.acquireBroadcaster(PATH).orElseThrow().getClientCount() == groups.length);
		}
		List<LogEvent> generationFailures() {
			return audit.logs.stream().filter(log -> log.getLogEventType() == LogEventType.SSE_SERVER_BROADCAST_GENERATION_FAILED).toList();
		}
		void closeSockets() throws Exception {
			for (Socket socket : sockets) socket.close();
		}
		void verifyShutdown(ShutdownResult result) {
			assertTrue(result.isComplete());
		}
	}
	private static final class BroadcastAudit {
		final List<LogEvent> logs = new CopyOnWriteArrayList<>();
		final List<Outcome> outcomes = new CopyOnWriteArrayList<>();
		final List<MetricsCollector.SseEventDropReason> drops = new CopyOnWriteArrayList<>();
		Runnable beforeWrite = () -> {};
		final List<SseConnection> observed = new CopyOnWriteArrayList<>();
		final List<SseConnection> collected = new CopyOnWriteArrayList<>();

		LifecycleObserver observer() {
			return new LifecycleObserver() {
				@Override public void willWriteSseEvent(SseConnection connection, SseEvent event) {
					if (event.getData().filter("hold writer"::equals).isPresent()) beforeWrite.run();
				}
				@Override public void didReceiveLogEvent(LogEvent event) { logs.add(event); }
				@Override public void didEstablishSseConnection(SseConnection connection) { observed.add(connection); }
			};
		}

		MetricsCollector metricsCollector() {
			return new MetricsCollector() {
				@Override public void didEstablishSseConnection(SseConnection connection) { collected.add(connection); }
				@Override public void didDropSseEvent(SseConnection connection, SseEvent event,
						SseEventDropReason reason, Integer bytes, Integer depth) { drops.add(reason); }
				@Override public void didDropSseComment(SseConnection connection, SseComment comment,
						SseEventDropReason reason, Integer bytes, Integer depth) { drops.add(reason); }
				@Override public void didBroadcastSseEvent(ResourcePathDeclaration route, Integer attempted, Integer enqueued, Integer dropped) {
					outcomes.add(new Outcome(false, attempted, enqueued, dropped));
				}
				@Override public void didBroadcastSseComment(ResourcePathDeclaration route, SseComment.CommentType type,
						Integer attempted, Integer enqueued, Integer dropped) {
					outcomes.add(new Outcome(true, attempted, enqueued, dropped));
				}
			};
		}
	}

	public static final class Resource {
		@SseEventSource("/memoized")
		public SseHandshakeResult events(Request request) {
			String group = request.getQueryParameters().getOrDefault("group", List.of()).stream().findFirst().orElse(null);
			Object context = switch (group) {
				case null -> null;
				case "north", "east" -> new Viewer(new HashSet<>(Set.of(group)));
				case "north-south" -> new Viewer(new HashSet<>(Set.of("north", "south")));
				default -> group;
			};
			return SseHandshakeResult.Accepted.builder().clientContext(context).build();
		}
	}
}
