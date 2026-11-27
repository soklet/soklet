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
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.soklet.internal.ObjectIdentity.sameInstance;
import static java.util.Objects.requireNonNull;

/**
 * Temporary descriptor-preserving bridge used by the built-in HTTP and SSE
 * implementations before the combined public lifecycle cutover.
 */
@ThreadSafe
final class BuiltInTransportLifecycleAdapter {
	private enum GenerationStartupState {
		STARTING,
		READY,
		FAILED
	}

	private enum CoordinationMode {
		STANDALONE,
		EXTERNAL
	}

	private enum DelegatedRuntimeState {
		NOT_STARTED,
		STARTING,
		STARTED,
		START_FAILED,
		TERMINATED_WITHOUT_START
	}

	/** One exact delegated start carries both proof routing and callback ownership. */
	private static final class DelegatedStartInvocation {
		@NonNull
		private final TransportTerminationSignal signal;
		@Nullable
		private final Object graphOwnerToken;

		private DelegatedStartInvocation(@NonNull TransportTerminationSignal signal,
				@Nullable Object graphOwnerToken) {
			this.signal = requireNonNull(signal);
			this.graphOwnerToken = graphOwnerToken;
		}
	}

	interface Operations {
		/** Prompt, signal-only graceful wind-up. */
		void quiesce();

		/**
		 * Prompt graceful wind-up against the coordinator's already-fixed phase
		 * boundary.  Most built-ins do not need the context while signaling; MCP
		 * overrides this form so its internal subscription barrier consumes the
		 * same absolute deadline instead of deriving a transport-local timeout.
		 */
		default void shutdownGracefully(@NonNull ShutdownContext context) {
			requireNonNull(context);
			quiesce();
		}

		/** Prompt owned-execution cancellation; must subsume quiesce. */
		void force();

		/** Prompt force against the coordinator's already-fixed phase boundary. */
		default void shutdownForcibly(@NonNull ShutdownContext context) {
			requireNonNull(context);
			force();
		}

		/** Observe all proof-bearing runtime resources against this exact deadline. */
		boolean awaitTermination(long absoluteDeadlineNanos) throws InterruptedException;

		/** Best-effort residual observation on a tracked proof worker, never the coordinator. */
		@NonNull
		Set<@NonNull InternalResidualActivityType> residualActivity();

		/** Prompt framework-owned evidence only; never invoke application callbacks here. */
		@NonNull
		default Set<@NonNull InternalResidualActivityType> frameworkResidualActivity() {
			return Set.of();
		}

		/** Release proof-bearing references only after affirmative termination. */
		void releaseTerminatedEvidence();
	}

