/*
 * Copyright 2022-2026 Revetware LLC.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package com.soklet;

import com.soklet.annotation.FormParameter;
import com.soklet.annotation.GET;
import com.soklet.annotation.POST;
import com.soklet.annotation.PathParameter;
import com.soklet.annotation.QueryParameter;
import com.soklet.annotation.RequestCookie;
import com.soklet.annotation.RequestHeader;
import com.soklet.converter.TypeReference;
import com.soklet.converter.ValueConversionResult;
import com.soklet.converter.ValueConverter;
import com.soklet.converter.ValueConverterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class ExplicitReflexiveValueConverterTests {
	@Test
	void explicitStringConverterWinsWithoutChangingItsInput() throws Exception {
		ValueConverter<String, String> converter = converter(String.class, String.class,
				value -> ValueConversionResult.converted(value == null ? "custom:null" : "custom<" + value + ">"));
		for (ValueConverterRegistry registry : List.of(
				ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter)),
				ValueConverterRegistry.fromBlankSlateSupplementedBy(Set.of(converter)))) {
			assertSame(converter, registry.get(String.class, String.class).orElseThrow());
			assertEquals(ValueConversionResult.converted("custom< abc >"), registry.get(String.class, String.class).orElseThrow().convert(" abc "));
			assertEquals(ValueConversionResult.converted("custom:null"), registry.get(String.class, String.class).orElseThrow().convert(null));
		}
	}

	@Test
	void explicitPrimitiveAndWrapperRegistrationsShareNormalizedLookup() throws Exception {
		for (Type registered : List.of(int.class, Integer.class)) {
			ValueConverter<Integer, Integer> converter = converter(registered, registered,
					value -> ValueConversionResult.converted(value + 7));
			for (ValueConverterRegistry registry : List.of(
					ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter)),
					ValueConverterRegistry.fromBlankSlateSupplementedBy(Set.of(converter)))) {
				for (Type from : List.of(int.class, Integer.class)) for (Type to : List.of(int.class, Integer.class)) {
					assertSame(converter, registry.get(from, to).orElseThrow());
					assertEquals(ValueConversionResult.converted(12), registry.get(from, to).orElseThrow().convert(5));
				}
			}
		}
	}

	@Test
	void exactGenericConvertersDoNotLeakAcrossErasedOrDifferentTypeKeys() throws Exception {
		TypeReference<List<String>> strings = new TypeReference<>() {};
		TypeReference<List<Integer>> integers = new TypeReference<>() {};
		ValueConverter<List<String>, List<String>> converter = converter(strings.getType(), strings.getType(),
				value -> ValueConversionResult.converted(List.of("custom")));
		ValueConverterRegistry registry = ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter));
		for (int lookup = 0; lookup < 3; lookup++) {
			assertSame(converter, registry.get(new TypeReference<List<String>>() {}, new TypeReference<List<String>>() {}).orElseThrow());
			assertEquals(ValueConversionResult.converted(List.of("custom")), registry.get(strings, strings).orElseThrow().convert(List.of("original")));
			assertNotSame(converter, registry.get(integers, integers).orElseThrow());
			assertNotSame(converter, registry.get(List.class, List.class).orElseThrow());
			assertTrue(registry.get(strings.getType(), integers.getType()).isEmpty());
		}
	}

	@Test
	void inheritedTypeReferenceSelectsOnlyTheExactGenericConverter() throws Exception {
		abstract class ListType<T> extends TypeReference<List<T>> {}
		class LongList extends ListType<Long> {}

		var string = new TypeReference<String>() {};
		var inherited = new ListType<Long>() {};
		var named = new LongList();
		var direct = new TypeReference<List<Long>>() {};
		assertEquals(direct, inherited);
		assertEquals(direct, named);
		assertEquals(direct.hashCode(), named.hashCode());
		assertTrue(ValueConverterRegistry.fromDefaults().get(string, inherited).isEmpty());

		ValueConverter<String, List<Long>> converter = converter(String.class, direct.getType(),
				value -> ValueConversionResult.converted(List.of(Long.valueOf(value))));
		var registry = ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter));
		assertEquals(ValueConversionResult.converted(List.of(42L)), registry.get(string, named).orElseThrow().convert("42"));
	}

	@Test
	@SuppressWarnings("rawtypes")
	void unresolvedAndRawTypeReferencesFailAtConstruction() {
		class ListType<T> extends TypeReference<List<? extends T>> {}
		assertThrows(IllegalStateException.class, () -> new ListType<Long>());
		assertThrows(IllegalStateException.class, () -> new TypeReference() {});
	}

	@Test
	void automaticIdentityConversionRemainsAConfiguredFallback() throws Exception {
		ValueConverterRegistry defaults = ValueConverterRegistry.fromDefaults();
		assertEquals(ValueConversionResult.converted("abc"), defaults.get(String.class, String.class).orElseThrow().convert(" abc "));
		assertEquals(ValueConversionResult.converted(4), defaults.get(int.class, Integer.class).orElseThrow().convert(4));
		List<String> original = List.of("same instance");
		assertSame(original, assertInstanceOf(ValueConversionResult.Converted.class, defaults.get(new TypeReference<List<String>>() {}, new TypeReference<List<String>>() {})
				.orElseThrow().convert(original)).getValue());
		assertTrue(ValueConverterRegistry.fromBlankSlate().get(String.class, String.class).isEmpty());
		assertTrue(ValueConverterRegistry.fromBlankSlate().get(int.class, Integer.class).isEmpty());
	}

	@Test
	void queryFormHeaderAndCookieBindingsUseTheExplicitStringConverter() {
		AtomicInteger conversions = new AtomicInteger();
		ValueConverter<String, String> converter = converter(String.class, String.class, value -> {
			conversions.incrementAndGet();
			return ValueConversionResult.converted("custom<" + value + ">");
		});
		ShutdownResult result = SokletSimulator.run(SimulatorConfig.builder().httpServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(Bindings.class)))
				.valueConverterRegistry(ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(converter)))
				.lifecyclePolicy(LifecyclePolicy.builder().startupTimeout(Duration.ofSeconds(5))
						.startupCancelationTimeout(Duration.ofSeconds(1)).gracefulShutdownTimeout(Duration.ofSeconds(2))
						.forcedShutdownTimeout(Duration.ofSeconds(1)).build()).build(), simulator -> {
			MarshaledResponse response = simulator.performHttpRequest(Request.withRawUrl(HttpMethod.POST, "/custom-bindings?value=q")
					.headers(Map.of("Content-Type", List.of("application/x-www-form-urlencoded"),
							"X-Value", List.of("h"), "Cookie", List.of("value=c")))
					.body("value=f".getBytes(StandardCharsets.UTF_8)).build()).getMarshaledResponse();
			assertEquals(200, response.getStatusCode());
			assertEquals("custom<q>|custom<f>|custom<h>|custom<c>", new String(response.bodyBytesOrEmpty(), StandardCharsets.UTF_8));
			assertEquals(4, conversions.get());
		});
		assertTrue(result.isComplete());
	}

	@Test
	void pathBindingsPreferTheDeclaredTypeAndFallBackToTheRawRegistration() {
		Type numericId = new TypeReference<Id<Long>>() {}.getType();
		ValueConverter<String, Id<Long>> exact = converter(String.class, numericId, value -> {
			try {
				return ValueConversionResult.converted(new Id<>(Long.valueOf(value)));
			} catch (NumberFormatException ignored) {
				return ValueConversionResult.invalid("Expected a numeric ID.");
			}
		});
		ValueConverter<String, Id<String>> raw = converter(String.class, Id.class,
				value -> ValueConversionResult.converted(new Id<>("raw-" + value)));
		SokletSimulator.run(SimulatorConfig.builder().httpServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(TypedPaths.class)))
				.valueConverterRegistry(ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(exact, raw)))
				.build(), simulator -> {
			assertEquals("42", simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/numeric/42"))
					.getResponse().orElseThrow().getBody().orElseThrow());
			assertEquals("raw-west", simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/named/west"))
					.getResponse().orElseThrow().getBody().orElseThrow());
			assertEquals(400, simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/numeric/west"))
					.getMarshaledResponse().getStatusCode());
		});
	}

	private record Id<T>(T value) {}

	@Test
	void inheritedHandlersBindThroughTheRegisteredReceiver() throws Exception {
		var resolver = ResourceMethodResolver.fromClasses(Set.of(InheritedRoutes.class));
		var registry = ValueConverterRegistry.fromDefaultsSupplementedBy(Set.of(
				converter(String.class, new TypeReference<Id<Long>>() {}.getType(),
						(String value) -> ValueConversionResult.converted(new Id<>(Long.valueOf(value))))));
		SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver)
				.valueConverterRegistry(registry).build(), simulator -> {
			for (var example : Map.of("/inherited/12", "Long:12", "/wrapped?id=4&id=8", "[4, 8]",
					"/wrapped", "empty", "/nested/31", "31", "/dependency", "Service").entrySet()) {
				var result = simulator.performHttpRequest(Request.fromRawUrl(HttpMethod.GET, example.getKey()));
				assertEquals(200, result.getMarshaledResponse().getStatusCode(), example.getKey());
				assertEquals(example.getValue(), result.getResponse().orElseThrow().getBody().orElseThrow());
			}
			assertEquals(400, simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/inherited/invalid"))
					.getMarshaledResponse().getStatusCode());
		});

		ResourceMethod method = resolver.resourceMethodForRequest(Request.fromPath(HttpMethod.GET, "/wrapped"), ServerType.HTTP).orElseThrow();
		var parameter = method.getBindingMethod().getParameters()[0];
		assertEquals(new TypeReference<Optional<List<Long>>>() {}.getType(), method.getBindingParameterType(parameter));
		assertThrows(IllegalArgumentException.class, () -> method.getBindingParameterType(
				TypedPaths.class.getMethod("numeric", Id.class).getParameters()[0]));
	}

	public interface WrappedRoute<T> {
		@GET("/wrapped") default String wrapped(@QueryParameter(name = "id") T values) {
			return ((Optional<?>) values).map(Object::toString).orElse("empty");
		}
	}

	public static class Service {}
	public static class BaseRoute<T, D> implements WrappedRoute<Optional<List<T>>> {
		@GET("/inherited/{id}") public String inherited(@PathParameter(name = "id") T value) {
			return value.getClass().getSimpleName() + ":" + value;
		}
		@GET("/nested/{id}") public String nested(@PathParameter(name = "id") Id<T> value) {
			return value.value().toString();
		}
		@GET("/dependency") public String dependency(D service) {
			return service.getClass().getSimpleName();
		}
	}
	public static class Intermediate<T> extends BaseRoute<T, Service> {}
	public static class InheritedRoutes extends Intermediate<Long> {}

	@Test
	void classAndParameterBasedProvidersCanSupplyAnInheritedDependency() throws Exception {
		var parameter = BaseRoute.class.getMethod("dependency", Object.class).getParameters()[0];
		InstanceProvider classOnly = new InstanceProvider() {
			@Override public <T> T provide(Class<T> type) {
				assertEquals(Service.class, type);
				return type.cast(new Service());
			}
		};
		assertInstanceOf(Service.class, classOnly.provide(parameter, Service.class));
		InstanceProvider qualifierAware = new InstanceProvider() {
			@Override public <T> T provide(Class<T> type) { throw new AssertionError(); }
			@Override @SuppressWarnings("unchecked") public <T> T provide(java.lang.reflect.Parameter actual) {
				assertEquals(parameter, actual);
				return (T) new Service();
			}
		};
		assertInstanceOf(Service.class, qualifierAware.provide(parameter, Service.class));
	}

	public static class TypedPaths {
		@GET("/numeric/{id}") public String numeric(@PathParameter(name = "id") Id<Long> id) {
			return id.value().toString();
		}
		@GET("/named/{id}") public String named(@PathParameter(name = "id") Id<String> id) {
			return id.value();
		}
	}

	private static <F, T> ValueConverter<F, T> converter(Type from, Type to,
			java.util.function.Function<F, ValueConversionResult<T>> convert) {
		return new ValueConverter<>() {
			@Override public Type getFromType() { return from; }
			@Override public Type getToType() { return to; }
			@Override public ValueConversionResult<T> convert(F value) { return convert.apply(value); }
		};
	}

	public static class Bindings {
		@POST("/custom-bindings") public String values(@QueryParameter(name="value") String query,
				@FormParameter(name="value") String form, @RequestHeader(name="X-Value") String header,
				@RequestCookie(name="value") String cookie) {
			return query + "|" + form + "|" + header + "|" + cookie;
		}
	}
}
