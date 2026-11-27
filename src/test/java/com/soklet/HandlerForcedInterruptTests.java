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
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class HandlerForcedInterruptTests {
	@Test void forcedHttpHandlerReturnsInterrupted() throws Exception { check(ServerType.HTTP, false); }
	@Test void forcedSseHandlerReturnsInterrupted() throws Exception { check(ServerType.SSE, false); }
	@Test void forcedUnparsedHttpHandlerReturnsInterrupted() throws Exception { check(ServerType.HTTP, true); }
	@Test void forcedUnparsedSseHandlerReturnsInterrupted() throws Exception { check(ServerType.SSE, true); }

	private void check(ServerType type, boolean unparsed) throws Exception {
		CountDownLatch callbackEntered = new CountDownLatch(1);
		CountDownLatch forcedInterruptDelivered = new CountDownLatch(1);
		CountDownLatch workerReturned = new CountDownLatch(1);
		CountDownLatch releaseWorker = new CountDownLatch(1);
		AtomicBoolean exitedOnInterrupt = new AtomicBoolean();
		ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, SECONDS, new ArrayBlockingQueue<>(4)) {
			@Override public List<Runnable> shutdownNow() {
				List<Runnable> removed = super.shutdownNow();
				forcedInterruptDelivered.countDown();
				// Make the worker check its interrupt before shutdownNow can return to the transport.
				try { assertTrue(workerReturned.await(5, SECONDS)); }
				catch (InterruptedException failure) { throw new AssertionError(failure); }
				return removed;
			}

			@Override protected void afterExecute(Runnable task, Throwable failure) {
				workerReturned.countDown();
				// Model a supplied worker that needs a pending interrupt to exit its wait after a task.
				try { releaseWorker.await(); }
				catch (InterruptedException expected) { exitedOnInterrupt.set(true); }
			}
		};
		LifecycleObserver observer = new LifecycleObserver() {
			@Override public void didStartRequestHandling(ServerType serverType, Request request, ResourceMethod method) {
				if (!unparsed) waitForForce();
			}
			@Override public void didRejectUnparsedRequest(UnparsedRequest request) {
				if (unparsed) waitForForce();
			}
			@Override public void didReceiveLogEvent(LogEvent event) {}

			private void waitForForce() {
				callbackEntered.countDown();
				while (true) {
					try { forcedInterruptDelivered.await(); return; }
					catch (InterruptedException consumed) { /* Application callbacks may consume the interrupt. */ }
				}
			}
		};
		int port = TestSupport.findFreePort();
		SokletConfig.Builder builder = type == ServerType.HTTP
				? SokletConfig.withHttpServer(HttpServer.withPort(port).host("127.0.0.1")
						.maximumRequestTargetLengthInBytes(8).requestHandlerExecutorServiceSupplier(() -> executor).build())
				: SokletConfig.withSseServer(SseServer.withPort(port).host("127.0.0.1")
						.maximumRequestTargetLengthInBytes(8).requestHandlerExecutorServiceSupplier(() -> executor).build());
		SokletConfig config = builder.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(type == ServerType.HTTP ? HttpResource.class : SseResource.class)))
				.lifecycleObserver(observer).lifecyclePolicy(LifecyclePolicy.builder()
						.gracefulShutdownTimeout(Duration.ofMillis(100)).forcedShutdownTimeout(Duration.ofSeconds(2)).build())
				.build();
		try (Socket client = new Socket()) {
			ShutdownResult result = Soklet.run(config, () -> {
				client.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
				String path = unparsed ? "/too-long-for-the-limit" : type == ServerType.HTTP ? "/http" : "/sse";
				client.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
						.getBytes(StandardCharsets.US_ASCII));
				assertTrue(callbackEntered.await(3, SECONDS), "Expected the application worker to be handling the request");
			});
			assertEquals(ShutdownDisposition.FORCED, result.getShutdownDisposition());
			assertTrue(result.isComplete());
			assertTrue(exitedOnInterrupt.get());
		} finally {
			forcedInterruptDelivered.countDown();
			releaseWorker.countDown();
		}
	}

	public static final class HttpResource {
		@GET("/http") public String http() { return "ok"; }
	}

	public static final class SseResource {
		@SseEventSource("/sse") public SseHandshakeResult sse() { return SseHandshakeResult.Accepted.builder().build(); }
	}
}
