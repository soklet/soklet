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

package com.soklet.internal.util;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Array;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import static java.util.Objects.requireNonNull;

/** Generic substitutions along a receiver's superclass and interface hierarchy. */
public final class GenericTypes {
	private GenericTypes() {}

	public static @NonNull Map<@NonNull TypeVariable<?>, @NonNull Type> bindingsFor(@NonNull Class<?> receiver, @NonNull Class<?> declaration) {
		if (receiver == declaration || !declaration.isAssignableFrom(receiver))
			return Map.of();

		Map<TypeVariable<?>, Type> bindings = new LinkedHashMap<>();
		Class<?> current = receiver;
		while (current != declaration) {
			Type parent = current.getGenericSuperclass();
			if (parent == null || !declaration.isAssignableFrom(erasure(parent))) {
				for (Type candidate : current.getGenericInterfaces()) {
					if (declaration.isAssignableFrom(erasure(candidate))) {
						parent = candidate;
						break;
					}
				}
			}
			if (parent == null)
				return Map.of();
			if (parent instanceof ParameterizedType parameterized)
				bindArguments(parameterized, bindings);
			current = erasure(parent);
		}
		return Map.copyOf(bindings);
	}

	public static @NonNull Class<?> erasure(@NonNull Type type) {
		return erasure(type, Map.of());
	}

	/** Erases a signature in a receiver's scope, including method variables bounded by class variables. */
	public static @NonNull Class<?> erasure(@NonNull Type type, @NonNull Map<@NonNull TypeVariable<?>, @NonNull Type> bindings) {
		if (type instanceof Class<?> raw)
			return raw;
		if (type instanceof ParameterizedType parameterized)
			return (Class<?>) parameterized.getRawType();
		if (type instanceof GenericArrayType array)
			return erasure(array.getGenericComponentType(), bindings).arrayType();
		if (type instanceof TypeVariable<?> variable) {
			Type bound = bindings.get(variable);
			// A substituted argument is already in the receiver's scope.
			return bound != null && !variable.equals(bound) ? erasure(bound) : erasure(variable.getBounds()[0], bindings);
		}
		if (type instanceof WildcardType wildcard)
			return erasure(wildcard.getUpperBounds()[0], bindings);
		throw new IllegalArgumentException("Cannot determine the raw class of " + type.getTypeName());
	}

	private static void bindArguments(@NonNull ParameterizedType type, @NonNull Map<@NonNull TypeVariable<?>, @NonNull Type> bindings) {
		TypeVariable<?>[] variables = ((Class<?>) type.getRawType()).getTypeParameters();
		Type[] arguments = resolve(type.getActualTypeArguments(), bindings);
		if (type.getOwnerType() instanceof ParameterizedType owner)
			bindArguments(owner, bindings);
		for (int index = 0; index < variables.length; index++)
			bindings.put(variables[index], arguments[index]);
	}

	@NonNull
	public static Type resolve(@NonNull Type type,
			@NonNull Map<@NonNull TypeVariable<?>, @NonNull Type> substitutions) {
		// Each binding has already been substituted in the child declaration's scope.
		if (type instanceof TypeVariable<?> variable) {
			Type bound = substitutions.get(variable);
			return bound == null || variable.equals(bound) ? variable : bound;
		}
		if (type instanceof GenericArrayType array) {
			Type componentType = resolve(array.getGenericComponentType(),
					substitutions);
			if (componentType instanceof Class<?> componentClass)
				return Array.newInstance(componentClass, 0).getClass();
			return new ResolvedGenericArrayType(componentType);
		}
		if (type instanceof WildcardType wildcard)
			return new ResolvedWildcardType(
					resolve(wildcard.getUpperBounds(), substitutions),
					resolve(wildcard.getLowerBounds(), substitutions));
		if (!(type instanceof ParameterizedType parameterized))
			return type;

		Type[] sourceArguments = parameterized.getActualTypeArguments();
		Type[] resolvedArguments = new Type[sourceArguments.length];
		for (int index = 0; index < sourceArguments.length; ++index)
			resolvedArguments[index] = resolve(sourceArguments[index], substitutions);
		Type owner = parameterized.getOwnerType();
		return new ResolvedParameterizedType(parameterized.getRawType(),
				owner == null ? null : resolve(owner, substitutions),
				resolvedArguments);
	}

	private static @NonNull Type @NonNull [] resolve(@NonNull Type @NonNull [] types,
			@NonNull Map<@NonNull TypeVariable<?>, @NonNull Type> substitutions) {
		Type[] resolved = new Type[types.length];
		for (int index = 0; index < types.length; ++index)
			resolved[index] = resolve(types[index], substitutions);
		return resolved;
	}

