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
import com.soklet.annotation.PathParameter;
import com.soklet.annotation.QueryParameter;
import com.soklet.annotation.SseEventSource;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class ResourceMethodResolverAmbiguityTests {
	@Test
	void inheritedRoutesUseTheRegisteredReceiver() throws Exception {
		ResourceMethodResolver resolver = ResourceMethodResolver.fromClasses(Set.of(ChildResource.class));
		Request request = Request.fromPath(HttpMethod.GET, "/receiver");
		ResourceMethod inherited = resolver.resourceMethodForRequest(request, ServerType.HTTP).orElseThrow();
		assertEquals(ParentResource.class.getMethod("route"), inherited.getMethod());
		assertEquals(ChildResource.class, inherited.getResourceClass());
		SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver).build(),
				simulator -> assertEquals("child", simulator.performHttpRequest(request).getResponse()
						.orElseThrow().getBody().orElseThrow()));

		ResourceMethodResolver explicit = ResourceMethodResolver.fromMethods(Set.of(inherited.getMethod()));
		ResourceMethod declared = explicit.resourceMethodForRequest(request, ServerType.HTTP).orElseThrow();
		assertEquals(ParentResource.class, declared.getResourceClass());
		assertEquals(2, Set.of(inherited, declared).size());
		assertThrows(IllegalStateException.class, () ->
				ResourceMethodResolver.fromClasses(Set.of(ChildResource.class, OtherChildResource.class)));
	}

	@Test
	void customAliasPreservesTheRegisteredReceiver() {
		ResourceMethodResolver discovered = ResourceMethodResolver.fromClasses(Set.of(ChildResource.class));
		ResourceMethod original = discovered.getResourceMethods().iterator().next();
		ResourceMethod alias = original.withResourcePathDeclaration(ResourcePathDeclaration.fromPath("/alias/{unused*}"));
		assertEquals(ChildResource.class, alias.getResourceClass());
		assertEquals(original.getMethod(), alias.getMethod());

		ResourceMethodResolver resolver = new ResourceMethodResolver() {
			@Override public Set<ResourceMethod> getResourceMethods() { return Set.of(original, alias); }

			@Override public Optional<ResourceMethod> resourceMethodForRequest(Request request, ServerType serverType) {
				return request.getResourcePath().matches(alias.getResourcePathDeclaration()) ? Optional.of(alias) : discovered.resourceMethodForRequest(request, serverType);
			}
		};
		SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver).build(), simulator -> {
			for (String path : Set.of("/receiver", "/alias/several/parts"))
				assertEquals("child", simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, path))
						.getResponse().orElseThrow().getBody().orElseThrow());
		});
	}

	@Test
	void reflectiveRegistrationRejectsAnnotatedStaticAndNonpublicHandlers() throws Exception {
		for (Class<?> type : Set.of(PrivateHandler.class, StaticHandler.class)) {
			var method = type.getDeclaredMethod("handle");
			assertTrue(assertThrows(IllegalArgumentException.class, () -> ResourceMethodResolver.fromClasses(Set.of(type)))
					.getMessage().contains(method.toString()));
			assertTrue(assertThrows(IllegalArgumentException.class, () -> ResourceMethodResolver.fromMethods(Set.of(method)))
					.getMessage().contains(method.toString()));
		}
	}

	public static class PrivateHandler {
		@GET("/private-handler") private String handle() { return "private"; }
	}

	public static class StaticHandler {
		@GET("/static-handler") public static String handle() { return "static"; }
	}

	@Test
	void reflectiveRegistrationDiagnosesInheritedNonpublicHandlers() throws Exception {
		for (Class<?> type : Set.of(InheritedProtectedRoute.class, InheritedPackageSseRoute.class)) {
			var method = type.getSuperclass().getDeclaredMethod("handle");
			var failure = assertThrows(IllegalArgumentException.class, () -> ResourceMethodResolver.fromClasses(Set.of(type)));
			assertTrue(failure.getMessage().contains(method.toString()), failure::getMessage);
		}
	}

	@Test
	void overriddenAndPrivateSuperclassHandlersAreNotInherited() throws Exception {
		var resolver = ResourceMethodResolver.fromClasses(Set.of(PublicOverride.class));
		assertEquals(1, resolver.getResourceMethods().size());
		assertEquals(PublicOverride.class.getMethod("handle"),
				resolver.resourceMethodForRequest(Request.fromPath(HttpMethod.GET, "/override"), ServerType.HTTP).orElseThrow().getMethod());
	}

	public static class ProtectedRoute {
		@GET("/hidden") protected String handle() { return "protected"; }
		@GET("/private") private String unrelated() { return "private"; }
	}

	public static class InheritedProtectedRoute extends ProtectedRoute {
		@GET("/ok") public String ok() { return "ok"; }
	}

	public static class PublicOverride extends ProtectedRoute {
		@Override @GET("/override") public String handle() { return "public"; }
	}

	public static class PackageSseRoute {
		@SseEventSource("/events") SseHandshakeResult handle() { return SseHandshakeResult.accept(); }
	}

	public static class InheritedPackageSseRoute extends PackageSseRoute {}

	@Test
	void inheritedInterfaceAndAbstractClassRoutesUseTheConcreteReceiver() {
		ResourceMethodResolver resolver = ResourceMethodResolver.fromClasses(Set.of(ConcreteResource.class));
		SokletSimulator.run(SimulatorConfig.builder().httpServer().resourceMethodResolver(resolver).build(), simulator -> {
			for (String path : Set.of("/interface-route", "/base-route"))
				assertEquals("concrete", simulator.performHttpRequest(Request.fromPath(HttpMethod.GET, path))
						.getResponse().orElseThrow().getBody().orElseThrow());
		});
	}

	public static class ParentResource {
		@GET("/receiver") public String route() { return name(); }
		protected String name() { return "parent"; }
	}

	public static class ChildResource extends ParentResource {
		@Override protected String name() { return "child"; }
	}

	public static class OtherChildResource extends ParentResource {}

	public interface DefaultRoute {
		@GET("/interface-route") default String interfaceRoute() { return name(); }
		String name();
	}

	public abstract static class AbstractResource implements DefaultRoute {
		@GET("/base-route") public String baseRoute() { return name(); }
	}

	public static class ConcreteResource extends AbstractResource {
		@Override public String name() { return "concrete"; }
	}

	@Test
	public void ambiguousRoutesFailFast() {
		IllegalStateException exception = assertThrows(IllegalStateException.class, () -> {
			ResourceMethodResolver.fromClasses(Set.of(AmbiguousRouteResource.class));
		});

		assertTrue(exception.getMessage().toLowerCase().contains("ambiguous"),
				"Expected ambiguous route error message");
	}

	@Test
	public void inheritedImplementationsOfGenericInterfacesAreNotAmbiguous() throws Exception {
		ResourceMethodResolver resolver = ResourceMethodResolver.fromClasses(Set.of(InheritedImplementationResource.class));

		assertEquals(2, resolver.getResourceMethods().size());
		assertEquals(InheritedImplementationBase.class.getDeclaredMethod("get"),
				resolver.resourceMethodForRequest(Request.fromPath(HttpMethod.GET, "/inherited-factory"), ServerType.HTTP)
						.orElseThrow().getMethod());
		assertEquals(InheritedImplementationBase.class.getDeclaredMethod("handle", String.class),
				resolver.resourceMethodForRequest(Request.fromPath(HttpMethod.GET, "/inherited-generic"), ServerType.HTTP)
						.orElseThrow().getMethod());
	}
}

class AmbiguousRouteResource {
	@GET("/items/{id}")
	public String getById(@PathParameter String id) {
		return id;
	}

	@GET("/items/{name}")
	public String getByName(@PathParameter String name) {
		return name;
	}
}

interface InheritedImplementationFactory<T> {
	T get();
}

interface InheritedImplementationHandler<T> {
	T handle(T value);
}

class InheritedImplementationBase {
	@GET("/inherited-factory")
	public String get() {
		return "factory";
	}

	@GET("/inherited-generic")
	public String handle(@QueryParameter String value) {
		return value;
	}
}

// javac declares annotated Object bridges here because the implementations are inherited.
class InheritedImplementationResource extends InheritedImplementationBase
		implements InheritedImplementationFactory<String>, InheritedImplementationHandler<String> {
}