	@ThreadSafe
	static final class Generation
			implements InternalLifecycleCoordinator.Participant {
		@NonNull
		private final BuiltInTransportLifecycleAdapter owner;
		@NonNull
		private final CoordinationMode coordinationMode;
		@NonNull
		private final AdmissionFence admissionFence;
		@NonNull
		private final DeadlineWaiter waiter;
		@NonNull
		private final InternalTerminationGroup group;
		@NonNull
		private final LifecycleResidualActivity residualActivity;
		@NonNull
		private final InternalTransportTerminationSignal signal;
		@NonNull
		private final AdapterRuntime runtime;
		@NonNull
		private final TrackedLifecycleCallRunner callRunner;
		@NonNull
		private final CompletableFuture<@NonNull InternalShutdownResult> result;
		@NonNull
		private final AtomicBoolean shutdownClaimed;
		@NonNull
		private final AtomicReference<@NonNull GenerationStartupState> startupState;
		@NonNull
		private final AtomicReference<@Nullable Throwable> startupFailure;
		@NonNull
		private final AtomicBoolean resultPublicationClaimed;
		@NonNull
		private final AtomicBoolean transportStartClaimed;
		@NonNull
		private final AtomicBoolean unexpectedCallbackPublished;
		@NonNull
		private final Runnable externalShutdownRequested;
		@NonNull
		private final Runnable externalUnexpectedTermination;
		@Nullable
		private volatile LifecycleRetentionAnchor retentionAnchor;
		@Nullable
		private volatile InternalLifecycleComponentShutdownResult finalizedParticipantResult;
		@Nullable
		private final DelegatedStartInvocation delegatedStartInvocation;
		private volatile boolean externallyCommitted;
		private volatile boolean externallyDiscarded;
		private volatile long gracefulDeadlineNanos;
		private volatile long forcedDeadlineNanos;

		private Generation(@NonNull BuiltInTransportLifecycleAdapter owner,
				@NonNull DeadlineWaiter waiter,
				@Nullable DelegatedStartInvocation delegatedStartInvocation) {
			this(owner, waiter, owner.workers, null, () -> {}, () -> {},
					CoordinationMode.STANDALONE, null, delegatedStartInvocation);
		}

		private Generation(@NonNull BuiltInTransportLifecycleAdapter owner,
				@NonNull DeadlineWaiter waiter, @NonNull LifecycleWorkers workers,
				@NonNull Object executionOwnerToken,
				@NonNull Runnable externalShutdownRequested,
				@NonNull Runnable externalUnexpectedTermination,
				@NonNull InternalControllingEventElection ownerEventElection) {
			this(owner, waiter, workers, executionOwnerToken,
					externalShutdownRequested, externalUnexpectedTermination,
					CoordinationMode.EXTERNAL, ownerEventElection, null);
		}

		private Generation(@NonNull BuiltInTransportLifecycleAdapter owner,
				@NonNull DeadlineWaiter waiter, @NonNull LifecycleWorkers workers,
				@Nullable Object executionOwnerToken,
				@NonNull Runnable externalShutdownRequested,
				@NonNull Runnable externalUnexpectedTermination,
				@NonNull CoordinationMode coordinationMode,
				@Nullable InternalControllingEventElection ownerEventElection,
				@Nullable DelegatedStartInvocation delegatedStartInvocation) {
			this.owner = requireNonNull(owner);
			this.coordinationMode = requireNonNull(coordinationMode);
			this.delegatedStartInvocation = delegatedStartInvocation;
			this.waiter = requireNonNull(waiter);
			this.externalShutdownRequested = requireNonNull(
					externalShutdownRequested);
			this.externalUnexpectedTermination = requireNonNull(
					externalUnexpectedTermination);
			this.unexpectedCallbackPublished = new AtomicBoolean();
			this.admissionFence = new AdmissionFence(false, waiter::signal);
			Object exactExecutionOwnerToken = executionOwnerToken == null
					? LifecycleExecutionContext.legacyOwnerToken()
					: executionOwnerToken;
			this.group = new InternalTerminationGroup(this.admissionFence,
					this::terminationGroupChanged, requireNonNull(workers),
					exactExecutionOwnerToken, ownerEventElection);
			this.residualActivity = new LifecycleResidualActivity();
			this.signal = new InternalTransportTerminationSignal(this.group,
					this.group.root());
			this.runtime = new AdapterRuntime(owner, this);
			this.callRunner = coordinationMode == CoordinationMode.STANDALONE
					? owner.callRunner : new TrackedLifecycleCallRunner(workers);
			this.result = new CompletableFuture<>();
			this.shutdownClaimed = new AtomicBoolean();
			this.startupState = new AtomicReference<>(GenerationStartupState.STARTING);
			this.startupFailure = new AtomicReference<>();
			this.resultPublicationClaimed = new AtomicBoolean();
			this.transportStartClaimed = new AtomicBoolean();
			if (coordinationMode == CoordinationMode.STANDALONE) {
				this.group.commit();
				this.transportStartClaimed.set(true);
			}
		}

		private void terminationGroupChanged() {
			if (this.coordinationMode == CoordinationMode.EXTERNAL
					&& this.group.controllingEvent().isPresent()
					&& this.unexpectedCallbackPublished.compareAndSet(false, true))
				runOwnerCallback(this.externalUnexpectedTermination);
			this.waiter.signal();
		}

		@Override
		@NonNull
		public InternalLifecycleComponentType kind() {
			return this.owner.kind;
		}

		@Override
		@NonNull
		public AdmissionFence admissionFence() {
			return this.admissionFence;
		}

		@Override
		@NonNull
		public InternalTerminationGroup terminationGroup() {
			return this.group;
		}

		@Override
		@NonNull
		public InternalTransportRuntime runtime() {
			return this.runtime;
		}

		@Override
		@NonNull
		public Set<@NonNull InternalResidualActivityType> residualActivity() {
			if (this.residualActivity.terminationProven())
				return Set.of();
			return this.residualActivity.snapshot(
					this.owner.operations.frameworkResidualActivity());
		}

		private boolean externallyCoordinated() {
			return this.coordinationMode == CoordinationMode.EXTERNAL;
		}

		@Nullable
		private TransportTerminationSignal delegatedTerminationSignal() {
			return this.delegatedStartInvocation == null
					? null : this.delegatedStartInvocation.signal;
		}

		private LifecycleExecutionContext.@NonNull Scope enterExecutionScope() {
			return LifecycleExecutionContext.enter(this.group.executionOwnerToken(),
					this.delegatedStartInvocation == null
							? null : this.delegatedStartInvocation.graphOwnerToken);
		}

		/** Called by an owned worker after timeout or cancellation can no longer interrupt its completed task. */
		void clearHandlerTaskInterrupt() {
			Thread.interrupted();
			// shutdownForcibly publishes this generation's forced phase before interrupting the executors.
			// Read after clearing so a racing forced interrupt is either restored here or still pending.
			if (this.runtime.forced.get())
				Thread.currentThread().interrupt();
		}

		boolean startAttempted() {
			return this.transportStartClaimed.get();
		}

		@Nullable
		Throwable startupFailureCause() {
			return this.startupFailure.get();
		}
	}

	@ThreadSafe
	private static final class AdapterRuntime implements InternalTransportRuntime {
		@NonNull
		private final BuiltInTransportLifecycleAdapter owner;
		@NonNull
		private final Generation generation;
		@NonNull
		private final AtomicBoolean quiesced;
		@NonNull
		private final AtomicBoolean forced;
		@NonNull
		private final AtomicBoolean gracefulObserverStarted;
		@NonNull
		private final AtomicBoolean forcedObserverStarted;
		@NonNull
		private final AtomicBoolean evidenceReleased;

		private AdapterRuntime(@NonNull BuiltInTransportLifecycleAdapter owner,
				@NonNull Generation generation) {
			this.owner = requireNonNull(owner);
			this.generation = requireNonNull(generation);
			this.quiesced = new AtomicBoolean();
			this.forced = new AtomicBoolean();
			this.gracefulObserverStarted = new AtomicBoolean();
			this.forcedObserverStarted = new AtomicBoolean();
			this.evidenceReleased = new AtomicBoolean();
		}

		@Override
		public void start(@NonNull StartupContext context) {
			requireNonNull(context);
			// Binding remains in the descriptor-preserving server start() adapter.
		}

		@Override
		public void shutdownGracefully(@NonNull ShutdownContext context) {
			requireNonNull(context);
			if (this.quiesced.compareAndSet(false, true))
				this.owner.operations.shutdownGracefully(context);
			if (this.gracefulObserverStarted.compareAndSet(false, true))
				startProofObserver(context.absoluteDeadlineNanos(), "graceful");
		}

		@Override
		public void shutdownForcibly(@NonNull ShutdownContext context) {
			requireNonNull(context);
			if (this.quiesced.compareAndSet(false, true))
				this.owner.operations.shutdownGracefully(context);
			if (this.forced.compareAndSet(false, true))
				this.owner.operations.shutdownForcibly(context);
			if (this.forcedObserverStarted.compareAndSet(false, true))
				startProofObserver(context.absoluteDeadlineNanos(), "forced");
		}

