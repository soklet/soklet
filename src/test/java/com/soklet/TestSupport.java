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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.BindException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
final class TestSupport {
	private static final int FIRST_PORT = 20_000;
	private static final int END_PORT = 32_768;
	private static final int BLOCK_SIZE = 128;
	private static final List<DatagramSocket> BLOCK_RESERVATIONS = new ArrayList<>();
	private static int nextPort = FIRST_PORT;

	private TestSupport() {}

	/**
	 * Use port zero and getBoundAddress() when the client can discover the listener.
	 * For fixtures that need a port in advance, each JVM claims its own blocks
	 * below the usual ephemeral range. It never issues the same TCP port twice.
	 */
	static synchronized int findFreePort() throws IOException {
		while (nextPort < END_PORT) {
			if ((nextPort - FIRST_PORT) % BLOCK_SIZE == 0 && !reserveBlock(nextPort)) {
				nextPort += BLOCK_SIZE;
				continue;
			}
			int candidate = nextPort++;
			if (isBindable(candidate))
				return candidate;
		}
		throw new IOException("No available test ports between " + FIRST_PORT + " and " + (END_PORT - 1));
	}

	// Each block has one exclusive loopback UDP socket. Its owner can still
	// bind TCP listeners at every port in the block. The OS releases the
	// reservation on JVM exit, including after a failed or killed test run.
	private static boolean reserveBlock(int firstPort) throws SocketException {
		DatagramSocket reservation = new DatagramSocket(null);
		try {
			reservation.setReuseAddress(false);
			reservation.bind(new InetSocketAddress("127.0.0.1", firstPort));
			BLOCK_RESERVATIONS.add(reservation);
			return true;
		} catch (BindException occupied) {
			return false;
		} finally {
			if (!reservation.isBound())
				reservation.close();
		}
	}

	/**
	 * Probes the way the servers under test bind - the wildcard address, without
	 * {@code SO_REUSEADDR} - so a port that is still held, or lingering in
	 * {@code TIME_WAIT}, is skipped here instead of failing inside the server.
	 */
	private static boolean isBindable(int port) {
		try (ServerSocket serverSocket = new ServerSocket()) {
			serverSocket.setReuseAddress(false);
			serverSocket.bind(new InetSocketAddress(port), 1);
			return true;
		} catch (IOException ignored) {
			return false;
		}
	}

	static byte[] readAll(InputStream in) throws IOException {
		if (in == null) return new byte[0];
		try (InputStream is = in) {
			ByteArrayOutputStream bos = new ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			int n;
			while ((n = is.read(buf)) != -1) {
				bos.write(buf, 0, n);
			}
			return bos.toByteArray();
		}
	}

	static Socket connectWithRetry(String host, int port, int timeoutMs) throws IOException, InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		IOException last = null;
		while (System.currentTimeMillis() < deadline) {
			try {
				Socket s = new Socket();
				s.connect(new InetSocketAddress(host, port), Math.max(250, timeoutMs / 2));
				return s;
			} catch (IOException e) {
				last = e;
				Thread.sleep(30);
			}
		}
		throw (last != null ? last : new IOException("Unable to connect to " + host + ":" + port));
	}
}
