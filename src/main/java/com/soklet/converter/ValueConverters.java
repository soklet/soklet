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

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Currency;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.IllformedLocaleException;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.function.Function;

import static com.soklet.Utilities.trimAggressivelyToNull;
import static com.soklet.converter.ValueConversionResult.converted;
import static com.soklet.converter.ValueConversionResult.empty;
import static com.soklet.converter.ValueConversionResult.invalid;

/**
 * Non-instantiable utility class that exists to vend a set of default {@link ValueConverter} instances via {@link #defaultValueConverters()}.
 * <p>
 * The default {@link BigInteger}, {@link BigDecimal}, and {@link Number} converters reject
 * inputs longer than 4,096 characters after trimming. The {@link BigDecimal} and {@link Number}
 * converters also reject scale or adjusted exponent magnitudes greater than 4,096, where
 * adjusted exponent is {@code precision() - scale() - 1}. Register a custom converter
 * when an application requires a wider numeric domain.
 * <p>
 * Default converters are documented at <a href="https://www.soklet.com/docs/value-conversions#default-conversions">https://www.soklet.com/docs/value-conversions#default-conversions</a>.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class ValueConverters {
	@NonNull
	private static final Set<@NonNull ValueConverter<?, ?>> DEFAULT_VALUE_CONVERTERS;

	static {
		DEFAULT_VALUE_CONVERTERS = Collections.unmodifiableSet(createDefaultValueConverters());
	}

	private ValueConverters() {
		// Cannot instantiate
	}

	/**
	 * Vends the immutable system-default set of {@link ValueConverter} instances.
	 * <p>
	 * The returned set is guaranteed to be a JVM-wide singleton.
	 *
	 * @return the default set of converters
	 */
	@NonNull
	public static Set<@NonNull ValueConverter<?, ?>> defaultValueConverters() {
		return DEFAULT_VALUE_CONVERTERS;
	}

	@NonNull
	private static Set<@NonNull ValueConverter<?, ?>> createDefaultValueConverters() {
		Set<@NonNull ValueConverter<?, ?>> defaultValueConverters = new HashSet<>();

		// Primitives
		defaultValueConverters.add(new StringToIntegerValueConverter());
		defaultValueConverters.add(new StringToLongValueConverter());
		defaultValueConverters.add(new StringToDoubleValueConverter());
		defaultValueConverters.add(new StringToFloatValueConverter());
		defaultValueConverters.add(new StringToByteValueConverter());
		defaultValueConverters.add(new StringToShortValueConverter());
		defaultValueConverters.add(new StringToCharacterValueConverter());
		defaultValueConverters.add(new StringToBooleanValueConverter());
		defaultValueConverters.add(new StringToBigIntegerValueConverter());
		defaultValueConverters.add(new StringToBigDecimalValueConverter());
		defaultValueConverters.add(new StringToNumberValueConverter());
		defaultValueConverters.add(new StringToUuidValueConverter());
		defaultValueConverters.add(new StringToInstantValueConverter());
		defaultValueConverters.add(new StringToDateValueConverter());
		defaultValueConverters.add(new StringToLocalDateValueConverter());
		defaultValueConverters.add(new StringToLocalTimeValueConverter());
		defaultValueConverters.add(new StringToLocalDateTimeValueConverter());
		defaultValueConverters.add(new StringToZoneIdValueConverter());
		defaultValueConverters.add(new StringToTimeZoneValueConverter());
		defaultValueConverters.add(new StringToLocaleValueConverter());
		defaultValueConverters.add(new StringToCurrencyValueConverter());

		return defaultValueConverters;
	}

	// Primitives

	@ThreadSafe
	private static final class StringToIntegerValueConverter extends FromStringValueConverter<Integer> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Integer> performConversion(@Nullable String from) {
			return parse(from, Integer::parseInt, "Expected a 32-bit integer.");
		}
	}

	@ThreadSafe
	private static final class StringToLongValueConverter extends FromStringValueConverter<Long> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Long> performConversion(@Nullable String from) {
			return parse(from, Long::parseLong, "Expected a 64-bit integer.");
		}
	}

	@ThreadSafe
	private static final class StringToDoubleValueConverter extends FromStringValueConverter<Double> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Double> performConversion(@Nullable String from) {
			return parse(from, Double::parseDouble, "Expected a double-precision number.");
		}
	}

	@ThreadSafe
	private static final class StringToFloatValueConverter extends FromStringValueConverter<Float> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Float> performConversion(@Nullable String from) {
			return parse(from, Float::parseFloat, "Expected a floating-point number.");
		}
	}

	@ThreadSafe
	private static final class StringToByteValueConverter extends FromStringValueConverter<Byte> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Byte> performConversion(@Nullable String from) {
			return parse(from, Byte::parseByte, "Expected an 8-bit integer.");
		}
	}

	@ThreadSafe
	private static final class StringToShortValueConverter extends FromStringValueConverter<Short> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Short> performConversion(@Nullable String from) {
			return parse(from, Short::parseShort, "Expected a 16-bit integer.");
		}
	}

	@ThreadSafe
	private static final class StringToCharacterValueConverter extends FromStringValueConverter<Character> {
		@NonNull
		@Override
		public ValueConversionResult<@NonNull Character> performConversion(@Nullable String from) {
			if (from == null)
				return empty();

			String trimmed = trimAggressivelyToNull(from);
			if (trimmed == null && !from.isEmpty())
				return converted(' ');
			if (trimmed == null || trimmed.length() != 1)
				return invalid("Expected a single character.");
			return converted(trimmed.charAt(0));
		}

		@NonNull
		@Override
		protected Boolean shouldTrimFromValues() {
			// Special handling: we want to handle trimming ourselves
			return false;
		}

		@NonNull
		@Override
		public Type getFromType() {
			return String.class;
		}

		@NonNull
		@Override
		public Type getToType() {
			return Character.class;
		}
	}

	@ThreadSafe
	private static final class StringToBooleanValueConverter extends FromStringValueConverter<Boolean> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Boolean> performConversion(@Nullable String from) {
			if (from == null)
				return empty();
			if ("true".equalsIgnoreCase(from))
				return converted(true);
			if ("false".equalsIgnoreCase(from))
				return converted(false);
			return invalid("Expected true or false.");
		}
	}

	// Nonprimitives

	// The parser functions used here are owned by the built-in converters.
	// Application converters classify their own expected rejections.
	@NonNull
	private static <T> ValueConversionResult<T> parse(@Nullable String input,
			@NonNull Function<@NonNull String, T> parser, @NonNull String reason) {
		if (input == null)
			return empty();
		try {
			return converted(parser.apply(input));
		} catch (IllegalArgumentException | DateTimeException | IllformedLocaleException ignored) {
			return invalid(reason);
		}
	}

	@NonNull
	private static Instant parseInstant(@NonNull String input) {
		try {
			return Instant.parse(input);
		} catch (DateTimeParseException ignored) {
			return Instant.ofEpochMilli(Long.parseLong(input));
		}
	}

	@NonNull
	private static <T extends @NonNull Number> ValueConversionResult<T> boundedDecimal(@Nullable String value, @NonNull Class<T> target) {
		if (value == null)
			return empty();
		if (value.length() > 4_096)
			return invalid("Expected a number of at most 4,096 characters.");
		BigDecimal decimal;
		try {
			decimal = new BigDecimal(value);
		} catch (NumberFormatException ignored) {
			return invalid("Expected a decimal number.");
		}
		long adjustedExponent = decimal.precision() - (long) decimal.scale() - 1L;
		if (Math.abs((long) decimal.scale()) > 4_096L || Math.abs(adjustedExponent) > 4_096L)
			return invalid("Expected a decimal with scale and adjusted exponent magnitudes of at most 4,096.");
		return converted(target.cast(decimal));
	}

	@ThreadSafe
	private static final class StringToBigIntegerValueConverter extends FromStringValueConverter<BigInteger> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull BigInteger> performConversion(@Nullable String from) {
			if (from != null && from.length() > 4_096)
				return invalid("Expected an integer of at most 4,096 characters.");
			return parse(from, BigInteger::new, "Expected an integer of at most 4,096 characters.");
		}
	}

	@ThreadSafe
	private static final class StringToBigDecimalValueConverter extends FromStringValueConverter<BigDecimal> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull BigDecimal> performConversion(@Nullable String from) {
			return boundedDecimal(from, BigDecimal.class);
		}
	}

	@ThreadSafe
	private static final class StringToNumberValueConverter extends FromStringValueConverter<Number> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Number> performConversion(@Nullable String from) {
			return boundedDecimal(from, Number.class);
		}
	}

	@ThreadSafe
	private static final class StringToUuidValueConverter extends FromStringValueConverter<UUID> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull UUID> performConversion(@Nullable String from) {
			return parse(from, UUID::fromString, "Expected a UUID.");
		}
	}

	@ThreadSafe
	private static final class StringToDateValueConverter extends FromStringValueConverter<Date> {
		/**
		 * Converts ISO-8601 timestamps first and falls back to epoch-millisecond strings if ISO parsing fails.
		 */
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Date> performConversion(@Nullable String from) {
			return parse(from, value -> Date.from(parseInstant(value)), "Expected an ISO-8601 instant or epoch milliseconds in the date range.");
		}
	}

	@ThreadSafe
	private static final class StringToInstantValueConverter extends FromStringValueConverter<Instant> {
		/**
		 * Converts ISO-8601 timestamps first and falls back to epoch-millisecond strings if ISO parsing fails.
		 */
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Instant> performConversion(@Nullable String from) {
			return parse(from, ValueConverters::parseInstant, "Expected an ISO-8601 instant or epoch milliseconds.");
		}
	}

	@ThreadSafe
	private static final class StringToLocalDateValueConverter extends FromStringValueConverter<LocalDate> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull LocalDate> performConversion(@Nullable String from) {
			return parse(from, LocalDate::parse, "Expected an ISO local date.");
		}
	}

	@ThreadSafe
	private static final class StringToLocalTimeValueConverter extends FromStringValueConverter<LocalTime> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull LocalTime> performConversion(@Nullable String from) {
			return parse(from, LocalTime::parse, "Expected an ISO local time.");
		}
	}

	@ThreadSafe
	private static final class StringToLocalDateTimeValueConverter extends FromStringValueConverter<LocalDateTime> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull LocalDateTime> performConversion(@Nullable String from) {
			return parse(from, LocalDateTime::parse, "Expected an ISO local date-time.");
		}
	}

	@ThreadSafe
	private static final class StringToZoneIdValueConverter extends FromStringValueConverter<ZoneId> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull ZoneId> performConversion(@Nullable String from) {
			return parse(from, ZoneId::of, "Expected a time-zone ID.");
		}
	}

	@ThreadSafe
	private static final class StringToTimeZoneValueConverter extends FromStringValueConverter<TimeZone> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull TimeZone> performConversion(@Nullable String from) {
			return parse(from, value -> TimeZone.getTimeZone(ZoneId.of(value)), "Expected a time-zone ID.");
		}
	}

	@ThreadSafe
	private static final class StringToLocaleValueConverter extends FromStringValueConverter<Locale> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Locale> performConversion(@Nullable String from) {
			return parse(from, value -> new Locale.Builder().setLanguageTag(value).build(), "Expected a language tag.");
		}
	}

	@ThreadSafe
	private static final class StringToCurrencyValueConverter extends FromStringValueConverter<Currency> {
		@Override
		@NonNull
		public ValueConversionResult<@NonNull Currency> performConversion(@Nullable String from) {
			return parse(from, Currency::getInstance, "Expected a currency code.");
		}
	}
}
