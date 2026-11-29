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

import java.util.function.BiFunction;

/**
 * Carries the generated receiver type with each callable, including when an
 * application reuses the handler in a programmatically assembled endpoint.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
interface McpGeneratedHandler {
	@NonNull Class<?> receiverClass();

	static <H> @NonNull H bind(@NonNull Class<?> receiverClass, @NonNull H handler,
			@NonNull BiFunction<@NonNull Class<?>, H, H> wrapper) {
		return handler instanceof McpGeneratedHandler ? handler : wrapper.apply(receiverClass, handler);
	}

	static <H> @Nullable H bindOptional(@NonNull Class<?> receiverClass, @Nullable H handler,
			@NonNull BiFunction<@NonNull Class<?>, H, H> wrapper) {
		return handler == null ? null : bind(receiverClass, handler, wrapper);
	}

	record Tool<A>(@NonNull Class<?> receiverClass, @NonNull McpToolHandler<A> delegate)
			implements McpGeneratedHandler, McpToolHandler<A> {
		@Override
		public @NonNull McpOperationResult handle(@NonNull McpRequestContext requestContext,
				@NonNull McpToolArguments<A> arguments, @NonNull McpInvocationFeatures invocationFeatures) throws Exception {
			return this.delegate.handle(requestContext, arguments, invocationFeatures);
		}
	}

	record Prompt(@NonNull Class<?> receiverClass, @NonNull McpPromptHandler delegate)
			implements McpGeneratedHandler, McpPromptHandler {
		@Override
		public @NonNull McpOperationResult handle(@NonNull McpRequestContext requestContext,
				@NonNull McpPromptGetContext arguments, @NonNull McpInvocationFeatures invocationFeatures) throws Exception {
			return this.delegate.handle(requestContext, arguments, invocationFeatures);
		}
	}

	record Resource(@NonNull Class<?> receiverClass, @NonNull McpResourceReadHandler delegate)
			implements McpGeneratedHandler, McpResourceReadHandler {
		@Override
		public @NonNull McpOperationResult handle(@NonNull McpRequestContext requestContext,
				@NonNull McpResourceReadContext arguments, @NonNull McpInvocationFeatures invocationFeatures) throws Exception {
			return this.delegate.handle(requestContext, arguments, invocationFeatures);
		}
	}

	record Completion(@NonNull Class<?> receiverClass, @NonNull McpCompletionHandler delegate)
			implements McpGeneratedHandler, McpCompletionHandler {
		@Override
		public @NonNull McpArgumentCompletionResult handle(@NonNull McpRequestContext requestContext,
				@NonNull McpCompletionContext arguments, @NonNull McpInvocationFeatures invocationFeatures) throws Exception {
			return this.delegate.handle(requestContext, arguments, invocationFeatures);
		}
	}

	record ResourceList(@NonNull Class<?> receiverClass, @NonNull McpResourceListHandler delegate)
			implements McpGeneratedHandler, McpResourceListHandler {
		@Override
		public @NonNull McpResourcePage handle(@NonNull McpRequestContext requestContext,
				@NonNull McpResourceListContext arguments, @NonNull McpInvocationFeatures invocationFeatures) throws Exception {
			return this.delegate.handle(requestContext, arguments, invocationFeatures);
		}
	}
}
