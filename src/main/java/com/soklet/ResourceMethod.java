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

import com.soklet.internal.util.GenericTypes;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * Represents a <em>Resource Method</em>, which is a Java {@link Method} invoked by Soklet to handle an HTTP request.
 * <p>
 * Instances can be acquired via the {@link #fromComponents(HttpMethod, ResourcePathDeclaration, Method, Boolean)} factory method.
 * <p>
 * Detailed documentation available at <a href="https://www.soklet.com/docs/request-handling">https://www.soklet.com/docs/request-handling</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class ResourceMethod {
	@NonNull
	private final HttpMethod httpMethod;
	@NonNull
	private final ResourcePathDeclaration resourcePathDeclaration;
	@NonNull
	private final Method method;
	@NonNull
	private final Method bindingMethod;
	@NonNull
	private final Map<@NonNull Parameter, @NonNull Type> resolvedParameterTypes;
	@NonNull
	private final Class<?> resourceClass;
	@Nullable
	private final MethodHandle invocationHandle;
	@NonNull
	private final Boolean sseEventSource;
	private final int hashCode;
	// Keep immutable reflection metadata with the exact resource class and path
	// it was validated for. Dynamic methods can be collected with their plans.
	@Nullable
	private volatile List<ResourceMethodBindingValidation.@NonNull Binding> validatedBindings;
	private volatile boolean injectionTypesValidated;

	/**
	 * Vends a <em>Resource Method</em> given its unique components.
	 *
	 * @param httpMethod              an HTTP method
	 * @param resourcePathDeclaration an HTTP path which might contain placeholders, e.g. {@code /example/{exampleId}}
	 * @param method                  a Java method to invoke for the combination of HTTP method and resource path
	 * @param sseEventSource   is this <em>Resource Method</em> configured as a Server-Sent Event source?
	 * @return a <em>Resource Method</em> for the supplied components
	 */
	@NonNull
	public static ResourceMethod fromComponents(@NonNull HttpMethod httpMethod,
			@NonNull ResourcePathDeclaration resourcePathDeclaration, @NonNull Method method,
			@NonNull Boolean sseEventSource) {
		return new ResourceMethod(httpMethod, resourcePathDeclaration, method, sseEventSource,
				requireNonNull(method).getDeclaringClass());
	}

	ResourceMethod(@NonNull HttpMethod httpMethod, @NonNull ResourcePathDeclaration resourcePathDeclaration,
			@NonNull Method method, @NonNull Boolean sseEventSource, @NonNull Class<?> resourceClass) {
		this.httpMethod = requireNonNull(httpMethod);
		this.resourcePathDeclaration = requireNonNull(resourcePathDeclaration);
		this.method = requireNonNull(method);
		this.bindingMethod = bindingMethod(method);
		this.sseEventSource = requireNonNull(sseEventSource);
		this.resourceClass = requireNonNull(resourceClass);
		this.resolvedParameterTypes = resolvedParameterTypes(resourceClass, this.bindingMethod);
		this.invocationHandle = invocationHandle(resourceClass, method);
		// Route matching collects resource methods in hash sets, and every hashed field is immutable.
		this.hashCode = Objects.hash(this.httpMethod, this.resourcePathDeclaration, this.method, this.resourceClass, this.sseEventSource);
	}

	/**
	 * Creates an alias for this handler at the supplied path. The HTTP method, resource class,
	 * Java method and SSE configuration are inherited from this resource method.
	 *
	 * @param resourcePathDeclaration the path declaration for the alias
	 * @return the resource method for the supplied path
	 */
	@NonNull
	public ResourceMethod withResourcePathDeclaration(@NonNull ResourcePathDeclaration resourcePathDeclaration) {
		return new ResourceMethod(this.httpMethod, resourcePathDeclaration, this.method, this.sseEventSource, this.resourceClass);
	}

	private static @NonNull Map<@NonNull Parameter, @NonNull Type> resolvedParameterTypes(@NonNull Class<?> receiver, @NonNull Method method) {
		Map<TypeVariable<?>, Type> bindings = GenericTypes.bindingsFor(receiver, method.getDeclaringClass());
		if (bindings.isEmpty())
			return Map.of();
		Map<Parameter, Type> resolved = new HashMap<>();
		for (Parameter parameter : method.getParameters()) {
			Type declared = parameter.getParameterizedType();
			Type type = GenericTypes.resolve(declared, bindings);
			if (!declared.equals(type))
				resolved.put(parameter, type);
		}
		return Map.copyOf(resolved);
	}

	private static @NonNull Method bindingMethod(@NonNull Method method) {
		Class<?> receiver = method.getDeclaringClass();
		Class<?> parent = receiver.getSuperclass();
		if (!method.isBridge() || parent == null)
			return method;

		// A visibility bridge forwards the exact JVM descriptor of an effective public
		// superclass method. Other overloads (including overridden ones) are unrelated.
		Method inherited;
		try {
			inherited = parent.getMethod(method.getName(), method.getParameterTypes());
		} catch (NoSuchMethodException ignored) {
			return method;
		}
		if (Modifier.isAbstract(inherited.getModifiers()) || inherited.getReturnType() != method.getReturnType())
			return method;
		inherited = bindingMethod(inherited);
		if (inherited.isBridge())
			return method;

		// A real override on this class can also have a bridge with its superclass's erased
		// descriptor. Distinguish it using the inherited signature as specialized here.
		var bindings = GenericTypes.bindingsFor(receiver, inherited.getDeclaringClass());
		Type[] parameters = inherited.getGenericParameterTypes();
		Class<?>[] signature = new Class<?>[parameters.length];
		for (int i = 0; i < parameters.length; i++)
			signature[i] = GenericTypes.erasure(parameters[i], bindings);
		try {
			if (!receiver.getDeclaredMethod(method.getName(), signature).isBridge())
				return method;
		} catch (NoSuchMethodException ignored) {
			// The implementation is inherited as-is.
		}
		return inherited;
	}

	static boolean isTypeAdaptationBridge(@NonNull Method method) {
		return method.isBridge() && bindingMethod(method).isBridge();
	}

	// A public receiver may expose a public default method from a hidden interface.
	// Reflective invocation checks the declaration, whereas Java can call it through the receiver.
	private static @Nullable MethodHandle invocationHandle(@NonNull Class<?> resourceClass, @NonNull Method method) {
		if (!Modifier.isPublic(method.getModifiers()) || Modifier.isStatic(method.getModifiers()))
			return null;
		MethodHandles.Lookup lookup = MethodHandles.lookup();
		try {
			lookup.accessClass(method.getDeclaringClass());
			return null;
		} catch (IllegalAccessException hiddenDeclaration) {
			MethodHandle handle;
			try {
				MethodType signature = MethodType.methodType(method.getReturnType(), method.getParameterTypes());
				handle = lookup.findVirtual(resourceClass, method.getName(), signature);
			} catch (NoSuchMethodException | IllegalAccessException inaccessibleReceiver) {
				// Explicit discovery can supply a non-public receiver through an
				// InstanceProvider. Resolve access once, without mutating the caller's Method.
				try {
					handle = lookup.unreflect(method);
				} catch (IllegalAccessException inaccessibleMethod) {
					try {
						handle = MethodHandles.privateLookupIn(method.getDeclaringClass(), lookup).unreflect(method);
					} catch (IllegalAccessException failure) {
						throw new IllegalArgumentException("Cannot access resource method " + method
								+ ". Make the resource class public or open its package to Soklet.", failure);
					}
				}
			}
			return handle.asFixedArity().asSpreader(Object[].class, method.getParameterCount())
					.asType(MethodType.methodType(Object.class, Object.class, Object[].class));
		}
	}

	@Nullable
	Object invoke(@NonNull Object receiver, @Nullable Object @NonNull [] arguments) throws Throwable {
		if (this.invocationHandle != null)
			return this.invocationHandle.invokeExact(receiver, arguments);
		try {
			return this.method.invoke(receiver, arguments);
		} catch (InvocationTargetException failure) {
			throw failure.getCause() == null ? failure : failure.getCause();
		}
	}

	@Override
	@NonNull
	public String toString() {
		return format("%s{httpMethod=%s, resourcePathDeclaration=%s, method=%s, sseEventSource=%s}", getClass().getSimpleName(),
				getHttpMethod(), getResourcePathDeclaration(), getMethod(), isSseEventSource());
	}

	@Override
	public boolean equals(@Nullable Object object) {
		if (this == object)
			return true;

		if (!(object instanceof ResourceMethod resourceMethod))
			return false;

		return Objects.equals(getHttpMethod(), resourceMethod.getHttpMethod())
				&& Objects.equals(getResourcePathDeclaration(), resourceMethod.getResourcePathDeclaration())
				&& Objects.equals(getMethod(), resourceMethod.getMethod())
				&& getResourceClass().equals(resourceMethod.getResourceClass())
				&& Objects.equals(isSseEventSource(), resourceMethod.isSseEventSource());
	}

	@Override
	public int hashCode() {
		return this.hashCode;
	}

	@Nullable
	List<ResourceMethodBindingValidation.@NonNull Binding> validatedBindings() {
		return this.validatedBindings;
	}

	@NonNull
	List<ResourceMethodBindingValidation.@NonNull Binding> cacheValidatedBindings(
			@NonNull List<ResourceMethodBindingValidation.@NonNull Binding> bindings) {
		var immutable = List.copyOf(bindings);
		this.validatedBindings = immutable;
		return immutable;
	}

	boolean hasValidatedInjectionTypes() {
		return this.injectionTypesValidated;
	}

	void markInjectionTypesValidated() {
		this.injectionTypesValidated = true;
	}

	/**
	 * Returns the HTTP method for this <em>Resource Method</em>.
	 *
	 * @return the HTTP method
	 */
	@NonNull
	public HttpMethod getHttpMethod() {
		return this.httpMethod;
	}

	/**
	 * Returns the HTTP path for this <em>Resource Method</em>, which might contain placeholders - for example, {@code /example/{exampleId}}.
	 *
	 * @return the HTTP path
	 */
	@NonNull
	public ResourcePathDeclaration getResourcePathDeclaration() {
		return this.resourcePathDeclaration;
	}

	/**
	 * Returns the Java method to invoke for the combination of HTTP method and resource path.
	 *
	 * @return the Java method to invoke
	 */
	@NonNull
	public Method getMethod() {
		return this.method;
	}

	/**
	 * Returns the declaration supplying parameter names, annotations and generic types for
	 * request binding. For compiler-generated visibility bridges this is the inherited
	 * declaration. In other cases it is {@link #getMethod()}.
	 *
	 * @return the method whose parameters describe request binding
	 */
	@NonNull
	public Method getBindingMethod() {
		return this.bindingMethod;
	}

	/**
	 * Resolves a binding parameter's generic type through the registered resource class.
	 * For example, a parameter declared as {@code List<T>} on a superclass resolves to
	 * {@code List<Long>} when the registered subclass binds {@code T} to {@code Long}.
	 * Variables left open by the resource class or declared by the method remain variables.
	 *
	 * @param parameter a parameter of {@link #getBindingMethod()}
	 * @return the type used for request binding
	 * @throws IllegalArgumentException if the parameter belongs to a different declaration
	 */
	@NonNull
	public Type getBindingParameterType(@NonNull Parameter parameter) {
		if (!requireNonNull(parameter).getDeclaringExecutable().equals(this.bindingMethod))
			throw new IllegalArgumentException("Parameter must belong to the binding method.");
		Type resolved = this.resolvedParameterTypes.get(parameter);
		return resolved == null ? parameter.getParameterizedType() : resolved;
	}

	/**
	 * Returns the class requested from the {@link InstanceProvider} to invoke this method.
	 * {@link ResourceMethodResolver#fromClasses(java.util.Set)} retains the registered
	 * class for inherited methods. Explicit methods use their declaring class.
	 *
	 * @return the resource class used for instance acquisition
	 */
	@NonNull
	public Class<?> getResourceClass() {
		return this.resourceClass;
	}

	/**
	 * Returns whether this <em>Resource Method</em> functions as a Server-Sent Event Source.
	 *
	 * @return {@code true} if this <em>Resource Method</em> functions as a Server-Sent Event Source, {@code false} otherwise
	 */
	@NonNull
	public Boolean isSseEventSource() {
		return this.sseEventSource;
	}
}
