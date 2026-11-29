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

import javax.annotation.concurrent.NotThreadSafe;

/**
 * The combined replay and live backlog exceeded the connection queue capacity before handoff.
 * The connection is closed and its backlog discarded. Applications can resume from durable
 * history or request a new snapshot on reconnect.
 */
@NotThreadSafe
public final class SseReplayOverflowException extends IllegalStateException {
	/** Creates the termination cause for a replay that exceeded its connection queue capacity. */
	public SseReplayOverflowException() {
		super("SSE replay exceeded the connection queue capacity before handoff");
	}
}