	public static boolean containsUnresolvedTypeVariable(@NonNull Type type) {
		if (type instanceof TypeVariable<?>)
			return true;
		if (type instanceof GenericArrayType array)
			return containsUnresolvedTypeVariable(array.getGenericComponentType());
		if (type instanceof WildcardType wildcard) {
			for (Type bound : wildcard.getUpperBounds())
				if (containsUnresolvedTypeVariable(bound))
					return true;
			for (Type bound : wildcard.getLowerBounds())
				if (containsUnresolvedTypeVariable(bound))
					return true;
		}
		if (type instanceof ParameterizedType parameterized) {
			if (parameterized.getOwnerType() != null && containsUnresolvedTypeVariable(parameterized.getOwnerType()))
				return true;
			for (Type argument : parameterized.getActualTypeArguments())
				if (containsUnresolvedTypeVariable(argument))
					return true;
		}
		return false;
	}

	private static final class ResolvedGenericArrayType
			implements GenericArrayType {
		@NonNull
		private final Type componentType;

		private ResolvedGenericArrayType(@NonNull Type componentType) {
			this.componentType = requireNonNull(componentType);
		}

		@Override
		@NonNull
		public Type getGenericComponentType() {
			return componentType;
		}

		@Override
		public boolean equals(@Nullable Object object) {
			return object instanceof GenericArrayType array
					&& componentType.equals(array.getGenericComponentType());
		}

		@Override
		public int hashCode() {
			return componentType.hashCode();
		}

		@Override
		@NonNull
		public String toString() {
			return componentType.getTypeName() + "[]";
		}
	}

	private static final class ResolvedWildcardType implements WildcardType {
		private final @NonNull Type @NonNull [] upperBounds;
		private final @NonNull Type @NonNull [] lowerBounds;

		private ResolvedWildcardType(@NonNull Type @NonNull [] upperBounds,
				@NonNull Type @NonNull [] lowerBounds) {
			this.upperBounds = requireNonNull(upperBounds).clone();
			this.lowerBounds = requireNonNull(lowerBounds).clone();
			for (Type bound : this.upperBounds)
				requireNonNull(bound);
			for (Type bound : this.lowerBounds)
				requireNonNull(bound);
		}

		@Override
		public @NonNull Type @NonNull [] getUpperBounds() {
			return upperBounds.clone();
		}

		@Override
		public @NonNull Type @NonNull [] getLowerBounds() {
			return lowerBounds.clone();
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (!(object instanceof WildcardType wildcard))
				return false;
			return java.util.Arrays.equals(upperBounds,
					wildcard.getUpperBounds())
					&& java.util.Arrays.equals(lowerBounds,
					wildcard.getLowerBounds());
		}

		@Override
		public int hashCode() {
			return java.util.Arrays.hashCode(upperBounds)
					^ java.util.Arrays.hashCode(lowerBounds);
		}

		@Override
		@NonNull
		public String toString() {
			if (lowerBounds.length > 0)
				return "? super " + joinedTypeNames(lowerBounds);
			if (upperBounds.length == 0
					|| upperBounds.length == 1
					&& upperBounds[0] == Object.class)
				return "?";
			return "? extends " + joinedTypeNames(upperBounds);
		}

		@NonNull
		private static String joinedTypeNames(@NonNull Type @NonNull [] types) {
			StringBuilder names = new StringBuilder();
			for (int index = 0; index < types.length; ++index) {
				if (index > 0)
					names.append(" & ");
				names.append(types[index].getTypeName());
			}
			return names.toString();
		}
	}

	private static final class ResolvedParameterizedType
			implements ParameterizedType {
		@NonNull
		private final Type rawType;
		@Nullable
		private final Type ownerType;
		private final @NonNull Type @NonNull [] arguments;

		private ResolvedParameterizedType(@NonNull Type rawType,
				@Nullable Type ownerType, @NonNull Type @NonNull [] arguments) {
			this.rawType = requireNonNull(rawType);
			this.ownerType = ownerType;
			this.arguments = requireNonNull(arguments).clone();
			for (Type argument : this.arguments)
				requireNonNull(argument);
		}

		@Override
		public @NonNull Type @NonNull [] getActualTypeArguments() {
			return arguments.clone();
		}

		@Override
		@NonNull
		public Type getRawType() {
			return rawType;
		}

		@Override
		public @Nullable Type getOwnerType() {
			return ownerType;
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (!(object instanceof ParameterizedType parameterized))
				return false;
			return Objects.equals(ownerType, parameterized.getOwnerType())
					&& rawType.equals(parameterized.getRawType())
					&& java.util.Arrays.equals(arguments,
							parameterized.getActualTypeArguments());
		}

		@Override
		public int hashCode() {
			return java.util.Arrays.hashCode(arguments)
					^ Objects.hashCode(ownerType) ^ rawType.hashCode();
		}

		@Override
		@NonNull
		public String toString() {
			StringBuilder typeName = new StringBuilder();
			if (ownerType == null)
				typeName.append(rawType.getTypeName());
			else
				typeName.append(ownerType.getTypeName()).append('$').append(((Class<?>) rawType).getSimpleName());
			if (arguments.length == 0)
				return typeName.toString();
			typeName.append('<');
			for (int index = 0; index < arguments.length; ++index) {
				if (index > 0)
					typeName.append(", ");
				typeName.append(arguments[index].getTypeName());
			}
			return typeName.append('>').toString();
		}
	}
}
