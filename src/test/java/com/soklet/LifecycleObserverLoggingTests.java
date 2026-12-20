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

import com.soklet.converter.FromStringValueConverter;
import com.soklet.converter.ValueConversionResult;
import com.soklet.converter.ValueConverterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.RejectedExecutionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies logging ownership independently of other observation callbacks. */
@ResourceLock("java.lang.System.err")
class LifecycleObserverLoggingTests {

	@Test
	void logEventHandlerReceivesTheOriginalEventInlineWithoutImplicitStderr() {
		List<LogEvent> events = new ArrayList<>();
		List<Thread> threads = new ArrayList<>();
		LifecycleObserver observer = LifecycleObserver.fromLogEventHandler(event -> {
			events.add(event);
			threads.add(Thread.currentThread());
		});
		SokletConfig config = configuration().lifecycleObserver(observer).build();
		LogEvent event = event(new IllegalArgumentException("diagnostic"));
		String output = captureStandardError(() -> {
			config.getAggregateLifecycleObserver().willStartSoklet();
			config.getAggregateLifecycleObserver().didStartRequestHandling(
					ServerType.HTTP, Request.fromPath(HttpMethod.GET, "/"), null);
			config.getAggregateLifecycleObserver().didReceiveLogEvent(event);
			Assertions.assertEquals(1, events.size());
			Assertions.assertSame(event, events.getFirst());
			Assertions.assertSame(Thread.currentThread(), threads.getFirst());
		});
		Assertions.assertEquals("", output);
		Assertions.assertEquals(List.of(observer), config.getLifecycleObservers());
	}

	@Test
	void logEventHandlerRejectsNullAndPropagatesTheOriginalFailureOnDirectInvocation() {
		Assertions.assertThrows(NullPointerException.class, () -> LifecycleObserver.fromLogEventHandler(null));
		RuntimeException failure = new IllegalArgumentException("log failure");
		LifecycleObserver observer = LifecycleObserver.fromLogEventHandler(event -> { throw failure; });
		Assertions.assertThrows(NullPointerException.class, () -> observer.didReceiveLogEvent(null));
		Assertions.assertSame(failure, Assertions.assertThrows(IllegalArgumentException.class,
				() -> observer.didReceiveLogEvent(event(null))));
	}

	@Test
	void logOnlyObserversPreserveOrderDuplicatesAndFailures() {
		List<String> calls = new ArrayList<>();
		RuntimeException first = new IllegalStateException("first");
		RuntimeException second = new IllegalArgumentException("second");
		LifecycleObserver logger = LifecycleObserver.fromLogEventHandler(event -> calls.add("log"));
		var observers = List.of(logger,
				LifecycleObserver.fromLogEventHandler(event -> { calls.add("first"); throw first; }),
				LifecycleObserver.fromLogEventHandler(event -> { calls.add("second"); throw second; }), logger);
		SokletConfig config = configuration().lifecycleObservers(observers).build();
		Assertions.assertEquals(observers, config.getLifecycleObservers());
		RuntimeException thrown = Assertions.assertThrows(IllegalStateException.class,
				() -> config.getAggregateLifecycleObserver().didReceiveLogEvent(event(null)));
		Assertions.assertSame(first, thrown.getCause());
		Assertions.assertArrayEquals(new Throwable[]{second}, thrown.getSuppressed());
		Assertions.assertEquals(List.of("log", "first", "second", "log"), calls);
	}

	@Test
	void logEventHandlerCanRetainTheExplicitStderrLogger() {
		List<LogEvent> events = new ArrayList<>();
		SokletConfig config = configuration().lifecycleObservers(List.of(
				LifecycleObserver.defaultInstance(), LifecycleObserver.fromLogEventHandler(events::add))).build();
		LogEvent event = event(null);
		String output = captureStandardError(() -> config.getAggregateLifecycleObserver().didReceiveLogEvent(event));
		Assertions.assertEquals(List.of(event), events);
		Assertions.assertEquals("LifecycleObserver::didReceiveLogEvent "
				+ "[SERVER_INTERNAL_ERROR]: diagnostic event" + System.lineSeparator(), output);
	}

