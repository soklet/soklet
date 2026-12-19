/*
 * Copyright 2022-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet.internal.mcp.protocol;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.io.Serial;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/**
 * Bounded FIFO for the MCP protocol executor.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class McpProtocolWorkQueue extends LinkedBlockingQueue<@NonNull Runnable> {
	@Serial
	private static final long serialVersionUID = 1L;
	private final transient @Nullable Consumer<@NonNull McpProtocolWorkQueue> schedulingHint;

	McpProtocolWorkQueue(int capacity) {
		this(capacity, null);
	}

	// Tests can make space between attempts without depending on OS scheduling.
	McpProtocolWorkQueue(int capacity, @Nullable Consumer<@NonNull McpProtocolWorkQueue> schedulingHint) {
		super(capacity);
		this.schedulingHint = schedulingHint;
	}

	@Override
	public boolean offer(@NonNull Runnable task) {
		if (super.offer(task)) return true;

		// A burst can fill the queue before a signaled worker gets a CPU.
		// Give it one scheduling opportunity and recheck without waiting for
		// space. Protocol admission can hold the execution boundary lock here.
		// Keep the hint nonblocking and retry only once.
		if (schedulingHint == null)
			Thread.yield();
		else
			schedulingHint.accept(this);
		return super.offer(task);
	}
}