		private void startProofObserver(long absoluteDeadlineNanos,
				@NonNull String phase) {
			this.generation.callRunner.submit("built-in-" +
					this.owner.kind.name().toLowerCase(Locale.ROOT) + "-" + phase + "-proof",
					this.generation.group, () -> {
						try (LifecycleExecutionContext.Scope ignored =
									 this.generation.enterExecutionScope()) {
							this.generation.residualActivity.recordObservation(
									this.owner.operations.residualActivity());
							if (this.owner.operations.awaitTermination(absoluteDeadlineNanos)) {
								this.generation.residualActivity.recordTermination();
								this.owner.proveTermination(this.generation);
							} else {
								this.generation.residualActivity.recordObservation(
										this.owner.operations.residualActivity());
							}
						} catch (RuntimeException | Error throwable) {
							this.generation.signal.signalTerminationFailure(throwable);
							TransportTerminationSignal delegatedSignal =
									this.generation.delegatedTerminationSignal();
							if (delegatedSignal != null)
								delegatedSignal.signalTerminationFailure(throwable);
							throw throwable;
						}
						return null;
					});
		}
	}

	@ThreadSafe
	private static final class DelegatedRuntime implements TransportRuntime {
		@NonNull
		private final BuiltInTransportLifecycleAdapter owner;
		@NonNull
		private final TransportTerminationSignal signal;
		@NonNull
		private final DelegatedStartInvocation startInvocation;
		@NonNull
		private final Runnable startAction;
		@NonNull
		private DelegatedRuntimeState state;
		@Nullable
		private Generation generation;
		@Nullable
		private ShutdownContext requestedShutdown;
		@Nullable
		private ShutdownPhase claimedShutdownPhase;
		private boolean shutdownDeliveryActive;

		private DelegatedRuntime(@NonNull BuiltInTransportLifecycleAdapter owner,
				@NonNull TransportTerminationSignal signal,
				@Nullable Object graphOwnerToken,
				@NonNull Runnable startAction) {
			this.owner = requireNonNull(owner);
			this.signal = requireNonNull(signal);
			this.startInvocation = new DelegatedStartInvocation(this.signal, graphOwnerToken);
			this.startAction = requireNonNull(startAction);
			this.state = DelegatedRuntimeState.NOT_STARTED;
		}

		@Override
		public void start(@NonNull StartupContext context) {
			requireNonNull(context);
			synchronized (this) {
				if (this.state == DelegatedRuntimeState.TERMINATED_WITHOUT_START)
					throw new IllegalStateException(
							"Delegated transport was shut down before start");
				if (this.state != DelegatedRuntimeState.NOT_STARTED)
					throw new IllegalStateException(
							"Delegated transport was already started");
				this.state = DelegatedRuntimeState.STARTING;
			}

			Throwable startFailure = null;
			this.owner.delegatedStartInvocation.set(this.startInvocation);
			try {
				this.startAction.run();
			} catch (RuntimeException | Error failure) {
				startFailure = failure;
			} finally {
				this.owner.delegatedStartInvocation.remove();
			}

			Generation startedGeneration = null;
			try {
				Generation candidate = this.owner.current.get();
				if (candidate != null
						&& candidate.delegatedTerminationSignal() == this.signal)
					startedGeneration = candidate;
				completeStart(startedGeneration);
			} catch (RuntimeException | Error catchUpFailure) {
				if (startFailure == null)
					throw catchUpFailure;
				if (!sameInstance(startFailure, catchUpFailure))
					startFailure.addSuppressed(catchUpFailure);
			}

			if (startFailure instanceof RuntimeException runtimeException)
				throw runtimeException;
			if (startFailure != null)
				throw (Error) startFailure;
			if (startedGeneration == null)
				throw new IllegalStateException(
						"Delegated transport start did not create its lifecycle generation");
		}

		@Override
		public void shutdownGracefully(@NonNull ShutdownContext context) {
			requestShutdown(requireNonNull(context));
		}

		@Override
		public void shutdownForcibly(@NonNull ShutdownContext context) {
			requestShutdown(requireNonNull(context));
		}

		private void completeStart(@Nullable Generation startedGeneration) {
			boolean proveWithoutStart;
			synchronized (this) {
				this.generation = startedGeneration;
				if (startedGeneration == null) {
					proveWithoutStart = this.requestedShutdown != null;
					this.state = proveWithoutStart
							? DelegatedRuntimeState.TERMINATED_WITHOUT_START
							: DelegatedRuntimeState.START_FAILED;
				} else {
					proveWithoutStart = false;
					this.shutdownDeliveryActive = true;
				}
			}

			if (proveWithoutStart)
				this.signal.signalTerminated();
			else if (startedGeneration != null)
				drainShutdowns(startedGeneration, true);
		}

		private void requestShutdown(@NonNull ShutdownContext context) {
			Generation startedGeneration = null;
			boolean proveWithoutStart;
			boolean deliverShutdowns = false;
			synchronized (this) {
				switch (this.state) {
					case NOT_STARTED, START_FAILED -> {
						this.state = DelegatedRuntimeState.TERMINATED_WITHOUT_START;
						startedGeneration = null;
						proveWithoutStart = true;
					}
					case STARTING -> {
						retainStrongestShutdownWhileLocked(context);
						return;
					}
					case STARTED -> {
						retainStrongestShutdownWhileLocked(context);
						if (this.requestedShutdown == null
								|| this.shutdownDeliveryActive)
							return;
						this.shutdownDeliveryActive = true;
						startedGeneration = requireNonNull(this.generation);
						proveWithoutStart = false;
						deliverShutdowns = true;
					}
					case TERMINATED_WITHOUT_START -> {
						return;
					}
					default -> throw new IllegalStateException(
							"Unhandled delegated runtime state");
				}
			}

			if (proveWithoutStart)
				this.signal.signalTerminated();
			else if (deliverShutdowns)
				drainShutdowns(requireNonNull(startedGeneration), false);
		}

		private void retainStrongestShutdownWhileLocked(
				@NonNull ShutdownContext context) {
			if (!Thread.holdsLock(this))
				throw new IllegalStateException(
						"The delegated runtime lock is required");
			ShutdownPhase phase = requireNonNull(context).getShutdownPhase();
			if (this.claimedShutdownPhase == ShutdownPhase.FORCED
					|| (this.claimedShutdownPhase == ShutdownPhase.GRACEFUL
							&& phase == ShutdownPhase.GRACEFUL))
				return;
			if (this.requestedShutdown == null || phase == ShutdownPhase.FORCED)
				this.requestedShutdown = context;
		}

