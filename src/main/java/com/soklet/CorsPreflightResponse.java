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
import java.time.Duration;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Response headers to send over the wire for <a href="https://developer.mozilla.org/en-US/docs/Glossary/Preflight_request">CORS preflight</a> requests.
 * <p>
 * Instances can be acquired via the {@link #withAccessControlAllowOrigin(String)} builder factory method.
 * <p>
 * See <a href="https://www.soklet.com/docs/cors#writing-cors-responses">https://www.soklet.com/docs/cors#writing-cors-responses</a> for detailed documentation.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class CorsPreflightResponse {
	@NonNull
	private final String accessControlAllowOrigin;
	@Nullable
	private final Boolean accessControlAllowCredentials;
	@Nullable
	private final Duration accessControlMaxAge;
	@NonNull
	private final Set<@NonNull HttpMethod> accessControlAllowMethods;
	@NonNull
	private final Set<@NonNull String> accessControlAllowHeaders;

	/**
	 * Acquires a builder for {@link CorsPreflightResponse} instances.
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

	CorsPreflightResponse(@NonNull Builder builder) {
		requireNonNull(builder);

		this.accessControlAllowOrigin = builder.accessControlAllowOrigin;
		this.accessControlAllowCredentials = builder.accessControlAllowCredentials;
		this.accessControlMaxAge = builder.accessControlMaxAge;
		this.accessControlAllowMethods = orderedAccessControlAllowMethods(builder.accessControlAllowMethods);
		this.accessControlAllowHeaders = orderedAccessControlAllowHeaders(builder.accessControlAllowHeaders);
	}

	// Set.copyOf() would randomize iteration order per JVM, and the response headers are written in iteration order.
	// Methods keep HttpMethod declaration order; header names keep the iteration order of the supplied set.
	@NonNull
	private static Set<@NonNull HttpMethod> orderedAccessControlAllowMethods(@Nullable Set<@NonNull HttpMethod> accessControlAllowMethods) {
		if (accessControlAllowMethods == null || accessControlAllowMethods.isEmpty())
			return Set.of();

		EnumSet<HttpMethod> orderedAccessControlAllowMethods = EnumSet.noneOf(HttpMethod.class);

		for (HttpMethod accessControlAllowMethod : accessControlAllowMethods)
			orderedAccessControlAllowMethods.add(requireNonNull(accessControlAllowMethod));

		return Collections.unmodifiableSet(orderedAccessControlAllowMethods);
	}

	@NonNull
	private static Set<@NonNull String> orderedAccessControlAllowHeaders(@Nullable Set<@NonNull String> accessControlAllowHeaders) {
		if (accessControlAllowHeaders == null || accessControlAllowHeaders.isEmpty())
			return Set.of();

		Set<String> orderedAccessControlAllowHeaders = new LinkedHashSet<>();

		for (String accessControlAllowHeader : accessControlAllowHeaders)
			orderedAccessControlAllowHeaders.add(requireNonNull(accessControlAllowHeader));

		return Collections.unmodifiableSet(orderedAccessControlAllowHeaders);
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{accessControlAllowOrigin=<redacted>, accessControlAllowCredentials=%s, " +
						"accessControlMaxAge=%s, accessControlAllowMethods=%s, accessControlAllowHeaders=<redacted>}",
				getClass().getSimpleName(), getAccessControlAllowCredentials(),
				getAccessControlMaxAge(), getAccessControlAllowMethods());
	}

	@Override
	public boolean equals(@Nullable Object object) {
		if (this == object)
			return true;

		if (!(object instanceof CorsPreflightResponse corsPreflightResponse))
			return false;

		return Objects.equals(getAccessControlAllowOrigin(), corsPreflightResponse.getAccessControlAllowOrigin())
				&& Objects.equals(getAccessControlAllowCredentials(), corsPreflightResponse.getAccessControlAllowCredentials())
				&& Objects.equals(getAccessControlMaxAge(), corsPreflightResponse.getAccessControlMaxAge())
				&& Objects.equals(getAccessControlAllowMethods(), corsPreflightResponse.getAccessControlAllowMethods())
				&& Objects.equals(getAccessControlAllowHeaders(), corsPreflightResponse.getAccessControlAllowHeaders());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getAccessControlAllowOrigin(), getAccessControlAllowCredentials(),
				getAccessControlMaxAge(), getAccessControlAllowMethods(), getAccessControlAllowHeaders());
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
	 * @return the header value, or {@link Optional#empty()} if not specified
	 */
	@NonNull
	public Optional<@NonNull Boolean> getAccessControlAllowCredentials() {
		return Optional.ofNullable(this.accessControlAllowCredentials);
	}

	/**
	 * Value for the <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Max-Age">{@code Access-Control-Max-Age}</a> response header.
	 *
	 * @return the header value, or {@link Optional#empty()} if not specified
	 */
	@NonNull
	public Optional<@NonNull Duration> getAccessControlMaxAge() {
		return Optional.ofNullable(this.accessControlMaxAge);
	}

	/**
	 * Set of values for the <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Allow-Methods">{@code Access-Control-Allow-Methods}</a> response header.
	 * <p>
	 * The set iterates in {@link HttpMethod} declaration order, whatever the order of the set it was built from.
	 *
	 * @return the header values, or the empty set if not specified
	 */
	@NonNull
	public Set<@NonNull HttpMethod> getAccessControlAllowMethods() {
		return this.accessControlAllowMethods;
	}

	/**
	 * Set of values for the <a href="https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Access-Control-Allow-Headers">{@code Access-Control-Allow-Headers}</a> response header.
	 * <p>
	 * The set iterates in the order of the set it was built from, for example a {@link LinkedHashSet}'s insertion order.
	 * Sets created by {@link Set#of} can iterate in a different order in each JVM run, so supply an ordered set if the header names must be listed in the same order every time.
	 *
	 * @return the header values, or the empty set if not specified
	 */
	@NonNull
	public Set<@NonNull String> getAccessControlAllowHeaders() {
		return this.accessControlAllowHeaders;
	}

	/**
	 * Builder used to construct instances of {@link CorsPreflightResponse} via {@link CorsPreflightResponse#withAccessControlAllowOrigin(String)}.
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
		private Duration accessControlMaxAge;
		@Nullable
		private Set<@NonNull HttpMethod> accessControlAllowMethods;
		@Nullable
		private Set<@NonNull String> accessControlAllowHeaders;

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
		 * Configures whether credentials are permitted in the preflight response.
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
		 * Configures how long the preflight response may be cached.
		 *
		 * @param accessControlMaxAge cache duration, or {@code null} to omit {@code Access-Control-Max-Age}
		 * @return this builder
		 */
		@NonNull
		public Builder accessControlMaxAge(@Nullable Duration accessControlMaxAge) {
			this.accessControlMaxAge = accessControlMaxAge;
			return this;
		}

		/**
		 * Replaces the methods permitted by the preflight response.
		 *
		 * @param accessControlAllowMethods permitted methods, or {@code null} or an empty set to configure no methods
		 * @return this builder
		 */
		@NonNull
		public Builder accessControlAllowMethods(@Nullable Set<@NonNull HttpMethod> accessControlAllowMethods) {
			this.accessControlAllowMethods = accessControlAllowMethods;
			return this;
		}

		/**
		 * Replaces the request headers permitted by the preflight response.
		 *
		 * @param accessControlAllowHeaders permitted request headers, or {@code null} or an empty set to configure no headers
		 * @return this builder
		 */
		@NonNull
		public Builder accessControlAllowHeaders(@Nullable Set<@NonNull String> accessControlAllowHeaders) {
			this.accessControlAllowHeaders = accessControlAllowHeaders;
			return this;
		}

		@NonNull
		public CorsPreflightResponse build() {
			return new CorsPreflightResponse(this);
		}
	}

	/**
	 * Builder used to copy instances of {@link CorsPreflightResponse} via {@link CorsPreflightResponse#copy()}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Copier {
		@NonNull
		private final Builder builder;

		Copier(@NonNull CorsPreflightResponse corsPreflightResponse) {
			requireNonNull(corsPreflightResponse);

			this.builder = new Builder(corsPreflightResponse.getAccessControlAllowOrigin())
					.accessControlAllowCredentials(corsPreflightResponse.getAccessControlAllowCredentials().orElse(null))
					.accessControlMaxAge(corsPreflightResponse.getAccessControlMaxAge().orElse(null))
					.accessControlAllowMethods(new LinkedHashSet<>(corsPreflightResponse.getAccessControlAllowMethods()))
					.accessControlAllowHeaders(new LinkedHashSet<>(corsPreflightResponse.getAccessControlAllowHeaders()));
		}

		@NonNull
		public Copier accessControlAllowOrigin(@NonNull String accessControlAllowOrigin) {
			requireNonNull(accessControlAllowOrigin);
			this.builder.accessControlAllowOrigin(accessControlAllowOrigin);
			return this;
		}

		/**
		 * Replaces whether credentials are permitted in the copied preflight response.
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
		 * Replaces how long the copied preflight response may be cached.
		 *
		 * @param accessControlMaxAge cache duration, or {@code null} to omit {@code Access-Control-Max-Age}
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlMaxAge(@Nullable Duration accessControlMaxAge) {
			this.builder.accessControlMaxAge(accessControlMaxAge);
			return this;
		}

		/**
		 * Replaces the methods permitted by the copied preflight response.
		 *
		 * @param accessControlAllowMethods permitted methods, or {@code null} or an empty set to configure no methods
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlAllowMethods(@Nullable Set<@NonNull HttpMethod> accessControlAllowMethods) {
			this.builder.accessControlAllowMethods(accessControlAllowMethods);
			return this;
		}

		/**
		 * Mutates the methods permitted by the copied preflight response in place.
		 * <p>
		 * The consumer receives a mutable empty set if no methods are currently configured, and may add, remove, or clear entries.
		 *
		 * @param accessControlAllowMethodsConsumer performs mutations on the permitted methods
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlAllowMethods(
				@NonNull Consumer<@NonNull Set<@NonNull HttpMethod>>
						accessControlAllowMethodsConsumer) {
			requireNonNull(accessControlAllowMethodsConsumer);

			if (this.builder.accessControlAllowMethods == null)
				this.builder.accessControlAllowMethods(new LinkedHashSet<>());

			accessControlAllowMethodsConsumer.accept(this.builder.accessControlAllowMethods);
			return this;
		}

		/**
		 * Replaces the request headers permitted by the copied preflight response.
		 *
		 * @param accessControlAllowHeaders permitted request headers, or {@code null} or an empty set to configure no headers
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlAllowHeaders(@Nullable Set<@NonNull String> accessControlAllowHeaders) {
			this.builder.accessControlAllowHeaders(accessControlAllowHeaders);
			return this;
		}

		/**
		 * Mutates the request headers permitted by the copied preflight response in place.
		 * <p>
		 * The consumer receives a mutable empty set if no headers are currently configured, and may add, remove, or clear entries.
		 *
		 * @param accessControlAllowHeadersConsumer performs mutations on the permitted request headers
		 * @return this copier
		 */
		@NonNull
		public Copier accessControlAllowHeaders(
				@NonNull Consumer<@NonNull Set<@NonNull String>>
						accessControlAllowHeadersConsumer) {
			requireNonNull(accessControlAllowHeadersConsumer);

			if (this.builder.accessControlAllowHeaders == null)
				this.builder.accessControlAllowHeaders(new LinkedHashSet<>());

			accessControlAllowHeadersConsumer.accept(this.builder.accessControlAllowHeaders);
			return this;
		}

		@NonNull
		public CorsPreflightResponse finish() {
			return this.builder.build();
		}
	}
}
