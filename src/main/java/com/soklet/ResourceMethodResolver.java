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

import org.jspecify.annotations.NonNull;

import javax.annotation.concurrent.ThreadSafe;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Contract for matching incoming HTTP requests with appropriate <em>Resource Methods</em> (Java methods to invoke to handle requests).
 * <p>
 * A <em>Resource Method</em> is a Java {@link Method} with an HTTP method annotation applied, e.g. {@link com.soklet.annotation.GET}, {@link com.soklet.annotation.POST}, {@link com.soklet.annotation.SseEventSource}, ...
 * <p>
 * Standard threadsafe implementations can be acquired via these factory methods:
 * <ul>
 *   <li>{@link #fromClasspathIntrospection()} (examines an annotation-processor-generated lookup table of Java {@link Method} declarations with corresponding HTTP method annotations)</li>
 *   <li>{@link #fromClasses(Set)} (examines methods within the hardcoded set of classes)</li>
 *   <li>{@link #fromMethods(Set)} (examines the hardcoded set of methods)</li>
 * </ul>
 * <p>
 * The built-in resolvers prefer declarations without a varargs placeholder.
 * Competing varargs declarations are compared from left to right: a literal
 * component outranks a single-component placeholder, which outranks the
 * varargs suffix. Thus {@code /widgets/{id}/{rest*}} outranks {@code /{path*}}.
 * Fixed declarations prefer fewer placeholders, then more literals. Equally
 * specific overlapping declarations are rejected instead of choosing a handler
 * by registration order. HTTP methods and HTTP/SSE routes are ranked separately.
 * The annotation processor applies the same ambiguity rule.
 * <p>
 * It is likely that one or more of the above implementations is sufficient for your application and test suite.
 * <p>
 * However, should a custom implementation be necessary, documentation is available at <a href="https://www.soklet.com/docs/request-handling#resource-method-resolution">https://www.soklet.com/docs/request-handling#resource-method-resolution</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public interface ResourceMethodResolver {
	/**
	 * Given an HTTP request, provide a matching <em>Resource Method</em> to invoke.
	 * <p>
	 * An unmatched <em>Resource Method</em> generally indicates an {@code HTTP 404}.
	 * When handling {@code HEAD}, Soklet first resolves that method. If unmatched,
	 * it resolves a {@code GET} copy before request-routing observation and interception.
	 * The selected GET method is reported as the resource method; the application
	 * still receives the original {@code HEAD} method and no response body is delivered.
	 *
	 * @param request    the HTTP request
	 * @param serverType the type of server that's handling the request
	 * @return the matching <em>Resource Method</em>, or {@link Optional#empty()} if no match was found
	 */
	@NonNull
	Optional<@NonNull ResourceMethod> resourceMethodForRequest(@NonNull Request request,
																										@NonNull ServerType serverType);

	/**
	 * Vends the set of all <em>Resource Methods</em> registered in the system.
	 *
	 * @return the set of all <em>Resource Methods</em> in the system
	 */
	@NonNull
	Set<@NonNull ResourceMethod> getResourceMethods();

	/**
	 * Acquires a threadsafe {@link ResourceMethodResolver} implementation which locates <em>Resource Methods</em> by examining a lookup table of Java {@link Method} declarations that are annotated with {@link com.soklet.annotation.GET}, {@link com.soklet.annotation.POST}, {@link com.soklet.annotation.SseEventSource}, etc.
	 * <p>
	 * This implementation requires that your application be compiled with the {@link SokletProcessor} annotation processor, as shown below:
	 * <p>
	 * <pre>javac -parameters -processor com.soklet.SokletProcessor ...[rest of javac command elided]</pre>
	 * <p>
	 * The returned instance is a singleton for the class loader that defines Soklet.
	 * Its first resource-method resolution uses that thread's context class loader
	 * and permanently caches the resulting route table or failure. Later calls do
	 * not discover routes again when the context class loader changes.
	 * <p>
	 * Applications that share Soklet from a parent class loader, use separate
	 * application class loaders, or support hot reload should configure an explicit
	 * {@link #fromClasses(Set)} or {@link #fromMethods(Set)} resolver for each application.
	 *
	 * @return a {@code ResourceMethodResolver} which performs classpath introspection against the annotation processor's lookup table
	 */
	@NonNull
	static ResourceMethodResolver fromClasspathIntrospection() {
		return DefaultResourceMethodResolver.fromClasspathIntrospection();
	}

	/**
	 * Acquires a threadsafe {@link ResourceMethodResolver} implementation which locates <em>Resource Methods</em> by examining the provided {@code classes}.
	 * <p>
	 * Inherited handlers are invoked on instances of the registered class. Registering
	 * multiple classes that expose the same route is ambiguous. Annotated handlers
	 * must be public instance methods.
	 * <p>
	 * This method is guaranteed to return a new instance.
	 *
	 * @param classes the classes to inspect for <em>Resource Methods</em>
	 * @return a {@code ResourceMethodResolver} backed by the given {@code classes}
	 */
	@NonNull
static ResourceMethodResolver fromClasses(@NonNull Set<@NonNull Class<?>> classes) {
	requireNonNull(classes);
	return DefaultResourceMethodResolver.fromClasses(classes);
}

	/**
	 * Acquires a threadsafe {@link ResourceMethodResolver} implementation which locates <em>Resource Methods</em> by examining the provided {@code methods}. Annotated handlers must be public instance methods.
	 * Explicit selection preserves the supplied method, including a compiler bridge.
	 * <p>
	 * This method is guaranteed to return a new instance.
	 *
	 * @param methods the methods to inspect for <em>Resource Method</em> annotations
	 * @return a {@code ResourceMethodResolver} backed by the given {@code methods}
	 */
	@NonNull
static ResourceMethodResolver fromMethods(@NonNull Set<@NonNull Method> methods) {
	requireNonNull(methods);
	return DefaultResourceMethodResolver.fromMethods(methods);
}
}
