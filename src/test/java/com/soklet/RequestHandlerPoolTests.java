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

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class RequestHandlerPoolTests {
	@Test
	void timedOutHttpRequestsFreeTheirPlaceWhileTheWorkerIsStillBusy() throws Exception {
		try (Fixture fixture = new Fixture(false)) {
			fixture.verifyRecovery();
		}
	}

	@Test
	void timedOutSseHandshakesRetainAdmissionThroughTheTimeoutWriteThenFreeTheirPlace() throws Exception {
		try (Fixture fixture = new Fixture(true)) {
			fixture.verifyRecovery();
		}
	}

	@Test
	void gracefulShutdownWaitsForTheDiscardedHandshakesTimeoutWriter() throws Exception {
		try (Fixture fixture = new Fixture(true); Socket busy = fixture.send("busy")) {
			assertTrue(fixture.started.await(3, SECONDS));
			try (Socket queued = fixture.send("queued")) {
				await(() -> fixture.pool.getQueue().size() == 1);
				assertEquals("HTTP/1.1 503", fixture.status(busy));
				assertTrue(fixture.writing.await(3, SECONDS));
				fixture.release.countDown();
				await(() -> fixture.pending.size() == 1);
				var stopped = CompletableFuture.runAsync(fixture.stop);
				try {
					await(fixture.pool::isTerminated);
					assertFalse(stopped.isDone(), "The queued handshake's timeout writer is still live");
					assertEquals(1, fixture.pending.size());
				} finally {
					fixture.finishWrite.countDown();
				}
				assertEquals("HTTP/1.1 503", fixture.status(queued));
				stopped.get(3, SECONDS);
				assertTrue(fixture.pending.isEmpty());
				assertEquals(List.of("/busy"), fixture.calls);
			}
		}
	}

	@Test
	void largeQueueReclaimsExpiredTasksInOnePassAndKeepsLiveTasksInOrder() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		List<Integer> calls = new CopyOnWriteArrayList<>();
		try (var pool = new RequestHandlerPool(1, 128, Thread.ofVirtual().factory())) {
			try {
				pool.execute(() -> awaitRelease(release));
				var tasks = new RequestHandlerPool.Submission[128];
				for (int i = 0; i < tasks.length; i++) {
					int index = i;
					tasks[i] = new RequestHandlerPool.Submission();
					assertTrue(tasks[i].submit(pool, () -> calls.add(index)));
				}
				for (int i = 1; i < 127; i++) {
					assertTrue(tasks[i].expire());
					assertFalse(tasks[i].expire());
				}
				assertTrue(new RequestHandlerPool.Submission().submit(pool, () -> calls.add(128)));
				assertEquals(3, pool.getQueue().size());
			} finally {
				release.countDown();
			}
		}
		assertEquals(List.of(0, 127, 128), calls);
	}

	@Test
	void timeoutBeforePublicationLeavesCleanupWithSubmitter() {
		AtomicInteger calls = new AtomicInteger();
		try (var pool = new RequestHandlerPool(1, 1, Thread.ofVirtual().factory())) {
			var task = new RequestHandlerPool.Submission();
			assertFalse(task.expire());
			assertFalse(task.submit(pool, calls::incrementAndGet));
		}
		assertEquals(0, calls.get());
	}

	@Test
	void unparsedRequestTimeoutAlsoFreesTheHandlerQueue() throws Exception {
		CountDownLatch release = new CountDownLatch(1), completed = new CountDownLatch(1);
		AtomicInteger parsed = new AtomicInteger();
		var scheduler = new TimeoutScheduler(Thread.ofPlatform().factory());
		try (var pool = new RequestHandlerPool(1, 1, Thread.ofVirtual().factory())) {
			try {
				pool.execute(() -> awaitRelease(release));
				assertTrue(UnparsedRequestResponseSupport.submit(pool, scheduler, Duration.ofMillis(100),
						() -> { parsed.incrementAndGet(); throw new AssertionError(); },
						null, new LifecycleObserver() {}, event -> {}, response -> {}, completed::countDown));
				assertTrue(completed.await(3, SECONDS));
				assertTrue(pool.getQueue().isEmpty());
			} finally {
				release.countDown();
			}
		} finally {
			scheduler.shutdownNow();
			assertTrue(scheduler.awaitTermination(2, SECONDS));
		}
		assertEquals(0, parsed.get());
	}

	private static void awaitRelease(CountDownLatch release) {
		while (release.getCount() > 0) {
			try { release.await(); }
			catch (InterruptedException ignored) { /* Simulate a handler that ignores timeout interrupts. */ }
		}
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long start = System.nanoTime();
		while (!condition.getAsBoolean() && System.nanoTime() - start < SECONDS.toNanos(3))
			Thread.sleep(2);
		assertTrue(condition.getAsBoolean());
	}

	private static final class Fixture implements AutoCloseable {
		final CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
		final CountDownLatch writing = new CountDownLatch(1), finishWrite = new CountDownLatch(1);
		final List<String> calls = new CopyOnWriteArrayList<>();
		final AtomicInteger refusals = new AtomicInteger();
		final boolean sse;
		final Map<?, ?> pending;
		final ThreadPoolExecutor pool;
		final int port;
		final Runnable stop;

		Fixture(boolean sse) throws ReflectiveOperationException {
			this.sse = sse;
			Duration budget = Duration.ofMillis(750);
			var config = SokletConfig.forSimulatorTesting()
					.resourceMethodResolver(ResourceMethodResolver.fromMethods(Set.of()))
					.lifecycleObserver(new LifecycleObserver() {
						@Override public void didFailToEstablishSseConnection(Request request, ResourceMethod method,
								SseConnection.HandshakeFailureReason reason, Throwable failure) {
							if (reason == SseConnection.HandshakeFailureReason.HANDSHAKE_TIMEOUT
									&& request.getResourcePath().getPath().equals("/queued")) {
								writing.countDown();
								awaitRelease(finishWrite);
							}
						}
						@Override public void didFailToAcceptRequest(ServerType type, InetSocketAddress address, String target,
								RequestRejectionReason reason, Throwable failure) {
							if (reason == RequestRejectionReason.REQUEST_HANDLER_QUEUE_FULL) refusals.incrementAndGet();
						}
					}).build();
			if (sse) {
				var server = (DefaultSseServer) SseServer.withPort(0).host("127.0.0.1")
						.requestHandlerConcurrency(1).requestHandlerQueueCapacity(1).requestHandlerTimeout(budget).build();
				var active = DefaultSseServer.class.getDeclaredField("activeHandshakes");
				active.setAccessible(true);
				pending = (Map<?, ?>) active.get(server);
				server.initialize(config, this::handle);
				server.start();
				stop = server::stop;
				port = server.getBoundAddress().orElseThrow().getPort();
				pool = (ThreadPoolExecutor) server.getRequestHandlerExecutorService().orElseThrow();
			} else {
				pending = Map.of();
				var server = (DefaultHttpServer) HttpServer.withPort(0).host("127.0.0.1")
						.requestHandlerConcurrency(1).requestHandlerQueueCapacity(1).requestHandlerTimeout(budget).build();
				server.initialize(config, this::handle);
				server.start();
				stop = server::stop;
				port = server.getBoundAddress().orElseThrow().getPort();
				pool = (ThreadPoolExecutor) server.getRequestHandlerExecutorService().orElseThrow();
			}
		}

		void handle(Request request, Consumer<HttpRequestResult> response) {
			String path = request.getResourcePath().getPath();
			calls.add(path);
			if (path.equals("/busy")) {
				started.countDown();
				awaitRelease(release);
			}
			response.accept(HttpRequestResult.withMarshaledResponse(MarshaledResponse.fromStatusCode(204)).build());
		}

		Socket send(String path) throws Exception {
			Socket socket = new Socket("127.0.0.1", port);
			socket.setSoTimeout(5000);
			socket.getOutputStream().write(("GET /" + path + " HTTP/1.1\r\nHost: localhost\r\n"
					+ "Accept: text/event-stream\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
			return socket;
		}

		String status(Socket socket) throws Exception {
			return new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
		}

		void verifyRecovery() throws Exception {
			try (Socket busy = send("busy")) {
				assertTrue(started.await(3, SECONDS));
				try (Socket queued = send("queued")) {
					await(() -> pool.getQueue().size() == 1);
					assertEquals("HTTP/1.1 503", status(busy));
					if (sse) {
						assertTrue(writing.await(3, SECONDS));
						assertTrue(pool.getQueue().isEmpty());
						try (Socket overflow = send("overflow")) {
							assertEquals("HTTP/1.1 503", status(overflow));
							assertEquals(1, refusals.get(), "A live timeout writer still occupies admission");
						}
						finishWrite.countDown();
					}
					assertEquals("HTTP/1.1 503", status(queued));
					if (sse) await(() -> pending.size() == 1);
					assertTrue(pool.getQueue().isEmpty());
					try (Socket next = send("next")) {
						await(() -> pool.getQueue().size() == 1);
						release.countDown();
						assertEquals("HTTP/1.1 204", status(next));
					}
				}
			}
			assertEquals(List.of("/busy", "/next"), calls);
		}

		@Override public void close() {
			finishWrite.countDown();
			release.countDown();
			stop.run();
		}
	}
}