	@Test
	void mixedObserversKeepNonLoggingCallbacksAndDeliverLogsInOrder() {
		List<String> calls = new ArrayList<>();
		LifecycleObserver peer = new LifecycleObserver() {
			@Override public void willStartSoklet() { calls.add("starting"); }
			@Override public void didStartRequestHandling(ServerType type, Request request, ResourceMethod method) {
				calls.add("request");
			}
			@Override public void didReceiveLogEvent(LogEvent event) { calls.add("peer"); }
		};
		LifecycleObserver observer = configuration().lifecycleObservers(List.of(
				LifecycleObserver.fromLogEventHandler(event -> calls.add("logger")), peer))
				.build().getAggregateLifecycleObserver();
		observer.willStartSoklet();
		observer.didStartRequestHandling(ServerType.HTTP, Request.fromPath(HttpMethod.GET, "/"), null);
		observer.didReceiveLogEvent(event(null));
		Assertions.assertEquals(List.of("starting", "request", "logger", "peer"), calls);
	}

	@Test
	void failingHandlerDoesNotRetryOrChangeAnHttpResponse() {
		AtomicInteger calls = new AtomicInteger();
		LifecycleObserver peer = new LifecycleObserver() {
			@Override public void didStartRequestHandling(ServerType type, Request request, ResourceMethod method) {
				throw new IllegalArgumentException("trigger log event");
			}
		};
		LifecycleObserver logger = LifecycleObserver.fromLogEventHandler(event -> {
			if (event.getLogEventType() == LogEventType.LIFECYCLE_OBSERVER_DID_START_REQUEST_HANDLING_FAILED) {
				calls.incrementAndGet();
				throw new IllegalStateException("log sink failure");
			}
		});
		var config = SimulatorConfig.builder().httpServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(
						SokletApplicationObservationTests.ObservationResource.class)))
				.lifecycleObservers(List.of(peer, logger)).build();
		String output = captureStandardError(() -> SokletSimulator.run(config, simulator ->
				Assertions.assertEquals(200, simulator.performHttpRequest(
						Request.fromPath(HttpMethod.GET, "/observation")).getMarshaledResponse().getStatusCode())));
		Assertions.assertEquals(1, calls.get());
		Assertions.assertEquals("soklet-lifecycle-observer-log-failure: java.lang.IllegalStateException\n", output);
	}

	@Test
	void defaultLoggerOmitsSubmittedValuesFromUnexpectedParserErrors() {
		String secret = "private-number-input-34ac";
		var converter = new FromStringValueConverter<Integer>() {
			@Override public ValueConversionResult<Integer> performConversion(String value) {
				return ValueConversionResult.converted(Integer.parseInt(value));
			}
		};
		List<LogEvent> events = new ArrayList<>();
		var config = SimulatorConfig.builder().httpServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(
						RequestParameterFailureDiagnosticsTests.FailureResource.class)))
				.valueConverterRegistry(ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter)))
				.lifecycleObservers(List.of(LifecycleObserver.defaultInstance(), new LifecycleObserver() {
					@Override public void didReceiveLogEvent(LogEvent event) {
						if (event.getLogEventType() == LogEventType.REQUEST_PROCESSING_FAILED) events.add(event);
					}
				})).build();
		List<Request> requests = List.of(Request.withPath(HttpMethod.GET, "/binding-failure/path/" + secret).build(),
				Request.withRawUrl(HttpMethod.GET, "/binding-failure/list?value=2&value=" + secret).build(),
				Request.withPath(HttpMethod.POST, "/binding-failure/body").body(secret.getBytes(StandardCharsets.UTF_8)).build(),
				Request.withPath(HttpMethod.POST, "/binding-failure/multipart")
						.headers(Map.of("Content-Type", List.of("multipart/form-data; boundary=example")))
						.body(("--example\r\nContent-Disposition: form-data; name=\"value\"\r\n\r\n" + secret
								+ "\r\n--example--\r\n").getBytes(StandardCharsets.UTF_8)).build());
		String output = captureStandardError(() -> SokletSimulator.run(config, simulator -> {
			for (Request request : requests)
				Assertions.assertEquals(500, simulator.performHttpRequest(request).getMarshaledResponse().getStatusCode());
		}));
		Assertions.assertFalse(output.contains(secret), output);
		Assertions.assertEquals(requests.size(), output.lines().filter(line -> line.contains(NumberFormatException.class.getName())).count(), output);
		Assertions.assertEquals(requests.size(), events.size());
		for (LogEvent event : events) {
			Throwable cause = event.getThrowable().orElseThrow().getCause();
			Assertions.assertInstanceOf(NumberFormatException.class, cause);
			Assertions.assertTrue(cause.getMessage().contains(secret));
		}
	}

	@Test
	void routineFrameworkConditionsDoNotRenderStackTraces() {
		for (LogEvent event : List.of(
				LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Request handler executor rejected task")
						.throwable(new RejectedExecutionException("full")).build(),
				LogEvent.with(LogEventType.SSE_SERVER_INTERNAL_ERROR, "Request handler executor rejected task")
						.throwable(new RejectedExecutionException("full")).build(),
				LogEvent.with(LogEventType.SSE_SERVER_CONNECTION_REJECTED, "Pending SSE handshake capacity exhausted")
						.throwable(new RejectedExecutionException("full")).build(),
				LogEvent.with(LogEventType.REQUEST_PROCESSING_FAILED, "request interrupted")
						.throwable(new InterruptedException("deadline")).build(),
				LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE, "HTTP transport failure: read_error")
						.throwable(new SocketException("Connection reset")).build())) {
			String output = captureStandardError(() -> LifecycleObserver.defaultInstance().didReceiveLogEvent(event));
			Assertions.assertEquals(1, output.lines().count(), output);
			Assertions.assertTrue(output.contains(event.getThrowable().orElseThrow().getClass().getName()), output);
			Assertions.assertFalse(output.contains("routineFrameworkConditionsDoNotRenderStackTraces"), output);
		}
	}

	@Test
	void compactDiagnosticsRetainFailureReasonAndBoundMessagesToOneLine() {
		for (Throwable failure : List.of(new RejectedExecutionException("executor is shut down"),
				new SocketTimeoutException("Read timed out"))) {
			LogEvent event = failure instanceof SocketTimeoutException
					? LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE, "HTTP transport failure: request_timeout").throwable(failure).build()
					: LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Request handler executor rejected task").throwable(failure).build();
			String output = captureStandardError(() -> LifecycleObserver.defaultInstance().didReceiveLogEvent(event));
			Assertions.assertEquals(1, output.lines().count());
			Assertions.assertTrue(output.contains(failure.getMessage()), output);
		}
		LogEvent hostile = LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "Request handler executor rejected task")
				.throwable(new RejectedExecutionException("shutdown\r\n" + "x".repeat(2000))).build();
		String output = captureStandardError(() -> LifecycleObserver.defaultInstance().didReceiveLogEvent(hostile));
		Assertions.assertEquals(1, output.lines().count());
		Assertions.assertTrue(output.length() < 800);
	}

	@Test
	void unexpectedFailuresKeepTheirOriginalStacks() {
		for (LogEvent event : List.of(
				LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "unexpected executor failure")
						.throwable(new RejectedExecutionException("diagnostic")).build(),
				LogEvent.with(LogEventType.REQUEST_PROCESSING_FAILED, "unexpected application failure")
						.throwable(new IllegalStateException("diagnostic")).build(),
				LogEvent.with(LogEventType.REQUEST_PROCESSING_FAILED, "application executor rejected")
						.throwable(new RejectedExecutionException("application diagnostic")).build(),
				LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE, "unexpected transport failure")
						.throwable(new IllegalStateException("diagnostic")).build(),
				LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE, "HTTP transport failure: accept_loop_error")
						.throwable(new SocketException("unexpected listening socket failure")).build())) {
			String output = captureStandardError(() -> LifecycleObserver.defaultInstance().didReceiveLogEvent(event));
			Assertions.assertTrue(output.contains("unexpectedFailuresKeepTheirOriginalStacks"), output);
		}
	}

	@Test
	void routineFailuresWithNestedDiagnosticsStillRenderStacks() {
		SocketException failure = new SocketException("Connection reset");
		failure.addSuppressed(new IllegalStateException("diagnostic"));
		LogEvent event = LogEvent.with(LogEventType.SERVER_TRANSPORT_FAILURE, "HTTP transport failure: read_error")
				.throwable(failure).build();
		String output = captureStandardError(() -> LifecycleObserver.defaultInstance().didReceiveLogEvent(event));
		Assertions.assertTrue(output.contains("Suppressed: java.lang.IllegalStateException: diagnostic"), output);
	}


	@Test
	void interfaceDefaultIsSilentAndDoesNotInspectTheThrowable() {
		AtomicInteger stackReads = new AtomicInteger();
		Throwable failure = new IllegalStateException("application-secret") {
			@Override
			public void printStackTrace(PrintWriter writer) {
				stackReads.incrementAndGet();
				writer.print("application-secret-stack");
			}
		};
		LogEvent event = event(failure);
		String output = captureStandardError(() ->
				new LifecycleObserver() {}.didReceiveLogEvent(event));

		Assertions.assertEquals("", output);
		Assertions.assertEquals(0, stackReads.get());
	}

	@Test
	void customLoggerReceivesTheExactEventWithoutPeerStderrCopies() {
		List<LogEvent> received = new ArrayList<>();
		LogEvent event = event(new IllegalStateException("application-secret"));
		LifecycleObserver logger = new LifecycleObserver() {
			@Override
			public void didReceiveLogEvent(LogEvent logEvent) {
				received.add(logEvent);
			}
		};
		SokletConfig config = configuration().lifecycleObservers(List.of(
				new LifecycleObserver() {}, logger, new LifecycleObserver() {})).build();

		String output = captureStandardError(() ->
				config.getAggregateLifecycleObserver().didReceiveLogEvent(event));

		Assertions.assertEquals("", output);
		Assertions.assertEquals(1, received.size());
		Assertions.assertSame(event, received.get(0));
		Assertions.assertSame(event.getThrowable().orElseThrow(),
				received.get(0).getThrowable().orElseThrow());
	}

	@Test
	void unconfiguredApplicationStillPrintsOneEventAndItsOriginalStackTrace() {
		Throwable failure = new IllegalStateException("diagnostic failure");
		LogEvent event = event(failure);
		SokletConfig config = configuration().build();
		String output = captureStandardError(() ->
				config.getAggregateLifecycleObserver().didReceiveLogEvent(event));

		Assertions.assertEquals(List.of(LifecycleObserver.defaultInstance()),
				config.getLifecycleObservers());
		Assertions.assertEquals(1, output.lines().filter(line -> line.startsWith(
				"LifecycleObserver::didReceiveLogEvent [SERVER_INTERNAL_ERROR]: diagnostic event")).count());
		Assertions.assertTrue(output.contains("java.lang.IllegalStateException: diagnostic failure"), output);
		Assertions.assertTrue(output.contains("unconfiguredApplicationStillPrintsOneEventAndItsOriginalStackTrace"), output);
	}

	@Test
	void defaultFactoryKeepsTheExistingRecordWithoutAThrowable() {
		String output = captureStandardError(() -> LifecycleObserver.defaultInstance()
				.didReceiveLogEvent(event(null)));

		Assertions.assertEquals("LifecycleObserver::didReceiveLogEvent "
				+ "[SERVER_INTERNAL_ERROR]: diagnostic event" + System.lineSeparator(), output);
	}

	@Test
	void explicitlySelectedDefaultObserverPrintsOnceAlongsideSilentPeers() {
		SokletConfig config = configuration().lifecycleObservers(List.of(
				new LifecycleObserver() {}, LifecycleObserver.defaultInstance(),
				new LifecycleObserver() {})).build();
		String output = captureStandardError(() ->
				config.getAggregateLifecycleObserver().didReceiveLogEvent(event(null)));

		Assertions.assertEquals("LifecycleObserver::didReceiveLogEvent "
				+ "[SERVER_INTERNAL_ERROR]: diagnostic event" + System.lineSeparator(), output);
	}

	@Test
	void replacedAndClearedObserverConfigurationsHaveNoImplicitLogger() {
		List<SokletConfig> configurations = List.of(
				configuration().lifecycleObserver(new LifecycleObserver() {}).build(),
				configuration().lifecycleObserver(null).build(),
				configuration().lifecycleObservers(null).build(),
				configuration().lifecycleObservers(List.of()).build());

		String output = captureStandardError(() -> configurations.forEach(config ->
				config.getAggregateLifecycleObserver().didReceiveLogEvent(event(null))));

		Assertions.assertEquals("", output);
	}

	@Test
	void failingLogObserversPreserveFanOutOrderAndExactFailureIdentity() {
		RuntimeException firstFailure = new IllegalStateException("first");
		RuntimeException secondFailure = new IllegalArgumentException("second");
		List<String> calls = new ArrayList<>();
		LifecycleObserver first = new LifecycleObserver() {
			@Override
			public void didReceiveLogEvent(LogEvent logEvent) {
				calls.add("first");
				throw firstFailure;
			}
		};
		LifecycleObserver second = new LifecycleObserver() {
			@Override
			public void didReceiveLogEvent(LogEvent logEvent) {
				calls.add("second");
				throw secondFailure;
			}
		};
		LifecycleObserver last = new LifecycleObserver() {
			@Override
			public void didReceiveLogEvent(LogEvent logEvent) {
				calls.add("last");
			}
		};
		SokletConfig config = configuration().lifecycleObservers(List.of(
				first, new LifecycleObserver() {}, second, last)).build();
		String output = captureStandardError(() -> {
			RuntimeException actual = Assertions.assertThrows(RuntimeException.class,
					() -> config.getAggregateLifecycleObserver().didReceiveLogEvent(event(null)));
			Assertions.assertSame(firstFailure, actual.getCause());
			Assertions.assertEquals(0, firstFailure.getSuppressed().length);
			Assertions.assertArrayEquals(new Throwable[]{secondFailure}, actual.getSuppressed());
		});

		Assertions.assertEquals(List.of("first", "second", "last"), calls);
		Assertions.assertEquals("", output);
	}

	private static SokletConfig.Builder configuration() {
		return SokletConfig.withHttpServer(HttpServer.fromPort(0));
	}

	private static LogEvent event(Throwable failure) {
		return LogEvent.with(LogEventType.SERVER_INTERNAL_ERROR, "diagnostic event")
				.throwable(failure).build();
	}

	private static String captureStandardError(Runnable action) {
		PrintStream originalError = System.err;
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (PrintStream capturedError = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
			System.setErr(capturedError);
			try {
				action.run();
				Assertions.assertTrue(LifecycleLogDispatcher.defaultInstance()
						.awaitIdle(Duration.ofSeconds(5)), "Default log delivery did not drain");
			} catch (InterruptedException failure) {
				Thread.currentThread().interrupt();
				throw new AssertionError("Interrupted waiting for default log delivery", failure);
			} finally {
				System.setErr(originalError);
			}
		}
		return bytes.toString(StandardCharsets.UTF_8);
	}
}
