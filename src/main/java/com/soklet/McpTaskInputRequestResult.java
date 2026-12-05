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
 * Outcome of a trusted worker requesting another round of input for an in-memory task.
 * This type may gain reviewed permitted subtypes in Soklet 4.x; use a forward-compatible default when switching over its values.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface McpTaskInputRequestResult {
	/**
	 * The requested input is outstanding, including after an identical retry.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Accepted implements McpTaskInputRequestResult {
		@NonNull
		private final McpTask task;

		Accepted(@NonNull McpTask task) {
			this.task = requireNonNull(task);
		}

		/** @return the immutable snapshot containing the outstanding requests */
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
	final class AlreadyTerminal implements McpTaskInputRequestResult {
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
	final class NotFound implements McpTaskInputRequestResult {
		@NonNull
		static final NotFound INSTANCE = new NotFound();

		private NotFound() {}
	}

	/**
	 * The worker must take previously accepted responses before opening another round.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class PendingInputResponses implements McpTaskInputRequestResult {
		@NonNull
		static final PendingInputResponses INSTANCE = new PendingInputResponses();

		private PendingInputResponses() {}
	}

	/**
	 * A previously issued key cannot be used for this request.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class KeyConflict implements McpTaskInputRequestResult {
		@NonNull
		private final String key;

		KeyConflict(@NonNull String key) {
			this.key = requireNonNull(key);
		}

		/** @return the conflicting key from the worker's proposed input */
		@NonNull
		public String getKey() {
			return this.key;
		}
	}
}
