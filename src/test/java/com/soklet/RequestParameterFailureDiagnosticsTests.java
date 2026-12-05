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
import com.soklet.annotation.Multipart;
import com.soklet.annotation.POST;
import com.soklet.annotation.PathParameter;
import com.soklet.annotation.RequestBody;
import com.soklet.annotation.QueryParameter;
import com.soklet.converter.FromStringValueConverter;
import com.soklet.converter.ValueConversionResult;
import com.soklet.converter.ValueConverter;
import com.soklet.converter.ValueConverterRegistry;
import com.soklet.exception.BadRequestException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

final class RequestParameterFailureDiagnosticsTests {
	@Test
	void uncheckedBindingCollaboratorFailuresRemainServerErrorsAndObservable() {
		String pathSecret = "path-secret-7a912fe4";
		String bodySecret = "body-secret-7a912fe4";
		IllegalStateException pathFailure = new IllegalStateException(
				"path-converter-internal-failure");
		IllegalStateException bodyFailure = new IllegalStateException(
				"body-marshaler-internal-failure");
		List<LogEvent> logEvents = new CopyOnWriteArrayList<>();
		ValueConverter<String, Integer> converter =
				new FailingPathConverter(pathFailure);

		SimulatorConfig config = SimulatorConfig.builder()
				.httpServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(
						Set.of(FailureResource.class)))
				.valueConverterRegistry(ValueConverterRegistry
						.fromDefaultsSupplementedBy(Set.of(converter)))
				.requestBodyMarshaler((request, resourceMethod, parameter,
						requestBodyType) -> { throw bodyFailure; })
				.lifecycleObserver(new LifecycleObserver() {
					@Override
					public void didReceiveLogEvent(@NonNull LogEvent logEvent) {
						logEvents.add(logEvent);
					}
				})
				.build();

		SokletSimulator.run(config, simulator -> {
			HttpRequestResult pathResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.GET,
							"/binding-failure/path/" + pathSecret).build());
			Assertions.assertEquals(500,
					pathResult.getMarshaledResponse().getStatusCode());
			assertGenericServerError(pathResult, pathSecret);

