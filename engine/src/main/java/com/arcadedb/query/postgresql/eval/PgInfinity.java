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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;

/**
 * {@code 'infinity'} and {@code '-infinity'} of {@code date}, {@code timestamp} and {@code timestamptz} (fork issue #481, step 4).
 * The engine stores a date and a timestamp as a number, with no room for a special value, so each infinity is the extreme value
 * that the storage and the wire format hold, which is also what the PostgreSQL wire protocol sends for it:
 * <ul>
 * <li>a {@code date}: the day {@link Integer#MAX_VALUE} and {@link Integer#MIN_VALUE} counted from 1970-01-01, the years
 * 5881580 and -5877641 (PostgreSQL's last date is in the year 5874897);</li>
 * <li>a {@code timestamp} and a {@code timestamptz}: {@link Long#MAX_VALUE} and {@link Long#MIN_VALUE} microseconds from
 * 1970-01-01 00:00:00 (UTC), the years 294247 and -290308 (a timestamp is stored as such a count).</li>
 * </ul>
 * These values compare, sort and group as PostgreSQL's infinities do, with no code of their own: {@code -infinity} is before every
 * other value and {@code infinity} after. A text or a cast that would give one of them from a finite value is refused instead.
 * The class has no state: a value is an infinity by what it is.
 */
public final class PgInfinity {
  public static final LocalDate     DATE_POSITIVE      = LocalDate.ofEpochDay(Integer.MAX_VALUE);
  public static final LocalDate     DATE_NEGATIVE      = LocalDate.ofEpochDay(Integer.MIN_VALUE);
  public static final LocalDateTime TIMESTAMP_POSITIVE = ofMicros(Long.MAX_VALUE);
  public static final LocalDateTime TIMESTAMP_NEGATIVE = ofMicros(Long.MIN_VALUE);
  public static final OffsetDateTime INSTANT_POSITIVE  = TIMESTAMP_POSITIVE.atOffset(ZoneOffset.UTC);
  public static final OffsetDateTime INSTANT_NEGATIVE  = TIMESTAMP_NEGATIVE.atOffset(ZoneOffset.UTC);

  private PgInfinity() {
  }

  private static LocalDateTime ofMicros(final long micros) {
    return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), (int) Math.floorMod(micros, 1_000_000L) * 1000,
        ZoneOffset.UTC);
  }

  /** 1 for {@code infinity}, -1 for {@code -infinity}, 0 for any other value and for a value of another class. */
  public static int sign(final Object value) {
    if (value instanceof LocalDate date)
      return date.equals(DATE_POSITIVE) ? 1 : date.equals(DATE_NEGATIVE) ? -1 : 0;
    if (value instanceof LocalDateTime time)
      return time.equals(TIMESTAMP_POSITIVE) ? 1 : time.equals(TIMESTAMP_NEGATIVE) ? -1 : 0;
    if (value instanceof OffsetDateTime instant)
      return sign(instant.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
    return 0;
  }

  public static boolean isInfinite(final Object value) {
    return sign(value) != 0;
  }

  /** The infinity of the sign for a type of a date or a time: a {@link LocalDate}, a {@link LocalDateTime} or an {@link OffsetDateTime}. */
  public static Object of(final PgType type, final int sign) {
    return switch (type) {
      case DATE -> sign > 0 ? DATE_POSITIVE : DATE_NEGATIVE;
      case TIMESTAMP -> sign > 0 ? TIMESTAMP_POSITIVE : TIMESTAMP_NEGATIVE;
      case TIMESTAMPTZ -> sign > 0 ? INSTANT_POSITIVE : INSTANT_NEGATIVE;
      default -> throw new IllegalArgumentException("No infinity of " + type);
    };
  }

  /** 1 or -1 when the text is {@code infinity}, {@code -infinity} or {@code +infinity} in any case with blanks around it, else 0. */
  public static int word(final String text) {
    final String s = text.strip().toLowerCase(Locale.ROOT);
    return switch (s) {
      case "infinity", "+infinity" -> 1;
      case "-infinity" -> -1;
      default -> 0;
    };
  }

  /** The text of an infinity, as PostgreSQL writes it. */
  public static String text(final int sign) {
    return sign > 0 ? "infinity" : "-infinity";
  }
}
