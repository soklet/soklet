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
import com.soklet.converter.ValueConversionResult;
import com.soklet.converter.ValueConverter;
import com.soklet.converter.ValueConverterRegistry;
import com.soklet.exception.BadRequestException;
import com.soklet.exception.IllegalFormParameterException;
import com.soklet.exception.IllegalMultipartFieldException;
import com.soklet.exception.IllegalPathParameterException;
import com.soklet.exception.IllegalQueryParameterException;
import com.soklet.exception.IllegalRequestCookieException;
import com.soklet.exception.IllegalRequestHeaderException;
import com.soklet.exception.MissingFormParameterException;
import com.soklet.exception.MissingMultipartFieldException;
import com.soklet.exception.MissingQueryParameterException;
import com.soklet.exception.MissingRequestBodyException;
import com.soklet.exception.MissingRequestCookieException;
import com.soklet.exception.MissingRequestHeaderException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.lang.annotation.Annotation;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.soklet.Utilities.trimAggressivelyToNull;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static java.util.Objects.requireNonNullElse;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
final class DefaultResourceMethodParameterProvider implements ResourceMethodParameterProvider {
	// Default registries share this converter. Identify it by identity so explicit
	// String converters keep control over empty suffix conversion and rejection.
	@NonNull
	private static final ValueConverter<@NonNull Object, @NonNull Object> DEFAULT_STRING_VALUE_CONVERTER =
			ValueConverterRegistry.fromDefaults().get(String.class, String.class).orElseThrow();
	@NonNull
	private static final Map<@NonNull Type, @NonNull Object> DEFAULT_VALUES_BY_PRIMITIVE_TYPE;

	static {
		// See https://docs.oracle.com/javase/tutorial/java/nutsandbolts/datatypes.html
		DEFAULT_VALUES_BY_PRIMITIVE_TYPE = Map.of(
				byte.class, (byte) 0,
				short.class, (short) 0,
				int.class, 0,
				long.class, (long) 0,
				float.class, (float) 0,
				double.class, (double) 0,
				char.class, '\u0000',
				boolean.class, false
		);
	}

	@NonNull
	private final SokletConfig sokletConfig;
	// Exact built-in scalar targets, rather than all JDK types or user subclasses.
	// This diagnostic never resolves converters or creates application objects.
	@NonNull
	private static final Set<@NonNull Class<?>> UNANNOTATED_VALUE_TYPES = Set.of(
			String.class, Boolean.class, Byte.class, Short.class, Integer.class,
			Long.class, Float.class, Double.class, Character.class, Number.class,
			java.math.BigInteger.class, java.math.BigDecimal.class,
			java.util.UUID.class, java.time.Instant.class, java.util.Date.class,
			java.time.LocalDate.class, java.time.LocalTime.class,
			java.time.LocalDateTime.class, java.time.ZoneId.class,
			java.util.TimeZone.class, java.util.Locale.class, java.util.Currency.class);

	public DefaultResourceMethodParameterProvider(@NonNull SokletConfig sokletConfig) {
		requireNonNull(sokletConfig);
		this.sokletConfig = sokletConfig;
	}

	/** Startup-snapshot diagnostic only; never called from request dispatch. */
	void checkUnannotatedValueParameters(@NonNull ResourceMethod resourceMethod, boolean emitWarnings) {
		if (!(this.sokletConfig.getInstanceProvider() instanceof DefaultInstanceProvider))
			return;
		Parameter[] parameters = requireNonNull(resourceMethod).getBindingMethod().getParameters();
		for (int index = 0; index < parameters.length; index++) {
			Parameter parameter = parameters[index];
			Type bindingType = resourceMethod.getBindingParameterType(parameter);
			if (ResourceMethodBindingValidation.hasBasicTypeInjection(GenericTypes.erasure(bindingType)) || hasRequestValueBinding(parameter))
				continue;
			ParameterType parameterType = new ParameterType(bindingType);
			if (parameterType.isMultipartField())
				continue;
			if (!isSuspiciousUnannotatedValueType(GenericTypes.erasure(parameterType.getNormalizedType())))
				continue;
			if (parameterType.isWrappedInOptional())
				throw missingOptionalBinding(parameter, resourceMethod);
			if (!emitWarnings)
				continue;
			LogEvent event = LogEvent.with(LogEventType.RESOURCE_METHOD_UNANNOTATED_VALUE_PARAMETER,
					format("Resource Method %s has an unannotated value parameter at index %d (%s). This parameter uses the default InstanceProvider rather than binding request data. Add a request-binding annotation if this is a request value, or configure a custom InstanceProvider for intentional injection.",
							resourceMethod.getMethod(), index, bindingType.getTypeName()))
					.build();
			try {
				this.sokletConfig.getAggregateLifecycleObserver().didReceiveLogEvent(event);
			} catch (Throwable observerFailure) {
				LifecycleObserverLogFallback.report(observerFailure);
			}
		}
	}

	@NonNull
	private static IllegalStateException missingOptionalBinding(@NonNull Parameter parameter, @NonNull ResourceMethod resourceMethod) {
		return new IllegalStateException(format("Unannotated optional value parameter '%s' (%s) on Resource Method %s. Add a request-binding annotation or configure a custom InstanceProvider for intentional injection.",
				parameter.getName(), resourceMethod.getBindingParameterType(parameter).getTypeName(), resourceMethod.getMethod()));
	}