		private void drainShutdowns(@NonNull Generation startedGeneration,
				boolean completingStart) {
			Throwable firstFailure = null;
			for (;;) {
				ShutdownContext context;
				synchronized (this) {
					context = this.requestedShutdown;
					this.requestedShutdown = null;
					if (context == null) {
						this.shutdownDeliveryActive = false;
						if (completingStart)
							this.state = DelegatedRuntimeState.STARTED;
						break;
					}
					this.claimedShutdownPhase = context.getShutdownPhase();
				}

				try {
					deliverShutdown(startedGeneration, context);
				} catch (RuntimeException | Error failure) {
					if (firstFailure == null)
						firstFailure = failure;
					else
						firstFailure.addSuppressed(failure);
				}
			}

			if (firstFailure instanceof RuntimeException runtimeException)
				throw runtimeException;
			if (firstFailure != null)
				throw (Error) firstFailure;
		}

		private void deliverShutdown(@NonNull Generation startedGeneration,
				@NonNull ShutdownContext context) {
			Generation exactGeneration = requireNonNull(startedGeneration);
			exactGeneration.group.recordShutdownIntent();
			if (requireNonNull(context).getShutdownPhase() == ShutdownPhase.FORCED)
				exactGeneration.runtime.shutdownForcibly(context);
			else
				exactGeneration.runtime.shutdownGracefully(context);
		}
	}

	@NonNull
	private final InternalLifecycleComponentType kind;
	@NonNull
	private final InternalTransportIdentity identity;
	@NonNull
	private final Operations operations;
	@NonNull
	private final Supplier<@NonNull Duration> gracefulTimeout;
	@NonNull
	private final Supplier<@NonNull Duration> forcedTimeout;
	@NonNull
	private final NanoClock clock;
	@NonNull
	private final LifecycleWorkers workers;
	@NonNull
	private final TrackedLifecycleCallRunner callRunner;
	@NonNull
	private final AtomicReference<@Nullable Generation> current;
	@NonNull
	private final AtomicReference<@Nullable Generation> externalCandidate;
	@NonNull
	private final AtomicBoolean externalOwnershipClaimed;
	@NonNull
	private final ThreadLocal<@Nullable Generation> externalStartInvocation;
	@NonNull
	private final ThreadLocal<@Nullable DelegatedStartInvocation> delegatedStartInvocation;

	BuiltInTransportLifecycleAdapter(@NonNull InternalLifecycleComponentType kind,
			@NonNull Operations operations, @NonNull Supplier<@NonNull Duration> gracefulTimeout) {
		this(kind, operations, gracefulTimeout,
				() -> Duration.ofSeconds(3),
				NanoClock.system(), new LifecycleWorkers());
	}

	BuiltInTransportLifecycleAdapter(@NonNull InternalLifecycleComponentType kind,
			@NonNull Operations operations,
			@NonNull Supplier<@NonNull Duration> gracefulTimeout,
			@NonNull Supplier<@NonNull Duration> forcedTimeout) {
		this(kind, operations, gracefulTimeout, forcedTimeout,
				NanoClock.system(), new LifecycleWorkers());
	}

	BuiltInTransportLifecycleAdapter(@NonNull InternalLifecycleComponentType kind,
			@NonNull Operations operations, @NonNull Supplier<@NonNull Duration> gracefulTimeout,
			@NonNull Duration forcedTimeout, @NonNull NanoClock clock,
			@NonNull LifecycleWorkers workers) {
		this(kind, operations, gracefulTimeout, () -> forcedTimeout, clock,
				workers);
		if (forcedTimeout.isNegative())
			throw new IllegalArgumentException("forcedTimeout must be >= 0");
	}

	BuiltInTransportLifecycleAdapter(@NonNull InternalLifecycleComponentType kind,
			@NonNull Operations operations,
			@NonNull Supplier<@NonNull Duration> gracefulTimeout,
			@NonNull Supplier<@NonNull Duration> forcedTimeout, @NonNull NanoClock clock,
			@NonNull LifecycleWorkers workers) {
		this.kind = requireNonNull(kind);
		this.operations = requireNonNull(operations);
		this.gracefulTimeout = requireNonNull(gracefulTimeout);
		this.forcedTimeout = requireNonNull(forcedTimeout);
		this.clock = requireNonNull(clock);
		this.workers = requireNonNull(workers);
		this.callRunner = new TrackedLifecycleCallRunner(workers);
		this.identity = InternalTransportIdentity.create();
		this.current = new AtomicReference<>();
		this.externalCandidate = new AtomicReference<>();
		this.externalOwnershipClaimed = new AtomicBoolean();
		this.externalStartInvocation = new ThreadLocal<>();
		this.delegatedStartInvocation = new ThreadLocal<>();
	}

	@NonNull
	synchronized Generation beginStart() {
		Generation externalGeneration = this.externalStartInvocation.get();
		if (externalGeneration != null) {
			requireExternallyCoordinated(externalGeneration);
			if (this.current.get() != externalGeneration
					|| !externalGeneration.externallyCommitted)
				throw new IllegalStateException(
						"Externally coordinated transport generation is not committed");
			if (!externalGeneration.transportStartClaimed.compareAndSet(false, true))
				throw new IllegalStateException(
						"Externally coordinated transport start was already claimed");
			return externalGeneration;
		}
		if (this.externalOwnershipClaimed.get())
			throw new IllegalStateException(
					"Built-in transport lifecycle is permanently externally owned");

		Generation previous = this.current.get();
		if (previous != null && !previous.result.isDone())
			throw new IllegalStateException("Built-in transport lifecycle generation is still active");
		if (previous != null && !previous.result.join().isComplete())
			throw new IllegalStateException(
					"Built-in transport with retained termination evidence cannot restart");
		Generation generation = new Generation(this, new DeadlineWaiter(this.clock),
				this.delegatedStartInvocation.get());
		if (!this.current.compareAndSet(previous, generation))
			throw new IllegalStateException("Concurrent built-in transport start is not supported");
		return generation;
	}

