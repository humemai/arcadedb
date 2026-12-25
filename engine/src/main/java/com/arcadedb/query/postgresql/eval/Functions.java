/*
 * Copyright © 2021-present Arcade Data Ltd (info@arcadedata.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * SPDX-FileCopyrightText: 2021-present Arcade Data Ltd (info@arcadedata.com)
 * SPDX-License-Identifier: Apache-2.0
 */
package com.arcadedb.query.postgresql.eval;

import com.arcadedb.query.postgresql.SessionTimeZone;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;
import java.util.Set;

/**
 * Numeric and date functions of the subset, on canonical values: {@code round}, {@code trunc}, {@code floor}, {@code ceil} and
 * {@code extract} (section 9.9 of the manual).
 */
public final class Functions {
  private Functions() {
  }

  /**
   * {@code round(numeric [, digits])}: half away from zero, a negative number of digits rounds to tens, hundreds and so on.
   */
  public static BigDecimal round(final BigDecimal value, final int digits) {
    final BigDecimal rounded = value.setScale(scale(digits), RoundingMode.HALF_UP);
    // rounding up left of the point can give one digit more than numeric holds
    Numbers.checkIntegerDigits(rounded);
    return Numbers.normalizeScale(rounded);
  }

  /** {@code round(float8)}: half to even, as the C function {@code rint} that PostgreSQL calls. */
  public static double round(final double value) {
    return Math.rint(value);
  }

  public static BigDecimal truncate(final BigDecimal value, final int digits) {
    return Numbers.normalizeScale(value.setScale(scale(digits), RoundingMode.DOWN));
  }

  /** The digits of {@code round} and {@code trunc} within what a {@code numeric} has, as PostgreSQL clamps them. */
  private static int scale(final int digits) {
    return Math.max(-Numbers.MAX_INTEGER_DIGITS, Math.min(Numbers.MAX_SCALE, digits));
  }

  public static BigDecimal floor(final BigDecimal value) {
    return value.setScale(0, RoundingMode.FLOOR);
  }

  public static BigDecimal ceil(final BigDecimal value) {
    return value.setScale(0, RoundingMode.CEILING);
  }

