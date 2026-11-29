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

package com.soklet.converter;

/**
 * Convenience superclass which provides default implementations of {@link ValueConverter} methods that convert from {@link String} to other types.
 * <p>
 * For example:
 * <pre>{@code  public record Jwt(
 *   String header,
 *   String payload,
 *   String signature
 * ) {}
 *
 * ValueConverter<String, Jwt> jwtVc = new FromStringValueConverter<>() {
 *   @NonNull
 *   public ValueConversionResult<Jwt> performConversion(@Nullable String from) {
 *     if (from == null)
 *       return ValueConversionResult.empty();
 *
 *     String[] segments = from.split("\\.", 4);
 *     if (segments.length != 3 || segments[0].isEmpty() || segments[1].isEmpty() || segments[2].isEmpty())
 *       return ValueConversionResult.invalid("Expected three nonempty token segments.");
 *     return ValueConversionResult.converted(new Jwt(segments[0], segments[1], segments[2]));
 *   }
 * };}</pre>
 * See detailed documentation at <a href="https://www.soklet.com/docs/value-conversions#custom-conversions">https://www.soklet.com/docs/value-conversions#custom-conversions</a>.
 *
 * <p>
 * <strong>Thread safety:</strong> The base implementation is threadsafe. Subclasses must preserve this contract.
 * This extendable base documents its contract without an inherited jsr305 annotation,
 * so subclasses can be compiled with the Soklet annotation processor alone.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
public abstract class FromStringValueConverter<T> extends AbstractValueConverter<String, T> {
	/**
	 * Ensures that the 'from' type of this converter is {@link String}.
	 */
	public FromStringValueConverter() {
		super(String.class);
	}
}