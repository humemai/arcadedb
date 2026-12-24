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
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The value of PostgreSQL's {@code interval} type, kept the way the server keeps it: a count of months, a count of days and a
 * count of microseconds, three fields that are never folded into one another ({@code 1 month} is not {@code 30 days}, and
 * {@code 1 day} is not {@code 24 hours}), because adding them to a date or a timestamp gives different answers.
 *
 * <p>The prototype takes an interval as an operand of {@code date + interval}, {@code date - interval},
 * {@code timestamp + interval}, {@code timestamp - interval} and {@code interval + date or timestamp}, which is what the
 * date arithmetic of TPC-H needs, and is one as the difference of two timestamps, times or divided by a number, plus or minus
 * another interval (fork issue #384). It is compared by its length ({@link #compare}), sent to a client in its text
 * ({@link #toText}) and binary forms, and not stored.
 *
 * <p>Input is the text form of section 8.5.4 of the manual in the {@code postgres} and {@code SQL standard} spellings that the
 * parser of {@code interval 'N' unit} produces: pairs of a quantity and a unit ({@code 1 year 2 months}, {@code 90 days},
 * {@code 1 day 12 hours}), {@code HH:MM[:SS[.ffffff]]}, a trailing {@code ago}, and a bare number whose unit comes from the
 * field restriction of the literal ({@code interval '90' day} is 90 days, {@code interval '1' month} is one month, a bare number
 * in front of a time is a number of days, and another bare number without a restriction is a number of seconds). The ISO 8601
 * form ({@code P1Y2M}), {@code infinity}, {@code 1-2}, fractional years, months, weeks and days, and the range restrictions
 * ({@code day to second}) are refused with SQLSTATE {@code 0A000}, never answered differently. The errors are those of
 * PostgreSQL (fork issue #200): {@code 22007} for a text that is none, a unit given twice included, {@code 22015} for a field
 * that does not fit, and {@code 22008} for years and months that do not fit together.
 *
 * @param months the months, a year being 12
 * @param days   the days, which are calendar days and not 24 hours
 * @param micros the time of day part in microseconds
 */
public record PgInterval(int months, int days, long micros) {
  public static final PgInterval ZERO = new PgInterval(0, 0, 0L);

  private static final long MICROS_PER_SECOND = 1_000_000L;
  private static final long MICROS_PER_MINUTE = 60L * MICROS_PER_SECOND;
  private static final long MICROS_PER_HOUR   = 60L * MICROS_PER_MINUTE;
  private static final long MICROS_PER_DAY    = 24L * MICROS_PER_HOUR;

  private static final LocalDateTime POSTGRES_EPOCH = LocalDateTime.of(2000, 1, 1, 0, 0);

  private static final Pattern NUMBER = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)");
  private static final Pattern GLUED  = Pattern.compile("([+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+))([a-z]+)");
  private static final Pattern TIME   = Pattern.compile("([+-]?)([0-9]+):([0-9]{1,2})(?::([0-9]{1,2})(?:\\.([0-9]+))?)?");
  /** Forms that PostgreSQL reads and this parser does not: {@code 1-2} (years and months) and other layouts of a time. */
  private static final Pattern UNREAD = Pattern.compile("[+-]?[0-9]+-[0-9]+|[+-]?[0-9.]*:[0-9.:]*");

  /** The first timestamp of PostgreSQL, 4714-11-24 BC, and its last year. */
  private static final LocalDateTime FIRST_TIMESTAMP        = LocalDateTime.of(-4713, 11, 24, 0, 0);
  private static final int           LAST_YEAR_OF_TIMESTAMP = 294_276;

  // one bit for each unit of a text, which gives each of them once; a time, and seconds with a fraction, give several
  private static final int MICROSECOND = 1;
  private static final int MILLISECOND = 1 << 1;
  private static final int SECOND      = 1 << 2;
  private static final int MINUTE      = 1 << 3;
  private static final int HOUR        = 1 << 4;
  private static final int ALL_SECONDS = MICROSECOND | MILLISECOND | SECOND;
  private static final int A_TIME      = ALL_SECONDS | MINUTE | HOUR;

  /** The field restrictions of a literal that the prototype reads: a single field, as in {@code interval '90' day}. */
  public static boolean isSupportedField(final String field) {
    return field == null || field.equals("year") || field.equals("month") || field.equals("day") || field.equals("hour")
        || field.equals("minute") || field.equals("second");
  }

  /** The interval with the opposite sign in every field. */
  public PgInterval negate() {
    try {
      return new PgInterval(Math.negateExact(months), Math.negateExact(days), Math.negateExact(micros));
    } catch (final ArithmeticException e) {
      throw outOfRange();
    }
  }

  /** {@code - interval}, {@code interval_um}: {@code 22008} for a field whose opposite does not fit. */
  public PgInterval opposite() {
    try {
      return new PgInterval(Math.negateExact(months), Math.negateExact(days), Math.negateExact(micros));
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /** {@code interval + interval} and {@code interval - interval}, field by field, as {@code interval_pl} and {@code interval_mi}. */
  public PgInterval plus(final PgInterval other, final boolean subtract) {
    try {
      return subtract
          ? new PgInterval(Math.subtractExact(months, other.months), Math.subtractExact(days, other.days),
          Math.subtractExact(micros, other.micros))
          : new PgInterval(Math.addExact(months, other.months), Math.addExact(days, other.days), Math.addExact(micros, other.micros));
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /**
   * {@code timestamp - timestamp}, as {@code timestamp_mi} computes it: the microseconds between them, of which each 24 hours are a
   * day ({@code interval_justify_hours}); the days and the time have the same sign, and there are no months.
   */
  public static PgInterval between(final long laterMicros, final long earlierMicros) {
    try {
      final long span = Math.subtractExact(laterMicros, earlierMicros);
      return new PgInterval(0, Math.toIntExact(span / MICROS_PER_DAY), span % MICROS_PER_DAY);
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /** The microseconds of a timestamp since 2000-01-01, the epoch of PostgreSQL, for {@link #between}. */
  public static long micros(final LocalDateTime timestamp) {
    return ChronoUnit.MICROS.between(POSTGRES_EPOCH, timestamp);
  }

  /** {@code interval * double precision} and {@code double precision * interval}, as {@code interval_mul} computes it. */
  public PgInterval times(final double factor) {
    return scaled(factor, false);
  }

  /** {@code interval / double precision}, as {@code interval_div} computes it: {@code 22012} for a division by zero. */
  public PgInterval dividedBy(final double factor) {
    if (factor == 0.0)
      throw new PostgreSQLEvaluationException("22012", "division by zero");
    return scaled(factor, true);
  }

  /**
   * The months and the days times (or divided by) the factor, with the fraction of a month carried down into days of 30 and the
   * fraction of a day into seconds, each rounded to the microsecond as {@code TSROUND} does, then the time.
   */
  private PgInterval scaled(final double factor, final boolean divide) {
    if (Double.isNaN(factor) || Double.isInfinite(factor))
      throw intervalOutOfRange();
    final double monthsScaled = divide ? months / factor : months * factor;
    final double daysScaled = divide ? days / factor : days * factor;
    if (!fitsInt(monthsScaled) || !fitsInt(daysScaled))
      throw intervalOutOfRange();
    final int resultMonths = (int) monthsScaled;
    int resultDays = (int) daysScaled;
    final double monthRemainderDays = tsRound((monthsScaled - resultMonths) * 30);
    double secondRemainder = tsRound((daysScaled - resultDays + monthRemainderDays - (int) monthRemainderDays) * 86_400);
    try {
      if (Math.abs(secondRemainder) >= 86_400) {
        resultDays = Math.addExact(resultDays, (int) (secondRemainder / 86_400));
        secondRemainder -= (int) (secondRemainder / 86_400) * 86_400;
      }
      resultDays = Math.addExact(resultDays, (int) monthRemainderDays);
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
    final double time = Math.rint((divide ? micros / factor : micros * factor) + secondRemainder * MICROS_PER_SECOND);
    if (Double.isNaN(time) || time < -0x1p63 || time >= 0x1p63)
      throw intervalOutOfRange();
    return new PgInterval(resultMonths, resultDays, (long) time);
  }

  private static boolean fitsInt(final double value) {
    return !Double.isNaN(value) && value >= Integer.MIN_VALUE && value < -(double) Integer.MIN_VALUE;
  }

  private static double tsRound(final double value) {
    return Math.rint(value * 1_000_000.0) / 1_000_000.0;
  }

  /**
   * The order of {@code interval_cmp}: by the length of the interval, a month being 30 days and a day 24 hours, so that
   * {@code 1 mon} equals {@code 30 days} and {@code 1 day} equals {@code 24 hours}.
   */
  public static int compare(final PgInterval a, final PgInterval b) {
    final long aDays = a.months * 30L + a.days + Math.floorDiv(a.micros, MICROS_PER_DAY);
    final long bDays = b.months * 30L + b.days + Math.floorDiv(b.micros, MICROS_PER_DAY);
    return aDays != bDays ? Long.compare(aDays, bDays)
        : Long.compare(Math.floorMod(a.micros, MICROS_PER_DAY), Math.floorMod(b.micros, MICROS_PER_DAY));
  }

  /** Equal as {@code =} says it, by {@link #compare}, so that a group or a distinct row of intervals is PostgreSQL's. */
  @Override
  public boolean equals(final Object other) {
    return other instanceof PgInterval interval && compare(this, interval) == 0;
  }

  @Override
  public int hashCode() {
    return Long.hashCode(months * 30L + days + Math.floorDiv(micros, MICROS_PER_DAY)) * 31 + Long.hashCode(
        Math.floorMod(micros, MICROS_PER_DAY));
  }

  /**
   * The text of {@code interval_out} in the default style {@code postgres}: {@code 1 year 2 mons 3 days 04:05:06.789},
   * {@code -1 days +02:00:00}, {@code 00:00:00} for zero. A field after a negative one is written with its sign.
   */
  public String toText() {
    final StringBuilder text = new StringBuilder(32);
    final boolean[] before = { false };
    part(text, months / 12, "year", before);
    part(text, months % 12, "mon", before);
    part(text, days, "day", before);
    if (text.isEmpty() || micros != 0) {
      final long hours = micros / MICROS_PER_HOUR;
      final long minutes = micros % MICROS_PER_HOUR / MICROS_PER_MINUTE;
      final long seconds = micros % MICROS_PER_MINUTE / MICROS_PER_SECOND;
      final long fraction = micros % MICROS_PER_SECOND;
      if (!text.isEmpty())
        text.append(' ');
      text.append(micros < 0 ? "-" : before[0] ? "+" : "");
      text.append(String.format(Locale.ROOT, "%02d:%02d:%02d", Math.abs(hours), Math.abs(minutes), Math.abs(seconds)));
      if (fraction != 0) {
        String digits = String.format(Locale.ROOT, "%06d", Math.abs(fraction));
        int end = digits.length();
        while (digits.charAt(end - 1) == '0')
          end--;
        text.append('.').append(digits, 0, end);
      }
    }
    return text.toString();
  }

  private static void part(final StringBuilder text, final long value, final String unit, final boolean[] before) {
    if (value == 0)
      return;
    if (!text.isEmpty())
      text.append(' ');
    if (before[0] && value > 0)
      text.append('+');
    text.append(value).append(' ').append(unit).append(value != 1 ? "s" : "");
    before[0] = value < 0;
  }

  @Override
  public String toString() {
    return toText();
  }

  /**
   * {@code extract(field FROM interval)}, as {@code interval_part_common} computes it, a {@code numeric}: the fields of the interval
   * split as {@code interval2itm} splits it (years and months of the months, hours, minutes and seconds of the time, each with the
   * sign of its field), and {@code epoch}, which counts a year as 365.25 days and a month as 30.
   *
   * @param field a field name as {@code DateUnits} reads it
   */
  BigDecimal extract(final String field) {
    final long secondMicros = micros % MICROS_PER_MINUTE;
    return switch (field) {
      case "microseconds" -> BigDecimal.valueOf(secondMicros);
      case "milliseconds" -> BigDecimal.valueOf(secondMicros, 3);
      case "second" -> BigDecimal.valueOf(secondMicros, 6);
      // more than 64 bits of microseconds for the largest intervals, as PostgreSQL's 128 bits
      case "epoch" -> BigDecimal.valueOf(epochSecondsOfDaysAndMonths()).setScale(6).add(BigDecimal.valueOf(micros, 6));
      default -> BigDecimal.valueOf(wholeField(field));
    };
  }

  /** {@code date_part(field, interval)}, a {@code double precision} computed as PostgreSQL computes it. */
  double datePart(final String field) {
    final long seconds = micros % MICROS_PER_MINUTE / MICROS_PER_SECOND;
    final long fraction = micros % MICROS_PER_SECOND;
    return switch (field) {
      case "microseconds" -> seconds * 1_000_000.0 + fraction;
      case "milliseconds" -> seconds * 1000.0 + fraction / 1000.0;
      case "second" -> seconds + fraction / 1_000_000.0;
      case "epoch" -> micros / 1_000_000.0 + (365.25 * 86_400) * (months / 12) + (30.0 * 86_400) * (months % 12) + 86_400.0 * days;
      default -> wholeField(field);
    };
  }

  private long epochSecondsOfDaysAndMonths() {
    return 31_557_600L * (months / 12) + 2_592_000L * (months % 12) + 86_400L * days;
  }

  private long wholeField(final String field) {
    return switch (field) {
      case "minute" -> micros % MICROS_PER_HOUR / MICROS_PER_MINUTE;
      case "hour" -> micros / MICROS_PER_HOUR;
      case "day" -> days;
      case "month" -> months % 12;
      case "quarter" -> months % 12 / 3 + 1;
      case "year" -> months / 12;
      case "decade" -> months / 12 / 10;
      case "century" -> months / 12 / 100;
      case "millennium" -> months / 12 / 1000;
      case "week", "dow", "doy", "isodow", "isoyear", "timezone", "timezone_hour", "timezone_minute" ->
          throw PostgreSQLEvaluationException.unsupported("unit \"" + field + "\" not supported for type interval");
      default -> throw new PostgreSQLEvaluationException("22023", "unit \"" + field + "\" not recognized for type interval");
    };
  }

  private static PostgreSQLEvaluationException intervalOutOfRange() {
    return new PostgreSQLEvaluationException("22008", "interval out of range");
  }

  /**
   * {@code justify_hours}: each 24 hours of the time are a day, and the days and the time get the same sign
   * ({@code interval_justify_hours}).
   */
  public PgInterval justifyHours() {
    try {
      long d = Math.addExact((long) days, micros / MICROS_PER_DAY);
      long t = micros % MICROS_PER_DAY;
      if (d > 0 && t < 0) {
        t += MICROS_PER_DAY;
        d--;
      } else if (d < 0 && t > 0) {
        t -= MICROS_PER_DAY;
        d++;
      }
      return new PgInterval(months, Math.toIntExact(d), t);
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /** {@code justify_days}: each 30 days are a month, and the months and the days get the same sign. */
  public PgInterval justifyDays() {
    try {
      long m = Math.addExact((long) months, days / 30L);
      long d = days % 30L;
      if (m > 0 && d < 0) {
        d += 30;
        m--;
      } else if (m < 0 && d > 0) {
        d -= 30;
        m++;
      }
      return new PgInterval(Math.toIntExact(m), (int) d, micros);
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /** {@code justify_interval}: the hours into days, the days into months, and all three fields with one sign. */
  public PgInterval justifyInterval() {
    try {
      long d = Math.addExact((long) days, micros / MICROS_PER_DAY);
      long t = micros % MICROS_PER_DAY;
      long m = Math.addExact((long) months, d / 30L);
      d %= 30L;
      if (m > 0 && (d < 0 || d == 0 && t < 0)) {
        d += 30;
        m--;
      } else if (m < 0 && (d > 0 || d == 0 && t > 0)) {
        d -= 30;
        m++;
      }
      if (d > 0 && t < 0) {
        t += MICROS_PER_DAY;
        d--;
      } else if (d < 0 && t > 0) {
        t -= MICROS_PER_DAY;
        d++;
      }
      return new PgInterval(Math.toIntExact(m), (int) d, t);
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /** {@code make_interval(years, months, weeks, days, hours, mins, secs)}, as {@code make_interval} of timestamp.c computes it. */
  public static PgInterval make(final int years, final int months, final int weeks, final int days, final int hours, final int mins,
      final double secs) {
    if (Double.isNaN(secs) || Double.isInfinite(secs))
      throw intervalOutOfRange();
    try {
      final long m = Math.addExact(Math.multiplyExact((long) years, 12L), months);
      final long d = Math.addExact(Math.multiplyExact((long) weeks, 7L), days);
      final double scaled = Math.rint(secs * MICROS_PER_SECOND);
      if (Math.abs(scaled) >= 9.2e18)
        throw intervalOutOfRange();
      final long t = Math.addExact(Math.addExact(Math.multiplyExact((long) hours, MICROS_PER_HOUR),
          Math.multiplyExact((long) mins, MICROS_PER_MINUTE)), (long) scaled);
      return new PgInterval(Math.toIntExact(m), Math.toIntExact(d), t);
    } catch (final ArithmeticException e) {
      throw intervalOutOfRange();
    }
  }

  /**
   * A timestamp plus or minus this interval, in the order of {@code timestamp_pl_interval}: the months first, with the day of the
   * month clamped to the last day of the month it lands in ({@code 31 January + 1 month} is 28 or 29 February), then the days,
   * then the time.
   */
  public static LocalDateTime add(final LocalDateTime start, final PgInterval interval, final boolean subtract) {
    // infinity plus or minus any interval is infinity
    if (PgInfinity.isInfinite(start))
      return start;
    final LocalDateTime result;
    try {
      final long sign = subtract ? -1L : 1L;
      result = start.plusMonths(sign * interval.months()).plusDays(sign * interval.days()).plus(sign * interval.micros(),
          ChronoUnit.MICROS);
    } catch (final DateTimeException | ArithmeticException e) {
      throw timestampOutOfRange();
    }
    if (result.isBefore(FIRST_TIMESTAMP) || result.getYear() > LAST_YEAR_OF_TIMESTAMP)
      throw timestampOutOfRange();
    // PostgreSQL answers these, and the text of such a year would not be the one it writes
    if (result.getYear() < 1 || result.getYear() > 9999)
      throw PostgreSQLEvaluationException.unsupported("A timestamp before the year 1 or after the year 9999 is not supported");
    return result;
  }

  /**
   * A {@code timestamptz} plus or minus this interval, as {@code timestamptz_pl_interval} computes it (fork issue #270): the
   * months on the calendar of the session, then the days on it, each time giving the local time back its instant, which a daylight
   * saving change can move; then the time part on the instant. A day is therefore 23, 24, or 25 hours there, and {@code 24 hours}
   * are always 24.
   *
   * @param start an instant at the offset zero
   */
  static OffsetDateTime add(final OffsetDateTime start, final PgInterval interval, final boolean subtract) {
    if (PgInfinity.isInfinite(start))
      return start;
    OffsetDateTime result = start;
    // an instant is moved through its local time only for a field that is not zero: a local time that occurs twice has one instant
    if (interval.months() != 0)
      result = SessionTimeZone.instant(
          add(SessionTimeZone.shown(result).toLocalDateTime(), new PgInterval(interval.months(), 0, 0L), subtract));
    if (interval.days() != 0)
      result = SessionTimeZone.instant(
          add(SessionTimeZone.shown(result).toLocalDateTime(), new PgInterval(0, interval.days(), 0L), subtract));
    return add(result.toLocalDateTime(), new PgInterval(0, 0, interval.micros()), subtract).atOffset(ZoneOffset.UTC);
  }

  private static PostgreSQLEvaluationException timestampOutOfRange() {
    return new PostgreSQLEvaluationException("22008", "timestamp out of range");
  }

  /**
   * The input function of {@code interval}.
   *
   * @param text  the text of the literal
   * @param field the field restriction of the literal in lower case ({@code day}), or {@code null} for none; see
   *              {@link #isSupportedField(String)}
   */
  public static PgInterval parse(final String text, final String field) {
    String rest = text.strip().toLowerCase(Locale.ROOT);
    if (rest.startsWith("@"))
      rest = rest.substring(1).strip();
    if (rest.isEmpty())
      throw invalid(text);
    if (rest.startsWith("p") || rest.startsWith("-p") || rest.startsWith("+p"))
      throw PostgreSQLEvaluationException.unsupported("The ISO 8601 form of an interval is not supported: \"" + text + "\"");
    if (rest.equals("infinity") || rest.equals("-infinity") || rest.equals("+infinity"))
      throw PostgreSQLEvaluationException.unsupported("An infinite interval is not supported");

    final List<String> tokens = new ArrayList<>(List.of(rest.split("\\s+")));
    boolean ago = false;
    if (tokens.size() > 1 && tokens.get(tokens.size() - 1).equals("ago")) {
      ago = true;
      tokens.remove(tokens.size() - 1);
    }

    // years, months and days are 32 bits wide each while the text is read, as in PostgreSQL: 22015 when one does not fit
    int years = 0;
    int months = 0;
    int days = 0;
    long micros = 0;
    int given = 0;
    try {
      for (int i = 0; i < tokens.size(); i++) {
        final String token = tokens.get(i);
        final Matcher time = TIME.matcher(token);
        if (time.matches()) {
          given = once(given, A_TIME, text);
          final long minutes = Long.parseLong(time.group(3));
          final long seconds = time.group(4) == null ? 0 : Long.parseLong(time.group(4));
          if (minutes > 59 || seconds > 60)
            throw outOfRange();
          long part = Math.addExact(Math.multiplyExact(Long.parseLong(time.group(2)), MICROS_PER_HOUR),
              minutes * MICROS_PER_MINUTE + seconds * MICROS_PER_SECOND);
          if (time.group(5) != null)
            part = Math.addExact(part, fractionToMicros(time.group(5)));
          micros = Math.addExact(micros, "-".equals(time.group(1)) ? -part : part);
          continue;
        }
        String quantity;
        String unit;
        final Matcher glued = GLUED.matcher(token);
        if (NUMBER.matcher(token).matches()) {
          quantity = token;
          final String next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
          if (next != null && TIME.matcher(next).matches())
            // a number in front of a time is a number of days
            unit = "day";
          else if (next != null && !NUMBER.matcher(next).matches())
            unit = tokens.get(++i);
          else
            unit = bareUnit(field);
        } else if (glued.matches()) {
          quantity = glued.group(1);
          unit = glued.group(2);
        } else if (UNREAD.matcher(token).matches())
          throw PostgreSQLEvaluationException.unsupported("This form of an interval is not supported: \"" + text + "\"");
        else
          throw invalid(text);

        final BigDecimal number = new BigDecimal(quantity.startsWith("+") ? quantity.substring(1) : quantity);
        final String name = unit(unit, text);
        given = once(given, bits(name, number), text);
        switch (name) {
        case "millennium" -> years = field(years, whole(number, unit, text), 1000);
        case "century" -> years = field(years, whole(number, unit, text), 100);
        case "decade" -> years = field(years, whole(number, unit, text), 10);
        case "year" -> years = field(years, whole(number, unit, text), 1);
        case "month" -> months = field(months, whole(number, unit, text), 1);
        case "week" -> days = field(days, whole(number, unit, text), 7);
        case "day" -> days = field(days, whole(number, unit, text), 1);
        case "hour" -> micros = Math.addExact(micros, scaled(number, MICROS_PER_HOUR));
        case "minute" -> micros = Math.addExact(micros, scaled(number, MICROS_PER_MINUTE));
        case "second" -> micros = Math.addExact(micros, scaled(number, MICROS_PER_SECOND));
        case "millisecond" -> micros = Math.addExact(micros, scaled(number, 1_000L));
        default -> micros = Math.addExact(micros, scaled(number, 1L));
        }
      }
      if (ago) {
        years = Math.negateExact(years);
        months = Math.negateExact(months);
        days = Math.negateExact(days);
        micros = Math.negateExact(micros);
      }
    } catch (final ArithmeticException | NumberFormatException e) {
      throw outOfRange();
    }
    // the years and the months together are the months of the value: PostgreSQL gives this overflow its own code
    final long total = years * 12L + months;
    if (total > Integer.MAX_VALUE || total < Integer.MIN_VALUE)
      throw new PostgreSQLEvaluationException("22008", "interval out of range");
    return restrict(new PgInterval((int) total, days, micros), field);
  }

  /** The units of the text so far with one more, which must not be one of them yet. */
  private static int once(final int given, final int unit, final String text) {
    if ((given & unit) != 0)
      throw invalid(text);
    return given | unit;
  }

  private static int bits(final String unit, final BigDecimal number) {
    return switch (unit) {
      case "microsecond" -> MICROSECOND;
      case "millisecond" -> MILLISECOND;
      // a fraction of a second gives the milliseconds and the microseconds too
      case "second" -> number.stripTrailingZeros().scale() > 0 ? ALL_SECONDS : SECOND;
      case "minute" -> MINUTE;
      case "hour" -> HOUR;
      case "day" -> 1 << 5;
      case "week" -> 1 << 6;
      case "month" -> 1 << 7;
      case "year" -> 1 << 8;
      case "decade" -> 1 << 9;
      case "century" -> 1 << 10;
      default -> 1 << 11;
    };
  }

  /** A field of 32 bits with the quantity times the scale added to it. */
  private static int field(final int value, final long quantity, final int scale) {
    return Math.addExact(value, Math.multiplyExact(Math.toIntExact(quantity), scale));
  }

  /** The unit of a bare number: the field of the literal, else the seconds of {@code interval '1'}. */
  private static String bareUnit(final String field) {
    return field == null ? "second" : field;
  }

  /** The name of a unit word as one of the units this parser keeps, or the error PostgreSQL gives for an unknown word. */
  private static String unit(final String word, final String text) {
    switch (word) {
    case "mil", "mils", "millennia", "millennium", "millenniums":
      return "millennium";
    case "c", "cent", "century", "centuries":
      return "century";
    case "dec", "decs", "decade", "decades":
      return "decade";
    case "y", "yr", "yrs", "year", "years":
      return "year";
    case "mon", "mons", "month", "months":
      return "month";
    case "w", "week", "weeks":
      return "week";
    case "d", "day", "days":
      return "day";
    case "h", "hr", "hrs", "hour", "hours":
      return "hour";
    case "m", "min", "mins", "minute", "minutes":
      return "minute";
    case "s", "sec", "secs", "second", "seconds":
      return "second";
    case "ms", "msec", "msecs", "msecond", "mseconds", "millisecond", "milliseconds":
      return "millisecond";
    case "us", "usec", "usecs", "usecond", "useconds", "microsecond", "microseconds":
      return "microsecond";
    default:
      throw invalid(text);
    }
  }

  /** A quantity of years, months, weeks or days: whole, as the prototype does not carry a fraction down into smaller fields. */
  private static long whole(final BigDecimal number, final String unit, final String text) {
    if (number.stripTrailingZeros().scale() > 0)
      throw PostgreSQLEvaluationException.unsupported("A fractional number of " + unit + " in an interval is not supported: \"" + text
          + "\"");
    return number.longValueExact();
  }

  /** A quantity of a time unit in microseconds, rounded to one microsecond. */
  private static long scaled(final BigDecimal number, final long unitMicros) {
    return number.multiply(BigDecimal.valueOf(unitMicros)).setScale(0, RoundingMode.HALF_EVEN).longValueExact();
  }

  /** The digits after the decimal point of a second as microseconds, rounded. */
  private static long fractionToMicros(final String digits) {
    return new BigDecimal("0." + digits).multiply(BigDecimal.valueOf(MICROS_PER_SECOND)).setScale(0, RoundingMode.HALF_EVEN)
        .longValueExact();
  }

  /**
   * The restriction of a single field ({@code interval '1 year 2 months' year} is one year): the fields smaller than the named
   * one are dropped, as {@code AdjustIntervalForTypmod} does.
   */
  private static PgInterval restrict(final PgInterval value, final String field) {
    if (field == null)
      return value;
    switch (field) {
    case "year":
      return new PgInterval(value.months() / 12 * 12, 0, 0L);
    case "month":
      return new PgInterval(value.months(), 0, 0L);
    case "day":
      return new PgInterval(value.months(), value.days(), 0L);
    case "hour":
      return new PgInterval(value.months(), value.days(), value.micros() / MICROS_PER_HOUR * MICROS_PER_HOUR);
    case "minute":
      return new PgInterval(value.months(), value.days(), value.micros() / MICROS_PER_MINUTE * MICROS_PER_MINUTE);
    default:
      return value;
    }
  }

  private static PostgreSQLEvaluationException invalid(final String text) {
    return new PostgreSQLEvaluationException("22007", "invalid input syntax for type interval: \"" + text + "\"");
  }

  private static PostgreSQLEvaluationException outOfRange() {
    return new PostgreSQLEvaluationException("22015", "interval field value out of range");
  }
}
