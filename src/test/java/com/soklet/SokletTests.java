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

import com.soklet.annotation.GET;
import com.soklet.annotation.HEAD;
import com.soklet.annotation.Multipart;
import com.soklet.annotation.POST;
import com.soklet.annotation.PathParameter;
import com.soklet.annotation.QueryParameter;
import com.soklet.annotation.RequestBody;
import com.soklet.annotation.RequestHeader;
import com.soklet.annotation.SseEventSource;
import com.soklet.exception.IllegalRequestBodyException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.util.ArrayList;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static com.soklet.Utilities.emptyByteArray;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class SokletTests {
	@Test
	public void requestHandlingBasics() {
		SokletSimulator.run(configurationForResourceClasses(SimulatorConfig.builder(),
				Set.of(RequestHandlingBasicsResource.class)), simulator -> {
			// Response body should be "hello world" as bytes
			HttpRequestResult requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET, "/hello-world").build());

			Assertions.assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");

			// Missing query param?  It should be a 400
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET, "/integer-query-param")
							.build());

			assertEquals(Integer.valueOf(400), requestResult.getMarshaledResponse().getStatusCode());

			// Have the query param?  It's a 204
			requestResult = simulator.performHttpRequest(
					Request.withRawUrl(HttpMethod.GET, "/integer-query-param?intQueryParam=123")
							.build());

			assertEquals(Integer.valueOf(204), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals(emptyByteArray(), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Received a response body but didn't expect one");

			// Have the custom-named query param?  It's a 200 and echoes back the param as a string
			requestResult = simulator.performHttpRequest(
					Request.withRawUrl(HttpMethod.GET, "/query-param-custom-name?local_date=2023-09-30")
							.build());

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals("2023-09-30".getBytes(StandardCharsets.UTF_8), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");

			// Optional query param, no param provided
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/optional-query-param")
							.build());

			assertEquals(Integer.valueOf(204), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals(emptyByteArray(), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Received a response body but didn't expect one");

			// Optional query param, param provided
			requestResult = simulator.performHttpRequest(
					Request.withRawUrl(HttpMethod.POST, "/optional-query-param?optionalQueryParam=123.456789")
							.build());

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals("123.456789".getBytes(StandardCharsets.UTF_8), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");

			// Integer (nonprimitive) request body, integer is required but not provided
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-integer-request-body")
							.build());

			assertEquals(Integer.valueOf(400), requestResult.getMarshaledResponse().getStatusCode());

			// Integer (nonprimitive) request body, integer is required and provided
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-integer-request-body")
							.body("123".getBytes(StandardCharsets.UTF_8))
							.build());

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals("123".getBytes(StandardCharsets.UTF_8), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");

			// Integer (nonprimitive) request body, integer is not required and not provided.
			// This exercises Optional<T> as opposed to @RequestBody(optional=true)
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-integer-optional-request-body-1")
							.build());

			assertEquals(Integer.valueOf(204), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals(null, requestResult.getMarshaledResponse().bodyBytesOrNull(),
					"Response body doesn't match");

			// Integer (nonprimitive) request body, integer is not required and not provided.
			// This exercises @RequestBody(optional=true) as opposed to Optional<T>
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-integer-optional-request-body-2")
							.build());

			assertEquals(Integer.valueOf(204), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals(null, requestResult.getMarshaledResponse().bodyBytesOrNull(),
					"Response body doesn't match");

			// Integer (primitive) request body, integer is required and provided
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-int-request-body")
							.body("123".getBytes(StandardCharsets.UTF_8))
							.build());

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals("123".getBytes(StandardCharsets.UTF_8), requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");

			// Integer (primitive) request body, integer is required but not provided
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-int-request-body")
							.build());

			assertEquals(Integer.valueOf(400), requestResult.getMarshaledResponse().getStatusCode());

			// Integer (primitive) request body, integer is not required and not provided
			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/echo-int-optional-request-body")
							.build());

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			Assertions.assertArrayEquals("0".getBytes(StandardCharsets.UTF_8), // 0 is understood to be the default value for uninitialized int
					requestResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");
		});
	}

	@Test
	public void requestResults() {
		SokletSimulator.run(configurationForResourceClasses(SimulatorConfig.builder(),
				Set.of(RequestHandlingBasicsResource.class)), simulator -> {
			// Response body should be "hello world" as bytes
			HttpRequestResult requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET, "/hello-world").build());

			Response response = requestResult.getResponse().get();
			Object responseBody = response.getBody().get();

			assertEquals("hello world", responseBody, "Response body doesn't match");

			ResourceMethod resourceMethod = requestResult.getResourceMethod().get();
			Method expectedMethod;

			try {
				expectedMethod = RequestHandlingBasicsResource.class.getMethod("helloWorld");
			} catch (NoSuchMethodException e) {
				throw new RuntimeException(e);
			}

			assertEquals(expectedMethod, resourceMethod.getMethod(), "Resource method doesn't match");
		});
	}

	@Test
	public void testMultipart() {
		SokletSimulator.run(configurationForResourceClasses(SimulatorConfig.builder(),
				Set.of(MultipartResource.class)), simulator -> {
			byte[] requestBody;

			try {
				requestBody = Files.readAllBytes(Path.of("src/test/resources/multipart-request-body"));
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}

			HttpRequestResult requestResult = simulator.performHttpRequest(
					Request.withRawUrl(HttpMethod.POST, "/multipart-upload?upload_progress_id=12344")
							.headers(Map.of(
									"Content-Type", List.of("multipart/form-data; boundary=----WebKitFormBoundary59MIY6fOE42AL48U"),
									"Content-Length", List.of(String.valueOf(requestBody.length))
							))
							.body(requestBody)
							.build());

			assertEquals(Integer.valueOf(204), requestResult.getMarshaledResponse().getStatusCode());
		});
	}

	@ThreadSafe
	public static class MultipartResource {
		@POST("/multipart-upload")
		public void multipartUpload(Request request,
																@Multipart(name = "not-really-int") String notReallyAnInt,
																@Multipart(name = "not-really-int") Optional<String> optionalNotReallyAnInt,
																@Multipart(name = "one") List<MultipartField> oneAsList,
																MultipartField another,
																@Multipart(name = "another") Optional<List<byte[]>> anotherAsOptionalListOfBytes,
																@Multipart(name = "another") Optional<List<Integer>> anotherAsOptionalListOfInteger,
																@Multipart(name = "another") String anotherAsString,
																@Multipart(name = "another") byte[] anotherAsBytes,
																@Multipart(name = "another") Optional<Double> anotherAsOptionalDouble,
																@Multipart(name = "another") Optional<byte[]> anotherAsOptionalBytes) {
			assertEquals("3x", notReallyAnInt);
			assertEquals(Optional.of("3x"), optionalNotReallyAnInt);
			assertEquals(2, oneAsList.size());
			assertEquals("1", oneAsList.get(0).getDataAsString().get());
			assertEquals("2", oneAsList.get(1).getDataAsString().get());
			assertEquals("3", another.getDataAsString().get());
			assertEquals("3", anotherAsString);
			assertEquals("3", new String(anotherAsBytes, StandardCharsets.UTF_8));
			assertEquals("3", new String(anotherAsOptionalListOfBytes.get().get(0), StandardCharsets.UTF_8));
			assertEquals(3, anotherAsOptionalListOfInteger.get().get(0), 0);
			assertEquals("3", new String(anotherAsOptionalBytes.get(), StandardCharsets.UTF_8));
			assertEquals(3D, anotherAsOptionalDouble.get(), 0);
		}
	}

	@ThreadSafe
	public static class RequestHandlingBasicsResource {
		@GET("/hello-world")
		public String helloWorld() {
			return "hello world";
		}

		@GET("/integer-query-param")
		public Response integerQueryParam(@NonNull @QueryParameter Integer intQueryParam) {
			requireNonNull(intQueryParam);
			return Response.withStatusCode(204).build();
		}

		@GET("/query-param-custom-name")
		public Response queryParamCustomName(@NonNull @QueryParameter(name = "local_date") LocalDate localDate) {
			requireNonNull(localDate);
			// Echoes back date in ISO yyyy-MM-dd format
			return Response.withStatusCode(200).body(DateTimeFormatter.ISO_DATE.format(localDate)).build();
		}

		@POST("/optional-query-param")
		public Response optionalQueryParam(@NonNull @QueryParameter Optional<BigDecimal> optionalQueryParam) {
			requireNonNull(optionalQueryParam);

			if (optionalQueryParam.isPresent())
				return Response.withStatusCode(200)
						.body(optionalQueryParam.get())
						.build();

			return Response.withStatusCode(204).build();
		}

		@POST("/echo-integer-request-body")
		public Integer echoIntegerRequestBody(@NonNull @RequestBody Integer requestBody) {
			requireNonNull(requestBody);
			return requestBody;
		}

		@POST("/echo-integer-optional-request-body-1")
		public void echoIntegerOptionalRequestBody1(@NonNull @RequestBody Optional<Integer> requestBody) {
			requireNonNull(requestBody);
		}

		@POST("/echo-integer-optional-request-body-2")
		public void echoIntegerOptionalRequestBody2(@Nullable @RequestBody(optional = true) Integer requestBody) {
			if (requestBody != null)
				throw new IllegalArgumentException("Request body should have been null");
		}

		@POST("/echo-int-request-body")
		public Integer echoIntRequestBody(@RequestBody int requestBody) {
			requireNonNull(requestBody);
			return requestBody;
		}

		@POST("/echo-int-optional-request-body")
		public int echoIntOptionalRequestBody(@RequestBody(optional = true) int requestBody) {
			return requestBody;
		}
	}

	@Test
	public void testVarargs() {
		SokletSimulator.run(configurationForResourceClasses(SimulatorConfig.builder()
				.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(java.time.Duration.ofSeconds(10))
						.startupCancelationTimeout(java.time.Duration.ofSeconds(1)).gracefulShutdownTimeout(java.time.Duration.ofSeconds(1))
						.forcedShutdownTimeout(java.time.Duration.ofSeconds(1)).build()),
				Set.of(VarargsResource.class)), simulator -> {
			HttpRequestResult requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET, "/static/js/some/file/example.js")
							.build()
			);

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			assertEquals("js/some/file/example.js", requestResult.getResponse().get().getBody().get());


			requestResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET, "/123/static/js/some/file/example.js")
							.build()
			);

			assertEquals(Integer.valueOf(200), requestResult.getMarshaledResponse().getStatusCode());
			assertEquals("123-js/some/file/example.js", requestResult.getResponse().get().getBody().get());

		});
		SokletStartupException failure = assertThrows(SokletStartupException.class,
				() -> SokletSimulator.run(configurationForResourceClasses(SimulatorConfig.builder()
						.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(java.time.Duration.ofSeconds(10))
								.startupCancelationTimeout(java.time.Duration.ofSeconds(1)).gracefulShutdownTimeout(java.time.Duration.ofSeconds(1))
								.forcedShutdownTimeout(java.time.Duration.ofSeconds(1)).build()),
						Set.of(InvalidVarargsResource.class)), simulator -> {
					throw new AssertionError("Invalid bindings must fail before request processing");
				}));
		assertInstanceOf(IllegalArgumentException.class, failure.getCause());
		assertTrue(failure.getCause().getMessage().contains("Varargs path parameters must use String"));
	}

	@ThreadSafe
	public static class VarargsResource {
		@GET("/static/{path*}")
		public String basicVarargs(@PathParameter String path) {
			return path;
		}

		@GET("/{something}/static/{path*}")
		public String complexVarargs(@PathParameter Integer something,
																 @PathParameter String path) {
			return something + "-" + path;
		}

	}

	public static class InvalidVarargsResource {
		@GET("/static2/{anotherPath*}")
		public Integer illegalVarargsType(@PathParameter Integer anotherPath /* only String is supported */) {
			return anotherPath;
		}
	}

	@Test
	public void httpHead() {
		SokletSimulator.run(configurationForResourceClasses(SimulatorConfig.builder(),
				Set.of(HttpHeadResource.class)), simulator -> {
			// Response headers should be the same as the GET equivalent, but HTTP 204 and no response body
			HttpRequestResult getMethodResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET, "/hello-world").build());

			Assertions.assertArrayEquals("hello world".getBytes(StandardCharsets.UTF_8), getMethodResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Response body doesn't match");

			// Response headers should be the same as the GET equivalent, but HTTP 204 and no response body
			HttpRequestResult headMethodResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.HEAD, "/hello-world").build());

			assertEquals(Integer.valueOf(200), headMethodResult.getMarshaledResponse().getStatusCode());
			assertEquals(getMethodResult.getMarshaledResponse().getHeaders(), headMethodResult.getMarshaledResponse().getHeaders(),
					"GET and HEAD headers don't match");
			Assertions.assertArrayEquals(emptyByteArray(), headMethodResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Received a response body but didn't expect one");

			// If you want to handle your own HEAD requests, we still prevent you from trying to send a response body
			HttpRequestResult explicitHeadMethodResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.HEAD, "/explicit-head-handling").build());

			Assertions.assertArrayEquals(emptyByteArray(), explicitHeadMethodResult.getMarshaledResponse().bodyBytesOrEmpty(),
					"Received a response body but didn't expect one");
		});
	}

	@ThreadSafe
	public static class HttpHeadResource {
		@GET("/hello-world")
		public String helloWorld() {
			return "hello world";
		}

		@HEAD("/explicit-head-handling")
		public Object explicitHeadHandling() {
			return "violating spec by trying to return a HEAD response body";
		}
	}

	@NonNull
	protected SimulatorConfig configurationForResourceClasses(
			SimulatorConfig.@NonNull Builder config,
			@NonNull Set<Class<?>> resourceClasses) {
		return config.httpServer().sseServer()
				// Use a resource method resolver that explicitly specifies resource classes
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(resourceClasses))
				// Quiet logging to keep the console clean
				.lifecycleObserver(new LifecycleObserver() {
					@Override
					public void didReceiveLogEvent(@NonNull LogEvent logEvent) {
						// No-op
					}
				})
				.build();
	}

	@Test
	public void httpResourceMethodsRequireHttpServer() {
		SokletConfig config = SokletConfig.withSseServer(SseServer.withPort(0).build())
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(RequestHandlingBasicsResource.class)))
				.build();

		Soklet soklet = Soklet.fromConfig(config);
		assertThrows(SokletStartupException.class, soklet::start);
	}

	@Test
	public void simulatorPerformRequestFailsFastWhenNoHttpServerConfigured() {
		SokletSimulator.run(SimulatorConfig.builder().sseServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(SseOnlyResource.class)))
				.build(), simulator -> assertThrows(IllegalStateException.class,
				() -> simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/sse-only"))));
	}

	@Test
	public void httpOnlyMockServerInitializeStoresSokletConfig() {
		Soklet.MockHttpServer mockHttpServer = new Soklet.MockHttpServer();
		SokletConfig sokletConfig = SokletConfig.withHttpServer(mockHttpServer)
				.resourceMethodResolver(ResourceMethodResolver.fromMethods(Set.of()))
				.lifecycleObserver(new QuietLifecycle())
				.build();

		mockHttpServer.initialize(sokletConfig, (request, requestResultConsumer) -> {
			throw new UnsupportedOperationException("unused");
		});

		assertEquals(sokletConfig, mockHttpServer.getSokletConfig().orElseThrow());
	}

	@Test
	public void sokletRollsBackStartedHttpServerWhenLaterSseStartFails() {
		FakeHttpServer fakeHttpServer = new FakeHttpServer();
		FailingStartSseServer failingSseServer = new FailingStartSseServer();
		SokletConfig sokletConfig = SokletConfig.withSseServer(failingSseServer)
				.httpServer(fakeHttpServer)
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(RequestHandlingBasicsResource.class)))
				.lifecycleObserver(new QuietLifecycle())
				.build();

		Soklet soklet = Soklet.fromConfig(sokletConfig);
		SokletStartupException startup = assertThrows(
				SokletStartupException.class, soklet::start);
		Assertions.assertSame(startup.getShutdownResult(),
				soklet.getShutdownResult().orElseThrow());
		Assertions.assertDoesNotThrow(soklet::close,
				"Complete startup rollback must make close nonthrowing");

		Assertions.assertFalse(fakeHttpServer.isRunning());
		Assertions.assertTrue(fakeHttpServer.wasStopped());
		Assertions.assertFalse(failingSseServer.isRunning());
	}

	@Test
	public void verifyHeaderValidation() {
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("X-Test", List.of("ok\r\nInjected-Header: yes"));

		assertThrows(IllegalArgumentException.class, () ->
				Response.withStatusCode(200)
						.headers(headers)
						.build());

		assertThrows(IllegalArgumentException.class, () ->
				MarshaledResponse.withStatusCode(200)
						.headers(headers)
						.build());
	}

	@Test
	void plusBecomesSpace_percent2BBecomesPlus() {
		Map<String, List<String>> qp = Utilities.extractQueryParametersFromQuery(
				"q=a+b%2B", QueryFormat.X_WWW_FORM_URLENCODED, StandardCharsets.UTF_8);
		assertEquals(List.of("a b+"), qp.get("q"));
	}


	@Test
	public void multipleHeaderLinesAreMergedForLocales() {
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("Accept-Language", new ArrayList<>(List.of(
				"en-US;q=0.5",
				"fr-CA;q=1.0"
		)));

		Request req = Request.withPath(HttpMethod.GET, "/").headers(headers).build();

		List<String> tags = req.getLocales().stream()
				.map(Locale::toLanguageTag)
				.toList();

		// Both should be present
		Assertions.assertTrue(tags.contains("en-US") && tags.contains("fr-CA"),
				"Accept-Language split across multiple header lines must be merged");
	}

	@Test
	public void wildcardAcceptLanguageReturnsNoLocales() {
		Map<String, List<String>> headers = Map.of("Accept-Language", List.of("*"));

		Request req = Request.withPath(HttpMethod.GET, "/").headers(headers).build();

		Assertions.assertTrue(req.getLocales().isEmpty(), "Wildcard Accept-Language should not map to a concrete locale");
	}

	@Test
	public void multipleHeaderLinesAreMergedForLanguageRanges() {
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("Accept-Language", new ArrayList<>(List.of(
				"en-US;q=0.4",
				"fr-CA;q=1.0"
		)));

		Request req = Request.withPath(HttpMethod.GET, "/").headers(headers).build();

		List<String> ranges = req.getLanguageRanges().stream()
				.map(Locale.LanguageRange::getRange)
				.toList();

		Assertions.assertTrue(ranges.contains("en-us") || ranges.contains("en-US"));
		Assertions.assertTrue(ranges.contains("fr-ca") || ranges.contains("fr-CA"));
	}

	@Test
	public void multipleHeaderLinesAreMergedForMediaRanges() {
		Map<String, List<String>> headers = new LinkedHashMap<>();
		headers.put("Accept", new ArrayList<>(List.of(
				"text/html;q=0.5",
				"application/json"
		)));

		Request req = Request.withPath(HttpMethod.GET, "/").headers(headers).build();

		List<String> subtypes = req.getMediaRanges().stream()
				.map(MediaRange::getSubtype)
				.toList();

		// Both lines must be merged, and the q=1 json entry must outrank the q=0.5 html entry
		Assertions.assertEquals(List.of("json", "html"), subtypes);
	}

	@Test
	public void absentAcceptHeaderYieldsNoMediaRanges() {
		Request req = Request.withPath(HttpMethod.GET, "/").build();

		Assertions.assertTrue(req.getMediaRanges().isEmpty(),
				"No Accept header should produce an empty media range list");
	}

	@Test
	public void mediaRangesAreCachedAfterFirstInvocation() {
		Map<String, List<String>> headers = Map.of("Accept", List.of("text/html, application/json;q=0.2"));

		Request req = Request.withPath(HttpMethod.GET, "/").headers(headers).build();

		Assertions.assertSame(req.getMediaRanges(), req.getMediaRanges(),
				"Parsed media ranges should be cached and re-used");
	}

	static class SimulatorDecodingResource {
		@GET("/widgets/{id}")
		public Response echo(@PathParameter String id) {
			return Response.withStatusCode(200)
					.body(id.getBytes(StandardCharsets.UTF_8))
					.build();
		}
	}

	@Test
	public void encodedSpaceInPath_isDecodedInSimulatorToo() {
		SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(SimulatorDecodingResource.class)))
				.build(), sim -> {
			var res = sim.performHttpRequest(Request.withRawUrl(HttpMethod.GET, "/widgets/ab%20c").build());
			assertEquals(200, res.getMarshaledResponse().getStatusCode());
			assertEquals("ab c", new String(res.getMarshaledResponse().bodyBytesOrEmpty(), StandardCharsets.UTF_8));

			res = sim.performHttpRequest(Request.withPath(HttpMethod.GET, "/widgets/ab c").build());
			assertEquals(200, res.getMarshaledResponse().getStatusCode());
			assertEquals("ab c", new String(res.getMarshaledResponse().bodyBytesOrEmpty(), StandardCharsets.UTF_8));
		});
	}

	@Test
	public void duplicatePlaceholderNames_areRejected() {
		assertThrows(IllegalArgumentException.class, () -> {
			ResourcePathDeclaration.fromPath("/a/{id}/b/{id}");
		}, "Duplicate placeholder names should be illegal");
	}


	@Test
	public void emptyBoundaryThrowsException() {
		// Should throw an exception due to empty boundary
		assertThrows(IllegalRequestBodyException.class, () -> {
			// The boundary value is present but empty: "boundary="
			String requestBody = "--\r\n" +
					"Content-Disposition: form-data; name=\"field1\"\r\n\r\n" +
					"value1\r\n" +
					"--\r\n";

			Request request = Request.withPath(HttpMethod.POST, "/upload")
					.body(requestBody.getBytes(StandardCharsets.UTF_8))
					.headers(Map.of("Content-Type", List.of("multipart/form-data; boundary=")))
					.build();

			// Trigger lazy-load of multipart parser
			request.getMultipartFields();
		}, "Empty multipart boundary should cause an exception");
	}

	@Test
	public void missingBoundaryThrowsException() {
		// Should throw an exception due to missing boundary
		assertThrows(IllegalRequestBodyException.class, () -> {
			// Create a request with no boundary parameter at all
			String requestBody = "--ABC\r\n" +
					"Content-Disposition: form-data; name=\"field1\"\r\n\r\n" +
					"value1\r\n" +
					"--ABC--\r\n";

			Request request = Request.withPath(HttpMethod.POST, "/upload")
					.body(requestBody.getBytes(StandardCharsets.UTF_8))
					.headers(Map.of("Content-Type", List.of("multipart/form-data"))) // No boundary at all
					.build();

			// Trigger lazy-load of multipart parser
			request.getMultipartFields();

		}, "Missing multipart boundary should cause an exception");
	}

	@Test
	public void whitespaceBoundaryIsInvalid() {
		// Should throw an exception due to whitespace boundary
		assertThrows(IllegalRequestBodyException.class, () -> {
			// Create a request with whitespace boundary
			String requestBody = "--   \r\n" +
					"Content-Disposition: form-data; name=\"field1\"\r\n\r\n" +
					"value1\r\n" +
					"--   --\r\n";

			Request request = Request.withPath(HttpMethod.POST, "/upload")
					.body(requestBody.getBytes(StandardCharsets.UTF_8))
					.headers(Map.of("Content-Type", List.of("multipart/form-data; boundary=   ")))
					.build();

			// Trigger lazy-load of multipart parser
			request.getMultipartFields();
		}, "Whitespace multipart boundary should cause an exception");
	}

	@Test
	public void validBoundarySucceeds() {
		// Arrange: Create a proper multipart request with valid boundary
		String boundary = "----WebKitFormBoundary7MA4YWxkTrZu0gW";
		String requestBody = "--" + boundary + "\r\n" +
				"Content-Disposition: form-data; name=\"field1\"\r\n\r\n" +
				"value1\r\n" +
				"--" + boundary + "--\r\n";

		Request request = Request.withPath(HttpMethod.POST, "/upload")
				.body(requestBody.getBytes(StandardCharsets.UTF_8))
				.headers(Map.of("Content-Type", List.of("multipart/form-data; boundary=" + boundary)))
				.build();

		// Act & Assert: Valid boundary should work correctly
		assertDoesNotThrow(() -> {
			SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(MultipartResource2.class)))
					.build(), simulator -> {
				HttpRequestResult requestResult = simulator.performHttpRequest(request);
				assertEquals(200, requestResult.getMarshaledResponse().getStatusCode(), "Valid multipart request should succeed");
			});
		});
	}

	@Test
	public void quotedBoundaryIsHandled() {
		// Arrange: According to RFC 2046, boundary values can be quoted
		String boundary = "----WebKitFormBoundary";
		String requestBody = "--" + boundary + "\r\n" +
				"Content-Disposition: form-data; name=\"test\"\r\n\r\n" +
				"data\r\n" +
				"--" + boundary + "--\r\n";

		// Boundary is quoted in Content-Type header
		Request request = Request.withPath(HttpMethod.POST, "/upload")
				.body(requestBody.getBytes(StandardCharsets.UTF_8))
				.headers(Map.of("Content-Type", List.of("multipart/form-data; boundary=\"" + boundary + "\"")))
				.build();

		// Act & Assert: Quoted boundary should be handled correctly
		assertDoesNotThrow(() -> {
			SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(MultipartResource2.class)))
					.build(), simulator -> {
				HttpRequestResult requestResult = simulator.performHttpRequest(request);
				assertEquals(200, requestResult.getMarshaledResponse().getStatusCode(), "Quoted boundary should be handled correctly");
			});
		});
	}

	// Test resource that accepts multipart uploads
	public static class MultipartResource2 {
		@POST("/upload")
		public String upload(@Multipart(name = "field1", optional = true) MultipartField field) {
			return "ok";
		}
	}

	@NotThreadSafe
	public static class DuplicateValueResource {
		@GET("/query")
		public void query(@QueryParameter String singleOnly) {
			// Nothing to do
		}

		@GET("/header")
		public void header(@RequestHeader String singleOnly) {
			// Nothing to do
		}
	}

	public static class SseOnlyResource {
		@SseEventSource("/sse-only")
		public SseHandshakeResult sseOnly() {
			return SseHandshakeResult.accept();
		}
	}

	private static final class FakeHttpServer implements HttpServer {
		@NonNull
		private final TransportIdentity identity = TransportIdentity.create();
		private final AtomicBoolean started = new AtomicBoolean();
		private final AtomicBoolean stopped = new AtomicBoolean();
		private final AtomicBoolean proofPublished = new AtomicBoolean();

		@NonNull
		@Override
		public TransportIdentity getTransportIdentity() {
			return this.identity;
		}

		@NonNull
		@Override
		public TransportRuntime attach(
				@NonNull HttpTransportAttachmentContext context,
				@NonNull StartupContext startupContext) {
			TransportTerminationSignal signal = context.getTransportTerminationSignal();
			return new TransportRuntime() {
				@Override public void start(@NonNull StartupContext context) {
					started.set(true);
				}

				@Override public void shutdownGracefully(@NonNull ShutdownContext context) {
					stopAndPublish();
				}

				@Override public void shutdownForcibly(@NonNull ShutdownContext context) {
					stopAndPublish();
				}

				private void stopAndPublish() {
					stopped.set(true);
					started.set(false);
					if (proofPublished.compareAndSet(false, true))
						signal.signalTerminated();
				}
			};
		}

		private boolean isRunning() {
			return this.started.get();
		}

		private boolean wasStopped() {
			return this.stopped.get();
		}
	}

	private static final class FailingStartSseServer implements SseServer {
		@NonNull
		private final TransportIdentity identity = TransportIdentity.create();
		private final AtomicBoolean started = new AtomicBoolean();
		private final AtomicBoolean proofPublished = new AtomicBoolean();

		@NonNull
		@Override
		public TransportIdentity getTransportIdentity() {
			return this.identity;
		}

		@NonNull
		@Override
		public TransportRuntime attach(
				@NonNull SseTransportAttachmentContext context,
				@NonNull StartupContext startupContext) {
			TransportTerminationSignal signal = context.getTransportTerminationSignal();
			return new TransportRuntime() {
				@Override public void start(@NonNull StartupContext context) {
					throw new IllegalStateException("boom");
				}

				@Override public void shutdownGracefully(@NonNull ShutdownContext context) {
					publishProof();
				}

				@Override public void shutdownForcibly(@NonNull ShutdownContext context) {
					publishProof();
				}

				private void publishProof() {
					started.set(false);
					if (proofPublished.compareAndSet(false, true))
						signal.signalTerminated();
				}
			};
		}

		@NonNull
		@Override
		public Optional<? extends SseBroadcaster> acquireBroadcaster(@Nullable ResourcePath resourcePath) {
			return Optional.empty();
		}

		@Override
		@NonNull
		public Long terminateConnections(
				@NonNull Predicate<? super @NonNull SseConnection> connectionPredicate) {
			return 0L;
		}

		private boolean isRunning() {
			return this.started.get();
		}
	}

	private static final class QuietLifecycle implements LifecycleObserver {
		@Override
		public void didReceiveLogEvent(@NonNull LogEvent logEvent) {
			// Keep expected startup-failure logging out of test output.
		}
	}

	@Test
	public void duplicateValueTests() {
		SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(DuplicateValueResource.class)))
				.lifecycleObserver(new LifecycleObserver() {
					@Override
					public void didReceiveLogEvent(@NonNull LogEvent logEvent) {
						// Quiet logging
					}
				})
				.build(), simulator -> {
			Request queryRequest = Request.withRawUrl(HttpMethod.GET, "/query?singleOnly=one&singleOnly=two")
					.build();

			HttpRequestResult queryRequestResult = simulator.performHttpRequest(queryRequest);
			Assertions.assertEquals(400, queryRequestResult.getMarshaledResponse().getStatusCode(), "Unexpected status code for query test");

			Request headerRequest = Request.withPath(HttpMethod.GET, "/header")
					.headers(Map.of("singleOnly", List.of("one", "two")))
					.build();

			HttpRequestResult headerRequestResult = simulator.performHttpRequest(headerRequest);
			Assertions.assertEquals(400, headerRequestResult.getMarshaledResponse().getStatusCode(), "Unexpected status code for header test");
		});
	}
}