	@NonNull
	synchronized Generation newExternallyCoordinatedGeneration(
			@NonNull DeadlineWaiter waiter, @NonNull LifecycleWorkers workers,
			@NonNull Object executionOwnerToken,
			@NonNull Runnable externalShutdownRequested,
			@NonNull Runnable externalUnexpectedTermination) {
		return newExternallyCoordinatedGeneration(waiter, workers,
				executionOwnerToken, externalShutdownRequested,
				externalUnexpectedTermination,
				new InternalControllingEventElection());
	}

	@NonNull
	synchronized Generation newExternallyCoordinatedGeneration(
			@NonNull DeadlineWaiter waiter, @NonNull LifecycleWorkers workers,
			@NonNull Object executionOwnerToken,
			@NonNull Runnable externalShutdownRequested,
			@NonNull Runnable externalUnexpectedTermination,
			@NonNull InternalControllingEventElection ownerEventElection) {
		DeadlineWaiter exactWaiter = requireNonNull(waiter);
		LifecycleWorkers exactWorkers = requireNonNull(workers);
		Object exactExecutionOwnerToken = requireNonNull(executionOwnerToken);
		Runnable exactExternalShutdownRequested = requireNonNull(
				externalShutdownRequested);
		Runnable exactExternalUnexpectedTermination = requireNonNull(
				externalUnexpectedTermination);
		if (this.externalOwnershipClaimed.get())
			throw new IllegalStateException(
					"Built-in transport lifecycle is already externally owned");
		if (this.current.get() != null)
			throw new IllegalStateException(
					"Built-in transport lifecycle was already started outside the external owner");

		Generation generation = new Generation(this, exactWaiter,
				exactWorkers, exactExecutionOwnerToken,
				exactExternalShutdownRequested,
				exactExternalUnexpectedTermination,
				requireNonNull(ownerEventElection));
		if (!this.externalOwnershipClaimed.compareAndSet(false, true))
			throw new IllegalStateException(
					"Built-in transport lifecycle is already externally owned");
		if (!this.externalCandidate.compareAndSet(null, generation))
			throw new IllegalStateException(
					"An externally coordinated transport generation is already pending");
		return generation;
	}

	synchronized void commitExternallyCoordinatedGeneration(
			@NonNull Generation generation) {
		requireExternalCandidate(generation);
		Generation previous = this.current.get();
		validatePreviousGeneration(previous);
		generation.group.commit();
		generation.externallyCommitted = true;
		this.current.set(generation);
		this.externalCandidate.compareAndSet(generation, null);
	}

	void discardExternallyCoordinatedGeneration(
			@NonNull Generation generation) {
		requireExternalCandidate(generation);
		generation.group.discard();
		generation.externallyDiscarded = true;
		this.externalCandidate.compareAndSet(generation, null);
	}

	void runExternallyCoordinatedStart(@NonNull Generation generation,
			@NonNull Runnable startAction) {
		requireExternallyCoordinated(generation);
		requireCurrent(generation);
		if (!generation.externallyCommitted || generation.externallyDiscarded)
			throw new IllegalStateException(
					"Externally coordinated transport generation is not active");
		if (this.externalStartInvocation.get() != null)
			throw new IllegalStateException(
					"Externally coordinated transport start is already active on this thread");

		boolean returned = false;
		this.externalStartInvocation.set(generation);
		try {
			requireNonNull(startAction).run();
			returned = true;
		} finally {
			this.externalStartInvocation.remove();
		}
		if (returned && !generation.transportStartClaimed.get())
			throw new IllegalStateException(
					"Transport start did not consume the externally coordinated generation");
	}

	boolean openExternallyCoordinatedAdmission(
			@NonNull Generation generation) {
		requireExternallyCoordinated(generation);
		requireCurrent(generation);
		if (generation.startupState.get() != GenerationStartupState.READY)
			throw new IllegalStateException(
					"Externally coordinated transport is not ready");
		return generation.admissionFence.open();
	}

	boolean recordExternallyCoordinatedShutdownIntent(
			@NonNull Generation generation) {
		requireExternallyCoordinated(generation);
		requireCurrent(generation);
		return recordExternalShutdownIntent(generation);
	}

	void markReady(@NonNull Generation generation) {
		requireCurrent(generation);
		Optional<InternalTerminationEvent> premature = generation.group.controllingEvent();
		if (premature.isPresent()) {
			generation.startupState.compareAndSet(GenerationStartupState.STARTING,
					GenerationStartupState.FAILED);
			Throwable cause = premature.get().cause().orElse(null);
			if (cause != null)
				throw new PrematureTerminationException(cause);
			throw new IllegalStateException(
					"Built-in transport terminated before readiness");
		}
		if (!generation.startupState.compareAndSet(GenerationStartupState.STARTING,
				GenerationStartupState.READY)) {
			if (generation.startupState.get() == GenerationStartupState.READY)
				throw new IllegalStateException(
						"Built-in transport readiness was already published");
			Throwable startupFailure = generation.startupFailure.get();
			if (startupFailure != null)
				throw new PrematureTerminationException(startupFailure);
			throw new IllegalStateException(
					"Built-in transport shutdown began before readiness");
		}
		// The state CAS is the readiness linearization point.  If shutdown closes
		// the still-pending fence immediately afterward, readiness won but no work
		// is admitted into the concurrently stopping generation.
		if (!generation.externallyCoordinated())
			generation.admissionFence.open();
	}

	void failedStart(@NonNull Generation generation, @NonNull Throwable cause,
			boolean terminationProven) {
		requireCurrent(generation);
		Throwable exactCause = requireNonNull(cause);
		// A synchronous start failure owns rollback. Establish local intent
		// before recording it; an independent failure that already won remains
		// controlling. The enclosing owner observes the throw before delivering
		// shutdown and receiving delegated termination proof.
		generation.group.recordShutdownIntent();
		recordStartupFailure(generation, exactCause);
		if (terminationProven)
			generation.signal.signalTerminated();
		if (generation.externallyCoordinated()
				|| generation.delegatedTerminationSignal() != null)
			return;
		requestShutdown(generation);
		awaitResultUninterruptibly(generation);
	}

