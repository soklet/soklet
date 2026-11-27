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

import com.soklet.annotation.SseEventSource;
import com.soklet.internal.microhttp.StreamLifecycleCoordinator;
import com.soklet.internal.streaming.ManagedSseLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import static com.soklet.TestSupport.connectWithRetry;
import static com.soklet.TestSupport.findFreePort;
import static com.soklet.StreamTerminationReason.APPLICATION_CANCELED;
import static com.soklet.internal.ObjectIdentity.sameInstance;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class SseConnectionTerminationTests {
	private static final int QUEUE_CAPACITY = 2;
	private static final ResourcePath PATH = ResourcePath.fromPath("/termination/org");

	@Test
	void discardsQueuedFramesAndSkipsTheClosedConnectionWhileItsWriterIsBlocked() throws Exception {
		Gate writer = new Gate();
		Fixture fixture = new Fixture(new LifecycleObserver() {
			@Override public void willWriteSseEvent(SseConnection connection, SseEvent event) {
				if (matches("ending").test(connection)) writer.pause();
			}
		});
		Soklet.run(fixture.config, () -> {
			try (Socket ending = fixture.connect("ending"); Socket surviving = fixture.connect("surviving")) {
				fixture.awaitClients(2);
				SseBroadcaster broadcaster = fixture.broadcaster();
				broadcaster.broadcastEvent(matches("ending"), event("unadmitted"));
				writer.awaitEntered();
				broadcaster.broadcastEvent(matches("ending"), event("queued-event"));
				broadcaster.broadcastComment(matches("ending"), SseComment.fromComment("queued-comment"));

				assertEquals(1L, fixture.server.terminateConnections(matches("ending")));
				assertEquals(0L, fixture.server.terminateConnections(matches("ending")));
				assertEquals(-1, ending.getInputStream().read());
				assertEquals(1L, writer.released.getCount(), "Closing the stream cannot wait for its writer");

				fixture.broadcasts.clear();
				List<String> selected = new ArrayList<>();
				broadcaster.broadcastEventBy(connection -> {
					selected.add(viewer(connection).name());
					return connection.getClientContext(Viewer.class).map(Viewer::name);
				}, SseConnectionTerminationTests::event);
				assertEquals(List.of("surviving"), selected);
				assertEquals("data: surviving\n\n", readThrough(surviving, "\n\n"));
				broadcaster.broadcastComment(SseComment.fromComment("marker"));
				assertEquals(": marker\n\n", readThrough(surviving, "\n\n"));
				broadcaster.broadcastEvent(event("everyone"));
				assertEquals("data: everyone\n\n", readThrough(surviving, "\n\n"));
				selected.clear();
				broadcaster.broadcastCommentBy(connection -> {
					selected.add(viewer(connection).name());
					return Optional.of("comment");
				}, SseComment::fromComment);
				assertEquals(List.of("surviving"), selected);
				assertEquals(": comment\n\n", readThrough(surviving, "\n\n"));
				assertEquals(List.of(new Broadcast(false, 1, 1, 0), new Broadcast(true, 1, 1, 0),
						new Broadcast(false, 1, 1, 0), new Broadcast(true, 1, 1, 0)), fixture.broadcasts);
			} finally {
				writer.release();
			}
			fixture.assertTermination("ending", APPLICATION_CANCELED);
			List<Write> writes = fixture.writes.stream().filter(write -> write.client().equals("ending")).toList();
			assertEquals(List.of("will:unadmitted", "failed:unadmitted"), writes.stream().map(Write::description).toList());
			assertInstanceOf(ClosedChannelException.class, writes.getLast().failure());
			assertTrue(fixture.transportFailures.isEmpty(), fixture.transportFailures::toString);
		});
	}

	@Test
	void closesTheSocketAndInterruptsAStalledInitializerBeforeItReturns() throws Exception {
		Gate initializer = new Gate();
		Fixture fixture = new Fixture(name -> accepted(name, client -> {
			client.unicastEvent(event("initializer"));
			initializer.pause();
		}), new LifecycleObserver() {});
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("initializing")) {
				initializer.awaitEntered();
				assertEquals(0L, fixture.broadcaster().getClientCount());
				assertEquals(1L, fixture.server.terminateConnections(matches("initializing")));
				assertEquals(-1, client.getInputStream().read());
				assertTrue(initializer.interrupted.await(3, SECONDS), "Initializer did not receive its interrupt");
				assertEquals(1L, initializer.released.getCount());
				assertEquals(0L, fixture.broadcaster().getClientCount());
			} finally {
				initializer.release();
			}
			fixture.assertTermination("initializing", APPLICATION_CANCELED);
			assertEquals(0L, fixture.broadcaster().getClientCount());
			assertTrue(fixture.writes.isEmpty(), fixture.writes::toString);
		});
	}

	private enum InitializerWait { BLOCKED, BUSY }

	@Test
	void observersRunUninterruptedAfterCancelingABlockedInitializer() throws Exception {
		assertObserversRunUninterrupted(InitializerWait.BLOCKED, APPLICATION_CANCELED);
	}

	@Test
	void observersRunUninterruptedAfterCancelingABusyInitializer() throws Exception {
		assertObserversRunUninterrupted(InitializerWait.BUSY, APPLICATION_CANCELED);
	}

	@Test
	void observersRunUninterruptedAfterAPeerClosesDuringItsInitializer() throws Exception {
		assertObserversRunUninterrupted(InitializerWait.BLOCKED, StreamTerminationReason.CLIENT_DISCONNECTED);
	}

	@Test
	void observersRunUninterruptedAfterShutdownInterruptsTheInitializer() throws Exception {
		assertObserversRunUninterrupted(InitializerWait.BLOCKED, StreamTerminationReason.SERVER_STOPPING);
		assertObserversRunUninterrupted(InitializerWait.BUSY, StreamTerminationReason.SERVER_STOPPING);
	}

	private static void assertObserversRunUninterrupted(InitializerWait wait, StreamTerminationReason reason) throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch observed = new CountDownLatch(3);
		List<String> interrupted = new CopyOnWriteArrayList<>();
		Fixture fixture = new Fixture(name -> accepted(name, client -> {
			entered.countDown();
			if (wait == InitializerWait.BLOCKED) {
				// Throws InterruptedException when the stream ends.
				new CountDownLatch(1).await(5, SECONDS);
			} else {
				// Busy application code never consumes the interrupt.
				long stop = System.nanoTime() + SECONDS.toNanos(5);
				while (!Thread.currentThread().isInterrupted() && System.nanoTime() < stop)
					Thread.onSpinWait();
			}
		}), new LifecycleObserver() {
			@Override public void didEstablishSseConnection(SseConnection connection) { observe("didEstablish"); }
			@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
				observe("willTerminate");
			}
			@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
				observe("didTerminate");
			}
			private void observe(String callback) {
				if (Thread.currentThread().isInterrupted())
					interrupted.add(callback);
				observed.countDown();
			}
		});
		try (SokletTestScope scope = SokletTestScope.of(Soklet.fromConfig(fixture.config))) {
			scope.soklet().start();
			try (Socket client = fixture.connect("initializing")) {
				assertTrue(entered.await(3, SECONDS), "Initializer did not start");
				if (reason == StreamTerminationReason.CLIENT_DISCONNECTED)
					client.close();
				else if (reason == StreamTerminationReason.SERVER_STOPPING)
					scope.soklet().requestShutdown();
				else
					assertEquals(1L, fixture.server.terminateConnections(matches("initializing")));
				assertTrue(observed.await(3, SECONDS), "Observers did not run");
				assertEquals(List.of(), interrupted, "Observers ran on an interrupted thread");
			}
			fixture.assertTermination("initializing", reason);
		}
	}

	private enum ForceDuring { ACCEPTED_RESPONSE, WILL_ESTABLISH, INITIALIZER, INITIALIZER_OVERFLOW, DID_ESTABLISH }

	@Test
	void forceAfterAnAcceptedResponseInterruptsEachEstablishmentCallbackEvenAfterApplicationCancellation() throws Exception {
		assertForcedEstablishmentInterrupts(ForceDuring.ACCEPTED_RESPONSE,
				List.of("first will", "second will", "metrics will", "first did", "second did", "metrics did"));
	}

	@Test
	void forceDuringWillEstablishReachesLaterObserversAndMetricsOnTheHandshakeWorker() throws Exception {
		assertForcedEstablishmentInterrupts(ForceDuring.WILL_ESTABLISH,
				List.of("first will", "second will", "metrics will", "first did", "second did", "metrics did"));
	}

	@Test
	void forceDuringAnInitializerOutlastsInitializerInterruptCleanupOnTheHandshakeWorker() throws Exception {
		assertForcedEstablishmentInterrupts(ForceDuring.INITIALIZER, List.of("first did", "metrics did"));
	}

	@Test
	void forceDuringAnOverflowedInitializerReachesItsBlockingCleanupLog() throws Exception {
		assertForcedEstablishmentInterrupts(ForceDuring.INITIALIZER_OVERFLOW,
				List.of("backpressure log", "first did", "second did", "metrics did"));
	}

	@Test
	void forceDuringDidEstablishReachesLaterObserversAndMetricsOnTheConnectionWorker() throws Exception {
		assertForcedEstablishmentInterrupts(ForceDuring.DID_ESTABLISH, List.of("first did", "second did", "metrics did"));
	}

	private static void assertForcedEstablishmentInterrupts(ForceDuring phase, List<String> expected) throws Exception {
		Gate gate = new Gate();
		List<String> consumed = new CopyOnWriteArrayList<>();
		Consumer<String> record = callback -> {
			if (Thread.interrupted()) consumed.add(callback); // Each subsequent callback needs its own interrupt.
		};
		AtomicReference<Thread> handshakeWorker = new AtomicReference<>();
		AtomicReference<Thread> didEstablishWorker = new AtomicReference<>();
		CountDownLatch releaseLog = new CountDownLatch(1);
		LifecycleObserver first = new LifecycleObserver() {
			@Override public void didReceiveLogEvent(LogEvent event) {
				if (phase == ForceDuring.INITIALIZER_OVERFLOW && event.getMessage().endsWith("terminated: BACKPRESSURE")) {
					try { releaseLog.await(); }
						catch (InterruptedException expected) { consumed.add("backpressure log"); }
				}
			}
			@Override public void didWriteResponse(ServerType type, Request request, ResourceMethod method,
					MarshaledResponse response, Duration duration) {
				if (phase == ForceDuring.ACCEPTED_RESPONSE) {
					gate.pause();
					Thread.interrupted(); // The header observer consumed the forced interrupt before willEstablish.
				}
			}
			@Override public void willEstablishSseConnection(Request request, ResourceMethod method) {
				handshakeWorker.set(Thread.currentThread());
				if (phase == ForceDuring.WILL_ESTABLISH) gate.pause();
				record.accept("first will");
			}
			@Override public void didEstablishSseConnection(SseConnection connection) {
				didEstablishWorker.set(Thread.currentThread());
				if (phase == ForceDuring.DID_ESTABLISH) {
					gate.entered.countDown();
					try { gate.released.await(); }
					catch (InterruptedException forced) { Thread.currentThread().interrupt(); }
				}
				record.accept("first did");
			}
		};
		LifecycleObserver second = new LifecycleObserver() {
			@Override public void willEstablishSseConnection(Request request, ResourceMethod method) { record.accept("second will"); }
			@Override public void didEstablishSseConnection(SseConnection connection) { record.accept("second did"); }
		};
		MetricsCollector metrics = new MetricsCollector() {
			@Override public void willEstablishSseConnection(Request request, ResourceMethod method) { record.accept("metrics will"); }
			@Override public void didEstablishSseConnection(SseConnection connection) { record.accept("metrics did"); }
		};
		Fixture fixture = new Fixture(name -> accepted(name, client -> {
			if (phase == ForceDuring.INITIALIZER) gate.pause();
			if (phase == ForceDuring.INITIALIZER_OVERFLOW) {
				for (int i = 0; i < QUEUE_CAPACITY; i++) client.unicastEvent(event("queued"));
				assertThrows(IllegalStateException.class, () -> client.unicastEvent(event("overflow")));
				gate.pause(); // Keep the BACKPRESSURE winner past the executor's forced interrupt.
			}
		}), first, builder -> builder.lifecycleObservers(phase == ForceDuring.INITIALIZER ? List.of(first) : List.of(first, second))
				.metricsCollector(metrics).lifecyclePolicy(LifecyclePolicy.builder().gracefulShutdownTimeout(Duration.ofMillis(100))
						.forcedShutdownTimeout(Duration.ofSeconds(3)).build()),
				server -> server.requestHandlerExecutorServiceSupplier(() ->
						new ThreadPoolExecutor(1, 1, 0, SECONDS, new LinkedBlockingQueue<>()) {
							@Override public List<Runnable> shutdownNow() {
								List<Runnable> removed = super.shutdownNow();
								// The handshake work may see an earlier cancellation. Keep it in place
								// until the real executor has issued its forced interrupt.
								if (phase != ForceDuring.DID_ESTABLISH) gate.release();
								return removed;
							}
						}));
		AtomicReference<Socket> client = new AtomicReference<>();
		try {
			ShutdownResult shutdown = Soklet.run(fixture.config, () -> {
				client.set(fixture.open("forced"));
				gate.awaitEntered();
				if (phase == ForceDuring.ACCEPTED_RESPONSE)
					assertEquals(1L, fixture.server.terminateConnections(matches("forced")));
			});
			assertEquals(ShutdownDisposition.FORCED, shutdown.getShutdownDisposition());
			assertEquals(expected, consumed, phase.name());
			assertNotNull(didEstablishWorker.get());
			if (phase == ForceDuring.DID_ESTABLISH)
				assertNotSame(handshakeWorker.get(), didEstablishWorker.get(), "The connection worker must already own this stream");
			else
				assertSame(handshakeWorker.get(), didEstablishWorker.get(), "The accepted handshake must deliver its cleanup callbacks");
		} finally {
			releaseLog.countDown();
			gate.release();
			if (client.get() != null) client.get().close();
		}
	}

	@Test
	void closesAConnectionWhileItsEstablishmentObserverIsBlocked() throws Exception {
		Gate observer = new Gate();
		Fixture fixture = new Fixture(name -> accepted(name, client -> client.unicastEvent(event("initializer"))),
				new LifecycleObserver() {
					@Override public void didEstablishSseConnection(SseConnection connection) { observer.pause(); }
				});
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("observing")) {
				observer.awaitEntered();
				fixture.broadcaster().broadcastEvent(event("queued"));
				assertEquals(1L, fixture.server.terminateConnections(matches("observing")));
				assertEquals(-1, client.getInputStream().read());
				assertEquals(1L, observer.released.getCount());
			} finally {
				observer.release();
			}
			fixture.assertTermination("observing", APPLICATION_CANCELED);
			assertTrue(fixture.writes.isEmpty(), fixture.writes::toString);
		});
	}

	@Test
	void theLiveWriterAbandonsAnUnadmittedFrameBeforeTerminationClosesTheSocket() throws Exception {
		Gate writer = new Gate();
		Gate scan = new Gate();
		CountDownLatch writeReported = new CountDownLatch(1);
		Fixture fixture = new Fixture(new LifecycleObserver() {
			@Override public void willWriteSseEvent(SseConnection connection, SseEvent event) { writer.pause(); }
			@Override public void didWriteSseEvent(SseConnection connection, SseEvent event, Duration duration) {
				writeReported.countDown();
			}
			@Override public void didFailToWriteSseEvent(SseConnection connection, SseEvent event, Duration duration, Throwable failure) {
				writeReported.countDown();
			}
		});
		RegistryView registry = new RegistryView(fixture.server);
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("writing")) {
				fixture.awaitClients(1);
				Map<?, ?> active = fixture.server.getGlobalConnections();
				SocketChannel channel = (SocketChannel) fieldValue(active.keySet().iterator().next(), "socketChannel");
				fixture.broadcaster().broadcastEvent(event("unadmitted"));
				writer.awaitEntered();
				FutureTask<Long> termination = new FutureTask<>(() -> fixture.server.terminateConnections(connection -> {
					scan.pause();
					return true;
				}));
				Thread terminator = Thread.ofPlatform().daemon().start(termination);
				scan.awaitEntered();
				// The close hook removes the connection from this registry before closing its socket.
				synchronized (registry.lock) {
					scan.release();
					await(() -> isBlockedOn(terminator, registry.lock));
					assertTrue(channel.isOpen(), "The winning caller has yet to close the transport");
					assertEquals(0L, fixture.server.terminateConnections(matches("writing")));
					writer.release();
					assertTrue(writeReported.await(3, SECONDS), "The real writer must report its result before the close hook resumes");
					assertEquals(List.of("will:unadmitted", "failed:unadmitted"), fixture.writes.stream().map(Write::description).toList());
					assertInstanceOf(ClosedChannelException.class, fixture.writes.getLast().failure());
				}
				assertEquals(1L, termination.get(3, SECONDS));
				assertEquals(-1, client.getInputStream().read());
				fixture.assertTermination("writing", APPLICATION_CANCELED);
				assertTrue(fixture.transportFailures.isEmpty(), fixture.transportFailures::toString);
			} finally {
				writer.release();
				scan.release();
			}
		});
	}

	private enum HandshakePause { RESOURCE_METHOD, BEFORE_RESPONSE, AFTER_RESPONSE }

	@Test
	void terminationReplaysWhenTheResourceMethodReturns() throws Exception {
		assertHandshakeTermination(HandshakePause.RESOURCE_METHOD);
	}

	@Test
	void terminationReplaysBetweenTheResourceReturnAndAcceptedResponse() throws Exception {
		assertHandshakeTermination(HandshakePause.BEFORE_RESPONSE);
	}

	@Test
	void terminationAppliesSynchronouslyAfterTheAcceptedResponse() throws Exception {
		assertHandshakeTermination(HandshakePause.AFTER_RESPONSE);
	}

	private static void assertHandshakeTermination(HandshakePause pause) throws Exception {
		Gate handshake = new Gate();
		AtomicInteger initialized = new AtomicInteger();
		Fixture fixture = new Fixture(name -> {
			if (pause == HandshakePause.RESOURCE_METHOD) handshake.pause();
			return accepted(name, client -> {
				initialized.incrementAndGet();
				client.unicastEvent(event("initializer"));
			});
		}, new LifecycleObserver() {
			@Override public void willWriteResponse(ServerType serverType, Request request, ResourceMethod method,
					MarshaledResponse response) {
				if (pause == HandshakePause.BEFORE_RESPONSE) handshake.pause();
			}
			@Override public void didWriteResponse(ServerType serverType, Request request, ResourceMethod method,
					MarshaledResponse response, Duration duration) {
				if (pause == HandshakePause.AFTER_RESPONSE) handshake.pause();
			}
		});
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.open("handshaking")) {
				handshake.awaitEntered();
				long elected = fixture.server.terminateConnections(matches("handshaking"));
				if (pause == HandshakePause.AFTER_RESPONSE) {
					assertEquals(1L, elected, "Accepted heads make the connection an immediate target");
					assertAccepted(client);
					assertEquals(-1, client.getInputStream().read());
				} else {
					assertEquals(0L, elected, "Unpublished handshakes are counted only when a scan can see them");
					handshake.release();
					assertAccepted(client);
					assertEquals(-1, client.getInputStream().read());
				}
			} finally {
				handshake.release();
			}
			fixture.assertTermination("handshaking", APPLICATION_CANCELED);
			assertEquals(0, initialized.get());
			assertEquals(0L, fixture.broadcaster().getClientCount());
			assertTrue(fixture.writes.isEmpty(), fixture.writes::toString);
		});
	}

	@Test
	void livePreAndPostWriteTerminationFollowTheHandshakeContract() throws Exception {
		assertPreAndPostWriteTermination(true);
	}

	@Test
	void simulatedPreAndPostWriteTerminationFollowTheHandshakeContract() throws Exception {
		assertPreAndPostWriteTermination(false);
	}

	private static void assertPreAndPostWriteTermination(boolean live) throws Exception {
		ThreadLocal<String> requestScope = new ThreadLocal<>();
		AtomicReference<SseServer> server = new AtomicReference<>();
		List<Long> scanCounts = new CopyOnWriteArrayList<>();
		List<String> observedScopes = new CopyOnWriteArrayList<>(), established = new CopyOnWriteArrayList<>();
		AtomicInteger initializers = new AtomicInteger();
		Predicate<SseConnection> select = connection -> {
			observedScopes.add(viewer(connection).name() + "/" + requestScope.get());
			return true;
		};
		Fixture fixture = new Fixture(name -> {
			if (name.equals("pre-write"))
				scanCounts.add(server.get().terminateConnections(select));
			return accepted(name, client -> initializers.incrementAndGet());
		}, new LifecycleObserver() {
			@Override public void didWriteResponse(ServerType type, Request request, ResourceMethod method,
					MarshaledResponse response, Duration duration) {
				if (request.getQueryParameters().get("client").contains("post-write"))
					scanCounts.add(server.get().terminateConnections(select));
			}
			@Override public void didEstablishSseConnection(SseConnection connection) {
				established.add(viewer(connection).name() + "/" + Thread.currentThread().isInterrupted());
			}
		}, builder -> builder.requestInterceptor(new RequestInterceptor() {
			@Override public void wrapRequest(ServerType type, Request request, Consumer<Request> processor) {
				requestScope.set(request.getQueryParameters().get("client").getFirst());
				try {
					processor.accept(request);
				} finally {
					requestScope.remove();
				}
			}
		}));
		List<String> viewers = List.of("pre-write", "post-write");
		if (live) {
			Soklet.run(fixture.config, () -> {
				server.set(fixture.server);
				for (String viewer : viewers)
					try (Socket client = fixture.connect(viewer)) {
						assertEquals(-1, client.getInputStream().read());
						fixture.assertTermination(viewer, APPLICATION_CANCELED);
					}
			});
		} else {
			SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
				server.set(simulator.getSseServer().orElseThrow());
				for (String viewer : viewers) {
					Request request = Request.withPath(HttpMethod.GET, PATH.getPath())
							.queryParameters(Map.of("client", List.of(viewer))).build();
					var accepted = assertInstanceOf(SseRequestResult.HandshakeAccepted.class, simulator.performSseRequest(request));
					assertThrows(IllegalStateException.class, () -> accepted.registerEventConsumer(event -> {}));
					fixture.assertTermination(viewer, APPLICATION_CANCELED);
				}
			});
		}
		assertEquals(List.of(0L, 1L), scanCounts);
		assertEquals(List.of("pre-write/null", "post-write/post-write"), observedScopes);
		assertEquals(List.of("pre-write/false", "post-write/false"), established);
		assertEquals(0, initializers.get());
	}

	@Test
	void aResourceCanTerminateItsOwnHandshakeAfterItsRequestScopeExits() throws Exception {
		ThreadLocal<String> requestScope = new ThreadLocal<>();
		AtomicReference<Soklet> owner = new AtomicReference<>();
		AtomicReference<SseServer> server = new AtomicReference<>();
		AtomicReference<Long> scanCount = new AtomicReference<>();
		AtomicReference<String> scopeInHandler = new AtomicReference<>(), scopeInReplay = new AtomicReference<>();
		AtomicReference<SseConnection> selected = new AtomicReference<>();
		AtomicReference<Throwable> selfWait = new AtomicReference<>();
		AtomicBoolean initialized = new AtomicBoolean();
		RuntimeException predicateFailure = new IllegalArgumentException("deferred failure");
		Fixture fixture = new Fixture(name -> {
			scopeInHandler.set(requestScope.get());
			scanCount.set(server.get().terminateConnections(connection -> {
				selected.set(connection);
				scopeInReplay.set(requestScope.get());
				try {
					owner.get().awaitCoreShutdown();
				} catch (IllegalStateException | InterruptedException expected) {
					selfWait.set(expected);
				}
				throw predicateFailure;
			}));
			return accepted(name, client -> initialized.set(true));
		}, new LifecycleObserver() {}, builder -> builder.requestInterceptor(new RequestInterceptor() {
			@Override public void wrapRequest(ServerType type, Request request, Consumer<Request> processor) {
				requestScope.set("handshake transaction");
				try {
					processor.accept(request);
				} finally {
					requestScope.remove();
				}
			}
		}));
		server.set(fixture.server);
		try (SokletTestScope scope = SokletTestScope.of(Soklet.fromConfig(fixture.config))) {
			owner.set(scope.soklet());
			scope.soklet().start();
			try (Socket client = fixture.connect("own-handshake")) {
				assertEquals(-1, client.getInputStream().read());
				fixture.assertTermination("own-handshake", APPLICATION_CANCELED);
				assertEquals(0L, scanCount.get());
				assertEquals("handshake transaction", scopeInHandler.get());
				assertNull(scopeInReplay.get());
				assertInstanceOf(IllegalStateException.class, selfWait.get());
				assertFalse(initialized.get());
				assertTrue(fixture.writes.isEmpty());
				assertSame(fixture.signals.getFirst().connection(), selected.get());
				assertTrue(fixture.logs.stream().anyMatch(event -> event.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR
						&& sameInstance(event.getThrowable().orElse(null), predicateFailure)));
			}
		}
	}

	@Test
	void aScanDoesNotVisitMatchingConnectionsWhoseHandshakesBeginAfterItsCutoff() throws Exception {
		Gate scan = new Gate();
		AtomicBoolean first = new AtomicBoolean(true);
		Fixture fixture = new Fixture(new LifecycleObserver() {});
		Soklet.run(fixture.config, () -> {
			try (Socket oldOne = fixture.connect("old-one"); Socket oldTwo = fixture.connect("old-two")) {
				fixture.awaitClients(2);
				List<String> visited = new ArrayList<>();
				FutureTask<Long> termination = start(() -> fixture.server.terminateConnections(connection -> {
					visited.add(viewer(connection).name());
					if (first.getAndSet(false)) scan.pause();
					return true;
				}));
				try {
					scan.awaitEntered();
					try (Socket later = fixture.connect("later")) {
						fixture.awaitClients(3);
						scan.release();
						assertEquals(2L, termination.get(3, SECONDS));
						assertEquals(Set.of("old-one", "old-two"), Set.copyOf(visited));
						assertEquals(2, visited.size());
						assertEquals(-1, oldOne.getInputStream().read());
						assertEquals(-1, oldTwo.getInputStream().read());
						fixture.broadcaster().broadcastEvent(event("still-open"));
						assertEquals("data: still-open\n\n", readThrough(later, "\n\n"));
					}
				} finally {
					scan.release();
				}
				fixture.assertTermination("old-one", APPLICATION_CANCELED);
				fixture.assertTermination("old-two", APPLICATION_CANCELED);
			}
		});
	}

	@Test
	void racingHandshakesAndRevocationsPreventDeliveryAcrossPaths() throws Exception {
		int connections = 12;
		CountDownLatch handling = new CountDownLatch(connections);
		CountDownLatch scanning = new CountDownLatch(connections);
		Gate race = new Gate();
		Fixture fixture = new Fixture(name -> {
			handling.countDown();
			race.pause();
			return accepted(name, null);
		}, new LifecycleObserver() {});
		Soklet.run(fixture.config, () -> {
			List<Socket> sockets = new ArrayList<>();
			List<FutureTask<Long>> revocations = new ArrayList<>();
			try {
				for (int i = 0; i < connections; i++) {
					String viewer = "viewer-" + i;
					ResourcePath path = ResourcePath.fromPath("/termination/org-" + i);
					sockets.add(fixture.open(path, viewer));
					revocations.add(start(() -> {
						scanning.countDown();
						race.pause();
						long count = fixture.server.terminateConnections(connection -> path.equals(connection.getRequest().getResourcePath()));
						fixture.server.acquireBroadcaster(path).orElseThrow().broadcastEvent(event("after-revocation"));
						return count;
					}));
				}
				assertTrue(handling.await(3, SECONDS));
				assertTrue(scanning.await(3, SECONDS));
				race.release();
				for (FutureTask<Long> revocation : revocations) assertTrue(revocation.get(3, SECONDS) <= 1L);
				for (int i = 0; i < sockets.size(); i++) {
					Socket socket = sockets.get(i);
					assertAccepted(socket);
					assertEquals(-1, socket.getInputStream().read());
					fixture.assertTermination("viewer-" + i, APPLICATION_CANCELED);
				}
			} finally {
				race.release();
				for (Socket socket : sockets) socket.close();
			}
		});
	}

	@Test
	void terminationReleasesTheAcceptedConnectionFromTheRegistry() throws Exception {
		Fixture fixture = new Fixture(new LifecycleObserver() {});
		RegistryView registry = new RegistryView(fixture.server);
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("ending")) {
				fixture.awaitClients(1);
				assertEquals(new RegistryState(1, 0, 0), registry.snapshot());
				assertEquals(1L, fixture.server.terminateConnections(matches("ending")));
				assertEquals(-1, client.getInputStream().read());
				fixture.assertTermination("ending", APPLICATION_CANCELED);
				await(() -> fixture.server.getGlobalConnections().isEmpty());
				assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
			}
		});
	}

	@Test
	void predicatesAreReleasedWhenTheirLastEarlierHandshakeResolves() throws Exception {
		Gate older = new Gate();
		Gate younger = new Gate();
		Fixture fixture = new Fixture(name -> {
			(name.equals("older") ? older : younger).pause();
			return accepted(name, null);
		}, new LifecycleObserver() {});
		RegistryView registry = new RegistryView(fixture.server);
		List<String> oldPredicate = new CopyOnWriteArrayList<>();
		List<String> newPredicate = new CopyOnWriteArrayList<>();
		Soklet.run(fixture.config, () -> {
			try (Socket oldClient = fixture.open("older")) {
				older.awaitEntered();
				assertEquals(0L, fixture.server.terminateConnections(connection -> {
					oldPredicate.add(viewer(connection).name());
					return false;
				}));
				assertEquals(new RegistryState(0, 1, 1), registry.snapshot());
				try (Socket newClient = fixture.open("younger")) {
					younger.awaitEntered();
					assertEquals(0L, fixture.server.terminateConnections(connection -> {
						newPredicate.add(viewer(connection).name());
						return false;
					}));
					assertEquals(new RegistryState(0, 2, 2), registry.snapshot());
					older.release();
					assertAccepted(oldClient);
					fixture.awaitClients(1);
					assertEquals(new RegistryState(1, 1, 1), registry.snapshot());
					assertEquals(List.of("older"), oldPredicate);
					assertEquals(List.of("older"), newPredicate);
					younger.release();
					assertAccepted(newClient);
					fixture.awaitClients(2);
					assertEquals(new RegistryState(2, 0, 0), registry.snapshot());
					assertEquals(List.of("older"), oldPredicate);
					assertEquals(List.of("older", "younger"), newPredicate);
				}
			} finally {
				older.release();
				younger.release();
			}
		});
	}

	@Test
	void cancelingAfterTheHeadReleasesDeferredPredicatesWhileThePostWriteObserverIsBlocked() throws Exception {
		Gate resource = new Gate(), postWrite = new Gate();
		AtomicInteger evaluations = new AtomicInteger();
		Fixture fixture = new Fixture(name -> {
			resource.pause();
			return accepted(name, null);
		}, new LifecycleObserver() {
			@Override public void didWriteResponse(ServerType type, Request request, ResourceMethod method,
					MarshaledResponse response, Duration duration) {
				postWrite.pause();
			}
		});
		RegistryView registry = new RegistryView(fixture.server);
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.open("blocked")) {
				resource.awaitEntered();
				assertEquals(0L, fixture.server.terminateConnections(connection -> {
					evaluations.incrementAndGet();
					return true;
				}));
				resource.release();
				postWrite.awaitEntered();
				assertAccepted(client);
				Object target;
				synchronized (registry.lock) {
					target = registry.accepted.values().iterator().next();
					assertEquals(1, ((List<?>) fieldValue(target, "deferred")).size());
				}
				assertEquals(1L, fixture.server.terminateConnections(matches("blocked")));
				assertEquals(-1, client.getInputStream().read());
				synchronized (registry.lock) {
					assertTrue(((List<?>) fieldValue(target, "deferred")).isEmpty());
				}
				postWrite.release();
				fixture.assertTermination("blocked", APPLICATION_CANCELED);
				assertEquals(0, evaluations.get());
			} finally {
				resource.release();
				postWrite.release();
			}
		});
	}

	@Test
	void replaysOnlyNewerRulesInTheOrderTheirScansStarted() throws Exception {
		var registry = new SseTerminationRegistry(event -> fail(event.getMessage()));
		var coordinator = new StreamLifecycleCoordinator(1, 1, Duration.ofSeconds(1), failure -> fail(failure));
		List<String> evaluated = new ArrayList<>();
		try (var oldest = registry.beginHandshake()) {
			registry.terminateConnections(connection -> {
				evaluated.add("before");
				return false;
			});
			try (var current = registry.beginHandshake()) {
				for (String name : List.of("first", "second", "third")) {
					registry.terminateConnections(connection -> {
						evaluated.add(name);
						return false;
					});
				}
				var method = ResourceMethodResolver.fromClasses(Set.of(Resource.class)).getResourceMethods().iterator().next();
				var snapshot = new SseConnectionSnapshot(Request.withPath(HttpMethod.GET, "/termination/org").build(),
						method, Instant.EPOCH, null);
				var lifecycle = new ManagedSseLifecycle(coordinator.tryReserve(), () -> registry.remove(snapshot));
				current.accept(snapshot, lifecycle).run();
				assertEquals(List.of("first", "second", "third"), evaluated);
			}
		} finally {
			coordinator.force();
			assertTrue(coordinator.awaitTermination(System.nanoTime() + SECONDS.toNanos(3)));
		}
	}

	@Test
	void aYoungerHandshakeResolvingFirstDoesNotReplayTheRuleAtItsStartingSequence() throws Exception {
		Gate older = new Gate(), younger = new Gate();
		Fixture fixture = new Fixture(name -> {
			(name.equals("older") ? older : younger).pause();
			return accepted(name, null);
		}, new LifecycleObserver() {});
		List<String> first = new CopyOnWriteArrayList<>(), second = new CopyOnWriteArrayList<>();
		Soklet.run(fixture.config, () -> {
			try (Socket oldClient = fixture.open("older")) {
				older.awaitEntered();
				assertEquals(0L, fixture.server.terminateConnections(connection -> {
					first.add(viewer(connection).name());
					return true;
				}));
				try (Socket newClient = fixture.open("younger")) {
					younger.awaitEntered();
					assertEquals(0L, fixture.server.terminateConnections(connection -> {
						second.add(viewer(connection).name());
						return false;
					}));
					younger.release();
					assertAccepted(newClient);
					fixture.awaitClients(1);
					assertTrue(first.isEmpty());
					assertEquals(List.of("younger"), second);
					older.release();
					assertAccepted(oldClient);
					assertEquals(-1, oldClient.getInputStream().read());
					fixture.assertTermination("older", APPLICATION_CANCELED);
					assertEquals(List.of("older"), first);
					fixture.broadcaster().broadcastEvent(event("still open"));
					assertEquals("data: still open\n\n", readThrough(newClient, "\n\n"));
				}
			} finally {
				older.release();
				younger.release();
			}
		});
	}

	@Test
	void publishingAnAlreadyClosedStreamDoesNotRetainTheConnectionOrRunDeferredRules() throws Exception {
		Fixture fixture = new Fixture(new LifecycleObserver() {});
		RegistryView registry = new RegistryView(fixture.server);
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("peer")) {
				fixture.awaitClients(1);
				Object active = fixture.server.getGlobalConnections().keySet().iterator().next();
				ManagedSseLifecycle lifecycle = (ManagedSseLifecycle) fieldValue(active, "lifecycle");
				SseConnection snapshot = (SseConnection) fieldValue(active, "snapshot");
				client.close();
				fixture.assertTermination("peer", StreamTerminationReason.CLIENT_DISCONNECTED);
				// The peer-close monitor can win after the response head and before registry publication.
				SseTerminationRegistry control = (SseTerminationRegistry) fieldValue(fixture.server, "terminationRegistry");
				try (var handshake = control.beginHandshake()) {
					AtomicInteger calls = new AtomicInteger();
					control.terminateConnections(connection -> { calls.incrementAndGet(); return true; });
					handshake.accept(snapshot, lifecycle).run();
					assertEquals(0, calls.get());
					assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
				}
				try (var retired = control.beginHandshake()) {
					retired.close();
					retired.accept(snapshot, lifecycle).run();
					assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
				}
			}
		});
	}

	@Test
	void forcedClosureReleasesRulesWhileTheResourceHandlerIsStillBlocked() throws Exception {
		Gate handler = new Gate();
		Fixture fixture = new Fixture(name -> {
			handler.pause();
			return accepted(name, null);
		}, new LifecycleObserver() {}, builder -> builder.lifecyclePolicy(LifecyclePolicy.builder()
				.gracefulShutdownTimeout(Duration.ofMillis(100)).forcedShutdownTimeout(Duration.ofSeconds(5)).build()));
		RegistryView registry = new RegistryView(fixture.server);
		try (SokletTestScope scope = SokletTestScope.of(Soklet.fromConfig(fixture.config))) {
			scope.soklet().start();
			try (Socket client = fixture.open("pending")) {
				handler.awaitEntered();
				assertEquals(0L, fixture.server.terminateConnections(matches("pending")));
				assertEquals(new RegistryState(0, 1, 1), registry.snapshot());
				scope.soklet().requestShutdown();
				assertEquals(-1, client.getInputStream().read());
				assertTrue(handler.interrupted.await(3, SECONDS));
				assertEquals(1, handler.released.getCount());
				assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
				assertEquals(0L, fixture.server.terminateConnections(matches("pending")));
				assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
			} finally {
				handler.release();
			}
		}
	}

	@Test
	void aTimedOutHandshakeReleasesItsPredicateBeforeTheHandlerReturns() throws Exception {
		Gate handler = new Gate();
		Fixture fixture = new Fixture(name -> {
			handler.pause();
			return accepted(name, null);
		}, new LifecycleObserver() {});
		RegistryView registry = new RegistryView(fixture.server);
		AtomicInteger evaluations = new AtomicInteger();
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.open("timed-out")) {
				handler.awaitEntered();
				assertEquals(0L, fixture.server.terminateConnections(connection -> {
					evaluations.incrementAndGet();
					return true;
				}));
				assertEquals(new RegistryState(0, 1, 1), registry.snapshot());
				fireHandshakeTimeout(fixture.server);
				assertTrue(readThrough(client, "\r\n\r\n").startsWith("HTTP/1.1 503 "));
				assertTrue(handler.interrupted.await(3, SECONDS));
				assertEquals(1L, handler.released.getCount());
				assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
				assertEquals(0, evaluations.get());
			} finally {
				handler.release();
			}
		});
	}

	@Test
	void throwingPredicatesCloseOnlyAffectedConnectionsAndLogOneScanFailure() throws Exception {
		Fixture fixture = new Fixture(new LifecycleObserver() {});
		List<RuntimeException> thrown = new CopyOnWriteArrayList<>();
		String sensitive = "sensitive predicate detail";
		Soklet.run(fixture.config, () -> {
			try (Socket first = fixture.connect("affected-one"); Socket second = fixture.connect("affected-two");
					Socket surviving = fixture.connect("surviving")) {
				fixture.awaitClients(3);
				assertEquals(2L, fixture.server.terminateConnections(connection -> {
					String viewer = viewer(connection).name();
					if (!viewer.startsWith("affected-")) return false;
					RuntimeException predicateFailure = thrown.isEmpty()
							? new IllegalStateException(sensitive + " " + viewer)
							: new ClassCastException(sensitive + " " + viewer);
					thrown.add(predicateFailure);
					throw predicateFailure;
				}));
				assertEquals(-1, first.getInputStream().read());
				assertEquals(-1, second.getInputStream().read());
				fixture.assertTermination("affected-one", APPLICATION_CANCELED);
				fixture.assertTermination("affected-two", APPLICATION_CANCELED);
				fixture.broadcaster().broadcastEvent(event("still-open"));
				assertEquals("data: still-open\n\n", readThrough(surviving, "\n\n"));
				List<LogEvent> failures = fixture.logs.stream()
						.filter(log -> log.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR).toList();
				assertEquals(1, failures.size());
				assertEquals(2, thrown.size());
				LogEvent failure = failures.getFirst();
				assertTrue(failure.getMessage().contains("2 connection"), failure::getMessage);
				assertFalse(failure.getMessage().contains("affected-"), failure::getMessage);
				assertFalse(failure.getMessage().contains(sensitive), failure::getMessage);
				assertTrue(failure.getRequest().isEmpty());
				assertTrue(failure.getResourceMethod().isEmpty());
				assertTrue(failure.getMarshaledResponse().isEmpty());
				// As with broadcast generation failures, the original exception is the cause.
				assertSame(thrown.getFirst(), failure.getThrowable().orElseThrow());
			}
		});
	}

	@Test
	void competingApplicationCallsElectExactlyOneOutcome() throws Exception {
		Fixture fixture = new Fixture(new LifecycleObserver() {});
		Gate election = new Gate();
		CountDownLatch arrived = new CountDownLatch(4);
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("shared")) {
				fixture.awaitClients(1);
				List<FutureTask<Long>> calls = new ArrayList<>();
				try {
					for (int i = 0; i < 4; i++) {
						calls.add(start(() -> fixture.server.terminateConnections(connection -> {
							arrived.countDown();
							election.pause();
							return true;
						})));
					}
					assertTrue(arrived.await(3, SECONDS), "Parallel calls did not reach their predicates");
					election.release();
					long count = 0;
					for (FutureTask<Long> call : calls) count += call.get(3, SECONDS);
					assertEquals(1L, count);
					assertEquals(-1, client.getInputStream().read());
					fixture.assertTermination("shared", APPLICATION_CANCELED);
				} finally {
					election.release();
				}
			}
		});
	}

	@Test
	void anEarlierPeerDisconnectBeatsAnApplicationCall() throws Exception {
		assertEarlierTerminalElection(StreamTerminationReason.CLIENT_DISCONNECTED);
	}

	@Test
	void earlierBackpressureBeatsAnApplicationCall() throws Exception {
		assertEarlierTerminalElection(StreamTerminationReason.BACKPRESSURE);
	}

	@Test
	void earlierShutdownBeatsAnApplicationCall() throws Exception {
		assertEarlierTerminalElection(StreamTerminationReason.SERVER_STOPPING);
	}

	private static void assertEarlierTerminalElection(StreamTerminationReason winner) throws Exception {
		Gate writer = new Gate();
		Gate scan = new Gate();
		Fixture fixture = new Fixture(new LifecycleObserver() {
			@Override public void willWriteSseEvent(SseConnection connection, SseEvent event) { writer.pause(); }
		});
		try (SokletTestScope scope = SokletTestScope.of(Soklet.fromConfig(fixture.config))) {
			Soklet soklet = scope.soklet();
			soklet.start();
			try (Socket client = fixture.connect("competing")) {
				fixture.awaitClients(1);
				SseBroadcaster broadcaster = fixture.broadcaster();
				broadcaster.broadcastEvent(event("writer-gate"));
				writer.awaitEntered();
				FutureTask<Long> termination = start(() -> fixture.server.terminateConnections(connection -> {
					scan.pause();
					return true;
				}));
				scan.awaitEntered();
				switch (winner) {
					case CLIENT_DISCONNECTED -> client.close();
					case BACKPRESSURE -> {
						for (int i = 0; i <= QUEUE_CAPACITY; i++) broadcaster.broadcastEvent(event("queued"));
						assertEquals(-1, client.getInputStream().read());
					}
					case SERVER_STOPPING -> {
						soklet.requestShutdown();
						assertEquals(-1, client.getInputStream().read());
					}
					default -> fail("Unexpected winning reason " + winner);
				}
				writer.release();
				fixture.assertTermination("competing", winner);
				scan.release();
				assertEquals(0L, termination.get(3, SECONDS));
			} finally {
				writer.release();
				scan.release();
			}
		}
	}

	@Test
	void aFailedPublicationAfterTheResponseHeadEndsTheStreamWithoutActivatingIt() throws Exception {
		AtomicReference<RegistryView> registry = new AtomicReference<>();
		AtomicBoolean initialized = new AtomicBoolean();
		Fixture fixture = new Fixture(name -> accepted(name, client -> {
			initialized.set(true);
			client.unicastEvent(event("untracked"));
		}), new LifecycleObserver() {
			@Override public void willWriteResponse(ServerType type, Request request, ResourceMethod method, MarshaledResponse response) {
				// Fault injection at the handoff: retire the token while the stream is still open.
				RegistryView state = registry.get();
				synchronized (state.lock) {
					((SseTerminationRegistry.Handshake) state.unpublished.iterator().next()).close();
				}
			}
		});
		registry.set(new RegistryView(fixture.server));
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.connect("publication")) {
				assertEquals(-1, client.getInputStream().read());
				fixture.assertTermination("publication", StreamTerminationReason.INTERNAL_ERROR);
				Throwable cause = fixture.signals.getLast().termination().getCause().orElseThrow();
				assertInstanceOf(IllegalStateException.class, cause);
				assertEquals("The SSE handshake is already resolved", cause.getMessage());
				assertEquals(List.of(cause), fixture.logs.stream()
						.filter(log -> log.getMessage().equals("Unable to publish accepted SSE connection"))
						.map(log -> log.getThrowable().orElseThrow()).toList());
				assertFalse(initialized.get());
				assertTrue(fixture.writes.isEmpty());
				fixture.awaitClients(0);
				assertEquals(new RegistryState(0, 0, 0), registry.get().snapshot());
			}
		});
	}

	@Test
	void forcedCloseBeforeTheApplicationPhaseReportsOneRejectionWithoutInvokingTheResource() throws Exception {
		Gate queuedWorker = new Gate();
		AtomicBoolean resourceInvoked = new AtomicBoolean();
		CountDownLatch taskFinished = new CountDownLatch(1);
		record Failure(Request request, ResourceMethod method, SseConnection.HandshakeFailureReason reason, Throwable cause) {}
		List<Failure> observed = new CopyOnWriteArrayList<>();
		List<Failure> collected = new CopyOnWriteArrayList<>();
		Fixture fixture = new Fixture(name -> {
			resourceInvoked.set(true);
			return accepted(name, null);
		}, new LifecycleObserver() {
			@Override public void didFailToEstablishSseConnection(Request request, ResourceMethod method,
					SseConnection.HandshakeFailureReason reason, Throwable cause) {
				observed.add(new Failure(request, method, reason, cause));
			}
		}, builder -> builder.metricsCollector(new MetricsCollector() {
			@Override public void didFailToEstablishSseConnection(Request request, ResourceMethod method,
					SseConnection.HandshakeFailureReason reason, Throwable cause) {
				collected.add(new Failure(request, method, reason, cause));
			}
		}), server -> server.requestHandlerExecutorServiceSupplier(() ->
				new ThreadPoolExecutor(1, 1, 0, SECONDS, new LinkedBlockingQueue<>()) {
					@Override protected void beforeExecute(Thread worker, Runnable task) { queuedWorker.pause(); }
					@Override protected void afterExecute(Runnable task, Throwable failure) { taskFinished.countDown(); }
				}));
		RegistryView registry = new RegistryView(fixture.server);
		Soklet.run(fixture.config, () -> {
			try (Socket client = fixture.open("retired")) {
				queuedWorker.awaitEntered();
				// Deliver the forced transport retirement alone. A full server shutdown also closes
				// application admission, which could mask a closed-socket check missing in this task.
				Map<?, ?> pending = (Map<?, ?>) fieldValue(fixture.server, "activeHandshakes");
				assertEquals(1, pending.size());
				Method force = DefaultSseServer.class.getDeclaredMethod("closePendingHandshake", SocketChannel.class);
				force.setAccessible(true);
				force.invoke(fixture.server, pending.keySet().iterator().next());
				assertEquals(-1, client.getInputStream().read());
			} finally {
				queuedWorker.release();
			}
			assertTrue(taskFinished.await(3, SECONDS));
			assertFalse(resourceInvoked.get());
			assertEquals(1, observed.size());
			Failure failure = observed.getFirst();
			assertEquals(PATH.getPath() + "?client=retired", failure.request().getRawPathAndQuery());
			assertEquals(Resource.class.getMethod("events", Request.class), failure.method().getMethod());
			assertEquals(SseConnection.HandshakeFailureReason.HANDSHAKE_REJECTED, failure.reason());
			assertNull(failure.cause());
			assertEquals(observed, collected);
			assertTrue(fixture.signals.isEmpty());
			assertEquals(new RegistryState(0, 0, 0), registry.snapshot());
		});
	}

	@Test
	void aHandshakeTimeoutThatReachesDeliveryAfterForcedTeardownLeavesTheReportToTheWorker() throws Exception {
		AtomicReference<DefaultSseServer> server = new AtomicReference<>();
		CountDownLatch resourceEntered = new CountDownLatch(1);
		AtomicReference<Exception> lateTimeoutFailure = new AtomicReference<>();
		record Failure(Request request, ResourceMethod method, SseConnection.HandshakeFailureReason reason, Throwable cause) {}
		List<Failure> observed = new CopyOnWriteArrayList<>();
		List<Failure> collected = new CopyOnWriteArrayList<>();
		Fixture fixture = new Fixture(name -> {
			boolean forcedInterrupt = false;
			try {
				Callable<Void> lateTimeout = captureHandshakeTimeout(server.get());
				resourceEntered.countDown();
				// Hold the parsed handshake until forced teardown has stopped the timeout writer executor.
				long deadline = System.nanoTime() + SECONDS.toNanos(5);
				while (server.get().getConnectionExecutorService().map(executor -> !executor.isShutdown()).orElse(false)
						&& System.nanoTime() < deadline) {
					try { Thread.sleep(5); }
					catch (InterruptedException expected) { forcedInterrupt = true; }
				}
				// A timer bucket detached before teardown can still reach delivery after it.
				lateTimeout.call();
			} catch (Exception failure) {
				lateTimeoutFailure.set(failure);
			}
			if (forcedInterrupt) Thread.currentThread().interrupt();
			return accepted(name, null);
		}, new LifecycleObserver() {
			@Override public void didFailToEstablishSseConnection(Request request, ResourceMethod method,
					SseConnection.HandshakeFailureReason reason, Throwable cause) {
				observed.add(new Failure(request, method, reason, cause));
			}
		}, builder -> builder.lifecyclePolicy(LifecyclePolicy.builder().gracefulShutdownTimeout(Duration.ofMillis(100))
				.forcedShutdownTimeout(Duration.ofSeconds(5)).build()).metricsCollector(new MetricsCollector() {
			@Override public void didFailToEstablishSseConnection(Request request, ResourceMethod method,
					SseConnection.HandshakeFailureReason reason, Throwable cause) {
				collected.add(new Failure(request, method, reason, cause));
			}
		}));
		server.set(fixture.server);
		AtomicReference<Socket> client = new AtomicReference<>();
		ShutdownResult result;
		try {
			result = Soklet.run(fixture.config, () -> {
				client.set(fixture.open("late-timeout"));
				assertTrue(resourceEntered.await(3, SECONDS));
			});
			assertEquals(-1, client.get().getInputStream().read());
		} finally {
			if (client.get() != null) client.get().close();
		}
		assertNull(lateTimeoutFailure.get());
		assertEquals(ShutdownDisposition.FORCED, result.getShutdownDisposition());
		assertTrue(result.isComplete());
		assertEquals(1, observed.size(), observed::toString);
		Failure failure = observed.getFirst();
		assertEquals(PATH.getPath() + "?client=late-timeout", failure.request().getRawPathAndQuery());
		assertEquals(Resource.class.getMethod("events", Request.class), failure.method().getMethod());
		// The fenced timeout never claims the response, so the worker reports its routine closed write.
		assertEquals(SseConnection.HandshakeFailureReason.HANDSHAKE_REJECTED, failure.reason());
		assertInstanceOf(ClosedChannelException.class, failure.cause());
		assertEquals(observed, collected);
		assertTrue(fixture.signals.isEmpty());
		assertTrue(fixture.logs.stream().noneMatch(log -> log.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR),
				fixture.logs::toString);
	}

	@Test
	void initializerInterruptsEndBeforeObserversAndObserverInterruptsEndBeforeTheWorkerIsReused() throws Exception {
		List<String> callbacks = new CopyOnWriteArrayList<>();
		List<Boolean> taskInterrupts = new CopyOnWriteArrayList<>();
		InterruptedException failure = new InterruptedException("application failed");
		Fixture fixture = new Fixture(name -> accepted(name, client -> {
			if (name.equals("first")) {
				Thread.currentThread().interrupt();
				throw failure;
			}
			client.unicastEvent(event("healthy"));
		}), new LifecycleObserver() {
			private void observe(SseConnection connection, String phase) {
				if (matches("first").test(connection))
					callbacks.add(phase + "/" + Thread.currentThread().isInterrupted());
			}
			@Override public void didEstablishSseConnection(SseConnection connection) { observe(connection, "establish"); }
			@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
				observe(connection, "will terminate");
			}
			@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
				observe(connection, "did terminate");
				if (matches("first").test(connection)) Thread.currentThread().interrupt();
			}
		}, builder -> {}, server -> server.requestHandlerExecutorServiceSupplier(() ->
				new ThreadPoolExecutor(1, 1, 0, SECONDS, new LinkedBlockingQueue<>()) {
					@Override protected void afterExecute(Runnable task, Throwable throwable) {
						taskInterrupts.add(Thread.currentThread().isInterrupted());
					}
				}));
		Soklet.run(fixture.config, () -> {
			try (Socket first = fixture.connect("first")) {
				assertEquals(-1, first.getInputStream().read());
				fixture.assertTermination("first", StreamTerminationReason.PRODUCER_FAILED);
				assertSame(failure, fixture.signals.getLast().termination().getCause().orElseThrow());
				assertEquals(List.of("establish/false", "will terminate/false", "did terminate/false"), callbacks);
				await(() -> !taskInterrupts.isEmpty());
				assertEquals(List.of(false), taskInterrupts);
			}
			try (Socket next = fixture.connect("next")) {
				assertEquals("data: healthy\n\n", readThrough(next, "\n\n"));
			}
		});
	}

	@Test
	void liveLosingInitializerFailuresPreserveTheWinnerAndOnlyReportIndependentFailures() throws Exception {
		assertLosingInitializerFailures(true);
	}

	@Test
	void simulatedLosingInitializerFailuresPreserveTheWinnerAndOnlyReportIndependentFailures() throws Exception {
		assertLosingInitializerFailures(false);
	}

	private static void assertLosingInitializerFailures(boolean live) throws Exception {
		AtomicReference<SseServer> server = new AtomicReference<>();
		NullPointerException unexpected = new NullPointerException("independent bug");
		IllegalStateException state = new IllegalStateException("application state");
		java.net.SocketTimeoutException timeout = new java.net.SocketTimeoutException("backend read timed out");
		AssertionError assertion = new AssertionError("initializer assertion");
		OutOfMemoryError fatal = new OutOfMemoryError("test exception");
		List<Long> elections = new CopyOnWriteArrayList<>();
		ResourcePath wrappedPath = ResourcePath.fromPath("/termination/rewritten");
		Fixture fixture = new Fixture(name -> accepted(name, client -> {
			elections.add(server.get().terminateConnections(matches(name)));
			switch (name) {
				case "bug" -> throw unexpected;
				case "state" -> throw state;
				case "timeout" -> throw timeout;
				case "assertion" -> throw assertion;
				case "fatal" -> throw fatal;
				case "interrupted" -> throw new IllegalStateException(new InterruptedException());
				case "unicaster" -> client.unicastEvent(event("too late"));
				default -> throw new AssertionError(name);
			}
		}), new LifecycleObserver() {}, builder -> builder.requestInterceptor(new RequestInterceptor() {
			@Override public void wrapRequest(ServerType type, Request request, Consumer<Request> processor) {
				processor.accept(request.copy().path(wrappedPath.getPath()).finish());
			}
		}));
		List<String> cases = List.of("bug", "state", "timeout", "assertion", "fatal", "interrupted", "unicaster");
		if (live) {
			Soklet.run(fixture.config, () -> {
				server.set(fixture.server);
				for (String name : cases)
					try (Socket client = fixture.connect(name)) {
						assertEquals(-1, client.getInputStream().read());
						fixture.assertTermination(name, APPLICATION_CANCELED);
					}
			});
		} else {
			SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
				server.set(simulator.getSseServer().orElseThrow());
				for (String name : cases) {
					var accepted = assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
							simulator.performSseRequest(simulatedRequest(name)));
					assertThrows(IllegalStateException.class, () -> accepted.registerEventConsumer(event -> {}));
					fixture.assertTermination(name, APPLICATION_CANCELED);
				}
			});
		}
		assertEquals(java.util.Collections.nCopies(cases.size(), 1L), elections);
		assertTrue(fixture.writes.isEmpty());
		List<LogEvent> diagnostics = fixture.logs.stream()
				.filter(log -> log.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR
						&& log.getMessage().equals("SSE initializer failed after stream termination"))
				.toList();
		List<Throwable> reported = diagnostics.stream().map(log -> log.getThrowable().orElseThrow()).toList();
		assertEquals(5, reported.size(), reported::toString);
		assertTrue(reported.containsAll(List.of(unexpected, state, timeout, assertion, fatal)), reported::toString);
		for (LogEvent log : diagnostics) {
			Request request = log.getRequest().orElseThrow();
			assertEquals(wrappedPath, request.getResourcePath());
			assertTrue(fixture.signals.stream().anyMatch(signal -> signal.connection().getRequest() == request
					&& signal.connection().getResourceMethod() == log.getResourceMethod().orElseThrow()));
		}
	}

	private static Request simulatedRequest(String name) {
		return Request.withPath(HttpMethod.GET, PATH.getPath()).queryParameters(Map.of("client", List.of(name))).build();
	}

	@Test
	void liveReplacementCanDistinguishEqualContextsByIdentityAndKeepTheNewStream() throws Exception {
		assertReplacementKept(true);
	}

	@Test
	void simulatedReplacementCanDistinguishEqualContextsByIdentityAndKeepTheNewStream() throws Exception {
		assertReplacementKept(false);
	}

	private static void assertReplacementKept(boolean live) throws Exception {
		AtomicReference<SseServer> server = new AtomicReference<>();
		List<Long> elections = new CopyOnWriteArrayList<>();
		List<SseConnection> selected = new CopyOnWriteArrayList<>();
		Fixture fixture = new Fixture(name -> {
			Viewer mine = new Viewer("same-user");
			if (name.equals("new"))
				elections.add(server.get().terminateConnections(connection -> {
					selected.add(connection);
					return viewer(connection).equals(mine) && !sameInstance(viewer(connection), mine);
				}));
			return SseHandshakeResult.Accepted.builder().clientContext(mine).build();
		}, new LifecycleObserver() {});
		if (live) {
			Soklet.run(fixture.config, () -> {
				server.set(fixture.server);
				try (Socket old = fixture.connect("old")) {
					fixture.awaitClients(1);
					try (Socket replacement = fixture.connect("new")) {
						assertEquals(-1, old.getInputStream().read());
						fixture.awaitClients(1);
						fixture.broadcaster().broadcastEvent(event("for replacement"));
						assertEquals("data: for replacement\n\n", readThrough(replacement, "\n\n"));
					}
				}
			});
		} else {
			SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
				server.set(simulator.getSseServer().orElseThrow());
				var old = assertInstanceOf(SseRequestResult.HandshakeAccepted.class, simulator.performSseRequest(simulatedRequest("old")));
				var replacement = assertInstanceOf(SseRequestResult.HandshakeAccepted.class, simulator.performSseRequest(simulatedRequest("new")));
				assertThrows(IllegalStateException.class, () -> old.registerEventConsumer(event -> {}));
				List<String> received = new ArrayList<>();
				replacement.registerEventConsumer(event -> received.add(event.getData().orElseThrow()));
				server.get().acquireBroadcaster(PATH).orElseThrow().broadcastEvent(event("for replacement"));
				assertEquals(List.of("for replacement"), received);
			});
		}
		assertEquals(List.of(1L), elections);
		List<SseConnection> established = fixture.signals.stream().filter(signal -> signal.phase().equals("established"))
				.map(Signal::connection).toList();
		assertEquals(2, established.size());
		assertEquals(2, selected.size());
		assertSame(established.getFirst(), selected.getFirst(), "Immediate target");
		assertSame(established.getLast(), selected.getLast(), "Deferred target");
		assertEquals(viewer(selected.getFirst()), viewer(selected.getLast()));
		assertNotSame(viewer(selected.getFirst()), viewer(selected.getLast()));
	}

	@Test
	void terminationOnAnIdleServerDoesNotInvokeThePredicate() throws Exception {
		Fixture fixture = new Fixture(new LifecycleObserver() {});
		AtomicInteger evaluations = new AtomicInteger();
		Predicate<SseConnection> all = connection -> { evaluations.incrementAndGet(); return true; };
		assertEquals(0L, fixture.server.terminateConnections(all));
		Soklet.run(fixture.config, () -> {});
		assertEquals(0L, fixture.server.terminateConnections(all));
		assertEquals(0, evaluations.get());
	}

	private static SseEvent event(String data) { return SseEvent.withData(data).build(); }

	private static Predicate<SseConnection> matches(String name) {
		return connection -> connection.getClientContext(Viewer.class).filter(viewer -> viewer.name().equals(name)).isPresent();
	}

	private static Viewer viewer(SseConnection connection) { return connection.getClientContext(Viewer.class).orElseThrow(); }

	private static SseHandshakeResult.Accepted accepted(String name, SseClientInitializer initializer) {
		return SseHandshakeResult.Accepted.builder().clientContext(new Viewer(name)).clientInitializer(initializer).build();
	}

	private static void assertAccepted(Socket socket) throws Exception {
		String response = readThrough(socket, "\r\n\r\n");
		assertTrue(response.startsWith("HTTP/1.1 200 "), response);
	}

	private static String readThrough(Socket socket, String delimiter) throws Exception {
		StringBuilder received = new StringBuilder();
		for (int value; (value = socket.getInputStream().read()) >= 0; ) {
			received.append((char) value);
			if (received.toString().endsWith(delimiter)) return received.toString();
		}
		return fail("Socket closed before " + delimiter + ": " + received);
	}

	private static void await(BooleanSupplier condition) throws Exception {
		long deadline = System.nanoTime() + SECONDS.toNanos(3);
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
		assertTrue(condition.getAsBoolean(), "Condition did not become true");
	}

	private static boolean isBlockedOn(Thread thread, Object monitor) {
		ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
		return info != null && info.getThreadState() == Thread.State.BLOCKED
				&& info.getLockOwnerId() == Thread.currentThread().threadId()
				&& info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
	}

	private static void fireHandshakeTimeout(DefaultSseServer server) throws Exception {
		captureHandshakeTimeout(server).call();
	}

	private static Callable<Void> captureHandshakeTimeout(DefaultSseServer server) throws ReflectiveOperationException {
		// Deliver the existing deadline action without racing its wall-clock timer.
		Map<?, ?> handshakes = (Map<?, ?>) fieldValue(server, "activeHandshakes");
		assertEquals(1, handshakes.size());
		Map.Entry<?, ?> handshake = handshakes.entrySet().iterator().next();
		Object channel = handshake.getKey();
		Object context = fieldValue(handshake.getValue(), "context");
		Method timeout = DefaultSseServer.class.getDeclaredMethod("handleHandshakeTimeout", SocketChannel.class, context.getClass());
		timeout.setAccessible(true);
		return () -> {
			timeout.invoke(server, channel, context);
			return null;
		};
	}

	private static Object fieldValue(Object owner, String name) throws ReflectiveOperationException {
		Field field = owner.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(owner);
	}

	private static <T> FutureTask<T> start(Callable<T> task) {
		FutureTask<T> future = new FutureTask<>(task);
		Thread.ofVirtual().start(future);
		return future;
	}

	private static final class Gate {
		final CountDownLatch entered = new CountDownLatch(1);
		final CountDownLatch released = new CountDownLatch(1);
		final CountDownLatch interrupted = new CountDownLatch(1);

		void pause() {
			entered.countDown();
			boolean restoreInterrupt = false;
			for (;;) {
				try {
					released.await();
					break;
				} catch (InterruptedException failure) {
					restoreInterrupt = true;
					interrupted.countDown();
				}
			}
			if (restoreInterrupt) Thread.currentThread().interrupt();
		}

		void awaitEntered() throws InterruptedException { assertTrue(entered.await(3, SECONDS), "Blocked phase was not reached"); }
		void release() { released.countDown(); }
	}

	private record Viewer(String name) {}
	private record Signal(SseConnection connection, String phase, StreamTermination termination) {}
	private record Write(String client, String description, Throwable failure) {}
	private record Broadcast(boolean comment, int attempted, int enqueued, int dropped) {}
	private record RegistryState(int accepted, int unpublished, int retainedRules) {}

	private static final class RegistryView {
		final Object lock;
		private final Map<?, ?> accepted;
		private final Collection<?> unpublished;
		private final Collection<?> retainedRules;

		RegistryView(DefaultSseServer server) throws ReflectiveOperationException {
			Object registry = fieldValue(server, "terminationRegistry");
			this.lock = fieldValue(registry, "lock");
			this.accepted = (Map<?, ?>) fieldValue(registry, "accepted");
			this.unpublished = (Collection<?>) fieldValue(registry, "unpublished");
			this.retainedRules = (Collection<?>) fieldValue(registry, "retainedRules");
		}

		RegistryState snapshot() {
			synchronized (this.lock) {
				return new RegistryState(this.accepted.size(), this.unpublished.size(), this.retainedRules.size());
			}
		}
	}

	private static final class Fixture {
		final int port = findFreePort();
		final DefaultSseServer server;
		final List<Signal> signals = new CopyOnWriteArrayList<>();
		final List<Signal> metricSignals = new CopyOnWriteArrayList<>();
		final List<Write> writes = new CopyOnWriteArrayList<>();
		final List<Broadcast> broadcasts = new CopyOnWriteArrayList<>();
		final List<MetricsCollector.TransportFailureReason> transportFailures = new CopyOnWriteArrayList<>();
		final List<LogEvent> logs = new CopyOnWriteArrayList<>();
		final SokletConfig config;

		Fixture(LifecycleObserver hooks) throws Exception { this(name -> accepted(name, null), hooks); }

		Fixture(Function<String, SseHandshakeResult.Accepted> handshake, LifecycleObserver hooks) throws Exception {
			this(handshake, hooks, builder -> {});
		}

		Fixture(Function<String, SseHandshakeResult.Accepted> handshake, LifecycleObserver hooks,
				Consumer<SokletConfig.Builder> customize) throws Exception {
			this(handshake, hooks, customize, builder -> {});
		}

		Fixture(Function<String, SseHandshakeResult.Accepted> handshake, LifecycleObserver hooks,
				Consumer<SokletConfig.Builder> customize, Consumer<SseServer.Builder> customizeServer) throws Exception {
			SseServer.Builder serverBuilder = SseServer.withPort(port).host("127.0.0.1").verifyConnectionOnceEstablished(false)
					.heartbeatInterval(Duration.ofMinutes(10)).connectionQueueCapacity(QUEUE_CAPACITY);
			customizeServer.accept(serverBuilder);
			this.server = (DefaultSseServer) serverBuilder.build();
			Resource resource = new Resource(handshake);
			SokletConfig.Builder builder = SokletConfig.withSseServer(server)
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
					.instanceProvider(new InstanceProvider() {
						@Override public <T> T provide(Class<T> type) { return type.cast(resource); }
					})
					.lifecycleObservers(List.of(new LifecycleObserver() {
						@Override public void didReceiveLogEvent(LogEvent event) { logs.add(event); }
						@Override public void didEstablishSseConnection(SseConnection connection) {
							signals.add(new Signal(connection, "established", null));
						}
						@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							signals.add(new Signal(connection, "will terminate", termination));
						}
						@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							signals.add(new Signal(connection, "did terminate", termination));
						}
						@Override public void willWriteSseEvent(SseConnection connection, SseEvent event) {
							writes.add(new Write(viewer(connection).name(), "will:" + event.getData().orElseThrow(), null));
						}
						@Override public void didFailToWriteSseEvent(SseConnection connection, SseEvent event, Duration duration,
								Throwable failure) {
							writes.add(new Write(viewer(connection).name(), "failed:" + event.getData().orElseThrow(), failure));
						}
						@Override public void didWriteSseEvent(SseConnection connection, SseEvent event, Duration duration) {
							writes.add(new Write(viewer(connection).name(), "wrote:" + event.getData().orElseThrow(), null));
						}
						@Override public void willWriteSseComment(SseConnection connection, SseComment comment) {
							writes.add(new Write(viewer(connection).name(), "will comment:" + comment.getComment().orElse("heartbeat"), null));
						}
					}, hooks))
					.metricsCollector(new MetricsCollector() {
						@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							metricSignals.add(new Signal(connection, "will terminate", termination));
						}
						@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							metricSignals.add(new Signal(connection, "did terminate", termination));
						}
						@Override public void didBroadcastSseEvent(ResourcePathDeclaration route, Integer attempted, Integer enqueued,
								Integer dropped) {
							broadcasts.add(new Broadcast(false, attempted, enqueued, dropped));
						}
						@Override public void didBroadcastSseComment(ResourcePathDeclaration route, SseComment.CommentType type,
								Integer attempted, Integer enqueued, Integer dropped) {
							broadcasts.add(new Broadcast(true, attempted, enqueued, dropped));
						}
						@Override public void didRecordTransportFailure(ServerType type, TransportFailureReason reason,
								Throwable failure) {
							transportFailures.add(reason);
						}
					});
			customize.accept(builder);
			config = builder.build();
		}

		Socket open(String name) throws Exception {
			return open(PATH, name);
		}

		Socket open(ResourcePath path, String name) throws Exception {
			Socket socket = connectWithRetry("127.0.0.1", port, 2_000);
			try {
				socket.setSoTimeout(4_000);
				socket.getOutputStream().write(("GET " + path.getPath() + "?client=" + name + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
						.getBytes(StandardCharsets.ISO_8859_1));
				return socket;
			} catch (Throwable failure) {
				socket.close();
				throw failure;
			}
		}

		Socket connect(String name) throws Exception {
			Socket socket = open(name);
			try {
				assertAccepted(socket);
				return socket;
			} catch (Throwable failure) {
				socket.close();
				throw failure;
			}
		}

		SseBroadcaster broadcaster() { return server.acquireBroadcaster(PATH).orElseThrow(); }
		void awaitClients(int count) throws Exception { await(() -> broadcaster().getClientCount() == count); }

		void assertTermination(String name, StreamTerminationReason reason) throws Exception {
			Predicate<Signal> client = signal -> matches(name).test(signal.connection());
			await(() -> signals.stream().filter(client).anyMatch(signal -> signal.phase().equals("did terminate")));
			List<Signal> notifications = signals.stream().filter(client).toList();
			assertEquals(List.of("established", "will terminate", "did terminate"), notifications.stream().map(Signal::phase).toList());
			assertSame(notifications.get(0).connection(), notifications.get(1).connection());
			assertSame(notifications.get(0).connection(), notifications.get(2).connection());
			StreamTermination will = notifications.get(1).termination();
			StreamTermination did = notifications.get(2).termination();
			assertEquals(reason, will.getReason());
			assertEquals(reason, did.getReason());
			assertEquals(will.getCause(), did.getCause());
			if (reason == APPLICATION_CANCELED) assertTrue(will.getCause().isEmpty());
			await(() -> metricSignals.stream().filter(client).anyMatch(signal -> signal.phase().equals("did terminate")));
			List<Signal> metrics = metricSignals.stream().filter(client).toList();
			assertEquals(List.of("will terminate", "did terminate"), metrics.stream().map(Signal::phase).toList());
			for (Signal metric : metrics) {
				assertSame(notifications.getFirst().connection(), metric.connection());
				assertEquals(reason, metric.termination().getReason());
				assertEquals(did.getCause(), metric.termination().getCause());
			}
		}
	}

	public static final class Resource {
		private final Function<String, SseHandshakeResult.Accepted> handshake;
		Resource(Function<String, SseHandshakeResult.Accepted> handshake) { this.handshake = handshake; }

		@SseEventSource("/termination/{organization}")
		public SseHandshakeResult events(Request request) {
			return handshake.apply(request.getQueryParameters().get("client").getFirst());
		}
	}
}