  /**
   * {@code extract(field FROM date or timestamp)}: {@code numeric}, as since PostgreSQL 14. {@code dow} is 0 for Sunday,
   * {@code isodow} is 7 for Sunday, {@code week} is the ISO week, {@code epoch} counts seconds from 1970-01-01 00:00:00 (UTC for
   * a {@code timestamptz}), {@code second} has microseconds as decimals. The time fields are not defined for a {@code date}. The
   * other fields of a {@code timestamptz} are those of its local time in the session's zone, and {@code timezone} is the offset
   * of that zone then, in seconds east of UTC (fork issue #270).
   *
   * @param value a {@link LocalDate}, a {@link LocalDateTime}, or an {@link OffsetDateTime} at the offset zero
   *              ({@code timestamptz})
   */
  public static BigDecimal extract(final String field, final Object value) {
    final boolean isDate = value instanceof LocalDate;
    final boolean zoned = value instanceof OffsetDateTime;
    if (PgInfinity.isInfinite(value)) {
      // as PostgreSQL: NULL for a field that has no value for an infinity, and an infinite number, which numeric does not hold here
      final String type = isDate ? "date" : zoned ? "timestamp with time zone" : "timestamp without time zone";
      // a field that has no value for an infinity is NULL, whatever the zone of the type: only a name that is no field, or a field
      // that the type does not have, is refused
      final String unit = DateUnits.known(DateUnits.read(field, type, !isDate), field, type);
      if (isDate && TIME_FIELDS.contains(unit))
        throw PostgreSQLEvaluationException.unsupported("unit \"" + field + "\" not supported for type date");
      if (infiniteField(unit))
        throw PostgreSQLEvaluationException.unsupported("extract(" + field + ") of " + PgInfinity.text(PgInfinity.sign(value))
            + " is an infinite number, which is not supported as numeric");
      return null;
    }
    final OffsetDateTime shown = zoned ? SessionTimeZone.shown((OffsetDateTime) value) : null;
    final LocalDateTime timestamp = isDate ? ((LocalDate) value).atStartOfDay()
        : zoned ? shown.toLocalDateTime() : (LocalDateTime) value;
    final LocalDate date = timestamp.toLocalDate();
    final String unit = DateUnits.read(field,
        isDate ? "date" : zoned ? "timestamp with time zone" : "timestamp without time zone", zoned);
    if (zoned && (unit.equals("timezone") || unit.equals("timezone_hour") || unit.equals("timezone_minute"))) {
      final int offset = shown.getOffset().getTotalSeconds();
      return integer(unit.equals("timezone") ? offset : unit.equals("timezone_hour") ? offset / 3600 : offset / 60 % 60);
    }
    switch (unit) {
    case "year":
      return integer(date.getYear());
    case "month":
      return integer(date.getMonthValue());
    case "day":
      return integer(date.getDayOfMonth());
    case "quarter":
      return integer(date.get(IsoFields.QUARTER_OF_YEAR));
    case "week":
      return integer(date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
    case "isoyear":
      return integer(date.get(IsoFields.WEEK_BASED_YEAR));
    case "dow":
      return integer(date.getDayOfWeek() == DayOfWeek.SUNDAY ? 0 : date.getDayOfWeek().getValue());
    case "isodow":
      return integer(date.getDayOfWeek().getValue());
    case "doy":
      return integer(date.getDayOfYear());
    case "decade":
      return integer(Math.floorDiv(date.getYear(), 10));
    case "century":
      return integer(date.getYear() > 0 ? (date.getYear() - 1) / 100 + 1 : -((-date.getYear()) / 100 + 1));
    case "millennium":
      return integer(date.getYear() > 0 ? (date.getYear() - 1) / 1000 + 1 : -((-date.getYear()) / 1000 + 1));
    case "epoch": {
      final long seconds = zoned ? shown.toEpochSecond() : timestamp.toEpochSecond(ZoneOffset.UTC);
      return BigDecimal.valueOf(seconds * 1_000_000L + timestamp.getNano() / 1000, 6);
    }
    case "hour":
    case "minute":
    case "second":
    case "milliseconds":
    case "microseconds":
      if (isDate)
        throw PostgreSQLEvaluationException.unsupported("unit \"" + field + "\" not supported for type date");
      if (unit.equals("hour"))
        return integer(timestamp.getHour());
      if (unit.equals("minute"))
        return integer(timestamp.getMinute());
      final long micros = timestamp.getSecond() * 1_000_000L + timestamp.getNano() / 1000;
      if (unit.equals("second"))
        return BigDecimal.valueOf(micros, 6);
      if (unit.equals("milliseconds"))
        return BigDecimal.valueOf(micros, 3);
      return BigDecimal.valueOf(micros);
    default:
      throw new PostgreSQLEvaluationException("22023",
          "unit \"" + field + "\" not recognized for type " + (isDate ? "date" : zoned ? "timestamp with time zone"
              : "timestamp without time zone"));
    }
  }

  /**
   * {@code date_trunc(field, value)}: the start of the period of the field that holds the value. A {@code date} is the
   * {@code timestamptz} of its midnight in the session's zone. A {@code timestamptz} is cut as its local time in that zone: a
   * day or a longer period starts at the offset that the zone has then, an hour or a shorter one keeps the offset of the value.
   *
   * @param value a {@link LocalDate}, a {@link LocalDateTime}, or an {@link OffsetDateTime} at the offset zero
   */
  public static Object dateTrunc(final String field, final Object value) {
    final boolean zoned = !(value instanceof LocalDateTime);
    final String type = zoned ? "timestamp with time zone" : "timestamp without time zone";
    final String unit = DateUnits.read(field, type, zoned);
    // an infinity is cut to itself, as a timestamp or a timestamptz, by a name that is a field
    if (PgInfinity.isInfinite(value)) {
      DateUnits.known(unit, field, type);
      if (unit.startsWith("timezone"))
        throw PostgreSQLEvaluationException.unsupported("unit \"" + field + "\" not supported for type " + type);
      return PgInfinity.of(zoned ? PgType.TIMESTAMPTZ : PgType.TIMESTAMP, PgInfinity.sign(value));
    }
    final OffsetDateTime shown = !zoned ? null
        : SessionTimeZone.shown(value instanceof LocalDate date ? SessionTimeZone.instant(date.atStartOfDay()) : (OffsetDateTime) value);
    final LocalDateTime local = zoned ? shown.toLocalDateTime() : (LocalDateTime) value;
    final LocalDate date = local.toLocalDate();
    final int year = date.getYear();
    final LocalDateTime time = switch (unit) {
      case "microseconds" -> local.truncatedTo(ChronoUnit.MICROS);
      case "milliseconds" -> local.truncatedTo(ChronoUnit.MILLIS);
      case "second" -> local.truncatedTo(ChronoUnit.SECONDS);
      case "minute" -> local.truncatedTo(ChronoUnit.MINUTES);
      case "hour" -> local.truncatedTo(ChronoUnit.HOURS);
      default -> null;
    };
    if (time != null)
      return zoned ? time.atOffset(shown.getOffset()).withOffsetSameInstant(ZoneOffset.UTC) : time;
    final LocalDate start = switch (unit) {
      case "day" -> date;
      case "week" -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
      case "month" -> date.withDayOfMonth(1);
      case "quarter" -> LocalDate.of(year, (date.getMonthValue() - 1) / 3 * 3 + 1, 1);
      case "year" -> LocalDate.of(year, 1, 1);
      // the first years of a decade, a century, and a millennium, as timestamp_trunc of PostgreSQL computes them
      case "decade" -> LocalDate.of(year > 0 ? year / 10 * 10 : -((8 - (year - 1)) / 10) * 10, 1, 1);
      case "century" -> LocalDate.of(year > 0 ? (year + 99) / 100 * 100 - 99 : -((99 - (year - 1)) / 100) * 100 + 1, 1, 1);
      case "millennium" ->
          LocalDate.of(year > 0 ? (year + 999) / 1000 * 1000 - 999 : -((999 - (year - 1)) / 1000) * 1000 + 1, 1, 1);
      case "timezone", "timezone_hour", "timezone_minute" ->
          throw PostgreSQLEvaluationException.unsupported("unit \"" + field + "\" not supported for type " + type);
      default -> throw new PostgreSQLEvaluationException("22023", "unit \"" + field + "\" not recognized for type " + type);
    };
    return zoned ? SessionTimeZone.instant(start.atStartOfDay()) : start.atStartOfDay();
  }

  /** {@code to_timestamp(seconds)}: the instant that many seconds after 1970-01-01 00:00:00 UTC, to the microsecond. */
  public static OffsetDateTime toTimestamp(final double seconds) {
    if (Double.isNaN(seconds))
      throw new PostgreSQLEvaluationException("22008", "timestamp cannot be NaN");
    if (Double.isInfinite(seconds))
      throw PostgreSQLEvaluationException.unsupported("An infinite timestamp is not supported");
    // the years 1 to 9999: PostgreSQL goes further, and the language does not
    if (seconds < -62_135_596_800d || seconds >= 253_402_300_800d)
      throw PostgreSQLEvaluationException.unsupported("A timestamp before the year 1 or after the year 9999 is not supported");
    final long micros = (long) Math.rint(seconds * 1_000_000d);
    return Instant.EPOCH.plus(micros, ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
  }

  /**
   * {@code date_part(field, date or timestamp)}: the field of {@link #extract} as {@code double precision}, computed as
   * PostgreSQL computes it. PostgreSQL reads a {@code date} here as the {@code timestamp} of its midnight, so the time fields of a
   * date are zero and not an error.
   */
  public static Double datePart(final String field, final Object value) {
    final int infinite = PgInfinity.sign(value);
    if (infinite != 0) {
      final boolean zoned = value instanceof OffsetDateTime;
      final String type = zoned ? "timestamp with time zone" : "timestamp without time zone";
      final String unit = DateUnits.known(DateUnits.read(field, type, true), field, type);
      return infiniteField(unit) ? (Double) (infinite * Double.POSITIVE_INFINITY) : null;
    }
    final BigDecimal exact = extract(field, value instanceof LocalDate date ? date.atStartOfDay() : value);
    return switch (field.toLowerCase(Locale.ROOT)) {
      // whole seconds and the fraction are added as two doubles, which can differ in the last digit from the exact value
      case "second" -> {
        final long micros = exact.movePointRight(6).longValueExact();
        yield micros / 1_000_000L + micros % 1_000_000L / 1_000_000.0;
      }
      case "milliseconds" -> {
        final long micros = exact.movePointRight(3).longValueExact();
        yield micros / 1_000_000L * 1000.0 + micros % 1_000_000L / 1000.0;
      }
      default -> exact.doubleValue();
    };
  }

  /** The fields of the time of a day, which a date has none of. */
  private static final Set<String> TIME_FIELDS = Set.of("hour", "minute", "second", "milliseconds", "microseconds");

  /** The fields that PostgreSQL answers {@code Infinity} or {@code -Infinity} for an infinite date or timestamp. */
  private static boolean infiniteField(final String unit) {
    return switch (unit) {
      case "epoch", "julian", "year", "isoyear", "decade", "century", "millennium" -> true;
      default -> false;
    };
  }

  private static BigDecimal integer(final long value) {
    return BigDecimal.valueOf(value);
  }
}
