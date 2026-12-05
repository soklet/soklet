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
import java.lang.reflect.Type;

/**
 * Contract for converting objects from one type to another.
 * <p>
 * For example, you might have a {@code ValueConverter<String, List<Integer>>} which converts
 * text like {@code "1,2,3"} to a list of numbers.
 * <p>
 * Generic type inference follows parameterized superclasses and interfaces,
 * including intermediate generic base classes. A concrete converter must still
 * resolve both {@code F} and {@code T}; unresolved runtime type variables cause
 * construction to fail with an {@link IllegalStateException}.
 * <p>
 * Value conversion is documented in detail at <a href="https://www.soklet.com/docs/value-conversions">https://www.soklet.com/docs/value-conversions</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface ValueConverter<F, T> {
	/**
	 * Converts {@code from} to an instance of {@code T}.
	 * <p>
	 * During request binding, a {@link com.soklet.exception.BadRequestException} thrown here reaches the response
	 * marshaler's throwable handler unchanged, and the default handler returns HTTP 400. With the default handler, any
	 * other exception returns HTTP 500. The default lifecycle observer prints a {@code BadRequestException}'s message
	 * and cause chain, so keep submitted values out of the message and don't attach the parser exception as its cause.
	 *
	 * @param from the value from which to convert. May be {@code null}
	 * @return the converted value, an intentional empty result, or a rejection describing the expected format.
	 *         Unexpected implementation failures propagate to the caller.
	 */
	@NonNull
	ValueConversionResult<@NonNull T> convert(@Nullable F from);

	/**
	 * The 'converting from' type.
	 *
	 * @return the type represented by {@code F}
	 */
	@NonNull
	Type getFromType();

	/**
	 * The 'converting to' type.
	 *
	 * @return the type represented by {@code T}
	 */
	@NonNull
	Type getToType();
}
