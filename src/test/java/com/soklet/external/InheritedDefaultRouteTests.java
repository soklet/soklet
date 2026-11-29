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
package com.soklet.external;

import com.soklet.HttpMethod;
import com.soklet.MarshaledResponse;
import com.soklet.Request;
import com.soklet.ResourceMethodResolver;
import com.soklet.ResponseMarshaler;
import com.soklet.SimulatorConfig;
import com.soklet.SokletSimulator;
import com.soklet.annotation.GET;
import com.soklet.annotation.PathParameter;
import com.soklet.annotation.QueryParameter;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class InheritedDefaultRouteTests {
	private static final InvocationTargetException HANDLER_FAILURE =
			new InvocationTargetException(new IllegalStateException("handler cause"));

	interface HiddenRoutes {
		@GET("/inherited/{value}")
		default String route(@PathParameter(name = "value") String value) throws InvocationTargetException {
			if (value.equals("error"))
				throw HANDLER_FAILURE;
			return getClass().getSimpleName() + ":" + value;
		}
	}

	public static class PublicResource implements HiddenRoutes {}

	static class HiddenBase {
		@GET("/numbers")
		public String numbers(@QueryParameter(name = "id") List<Integer> ids) {
			return Integer.toString(ids.stream().mapToInt(Integer::intValue).sum());
		}

		@GET("/number")
		public String number(@QueryParameter(name = "id") Optional<Integer> id) {
			return Integer.toString(id.orElse(0) + 1);
		}
	}

	public static class NumberResource extends HiddenBase {}

	static class OriginalItemRoutes {
		@GET("/item") public String item(@QueryParameter(name = "id") Integer id) { return "original"; }
	}

	static class RevisedItemRoutes extends OriginalItemRoutes {
		@Override public String item(Integer id) { return "no longer routed"; }
		@GET("/item") public String item(@QueryParameter(name = "id") Number id) { return "item-" + id; }
	}

	public static class ItemResource extends RevisedItemRoutes {}

	@Test
	void shadowedOverloadDoesNotHideAnInheritedRoute() throws Exception {
		var bridge = ItemResource.class.getDeclaredMethod("item", Number.class);
		assertTrue(bridge.isBridge());
		var resolver = ResourceMethodResolver.fromClasses(Set.of(ItemResource.class));
		var route = resolver.getResourceMethods().iterator().next();
		assertEquals(bridge, route.getMethod());
		assertEquals(RevisedItemRoutes.class.getDeclaredMethod("item", Number.class), route.getBindingMethod());
		SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver).build(), simulator ->
				assertEquals("item-42", simulator.performHttpRequest(Request.fromRawUrl(HttpMethod.GET, "/item?id=42"))
						.getResponse().orElseThrow().getBody().orElseThrow()));
	}

	static class GenericItems<T> {
		@GET("/typed") public String item(@QueryParameter(name = "id") T id) { return "base"; }
	}

	public static class TypedItems extends GenericItems<String> {
		@Override @GET("/typed") public String item(@QueryParameter(name = "id") String id) { return id; }
	}

	public static class BoundedItems<T> {
		@GET("/bounded") public <U extends T> String item(@QueryParameter(name = "id") U id) { return "base"; }
	}

	public static class BoundedStrings extends BoundedItems<String> {
		@Override @GET("/bounded") public String item(@QueryParameter(name = "id") String id) { return id; }
	}

	@Test
	void specializedMethodBoundRegistersAndInvokesOnlyTheOverride() throws Exception {
		assertTrue(BoundedStrings.class.getDeclaredMethod("item", Object.class).isBridge());
		var resolver = ResourceMethodResolver.fromClasses(Set.of(BoundedStrings.class));
		assertEquals(Set.of(BoundedStrings.class.getDeclaredMethod("item", String.class)), resolver.getResourceMethods()
				.stream().map(route -> route.getMethod()).collect(java.util.stream.Collectors.toSet()));
		SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver).build(), simulator ->
				assertEquals("hello", simulator.performHttpRequest(Request.fromRawUrl(HttpMethod.GET, "/bounded?id=hello"))
						.getResponse().orElseThrow().getBody().orElseThrow()));
	}

	@Test
	void specializedOverrideOfAConcreteSuperclassMethodKeepsOnlyTheRealHandler() throws Exception {
		var resolver = ResourceMethodResolver.fromClasses(Set.of(TypedItems.class));
		assertEquals(Set.of(TypedItems.class.getDeclaredMethod("item", String.class)), resolver.getResourceMethods()
				.stream().map(route -> route.getMethod()).collect(java.util.stream.Collectors.toSet()));
	}

	@Test
	void bindsGenericParametersFromTheVisibilityBridgeDeclaration() throws Exception {
		var bridge = NumberResource.class.getDeclaredMethod("numbers", List.class);
		assertTrue(bridge.isBridge());
		var resolver = ResourceMethodResolver.fromClasses(Set.of(NumberResource.class));
		var route = resolver.getResourceMethods().stream().filter(r -> r.getMethod().equals(bridge)).findFirst().orElseThrow();
		assertEquals(HiddenBase.class.getDeclaredMethod("numbers", List.class), route.getBindingMethod());
		var explicit = ResourceMethodResolver.fromMethods(Set.of(bridge, NumberResource.class.getDeclaredMethod("number", Optional.class)));
		for (var configured : List.of(resolver, explicit))
			SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(configured).build(), simulator -> {
				var multiple = simulator.performHttpRequest(Request.fromRawUrl(HttpMethod.GET, "/numbers?id=10&id=5"));
				assertEquals("15", multiple.getResponse().orElseThrow().getBody().orElseThrow());
				var optional = simulator.performHttpRequest(Request.fromRawUrl(HttpMethod.GET, "/number?id=15"));
				assertEquals("16", optional.getResponse().orElseThrow().getBody().orElseThrow());
			});
	}

	@Test
	void dispatchesThroughThePublicReceiverAndPreservesTheHandlerException() {
		var resolver = ResourceMethodResolver.fromClasses(Set.of(PublicResource.class));
		var route = resolver.getResourceMethods().iterator().next();
		assertEquals(HiddenRoutes.class, route.getMethod().getDeclaringClass());
		assertEquals(PublicResource.class, route.getResourceClass());

		AtomicReference<Throwable> observed = new AtomicReference<>();
		var marshaler = ResponseMarshaler.builder().throwableHandler((request, failure, method) -> {
			observed.set(failure);
			return MarshaledResponse.fromStatusCode(422);
		}).build();
		var config = SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver)
				.responseMarshaler(marshaler).build();
		SokletSimulator.run(config, simulator -> {
			var success = simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/inherited/ok"));
			assertEquals(200, success.getMarshaledResponse().getStatusCode());
			assertEquals("PublicResource:ok", success.getResponse().orElseThrow().getBody().orElseThrow());

			var failure = simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, "/inherited/error"));
			assertEquals(422, failure.getMarshaledResponse().getStatusCode());
			assertSame(HANDLER_FAILURE, observed.get());
		});
	}
}
