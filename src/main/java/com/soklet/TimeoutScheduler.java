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

import com.soklet.internal.HelperThreads;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;

/**
 * Small hashed-wheel timeout scheduler for request handling deadlines.
 * <p>
 * Scheduling and cancelation are O(1), and assigned canceled tasks are removed from their bucket immediately.
 */
@ThreadSafe
final class TimeoutScheduler {
	private static final @NonNull Duration DEFAULT_TICK_DURATION = Duration.ofMillis(10);
	private static final int DEFAULT_TICKS_PER_WHEEL = 1024;
	private final long tickNanos;
	private final long startedAtNanos;
	private final @NonNull Bucket @NonNull [] buckets;
	private final @NonNull ConcurrentLinkedQueue<@NonNull ScheduledTask> pendingTasks;
	private final @NonNull AtomicBoolean shutdown;
	private final @NonNull Thread workerThread;
	private final @NonNull ThreadPoolExecutor interruptExecutor;
	private final @NonNull Consumer<@NonNull Runnable> callbackExecution;
	private volatile long currentTick;
	@Nullable
	private volatile Throwable terminalFailure;

	TimeoutScheduler(@NonNull ThreadFactory threadFactory) {
		this(threadFactory, DEFAULT_TICK_DURATION, DEFAULT_TICKS_PER_WHEEL);
	}

	TimeoutScheduler(@NonNull ThreadFactory threadFactory,
									 @NonNull Duration tickDuration,
									 int ticksPerWheel) {
		this(threadFactory, tickDuration, ticksPerWheel, 1, Runnable::run);
	}

	TimeoutScheduler(@NonNull ThreadFactory threadFactory, int handlerConcurrency,
			@NonNull Consumer<@NonNull Runnable> callbackExecution) {
		this(threadFactory, DEFAULT_TICK_DURATION, DEFAULT_TICKS_PER_WHEEL, handlerConcurrency, callbackExecution);
	}

	private TimeoutScheduler(@NonNull ThreadFactory threadFactory, @NonNull Duration tickDuration,
			int ticksPerWheel, int handlerConcurrency, @NonNull Consumer<@NonNull Runnable> callbackExecution) {
		requireNonNull(threadFactory);
		requireNonNull(tickDuration);

		if (tickDuration.isZero() || tickDuration.isNegative())
			throw new IllegalArgumentException("Tick duration must be > 0.");

		if (ticksPerWheel < 2)
			throw new IllegalArgumentException("Ticks per wheel must be >= 2.");

		this.tickNanos = tickDuration.toNanos();
		this.buckets = new Bucket[ticksPerWheel];

		for (int i = 0; i < this.buckets.length; i++)
			this.buckets[i] = new Bucket();

		this.pendingTasks = new ConcurrentLinkedQueue<>();
		this.shutdown = new AtomicBoolean(false);
		this.startedAtNanos = System.nanoTime();
		this.workerThread = threadFactory.newThread(this::run);
		this.callbackExecution = requireNonNull(callbackExecution);
		// Interrupt can run application code (including channel close hooks). Never
		// run it on the timer or queue stale interruptions behind a blocked one.
		// Platform helpers also avoid pinning virtual-thread carriers on JDK 21.
		this.interruptExecutor = new ThreadPoolExecutor(0, handlerConcurrency, 5L, TimeUnit.SECONDS,
				new SynchronousQueue<>(), task -> {
					Thread helper = HelperThreads.platform(task, this.workerThread.getName() + "-interrupt");
					helper.setDaemon(true);
					return helper;
				}, new ThreadPoolExecutor.DiscardPolicy());
		this.workerThread.start();
	}

	/** Best effort only. The elected response must proceed even when delivery cannot start. */
	void dispatchInterrupt(@NonNull Runnable interrupt) {
		try {
			this.interruptExecutor.execute(() -> {
				try {
					this.callbackExecution.accept(interrupt);
				} catch (Throwable ignored) {
					// The target can reject interruption. Its own task still owns retirement.
				}
			});
		} catch (Throwable ignored) {
			// Thread creation failure must not block the elected response.
		}
	}

	@NonNull
	ScheduledTask schedule(@NonNull Runnable task,
												 @NonNull Duration delay) {
		requireNonNull(task);
		requireNonNull(delay);

		if (delay.isNegative() || delay.isZero())
			throw new IllegalArgumentException("Delay must be > 0.");

		ensureRunning();

		// Round the entire deadline up. Rounding only the delay loses the
		// fraction of the current tick that elapsed before scheduling.
		long elapsed = Math.max(0L, System.nanoTime() - this.startedAtNanos);
		long deadlineTick = Math.max(saturatedAdd(this.currentTick, 1L),
				deadlineTick(elapsed, saturatedNanos(delay), this.tickNanos));
		ScheduledTask scheduledTask = new ScheduledTask(task, deadlineTick);
		this.pendingTasks.add(scheduledTask);
		try {
			ensureRunning();
		} catch (RejectedExecutionException unavailable) {
			scheduledTask.cancel();
			this.pendingTasks.remove(scheduledTask);
			throw unavailable;
		}
		// No wakeup: the worker parks for at most one tick, and a deadline is never earlier than the next tick.
		// Unparking here made the worker wake and re-park once per scheduled timeout, i.e. once per request.
		return scheduledTask;
	}

