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

package com.soklet.internal.mcp.protocol;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.annotation.concurrent.NotThreadSafe;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

@NotThreadSafe
@Timeout(30)
public class McpApplicationDeadlineTimerTests {
	// A maintenance tick must never be able to satisfy a deadline assertion.
	private static final Duration MAINTENANCE = Duration.ofDays(1);
	private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);
	private McpApplicationExecution execution;

	private void configure(McpApplicationClock clock, McpProtocolDeadlineCycle cycle) {
		var configuration = new McpApplicationExecutionConfiguration(2, 16, Duration.ofSeconds(30), MAINTENANCE);
		execution = new McpApplicationExecution(configuration, clock,
				McpApplicationHandlerExecutorFactory.production(), cycle);
	}

	@AfterEach
	public void stopExecution() throws InterruptedException {
		if (execution != null) {
			execution.stop();
			Assertions.assertTrue(execution.awaitTermination(Duration.ofSeconds(5)));
		}
	}

	@RepeatedTest(10)
	public void concurrentAdvancesKeepTheEarliestDeadlineAcrossNanoTimeWraparound() throws Exception {
		long start = Long.MAX_VALUE - 2_000L;
		configure(() -> start, now -> {});
		var window = new TestWindow(execution, start, 10_000L);
		Assertions.assertFalse(window.advance(10_000L));
		Assertions.assertFalse(window.advance(10_001L));
		Assertions.assertTrue(window.advance(8_000L));

		var ready = new CountDownLatch(32);
		var begin = new CountDownLatch(1);
		try (var writers = Executors.newVirtualThreadPerTaskExecutor()) {
			var results = new ArrayList<Future<?>>();
			for (int i = 0; i < 32; i++) {
				long deadline = start + 4_000L + (i * 13 + 7) % 32;
				results.add(writers.submit(() -> {
					ready.countDown();
					Assertions.assertTrue(begin.await(5, TimeUnit.SECONDS));
					execution.requestDeadlineAdded(deadline);
					return null;
				}));
			}
			Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
			begin.countDown();
			for (Future<?> result : results)
				result.get(5, TimeUnit.SECONDS);
		}
		Assertions.assertEquals(1_000L, window.remaining(start + 3_000L));
		Assertions.assertEquals(-1_000L, window.remaining(start + 5_000L));
	}

	@Test
	public void onlyFutureObservationsFromTheCurrentScanShortenTheWindow() throws Exception {
		long start = Long.MAX_VALUE - 5 * MS;
		var now = new AtomicLong(start);
		configure(now::get, ignored -> {});
		var window = new TestWindow(execution, start, MAINTENANCE.toNanos());

		execution.observeRequestDeadline(start, start - 1);
		execution.observeRequestDeadline(start, start);
		execution.observeRequestDeadline(start - 1, start + MS);
		Assertions.assertEquals(MAINTENANCE.toNanos(), window.remaining(start));

		now.addAndGet(MS);
		// Farther than Long.MAX_VALUE from the scan start, but still in the future.
		execution.requestDeadlineAdded(now.get() + Long.MAX_VALUE);
		Assertions.assertEquals(MAINTENANCE.toNanos(), window.remaining(start));
		execution.observeRequestDeadline(start, start + 25 * MS);
		Assertions.assertEquals(25 * MS, window.remaining(start));
		execution.requestDeadlineAdded(start + 18 * MS);
		execution.observeRequestDeadline(start, start + 21 * MS);
		Assertions.assertEquals(12 * MS, window.remaining(start + 6 * MS));

		// An already-due admission must wake the timer, unlike an expired observation.
		execution.requestDeadlineAdded(start - 1);
		Assertions.assertEquals(0L, window.remaining(start));
	}

	@Test
	public void injectedClockWaitsForManualAdvancement() throws Exception {
		var now = new AtomicLong();
		var scans = new LinkedBlockingQueue<Long>();
		configure(now::get, scans::add);
		execution.start();
		Assertions.assertEquals(0L, scans.poll(5, TimeUnit.SECONDS));
		Assertions.assertNull(timerWindowField().get(execution));
		execution.requestDeadlineAdded(100L);
		Assertions.assertNull(scans.poll(100, TimeUnit.MILLISECONDS));
		now.set(100L);
		execution.runTimerCycle();
		Assertions.assertEquals(100L, scans.remove());
		Assertions.assertTrue(scans.isEmpty());
	}

	@Test
	public void observedDeadlineSchedulesNextScanWithoutAnotherAdmission() throws Exception {
		var deadline = new AtomicReference<Long>();
		var due = new CountDownLatch(1);
		configure(McpApplicationClock.SYSTEM, now -> {
			deadline.compareAndSet(null, now + 25 * MS);
			execution.observeRequestDeadline(now, deadline.get());
			if (now - deadline.get() >= 0)
				due.countDown();
		});
		execution.start();
		Assertions.assertTrue(due.await(5, TimeUnit.SECONDS));
	}

	@Test
	public void parkedTimerWakesOnlyForAnEarlierDeadline() throws Exception {
		assertAdmissionWakesTimer(false);
	}

	@Test
	public void admissionDuringScanIsNotLostWhenTimerParks() throws Exception {
		assertAdmissionWakesTimer(true);
	}

	private void assertAdmissionWakesTimer(boolean duringScan) throws Exception {
		var timer = new AtomicReference<Thread>();
		var firstScan = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var rescanned = new CountDownLatch(1);
		var deadline = new AtomicReference<Long>();
		var due = new CountDownLatch(1);
		// If the first scan runs past the deadline, its unpark permit may
		// still be available for one extra pass. It must not cause a loop.
		var repeated = new CountDownLatch(2);
		var failure = new AtomicReference<Throwable>();
		configure(McpApplicationClock.SYSTEM, now -> {
			if (timer.compareAndSet(null, Thread.currentThread())) {
				firstScan.countDown();
				try {
					if (duringScan && !release.await(5, TimeUnit.SECONDS))
						failure.set(new AssertionError("First scan was never released"));
				} catch (InterruptedException e) {
					failure.set(e);
				}
				// The new request was inserted after this scan passed its position.
				return;
			}
			rescanned.countDown();
			Long target = deadline.get();
			if (target == null)
				return;
			execution.observeRequestDeadline(now, target);
			if (now - target >= 0) {
				if (due.getCount() == 0)
					repeated.countDown();
				due.countDown();
			}
		});
		execution.start();
		try {
			Assertions.assertTrue(firstScan.await(5, TimeUnit.SECONDS));
			if (!duringScan) {
				awaitParked(timer.get());
				long later = System.nanoTime() + 2 * MAINTENANCE.toNanos();
				for (int i = 0; i < 100; i++)
					execution.requestDeadlineAdded(later + i);
				Assertions.assertFalse(rescanned.await(100, TimeUnit.MILLISECONDS),
						"Admissions beyond the maintenance interval woke the timer");
			}
			deadline.set(System.nanoTime() + 25 * MS);
			execution.requestDeadlineAdded(deadline.get());
		} finally {
			release.countDown();
		}
		Assertions.assertTrue(due.await(5, TimeUnit.SECONDS), "Missed the newly admitted deadline");
		Assertions.assertNull(failure.get());
		Assertions.assertTrue(System.nanoTime() - deadline.get() >= 0);
		Assertions.assertFalse(repeated.await(100, TimeUnit.MILLISECONDS),
				"An expired observation triggered repeated scans");
	}

	private static void awaitParked(Thread thread) {
		long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() - limit < 0)
			LockSupport.parkNanos(MS);
		Assertions.assertEquals(Thread.State.TIMED_WAITING, thread.getState());
	}

	private static Field timerWindowField() throws ReflectiveOperationException {
		Field field = McpApplicationExecution.class.getDeclaredField("timerWindow");
		field.setAccessible(true);
		return field;
	}

	// Install a window only on an unstarted execution so wraparound can be tested
	// independently of the machine's actual nanoTime and timer thread.
	private static final class TestWindow {
		private final Object window;
		private final Method advance;
		private final Method remaining;

		private TestWindow(McpApplicationExecution execution, long start, long interval)
				throws ReflectiveOperationException {
			Field field = timerWindowField();
			Class<?> type = field.getType();
			var constructor = type.getDeclaredConstructor(long.class, long.class);
			constructor.setAccessible(true);
			window = constructor.newInstance(start, interval);
			advance = type.getDeclaredMethod("advance", long.class);
			remaining = type.getDeclaredMethod("remaining", long.class);
			advance.setAccessible(true);
			remaining.setAccessible(true);
			field.set(execution, window);
		}

		private boolean advance(long offset) throws ReflectiveOperationException {
			return (boolean) advance.invoke(window, offset);
		}

		private long remaining(long now) throws ReflectiveOperationException {
			return (long) remaining.invoke(window, now);
		}
	}
}
