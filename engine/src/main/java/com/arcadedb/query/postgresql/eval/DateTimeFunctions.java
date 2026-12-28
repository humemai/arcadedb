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
import com.arcadedb.query.postgresql.TimeZoneSetting;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The date and time functions that build or convert a value: {@code make_date}, {@code make_timestamp}, {@code make_timestamptz},
 * {@code age}, {@code date_bin}, {@code AT TIME ZONE}, and {@code to_date} and {@code to_timestamp} with a format (fork issue
 * #480). Each follows the C function of PostgreSQL 18 of the same name.
 */
final class DateTimeFunctions {
  private static final Pattern NUMBER = Pattern.compile("[+-]?[0-9]+(\\.[0-9]*)?|[+-]?\\.[0-9]+");

  private DateTimeFunctions() {
  }

  private static PostgreSQLEvaluationException dateOutOfRange(final String text) {
    return new PostgreSQLEvaluationException("22008", "date field value out of range: " + text);
  }

  private static LocalDate checkedDate(final int year, final int month, final int day) {
    if (year == 0 || month < 1 || month > 12 || day < 1 || day > 31)
      throw dateOutOfRange(year + "-" + month + "-" + day);
    if (year < 0)
      throw PostgreSQLEvaluationException.unsupported("A date before the year 1 (BC) is not supported by the postgresql language. Hint: Use a date from the year 1 on");
    if (year > 9999)
      throw PostgreSQLEvaluationException.unsupported("A date after the year 9999 is not supported by the postgresql language. Hint: Use a date up to the year 9999");
    try {
      return LocalDate.of(year, month, day);
    } catch (final DateTimeException e) {
      throw dateOutOfRange(year + "-" + month + "-" + day);
    }
  }

  static LocalDate makeDate(final int year, final int month, final int day) {
    return checkedDate(year, month, day);
  }

  static LocalDateTime makeTimestamp(final int year, final int month, final int day, final int hour, final int minute,
      final double seconds) {
    final LocalDate date = checkedDate(year, month, day);
    final double micros = Math.rint(seconds * 1_000_000d);
    if (hour < 0 || minute < 0 || minute > 59 || Double.isNaN(seconds) || seconds < 0 || hour > 24 || hour == 24 && (minute != 0
        || micros != 0) || micros >= 60_000_000d)
      throw new PostgreSQLEvaluationException("22008", "time field value out of range: " + hour + ":"
          + String.format(Locale.ROOT, "%02d", minute) + ":" + (seconds == Math.floor(seconds) && seconds >= 0 && seconds < 100
          ? String.format(Locale.ROOT, "%02d", (long) seconds) : java.math.BigDecimal.valueOf(seconds).stripTrailingZeros().toPlainString()));
    return date.atStartOfDay().plusHours(hour).plusMinutes(minute).plus((long) micros, ChronoUnit.MICROS);
  }

  /** The zone of {@code AT TIME ZONE} and {@code make_timestamptz}: a name or a POSIX offset, not a number of hours. */
  static ZoneId zone(final String name) {
    if (NUMBER.matcher(name.strip()).matches())
      throw new PostgreSQLEvaluationException("22023", "time zone \"" + name + "\" not recognized");
    try {
      return TimeZoneSetting.read(name).zone();
    } catch (final PostgreSQLEvaluationException e) {
      throw new PostgreSQLEvaluationException("22023", "time zone \"" + name + "\" not recognized");
    }
  }

  static ZoneId zone(final PgInterval interval) {
    if (interval.months() != 0 || interval.days() != 0)
      throw new PostgreSQLEvaluationException("22023", "interval time zone \"" + interval.toText()
          + "\" must not include months or days");
    return ZoneOffset.ofTotalSeconds((int) (interval.micros() / 1_000_000L));
  }

  /** The instant of a local time in a zone: a time that the clocks skip takes the offset from before, a repeated one from after. */
  static OffsetDateTime instant(final LocalDateTime local, final ZoneId zone) {
    final ZoneRules rules = zone.getRules();
    final ZoneOffsetTransition change = rules.getTransition(local);
    final ZoneOffset offset = change == null ? rules.getOffset(local)
        : change.isGap() ? change.getOffsetBefore() : change.getOffsetAfter();
    return local.atOffset(offset).withOffsetSameInstant(ZoneOffset.UTC);
  }

  /** {@code timestamp AT TIME ZONE zone} (a timestamptz) and {@code timestamptz AT TIME ZONE zone} (a timestamp). */
  static Object atTimeZone(final Object value, final ZoneId zone) {
    // an infinity is the same in every zone, and the other type
    if (value instanceof LocalDateTime local && PgInfinity.isInfinite(local))
      return PgInfinity.of(PgType.TIMESTAMPTZ, PgInfinity.sign(local));
    if (value instanceof OffsetDateTime instant && PgInfinity.isInfinite(instant))
      return PgInfinity.of(PgType.TIMESTAMP, PgInfinity.sign(instant));
    if (value instanceof LocalDateTime local)
      return instant(local, zone);
    return ((OffsetDateTime) value).atZoneSameInstant(zone).toLocalDateTime();
  }

  /** {@code make_timestamptz}: the local time in the zone of the call, else the one of the session. */
  static OffsetDateTime makeTimestamptz(final LocalDateTime local, final ZoneId zone) {
    return instant(local, zone);
  }

  /** {@code age(later, earlier)} of two timestamps, as {@code timestamp_age}: the symbolic difference in years, months and days. */
  static PgInterval age(final LocalDateTime t1, final LocalDateTime t2) {
    final boolean flip = t1.isBefore(t2);
    long micro = t1.getNano() / 1000L - t2.getNano() / 1000L;
    long sec = t1.getSecond() - t2.getSecond();
    long min = t1.getMinute() - t2.getMinute();
    long hour = t1.getHour() - t2.getHour();
    long day = t1.getDayOfMonth() - t2.getDayOfMonth();
    long month = t1.getMonthValue() - t2.getMonthValue();
    long year = t1.getYear() - t2.getYear();
    if (flip) {
      micro = -micro;
      sec = -sec;
      min = -min;
      hour = -hour;
      day = -day;
      month = -month;
      year = -year;
    }
    while (micro < 0) {
      micro += 1_000_000L;
      sec--;
    }
    while (sec < 0) {
      sec += 60;
      min--;
    }
    while (min < 0) {
      min += 60;
      hour--;
    }
    while (hour < 0) {
      hour += 24;
      day--;
    }
    while (day < 0) {
      final LocalDateTime base = flip ? t1 : t2;
      day += base.toLocalDate().lengthOfMonth();
      month--;
    }
    while (month < 0) {
      month += 12;
      year--;
    }
    if (flip) {
      micro = -micro;
      sec = -sec;
      min = -min;
      hour = -hour;
      day = -day;
      month = -month;
      year = -year;
    }
    try {
      return new PgInterval(Math.toIntExact(year * 12 + month), (int) day, ((hour * 60 + min) * 60 + sec) * 1_000_000L + micro);
    } catch (final ArithmeticException e) {
      throw new PostgreSQLEvaluationException("22008", "interval out of range");
    }
  }

  /** {@code date_bin(stride, source, origin)} of timestamps. */
  static LocalDateTime dateBin(final PgInterval stride, final LocalDateTime source, final LocalDateTime origin) {
    if (stride.months() != 0)
      throw PostgreSQLEvaluationException.unsupported("timestamps cannot be binned into intervals containing months or years. Hint: Use a stride in days or less");
    final long step;
    try {
      step = Math.addExact(Math.multiplyExact((long) stride.days(), 86_400_000_000L), stride.micros());
    } catch (final ArithmeticException e) {
      throw new PostgreSQLEvaluationException("22008", "interval out of range");
    }
    if (step <= 0)
      throw new PostgreSQLEvaluationException("22008", "stride must be greater than zero");
    final long delta = ChronoUnit.MICROS.between(origin, source);
    return origin.plus(Math.floorDiv(delta, step) * step, ChronoUnit.MICROS);
  }

  // ---- to_date and to_timestamp with a format ----

  private static final String[] MONTHS = { "january", "february", "march", "april", "may", "june", "july", "august", "september",
      "october", "november", "december" };

  /** PostgreSQL's {@code is_separator_char}: a printable ASCII character that is no letter and no digit. */
  private static boolean isSeparator(final char c) {
    return c > 0x20 && c < 0x7F && !Character.isLetterOrDigit(c);
  }

  /**
   * PostgreSQL's {@code from_char_set_int}: a field that an earlier pattern set to a value other than 0 and that a later pattern
   * sets to another value is {@code 22007}, named by the pattern as written ({@code Mon}, not {@code MON}).
   */
  private static int conflict(final Map<String, Integer> given, final String field, final int value, final String written) {
    final Integer before = given.get(field);
    if (before != null && before != 0 && before != value)
      throw new PostgreSQLEvaluationException("22007", "conflicting values for \"" + written + "\" field in formatting string. Hint: This value contradicts a previous setting for the same field type.");
    given.put(field, value);
    return value;
  }

  /**
   * Reads {@code text} by {@code format} as {@code to_timestamp} does for the patterns {@code YYYY}, {@code YY}, {@code MM},
   * {@code DD}, {@code HH}, {@code HH12}, {@code HH24}, {@code MI}, {@code SS}, {@code SSSS}, {@code SSSSS}, {@code MS}, {@code US}, {@code AM}, {@code PM},
   * {@code MON}, and {@code MONTH}. Any other pattern is {@code 0A000}.
   */
  static LocalDateTime parse(final String text, final String format) {
    int year = 0;
    int month = 1;
    int day = 1;
    int hour = 0;
    int minute = 0;
    int second = 0;
    long micros = 0;
    boolean twelve = false;
    int pm = -1;
    boolean yearSet = false;
    long secondsOfDay = -1;
    int in = 0;
    int f = 0;
    // how many spaces the last skip took beyond the separators of the format, as in DCH_from_char of PostgreSQL
    int extraSkip = 0;
    final String upper = format.toUpperCase(Locale.ROOT);
    final Map<String, Integer> given = new HashMap<>();
    // the white space before the first node of the format is skipped, whatever the node is
    while (in < text.length() && Character.isWhitespace(text.charAt(in))) {
      in++;
      extraSkip++;
    }
    while (f < format.length()) {
      final String rest = upper.substring(f);
      final String pattern = patternAt(rest);
      final String written = pattern == null ? null : format.substring(f, f + pattern.length());
      if (pattern == null) {
        final char c = format.charAt(f);
        if (c == '"') {
          final int close = format.indexOf('"', f + 1);
          final String literal = close < 0 ? format.substring(f + 1) : format.substring(f + 1, close);
          for (int i = 0; i < literal.length(); i++)
            if (extraSkip > 0)
              extraSkip--;
            else
              in++;
          f = close < 0 ? format.length() : close + 1;
          continue;
        }
        if (Character.isLetter(c))
          throw PostgreSQLEvaluationException.unsupported("The pattern \"" + format.substring(f) + "\" of to_date and to_timestamp is not"
              + " supported by the postgresql language. Hint: Use YYYY, YY, MM, MON, MONTH, DD, HH, HH12, HH24, MI, SS, SSSS, MS, US, AM or PM");
        if (Character.isWhitespace(c) || isSeparator(c)) {
          // a space or a separator of the format takes one of the text, and never a letter or a digit
          extraSkip--;
          if (in < text.length() && (Character.isWhitespace(text.charAt(in)) || isSeparator(text.charAt(in)))) {
            in++;
            extraSkip++;
          }
        } else if (extraSkip > 0)
          extraSkip--;
        else
          in++;
        f++;
        continue;
      }
      f += pattern.length();
      while (in < text.length() && Character.isWhitespace(text.charAt(in)))
        in++;
      extraSkip = 0;
      switch (pattern) {
      case "AM", "PM", "A.M.", "P.M." -> {
        final int len = pattern.length();
        if (in + len > text.length())
          throw invalidValue(text.substring(Math.min(in, text.length())), pattern, "AM/PM");
        final String got = text.substring(in, in + len).toUpperCase(Locale.ROOT);
        if (got.equals("AM") || got.equals("A.M."))
          pm = 0;
        else if (got.equals("PM") || got.equals("P.M."))
          pm = 1;
        else
          throw invalidValue(text.substring(in), pattern, "AM/PM");
        in += len;
      }
      case "MONTH", "MON" -> {
        int found = -1;
        int length = 0;
        final String lower = text.substring(in).toLowerCase(Locale.ROOT);
        for (int m = 0; m < 12 && found < 0; m++) {
          if (pattern.equals("MONTH") && lower.startsWith(MONTHS[m])) {
            found = m;
            length = MONTHS[m].length();
          } else if (lower.startsWith(MONTHS[m].substring(0, 3))) {
            found = m;
            length = 3;
          }
        }
        if (found < 0)
          throw invalidValue(text.substring(in), pattern, "month name");
        month = conflict(given, "mm", found + 1, written);
        in += length;
      }
      default -> {
        final int max = switch (pattern) {
          case "YYYY" -> 4;
          case "US" -> 6;
          case "SSSS", "SSSSS" -> 5;
          case "MS" -> 3;
          default -> 2;
        };
        int end = in;
        if (end < text.length() && (text.charAt(end) == '-' || text.charAt(end) == '+') && pattern.equals("YYYY"))
          end++;
        final int digitsStart = end;
        while (end < text.length() && end - digitsStart < max && Character.isDigit(text.charAt(end)))
          end++;
        if (end == digitsStart)
          throw invalidValue(text.substring(Math.min(in, text.length())), pattern, "a number");
        final long value = Long.parseLong(text.substring(in, end).replace("+", ""));
        final int digits = end - digitsStart;
        in = end;
        switch (pattern) {
        case "YYYY" -> {
          // as in PostgreSQL, a negative year counts the years before Christ, so -44 is 44 BC, the year -43 of the calendar
          year = conflict(given, "year", (int) (value < 0 ? value + 1 : value), written);
          yearSet = true;
        }
        case "YY" -> {
          year = conflict(given, "year", (int) (value < 70 ? 2000 + value : 1900 + value), written);
          yearSet = true;
        }
        case "MM" -> month = conflict(given, "mm", (int) value, written);
        case "DD" -> day = conflict(given, "dd", (int) value, written);
        case "HH", "HH12" -> {
          hour = conflict(given, "hh", (int) value, written);
          twelve = true;
          if (hour < 1 || hour > 12)
            throw new PostgreSQLEvaluationException("22007", "hour \"" + hour + "\" is invalid for the 12-hour clock. Hint: Use the 24-hour clock, or give an hour between 1 and 12.");
        }
        case "HH24" -> hour = conflict(given, "hh", (int) value, written);
        case "MI" -> minute = conflict(given, "mi", (int) value, written);
        case "SS" -> second = conflict(given, "ss", (int) value, written);
        case "SSSS", "SSSSS" -> secondsOfDay = conflict(given, "ssss", (int) value, written);
        case "MS" -> micros += value * (long) Math.pow(10, 3 - digits) * 1000L;
        case "US" -> micros += value * (long) Math.pow(10, 6 - digits);
        default -> throw new IllegalStateException(pattern);
        }
      }
      }
      while (in < text.length() && Character.isWhitespace(text.charAt(in))) {
        in++;
        extraSkip++;
      }
    }
    // the seconds after midnight set the time first, and then a field of the time that is not 0 sets its own part: PostgreSQL treats
    // a 0 as a field that the format did not name
    if (secondsOfDay >= 0) {
      if (secondsOfDay >= 86_400)
        throw new PostgreSQLEvaluationException("22008", "date/time field value out of range: \"" + text + "\"");
      hour = hour != 0 ? hour : (int) (secondsOfDay / 3600);
      minute = minute != 0 ? minute : (int) (secondsOfDay / 60 % 60);
      second = second != 0 ? second : (int) (secondsOfDay % 60);
    }
    if (twelve && pm >= 0)
      hour = hour % 12 + (pm == 1 ? 12 : 0);
    else if (twelve && hour == 12)
      hour = 0;
    if (!yearSet)
      year = 1;
    if (month < 1 || month > 12 || day < 1 || day > 31 || hour > 23 || minute > 59 || second > 59)
      throw new PostgreSQLEvaluationException("22008", "date/time field value out of range: \"" + text + "\"");
    final LocalDate date;
    try {
      date = LocalDate.of(year, month, day);
    } catch (final DateTimeException e) {
      throw new PostgreSQLEvaluationException("22008", "date/time field value out of range: \"" + text + "\"");
    }
    return date.atTime(hour, minute, second).plus(micros, ChronoUnit.MICROS);
  }

  private static PostgreSQLEvaluationException invalidValue(final String rest, final String pattern, final String wanted) {
    return new PostgreSQLEvaluationException("22007", "invalid value \"" + (rest.length() > pattern.length() ? rest.substring(0,
        pattern.length()) : rest) + "\" for \"" + pattern + "\". Detail: Value must be " + (wanted.equals("a number") ? "an integer." : "a " + wanted + "."));
  }

  private static final String[] PATTERNS = { "HH24", "HH12", "YYYY", "MONTH", "A.M.", "P.M.", "MON", "HH", "MI", "SSSSS", "SSSS", "SS", "MS", "US",
      "YY", "MM", "DD", "AM", "PM" };

  private static String patternAt(final String rest) {
    for (final String pattern : PATTERNS)
      if (rest.startsWith(pattern))
        return pattern;
    // another pattern of PostgreSQL (DAY, DY, Y, IW, TZ, ...) is not built: the caller refuses the letter
    return null;
  }
}
