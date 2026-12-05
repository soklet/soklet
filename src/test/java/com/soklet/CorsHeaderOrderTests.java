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

import com.soklet.annotation.DELETE;
import com.soklet.annotation.GET;
import com.soklet.annotation.PATCH;
import com.soklet.annotation.POST;
import com.soklet.annotation.PUT;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CORS responses list {@code Access-Control-Allow-Methods}, {@code Access-Control-Allow-Headers} and
 * {@code Access-Control-Expose-Headers} in the same order in every JVM: methods in {@link HttpMethod} declaration order,
 * header names in the order of the set they came from. {@code Set.copyOf} used to randomize all three per JVM.
 * <p>
 * Header-name tests check an order and its reverse: a set that ignores the supplied order iterates the same names the
 * same way both times, so one of the two checks fails in every JVM.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class CorsHeaderOrderTests {
	private static final String ORIGIN = "https://good.example";

	@Test
	public void allowMethodsIterateInDeclarationOrder() {
		CorsPreflightResponse response = CorsPreflightResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlAllowMethods(Set.of(HttpMethod.DELETE, HttpMethod.PATCH, HttpMethod.POST, HttpMethod.GET))
				.build();

		Assertions.assertEquals(List.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PATCH, HttpMethod.DELETE),
				List.copyOf(response.getAccessControlAllowMethods()));

		CorsPreflightResponse copied = response.copy()
				.accessControlAllowMethods(methods -> {
					methods.clear();
					methods.add(HttpMethod.HEAD);
					methods.add(HttpMethod.PUT);
					methods.add(HttpMethod.GET);
				})
				.finish();

		Assertions.assertEquals(List.of(HttpMethod.GET, HttpMethod.PUT, HttpMethod.HEAD),
				List.copyOf(copied.getAccessControlAllowMethods()));
		Assertions.assertThrows(UnsupportedOperationException.class, () -> copied.getAccessControlAllowMethods().add(HttpMethod.POST));
	}

	@Test
	public void allowHeadersKeepTheSuppliedOrder() {
		CorsPreflightResponse response = CorsPreflightResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlAllowHeaders(orderedSet("x-a", "x-b", "x-c"))
				.build();

		Assertions.assertEquals(List.of("x-a", "x-b", "x-c"), List.copyOf(response.getAccessControlAllowHeaders()));

		CorsPreflightResponse reversed = CorsPreflightResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlAllowHeaders(orderedSet("x-c", "x-b", "x-a"))
				.build();

		Assertions.assertEquals(List.of("x-c", "x-b", "x-a"), List.copyOf(reversed.getAccessControlAllowHeaders()));
		Assertions.assertEquals(response.getAccessControlAllowHeaders(), reversed.getAccessControlAllowHeaders(), "Order doesn't affect equality");

		CorsPreflightResponse copied = response.copy()
				.accessControlAllowHeaders(headers -> headers.add("x-d"))
				.finish();

		Assertions.assertEquals(List.of("x-a", "x-b", "x-c", "x-d"), List.copyOf(copied.getAccessControlAllowHeaders()));
		Assertions.assertThrows(UnsupportedOperationException.class, () -> copied.getAccessControlAllowHeaders().add("x-e"));
		Assertions.assertThrows(NullPointerException.class, () -> CorsPreflightResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlAllowHeaders(orderedSet("x-a", null))
				.build());
	}

	@Test
	public void defaultMarshalerWritesPreflightHeadersInFixedOrder() {
		SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(OrderResource.class)))
				.corsAuthorizer(CorsAuthorizer.fromWhitelistedOrigins(Set.of(ORIGIN)))
				.build(), simulator -> {
			Map<String, List<String>> headers = preflight(simulator, "x-a, x-b, x-c");
			Assertions.assertEquals(List.of("GET", "POST", "PUT", "PATCH", "DELETE"), headers.get("Access-Control-Allow-Methods"));
			Assertions.assertEquals(List.of("x-a", "x-b", "x-c"), headers.get("Access-Control-Allow-Headers"));

			// Requested header names are reflected in the order the client sent them
			Map<String, List<String>> reordered = preflight(simulator, "x-c, x-a, x-b");
			Assertions.assertEquals(List.of("GET", "POST", "PUT", "PATCH", "DELETE"), reordered.get("Access-Control-Allow-Methods"));
			Assertions.assertEquals(List.of("x-c", "x-a", "x-b"), reordered.get("Access-Control-Allow-Headers"));
		});
	}

	@Test
	public void authorizerSeesAvailableMethodsInDeclarationOrder() {
		AtomicReference<List<HttpMethod>> availableHttpMethods = new AtomicReference<>();
		AtomicReference<Map<HttpMethod, ResourceMethod>> availableMap = new AtomicReference<>();

		CorsAuthorizer corsAuthorizer = new CorsAuthorizer() {
			@NonNull
			@Override
			public Optional<CorsResponse> authorize(@NonNull Request request, @NonNull Cors cors) {
				return Optional.empty();
			}

			@NonNull
			@Override
			public Optional<CorsPreflightResponse> authorizePreflight(@NonNull Request request,
																																 @NonNull CorsPreflight corsPreflight,
																																 @NonNull Map<HttpMethod, ResourceMethod> availableResourceMethodsByHttpMethod) {
				availableHttpMethods.set(new ArrayList<>(availableResourceMethodsByHttpMethod.keySet()));
				availableMap.set(availableResourceMethodsByHttpMethod);
				return Optional.of(CorsPreflightResponse.withAccessControlAllowOrigin(corsPreflight.getOrigin())
						.accessControlAllowMethods(availableResourceMethodsByHttpMethod.keySet())
						.build());
			}
		};

		SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(OrderResource.class)))
				.corsAuthorizer(corsAuthorizer)
				.build(), simulator -> {
			Map<String, List<String>> headers = preflight(simulator, "x-a");
			Assertions.assertEquals(List.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE),
					availableHttpMethods.get());
			// A HashMap of enum keys iterates by identity hash. That order is the same on every run of the same program and
			// matches declaration order by chance about 1.5% of the time, so the order check above alone could keep passing
			// after a regression. A map type with a defined iteration order can't.
			Map<HttpMethod, ResourceMethod> map = availableMap.get();
			Assertions.assertTrue(map instanceof SequencedMap || map instanceof EnumMap,
					"Expected a map with a defined iteration order, got " + map.getClass().getName());
			Assertions.assertEquals(List.of("GET", "POST", "PUT", "PATCH", "DELETE"), headers.get("Access-Control-Allow-Methods"));
		});
	}

	@Test
	public void exposeHeadersKeepTheSuppliedOrder() {
		CorsResponse response = CorsResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlExposeHeaders(orderedSet("x-a", "x-b", "x-c"))
				.build();

		Assertions.assertEquals(List.of("x-a", "x-b", "x-c"), List.copyOf(response.getAccessControlExposeHeaders()));

		CorsResponse reversed = CorsResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlExposeHeaders(orderedSet("x-c", "x-b", "x-a"))
				.build();

		Assertions.assertEquals(List.of("x-c", "x-b", "x-a"), List.copyOf(reversed.getAccessControlExposeHeaders()));
		Assertions.assertEquals(response, reversed, "Order doesn't affect equality");
		Assertions.assertEquals(response.hashCode(), reversed.hashCode());

		CorsResponse copied = response.copy()
				.accessControlExposeHeaders(headers -> headers.add("x-d"))
				.finish();

		Assertions.assertEquals(List.of("x-a", "x-b", "x-c", "x-d"), List.copyOf(copied.getAccessControlExposeHeaders()));
		Assertions.assertThrows(UnsupportedOperationException.class, () -> copied.getAccessControlExposeHeaders().add("x-e"));
		Assertions.assertThrows(NullPointerException.class, () -> CorsResponse.withAccessControlAllowOrigin(ORIGIN)
				.accessControlExposeHeaders(orderedSet("x-a", null))
				.build());
		Assertions.assertEquals(Set.of(), CorsResponse.withAccessControlAllowOrigin(ORIGIN).build().getAccessControlExposeHeaders());
	}

	@Test
	public void defaultMarshalerWritesExposeHeadersInSuppliedOrder() {
		Assertions.assertEquals(List.of("x-a", "x-b", "x-c"), exposeHeadersWrittenFor(orderedSet("x-a", "x-b", "x-c")));
		Assertions.assertEquals(List.of("x-c", "x-b", "x-a"), exposeHeadersWrittenFor(orderedSet("x-c", "x-b", "x-a")));
	}

	@NonNull
	private static List<String> exposeHeadersWrittenFor(@NonNull Set<String> accessControlExposeHeaders) {
		CorsAuthorizer corsAuthorizer = new CorsAuthorizer() {
			@NonNull
			@Override
			public Optional<CorsResponse> authorize(@NonNull Request request, @NonNull Cors cors) {
				return Optional.of(CorsResponse.withAccessControlAllowOrigin(cors.getOrigin())
						.accessControlExposeHeaders(accessControlExposeHeaders)
						.build());
			}

			@NonNull
			@Override
			public Optional<CorsPreflightResponse> authorizePreflight(@NonNull Request request,
																																 @NonNull CorsPreflight corsPreflight,
																																 @NonNull Map<HttpMethod, ResourceMethod> availableResourceMethodsByHttpMethod) {
				return Optional.empty();
			}
		};

		AtomicReference<List<String>> written = new AtomicReference<>();

		SokletSimulator.run(SimulatorConfig.builder().httpServer().sseServer()
				.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(OrderResource.class)))
				.corsAuthorizer(corsAuthorizer)
				.build(), simulator -> {
			HttpRequestResult result = simulator.performHttpRequest(Request.withPath(HttpMethod.GET, "/api/order")
					.headers(Map.of("Origin", List.of(ORIGIN)))
					.build());

			Assertions.assertEquals(200, result.getMarshaledResponse().getStatusCode());
			written.set(result.getMarshaledResponse().getHeaders().get("Access-Control-Expose-Headers"));
		});

		return written.get();
	}

	@NonNull
	private static Map<String, List<String>> preflight(@NonNull Simulator simulator,
																										 @NonNull String accessControlRequestHeaders) {
		HttpRequestResult result = simulator.performHttpRequest(Request.withPath(HttpMethod.OPTIONS, "/api/order")
				.headers(Map.of(
						"Origin", List.of(ORIGIN),
						"Access-Control-Request-Method", List.of("PUT"),
						"Access-Control-Request-Headers", List.of(accessControlRequestHeaders)))
				.build());

		Assertions.assertEquals(204, result.getMarshaledResponse().getStatusCode());
		return result.getMarshaledResponse().getHeaders();
	}

	@NonNull
	private static Set<String> orderedSet(String... values) {
		Set<String> set = new LinkedHashSet<>();

		for (String value : values)
			set.add(value);

		return set;
	}

	@ThreadSafe
	public static class OrderResource {
		// Declared out of HttpMethod order on purpose
		@DELETE("/api/order")
		public String delete() {
			return "delete";
		}

		@PATCH("/api/order")
		public String patch() {
			return "patch";
		}

		@PUT("/api/order")
		public String put() {
			return "put";
		}

		@POST("/api/order")
		public String post() {
			return "post";
		}

		@GET("/api/order")
		public String get() {
			return "get";
		}
	}
}