	private void ensureRunning() {
		if (this.shutdown.get())
			throw new RejectedExecutionException("Timeout scheduler is shut down.");
		Throwable failure = this.terminalFailure;
		if (failure != null || !this.workerThread.isAlive())
			throw new RejectedExecutionException("Timeout scheduler worker is unavailable.", failure);
	}

	boolean isShutdown() {
		return this.shutdown.get();
	}

	boolean isTerminated() {
		return !this.workerThread.isAlive() && this.interruptExecutor.isTerminated();
	}

	void shutdown() {
		if (this.shutdown.compareAndSet(false, true))
			LockSupport.unpark(this.workerThread);
	}

	void shutdownNow() {
		shutdown();
		this.pendingTasks.clear();

		for (Bucket bucket : this.buckets)
			bucket.clear();

		this.workerThread.interrupt();
	}

	boolean awaitTermination(long timeout,
										 @NonNull TimeUnit unit) throws InterruptedException {
		requireNonNull(unit);

		long timeoutNanos = unit.toNanos(timeout);
		long deadlineNanos = LifecycleDeadlines.after(System.nanoTime(),
				Duration.ofNanos(Math.max(0L, timeoutNanos)));
		return awaitTerminationUntil(deadlineNanos);
	}

	boolean awaitTerminationUntil(long absoluteDeadlineNanos)
			throws InterruptedException {
		long timeoutNanos = LifecycleDeadlines.remainingNanos(
				absoluteDeadlineNanos, System.nanoTime());

		if (timeoutNanos <= 0L)
			return isTerminated();

		long remainingNanos = timeoutNanos;

		while (this.workerThread.isAlive() && remainingNanos > 0L) {
			long millis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
			int nanos = (int) (remainingNanos - TimeUnit.MILLISECONDS.toNanos(millis));
			this.workerThread.join(millis, nanos);
			remainingNanos = LifecycleDeadlines.remainingNanos(
					absoluteDeadlineNanos, System.nanoTime());
		}

		return !this.workerThread.isAlive() && (this.interruptExecutor.isTerminated()
				|| this.interruptExecutor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS));
	}

	private void run() {
		try {
			runTicks();
		} catch (RuntimeException | Error failure) {
			// Keep explicit shutdown separate from worker failure: callers must
			// reject new deadlines instead of silently skipping timeout scheduling.
			this.terminalFailure = failure;
			throw failure;
		} finally {
			this.interruptExecutor.shutdown();
		}
	}

	private void runTicks() {
		long nextTickAt = this.startedAtNanos + this.tickNanos;

		while (!this.shutdown.get()) {
			long sleepNanos = nextTickAt - System.nanoTime();

			if (sleepNanos > 0L)
				LockSupport.parkNanos(this, sleepNanos);

			if (this.shutdown.get())
				break;

			long now = System.nanoTime();

			while (!this.shutdown.get() && nextTickAt - now <= 0L) {
				long tick = this.currentTick + 1L;
				this.currentTick = tick;
				processTick(tick);
				nextTickAt += this.tickNanos;
				now = System.nanoTime();
			}
		}
	}

	private void processTick(long tick) {
		while (!this.shutdown.get()) {
			try {
				transferPendingTasks();
				expireBucket(tick);
				return;
			} catch (OutOfMemoryError temporaryAllocationFailure) {
				// Housekeeping detaches no task before retaining its next owner.
				// Retry this exact tick after transient allocation pressure, without
				// swallowing unrelated VM failures or spinning while memory is scarce.
				LockSupport.parkNanos(this, this.tickNanos);
			}
		}
	}

	private void transferPendingTasks() {
		ScheduledTask scheduledTask;

		while (!this.shutdown.get() && (scheduledTask = this.pendingTasks.peek()) != null) {
			if (!scheduledTask.isCanceled())
				// Leave the queue reference intact if bucket lock acquisition fails.
				// Overdue publication still belongs to this tick, not a later rotation.
				bucketFor(Math.max(scheduledTask.deadlineTick, this.currentTick))
						.add(scheduledTask, this.shutdown);
			// shutdownNow may concurrently clear the queue; never poll a different
			// task after that clear or after a scheduling thread publishes again.
			this.pendingTasks.remove(scheduledTask);
		}
	}

	private void expireBucket(long tick) {
		ScheduledTask expiredTask = bucketFor(tick).expire(tick);
		while (expiredTask != null) {
			ScheduledTask next = expiredTask.next;
			expiredTask.next = null;
			// Selection owns the callback even if cancellation races with execution.
			Runnable task = expiredTask.task;
			if (task != null)
				runTask(task);
			expiredTask = next;
		}
	}

	private void runTask(@NonNull Runnable task) {
		try {
			task.run();
		} catch (Throwable ignored) {
			// Timeout callbacks are best-effort cancelation hooks; keep the scheduler alive for later deadlines.
		}
	}

	@NonNull
	private Bucket bucketFor(long tick) {
		return this.buckets[Math.floorMod(tick, this.buckets.length)];
	}

	static long deadlineTick(long elapsed, long delay, long tick) {
		// Add whole ticks separately, so elapsed + delay need not fit in a long.
		long whole = saturatedAdd(elapsed / tick, delay / tick);
		long phase = elapsed % tick;
		long remainder = delay % tick;
		if (phase == 0 && remainder == 0)
			return whole;
		return saturatedAdd(whole, remainder > tick - phase ? 2 : 1);
	}

	private static long saturatedNanos(@NonNull Duration duration) {
		requireNonNull(duration);

		try {
			return duration.toNanos();
		} catch (ArithmeticException e) {
			return Long.MAX_VALUE;
		}
	}

	private static long saturatedAdd(long left,
																	 long right) {
		if (Long.MAX_VALUE - left < right)
			return Long.MAX_VALUE;

		return left + right;
	}

	static final class ScheduledTask {
		@Nullable
		private volatile Runnable task;
		private final long deadlineTick;
		@Nullable
		private volatile Bucket bucket;
		@Nullable
		private ScheduledTask previous;
		@Nullable
		private ScheduledTask next;

		private ScheduledTask(@NonNull Runnable task,
													long deadlineTick) {
			requireNonNull(task);
			this.task = task;
			this.deadlineTick = deadlineTick;
		}

		void cancel() {
			// A canceled task may still be pending until the next tick. Release
			// its captured request now. Bucket removal rechecks membership under lock.
			this.task = null;
			Bucket bucket = this.bucket;

			if (bucket != null)
				bucket.remove(this);
		}

		private boolean isCanceled() {
			return this.task == null;
		}
	}

	private static final class Bucket {
		@NonNull
		private final ReentrantLock lock;
		@Nullable
		private ScheduledTask head;

		private Bucket() {
			this.lock = new ReentrantLock();
		}

		private void add(@NonNull ScheduledTask scheduledTask,
				@NonNull AtomicBoolean shutdown) {
			requireNonNull(scheduledTask);
			this.lock.lock();
			try {
				if (shutdown.get() || scheduledTask.isCanceled())
					return;

				scheduledTask.bucket = this;
				scheduledTask.previous = null;
				scheduledTask.next = this.head;

				if (this.head != null)
					this.head.previous = scheduledTask;

				this.head = scheduledTask;
			} finally {
				this.lock.unlock();
			}
		}

		@Nullable
		private ScheduledTask expire(long tick) {
			ScheduledTask expiredHead = null;
			ScheduledTask expiredTail = null;
			this.lock.lock();
			try {
				ScheduledTask scheduledTask = this.head;

				while (scheduledTask != null) {
					ScheduledTask next = scheduledTask.next;

					if (scheduledTask.isCanceled()) {
						unlink(scheduledTask);
					} else if (scheduledTask.deadlineTick <= tick) {
						unlink(scheduledTask);
						// Detached tasks reuse their private next link. Cancellation
						// sees bucket=null, so it cannot modify this worker-owned chain.
						if (expiredTail == null)
							expiredHead = scheduledTask;
						else
							expiredTail.next = scheduledTask;
						expiredTail = scheduledTask;
					}

					scheduledTask = next;
				}
			} finally {
				this.lock.unlock();
			}

			return expiredHead;
		}

		private void remove(@NonNull ScheduledTask scheduledTask) {
			requireNonNull(scheduledTask);
			this.lock.lock();
			try {
				if (scheduledTask.bucket == this)
					unlink(scheduledTask);
			} finally {
				this.lock.unlock();
			}
		}

		private void clear() {
			this.lock.lock();
			try {
				ScheduledTask scheduledTask = this.head;

				while (scheduledTask != null) {
					ScheduledTask next = scheduledTask.next;
					scheduledTask.bucket = null;
					scheduledTask.previous = null;
					scheduledTask.next = null;
					scheduledTask = next;
				}

				this.head = null;
			} finally {
				this.lock.unlock();
			}
		}

		private void unlink(@NonNull ScheduledTask scheduledTask) {
			requireNonNull(scheduledTask);

			if (scheduledTask.previous != null) {
				scheduledTask.previous.next = scheduledTask.next;
			} else {
				this.head = scheduledTask.next;
			}

			if (scheduledTask.next != null)
				scheduledTask.next.previous = scheduledTask.previous;

			scheduledTask.bucket = null;
			scheduledTask.previous = null;
			scheduledTask.next = null;
		}
	}
}
