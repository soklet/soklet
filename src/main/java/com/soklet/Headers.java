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

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static java.util.Objects.requireNonNull;

/**
 * An immutable collection of HTTP header fields with case-insensitive name lookup and
 * equality. Each value is one field occurrence. Its spelling, duplicates, and position
 * within that field's value list are preserved.
 * <p>
 * {@link #asMap()} exposes lowercase field names for comparison with ordinary Java maps.
 * For the original name spelling on a request or response, use its {@code getHeaders()} accessor.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class Headers {
	@NonNull
	private final Map<@NonNull String, @NonNull List<@NonNull String>> fields;

	private Headers(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> fields) {
		this.fields = Utilities.normalizeHeaderNames(fields);
	}

	/**
	 * Takes an immutable snapshot of the supplied headers. Entries with different
	 * spellings of the same field name are combined in encounter order.
	 *
	 * @param headers the source header fields
	 * @return the immutable header fields
	 */
	@NonNull
	public static Headers fromMap(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> headers) {
		return new Headers(requireNonNull(headers));
	}

	/**
	 * Returns the occurrences of a field, in order. Lookup ignores field-name case.
	 *
	 * @param name the field name
	 * @return the immutable list of values, or an empty list if the field is absent
	 */
	@NonNull
	public List<@NonNull String> get(@NonNull String name) {
		return this.fields.getOrDefault(requireNonNull(name).toLowerCase(Locale.ROOT), List.of());
	}

	/**
	 * Returns whether the given field is present, including a field with an empty value list.
	 *
	 * @param name the field name, ignoring case
	 * @return whether the field is present
	 */
	@NonNull
	public Boolean contains(@NonNull String name) {
		return this.fields.containsKey(requireNonNull(name).toLowerCase(Locale.ROOT));
	}

	/**
	 * Returns the immutable, lowercase-key map. Its keys use ordinary Java string equality,
	 * and iterate in the order each field name first appeared in the source.
	 *
	 * @return the canonical header map with immutable value lists
	 */
	@NonNull
	public Map<@NonNull String, @NonNull List<@NonNull String>> asMap() {
		return this.fields;
	}

	@Override
	public boolean equals(@Nullable Object other) {
		return this == other || (other instanceof Headers headers && this.fields.equals(headers.fields));
	}

	@Override
	public int hashCode() {
		return this.fields.hashCode();
	}
}
