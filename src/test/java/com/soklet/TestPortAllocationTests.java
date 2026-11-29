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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestPortAllocationTests {
	@Test
	void independentTestJvmsClaimDistinctPortsBeforeListenersStart(@TempDir Path output) throws Exception {
		Path firstPorts = output.resolve("first");
		Path secondPorts = output.resolve("second");
		Process first = startProbe(firstPorts, secondPorts);
		try {
			Process second = startProbe(secondPorts, firstPorts);
			try {
				assertTrue(first.waitFor(20, TimeUnit.SECONDS), "First port allocator timed out");
				assertTrue(second.waitFor(20, TimeUnit.SECONDS), "Second port allocator timed out");
				assertEquals(0, first.exitValue());
				assertEquals(0, second.exitValue());
				assertTrue(Collections.disjoint(Files.readAllLines(firstPorts), Files.readAllLines(secondPorts)),
						"Independent test JVMs issued the same TCP port");
			} finally {
				second.destroyForcibly().waitFor();
			}
		} finally {
			first.destroyForcibly().waitFor();
		}
	}

	private static Process startProbe(Path ownPorts, Path peerPorts) throws Exception {
		return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
				TestPortAllocationTests.class.getName(), ownPorts.toString(), peerPorts.toString())
				.inheritIO().start();
	}

	public static void main(String[] args) throws Exception {
		List<String> ports = new ArrayList<>();
		for (int i = 0; i < 150; i++)
			ports.add(Integer.toString(TestSupport.findFreePort()));
		Files.write(Path.of(args[0]), ports);
		// Keep this JVM's reservations until the other JVM has claimed all of its ports.
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		while (!Files.exists(Path.of(args[1]))) {
			if (System.nanoTime() >= deadline)
				throw new AssertionError("Peer port allocator did not finish");
			Thread.sleep(10);
		}
	}
}
