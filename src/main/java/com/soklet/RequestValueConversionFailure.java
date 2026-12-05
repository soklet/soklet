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

import com.soklet.converter.ValueConversionResult;
import com.soklet.converter.ValueConverter;
import com.soklet.exception.BadRequestException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Parameter;

import static java.util.Objects.requireNonNull;

/** An unexpected failure at the request-to-value conversion boundary. */
final class RequestValueConversionFailure extends IllegalArgumentException {
	private static final long serialVersionUID = 1L;

	private RequestValueConversionFailure(@NonNull ValueConverter<?, ?> converter, @NonNull Parameter parameter, @NonNull Throwable cause) {
		super("Value converter " + converter.getClass().getName() + " failed for parameter '" + parameter.getName()
				+ "' on " + parameter.getDeclaringExecutable() + " (" + cause.getClass().getName()
				+ "). Return ValueConversionResult.invalid(...) for expected input errors.", cause);
	}

	static <F, T> @NonNull ValueConversionResult<@NonNull T> convert(@NonNull ValueConverter<F, T> converter, @Nullable F value, @NonNull Parameter parameter) {
		try {
			return requireNonNull(converter.convert(value), "Value converter returned null.");
		} catch (BadRequestException deliberateClientError) {
			// A converter that deliberately signals HTTP 400 keeps that contract: the exception reaches the
			// throwable handler unchanged, so handlers and observers see the application's own exception.
			throw deliberateClientError;
		} catch (Exception | AssertionError failure) {
			throw new RequestValueConversionFailure(converter, parameter, failure);
		}
	}
}
