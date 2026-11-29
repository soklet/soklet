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

package com.soklet.annotation;

import org.jspecify.annotations.NonNull;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Binds a {@link McpResource} method parameter to a URI-template variable.
 * <p>
 * Simple and reserved variables bind as {@link String}. Query variables bind
 * as {@code Optional<String>} and distinguish an absent field from an empty value. A blank {@link #name()} uses the
 * source-level Java parameter name captured by Soklet's annotation processor;
 * an explicit name keeps the public template contract stable across Java
 * refactoring.
 * <p>
 * Values are UTF-8 percent-decoded exactly once. An encoded slash
 * ({@code %2F}) becomes {@code /}; {@code %252F} becomes the literal string
 * {@code %2F}. Captures can be empty and can contain decoded NUL, CR or LF;
 * validate them for the intended application use. A Level 1 variable cannot
 * capture an unencoded slash. The
 * application owns path authorization and filesystem containment checks.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface McpResourceUriParameter {
	/**
	 * The URI-template variable name.
	 *
	 * @return variable name, or an empty string to use the Java parameter name
	 */
	@NonNull
	String name() default "";
}