	private static boolean isSuspiciousUnannotatedValueType(@NonNull Class<?> type) {
		return type.isPrimitive() || type.isEnum() || UNANNOTATED_VALUE_TYPES.contains(type)
				|| (type.getModule().equals(Collection.class.getModule())
				&& (Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)));
	}

	private static boolean hasRequestValueBinding(@NonNull Parameter parameter) {
		return parameter.isAnnotationPresent(PathParameter.class)
				|| parameter.isAnnotationPresent(QueryParameter.class)
				|| parameter.isAnnotationPresent(FormParameter.class)
				|| parameter.isAnnotationPresent(RequestHeader.class)
				|| parameter.isAnnotationPresent(RequestCookie.class)
				|| parameter.isAnnotationPresent(Multipart.class)
				|| parameter.isAnnotationPresent(RequestBody.class);
	}

	@NonNull
	@Override
	public List<@Nullable Object> parameterValuesForResourceMethod(@NonNull Request request,
																																 @NonNull ResourceMethod resourceMethod) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(sokletConfig);
		ResourceMethodBindingValidation.validate(resourceMethod);

		Parameter[] parameters = resourceMethod.getBindingMethod().getParameters();
		List<@Nullable Object> parametersToPass = new ArrayList<>(parameters.length);

		for (int i = 0; i < parameters.length; ++i) {
			Parameter parameter = parameters[i];

			try {
				parametersToPass.add(extractParameterValueToPassToResourceMethod(request, resourceMethod, parameter));
			} catch (BadRequestException | RequestValueConversionFailure e) {
				throw e;
			} catch (Exception e) {
				throw new IllegalArgumentException(format("Unable to inject parameter at index %d (%s) for resource method %s.",
						i, parameter, resourceMethod.getMethod()), e);
			}
		}

		return parametersToPass;
	}

	@Nullable
	protected Object extractParameterValueToPassToResourceMethod(@NonNull Request request,
																															 @NonNull ResourceMethod resourceMethod,
																															 @NonNull Parameter parameter) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(parameter);

		// Defense in depth.  The direct owner validates the complete startup
		// snapshot and Soklet validates each dynamically resolved method before
		// instance acquisition; the default provider must never reintroduce the
		// removed configured-HttpServer injection path.
		SokletFrameworkSetup.validateNoRemovedHttpServerInjection(resourceMethod);

		// First, support a few special injections based on type.
		Type bindingType = resourceMethod.getBindingParameterType(parameter);
		Class<?> basicParameterType = GenericTypes.erasure(bindingType);

		Object basicTypeInjection = extractBasicTypeInjection(request, resourceMethod, basicParameterType);

		if (basicTypeInjection != null)
			return basicTypeInjection;

		// Ok, we're done with the basic by-type injections.
		// Now, examine annotation data to determine special injections (e.g. query parameter value, request body, ...)

		ParameterType parameterType = new ParameterType(bindingType);
		PathParameter pathParameter = parameter.getAnnotation(PathParameter.class);

		if (pathParameter != null) {
			if (parameterType.isWrappedInOptional())
				throw new IllegalStateException(format("@%s-annotated parameters cannot be marked %s. Offending resource method: %s",
						PathParameter.class.getSimpleName(), Optional.class.getSimpleName(), resourceMethod));

			String pathParameterName = extractParameterName(resourceMethod, parameter, pathParameter, pathParameter.name());
			ResourcePath resourcePath = request.getResourcePath();

			Map<String, String> valuesByPathParameter = resourceMethod.getResourcePathDeclaration().extractPlaceholders(resourcePath);
			String pathParameterValue = valuesByPathParameter.get(pathParameterName);

			if (pathParameterValue == null)
				throw new IllegalStateException(format("Missing value for path parameter '%s' for resource method %s",
						pathParameterName, resourceMethod));

			// Special check for varargs: it must be of type String
			ResourcePathDeclaration.Component varargsComponent = resourceMethod.getResourcePathDeclaration().getVarargsComponent().orElse(null);
			boolean varargsParameter = varargsComponent != null && Objects.equals(varargsComponent.getValue(), pathParameterName);

			if (varargsParameter && !basicParameterType.equals(String.class))
				throw new IllegalStateException(format("Path parameter '%s' for resource method %s is defined as supporting varargs. Its type was declared as %s, but varargs path parameters must be of type %s.",
						pathParameterName, resourceMethod, bindingType, String.class));

			ValueConverter<Object, Object> valueConverter = pathValueConverterFor(parameter, resourceMethod);

			// Zero matched suffix components is a present empty value, not a
			// missing path parameter. Preserve it only for built-in conversion.
			@SuppressWarnings("ReferenceEquality")
			boolean defaultEmptyVarargs = varargsParameter && pathParameterValue.isEmpty()
					&& valueConverter == DEFAULT_STRING_VALUE_CONVERTER;
			if (defaultEmptyVarargs)
				return pathParameterValue;

			return switch (RequestValueConversionFailure.convert(valueConverter, pathParameterValue, parameter)) {
				case ValueConversionResult.Converted<Object> converted -> converted.getValue();
				case ValueConversionResult.Empty<Object> ignored -> throw new IllegalPathParameterException(
						"A path parameter did not produce a value for the resource method parameter.",
						pathParameterName, pathParameterValue);
				case ValueConversionResult.Invalid<Object> ignored -> throw new IllegalPathParameterException(
						"A path parameter could not be converted to the resource method parameter type.",
						pathParameterName, pathParameterValue);
			};
		}

		QueryParameter queryParameter = parameter.getAnnotation(QueryParameter.class);

		if (queryParameter != null)
			return extractQueryParameterValue(request, resourceMethod, parameter, queryParameter, parameterType);

		FormParameter formParameter = parameter.getAnnotation(FormParameter.class);

		if (formParameter != null)
			return extractFormParameterValue(request, resourceMethod, parameter, formParameter, parameterType);

		RequestHeader requestHeader = parameter.getAnnotation(RequestHeader.class);

		if (requestHeader != null)
			return extractRequestHeaderValue(request, resourceMethod, parameter, requestHeader, parameterType);

		RequestCookie requestCookie = parameter.getAnnotation(RequestCookie.class);

		if (requestCookie != null)
			return extractRequestCookieValue(request, resourceMethod, parameter, requestCookie, parameterType);

		Multipart multipart = parameter.getAnnotation(Multipart.class);

		// Multipart is either indicated by @Multipart annotation or the parameter is of type MultipartField
		if (multipart != null || parameterType.isMultipartField())
			return extractRequestMultipartValue(request, resourceMethod, parameter, multipart, parameterType);

		RequestBody requestBody = parameter.getAnnotation(RequestBody.class);

		if (requestBody != null) {
			boolean requestBodyOptional = requestBody.optional() || parameterType.isWrappedInOptional();
			boolean requestBodyExpectsString = String.class.equals(parameterType.getNormalizedType());
			boolean requestBodyExpectsByteArray = byte[].class.equals(parameterType.getNormalizedType());

			if (requestBodyExpectsString) {
				String requestBodyAsString = request.getBodyAsString().orElse(null);

				if (parameterType.isWrappedInOptional())
					return Optional.ofNullable(requestBodyAsString);

				if (!requestBodyOptional && requestBodyAsString == null)
					throw new MissingRequestBodyException("A request body is required for this resource.");

				return requestBodyAsString;
			} else if (requestBodyExpectsByteArray) {
				byte[] requestBodyAsByteArray = request.getBody().orElse(null);

				if (parameterType.isWrappedInOptional())
					return Optional.ofNullable(requestBodyAsByteArray);

				if (!requestBodyOptional && requestBodyAsByteArray == null)
					throw new MissingRequestBodyException("A request body is required for this resource.");

				return requestBodyAsByteArray;
			} else {
				// Short circuit: optional type and no request body
				if (parameterType.isWrappedInOptional() && request.getBody().isEmpty())
					return Optional.empty();

				// Short circuit: marked optional and no request body
				if (requestBodyOptional && request.getBody().isEmpty())
					return defaultValueForType(parameterType.getNormalizedType()).orElse(null);

				// Short circuit: not optional and no request body
				if (!requestBodyOptional && request.getBody().isEmpty())
					throw new MissingRequestBodyException("A request body is required for this resource.");

				// Let the request body marshaler try to handle it
				Object requestBodyObject;
				Type requestBodyType = parameterType.getNormalizedType();

				Optional<Object> marshaledRequestBody = getSokletConfig()
						.getRequestBodyMarshaler().marshalRequestBody(request,
								resourceMethod, parameter, requestBodyType);
				requestBodyObject = requireNonNullElse(marshaledRequestBody, Optional.empty()).orElse(null);

				if (parameterType.isWrappedInOptional())
					return Optional.ofNullable(requestBodyObject);

				if (!requestBodyOptional && requestBodyObject == null)
					throw new MissingRequestBodyException("Request body is required for this resource, but it was marshaled to null");

				return requestBodyObject == null
						? defaultValueForType(requestBodyType).orElse(null)
						: requestBodyObject;
			}
		}

		// Don't recognize what's being asked for? Have the InstanceProvider try to vend something
		InstanceProvider provider = getSokletConfig().getInstanceProvider();
		// A dynamic resolver can return methods that were absent from the startup snapshot.
		if (provider instanceof DefaultInstanceProvider && parameterType.isWrappedInOptional()
				&& isSuspiciousUnannotatedValueType(GenericTypes.erasure(parameterType.getNormalizedType())))
			throw missingOptionalBinding(parameter, resourceMethod);
		Object value = provider.provide(parameter, parameterType.getNormalizedType());
		return parameterType.isWrappedInOptional() ? Optional.ofNullable(value) : value;
	}

	@Nullable
	protected Object extractBasicTypeInjection(@NonNull Request request,
																						 @NonNull ResourceMethod resourceMethod,
																						 @NonNull Class<?> basicParameterType) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(basicParameterType);

		SokletConfig sokletConfig = getSokletConfig();

		if (basicParameterType == Request.class)
			return request;

		if (basicParameterType == ResourceMethod.class)
			return resourceMethod;

		Object configuredInjection = extractConfiguredComponentInjection(basicParameterType, InstanceProvider.class,
				sokletConfig.getInstanceProvider(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, RequestBodyMarshaler.class,
				sokletConfig.getRequestBodyMarshaler(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, ResponseMarshaler.class,
				sokletConfig.getResponseMarshaler(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, ValueConverterRegistry.class,
				sokletConfig.getValueConverterRegistry(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, ResourceMethodResolver.class,
				sokletConfig.getResourceMethodResolver(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, ResourceMethodParameterProvider.class,
				sokletConfig.getResourceMethodParameterProvider(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, LifecycleObserver.class,
				sokletConfig.getAggregateLifecycleObserver(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, MetricsCollector.class,
				sokletConfig.getMetricsCollector(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, RequestInterceptor.class,
				sokletConfig.getRequestInterceptor(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		configuredInjection = extractConfiguredComponentInjection(basicParameterType, CorsAuthorizer.class,
				sokletConfig.getCorsAuthorizer(), resourceMethod);

		if (configuredInjection != null)
			return configuredInjection;

		return extractConfiguredComponentInjection(basicParameterType, SseServer.class,
				sokletConfig.getSseServer().orElse(null), resourceMethod);
	}

	@Nullable
	protected <T> T extractConfiguredComponentInjection(@NonNull Class<?> basicParameterType,
																								 @NonNull Class<T> configurableComponentType,
																								 @Nullable T configuredComponent,
																								 @NonNull ResourceMethod resourceMethod) {
		requireNonNull(basicParameterType);
		requireNonNull(configurableComponentType);
		requireNonNull(resourceMethod);

		if (!configurableComponentType.isAssignableFrom(basicParameterType))
			return null;

		if (configuredComponent == null)
			throw new IllegalStateException(format("You cannot inject a parameter of type %s because your %s instance is not configured with one. Offending resource method: %s",
					basicParameterType.getTypeName(), Soklet.class.getSimpleName(), resourceMethod));

		if (!basicParameterType.isInstance(configuredComponent))
			throw new IllegalStateException(format("You cannot inject a parameter of type %s because the configured %s instance is of type %s, which is not assignable to it. Offending resource method: %s",
					basicParameterType.getTypeName(), configurableComponentType.getSimpleName(), configuredComponent.getClass().getTypeName(), resourceMethod));

		return configuredComponent;
	}

	/**
	 * What "default" value does the JDK use for an unassigned field of the given type?
	 * <p>
	 * For example, a primitive type like int defaults to 0 but a java.util.List would be null.
	 * <p>
	 * See https://docs.oracle.com/javase/tutorial/java/nutsandbolts/datatypes.html
	 *
	 * @param type the type whose default value we'd like to know
	 * @return the default value for the type, or an empty optional if no default exists (i.e. is null)
	 */
	@NonNull
	protected Optional<@NonNull Object> defaultValueForType(@Nullable Type type) {
		if (type == null)
			return Optional.empty();

		return Optional.ofNullable(DEFAULT_VALUES_BY_PRIMITIVE_TYPE.get(type));
	}

	@NonNull
	private static String extractParameterName(@NonNull ResourceMethod resourceMethod,
																				@NonNull Parameter parameter,
																				@Nullable Annotation annotation,
																				@Nullable String annotationValue) {
		requireNonNull(resourceMethod);
		requireNonNull(parameter);

		String parameterName = trimAggressivelyToNull(annotationValue);

		if (parameterName == null && parameter.isNamePresent())
			parameterName = parameter.getName();

		if (parameterName == null) {
			String binding = annotation == null ? Multipart.class.getSimpleName() : annotation.annotationType().getSimpleName();
			throw new IllegalArgumentException(format(
					"Unable to automatically detect resource method parameter name. "
							+ "Specify @%s(name=\"...\") on parameter %s or compile with javac flag \"-parameters\". "
							+ "Offending resource method was %s", binding, parameter, resourceMethod));
		}

		return parameterName;
	}

	static void validateParameterName(@NonNull ResourceMethod method, @NonNull Parameter parameter) {
		Type bindingType = method.getBindingParameterType(parameter);
		if (ResourceMethodBindingValidation.hasBasicTypeInjection(GenericTypes.erasure(bindingType)))
			return;
		for (Annotation annotation : parameter.getAnnotations()) {
			String name = switch (annotation) {
				case PathParameter binding -> binding.name();
				case QueryParameter binding -> binding.name();
				case FormParameter binding -> binding.name();
				case RequestHeader binding -> binding.name();
				case RequestCookie binding -> binding.name();
				case Multipart binding -> binding.name();
				default -> null;
			};
			if (name != null) {
				String bindingName = extractParameterName(method, parameter, annotation, name);
				if (annotation instanceof PathParameter && method.getResourcePathDeclaration().getComponents().stream()
						.noneMatch(component -> component.getType() != ResourcePathDeclaration.ComponentType.LITERAL
								&& component.getValue().equals(bindingName)))
					throw new IllegalArgumentException(format("Route '%s' on Resource Method %s has no placeholder matching its @PathParameter binding '%s'.",
							method.getResourcePathDeclaration().getPath(), method.getMethod().toGenericString(), bindingName));
				return;
			}
		}
		if (new ParameterType(bindingType).isMultipartField())
			extractParameterName(method, parameter, null, null);
	}

	@Nullable
	@SuppressWarnings("unchecked")
	protected Object extractQueryParameterValue(@NonNull Request request,
																							@NonNull ResourceMethod resourceMethod,
																							@NonNull Parameter parameter,
																							@NonNull QueryParameter queryParameter,
																							@NonNull ParameterType parameterType) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(parameter);
		requireNonNull(queryParameter);
		requireNonNull(parameterType);

		String parameterDescription = "query parameter";
		String parameterName = extractParameterName(resourceMethod, parameter, queryParameter, queryParameter.name());
		List<String> values = request.getQueryParameters().get(parameterName);

		if (values == null)
			values = List.of();

		RequestValueExtractionConfig<String> requestValueExtractionConfig = new RequestValueExtractionConfig.Builder<String>(resourceMethod, parameter, parameterType, parameterName, parameterDescription)
				.optional(queryParameter.optional())
				.values(new ArrayList<>(values))
				.missingExceptionProvider((message, name) -> new MissingQueryParameterException(message, parameterName))
				.illegalExceptionProvider((message, value, valueMetadatum) -> new IllegalQueryParameterException(message, parameterName, value))
				.build();

		return extractRequestValue(requestValueExtractionConfig);
	}

	@Nullable
	@SuppressWarnings("unchecked")
	protected Object extractFormParameterValue(@NonNull Request request,
																						 @NonNull ResourceMethod resourceMethod,
																						 @NonNull Parameter parameter,
																						 @NonNull FormParameter formParameter,
																						 @NonNull ParameterType parameterType) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(parameter);
		requireNonNull(formParameter);
		requireNonNull(parameterType);

		String parameterDescription = "form parameter";
		String parameterName = extractParameterName(resourceMethod, parameter, formParameter, formParameter.name());
		List<String> values = request.getFormParameters().get(parameterName);

		if (values == null)
			values = List.of();

		RequestValueExtractionConfig<String> requestValueExtractionConfig = new RequestValueExtractionConfig.Builder<String>(resourceMethod, parameter, parameterType, parameterName, parameterDescription)
				.optional(formParameter.optional())
				.values(new ArrayList<>(values))
				.missingExceptionProvider((message, name) -> new MissingFormParameterException(message, parameterName))
				.illegalExceptionProvider((message, value, valueMetadatum) -> new IllegalFormParameterException(message, parameterName, value))
				.build();

		return extractRequestValue(requestValueExtractionConfig);
	}

	@Nullable
	@SuppressWarnings("unchecked")
	protected Object extractRequestHeaderValue(@NonNull Request request,
																						 @NonNull ResourceMethod resourceMethod,
																						 @NonNull Parameter parameter,
																						 @NonNull RequestHeader requestHeader,
																						 @NonNull ParameterType parameterType) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(parameter);
		requireNonNull(requestHeader);
		requireNonNull(parameterType);

		String parameterDescription = "request header";
		String parameterName = extractParameterName(resourceMethod, parameter, requestHeader, requestHeader.name());
		List<String> values = request.getHeaderValues(parameterName).orElse(null);

		if (values == null)
			values = List.of();

		RequestValueExtractionConfig<String> requestValueExtractionConfig = new RequestValueExtractionConfig.Builder<String>(resourceMethod, parameter, parameterType, parameterName, parameterDescription)
				.optional(requestHeader.optional())
				.values(new ArrayList<>(values))
				.missingExceptionProvider((message, name) -> new MissingRequestHeaderException(message, parameterName))
				.illegalExceptionProvider((message, value, valueMetadatum) -> new IllegalRequestHeaderException(message, parameterName, value))
				.build();

		return extractRequestValue(requestValueExtractionConfig);
	}

	@Nullable
	@SuppressWarnings("unchecked")
	protected Object extractRequestCookieValue(@NonNull Request request,
																						 @NonNull ResourceMethod resourceMethod,
																						 @NonNull Parameter parameter,
																						 @NonNull RequestCookie requestCookie,
																						 @NonNull ParameterType parameterType) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(parameter);
		requireNonNull(requestCookie);
		requireNonNull(parameterType);

		String parameterDescription = "request cookie";
		String parameterName = extractParameterName(resourceMethod, parameter, requestCookie, requestCookie.name());
		List<String> values = request.cookieValuesForName(parameterName);

		RequestValueExtractionConfig<String> requestValueExtractionConfig = new RequestValueExtractionConfig.Builder<String>(resourceMethod, parameter, parameterType, parameterName, parameterDescription)
				.optional(requestCookie.optional())
				.values(new ArrayList<>(values))
				.missingExceptionProvider((message, name) -> new MissingRequestCookieException(message, parameterName))
				.illegalExceptionProvider((message, value, valueMetadatum) -> new IllegalRequestCookieException(message, parameterName, value))
				.build();

		return extractRequestValue(requestValueExtractionConfig);
	}

	@Nullable
	@SuppressWarnings("unchecked")
	protected Object extractRequestMultipartValue(@NonNull Request request,
																								@NonNull ResourceMethod resourceMethod,
																								@NonNull Parameter parameter,
																								@Nullable Multipart multipart,
																								@NonNull ParameterType parameterType) {
		requireNonNull(request);
		requireNonNull(resourceMethod);
		requireNonNull(parameter);
		requireNonNull(parameterType);

		String parameterDescription = "multipart field";
		String parameterName = extractParameterName(resourceMethod, parameter, multipart, multipart == null ? null : multipart.name());

		List<@Nullable String> values = new ArrayList<>();
		List<@NonNull MultipartField> valuesMetadata = new ArrayList<>();

		for (Map.Entry<String, List<MultipartField>> entry : request.getMultipartFields().entrySet()) {
			String multipartName = entry.getKey();

			if (parameterName.equals(multipartName)) {
				List<MultipartField> multipartFields = entry.getValue();

				for (MultipartField matchingMultipartField : multipartFields) {
					// Binary targets must not be decoded as text; the metadata converter decodes only when needed.
					values.add(null);
					valuesMetadata.add(matchingMultipartField);
				}
			}
		}

		ValueMetadatumConverter<MultipartField> valueMetadatumConverter = (multipartField, toType, valueConverter) -> {
			if (toType.equals(MultipartField.class))
				return ValueConversionResult.converted(multipartField);

			if (toType.equals(String.class))
				return multipartField.getDataAsString().<ValueConversionResult<?>>map(ValueConversionResult::converted)
						.orElseGet(ValueConversionResult::empty);

			if (toType.equals(byte[].class))
				return multipartField.getData().<ValueConversionResult<?>>map(ValueConversionResult::converted)
						.orElseGet(ValueConversionResult::empty);

			return RequestValueConversionFailure.convert(requireNonNull(valueConverter), multipartField.getDataAsString().orElse(null), parameter);
		};

		RequestValueExtractionConfig<MultipartField> requestValueExtractionConfig = new RequestValueExtractionConfig.Builder<MultipartField>(resourceMethod, parameter, parameterType, parameterName, parameterDescription)
				.optional(multipart == null ? false : multipart.optional())
				.values(new ArrayList<>(values))
				.valuesMetadata(valuesMetadata)
				.valueMetadatumConverter(valueMetadatumConverter)
				.missingExceptionProvider((message, name) -> new MissingMultipartFieldException(message, parameterName))
				.illegalExceptionProvider((message, value, valueMetadatum) -> new IllegalMultipartFieldException(message, requireNonNull(valueMetadatum)))
				.build();

		return extractRequestValue(requestValueExtractionConfig);
	}

	@Nullable
	@SuppressWarnings("unchecked")
	protected <T> Object extractRequestValue(@NonNull RequestValueExtractionConfig<T> requestValueExtractionConfig) {
		requireNonNull(requestValueExtractionConfig);

		ResourceMethod resourceMethod = requestValueExtractionConfig.getResourceMethod();
		Parameter parameter = requestValueExtractionConfig.getParameter();
		ParameterType parameterType = requestValueExtractionConfig.getParameterType();
		String parameterName = requestValueExtractionConfig.getParameterName();
		String parameterDescription = requestValueExtractionConfig.getParameterDescription();
		boolean optional = requestValueExtractionConfig.getOptional();
		List<@Nullable String> values = requestValueExtractionConfig.getValues();
		List<@NonNull T> valuesMetadata = requestValueExtractionConfig.getValuesMetadata();
		ValueMetadatumConverter<T> valueMetadatumConverter = requestValueExtractionConfig.getValueMetadatumConverter().orElse(null);
		MissingExceptionProvider missingExceptionProvider = requestValueExtractionConfig.getMissingExceptionProvider();
		IllegalExceptionProvider<T> illegalExceptionProvider = requestValueExtractionConfig.getIllegalExceptionProvider();

		boolean returnMetadataInsteadOfValues = valueMetadatumConverter != null;
		Type toType = parameterType.isList() ? parameterType.getListElementType().get() : parameterType.getNormalizedType();

		ValueConverter<Object, Object> valueConverter = returnMetadataInsteadOfValues
				? getSokletConfig().getValueConverterRegistry().get(String.class, toType).orElse(null)
				: valueConverterFor(parameter, String.class, toType, resourceMethod);

		boolean required = !parameterType.isWrappedInOptional() && !optional;
		int count = returnMetadataInsteadOfValues ? valuesMetadata.size() : values.size();
		if (parameterType.isList()) {
			List<Object> results = new ArrayList<>(count);
			for (int i = 0; i < count; ++i) {
				String value = returnMetadataInsteadOfValues ? null : values.get(i);
				T metadata = i < valuesMetadata.size() ? valuesMetadata.get(i) : null;
				if (!returnMetadataInsteadOfValues && trimAggressivelyToNull(value) == null)
					continue;
				ValueConversionResult<?> conversion = valueMetadatumConverter == null
						? RequestValueConversionFailure.convert(requireNonNull(valueConverter), value, parameter)
						: valueMetadatumConverter.convert(requireNonNull(metadata), toType, valueConverter);
				Object converted = convertedValue(conversion, requestValueExtractionConfig, value, metadata);
				if (converted != null)
					results.add(converted);
			}

			if (required && results.isEmpty())
				throw missingExceptionProvider.provide(
						format("A required %s was not specified.", parameterDescription), parameterName);

			return parameterType.isWrappedInOptional() ? (results.isEmpty() ? Optional.empty() : Optional.of(results)) : results;
		}

		T metadata = valuesMetadata.isEmpty() ? null : valuesMetadata.get(0);
		if (count > 1) {
			String duplicates = returnMetadataInsteadOfValues ? null : format("[%s]", String.join(", ", values));
			throw illegalExceptionProvider.provide(
					format("Multiple values were specified for a %s that requires a single value.", parameterDescription),
					duplicates, metadata);
		}

		Object result = null;
		if (valueMetadatumConverter != null) {
			if (metadata != null)
				result = convertedValue(valueMetadatumConverter.convert(metadata, toType, valueConverter),
						requestValueExtractionConfig, null, metadata);
		} else {
			String raw = values.isEmpty() ? null : values.get(0);
			String value = trimAggressivelyToNull(raw) == null ? null : raw;
			if (required && value == null)
				throw missingExceptionProvider.provide(
						format("A required %s was not specified.", parameterDescription), parameterName);

			result = convertedValue(RequestValueConversionFailure.convert(requireNonNull(valueConverter), value, parameter),
					requestValueExtractionConfig, value, metadata);
		}

		if (required && result == null)
			throw missingExceptionProvider.provide(valueMetadatumConverter == null
					? format("A required %s did not produce a value.", parameterDescription)
					: format("A required %s was not specified.", parameterDescription), parameterName);

		return parameterType.isWrappedInOptional() ? Optional.ofNullable(result) : result;
	}

	@Nullable
	private static <T> Object convertedValue(@NonNull ValueConversionResult<?> result,
			@NonNull RequestValueExtractionConfig<T> config, @Nullable String value, @Nullable T metadata) {
		return switch (result) {
			case ValueConversionResult.Converted<?> converted -> converted.getValue();
			case ValueConversionResult.Empty<?> ignored -> null;
			case ValueConversionResult.Invalid<?> ignored -> throw config.getIllegalExceptionProvider().provide(
					format("A %s could not be converted to the resource method parameter type.", config.getParameterDescription()),
					value, metadata);
		};
	}

	@NonNull
	private ValueConverter<@NonNull Object, @NonNull Object> pathValueConverterFor(@NonNull Parameter parameter,
			@NonNull ResourceMethod resourceMethod) {
		Type target = resourceMethod.getBindingParameterType(parameter);
		Class<?> rawTarget = GenericTypes.erasure(target);
		ValueConverterRegistry registry = getSokletConfig().getValueConverterRegistry();
		Optional<ValueConverter<Object, Object>> converter = registry.get(String.class, target);
		// Older path bindings looked up the erased class. Keep an explicitly registered raw converter as a fallback.
		if (converter.isEmpty() && !target.equals(rawTarget))
			converter = registry.get(String.class, rawTarget);
		return converter.orElseThrow(() -> valueConverterMissingException(parameter, String.class, target, resourceMethod));
	}

	@NonNull
	protected ValueConverter<@NonNull Object, @NonNull Object> valueConverterFor(@NonNull Parameter parameter,
																														 @NonNull Type fromType,
																														 @NonNull Type toType,
																														 @NonNull ResourceMethod resourceMethod) {
		return getSokletConfig().getValueConverterRegistry().get(fromType, toType)
				.orElseThrow(() -> valueConverterMissingException(parameter, fromType, toType, resourceMethod));
	}

	@NonNull
	protected RuntimeException valueConverterMissingException(@NonNull Parameter parameter,
																														@NonNull Type fromType,
																														@NonNull Type toType,
																														@NonNull ResourceMethod resourceMethod) {
		requireNonNull(parameter);
		requireNonNull(fromType);
		requireNonNull(toType);
		requireNonNull(resourceMethod);

		String typeVariableHint = toType instanceof TypeVariable<?>
				? format(". %s is an unbound type variable. If a concrete subclass inherits this method and binds %s, register that subclass "
				+ "with ResourceMethodResolver.fromClasses(...).", toType, toType)
				: "";

		return new IllegalArgumentException(format(
				"No %s is registered for converting %s to %s for parameter '%s' in resource method %s%s",
				ValueConverter.class.getSimpleName(), fromType, toType, parameter, resourceMethod, typeVariableHint));
	}

	@NonNull
	protected String expectedTypeName(@NonNull Type toType,
																		@Nullable ValueConverter<@NonNull Object, @NonNull Object> valueConverter) {
		requireNonNull(toType);
		return valueConverter == null ? toType.getTypeName() : valueConverter.getToType().getTypeName();
	}

	@NonNull
	protected SokletConfig getSokletConfig() {
		return this.sokletConfig;
	}

	@FunctionalInterface
	protected interface MissingExceptionProvider {
		@NonNull
		RuntimeException provide(@NonNull String message,
														 @NonNull String name);
	}

	@FunctionalInterface
	protected interface IllegalExceptionProvider<T> {
		@NonNull
		RuntimeException provide(@NonNull String message,
														 @Nullable String value,
														 @Nullable T valueMetadatum);
	}

	@FunctionalInterface
	protected interface ValueMetadatumConverter<T> {
		@NonNull
		ValueConversionResult<?> convert(@NonNull T valueMetadatum,
									 @NonNull Type toType,
									 @Nullable ValueConverter<@NonNull Object, @NonNull Object> valueConverter);
	}

	@NotThreadSafe
	protected static class RequestValueExtractionConfig<T> {
		@NonNull
		private final ResourceMethod resourceMethod;
		@NonNull
		private final Parameter parameter;
		@NonNull
		private final ParameterType parameterType;
		@NonNull
		private final String parameterName;
		@NonNull
		private final String parameterDescription;
		@NonNull
		private final Boolean optional;
		@NonNull
		private final List<@Nullable String> values;
		@NonNull
		private final List<@NonNull T> valuesMetadata;
		@Nullable
		private ValueMetadatumConverter<T> valueMetadatumConverter;
		@NonNull
		private final MissingExceptionProvider missingExceptionProvider;
		@NonNull
		private final IllegalExceptionProvider<T> illegalExceptionProvider;

		protected RequestValueExtractionConfig(@NonNull Builder<T> builder) {
			requireNonNull(builder);

			this.resourceMethod = requireNonNull(builder.resourceMethod);
			this.parameter = requireNonNull(builder.parameter);
			this.parameterType = requireNonNull(builder.parameterType);
			this.parameterName = requireNonNull(builder.parameterName);
			this.parameterDescription = requireNonNull(builder.parameterDescription);
			this.optional = builder.optional == null ? false : builder.optional;
			this.values = builder.values == null ? List.of() : new ArrayList<>(builder.values);
			this.valuesMetadata = builder.valuesMetadata == null ? List.of() : new ArrayList<>(builder.valuesMetadata);
			this.valueMetadatumConverter = builder.valueMetadatumConverter;
			this.missingExceptionProvider = requireNonNull(builder.missingExceptionProvider);
			this.illegalExceptionProvider = requireNonNull(builder.illegalExceptionProvider);
		}

		@NotThreadSafe
		protected static final class Builder<T> {
			@NonNull
			private final ResourceMethod resourceMethod;
			@NonNull
			private final Parameter parameter;
			@NonNull
			private final ParameterType parameterType;
			@NonNull
			private final String parameterName;
			@NonNull
			private String parameterDescription;
			@Nullable
			private Boolean optional;
			@Nullable
			private List<@Nullable String> values;
			@Nullable
			private List<@NonNull T> valuesMetadata;
			@Nullable
			private ValueMetadatumConverter<T> valueMetadatumConverter;
			@Nullable
			private MissingExceptionProvider missingExceptionProvider;
			@Nullable
			private IllegalExceptionProvider<T> illegalExceptionProvider;

			public Builder(@NonNull ResourceMethod resourceMethod,
										 @NonNull Parameter parameter,
										 @NonNull ParameterType parameterType,
										 @NonNull String parameterName,
										 @NonNull String parameterDescription) {
				requireNonNull(resourceMethod);
				requireNonNull(parameter);
				requireNonNull(parameterType);
				requireNonNull(parameterName);
				requireNonNull(parameterDescription);

				this.resourceMethod = resourceMethod;
				this.parameter = parameter;
				this.parameterType = parameterType;
				this.parameterName = parameterName;
				this.parameterDescription = parameterDescription;
			}

			@NonNull
			public Builder<T> optional(@Nullable Boolean optional) {
				this.optional = optional;
				return this;
			}

			@NonNull
			public Builder<T> values(@Nullable List<@Nullable String> values) {
				this.values = values;
				return this;
			}

			@NonNull
			public Builder<T> valuesMetadata(@Nullable List<@NonNull T> valuesMetadata) {
				this.valuesMetadata = valuesMetadata;
				return this;
			}

			@NonNull
			public Builder<T> valueMetadatumConverter(@Nullable ValueMetadatumConverter<T> valueMetadatumConverter) {
				this.valueMetadatumConverter = valueMetadatumConverter;
				return this;
			}

			@NonNull
			public Builder<T> missingExceptionProvider(@Nullable MissingExceptionProvider missingExceptionProvider) {
				this.missingExceptionProvider = missingExceptionProvider;
				return this;
			}

			@NonNull
			public Builder<T> illegalExceptionProvider(@Nullable IllegalExceptionProvider<T> illegalExceptionProvider) {
				this.illegalExceptionProvider = illegalExceptionProvider;
				return this;
			}

			@NonNull
			public RequestValueExtractionConfig<T> build() {
				return new RequestValueExtractionConfig<>(this);
			}
		}

		@NonNull
		public ResourceMethod getResourceMethod() {
			return this.resourceMethod;
		}

		@NonNull
		public Parameter getParameter() {
			return this.parameter;
		}

		@NonNull
		public ParameterType getParameterType() {
			return this.parameterType;
		}

		@NonNull
		public String getParameterName() {
			return this.parameterName;
		}

		@NonNull
		public String getParameterDescription() {
			return this.parameterDescription;
		}

		@NonNull
		public Boolean getOptional() {
			return this.optional;
		}

		@NonNull
		public List<@Nullable String> getValues() {
			return this.values;
		}

		@NonNull
		public List<@NonNull T> getValuesMetadata() {
			return this.valuesMetadata;
		}

		@NonNull
		public Optional<@NonNull ValueMetadatumConverter<T>> getValueMetadatumConverter() {
			return Optional.ofNullable(this.valueMetadatumConverter);
		}

		@NonNull
		public MissingExceptionProvider getMissingExceptionProvider() {
			return this.missingExceptionProvider;
		}

		@NonNull
		public IllegalExceptionProvider<T> getIllegalExceptionProvider() {
			return this.illegalExceptionProvider;
		}
	}

	/**
	 * Given a parameter, make its "real" type a little more accessible.
	 * That means:
	 * <p>
	 * 1. If wrapped in an optional, the real type is the wrapped value
	 * 2. If it's a List type, the real type is the list element's type
	 * 3. If neither 1 nor 2 then no transformations performed
	 */
	@ThreadSafe
	protected static class ParameterType {
		@NonNull
		private final Type normalizedType;
		@Nullable
		private final Type listElementType;
		@NonNull
		private final Boolean wrappedInOptional;

		public ParameterType(@NonNull Type bindingType) {
			Type normalizedType = requireNonNull(bindingType);
			Type listElementType = null;
			boolean wrappedInOptional = false;

			if (Optional.class.equals(GenericTypes.erasure(bindingType))) {
				if (bindingType instanceof ParameterizedType parameterizedOptionalType)
					normalizedType = parameterizedOptionalType.getActualTypeArguments()[0];
				wrappedInOptional = true;
			}

			// Special handling: determine if this property is a generic List
			if (normalizedType instanceof ParameterizedType list && list.getRawType().equals(List.class))
				listElementType = list.getActualTypeArguments()[0];

			this.normalizedType = normalizedType;
			this.listElementType = listElementType;
			this.wrappedInOptional = wrappedInOptional;
		}

		@NonNull
		public Type getNormalizedType() {
			return this.normalizedType;
		}

		@NonNull
		public Optional<@NonNull Type> getListElementType() {
			return Optional.ofNullable(this.listElementType);
		}

		@NonNull
		public Boolean isList() {
			return getListElementType().isPresent();
		}

		private boolean isMultipartField() {
			String fieldType = MultipartField.class.getTypeName();
			return fieldType.equals(this.normalizedType.getTypeName())
					|| (this.listElementType != null && fieldType.equals(this.listElementType.getTypeName()));
		}

		@NonNull
		public Boolean isWrappedInOptional() {
			return this.wrappedInOptional;
		}
	}
}
