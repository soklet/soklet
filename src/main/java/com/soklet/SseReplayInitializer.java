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

/**
 * Reads application history for a client already subscribed to live broadcasts.
 * A shared initializer may run concurrently for different clients.
 */
@ThreadSafe
@FunctionalInterface
public interface SseReplayInitializer {
	/**
	 * Queues historical events before retained live broadcasts are delivered.
	 *
	 * @param cursor the application-supplied starting position
	 * @param unicaster the connection's one-time replay writer
	 * @throws Exception when replay cannot complete
	 */
	void initialize(@Nullable String cursor, @NonNull SseUnicaster unicaster) throws Exception;
}
