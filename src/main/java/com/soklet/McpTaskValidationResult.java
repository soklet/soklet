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
 * Outcome of checking a worker value against the originating tool's persisted contract.
 * This is a closed domain; exhaustive switches are supported, and any new alternative requires an explicit reviewed contract amendment.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public sealed interface McpTaskValidationResult {
	/**
	 * The value satisfies the persisted contract.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Valid implements McpTaskValidationResult {
		@NonNull
		static final Valid INSTANCE = new Valid();

		private Valid() {}
	}

	/**
	 * The persisted origin or proposed worker value failed validation.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@ThreadSafe
	final class Invalid implements McpTaskValidationResult {
		@NonNull
		private final Reason reason;

		Invalid(@NonNull Reason reason) {
			this.reason = requireNonNull(reason);
		}

		/** @return the reason without task identifiers or application data */
		@NonNull
		public Reason getReason() {
			return this.reason;
		}
	}

	/**
	 * Reason a worker value could not be accepted.
	 * This type may gain reviewed constants in Soklet 4.x; use a forward-compatible default when switching over its values.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	enum Reason {
		/** The MCP task carries an invalid origin. */
		INVALID_ORIGIN("The MCP task carries an invalid origin."),
		/** A completed MCP tool task must contain tool output. */
		EXPECTED_TOOL_OUTPUT("A completed MCP tool task must contain tool output."),
		/** A successful deferred MCP tool result with an output schema must include structured content. */
		MISSING_STRUCTURED_CONTENT("A successful deferred MCP tool result with an output schema must include structured content."),
		/** MCP deferred structured tool output does not satisfy its output schema. */
		OUTPUT_SCHEMA_MISMATCH("MCP deferred structured tool output does not satisfy its output schema."),
		/** At least one input request is required. */
		EMPTY_INPUT_REQUESTS("At least one input request is required."),
		/** An input request key contains malformed Unicode. */
		INVALID_INPUT_KEY("An input request key contains malformed Unicode."),
		/** An input request has invalid parameters. */
		INVALID_INPUT_PARAMS("An input request has invalid parameters."),
		/** An MCP task input request was not declared by its originating tool. */
		UNDECLARED_INPUT_REQUEST("An MCP task input request was not declared by its originating tool.");

		@NonNull
		private final String message;

		Reason(@NonNull String message) {
			this.message = message;
		}

		@NonNull
		String message() {
			return this.message;
		}
	}
}
