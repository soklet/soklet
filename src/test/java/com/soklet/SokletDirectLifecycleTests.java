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

import com.soklet.annotation.GET;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** Focused package-private acceptance coverage for D1a's direct one-shot owner. */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
final class SokletDirectLifecycleTests {
	@NonNull
	private static final Duration SHORT_PHASE = Duration.ofMillis(75);
	@NonNull
	private final Set<ExecutorService> executors =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	@AfterEach
	void tearDown() {
		for (ExecutorService executor : this.executors)
			executor.shutdownNow();
		SelfStoppingResource.SOKLET.set(null);
		SelfStoppingResource.STOP_FAILURE.set(null);
	}

	@Test
	void configBuildAndFromConfigAreLightweightAndCloseBeforeStartDoesNoSetup() {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		CountingResolver resolver = CountingResolver.forClasses(OkResource.class);

		SokletConfig config = directConfig(http, resolver).build();
		Assertions.assertEquals(0, resolver.snapshotCalls());
		Assertions.assertEquals(0, http.attachCalls());

		Soklet soklet = Soklet.fromConfig(config);
		Assertions.assertEquals(InternalLifecycleStateMachine.State.NEW,
				soklet.getDirectLifecycle().state());
		Assertions.assertTrue(soklet.getDirectLifecycle().result().isEmpty());
		Assertions.assertEquals(0, resolver.snapshotCalls());
		Assertions.assertEquals(0, http.attachCalls());
		Assertions.assertEquals(0, http.startCalls());

		soklet.close();

		InternalShutdownResult result = soklet.getDirectLifecycle().result()
				.orElseThrow();
		Assertions.assertEquals(InternalLifecycleStateMachine.State.CLOSED,
				soklet.getDirectLifecycle().state());
		Assertions.assertEquals(InternalShutdownDisposition.NOT_STARTED,
				result.disposition());
		Assertions.assertEquals(InternalStartupDisposition.NOT_ATTEMPTED,
				result.startupDisposition());
		Assertions.assertEquals(InternalLifecycleComponentShutdownDisposition.NOT_STARTED,
				result.participantResult(InternalLifecycleComponentType.HTTP).orElseThrow()
						.disposition());
		Assertions.assertEquals(0, resolver.snapshotCalls());
		Assertions.assertEquals(0, http.attachCalls());
	}

	@Test
	void closeBeforeStartIsOneShotAndSubsequentShutdownsShareTheSameResult() {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		Soklet soklet = Soklet.fromConfig(directConfig(http,
				CountingResolver.forClasses(OkResource.class)).build());

		soklet.close();
		InternalShutdownResult first = soklet.getDirectLifecycle().result()
				.orElseThrow();
		ShutdownResult firstPublic = soklet.getShutdownResult().orElseThrow();
		ShutdownResult joined = soklet.shutdown().toCompletableFuture().join();

		Assertions.assertSame(first,
				soklet.getDirectLifecycle().result().orElseThrow());
		Assertions.assertSame(firstPublic, joined);
		Assertions.assertSame(firstPublic,
				soklet.getShutdownResult().orElseThrow());
		SokletStartupException restart = Assertions.assertThrows(
				SokletStartupException.class, soklet::start);
		Assertions.assertSame(firstPublic, restart.getShutdownResult());
		Assertions.assertEquals(StartupDisposition.NOT_ATTEMPTED,
				restart.getStartupDisposition());
		Assertions.assertEquals(SokletStatus.CLOSED, soklet.getStatus());
	}

	@Test
	void closeBeforeStartPublishesCompleteOrderedStopTransitionPairs()
			throws Exception {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		StopTransitionObserver observer = new StopTransitionObserver();
		Soklet soklet = Soklet.fromConfig(SokletConfig.withHttpServer(http)
				.resourceMethodResolver(
						CountingResolver.forClasses(OkResource.class))
				.lifecycleObserver(observer)
				.build());

		soklet.close();

		Assertions.assertTrue(observer.terminal.await(2, TimeUnit.SECONDS));
		Assertions.assertEquals(List.of("will-stop-soklet", "will-stop-http",
				"did-stop-http", "did-stop-soklet"), observer.transitions);
	}

