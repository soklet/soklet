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

import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class GenericTypesTests {
	@Test
	public void resolvedMemberTypeNamesMatchTheirReflectiveSignatures() {
		var substitutions = GenericTypes.bindingsFor(IntegerRoute.class, Route.class);
		Type[] declared = Route.class.getDeclaredMethods()[0].getGenericParameterTypes();
		Type[] expected = ConcreteSignature.class.getDeclaredMethods()[0].getGenericParameterTypes();

		for (int i = 0; i < declared.length; i++) {
			Type resolved = GenericTypes.resolve(declared[i], substitutions);
			assertEquals(expected[i], resolved);
			assertEquals(resolved, expected[i]);
			assertEquals(expected[i].hashCode(), resolved.hashCode());
			assertEquals(expected[i].getTypeName(), resolved.getTypeName());
		}
	}

	private static class Envelope<T> {
		class Entry<U> {
			class Marker {}
		}

		static class Tag<U> {}
	}

	private interface Route<T> {
		void accept(Envelope<T>.Entry<Long>.Marker marker, Envelope.Tag<T> tag,
				List<? super Envelope<T>.Entry<T>[]> entries);
	}

	private abstract static class IntegerRoute implements Route<Integer> {}

	private interface ConcreteSignature {
		void accept(Envelope<Integer>.Entry<Long>.Marker marker, Envelope.Tag<Integer> tag,
				List<? super Envelope<Integer>.Entry<Integer>[]> entries);
	}
}
