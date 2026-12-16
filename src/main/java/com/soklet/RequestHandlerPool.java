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

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.Serial;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Built-in bounded HTTP and SSE handler pool. Custom executors retain control of their queues. */
@ThreadSafe
final class RequestHandlerPool extends ThreadPoolExecutor {
	private static final int IMMEDIATE_REMOVAL_LIMIT = 64;
	private final @NonNull HandlerQueue queue;

	RequestHandlerPool(int concurrency, int capacity, @NonNull ThreadFactory factory) {
		this(concurrency, new HandlerQueue(capacity), factory);
	}

	private RequestHandlerPool(int concurrency, @NonNull HandlerQueue queue, @NonNull ThreadFactory factory) {
		super(concurrency, concurrency, 0L, TimeUnit.MILLISECONDS, queue, factory);
		this.queue = queue;
	}

	// Canceling releases the request immediately. Under heavy overload, compact the
	// queue once on demand instead of scanning a large queue on every timer callback.
	private static final class HandlerQueue extends ArrayBlockingQueue<Runnable> {
		@Serial
		private static final long serialVersionUID = 1L;
		private final @NonNull AtomicBoolean canceled = new AtomicBoolean();

		private HandlerQueue(int capacity) {
			super(capacity);
		}

		@Override
		public boolean offer(@NonNull Runnable task) {
			if (super.offer(task)) return true;
			synchronized (this) {
				if (canceled.getAndSet(false))
					removeIf(entry -> entry instanceof Future<?> future && future.isCancelled());
				return super.offer(task);
			}
		}
	}

	/** One deadline and one submission. Worker retirement and interrupt delivery share this monitor. */
	@ThreadSafe
	static final class Submission {
		private boolean expired;
		private boolean started;
		private @Nullable RequestHandlerPool pool;
		private @Nullable FutureTask<@Nullable Void> queued;

		// False means expiry beat publication. The submitting thread still owns cleanup.
		boolean submit(@NonNull ExecutorService executor, @NonNull Runnable handler) {
			if (!(executor instanceof RequestHandlerPool builtIn)) {
				executor.submit(handler);
				return true;
			}

			FutureTask<@Nullable Void> future = new FutureTask<>(() -> {
				synchronized (this) {
					if (expired) return;
					started = true;
					queued = null;
					pool = null;
				}
				handler.run();
			}, null);
			builtIn.execute(future);
			synchronized (this) {
				if (started) return true;
				if (!expired) {
					pool = builtIn;
					queued = future;
					return true;
				}
			}
			builtIn.discard(future);
			return false;
		}

		// Called after expire() has synchronized with worker publication. Recheck
		// under the retirement fence on the helper itself. A pooled worker may
		// have finished this request before the helper ran.
		void interruptHandler(@NonNull TimeoutScheduler scheduler, @NonNull AtomicReference<@Nullable Thread> worker) {
			if (worker.get() == null) return;
			scheduler.dispatchInterrupt(() -> {
				synchronized (this) {
					Thread target = worker.getAndSet(null);
					if (target != null)
						target.interrupt();
				}
			});
		}

		// True transfers cleanup for a published, unstarted handler to the timeout.
		boolean expire() {
			FutureTask<@Nullable Void> pending;
			RequestHandlerPool owner;
			synchronized (this) {
				expired = true;
				if (queued == null || pool == null) return false;
				pending = queued;
				owner = pool;
				queued = null;
				pool = null;
			}
			owner.discard(pending);
			return true;
		}
	}

	private void discard(@NonNull FutureTask<@Nullable Void> pending) {
		pending.cancel(false);
		if (queue.size() <= IMMEDIATE_REMOVAL_LIMIT) remove(pending);
		else queue.canceled.set(true);
	}
}
