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

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Response headers to send over the wire for <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/CORS">non-preflight CORS</a> requests.
 * <p>
 * Instances can be acquired via the {@link #withAccessControlAllowOrigin(String)} builder factory method.
 * <p>
 * See <a href="https://www.soklet.com/docs/cors#writing-cors-responses">https://www.soklet.com/docs/cors#writing-cors-responses</a> for detailed documentation.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class CorsResponse {
	@NonNull
	private final String accessControlAllowOrigin;
	@Nullable
	private final Boolean accessControlAllowCredentials;
	@NonNull
	private final Set<@NonNull String> accessControlExposeHeaders;

	/**
	 * Acquires a builder for {@link CorsResponse} instances.
	 *
	 * @param accessControlAllowOrigin the required <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Allow-Origin">{@code Access-Control-Allow-Origin}</a> response header value
	 * @return the builder
	 */
	@NonNull
	public static Builder withAccessControlAllowOrigin(@NonNull String accessControlAllowOrigin) {
		requireNonNull(accessControlAllowOrigin);
		return new Builder(accessControlAllowOrigin);
	}

	/**
	 * Vends a mutable copier seeded with this instance's data, suitable for building new instances.
	 *
	 * @return a copier for this instance
	 */
	@NonNull
	public Copier copy() {
		return new Copier(this);
	}

	CorsResponse(@NonNull Builder builder) {
		requireNonNull(builder);

		this.accessControlAllowOrigin = builder.accessControlAllowOrigin;
		this.accessControlAllowCredentials = builder.accessControlAllowCredentials;
		this.accessControlExposeHeaders = orderedAccessControlExposeHeaders(builder.accessControlExposeHeaders);
	}

	// Set.copyOf() would randomize iteration order per JVM, and the response header is written in iteration order.
	// Header names keep the iteration order of the supplied set.
	@NonNull
	private static Set<@NonNull String> orderedAccessControlExposeHeaders(@Nullable Set<@NonNull String> accessControlExposeHeaders) {
		if (accessControlExposeHeaders == null || accessControlExposeHeaders.isEmpty())
			return Set.of();

		Set<String> orderedAccessControlExposeHeaders = new LinkedHashSet<>();

		for (String accessControlExposeHeader : accessControlExposeHeaders)
			orderedAccessControlExposeHeaders.add(requireNonNull(accessControlExposeHeader));

		return Collections.unmodifiableSet(orderedAccessControlExposeHeaders);
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{accessControlAllowOrigin=<redacted>, accessControlAllowCredentials=%s, accessControlExposeHeaders=%s}",
				getClass().getSimpleName(), getAccessControlAllowCredentials(),
				getAccessControlExposeHeaders());
	}

	@Override
	public boolean equals(@Nullable Object object) {
		if (this == object)
			return true;

		if (!(object instanceof CorsResponse corsResponse))
			return false;

		return Objects.equals(getAccessControlAllowOrigin(), corsResponse.getAccessControlAllowOrigin())
				&& Objects.equals(getAccessControlAllowCredentials(), corsResponse.getAccessControlAllowCredentials())
				&& Objects.equals(getAccessControlExposeHeaders(), corsResponse.getAccessControlExposeHeaders());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getAccessControlAllowOrigin(), getAccessControlAllowCredentials(),
				getAccessControlExposeHeaders());
	}

	/**
	 * Value for the <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Allow-Origin">{@code Access-Control-Allow-Origin}</a> response header.
	 *
	 * @return the header value
	 */
	@NonNull
	public String getAccessControlAllowOrigin() {
		return this.accessControlAllowOrigin;
	}

	/**
	 * Value for the <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Allow-Credentials">{@code Access-Control-Allow-Credentials}</a> response header.
	 *
	 * @return the header value
	 */
	@NonNull
	public Optional<@NonNull Boolean> getAccessControlAllowCredentials() {
		return Optional.ofNullable(this.accessControlAllowCredentials);
	}

	/**
	 * Value for the <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Expose-Headers">{@code Access-Control-Expose-Headers}</a> response header.
	 * <p>
	 * The set iterates in the order of the set it was built from, for example a {@link LinkedHashSet}'s insertion order.
	 * Sets created by {@link Set#of} can iterate in a different order in each JVM run, so supply an ordered set if the header names must be
	 * listed in the same order every time.
	 *
	 * @return the header value
	 */
	@NonNull
	public Set<@NonNull String> getAccessControlExposeHeaders() {
		return this.accessControlExposeHeaders;
	}

	/**
	 * Builder used to construct instances of {@link CorsResponse} via {@link CorsResponse#withAccessControlAllowOrigin(String)}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Builder {
		@NonNull
		private String accessControlAllowOrigin;
		@Nullable
		private Boolean accessControlAllowCredentials;
		@Nullable
		private Set<@NonNull String> accessControlExposeHeaders;

		Builder(@NonNull String accessControlAllowOrigin) {
			requireNonNull(accessControlAllowOrigin);
			this.accessControlAllowOrigin = accessControlAllowOrigin;
		}

		@NonNull
		public Builder accessControlAllowOrigin(@NonNull String accessControlAllowOrigin) {
			requireNonNull(accessControlAllowOrigin);
			this.accessControlAllowOrigin = accessControlAllowOrigin;
			return this;
		}

		/**
		 * Configures whether credentials are permitted in the CORS response.
		 *
		 * @param accessControlAllowCredentials whether credentials are permitted, or {@code null} to omit {@code Access-Control-Allow-Credentials}
		 * @return this builder
		 */
		@NonNull
		public Builder accessControlAllowCredentials(@Nullable Boolean accessControlAllowCredentials) {
			this.accessControlAllowCredentials = accessControlAllowCredentials;
			return this;
		}

		/**
		 * Replaces the response headers exposed to the requesting client.
		 *
		 * @param accessControlExposeHeaders exposed response headers, or {@code null} or an empty set to configure no headers
		 * @return this builder
		 */
		@NonNull
		public Builder accessControlExposeHeaders(@Nullable Set<@NonNull String> accessControlExposeHeaders) {
			this.accessControlExposeHeaders = accessControlExposeHeaders;
			return this;
		}

		@NonNull
		public CorsResponse build() {
			return new CorsResponse(this);
		}
	}

	/**
	 * Builder used to copy instances of {@link CorsResponse} via {@link CorsResponse#copy()}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Copier {
		@NonNull
		private final Builder builder;

		Copier(@NonNull CorsResponse corsResponse) {
			requireNonNull(corsResponse);

			this.builder = new Builder(corsResponse.getAccessControlAllowOrigin())
					.accessControlAllowCredentials(corsResponse.getAccessControlAllowCredentials().orElse(null))
					.accessControlExposeHeaders(new LinkedHashSet<>(corsResponse.getAccessControlExposeHeaders()));
		}

		@NonNull
		public Copier accessControlAllowOrigin(@NonNull String accessControlAllowOrigin) {
			requireNonNull(accessControlAllowOrigin);
			this.builder.accessControlAllowOrigin(accessControlAllowOrigin);
			return this;
		}

		/**
		 * Replaces whether credentials are permitted in the copied CORS response.
		 *
		 * @param accessControlAllowCredentials whether credentials are permitted, or {@code null} to omit {@code Access-Control-Allow-Credentials}
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlAllowCredentials(@Nullable Boolean accessControlAllowCredentials) {
			this.builder.accessControlAllowCredentials(accessControlAllowCredentials);
			return this;
		}

		/**
		 * Replaces the response headers exposed to the requesting client.
		 *
		 * @param accessControlExposeHeaders exposed response headers, or {@code null} or an empty set to configure no headers
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlExposeHeaders(@Nullable Set<@NonNull String> accessControlExposeHeaders) {
			this.builder.accessControlExposeHeaders(accessControlExposeHeaders);
			return this;
		}

		/**
		 * Mutates the response headers exposed by the copied CORS response in place.
		 * <p>
		 * The consumer receives a mutable empty set if no headers are currently configured, and may add, remove, or clear entries.
		 *
		 * @param accessControlExposeHeadersConsumer performs mutations on the exposed response headers
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlExposeHeaders(
				@NonNull Consumer<@NonNull Set<@NonNull String>>
						accessControlExposeHeadersConsumer) {
			requireNonNull(accessControlExposeHeadersConsumer);

			if (this.builder.accessControlExposeHeaders == null)
				this.builder.accessControlExposeHeaders(new LinkedHashSet<>());

			accessControlExposeHeadersConsumer.accept(this.builder.accessControlExposeHeaders);
			return this;
		}

		@NonNull
		public CorsResponse finish() {
			return this.builder.build();
		}
	}
}
