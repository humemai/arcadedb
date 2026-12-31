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

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The names of the fields of {@code extract} and {@code date_part} as PostgreSQL 18 reads them: it has several spellings for one
 * field and compares only the first ten characters. A name that PostgreSQL knows and the value does not have, or that the
 * language lacks, is {@code 0A000}; any other name is left as it is, for the caller to answer {@code 22023} (fork issue #206).
 */
final class DateUnits {
  private static final int MAX_LENGTH = 10;

  private static final Map<String, String> FIELDS  = new HashMap<>();
  /** Words of PostgreSQL's dates that are no field. */
  private static final Set<String>         SPECIAL = Set.of("infinity", "+infinity", "-infinity", "now", "today", "tomorrow",
      "yesterday", "allballs", "julian", "j", "jd");

  static {
    field("microseconds", "microsecon", "us", "usec", "useconds", "usecs");
    field("milliseconds", "millisecon", "ms", "msec", "mseconds", "msecs");
    field("second", "second", "s", "sec", "seconds", "secs");
    field("minute", "minute", "m", "mm", "min", "mins", "minutes");
    field("hour", "hour", "h", "hours", "hr", "hrs");
    field("day", "day", "d", "days");
    field("week", "week", "w", "weeks");
    field("month", "month", "mon", "mons", "months");
    field("quarter", "quarter", "qtr");
    field("year", "year", "y", "years", "yr", "yrs");
    field("decade", "decade", "dec", "decades", "decs");
    field("century", "century", "c", "cent", "centuries");
    field("millennium", "millennium", "mil", "millennia", "mils");
    field("timezone", "timezone");
    field("timezone_hour", "timezone_h");
    field("timezone_minute", "timezone_m");
    for (final String name : new String[] { "dow", "doy", "epoch", "isodow", "isoyear" })
      field(name, name);
  }

  private DateUnits() {
  }

  /** The names that a field can have. */
  private static final Set<String> NAMES = Set.copyOf(FIELDS.values());

  /**
   * The field of a name that has to be one even though the value is an infinity, which no field is read from: a name that is none
   * is {@code 22023} as it is for any other value, and not an answer (fork issue #670).
   *
   * @param unit    what {@link #read} gave for {@code written}
   * @param written the name as the statement gives it
   * @param type    the name of the type of the value, for the message
   */
  static String known(final String unit, final String written, final String type) {
    if (!NAMES.contains(unit))
      throw new PostgreSQLEvaluationException("22023", "unit \"" + written + "\" not recognized for type " + type);
    return unit;
  }

  private static void field(final String field, final String... spellings) {
    for (final String spelling : spellings)
      FIELDS.put(spelling, field);
  }

  /**
   * @param written the name as the statement gives it
   * @param type    the name of the type of the value, for the message
   * @param zoned   whether the value has a time zone
   */
  static String read(final String written, final String type, final boolean zoned) {
    final String lower = written.toLowerCase(Locale.ROOT);
    final String key = lower.length() > MAX_LENGTH ? lower.substring(0, MAX_LENGTH) : lower;
    final String field = FIELDS.get(key);
    if (SPECIAL.contains(key) || !zoned && field != null && field.startsWith("timezone"))
      throw PostgreSQLEvaluationException.unsupported("unit \"" + written + "\" not supported for type " + type);
    return field != null ? field : lower;
  }
}
