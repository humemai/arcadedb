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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code to_char} of a date, a timestamp, a timestamptz, and a number, as PostgreSQL 18 writes them in the C locale (fork issue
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
    if (value instanceof LocalDateTime timestamp) {
      local = timestamp;
      offset = 0;
    } else {
      final OffsetDateTime shown = SessionTimeZone.shown(
          value instanceof LocalDate date ? SessionTimeZone.instant(date.atStartOfDay()) : (OffsetDateTime) value);
      local = shown.toLocalDateTime();
      offset = shown.getOffset().getTotalSeconds();
    }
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
      final String field = field(pattern, local, offset, fill);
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

  private static String field(final String pattern, final LocalDateTime local, final int offset, final boolean fill) {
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
      return digits(micros / 1000, fill ? 0 : 3);
    case "OF": {
      final int seconds = Math.abs(offset);
      final String hours = (offset >= 0 ? "+" : "-") + digits(seconds / 3600, fill ? 0 : 2);
      return seconds % 3600 == 0 ? hours : hours + ":" + digits(seconds % 3600 / 60, 2);
    }
    case "TZH":
      return (offset >= 0 ? "+" : "-") + digits(Math.abs(offset) / 3600, 2);
    case "TZM":
      return digits(Math.abs(offset) % 3600 / 60, 2);
    case "TZ":
      throw PostgreSQLEvaluationException.unsupported("The pattern " + pattern + " of to_char, the abbreviation of the time zone,"
          + " is not supported by the postgresql language. Write OF for its offset from UTC");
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
      return digits(micros, fill ? 0 : 6);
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

  // ---- numbers ----

  private enum Kind {DIGIT, ZERO, POINT, COMMA, SIGN, MINUS, PLUS, PLUS_MINUS, TEXT}

  private record Token(Kind kind, String text) {
  }

  /** The patterns of a number that PostgreSQL has and the language does not, refused. */
  private static final String[] REFUSED_NUMBER_PATTERNS = { "PR", "RN", "SP", "TH", "B", "C", "E", "L", "V" };

  /**
   * The text of a number in the pattern {@code format}, as PostgreSQL's {@code NUM_processor} writes it: {@code 9} a digit or a
   * blank, {@code 0} a digit or a zero, {@code .} and {@code D} the decimal point, {@code ,} and {@code G} a group separator,
   * {@code S}, {@code MI}, {@code PL}, and {@code SG} the sign, {@code FM} without the blanks and the trailing zeros.
   */
  static String number(final Object value, final PgType type, final String format) {
    final List<Token> tokens = new ArrayList<>();
    boolean fill = false;
    boolean point = false;
    boolean anyDigit = false;
    int pre = 0;
    int post = 0;
    int zeroStart = -1;
    int zeroEnd = 0;
    boolean leadingSign = false;
    boolean trailingSign = false;
    boolean minus = false;
    boolean plus = false;
    for (int i = 0; i < format.length(); ) {
      final char c = format.charAt(i);
      if (c == '"') {
        final StringBuilder text = new StringBuilder();
        for (i++; i < format.length() && format.charAt(i) != '"'; i++) {
          if (format.charAt(i) == '\\' && i + 1 < format.length())
            i++;
          text.append(format.charAt(i));
        }
        i++;
        tokens.add(new Token(Kind.TEXT, text.toString()));
        continue;
      }
      if (word(format, i, "FM")) {
        fill = true;
        i += 2;
        continue;
      }
      if (word(format, i, "MI") || word(format, i, "PL") || word(format, i, "SG")) {
        final String sign = format.substring(i, i + 2).toUpperCase(Locale.ROOT);
        minus |= !sign.equals("PL");
        plus |= !sign.equals("MI");
        tokens.add(new Token(sign.equals("MI") ? Kind.MINUS : sign.equals("PL") ? Kind.PLUS : Kind.PLUS_MINUS, sign));
        i += 2;
        continue;
      }
      for (final String refused : REFUSED_NUMBER_PATTERNS)
        if (word(format, i, refused))
          throw PostgreSQLEvaluationException.unsupported("The pattern " + format.substring(i, i + refused.length())
              + " of to_char of a number is not supported by the postgresql language. Write the number with 9, 0, D, G, S, or MI,"
              + " and other text in double quotes");
      switch (c) {
      case '9', '0' -> {
        if (c == '0') {
          if (!point && zeroStart < 0)
            zeroStart = pre;
          zeroEnd = pre + post + 1;
        }
        if (point)
          post++;
        else
          pre++;
        anyDigit = true;
        tokens.add(new Token(c == '0' ? Kind.ZERO : Kind.DIGIT, null));
      }
      case '.', 'D', 'd' -> {
        if (point)
          throw new PostgreSQLEvaluationException("42601", "multiple decimal points");
        point = true;
        tokens.add(new Token(Kind.POINT, null));
      }
      case ',', 'G', 'g' -> tokens.add(new Token(Kind.COMMA, null));
      case 'S', 's' -> {
        if (anyDigit)
          trailingSign = true;
        else
          leadingSign = true;
        tokens.add(new Token(Kind.SIGN, null));
      }
      default -> tokens.add(new Token(Kind.TEXT, String.valueOf(c)));
      }
      i++;
    }

    // the digits of the value, rounded to the digits after the point of the pattern
    String text = digitsOf(value, type, post);
    final char sign = text.startsWith("-") ? '-' : '+';
    if (sign == '-')
      text = text.substring(1);
    final int dot = text.indexOf('.');
    final int integerDigits = dot < 0 ? text.length() : dot;
    int blanks = 0;
    if (integerDigits < pre)
      blanks = pre - integerDigits;
    else if (integerDigits > pre)
      // a value with more digits than the pattern is written as #
      text = "#".repeat(pre) + (post > 0 ? "." + "#".repeat(post) : "");
    final boolean zero = zeroStart >= 0;
    // with FM, the digits after the last one that is not zero, and not before a 0 of the pattern, are left out
    int lastRelevant = -1;
    if (fill && point) {
      final int from = Math.min(Math.max(zeroEnd - blanks, 0), text.length());
      final int dotAt = text.indexOf('.', from);
      if (dotAt >= 0) {
        lastRelevant = dotAt;
        for (int k = dotAt + 1; k < text.length(); k++)
          if (text.charAt(k) != '0')
            lastRelevant = k;
      }
    }
    // S, MI, and SG write the sign; with PL alone the minus sign takes the place in front of the digits, as without a sign
    final boolean explicitSign = leadingSign || trailingSign || minus;
    final int positions = pre + post + (point ? 1 : 0);
    final boolean lastIsPoint = lastRelevant >= 0 && text.charAt(lastRelevant) == '.';

    final StringBuilder out = new StringBuilder();
    boolean signWritten = (minus || fill && sign == '+' && !leadingSign && !trailingSign) && !(plus && !minus);
    boolean started = false;
    boolean inNumber = false;
    int position = 0;
    int at = 0;
    for (final Token token : tokens) {
      switch (token.kind()) {
      case TEXT -> out.append(token.text());
      case SIGN -> {
        // written with the digits
      }
      case COMMA -> {
        if (inNumber)
          out.append(',');
        else if (!fill)
          out.append(' ');
      }
      case MINUS -> {
        if (sign == '-')
          out.append('-');
        else if (!fill)
          out.append(' ');
      }
      case PLUS -> {
        if (sign == '+')
          out.append('+');
        else if (!fill)
          out.append(' ');
      }
      case PLUS_MINUS -> out.append(sign);
      case DIGIT, ZERO, POINT -> {
        if (!started) {
          started = true;
          // the place of the sign, in front of the first digit of the pattern
          if (!fill && !explicitSign)
            out.append(' ');
        }
        final boolean spaceForZero = !zero && at == 0 && at < text.length() && text.charAt(0) == '0' && post != 0;
        if (!signWritten && (position >= blanks || zero && zeroStart == position) && (!spaceForZero || lastIsPoint)) {
          if (leadingSign) {
            out.append(sign);
            signWritten = true;
          } else if (sign == '-' && !trailingSign) {
            // a trailing S writes the sign after the digits, and none in front of them
            if (fill || out.isEmpty())
              out.append('-');
            else
              out.setCharAt(out.length() - 1, '-');
            signWritten = true;
          }
        }
        if (token.kind() != Kind.POINT && position < blanks && (!zero || zeroStart > position)) {
          if (!fill)
            out.append(' ');
        } else if (token.kind() != Kind.POINT && zero && position < blanks) {
          out.append('0');
          inNumber = true;
        } else if (token.kind() == Kind.POINT) {
          out.append('.');
          if (at < text.length() && text.charAt(at) == '.')
            at++;
        } else {
          final char digit = at < text.length() ? text.charAt(at) : '0';
          if (lastRelevant >= 0 && at > lastRelevant && token.kind() != Kind.ZERO) {
            // left out
          } else if (spaceForZero) {
            if (!fill)
              out.append(' ');
            else if (lastIsPoint)
              out.append('0');
          } else {
            out.append(digit);
            inNumber = true;
          }
          at++;
        }
        if (position + 1 == positions && trailingSign)
          out.append(sign);
        position++;
      }
      }
    }
    return out.toString();
  }

  /** Whether {@code format} has the pattern at {@code at}, in upper case or in lower case. */
  private static boolean word(final String format, final int at, final String pattern) {
    return format.startsWith(pattern, at) || format.startsWith(pattern.toLowerCase(Locale.ROOT), at);
  }

  /**
   * The digits of the value with {@code post} digits after the point, a minus sign in front of a negative one: a {@code numeric}
   * rounded half away from zero, an integer with zeros after the point, a float as C's {@code printf} writes it, to at most 15
   * significant digits (6 for a {@code real}) before the point.
   */
  private static String digitsOf(final Object value, final PgType type, final int post) {
    if (type.isInteger()) {
      final String text = Long.toString(((Number) value).longValue());
      return post > 0 ? text + "." + "0".repeat(post) : text;
    }
    if (type == PgType.NUMERIC)
      return ((BigDecimal) value).setScale(post, RoundingMode.HALF_UP).toPlainString();
    final double number = ((Number) value).doubleValue();
    if (!Double.isFinite(number))
      return Double.isNaN(number) || number > 0 ? "#".repeat(Math.max(1, post)) : "-" + "#".repeat(Math.max(1, post));
    final int significant = type == PgType.FLOAT4 ? 6 : 15;
    final int integerDigits = new BigDecimal(Math.abs(number)).setScale(0, RoundingMode.HALF_EVEN).toPlainString().length();
    int digits = post;
    if (integerDigits >= significant)
      digits = 0;
    else if (integerDigits + digits > significant)
      digits = significant - integerDigits;
    String text = new BigDecimal(number).setScale(digits, RoundingMode.HALF_EVEN).toPlainString();
    if (number < 0 && !text.startsWith("-"))
      text = "-" + text;
    if (digits < post)
      text = (digits == 0 ? text + "." : text) + "0".repeat(post - digits);
    return text;
  }
}
