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
import java.time.Instant;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/** Connection identity shared by selectors, observers, and metrics in the live server and simulator. */
@ThreadSafe
final class SseConnectionSnapshot implements SseConnection {
	private final @NonNull Request request;
	private final @NonNull ResourceMethod resourceMethod;
	private final @NonNull Instant establishedAt;
	private final @Nullable Object clientContext;

	SseConnectionSnapshot(@NonNull Request request, @NonNull ResourceMethod resourceMethod,
			@NonNull Instant establishedAt, @Nullable Object clientContext) {
		this.request = requireNonNull(request);
		this.resourceMethod = requireNonNull(resourceMethod);
		this.establishedAt = requireNonNull(establishedAt);
		this.clientContext = clientContext;
	}

	@Override
	@NonNull
	public Request getRequest() {
		return this.request;
	}

	@Override
	@NonNull
	public ResourceMethod getResourceMethod() {
		return this.resourceMethod;
	}

	@Override
	@NonNull
	public Instant getEstablishedAt() {
		return this.establishedAt;
	}

	@NonNull
	@Override
	public Optional<@NonNull Object> getClientContext() {
		return Optional.ofNullable(this.clientContext);
	}

	@Override
	public @NonNull String toString() {
		return "SseConnection{method=%s, route=%s, establishedAt=%s, clientContextType=%s}".formatted(
				this.request.getHttpMethod(), this.resourceMethod.getResourcePathDeclaration().getPath(),
				this.establishedAt, this.clientContext == null ? "none" : this.clientContext.getClass().getTypeName());
	}
}
