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

import java.net.InetSocketAddress;
import java.util.Optional;

/** Runtime address of an HTTP or SSE transport listener. */
@ThreadSafe
public interface ServerListener {
	/**
	 * Returns the local address of the most recently started listener, including the port
	 * assigned by the operating system for port zero. The built-in servers retain this
	 * address after shutdown. Simulators and transports without a listener return empty.
	 *
	 * @return the bound listener address, when available
	 */
	@NonNull
	default Optional<@NonNull InetSocketAddress> getBoundAddress() {
		return Optional.empty();
	}
}
