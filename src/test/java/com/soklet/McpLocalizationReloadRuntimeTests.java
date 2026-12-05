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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.annotation.concurrent.ThreadSafe;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Off-network reload-control evidence: {@code invalidateCatalogs()} delivers
 * coarse per-family invalidations through the existing subscription machinery,
 * advertisement and filters stay truthful per localized surface, stale
 * pre-rendered terminal state is released, generations fence delivery, and two
 * nodes invalidate independently.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@Timeout(60)
class McpLocalizationReloadRuntimeTests {
	private static final String LOOPBACK = "127.0.0.1";
	private static final String MCP_PATH = "/localization/reload";
	private static final String PROTOCOL_VERSION = "2026-07-28";
	private static final Duration WAIT = Duration.ofSeconds(5);
	private static final LifecyclePolicy TEST_LIFECYCLE_POLICY =
			LifecyclePolicy.builder()
					.startupTimeout(Duration.ofSeconds(5))
					.startupCancelationTimeout(Duration.ofSeconds(2))
					.gracefulShutdownTimeout(Duration.ofSeconds(2))
					.forcedShutdownTimeout(Duration.ofSeconds(1))
					.build();

	@Test
	void invalidateCatalogsDeliversOneCoarseInvalidationPerLocalizedFamily() {
		AtomicReference<String> snapshot = new AtomicReference<>("BEFORE:");
		AtomicReference<McpServer> scopedServer = new AtomicReference<>();
		List<String> frames = new ArrayList<>();
		SokletSimulator.run(simulatorConfig(true, localizer(
				text -> McpLocalizationResult.localized(
						snapshot.get() + text.getDefaultText()))), simulator -> {
			scopedServer.set(simulator.getMcpServer().orElseThrow());
			McpSimulation simulation = simulator.startMcpRequest(
					subscriptionRequest("invalidation",
							"\"toolsListChanged\":true,"
									+ "\"promptsListChanged\":true,"
									+ "\"resourcesListChanged\":true"));
			String acknowledgment = nextFrame(simulation);
			assertTrue(acknowledgment.contains("\"toolsListChanged\":true"),
					acknowledgment);
			assertTrue(acknowledgment.contains("\"promptsListChanged\":true"),
					acknowledgment);
			assertTrue(acknowledgment.contains("\"resourcesListChanged\":true"),
					acknowledgment);

			snapshot.set("AFTER:");
			scopedServer.get().getLocalizationCatalogInvalidator().invalidateCatalogs();

			for (int index = 0; index < 3; ++index)
				frames.add(nextFrame(simulation));
		});

		String all = String.join("\n", frames);
		assertTrue(all.contains("notifications/tools/list_changed"), all);
		assertTrue(all.contains("notifications/prompts/list_changed"), all);
		assertTrue(all.contains("notifications/resources/list_changed"), all);
		// Coarse means coarse: no localized text, locale, key, or revision.
		assertFalse(all.contains("BEFORE:"), all);
		assertFalse(all.contains("AFTER:"), all);
		assertFalse(all.contains("fr"), all);
		assertTrue(all.contains("\"io.modelcontextprotocol/subscriptionId\""),
				all);
	}

