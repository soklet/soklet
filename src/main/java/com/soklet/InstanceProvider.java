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

import javax.annotation.concurrent.ThreadSafe;
import java.lang.reflect.Parameter;
import java.lang.reflect.Type;

import static java.util.Objects.requireNonNull;

/**
 * Contract for concrete instance generation given type information.
 * <p>
 * A standard threadsafe implementation can be acquired via the {@link #defaultInstance()} factory method.
 * It requires concrete types with a no-argument constructor accessible to Soklet, normally a public class and public constructor.
 * Soklet checks HTTP/SSE resource classes during setup when this default is configured, without constructing instances.
 * A custom provider retains control of construction and is not subject to this default-constructor check.
 * An implementation configured on {@link SokletConfig} may be called
 * concurrently to create HTTP, SSE, and MCP handler instances as well as
 * application parameter values, so it must support concurrent invocation.
 * <p>
 * See <a href="https://www.soklet.com/docs/instance-creation">https://www.soklet.com/docs/instance-creation</a> for detailed documentation.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@FunctionalInterface
@ThreadSafe
public interface InstanceProvider {
	/**
	 * Vends an instance of the given class.
	 * <p>
	 * The instance does not necessarily have to be new for every invocation (for example, implementors might return cached instances).
	 * This method may be called concurrently.
	 *
	 * @param instanceClass type token which represents the class to instantiate
	 * @param <T>           the type of class to instantiate
	 * @return an instance of {@code T}
	 */
	@NonNull
	<T> T provide(@NonNull Class<@NonNull T> instanceClass);

	/**
	 * Vends an instance appropriate for the supplied {@link Parameter}.
	 * <p>
	 * This is useful for solving the "robot legs" problem, where you might examine a qualifying annotation on a parameter to disambiguate vended instances.
	 * <p>
	 * For example, given this <em>Resource Method</em>:
	 * <pre>{@code @GET("/robot-generator")
	 * public Robot robotGenerator(
	 *   @Left LegFactory leftLegFactory, // Custom annotation
	 *   @Right LegFactory rightLegFactory, // Custom annotation
	 *   BodyFactory bodyFactory
	 * ) {
	 *   // Build a robot
	 *   LeftLeg leftLeg = leftLegFactory.buildLeg();
	 *   LeftLeg rightLeg = rightLegFactory.buildLeg();
	 *   Body body = bodyFactory.build();
	 *   return new Robot(leftLeg, rightLeg, body);
	 * }}</pre>
	 * <p>
	 * Your implementation might look like this:
	 * <pre>{@code @Override
	 * @SuppressWarnings("unchecked")
	 * public <T> T provide(@NonNull Parameter parameter) {
	 *   Class<T> type = (Class<T>) parameter.getType();
	 *
	 *   // Pick the appropriate LegFactory by inspecting annotations
	 *   if (type == LegFactory.class) {
	 *     if (parameter.isAnnotationPresent(Left.class))
	 *       return (T) LEFT_INSTANCE;
	 *     if (parameter.isAnnotationPresent(Right.class))
	 *       return (T) RIGHT_INSTANCE;
	 *
	 *     throw new IllegalArgumentException("LegFactory requires @Left or @Right");
	 *   }
	 *
	 *   // No qualifier logic needed - use the class-based path
	 *   return provide(type);
	 * }}</pre>
	 * <p>
	 * The default implementation delegates to {@link #provide(Class)} using the parameter's raw type.
	 *
	 * @param parameter the parameter instance to instantiate
	 * @param <T>       the type of class to instantiate (by default, the value of {@link Parameter#getType()})
	 * @return an instance of {@code T}
	 */
	@NonNull
	@SuppressWarnings("unchecked")
	default <T> T provide(@NonNull Parameter parameter) {
		requireNonNull(parameter);
		return provide((Class<T>) parameter.getType());
	}

	/**
	 * Supplies an unannotated resource method argument using its resolved injection type.
	 * The default HTTP/SSE binder resolves inherited type arguments and unwraps an
	 * outer {@link java.util.Optional} before calling this method. Providers can
	 * inspect both the parameter's annotations and the concrete type.
	 * <p>
	 * An existing {@link #provide(Parameter)} override retains precedence. For
	 * class-based providers, the default uses the raw class of the resolved type.
	 *
	 * @param parameter the original binding declaration
	 * @param targetType the resolved type to supply
	 * @param <T> the type of the supplied value
	 * @return the application argument value
	 */
	@NonNull
	@SuppressWarnings("unchecked")
	default <T> T provide(@NonNull Parameter parameter, @NonNull Type targetType) {
		requireNonNull(parameter);
		Class<?> rawType = GenericTypes.erasure(requireNonNull(targetType));
		if (rawType == parameter.getType() || DefaultInstanceProvider.overridesParameterProvider(getClass()))
			return provide(parameter);
		return provide((Class<T>) rawType);
	}

	/**
	 * Acquires a threadsafe {@link InstanceProvider} with a reflection-based {@code instanceClass.getDeclaredConstructor().newInstance()} instantiation strategy.
	 * <p>
	 * The returned instance is guaranteed to be a JVM-wide singleton.
	 *
	 * @return an {@code InstanceProvider} with a reflection-based instantiation strategy
	 */
	@NonNull
	static InstanceProvider defaultInstance() {
		return DefaultInstanceProvider.defaultInstance();
	}
}
