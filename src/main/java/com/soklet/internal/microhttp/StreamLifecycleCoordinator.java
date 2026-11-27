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

package com.soklet.internal.microhttp;

import com.soklet.StreamTerminationReason;
import com.soklet.internal.HelperThreads;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static com.soklet.internal.ObjectIdentity.sameInstance;
import static java.util.Objects.requireNonNull;

/**
 * Server-owned admission, cancelation dispatch, and physical-work accounting for
 * HTTP streaming and SSE connections. This is an internal lifecycle owner, not an application API.
 * <p>
 * A reservation is acquired before response commitment. Its publication gate
 * stays open until {@link Reservation#complete()}, and it remains counted until
 * accepted producer work and every published terminal task have physically exited.
 * Expiring a cleanup deadline never retires physical work. Cancelation hooks are
 * framework-only: hooks must publish transport state without invoking application
 * code or waiting for user work. Arbitrary callbacks and diagnostics use separate,
 * bounded executors; they never run on the signal or supervision thread.
 */
@ThreadSafe
public final class StreamLifecycleCoordinator {

	private static final @NonNull AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
	private static final int MAX_DIAGNOSTIC_GRAPH_STEPS = 64;
	private final @NonNull Object lock = new Object();
	private final int capacity;
	private final long cleanupGraceNanos;
	private final @NonNull Consumer<@NonNull Throwable> diagnostics;
	private final @NonNull Consumer<@NonNull Runnable> callbackExecution;
	private final @NonNull LongSupplier nanoClock;
	private final @NonNull Set<@NonNull Reservation> reservations = new LinkedHashSet<>();
	private final @NonNull ThreadPoolExecutor callbackExecutor;
	private final @NonNull ThreadPoolExecutor terminationExecutor;
	private final int rejectionObserverCapacity;
	private int rejectionObservers;
	private int queuedRejectionObservers;
	private final @NonNull ThreadPoolExecutor diagnosticExecutor;
	private final @NonNull ThreadPoolExecutor interruptExecutor;
	private final @NonNull ScheduledThreadPoolExecutor supervisor;
	private boolean accepting = true;
	private boolean forced;
	private boolean establishmentInterruptionRequested;
	private boolean infrastructureStopping;
	private long nextId;

	public StreamLifecycleCoordinator(int capacity,
																		int callbackConcurrency,
																		@NonNull Duration cleanupGrace,
																			@NonNull Consumer<@NonNull Throwable> diagnostics) {
		this(capacity, callbackConcurrency, cleanupGrace, diagnostics, System::nanoTime);
	}

	StreamLifecycleCoordinator(int capacity, int callbackConcurrency, @NonNull Duration cleanupGrace,
														 @NonNull Consumer<@NonNull Throwable> diagnostics, @NonNull LongSupplier nanoClock) {
		this(capacity, callbackConcurrency, cleanupGrace, diagnostics, nanoClock, Runnable::run);
	}

	/** Carries the owning lifecycle's self-wait guard across all managed application work. */
	public static @NonNull StreamLifecycleCoordinator withCallbackExecution(int capacity, int callbackConcurrency, @NonNull Duration cleanupGrace,
			@NonNull Consumer<@NonNull Throwable> diagnostics, @NonNull Consumer<@NonNull Runnable> callbackExecution) {
		return new StreamLifecycleCoordinator(capacity, callbackConcurrency, cleanupGrace, diagnostics, System::nanoTime, callbackExecution);
	}

	private StreamLifecycleCoordinator(int capacity, int callbackConcurrency, @NonNull Duration cleanupGrace,
			@NonNull Consumer<@NonNull Throwable> diagnostics, @NonNull LongSupplier nanoClock, @NonNull Consumer<@NonNull Runnable> callbackExecution) {
		if (capacity <= 0 || capacity > Integer.MAX_VALUE / 2)
			throw new IllegalArgumentException("Stream lifecycle capacity must be positive and fit twice in an int");
		if (callbackConcurrency <= 0 || callbackConcurrency > capacity)
			throw new IllegalArgumentException("Callback concurrency must be positive and no greater than capacity");
		requireNonNull(cleanupGrace);
		if (cleanupGrace.isNegative() || cleanupGrace.isZero())
			throw new IllegalArgumentException("Cleanup grace must be positive");
		try {
			this.cleanupGraceNanos = cleanupGrace.toNanos();
		} catch (ArithmeticException overflow) {
			throw new IllegalArgumentException("Cleanup grace must be representable in nanoseconds", overflow);
		}
		this.capacity = capacity;
		this.diagnostics = requireNonNull(diagnostics);
		this.callbackExecution = requireNonNull(callbackExecution);
		this.nanoClock = requireNonNull(nanoClock);
		this.rejectionObserverCapacity = Math.min(capacity, Integer.MAX_VALUE - capacity * 2);
		this.callbackExecutor = new ThreadPoolExecutor(callbackConcurrency, callbackConcurrency,
				0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(capacity + this.rejectionObserverCapacity),
				threadFactory("stream-callback"), new ThreadPoolExecutor.AbortPolicy());
		// Each reservation prepays one termination notification and one diagnostic.
		// Independent workers prevent blocked application observations from queuing
		// another reservation's work behind them. Admission remains the work bound.
		this.terminationExecutor = new ObservationExecutor(capacity, "stream-termination");
		this.diagnosticExecutor = new ObservationExecutor(capacity, "stream-diagnostic");
		// A reservation retains interrupt delivery for its producer or simulated establishment callback.
		// Idle streams do not allocate an interrupt-delivery worker.
		this.interruptExecutor = new ObservationExecutor(capacity, "stream-interrupt");
		this.supervisor = new ScheduledThreadPoolExecutor(1, threadFactory("stream-supervisor"));
		this.supervisor.setRemoveOnCancelPolicy(true);
		this.supervisor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
	}

	/** Returns null when stopped or full; no producer work has been accepted yet. */
	@Nullable
	public Reservation tryReserve() {
		synchronized (this.lock) {
			if (!this.accepting || this.reservations.size() >= this.capacity)
				return null;
			Reservation reservation = new Reservation(++this.nextId);
			this.reservations.add(reservation);
			return reservation;
		}
	}

	/**
	 * Offers an unadmitted stream's observational rejection to the bounded
	 * callback executor. Its separate allowance cannot consume admitted streams'
	 * prepaid cancelation jobs. Admitted termination has its own executor.
	 * Returns false when that allowance is exhausted
	 * or infrastructure has stopped; finite request observation still completes.
	 */
	public boolean dispatchRejectionObserver(@NonNull Runnable observer) {
		requireNonNull(observer);
		synchronized (this.lock) {
			if (this.infrastructureStopping || this.rejectionObservers >= this.rejectionObserverCapacity)
				return false;
			this.rejectionObservers++;
			this.queuedRejectionObservers++;
		}
		try {
			this.callbackExecutor.execute(() -> {
				synchronized (this.lock) { this.queuedRejectionObservers--; }
				try { this.callbackExecution.accept(observer); }
				finally { finishRejectionObserver(false); }
			});
			return true;
		} catch (RejectedExecutionException ignored) {
			finishRejectionObserver(true);
			return false;
		}
	}

