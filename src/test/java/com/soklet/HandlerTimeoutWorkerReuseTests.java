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
import com.soklet.annotation.SseEventSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class HandlerTimeoutWorkerReuseTests {

	@Test
	void httpWorkerCannotRetireBeforeItsTimeoutInterruptIsDelivered() throws Exception {
		exerciseWorkerReuse(false, false);
	}

	@Test
	void sseWorkerCannotRetireBeforeItsTimeoutInterruptIsDelivered() throws Exception {
		exerciseWorkerReuse(true, false);
	}

	@Test
	void httpTimeoutStillRespondsWhenWorkerInterruptThrows() throws Exception {
		exerciseWorkerReuse(false, true);
	}

	@Test
	void sseTimeoutStillRespondsWhenWorkerInterruptThrows() throws Exception {
		exerciseWorkerReuse(true, true);
	}

	@Test
	void delayedDeliverySkipsARetiredWorkerAndSaturationDoesNotQueueInterrupts() throws Exception {
		CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
		AtomicBoolean staleInterrupt = new AtomicBoolean(), excessInterrupt = new AtomicBoolean();
		TimeoutScheduler scheduler = new TimeoutScheduler(Thread.ofPlatform().daemon().factory(), 1, delivery -> {
			entered.countDown();
			awaitIgnoringInterrupts(resume);
			delivery.run();
		});
		try {
			var submission = new RequestHandlerPool.Submission();
			var worker = new AtomicReference<Thread>(new Thread() {
				@Override public void interrupt() { staleInterrupt.set(true); }
			});
			submission.expire();
			submission.interruptHandler(scheduler, worker);
			assertTrue(entered.await(3, TimeUnit.SECONDS));
			// The worker returns to its pool before the delivery helper takes the fence.
			synchronized (submission) {
				worker.set(null);
			}
			scheduler.dispatchInterrupt(() -> excessInterrupt.set(true));
		} finally {
			resume.countDown();
			scheduler.shutdown();
			assertTrue(scheduler.awaitTermination(3, TimeUnit.SECONDS));
		}
		assertFalse(staleInterrupt.get(), "A retired worker must not receive the old request's interrupt");
		assertFalse(excessInterrupt.get(), "A full interrupt pool must not queue or run cancellation inline");
	}

	private void exerciseWorkerReuse(boolean sse, boolean throwing) throws Exception {
		Fixture fixture = new Fixture(sse, throwing);
		ShutdownResult result = Soklet.run(fixture.config, () -> {
			try {
				try (Socket first = fixture.request("a")) {
					assertTrue(fixture.resource.enteredA.await(3, TimeUnit.SECONDS));
					fixture.armInterrupt.set(true);
					assertTrue(fixture.interruptClaimed.await(5, TimeUnit.SECONDS), "A's timeout must claim its worker");

					// The timeout must hand off its response even while interrupt() is
					// blocked or if the custom worker rejects interruption altogether.
					if (!throwing) {
						CountDownLatch nextDeadline = new CountDownLatch(1);
						fixture.scheduler().schedule(nextDeadline::countDown, Duration.ofMillis(10));
						assertTrue(nextDeadline.await(2, TimeUnit.SECONDS), "A's interrupt stalled unrelated deadlines");
					}
					assertEquals("HTTP/1.1 503", new String(first.getInputStream().readNBytes(12), StandardCharsets.US_ASCII));
					fixture.resource.releaseA.countDown();
					assertTrue(fixture.finishedA.await(3, TimeUnit.SECONDS), "A must finish application handling");
					try (Socket second = fixture.request("b")) {
						if (!throwing) {
							awaitRetirement(fixture);
							assertEquals(1L, fixture.resource.enteredB.getCount(), "B cannot start while A's interrupt is in flight");
							fixture.releaseInterrupt.countDown();
						}
						assertTrue(fixture.resource.enteredB.await(3, TimeUnit.SECONDS));
						fixture.resource.releaseB.countDown();
						assertTrue(fixture.finishedB.await(3, TimeUnit.SECONDS));
						assertSame(fixture.resource.workerA.get(), fixture.resource.workerB.get(), "Exercise actual pooled worker reuse");
						assertEquals(Boolean.FALSE, fixture.interruptedOnFirstReturn.get(), "Worker must return clean before the executor can reset it");
						assertFalse(fixture.resource.interruptedB.get(), "A's timeout must never interrupt B");
					}
				}
			} finally {
				fixture.release();
			}
		});
		assertTrue(result.isComplete());
	}

	private static void awaitRetirement(Fixture fixture) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (System.nanoTime() < deadline) {
			assertEquals(1L, fixture.resource.enteredB.getCount(), "The worker retired before A's interrupt was delivered");
			if (fixture.resource.workerA.get().getState() == Thread.State.BLOCKED)
				return;
			Thread.sleep(5);
		}
		fail("A's worker did not wait for its claimed interrupt before retirement");
	}

	private static final class Fixture {
		final int port = TestSupport.findFreePort();
		final Resource resource;
		final AtomicBoolean armInterrupt = new AtomicBoolean();
		final CountDownLatch interruptClaimed = new CountDownLatch(1);
		final CountDownLatch releaseInterrupt = new CountDownLatch(1);
		final CountDownLatch finishedA = new CountDownLatch(1);
		final CountDownLatch finishedB = new CountDownLatch(1);
		final boolean throwing;
		final AtomicReference<Boolean> interruptedOnFirstReturn = new AtomicReference<>();
		final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(4), runnable -> new Thread(runnable, "timeout-reuse-worker") {
			@Override public void interrupt() {
				if (armInterrupt.compareAndSet(true, false)) {
					interruptClaimed.countDown();
					if (throwing) throw new IllegalStateException("Worker rejected interruption");
					awaitIgnoringInterrupts(releaseInterrupt);
				}
				super.interrupt();
			}
		}) {
			@Override protected void afterExecute(Runnable command, Throwable failure) {
				interruptedOnFirstReturn.compareAndSet(null, Thread.currentThread().isInterrupted());
			}
		};
		final DefaultSseServer sseServer;
		final SokletConfig config;

		Fixture(boolean sse, boolean throwing) throws Exception {
			this.throwing = throwing;
			resource = sse ? new SseResource() : new HttpResource();
			SokletConfig.Builder builder;
			if (sse) {
				sseServer = (DefaultSseServer) SseServer.withPort(port).host("127.0.0.1")
						.requestHandlerExecutorServiceSupplier(() -> executor)
						.requestHandlerTimeout(Duration.ofSeconds(2)).verifyConnectionOnceEstablished(false).build();
				builder = SokletConfig.withSseServer(sseServer);
			} else {
				sseServer = null;
				builder = SokletConfig.withHttpServer(HttpServer.withPort(port).host("127.0.0.1")
						.requestHandlerExecutorServiceSupplier(() -> executor)
						.requestHandlerTimeout(Duration.ofSeconds(2)).build());
			}
			config = builder.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(resource.getClass())))
					.instanceProvider(new InstanceProvider() {
						@Override public <T> T provide(Class<T> type) {
							return type == resource.getClass() ? type.cast(resource) : InstanceProvider.defaultInstance().provide(type);
						}
					})
					.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(Duration.ofSeconds(3))
							.startupCancelationTimeout(Duration.ofSeconds(1)).gracefulShutdownTimeout(Duration.ofSeconds(1))
							.forcedShutdownTimeout(Duration.ofSeconds(1)).build())
					.lifecycleObserver(new LifecycleObserver() {
						@Override public void didReceiveLogEvent(LogEvent event) {}
						@Override public void didFinishRequestHandling(ServerType type, Request request, ResourceMethod method,
								MarshaledResponse response, Duration duration, List<Throwable> failures) {
							if (request.getRawPathAndQuery().endsWith("/a")) finishedA.countDown();
							if (request.getRawPathAndQuery().endsWith("/b")) finishedB.countDown();
						}
					}).build();
		}

		Socket request(String path) throws Exception {
			Socket socket = new Socket();
			socket.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
			socket.setSoTimeout(3_000);
			String prefix = sseServer == null ? "/http/" : "/sse/";
			socket.getOutputStream().write(("GET " + prefix + path + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
					.getBytes(StandardCharsets.US_ASCII));
			return socket;
		}

		TimeoutScheduler scheduler() {
			return sseServer == null
					? ((DefaultHttpServer) config.getHttpServer().orElseThrow()).getRequestHandlerTimeoutScheduler().orElseThrow()
					: sseServer.getRequestHandlerTimeoutScheduler().orElseThrow();
		}

		void release() {
			armInterrupt.set(false);
			resource.releaseA.countDown();
			resource.releaseB.countDown();
			releaseInterrupt.countDown();
		}
	}

	public static class Resource {
		final CountDownLatch enteredA = new CountDownLatch(1);
		final CountDownLatch releaseA = new CountDownLatch(1);
		final CountDownLatch enteredB = new CountDownLatch(1);
		final CountDownLatch releaseB = new CountDownLatch(1);
		final AtomicReference<Thread> workerA = new AtomicReference<>();
		final AtomicReference<Thread> workerB = new AtomicReference<>();
		final AtomicBoolean interruptedB = new AtomicBoolean();

		final void first() throws Exception {
			workerA.set(Thread.currentThread());
			enteredA.countDown();
			assertTrue(releaseA.await(10, TimeUnit.SECONDS));
		}

		final void second() throws Exception {
			workerB.set(Thread.currentThread());
			interruptedB.set(Thread.currentThread().isInterrupted());
			enteredB.countDown();
			try {
				assertTrue(releaseB.await(5, TimeUnit.SECONDS));
			} catch (InterruptedException interrupted) {
				interruptedB.set(true);
			}
		}
	}

	public static final class HttpResource extends Resource {
		@GET("/http/a") public String httpA() throws Exception { first(); return "A"; }
		@GET("/http/b") public String httpB() throws Exception { second(); return "B"; }
	}

	public static final class SseResource extends Resource {
		@SseEventSource("/sse/a") public SseHandshakeResult sseA() throws Exception { first(); return SseHandshakeResult.Accepted.builder().build(); }
		@SseEventSource("/sse/b") public SseHandshakeResult sseB() throws Exception { second(); return SseHandshakeResult.Accepted.builder().build(); }
	}

	private static void awaitIgnoringInterrupts(CountDownLatch latch) {
		boolean interrupted = false;
		try {
			while (true) {
				try {
					if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("Interrupt delivery was not released");
					return;
				} catch (InterruptedException ignored) {
					interrupted = true;
				}
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt();
		}
	}
}
