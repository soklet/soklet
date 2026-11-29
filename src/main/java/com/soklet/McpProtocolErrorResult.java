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
 * An intentional client-visible JSON-RPC error returned by an MCP handler.
 * Interceptors may forward the exact downstream result or recover with a
 * method-compatible success. Tool execution failures can instead be expressed
 * with {@link McpCompleteResult#fromToolErrorText(String)}.
 *
 * @since 4.1.0
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class McpProtocolErrorResult implements McpOperationResult {
	@NonNull
	private final McpJsonRpcError error;

	/**
	 * @param error error to project using the negotiated protocol revision
	 * @return the handler's intentional protocol error result
	 */
	@NonNull
	public static McpProtocolErrorResult fromError(@NonNull McpJsonRpcError error) {
		return new McpProtocolErrorResult(error);
	}

	private McpProtocolErrorResult(@NonNull McpJsonRpcError error) {
		this.error = requireNonNull(error);
	}

	/** @return the client-visible error chosen by the handler */
	@NonNull
	public McpJsonRpcError getError() {
		return this.error;
	}
}
