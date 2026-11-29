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

/**
 * Synchronous broadcast to the listeners selected by a process-local MCP publisher.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
final class McpEventDelivery {
	private McpEventDelivery() {}

	// JVM listeners, including non-Java implementations, can throw checked failures.
	@FunctionalInterface
	interface Delivery<T> {
		void accept(T registration) throws Exception;
	}

	static <T> void broadcast(@NonNull Iterable<T> registrations, @NonNull Delivery<T> deliver) {
		Exception firstFailure = null;
		IllegalStateException multipleFailures = null;
		boolean interrupted = false;
		try {
			for (T registration : registrations) {
				try {
					deliver.accept(registration);
				} catch (Exception failure) {
					if (failure instanceof InterruptedException)
						interrupted = true;
					if (firstFailure == null) {
						firstFailure = failure;
					} else {
						// Listeners can reuse exception objects across publications.
						if (multipleFailures == null)
							multipleFailures = new IllegalStateException("Multiple MCP event listeners failed.", firstFailure);
						multipleFailures.addSuppressed(failure);
					}
				}
			}
		} finally {
			if (interrupted)
				Thread.currentThread().interrupt();
		}
		if (multipleFailures != null)
			throw multipleFailures;
		if (firstFailure instanceof RuntimeException runtimeFailure)
			throw runtimeFailure;
		if (firstFailure != null)
			throw new IllegalStateException("An MCP event listener failed.", firstFailure);
	}
}
