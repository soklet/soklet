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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class SimulatorSseTerminationTests {

	private static final String PATH = "/termination-events";

	@Test
	void terminationDiscardsQueuedDeliveriesAndRemovesTheConnectionFromLaterSelection() throws Exception {
		Probe probe = new Probe();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		SokletSimulator.run(config(new Resource(), probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			SseBroadcaster broadcaster = broadcaster(server);
			var removed = connect(simulator, "remove");
			var retained = connect(simulator, "retain");
			List<String> removedEvents = new CopyOnWriteArrayList<>();
			List<String> retainedEvents = new CopyOnWriteArrayList<>();
			removed.registerEventConsumer(event -> {
				removedEvents.add(event.getData().orElseThrow());
				entered.countDown();
				await(release);
			});
			retained.registerEventConsumer(event -> retainedEvents.add(event.getData().orElseThrow()));

			try (var publisher = Executors.newSingleThreadExecutor()) {
				try {
					var inFlight = publisher.submit(() -> broadcaster.broadcastEvent(matches("remove"),
							SseEvent.withData("in-flight").build()));
					await(entered);
					broadcaster.broadcastEvent(matches("remove"), SseEvent.withData("queued").build());
					assertEquals(1L, server.terminateConnections(matches("remove")));
					assertEquals(0L, server.terminateConnections(matches("remove")));
					assertEquals(1L, broadcaster.getClientCount());
					assertFalse(inFlight.isDone());

					List<SseConnection> selected = new CopyOnWriteArrayList<>();
					broadcaster.broadcastEventBy(connection -> {
						selected.add(connection);
						return Optional.of("next");
					}, key -> SseEvent.withData(key).build());
					assertEquals(List.of(retained.getConnectionSnapshot()), selected);
					assertEquals(List.of("next"), retainedEvents);

					release.countDown();
					inFlight.get(5, SECONDS);
					assertEquals(List.of("in-flight"), removedEvents);
					assertCancellation(probe, removed);
				} finally {
					release.countDown();
				}
			}
		});
	}

	@Test
	void interruptsAnInitializerAndReturnsItsAcceptedResponseAfterTheInitializerExits() throws Exception {
		Probe probe = new Probe();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Resource resource = new Resource(ignored -> {}, ignored -> client -> {
			client.unicastEvent(SseEvent.withData("discarded").build());
			entered.countDown();
			try {
				assertTrue(release.await(5, SECONDS));
			} catch (InterruptedException cancellation) {
				interrupted.countDown();
				assertTrue(release.await(5, SECONDS));
				throw cancellation;
			}
		});
		SokletSimulator.run(config(resource, probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			try (var worker = Executors.newSingleThreadExecutor()) {
				try {
					var pending = worker.submit(() -> {
						var accepted = connect(simulator, "remove");
						assertFalse(Thread.currentThread().isInterrupted(), "Expected a clear interrupt flag after request completion");
						return accepted;
					});
					await(entered);
					assertEquals(1L, server.terminateConnections(matches("remove")));
					await(interrupted);
					assertFalse(pending.isDone());
					assertEquals(0L, broadcaster(server).getClientCount());
					assertTrue(probe.terminations.isEmpty());

					release.countDown();
					var accepted = pending.get(5, SECONDS);
					assertAcceptedAndClosed(accepted);
					assertCancellation(probe, accepted);
					assertEquals(List.of("willEstablish", "didEstablish", "willTerminate", "didTerminate"), probe.callbacks);
				} finally {
					release.countDown();
				}
			}
		});
	}

	@Test
	void anInitializerThatIgnoresCancellationLeavesObserversAndCallerUninterrupted() throws Exception {
		Probe probe = new Probe();
		CountDownLatch entered = new CountDownLatch(1);
		AtomicBoolean delivered = new AtomicBoolean();
		AtomicBoolean observerInterrupted = new AtomicBoolean(true);
		probe.didEstablish = () -> observerInterrupted.set(Thread.currentThread().isInterrupted());
		Resource resource = new Resource(ignored -> {}, ignored -> client -> {
			entered.countDown();
			long stop = System.nanoTime() + SECONDS.toNanos(5);
			while (!Thread.currentThread().isInterrupted() && System.nanoTime() < stop)
				Thread.onSpinWait();
			delivered.set(Thread.currentThread().isInterrupted());
		});
		SokletSimulator.run(config(resource, probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			try (var worker = Executors.newSingleThreadExecutor()) {
				var pending = worker.submit(() -> {
					var accepted = connect(simulator, "remove");
					return new Completed(accepted, Thread.currentThread().isInterrupted());
				});
				await(entered);
				assertEquals(1L, server.terminateConnections(matches("remove")));
				Completed completed = pending.get(5, SECONDS);
				assertTrue(delivered.get());
				assertFalse(observerInterrupted.get());
				assertFalse(completed.interrupted());
				assertAcceptedAndClosed(completed.accepted());
				assertCancellation(probe, completed.accepted());
			}
		});
	}

	@Test
	void aHostInterruptAfterCancellationIsForwardedToTheInitializerAndPreservedOnReturn() throws Exception {
		Probe probe = new Probe();
		CountDownLatch entered = new CountDownLatch(1), consumed = new CountDownLatch(1);
		AtomicReference<Thread> caller = new AtomicReference<>();
		AtomicBoolean hostInterruptForwarded = new AtomicBoolean();
		Resource resource = new Resource(ignored -> {}, ignored -> client -> {
			entered.countDown();
			CountDownLatch never = new CountDownLatch(1);
			try {
				assertFalse(never.await(5, SECONDS));
			} catch (InterruptedException cancellation) {
				consumed.countDown();
				try { assertFalse(never.await(5, SECONDS)); }
				catch (InterruptedException hostInterrupt) { hostInterruptForwarded.set(true); }
			}
		});
		SokletSimulator.run(config(resource, probe), simulator -> {
			try (var worker = Executors.newSingleThreadExecutor()) {
				var pending = worker.submit(() -> {
					caller.set(Thread.currentThread());
					var accepted = connect(simulator, "remove");
					return new Completed(accepted, Thread.currentThread().isInterrupted());
				});
				await(entered);
				assertEquals(1L, simulator.getSseServer().orElseThrow().terminateConnections(matches("remove")));
				await(consumed);
				caller.get().interrupt();
				Completed completed = pending.get(5, SECONDS);
				assertTrue(hostInterruptForwarded.get());
				assertTrue(completed.interrupted());
				assertCancellation(probe, completed.accepted());
			}
		});
	}

	@Test
	void anAcceptedResponseIsPublishedBeforeItsPostWriteObserver() throws Exception {
		Probe probe = new Probe();
		AtomicLong elected = new AtomicLong(-1L);
		AtomicBoolean initialized = new AtomicBoolean();
		Resource resource = new Resource(ignored -> {}, ignored -> client -> initialized.set(true));
		SokletSimulator.run(config(resource, probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			probe.didWrite = () -> elected.set(server.terminateConnections(matches("same")));
			var accepted = connect(simulator, "same");
			assertEquals(1L, elected.get());
			assertFalse(initialized.get());
			assertAcceptedAndClosed(accepted);
			assertCancellation(probe, accepted);
		});
	}

	@Test
	void terminationFromTheResourceReplaysOutsideItsRequestInterceptor() throws Exception {
		ThreadLocal<String> scope = new ThreadLocal<>();
		AtomicReference<SseServer> server = new AtomicReference<>();
		AtomicReference<String> observedScope = new AtomicReference<>("not called");
		AtomicReference<SseConnection> selected = new AtomicReference<>();
		AtomicLong elected = new AtomicLong(-1L);
		Probe probe = new Probe();
		Resource resource = new Resource(ignored -> {
			assertEquals("request", scope.get());
			elected.set(server.get().terminateConnections(connection -> {
				selected.set(connection);
				observedScope.set(scope.get());
				return true;
			}));
		}, ignored -> client -> { throw new AssertionError("Canceled initializer entered"); });
		RequestInterceptor interceptor = new RequestInterceptor() {
			@Override public void wrapRequest(ServerType type, Request request, Consumer<Request> processor) {
				scope.set("request");
				try { processor.accept(request); }
				finally { scope.remove(); }
			}
		};
		SokletSimulator.run(config(resource, probe, interceptor), simulator -> {
			server.set(simulator.getSseServer().orElseThrow());
			var accepted = connect(simulator, "same");
			assertEquals(0L, elected.get());
			assertSame(accepted.getConnectionSnapshot(), selected.get());
			assertNull(observedScope.get());
			assertCancellation(probe, accepted);
		});
	}

	@Test
	void anEstablishmentObserverCanCancelBeforeTheInitializer() throws Exception {
		Probe probe = new Probe();
		AtomicBoolean initialized = new AtomicBoolean();
		Resource resource = new Resource(ignored -> {}, ignored -> client -> initialized.set(true));
		SokletSimulator.run(config(resource, probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			probe.willEstablish = () -> {
				server.terminateConnections(matches("remove"));
				Thread.currentThread().interrupt();
			};
			SseRequestResult.HandshakeAccepted accepted;
			try {
				accepted = connect(simulator, "remove");
				assertTrue(Thread.currentThread().isInterrupted(), "The caller's interrupt flag should survive cancellation");
			} finally {
				Thread.interrupted();
			}
			assertAcceptedAndClosed(accepted);
			assertCancellation(probe, accepted);
			assertFalse(initialized.get());
			assertEquals(0L, broadcaster(server).getClientCount());
		});
	}

	@Test
	void anInitializerCanRunWhileItsVirtualCallerPinsTheOnlyCarrierOnJdk21() throws Exception {
		Path output = Files.createTempFile("soklet-simulated-initializer-carrier-", ".log");
		try {
			Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
					"-Xmx256m", "-XX:ActiveProcessorCount=1", "-Djdk.virtualThreadScheduler.parallelism=1",
					"-Djdk.virtualThreadScheduler.maxPoolSize=1", "-cp",
					System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
					PinnedCaller.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
			try {
				assertTrue(process.waitFor(15, SECONDS), "A pinned virtual caller blocked its SSE initializer");
				assertEquals(0, process.exitValue(), Files.readString(output));
			} finally {
				process.destroyForcibly();
				assertTrue(process.waitFor(2, SECONDS));
			}
		} finally {
			Files.deleteIfExists(output);
		}
	}

	public static final class PinnedCaller {
		public static void main(String[] args) throws Exception {
			Object callerLock = new Object();
			ThreadLocal<String> local = new ThreadLocal<>();
			InheritableThreadLocal<String> inherited = new InheritableThreadLocal<>();
			ClassLoader loader = new ClassLoader() {};
			AtomicBoolean ran = new AtomicBoolean();
			Resource resource = new Resource(ignored -> {}, ignored -> client -> {
				assertFalse(Thread.currentThread().isVirtual());
				assertTrue(Thread.currentThread().isDaemon());
				assertNull(local.get());
				assertEquals("from caller", inherited.get());
				assertSame(loader, Thread.currentThread().getContextClassLoader());
				ran.set(true);
			});
			SokletSimulator.run(config(resource, new Probe()), simulator -> {
				FutureTask<Void> request = new FutureTask<>(() -> {
					local.set("owned by caller");
					inherited.set("from caller");
					Thread.currentThread().setContextClassLoader(loader);
					synchronized (callerLock) {
						connect(simulator, "pinned").close();
					}
					return null;
				});
				Thread.ofVirtual().start(request);
				request.get(5, SECONDS);
				assertTrue(ran.get());
			});
		}
	}

	@Test
	void forcedTeardownInterruptsEstablishmentBeforeAndAfterActivationEvenWithEarlierApplicationCancellation()
			throws Exception {
		for (boolean cancelBeforeEstablishment : List.of(false, true)) {
			for (boolean blockWillEstablish : List.of(false, true))
				assertObserverInterruptedDuringForcedTeardown(cancelBeforeEstablishment, blockWillEstablish);
		}
	}

	private static void assertObserverInterruptedDuringForcedTeardown(boolean cancelBeforeEstablishment,
			boolean blockWillEstablish) throws Exception {
		Probe probe = new Probe();
		Resource noInitializer = new Resource(ignored -> {}, ignored -> null);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		AtomicBoolean callerInterrupted = new AtomicBoolean();
		Runnable callback = () -> {
			entered.countDown();
			try { release.await(); }
			catch (InterruptedException shutdown) { interrupted.countDown(); }
		};
		if (blockWillEstablish)
			probe.willEstablish = callback;
		else
			probe.didEstablish = callback;

		try (var worker = Executors.newSingleThreadExecutor()) {
			var request = new AtomicReference<Future<SseRequestResult>>();
			try {
				SimulatorConfig config = configBuilder(noInitializer, probe, RequestInterceptor.defaultInstance())
						.lifecyclePolicy(LifecyclePolicy.builder().gracefulShutdownTimeout(Duration.ofMillis(100))
								.forcedShutdownTimeout(Duration.ofSeconds(3)).build()).build();
				ShutdownResult result = SokletSimulator.run(config, simulator -> {
					if (cancelBeforeEstablishment) {
						SseServer server = simulator.getSseServer().orElseThrow();
						probe.didWrite = () -> assertEquals(1L, server.terminateConnections(matches("observer")));
					}
					request.set(worker.submit(() -> {
						try {
							return performRequest(simulator, "observer");
						} finally {
							callerInterrupted.set(Thread.interrupted());
						}
					}));
					await(entered);
					Soklet.DefaultSimulator owner = (Soklet.DefaultSimulator) simulator;
					owner.quiesceSseScope();
					assertFalse(interrupted.await(100, MILLISECONDS),
							"An application election or quiescence interrupted an establishment observer");
					assertFalse(owner.sseScopeTerminationProven());
					// Returning from the simulation now drives the actual forced-shutdown participant.
				});
				assertTrue(result.isComplete());
				await(interrupted);
			} finally {
				release.countDown();
			}
			if (cancelBeforeEstablishment) {
				assertAcceptedAndClosed(assertInstanceOf(SseRequestResult.HandshakeAccepted.class, request.get().get(2, SECONDS)));
				assertCancellation(nextTermination(probe).outcome());
			} else {
				var ended = assertInstanceOf(SseRequestResult.TerminatedDuringEstablishment.class, request.get().get(2, SECONDS));
				assertEquals(200, ended.getHttpRequestResult().getMarshaledResponse().getStatusCode());
				assertEquals(StreamTerminationReason.SERVER_STOPPING, ended.getStreamTermination().getReason());
				assertSame(nextTermination(probe).outcome(), ended.getStreamTermination());
			}
			assertTrue(callerInterrupted.get(), "The default metrics callback leaves the forced interrupt on the caller");
			assertEquals(List.of("willEstablish", "didEstablish", "willTerminate", "didTerminate"), probe.callbacks);
		}
	}

	@Test
	void everyObserverAndMetricsCallbackEnteringAfterForceGetsItsOwnInterrupt() throws Exception {
		Probe first = new Probe();
		Probe second = new Probe();
		CountDownLatch responseWritten = new CountDownLatch(1), release = new CountDownLatch(1);
		first.didWrite = () -> { responseWritten.countDown(); await(release); };
		List<String> consumed = new CopyOnWriteArrayList<>();
		Consumer<String> recordInterrupt = name -> {
			if (Thread.interrupted())
				consumed.add(name);
		};
		first.willEstablish = () -> recordInterrupt.accept("first will");
		second.willEstablish = () -> recordInterrupt.accept("second will");
		first.didEstablish = () -> recordInterrupt.accept("first did");
		second.didEstablish = () -> recordInterrupt.accept("second did");
		MetricsCollector metrics = new MetricsCollector() {
			@Override public void willEstablishSseConnection(Request request, ResourceMethod method) {
				recordInterrupt.accept("metrics will");
			}
			@Override public void didEstablishSseConnection(SseConnection connection) {
				recordInterrupt.accept("metrics did");
			}
		};
		Resource noInitializer = new Resource(ignored -> {}, ignored -> null);
		SimulatorConfig config = configBuilder(noInitializer, first, RequestInterceptor.defaultInstance())
				.lifecycleObservers(List.of(first, second)).metricsCollector(metrics).build();
		SokletSimulator.run(config, simulator -> {
			try (var worker = Executors.newSingleThreadExecutor()) {
				var request = worker.submit(() -> {
					var accepted = connect(simulator, "late");
					assertFalse(Thread.currentThread().isInterrupted(), "The final metrics callback consumed its interrupt");
					return accepted;
				});
				try {
					await(responseWritten);
					assertEquals(1L, simulator.getSseServer().orElseThrow().terminateConnections(matches("late")));
					((Soklet.DefaultSimulator) simulator).forceSseScope();
				} finally {
					release.countDown();
				}
				assertCancellation(first, request.get(5, SECONDS));
				assertEquals(List.of("first will", "second will", "metrics will", "first did", "second did", "metrics did"),
						consumed);
			}
		});
	}

	@Test
	void anInitializerCanCancelItsOwnConnectionWithoutInterruptingItselfOrTheCaller() throws Exception {
		Probe probe = new Probe();
		AtomicReference<SseServer> server = new AtomicReference<>();
		AtomicBoolean selfInterrupted = new AtomicBoolean(true);
		Resource resource = new Resource(ignored -> {}, ignored -> client -> {
			assertEquals(1L, server.get().terminateConnections(matches("self")));
			selfInterrupted.set(Thread.currentThread().isInterrupted());
		});
		SokletSimulator.run(config(resource, probe), simulator -> {
			server.set(simulator.getSseServer().orElseThrow());
			var accepted = connect(simulator, "self");
			assertFalse(selfInterrupted.get());
			assertFalse(Thread.currentThread().isInterrupted());
			assertCancellation(probe, accepted);
		});
	}

	@Test
	void cancellationReplaysForAnEarlierRequestAndLeavesALaterMatchingRequestOpen() throws Exception {
		Probe probe = new Probe();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicBoolean first = new AtomicBoolean(true);
		Resource resource = new Resource(ignored -> {
			if (first.getAndSet(false)) {
				entered.countDown();
				await(release);
			}
		}, ignored -> client -> client.unicastEvent(SseEvent.withData("ready").build()));
		SokletSimulator.run(config(resource, probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			try (var worker = Executors.newSingleThreadExecutor()) {
				try {
					var pending = worker.submit(() -> connect(simulator, "same-context"));
					await(entered);
					assertEquals(0L, server.terminateConnections(matches("same-context")));

					var later = connect(simulator, "same-context");
					List<String> received = new CopyOnWriteArrayList<>();
					later.registerEventConsumer(event -> received.add(event.getData().orElseThrow()));
					release.countDown();
					var earlier = pending.get(5, SECONDS);
					assertAcceptedAndClosed(earlier);
					assertCancellation(probe, earlier);

					SseBroadcaster broadcaster = broadcaster(server);
					assertEquals(1L, broadcaster.getClientCount());
					broadcaster.broadcastEvent(SseEvent.withData("later").build());
					assertEquals(List.of("ready", "later"), received);
				} finally {
					release.countDown();
				}
			}
		});
	}

	@Test
	void aThrowingPredicateFailsClosedAndReportsOneScanFailure() throws Exception {
		Probe probe = new Probe();
		SokletSimulator.run(config(new Resource(), probe), simulator -> {
			SseServer server = simulator.getSseServer().orElseThrow();
			var first = connect(simulator, "private-context");
			var second = connect(simulator, "private-context");
			var retained = connect(simulator, "retain");
			assertEquals(2L, server.terminateConnections(connection -> {
				if (matches("private-context").test(connection))
					throw new IllegalStateException("predicate failed");
				return false;
			}));
			assertEquals(1L, broadcaster(server).getClientCount());
			Terminal one = nextTermination(probe);
			Terminal two = nextTermination(probe);
			assertEquals(Set.of(first.getConnectionSnapshot(), second.getConnectionSnapshot()),
					Set.of(one.connection(), two.connection()));
			assertCancellation(one.outcome());
			assertCancellation(two.outcome());

			List<LogEvent> errors = probe.logs.stream()
					.filter(event -> event.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR).toList();
			assertEquals(1, errors.size());
			assertTrue(errors.getFirst().getMessage().contains("2"));
			assertFalse(errors.getFirst().getMessage().contains("private-context"));
			assertEquals("predicate failed", assertInstanceOf(IllegalStateException.class,
					errors.getFirst().getThrowable().orElseThrow()).getMessage());
			retained.registerEventConsumer(ignored -> {});
		});
	}

	private static SseRequestResult.HandshakeAccepted connect(Simulator simulator, String client) {
		return assertInstanceOf(SseRequestResult.HandshakeAccepted.class, performRequest(simulator, client));
	}

	private static SseRequestResult performRequest(Simulator simulator, String client) {
		Request request = Request.withPath(HttpMethod.GET, PATH).queryParameters(Map.of("client", List.of(client))).build();
		return simulator.performSseRequest(request);
	}

	private static SseBroadcaster broadcaster(SseServer server) {
		return server.acquireBroadcaster(ResourcePath.fromPath(PATH)).orElseThrow();
	}

	private static Predicate<SseConnection> matches(String client) {
		return connection -> connection.getClientContext(String.class).filter(client::equals).isPresent();
	}

	private static void assertAcceptedAndClosed(SseRequestResult.HandshakeAccepted accepted) {
		assertEquals(200, accepted.getHttpRequestResult().getResponse().orElseThrow().getStatusCode());
		assertThrows(IllegalStateException.class, () -> accepted.registerEventConsumer(ignored -> {}));
	}

	private static void assertCancellation(Probe probe, SseRequestResult.HandshakeAccepted accepted) throws InterruptedException {
		Terminal terminal = nextTermination(probe);
		assertSame(accepted.getConnectionSnapshot(), terminal.connection());
		assertCancellation(terminal.outcome());
	}

	private static void assertCancellation(StreamTermination outcome) {
		assertEquals(StreamTerminationReason.APPLICATION_CANCELED, outcome.getReason());
		assertTrue(outcome.getCause().isEmpty());
	}

	private static Terminal nextTermination(Probe probe) throws InterruptedException {
		Terminal terminal = probe.terminations.poll(5, SECONDS);
		assertNotNull(terminal, "Missing stream termination callback");
		return terminal;
	}

	private static void await(CountDownLatch latch) {
		try {
			assertTrue(latch.await(5, SECONDS));
		} catch (InterruptedException failure) {
			Thread.currentThread().interrupt();
			throw new AssertionError(failure);
		}
	}

	private static SimulatorConfig config(Resource resource, Probe probe) {
		return config(resource, probe, RequestInterceptor.defaultInstance());
	}

	private static SimulatorConfig config(Resource resource, Probe probe, RequestInterceptor interceptor) {
		return configBuilder(resource, probe, interceptor).build();
	}

	private static SimulatorConfig.Builder configBuilder(Resource resource, Probe probe, RequestInterceptor interceptor) {
		return SimulatorConfig.builder().sseServer().requestInterceptor(interceptor)
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
				.instanceProvider(new InstanceProvider() {
					@Override public <T> T provide(Class<T> type) {
						return type == Resource.class ? type.cast(resource) : InstanceProvider.defaultInstance().provide(type);
					}
				})
				.lifecycleObserver(probe);
	}

	public static final class Resource {
		private final Consumer<String> beforeAcceptance;
		private final Function<String, SseClientInitializer> initializer;

		private Resource() {
			this(ignored -> {}, ignored -> client -> {});
		}

		private Resource(Consumer<String> beforeAcceptance, Function<String, SseClientInitializer> initializer) {
			this.beforeAcceptance = beforeAcceptance;
			this.initializer = initializer;
		}

		@SseEventSource(PATH)
		public SseHandshakeResult events(Request request) {
			String client = request.getQueryParameters().get("client").getFirst();
			this.beforeAcceptance.accept(client);
			return SseHandshakeResult.Accepted.builder().clientContext(client)
					.clientInitializer(this.initializer.apply(client)).build();
		}
	}

	private record Terminal(SseConnection connection, StreamTermination outcome) {}

	private record Completed(SseRequestResult.HandshakeAccepted accepted, boolean interrupted) {}

	private static final class Probe implements LifecycleObserver {
		private final List<String> callbacks = new CopyOnWriteArrayList<>();
		private final List<LogEvent> logs = new CopyOnWriteArrayList<>();
		private final BlockingQueue<Terminal> terminations = new LinkedBlockingQueue<>();
		private Runnable didWrite = () -> {};
		private Runnable willEstablish = () -> {};
		private Runnable didEstablish = () -> {};

		@Override public void didWriteResponse(ServerType type, Request request, ResourceMethod method,
				MarshaledResponse response, Duration duration) {
			this.didWrite.run();
		}

		@Override public void willEstablishSseConnection(Request request, ResourceMethod resourceMethod) {
			this.callbacks.add("willEstablish");
			this.willEstablish.run();
		}

		@Override public void didEstablishSseConnection(SseConnection connection) {
			this.callbacks.add("didEstablish");
			this.didEstablish.run();
		}

		@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
			this.callbacks.add("willTerminate");
		}

		@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
			this.callbacks.add("didTerminate");
			this.terminations.add(new Terminal(connection, termination));
		}

		@Override public void didReceiveLogEvent(LogEvent event) {
			this.logs.add(event);
		}
	}
}