	void signalUnexpectedFailure(@NonNull Generation generation,
			@NonNull Throwable cause) {
		if (this.current.get() != generation || generation.result.isDone())
			return;
		// Failure is recorded before any transport-wide lifecycle consequence.
		Throwable exactCause = requireNonNull(cause);
		// Keep the first failure as the member's primary event and retain one
		// bounded competing failure by identity.  recordStartupFailure only moves
		// STARTING to FAILED; after readiness it preserves READY while providing
		// the same bounded evidence behavior for unexpected runtime failures.
		recordStartupFailure(generation, exactCause);
		TransportTerminationSignal delegatedSignal =
				generation.delegatedTerminationSignal();
		if (delegatedSignal != null) {
			delegatedSignal.signalTerminationFailure(exactCause);
			return;
		}
		if (generation.externallyCoordinated())
			return;
		requestShutdown(generation);
	}

	@NonNull
	TransportRuntime delegatedRuntime(@NonNull TransportTerminationSignal signal,
			@NonNull Runnable startAction) {
		return delegatedRuntime(signal, null, startAction);
	}

	@NonNull
	TransportRuntime delegatedRuntime(@NonNull TransportTerminationSignal signal,
			@Nullable Object graphOwnerToken, @NonNull Runnable startAction) {
		return new DelegatedRuntime(this, requireNonNull(signal),
				graphOwnerToken, requireNonNull(startAction));
	}

	private void proveTermination(@NonNull Generation generation) {
		TransportTerminationSignal delegatedSignal =
				requireNonNull(generation).delegatedTerminationSignal();
		if (delegatedSignal != null
				&& generation.runtime.evidenceReleased.compareAndSet(false, true)) {
			try {
				this.operations.releaseTerminatedEvidence();
			} catch (RuntimeException | Error failure) {
				generation.runtime.evidenceReleased.set(false);
				generation.signal.signalTerminationFailure(failure);
				delegatedSignal.signalTerminationFailure(failure);
				throw failure;
			}
		}
		generation.signal.signalTerminated();
		if (delegatedSignal != null)
			delegatedSignal.signalTerminated();
	}

	private void recordStartupFailure(@NonNull Generation generation,
			@NonNull Throwable cause) {
		Throwable exactCause = requireNonNull(cause);
		synchronized (requireNonNull(generation)) {
			generation.startupFailure.compareAndSet(null, exactCause);
			Throwable primary = requireNonNull(generation.startupFailure.get());
			generation.startupState.compareAndSet(GenerationStartupState.STARTING,
					GenerationStartupState.FAILED);
			if (sameInstance(primary, exactCause))
				generation.signal.signalTerminationFailure(primary);
			else
				generation.group.tryRetainFailureBeforeFreeze(
						generation.group.root(), primary, exactCause);
		}
	}

	static final class PrematureTerminationException extends IllegalStateException {
		private PrematureTerminationException(@NonNull Throwable cause) {
			super("Built-in transport terminated before readiness",
					requireNonNull(cause));
		}
	}

	void stop() {
		Generation generation = requestStop();
		awaitStop(generation);
	}

	@Nullable
	Generation requestStop() {
		Generation generation = this.current.get();
		if (generation == null || generation.result.isDone())
			return null;
		if (generation.externallyCoordinated()) {
			if (recordExternalShutdownIntent(generation))
			runOwnerCallback(generation.externalShutdownRequested);
			return generation;
		}
		requestShutdown(generation);
		return generation;
	}

	void awaitStop(@Nullable Generation generation) {
		if (generation != null) {
			requireOwned(generation);
			if (generation.externallyCoordinated())
				LifecycleExecutionContext.requireNonReentrantWait(
						generation.group.executionOwnerToken());
			awaitResultUninterruptibly(generation);
		}
	}

	@NonNull
	Optional<@NonNull Throwable> finalizeExternallyCoordinatedEvidence(
			@NonNull Generation generation,
			@NonNull InternalLifecycleComponentShutdownResult participantResult) {
		requireExternallyCoordinated(generation);
		requireCurrent(generation);
		InternalLifecycleComponentShutdownResult exactParticipant =
				requireNonNull(participantResult);
		if (exactParticipant.kind() != this.kind)
			throw new IllegalArgumentException(
					"Externally coordinated participant result kind does not match adapter");

		synchronized (generation) {
			if (generation.finalizedParticipantResult != null) {
				if (generation.finalizedParticipantResult != exactParticipant)
					throw new IllegalStateException(
							"Externally coordinated evidence was already finalized for another result");
				return Optional.empty();
			}

			if (participantTerminationIsProven(exactParticipant)) {
				if (generation.runtime.evidenceReleased.compareAndSet(false, true)) {
					try {
						this.operations.releaseTerminatedEvidence();
					} catch (Throwable releaseFailure) {
						generation.runtime.evidenceReleased.set(false);
						generation.signal.signalTerminationFailure(releaseFailure);
						return Optional.of(releaseFailure);
					}
				}
			} else {
				retainIncompleteParticipant(generation, exactParticipant);
			}
			generation.finalizedParticipantResult = exactParticipant;
			return Optional.empty();
		}
	}

	void publishExternallyCoordinatedResult(@NonNull Generation generation,
			@NonNull InternalShutdownResult exactResult) {
		requireExternallyCoordinated(generation);
		requireCurrent(generation);
		InternalShutdownResult result = requireNonNull(exactResult);
		InternalLifecycleComponentShutdownResult participant = result
				.participantResult(this.kind)
				.orElseThrow(() -> new IllegalArgumentException(
						"Externally coordinated result is missing adapter participant"));
		if (generation.finalizedParticipantResult != participant)
			throw new IllegalStateException(
					"Externally coordinated evidence must be finalized before result publication");
		completeExternallyCoordinatedResult(generation, result);
	}

	/** Owner-only last resort: core publication must release transport waiters. */
	void publishExternallyCoordinatedOwnerResultAfterFailure(
			@NonNull Generation generation,
			@NonNull InternalShutdownResult exactResult) {
		requireExternallyCoordinated(generation);
		completeExternallyCoordinatedResult(generation,
				requireNonNull(exactResult));
	}

