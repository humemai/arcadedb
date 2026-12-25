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
/*
 * The number formatting follows the algorithm of src/backend/utils/adt/formatting.c of PostgreSQL, under the PostgreSQL License:
 *
 * Portions Copyright (c) 1996-2026, PostgreSQL Global Development Group
 * Portions Copyright (c) 1994, The Regents of the University of California
 *
 * Permission to use, copy, modify, and distribute this software and its
 * documentation for any purpose, without fee, and without a written agreement
 * is hereby granted, provided that the above copyright notice and this
 * paragraph and the following two paragraphs appear in all copies.
 *
 * IN NO EVENT SHALL THE UNIVERSITY OF CALIFORNIA BE LIABLE TO ANY PARTY FOR
 * DIRECT, INDIRECT, SPECIAL, INCIDENTAL, OR CONSEQUENTIAL DAMAGES, INCLUDING
 * LOST PROFITS, ARISING OUT OF THE USE OF THIS SOFTWARE AND ITS
 * DOCUMENTATION, EVEN IF THE UNIVERSITY OF CALIFORNIA HAS BEEN ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * THE UNIVERSITY OF CALIFORNIA SPECIFICALLY DISCLAIMS ANY WARRANTIES,
 * INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY
 * AND FITNESS FOR A PARTICULAR PURPOSE.  THE SOFTWARE PROVIDED HEREUNDER IS
 * ON AN "AS IS" BASIS, AND THE UNIVERSITY OF CALIFORNIA HAS NO OBLIGATIONS TO
 * PROVIDE MAINTENANCE, SUPPORT, UPDATES, ENHANCEMENTS, OR MODIFICATIONS.
 */
package com.arcadedb.query.postgresql.eval;