			HttpRequestResult bodyResult = simulator.performHttpRequest(
					Request.withPath(HttpMethod.POST, "/binding-failure/body")
							.body(bodySecret.getBytes(StandardCharsets.UTF_8))
							.build());
			Assertions.assertEquals(500,
					bodyResult.getMarshaledResponse().getStatusCode());
			assertGenericServerError(bodyResult, bodySecret);
		});

		List<LogEvent> processingFailures = logEvents.stream()
				.filter(event -> event.getLogEventType()
						== LogEventType.REQUEST_PROCESSING_FAILED)
				.toList();
		Assertions.assertEquals(2, processingFailures.size(),
				logEvents::toString);
		Assertions.assertSame(pathFailure,
				processingFailures.get(0).getThrowable().orElseThrow().getCause());
		Assertions.assertSame(bodyFailure,
				processingFailures.get(1).getThrowable().orElseThrow().getCause());
		for (LogEvent event : processingFailures) {
			Assertions.assertFalse(event.getMessage().contains(pathSecret));
			Assertions.assertFalse(event.getMessage().contains(bodySecret));
		}
	}

	@Test
	void explicitRejectionsAndImplementationFaultsTakeDifferentHttpPaths() {
		var converter = new FromStringValueConverter<Integer>() {
			@Override
			public ValueConversionResult<Integer> performConversion(String from) {
				return switch (from) {
					case null -> ValueConversionResult.empty();
					case "skip" -> ValueConversionResult.empty();
					case "one" -> ValueConversionResult.converted(1);
					case "bad" -> ValueConversionResult.invalid("Expected a spelled-out number.");
					case "broken" -> throw new NullPointerException("bug in custom converter");
					default -> null; // Deliberately violate the SPI contract.
				};
			}
		};
		List<LogEvent> events = new CopyOnWriteArrayList<>();
		var config = SimulatorConfig.builder().httpServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(FailureResource.class)))
				.valueConverterRegistry(ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter)))
				.lifecycleObserver(new LifecycleObserver() {
					@Override public void didReceiveLogEvent(@NonNull LogEvent event) { events.add(event); }
				}).build();
		SokletSimulator.run(config, simulator -> {
			var success = simulator.performHttpRequest(Request.withRawUrl(HttpMethod.GET,
					"/binding-failure/list?value=one&value=skip&value=one").build()).getMarshaledResponse();
			Assertions.assertEquals(200, success.getStatusCode());
			Assertions.assertEquals("[1, 1]", new String(success.bodyBytesOrEmpty(), StandardCharsets.UTF_8));
			for (String value : List.of("skip", "bad", "broken", "null-result")) {
				int expectedStatus = value.equals("skip") || value.equals("bad") ? 400 : 500;
				for (Request request : List.of(
						Request.withRawUrl(HttpMethod.GET, "/binding-failure/list?value=" + value).build(),
						Request.withPath(HttpMethod.POST, "/binding-failure/body")
								.body(value.getBytes(StandardCharsets.UTF_8)).build())) {
					var response = simulator.performHttpRequest(request).getMarshaledResponse();
					Assertions.assertEquals(expectedStatus, response.getStatusCode(), value);
					Assertions.assertFalse(new String(response.bodyBytesOrEmpty(), StandardCharsets.UTF_8)
							.contains("Expected a spelled-out number."));
				}
			}
			Assertions.assertEquals(400, simulator.performHttpRequest(Request.withRawUrl(HttpMethod.GET,
					"/binding-failure/list?value=one&value=bad").build()).getMarshaledResponse().getStatusCode());
		});
		for (LogEvent event : events) {
			Assertions.assertFalse(event.getMessage().contains("Expected a spelled-out number."));
			event.getThrowable().ifPresent(failure ->
					Assertions.assertFalse(failure.toString().contains("Expected a spelled-out number.")));
		}
	}

	@Test
	void converterBadRequestExceptionsKeepHttp400AndReachTheThrowableHandlerUnchanged() {
		ZipCodeRejected rejection = new ZipCodeRejected("Expected a five-digit ZIP code.");
		var converter = new FromStringValueConverter<Integer>() {
			@Override
			public ValueConversionResult<Integer> performConversion(String from) {
				if (from == null)
					return ValueConversionResult.empty();
				throw rejection;
			}
		};
		// One request per converter call site: scalar and list values, path, request body and multipart field.
		List<Request> requests = List.of(
				Request.withRawUrl(HttpMethod.GET, "/binding-failure/scalar?value=12").build(),
				Request.withRawUrl(HttpMethod.GET, "/binding-failure/list?value=12").build(),
				Request.withPath(HttpMethod.GET, "/binding-failure/path/12").build(),
				Request.withPath(HttpMethod.POST, "/binding-failure/body")
						.body("12".getBytes(StandardCharsets.UTF_8)).build(),
				Request.withPath(HttpMethod.POST, "/binding-failure/multipart")
						.headers(Map.of("Content-Type", List.of("multipart/form-data; boundary=example")))
						.body("--example\r\nContent-Disposition: form-data; name=\"value\"\r\n\r\n12\r\n--example--\r\n"
								.getBytes(StandardCharsets.UTF_8)).build());
		List<Throwable> handled = new CopyOnWriteArrayList<>();
		ResponseMarshaler recordingMarshaler = ResponseMarshaler.builder()
				.throwableHandler((request, throwable, resourceMethod) -> {
					handled.add(throwable);
					return MarshaledResponse.fromStatusCode(throwable instanceof BadRequestException ? 400 : 500);
				}).build();

		for (ResponseMarshaler responseMarshaler : List.of(ResponseMarshaler.defaultInstance(), recordingMarshaler)) {
			var config = SimulatorConfig.builder().httpServer()
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(FailureResource.class)))
					.valueConverterRegistry(ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter)))
					.responseMarshaler(responseMarshaler)
					.lifecycleObserver(new LifecycleObserver() {
						@Override public void didReceiveLogEvent(@NonNull LogEvent event) {}
					}).build();
			SokletSimulator.run(config, simulator -> {
				for (Request request : requests)
					Assertions.assertEquals(400, simulator.performHttpRequest(request).getMarshaledResponse().getStatusCode(),
							() -> request.getHttpMethod() + " " + request.getPath());
			});
		}

		Assertions.assertEquals(requests.size(), handled.size(), handled::toString);
		for (Throwable throwable : handled)
			Assertions.assertSame(rejection, throwable);
	}

	private static void assertGenericServerError(@NonNull HttpRequestResult result,
			@NonNull String secret) {
		String body = new String(result.getMarshaledResponse().bodyBytesOrEmpty(),
				StandardCharsets.UTF_8);
		Assertions.assertEquals("HTTP 500: Internal Server Error", body);
		Assertions.assertFalse(body.contains(secret));
	}

	public static final class FailureResource {
		@GET("/binding-failure/list")
		public String list(@QueryParameter(name = "value") List<Integer> values) { return values.toString(); }

		@GET("/binding-failure/scalar")
		public void scalar(@QueryParameter(name = "value") Integer value) {
		}

		@GET("/binding-failure/path/{value}")
		public void path(@PathParameter Integer value) {
		}

		@POST("/binding-failure/multipart")
		public void multipart(@Multipart(name = "value") Integer value) {
		}

		@POST("/binding-failure/body")
		public void body(@RequestBody Integer value) {
		}
	}

	private static final class ZipCodeRejected extends BadRequestException {
		private static final long serialVersionUID = 1L;

		private ZipCodeRejected(@NonNull String message) {
			super(message);
		}
	}

	private static final class FailingPathConverter
			implements ValueConverter<String, Integer> {
		@NonNull
		private final RuntimeException failure;

		private FailingPathConverter(@NonNull RuntimeException failure) {
			this.failure = failure;
		}

		@Override
		@NonNull
		public ValueConversionResult<@NonNull Integer> convert(@Nullable String from) {
			throw this.failure;
		}

		@Override
		@NonNull
		public Type getFromType() {
			return String.class;
		}

		@Override
		@NonNull
		public Type getToType() {
			return Integer.class;
		}
	}
}
