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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.concurrent.ThreadSafe;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.file.StandardOpenOption.READ;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class MarshaledResponseTests {
	@Test
	public void byte_array_body_is_exposed_as_body_descriptor() {
		byte[] bytes = new byte[]{1, 2, 3};

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(bytes)
				.build();

		Assertions.assertEquals(Long.valueOf(3), response.getBodyLength());
		Assertions.assertTrue(response.getBody().orElseThrow() instanceof MarshaledResponseBody.Bytes);
		Assertions.assertSame(bytes, ((MarshaledResponseBody.Bytes) response.getBody().orElseThrow()).getBytes());
	}

	@Test
	public void headers_and_cookies_are_immutable_snapshots() {
		List<String> headerValues = new ArrayList<>(List.of("first", "second"));
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("X-Example", headerValues);
		ResponseCookie cookie = ResponseCookie.with("session", "secret").build();
		List<ResponseCookie> cookies = new ArrayList<>(List.of(cookie));

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.headers(headers)
				.cookies(cookies)
				.build();

		headerValues.clear();
		headers.clear();
		cookies.clear();

		Assertions.assertEquals(List.of("first", "second"), response.getHeaders().get("x-example"));
		Assertions.assertEquals(List.of("first", "second"),
				List.copyOf(response.getHeaders().get("X-Example")));
		Assertions.assertEquals(List.of(cookie), response.getCookies());
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> response.getHeaders().put("X-Other", List.of("value")));
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> response.getHeaders().get("X-Example").add("third"));
		Assertions.assertThrows(UnsupportedOperationException.class,
				() -> response.getCookies().clear());
	}

	@Test
	public void direct_and_appended_headers_keep_order_and_immutability_across_the_compact_limit() throws Exception {
		String date = "Mon, 04 May 2026 01:02:03 GMT";
		for (int fieldCount : List.of(6, 7)) {
			List<String> values = new ArrayList<>(List.of("first", "first", "second"));
			Map<String, List<String>> source = new LinkedHashMap<>();
			source.put("X-Tag", values);
			for (int index = 1; index < fieldCount - 2; index++)
				source.put("X-Field-" + index, List.of("value"));
			MarshaledResponse initial = MarshaledResponse.withStatusCode(200).headers(source).build();
			MarshaledResponse appended = initial.appendingHeaders("Content-Length", "0", "Date", date);
			source.put("Content-Length", List.of("0"));
			source.put("Date", List.of(date));
			MarshaledResponse direct = MarshaledResponse.withStatusCode(200).headers(source).build();
			List<String> names = List.copyOf(source.keySet());
			source.clear();
			values.clear();

			Assertions.assertEquals(fieldCount - 2, initial.getHeaders().size());
			Assertions.assertEquals(direct.getHeaders(), appended.getHeaders());
			for (MarshaledResponse response : List.of(direct, appended)) {
				Map<String, List<String>> headers = response.getHeaders();
				for (Map<?, ?> snapshot : List.of(headers, roundTripHeaders(headers))) {
					Assertions.assertEquals(names, List.copyOf(snapshot.keySet()));
					Assertions.assertEquals(List.of("first", "first", "second"), snapshot.get("x-TAG"));
					Assertions.assertEquals(List.of("0"), snapshot.get("content-length"));
					Assertions.assertEquals(List.of(date), snapshot.get("DATE"));
					Assertions.assertEquals(headers.hashCode(), snapshot.hashCode());
					Assertions.assertThrows(UnsupportedOperationException.class, snapshot::clear);
					Assertions.assertThrows(UnsupportedOperationException.class,
							() -> ((List<?>) snapshot.get("x-tag")).clear());
				}
			}
		}
	}

	private static Map<?, ?> roundTripHeaders(Map<String, List<String>> headers) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
			output.writeObject(headers);
		}
		try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
			// Earlier versions can read the map only if it omits the new implementation class.
			input.setObjectInputFilter(info -> info.serialClass() == SmallResponseHeaders.class
					? ObjectInputFilter.Status.REJECTED : ObjectInputFilter.Status.UNDECIDED);
			return (Map<?, ?>) input.readObject();
		}
	}

	@Test
	public void mixed_case_response_headers_merge_occurrences_at_the_first_spelling() {
		Map<String, List<String>> source = new LinkedHashMap<>();
		List<String> more = new ArrayList<>(List.of("one", "two"));
		source.put("X-Tag", List.of("one"));
		source.put("X-Other", List.of("other"));
		source.put("x-TAG", more);
		MarshaledResponse response = MarshaledResponse.withStatusCode(200).headers(source).build();
		more.clear();
		source.clear();

		Assertions.assertEquals(List.of("X-Tag", "X-Other"), List.copyOf(response.getHeaders().keySet()));
		Assertions.assertEquals(List.of("one", "one", "two"), response.getHeaders().get("X-TAG"));
		Assertions.assertThrows(UnsupportedOperationException.class, () -> response.getHeaders().get("x-tag").clear());
	}

	@Test
	public void response_headers_merge_case_variants_without_sharing_mutable_lists() {
		Map<String, List<String>> source = new LinkedHashMap<>();
		List<String> first = new ArrayList<>(List.of("a"));
		List<String> last = new ArrayList<>(List.of("b", "b"));
		source.put("X-Tag", first);
		source.put("location", List.of("/explicit"));
		source.put("X-TAG", List.of());
		source.put("x-tag", List.of("a"));
		source.put("X-Other", last);
		source.put("x-TaG", last);
		source.put("X-Empty", List.of());
		var logical = Response.withRedirect(RedirectType.HTTP_302_FOUND, "/default").headers(source).build();
		var marshaled = MarshaledResponse.withStatusCode(302).headers(source).build();
		first.clear();
		last.clear();
		source.clear();

		for (var headers : List.of(logical.getHeaders(), marshaled.getHeaders())) {
			Assertions.assertEquals(List.of("X-Tag", "location", "X-Other", "X-Empty"), List.copyOf(headers.keySet()));
			Assertions.assertEquals(List.of("/explicit"), headers.get("Location"));
			Assertions.assertEquals(List.of("a", "a", "b", "b"), headers.get("X-TAG"));
			Assertions.assertEquals(List.of("b", "b"), headers.get("X-Other"));
			Assertions.assertEquals(List.of(), headers.get("x-empty"));
			Assertions.assertThrows(UnsupportedOperationException.class, () -> headers.get("X-Tag").clear());
		}

		source.put("X-Tag", List.of("ok"));
		source.put("x-Tag", List.of("bad\r\nvalue"));
		Assertions.assertThrows(IllegalArgumentException.class, () -> Response.withStatusCode(200).headers(source).build());
		Assertions.assertThrows(IllegalArgumentException.class, () -> MarshaledResponse.withStatusCode(200).headers(source).build());
	}

	@Test
	public void public_builder_header_contract_matches_latin1_wire_format() {
		String obsText = "\u0080\u0085\u00FF";
		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.headers(Map.of("X-Obs-Text", List.of(obsText)))
				.build();

		Assertions.assertEquals(List.of(obsText), response.getHeaders().get("X-Obs-Text"));
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> MarshaledResponse.withStatusCode(200)
						.headers(Map.of(" X-Leading-Space", List.of("value")))
						.build());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> MarshaledResponse.withStatusCode(200)
						.headers(Map.of("X-Delete", List.of("before\u007Fafter")))
						.build());
		Assertions.assertThrows(IllegalArgumentException.class,
				() -> MarshaledResponse.withStatusCode(200)
						.headers(Map.of("X-Non-Latin-1", List.of("before\u0100after")))
						.build());
	}

	@Test
	public void to_string_redacts_headers_and_cookies() {
		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Authorization", List.of("secret-token")))
				.cookies(List.of(ResponseCookie.with("session", "secret-cookie").build()))
				.body(new byte[]{1, 2, 3})
				.build();

		String value = response.toString();
		Assertions.assertTrue(value.contains("statusCode=200"));
		Assertions.assertTrue(value.contains("body=3 bytes"));
		Assertions.assertFalse(value.contains("secret-token"));
		Assertions.assertFalse(value.contains("secret-cookie"));
	}

	@Test
	public void byte_array_body_null_removes_body() {
		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(new byte[]{1, 2, 3})
				.body((byte[]) null)
				.build();

		Assertions.assertTrue(response.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
	}

	@Test
	public void body_descriptor_can_be_set_directly() {
		byte[] bytes = new byte[]{4, 5};
		MarshaledResponseBody body = new MarshaledResponseBody.Bytes(bytes);

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(body)
				.build();

		Assertions.assertEquals(Long.valueOf(2), response.getBodyLength());
		Assertions.assertSame(body, response.getBody().orElseThrow());
	}

	@Test
	public void body_descriptor_null_removes_body() {
		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(new MarshaledResponseBody.Bytes(new byte[]{1, 2, 3}))
				.body((MarshaledResponseBody) null)
				.build();

		Assertions.assertTrue(response.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
	}

	@Test
	public void stream_registers_writer_lazily_and_copier_preserves_or_replaces_it() {
		AtomicInteger invocationCount = new AtomicInteger();
		StreamingResponseWriter streamingResponseWriter = responseStream -> invocationCount.incrementAndGet();
		StreamingResponseWriter replacementWriter = responseStream -> invocationCount.incrementAndGet();
		MarshaledResponse.Builder builder = MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Content-Type", List.of("text/plain")));

		Assertions.assertSame(builder, builder.stream(streamingResponseWriter));
		MarshaledResponse response = builder.build();
		StreamingResponseBody.WriterBody writerBody = (StreamingResponseBody.WriterBody)
				response.getStreamingResponseBody().orElseThrow();
		Assertions.assertSame(streamingResponseWriter, writerBody.getWriter());
		Assertions.assertTrue(response.isStreaming());
		Assertions.assertTrue(response.getBody().isEmpty());
		Assertions.assertSame(writerBody, response.copy().finish().getStreamingResponseBody().orElseThrow());

		MarshaledResponse.Copier copier = response.copy();
		Assertions.assertSame(copier, copier.stream(replacementWriter));
		MarshaledResponse replacedResponse = copier.finish();
		Assertions.assertSame(replacementWriter,
				((StreamingResponseBody.WriterBody) replacedResponse.getStreamingResponseBody().orElseThrow()).getWriter());
		Assertions.assertSame(streamingResponseWriter, writerBody.getWriter());
		Assertions.assertEquals(response.getHeaders(), replacedResponse.getHeaders());
		Assertions.assertEquals(response.getStatusCode(), replacedResponse.getStatusCode());
		Assertions.assertEquals(0, invocationCount.get());
	}

	@Test
	public void stream_keeps_known_length_body_conflicts_until_explicitly_removed() {
		StreamingResponseWriter streamingResponseWriter = responseStream -> {
			// No-op
		};
		byte[] bytes = new byte[]{1, 2, 3};

		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.body(bytes).stream(streamingResponseWriter).build());
		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.stream(streamingResponseWriter).body(bytes).build());

		MarshaledResponse knownLengthResponse = MarshaledResponse.withStatusCode(200).body(bytes).build();
		MarshaledResponse.Copier copier = knownLengthResponse.copy().stream(streamingResponseWriter);
		Assertions.assertThrows(IllegalStateException.class, copier::finish);
		MarshaledResponse streamingResponse = copier.withoutBody().finish();
		Assertions.assertTrue(streamingResponse.getBody().isEmpty());
		Assertions.assertSame(streamingResponseWriter,
				((StreamingResponseBody.WriterBody) streamingResponse.getStreamingResponseBody().orElseThrow()).getWriter());
		Assertions.assertSame(bytes, ((MarshaledResponseBody.Bytes) knownLengthResponse.getBody().orElseThrow()).getBytes());
		Assertions.assertFalse(knownLengthResponse.isStreaming());
	}

	@Test
	public void stream_uses_existing_explicit_and_nullable_clearing_methods() {
		StreamingResponseWriter streamingResponseWriter = responseStream -> {
			throw new AssertionError("Clearing a stream must not invoke its writer");
		};
		byte[] bytes = new byte[]{1, 2, 3};
		MarshaledResponse explicitlyCleared = MarshaledResponse.withStatusCode(200)
				.stream(streamingResponseWriter).withoutStreamingResponseBody().body(bytes).build();
		MarshaledResponse nullCleared = MarshaledResponse.withStatusCode(200)
				.body(bytes).stream(streamingResponseWriter).streamingResponseBody(null).build();
		MarshaledResponse streamingResponse = MarshaledResponse.withStatusCode(200).stream(streamingResponseWriter).build();
		MarshaledResponse copiedExplicitlyCleared = streamingResponse.copy()
				.withoutStreamingResponseBody().body(bytes).finish();
		MarshaledResponse copiedNullCleared = streamingResponse.copy()
				.body(bytes).streamingResponseBody(null).finish();

		for (MarshaledResponse clearedResponse : List.of(explicitlyCleared, nullCleared,
				copiedExplicitlyCleared, copiedNullCleared)) {
			Assertions.assertFalse(clearedResponse.isStreaming());
			Assertions.assertTrue(clearedResponse.getStreamingResponseBody().isEmpty());
			Assertions.assertSame(bytes, ((MarshaledResponseBody.Bytes) clearedResponse.getBody().orElseThrow()).getBytes());
		}

		Assertions.assertTrue(streamingResponse.isStreaming());
	}

	@Test
	public void stream_rejects_null_without_replacing_the_current_writer() {
		StreamingResponseWriter streamingResponseWriter = responseStream -> {
			// No-op
		};
		MarshaledResponse.Builder builder = MarshaledResponse.withStatusCode(200).stream(streamingResponseWriter);
		Assertions.assertThrows(NullPointerException.class, () -> builder.stream(null));
		MarshaledResponse response = builder.build();
		Assertions.assertSame(streamingResponseWriter,
				((StreamingResponseBody.WriterBody) response.getStreamingResponseBody().orElseThrow()).getWriter());

		MarshaledResponse.Copier copier = response.copy();
		Assertions.assertThrows(NullPointerException.class, () -> copier.stream(null));
		Assertions.assertSame(streamingResponseWriter,
				((StreamingResponseBody.WriterBody) copier.finish().getStreamingResponseBody().orElseThrow()).getWriter());
	}

	@Test
	public void stream_obeys_existing_header_and_status_validation() {
		StreamingResponseWriter streamingResponseWriter = responseStream -> {
			// No-op
		};

		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(204)
				.stream(streamingResponseWriter).build());
		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(205)
				.stream(streamingResponseWriter).build());
		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.stream(streamingResponseWriter).build().copy().statusCode(205).finish());
		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Content-Length", List.of("10"))).stream(streamingResponseWriter).build());
		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.fromStatusCode(200).copy()
				.headers(Map.of("Transfer-Encoding", List.of("chunked"))).stream(streamingResponseWriter).finish());
	}

	@Test
	public void build_rejects_known_length_body_and_stream() {
		StreamingResponseBody stream = StreamingResponseBody.fromWriter(responseStream -> {
			// No-op
		});

		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.body(new byte[]{1, 2, 3})
				.streamingResponseBody(stream)
				.build());

		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.streamingResponseBody(stream)
				.body(new byte[]{1, 2, 3})
				.build());
	}

	@Test
	public void explicit_without_body_allows_switching_to_stream() {
		StreamingResponseBody stream = StreamingResponseBody.fromWriter(responseStream -> {
			// No-op
		});

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(new byte[]{1, 2, 3})
				.withoutBody()
				.streamingResponseBody(stream)
				.build();

		Assertions.assertTrue(response.getBody().isEmpty());
		Assertions.assertSame(stream, response.getStreamingResponseBody().orElseThrow());
		Assertions.assertTrue(response.isStreaming());
		Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
	}

	@Test
	public void explicit_without_stream_allows_switching_to_known_length_body() {
		StreamingResponseBody stream = StreamingResponseBody.fromWriter(responseStream -> {
			// No-op
		});

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.streamingResponseBody(stream)
				.withoutStreamingResponseBody()
				.body(new byte[]{1, 2, 3})
				.build();

		Assertions.assertTrue(response.getStreamingResponseBody().isEmpty());
		Assertions.assertTrue(response.getBody().isPresent());
		Assertions.assertFalse(response.isStreaming());
		Assertions.assertEquals(Long.valueOf(3), response.getBodyLength());
	}

	@Test
	public void streaming_response_rejects_known_length_headers() {
		StreamingResponseBody stream = StreamingResponseBody.fromWriter(responseStream -> {
			// No-op
		});

		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Content-Length", List.of("10")))
				.streamingResponseBody(stream)
				.build());

		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Transfer-Encoding", List.of("chunked")))
				.streamingResponseBody(stream)
				.build());
	}

	@Test
	public void streaming_response_rejects_bodyless_status_code() {
		Assertions.assertThrows(IllegalStateException.class, () -> MarshaledResponse.withStatusCode(204)
				.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> {
					// No-op
				}))
				.build());
	}

	@Test
	public void nullable_body_sources_remove_body(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);

		MarshaledResponse pathResponse = MarshaledResponse.withStatusCode(200)
				.body(file)
				.body((Path) null)
				.build();

		Assertions.assertTrue(pathResponse.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), pathResponse.getBodyLength());

		MarshaledResponse byteBufferResponse = MarshaledResponse.withStatusCode(200)
				.body(ByteBuffer.wrap(new byte[]{1, 2, 3}))
				.body((ByteBuffer) null)
				.build();

		Assertions.assertTrue(byteBufferResponse.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), byteBufferResponse.getBodyLength());
	}

	@Test
	public void multi_argument_body_sources_reject_null_source() {
		Assertions.assertThrows(NullPointerException.class,
				() -> MarshaledResponse.withStatusCode(200).body((Path) null, 0L, 3L));

		Assertions.assertThrows(NullPointerException.class,
				() -> MarshaledResponse.withStatusCode(200).body((FileChannel) null, 0L, 3L, true));
	}

	@Test
	public void nullable_byte_array_body_can_flow_through_with_response_builder() {
		byte[] body = null;

		MarshaledResponse response = MarshaledResponse.withResponse(Response.fromStatusCode(204))
				.headers(Map.of("Content-Type", List.of("application/json;charset=UTF-8")))
				.body(body)
				.build();

		Assertions.assertEquals(Integer.valueOf(204), response.getStatusCode());
		Assertions.assertEquals(List.of("application/json;charset=UTF-8"), response.getHeaders().get("Content-Type"));
		Assertions.assertTrue(response.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
	}

	@Test
	public void missing_body_has_zero_length() {
		MarshaledResponse response = MarshaledResponse.fromStatusCode(204);

		Assertions.assertTrue(response.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
	}

	@Test
	public void copier_preserves_and_can_clear_body_descriptor() {
		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(new byte[]{1})
				.build();

		MarshaledResponse copied = response.copy().finish();
		Assertions.assertTrue(copied.getBody().orElseThrow() instanceof MarshaledResponseBody.Bytes);
		Assertions.assertEquals(Long.valueOf(1), copied.getBodyLength());

		MarshaledResponse cleared = response.copy()
				.withoutBody()
				.finish();

		Assertions.assertTrue(cleared.getBody().isEmpty());
		Assertions.assertEquals(Long.valueOf(0), cleared.getBodyLength());
	}

	@Test
	public void file_body_is_exposed_as_body_descriptor(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(file)
				.build();

		Assertions.assertEquals(Long.valueOf(6), response.getBodyLength());
		Assertions.assertTrue(response.getBody().orElseThrow() instanceof MarshaledResponseBody.File);
		MarshaledResponseBody.File body = (MarshaledResponseBody.File) response.getBody().orElseThrow();
		Assertions.assertEquals(file, body.getPath());
		Assertions.assertEquals(Long.valueOf(0), body.getOffset());
		Assertions.assertEquals(Long.valueOf(6), body.getCount());
		Assertions.assertEquals("abcdef", new String(response.bodyBytesOrEmpty(), StandardCharsets.UTF_8));
	}

	@Test
	public void with_file_builds_marshaled_file_response(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);
		Instant lastModified = Instant.parse("2026-05-04T01:02:03Z");

		MarshaledResponse response = MarshaledResponse.withFile(file, Request.fromPath(HttpMethod.GET, "/example.txt"))
				.contentType("text/plain; charset=UTF-8")
				.entityTag(EntityTag.fromStrongValue("v1"))
				.lastModified(lastModified)
				.cacheControl("public, max-age=60")
				.build();

		Assertions.assertEquals(200, response.getStatusCode());
		Assertions.assertEquals(List.of("text/plain; charset=UTF-8"), response.getHeaders().get("Content-Type"));
		Assertions.assertEquals(List.of("\"v1\""), response.getHeaders().get("ETag"));
		Assertions.assertEquals(List.of("Mon, 04 May 2026 01:02:03 GMT"), response.getHeaders().get("Last-Modified"));
		Assertions.assertEquals(List.of("public, max-age=60"), response.getHeaders().get("Cache-Control"));
		Assertions.assertEquals(List.of("bytes"), response.getHeaders().get("Accept-Ranges"));
		Assertions.assertEquals(Long.valueOf(6), response.getBodyLength());
		Assertions.assertTrue(response.getBody().orElseThrow() instanceof MarshaledResponseBody.File);
		MarshaledResponseBody.File body = (MarshaledResponseBody.File) response.getBody().orElseThrow();
		Assertions.assertEquals(file, body.getPath());
		Assertions.assertEquals(Long.valueOf(0), body.getOffset());
		Assertions.assertEquals(Long.valueOf(6), body.getCount());
	}

	@Test
	public void file_slice_body_uses_requested_offset_and_count(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);

		MarshaledResponse response = MarshaledResponse.withStatusCode(206)
				.body(file, 2L, 3L)
				.build();

		Assertions.assertEquals(Long.valueOf(3), response.getBodyLength());
		MarshaledResponseBody.File body = (MarshaledResponseBody.File) response.getBody().orElseThrow();
		Assertions.assertEquals(Long.valueOf(2), body.getOffset());
		Assertions.assertEquals(Long.valueOf(3), body.getCount());
		Assertions.assertEquals("cde", new String(response.bodyBytesOrEmpty(), StandardCharsets.UTF_8));
	}

	@Test
	public void file_channel_body_respects_close_on_complete_when_materialized(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);
		FileChannel fileChannel = FileChannel.open(file, READ);

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(fileChannel, 1L, 4L, true)
				.build();

		Assertions.assertEquals(Long.valueOf(4), response.getBodyLength());
		Assertions.assertEquals("bcde", new String(response.bodyBytesOrEmpty(), StandardCharsets.UTF_8));
		Assertions.assertFalse(fileChannel.isOpen());
	}

	@Test
	public void without_body_closes_owned_file_channel_body(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);
		FileChannel fileChannel = FileChannel.open(file, READ);

		try {
			MarshaledResponse response = MarshaledResponse.withStatusCode(200)
					.body(fileChannel, 1L, 4L, true)
					.withoutBody()
					.build();

			Assertions.assertTrue(response.getBody().isEmpty());
			Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
			Assertions.assertFalse(fileChannel.isOpen());
		} finally {
			if (fileChannel.isOpen())
				fileChannel.close();
		}
	}

	@Test
	public void without_body_does_not_close_borrowed_file_channel_body(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);
		FileChannel fileChannel = FileChannel.open(file, READ);

		try {
			MarshaledResponse response = MarshaledResponse.withStatusCode(200)
					.body(fileChannel, 1L, 4L, false)
					.withoutBody()
					.build();

			Assertions.assertTrue(response.getBody().isEmpty());
			Assertions.assertEquals(Long.valueOf(0), response.getBodyLength());
			Assertions.assertTrue(fileChannel.isOpen());
		} finally {
			fileChannel.close();
		}
	}

	@Test
	public void default_head_response_closes_owned_file_channel_body(@TempDir Path tempDir) throws IOException {
		Path file = tempDir.resolve("example.txt");
		Files.writeString(file, "abcdef", StandardCharsets.UTF_8);
		FileChannel fileChannel = FileChannel.open(file, READ);

		try {
			MarshaledResponse getResponse = MarshaledResponse.withStatusCode(200)
					.body(fileChannel, 0L, 6L, true)
					.build();
			MarshaledResponse headResponse = DefaultResponseMarshaler.defaultInstance().forHead(
					Request.withPath(HttpMethod.HEAD, "/example.txt").build(), getResponse);

			Assertions.assertTrue(headResponse.getBody().isEmpty());
			Assertions.assertEquals(List.of("6"), headResponse.getHeaders().get("Content-Length"));
			Assertions.assertTrue(fileChannel.isOpen(), "Projection is not terminal delivery");
			headResponse.close();
			Assertions.assertFalse(fileChannel.isOpen());
		} finally {
			if (fileChannel.isOpen())
				fileChannel.close();
		}
	}

	@Test
	public void default_head_response_omits_content_length_for_streaming_body() {
		MarshaledResponse getResponse = MarshaledResponse.withStatusCode(200)
				.headers(Map.of("Content-Type", List.of("text/plain; charset=UTF-8")))
				.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> responseStream.write(new byte[]{1, 2, 3})))
				.build();
		MarshaledResponse headResponse = DefaultResponseMarshaler.defaultInstance().forHead(
				Request.withPath(HttpMethod.HEAD, "/stream").build(), getResponse);

		Assertions.assertTrue(headResponse.getBody().isEmpty());
		Assertions.assertTrue(headResponse.getStreamingResponseBody().isEmpty());
		Assertions.assertFalse(headResponse.getHeaders().containsKey("Content-Length"));
		Assertions.assertEquals(List.of("text/plain; charset=UTF-8"), headResponse.getHeaders().get("Content-Type"));
	}

	@Test
	public void file_body_rejects_non_regular_path(@TempDir Path tempDir) {
		Assertions.assertThrows(IllegalArgumentException.class, () -> MarshaledResponse.withStatusCode(200).body(tempDir));
	}

	@Test
	public void byte_buffer_body_uses_remaining_slice_without_mutating_caller() {
		ByteBuffer buffer = ByteBuffer.wrap("abcdef".getBytes(StandardCharsets.UTF_8));
		buffer.position(2);
		buffer.limit(5);

		MarshaledResponse response = MarshaledResponse.withStatusCode(200)
				.body(buffer)
				.build();

		Assertions.assertEquals(2, buffer.position());
		Assertions.assertEquals(5, buffer.limit());
		Assertions.assertEquals(Long.valueOf(3), response.getBodyLength());
		Assertions.assertTrue(response.getBody().orElseThrow() instanceof MarshaledResponseBody.ByteBuffer);
		MarshaledResponseBody.ByteBuffer body = (MarshaledResponseBody.ByteBuffer) response.getBody().orElseThrow();
		Assertions.assertTrue(body.getBuffer().isReadOnly());
		Assertions.assertEquals("cde", new String(response.bodyBytesOrEmpty(), StandardCharsets.UTF_8));
	}
}
