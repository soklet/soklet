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

/**
 * Checked setup or catch-up work for an accepted Server-Sent Event client.
 * <p>
 * Events and comments queued by the initializer are delivered only after it returns successfully and the
 * connection joins its broadcaster. Queued writes are subject to
 * {@link SseServer.Builder#connectionQueueCapacity(Integer)}. Initialization must be bounded; this callback
 * is not an indefinite producer running after connection activation. An initializer failure terminates the
 * connection; queued writes are discarded. The accepted response has already been written, so an initializer
 * exception is reported by the stream-termination callbacks with {@link StreamTerminationReason#PRODUCER_FAILED}
 * and its cause. Queue overflow elects {@link StreamTerminationReason#BACKPRESSURE}, even when caught by
 * the initializer. An earlier termination reason still wins. Establishment observation precedes termination
 * observation even if initialization never activates the connection. Do not retain the unicaster after this callback returns.
 * Peer disconnection, server shutdown, or {@link SseServer#terminateConnections(java.util.function.Predicate)}
 * can prevent an initializer from entering or request interruption of one already in progress.
 * Initialization should cooperate with interruption; its lifecycle capacity remains reserved
 * until the callback physically returns.
 * <p>
 * If another termination wins first, an independent initializer failure can produce a
 * {@link LogEventType#SSE_SERVER_INTERNAL_ERROR} with the request, resource method, and throwable.
 * This includes an independent backend {@link java.net.SocketTimeoutException}. A blocking
 * {@link java.net.Socket} read on a platform thread can time out after cancellation. On a virtual
 * thread, interrupting the read can close the socket and end the read as part of cancellation.
 * The built-in server runs an initializer on its handshake-handler worker, a virtual thread unless
 * {@link SseServer.Builder#requestHandlerExecutorServiceSupplier(java.util.function.Supplier)} supplies
 * platform threads. {@link Simulator#performSseRequest(Request)} runs it on a platform thread. A wrapper around the
 * elected cause, a termination-induced interrupt, or use of the closed unicaster alone produces no
 * additional diagnostic. Each stream has one cleanup diagnostic allowance. Once an overdue cleanup
 * consumes it, a later initializer failure cannot produce another log event.
 * <p>
 * One initializer instance may be reused concurrently for different clients. Captured application state must
 * support that reuse.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
@FunctionalInterface
public interface SseClientInitializer {
	/**
	 * Initializes an accepted client before its queued writes are delivered.
	 *
	 * @param sseUnicaster the unicaster for this one-time initialization
	 * @throws Exception if initialization fails
	 */
	void initialize(@NonNull SseUnicaster sseUnicaster) throws Exception;
}
