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

import static java.util.Objects.requireNonNull;

/**
 * Immutable schema compiled under Soklet MCP Tool Schema Profile 1.
 *
 * <p>Instances expose the input and output schemas used by a tool.
 * Programmatic registrations may supply an authored object-root input schema
 * through {@link McpToolRegistration.ArgumentTypeStage#inputSchema(McpJsonObject)}
 * or both documents through
 * {@link McpToolRegistration.ArgumentTypeStage#inputAndOutputSchemas(McpJsonObject, McpJsonObject)}.
 * Profile 1 implements a closed subset of JSON Schema Draft 2020-12.</p>
 *
 * <p>Evaluation has independent resource bounds, including one million
 * operations and 128 active evaluation calls. A value within the JSON byte,
 * depth and node limits can still exhaust schema evaluation. Repeated
 * applicators, reference traversals, equality checks and object-member sorting
 * contribute work; satisfying the schema semantically does not guarantee
 * completion within these bounds. Limit exhaustion rejects input through the
 * revision's ordinary tool-validation result, and output through the fixed
 * internal-error result. Internal diagnostics are not exposed on the wire.</p>
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpToolSchema {
	@NonNull
	private final McpJsonObject document;

	McpToolSchema(@NonNull McpJsonObject document) {
		this.document = requireNonNull(document);
	}

	/**
	 * Returns the preserved schema document published on the MCP wire.
	 *
	 * @return immutable schema object
	 */
	@NonNull
	public McpJsonObject getDocument() {
		return this.document;
	}

	/** @return whether the schema documents are structurally equal */
	@Override
	public boolean equals(@Nullable Object other) {
		return this == other
				|| other instanceof McpToolSchema schema
				&& this.document.equals(schema.document);
	}

	/** @return structural schema-document hash code */
	@Override
	public int hashCode() {
		return this.document.hashCode();
	}
}