	private void completeExternallyCoordinatedResult(
			@NonNull Generation generation,
			@NonNull InternalShutdownResult result) {
		if (generation.resultPublicationClaimed.compareAndSet(false, true)) {
			generation.result.complete(result);
			return;
		}
		if (!generation.result.isDone() || generation.result.join() != result)
			throw new IllegalStateException(
					"A different externally coordinated result was already published");
	}

	@NonNull
	Optional<AdmissionFence.@NonNull Admission> tryAdmit(@NonNull Generation generation) {
		requireNonNull(generation);
		if (this.current.get() != generation || generation.result.isDone())
			return Optional.empty();
		return generation.admissionFence.tryAdmit();
	}

	boolean admissionOpen(@NonNull Generation generation) {
		requireNonNull(generation);
		return this.current.get() == generation && !generation.result.isDone()
				&& generation.admissionFence.isOpen();
	}

	boolean shutdownRequested(@NonNull Generation generation) {
		requireNonNull(generation);
		return this.current.get() != generation || generation.result.isDone()
				|| generation.shutdownClaimed.get();
	}

	private void awaitResultUninterruptibly(@NonNull Generation generation) {
		boolean interrupted = false;
		for (;;) {
			try {
				generation.result.get();
				break;
			} catch (InterruptedException exception) {
				interrupted = true;
			} catch (java.util.concurrent.ExecutionException exception) {
				break;
			}
		}
		if (interrupted)
			Thread.currentThread().interrupt();
	}

	@NonNull
	InternalTransportIdentity identity() {
		return this.identity;
	}

	@NonNull
	Optional<@NonNull InternalShutdownResult> result() {
		Generation generation = this.current.get();
		return generation == null ? Optional.empty() : result(generation);
	}

	@NonNull
	Optional<@NonNull InternalShutdownResult> result(@NonNull Generation generation) {
		requireOwned(generation);
		return !generation.result.isDone()
				? Optional.empty() : Optional.of(generation.result.join());
	}

	@NonNull
	Optional<@NonNull Generation> generation() {
		return Optional.ofNullable(this.current.get());
	}

	/** Marks inline transport callbacks whose return can be needed for termination. */
	LifecycleExecutionContext.@Nullable Scope enterCallbackExecution() {
		Generation generation = this.current.get();
		return generation == null ? null : generation.enterExecutionScope();
	}

	void runCallback(@NonNull Runnable callback) {
		try (LifecycleExecutionContext.Scope ignored = enterCallbackExecution()) {
			requireNonNull(callback).run();
		}
	}

	boolean shutdownInProgress() {
		Generation generation = this.current.get();
		return generation != null && generation.shutdownClaimed.get()
				&& !generation.result.isDone();
	}

	@NonNull
	List<@NonNull InternalTerminationEvent> terminationEvents(@NonNull Generation generation) {
		requireCurrent(generation);
		return generation.group.primaryEventsInSequence();
	}

	@NonNull
	Optional<@NonNull LifecycleRetentionSummary> retentionSummary() {
		Generation generation = this.current.get();
		return generation == null || generation.retentionAnchor == null
				? Optional.empty()
				: Optional.of(LifecycleRetentionDiagnostics.read(generation.retentionAnchor));
	}

	private void requestShutdown(@NonNull Generation generation) {
		if (generation.externallyCoordinated())
			throw new IllegalStateException(
					"Externally coordinated shutdown belongs to the Soklet owner");
		if (!generation.shutdownClaimed.compareAndSet(false, true))
			return;
		generation.startupState.compareAndSet(GenerationStartupState.STARTING,
				GenerationStartupState.FAILED);
		// Publish/fence intent on the caller before the coordinator can be
		// delayed by scheduling.  Unexpected-failure callers deliberately record
		// their event first, so the group-local ordering remains authoritative.
		generation.group.recordShutdownIntent();
		long intentNanos = this.clock.nanoTime();
		Duration grace = requireNonNull(this.gracefulTimeout.get(), "gracefulTimeout.get()");
		Duration force = requireNonNull(this.forcedTimeout.get(),
				"forcedTimeout.get()");
		if (grace.isNegative())
			throw new IllegalStateException("gracefulTimeout must be >= 0");
		if (force.isNegative())
			throw new IllegalStateException("forcedTimeout must be >= 0");
		generation.gracefulDeadlineNanos = LifecycleDeadlines.after(intentNanos, grace);
		generation.forcedDeadlineNanos = LifecycleDeadlines.after(
				generation.gracefulDeadlineNanos, force);
		AtomicReference<InternalShutdownResult> coordinatedResult =
				new AtomicReference<>();
		try {
			this.workers.start(LifecycleWorkers.Role.COORDINATOR,
					"built-in-" + this.kind.name().toLowerCase(Locale.ROOT)
							+ "-lifecycle-coordinator",
					() -> coordinatedResult.set(coordinate(generation)),
					() -> {
						InternalShutdownResult result = coordinatedResult.get();
						if (result == null) {
							IllegalStateException failure = new IllegalStateException(
									"Built-in lifecycle coordination produced no result");
							generation.signal.signalTerminationFailure(failure);
							result = coordinationFailureResult(generation, failure);
						}
						publishResult(generation, result);
					});
		} catch (RuntimeException | Error launchFailure) {
			if (generation.result.isDone())
				return;
			generation.signal.signalTerminationFailure(launchFailure);
			publishResult(generation,
					coordinationFailureResult(generation, launchFailure));
		}
	}

	@NonNull
	private InternalShutdownResult coordinate(@NonNull Generation generation) {
		try {
			InternalLifecycleCoordinator coordinator = new InternalLifecycleCoordinator(
					this.clock, generation.waiter, this.callRunner);
			InternalShutdownResult result = coordinator.shutdown(
					ListSupport.participants(generation),
					generation.gracefulDeadlineNanos, generation.forcedDeadlineNanos);
			InternalStartupDisposition startupDisposition =
					generation.startupState.get() == GenerationStartupState.READY
							? InternalStartupDisposition.READY
							: InternalStartupDisposition.FAILED;
			return new InternalShutdownResult(result.disposition(), startupDisposition,
					result.participantResults());
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			generation.signal.signalTerminationFailure(exception);
			return coordinationFailureResult(generation, exception);
		} catch (RuntimeException | Error failure) {
			generation.signal.signalTerminationFailure(failure);
			return coordinationFailureResult(generation, failure);
		}
	}

