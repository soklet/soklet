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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * HotSpot never JIT-compiles a method whose bytecode is longer than 8,000 bytes
 * ({@code -XX:+DontCompileHugeMethods}, the default), so such a method stays interpreted however often it runs.
 * Javac copies a {@code finally} block to every exit of its {@code try}, which is how a method grows past the limit
 * without looking unusually long in source.
 * <p>
 * Static initializers run once and are exempt.
 */
@ThreadSafe
public class MethodBytecodeSizeTests {
	// HotSpot's HugeMethodLimit: a method whose code is longer is not compiled.
	private static final long HUGE_METHOD_LIMIT = 8_000L;

	@Test
	void noMainMethodIsTooLargeForTheJitCompiler() throws Exception {
		Path classesRoot = Path.of(Soklet.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		Assertions.assertTrue(Files.isDirectory(classesRoot), () -> "Expected a class directory, found " + classesRoot);

		List<Path> classFiles;
		try (var paths = Files.walk(classesRoot)) {
			classFiles = paths.filter(Files::isRegularFile)
					.filter(path -> path.getFileName().toString().endsWith(".class"))
					.sorted().toList();
		}

		List<String> oversized = new ArrayList<>();
		long handshakeHandlerSize = -1L;

		for (Path classFile : classFiles) {
			String className = classesRoot.relativize(classFile).toString()
					.replace(classFile.getFileSystem().getSeparator(), ".");
			className = className.substring(0, className.length() - ".class".length());

			for (MethodCode method : methodCodes(Files.readAllBytes(classFile))) {
				if (className.equals("com.soklet.DefaultSseServer") && method.name().equals("handleClientSocketChannel"))
					handshakeHandlerSize = method.codeLength();
				if (method.name().equals("<clinit>"))
					continue;
				if (method.codeLength() > HUGE_METHOD_LIMIT)
					oversized.add(className + "#" + method.name() + method.descriptor() + ": " + method.codeLength() + " bytes");
			}
		}

		// Shows the scan read real methods rather than passing on an empty or misparsed tree.
		Assertions.assertTrue(handshakeHandlerSize > 0L,
				"Did not find DefaultSseServer#handleClientSocketChannel under " + classesRoot);
		Assertions.assertEquals(List.of(), oversized,
				"HotSpot does not JIT-compile methods over " + HUGE_METHOD_LIMIT + " bytes of bytecode. "
						+ "Split these methods, for example by moving a large finally block or a rarely used branch into its own method.");
	}

	private record MethodCode(@NonNull String name, @NonNull String descriptor, long codeLength) {}

	// Reads just enough of the class file format (JVMS chapter 4) to find each method's Code attribute.
	@NonNull
	private static List<@NonNull MethodCode> methodCodes(byte @NonNull [] classBytes) throws IOException {
		DataInputStream in = new DataInputStream(new ByteArrayInputStream(classBytes));
		if (in.readInt() != 0xCAFEBABE)
			throw new IOException("Not a class file");
		in.skipNBytes(4); // minor_version, major_version

		int constantPoolCount = in.readUnsignedShort();
		String[] utf8 = new String[constantPoolCount];
		for (int i = 1; i < constantPoolCount; i++) {
			int tag = in.readUnsignedByte();
			switch (tag) {
				case 1 -> utf8[i] = in.readUTF(); // CONSTANT_Utf8 uses the same modified UTF-8 as DataInput
				case 3, 4 -> in.skipNBytes(4); // Integer, Float
				case 5, 6 -> { // Long, Double take two slots
					in.skipNBytes(8);
					i++;
				}
				case 7, 8, 16, 19, 20 -> in.skipNBytes(2); // Class, String, MethodType, Module, Package
				case 9, 10, 11, 12, 17, 18 -> in.skipNBytes(4); // refs, NameAndType, Dynamic, InvokeDynamic
				case 15 -> in.skipNBytes(3); // MethodHandle
				default -> throw new IOException("Unknown constant pool tag " + tag);
			}
		}

		in.skipNBytes(6); // access_flags, this_class, super_class
		in.skipNBytes(2L * in.readUnsignedShort()); // interfaces

		int fieldCount = in.readUnsignedShort();
		for (int i = 0; i < fieldCount; i++) {
			in.skipNBytes(6); // access_flags, name_index, descriptor_index
			int attributeCount = in.readUnsignedShort();
			for (int j = 0; j < attributeCount; j++) {
				in.skipNBytes(2);
				in.skipNBytes(Integer.toUnsignedLong(in.readInt()));
			}
		}

		List<MethodCode> result = new ArrayList<>();
		int methodCount = in.readUnsignedShort();
		for (int i = 0; i < methodCount; i++) {
			in.skipNBytes(2); // access_flags
			String name = utf8[in.readUnsignedShort()];
			String descriptor = utf8[in.readUnsignedShort()];
			int attributeCount = in.readUnsignedShort();
			for (int j = 0; j < attributeCount; j++) {
				String attributeName = utf8[in.readUnsignedShort()];
				long attributeLength = Integer.toUnsignedLong(in.readInt());
				if ("Code".equals(attributeName)) {
					in.skipNBytes(4); // max_stack, max_locals
					long codeLength = Integer.toUnsignedLong(in.readInt());
					in.skipNBytes(attributeLength - 8L);
					result.add(new MethodCode(name, descriptor, codeLength));
				} else {
					in.skipNBytes(attributeLength);
				}
			}
		}
		return result;
	}
}