	@Test
	void localizedPromptPublisherNeedsNoUnrelatedApplicationPublisher() {
		AtomicReference<String> snapshot = new AtomicReference<>("BEFORE:");
		// Only the prompt carries localizable text: no tools, and the resource
		// surface and application publishers are deliberately absent.
		McpEndpoint endpoint = McpEndpoint.withPath(MCP_PATH, McpImplementation
						.withNameAndVersion("reload-prompts-only", "1.0").build(), java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.subscriptionProtocolVersions(Set.of(McpProtocolVersion.V2026_07_28))
				.promptRegistrations(java.util.List.of(McpPromptRegistration.withName("reload.prompt", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.handler((request, context, features) ->
								McpCompleteResult.fromPromptOutput(
										McpPromptOutput.fromMessages()))
						.title("Prompt title")
						.build()))
				.build();
		AtomicReference<McpServer> scopedServer = new AtomicReference<>();
		SokletSimulator.run(simulatorConfig(endpoint, localizer(
				text -> McpLocalizationResult.localized(
						snapshot.get() + text.getDefaultText()))), simulator -> {
			scopedServer.set(simulator.getMcpServer().orElseThrow());
			McpSimulation simulation = simulator.startMcpRequest(
					subscriptionRequest("prompts-only",
							"\"toolsListChanged\":true,"
									+ "\"promptsListChanged\":true,"
									+ "\"resourcesListChanged\":true"));
			String acknowledgment = nextFrame(simulation);
			assertFalse(acknowledgment.contains("toolsListChanged"),
					acknowledgment);
			assertTrue(acknowledgment.contains("\"promptsListChanged\":true"),
					acknowledgment);
			assertFalse(acknowledgment.contains("resourcesListChanged"),
					acknowledgment);

			snapshot.set("AFTER:");
			scopedServer.get().getLocalizationCatalogInvalidator().invalidateCatalogs();

			String frame = nextFrame(simulation);
			assertTrue(frame.contains("notifications/prompts/list_changed"),
					frame);
			assertTrue(pollFrame(simulation, Duration.ofMillis(150)).isEmpty(),
					"Only the localized prompts family may deliver.");
		});
	}

	@Test
	void discoveryAdvertisesListChangedOnlyForLocalizedCatalogsWithSubscriptions() {
		String localized = discoveryBody(true, localizer(
				text -> McpLocalizationResult.useDefaultText()));
		assertTrue(localized.contains("\"tools\":{\"listChanged\":true}"),
				localized);
		assertTrue(localized.contains("\"prompts\":{\"listChanged\":true}"),
				localized);
		assertTrue(localized.contains("\"resources\":{\"listChanged\":true"),
				localized);

		String unlocalized = discoveryBody(true, null);
		assertTrue(unlocalized.contains("\"tools\":{}"), unlocalized);
		assertTrue(unlocalized.contains("\"prompts\":{}"), unlocalized);

		// The framework-owned localization publisher supplies the delivery channel;
		// no unrelated application publisher is required.
		String noApplicationPublisher = discoveryBody(false, localizer(
				text -> McpLocalizationResult.useDefaultText()));
		assertTrue(noApplicationPublisher.contains("\"tools\":{\"listChanged\":true}"),
				noApplicationPublisher);
		assertTrue(noApplicationPublisher.contains("\"prompts\":{\"listChanged\":true}"),
				noApplicationPublisher);
	}

	@Test
	void aStaleLocalizedTerminalIsReleasedByInvalidation() {
		AtomicReference<McpServer> scopedServer = new AtomicReference<>();
		AtomicReference<McpSimulation> escaped = new AtomicReference<>();

		SokletSimulator.run(expiringSubscriptionConfig(localizer(
				text -> McpLocalizationResult.localized(
						"FR:" + text.getDefaultText()))), simulator -> {
			scopedServer.set(simulator.getMcpServer().orElseThrow());
			McpSimulation simulation = simulator.startMcpRequest(
					subscriptionRequest("stale-terminal",
							"\"resourcesListChanged\":true"));
			escaped.set(simulation);
			nextFrame(simulation);

			// The invalidation clears the pre-rendered localized terminal, so
			// the close that follows publishes canonical text instead of
			// retaining the obsolete translation graph.
			scopedServer.get().getLocalizationCatalogInvalidator().invalidateCatalogs();
			nextFrame(simulation);

			try {
				assertEquals(McpStreamTerminationReason.DEADLINE_EXCEEDED,
						simulation.awaitCompletion(WAIT).orElseThrow(() ->
								new AssertionError("Timed out.")).getReason());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		});

		List<String> frames = drain(escaped.get());
		String terminal = frames.get(frames.size() - 1);
		assertTrue(terminal.contains("\"title\":\"Canonical title\""), terminal);
		assertFalse(terminal.contains("FR:"), terminal);
	}

	@Test
	void invalidationDuringTerminalPreRenderCannotInstallTheOldSnapshot() {
		AtomicReference<String> snapshot = new AtomicReference<>("OLD:");
		CountDownLatch contextCaptured = new CountDownLatch(1);
		CountDownLatch releaseContext = new CountDownLatch(1);
		McpLocalizer localizer = McpLocalizer.withFallbackLocale(Locale.ENGLISH,
				request -> {
					String captured = snapshot.get();
					contextCaptured.countDown();
					await(releaseContext);
					return McpLocalizationContext.withLocale(
							Locale.CANADA_FRENCH,
							text -> McpLocalizationResult.localized(
									captured + text.getDefaultText()))
							.build();
				})
				.build();
		AtomicReference<McpServer> scopedServer = new AtomicReference<>();
		AtomicReference<McpSimulation> escaped = new AtomicReference<>();

		SokletSimulator.run(expiringSubscriptionConfig(localizer), simulator -> {
			scopedServer.set(simulator.getMcpServer().orElseThrow());
			McpSimulation simulation = simulator.startMcpRequest(
					subscriptionRequest("open-race",
							"\"resourcesListChanged\":true"));
			escaped.set(simulation);
			try {
				await(contextCaptured);
				snapshot.set("NEW:");
				scopedServer.get().getLocalizationCatalogInvalidator().invalidateCatalogs();
			} finally {
				releaseContext.countDown();
			}
			nextFrame(simulation);
			try {
				assertEquals(McpStreamTerminationReason.DEADLINE_EXCEEDED,
						simulation.awaitCompletion(WAIT).orElseThrow(() ->
								new AssertionError("Timed out.")).getReason());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		});

		List<String> frames = drain(escaped.get());
		String terminal = frames.get(frames.size() - 1);
		// Opening retains its grant and audience rather than repeating the
		// authorizer and pre-render. An invalidated terminal snapshot is
		// discarded, so completion uses canonical text.
		assertTrue(terminal.contains("\"title\":\"Canonical title\""),
				terminal);
		assertFalse(terminal.contains("OLD:"), terminal);
		assertFalse(terminal.contains("NEW:"), terminal);
	}

	@Test
	void shutdownDuringTerminalPreRenderCannotCommitARejectedSubscription()
			throws Exception {
		CountDownLatch contextCaptured = new CountDownLatch(1);
		CountDownLatch releaseContext = new CountDownLatch(1);
		CountDownLatch contextResumed = new CountDownLatch(1);
		BlockingShutdownExecutorService handlerExecutor =
				new BlockingShutdownExecutorService();
		McpLocalizer localizer = McpLocalizer.withFallbackLocale(Locale.ENGLISH,
				request -> {
					contextCaptured.countDown();
					await(releaseContext);
					contextResumed.countDown();
					return McpLocalizationContext.withLocale(
							Locale.CANADA_FRENCH,
							text -> McpLocalizationResult.useDefaultText())
							.build();
				})
				.build();
		McpServer server = server(true, localizer,
				Optional.of(handlerExecutor));
		CountDownLatch requestFinished = new CountDownLatch(1);
		AtomicInteger requestFinishes = new AtomicInteger();
		AtomicReference<McpRequestOutcome> requestOutcome = new AtomicReference<>();
		LifecycleObserver observer = new LifecycleObserver() {
			@Override
			public void didFinishMcpRequestHandling(McpRequestContext context,
					McpRequestOutcome outcome, McpJsonRpcError error,
					Duration duration, List<Throwable> throwables) {
				requestFinishes.incrementAndGet();
				requestOutcome.set(outcome);
				requestFinished.countDown();
			}
		};
		Soklet soklet = Soklet.fromConfig(SokletConfig.withMcpServer(server)
				.resourceMethodResolver(
						ResourceMethodResolver.fromMethods(Set.of()))
				.lifecycleObserver(observer)
				.lifecyclePolicy(TEST_LIFECYCLE_POLICY)
				.build());
		AtomicReference<Throwable> stopFailure = new AtomicReference<>();
		Thread stopThread = new Thread(() -> {
			try {
				soklet.close();
			} catch (Throwable throwable) {
				stopFailure.set(throwable);
			}
		}, "mcp-localization-stop-race");
		CompletableFuture<HttpResponse<InputStream>> responseFuture = null;
		boolean stopStarted = false;
		boolean clientCanceledBeforeResponseHead = false;

		try {
			soklet.start();
			McpTransportLifecycleAdapter lifecycleAdapter =
					lifecycleAdapter(server);
			McpTransportLifecycleAdapter.Generation lifecycleGeneration =
					(McpTransportLifecycleAdapter.Generation)
							lifecycleAdapter.currentGeneration();
			int port = server.getDiagnostics().getBoundAddress()
					.orElseThrow().getPort();
			Request publicRequest = subscriptionRequest("shutdown-open-race",
					"\"resourcesListChanged\":true");
			String body = new String(publicRequest.getBody().orElseThrow(),
					StandardCharsets.UTF_8);
			HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(
					"http://" + LOOPBACK + ':' + port + MCP_PATH))
					.timeout(WAIT.multipliedBy(2L))
					.header("Content-Type", "application/json; charset=UTF-8")
					.header("Accept", "application/json, text/event-stream")
					.header("MCP-Protocol-Version", PROTOCOL_VERSION)
					.header("Mcp-Method", "subscriptions/listen")
					.POST(HttpRequest.BodyPublishers.ofString(body))
					.build();
			responseFuture = HttpClient.newHttpClient().sendAsync(httpRequest,
					HttpResponse.BodyHandlers.ofInputStream());
			await(contextCaptured);
			stopThread.start();
			stopStarted = true;

			awaitShutdownRequested(lifecycleGeneration);
			assertEquals(0, handlerExecutor.shutdownInterruptions(),
					"Graceful quiesce must not interrupt executor shutdown.");
			assertEquals(0, handlerExecutor.shutdownNowCalls(),
					"Graceful quiesce must not invoke force-style executor shutdown.");
			assertEquals(1L, handlerExecutor.shutdownStarted().getCount(),
					"The active terminal pre-render must unwind before executor shutdown.");
			releaseContext.countDown();
			await(contextResumed);
			// Once terminal pre-render resumes against the fenced generation, let the
			// exact request observation and cooperative executor drain complete.
			await(handlerExecutor.shutdownStarted());
			await(requestFinished);
			handlerExecutor.releaseShutdown();
			assertEquals(1, requestFinishes.get(),
					"The request must publish exactly one terminal observation.");
			assertTrue(EnumSet.of(McpRequestOutcome.COMPLETE,
					McpRequestOutcome.CANCELED).contains(requestOutcome.get()),
					"Semantic completion or shutdown cancellation may win observation, "
							+ "but neither may commit the fenced subscription.");
			stopThread.join(WAIT.toMillis());
			assertFalse(stopThread.isAlive(), "Server stop did not finish.");
			if (!responseFuture.isDone())
				clientCanceledBeforeResponseHead = responseFuture.cancel(true);
			if (stopFailure.get() != null)
				throw new AssertionError("Server stop failed.", stopFailure.get());
			InternalShutdownResult shutdownResult = lifecycleAdapter
					.result(lifecycleGeneration).orElseThrow();
			InternalLifecycleComponentShutdownResult participant = shutdownResult
					.participantResult(InternalLifecycleComponentType.MCP).orElseThrow();
			assertTrue(EnumSet.of(InternalShutdownDisposition.GRACEFUL,
					InternalShutdownDisposition.FORCED).contains(
							shutdownResult.disposition()),
					() -> "participant=" + participant.disposition()
							+ ", residual=" + participant.residualActivity()
							+ ", failures=" + participant.failures());
			InternalLifecycleComponentShutdownDisposition expectedParticipantDisposition =
					shutdownResult.disposition()
							== InternalShutdownDisposition.GRACEFUL
							? InternalLifecycleComponentShutdownDisposition.GRACEFUL_TERMINATION
							: InternalLifecycleComponentShutdownDisposition.FORCED_TERMINATION;
			assertEquals(expectedParticipantDisposition,
					participant.disposition(),
					"The participant phase must match the exact shared-deadline winner.");
			assertTrue(participant.residualActivity().isEmpty());
			assertTrue(participant.failures().isEmpty());
			assertEquals(0, handlerExecutor.shutdownNowCalls(),
					"Application executor shutdown remains cooperative during force.");

			if (!clientCanceledBeforeResponseHead) {
				try {
					HttpResponse<InputStream> response = responseFuture
							.orTimeout(WAIT.toMillis(),
									java.util.concurrent.TimeUnit.MILLISECONDS)
							.join();
					try (InputStream ignored = response.body()) {
						assertNotEquals(200, response.statusCode(),
								"Shutdown must not commit an SSE head after acceptance closes.");
					}
				} catch (CompletionException exception) {
					// Shutdown closes an exchange for which no response head was committed.
					assertTrue(exception.getCause() instanceof IOException,
							() -> "Expected a connection failure, but received "
									+ exception.getCause());
				}
			}
		} finally {
			releaseContext.countDown();
			handlerExecutor.releaseShutdown();
			if (stopStarted) {
				try {
					stopThread.join(WAIT.toMillis());
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new AssertionError(e);
				}
			}
			soklet.close();
			if (responseFuture != null)
				responseFuture.cancel(true);
		}

		assertFalse(stopThread.isAlive(), "Server stop did not finish.");
		if (stopFailure.get() != null)
			throw new AssertionError("Server stop failed.", stopFailure.get());
		assertEquals(0, handlerExecutor.shutdownNowCalls(),
				"MCP force signals exchanges but preserves graceful executor shutdown.");
		assertEquals(1, requestFinishes.get());
		assertTrue(lifecycleAdapter(server).retentionSummary().isEmpty());
		McpServerDiagnostics diagnostics = server.getDiagnostics();
		assertEquals(0, diagnostics.getActiveHandlerExecutions());
		assertEquals(0, diagnostics.getRequestHandlerQueueDepth());
		assertEquals(0, diagnostics.getActiveRequestStreams());
		assertEquals(0, diagnostics.getActiveSubscriptions());
	}

	@Test
	void generationsFenceDeliveryAndDisabledControlStillThrows() {
		McpServer localized = server(true, localizer(
				text -> McpLocalizationResult.useDefaultText()));

		// No active listener or simulator generation: accepted as a no-op.
		localized.getLocalizationCatalogInvalidator().invalidateCatalogs();

		McpServer unlocalized = server(true, null);
		assertFalse(unlocalized.getLocalizationCatalogInvalidator().isEnabled());
		assertThrows(IllegalStateException.class,
				() -> unlocalized.getLocalizationCatalogInvalidator().invalidateCatalogs());
	}

	@Test
	void twoNodesInvalidateIndependently() {
		AtomicReference<String> firstSnapshot = new AtomicReference<>("FIRST-OLD:");
		AtomicReference<String> secondSnapshot = new AtomicReference<>("SECOND-OLD:");
		AtomicReference<McpServer> first = new AtomicReference<>();
		AtomicReference<McpServer> second = new AtomicReference<>();

		SokletSimulator.run(simulatorConfig(true, localizer(
				text -> McpLocalizationResult.localized(
						firstSnapshot.get() + text.getDefaultText()))), firstSimulator -> {
			first.set(firstSimulator.getMcpServer().orElseThrow());
			SokletSimulator.run(simulatorConfig(true, localizer(
					text -> McpLocalizationResult.localized(
							secondSnapshot.get() + text.getDefaultText()))), secondSimulator -> {
				second.set(secondSimulator.getMcpServer().orElseThrow());
				McpSimulation firstSubscription = firstSimulator
						.startMcpRequest(subscriptionRequest("node-one",
								"\"toolsListChanged\":true"));
				McpSimulation secondSubscription = secondSimulator
						.startMcpRequest(subscriptionRequest("node-two",
								"\"toolsListChanged\":true"));
				nextFrame(firstSubscription);
				nextFrame(secondSubscription);

				// The control is a local-server operation: each node's call
				// reaches only its own streams.
				firstSnapshot.set("FIRST-NEW:");
				first.get().getLocalizationCatalogInvalidator().invalidateCatalogs();
				assertTrue(nextFrame(firstSubscription)
						.contains("notifications/tools/list_changed"));
				assertTrue(pollFrame(secondSubscription,
						Duration.ofMillis(150)).isEmpty(),
						"Node one's invalidation must not reach node two.");

				secondSnapshot.set("SECOND-NEW:");
				second.get().getLocalizationCatalogInvalidator().invalidateCatalogs();
				assertTrue(nextFrame(secondSubscription)
						.contains("notifications/tools/list_changed"));
			});
		});
	}

	@Test
	void mixedLocalizedEndpointsShareOnePublisherAndFanOutToEveryEndpoint() {
		CountingPublisher publisher = new CountingPublisher();
		McpSubscriptionConfig subscriptions = McpSubscriptionConfig
				.withEventPublisherAndNotificationTypes(publisher, EnumSet.of(
						McpSubscriptionNotificationType.RESOURCES_LIST_CHANGED))
				.build();
		List<McpEndpoint> endpoints = List.of(
				sharedPublisherEndpoint("/localization/shared-one", "One", subscriptions),
				sharedPublisherEndpoint("/localization/shared-two", "Two", subscriptions),
				sharedPublisherEndpoint("/localization/shared-plain", null, subscriptions));
		SokletSimulator.run(simulatorConfig(endpoints, localizer(text ->
				McpLocalizationResult.useDefaultText())), simulator -> {
			List<McpSimulation> simulations = List.of(
					simulator.startMcpRequest(request(
							"/localization/shared-one", "shared-one",
							"subscriptions/listen",
							",\"notifications\":{\"resourcesListChanged\":true}")),
					simulator.startMcpRequest(request(
							"/localization/shared-two", "shared-two",
							"subscriptions/listen",
							",\"notifications\":{\"resourcesListChanged\":true}")),
					simulator.startMcpRequest(request(
							"/localization/shared-plain", "shared-plain",
							"subscriptions/listen",
							",\"notifications\":{\"resourcesListChanged\":true}")));
			for (McpSimulation simulation : simulations)
				assertTrue(nextFrame(simulation)
						.contains("\"resourcesListChanged\":true"));
			assertEquals(1, publisher.subscriptionCount(),
					"Shared application publisher must register once per server generation.");

			publisher.publishResourcesListChanged();
			for (McpSimulation simulation : simulations) {
				String frame = nextFrame(simulation);
				assertTrue(frame.contains("notifications/resources/list_changed"), frame);
			}
		});

		assertEquals(1, publisher.closeCount());
	}

	private static McpEndpoint sharedPublisherEndpoint(String path,
			String title, McpSubscriptionConfig subscriptions) {
		McpImplementation.Builder information = McpImplementation
				.withNameAndVersion(path.substring(path.lastIndexOf('/') + 1), "1.0");
		if (title != null)
			information.title(title);
		return McpEndpoint.withPath(path, information.build(), java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.resourceRegistrations(java.util.List.of(McpResourceRegistration.withUriAndName(
						URI.create("shared:" + path), "shared", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.handler((request, resource, features) ->
								McpCompleteResult.fromResourceOutput(
										McpResourceOutput.withContent(McpTextResourceContents
														.withUriAndText(resource.getUri(),
																"unused")
														.build())
												.build()))
						.build()))
				.subscriptionProtocolVersions(java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28)).subscriptionConfig(subscriptions)
				.build();
	}

	private static final class CountingPublisher
			implements McpSubscriptionEventPublisher {
		private final AtomicInteger subscriptions = new AtomicInteger();
		private final AtomicInteger closes = new AtomicInteger();
		private final CopyOnWriteArrayList<McpSubscriptionEventListener> listeners =
				new CopyOnWriteArrayList<>();

		@Override
		public McpSubscriptionEventRegistration subscribe(
				McpSubscriptionEventListener listener) {
			java.util.Objects.requireNonNull(listener);
			listeners.add(listener);
			subscriptions.incrementAndGet();
			AtomicBoolean closed = new AtomicBoolean();
			return () -> {
				if (closed.compareAndSet(false, true)) {
					listeners.remove(listener);
					closes.incrementAndGet();
				}
			};
		}

		@Override
		public void publish(McpSubscriptionEvent event) {
			java.util.Objects.requireNonNull(event);
			for (McpSubscriptionEventListener listener : listeners)
				listener.onEvent(event);
		}

		private int subscriptionCount() {
			return subscriptions.get();
		}

		private int closeCount() {
			return closes.get();
		}
	}

	private static final class BlockingShutdownExecutorService
			extends java.util.concurrent.AbstractExecutorService {
		private final java.util.concurrent.ExecutorService delegate =
				java.util.concurrent.Executors.newSingleThreadExecutor();
		private final CountDownLatch shutdownStarted = new CountDownLatch(1);
		private final CountDownLatch releaseShutdown = new CountDownLatch(1);
		private final AtomicInteger shutdownInterruptions = new AtomicInteger();
		private final AtomicInteger shutdownNowCalls = new AtomicInteger();

		@Override
		public void shutdown() {
			this.shutdownStarted.countDown();
			try {
				this.releaseShutdown.await();
			} catch (InterruptedException exception) {
				this.shutdownInterruptions.incrementAndGet();
				Thread.currentThread().interrupt();
			}
			this.delegate.shutdown();
		}

		@Override
		public List<Runnable> shutdownNow() {
			this.shutdownNowCalls.incrementAndGet();
			this.releaseShutdown.countDown();
			return this.delegate.shutdownNow();
		}

		@Override
		public boolean isShutdown() {
			return this.delegate.isShutdown();
		}

		@Override
		public boolean isTerminated() {
			return this.delegate.isTerminated();
		}

		@Override
		public boolean awaitTermination(long timeout,
				java.util.concurrent.TimeUnit unit) throws InterruptedException {
			return this.delegate.awaitTermination(timeout, unit);
		}

		@Override
		public void execute(Runnable command) {
			this.delegate.execute(command);
		}

		private CountDownLatch shutdownStarted() {
			return this.shutdownStarted;
		}

		private void releaseShutdown() {
			this.releaseShutdown.countDown();
		}

		private int shutdownInterruptions() {
			return this.shutdownInterruptions.get();
		}

		private int shutdownNowCalls() {
			return this.shutdownNowCalls.get();
		}
	}

	private static McpLocalizer localizer(
			McpLocalizationLookup localizationLookup) {
		return McpLocalizer.withFallbackLocale(Locale.ENGLISH,
				request -> McpLocalizationContext.withLocale(
						Locale.CANADA_FRENCH, localizationLookup).build())
				.build();
	}

	private static McpServer server(boolean subscriptions,
			McpLocalizer localizer) {
		return server(subscriptions, localizer, Optional.empty());
	}

	private static McpServer server(boolean subscriptions,
			McpLocalizer localizer,
			Optional<java.util.concurrent.ExecutorService> handlerExecutor) {
		return server(reloadEndpoint(subscriptions), localizer, handlerExecutor);
	}

	private static McpEndpoint reloadEndpoint(boolean subscriptions) {
		McpEndpoint.Builder builder = McpEndpoint.withPath(MCP_PATH,
				McpImplementation
						.withNameAndVersion("localization-reload", "1.0")
						.title("Canonical title")
						.description("Canonical description")
						.build(), java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.subscriptionProtocolVersions(Set.of(McpProtocolVersion.V2026_07_28))
				.toolRegistrations(java.util.List.of(McpToolRegistration.withName("reload.tool", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.jsonObjectArguments()
						.handler((request, arguments, features) ->
								McpCompleteResult.fromToolText("unused"))
						.title("Tool title")
						.build()))
				.promptRegistrations(java.util.List.of(McpPromptRegistration.withName("reload.prompt", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.handler((request, context, features) ->
								McpCompleteResult.fromPromptOutput(
										McpPromptOutput.fromMessages()))
						.title("Prompt title")
						.build()))
				.resourceRegistrations(java.util.List.of(McpResourceRegistration.withUriAndName(
						URI.create("reload://text"), "text", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
						.handler((request, resource, features) ->
								McpCompleteResult.fromResourceOutput(
										McpResourceOutput.withContent(McpTextResourceContents
														.withUriAndText(URI.create(
																"reload://text"),
																"unused")
														.build())
												.build()))
						.title("Resource title")
						.build()));

		if (subscriptions)
			builder.subscriptionConfig(subscriptions());

		return builder.build();
	}

	private static McpServer server(McpEndpoint endpoint,
			McpLocalizer localizer) {
		return server(endpoint, localizer, Optional.empty());
	}

	private static McpServer server(McpEndpoint endpoint,
			McpLocalizer localizer,
			Optional<java.util.concurrent.ExecutorService> handlerExecutor) {
		McpEndpointRegistry endpointRegistry =
				McpEndpointRegistry.fromEndpoints(List.of(endpoint));
		return server(localizer, handlerExecutor,
				McpServer.withPort(0).endpointRegistry(endpointRegistry));
	}

	private static McpServer server(McpLocalizer localizer,
			Optional<java.util.concurrent.ExecutorService> handlerExecutor,
			McpServer.Builder builder) {
		configureServer(builder, localizer, handlerExecutor);
		return builder.build();
	}

	private static void configureServer(McpServer.Builder builder,
			McpLocalizer localizer,
			Optional<java.util.concurrent.ExecutorService> handlerExecutor) {
		builder
				.host(LOOPBACK)
				.requestRateLimiter(context -> McpRateLimitDecision.allowed())
				.toolRateLimiter(context -> McpRateLimitDecision.allowed())
				.corsAuthorizer(CorsAuthorizer.rejectAllInstance())
				.allowedHosts(Set.of(LOOPBACK))
				.subscriptionAuthorizer((context, features) ->
						McpSubscriptionAuthorization.Allowed.fromValidUntil(
								Instant.now().plus(Duration.ofMinutes(5))));

		if (localizer != null)
			builder.localizer(localizer);
		handlerExecutor.ifPresent(executor -> builder
				.requestHandlerExecutorServiceSupplier(() -> executor));
	}

	private static McpSubscriptionConfig subscriptions() {
		return McpSubscriptionConfig
				.withEventPublisherAndNotificationTypes(
						McpSubscriptionEventPublisher.fromInMemoryDefaults(),
						EnumSet.of(McpSubscriptionNotificationType
								.RESOURCES_LIST_CHANGED))
				.build();
	}

	private static McpResourceRegistration bareResource() {
		return McpResourceRegistration.withUriAndName(
				URI.create("reload://bare"), "bare", java.util.Set.of(com.soklet.McpProtocolVersion.V2026_07_28))
				.handler((request, resource, features) ->
						McpCompleteResult.fromResourceOutput(
								McpResourceOutput.withContent(McpTextResourceContents
												.withUriAndText(URI.create(
														"reload://bare"),
														"unused")
												.build())
										.build()))
				.build();
	}

	private static SimulatorConfig simulatorConfig(boolean subscriptions,
			McpLocalizer localizer) {
		return simulatorConfig(reloadEndpoint(subscriptions), localizer);
	}

	private static SimulatorConfig simulatorConfig(McpEndpoint endpoint,
			McpLocalizer localizer) {
		return simulatorConfig(List.of(endpoint), localizer);
	}

	private static SimulatorConfig simulatorConfig(List<McpEndpoint> endpoints,
			McpLocalizer localizer) {
		return simulatorConfig(endpoints, localizer, null);
	}

	private static SimulatorConfig expiringSubscriptionConfig(McpLocalizer localizer) {
		return simulatorConfig(List.of(reloadEndpoint(true)), localizer, Duration.ofMillis(400));
	}

	private static SimulatorConfig simulatorConfig(List<McpEndpoint> endpoints,
			McpLocalizer localizer, Duration maximumSubscriptionDuration) {
		return SimulatorConfig.builder().configureMcpServer(builder -> {
			builder.port(0);
			builder.endpointRegistry(McpEndpointRegistry.fromEndpoints(endpoints))
					.admissionController(
							McpAdmissionController.acceptAllInstance());
			configureServer(builder, localizer, Optional.empty());
			builder.maximumSubscriptionDuration(maximumSubscriptionDuration);
		})
				.resourceMethodResolver(ResourceMethodResolver.fromMethods(Set.of()))
				.lifecyclePolicy(TEST_LIFECYCLE_POLICY)
				.build();
	}

	private static String discoveryBody(boolean subscriptions,
			McpLocalizer localizer) {
		AtomicReference<String> captured = new AtomicReference<>();

		SokletSimulator.run(simulatorConfig(subscriptions, localizer), simulator -> {
			McpSimulation simulation = simulator.startMcpRequest(
					request("discover", "server/discover", ""));

			try {
				McpSimulationResponse response = simulation.awaitResponse(WAIT)
						.orElseThrow(() -> new AssertionError("Timed out."));
				captured.set(new String(response.getBody().orElseThrow(),
						StandardCharsets.UTF_8));
				simulation.awaitCompletion(WAIT);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		});

		return captured.get();
	}

	private static String nextFrame(McpSimulation simulation) {
		try {
			return new String(simulation.awaitStreamItem(WAIT)
					.orElseThrow(() -> new AssertionError("Timed out."))
					.getEncodedBytes(), StandardCharsets.UTF_8);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private static Optional<McpSimulationStreamItem> pollFrame(
			McpSimulation simulation, Duration timeout) {
		try {
			return simulation.awaitStreamItem(timeout);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS))
				throw new AssertionError("Timed out.");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private static void awaitShutdownRequested(
			McpTransportLifecycleAdapter.Generation generation) {
		long deadline = System.nanoTime() + WAIT.toNanos();
		while (!generation.shutdownRequested()
				&& System.nanoTime() - deadline < 0L)
			Thread.onSpinWait();
		assertTrue(generation.shutdownRequested(),
				"MCP shutdown intent was not published before the test deadline.");
	}

	private static McpTransportLifecycleAdapter lifecycleAdapter(
			McpServer server) throws ReflectiveOperationException {
		Field adapterField = DefaultMcpServer.class.getDeclaredField(
				"lifecycleAdapter");
		adapterField.setAccessible(true);
		return (McpTransportLifecycleAdapter) adapterField.get(server);
	}

	private static List<String> drain(McpSimulation simulation) {
		List<String> frames = new ArrayList<>();

		try {
			Optional<McpSimulationStreamItem> item;
			while ((item = simulation.awaitStreamItem(Duration.ZERO)).isPresent())
				frames.add(new String(item.orElseThrow().getEncodedBytes(),
						StandardCharsets.UTF_8));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}

		assertTrue(!frames.isEmpty(), "Expected at least the terminal frame.");
		return frames;
	}

	private static Request subscriptionRequest(String id, String notifications) {
		return request(id, "subscriptions/listen",
				",\"notifications\":{" + notifications + "}");
	}

	private static Request request(String id, String method,
			String additionalParameters) {
		return request(MCP_PATH, id, method, additionalParameters);
	}

	private static Request request(String path, String id, String method,
			String additionalParameters) {
		String body = "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
				+ "\",\"method\":\"" + method + "\",\"params\":{\"_meta\":{"
				+ "\"io.modelcontextprotocol/protocolVersion\":\""
				+ PROTOCOL_VERSION + "\","
				+ "\"io.modelcontextprotocol/clientCapabilities\":{}}"
				+ additionalParameters + "}}";
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("Host", List.of(LOOPBACK + ":0"));
		headers.put("Content-Type", List.of("application/json; charset=UTF-8"));
		headers.put("Accept", List.of("application/json, text/event-stream"));
		headers.put("MCP-Protocol-Version", List.of(PROTOCOL_VERSION));
		headers.put("Mcp-Method", List.of(method));
		return Request.withPath(HttpMethod.POST, path)
				.headers(headers)
				.body(body.getBytes(StandardCharsets.UTF_8))
				.build();
	}
}