	private void finishRejectionObserver(boolean queued) {
		synchronized (this.lock) {
			if (queued) this.queuedRejectionObservers--;
			this.rejectionObservers--;
			stopInfrastructureIfDrained();
			this.lock.notifyAll();
		}
	}

	/** Stops admission while allowing already admitted production and callbacks to drain. */
	public void stopAdmission() {
		synchronized (this.lock) {
			this.accepting = false;
			stopInfrastructureIfDrained();
			this.lock.notifyAll();
		}
	}

	/**
	 * Seals admission and publishes an advisory graceful-completion request to live producers.
	 * This does not elect cancelation, invoke application code or begin cleanup supervision.
	 * A force election that won first prevents a late graceful request.
	 */
	public void requestGracefulShutdown() {
		synchronized (this.lock) {
			this.accepting = false;
			if (!this.forced) {
				for (Reservation reservation : this.reservations) {
					if (!reservation.retired && !reservation.publicationComplete
							&& !reservation.productionComplete && reservation.reason == null
							&& reservation.producerState != ProducerState.EXITED
							&& reservation.producerState != ProducerState.RETIRED)
						reservation.gracefulShutdownRequested = true;
				}
			}
			stopInfrastructureIfDrained();
			this.lock.notifyAll();
		}
	}

	/** Stops admission and signals all admitted lifetimes without waiting for cleanup. */
	public void force() {
		List<Reservation> retained;
		synchronized (this.lock) {
			this.accepting = false;
			this.forced = true;
			retained = new ArrayList<>(this.reservations);
			stopInfrastructureIfDrained();
		}
		for (Reservation reservation : retained)
			reservation.cancel(StreamTerminationReason.SERVER_STOPPING, null);
	}

	/**
	 * Publishes forced shutdown for establishment callbacks. Live executors interrupt running workers.
	 * Simulated callbacks register their caller here for interrupt delivery, even on canceled streams.
	 */
	public void interruptEstablishmentCallbacks() {
		List<InterruptDeliveryTask> deliveries = new ArrayList<>();
		synchronized (this.lock) {
			if (this.establishmentInterruptionRequested)
				return;
			this.establishmentInterruptionRequested = true;
			for (Reservation reservation : this.reservations) {
				if (reservation.establishmentCallback != null)
					deliveries.add(reservation.retainInterruptDelivery(reservation.establishmentCallback));
			}
		}
		for (InterruptDeliveryTask delivery : deliveries)
			submitInterruptDelivery(delivery);
	}

	/**
	 * Records removal proof from an executor's shutdownNow return value. Only this
	 * coordinator's exact execution envelopes are recognized. A canceled Future is
	 * deliberately not treated as proof that a queued wrapper has left an executor.
	 */
	public void retireQueuedTasks(@NonNull List<? extends @NonNull Runnable> removedTasks) {
		requireNonNull(removedTasks);
		for (Runnable removed : removedTasks) {
			if (removed instanceof StreamLifecycleCoordinator.ProducerTask task
					&& task.coordinator() == this) {
				synchronized (this.lock) {
					Reservation reservation = task.reservation;
					if (reservation.producerTask == task
							&& (reservation.producerState == ProducerState.QUEUED
							|| reservation.producerState == ProducerState.SUBMITTING)) {
						reservation.producerState = ProducerState.RETIRED;
						reservation.retireIfFinished();
					}
				}
			}
		}
	}

	/**
	 * Waits only until the caller's absolute System.nanoTime deadline. False means
	 * retained physical work or owned executor termination is still outstanding.
	 * It neither cancels work nor releases reservations on timeout.
	 */
	public boolean awaitTermination(long absoluteNanoDeadline) throws InterruptedException {
		synchronized (this.lock) {
			while (this.accepting || !this.reservations.isEmpty() || this.rejectionObservers != 0) {
				long remaining = absoluteNanoDeadline - System.nanoTime();
				if (remaining <= 0L)
					return false;
				TimeUnit.NANOSECONDS.timedWait(this.lock, remaining);
			}
		}
		return awaitExecutor(this.callbackExecutor, absoluteNanoDeadline)
				&& awaitExecutor(this.terminationExecutor, absoluteNanoDeadline)
				&& awaitExecutor(this.diagnosticExecutor, absoluteNanoDeadline)
				&& awaitExecutor(this.interruptExecutor, absoluteNanoDeadline)
				&& awaitExecutor(this.supervisor, absoluteNanoDeadline);
	}

	public boolean isTerminated() {
		synchronized (this.lock) {
			return !this.accepting && this.reservations.isEmpty() && this.rejectionObservers == 0
					&& this.callbackExecutor.isTerminated()
					&& this.terminationExecutor.isTerminated()
					&& this.diagnosticExecutor.isTerminated()
					&& this.interruptExecutor.isTerminated()
					&& this.supervisor.isTerminated();
		}
	}

	/** Bounded evidence: counts only, without retaining request/application payloads. */
	@NonNull
	public Snapshot snapshot() {
		synchronized (this.lock) {
			int queued = 0;
			int running = 0;
			int callbacks = this.rejectionObservers;
			int queuedCallbacks = this.queuedRejectionObservers;
			int overdue = 0;
			int diagnostics = 0;
			int publisherLifetimes = 0;
			int pendingPublisherAcquisitions = 0;
			long retainedWork = 0L;
			for (Reservation reservation : this.reservations) {
				if (reservation.producerState == ProducerState.QUEUED
						|| reservation.producerState == ProducerState.SUBMITTING)
					queued++;
				if (reservation.producerState == ProducerState.RUNNING)
					running++;
				for (JobState state : reservation.jobs) {
					if (state == JobState.QUEUED || state == JobState.RUNNING)
						callbacks++;
					if (state == JobState.QUEUED)
						queuedCallbacks++;
				}
				if (reservation.overdue)
					overdue++;
				if (reservation.diagnosticPending)
					diagnostics++;
				if (reservation.hasPublisherWork())
					publisherLifetimes++;
				if (reservation.publisherState == PublisherState.PENDING)
					pendingPublisherAcquisitions++;
				retainedWork += reservation.retainedWork;
			}
			return new Snapshot(this.accepting, this.reservations.size(), queued, running,
					callbacks, queuedCallbacks, overdue, diagnostics, publisherLifetimes, pendingPublisherAcquisitions, retainedWork);
		}
	}

	public record Snapshot(boolean accepting, int reservations, int queuedProducers,
											 int runningProducers, int callbacks, int queuedCallbacks,
											 int overdue, int diagnostics, int publisherLifetimes,
											 int pendingPublisherAcquisitions, long retainedWork) {
	}

	/** The bounded diagnostic distinguishes overdue work from work that finished exceptionally. */
	public static final class CleanupDeadlineExceededException extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final long reservationId;
		private final @NonNull String phase;
		private final @NonNull String producerState;
		private final @NonNull String cancelationState;
		private final @NonNull String terminationState;
		private final @NonNull String publisherState;
		private final int publisherLifetimes;
		private final int pendingPublisherAcquisitions;
		private final long retainedWork;
		private final int dispatcherRunning;
		private final int dispatcherQueued;

