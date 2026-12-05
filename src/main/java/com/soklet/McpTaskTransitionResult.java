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

import javax.annotation.concurrent.ThreadSafe;

import static java.util.Objects.requireNonNull;

/**
 * Outcome of a trusted in-memory worker transition, decided atomically with the mutation.
 * This type may gain reviewed permitted subtypes in Soklet 4.x; use a forward-compatible default when switching over its values.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface McpTaskTransitionResult {
	/**
	 * The worker committed the requested transition.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Applied implements McpTaskTransitionResult {
		@NonNull
		private final McpTask task;

		Applied(@NonNull McpTask task) {
			this.task = requireNonNull(task);
		}

		/** @return the immutable snapshot produced by the transition */
		@NonNull
		public McpTask getTask() {
			return this.task;
		}
	}

	/**
	 * Another transition already committed a terminal state.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class AlreadyTerminal implements McpTaskTransitionResult {
		@NonNull
		private final McpTask task;

		AlreadyTerminal(@NonNull McpTask task) {
			this.task = requireNonNull(task);
		}

		/** @return the immutable winning terminal snapshot */
		@NonNull
		public McpTask getTask() {
			return this.task;
		}
	}

	/**
	 * The task is absent or its retention period has expired.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class NotFound implements McpTaskTransitionResult {
		@NonNull
		static final NotFound INSTANCE = new NotFound();

		private NotFound() {}
	}
}
