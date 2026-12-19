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
import com.soklet.annotation.FormParameter;
import com.soklet.annotation.Multipart;
import com.soklet.annotation.PathParameter;
import com.soklet.annotation.QueryParameter;
import com.soklet.annotation.RequestBody;
import com.soklet.annotation.RequestCookie;
import com.soklet.annotation.RequestHeader;
import com.soklet.converter.ValueConverterRegistry;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Shared declaration rules; compiler and runtime adapt their existing parameter metadata. */
final class ResourceMethodBindingValidation {

	static final @NonNull List<@NonNull Class<? extends @NonNull Annotation>> BINDING_ANNOTATIONS = List.of(
			PathParameter.class, QueryParameter.class, FormParameter.class, RequestHeader.class,
			RequestCookie.class, Multipart.class, RequestBody.class);

	// The default provider supplies these by type before consulting binding annotations.
	static final @NonNull List<@NonNull Class<?>> INJECTED_TYPES = List.of(
			Request.class, ResourceMethod.class, InstanceProvider.class, RequestBodyMarshaler.class,
			ResponseMarshaler.class, ValueConverterRegistry.class, ResourceMethodResolver.class,
			ResourceMethodParameterProvider.class, LifecycleObserver.class, MetricsCollector.class,
			RequestInterceptor.class, CorsAuthorizer.class, SseServer.class);

	private ResourceMethodBindingValidation() {}

	static boolean hasBasicTypeInjection(@NonNull Class<?> type) {
		for (Class<?> injectedType : INJECTED_TYPES)
			if (injectedType.isAssignableFrom(type))
				return true;
		return false;
	}

	@Nullable
	static String failure(int bindingCount, boolean optionalPrimitive, boolean optionalPath, boolean nonStringVarargs) {
		if (bindingCount > 1)
			return "Only one Soklet binding annotation is allowed per parameter";
		if (optionalPrimitive)
			return "Optional binding parameters must not use primitive types; use a boxed type or Optional<T>";
		if (optionalPath)
			return "Path parameters must not use Optional";
		if (nonStringVarargs)
			return "Varargs path parameters must use String";
		return null;
	}

	record Binding(@NonNull Parameter parameter, @NonNull Type type, @NonNull Class<?> erasure,
			DefaultResourceMethodParameterProvider.@NonNull ParameterType parameterType, @Nullable Annotation annotation) {}

	@NonNull
	static List<@NonNull Binding> validate(@NonNull ResourceMethod resourceMethod) {
		List<Binding> cached = resourceMethod.validatedBindings();
		if (cached != null)
			return cached;
		Parameter[] parameters = resourceMethod.getBindingMethod().getParameters();
		List<Binding> bindings = new ArrayList<>(parameters.length);
		for (Parameter parameter : parameters) {
			Type type = resourceMethod.getBindingParameterType(parameter);
			Class<?> bindingClass = GenericTypes.erasure(type);
			Annotation binding = null;
			int bindingCount = 0;
			boolean optionalPrimitive = false;
			for (Annotation annotation : parameter.getAnnotations()) {
				if (!BINDING_ANNOTATIONS.contains(annotation.annotationType()))
					continue;
				binding = annotation;
				++bindingCount;
				boolean optional = (annotation instanceof QueryParameter query && query.optional())
						|| (annotation instanceof FormParameter form && form.optional())
						|| (annotation instanceof RequestHeader header && header.optional())
						|| (annotation instanceof RequestCookie cookie && cookie.optional())
						|| (annotation instanceof Multipart multipart && multipart.optional());
				optionalPrimitive |= optional && bindingClass.isPrimitive();
			}
			PathParameter pathParameter = parameter.getAnnotation(PathParameter.class);
			if (pathParameter != null && hasBasicTypeInjection(bindingClass))
				pathParameter = null;
			String explicitName = pathParameter == null ? null : Utilities.trimAggressivelyToNull(pathParameter.name());
			String name = explicitName == null ? parameter.getName() : explicitName;
			boolean varargs = pathParameter != null && resourceMethod.getResourcePathDeclaration().getVarargsComponent()
					.map(component -> component.getValue().equals(name)).orElse(false);
			String failure = failure(bindingCount, optionalPrimitive, pathParameter != null && bindingClass.equals(Optional.class),
					varargs && !bindingClass.equals(String.class));
			if (failure != null)
				throw new IllegalArgumentException(String.format("Resource Method %s has an invalid parameter binding: %s",
						resourceMethod.getMethod().toGenericString(), failure));
			if (pathParameter != null || !parameter.isNamePresent())
				DefaultResourceMethodParameterProvider.validateParameterName(resourceMethod, parameter);
			bindings.add(new Binding(parameter, type, bindingClass,
					new DefaultResourceMethodParameterProvider.ParameterType(type), binding));
		}
		return resourceMethod.cacheValidatedBindings(bindings);
	}
}
