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

package com.soklet.internal.streaming;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;

import static com.soklet.internal.ObjectIdentity.sameInstance;

/** Identifies independent producer failures after a competing stream termination. */
public final class StreamProducerFailures {
	private StreamProducerFailures() {}

	/** A bounded scan can prove routine unwinding, identify an independent failure, or do neither. */
	record Evidence(@Nullable Throwable independentFailure, boolean routineExit) {
		private static final @NonNull Evidence ROUTINE = new Evidence(null, true);
		private static final @NonNull Evidence INCONCLUSIVE = new Evidence(null, false);
	}

	@Nullable
	public static Throwable competingFailure(@NonNull Throwable throwable, @Nullable Throwable electedCause,
			@NonNull Class<? extends @NonNull Throwable> cancelationExceptionType) {
		return inspect(throwable, electedCause, cancelationExceptionType).independentFailure();
	}

	@NonNull
	static Evidence inspect(@NonNull Throwable throwable, @Nullable Throwable electedCause,
			@NonNull Class<? extends @NonNull Throwable> cancelationExceptionType) {
		if (throwable instanceof VirtualMachineError) return new Evidence(throwable, false);
		IdentityHashMap<Throwable, Boolean> examined = new IdentityHashMap<>();
		ArrayDeque<Throwable> pending = new ArrayDeque<>();
		pending.add(throwable);
		int remaining = 64;
		while (!pending.isEmpty()) {
			Throwable current = pending.removeFirst();
			if (examined.containsKey(current)) continue;
			IdentityHashMap<Throwable, Boolean> chain = new IdentityHashMap<>();
			boolean routine = false;
			for (Throwable cause = current; cause != null && chain.put(cause, Boolean.TRUE) == null; cause = cause.getCause()) {
				if (remaining-- <= 0) return Evidence.INCONCLUSIVE;
				if (examined.containsKey(cause)) {
					routine = true;
					break;
				}
				// A try-with-resources close error can be suppressed on the elected cause or on
				// any wrapper above it. Each enqueue and cause traversal consumes the same budget.
				for (Throwable suppressed : cause.getSuppressed()) {
					if (remaining-- <= 0) return Evidence.INCONCLUSIVE;
					if (!examined.containsKey(suppressed)) pending.addLast(suppressed);
				}
				if (isRoutineCancelation(cause, electedCause, cancelationExceptionType)) {
					routine = true;
					break;
				}
			}
			if (!routine) return new Evidence(current, false);
			examined.putAll(chain);
		}
		return Evidence.ROUTINE;
	}

	private static boolean isRoutineCancelation(@NonNull Throwable cause, @Nullable Throwable electedCause,
			@NonNull Class<? extends @NonNull Throwable> cancelationExceptionType) {
		// SocketTimeoutException is also an InterruptedIOException, but a backend timeout
		// can occur independently, even on a producer that was asked to stop.
		return sameInstance(cause, electedCause) || cause instanceof InterruptedException
				|| (cause instanceof java.io.InterruptedIOException && !(cause instanceof java.net.SocketTimeoutException))
				|| cause instanceof java.nio.channels.ClosedByInterruptException
				|| isInterruptedClassicSocketOperation(cause)
				|| cancelationExceptionType.isInstance(cause);
	}

	private static boolean isInterruptedClassicSocketOperation(@NonNull Throwable cause) {
		if (!(cause instanceof java.net.SocketException) || !Thread.currentThread().isInterrupted())
			return false;
		// On virtual threads the JDK Socket facade translates its interrupted IO
		// into a SocketException without preserving the InterruptedIOException.
		// Recognize that throwing boundary, not OS text or arbitrary socket failures.
		StackTraceElement[] frames = cause.getStackTrace();
		if (frames.length == 0)
			return false;
		StackTraceElement origin = frames[0];
		// Unlike the stream facades, connect also throws unrelated socket errors
		// from these methods. Require the JDK's own interruption translation, not
		// arbitrary OS error text, before treating that connect failure as routine.
		if ("java.base".equals(origin.getModuleName()) && origin.getMethodName().equals("connect")
				&& "Closed by interrupt".equals(cause.getMessage())
				&& (origin.getClassName().equals("java.net.Socket")
						|| origin.getClassName().equals("sun.nio.ch.NioSocketImpl")))
			return true;
		return (origin.getClassName().equals("java.net.Socket$SocketInputStream")
				&& (origin.getMethodName().equals("read") || origin.getMethodName().equals("implRead")))
				|| (origin.getClassName().equals("java.net.Socket$SocketOutputStream")
					&& (origin.getMethodName().equals("write") || origin.getMethodName().equals("implWrite")));
	}
}
