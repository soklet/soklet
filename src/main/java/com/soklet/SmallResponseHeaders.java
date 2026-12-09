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

import com.soklet.internal.spring.LinkedCaseInsensitiveMap;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.Serial;
import java.io.Serializable;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.BiConsumer;

import static java.util.Objects.requireNonNull;

/** A short ordered list avoids two hash indexes for common responses. All stored names are ASCII. */
final class SmallResponseHeaders extends AbstractMap<@NonNull String, @NonNull List<@NonNull String>> implements Serializable {
	@Serial
	private static final long serialVersionUID = 1L;
	private static final int MAX_FIELDS = 6;
	private final @NonNull ArrayList<@NonNull Entry<@NonNull String, @NonNull List<@NonNull String>>> fields;

	private SmallResponseHeaders(int size) {
		this.fields = new ArrayList<>(size);
	}

	static @Nullable Map<@NonNull String, @NonNull List<@NonNull String>> snapshot(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> source) {
		if (source.size() > MAX_FIELDS) return null;
		SmallResponseHeaders result = new SmallResponseHeaders(source.size());
		for (Entry<String, List<String>> field : source.entrySet()) {
			String name = requireNonNull(field.getKey());
			// Repeated spellings require merging lists; use the established implementation.
			if (!ascii(name) || result.containsKey(name)) return null;
			result.fields.add(Map.entry(name, List.copyOf(field.getValue())));
		}
		for (Entry<String, List<String>> field : result.fields)
			for (String value : field.getValue())
				Utilities.validateHeaderNameAndValue(field.getKey(), value);
		return Collections.unmodifiableMap(result);
	}

	static @Nullable Map<@NonNull String, @NonNull List<@NonNull String>> append(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> current,
			@Nullable String firstName, @Nullable String firstValue,
			@Nullable String secondName, @Nullable String secondValue) {
		int extra = (firstValue == null ? 0 : 1) + (secondValue == null ? 0 : 1);
		if (current.size() > MAX_FIELDS - extra) return null;
		SmallResponseHeaders result = new SmallResponseHeaders(current.size() + extra);
		for (Entry<String, List<String>> field : current.entrySet()) {
			if (!ascii(field.getKey())) return null;
			// Reuse validated, deeply immutable values from the existing response.
			result.fields.add(Map.entry(field.getKey(), field.getValue()));
		}
		if (firstValue != null && !result.addField(requireNonNull(firstName), firstValue)) return null;
		if (secondValue != null && !result.addField(requireNonNull(secondName), secondValue)) return null;
		return Collections.unmodifiableMap(result);
	}

	private boolean addField(@NonNull String name, @NonNull String value) {
		if (!ascii(name) || containsKey(name)) return false;
		Utilities.validateHeaderNameAndValue(name, value);
		fields.add(Map.entry(name, List.of(value)));
		return true;
	}

	private static boolean ascii(@NonNull String text) {
		for (int i = 0; i < text.length(); i++)
			if (text.charAt(i) > 127) return false;
		return true;
	}

	@Override public @Nullable List<@NonNull String> get(@Nullable Object key) {
		if (!(key instanceof String name)) return null;
		if (!ascii(name)) {
			// Keep Locale.ROOT lowercasing semantics for e.g. Kelvin sign and dotless i.
			name = name.toLowerCase(Locale.ROOT);
			if (!ascii(name)) return null;
		}
		for (int i = 0; i < fields.size(); i++) {
			Entry<String, List<String>> field = fields.get(i);
			if (field.getKey().equalsIgnoreCase(name)) return field.getValue();
		}
		return null;
	}

	@Override public boolean containsKey(@Nullable Object key) { return get(key) != null; }
	@Override public int size() { return fields.size(); }

	@Override public void forEach(@NonNull BiConsumer<? super @NonNull String, ? super @NonNull List<@NonNull String>> action) {
		requireNonNull(action);
		for (int i = 0; i < fields.size(); i++) {
			Entry<String, List<String>> field = fields.get(i);
			action.accept(field.getKey(), field.getValue());
		}
	}

	@Override public @NonNull Set<@NonNull Entry<@NonNull String, @NonNull List<@NonNull String>>> entrySet() {
		return new AbstractSet<>() {
			@Override public int size() { return fields.size(); }
			@Override public @NonNull Iterator<@NonNull Entry<@NonNull String, @NonNull List<@NonNull String>>> iterator() { return fields.iterator(); }
			@Override public @NonNull Spliterator<@NonNull Entry<@NonNull String, @NonNull List<@NonNull String>>> spliterator() {
				return Spliterators.spliterator(fields, Spliterator.ORDERED | Spliterator.DISTINCT);
			}
		};
	}

	// The outer map caches these rarely used views. Standard LinkedHashMap views preserve
	// exact spelling, insertion order, spliterator characteristics and view serialization behavior.
	private @NonNull Map<@NonNull String, @NonNull List<@NonNull String>> bySpelling() {
		Map<String, List<String>> copy = LinkedHashMap.newLinkedHashMap(fields.size());
		forEach(copy::put);
		return copy;
	}

	@Override public @NonNull Set<@NonNull String> keySet() { return bySpelling().keySet(); }
	@Override public @NonNull Collection<@NonNull List<@NonNull String>> values() { return bySpelling().values(); }

	@Override public boolean equals(@Nullable Object other) {
		return other == this || (other instanceof Map<?, ?> map && entrySet().equals(map.entrySet()));
	}

	@Override public int hashCode() {
		int hash = 0;
		for (Entry<String, List<String>> field : fields) hash += field.hashCode();
		return hash;
	}

	@Serial private @NonNull Object writeReplace() {
		// Preserve the serialized map representation readable by previous releases.
		Map<String, List<String>> original = new LinkedCaseInsensitiveMap<>(fields.size());
		forEach(original::put);
		return original;
	}
}
