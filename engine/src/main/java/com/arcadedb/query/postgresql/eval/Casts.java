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
import com.arcadedb.query.postgresql.catalog.ColumnType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The input and output functions of the types, and the casts between them (chapter 10.3 of the manual and {@code pg_cast}).
 * <ul>
 * <li>{@link #parse(String, PgType)} is the input function: what a string literal or a cast from text becomes. A text that is no
 * value of the type is SQLSTATE {@code 22P02}, a value out of range is {@code 22003}. A date and a timestamp are read as
 * year-month-day only, a timestamp with an optional {@code Z} or offset; a {@code timestamptz} without one is a time of the
 * session ({@link SessionTimeZone}). What another text answers ({@code 22007}, {@code 22008}, or {@code 0A000}) is in
 * {@link DateTimeText}.</li>
 * <li>{@link #toText(Object, PgType)} is the output function, with the spelling PostgreSQL writes: {@code true}, {@code 1e+20},
 * {@code 2026-03-09 10:00:00}, and for a {@code timestamptz} the time of the session with its offset,
 * {@code 2026-03-09 19:00:00+09}.</li>
 * <li>{@link #cast(Object, PgType, PgType, int[])} is an explicit cast {@code x::t}: integers narrow with a range check,
 * {@code numeric} rounds half away from zero to an integer, floating point rounds half to even ({@code rint}), anything goes to
 * text and text goes to anything through the input function. A cast PostgreSQL does not have is {@code 42846}.</li>
 * <li>{@link #fromEngine(Object, PgType)} reads a value of a record or a parameter into the canonical class of a type. A
 * {@code DATE} that the engine hands out as {@link java.util.Date} is its UTC midnight, as the engine stores it.</li>
 * </ul>
 */
public final class Casts {
  private static final Pattern NUMBER    = Pattern.compile("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");
  private static final Pattern DATE      = Pattern.compile("(\\d{1,4})-(\\d{1,2})-(\\d{1,2})");
  /** Year-month-day, a time, and after a time an optional zone: a name of UTC (group 8), or a sign and digits (groups 9, 10). */
  private static final Pattern TIMESTAMP = Pattern.compile(
      "(\\d{1,4})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(?:\\.(\\d+))?)?"
          + "(?:\\s*(?:((?i:zulu|z|utc|uct|ut|gmt))|([+-])(\\d{1,2}:\\d{2}(?::\\d{2})?|\\d{1,4})))?)?");
  /** The most hours of an offset that PostgreSQL reads. */
  private static final int     MAX_OFFSET_HOURS = 15;

  /** The most digits of a second a timestamp keeps: microseconds. */
  static final int MAX_TIMESTAMP_PRECISION = 6;

  /** PostgreSQL counts the microseconds of a timestamp from this instant, and rounds a precision around it. */
  private static final LocalDateTime PG_EPOCH = LocalDateTime.of(2000, 1, 1, 0, 0);

  private static final BigInteger SHORT_MIN = BigInteger.valueOf(Short.MIN_VALUE);
  private static final BigInteger SHORT_MAX = BigInteger.valueOf(Short.MAX_VALUE);
  private static final BigInteger INT_MIN   = BigInteger.valueOf(Integer.MIN_VALUE);
  private static final BigInteger INT_MAX   = BigInteger.valueOf(Integer.MAX_VALUE);
  private static final BigInteger LONG_MIN  = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger LONG_MAX  = BigInteger.valueOf(Long.MAX_VALUE);

  private Casts() {
  }

  // ---- output ----

  /** The text PostgreSQL's output function (and the cast to {@code text}) gives a value. */
  public static String toText(final Object value, final PgType type) {
    switch (type) {
    case BOOL:
      return ((Boolean) value) ? "true" : "false";
    case INT2:
    case INT4:
    case INT8:
      return Long.toString(((Number) value).longValue());
    case NUMERIC:
      return ((BigDecimal) value).toPlainString();
    case FLOAT4: {
      final float number = ((Number) value).floatValue();
      if (Float.isNaN(number) || Float.isInfinite(number) || number == 0.0f)
        return special(number);
      return formatShortest(new BigDecimal(Float.toString(number)), 6);
    }
    case FLOAT8: {
      final double number = ((Number) value).doubleValue();
      if (Double.isNaN(number) || Double.isInfinite(number) || number == 0.0)
        return special(number);
      return formatShortest(new BigDecimal(Double.toString(number)), 15);
    }
    case TEXT:
    case VARCHAR:
    case UNKNOWN:
      return (String) value;
    case BPCHAR:
      // the cast to text, which drops the spaces at the end; what shows the value writes them (PaddedText.toString)
      return ((PaddedText) value).text();
    case UUID:
      return value.toString();
    case JSONPATH:
      return (String) value;
    case VOID:
      return "";
    case ENUM:
      return ((EnumValue) value).label();
    case TIME:
      return formatTime((LocalTime) value);
    case DATE:
      return formatDate((LocalDate) value);
    case TIMESTAMP:
      return formatTimestamp((LocalDateTime) value);
    case TIMESTAMPTZ:
      return formatInstant((OffsetDateTime) value);
    case VECTOR:
      return VectorDistance.toText((float[]) value);
    case JSONB:
      return Jsonb.write(value);
    case JSON:
      return ((Json.Value) value).text();
    case INTERVAL:
      return ((PgInterval) value).toText();
    default:
      throw PostgreSQLEvaluationException.unsupported("The text form of a value of type " + type.displayName()
          + " is not supported");
    }
  }

  private static String special(final double number) {
    if (Double.isNaN(number))
      return "NaN";
    if (Double.isInfinite(number))
      return number > 0 ? "Infinity" : "-Infinity";
    return 1.0 / number < 0 ? "-0" : "0";
  }

  /**
   * The shortest digits that read back as the same number, in the layout of {@code float4out} and {@code float8out}:
   * {@code 1e+20}, {@code 1.5e-07}. {@code plainBelow} is the first decimal exponent that is written with an {@code e}: 6 for
   * {@code real}, 15 for {@code double precision}.
   */
  private static String formatShortest(final BigDecimal value, final int plainBelow) {
    final BigDecimal stripped = value.stripTrailingZeros();
    final String digits = stripped.unscaledValue().abs().toString();
    final int exponent = digits.length() - stripped.scale() - 1;
    if (exponent >= -4 && exponent < plainBelow)
      return stripped.toPlainString();
    final StringBuilder out = new StringBuilder();
    if (stripped.signum() < 0)
      out.append('-');
    out.append(digits.charAt(0));
    if (digits.length() > 1)
      out.append('.').append(digits, 1, digits.length());
    out.append('e').append(exponent < 0 ? '-' : '+');
    final int magnitude = Math.abs(exponent);
    if (magnitude < 10)
      out.append('0');
    return out.append(magnitude).toString();
  }

  /** A date as PostgreSQL writes it: a year before 1 is counted backwards, with {@code BC} after the day (the year 0 is 1 BC). */
  private static String formatDate(final LocalDate value) {
    final int infinite = PgInfinity.sign(value);
    if (infinite != 0)
      return PgInfinity.text(infinite);
    if (value.getYear() >= 1)
      return value.toString();
    return String.format(Locale.ROOT, "%04d-%02d-%02d BC", 1 - value.getYear(), value.getMonthValue(), value.getDayOfMonth());
  }

  /** A {@code time} as PostgreSQL writes it: the seconds, and the microseconds without the zeros at their end. */
  public static String formatTime(final LocalTime value) {
    final StringBuilder out = new StringBuilder(
        String.format(Locale.ROOT, "%02d:%02d:%02d", value.getHour(), value.getMinute(), value.getSecond()));
    final int micros = value.getNano() / 1000;
    if (micros != 0) {
      final String fraction = String.format(Locale.ROOT, "%06d", micros);
      int end = fraction.length();
      while (fraction.charAt(end - 1) == '0')
        --end;
      out.append('.').append(fraction, 0, end);
    }
    return out.toString();
  }

  private static String formatTimestamp(final LocalDateTime value) {
    final int infinite = PgInfinity.sign(value);
    if (infinite != 0)
      return PgInfinity.text(infinite);
    final StringBuilder out = new StringBuilder();
    out.append(value.toLocalDate()).append(' ');
    out.append(String.format(Locale.ROOT, "%02d:%02d:%02d", value.getHour(), value.getMinute(), value.getSecond()));
    final int micros = value.getNano() / 1000;
    if (micros != 0) {
      String fraction = String.format(Locale.ROOT, "%06d", micros);
      int end = fraction.length();
      while (end > 0 && fraction.charAt(end - 1) == '0')
        --end;
      out.append('.').append(fraction, 0, end);
    }
    return out.toString();
  }

  /**
   * A {@code timestamptz} as PostgreSQL writes it: the local time of the session, its offset then, and {@code BC} for a local time
   * before the year 1.
   */
  private static String formatInstant(final OffsetDateTime value) {
    final int infinite = PgInfinity.sign(value);
    if (infinite != 0)
      return PgInfinity.text(infinite);
    final OffsetDateTime shown = SessionTimeZone.shown(value);
    final LocalDateTime local = shown.toLocalDateTime();
    final boolean bc = local.getYear() < 1;
    final String text = formatTimestamp(bc ? local.withYear(1 - local.getYear()) : local);
    final int offset = shown.getOffset().getTotalSeconds();
    // Java writes a year of five digits with a plus sign
    return (text.startsWith("+") ? text.substring(1) : text) + (offset < 0 ? '-' : '+') + SessionTimeZone.offsetDigits(offset)
        + (bc ? " BC" : "");
  }

  // ---- input ----

  /** The input function of {@code type}: a value of its canonical class, or the error PostgreSQL raises. */
  public static Object parse(final String text, final PgType type) {
    switch (type) {
    case BOOL:
      return parseBoolean(text);
    case INT2:
    case INT4:
    case INT8:
      return parseInteger(text, type);
    case NUMERIC:
      return parseNumeric(text);
    case FLOAT4:
    case FLOAT8:
      return parseFloat(text, type);
    case TEXT:
    case VARCHAR:
    case UNKNOWN:
      return text;
    case BPCHAR:
      return PaddedText.of(text, 0);
    case UUID:
      return parseUuid(text);
    case JSONPATH:
      // read once to refuse a text that is no path, with the error of PostgreSQL (fork issue #564), and print it as PostgreSQL does (#612)
      return JsonPath.parse(text).canonical();
    case TIME:
      return parseTime(text);
    case DATE:
      return parseDate(text);
    case TIMESTAMP:
      return parseTimestamp(text);
    case TIMESTAMPTZ:
      return parseInstant(text);
    case VECTOR:
      return VectorDistance.parse(text);
    case JSONB:
      return ValueInput.parseJson(text);
    case JSON:
      return Json.parse(text);
    case BYTEA:
      return ValueInput.parseBytea(text);
    case INTERVAL:
      return PgInterval.parse(text, null);
    default:
      throw PostgreSQLEvaluationException.unsupported("A value of type " + type.displayName() + " cannot be written as a literal");
    }
  }

  /**
   * {@code uuid_in}: 32 hexadecimal digits, with a hyphen after any group of four of them but the last, in braces or not; the
   * canonical form is the 36 characters in lower case.
   */
  private static String parseUuid(final String text) {
    final boolean braces = text.startsWith("{");
    int at = braces ? 1 : 0;
    final StringBuilder out = new StringBuilder(36);
    for (int i = 0; i < 16; i++) {
      if (at + 2 > text.length() || Character.digit(text.charAt(at), 16) < 0 || Character.digit(text.charAt(at + 1), 16) < 0)
        throw PostgreSQLEvaluationException.invalidText(PgType.UUID, text);
      if (i == 4 || i == 6 || i == 8 || i == 10)
        out.append('-');
      out.append(Character.toLowerCase(text.charAt(at))).append(Character.toLowerCase(text.charAt(at + 1)));
      at += 2;
      if (i % 2 == 1 && i < 15 && at < text.length() && text.charAt(at) == '-')
        at++;
    }
    if (braces) {
      if (at >= text.length() || text.charAt(at) != '}')
        throw PostgreSQLEvaluationException.invalidText(PgType.UUID, text);
      at++;
    }
    if (at != text.length())
      throw PostgreSQLEvaluationException.invalidText(PgType.UUID, text);
    return out.toString();
  }

  private static Boolean parseBoolean(final String text) {
    final String s = text.strip().toLowerCase(Locale.ROOT);
    if (!s.isEmpty()) {
      if ("true".startsWith(s) || "yes".startsWith(s) || "1".equals(s) || "on".equals(s))
        return Boolean.TRUE;
      if ("false".startsWith(s) || "no".startsWith(s) || "0".equals(s) || (s.length() > 1 && "off".startsWith(s)))
        return Boolean.FALSE;
    }
    throw PostgreSQLEvaluationException.invalidText(PgType.BOOL, text);
  }

  private static Object parseInteger(final String text, final PgType type) {
    final BigInteger value = integerText(text.strip());
    if (value == null)
      throw PostgreSQLEvaluationException.invalidText(type, text);
    if (!fits(value, type))
      throw PostgreSQLEvaluationException.outOfRange(text, type);
    return integer(value, type);
  }

  /**
   * An integer as the input functions of PostgreSQL read it since version 16: a sign, then decimal digits, or {@code 0x},
   * {@code 0o} or {@code 0b} and digits of that base, with single underscores between the digits and, after a prefix, before the
   * first one.
   *
   * @return the number, {@code null} for a text that is none
   */
  private static BigInteger integerText(final String text) {
    int start = text.startsWith("+") || text.startsWith("-") ? 1 : 0;
    int radix = 10;
    if (text.length() > start + 1 && text.charAt(start) == '0') {
      radix = switch (text.charAt(start + 1)) {
        case 'x', 'X' -> 16;
        case 'o', 'O' -> 8;
        case 'b', 'B' -> 2;
        default -> 10;
      };
      if (radix != 10)
        start += 2;
    }
    final StringBuilder digits = new StringBuilder(text.startsWith("-") ? "-" : "");
    boolean underscore = false;
    boolean digit = false;
    for (int i = start; i < text.length(); i++) {
      final char c = text.charAt(i);
      if (c == '_') {
        // not two in a row, and a decimal number does not begin with one
        if (underscore || radix == 10 && !digit)
          return null;
        underscore = true;
      } else if (c < 128 && Character.digit(c, radix) >= 0) {
        digits.append(c);
        digit = true;
        underscore = false;
      } else
        return null;
    }
    return digit && !underscore ? new BigInteger(digits.toString(), radix) : null;
  }

  private static BigDecimal parseNumeric(final String text) {
    final String stripped = text.strip();
    // an underscore between two digits of a decimal number says nothing
    final String s = stripped.indexOf('_') < 0 ? stripped : stripped.replaceAll("(?<=[0-9])_(?=[0-9])", "");
    if (!NUMBER.matcher(s).matches()) {
      // an integer in base 2, 8 or 16
      final BigInteger integer = integerText(stripped);
      if (integer != null)
        return new BigDecimal(integer);
      final String lower = s.toLowerCase(Locale.ROOT);
      if (lower.equals("nan") || lower.endsWith("infinity") || lower.endsWith("inf"))
        throw PostgreSQLEvaluationException.unsupported("NaN and Infinity are not supported as numeric");
      throw PostgreSQLEvaluationException.invalidText(PgType.NUMERIC, text);
    }
    final BigDecimal value = Numbers.numeric(s);
    return Numbers.normalizeScale(value);
  }

  private static Object parseFloat(final String text, final PgType type) {
    final String s = text.strip();
    final String lower = s.toLowerCase(Locale.ROOT);
    double value;
    if (lower.equals("nan"))
      value = Double.NaN;
    else if (lower.equals("infinity") || lower.equals("+infinity") || lower.equals("inf") || lower.equals("+inf"))
      value = Double.POSITIVE_INFINITY;
    else if (lower.equals("-infinity") || lower.equals("-inf"))
      value = Double.NEGATIVE_INFINITY;
    else {
      if (!NUMBER.matcher(s).matches())
        throw PostgreSQLEvaluationException.invalidText(type, text);
      // out of range: a number that becomes infinity, or zero though a digit before its exponent is none
      final boolean zero = s.split("[eE]", 2)[0].chars().noneMatch(c -> c >= '1' && c <= '9');
      if (type == PgType.FLOAT4) {
        final float narrow = Float.parseFloat(s);
        if (Float.isInfinite(narrow) || narrow == 0.0f && !zero)
          throw PostgreSQLEvaluationException.outOfRange(text, type);
        return narrow;
      }
      value = Double.parseDouble(s);
      if (Double.isInfinite(value) || value == 0.0 && !zero)
        throw PostgreSQLEvaluationException.outOfRange(text, type);
    }
    return type == PgType.FLOAT4 ? (Object) (float) value : (Object) value;
  }

  /**
   * PostgreSQL raises {@code 22003} where a conversion to {@code real} or {@code double precision} gives infinity or zero for a
   * number that is neither.
   */
  private static void checkConverted(final Number value, final double converted) {
    if (value instanceof BigDecimal number) {
      if (Double.isInfinite(converted) || converted == 0.0 && number.signum() != 0)
        throw new PostgreSQLEvaluationException("22003", "value out of range: " + (converted == 0.0 ? "underflow" : "overflow"));
    } else if (Double.isInfinite(converted) && !Double.isInfinite(value.doubleValue()))
      throw new PostgreSQLEvaluationException("22003", "value out of range: overflow");
    else if (converted == 0.0 && value.doubleValue() != 0.0)
      throw new PostgreSQLEvaluationException("22003", "value out of range: underflow");
  }

  private static final Pattern TIME_TEXT = Pattern.compile("(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(?:\\.(\\d+))?)?(?:\\s*(am|pm))?\\s*(?:z|[+-](\\d{1,2})(?::(\\d{2})(?::(\\d{2}))?)?)?");

  /**
   * {@code time_in} for {@code H:MM}, {@code H:MM:SS} and {@code H:MM:SS.ffffff}, with {@code AM} or {@code PM}, a zone after it that is read and ignored (as for a {@code time} PostgreSQL does), and the words
   * {@code now} and {@code allballs}. A fraction is rounded to the microsecond. {@code 24:00:00}, which PostgreSQL holds and a
   * {@link LocalTime} cannot, is {@code 0A000}.
   */
  private static LocalTime parseTime(final String text) {
    final String s = text.strip().toLowerCase(java.util.Locale.ROOT);
    if (s.equals("now"))
      return LocalDateTime.ofInstant(TransactionClock.statementTime(), SessionTimeZone.ofClock()).toLocalTime()
          .truncatedTo(ChronoUnit.MICROS);
    if (s.equals("allballs"))
      return LocalTime.MIDNIGHT;
    final Matcher matcher = TIME_TEXT.matcher(s);
    if (!matcher.matches()) {
      if (!s.isEmpty() && s.chars().anyMatch(Character::isDigit) && s.chars().allMatch(c -> c < 128))
        throw PostgreSQLEvaluationException.unsupported("This form of a time is not supported: \"" + text
            + "\". Write hour:minute, with seconds as 10:11:12 and a fraction after them");
      throw new PostgreSQLEvaluationException("22007", "invalid input syntax for type time: \"" + text + "\"");
    }
    int hour = Integer.parseInt(matcher.group(1));
    final int minute = Integer.parseInt(matcher.group(2));
    final int second = matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3));
    final long micros = matcher.group(4) == null ? 0 : (long) Math.rint(Double.parseDouble("0." + matcher.group(4)) * 1_000_000);
    final String meridian = matcher.group(5);
    if (meridian != null) {
      if (hour > 12) // PostgreSQL 18 takes hour 0 with AM or PM (00:30 AM is 00:30, 00:30 PM is 12:30) and refuses only hours above 12
        throw DateTimeText.outOfRange(text);
      hour = hour % 12 + (meridian.equals("pm") ? 12 : 0);
    }
    // the zone is ignored, but PostgreSQL checks it: at most 15:59:59 from UTC
    if (matcher.group(6) != null && (Integer.parseInt(matcher.group(6)) > 15
        || matcher.group(7) != null && Integer.parseInt(matcher.group(7)) > 59
        || matcher.group(8) != null && Integer.parseInt(matcher.group(8)) > 59))
      throw new PostgreSQLEvaluationException("22009", "time zone displacement out of range: \"" + text + "\"");
    if (hour > 24 || minute > 59 || second > 60 || hour == 24 && (minute > 0 || second > 0 || micros > 0))
      throw DateTimeText.outOfRange(text);
    final long total = ((hour * 60L + minute) * 60 + second) * 1_000_000 + micros;
    if (total >= 86_400_000_000L)
      throw PostgreSQLEvaluationException.unsupported("The time 24:00:00 is not supported by the postgresql language: \"" + text
          + "\". Write a time before 24:00:00, or 23:59:59.999999");
    return LocalTime.ofNanoOfDay(total * 1000);
  }

  /** A time with {@code precision} digits of a second, half away from zero; 24:00:00, which that can give, is {@code 0A000}. */
  static LocalTime roundTime(final LocalTime value, final int precision) {
    if (precision >= MAX_TIMESTAMP_PRECISION)
      return value;
    long unit = 1;
    for (int digit = precision; digit < MAX_TIMESTAMP_PRECISION; digit++)
      unit *= 10;
    final long rounded = (value.toNanoOfDay() / 1000 + unit / 2) / unit * unit;
    if (rounded >= 86_400_000_000L)
      throw PostgreSQLEvaluationException.unsupported("A time that rounds to 24:00:00 is not supported by the postgresql language");
    return LocalTime.ofNanoOfDay(rounded * 1000);
  }

  private static LocalDate parseDate(final String text) {
    final int infinite = PgInfinity.word(text);
    if (infinite != 0)
      return (LocalDate) PgInfinity.of(PgType.DATE, infinite);
    final LocalDateTime special = relative(text);
    if (special != null)
      return special.toLocalDate();
    final Matcher matcher = DATE.matcher(text.strip());
    if (matcher.matches())
      return day(matcher, text);
    // PostgreSQL reads a time and a zone after the day, and drops both
    final Matcher time = timestampText(text, PgType.DATE);
    offsetSeconds(time, text);
    localTime(time, text);
    return day(time, text);
  }

  /**
   * The day of the first three groups. A first field of three or four digits is the year. A shorter one is the month, as
   * PostgreSQL reads it with its default {@code DateStyle}, {@code ISO, MDY}: month, day, and a year of one or two digits,
   * which is one of 1970 to 2069 (fork issue #193).
   */
  private static LocalDate day(final Matcher matcher, final String text) {
    final boolean monthFirst = matcher.group(1).length() <= 2;
    int year = Integer.parseInt(matcher.group(monthFirst ? 3 : 1));
    if (monthFirst)
      year += year < 70 ? 2000 : 1900;
    // PostgreSQL has no year 0: 1 BC comes before the year 1
    if (year == 0)
      throw DateTimeText.outOfRange(text);
    try {
      return LocalDate.of(year, Integer.parseInt(matcher.group(monthFirst ? 1 : 2)),
          Integer.parseInt(matcher.group(monthFirst ? 2 : 3)));
    } catch (final DateTimeException e) {
      throw DateTimeText.outOfRange(text);
    }
  }

  /** A {@code timestamp}: PostgreSQL reads a time zone after it, and ignores it. */
  private static LocalDateTime parseTimestamp(final String text) {
    final int infinite = PgInfinity.word(text);
    if (infinite != 0)
      return (LocalDateTime) PgInfinity.of(PgType.TIMESTAMP, infinite);
    final LocalDateTime special = relative(text);
    if (special != null)
      return special;
    final Matcher matcher = timestampText(text, PgType.TIMESTAMP);
    // an offset that PostgreSQL does not read is an error here too
    offsetSeconds(matcher, text);
    final LocalDateTime time = localTime(matcher, text);
    // the last midnight and the last second of the year 9999
    if (time.getYear() > 9999)
      throw DateTimeText.unread(text, PgType.TIMESTAMP);
    return time;
  }

  /**
   * A {@code timestamptz}: with a zone, the time less its offset; without one, a local time of the session (see
   * {@link SessionTimeZone#instant}).
   */
  private static OffsetDateTime parseInstant(final String text) {
    final int infinite = PgInfinity.word(text);
    if (infinite != 0)
      return (OffsetDateTime) PgInfinity.of(PgType.TIMESTAMPTZ, infinite);
    if (relative(text) != null)
      return relativeInstant(text);
    final Matcher matcher = timestampText(text, PgType.TIMESTAMPTZ);
    final int offset = offsetSeconds(matcher, text);
    final LocalDateTime written = localTime(matcher, text);
    final boolean zoned = matcher.group(8) != null || matcher.group(9) != null;
    final OffsetDateTime instant = zoned ? instant(written.minusSeconds(offset)) : SessionTimeZone.instant(written);
    return inRange(instant, text);
  }

  /**
   * The input words {@code now}, {@code today}, {@code tomorrow}, {@code yesterday} and {@code epoch} of a {@code date}, a
   * {@code timestamp} or a {@code timestamptz} as a time of the session, {@code null} for any other text. {@code now} is the time
   * of the transaction, as {@code now()} (see {@link TransactionClock}), the three days are midnight of the session's day, and
   * {@code epoch} is 1970-01-01 00:00:00.
   */
  private static LocalDateTime relative(final String text) {
    final String word = text.strip().toLowerCase(java.util.Locale.ROOT);
    switch (word) {
    case "epoch":
      return LocalDateTime.of(1970, 1, 1, 0, 0);
    case "now":
      return LocalDateTime.ofInstant(TransactionClock.statementTime(), SessionTimeZone.ofClock());
    case "today":
      return LocalDateTime.ofInstant(TransactionClock.statementTime(), SessionTimeZone.ofClock()).toLocalDate().atStartOfDay();
    case "tomorrow":
      return LocalDateTime.ofInstant(TransactionClock.statementTime(), SessionTimeZone.ofClock()).toLocalDate().plusDays(1)
          .atStartOfDay();
    case "yesterday":
      return LocalDateTime.ofInstant(TransactionClock.statementTime(), SessionTimeZone.ofClock()).toLocalDate().minusDays(1)
          .atStartOfDay();
    default:
      return null;
    }
  }

  /** {@link #relative} for a {@code timestamptz}: {@code now} and {@code epoch} are instants, the days midnights of the session. */
  private static OffsetDateTime relativeInstant(final String text) {
    final String word = text.strip().toLowerCase(java.util.Locale.ROOT);
    if (word.equals("now"))
      return instant(LocalDateTime.ofInstant(TransactionClock.statementTime(), ZoneOffset.UTC));
    if (word.equals("epoch"))
      return instant(relative(word));
    return instantOfLocal(LocalDateTime.ofInstant(TransactionClock.statementTime(), SessionTimeZone.ofInstants()).toLocalDate()
        .plusDays(word.equals("tomorrow") ? 1 : word.equals("yesterday") ? -1 : 0).atStartOfDay());
  }

  /** The instant of a time in UTC, the one class a {@code timestamptz} has. */
  static OffsetDateTime instant(final LocalDateTime utc) {
    return utc.atOffset(ZoneOffset.UTC);
  }

  /** The instant of a local time of the session, which a cast of a {@code date} or a {@code timestamp} gives. */
  private static OffsetDateTime instantOfLocal(final LocalDateTime local) {
    return inRange(SessionTimeZone.instant(local), formatTimestamp(local));
  }

  /** {@code instant}, which has to be of the years that the language holds. */
  private static OffsetDateTime inRange(final OffsetDateTime instant, final String text) {
    if (instant.getYear() < 1 || instant.getYear() > 9999)
      throw PostgreSQLEvaluationException.unsupported("A timestamp with time zone that is before the year 1 or after the year"
          + " 9999 in UTC is not supported: \"" + text + "\". Write a later or an earlier time");
    return instant;
  }

  private static Matcher timestampText(final String text, final PgType type) {
    final Matcher matcher = TIMESTAMP.matcher(text.strip());
    if (!matcher.matches())
      throw DateTimeText.unread(text, type);
    return matcher;
  }

  /** The seconds east of UTC of the zone of a timestamp text, 0 for none. */
  private static int offsetSeconds(final Matcher matcher, final String text) {
    if (matcher.group(9) == null)
      return 0;
    final String[] parts = matcher.group(10).split(":");
    int hours = Integer.parseInt(parts[0]);
    int minutes = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
    final int seconds = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
    // three or four digits with no colon are hours and minutes: +0530
    if (parts.length == 1 && parts[0].length() > 2) {
      minutes = hours % 100;
      hours /= 100;
    }
    if (hours > MAX_OFFSET_HOURS || minutes > 59 || seconds > 59)
      throw new PostgreSQLEvaluationException("22009", "time zone displacement out of range: \"" + text + "\"");
    final int total = hours * 3600 + minutes * 60 + seconds;
    return "-".equals(matcher.group(9)) ? -total : total;
  }

  private static LocalDateTime localTime(final Matcher matcher, final String text) {
    final LocalDate day = day(matcher, text);
    try {
      final int hour = matcher.group(4) == null ? 0 : Integer.parseInt(matcher.group(4));
      final int minute = matcher.group(5) == null ? 0 : Integer.parseInt(matcher.group(5));
      final int second = matcher.group(6) == null ? 0 : Integer.parseInt(matcher.group(6));
      // timestamps have a precision of microseconds: further digits are rounded, as ParseFractionalSecond does (rint)
      final long micros = matcher.group(7) == null ? 0 : (long) Math.rint(Double.parseDouble("0." + matcher.group(7)) * 1_000_000);
      // PostgreSQL also reads 24:00:00, midnight of the next day, and the second 60, which is the next minute
      final LocalDateTime time = hour == 24 && minute == 0 && second == 0 && micros == 0 ? day.plusDays(1).atStartOfDay()
          : second == 60 && micros == 0 ? day.atTime(hour, minute).plusMinutes(1) : day.atTime(hour, minute, second);
      return time.plus(micros, ChronoUnit.MICROS);
    } catch (final DateTimeException e) {
      throw DateTimeText.outOfRange(text);
    }
  }

  // ---- casts ----

  /**
   * An explicit cast.
   *
   * @param value  the value, {@code null} for SQL {@code NULL}
   * @param from   the type of the value; {@link PgType#UNKNOWN} for a string literal
   * @param to     the target type
   * @param typmod the type modifiers of the target, {@code null} for none: {@code {precision, scale}} for {@code numeric}, the
   *               length for {@code varchar} and {@code bpchar}, the precision for {@code timestamp}, the dimensions for {@code vector}
   */
  public static Object cast(final Object value, final PgType from, final PgType to, final int[] typmod) {
    if (value == null)
      return null;
    if (from == to)
      return applyModifier(value, to, typmod);
    if (from == PgType.BPCHAR)
      // the cast to a text drops the spaces, and the input function of any other type reads the value as it is shown
      return cast(to.isString() ? ((PaddedText) value).text() : value.toString(), PgType.TEXT, to, typmod);
    if (to == PgType.BPCHAR)
      return applyModifier(PaddedText.of(from.isString() || from == PgType.UNKNOWN ? (String) value : toText(value, from), 0), to, typmod);
    if (to.isString())
      return applyModifier(from.isString() || from == PgType.UNKNOWN ? value : toText(value, from), to, typmod);
    if (from.isString() || from == PgType.UNKNOWN)
      return applyModifier(parse((String) value, to), to, typmod);
    if (from == PgType.JSONB && (to == PgType.BOOL || to.isNumber()))
      return Jsonb.cast(value, to, typmod);
    if (from == PgType.JSONB && to == PgType.JSON)
      return new Json.Value(Jsonb.write(value));
    if (from == PgType.JSON && to == PgType.JSONB)
      return ValueInput.parseJson(((Json.Value) value).text());

    if ((to == PgType.DATE || to == PgType.TIMESTAMP || to == PgType.TIMESTAMPTZ) && from.isDateTime() && PgInfinity.isInfinite(value))
      return PgInfinity.of(to, PgInfinity.sign(value));
    if (to == PgType.TIME && from.isDateTime() && PgInfinity.isInfinite(value))
      // as timestamp_time and timestamptz_time of PostgreSQL: no time of day
      return null;
    switch (to) {
    case BOOL:
      if (from == PgType.INT4)
        return ((Integer) value) != 0;
      break;
    case INT2:
    case INT4:
    case INT8:
      if (from.isNumber())
        return toInteger(value, from, to);
      if (from == PgType.BOOL && to == PgType.INT4)
        return ((Boolean) value) ? 1 : 0;
      break;
    case NUMERIC:
      if (from.isNumber())
        return applyModifier(Numbers.toBigDecimal(value), to, typmod);
      break;
    case FLOAT4:
      if (from.isNumber()) {
        final float narrow = ((Number) value).floatValue();
        checkConverted((Number) value, narrow);
        return narrow;
      }
      break;
    case FLOAT8:
      if (from.isNumber()) {
        final double wide = ((Number) value).doubleValue();
        checkConverted((Number) value, wide);
        return wide;
      }
      break;
    case TIME:
      if (from == PgType.TIMESTAMP)
        return applyModifier(((LocalDateTime) value).toLocalTime(), to, typmod);
      if (from == PgType.TIMESTAMPTZ)
        return applyModifier(SessionTimeZone.shown((OffsetDateTime) value).toLocalTime(), to, typmod);
      break;
    case DATE:
      if (from == PgType.TIMESTAMP)
        return ((LocalDateTime) value).toLocalDate();
      if (from == PgType.TIMESTAMPTZ)
        return SessionTimeZone.shown((OffsetDateTime) value).toLocalDate();
      break;
    case TIMESTAMP:
      if (from == PgType.DATE)
        return ((LocalDate) value).atStartOfDay();
      if (from == PgType.TIMESTAMPTZ)
        return applyModifier(SessionTimeZone.shown((OffsetDateTime) value).toLocalDateTime(), to, typmod);
      break;
    case TIMESTAMPTZ:
      if (from == PgType.DATE)
        return instantOfLocal(((LocalDate) value).atStartOfDay());
      if (from == PgType.TIMESTAMP)
        return applyModifier(instantOfLocal((LocalDateTime) value), to, typmod);
      break;
    case VECTOR:
      if (from == PgType.ARRAY)
        return applyModifier(ValueInput.toVector(value), to, typmod);
      break;
    default:
      break;
    }
    throw new PostgreSQLEvaluationException("42846", "cannot cast type " + from.displayName() + " to " + to.displayName());
  }

  private static Object toInteger(final Object value, final PgType from, final PgType to) {
    final BigInteger result;
    if (from.isInteger())
      result = BigInteger.valueOf(((Number) value).longValue());
    else if (from == PgType.NUMERIC)
      result = ((BigDecimal) value).setScale(0, RoundingMode.HALF_UP).toBigInteger();
    else {
      final double number = ((Number) value).doubleValue();
      if (Double.isNaN(number) || Double.isInfinite(number))
        throw PostgreSQLEvaluationException.outOfRange(to);
      result = new BigDecimal(Math.rint(number)).toBigInteger();
    }
    if (!fits(result, to))
      throw PostgreSQLEvaluationException.outOfRange(to);
    return integer(result, to);
  }

  private static Object applyModifier(final Object value, final PgType type, final int[] typmod) {
    if (typmod == null || value == null || PgInfinity.isInfinite(value))
      return value;
    if (type == PgType.NUMERIC && typmod.length >= 1) {
      final int precision = typmod[0];
      final int scale = typmod.length > 1 ? typmod[1] : 0;
      final BigDecimal rounded = ((BigDecimal) value).setScale(scale, RoundingMode.HALF_UP);
      if (rounded.signum() != 0 && rounded.precision() - rounded.scale() > precision - scale)
        throw new PostgreSQLEvaluationException("22003", "numeric field overflow. A field with precision " + precision + ", scale "
            + scale + " must round to an absolute value less than 10^" + (precision - scale));
      // a negative scale rounds left of the point, and the result has no digits after it
      return rounded.scale() < 0 ? rounded.setScale(0) : rounded;
    }
    if (type == PgType.TIME && typmod.length >= 1)
      return roundTime((LocalTime) value, typmod[0]);
    if (type == PgType.TIMESTAMP && typmod.length >= 1)
      return roundTimestamp((LocalDateTime) value, typmod[0]);
    if (type == PgType.TIMESTAMPTZ && typmod.length >= 1)
      return instant(roundTimestamp(((OffsetDateTime) value).toLocalDateTime(), typmod[0]));
    if (type == PgType.VECTOR && typmod.length >= 1 && ((float[]) value).length != typmod[0])
      throw new PostgreSQLEvaluationException("22000", "expected " + typmod[0] + " dimensions, not " + ((float[]) value).length);
    if (type == PgType.BPCHAR && typmod.length >= 1)
      return ((PaddedText) value).cast(typmod[0]);
    if (type == PgType.VARCHAR && typmod.length >= 1) {
      final String text = (String) value;
      if (text.codePointCount(0, text.length()) > typmod[0])
        return text.substring(0, text.offsetByCodePoints(0, typmod[0]));
    }
    return value;
  }

  /**
   * A timestamp with {@code precision} digits of a second, as {@code AdjustTimestampForTypmod} rounds it: half away from zero
   * on the microseconds counted from 2000-01-01, so a half goes to the later instant after that date and to the earlier one
   * before it.
   */
  static LocalDateTime roundTimestamp(final LocalDateTime value, final int precision) {
    if (precision >= MAX_TIMESTAMP_PRECISION)
      return value;
    long unit = 1;
    for (int digit = precision; digit < MAX_TIMESTAMP_PRECISION; digit++)
      unit *= 10;
    final long micros = ChronoUnit.MICROS.between(PG_EPOCH, value);
    final long rounded = (Math.abs(micros) + unit / 2) / unit * unit;
    return PG_EPOCH.plus(micros < 0 ? -rounded : rounded, ChronoUnit.MICROS);
  }

  private static boolean fits(final BigInteger value, final PgType type) {
    switch (type) {
    case INT2:
      return value.compareTo(SHORT_MIN) >= 0 && value.compareTo(SHORT_MAX) <= 0;
    case INT4:
      return value.compareTo(INT_MIN) >= 0 && value.compareTo(INT_MAX) <= 0;
    default:
      return value.compareTo(LONG_MIN) >= 0 && value.compareTo(LONG_MAX) <= 0;
    }
  }

  private static Object integer(final BigInteger value, final PgType type) {
    switch (type) {
    case INT2:
      return value.shortValue();
    case INT4:
      return value.intValue();
    default:
      return value.longValue();
    }
  }

  // ---- values of records and parameters ----

  /**
   * A value of a column of a record, as {@link #fromEngine} reads it into {@code type}, the type of {@code column}. The elements of
   * a {@code date[]} and of a {@code timestamp[]} are read into the canonical class of the element type too, whatever date class the
   * record holds them in.
   */
  public static Object fromColumn(final Object raw, final ColumnType column, final PgType type) {
    if (raw instanceof List<?> list && (column == ColumnType.DATE_ARRAY || column == ColumnType.TIMESTAMP_ARRAY)) {
      final PgType element = PgType.of(column.elementType());
      final List<Object> out = new ArrayList<>(list.size());
      for (final Object item : list)
        out.add(fromEngine(item, element));
      return out;
    }
    return fromEngine(raw, type);
  }

  /**
   * A value of a record, a parameter or an aggregate in the canonical class of {@code type}. A type that no operator takes
   * ({@code bytea}, arrays) keeps the value as the engine holds it, and so does a {@code jsonb} object or array ({@link Jsonb}).
   */
  public static Object fromEngine(final Object raw, final PgType type) {
    if (raw == null)
      return null;
    switch (type) {
    case BOOL:
      if (raw instanceof Boolean)
        return raw;
      if (raw instanceof Number number)
        return number.intValue() != 0;
      return parseBoolean(raw.toString());
    case INT2:
      return raw instanceof Number number ? (Object) number.shortValue() : parse(raw.toString(), type);
    case INT4:
      return raw instanceof Number number ? (Object) number.intValue() : parse(raw.toString(), type);
    case INT8:
      return raw instanceof Number number ? (Object) number.longValue() : parse(raw.toString(), type);
    case NUMERIC:
      return Numbers.normalizeScale(raw instanceof Number || raw instanceof BigDecimal ? Numbers.toBigDecimal(raw)
          : parseNumeric(raw.toString()));
    case FLOAT4:
      return raw instanceof Number number ? (Object) number.floatValue() : parse(raw.toString(), type);
    case FLOAT8:
      return raw instanceof Number number ? (Object) number.doubleValue() : parse(raw.toString(), type);
    case TEXT:
    case VARCHAR:
    case UNKNOWN:
      return raw.toString();
    case BPCHAR:
      return raw instanceof PaddedText ? raw : PaddedText.of(raw.toString(), 0);
    case JSONPATH:
      return JsonPath.parseStored(raw.toString()).canonical();
    case UUID:
      // what another language wrote into the property was checked against its pattern
      return raw instanceof java.util.UUID ? raw.toString() : parseUuid(raw.toString());
    case INTERVAL:
      // a column holds the text that interval_out writes
      return raw instanceof PgInterval interval ? interval : PgInterval.parse(raw.toString(), null);
    case TIME:
      // a time has the microseconds that a write keeps
      return raw instanceof LocalTime time ? time.truncatedTo(ChronoUnit.MICROS) : parseTime(raw.toString());
    case DATE:
      return toDate(raw);
    case TIMESTAMP:
      return toTimestamp(raw);
    case TIMESTAMPTZ:
      if (raw instanceof String text)
        return parseInstant(text);
      // a date is midnight of the session, and a time that a record holds without a zone is one in UTC
      return raw instanceof LocalDate date ? instantOfLocal(date.atStartOfDay()) : instant(toTimestamp(raw));
    case VECTOR:
      return VectorDistance.fromEngine(raw);
    case JSONB:
      if (raw instanceof JsonbText sent)
        return ValueInput.parseJson(sent.text());
      if (raw instanceof com.arcadedb.serializer.json.JSONObject object)
        return object.toMap();
      if (raw instanceof com.arcadedb.serializer.json.JSONArray array)
        return array.toList();
      return raw instanceof String || raw instanceof Number || raw instanceof Boolean
          || raw == com.arcadedb.serializer.json.JSONObject.NULL ? Jsonb.wrap(raw) : raw;
    case JSON:
      if (raw instanceof JsonbText sent)
        return Json.parse(sent.text());
      return raw instanceof String text ? Json.parse(text) : raw;
    case ARRAY:
      return raw instanceof com.arcadedb.serializer.json.JSONArray array ? array.toList() : raw;
    default:
      return raw;
    }
  }

  private static LocalDate toDate(final Object raw) {
    if (raw instanceof LocalDate date)
      return date;
    if (raw instanceof java.sql.Date date)
      return date.toLocalDate();
    if (raw instanceof Date date)
      return Instant.ofEpochMilli(date.getTime()).atZone(ZoneOffset.UTC).toLocalDate();
    return toTimestamp(raw).toLocalDate();
  }

  private static LocalDateTime toTimestamp(final Object raw) {
    if (raw instanceof LocalDateTime timestamp)
      return timestamp;
    if (raw instanceof LocalDate date)
      return date.atStartOfDay();
    // a java.sql.Timestamp has a fraction that its milliseconds do not say
    if (raw instanceof Timestamp timestamp)
      return LocalDateTime.ofInstant(timestamp.toInstant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    if (raw instanceof Date date)
      return Instant.ofEpochMilli(date.getTime()).atZone(ZoneOffset.UTC).toLocalDateTime();
    if (raw instanceof Instant instant)
      return instant.atZone(ZoneOffset.UTC).toLocalDateTime();
    if (raw instanceof ZonedDateTime zoned)
      return zoned.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    if (raw instanceof OffsetDateTime offset)
      return offset.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    if (raw instanceof Number number)
      return Instant.ofEpochMilli(number.longValue()).atZone(ZoneOffset.UTC).toLocalDateTime();
    return parseTimestamp(raw.toString());
  }
}
