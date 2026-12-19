/*
 * Copyright 2022-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet.internal.mcp.protocol;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class McpProtocolWorkQueueTests {
	@Test
	void sameOfferSucceedsWhenAWorkerTakesTheHeadBetweenAttempts() {
		var hints = new AtomicInteger();
		Runnable first = () -> {}, second = () -> {};
		var queue = new McpProtocolWorkQueue(1, full -> {
			assertEquals(1, hints.incrementAndGet());
			assertSame(first, full.poll());
		});
		assertTrue(queue.offer(first));
		assertEquals(0, hints.get());
		assertTrue(queue.offer(second));
		assertEquals(1, hints.get());
		assertSame(second, queue.poll());
		assertTrue(queue.isEmpty());
	}

	@Test
	void aStillFullQueueGivesOneHintAndRejects() {
		var hints = new AtomicInteger();
		var queue = new McpProtocolWorkQueue(1, full -> assertEquals(1, hints.incrementAndGet()));
		Runnable first = () -> {};
		assertTrue(queue.offer(first));
		assertFalse(queue.offer(() -> {}));
		assertEquals(1, hints.get());
		assertSame(first, queue.poll());
		assertTrue(queue.isEmpty());
	}

	@Test
	void recheckingAFullQueueCannotDisplaceWaitingWorkOrDuplicateSubmissions() throws Exception {
		var queue = new McpProtocolWorkQueue(2);
		Runnable first = () -> {}, second = () -> {}, third = () -> {};
		assertTrue(queue.offer(first));
		queue.put(second);
		for (int i = 0; i < 16; i++)
			assertFalse(queue.offer(third));
		assertFalse(queue.offer(third, 0, TimeUnit.NANOSECONDS));
		assertEquals(0, queue.remainingCapacity());
		assertTrue(queue.remove(second));
		assertFalse(queue.remove(second));
		assertTrue(queue.offer(third));
		assertFalse(queue.offer(second));
		assertSame(first, queue.peek());
		assertSame(first, queue.take());
		assertSame(third, queue.poll(1, TimeUnit.SECONDS));
		assertNull(queue.poll());
		assertEquals(2, queue.remainingCapacity());
	}

	@Test
	void cancellationAndShutdownDrainOnlyQueuedWorkInOrder() throws Exception {
		var queue = new McpProtocolWorkQueue(3);
		var started = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue)) {
			try {
				pool.execute(() -> {
					started.countDown();
					try { release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
				});
				assertTrue(started.await(3, TimeUnit.SECONDS));
				var one = pool.submit(() -> {});
				var canceled = pool.submit(() -> {});
				var two = pool.submit(() -> {});
				assertTrue(canceled.cancel(false));
				assertTrue(pool.remove((Runnable) canceled));
				var three = pool.submit(() -> {});
				var drained = new ArrayList<Runnable>();
				assertThrows(IllegalArgumentException.class, () -> queue.drainTo(queue));
				assertEquals(1, queue.drainTo(drained, 1));
				assertEquals(List.of(one), drained);
				assertEquals(List.of(two, three), pool.shutdownNow());
				assertEquals(3, queue.remainingCapacity());
				assertTrue(queue.isEmpty());
			} finally {
				release.countDown();
			}
		}
	}
}
