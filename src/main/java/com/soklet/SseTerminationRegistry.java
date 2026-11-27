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

import com.soklet.internal.streaming.ManagedSseLifecycle;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

/**
 * Orders termination scans against the transition from unresolved handshake to accepted stream.
 */
@ThreadSafe
final class SseTerminationRegistry {
	private final @NonNull Object lock = new Object();
	private final @NonNull Consumer<@NonNull LogEvent> logger;

	// Guarded by lock. Handshakes keep their entry order across removals.
	private long sequence;
	private final @NonNull LinkedHashSet<@NonNull Handshake> unpublished = new LinkedHashSet<>();
	private final @NonNull ArrayDeque<@NonNull Rule> retainedRules = new ArrayDeque<>();
	private final @NonNull IdentityHashMap<@NonNull SseConnection, @NonNull Target> accepted = new IdentityHashMap<>();

	SseTerminationRegistry(@NonNull Consumer<@NonNull LogEvent> logger) {
		this.logger = requireNonNull(logger);
	}

	@NonNull
	Handshake beginHandshake() {
		synchronized (this.lock) {
			Handshake handshake = new Handshake(this.sequence);
			this.unpublished.add(handshake);
			return handshake;
		}
	}

	long terminateConnections(@NonNull Predicate<? super @NonNull SseConnection> predicate) {
		requireNonNull(predicate);
		List<Target> targets;
		synchronized (this.lock) {
			long cutoff = ++this.sequence;
			if (!this.unpublished.isEmpty())
				this.retainedRules.addLast(new Rule(cutoff, predicate));
			targets = List.copyOf(this.accepted.values());
		}
		return terminate(targets, predicate);
	}

	void remove(@NonNull SseConnection connection) {
		synchronized (this.lock) {
			Target target = this.accepted.remove(connection);
			if (target != null)
				target.deferred = List.of();
		}
	}

	private long terminate(@NonNull List<@NonNull Target> targets,
			@NonNull Predicate<? super @NonNull SseConnection> predicate) {
		long terminated = 0L;
		long predicateFailures = 0L;
		@Nullable Throwable firstFailure = null;
		for (Target target : targets) {
			if (!target.lifecycle.isOpen())
				continue;
			boolean selected;
			try {
				selected = predicate.test(target.connection);
			} catch (Throwable failure) {
				selected = true;
				predicateFailures++;
				if (firstFailure == null)
					firstFailure = failure;
			}
			if (selected && target.lifecycle.terminate(StreamTerminationReason.APPLICATION_CANCELED, null))
				terminated++;
		}
		// Like broadcast generation failures, report the original cause without rendering client contexts.
		if (firstFailure != null)
			this.logger.accept(LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR,
					"SSE termination predicate failed for %d connection(s)".formatted(predicateFailures))
					.throwable(firstFailure).build());
		return terminated;
	}

	// Caller holds lock. A rule predating the oldest unpublished handshake can no longer be replayed.
	private void retire(@NonNull Handshake handshake) {
		if (!this.unpublished.remove(handshake))
			return;
		if (this.unpublished.isEmpty()) {
			this.retainedRules.clear();
			return;
		}
		long oldest = this.unpublished.getFirst().sequence;
		while (!this.retainedRules.isEmpty() && this.retainedRules.getFirst().cutoff() <= oldest)
			this.retainedRules.removeFirst();
	}

	final class Handshake implements AutoCloseable {
		private final long sequence;

		private Handshake(long sequence) {
			this.sequence = sequence;
		}

		/** Publishes the stream now. Run the returned work after request handling and before initialization. */
		@NonNull Runnable accept(@NonNull SseConnection connection, @NonNull ManagedSseLifecycle lifecycle) {
			Target target = new Target(requireNonNull(connection), requireNonNull(lifecycle));
			synchronized (SseTerminationRegistry.this.lock) {
				// The peer or shutdown can close the stream before its head writer publishes it.
				if (lifecycle.isOpen()) {
					if (!unpublished.contains(this))
						throw new IllegalStateException("The SSE handshake is already resolved");
					// If termination races this check, the close hook removes this entry under the same lock.
					accepted.put(connection, target);
					// Stop at the first older cutoff, then replay the matching suffix in call order.
					if (!retainedRules.isEmpty() && retainedRules.getLast().cutoff() > this.sequence)
						target.deferred = retainedRules.reversed().stream()
								.takeWhile(rule -> rule.cutoff() > this.sequence).toList().reversed();
				}
				retire(this);
				return target.deferred.isEmpty() ? () -> {} : target;
			}
		}

		@Override
		public void close() {
			synchronized (SseTerminationRegistry.this.lock) {
				retire(this);
			}
		}
	}

	private record Rule(long cutoff, @NonNull Predicate<? super @NonNull SseConnection> predicate) {}

	private final class Target implements Runnable {
		private final @NonNull SseConnection connection;
		private final @NonNull ManagedSseLifecycle lifecycle;
		// Guarded by the registry lock, including removal while the request is still returning.
		private @NonNull List<@NonNull Rule> deferred = List.of();

		private Target(@NonNull SseConnection connection, @NonNull ManagedSseLifecycle lifecycle) {
			this.connection = connection;
			this.lifecycle = lifecycle;
		}

		@Override
		public void run() {
			List<Rule> rules;
			synchronized (lock) {
				rules = this.deferred;
				this.deferred = List.of();
			}
			List<Target> targets = List.of(this);
			for (Rule rule : rules) {
				if (!this.lifecycle.isOpen())
					break;
				terminate(targets, rule.predicate());
			}
		}
	}
}
