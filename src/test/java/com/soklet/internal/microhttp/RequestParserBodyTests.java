package com.soklet.internal.microhttp;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

class RequestParserBodyTests {
	private static final String CHUNKED =
			"POST /upload HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\n";

	private static byte[] ascii(String text) {
		return text.getBytes(StandardCharsets.US_ASCII);
	}

	private static byte[] header(int size) {
		return ascii("PUT /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + size + "\r\n\r\n");
	}

	@Test
	void chunkSizeMustFitRemainingBudgetAsSoonAsLineCompletes() {
		byte[] wire = ascii(CHUNKED + "3\r\nabc\r\n04;note=\"second\"\r\n");
		for (int split = 0; split < wire.length; split++) {
			ByteTokenizer tokenizer = new ByteTokenizer();
			RequestParser parser = new RequestParser(tokenizer, null, 6);
			Assertions.assertFalse(parser.parse(ByteBuffer.wrap(wire, 0, split)));
			ByteBuffer rest = ByteBuffer.wrap(wire, split, wire.length - split);
			RequestTooLargeException failure = Assertions.assertThrows(
					RequestTooLargeException.class, () -> parser.parse(rest));
			Assertions.assertEquals(RequestTooLargeException.Reason.CONTENT, failure.reason());
			Assertions.assertEquals(wire.length, parser.failureBoundaryExclusive());
			Assertions.assertNull(parser.request().body());
		}
	}

	@Test
	void partialChunksIncludeFramingAndDeclaredBytesInTheAggregateLimit() {
		byte[] prefix = ascii(CHUNKED + "3\r\nabc\r\n3\r\n");
		byte[] tail = ascii("def\r\n0\r\n\r\n");
		int wireLength = prefix.length + tail.length;
		ByteTokenizer tokenizer = new ByteTokenizer();
		RequestParser parser = new RequestParser(tokenizer);
		Assertions.assertFalse(parser.parse(ByteBuffer.wrap(prefix)));
		for (int i = 0; i < tail.length; i++) {
			Assertions.assertTrue(parser.declaredLengthExceedsAggregateLimit(wireLength - 1));
			Assertions.assertFalse(parser.declaredLengthExceedsAggregateLimit(wireLength));
			Assertions.assertEquals(i == tail.length - 1, parser.parse(ByteBuffer.wrap(tail, i, 1)));
		}
		Assertions.assertArrayEquals(ascii("abcdef"), parser.request().parsedBody());

		tokenizer.compact();
		parser.reset();
		Assertions.assertFalse(parser.parse(ByteBuffer.wrap(ascii(CHUNKED + "7fffffff\r\n"))));
		Assertions.assertTrue(parser.declaredLengthExceedsAggregateLimit(Integer.MAX_VALUE));
	}

	@Test
	void chunkedBodySurvivesCompactionManyTinyChunksAndPipelining() {
		String before = "GET /before HTTP/1.1\r\nHost: a\r\n\r\n";
		String after = "GET /after HTTP/1.1\r\nHost: a\r\n\r\n";
		String prefix = CHUNKED + "3;ext\r\none\r\n";
		String payload = "a".repeat(16384);
		String expected = "one" + "x".repeat(10000) + payload;
		String suffix = "1\r\nx\r\n".repeat(10000) + "4000\r\n" + payload + "\r\n0\r\nX-End: ok\r\n\r\n";
		ByteTokenizer tokenizer = new ByteTokenizer();
		RequestParser parser = new RequestParser(tokenizer, null, expected.length());
		Assertions.assertTrue(parser.parse(ByteBuffer.wrap(ascii(before + prefix))));
		tokenizer.compact();
		parser.reset();
		Assertions.assertFalse(parser.parse());
		// The next read moves the first chunk's data when reclaiming the preceding request.
		ByteBuffer input = ByteBuffer.wrap(ascii(suffix + after));
		int split = 7001;
		while (split < suffix.length()) {
			Assertions.assertFalse(parser.parse(input.limit(split)));
			split += 7001;
		}
		Assertions.assertTrue(parser.parse(input.limit(input.capacity())));
		MicrohttpRequest upload = parser.request();
		Assertions.assertEquals(prefix.length() + suffix.length(), upload.observedWireByteCount());
		tokenizer.compact();
		parser.reset();
		Assertions.assertTrue(parser.parse());
		Assertions.assertEquals("/after", parser.request().parsedUri());
		Assertions.assertArrayEquals(ascii(expected), upload.parsedBody());
	}

	@Test
	void malformedTrailerCapturesOriginalFramingButNoPipelineBytes() {
		String partial = CHUNKED + "3;extension\r\none\r\n2\r\n\r\n\r\n0\r\n";
		String malformed = "No-Colon\r\n";
		ByteTokenizer tokenizer = new ByteTokenizer();
		RequestParser parser = new RequestParser(tokenizer);
		Assertions.assertFalse(parser.parse(ByteBuffer.wrap(ascii(partial))));
		ByteBuffer next = ByteBuffer.wrap(ascii(malformed + "GET /secret HTTP/1.1\r\nHost: x\r\n\r\n"));
		Assertions.assertThrows(MalformedRequestException.class, () -> parser.parse(next));
		ByteTokenizer.CapturedPrefix capture = tokenizer.capturePrefixAndRelease(
				parser.failureBoundaryExclusive(), Integer.MAX_VALUE);
		Assertions.assertArrayEquals(ascii(partial + malformed), capture.bytes());
	}

	@Test
	void fragmentedBodyEndsAtItsDeclaredLengthEvenWithPipelinedBytes() {
		byte[] body = new byte[130_123];
		new Random(12).nextBytes(body);
		byte[] header = header(body.length);
		byte[] before = ascii("GET /before HTTP/1.1\r\nHost: localhost\r\n\r\n");
		byte[] after = ascii("GET /after HTTP/1.1\r\nHost: localhost\r\n\r\n");
		int wireLength = header.length + body.length;
		for (int stride : new int[]{1, 8191, 16384, 65536}) {
			ByteTokenizer tokenizer = new ByteTokenizer();
			RequestParser parser = new RequestParser(tokenizer);
			ByteBuffer input = ByteBuffer.allocateDirect(before.length + wireLength + after.length);
			input.put(before).put(header).put(body).put(after).flip();
			int start = before.length + header.length + 1;
			Assertions.assertTrue(parser.parse(input.limit(start)));
			tokenizer.compact();
			parser.reset();
			Assertions.assertFalse(parser.parse());
			Assertions.assertTrue(parser.declaredLengthExceedsAggregateLimit(wireLength - 1));
			Assertions.assertFalse(parser.declaredLengthExceedsAggregateLimit(wireLength));

			while (input.position() + stride < before.length + wireLength)
				Assertions.assertFalse(parser.parse(input.limit(input.position() + stride)));
			Assertions.assertTrue(parser.parse(input.limit(input.capacity())));
			MicrohttpRequest upload = parser.request();
			Assertions.assertEquals(wireLength, upload.observedWireByteCount());
			Assertions.assertEquals(input.capacity(), tokenizer.totalBytesAdded());
			Assertions.assertEquals(after.length, tokenizer.remaining());
			tokenizer.compact();
			parser.reset();
			Assertions.assertTrue(parser.parse());
			Assertions.assertEquals("/after", parser.request().parsedUri());
			Assertions.assertEquals(after.length, parser.request().observedWireByteCount());
			Assertions.assertArrayEquals(body, upload.parsedBody());
			Assertions.assertTrue(tokenizer.capacity() <= 8192);
		}
	}

	@Test
	void incompleteBodyRetainsReceivedBytesForBoundedTimeoutCapture() {
		byte[] header = header(5 * 1024 * 1024);
		byte[] partial = new byte[73_981];
		new Random(34).nextBytes(partial);
		byte[] wire = ByteBuffer.allocate(header.length + partial.length).put(header).put(partial).array();
		for (int limit : new int[]{0, header.length, 9_001, 52_468, wire.length + 1}) {
			ByteTokenizer tokenizer = new ByteTokenizer();
			RequestParser parser = new RequestParser(tokenizer);
			Assertions.assertFalse(parser.parse(ByteBuffer.wrap(header)));
			Assertions.assertFalse(parser.parse(ByteBuffer.wrap(partial, 0, 1)));
			Assertions.assertTrue(tokenizer.capacity() <= 8192);
			for (int offset = 1; offset < partial.length; offset += 7000)
				Assertions.assertFalse(parser.parse(ByteBuffer.wrap(partial, offset, Math.min(7000, partial.length - offset))));

			Assertions.assertTrue(tokenizer.capacity() <= 2 * wire.length);
			Assertions.assertNull(parser.request().body());
			Assertions.assertEquals(wire.length, tokenizer.size());
			ByteTokenizer.CapturedPrefix capture = tokenizer.capturePrefixAndRelease(
					tokenizer.rawPosition() + tokenizer.remaining(), limit);
			Assertions.assertEquals(wire.length, capture.observedByteCount());
			Assertions.assertEquals(limit < wire.length, capture.truncated());
			Assertions.assertArrayEquals(Arrays.copyOf(wire, Math.min(limit, wire.length)), capture.bytes());
			Assertions.assertEquals(0, tokenizer.capacity());
		}
	}

	@Test
	void partialBodyReusesSpaceFromAnExactHalfBufferPredecessor() {
		byte[] before = ascii("GET / HTTP/1.1\r\nHost: localhost\r\nX-Pad: ");
		ByteBuffer first = ByteBuffer.allocate(8192);
		first.put(before).put(ascii("a".repeat(4096 - before.length - 4))).put(ascii("\r\n\r\n"));
		byte[] header = header(65536);
		first.put(header).position(first.capacity()).flip();
		ByteTokenizer tokenizer = new ByteTokenizer();
		RequestParser parser = new RequestParser(tokenizer);
		Assertions.assertTrue(parser.parse(first));
		tokenizer.compact();
		parser.reset();
		Assertions.assertFalse(parser.parse());
		Assertions.assertFalse(parser.parse(ByteBuffer.wrap(new byte[]{7})));
		Assertions.assertEquals(4097, tokenizer.size());
		Assertions.assertEquals(8192, tokenizer.capacity());
		byte[] expected = Arrays.copyOfRange(first.array(), 4096, 8193);
		expected[4096] = 7;
		Assertions.assertArrayEquals(expected, tokenizer.capturePrefixAndRelease(
				tokenizer.rawPosition() + tokenizer.remaining(), Integer.MAX_VALUE).bytes());
	}

	@Test
	void malformedRequestAfterBodyCapturesOnlyItsOwnPrefix() {
		ByteTokenizer tokenizer = new ByteTokenizer();
		RequestParser parser = new RequestParser(tokenizer);
		byte[] malformed = ascii("GET /next HTTP/1.1\r\nInvalid-Header\r\n");
		byte[] secret = ascii("GET /secret HTTP/1.1\r\nHost: localhost\r\n\r\n");
		Assertions.assertFalse(parser.parse(ByteBuffer.wrap(header(15_001))));
		Assertions.assertFalse(parser.parse(ByteBuffer.wrap(new byte[15_000])));
		ByteBuffer lastRead = ByteBuffer.allocate(1 + malformed.length + secret.length);
		Assertions.assertTrue(parser.parse(lastRead.put((byte) 7).put(malformed).put(secret).flip()));
		tokenizer.compact();
		parser.reset();
		Assertions.assertThrows(MalformedRequestException.class, parser::parse);
		ByteTokenizer.CapturedPrefix capture = tokenizer.capturePrefixAndRelease(
				parser.failureBoundaryExclusive(), Integer.MAX_VALUE);
		Assertions.assertArrayEquals(malformed, capture.bytes());
		Assertions.assertEquals(malformed.length, capture.observedByteCount());
	}
}
