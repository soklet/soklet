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

import com.soklet.internal.util.GenericTypes;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.Map;

import static com.soklet.Utilities.trimAggressivelyToNull;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Convenience superclass which provides default implementations of {@link ValueConverter} methods.
 *
 * <p>
 * <strong>Thread safety:</strong> The base implementation is threadsafe. Subclasses must preserve this contract.
 * This extendable base documents its contract without an inherited jsr305 annotation,
 * so subclasses can be compiled with the Soklet annotation processor alone.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
public abstract class AbstractValueConverter<F, T> implements ValueConverter<F, T> {
	@NonNull
	private final Type fromType;
	@NonNull
	private final Type toType;

	/**
	 * Supports subclasses that have both 'from' and 'to' generic types.
	 */
	public AbstractValueConverter() {
		var bindings = GenericTypes.bindingsFor(getClass(), ValueConverter.class);
		TypeVariable<?>[] parameters = ValueConverter.class.getTypeParameters();
		this.fromType = resolvedType(parameters[0], bindings);
		this.toType = resolvedType(parameters[1], bindings);
	}

	/**
	 * Uses the supplied source type and infers the target type from the subclass.
	 *
	 * @param fromType an explicitly-provided 'from' type
	 */
	public AbstractValueConverter(@NonNull Type fromType) {
		this.fromType = requireNonNull(fromType);
		var bindings = GenericTypes.bindingsFor(getClass(), ValueConverter.class);
		this.toType = resolvedType(ValueConverter.class.getTypeParameters()[1], bindings);
	}

	/*
	 * Internal escape hatch for framework converters whose intentionally erased
	 * types cannot be recovered from a concrete subclass. Keeping this
	 * package-private prevents application converters from bypassing the
	 * hierarchy validation performed by the public constructors.
	 */
	AbstractValueConverter(@NonNull Type fromType, @NonNull Type toType) {
		this.fromType = requireNonNull(fromType);
		this.toType = requireNonNull(toType);
	}

	@NonNull
	@Override
	@SuppressWarnings("unchecked")
	public final ValueConversionResult<@NonNull T> convert(@Nullable F from) {
		// Special handling for String types
		if (from instanceof String && shouldTrimFromValues())
			from = (F) trimAggressivelyToNull((String) from);

		return requireNonNull(performConversion(from), "Value converter returned null.");
	}

	@NonNull
	protected Boolean shouldTrimFromValues() {
		return true;
	}

	/**
	 * Converts the supplied value. Return {@link ValueConversionResult#invalid(String)} for a recognized parsing failure
	 * and {@link ValueConversionResult#empty()} for deliberate absence. During request binding, an unexpected
	 * converter exception produces HTTP 500. Lifecycle observers receive it as the cause of the logged exception, and
	 * its message may contain the submitted value.
	 * <p>
	 * A {@link com.soklet.exception.BadRequestException} thrown by a converter reaches the response marshaler's
	 * throwable handler unchanged, and the default handler returns HTTP 400. The default lifecycle observer prints its
	 * message and cause chain, so keep submitted values out of the message and don't attach the parser exception as
	 * its cause.
	 *
	 * @param from the instance we are converting from
	 * @return the converted value, an intentional empty result, or an explicit rejection
	 */
	@NonNull
	public abstract ValueConversionResult<@NonNull T> performConversion(@Nullable F from);

	@Override
	@NonNull
	public Type getFromType() {
		return this.fromType;
	}

	@Override
	@NonNull
	public Type getToType() {
		return this.toType;
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{fromType=%s, toType=%s}", getClass().getSimpleName(), getFromType(), getToType());
	}

	@NonNull
	private Type resolvedType(@NonNull TypeVariable<?> parameter,
			@NonNull Map<@NonNull TypeVariable<?>, @NonNull Type> bindings) {
		Type type = GenericTypes.resolve(parameter, bindings);
		if (GenericTypes.containsUnresolvedTypeVariable(type))
			throw new IllegalStateException(format("Unable to extract generic %s type information from %s",
					ValueConverter.class.getSimpleName(), getClass().getName()));
		return type;
	}
}
