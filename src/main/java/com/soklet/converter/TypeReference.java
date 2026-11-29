/*
 * Copyright 2015 Transmogrify LLC.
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
import java.util.Objects;

import static java.lang.String.format;

/**
 * Construct for creating type tokens that represent generic types.
 * <p>
 * In Java, you may express a type token for a non-generic type like {@code String.class}. But you cannot say
 * <code>List&lt;String&gt;.class</code>. Using {@code TypeReference}, you can express the latter as follows:
 * <p>
 * <code>new TypeReference&lt;List&lt;String&gt;&gt;() &#123;&#125;</code>
 * <p>
 * See <a
 * href="http://gafter.blogspot.com/2006/12/super-type-tokens.html">http://gafter.blogspot.com/2006/12/super-type-
 * tokens.html</a> for more details.
 *
 * <p>
 * <strong>Thread safety:</strong> The base implementation is threadsafe. Subclasses must preserve this contract.
 * This extendable base documents its contract without an inherited jsr305 annotation,
 * so subclasses can be compiled with the Soklet annotation processor alone.
 *
 * @author Neal Gafter
 * @author Bob Lee
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
public abstract class TypeReference<T> {
	@NonNull
	private final Type type;

	/**
	 * Captures the type supplied to {@code TypeReference<T>} through the subclass hierarchy.
	 *
	 * @throws IllegalStateException if the captured type contains an unbound type variable
	 *                               or the subclass omits the type parameter
	 */
	protected TypeReference() {
		var bindings = GenericTypes.bindingsFor(getClass(), TypeReference.class);
		Type captured = GenericTypes.resolve(TypeReference.class.getTypeParameters()[0], bindings);
		if (GenericTypes.containsUnresolvedTypeVariable(captured))
			throw new IllegalStateException("Missing concrete type parameter for " + getClass().getName());
		this.type = captured;
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{type=%s}", getClass().getSimpleName(), getType());
	}

	@Override
	public boolean equals(@Nullable Object object) {
		if (this == object)
			return true;

		if (!(object instanceof TypeReference<?> typeReference))
			return false;

		return Objects.equals(getType(), typeReference.getType());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getType());
	}

	@NonNull
	public Type getType() {
		return this.type;
	}
}
