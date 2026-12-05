/*
 * Copyright 2022-2026 Revetware LLC.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.soklet;

import com.soklet.annotation.SseEventSource;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.stream.Collectors;
import static com.soklet.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class SseHandshakeOutcomeRuntimeTests {
	@Test void simulatedInterceptorFramingHeadersCannotActivateAnAcceptedHandshake() throws Exception { assertInterceptorFramingRejected(false); }
	@Test
	void liveInterceptorFramingHeadersCannotActivateAnAcceptedHandshake() throws Exception { assertInterceptorFramingRejected(true); }
	private static void assertInterceptorFramingRejected(boolean live) throws Exception {
		for (String header : List.of("Content-Length", "Transfer-Encoding")) {
			RequestInterceptor interceptor = new RequestInterceptor() {
				@Override public void interceptRequest(ServerType type, Request request, ResourceMethod method,
						java.util.function.Function<Request, MarshaledResponse> generator,
						java.util.function.Consumer<MarshaledResponse> writer) {
					MarshaledResponse response = generator.apply(request);
					Map<String, List<String>> headers = new java.util.LinkedHashMap<>(response.getHeaders());
					headers.put(header, List.of(header.equals("Content-Length") ? "1" : "chunked"));
					writer.accept(response.copy().headers(headers).finish());
				}
			};
			Fixture fixture = new Fixture(8, 0, ResponseMarshaler.defaultInstance(), Duration.ofSeconds(10), interceptor);
			if (live) {
				ShutdownResult result = Soklet.run(fixture.config, () -> {
					try (Socket socket = fixture.request(HttpMethod.GET, "ok")) { assertTrue(readHead(socket).startsWith("HTTP/1.1 500")); }
				});
				fixture.verifyShutdown(result);
			} else {
				SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
					SseRequestResult.RequestFailed result = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/ok")));
					assertEquals(500, result.getHttpRequestResult().getMarshaledResponse().getStatusCode());
				});
			}
			assertEquals(0, fixture.resource.initializers.get());
			assertNull(fixture.establishedConnection.get());
		}
	}
	@Test
	void simulatedHeadRejectsWithoutInvokingTheEventSourceOrInitializer() throws Exception {
		Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
		SokletSimulator.run(SimulatorConfig.fromSokletConfig(f.config), simulator -> {
			SseRequestResult result = simulator.performSseRequest(Request.withPath(HttpMethod.HEAD, "/events/ok").build());
			SseRequestResult.RequestFailed failed = assertInstanceOf(SseRequestResult.RequestFailed.class, result);
			assertEquals(405, failed.getHttpRequestResult().getMarshaledResponse().getStatusCode());
			assertFalse(failed.getHttpRequestResult().getMarshaledResponse().getBody().isPresent());
			assertEquals(0, f.resource.calls.get());
			assertEquals(0, f.resource.initializers.get());
		});
	}

	@Test
	void rewritingHeadToGetCannotInvokeAnEventSourceOrOpenAStream() throws Exception {
		RequestInterceptor rewrite = new RequestInterceptor() {
			@Override public void wrapRequest(ServerType type, Request request, java.util.function.Consumer<Request> processor) {
				processor.accept(request.copy().httpMethod(HttpMethod.GET).finish());
			}
		};
		for (boolean live : List.of(false, true)) {
			Fixture fixture = new Fixture(1, 1, ResponseMarshaler.defaultInstance(), Duration.ofSeconds(10), rewrite);
			if (live) {
				fixture.verifyShutdown(Soklet.run(fixture.config, () -> {
					try (Socket socket = fixture.request(HttpMethod.HEAD, "ok")) {
						String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
						assertTrue(response.startsWith("HTTP/1.1 405"), response);
						assertEquals(Set.of("GET", "OPTIONS"), allow(response));
						assertTrue(response.endsWith("\r\n\r\n"), response);
					}
				}));
			} else {
				SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
					var rejected = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.HEAD, "/events/ok")));
					MarshaledResponse response = rejected.getHttpRequestResult().getMarshaledResponse();
					assertEquals(405, response.getStatusCode());
					assertTrue(response.getBody().isEmpty());
				});
			}
			assertEquals(0, fixture.resource.calls.get());
			assertEquals(0, fixture.resource.initializers.get());
			assertTrue(fixture.streamEvents.isEmpty());
			assertEquals(List.of(new Failure("HANDSHAKE_REJECTED", null)), fixture.handshakeFailures);
		}
	}

	@Test
	void transportChecksTheWireMethodAndDecoratedResponseBeforeAdmittingAStream() throws Exception {
		for (boolean live : List.of(false, true)) {
			Fixture fixture = new Fixture(1, 1, ResponseMarshaler.defaultInstance());
			AtomicInteger acknowledged = new AtomicInteger();
			if (live) {
				SseServer decorator = new SseServer() {
					@Override public TransportIdentity getTransportIdentity() { return fixture.server.getTransportIdentity(); }
					@Override public TransportRuntime attach(SseTransportAttachmentContext context, StartupContext startup) {
						return context.attachTransparentDelegate(fixture.server, decorateHandshake(context.getAdmissionFencedRequestHandler(), acknowledged));
					}
					@Override public Optional<? extends SseBroadcaster> acquireBroadcaster(ResourcePath path) {
						return fixture.server.acquireBroadcaster(path);
					}
				};
				SokletConfig config = SokletConfig.withSseServer(decorator)
						.resourceMethodResolver(fixture.config.getResourceMethodResolver()).instanceProvider(fixture.config.getInstanceProvider())
						.lifecycleObservers(fixture.config.getLifecycleObservers()).lifecyclePolicy(fixture.config.getLifecyclePolicy()).build();
				fixture.verifyShutdown(Soklet.run(config, () -> {
					try (Socket socket = fixture.request(HttpMethod.HEAD, "ok")) {
						String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
						assertTrue(response.startsWith("HTTP/1.1 405"), response);
						assertTrue(response.endsWith("\r\n\r\n"), response);
					}
					await(() -> fixture.handshakeFailures.size() == 1);
					try (Socket socket = fixture.request(HttpMethod.GET, "paused")) {
						String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
						assertTrue(response.startsWith("HTTP/1.1 503"), response);
						assertTrue(response.endsWith("\r\n\r\npaused"), response);
						assertFalse(response.contains("Set-Cookie:"), response);
						assertTrue(response.contains("\r\nDate: "), response);
					}
					await(() -> fixture.handshakeFailures.size() == 2);
					try (Socket socket = fixture.request(HttpMethod.GET, "bad-charset")) {
						assertTrue(readHead(socket).startsWith("HTTP/1.1 500"));
					}
					await(() -> fixture.handshakeFailures.size() == 3);
					try (Socket socket = fixture.request(HttpMethod.GET, "missing-method")) {
						assertTrue(readHead(socket).startsWith("HTTP/1.1 500"));
					}
					await(() -> fixture.handshakeFailures.size() == 4);
					assertTrue(fixture.streamEvents.isEmpty());
					try (Socket socket = fixture.request(HttpMethod.GET, "decorated")) {
						String head = readHead(socket);
						assertTrue(head.startsWith("HTTP/1.1 200"), head);
						assertTrue(head.lines().anyMatch(line -> line.equalsIgnoreCase("Connection: close")), head);
						assertFalse(head.lines().anyMatch(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("keep-alive:")), head);
						assertFalse(head.lines().anyMatch(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("content-encoding:")), head);
						assertTrue(head.contains("X-Decorated: yes"), head);
						assertTrue(head.contains("\r\nDate: "), head);
						await(() -> fixture.resource.initializers.get() == 1);
					}
				}));
			} else {
				SimulatorConfig config = SimulatorConfig.fromSokletConfig(fixture.config);
				SokletSimulator.run(config, simulator -> {
					Soklet.MockSseServer server = config.simulatedSseServer();
					server.initialize(server.getSokletConfig().orElseThrow(), decorateHandshake(server.getRequestHandler().orElseThrow(), acknowledged));
					var rejected = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.HEAD, "/events/ok")));
					MarshaledResponse response = rejected.getHttpRequestResult().getMarshaledResponse();
					assertEquals(405, response.getStatusCode());
					assertTrue(response.getBody().isEmpty());
					await(() -> fixture.handshakeFailures.size() == 1);
					var paused = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/paused"))).getHttpRequestResult();
					assertTrue(paused.getSseHandshakeResult().isEmpty());
					assertEquals(503, paused.getMarshaledResponse().getStatusCode());
					assertEquals("paused", new String(paused.getMarshaledResponse().bodyBytesOrEmpty(), StandardCharsets.UTF_8));
					assertFalse(paused.getMarshaledResponse().getHeaders().containsKey("Set-Cookie"));
					assertTrue(paused.getMarshaledResponse().getCookies().isEmpty());
					assertTrue(HttpDate.fromHeaderValue(paused.getMarshaledResponse().getHeaders().get("Date").getFirst()).isPresent());
					await(() -> fixture.handshakeFailures.size() == 2);
					var failed = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/bad-charset"))).getHttpRequestResult();
					assertEquals(500, failed.getMarshaledResponse().getStatusCode());
					await(() -> fixture.handshakeFailures.size() == 3);
					var missingMethod = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/missing-method")));
					assertEquals(500, missingMethod.getHttpRequestResult().getMarshaledResponse().getStatusCode());
					await(() -> fixture.handshakeFailures.size() == 4);
					assertTrue(fixture.streamEvents.isEmpty());
					try (var accepted = assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/decorated")))) {
						Map<String, List<String>> headers = accepted.getHttpRequestResult().getMarshaledResponse().getHeaders();
						assertEquals(List.of("close"), headers.get("Connection"));
						assertFalse(headers.containsKey("Keep-Alive"));
						assertFalse(headers.containsKey("Content-Encoding"));
						assertEquals(List.of("yes"), headers.get("X-Decorated"));
						assertTrue(HttpDate.fromHeaderValue(headers.get("Date").getFirst()).isPresent());
					}
				});
			}
			assertEquals(5, fixture.resource.calls.get());
			assertEquals(1, fixture.resource.initializers.get());
			assertEquals(2, acknowledged.get(), "Successful accepted and finite writes must return normally to their decorator");
			assertEquals(List.of("HANDSHAKE_REJECTED", "HANDSHAKE_REJECTED", "INTERNAL_ERROR", "INTERNAL_ERROR"),
					fixture.handshakeFailures.stream().map(Failure::reason).toList());
			assertInstanceOf(IllegalArgumentException.class, fixture.handshakeFailures.get(2).cause());
			assertInstanceOf(IllegalStateException.class, fixture.handshakeFailures.getLast().cause());
			assertEquals(List.of(405, 503, 500, 500, 200), fixture.writeStatuses);
			assertEquals(List.of("close"), fixture.writtenHeaders.getLast().get("Connection"));
			assertFalse(fixture.writtenHeaders.getLast().containsKey("Keep-Alive"));
			assertFalse(fixture.writtenHeaders.getLast().containsKey("Content-Encoding"));
			assertEquals(List.of("yes"), fixture.writtenHeaders.getLast().get("X-Decorated"));
		}
	}

	private static SseServer.RequestHandler decorateHandshake(SseServer.RequestHandler upstream, AtomicInteger acknowledged) {
		return (request, consumer) -> upstream.handleRequest(request.copy().httpMethod(HttpMethod.GET).finish(), offered -> {
			MarshaledResponse response = offered.getMarshaledResponse();
			if (request.getPath().endsWith("/paused"))
				response = MarshaledResponse.withStatusCode(503).body("paused".getBytes(StandardCharsets.UTF_8))
						.headers(Map.of("Connection", List.of("sEt-CoOkIe"), "Set-Cookie", List.of("raw=value"), "Date", List.of()))
						.cookies(List.of(ResponseCookie.with("structured", "value").build())).build();
			else if (request.getPath().endsWith("/bad-charset"))
				response = response.copy().headers(headers -> headers.put("Content-Type", List.of("text/event-stream; charset=latin1"))).finish();
			else if (request.getPath().endsWith("/decorated"))
				response = response.copy().headers(headers -> {
					headers.put("Connection", List.of("keep-alive"));
					headers.put("Keep-Alive", List.of("timeout=60"));
					headers.put("content-encoding", List.of());
					headers.put("X-Decorated", List.of("yes"));
					headers.put("Date", List.of());
				}).finish();
			HttpRequestResult.Copier copy = offered.copy().marshaledResponse(response);
			if (request.getPath().endsWith("/missing-method")) copy.resourceMethod(null);
			consumer.accept(copy.finish());
			if (request.getPath().endsWith("/decorated") || request.getPath().endsWith("/paused")) acknowledged.incrementAndGet();
		});
	}

	@Test
	void headAndOptionsAdvertiseOnlyGetAndOptionsWithoutStreamAdmission() throws Exception {
		Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
		ShutdownResult result = Soklet.run(f.config, () -> {
			for (HttpMethod method : List.of(HttpMethod.HEAD, HttpMethod.OPTIONS)) {
				try (Socket socket = f.request(method, "ok")) {
					String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
					assertTrue(response.startsWith("HTTP/1.1 " + (method == HttpMethod.HEAD ? 405 : 204)), response);
					assertEquals(Set.of("GET", "OPTIONS"), allow(response));
					assertTrue(response.endsWith("\r\n\r\n"), response);
				}
			}
			assertEquals(0, f.resource.calls.get());
			assertEquals(0, f.resource.initializers.get());
			assertTrue(f.streamEvents.isEmpty());
			assertTrue(f.logs.isEmpty(), f.logs.toString());
			assertEquals(0, f.server.getStreamLifecycleCoordinatorForTests().orElseThrow().snapshot().reservations());
		});
		f.verifyShutdown(result);
	}

	@Test
	void customMethodNotAllowedResponseStillUsesTheExistingHookAndCannotSendHeadContent() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		ResponseMarshaler marshaler = ResponseMarshaler.builder().methodNotAllowedHandler((request, methods) -> {
			calls.incrementAndGet();
			assertEquals(Set.of(HttpMethod.GET, HttpMethod.OPTIONS), methods);
			return MarshaledResponse.withStatusCode(499).body("representation".getBytes(StandardCharsets.UTF_8)).build();
		}).build();
		Fixture f = new Fixture(8, 0, marshaler);
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket socket = f.request(HttpMethod.HEAD, "ok")) {
				String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
				assertTrue(response.startsWith("HTTP/1.1 499"), response);
				assertTrue(response.endsWith("\r\n\r\n"), response);
				assertEquals(1, calls.get());
				assertEquals(0, f.resource.calls.get());
			}
		});
		f.verifyShutdown(result);
	}

	@TestFactory
	Stream<DynamicTest> headAndOptionsDoNotConsumeOrRequireStreamCapacity() {
		return Stream.of(true, false).map(fast -> DynamicTest.dynamicTest(fast ? "connection cap" : "lifecycle cap", () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			Fixture f = new Fixture(fast ? 8 : 1, fast ? 1 : 0, ResponseMarshaler.defaultInstance());
			ShutdownResult result = Soklet.run(f.config, () -> {
				try (Socket held = f.request(HttpMethod.GET, "ok")) {
					assertTrue(readHead(held).startsWith("HTTP/1.1 200"));
					await(() -> f.server.getActiveConnectionCount() == 1 && !f.streamEvents.isEmpty());
					for (HttpMethod method : List.of(HttpMethod.HEAD, HttpMethod.OPTIONS)) {
						try (Socket socket = f.request(method, "ok")) {
							String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
							assertTrue(response.startsWith("HTTP/1.1 " + (method == HttpMethod.HEAD ? 405 : 204)), response);
							assertEquals(Set.of("GET", "OPTIONS"), allow(response));
							assertTrue(response.endsWith("\r\n\r\n"), response);
						}
					}
					assertEquals(1, f.resource.calls.get());
					assertEquals(1, f.resource.initializers.get());
					assertEquals(1, f.server.getActiveConnectionCount());
					assertEquals(1, f.server.getStreamLifecycleCoordinatorForTests().orElseThrow().snapshot().reservations());
					assertTrue(f.connectionRejections.isEmpty());
				}
			});
			f.verifyShutdown(result);
		})));
	}

	@Test
	void headFailureFallbackCannotSendContent() throws Exception {
		ResponseMarshaler marshaler = ResponseMarshaler.builder()
				.methodNotAllowedHandler((request, methods) -> { throw new IllegalStateException("failed policy"); })
				.throwableHandler((request, failure, method) -> { throw new IllegalStateException("failed marshaler"); }).build();
		Fixture f = new Fixture(8, 0, marshaler);
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket socket = f.request(HttpMethod.HEAD, "ok")) {
				String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
				assertTrue(response.startsWith("HTTP/1.1 500"), response);
				assertTrue(response.endsWith("\r\n\r\n"), response);
				assertEquals(0, f.resource.calls.get());
			}
		});
		f.verifyShutdown(result);
	}

	@TestFactory
	Stream<DynamicTest> headTimeoutResponsesCannotSendContent() {
		return Stream.of(false, true).map(failing -> DynamicTest.dynamicTest(failing ? "failsafe" : "custom", () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			ResponseMarshaler marshaler = ResponseMarshaler.builder()
					.methodNotAllowedHandler((request, methods) -> {
						try { Thread.sleep(3000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
						return MarshaledResponse.fromStatusCode(405);
					})
					.serviceUnavailableHandler((request, method) -> {
						if (failing) throw new IllegalStateException("failed timeout response");
						return MarshaledResponse.withStatusCode(503).body("timeout".getBytes(StandardCharsets.UTF_8)).build();
					}).build();
			Fixture f = new Fixture(8, 0, marshaler, Duration.ofMillis(100));
			ShutdownResult result = Soklet.run(f.config, () -> {
				try (Socket socket = f.request(HttpMethod.HEAD, "ok")) {
					String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
					assertTrue(response.startsWith("HTTP/1.1 503"), response);
					assertTrue(response.endsWith("\r\n\r\n"), response);
				}
				await(() -> f.handshakeFailures.size() == 1);
				assertEquals("HANDSHAKE_TIMEOUT", f.handshakeFailures.get(0).reason());
				assertEquals(0, f.resource.calls.get());
				assertTrue(f.streamEvents.isEmpty());
			});
			f.verifyShutdown(result);
		})));
	}

	@TestFactory
	Stream<DynamicTest> initializerFailuresReportEstablishedThenElectedTerminationWithoutInternalRejection() {
		return Stream.of("checked", "overflow", "caught", "wrapped").map(mode -> DynamicTest.dynamicTest(mode, () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
			ShutdownResult result = Soklet.run(f.config, () -> {
				try (Socket socket = f.request(HttpMethod.GET, mode)) {
					assertTrue(readHead(socket).startsWith("HTTP/1.1 200"));
					assertEquals(-1, socket.getInputStream().read());
					await(() -> f.streamEvents.size() == 3 && f.metricEvents.size() == 3);
					String reason = mode.equals("checked") ? "PRODUCER_FAILED" : "BACKPRESSURE";
					assertEquals(List.of("established", "will:" + reason, "did:" + reason), f.streamEvents);
					assertEquals(f.streamEvents, f.metricEvents);
					assertTrue(f.handshakeFailures.isEmpty(), f.handshakeFailures.toString());
					assertTrue(f.connectionRejections.isEmpty(), f.connectionRejections.toString());
					assertTrue(f.logs.stream().noneMatch(e -> e.getLogEventType() == LogEventType.SERVER_TRANSPORT_FAILURE), f.logs.toString());
					if (mode.equals("checked")) assertSame(f.resource.failure, f.terminations.get(0).getCause().orElseThrow());
					assertEquals(reason, f.terminations.get(0).getReason().name());
					await(() -> f.server.getStreamLifecycleCoordinatorForTests().orElseThrow().snapshot().reservations() == 0);
					List<LogEvent> diagnostics = f.logs.stream().filter(e -> e.getLogEventType() == LogEventType.SSE_SERVER_INTERNAL_ERROR).toList();
					assertEquals(1, diagnostics.size());
					LogEvent diagnostic = diagnostics.get(0);
					assertEquals("Server-Sent Event initialization terminated: " + reason, diagnostic.getMessage());
					assertSame(f.terminations.get(0).getCause().orElseThrow(), diagnostic.getThrowable().orElseThrow());
					if (!mode.equals("checked"))
						assertEquals("SseInitializerQueueCapacityExceededException", diagnostic.getThrowable().orElseThrow().getClass().getSimpleName());
					SseConnection established = f.establishedConnection.get();
					assertNotNull(established);
					assertSame(established.getRequest(), diagnostic.getRequest().orElseThrow());
					assertEquals("/events/" + mode, diagnostic.getRequest().orElseThrow().getPath());
					assertSame(established.getResourceMethod(), diagnostic.getResourceMethod().orElseThrow());
					assertEquals(0, f.server.getActiveConnectionCount());
				}
			});
			f.verifyShutdown(result);
		})));
	}

	@TestFactory
	Stream<DynamicTest> bothCapacityBoundariesReportCapacityRatherThanApplicationRejection() {
		return Stream.of(true, false).map(fast -> DynamicTest.dynamicTest(fast ? "connection cap" : "lifecycle cap", () -> Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
			Fixture f = new Fixture(fast ? 8 : 1, fast ? 1 : 0, ResponseMarshaler.defaultInstance());
			ShutdownResult result = Soklet.run(f.config, () -> {
				try (Socket held = f.request(HttpMethod.GET, "ok")) {
					assertTrue(readHead(held).startsWith("HTTP/1.1 200")); await(() -> f.server.getActiveConnectionCount() == 1 && !f.streamEvents.isEmpty());
					try (Socket rejected = f.request(HttpMethod.GET, "ok")) { assertTrue(readHead(rejected).startsWith("HTTP/1.1 503")); }
					await(() -> f.handshakeFailures.size() == 1);
					assertEquals("CAPACITY_EXCEEDED", f.handshakeFailures.get(0).reason());
					assertEquals(fast ? 1 : 2, f.resource.calls.get());
			assertEquals(1, f.resource.initializers.get());
				}
			});
			f.verifyShutdown(result);
		})));
	}

	@Test
	void liveCapacityRejectionUsesEffectiveRequestAndReportsFinalWrite(@TempDir Path directory) throws Exception {
		assertLateCapacityRejection(true, directory);
	}

	@Test
	void simulatedCapacityRejectionUsesEffectiveRequestAndReportsFinalWrite(@TempDir Path directory) throws Exception {
		assertLateCapacityRejection(false, directory);
	}

	private static void assertLateCapacityRejection(boolean live, Path directory) throws Exception {
		List<String> capacityPaths = new CopyOnWriteArrayList<>();
		RequestInterceptor interceptor = new RequestInterceptor() {
			@Override public void wrapRequest(ServerType type, Request request, java.util.function.Consumer<Request> processor) {
				processor.accept(request.copy().path(request.getPath().replace("alias", "routed")).finish());
			}
		};
		ResponseMarshaler marshaler = ResponseMarshaler.builder().serviceUnavailableHandler((request, method) -> {
			capacityPaths.add(request.getPath());
			if (request.getPath().endsWith("gone"))
				return MarshaledResponse.withStatusCode(503)
						.body(new MarshaledResponseBody.File(directory.resolve("gone"), 0L, 3L)).build();
			return MarshaledResponse.fromStatusCode(503);
		}).build();
		Fixture f = new Fixture(1, 0, marshaler, Duration.ofSeconds(10), interceptor);
		if (live) {
			f.verifyShutdown(Soklet.run(f.config, () -> {
				try (Socket held = f.request(HttpMethod.GET, "ok")) {
					assertTrue(readHead(held).startsWith("HTTP/1.1 200"));
					await(() -> !f.streamEvents.isEmpty());
					try (Socket rejected = f.request(HttpMethod.GET, "alias")) {
						assertTrue(readHead(rejected).startsWith("HTTP/1.1 503"));
					}
					await(() -> f.handshakeFailures.size() == 1);
					try (Socket rejected = f.request(HttpMethod.GET, "alias-gone")) {
						assertTrue(readHead(rejected).startsWith("HTTP/1.1 500"));
					}
					await(() -> f.handshakeFailures.size() == 2);
				}
			}));
		} else {
			SokletSimulator.run(SimulatorConfig.fromSokletConfig(f.config), simulator -> {
				try (var held = assertInstanceOf(SseRequestResult.HandshakeAccepted.class,
						simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/ok")))) {
					var rejected = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/alias")));
					assertEquals(503, rejected.getHttpRequestResult().getMarshaledResponse().getStatusCode());
					await(() -> f.handshakeFailures.size() == 1);
					var failed = assertInstanceOf(SseRequestResult.RequestFailed.class,
							simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/events/alias-gone")));
					assertEquals(500, failed.getHttpRequestResult().getMarshaledResponse().getStatusCode());
					await(() -> f.handshakeFailures.size() == 2);
				}
			});
		}
		assertEquals(List.of("/events/routed", "/events/routed-gone"), capacityPaths);
		assertEquals(List.of(200, 503, 500), f.writeStatuses);
		assertEquals(List.of("CAPACITY_EXCEEDED", "INTERNAL_ERROR"), f.handshakeFailures.stream().map(Failure::reason).toList());
		assertInstanceOf(java.nio.file.NoSuchFileException.class,
				assertInstanceOf(java.io.UncheckedIOException.class, f.handshakeFailures.get(1).cause()).getCause());
	}

	@Test
	void connectionLimitReturns500WhenTheOverloadFileIsUnavailable(@TempDir Path directory) throws Exception {
		ResponseMarshaler marshaler = ResponseMarshaler.builder().serviceUnavailableHandler((request, method) ->
				MarshaledResponse.withStatusCode(503)
						.body(new MarshaledResponseBody.File(directory.resolve("missing"), 0L, 3L)).build()).build();
		Fixture fixture = new Fixture(8, 1, marshaler);
		fixture.verifyShutdown(Soklet.run(fixture.config, () -> {
			try (Socket held = fixture.request(HttpMethod.GET, "ok")) {
				assertTrue(readHead(held).startsWith("HTTP/1.1 200"));
				await(() -> fixture.server.getActiveConnectionCount() == 1 && !fixture.streamEvents.isEmpty());
				try (Socket rejected = fixture.request(HttpMethod.GET, "ok")) {
					assertTrue(readHead(rejected).startsWith("HTTP/1.1 500"));
				}
				await(() -> fixture.handshakeFailures.size() == 1);
				Failure failure = fixture.handshakeFailures.get(0);
				assertEquals("INTERNAL_ERROR", failure.reason());
				assertInstanceOf(java.nio.file.NoSuchFileException.class,
						assertInstanceOf(java.io.UncheckedIOException.class, failure.cause()).getCause());
				assertEquals(1, fixture.resource.calls.get());
				assertEquals(List.of(MetricsCollector.TransportFailureReason.RESPONSE_READY_ERROR), fixture.transportFailures);
			}
		}));
	}

	@Test
	void checkedPostProcessorFailureReleasesOnlyOwnedOverloadFiles(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("maintenance.txt"), "maintenance");
		for (boolean live : List.of(false, true)) {
			for (boolean owned : List.of(false, true)) {
				try (FileChannel channel = FileChannel.open(file)) {
					IOException failure = new IOException("post-processing the overload response failed");
					ResponseMarshaler marshaler = ResponseMarshaler.builder().serviceUnavailableHandler((request, method) ->
							MarshaledResponse.withStatusCode(503).body(channel, 0L, 11L, owned).build())
							.postProcessor(response -> {
								if (response.getStatusCode() == 503) throw unchecked(failure);
									return response;
								}).build();
					Fixture fixture = new Fixture(1, 0, marshaler);
					if (live) {
							fixture.verifyShutdown(Soklet.run(fixture.config, () -> {
								try (Socket held = fixture.request(HttpMethod.GET, "ok")) {
									assertTrue(readHead(held).startsWith("HTTP/1.1 200"));
									try (Socket rejected = fixture.request(HttpMethod.GET, "ok")) {
										assertTrue(readHead(rejected).startsWith("HTTP/1.1 500"));
									}
							}
							}));
						} else {
							SokletSimulator.run(SimulatorConfig.fromSokletConfig(fixture.config), simulator -> {
								Request request = Request.fromPath(HttpMethod.GET, "/events/ok");
								try (var held = assertInstanceOf(SseRequestResult.HandshakeAccepted.class, simulator.performSseRequest(request))) {
									var rejected = assertInstanceOf(SseRequestResult.RequestFailed.class, simulator.performSseRequest(request));
										assertEquals(500, rejected.getHttpRequestResult().getMarshaledResponse().getStatusCode());
									}
							});
						}
					assertEquals(List.of(new Failure("INTERNAL_ERROR", failure)), fixture.handshakeFailures);
					assertEquals(!owned, channel.isOpen());
				}
			}
		}
	}

	@SuppressWarnings("unchecked")
	private static <T extends Throwable> RuntimeException unchecked(Throwable failure) throws T {
		throw (T) failure;
	}

	@Test
	void capacityMarshalerFailureWritesFailsafeAndPreservesItsCause() throws Exception {
		IllegalStateException failure = new IllegalStateException("capacity response failed");
		ResponseMarshaler marshaler = ResponseMarshaler.builder()
				.serviceUnavailableHandler((request, method) -> { throw failure; }).build();
		Fixture f = new Fixture(1, 0, marshaler);
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket held = f.request(HttpMethod.GET, "ok")) {
				assertTrue(readHead(held).startsWith("HTTP/1.1 200"));
				await(() -> f.server.getActiveConnectionCount() == 1 && !f.streamEvents.isEmpty());
				try (Socket rejected = f.request(HttpMethod.GET, "ok")) {
					String response = readHead(rejected);
					assertTrue(response.startsWith("HTTP/1.1 500"), response);
				}
				await(() -> f.handshakeFailures.size() == 1);
				assertEquals("INTERNAL_ERROR", f.handshakeFailures.get(0).reason());
				assertSame(failure, f.handshakeFailures.get(0).cause());
				assertEquals(2, f.resource.calls.get());
				assertEquals(1, f.resource.initializers.get());
				assertEquals(1, f.server.getActiveConnectionCount());
			}
		});
		f.verifyShutdown(result);
	}

	@Test
	void handlerFailureKeepsItsActualCause() throws Exception {
		Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket socket = f.request(HttpMethod.GET, "handler")) {
				assertTrue(readHead(socket).startsWith("HTTP/1.1 500")); await(() -> f.handshakeFailures.size() == 1);
				assertEquals("INTERNAL_ERROR", f.handshakeFailures.get(0).reason());
				assertSame(f.resource.failure, f.handshakeFailures.get(0).cause());
				assertTrue(f.streamEvents.isEmpty());
			}
		});
		f.verifyShutdown(result);
	}

	@Test
	void explicitApplicationRejectionRemainsARejection() throws Exception {
		Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket socket = f.request(HttpMethod.GET, "reject")) {
				assertTrue(readHead(socket).startsWith("HTTP/1.1 403")); await(() -> f.handshakeFailures.size() == 1);
				assertEquals("HANDSHAKE_REJECTED", f.handshakeFailures.get(0).reason());
				assertNull(f.handshakeFailures.get(0).cause());
				assertTrue(f.streamEvents.isEmpty());
			}
		});
		f.verifyShutdown(result);
	}

	@Test
	void headPreparationFailureKeepsItsCauseBeforeAnyStreamIsEstablished() throws Exception {
		Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket socket = f.request(HttpMethod.GET, "badheader")) {
				assertTrue(readHead(socket).startsWith("HTTP/1.1 500")); await(() -> f.handshakeFailures.size() == 1);
				assertEquals("INTERNAL_ERROR", f.handshakeFailures.get(0).reason());
				assertNotNull(f.handshakeFailures.get(0).cause());
				assertTrue(f.streamEvents.isEmpty());
			}
		});
		f.verifyShutdown(result);
	}

	@Test
	void failedAcceptedHeadWriteKeepsItsCauseAndDoesNotEstablishAStream() throws Exception {
		Fixture f = new Fixture(8, 0, ResponseMarshaler.defaultInstance());
		f.failHeadWrite = true;
		ShutdownResult result = Soklet.run(f.config, () -> {
			try (Socket socket = f.request(HttpMethod.GET, "ok")) { assertEquals(-1, socket.getInputStream().read()); }
			await(() -> f.handshakeFailures.size() == 1);
			assertEquals("INTERNAL_ERROR", f.handshakeFailures.get(0).reason());
			assertInstanceOf(java.nio.channels.ClosedChannelException.class, f.handshakeFailures.get(0).cause());
			assertTrue(f.streamEvents.isEmpty());
			assertTrue(f.connectionRejections.isEmpty(), f.connectionRejections.toString());
			assertTrue(f.logs.stream().noneMatch(event -> event.getLogEventType() == LogEventType.SSE_SERVER_WRITING_HANDSHAKE_RESPONSE_FAILED
					|| event.getLogEventType() == LogEventType.SERVER_TRANSPORT_FAILURE), f.logs.toString());
		});
		f.verifyShutdown(result);
	}

	@Test
	void handshakeWriteDeadlineRemainsATimeoutWithOriginalSocketCause() throws Exception {
		byte[] responseBody = new byte[8 * 1024 * 1024];
		RequestInterceptor interceptor = new RequestInterceptor() {
			@Override public void interceptRequest(ServerType type, Request request, ResourceMethod method,
					java.util.function.Function<Request, MarshaledResponse> generator,
					java.util.function.Consumer<MarshaledResponse> writer) {
				writer.accept(generator.apply(request).copy().body(responseBody).finish());
			}
		};
		Fixture fixture = new Fixture(8, 0, ResponseMarshaler.defaultInstance(), Duration.ofSeconds(10),
				interceptor, Duration.ofMillis(50));
		ShutdownResult result = Soklet.run(fixture.config, () -> {
			try (Socket socket = fixture.request(HttpMethod.GET, "reject")) {
				socket.setReceiveBufferSize(1024);
				// Keep the socket open without reading. The response exceeds the
				// loopback send window, so the server's own deadline closes it.
				await(() -> fixture.handshakeFailures.size() == 1 && fixture.transportFailures.size() == 1);
				Failure failure = fixture.handshakeFailures.get(0);
				assertEquals("INTERNAL_ERROR", failure.reason());
				java.net.SocketTimeoutException timeout = assertInstanceOf(java.net.SocketTimeoutException.class, failure.cause());
				assertInstanceOf(java.nio.channels.ClosedChannelException.class, timeout.getCause());
				assertEquals(List.of(MetricsCollector.TransportFailureReason.WRITE_TIMEOUT), fixture.transportFailures);
				assertSame(timeout, fixture.transportFailureCauses.get(0));
				assertEquals(List.of("INTERNAL_ERROR"), fixture.connectionRejections);
				assertTrue(fixture.streamEvents.isEmpty());
				List<LogEvent> writeErrors = fixture.logs.stream().filter(event -> event.getLogEventType()
						== LogEventType.SSE_SERVER_WRITING_HANDSHAKE_RESPONSE_FAILED).toList();
				assertEquals(1, writeErrors.size(), fixture.logs.toString());
				assertSame(timeout, writeErrors.get(0).getThrowable().orElseThrow());
			}
		});
		fixture.verifyShutdown(result);
	}

	private record Failure(String reason, Throwable cause) {}


	private static Set<String> allow(String response) {
		return response.lines().filter(line -> line.startsWith("Allow: "))
				.flatMap(line -> Stream.of(line.substring(7).split(",\\s*")))
				.collect(Collectors.toSet());
	}

	private static String readHead(Socket socket) throws Exception {
		StringBuilder head = new StringBuilder();
		int value;
		while ((value = socket.getInputStream().read()) >= 0) {
			head.append((char) value);
			if (head.toString().endsWith("\r\n\r\n"))
				break;
		}
		return head.toString();
	}

	private static void await(BooleanSupplier condition) throws Exception {
		long end = System.nanoTime() + 3_000_000_000L;
		while (!condition.getAsBoolean() && System.nanoTime() < end)
			Thread.sleep(5);
		assertTrue(condition.getAsBoolean());
	}

	private static final class Fixture {
		final int port = findFreePort();
		final DefaultSseServer server;
		final Resource resource = new Resource();
		final SokletConfig config;
		final List<String> streamEvents = new CopyOnWriteArrayList<>();
		final List<String> metricEvents = new CopyOnWriteArrayList<>();
		final List<String> connectionRejections = new CopyOnWriteArrayList<>();
		final List<Failure> handshakeFailures = new CopyOnWriteArrayList<>();
		final List<Integer> writeStatuses = new CopyOnWriteArrayList<>();
		final List<Map<String, List<String>>> writtenHeaders = new CopyOnWriteArrayList<>();
		final List<StreamTermination> terminations = new CopyOnWriteArrayList<>();
		final AtomicReference<SseConnection> establishedConnection = new AtomicReference<>();
		final List<LogEvent> logs = new CopyOnWriteArrayList<>();
		final List<MetricsCollector.TransportFailureReason> transportFailures = new CopyOnWriteArrayList<>();
		final List<Throwable> transportFailureCauses = new CopyOnWriteArrayList<>();
		boolean failHeadWrite;

		Fixture(int capacity, int connections, ResponseMarshaler marshaler) throws Exception {
			this(capacity, connections, marshaler, Duration.ofSeconds(10));
		}

		Fixture(int capacity, int connections, ResponseMarshaler marshaler, Duration timeout) throws Exception {
			this(capacity, connections, marshaler, timeout, RequestInterceptor.defaultInstance());
		}
		Fixture(int capacity, int connections, ResponseMarshaler marshaler, Duration timeout, RequestInterceptor interceptor) throws Exception {
			this(capacity, connections, marshaler, timeout, interceptor, Duration.ofSeconds(30));
		}
		Fixture(int capacity, int connections, ResponseMarshaler marshaler, Duration timeout,
				RequestInterceptor interceptor, Duration writeTimeout) throws Exception {
			server = (DefaultSseServer) SseServer.withPort(port).host("127.0.0.1")
					.streamingLifecycleCapacity(capacity).concurrentConnectionLimit(connections)
					.connectionQueueCapacity(1).requestHandlerTimeout(timeout)
					.writeTimeout(writeTimeout)
					.verifyConnectionOnceEstablished(false).build();
			config = SokletConfig.withSseServer(server)
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Resource.class)))
					.instanceProvider(new InstanceProvider() {
						@Override public <T> T provide(Class<T> type) {
							return type == Resource.class ? type.cast(resource) : InstanceProvider.defaultInstance().provide(type);
						}
					})
					.responseMarshaler(marshaler)
					.requestInterceptor(interceptor)
					.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(Duration.ofSeconds(10)).startupCancelationTimeout(Duration.ofSeconds(1))
							.gracefulShutdownTimeout(Duration.ofMillis(300))
							.forcedShutdownTimeout(Duration.ofSeconds(1)).build())
					.lifecycleObserver(new LifecycleObserver() {
						@Override public void didReceiveLogEvent(LogEvent logEvent) { logs.add(logEvent); }
						@Override public void didEstablishSseConnection(SseConnection connection) {
							establishedConnection.set(connection); streamEvents.add("established");
						}
						@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							streamEvents.add("will:" + termination.getReason());
						}
						@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							terminations.add(termination);
							streamEvents.add("did:" + termination.getReason());
						}
						@Override public void didFailToEstablishSseConnection(Request request, ResourceMethod resourceMethod,
								SseConnection.HandshakeFailureReason reason, Throwable failure) {
							handshakeFailures.add(new Failure(reason.name(), failure));
						}
						@Override public void didFailToAcceptConnection(ServerType serverType, java.net.InetSocketAddress remoteAddress,
								ConnectionRejectionReason reason, Throwable failure) {
							connectionRejections.add(reason.name());
						}
						@Override public void didWriteResponse(ServerType serverType, Request request, ResourceMethod method,
								MarshaledResponse response, Duration duration) {
							writtenHeaders.add(response.getHeaders());
							writeStatuses.add(response.getStatusCode());
						}
						@Override public void willWriteResponse(ServerType serverType, Request request,
								ResourceMethod resourceMethod, MarshaledResponse response) {
							if (!failHeadWrite)
								return;
							// Close the admitted channel before the transport's head write, avoiding a timing-dependent TCP reset.
							try {
								var field = DefaultSseServer.class.getDeclaredField("activeHandshakes");
								field.setAccessible(true);
								for (Object key : ((Map<?, ?>) field.get(server)).keySet())
									((SocketChannel) key).close();
							} catch (ReflectiveOperationException | IOException failure) {
								throw new IllegalStateException(failure);
							}
						}
					})
					.metricsCollector(new MetricsCollector() {
						@Override public void didRecordTransportFailure(ServerType type, TransportFailureReason reason, Throwable failure) {
							transportFailureCauses.add(failure);
							transportFailures.add(reason);
						}
						@Override public void didEstablishSseConnection(SseConnection connection) { metricEvents.add("established"); }
						@Override public void willTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							metricEvents.add("will:" + termination.getReason());
						}
						@Override public void didTerminateSseConnection(SseConnection connection, StreamTermination termination) {
							metricEvents.add("did:" + termination.getReason());
						}
					}).build();
		}

		Socket request(HttpMethod httpMethod, String mode) throws Exception {
			Socket socket = connectWithRetry("127.0.0.1", port, 2000);
			socket.setSoTimeout(3000);
			socket.getOutputStream().write((httpMethod + " /events/" + mode + " HTTP/1.1\r\nHost: localhost\r\n\r\n")
					.getBytes(StandardCharsets.ISO_8859_1));
			return socket;
		}

		void verifyShutdown(ShutdownResult result) {
			assertTrue(result.isComplete());
		}
	}

	public static final class Resource {
		final AtomicInteger calls = new AtomicInteger();
		final AtomicInteger initializers = new AtomicInteger();
		final IOException failure = new IOException("application replay failure");

		@SseEventSource("/events/{mode}")
		public SseHandshakeResult events(Request request) throws Exception {
			calls.incrementAndGet();
			String mode = request.getPath().substring(request.getPath().lastIndexOf('/') + 1);
			if (mode.equals("handler"))
				throw failure;
			if (mode.equals("reject"))
				return SseHandshakeResult.rejectWithResponse(Response.fromStatusCode(403));
			return SseHandshakeResult.Accepted.builder()
					.headers(mode.equals("badheader") ? Map.of("Content-Length", List.of("1")) : Map.of())
					.clientInitializer(unicaster -> {
						initializers.incrementAndGet();
						if (mode.equals("checked"))
							throw failure;
						if (mode.equals("overflow") || mode.equals("caught") || mode.equals("wrapped")) {
							unicaster.unicastEvent(SseEvent.withData("first").build());
							try {
								unicaster.unicastEvent(SseEvent.withData("second").build());
							} catch (IllegalStateException overflow) {
								if (mode.equals("wrapped")) throw new IllegalStateException("initializer failed", overflow);
								if (!mode.equals("caught")) throw overflow;
							}
						}
					}).build();
		}
	}
}