		private CleanupDeadlineExceededException(long reservationId, @NonNull String phase, @NonNull String producerState,
				@NonNull String cancelationState, @NonNull String terminationState, @NonNull String publisherState,
				int publisherLifetimes, int pendingPublisherAcquisitions, long retainedWork, int dispatcherRunning, int dispatcherQueued) {
			super("Streaming cleanup deadline exceeded for reservation " + reservationId
					+ ": phase=" + phase + ", producer=" + producerState + ", cancelation=" + cancelationState
					+ ", termination=" + terminationState + ", publisher=" + publisherState
					+ ", publisherLifetimes=" + publisherLifetimes + ", pendingPublisherAcquisitions=" + pendingPublisherAcquisitions
					+ ", retainedWork=" + retainedWork
					+ ", dispatcherRunning=" + dispatcherRunning
					+ ", dispatcherQueued=" + dispatcherQueued);
			this.reservationId = reservationId;
			this.phase = phase;
			this.producerState = producerState;
			this.cancelationState = cancelationState;
			this.terminationState = terminationState;
			this.publisherState = publisherState;
			this.publisherLifetimes = publisherLifetimes;
			this.pendingPublisherAcquisitions = pendingPublisherAcquisitions;
			this.retainedWork = retainedWork;
			this.dispatcherRunning = dispatcherRunning;
			this.dispatcherQueued = dispatcherQueued;
		}

		public long getReservationId() {
			return this.reservationId;
		}