	@Test
	void blockingFrameworkSetupIsBoundedByStartupAndShutdownBudgets()
			throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch exited = new CountDownLatch(1);
		CountingResolver resolver = CountingResolver.forClasses(OkResource.class,
				() -> {
					entered.countDown();
					awaitIgnoringInterrupts(release);
					exited.countDown();
				});
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		Soklet soklet = Soklet.fromConfig(directConfig(http, resolver)
				.internalLifecyclePolicy(shortPolicy()).build());
		ExecutorService executor = newExecutor();
		long began = System.nanoTime();
		Future<Throwable> start = executor.submit(() -> captureFailure(soklet::start));

		Assertions.assertTrue(entered.await(1, TimeUnit.SECONDS));
		Throwable failure;
		try {
			failure = start.get(3, TimeUnit.SECONDS);
		} finally {
			release.countDown();
		}

		Assertions.assertInstanceOf(SokletStartupException.class, failure);
		SokletStartupException startupFailure = (SokletStartupException) failure;
		Assertions.assertEquals(InternalStartupDisposition.TIMED_OUT,
				startupFailure.getInternalStartupDisposition());
		Assertions.assertInstanceOf(TimeoutException.class,
				startupFailure.getCause());
		Assertions.assertTrue(Duration.ofNanos(System.nanoTime() - began)
				.compareTo(Duration.ofSeconds(3)) < 0);
		Assertions.assertEquals(0, http.attachCalls(),
				"A timed-out setup must not enter transport attachment");
		Assertions.assertTrue(exited.await(1, TimeUnit.SECONDS));
		Assertions.assertEquals(InternalLifecycleStateMachine.State.CLOSED,
				soklet.getDirectLifecycle().state());
	}

	@Test
	void blockingTransportStartIsBoundedAndCannotPublishLateReadiness()
			throws Exception {
		CountDownLatch startEntered = new CountDownLatch(1);
		CountDownLatch releaseStart = new CountDownLatch(1);
		CountDownLatch startExited = new CountDownLatch(1);
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		http.onStart(() -> {
			startEntered.countDown();
			awaitIgnoringInterrupts(releaseStart);
			startExited.countDown();
		});
		Soklet soklet = Soklet.fromConfig(directConfig(http,
				CountingResolver.forClasses(OkResource.class))
				.internalLifecyclePolicy(shortPolicy()).build());
		ExecutorService executor = newExecutor();
		Future<Throwable> start = executor.submit(() -> captureFailure(soklet::start));

		Assertions.assertTrue(startEntered.await(1, TimeUnit.SECONDS));
		Throwable failure;
		try {
			failure = start.get(3, TimeUnit.SECONDS);
		} finally {
			releaseStart.countDown();
		}

		Assertions.assertInstanceOf(SokletStartupException.class, failure);
		Assertions.assertEquals(InternalStartupDisposition.TIMED_OUT,
				((SokletStartupException) failure).getInternalStartupDisposition());
		Assertions.assertEquals(SokletStatus.CLOSED, soklet.getStatus());
		Assertions.assertEquals(InternalLifecycleStateMachine.State.CLOSED,
				soklet.getDirectLifecycle().state());
		Assertions.assertTrue(startExited.await(1, TimeUnit.SECONDS));
		Assertions.assertEquals(SokletStatus.CLOSED, soklet.getStatus(),
				"A late-returning start call must not reopen global readiness");
	}

	@Test
	void admissionRemainsClosedUntilEveryConfiguredTransportHasStarted()
			throws Exception {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		ReferenceSseEndpoint sse = new ReferenceSseEndpoint();
		CountDownLatch sseStartEntered = new CountDownLatch(1);
		CountDownLatch releaseSseStart = new CountDownLatch(1);
		sse.onStart(() -> {
			sseStartEntered.countDown();
			awaitIgnoringInterrupts(releaseSseStart);
		});
		SokletConfig config = directConfig(http,
				CountingResolver.forClasses(OkResource.class))
				.sseServer(sse).build();
		Soklet soklet = Soklet.fromConfig(config);
		ExecutorService executor = newExecutor();
		Future<Throwable> start = executor.submit(() -> captureFailure(soklet::start));

		Assertions.assertTrue(sseStartEntered.await(1, TimeUnit.SECONDS));
		Assertions.assertEquals(1, http.startCalls());
		HttpRequestResult unavailable = http.invoke("/ok").orElseThrow();
		Assertions.assertEquals(503,
				unavailable.getMarshaledResponse().getStatusCode(),
				"Closed admission must complete the transport callback with 503");
		releaseSseStart.countDown();
		Assertions.assertNull(start.get(3, TimeUnit.SECONDS));

		Assertions.assertEquals(SokletStatus.RUNNING, soklet.getStatus());
		HttpRequestResult response = http.invoke("/ok").orElseThrow();
		Assertions.assertEquals(200,
				response.getMarshaledResponse().getStatusCode());
		ShutdownResult shutdownResult = soklet.shutdown()
				.toCompletableFuture().join();
		Assertions.assertSame(shutdownResult,
				soklet.getShutdownResult().orElseThrow());
		Assertions.assertEquals(InternalStartupDisposition.READY,
				soklet.getDirectLifecycle().result().orElseThrow()
						.startupDisposition());
	}

	@Test
	void shutdownFromAnAdmittedHttpHandlerPublishesIntentWithoutSelfJoining()
			throws Exception {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		Soklet soklet = Soklet.fromConfig(directConfig(http,
				CountingResolver.forClasses(SelfStoppingResource.class)).build());
		SelfStoppingResource.SOKLET.set(soklet);
		soklet.start();

		HttpRequestResult response = http.invoke("/self-stop").orElseThrow();

		Assertions.assertEquals(200,
				response.getMarshaledResponse().getStatusCode());
		Assertions.assertNull(SelfStoppingResource.STOP_FAILURE.get(),
				"Publishing shutdown intent must not self-join the admitted handler");
		Assertions.assertNotEquals(SokletStatus.RUNNING, soklet.getStatus(),
				"The handler-triggered shutdown must publish shutdown intent");

		// Joining from outside admitted execution observes the shared terminal
		// result rather than initiating a second shutdown transition.
		ShutdownResult publicResult = soklet.awaitCoreShutdown();
		Assertions.assertSame(publicResult,
				soklet.getShutdownResult().orElseThrow());
		InternalShutdownResult result = soklet.getDirectLifecycle().result()
				.orElseThrow();
		Assertions.assertEquals(InternalShutdownDisposition.GRACEFUL,
				result.disposition());
		Assertions.assertEquals(InternalLifecycleComponentShutdownDisposition.GRACEFUL_TERMINATION,
				result.participantResult(InternalLifecycleComponentType.HTTP).orElseThrow()
						.disposition());
	}

	@Test
	void coordinatorInterruptAfterReadinessPreservesReadyAndObserverOrder()
			throws Exception {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		ReadinessBoundaryObserver observer = new ReadinessBoundaryObserver();
		SokletConfig ownerConfig = directConfig(http,
				CountingResolver.forClasses(OkResource.class))
				.lifecycleObserver(observer).build();
		Soklet callbackSoklet = Soklet.fromConfig(directConfig(
				new ReferenceHttpEndpoint(),
				CountingResolver.forClasses(OkResource.class)).build());
		AtomicReference<Thread> coordinatorThread = new AtomicReference<>();
		LifecycleWorkers workers = new LifecycleWorkers((name, runnable) -> {
			Thread thread = new Thread(runnable, name);
			thread.setDaemon(true);
			if ("soklet-lifecycle-coordinator".equals(name))
				coordinatorThread.set(thread);
			thread.start();
		});
		SokletDirectLifecycle owner = new SokletDirectLifecycle(callbackSoklet,
				ownerConfig, new SokletFrameworkSetup(ownerConfig),
				NanoClock.system(), workers);

		try {
			owner.start();
			Thread coordinator = coordinatorThread.get();
			Assertions.assertNotNull(coordinator);
			coordinator.interrupt();

			InternalShutdownResult result = owner.awaitCompletion();
			Assertions.assertTrue(observer.terminal.await(2, TimeUnit.SECONDS));
			coordinator.join(TimeUnit.SECONDS.toMillis(2));
			Assertions.assertFalse(coordinator.isAlive());
			Assertions.assertEquals(InternalStartupDisposition.READY,
					result.startupDisposition());
			Assertions.assertEquals(List.of("did-start", "did-stop"),
					observer.events,
					"A post-readiness failure must not emit didFailToStart");
		} finally {
			callbackSoklet.close();
		}
	}

	@Test
	void startupValidationRunsAtStartAndRetainsItsExactCause() {
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		CountingResolver resolver = CountingResolver.empty();
		Soklet soklet = Soklet.fromConfig(directConfig(http, resolver).build());
		Assertions.assertEquals(0, resolver.snapshotCalls());

		SokletStartupException exception = Assertions.assertThrows(
				SokletStartupException.class, soklet::start);

		Assertions.assertEquals(1, resolver.snapshotCalls());
		Assertions.assertInstanceOf(IllegalStateException.class,
				exception.getCause());
		Assertions.assertEquals(InternalStartupDisposition.FAILED,
				exception.getInternalStartupDisposition());
		Assertions.assertSame(exception.getInternalShutdownResult(),
				soklet.getDirectLifecycle().result().orElseThrow());
		InternalLifecycleComponentShutdownResult httpResult = exception
				.getInternalShutdownResult()
				.participantResult(InternalLifecycleComponentType.HTTP).orElseThrow();
		Assertions.assertEquals(InternalLifecycleComponentShutdownDisposition.NOT_STARTED,
				httpResult.disposition());
		Assertions.assertSame(exception.getCause(),
				httpResult.failures().get(0),
				"The validation cause must survive startup and result handoff exactly");
		Assertions.assertEquals(0, http.attachCalls());
	}

	@Test
	void synchronousParticipantStartThrowRemainsStartupFailureNotUnexpected() {
		RuntimeException exactFailure = new IllegalStateException(
				"SSE start failed synchronously");
		ReferenceHttpEndpoint http = new ReferenceHttpEndpoint();
		ReferenceSseEndpoint sse = new ReferenceSseEndpoint();
		sse.onStart(() -> { throw exactFailure; });
		Soklet soklet = Soklet.fromConfig(directConfig(http,
				CountingResolver.forClasses(OkResource.class))
				.sseServer(sse)
				.build());

		SokletStartupException startupFailure = Assertions.assertThrows(
				SokletStartupException.class, soklet::start);

		Assertions.assertSame(exactFailure, startupFailure.getCause());
		Assertions.assertEquals(InternalStartupDisposition.FAILED,
				startupFailure.getInternalStartupDisposition());
		InternalLifecycleComponentShutdownResult sseResult = startupFailure
				.getInternalShutdownResult()
				.participantResult(InternalLifecycleComponentType.SSE).orElseThrow();
		Assertions.assertNotEquals(
				InternalLifecycleComponentShutdownDisposition.UNEXPECTED_TERMINATION,
				sseResult.disposition());
		Assertions.assertTrue(sseResult.failures().stream()
				.anyMatch(failure -> failure == exactFailure));
		Assertions.assertDoesNotThrow(() -> soklet.shutdown()
				.toCompletableFuture().join());
	}

	@Test
	void stableTransportIdentityCannotBeClaimedByTwoLiveOwners() {
		TransportIdentity identity = TransportIdentity.create();
		ReferenceHttpEndpoint firstEndpoint = new ReferenceHttpEndpoint(identity);
		ReferenceHttpEndpoint secondEndpoint = new ReferenceHttpEndpoint(identity);
		Soklet first = Soklet.fromConfig(directConfig(firstEndpoint,
				CountingResolver.forClasses(OkResource.class)).build());

		TransportOwnershipException conflict = Assertions.assertThrows(
				TransportOwnershipException.class, () -> Soklet.fromConfig(
				directConfig(secondEndpoint,
							CountingResolver.forClasses(OkResource.class)).build()));

		Assertions.assertTrue(conflict.getMessage().contains("already owned"));
		Assertions.assertEquals(ShutdownComponentType.HTTP,
				conflict.getShutdownComponentType());
		Assertions.assertSame(ReferenceHttpEndpoint.class,
				conflict.getTransportClass());
		Assertions.assertSame(identity, firstEndpoint.getTransportIdentity());
		Assertions.assertSame(identity, secondEndpoint.getTransportIdentity());
		first.close();
	}

	private static SokletConfig.@NonNull Builder directConfig(
			@NonNull ReferenceHttpEndpoint http,
			@NonNull ResourceMethodResolver resolver) {
		return SokletConfig.withHttpServer(http)
				.resourceMethodResolver(resolver);
	}

	@NonNull
	private static InternalLifecyclePolicy shortPolicy() {
		return new InternalLifecyclePolicy(SHORT_PHASE, SHORT_PHASE,
				SHORT_PHASE, SHORT_PHASE);
	}

	@NonNull
	private ExecutorService newExecutor() {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		this.executors.add(executor);
		return executor;
	}

	@Nullable
	private static Throwable captureFailure(@NonNull Runnable runnable) {
		try {
			runnable.run();
			return null;
		} catch (Throwable throwable) {
			return throwable;
		}
	}

	private static void awaitIgnoringInterrupts(@NonNull CountDownLatch latch) {
		boolean interrupted = false;
		for (;;) {
			try {
				latch.await();
				break;
			} catch (InterruptedException ignored) {
				interrupted = true;
			}
		}
		if (interrupted)
			Thread.currentThread().interrupt();
	}

	private static final class CountingResolver implements ResourceMethodResolver {
		@NonNull
		private final ResourceMethodResolver delegate;
		@NonNull
		private final Runnable beforeSnapshot;
		@NonNull
		private final AtomicInteger snapshotCalls;

		private CountingResolver(@NonNull ResourceMethodResolver delegate,
				@NonNull Runnable beforeSnapshot) {
			this.delegate = delegate;
			this.beforeSnapshot = beforeSnapshot;
			this.snapshotCalls = new AtomicInteger();
		}

		@NonNull
		static CountingResolver forClasses(@NonNull Class<?>... classes) {
			return forClasses(classes, () -> { });
		}

		@NonNull
		static CountingResolver forClasses(@NonNull Class<?> resourceClass,
				@NonNull Runnable beforeSnapshot) {
			return forClasses(new Class<?>[]{resourceClass}, beforeSnapshot);
		}

		@NonNull
		private static CountingResolver forClasses(@NonNull Class<?>[] classes,
				@NonNull Runnable beforeSnapshot) {
			return new CountingResolver(ResourceMethodResolver.fromClasses(
					Set.of(classes)), beforeSnapshot);
		}

		@NonNull
		static CountingResolver empty() {
			return new CountingResolver(ResourceMethodResolver.fromMethods(Set.of()),
					() -> { });
		}

		int snapshotCalls() {
			return this.snapshotCalls.get();
		}

		@Override
		@NonNull
		public Optional<ResourceMethod> resourceMethodForRequest(
				@NonNull Request request, @NonNull ServerType serverType) {
			return this.delegate.resourceMethodForRequest(request, serverType);
		}

		@Override
		@NonNull
		public Set<@NonNull ResourceMethod> getResourceMethods() {
			this.snapshotCalls.incrementAndGet();
			this.beforeSnapshot.run();
			return this.delegate.getResourceMethods();
		}
	}

	private static final class StopTransitionObserver
			implements LifecycleObserver {
		@NonNull private final List<String> transitions =
				new CopyOnWriteArrayList<>();
		@NonNull private final CountDownLatch terminal = new CountDownLatch(1);

		@Override public void willStopSoklet() {
			this.transitions.add("will-stop-soklet");
		}

		@Override public void willStopHttpServer(@NonNull HttpServer httpServer) {
			this.transitions.add("will-stop-http");
		}

		@Override public void didStopHttpServer(@NonNull HttpServer httpServer,
				@NonNull ShutdownComponentResult result) {
			this.transitions.add("did-stop-http");
		}

		@Override public void didStopSoklet(@NonNull ShutdownResult result) {
			this.transitions.add("did-stop-soklet");
			this.terminal.countDown();
		}
	}

	private static final class ReadinessBoundaryObserver
			implements LifecycleObserver {
		@NonNull private final List<String> events = new CopyOnWriteArrayList<>();
		@NonNull private final CountDownLatch terminal = new CountDownLatch(1);

		@Override public void didStartSoklet() {
			this.events.add("did-start");
		}

		@Override public void didFailToStartSoklet(@NonNull Throwable throwable) {
			this.events.add("did-fail");
		}

		@Override public void didStopSoklet(@NonNull ShutdownResult result) {
			this.events.add("did-stop");
			this.terminal.countDown();
		}
	}

	private static final class ReferenceHttpEndpoint implements HttpServer {
		@NonNull
		private final TransportIdentity identity;
		@NonNull
		private final AtomicInteger attachCalls;
		@NonNull
		private final AtomicInteger startCalls;
		@NonNull
		private final AtomicBoolean terminationSignalled;
		@NonNull
		private final AtomicReference<Runnable> onStart;
		@NonNull
		private final AtomicReference<HttpServer.RequestHandler> requestHandler;
		@NonNull
		private final AtomicReference<TransportTerminationSignal>
				terminationSignal;

		private ReferenceHttpEndpoint() {
			this(TransportIdentity.create());
		}

		private ReferenceHttpEndpoint(
				@NonNull TransportIdentity identity) {
			this.identity = identity;
			this.attachCalls = new AtomicInteger();
			this.startCalls = new AtomicInteger();
			this.terminationSignalled = new AtomicBoolean();
			this.onStart = new AtomicReference<>(() -> { });
			this.requestHandler = new AtomicReference<>();
			this.terminationSignal = new AtomicReference<>();
		}

		void onStart(@NonNull Runnable callback) {
			this.onStart.set(callback);
		}

		int attachCalls() {
			return this.attachCalls.get();
		}

		int startCalls() {
			return this.startCalls.get();
		}

		@NonNull
		Optional<HttpRequestResult> invoke(@NonNull String path) {
			AtomicReference<HttpRequestResult> result = new AtomicReference<>();
			this.requestHandler.get().handleRequest(
					Request.withPath(HttpMethod.GET, path).build(), result::set);
			return Optional.ofNullable(result.get());
		}

		@Override
		@NonNull
		public TransportIdentity getTransportIdentity() {
			return this.identity;
		}

		@Override
		@NonNull
		public TransportRuntime attach(
				@NonNull HttpTransportAttachmentContext context,
				@NonNull StartupContext startupContext) {
			this.attachCalls.incrementAndGet();
			this.requestHandler.set(context.getAdmissionFencedRequestHandler());
			this.terminationSignal.set(context.getTransportTerminationSignal());
			return new TransportRuntime() {
				@Override
				public void start(@NonNull StartupContext context) {
					startCalls.incrementAndGet();
					onStart.get().run();
				}

				@Override
				public void shutdownGracefully(@NonNull ShutdownContext context) {
					terminate();
				}

				@Override
				public void shutdownForcibly(@NonNull ShutdownContext context) {
					terminate();
				}
			};
		}

		private void terminate() {
			TransportTerminationSignal signal = this.terminationSignal.get();
			if (signal != null && this.terminationSignalled.compareAndSet(false, true))
				signal.signalTerminated();
		}
	}

	private static final class ReferenceSseEndpoint implements SseServer {
		@NonNull
		private final TransportIdentity identity;
		@NonNull
		private final AtomicInteger startCalls;
		@NonNull
		private final AtomicBoolean terminationSignalled;
		@NonNull
		private final AtomicReference<Runnable> onStart;
		@NonNull
		private final AtomicReference<TransportTerminationSignal>
				terminationSignal;

		private ReferenceSseEndpoint() {
			this.identity = TransportIdentity.create();
			this.startCalls = new AtomicInteger();
			this.terminationSignalled = new AtomicBoolean();
			this.onStart = new AtomicReference<>(() -> { });
			this.terminationSignal = new AtomicReference<>();
		}

		void onStart(@NonNull Runnable callback) {
			this.onStart.set(callback);
		}

		@Override
		@NonNull
		public TransportIdentity getTransportIdentity() {
			return this.identity;
		}

		@Override
		@NonNull
		public TransportRuntime attach(
				@NonNull SseTransportAttachmentContext context,
				@NonNull StartupContext startupContext) {
			this.terminationSignal.set(context.getTransportTerminationSignal());
			return new TransportRuntime() {
				@Override
				public void start(@NonNull StartupContext context) {
					startCalls.incrementAndGet();
					onStart.get().run();
				}

				@Override
				public void shutdownGracefully(@NonNull ShutdownContext context) {
					terminate();
				}

				@Override
				public void shutdownForcibly(@NonNull ShutdownContext context) {
					terminate();
				}
			};
		}

		@Override
		@NonNull
		public Optional<? extends SseBroadcaster> acquireBroadcaster(
				@Nullable ResourcePath resourcePath) {
			return Optional.empty();
		}

		@Override
		@NonNull
		public Long terminateConnections(
				@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate) {
			return 0L;
		}

		private void terminate() {
			TransportTerminationSignal signal = this.terminationSignal.get();
			if (signal != null && this.terminationSignalled.compareAndSet(false, true))
				signal.signalTerminated();
		}
	}

	public static final class OkResource {
		@GET("/ok")
		@NonNull
		public String ok() {
			return "ok";
		}
	}

	public static final class SelfStoppingResource {
		@NonNull
		private static final AtomicReference<Soklet> SOKLET = new AtomicReference<>();
		@NonNull
		private static final AtomicReference<Throwable> STOP_FAILURE =
				new AtomicReference<>();

		@GET("/self-stop")
		@NonNull
		public String stop() {
			try {
				SOKLET.get().shutdown();
			} catch (Throwable throwable) {
				STOP_FAILURE.set(throwable);
			}
			return "stopped";
		}
	}
}
