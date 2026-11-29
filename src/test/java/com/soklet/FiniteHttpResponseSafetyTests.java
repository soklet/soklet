package com.soklet;

import com.soklet.annotation.GET;
import com.soklet.annotation.PathParameter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FiniteHttpResponseSafetyTests {
	@Test
	void customHeadRepresentationLengthSurvivesAndGetStillUsesActualLength() throws Exception {
		ResponseMarshaler marshaler = ResponseMarshaler.builder().headHandler((request, response) ->
				response.copy().body((MarshaledResponseBody) null).headers(Map.of("Content-Length", List.of("4242"))).finish()).build();
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), marshaler);
		Soklet.run(fixture.config, () -> {
			assertEquals(List.of("4242"), fixture.pipeline("HEAD", "/clean", "/clean").get(0).headers().get("content-length"));
			assertEquals(List.of("3"), fixture.pipeline("GET", "/clean", "/clean").get(0).headers().get("content-length"));
			WireResponse noContent = fixture.pipeline("HEAD", "/status/204", "/clean").get(0);
			assertEquals(204, noContent.status());
			assertFalse(noContent.headers().containsKey("content-length"));
		});
	}

	@Test
	void resetContentHasZeroLengthEvenWithCustomHeadRepresentationMetadata() throws Exception {
		ResponseMarshaler marshaler = ResponseMarshaler.builder().headHandler((request, response) ->
				response.copy().body((MarshaledResponseBody) null).headers(Map.of("Content-Length", List.of("4242"))).finish()).build();
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), marshaler);
		Soklet.run(fixture.config, () -> {
			for (String method : List.of("GET", "HEAD")) {
				List<WireResponse> responses = fixture.boundedPipeline(method, "/status/205", "/clean");
				assertEquals(205, responses.get(0).status());
				assertEquals(List.of("0"), responses.get(0).headers().get("content-length"));
				assertEquals("", responses.get(0).body());
				assertEquals("def", responses.get(1).body());
			}
		});
	}

	@Test
	@Timeout(75)
	void bodylessMarshalerHooksPreserveStatusAndPipelineFraming() throws Exception {
		AtomicInteger status = new AtomicInteger();
		ResponseMarshaler marshaler = ResponseMarshaler.builder().notFoundHandler(request ->
				MarshaledResponse.withStatusCode(status.get()).body(new byte[]{1}).build()).build();
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), marshaler);
		Soklet.run(fixture.config, () -> {
			for (int bodylessStatus : List.of(204, 205, 304)) {
				status.set(bodylessStatus);
				List<WireResponse> responses = fixture.boundedPipeline("GET", "/missing", "/clean");
				assertEquals(bodylessStatus, responses.get(0).status());
				assertEquals("", responses.get(0).body());
				if (bodylessStatus == 205)
					assertEquals(List.of("0"), responses.get(0).headers().get("content-length"));
				assertEquals(200, responses.get(1).status());
				assertEquals("def", responses.get(1).body());
			}
		});
	}

	@Test
	void upgradeRequiredRetainsItsAdvertisementWithoutAcceptingUnsafeFraming() throws Exception {
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			WireResponse response = fixture.pipeline("GET", "/upgrade", "/clean").get(0);
			assertEquals(426, response.status());
			assertEquals(List.of("HTTP/2.0"), response.headers().get("upgrade"));
			assertEquals(List.of("Upgrade"), response.headers().get("connection"));
			assertFalse(response.headers().containsKey("transfer-encoding"));
		});
	}

	@Test
	void upgradeAdvertisementIsRequiredBeforeWritingFilesOrStartingProducers(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("upgrade.txt"), "upgrade");
		Fixture fixture = new Fixture(file, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			int port = fixture.server.getBoundAddress().orElseThrow().getPort();
			try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
				for (String body : List.of("file", "stream")) {
					for (String variant : List.of("missing", "malformed", "valid")) {
						String target = "/upgrade/" + body + "/" + variant;
						HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
								.timeout(java.time.Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
						if (variant.equals("valid")) {
							assertEquals(426, response.statusCode());
							assertEquals(List.of("widget/2"), response.headers().allValues("Upgrade"));
							assertEquals(List.of("Upgrade"), response.headers().allValues("Connection"));
							assertEquals("upgrade", response.body());
						} else {
							assertEquals(500, response.statusCode());
							assertTrue(response.headers().allValues("Upgrade").isEmpty());
							if (body.equals("file")) assertFalse(fixture.resource.upgradeChannel.isOpen());
						}
					}
				}
			}
		});
		assertEquals(1, fixture.resource.upgradeWrites.get());
		SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
			for (String body : List.of("file", "stream")) {
				for (String variant : List.of("missing", "malformed", "valid")) {
					String target = "/upgrade/" + body + "/" + variant;
					var response = simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, target)).getMarshaledResponse();
					if (variant.equals("valid")) {
						assertEquals(426, response.getStatusCode());
						assertEquals(List.of("widget/2"), response.getHeaders().get("Upgrade"));
						assertEquals(List.of("Upgrade"), response.getHeaders().get("Connection"));
						assertArrayEquals("upgrade".getBytes(StandardCharsets.US_ASCII), response.bodyBytesOrNull());
					} else {
						assertEquals(500, response.getStatusCode());
						assertFalse(response.getHeaders().containsKey("Upgrade"));
						if (body.equals("file")) assertFalse(fixture.resource.upgradeChannel.isOpen());
					}
				}
			}
		});
		assertEquals(2, fixture.resource.upgradeWrites.get());
	}

	@Test
	void unparsedResponseUsesTheSameUpgradeValidationAndClosesTheConnection() {
		var valid = MarshaledResponse.withStatusCode(426).headers(Map.of(
				"Connection", List.of("Upgrade, X-Local"), "X-Local", List.of("filtered"), "Upgrade", List.of("widget/2"))).build();
		String wire = new String(UnparsedRequestResponseSupport.prepare(valid).serializedBytes(), StandardCharsets.ISO_8859_1);
		assertTrue(wire.contains("Connection: Upgrade, close\r\n"));
		assertTrue(wire.contains("Upgrade: widget/2\r\n"));
		assertFalse(wire.contains("X-Local:"));
		assertThrows(IllegalArgumentException.class, () ->
				UnparsedRequestResponseSupport.prepare(MarshaledResponse.fromStatusCode(426)));
	}
	@Test
	void applicationFramingCannotDesynchronizePipelinedFiniteResponses() throws Exception {
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			for (String method : List.of("GET", "HEAD")) {
				List<WireResponse> responses = fixture.pipeline(method, "/unsafe", "/clean");
				WireResponse first = responses.get(0);
				assertEquals(200, first.status());
				assertEquals(List.of("3"), first.headers().get("content-length"));
				assertEquals(method.equals("HEAD") ? "" : "abc", first.body());
				for (String forbidden : List.of("transfer-encoding", "upgrade", "trailer", "keep-alive", "proxy-connection", "te", "x-hop"))
					assertFalse(first.headers().containsKey(forbidden), first.headers().toString());
				assertEquals(List.of("z", "a"), first.headers().get("x-order"));
				assertEquals(200, responses.get(1).status()); assertEquals("def", responses.get(1).body());
			}
		});
	}

	@Test
	void simulatorAndLiveWriterFilterRawAndStructuredCookiesTogether() throws Exception {
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			for (boolean nominated : List.of(false, true)) {
				WireResponse response = fixture.pipeline("GET", "/cookies/" + nominated, "/clean").getFirst();
				assertEquals(nominated ? List.of() : List.of("raw=value", "structured=value"),
						response.headers().getOrDefault("set-cookie", List.of()));
				assertTrue(HttpDate.fromHeaderValue(response.headers().get("date").getFirst()).isPresent());
			}
		});
		SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
			for (boolean nominated : List.of(false, true)) {
				MarshaledResponse response = simulator.performHttpRequest(Request.fromPath(HttpMethod.GET,
						"/cookies/" + nominated)).getMarshaledResponse();
				assertEquals(nominated ? List.of() : List.of("raw=value"), response.getHeaders().getOrDefault("Set-Cookie", List.of()));
				assertEquals(nominated ? List.of() : List.of("structured=value"),
						response.getCookies().stream().map(ResponseCookie::toSetCookieHeaderRepresentation).toList());
				assertTrue(HttpDate.fromHeaderValue(response.getHeaders().get("Date").getFirst()).isPresent());
			}
		});
	}

	@Test
	void finiteHeadFileLengthUsesOriginalRepresentationInsteadOfApplicationHeader(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("representation.txt"); Files.writeString(file, "abcde", StandardCharsets.US_ASCII);
		Fixture fixture = new Fixture(file, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			List<WireResponse> responses = fixture.pipeline("HEAD", "/file", "/clean");
			assertEquals(200, responses.get(0).status());
			assertEquals(List.of("5"), responses.get(0).headers().get("content-length"));
			assertEquals("", responses.get(0).body());
			assertEquals(200, responses.get(1).status()); assertEquals("def", responses.get(1).body());
		});
	}

	@Test
	void explicitConnectionCloseSurvivesHopHeaderFiltering() throws Exception {
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			try (Socket socket = fixture.socket()) {
				socket.getOutputStream().write(request("GET", "/close", false).getBytes(StandardCharsets.US_ASCII));
				WireResponse response = readResponse(socket.getInputStream(), false);
				assertEquals(200, response.status()); assertEquals("abc", response.body());
				assertEquals(List.of("close"), response.headers().get("connection"));
				assertFalse(response.headers().containsKey("x-hop"));
				assertEquals(-1, socket.getInputStream().read());
			}
		});
	}

	@Test
	void invalidFinalStatusesBecomeFinite500AndLeaveNextPipelinedResponseReadable() throws Exception {
		Fixture fixture = new Fixture(null, RequestInterceptor.defaultInstance(), ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			for (int status : List.of(42, 100, 101, 199, 600, 999, 1000)) {
				List<WireResponse> responses = fixture.pipeline("GET", "/status/" + status, "/clean");
				assertEquals(500, responses.get(0).status(), "Unsafe final status " + status);
				assertEquals(200, responses.get(1).status()); assertEquals("def", responses.get(1).body());
			}
			for (int status : List.of(200, 299, 599))
				assertEquals(status, fixture.pipeline("GET", "/status/" + status, "/clean").get(0).status());
			assertEquals(0L, fixture.metrics.snapshot().orElseThrow().getActiveRequests());
		});
	}

	@Test
	void interceptorAndCustomMarshalerCannotBypassFinalStatusValidation() throws Exception {
		RequestInterceptor interceptor = new RequestInterceptor() {
			@Override public void interceptRequest(ServerType type, Request request, ResourceMethod method,
					Function<Request, MarshaledResponse> generator, Consumer<MarshaledResponse> writer) {
				if (request.getResourcePath().getPath().equals("/override"))
					writer.accept(MarshaledResponse.withStatusCode(101).build());
				else writer.accept(generator.apply(request));
			}
		};
		Fixture fixture = new Fixture(null, interceptor, ResponseMarshaler.defaultInstance());
		Soklet.run(fixture.config, () -> {
			assertEquals(500, fixture.pipeline("GET", "/override", "/clean").get(0).status());
		});
		ResponseMarshaler marshaler = ResponseMarshaler.builder().postProcessor(response ->
				response.getStatusCode() == 500 ? response : response.copy().statusCode(101).finish()).build();
		Fixture customMarshalerFixture = new Fixture(null, RequestInterceptor.defaultInstance(), marshaler);
		Soklet.run(customMarshalerFixture.config, () -> {
			assertEquals(500, customMarshalerFixture.pipeline("GET", "/not-found", "/clean").get(0).status());
		});
	}

	private static Map<String, List<String>> unsafeHeaders(String connection) {
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("Content-Length", List.of("999", "1")); headers.put("Transfer-Encoding", List.of("chunked"));
		headers.put("Upgrade", List.of("other-protocol")); headers.put("Trailer", List.of("Digest"));
		headers.put("Keep-Alive", List.of("timeout=99")); headers.put("Proxy-Connection", List.of("keep-alive"));
		headers.put("TE", List.of("trailers")); headers.put("Connection", List.of(connection));
		headers.put("X-Hop", List.of("must-disappear")); headers.put("X-Order", List.of("z", "a"));
		return headers;
	}

	public static final class Resource {
		private final Path file;
		private volatile FileChannel upgradeChannel;
		private final AtomicInteger upgradeWrites = new AtomicInteger();
		private Resource(Path file) { this.file = file; }
		@GET("/unsafe") public MarshaledResponse unsafe() {
			return MarshaledResponse.withStatusCode(200).headers(unsafeHeaders("X-Hop")).body("abc".getBytes(StandardCharsets.US_ASCII)).build();
		}
		@GET("/close") public MarshaledResponse close() {
			return MarshaledResponse.withStatusCode(200).headers(unsafeHeaders("X-Hop, CLOSE")).body("abc".getBytes(StandardCharsets.US_ASCII)).build();
		}
		@GET("/file") public MarshaledResponse file() {
			return MarshaledResponse.withStatusCode(200).headers(unsafeHeaders("X-Hop"))
					.body(new MarshaledResponseBody.File(this.file, 0L, 5L)).build();
		}
		@GET("/clean") public String clean() { return "def"; }
		@GET("/upgrade/{body}/{variant}") public MarshaledResponse upgradeBody(
				@PathParameter(name = "body") String body, @PathParameter(name = "variant") String variant) throws Exception {
			MarshaledResponse.Builder response = MarshaledResponse.withStatusCode(426);
			if (!variant.equals("missing"))
				response.headers(Map.of("Upgrade", variant.equals("valid") ? List.of("widget/2") : List.of("widget/2", "bad/")));
			if (body.equals("stream"))
				return response.stream(stream -> {
					this.upgradeWrites.incrementAndGet();
					stream.write("upgrade".getBytes(StandardCharsets.US_ASCII));
				}).build();
			FileChannel channel = FileChannel.open(this.file);
			this.upgradeChannel = channel;
			return response.body(new MarshaledResponseBody.FileChannel(channel, 0L, channel.size(), true)).build();
		}
		@GET("/cookies/{nominated}") public MarshaledResponse cookies(@PathParameter(name = "nominated") boolean nominated) {
			return MarshaledResponse.withStatusCode(200).headers(Map.of("Connection", List.of(nominated ? "sEt-CoOkIe" : "keep-alive"),
							"Set-Cookie", List.of("raw=value"), "Date", List.of()))
					.cookies(List.of(ResponseCookie.with("structured", "value").build())).build();
		}
		@GET("/upgrade") public MarshaledResponse upgrade() {
			return MarshaledResponse.withStatusCode(426).headers(Map.of("Upgrade", List.of("HTTP/2.0"),
					"Connection", List.of("Upgrade"), "Transfer-Encoding", List.of("chunked"))).build();
		}
		@GET("/status/{value}") public MarshaledResponse status(@PathParameter(name = "value") Integer value) {
			return MarshaledResponse.withStatusCode(value).build();
		}
	}

	private static String request(String method, String path, boolean close) {
		return method + " " + path + " HTTP/1.1\r\nHost: localhost\r\n" + (close ? "Connection: close\r\n" : "") + "\r\n";
	}
	private record WireResponse(int status, Map<String, List<String>> headers, String body) {}
	private static WireResponse readResponse(InputStream input, boolean head) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		String text;
		do {
			int next = input.read(); assertTrue(next >= 0, "Response ended before headers"); bytes.write(next);
			assertTrue(bytes.size() < 16_384, "Response headers exceeded fixture bound");
			text = bytes.toString(StandardCharsets.ISO_8859_1);
		} while (!text.endsWith("\r\n\r\n"));
		String[] lines = text.split("\r\n");
		int status = Integer.parseInt(lines[0].split(" ")[1]);
		Map<String, List<String>> headers = new LinkedHashMap<>();
		for (int i = 1; i < lines.length; i++) {
			int separator = lines[i].indexOf(':'); assertTrue(separator > 0, lines[i]);
			headers.computeIfAbsent(lines[i].substring(0, separator).toLowerCase(java.util.Locale.ENGLISH), name -> new ArrayList<>())
					.add(lines[i].substring(separator + 1).trim());
		}
		int length = Integer.parseInt(headers.getOrDefault("content-length", List.of("0")).get(0));
		assertTrue(length >= 0 && length <= 65_536, "Response body exceeded fixture bound");
		byte[] body = head ? new byte[0] : input.readNBytes(length);
		assertEquals(head ? 0 : length, body.length);
		return new WireResponse(status, headers, new String(body, StandardCharsets.US_ASCII));
	}

	private static final class Fixture {
		private final HttpServer server = HttpServer.withPort(0).host("127.0.0.1").build();
		private final SokletConfig config;
		private final Resource resource;
		private final DefaultMetricsCollector metrics = DefaultMetricsCollector.defaultInstance();
		private final AtomicInteger finishes = new AtomicInteger();
		private int expectedFinishes;
		private Fixture(Path file, RequestInterceptor interceptor, ResponseMarshaler marshaler) throws Exception {
			this.resource = new Resource(file);
			this.config = SokletConfig.withHttpServer(this.server)
					.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(java.time.Duration.ofSeconds(10))
							.startupCancelationTimeout(java.time.Duration.ofSeconds(1)).gracefulShutdownTimeout(java.time.Duration.ofSeconds(1))
							.forcedShutdownTimeout(java.time.Duration.ofSeconds(1)).build())
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class))).metricsCollector(this.metrics)
					.requestInterceptor(interceptor).responseMarshaler(marshaler)
					.lifecycleObserver(new LifecycleObserver() {
						@Override public void didReceiveLogEvent(LogEvent event) {}
						@Override public void didFinishRequestHandling(ServerType type, Request request, ResourceMethod method,
								MarshaledResponse response, java.time.Duration duration, List<Throwable> throwables) {
							synchronized (finishes) { finishes.incrementAndGet(); finishes.notifyAll(); }
						}
					})
					.instanceProvider(new InstanceProvider() { @Override public <T> T provide(Class<T> type) { return type.cast(resource); } }).build();
		}
		private Socket socket() throws Exception { Socket socket = new Socket("127.0.0.1", this.server.getBoundAddress().orElseThrow().getPort()); socket.setSoTimeout(5000); return socket; }
		private List<WireResponse> boundedPipeline(String method, String firstPath, String secondPath) throws Exception {
			this.expectedFinishes += 2;
			try (Socket socket = new Socket()) {
				socket.connect(this.server.getBoundAddress().orElseThrow(), 5_000);
				socket.getOutputStream().write((request(method, firstPath, false) + request("GET", secondPath, true)).getBytes(StandardCharsets.US_ASCII));
				long readDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
				ByteArrayOutputStream wireBytes = new ByteArrayOutputStream();
				InputStream input = socket.getInputStream();
				byte[] buffer = new byte[1_024];
				while (true) {
					long remaining = readDeadline - System.nanoTime();
					assertTrue(remaining > 0, "Pipelined response read exceeded five seconds");
					socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
					int count = input.read(buffer);
					if (count == -1)
						break;
					assertTrue(wireBytes.size() + count <= 8_192, "Pipelined response exceeded the 8 KiB wire bound");
					wireBytes.write(buffer, 0, count);
				}
				ByteArrayInputStream completedInput = new ByteArrayInputStream(wireBytes.toByteArray());
				WireResponse first = readResponse(completedInput, method.equals("HEAD"));
				WireResponse second = readResponse(completedInput, false);
				assertEquals(-1, completedInput.read());
				long finishDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
				synchronized (this.finishes) {
					while (this.finishes.get() < this.expectedFinishes) {
						long remaining = finishDeadline - System.nanoTime();
						assertTrue(remaining > 0, "Handling finish did not arrive");
						TimeUnit.NANOSECONDS.timedWait(this.finishes, remaining);
					}
				}
				return List.of(first, second);
			}
		}
		private List<WireResponse> pipeline(String method, String firstPath, String secondPath) throws Exception {
			this.expectedFinishes += 2;
			try (Socket socket = socket()) {
				socket.getOutputStream().write((request(method, firstPath, false) + request("GET", secondPath, true)).getBytes(StandardCharsets.US_ASCII));
				WireResponse first = readResponse(socket.getInputStream(), method.equals("HEAD"));
				WireResponse second = readResponse(socket.getInputStream(), false);
				assertEquals(-1, socket.getInputStream().read());
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
				synchronized (this.finishes) {
					while (this.finishes.get() < this.expectedFinishes) {
						long remaining = deadline - System.nanoTime(); assertTrue(remaining > 0, "Handling finish did not arrive");
						TimeUnit.NANOSECONDS.timedWait(this.finishes, remaining);
					}
				}
				return List.of(first, second);
			}
		}
	}
}