import com.arcadedb.query.postgresql.SessionTimeZone;
import com.arcadedb.query.postgresql.TimeZoneSetting;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code to_char} of a date, a timestamp, a timestamptz, an interval, and a number, as PostgreSQL 18 writes them in the C locale (fork issue
 * #242). The patterns are the ones of PostgreSQL's {@code formatting.c}; the few that the language does not have are refused with
 * {@code 0A000}.
 */
final class ToChar {
  /** The patterns of a date and a time, in the order in which PostgreSQL tries them, upper case first. */
  private static final String[] DATE_PATTERNS = { "A.D.", "A.M.", "AD", "AM", "B.C.", "BC", "CC", "DAY", "DDD", "DD", "DY", "Day", "Dy",
      "D", "FF1", "FF2", "FF3", "FF4", "FF5", "FF6", "FX", "HH24", "HH12", "HH", "IDDD", "ID", "IW", "IYYY", "IYY", "IY", "I", "J", "MI",
      "MM", "MONTH", "MON", "MS", "Month", "Mon", "OF", "P.M.", "PM", "Q", "RM", "SSSSS", "SSSS", "SS", "TZH", "TZM", "TZ", "US", "WW", "W",
      "Y,YYY", "YYYY", "YYY", "YY", "Y", "a.d.", "a.m.", "ad", "am", "b.c.", "bc", "cc", "day", "ddd", "dd", "dy", "d", "ff1", "ff2", "ff3",
      "ff4", "ff5", "ff6", "fx", "hh24", "hh12", "hh", "iddd", "id", "iw", "iyyy", "iyy", "iy", "i", "j", "mi", "mm", "month", "mon", "ms",
      "of", "p.m.", "pm", "q", "rm", "sssss", "ssss", "ss", "tzh", "tzm", "tz", "us", "ww", "w", "y,yyy", "yyyy", "yyy", "yy", "y" };

  private static final String[] MONTHS = { "January", "February", "March", "April", "May", "June", "July", "August", "September",
      "October", "November", "December" };
  private static final String[] DAYS   = { "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday" };
  private static final String[] ROMAN  = { "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X", "XI", "XII" };

  private ToChar() {
  }

  // ---- dates and times ----

  /**
   * The text of a date or a time in the pattern {@code format}. A {@code date} is the {@code timestamptz} of its midnight, as
   * PostgreSQL casts it for {@code to_char}; a {@code timestamptz} is written in the session's time zone.
   *
   * @param value a {@link LocalDate}, a {@link LocalDateTime}, or an {@link OffsetDateTime}
   */
  static String dateTime(final Object value, final String format) {
    final LocalDateTime local;
    final int offset;
    // the instant with the offset of the session's zone; null for a timestamp, which has no zone
    final OffsetDateTime zoned;
    if (value instanceof LocalDateTime timestamp) {
      local = timestamp;
      offset = 0;
      zoned = null;
    } else {
      zoned = SessionTimeZone.shown(
          value instanceof LocalDate date ? SessionTimeZone.instant(date.atStartOfDay()) : (OffsetDateTime) value);
      local = zoned.toLocalDateTime();
      offset = zoned.getOffset().getTotalSeconds();
    }
    return render(format, (pattern, fill) -> field(pattern, local, offset, zoned, fill));
  }

  /** The text of one pattern, with {@code FM} in front of it ({@code fill}) or not. */
  @FunctionalInterface
  private interface Fields {
    String of(String pattern, boolean fill);
  }

  /** The format with each pattern replaced by its text: the text in double quotes as it is, and the suffixes TH and SP. */
  private static String render(final String format, final Fields fields) {
    final StringBuilder out = new StringBuilder();
    int i = 0;
    while (i < format.length()) {
      final char c = format.charAt(i);
      if (c == '"') {
        // text in double quotes is written as it is; a backslash in it takes the next character
        for (i++; i < format.length() && format.charAt(i) != '"'; i++) {
          if (format.charAt(i) == '\\' && i + 1 < format.length())
            i++;
          out.append(format.charAt(i));
        }
        i++;
        continue;
      }
      if (c == '\\' && i + 1 < format.length() && format.charAt(i + 1) == '"') {
        out.append('"');
        i += 2;
        continue;
      }
      boolean fill = false;
      while (format.startsWith("FM", i) || format.startsWith("fm", i) || format.startsWith("TM", i) || format.startsWith("tm", i)) {
        fill |= Character.toUpperCase(format.charAt(i)) == 'F';
        i += 2;
      }
      final String pattern = patternAt(format, i);
      if (pattern == null) {
        if (i < format.length())
          out.append(format.charAt(i++));
        continue;
      }
      i += pattern.length();
      final String th = format.startsWith("TH", i) ? "TH" : format.startsWith("th", i) ? "th" : null;
      final String field = fields.of(pattern, fill);
      final boolean numeric = !field.isEmpty() && Character.isDigit(field.charAt(field.length() - 1));
      out.append(field);
      if (th != null && numeric) {
        out.append(ordinal(field, th.equals("TH")));
        i += 2;
      }
      if (format.startsWith("SP", i) || format.startsWith("sp", i))
        i += 2;
    }
    return out.toString();
  }

  private static String patternAt(final String format, final int at) {
    for (final String pattern : DATE_PATTERNS)
      if (format.startsWith(pattern, at))
        return pattern;
    return null;
  }

  private static String field(final String pattern, final LocalDateTime local, final int offset, final OffsetDateTime zoned,
      final boolean fill) {
    final String upper = pattern.toUpperCase(Locale.ROOT);
    final boolean lower = pattern.equals(pattern.toLowerCase(Locale.ROOT));
    final boolean capital = !lower && !pattern.equals(upper);
    final LocalDate date = local.toLocalDate();
    final int year = date.getYear();
    // the year of the era: 1 BC is the year 0 of java.time
    final int era = year > 0 ? year : 1 - year;
    final int hour = local.getHour();
    final int micros = local.getNano() / 1000;
    final int dow = date.getDayOfWeek().getValue() % 7;
    switch (upper) {
    case "A.D.", "B.C.":
      return cased(year > 0 ? "A.D." : "B.C.", lower);
    case "AD", "BC":
      return cased(year > 0 ? "AD" : "BC", lower);
    case "A.M.", "P.M.":
      return cased(hour >= 12 ? "P.M." : "A.M.", lower);
    case "AM", "PM":
      return cased(hour >= 12 ? "PM" : "AM", lower);
    case "CC": {
      final int century = year > 0 ? (year + 99) / 100 : -((99 - (year - 1)) / 100);
      return digits(century, fill ? 0 : century >= 0 ? 2 : 3);
    }
    case "DAY":
      return name(DAYS[dow], lower, capital, fill ? 0 : 9);
    case "DY":
      return name(DAYS[dow].substring(0, 3), lower, capital, 0);
    case "DDD":
      return digits(date.getDayOfYear(), fill ? 0 : 3);
    case "DD":
      return digits(date.getDayOfMonth(), fill ? 0 : 2);
    case "D":
      return Integer.toString(dow + 1);
    case "FF1", "FF2", "FF3", "FF4", "FF5", "FF6": {
      final int width = upper.charAt(2) - '0';
      return digits(micros / (int) Math.pow(10, 6 - width), width);
    }
    case "FX":
      return "";
    case "HH24":
      return digits(hour, fill ? 0 : 2);
    case "HH12", "HH":
      return digits(hour % 12 == 0 ? 12 : hour % 12, fill ? 0 : 2);
    case "IDDD":
      return digits((date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) - 1) * 7 + date.getDayOfWeek().getValue(), fill ? 0 : 3);
    case "ID":
      return Integer.toString(date.getDayOfWeek().getValue());
    case "IW":
      return digits(date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), fill ? 0 : 2);
    case "IYYY", "IYY", "IY", "I":
      return year(date.get(IsoFields.WEEK_BASED_YEAR), upper.length(), fill);
    case "J":
      return Long.toString(date.toEpochDay() + 2440588);
    case "MI":
      return digits(local.getMinute(), fill ? 0 : 2);
    case "MM":
      return digits(date.getMonthValue(), fill ? 0 : 2);
    case "MONTH":
      return name(MONTHS[date.getMonthValue() - 1], lower, capital, fill ? 0 : 9);
    case "MON":
      return name(MONTHS[date.getMonthValue() - 1].substring(0, 3), lower, capital, 0);
    case "MS":
      // FM leaves the digits of a fraction of a second as they are
      return digits(micros / 1000, 3);
    case "OF": {
      final int seconds = Math.abs(offset);
      final String hours = (offset >= 0 ? "+" : "-") + digits(seconds / 3600, fill ? 0 : 2);
      return seconds % 3600 == 0 ? hours : hours + ":" + digits(seconds % 3600 / 60, 2);
    }
    case "TZH":
      return (offset >= 0 ? "+" : "-") + digits(Math.abs(offset) / 3600, 2);
    case "TZM":
      return digits(Math.abs(offset) % 3600 / 60, 2);
    case "TZ": {
      // the abbreviation of the session's zone (fork issue #242); a timestamp has none
      final String abbreviation = zoned == null ? "" : abbreviation(pattern, zoned);
      return lower ? abbreviation.toLowerCase(Locale.ROOT) : abbreviation;
    }
    case "Q":
      return Integer.toString((date.getMonthValue() + 2) / 3);
    case "RM": {
      final String roman = ROMAN[date.getMonthValue() - 1];
      return pad(lower ? roman.toLowerCase(Locale.ROOT) : roman, fill ? 0 : 4);
    }
    case "SSSSS", "SSSS":
      return Integer.toString(local.toLocalTime().toSecondOfDay());
    case "SS":
      return digits(local.getSecond(), fill ? 0 : 2);
    case "US":
      return digits(micros, 6);
    case "WW":
      return digits((date.getDayOfYear() - 1) / 7 + 1, fill ? 0 : 2);
    case "W":
      return Integer.toString((date.getDayOfMonth() - 1) / 7 + 1);
    case "Y,YYY":
      return (era / 1000) + "," + digits(era % 1000, 3);
    case "YYYY", "YYY", "YY", "Y":
      return year(year, upper.length(), fill);
    default:
      throw new IllegalStateException("No field for the pattern " + pattern);
    }
  }

  /** The last {@code width} digits of a year of the era, all of them for {@code YYYY}. */
  private static String year(final int year, final int width, final boolean fill) {
    final int era = year > 0 ? year : 1 - year;
    return switch (width) {
      case 4 -> digits(era, fill ? 0 : 4);
      case 3 -> digits(era % 1000, fill ? 0 : 3);
      case 2 -> digits(era % 100, fill ? 0 : 2);
      default -> Integer.toString(era % 10);
    };
  }

  private static String cased(final String text, final boolean lower) {
    return lower ? text.toLowerCase(Locale.ROOT) : text;
  }

  private static String name(final String name, final boolean lower, final boolean capital, final int width) {
    return pad(lower ? name.toLowerCase(Locale.ROOT) : capital ? name : name.toUpperCase(Locale.ROOT), width);
  }

  /** The text padded with blanks on the right to {@code width} characters. */
  private static String pad(final String text, final int width) {
    return text.length() >= width ? text : text + " ".repeat(width - text.length());
  }

  /** The number with zeros in front to {@code width} digits, and a minus sign in front of them. */
  private static String digits(final long value, final int width) {
    final String text = Long.toString(Math.abs(value));
    final String padded = text.length() >= width ? text : "0".repeat(width - text.length()) + text;
    return value < 0 ? "-" + padded : padded;
  }

  /** The suffix {@code st}, {@code nd}, {@code rd}, or {@code th} of the number that {@code digits} ends with. */
  private static String ordinal(final String digits, final boolean upper) {
    final char last = digits.charAt(digits.length() - 1);
    final boolean teen = digits.length() > 1 && digits.charAt(digits.length() - 2) == '1';
    final String suffix = teen ? "th" : last == '1' ? "st" : last == '2' ? "nd" : last == '3' ? "rd" : "th";
    return upper ? suffix.toUpperCase(Locale.ROOT) : suffix;
  }

  /**
   * The abbreviation of the session's time zone at an instant, as PostgreSQL writes it for {@code TZ} (fork issue #242): the
   * text before the offset of an offset or of a POSIX value, and for a named zone the one of the time zone database of
   * PostgreSQL 18, which the list of {@link PostgreSQLBuiltins} has for the offsets that the zone has now, from when they held.
   */
  private static String abbreviation(final String pattern, final OffsetDateTime zoned) {
    final TimeZoneSetting setting = SessionTimeZone.setting();
    final String posix = setting == null ? null : setting.abbreviation();
    if (posix != null)
      return posix;
    // without a session an instant is written in UTC
    final String zone = setting == null ? "UTC" : setting.name();
    final String known = PostgreSQLBuiltins.zoneAbbreviation(zone, zoned.toEpochSecond(), zoned.getOffset().getTotalSeconds());
    if (known == null)
      throw PostgreSQLEvaluationException.unsupported("The pattern " + pattern + " of to_char has no value for " + zoned
          + " in the postgresql language: it knows the abbreviations of the time zone " + zone + " only for the offsets that the"
          + " zone has now, from the time they held on. Write OF for its offset from UTC");
    return known;
  }

  // ---- intervals ----

  /** The fields of an interval as PostgreSQL's {@code interval2itm} splits it, each with the sign of its part. */
  private record Span(int year, int month, int day, long hour, int minute, int second, int micros) {
  }

  /**
   * The text of an interval in the pattern {@code format}, as PostgreSQL's {@code interval_to_char} writes it (fork issue #242):
   * the fields as they are, not a date, so {@code HH24} can pass 23 and a negative field keeps its sign. The patterns of a
   * calendar date and of a time zone are {@code 22007}, as in PostgreSQL.
   */
  static String interval(final PgInterval value, final String format) {
    long time = value.micros();
    final long hour = time / 3_600_000_000L;
    time -= hour * 3_600_000_000L;
    final int minute = (int) (time / 60_000_000L);
    time -= minute * 60_000_000L;
    final int second = (int) (time / 1_000_000L);
    final Span span = new Span(value.months() / 12, value.months() % 12, value.days(), hour, minute, second,
        (int) (time - second * 1_000_000L));
    return render(format, (pattern, fill) -> intervalField(pattern, span, fill));
  }

  private static String intervalField(final String pattern, final Span span, final boolean fill) {
    final String upper = pattern.toUpperCase(Locale.ROOT);
    final boolean lower = pattern.equals(pattern.toLowerCase(Locale.ROOT));
    final int year = span.year();
    final int month = span.month();
    final int day = span.day();
    final long hour = span.hour();
    // PostgreSQL's approximation of the span in days
    final int yearDay = (year * 12 + month) * 30 + day;
    switch (upper) {
    case "A.M.", "P.M.":
      return cased(hour % 24 >= 12 ? "P.M." : "A.M.", lower);
    case "AM", "PM":
      return cased(hour % 24 >= 12 ? "PM" : "AM", lower);
    case "HH12", "HH":
      return printf(hour % 12 == 0 ? 12 : hour % 12, fill ? 0 : hour >= 0 ? 2 : 3);
    case "HH24":
      return printf(hour, fill ? 0 : hour >= 0 ? 2 : 3);
    case "MI":
      return printf(span.minute(), fill ? 0 : span.minute() >= 0 ? 2 : 3);
    case "SS":
      return printf(span.second(), fill ? 0 : span.second() >= 0 ? 2 : 3);
    case "FF1", "FF2", "FF3", "FF4", "FF5", "FF6": {
      final int width = upper.charAt(2) - '0';
      return printf(span.micros() / (int) Math.pow(10, 6 - width), width);
    }
    case "MS":
      return printf(span.micros() / 1000, 3);
    case "US":
      return printf(span.micros(), 6);
    case "SSSSS", "SSSS":
      return Long.toString(hour * 3600 + span.minute() * 60L + span.second());
    case "FX":
      return "";
    case "MM":
      return printf(month, fill ? 0 : month >= 0 ? 2 : 3);
    case "DDD":
      return printf(yearDay, fill ? 0 : 3);
    case "IDDD":
      return printf(julian(year, month, day) - isoYearStart(isoYear(year, month, day)) + 1, fill ? 0 : 3);
    case "DD":
      return printf(day, fill ? 0 : 2);
    case "IW":
      return printf(isoWeek(year, month, day), fill ? 0 : 2);
    case "WW":
      return printf((yearDay - 1) / 7 + 1, fill ? 0 : 2);
    case "W":
      return Integer.toString((day - 1) / 7 + 1);
    case "Q":
      return month == 0 ? "" : Integer.toString((month - 1) / 3 + 1);
    case "CC": {
      final int century = year / 100;
      return century <= 99 && century >= -99 ? printf(century, fill ? 0 : century >= 0 ? 2 : 3) : Integer.toString(century);
    }
    case "Y,YYY": {
      final int thousands = year / 1000;
      return thousands + "," + printf(year - thousands * 1000, 3);
    }
    case "YYYY", "YYY", "YY", "Y":
      return intervalYear(year, year, upper.length(), fill);
    case "IYYY", "IYY", "IY", "I":
      return intervalYear(isoYear(year, month, day), year, upper.length(), fill);
    case "RM": {
      if (month == 0 && year == 0)
        return "";
      // whole years are December, or January when negative; a negative month counts back from December
      final int roman = month == 0 ? (year >= 0 ? 12 : 1) : month < 0 ? 13 + month : month;
      final String text = ROMAN[roman - 1];
      return pad(lower ? text.toLowerCase(Locale.ROOT) : text, fill ? 0 : 4);
    }
    case "J":
      return Integer.toString(julian(year, month, day));
    default:
      // the patterns of a calendar date and of a time zone
      throw new PostgreSQLEvaluationException("22007",
          "invalid format specification for an interval value. Hint: Intervals are not tied to specific calendar dates.");
    }
  }

  /** A year of an interval in {@code width} digits, with one more for the sign when the years of the interval are negative. */
  private static String intervalYear(final int value, final int year, final int width, final boolean fill) {
    if (width == 1)
      return Integer.toString(value % 10);
    final int last = width == 4 ? value : width == 3 ? value % 1000 : value % 100;
    return printf(last, fill ? 0 : year >= 0 ? width : width + 1);
  }

  /** The number as C's {@code %0*d} writes it: zeros in front to {@code width} characters, the minus sign among them. */
  private static String printf(final long value, final int width) {
    final String text = Long.toString(value);
    if (text.length() >= width)
      return text;
    final String zeros = "0".repeat(width - text.length());
    return value < 0 ? "-" + zeros + text.substring(1) : zeros + text;
  }

  /** PostgreSQL's {@code date2j}: the Julian day of a year, a month, and a day, which may be out of their ranges. */
  private static int julian(final int year, final int month, final int day) {
    final int y = month > 2 ? year + 4800 : year + 4799;
    final int m = month > 2 ? month + 1 : month + 13;
    final int century = y / 100;
    return y * 365 - 32167 + (y / 4 - century + century / 4) + (7834 * m / 256 + day);
  }

  /** PostgreSQL's {@code j2day}: the day of the week of a Julian day, 0 for Sunday. */
  private static int weekDay(final int julian) {
    final int day = (julian + 1) % 7;
    return day < 0 ? day + 7 : day;
  }

  /** PostgreSQL's {@code isoweek2j} of the first week: the Julian day of the Monday that starts an ISO year. */
  private static int isoYearStart(final int year) {
    final int fourth = julian(year, 1, 4);
    return fourth - weekDay(fourth - 1);
  }

  /** PostgreSQL's {@code date2isoweek}. */
  private static int isoWeek(final int year, final int month, final int day) {
    final int julian = julian(year, month, day);
    final int start = julian < isoYearStart(year) ? isoYearStart(year - 1) : isoYearStart(year);
    final int week = (julian - start) / 7 + 1;
    return week >= 52 && julian >= isoYearStart(year + 1) ? 1 : week;
  }

  /** PostgreSQL's {@code date2isoyear}. */
  private static int isoYear(final int year, final int month, final int day) {
    final int julian = julian(year, month, day);
    final int iso = julian < isoYearStart(year) ? year - 1 : year;
    return (julian - isoYearStart(iso)) / 7 + 1 >= 52 && julian >= isoYearStart(iso + 1) ? iso + 1 : iso;
  }

  // ---- numbers ----

  private enum Kind {DIGIT, ZERO, POINT, COMMA, MINUS, PLUS, PLUS_MINUS, TEXT}

  private record Token(Kind kind, String text) {
  }

  /** The patterns of a number that PostgreSQL has and the language does not, refused. */
  private static final String[] REFUSED_NUMBER_PATTERNS = { "PR", "RN", "SP", "TH", "B", "C", "E", "L", "V" };

  /**
   * A pattern of a number as PostgreSQL's {@code NUMDesc_prepare} reads it: the places before and after the decimal point, the
   * places from the first to the last {@code 0}, and the signs that it asks for.
   */
  private static final class NumberPattern {
    private final List<Token> tokens = new ArrayList<>();
    private int     pre;
    private int     post;
    /** The place, counted from 1, of the first {@code 0} in front of the point; 0 when there is none. */
    private int     zeroStart;
    private int     zeroEnd;
    private boolean point;
    private boolean fill;
    private boolean minus;
    private boolean plus;
    /** Whether the pattern has an {@code S}, whether it stands in front of the point, and the digits before it. */
    private boolean localSign;
    private boolean signInFront;
    private int     placesBeforeSign;
  }

  /**
   * PostgreSQL's {@code parse_format} of a number pattern. Text in double quotes is copied, and a backslash in it quotes the next
   * character; outside double quotes a backslash is left out only in front of a double quote.
   */
  private static NumberPattern parseNumber(final String format) {
    final NumberPattern pattern = new NumberPattern();
    for (int i = 0; i < format.length(); ) {
      char c = format.charAt(i);
      if (c == '"') {
        final StringBuilder text = new StringBuilder();
        for (i++; i < format.length() && format.charAt(i) != '"'; i++) {
          if (format.charAt(i) == '\\' && i + 1 < format.length())
            i++;
          text.append(format.charAt(i));
        }
        i++;
        pattern.tokens.add(new Token(Kind.TEXT, text.toString()));
        continue;
      }
      if (word(format, i, "FM")) {
        pattern.fill = true;
        i += 2;
        continue;
      }
      if (word(format, i, "MI") || word(format, i, "PL") || word(format, i, "SG")) {
        final String sign = format.substring(i, i + 2).toUpperCase(Locale.ROOT);
        if (pattern.localSign)
          throw new PostgreSQLEvaluationException("42601", "cannot use \"S\" and \"" + sign + "\" together");
        pattern.minus |= !sign.equals("PL");
        pattern.plus |= !sign.equals("MI");
        pattern.tokens.add(new Token(sign.equals("MI") ? Kind.MINUS : sign.equals("PL") ? Kind.PLUS : Kind.PLUS_MINUS, sign));
        i += 2;
        continue;
      }
      for (final String refused : REFUSED_NUMBER_PATTERNS)
        if (word(format, i, refused))
          throw PostgreSQLEvaluationException.unsupported("The pattern " + format.substring(i, i + refused.length())
              + " of to_char of a number is not supported by the postgresql language. Write the number with 9, 0, D, G, S, or MI,"
              + " and other text in double quotes");
      switch (c) {
      case '9' -> {
        if (pattern.point)
          pattern.post++;
        else
          pattern.pre++;
        pattern.tokens.add(new Token(Kind.DIGIT, null));
      }
      case '0' -> {
        if (pattern.zeroStart == 0 && !pattern.point)
          pattern.zeroStart = pattern.pre + 1;
        if (pattern.point)
          pattern.post++;
        else
          pattern.pre++;
        pattern.zeroEnd = pattern.pre + pattern.post;
        pattern.tokens.add(new Token(Kind.ZERO, null));
      }
      case '.', 'D', 'd' -> {
        if (pattern.point)
          throw new PostgreSQLEvaluationException("42601", "multiple decimal points");
        pattern.point = true;
        pattern.tokens.add(new Token(Kind.POINT, null));
      }
      case ',', 'G', 'g' -> pattern.tokens.add(new Token(Kind.COMMA, null));
      case 'S', 's' -> {
        if (pattern.localSign)
          throw new PostgreSQLEvaluationException("42601", "cannot use \"S\" twice");
        if (pattern.plus || pattern.minus)
          throw new PostgreSQLEvaluationException("42601", "cannot use \"S\" and \"PL\"/\"MI\"/\"SG\"/\"PR\" together");
        // the sign is written with the digits, so S has no token of its own
        pattern.localSign = true;
        pattern.signInFront = !pattern.point;
        pattern.placesBeforeSign = pattern.pre;
      }
      default -> {
        if (c == '\\' && i + 1 < format.length() && format.charAt(i + 1) == '"')
          c = format.charAt(++i);
        pattern.tokens.add(new Token(Kind.TEXT, String.valueOf(c)));
      }
      }
      i++;
    }
    return pattern;
  }

  /**
   * The text of a number in the pattern {@code format}, as PostgreSQL's {@code NUM_processor} writes it: {@code 9} a digit or a
   * blank, {@code 0} a digit or a zero, {@code .} and {@code D} the decimal point, {@code ,} and {@code G} a group separator,
   * {@code S}, {@code MI}, {@code PL}, and {@code SG} the sign, {@code FM} without the blanks and the trailing zeros. The sign
   * stands in front of the first digit that is written, behind the blanks and the text in front of that place.
   * The algorithm is PostgreSQL's; {@code ATTRIBUTIONS.md} has the notice.
   */
  static String number(final Object value, final PgType type, final String format) {
    final NumberPattern pattern = parseNumber(format);
    final int pre = pattern.pre;
    int post = pattern.post;
    // a float has at most 15 significant digits (6 for a real): the places of the pattern after those are not written
    final boolean floating = type == PgType.FLOAT4 || type == PgType.FLOAT8;
    if (floating) {
      final int significant = type == PgType.FLOAT4 ? 6 : 15;
      final int length = fixed(Math.abs(((Number) value).doubleValue()), 0).length();
      post = length >= significant ? 0 : Math.min(post, significant - length);
    }
    // the digits of the value, rounded to the digits after the point of the pattern
    String text = floating ? fixed(((Number) value).doubleValue(), post) : digitsOf(value, type, post);
    final char sign = text.startsWith("-") ? '-' : '+';
    if (sign == '-')
      text = text.substring(1);
    final int dot = text.indexOf('.');
    final int integerDigits = dot < 0 ? text.length() : dot;
    final int blanks = Math.max(0, pre - integerDigits);
    // a value with more digits than the pattern is written as #
    if (integerDigits > pre)
      text = "#".repeat(pre) + "." + "#".repeat(post);

    final boolean zero = pattern.zeroStart > 0;
    final int zeroStart = Math.max(0, pattern.zeroStart - 1);
    // with FM, the digits after the last one that is not zero, and not before a 0 of the pattern, are left out
    int lastRelevant = -1;
    final int dotAt = text.indexOf('.');
    if (pattern.fill && pattern.point && dotAt >= 0) {
      lastRelevant = dotAt;
      for (int k = dotAt + 1; k < text.length(); k++)
        if (text.charAt(k) != '0')
          lastRelevant = k;
      if (pattern.zeroEnd > blanks)
        lastRelevant = Math.max(lastRelevant, Math.min(text.length() - 1, pattern.zeroEnd - blanks));
    }
    // MI and SG write the sign at their own place; PL alone leaves the minus sign in front of the digits
    boolean signWritten = pattern.plus || pattern.minus ? pattern.minus : sign == '+' && pattern.fill && !pattern.localSign;
    final boolean signInFront = pattern.signInFront && pre != pattern.placesBeforeSign;
    final int places = pre + post - 1 + (!signWritten && blanks == 0 ? 1 : 0);

    final StringBuilder out = new StringBuilder();
    boolean inNumber = false;
    int position = 0;
    int at = 0;
    for (final Token token : pattern.tokens) {
      switch (token.kind()) {
      case TEXT -> out.append(token.text());
      case COMMA -> {
        if (inNumber)
          out.append(',');
        else if (!pattern.fill)
          out.append(' ');
      }
      case MINUS -> {
        if (sign == '-')
          out.append('-');
        else if (!pattern.fill)
          out.append(' ');
      }
      case PLUS -> {
        if (sign == '+')
          out.append('+');
        else if (!pattern.fill)
          out.append(' ');
      }
      case PLUS_MINUS -> out.append(sign);
      case DIGIT, ZERO, POINT -> {
        inNumber = false;
        final boolean blankForZero = !zero && at == 0 && !text.isEmpty() && text.charAt(0) == '0' && post != 0;
        final boolean endsAtPoint = lastRelevant >= 0 && text.charAt(lastRelevant) == '.';
        if (!signWritten && (position >= blanks || zero && zeroStart == position) && (!blankForZero || endsAtPoint)) {
          if (pattern.localSign) {
            if (signInFront) {
              out.append(sign);
              signWritten = true;
            }
          } else {
            if (sign == '-')
              out.append('-');
            else if (!pattern.fill)
              out.append(' ');
            signWritten = true;
          }
        }
        if (position < blanks && (!zero || zeroStart > position)) {
          if (!pattern.fill)
            out.append(' ');
        } else if (zero && position < blanks) {
          out.append('0');
          inNumber = true;
        } else {
          // past the last digit, C writes the end of the string, which cuts off all that follows, as with 'FM999.'
          final char digit = at < text.length() ? text.charAt(at) : '\0';
          if (digit == '.')
            out.append('.');
          else if (lastRelevant >= 0 && at > lastRelevant && token.kind() != Kind.ZERO) {
            // left out
          } else if (blankForZero) {
            if (!pattern.fill)
              out.append(' ');
            else if (endsAtPoint)
              out.append('0');
          } else {
            out.append(digit);
            inNumber = true;
          }
          if (at < text.length())
            at++;
        }
        int end = places + (blanks > 0 ? 1 : 0) + (pattern.point ? 1 : 0);
        if (lastRelevant >= 0 && lastRelevant == at)
          end = position;
        if (position + 1 == end && pattern.localSign && !signInFront)
          out.append(sign);
        position++;
      }
      }
    }
    final int cut = out.indexOf("\0");
    return cut < 0 ? out.toString() : out.substring(0, cut);
  }

  /** Whether {@code format} has the pattern at {@code at}, in upper case or in lower case. */
  private static boolean word(final String format, final int at, final String pattern) {
    return format.startsWith(pattern, at) || format.startsWith(pattern.toLowerCase(Locale.ROOT), at);
  }

  /**
   * The digits of an integer or a {@code numeric} with {@code post} digits after the point, a minus sign in front of a negative
   * one: a {@code numeric} rounded half away from zero, an integer with zeros after the point.
   */
  private static String digitsOf(final Object value, final PgType type, final int post) {
    if (type.isInteger()) {
      final String text = Long.toString(((Number) value).longValue());
      return post > 0 ? text + "." + "0".repeat(post) : text;
    }
    return ((BigDecimal) value).setScale(post, RoundingMode.HALF_UP).toPlainString();
  }

  /** A float as PostgreSQL's {@code printf} writes it with {@code %.*f}: the exact value rounded half to even. */
  private static String fixed(final double number, final int digits) {
    if (Double.isNaN(number))
      return "NaN";
    if (Double.isInfinite(number))
      return number > 0 ? "Infinity" : "-Infinity";
    final String text = new BigDecimal(Math.abs(number)).setScale(digits, RoundingMode.HALF_EVEN).toPlainString();
    // the sign of a negative zero, and of a value that rounds to zero, stays
    return Double.doubleToRawLongBits(number) < 0 ? "-" + text : text;
  }
}
