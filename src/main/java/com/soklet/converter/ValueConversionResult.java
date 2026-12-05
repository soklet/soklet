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

package com.soklet.converter;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;

import static java.util.Objects.requireNonNull;

/**
 * The outcome of converting an input value. Callers can distinguish a converted
 * value, an intentionally empty result, and input outside the converter's domain.
 * The result is immutable. A converted value retains its own thread-safety contract.
 * This is a closed domain; exhaustive switches are supported, and any new alternative requires an explicit reviewed contract amendment.
 *
 * @param <T> the target value type
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface ValueConversionResult<T> {
	/**
	 * Creates a successful conversion.
	 * @param value the converted value
	 * @param <T> the target value type
	 * @return the successful result
	 */
	@NonNull
	static <T> Converted<T> converted(@NonNull T value) {
		return new Converted<>(value);
	}

	/**
	 * Indicates that the converter intentionally produced no value.
	 * @param <T> the target value type
	 * @return the empty result
	 */
	@NonNull
	@SuppressWarnings("unchecked")
	static <T> Empty<T> empty() {
		return (Empty<T>) Empty.INSTANCE;
	}

	/**
	 * Rejects an input outside the converter's domain.
	 * @param reason a nonblank, application-authored description of the expected format.
	 *               Keep request values and parser exception messages out of this description.
	 * @param <T> the target value type
	 * @return the rejected result
	 */
	@NonNull
	static <T> Invalid<T> invalid(@NonNull String reason) {
		return new Invalid<>(reason);
	}

	/**
	 * A successful conversion.
	 * @param <T> the target value type
	 */
	@ThreadSafe
	final class Converted<T> implements ValueConversionResult<T> {
		@NonNull
		private final T value;

		private Converted(@NonNull T value) {
			this.value = requireNonNull(value);
		}

		/** @return the converted value */
		@NonNull
		public T getValue() {
			return this.value;
		}

		@Override
		public boolean equals(@Nullable Object other) {
			return this == other || other instanceof Converted<?> result && this.value.equals(result.value);
		}

		@Override
		public int hashCode() {
			return this.value.hashCode();
		}

		@Override
		@NonNull
		public String toString() {
			return "Converted";
		}
	}

	/**
	 * A conversion that produced no value. The caller decides whether a value is required.
	 * @param <T> the target value type
	 */
	@ThreadSafe
	final class Empty<T> implements ValueConversionResult<T> {
		@NonNull
		private static final Empty<?> INSTANCE = new Empty<>();

		private Empty() {}
	}

	/**
	 * A rejected input. The standard HTTP binding uses a source-specific client error.
	 * @param <T> the target value type
	 */
	@ThreadSafe
	final class Invalid<T> implements ValueConversionResult<T> {
		@NonNull
		private final String reason;

		private Invalid(@NonNull String reason) {
			this.reason = requireNonNull(reason);
			if (reason.isBlank())
				throw new IllegalArgumentException("A conversion rejection requires a reason.");
		}

		/** @return the converter's description of the expected format */
		@NonNull
		public String getReason() {
			return this.reason;
		}

		@Override
		public boolean equals(@Nullable Object other) {
			return this == other || other instanceof Invalid<?> result && this.reason.equals(result.reason);
		}

		@Override
		public int hashCode() {
			return this.reason.hashCode();
		}

		@Override
		@NonNull
		public String toString() {
			return "Invalid";
		}
	}
}