		@NonNull public String getPhase() { return this.phase; }
		@NonNull public String getProducerState() { return this.producerState; }
		@NonNull public String getCancelationState() { return this.cancelationState; }
		@NonNull public String getTerminationState() { return this.terminationState; }
		@NonNull public String getPublisherState() { return this.publisherState; }
		public int getPublisherLifetimes() { return this.publisherLifetimes; }
		public int getPendingPublisherAcquisitions() { return this.pendingPublisherAcquisitions; }
		public long getRetainedWork() { return this.retainedWork; }
		public int getDispatcherRunning() { return this.dispatcherRunning; }
		public int getDispatcherQueued() { return this.dispatcherQueued; }
	}

	private enum ProducerState { RESERVED, SUBMITTING, QUEUED, RUNNING, EXITED, RETIRED }
	private enum JobState { ABSENT, QUEUED, RUNNING, DONE }
	private enum PublisherState { ABSENT, PENDING, ACTIVE, DONE }

	/**
	 * One admitted publisher's acquisition and physical provider work. The adapter
	 * closes this obligation only when no subscription or entered provider call can
	 * still require cleanup. A deadline never closes it on the adapter's behalf.
	 */
	@ThreadSafe
	public final class PublisherWork implements AutoCloseable {
		private final @NonNull Reservation reservation;

		private PublisherWork(@NonNull Reservation reservation) {
			this.reservation = reservation;
		}

		/** Records acquisition once; a late notification cannot revive a released obligation. */
		public void subscriptionReceived() {
			synchronized (lock) {
				if (this.reservation.publisherState == PublisherState.PENDING)
					this.reservation.publisherState = PublisherState.ACTIVE;
			}
		}

		/** Releases this obligation idempotently after physical publisher work has ended. */
		@Override
		public void close() {
			synchronized (lock) {
				if (!this.reservation.hasPublisherWork())
					return;
				this.reservation.publisherState = PublisherState.DONE;
				this.reservation.retireIfFinished();
			}
		}
	}

	@ThreadSafe
	public final class Reservation {
		private final long id;
		private volatile boolean gracefulShutdownRequested;
		private final @NonNull JobState @NonNull [] jobs = {JobState.ABSENT, JobState.ABSENT};
		private @NonNull ProducerState producerState = ProducerState.RESERVED;
		private @NonNull PublisherState publisherState = PublisherState.ABSENT;
		private long retainedWork;
		@Nullable
		private ProducerTask producerTask;
		@Nullable
		private Thread producerThread;
		@Nullable
		private ExecutionInterruptDelivery producerInterruptDelivery;
		@Nullable
		private ExecutionInterruptDelivery establishmentCallback;
		@Nullable
		private volatile StreamTerminationReason reason;
		@Nullable
		private Throwable cause;
		@Nullable
		private BiConsumer<@NonNull StreamTerminationReason, @Nullable Throwable> terminationHandler;
		private boolean signalClaimed;
		private int signalsRunning;
		private boolean submissionPending;
		private boolean publicationComplete;
		private boolean completionRequested;
		private volatile boolean productionComplete;
		private boolean transportComplete;
		private long transportTerminatedNanos;
		private boolean retired;
		private boolean cleanupStarted;
		private long cleanupDeadline;
		private int outputWaiters;
		private long outputWaitStarted;
		private boolean observerCleanupStarted;
		private long observerCleanupDeadline;
		@Nullable
		private ScheduledFuture<?> cleanupTimer;
		private boolean overdue;
		private boolean diagnosticClaimed;
		private boolean diagnosticPending;
		@Nullable
		private Consumer<@NonNull Throwable> cleanupFailureObserver;
		@Nullable
		private Consumer<@NonNull Throwable> producerFailureObserver;
		@Nullable
		private Throwable producerFailure;

		private Reservation(long id) {
			this.id = id;
		}

		/** Thread-safe advisory state, retained even after this execution ends. */
		public boolean isGracefulShutdownRequested() {
			return this.gracefulShutdownRequested;
		}

		/**
		 * Retains an independently executing acquisition, resource, or transport envelope.
		 * The caller must close the returned proof only after physical work exits or a
		 * never-entered envelope is conclusively retired. A canceled/sealed lifetime
		 * cannot admit new work; work admitted before cancelation remains counted.
		 */
		@Nullable
		public Work retainWork() {
			synchronized (lock) {
				if (this.retired || this.publicationComplete || this.reason != null || this.productionComplete || this.transportComplete)
					return null;
				if (this.retainedWork == Long.MAX_VALUE)
					throw new IllegalStateException("Too many retained streaming work obligations");
				this.retainedWork++;
				return new Work();
			}
		}

		/** Physical-exit proof for one admitted unit of work; closing is idempotent and non-waiting. */
		@ThreadSafe
		public final class Work implements AutoCloseable {
			private boolean closed;

			private Work() {}

			@Override
			public void close() {
				synchronized (lock) {
					if (this.closed)
						return;
					this.closed = true;
					retainedWork--;
					retireIfFinished();
				}
			}
		}

		/**
		 * Retains the sole publisher lifetime before application subscribe is invoked.
		 * Cancelation may already have won after producer entry; its late acquisition
		 * still needs an obligation until the adapter can prove disposal completed.
		 */
		@NonNull
		public PublisherWork retainPublisher() {
			synchronized (lock) {
				if (this.retired || this.publicationComplete || this.productionComplete
						|| this.producerState != ProducerState.RUNNING)
					throw new IllegalStateException("Publisher acquisition is outside its producer lifetime");
				if (this.publisherState != PublisherState.ABSENT)
					throw new IllegalStateException("A publisher lifetime was already retained");
				this.publisherState = PublisherState.PENDING;
				return new PublisherWork(this);
			}
		}

		private boolean hasPublisherWork() {
			return this.publisherState == PublisherState.PENDING || this.publisherState == PublisherState.ACTIVE;
		}

		/**
		 * Binds a framework-only transport signal. Forced cancelation may win before
		 * source construction; late binding delivers that retained outcome exactly once.
		 */
		public void bindTermination(@NonNull BiConsumer<@NonNull StreamTerminationReason, @Nullable Throwable> handler) {
			requireNonNull(handler);
			boolean invoke;
			synchronized (lock) {
				if (this.terminationHandler != null)
					throw new IllegalStateException("Termination handler is already bound");
				if (this.retired)
					throw new IllegalStateException("Reservation is retired");
				this.terminationHandler = handler;
				invoke = claimSignal();
			}
			if (invoke)
				invokeSignal(handler);
		}

		/**
		 * Submits an owned wrapper using execute, never a cancellable FutureTask.
		 * Returns false if cancelation/retirement already prevented submission.
		 * Rejection retires the producer obligation but propagates to the adapter,
		 * which must publish its terminal outcome and call complete().
		 */
		public boolean execute(@NonNull ExecutorService executor, @NonNull Runnable producer) {
			requireNonNull(executor);
			requireNonNull(producer);
			ProducerTask task;
			synchronized (lock) {
				if (this.producerState == ProducerState.RETIRED)
					return false;
				if (this.producerState != ProducerState.RESERVED)
					throw new IllegalStateException("Producer execution was already submitted");
				if (this.reason != null || this.publicationComplete) {
					this.producerState = ProducerState.RETIRED;
					retireIfFinished();
					return false;
				}
				this.producerState = ProducerState.SUBMITTING;
				this.submissionPending = true;
				task = new ProducerTask(this, producer, Thread.currentThread());
				this.producerTask = task;
			}
			try {
				executor.execute(task);
				return true;
			} catch (Throwable rejected) {
				synchronized (lock) {
					if (this.producerState == ProducerState.SUBMITTING)
						this.producerState = ProducerState.RETIRED;
				}
				if (rejected instanceof Error error)
					throw error;
				if (rejected instanceof RuntimeException runtimeException)
					throw runtimeException;
				throw new IllegalStateException("Unable to submit streaming producer", rejected);
			} finally {
				synchronized (lock) {
					this.submissionPending = false;
					if (this.producerState == ProducerState.SUBMITTING)
						this.producerState = ProducerState.QUEUED;
					retireIfFinished();
				}
			}
		}

		/**
		 * Runs a simulator HTTP producer on its already-admitted calling
		 * thread with physical-work and interruption accounting. HTTP network producers
		 * must use {@link #execute(ExecutorService, Runnable)}. SSE adapters separately
		 * retain their enclosing handshake and asynchronous connection envelopes.
		 * The caller owns this thread. Soklet never clears its interrupt status:
		 * once a cancelation interrupt has been consumed, a pending interrupt can
		 * belong to the host.
		 * Returns false when cancelation or scope shutdown suppressed entry.
		 */
		public boolean executeInline(@NonNull Runnable producer) {
			return executeInline(producer, false);
		}

		/**
		 * Runs an SSE initializer on its live handler or dedicated simulator worker. If this reservation interrupted
		 * the worker, clear its pending interrupt before reuse unless it was already
		 * interrupted on entry. Never use this boundary for a simulator caller's thread.
		 */
		public boolean executeOnTransportThread(@NonNull Runnable producer) {
			return executeInline(producer, true);
		}

		private boolean executeInline(@NonNull Runnable producer, boolean transportOwnsThread) {
			requireNonNull(producer);
			boolean clearCancelationInterrupt = transportOwnsThread && !Thread.currentThread().isInterrupted();
			ExecutionInterruptDelivery interruptDelivery;
			synchronized (lock) {
				if (this.producerState == ProducerState.RETIRED)
					return false;
				if (this.producerState != ProducerState.RESERVED)
					throw new IllegalStateException("Producer execution was already submitted");
				if (this.reason != null || this.publicationComplete) {
					this.producerState = ProducerState.RETIRED;
					retireIfFinished();
					return false;
				}
				this.producerState = ProducerState.RUNNING;
				this.producerThread = Thread.currentThread();
				interruptDelivery = new ExecutionInterruptDelivery(this.producerThread);
				this.producerInterruptDelivery = interruptDelivery;
			}
			try {
				callbackExecution.accept(producer);
			} catch (Throwable failure) {
				cancel(StreamTerminationReason.PRODUCER_FAILED, failure);
				report(failure);
				complete();
			} finally {
				// A claimed interrupt may invoke a blocking channel-close callback.
				// Fence thread reuse outside the coordinator lock until it returns.
				if (interruptDelivery.retire() && clearCancelationInterrupt)
					Thread.interrupted();
				synchronized (lock) {
					this.producerThread = null;
					this.producerInterruptDelivery = null;
					this.producerState = ProducerState.EXITED;
					retireIfFinished();
				}
			}
			return true;
		}

		/**
		 * Elects cancelation once. Records the outcome and requests interruption of
		 * an entered producer before publishing the framework termination signal.
		 * Neither the hook nor this operation enumerates application registrations.
		 */
		public boolean cancel(@NonNull StreamTerminationReason reason, @Nullable Throwable cause) {
			requireNonNull(reason);
			if (reason == StreamTerminationReason.COMPLETED)
				throw new IllegalArgumentException("Cancelation cannot have the COMPLETED reason");
			BiConsumer<StreamTerminationReason, Throwable> handler;
			boolean invoke;
			InterruptDeliveryTask interruptDelivery;
			synchronized (lock) {
				if (!reserveCancelation(reason, cause))
					return false;
				interruptDelivery = reserveInterruptDelivery();
				handler = this.terminationHandler;
				invoke = claimSignal();
			}
			submitInterruptDelivery(interruptDelivery);
			if (invoke)
				invokeSignal(requireNonNull(handler));
			return true;
		}

		private boolean reserveCancelation(@NonNull StreamTerminationReason reason, @Nullable Throwable cause) {
			if (this.retired || this.publicationComplete || this.transportComplete || this.reason != null)
				return false;
			this.reason = reason;
			this.transportTerminatedNanos = System.nanoTime();
			this.cause = cause;
			if (this.cleanupStarted && this.outputWaiters != 0) {
				// Healthy delivery could have paused the finalizer budget. Cancellation
				// starts a finite cleanup budget even if that output wait is still live.
				this.cleanupDeadline = nanoClock.getAsLong() + cleanupGraceNanos;
				scheduleCleanupCheck(this.cleanupDeadline);
			}
			beginCleanupLocked();
			return true;
		}

		@Nullable
		private InterruptDeliveryTask reserveInterruptDelivery() {
			if (this.productionComplete || this.producerThread == null
					|| sameInstance(this.producerThread, Thread.currentThread()))
				return null;
			return retainInterruptDelivery(requireNonNull(this.producerInterruptDelivery));
		}

		/** Caller holds the coordinator lock. Delivery remains physical work until it runs or is retired. */
		private @NonNull InterruptDeliveryTask retainInterruptDelivery(@NonNull ExecutionInterruptDelivery target) {
			if (this.retainedWork == Long.MAX_VALUE)
				throw new IllegalStateException("Too many retained streaming work obligations");
			InterruptDeliveryTask delivery = new InterruptDeliveryTask(this, target, new Work());
			this.retainedWork++;
			return delivery;
		}

		public boolean isEstablishmentInterruptionRequested() {
			synchronized (lock) { return establishmentInterruptionRequested; }
		}

		public boolean isCanceled() {
			// Status polling is frequent during scalar output. Elections still hold
			// the coordinator lock, as do the paired reason/cause accessors.
			return this.reason != null;
		}

		/** Elects successful managed production without pretending its execution envelope exited. */
		public boolean completeProduction() {
			synchronized (lock) {
				if (this.productionComplete)
					return true;
				if (this.reason != null)
					return false;
				if (hasPublisherWork())
					throw new IllegalStateException("Publisher work must finish before successful production completes");
				if (this.retainedWork != 0L)
					throw new IllegalStateException("Retained work must finish before successful production completes");
				this.productionComplete = true;
				if (this.cleanupTimer != null)
					this.cleanupTimer.cancel(false);
				return true;
			}
		}

		public boolean isProductionComplete() {
			return this.productionComplete;
		}

		/** Elects successful wire completion against cancelation without sealing observer publication. */
		public boolean completeTransport() {
			synchronized (lock) {
				if (this.transportComplete)
					return true;
				if (this.reason != null)
					return false;
				this.transportComplete = true;
				this.transportTerminatedNanos = System.nanoTime();
				return true;
			}
		}

		/** Serializes a bounded simulator output append against logical transport termination. */
		public boolean acceptTransportOutput(@NonNull Runnable output) {
			requireNonNull(output);
			synchronized (lock) {
				if (this.transportComplete || this.reason != null) return false;
				output.run();
				return true;
			}
		}

		/** Internal monotonic logical transport termination timestamp, zero while live. */
		public long transportTerminatedNanos() {
			synchronized (lock) { return this.transportTerminatedNanos; }
		}

		@NonNull
		public Optional<@NonNull StreamTerminationReason> reason() {
			synchronized (lock) { return Optional.ofNullable(this.reason); }
		}

		@NonNull
		public Optional<@NonNull Throwable> cause() {
			synchronized (lock) { return Optional.ofNullable(this.cause); }
		}

		/**
		 * Binds the owner's application-cleanup diagnostic before accepting producer work.
		 * It runs on the existing bounded diagnostic executor, with the reservation retained
		 * until observer exit. Framework failures and deadline evidence still use the coordinator's
		 * diagnostic consumer. The binding is cleared on physical retirement.
		 */
		public void bindCleanupFailureObserver(@NonNull Consumer<@NonNull Throwable> observer) {
			requireNonNull(observer);
			synchronized (lock) {
				if (this.retired || this.producerState != ProducerState.RESERVED || this.cleanupFailureObserver != null)
					throw new IllegalStateException("Cleanup failure observation must be bound once before producer admission");
				this.cleanupFailureObserver = observer;
			}
		}

		/** Reports a failed cleanup attempt through the bounded diagnostic owner without changing the outcome. */
		public void reportCleanupFailure(@NonNull Throwable failure) {
			Consumer<Throwable> observer;
			synchronized (lock) {
				observer = this.cleanupFailureObserver == null ? diagnostics : this.cleanupFailureObserver;
			}
			report(requireNonNull(failure), observer);
		}

		/** Binds contextual evidence for a competing producer failure before accepting producer work. */
		public void bindProducerFailureObserver(@NonNull Consumer<@NonNull Throwable> observer) {
			requireNonNull(observer);
			synchronized (lock) {
				if (this.retired || this.producerState != ProducerState.RESERVED || this.producerFailureObserver != null)
					throw new IllegalStateException("Producer failure observation must be bound once before producer admission");
				this.producerFailureObserver = observer;
			}
		}

		/**
		 * Retains one competing producer failure until physical retirement, preserving cleanup diagnostic priority
		 * and the reservation's single prepaid diagnostic allowance. This does not change the elected outcome.
		 */
		public void reportProducerFailure(@NonNull Throwable failure) {
			requireNonNull(failure);
			synchronized (lock) {
				if (this.retired || this.producerFailure != null)
					return;
				this.producerFailure = failure;
				retireIfFinished();
			}
		}

		/** Starts one non-resetting terminal-cleanup grace, including normal finalization. */
		public void beginCleanup() {
			synchronized (lock) {
				if (!this.retired)
					beginCleanupLocked();
			}
		}

		/** Excludes healthy queue backpressure from application-cleanup time. */
		public void beginOutputWait() {
			synchronized (lock) {
				if (this.outputWaiters++ == 0)
					this.outputWaitStarted = nanoClock.getAsLong();
			}
		}

		/** Balanced with beginOutputWait, including on interruption/cancelation. */
		public void endOutputWait() {
			synchronized (lock) {
				if (this.outputWaiters == 0)
					throw new IllegalStateException("No streaming output wait is active");
				if (--this.outputWaiters == 0 && this.cleanupStarted && this.reason == null
						&& !this.productionComplete && !this.retired && !this.overdue) {
					this.cleanupDeadline += Math.max(0L, nanoClock.getAsLong() - this.outputWaitStarted);
					scheduleCleanupCheck(this.cleanupDeadline);
				}
			}
		}

		/** One application abort/cancelation batch, independently accounted from observers. */
		public void dispatchCallbacks(@NonNull Runnable callbacks) {
			dispatch(0, callbacks);
		}

		/**
		 * Runs one callback of an accepted simulated SSE handshake. Admission or the
		 * pending termination notification retains this reservation even after an
		 * application cancellation. Only forced simulator teardown interrupts the callback.
		 */
		public void runEstablishmentCallback(@NonNull Runnable callback) {
			requireNonNull(callback);
			ExecutionInterruptDelivery current = new ExecutionInterruptDelivery(Thread.currentThread());
			boolean forcedOnEntry;
			synchronized (lock) {
				if (this.retired || this.establishmentCallback != null)
					throw new IllegalStateException("SSE establishment callback is outside its reservation");
				this.establishmentCallback = current;
				forcedOnEntry = establishmentInterruptionRequested;
			}
			try {
				callbackExecution.accept(() -> {
					if (forcedOnEntry && !Thread.currentThread().isInterrupted()) {
						// A previous callback may have consumed the forced interrupt. Signal this
						// invocation on entry without enqueueing work for a callback that can exit now.
						try { current.deliver(); }
						catch (Throwable failure) { reportCleanupFailure(failure); }
					}
					callback.run();
				});
			} finally {
				// An interrupt may block in application channel cleanup. The fence prevents it
				// from reaching a reused caller thread. Never wait under the coordinator lock.
				current.retire();
				synchronized (lock) {
					this.establishmentCallback = null;
					retireIfFinished();
				}
			}
		}

		/** Applies owner context to an already-retained publisher/provider call; does not admit work. */
		public void runProviderCallback(@NonNull Runnable callback) {
			callbackExecution.accept(requireNonNull(callback));
		}

		/**
		 * One application transport-termination notification, with no cleanup-completion
		 * barrier. After successful production it receives a separate cleanup grace:
		 * healthy wire drain between production and notification spends neither budget.
		 */
		public void dispatchTermination(@NonNull Runnable observer) {
			dispatch(1, observer);
		}

		/**
		 * Seals terminal task publication. Call only after all required callback and
		 * observer work has been published. It does not claim physical work has exited.
		 */
		public void complete() {
			synchronized (lock) {
				this.completionRequested = true;
				completePublicationIfReady();
			}
		}

		private void completePublicationIfReady() {
			// Cancelation state is visible before its framework hook publishes the
			// callback batch. A fast producer exit must not close that publication gap.
			if (this.completionRequested && this.signalsRunning == 0) {
				this.publicationComplete = true;
				if (this.producerState == ProducerState.RESERVED)
					this.producerState = ProducerState.RETIRED;
			}
			retireIfFinished();
		}

		/** Retires a suppressed/unpublished body that never submitted a producer. */
		public void abandon() {
			synchronized (lock) {
				if (this.retired || this.publicationComplete)
					return;
				if (this.producerState != ProducerState.RESERVED && this.producerState != ProducerState.RETIRED)
					throw new IllegalStateException("Cannot abandon accepted producer work");
				this.producerState = ProducerState.RETIRED;
				this.completionRequested = true;
				completePublicationIfReady();
			}
		}

		private boolean claimSignal() {
			if (this.reason == null || this.terminationHandler == null || this.signalClaimed)
				return false;
			this.signalClaimed = true;
			this.signalsRunning++;
			return true;
		}

		private void invokeSignal(@NonNull BiConsumer<@NonNull StreamTerminationReason, @Nullable Throwable> handler) {
			try {
				callbackExecution.accept(() -> handler.accept(requireNonNull(this.reason), this.cause));
			} catch (Throwable failure) {
				report(failure);
			} finally {
				synchronized (lock) {
					this.signalsRunning--;
					completePublicationIfReady();
				}
			}
		}

		private void dispatch(int index, @NonNull Runnable action) {
			requireNonNull(action);
			synchronized (lock) {
				if (this.publicationComplete || this.retired)
					throw new IllegalStateException("Terminal task publication has completed");
				if (index == 0 && this.productionComplete)
					throw new IllegalStateException("Cancelation callbacks cannot be published after successful production");
				if (this.jobs[index] != JobState.ABSENT)
					throw new IllegalStateException("Terminal task was already published");
				this.jobs[index] = JobState.QUEUED;
				if (this.productionComplete && index == 1) {
					this.observerCleanupStarted = true;
					this.observerCleanupDeadline = nanoClock.getAsLong() + cleanupGraceNanos;
					scheduleCleanupCheck(this.observerCleanupDeadline);
				} else if (!this.productionComplete && this.cleanupStarted) {
					// Cancelation jobs share the original budget, even if publication
					// happens after an earlier check found no outstanding physical work.
					scheduleCleanupCheck(this.cleanupDeadline);
				}
			}
			try {
				ThreadPoolExecutor executor = index == 0 ? callbackExecutor : terminationExecutor;
				executor.execute(() -> {
					synchronized (lock) { this.jobs[index] = JobState.RUNNING; }
					try {
						callbackExecution.accept(action);
					} catch (Throwable failure) {
						report(failure);
					} finally {
						synchronized (lock) {
							this.jobs[index] = JobState.DONE;
							retireIfFinished();
						}
					}
				});
			} catch (RejectedExecutionException rejected) {
				// Outstanding reservations prevent orderly executor shutdown. This is
				// an invariant failure, not permission to run user cleanup inline.
				report(new IllegalStateException("Reserved streaming callback capacity was unavailable", rejected));
				synchronized (lock) {
					this.jobs[index] = JobState.DONE;
					retireIfFinished();
				}
				throw rejected;
			}
		}

		private void beginCleanupLocked() {
			if (this.cleanupStarted || this.productionComplete)
				return;
			this.cleanupStarted = true;
			this.cleanupDeadline = nanoClock.getAsLong() + cleanupGraceNanos;
			if (this.outputWaiters != 0)
				this.outputWaitStarted = nanoClock.getAsLong();
			scheduleCleanupCheck(this.cleanupDeadline);
		}

		private void scheduleCleanupCheck(long deadline) {
			if (this.cleanupTimer != null)
				this.cleanupTimer.cancel(false);
			long delay = Math.max(0L, deadline - nanoClock.getAsLong());
			this.cleanupTimer = supervisor.schedule(() -> checkCleanupDeadline(nanoClock.getAsLong()),
					delay, TimeUnit.NANOSECONDS);
		}

		// Package-private clock entry points exercise the actual deadline transition
		// deterministically without sleeping or changing application-facing clocks.
		long cleanupDeadlineNanos() {
			synchronized (lock) { return this.cleanupDeadline; }
		}

		long observerCleanupDeadlineNanos() {
			synchronized (lock) { return this.observerCleanupDeadline; }
		}

		void checkCleanupDeadline(long nowNanos) {
			CleanupDeadlineExceededException evidence;
			boolean observerPhase;
			BiConsumer<StreamTerminationReason, Throwable> handler = null;
			boolean invoke = false;
			InterruptDeliveryTask interruptDelivery = null;
			boolean publishDiagnostic;
			synchronized (lock) {
				observerPhase = this.productionComplete;
				boolean started = observerPhase ? this.observerCleanupStarted : this.cleanupStarted;
				long deadline = observerPhase ? this.observerCleanupDeadline : this.cleanupDeadline;
				if (this.retired || !started || this.overdue || nowNanos - deadline < 0L)
					return;
				if (!observerPhase && this.reason == null && this.outputWaiters != 0
						&& this.outputWaitStarted - deadline < 0L)
					return; // Response/idle deadlines still supervise the healthy output wait.
				boolean physicalWorkOutstanding = this.diagnosticPending || hasPublisherWork() || this.retainedWork != 0L;
				if (!observerPhase)
					physicalWorkOutstanding |= this.submissionPending || this.signalsRunning != 0
						|| this.producerState == ProducerState.RUNNING
						|| this.producerState == ProducerState.SUBMITTING || this.producerState == ProducerState.QUEUED;
				for (JobState job : this.jobs)
					physicalWorkOutstanding |= job == JobState.QUEUED || job == JobState.RUNNING;
				// Stage-one integration can retain the slot through wire completion.
				// Merely draining already-produced bytes is not outstanding cleanup.
				if (!physicalWorkOutstanding)
					return;
				this.overdue = true;
				evidence = new CleanupDeadlineExceededException(this.id,
						observerPhase ? "termination-observer" : "producer-cleanup", this.producerState.name(),
						this.jobs[0].name(), this.jobs[1].name(), this.publisherState.name(),
						hasPublisherWork() ? 1 : 0, this.publisherState == PublisherState.PENDING ? 1 : 0,
						this.retainedWork,
						callbackExecutor.getActiveCount() + terminationExecutor.getActiveCount(),
						callbackExecutor.getQueue().size() + terminationExecutor.getQueue().size());
				publishDiagnostic = claimDiagnostic();
				if (!observerPhase && reserveCancelation(StreamTerminationReason.CLEANUP_TIMEOUT, null)) {
					interruptDelivery = reserveInterruptDelivery();
					handler = this.terminationHandler;
					invoke = claimSignal();
				}
			}
			submitInterruptDelivery(interruptDelivery);
			// Transport state publication is framework-only and does not wait for a
			// callback worker. A previously winning cancelation/normal outcome stays.
			if (invoke)
				invokeSignal(requireNonNull(handler));
			if (publishDiagnostic)
				publishDiagnostic(evidence);
		}

		private void report(@NonNull Throwable failure) {
			report(failure, diagnostics);
		}

		private void report(@NonNull Throwable failure, @NonNull Consumer<@NonNull Throwable> observer) {
			synchronized (lock) {
				if (!claimDiagnostic())
					return;
			}
			publishDiagnostic(failure, observer);
		}

		private boolean claimDiagnostic() {
			// One retained diagnostic per reservation bounds queue/storage even if
			// an application observer itself stops returning. Deadline checks claim
			// before signaling so prompt physical cleanup cannot erase their evidence.
			if (this.diagnosticClaimed || this.retired)
				return false;
			this.diagnosticClaimed = true;
			this.diagnosticPending = true;
			return true;
		}

		private void publishDiagnostic(@NonNull Throwable failure) {
			publishDiagnostic(failure, diagnostics);
		}

		private void publishDiagnostic(@NonNull Throwable failure, @NonNull Consumer<@NonNull Throwable> observer) {
			try {
				diagnosticExecutor.execute(() -> {
					Throwable secondary;
					synchronized (lock) { secondary = this.producerFailure; }
					try {
						attachProducerEvidence(failure, secondary);
						callbackExecution.accept(() -> observer.accept(failure));
					} catch (Throwable ignored) {
						// Diagnostics must not compromise state publication or accounting.
					} finally {
						// A producer may exit while the diagnostic observer is running. All
						// Throwable graph/monitor access stays on this counted worker, outside
						// the coordinator lock. No second diagnostic allowance is created.
						Throwable laterSecondary;
						synchronized (lock) { laterSecondary = this.producerFailure; }
						if (!sameInstance(secondary, laterSecondary))
							attachProducerEvidence(failure, laterSecondary);
						synchronized (lock) {
							this.diagnosticPending = false;
							retireIfFinished();
						}
					}
				});
			} catch (RejectedExecutionException rejected) {
				synchronized (lock) {
					this.diagnosticPending = false;
					retireIfFinished();
				}
			}
		}

		private void retireIfFinished() {
			if (this.retired || !this.publicationComplete || this.submissionPending
					|| this.signalsRunning != 0 || this.diagnosticPending || hasPublisherWork() || this.retainedWork != 0L
					|| this.establishmentCallback != null
					|| (this.producerState != ProducerState.EXITED && this.producerState != ProducerState.RETIRED))
				return;
			for (JobState job : this.jobs)
				if (job == JobState.QUEUED || job == JobState.RUNNING)
					return;
			// All producer, callback, publisher, and retained work has returned. Only
			// now may competing producer evidence use an otherwise unclaimed slot.
			if (this.producerFailure != null && !this.diagnosticClaimed) {
				claimDiagnostic();
				publishDiagnostic(this.producerFailure,
						this.producerFailureObserver == null ? diagnostics : this.producerFailureObserver);
				return;
			}
			this.retired = true;
			if (this.cleanupTimer != null)
				this.cleanupTimer.cancel(false);
			this.terminationHandler = null;
			this.cleanupFailureObserver = null;
			this.producerFailureObserver = null;
			this.producerFailure = null;
			this.producerTask = null;
			reservations.remove(this);
			stopInfrastructureIfDrained();
			lock.notifyAll();
		}
	}

	private enum GraphContainment { PRESENT, ABSENT, UNKNOWN }

	/** Exact producer or establishment callback execution fence; never acquired while holding the coordinator lock. */
	private static final class ExecutionInterruptDelivery {
		private final @NonNull Thread target;
		private final @NonNull ReentrantLock fence = new ReentrantLock();
		// Guarded by fence.
		private boolean retired;
		private boolean delivered;

		private ExecutionInterruptDelivery(@NonNull Thread target) {
			this.target = requireNonNull(target);
		}

		private void deliver() {
			this.fence.lock();
			try {
				if (!this.retired) {
					this.target.interrupt();
					this.delivered = true;
				}
			} finally {
				this.fence.unlock();
			}
		}

		/** Stops later delivery and reports whether this fence interrupted its target. */
		private boolean retire() {
			this.fence.lock();
			try {
				this.retired = true;
				return this.delivered;
			} finally {
				this.fence.unlock();
			}
		}
	}

	private final class InterruptDeliveryTask implements Runnable {
		private final @NonNull Reservation reservation;
		private final @NonNull ExecutionInterruptDelivery delivery;
		private final Reservation.@NonNull Work work;
		private final @NonNull AtomicBoolean claimed = new AtomicBoolean();

		private InterruptDeliveryTask(@NonNull Reservation reservation,
				@NonNull ExecutionInterruptDelivery delivery, Reservation.@NonNull Work work) {
			this.reservation = reservation;
			this.delivery = delivery;
			this.work = work;
		}

		@Override
		public void run() {
			if (!this.claimed.compareAndSet(false, true))
				return;
			try {
				callbackExecution.accept(this.delivery::deliver);
			} catch (Throwable failure) {
				this.reservation.reportCleanupFailure(failure);
			} finally {
				this.work.close();
			}
		}

		private void rejected(@NonNull Throwable failure) {
			// A rejected wrapper may still be delivered late. Retire only work
			// whose actual execution has not already claimed its physical proof.
			if (this.claimed.compareAndSet(false, true))
				this.work.close();
			this.reservation.reportCleanupFailure(failure);
		}
	}

	private void submitInterruptDelivery(@Nullable InterruptDeliveryTask delivery) {
		if (delivery == null)
			return;
		try {
			this.interruptExecutor.execute(delivery);
		} catch (Throwable failure) {
			delivery.rejected(failure);
		}
	}

	/** Attaches only when bounded inspection finds no existing path or back edge. */
	private static void attachProducerEvidence(@NonNull Throwable primary, @Nullable Throwable secondary) {
		if (secondary == null || sameInstance(primary, secondary))
			return;
		try {
			if (containsDiagnosticThrowable(primary, secondary) == GraphContainment.ABSENT
					&& containsDiagnosticThrowable(secondary, primary) == GraphContainment.ABSENT)
				primary.addSuppressed(secondary);
		} catch (Throwable ignored) {
			// Application Throwable access cannot erase the already claimed primary diagnostic.
		}
	}

	private static @NonNull GraphContainment containsDiagnosticThrowable(@NonNull Throwable root, @NonNull Throwable target) {
		ArrayDeque<Throwable> pending = new ArrayDeque<>();
		IdentityHashMap<Throwable, Boolean> visited = new IdentityHashMap<>();
		pending.add(root);
		int remaining = MAX_DIAGNOSTIC_GRAPH_STEPS;
		while (!pending.isEmpty()) {
			if (remaining-- <= 0)
				return GraphContainment.UNKNOWN;
			Throwable current = pending.removeFirst();
			if (sameInstance(current, target))
				return GraphContainment.PRESENT;
			if (visited.put(current, Boolean.TRUE) != null)
				continue;
			Throwable cause = current.getCause();
			if (cause != null && !visited.containsKey(cause))
				pending.addLast(cause);
			for (Throwable suppressed : current.getSuppressed()) {
				if (remaining-- <= 0)
					return GraphContainment.UNKNOWN;
				if (!visited.containsKey(suppressed)) {
					pending.addLast(suppressed);
				}
			}
		}
		return GraphContainment.ABSENT;
	}

	private final class ProducerTask implements Runnable {
		private final @NonNull Reservation reservation;
		private final @NonNull Runnable producer;
		private final @NonNull Thread submittingThread;

		private ProducerTask(@NonNull Reservation reservation, @NonNull Runnable producer, @NonNull Thread submittingThread) {
			this.reservation = reservation;
			this.producer = producer;
			this.submittingThread = submittingThread;
		}

		private @NonNull StreamLifecycleCoordinator coordinator() {
			return StreamLifecycleCoordinator.this;
		}

		@Override
		public void run() {
			ExecutionInterruptDelivery interruptDelivery;
			synchronized (lock) {
				if (this.reservation.submissionPending && sameInstance(Thread.currentThread(), this.submittingThread))
					throw new RejectedExecutionException("Streaming producer executor must not run submitted work inline");
				if (this.reservation.producerState != ProducerState.SUBMITTING
						&& this.reservation.producerState != ProducerState.QUEUED)
					return;
				if (this.reservation.reason != null || this.reservation.publicationComplete) {
					this.reservation.producerState = ProducerState.RETIRED;
					this.reservation.retireIfFinished();
					return;
				}
				this.reservation.producerState = ProducerState.RUNNING;
				this.reservation.producerThread = Thread.currentThread();
				interruptDelivery = new ExecutionInterruptDelivery(this.reservation.producerThread);
				this.reservation.producerInterruptDelivery = interruptDelivery;
			}
			try {
				callbackExecution.accept(this.producer);
			} catch (Throwable failure) {
				this.reservation.cancel(StreamTerminationReason.PRODUCER_FAILED, failure);
				this.reservation.report(failure);
				this.reservation.complete();
			} finally {
				interruptDelivery.retire();
				// This executor task owns its interruption. Do not carry it into
				// unrelated work after the delivery fence makes thread reuse safe.
				Thread.interrupted();
				synchronized (lock) {
					this.reservation.producerThread = null;
					this.reservation.producerInterruptDelivery = null;
					this.reservation.producerState = ProducerState.EXITED;
					this.reservation.retireIfFinished();
				}
			}
		}
	}

	private void stopInfrastructureIfDrained() {
		if (this.accepting || !this.reservations.isEmpty() || this.rejectionObservers != 0 || this.infrastructureStopping)
			return;
		this.infrastructureStopping = true;
		this.callbackExecutor.shutdown();
		this.terminationExecutor.shutdown();
		this.diagnosticExecutor.shutdown();
		this.interruptExecutor.shutdown();
		this.supervisor.shutdown();
	}

	private static boolean awaitExecutor(@NonNull ExecutorService executor, long deadline) throws InterruptedException {
		if (executor.isTerminated())
			return true;
		long remaining = deadline - System.nanoTime();
		return remaining > 0L && executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
	}

	/**
	 * One observation per admitted lifetime, with at most capacity workers and a
	 * capacity-sized queue. Core size tracks the high-water mark of accepted envelopes, including jobs
	 * whose framework wrapper is still returning after reservation retirement.
	 * A new observation therefore gets a worker even when older observers block.
	 * Queuing can cover a returning framework wrapper, never a missing worker
	 * budget for another admitted application's blocked observation. Idle workers
	 * expire after thirty seconds. The core target is retained after expiry, so
	 * later submissions can refill that target before reusing idle workers.
	 * Lowering it on every completion would interrupt all idle workers.
	 * A capacity-sized fixed core is not eagerly created.
	 * No application code runs under the dispatch lock or inline.
	 */
	private static final class ObservationExecutor extends ThreadPoolExecutor {
		private final @NonNull Object dispatchLock = new Object();
		private int pendingTasks;

		private ObservationExecutor(int capacity, @NonNull String prefix) {
			this(capacity, prefix, new LinkedBlockingQueue<>(capacity));
		}

		// Queue injection permits deterministic worker-retirement scheduling tests.
		private ObservationExecutor(int capacity, @NonNull String prefix, @NonNull BlockingQueue<@NonNull Runnable> queue) {
			super(0, capacity, 30L, TimeUnit.SECONDS, queue,
					threadFactory(prefix), new AbortPolicy());
			setThreadFactory(getThreadFactory());
			allowCoreThreadTimeOut(true);
		}

		@Override
		public void setThreadFactory(@NonNull ThreadFactory factory) {
			requireNonNull(factory);
			super.setThreadFactory(worker -> factory.newThread(() -> {
				try { worker.run(); }
				finally { workerExited(); }
			}));
		}

		private void workerExited() {
			synchronized (this.dispatchLock) {
				// TPE has already retired this worker. Its exit can race execute's
				// worker-count check and queue offer while another observer blocks.
				// Serializing this repair with submission closes both orderings,
				// without retaining idle high-water workers or exceeding the core cap.
				int needed = Math.min(this.pendingTasks, getCorePoolSize());
				while (getPoolSize() < needed && prestartCoreThread()) {
					// A retiring peer will perform the same check after its own exit.
				}
			}
		}

		@Override
		public void execute(@NonNull Runnable action) {
			requireNonNull(action);
			synchronized (this.dispatchLock) {
				this.pendingTasks++;
				if (this.pendingTasks > getCorePoolSize())
					setCorePoolSize(Math.min(getMaximumPoolSize(), this.pendingTasks));
				try {
					super.execute(() -> {
						try { action.run(); }
						finally { finishTask(); }
					});
				} catch (RuntimeException | Error failure) {
					finishTask();
					throw failure;
				}
			}
		}

		private void finishTask() {
			synchronized (this.dispatchLock) {
				this.pendingTasks--;
			}
		}
	}

	private static @NonNull ThreadFactory threadFactory(@NonNull String prefix) {
		ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
		return runnable -> {
			Thread thread = HelperThreads.platform(runnable, prefix + "-" + THREAD_SEQUENCE.incrementAndGet());
			thread.setContextClassLoader(contextClassLoader);
			thread.setDaemon(true);
			thread.setPriority(Thread.NORM_PRIORITY);
			return thread;
		};
	}
}