	@NonNull
	private InternalShutdownResult coordinationFailureResult(
			@NonNull Generation generation, @NonNull Throwable failure) {
		Set<InternalResidualActivityType> residual = generation.residualActivity.snapshot();
		InternalLifecycleComponentShutdownResult participant =
				new InternalLifecycleComponentShutdownResult(this.kind,
						InternalLifecycleComponentShutdownDisposition.TERMINATION_UNKNOWN,
						coordinationFailures(generation, failure), residual);
		InternalStartupDisposition startupDisposition =
				generation.startupState.get() == GenerationStartupState.READY
						? InternalStartupDisposition.READY
						: InternalStartupDisposition.FAILED;
		return new InternalShutdownResultAggregator().aggregate(startupDisposition,
				ListSupport.participants(participant));
	}

	@NonNull
	private List<@NonNull Throwable> coordinationFailures(
			@NonNull Generation generation, @NonNull Throwable failure) {
		List<Throwable> failures = new ArrayList<>(generation.group
				.primaryEventsInSequence().stream()
				.flatMap(event -> event.cause().stream())
				.toList());
		if (failures.stream().noneMatch(candidate -> sameInstance(candidate, failure)))
			failures.add(failure);
		return List.copyOf(failures);
	}

	private void publishResult(@NonNull Generation generation,
			@NonNull InternalShutdownResult result) {
		if (!generation.resultPublicationClaimed.compareAndSet(false, true))
			return;
		InternalShutdownResult publishedResult = requireNonNull(result);
		if (publishedResult.isComplete()
				&& generation.runtime.evidenceReleased.compareAndSet(false, true)) {
			try {
				this.operations.releaseTerminatedEvidence();
			} catch (Throwable releaseFailure) {
				generation.runtime.evidenceReleased.set(false);
				generation.signal.signalTerminationFailure(releaseFailure);
				publishedResult = coordinationFailureResult(generation,
						releaseFailure);
			}
		}
		if (!publishedResult.isComplete())
			retainIncompleteResult(generation, publishedResult);
		generation.result.complete(publishedResult);
	}

	private void retainIncompleteResult(@NonNull Generation generation,
			@NonNull InternalShutdownResult result) {
		InternalLifecycleComponentShutdownResult participant = requireNonNull(result)
				.participantResult(this.kind).orElse(null);
		if (participant == null)
			participant = new InternalLifecycleComponentShutdownResult(this.kind,
					InternalLifecycleComponentShutdownDisposition.TERMINATION_UNKNOWN,
					List.of(), Set.of());
		retainIncompleteParticipant(generation, participant);
	}

	private void retainIncompleteParticipant(@NonNull Generation generation,
			@NonNull InternalLifecycleComponentShutdownResult participant) {
		Set<InternalResidualActivityType> residual = requireNonNull(participant)
				.residualActivity();
		EnumMap<InternalResidualActivityType, Integer> counts =
				new EnumMap<>(InternalResidualActivityType.class);
		for (InternalResidualActivityType kind : residual)
			counts.put(kind, 1);
		generation.retentionAnchor = new LifecycleRetentionAnchor(generation,
				counts, "Built-in " + this.kind
						+ " transport retained because termination was not proven");
	}

	private boolean recordExternalShutdownIntent(@NonNull Generation generation) {
		boolean first = generation.shutdownClaimed.compareAndSet(false, true);
		generation.startupState.compareAndSet(GenerationStartupState.STARTING,
				GenerationStartupState.FAILED);
		generation.group.recordShutdownIntent();
		return first;
	}

	private static boolean participantTerminationIsProven(
			@NonNull InternalLifecycleComponentShutdownResult result) {
		return switch (requireNonNull(result).disposition()) {
			case NOT_STARTED, GRACEFUL_TERMINATION, FORCED_TERMINATION,
					UNEXPECTED_TERMINATION -> true;
			case RESIDUAL_ACTIVITY, TERMINATION_UNKNOWN -> false;
		};
	}

	private static void runOwnerCallback(@NonNull Runnable callback) {
		try {
			requireNonNull(callback).run();
		} catch (Throwable ignored) {
			// Owner callbacks are lifecycle consequences, not failure evidence.
		}
	}

	private void requireCurrent(@NonNull Generation generation) {
		requireOwned(generation);
		if (this.current.get() != generation)
			throw new IllegalStateException("Stale built-in transport lifecycle generation");
	}

	private void requireOwned(@NonNull Generation generation) {
		if (requireNonNull(generation).owner != this)
			throw new IllegalStateException("Foreign built-in transport lifecycle generation");
	}

	private void requireExternallyCoordinated(@NonNull Generation generation) {
		requireOwned(generation);
		if (!generation.externallyCoordinated())
			throw new IllegalStateException(
					"Built-in transport lifecycle generation is not externally coordinated");
	}

	private void requireExternalCandidate(@NonNull Generation generation) {
		requireExternallyCoordinated(generation);
		if (this.externalCandidate.get() != generation)
			throw new IllegalStateException(
					"Externally coordinated transport generation is not pending");
	}

	private void validatePreviousGeneration(@Nullable Generation previous) {
		if (previous != null && !previous.result.isDone())
			throw new IllegalStateException(
					"Built-in transport lifecycle generation is still active");
		if (previous != null && !previous.result.join().isComplete())
			throw new IllegalStateException(
					"Built-in transport with retained termination evidence cannot restart");
	}

	/** Avoid generic varargs arrays and keep package-private call sites concise. */
	private static final class ListSupport {
		private ListSupport() {
		}

		@NonNull
		static List<@NonNull InternalLifecycleComponentShutdownResult> participants(
				@NonNull InternalLifecycleComponentShutdownResult result) {
			return java.util.List.of(result);
		}

		@NonNull
		static List<InternalLifecycleCoordinator.@NonNull Participant> participants(
				InternalLifecycleCoordinator.@NonNull Participant participant) {
			return java.util.List.of(participant);
		}
	}
}
