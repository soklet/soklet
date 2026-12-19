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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.util.List;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Longer-running HTTP resource-leak soak tests.
 * <p>
 * Workload settings come from the checked-in profile selected by
 * {@code SOKLET_SOAK_PROFILE=smoke|nightly|release}.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class HttpSoakTests {
	private static final byte[] LARGE_BODY = "x".repeat(256 * 1024).getBytes(StandardCharsets.UTF_8);
	private static final SoakProfile PROFILE = SoakProfile.fromSelectedProfile();

	@Test
	public void concurrentHttpChurnReturnsResourcesAndActiveRequestsToBaseline() throws Exception {
		long startedAt = System.nanoTime();
		MetricsCollector metricsCollector = MetricsCollector.defaultInstance();
		int port = findFreePort();
		HttpServer httpServer = httpServer(port, PROFILE.serverConcurrency());
		SokletConfig config = sokletConfig(httpServer, metricsCollector, new QuietLifecycle());
		SoakResourceSnapshot baseline;

		Soklet soklet = Soklet.run(config);
		try (@SuppressWarnings("try") AutoCloseable sokletShutdown = () -> {
			soklet.requestShutdown();
			soklet.awaitShutdownAsync().toCompletableFuture().join();
		}) {
			assertOkResponse(port);
			assertActiveRequestsReturnToZero(metricsCollector, Duration.ofSeconds(3));
			baseline = SoakResourceSnapshot.captureAfterGc();

			RunResult result = runConcurrent(PROFILE.concurrentClients(), PROFILE.cleanRequestsPerClient(), (clientIndex, iteration) -> {
				assertOkResponse(port);
			});

			Assertions.assertTrue(result.failures().isEmpty(), () -> "Unexpected clean churn failures: " + result.failures());
			Assertions.assertEquals(PROFILE.concurrentClients() * PROFILE.cleanRequestsPerClient(), result.completed());
			assertActiveRequestsReturnToZero(metricsCollector, PROFILE.settleTimeout());
			SoakResourceSnapshot finalSnapshot = SoakResourceSnapshot.assertReturnsNear(
					"concurrent HTTP churn",
					baseline,
					PROFILE.settleTimeout(),
					PROFILE.resourceTolerance());
			SoakReport.recordPassedScenario(
					"concurrent HTTP churn",
					"clients=%d, requestsPerClient=%d, serverConcurrency=%d, socketPendingConnectionLimit=%d"
							.formatted(PROFILE.concurrentClients(), PROFILE.cleanRequestsPerClient(), PROFILE.serverConcurrency(),
									PROFILE.socketPendingConnectionLimit()),
					Duration.ofNanos(System.nanoTime() - startedAt),
					baseline,
					finalSnapshot,
					PROFILE.resourceTolerance(),
					SoakReport.observations(
							"Completed operations", Integer.toString(result.completed()),
							"Active requests", activeRequests(metricsCollector).toString(),
							"Settle timeout", PROFILE.settleTimeout().toString()));
		}

		assertHttpServerStopped(httpServer);
	}

	@Test
	public void httpAbortChurnReturnsResourcesAndActiveRequestsToBaseline() throws Exception {
		long startedAt = System.nanoTime();
		MetricsCollector metricsCollector = MetricsCollector.defaultInstance();
		int port = findFreePort();
		HttpServer httpServer = httpServer(port, PROFILE.serverConcurrency());
		AbortLifecycle aborts = new AbortLifecycle();
		SokletConfig config = sokletConfig(httpServer, metricsCollector, aborts);
		SoakResourceSnapshot baseline;

		Soklet soklet = Soklet.run(config);
		try (@SuppressWarnings("try") AutoCloseable sokletShutdown = () -> {
			soklet.requestShutdown();
			soklet.awaitShutdownAsync().toCompletableFuture().join();
		}) {
			assertOkResponse(port);
			assertActiveRequestsReturnToZero(metricsCollector, Duration.ofSeconds(3));
			baseline = SoakResourceSnapshot.captureAfterGc();

			RunResult result = runConcurrent(PROFILE.concurrentClients(), PROFILE.abortIterationsPerClient(), (clientIndex, iteration) -> {
				int mode = Math.floorMod(clientIndex + iteration, 3);
				withConnection(port, PROFILE.abortConnectTimeoutMillis(), aborts, socket -> writeBeforeAbort(socket, port, mode));
			});

			Assertions.assertTrue(result.failures().isEmpty(), () -> "Unexpected abort churn failures: " + result.failures());
			Assertions.assertEquals(PROFILE.concurrentClients() * PROFILE.abortIterationsPerClient(), result.completed());
			Assertions.assertTrue(aborts.pending.isEmpty(), "Unreleased abort registrations");
			assertActiveRequestsReturnToZero(metricsCollector, PROFILE.settleTimeout());
			SoakResourceSnapshot finalSnapshot = SoakResourceSnapshot.assertReturnsNear(
					"HTTP abort churn",
					baseline,
					PROFILE.settleTimeout(),
					PROFILE.resourceTolerance());
			SoakReport.recordPassedScenario(
					"HTTP abort churn",
					"clients=%d, abortIterationsPerClient=%d, abortModes=connect-close/partial-headers/close-before-read, serverConcurrency=%d, socketPendingConnectionLimit=%d, abortConnectTimeoutMillis=%d"
							.formatted(PROFILE.concurrentClients(), PROFILE.abortIterationsPerClient(), PROFILE.serverConcurrency(),
									PROFILE.socketPendingConnectionLimit(), PROFILE.abortConnectTimeoutMillis()),
					Duration.ofNanos(System.nanoTime() - startedAt),
					baseline,
					finalSnapshot,
					PROFILE.resourceTolerance(),
					SoakReport.observations(
							"Completed operations", Integer.toString(result.completed()),
							"Active requests", activeRequests(metricsCollector).toString(),
							"Settle timeout", PROFILE.settleTimeout().toString()));
		}

		assertHttpServerStopped(httpServer);
	}

	private static HttpServer httpServer(int port, int concurrency) {
		return HttpServer.withPort(port)
				.concurrency(concurrency)
				.socketPendingConnectionLimit(PROFILE.socketPendingConnectionLimit())
				.requestHeaderTimeout(Duration.ofSeconds(2))
				.responseWriteIdleTimeout(Duration.ofSeconds(2))
				.build();
	}

	@NonNull
	private static SokletConfig sokletConfig(@NonNull HttpServer httpServer,
																					 @NonNull MetricsCollector metricsCollector,
																					 @NonNull LifecycleObserver lifecycleObserver) {
		return SokletConfig.withHttpServer(httpServer)
				.metricsCollector(metricsCollector)
				.lifecycleObserver(lifecycleObserver)
				.lifecyclePolicy(LifecyclePolicy.builder()
						.gracefulShutdownTimeout(Duration.ofSeconds(3))
						.forcedShutdownTimeout(Duration.ZERO)
						.build())
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(SoakResource.class)))
				.build();
	}

	private static RunResult runConcurrent(int clients,
																				 int iterationsPerClient,
																				 @NonNull SoakOperation operation) throws Exception {
		ExecutorService executorService = Executors.newFixedThreadPool(clients);
		CountDownLatch ready = new CountDownLatch(clients);
		CountDownLatch start = new CountDownLatch(1);
		Queue<String> failures = new ConcurrentLinkedQueue<>();
		AtomicInteger completed = new AtomicInteger();

		try {
			for (int client = 0; client < clients; client++) {
				int clientIndex = client;

				executorService.submit(() -> {
					ready.countDown();

					try {
						if (!start.await(10, TimeUnit.SECONDS))
							throw new AssertionError("Timed out waiting for start signal");

						for (int iteration = 0; iteration < iterationsPerClient; iteration++) {
							try {
								operation.run(clientIndex, iteration);
								completed.incrementAndGet();
							} catch (Throwable throwable) {
								failures.add("client=%d iteration=%d %s: %s".formatted(
										clientIndex,
										iteration,
										throwable.getClass().getSimpleName(),
										throwable.getMessage()));
							}
						}
					} catch (Throwable throwable) {
						failures.add("client=%d setup %s: %s".formatted(
								clientIndex,
								throwable.getClass().getSimpleName(),
								throwable.getMessage()));
					}
				});
			}

			Assertions.assertTrue(ready.await(10, TimeUnit.SECONDS), "Clients did not become ready");
			start.countDown();
			executorService.shutdown();
			Assertions.assertTrue(executorService.awaitTermination(PROFILE.runTimeout().toSeconds(), TimeUnit.SECONDS),
					"Timed out waiting for soak clients to finish");
		} finally {
			executorService.shutdownNow();
		}

		return new RunResult(completed.get(), failures);
	}

	private static void assertOkResponse(int port) throws Exception {
		withConnection(port, 2_000, null, socket -> {
			socket.setSoTimeout(2_000);
			writeAscii(socket, """
					GET /health HTTP/1.1\r
					Host: 127.0.0.1:%s\r
					Connection: close\r
					\r
					""".formatted(port));

			String response = readAscii(socket.getInputStream());
			Assertions.assertTrue(response.startsWith("HTTP/1.1 200"), "Unexpected response: " + firstLine(response));
			Assertions.assertTrue(response.endsWith("ok"), "Unexpected response body: " + response);
		});
	}

	private static void writeBeforeAbort(@NonNull Socket socket, int port, int mode) throws IOException {
		if (mode == 0)
			return; // Close without sending bytes.

		if (mode == 1) {
			writeAscii(socket, "GET /health HTTP/1.1\r\nHost: 127.0.0.1:" + port);
		} else {
			writeAscii(socket, """
					GET /large HTTP/1.1\r
					Host: 127.0.0.1:%s\r
					Connection: close\r
					\r
					""".formatted(port));
		}
	}

	private static void assertActiveRequestsReturnToZero(@NonNull MetricsCollector metricsCollector,
																											 @NonNull Duration timeout) throws InterruptedException {
		long deadline = System.nanoTime() + timeout.toNanos();
		Long activeRequests = activeRequests(metricsCollector);

		while (System.nanoTime() < deadline) {
			if (activeRequests.longValue() == 0L)
				return;

			Thread.sleep(100L);
			activeRequests = activeRequests(metricsCollector);
		}

		Assertions.fail("Active requests did not return to zero within %s; last=%s"
				.formatted(timeout, activeRequests));
	}

	@NonNull
	private static Long activeRequests(@NonNull MetricsCollector metricsCollector) {
		return metricsCollector.snapshot()
				.map(MetricsCollector.Snapshot::getActiveRequests)
				.orElse(0L);
	}

	private static void assertHttpServerStopped(@NonNull HttpServer httpServer) {
		DefaultHttpServer defaultHttpServer = (DefaultHttpServer) httpServer;

		Assertions.assertTrue(defaultHttpServer.getEventLoop().isEmpty(), "Event loop should be cleared after stop");
		Assertions.assertTrue(defaultHttpServer.getRequestHandlerExecutorService().isEmpty(),
				"Request handler executor should be cleared after stop");
		Assertions.assertTrue(defaultHttpServer.getRequestHandlerTimeoutScheduler().isEmpty(),
				"Timeout scheduler should be cleared after stop");
	}

	private static int findFreePort() throws IOException {
		try (ServerSocket serverSocket = new ServerSocket(0)) {
			serverSocket.setReuseAddress(true);
			return serverSocket.getLocalPort();
		}
	}

	@FunctionalInterface
	private interface SocketOperation {
		void run(@NonNull Socket socket) throws IOException;
	}

	private static void withConnection(int port, int timeoutMillis,
																		 @Nullable AbortLifecycle aborts,
																		 @NonNull SocketOperation operation) throws IOException, InterruptedException {
		InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
		IOException last = null;

		while (System.nanoTime() < deadline) {
			if (last != null) {
				Thread.sleep(30L);
				if (System.nanoTime() >= deadline)
					break;
			}

			try (Socket socket = new Socket();
					 PendingAbort pending = aborts == null ? null : new PendingAbort(aborts, socket)) {
				try {
					long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
					int attemptMillis = Math.clamp(remainingMillis, 1, Math.max(250, timeoutMillis / 2));
					socket.connect(address, attemptMillis);
				} catch (IOException e) {
					last = e;
					continue;
				}

				if (pending != null)
					pending.awaitAcceptance(deadline);

				operation.run(socket);
				return;
			}
		}

		throw last != null ? last : new IOException("Unable to connect to " + address);
	}

	private static void writeAscii(@NonNull Socket socket,
																 @NonNull String value) throws IOException {
		socket.getOutputStream().write(value.getBytes(StandardCharsets.ISO_8859_1));
		socket.getOutputStream().flush();
	}

	@NonNull
	private static String readAscii(@NonNull InputStream inputStream) throws IOException {
		try (InputStream stream = inputStream) {
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int read;

			while ((read = stream.read(buffer)) != -1)
				bytes.write(buffer, 0, read);

			return bytes.toString(StandardCharsets.ISO_8859_1);
		}
	}

	@NonNull
	private static String firstLine(@NonNull String response) {
		int endOfLine = response.indexOf("\r\n");
		return endOfLine < 0 ? response : response.substring(0, endOfLine);
	}

	@ThreadSafe
	public static class SoakResource {
		@GET("/health")
		public String health() {
			return "ok";
		}

		@GET("/large")
		public Response large() {
			return Response.withStatusCode(200)
					.headers(java.util.Map.of("Content-Type", List.of("application/octet-stream")))
					.body(LARGE_BODY)
					.build();
		}
	}

	private static class QuietLifecycle implements LifecycleObserver {
		@Override
		public void didReceiveLogEvent(@NonNull LogEvent logEvent) {
			// Keep soak-test output focused on assertion failures.
		}
	}

	// A successful connect can still be pending in the OS backlog. Match each
	// loopback socket before resetting it so every abort reaches the server.
	private static final class AbortLifecycle extends QuietLifecycle {
		private final ConcurrentHashMap<Integer, CountDownLatch> pending = new ConcurrentHashMap<>();

		@Override
		public void didAcceptConnection(@NonNull ServerType serverType, @Nullable InetSocketAddress remoteAddress) {
			if (serverType == ServerType.HTTP && remoteAddress != null) {
				CountDownLatch accepted = pending.get(remoteAddress.getPort());
				if (accepted != null)
					accepted.countDown();
			}
		}
	}

	private static final class PendingAbort implements AutoCloseable {
		private final AbortLifecycle lifecycle;
		private final int localPort;
		private final CountDownLatch accepted = new CountDownLatch(1);

		private PendingAbort(@NonNull AbortLifecycle lifecycle, @NonNull Socket socket) throws IOException {
			this.lifecycle = lifecycle;
			socket.setSoLinger(true, 0);
			// Register before connect, as the callback can precede its return.
			socket.bind(new InetSocketAddress("127.0.0.1", 0));
			this.localPort = socket.getLocalPort();
			Assertions.assertNull(lifecycle.pending.putIfAbsent(localPort, accepted), "Duplicate abort registration");
		}

		private void awaitAcceptance(long deadline) throws InterruptedException {
			if (!accepted.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS))
				throw new AssertionError("Server did not accept client port " + localPort);
		}

		@Override
		public void close() {
			lifecycle.pending.remove(localPort, accepted);
		}
	}

	private record RunResult(int completed, @NonNull Queue<String> failures) {}

	@FunctionalInterface
	private interface SoakOperation {
		void run(int clientIndex, int iteration) throws Exception;
	}

	private record SoakProfile(int concurrentClients,
														 int cleanRequestsPerClient,
														 int abortIterationsPerClient,
														 int serverConcurrency,
														 int socketPendingConnectionLimit,
														 int abortConnectTimeoutMillis,
														 @NonNull Duration runTimeout,
														 @NonNull Duration settleTimeout,
														 SoakResourceSnapshot.ResourceTolerance resourceTolerance) {
		@NonNull
		private static SoakProfile fromSelectedProfile() {
			SoakProfiles.SelectedProfile profile = SoakProfiles.selected();

			return new SoakProfile(
					profile.integer("http.concurrentClients"),
					profile.integer("http.cleanRequestsPerClient"),
					profile.integer("http.abortIterationsPerClient"),
					profile.integer("http.serverConcurrency"),
					profile.integer("http.socketPendingConnectionLimit"),
					profile.integer("http.abortConnectTimeoutMillis"),
					profile.durationMillis("http.runTimeoutMillis"),
					profile.durationMillis("http.settleTimeoutMillis"),
					new SoakResourceSnapshot.ResourceTolerance(
							profile.number("http.resourceTolerance.maxOpenFileDescriptorGrowth"),
							profile.number("http.resourceTolerance.maxHeapGrowthBytes"),
							profile.integer("http.resourceTolerance.maxLiveThreadGrowth")));
		}
	}
}
