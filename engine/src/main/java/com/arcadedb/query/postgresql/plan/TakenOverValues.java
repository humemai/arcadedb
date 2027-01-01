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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.serializer.json.JSONObject;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether the value that {@code ADD COLUMN} reads into its type, for what a record holds already (fork issue #1135), says all
 * that the record held. The casts and input functions of PostgreSQL round numbers and drop the time, the zone or digits of a
 * second without a word, which is right for a value that a statement writes and wrong for one that is there.
 */
final class TakenOverValues {
  private static final Pattern BELOW_MICROSECONDS = Pattern.compile("\\.\\d{6}0*[1-9]");
  private static final Pattern TIME_AND_REST      = Pattern.compile("(\\d{1,2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d+))?)?(.*)$");
  private static final Pattern NO_OFFSET          = Pattern.compile("(?i)\\s*(Z|UTC|GMT|[+-]00(:?00){0,2})?(\\s*[AP]M)?(\\s*BC)?\\s*");

  private TakenOverValues() {
  }

  static boolean isDateTime(final ColumnType type) {
    return type == ColumnType.DATE || type == ColumnType.TIME || type == ColumnType.TIMESTAMP || type == ColumnType.TIMESTAMPTZ;
  }

  /**
   * The value, and each element of a list for an array type, with a time as a value of the column type in UTC. Whether that drops
   * something is what {@link #keeps} says.
   */
  static Object inUtc(final Object held, final ColumnType to) {
    if (to.isArray() && held instanceof Collection<?> items) {
      final List<Object> out = new ArrayList<>(items.size());
      for (final Object item : items)
        out.add(inUtc(item, to.elementType()));
      return out;
    }
    final LocalDateTime utc = utc(held);
    if (utc == null)
      return held;
    if (to == ColumnType.TIMESTAMP)
      return utc;
    if (to == ColumnType.DATE)
      return utc.toLocalDate();
    // a date is midnight of the session for a timestamptz, as this language reads it
    return to == ColumnType.TIMESTAMPTZ && !(held instanceof LocalDate) ? utc.atOffset(ZoneOffset.UTC) : held;
  }

  static boolean keeps(final Object held, final Object converted, final ColumnType to) {
    final Object value = converted instanceof Jsonb.Scalar scalar ? scalar.value() : converted;
    if (held == null || held == JSONObject.NULL)
      return value == null || value == JSONObject.NULL;
    if (value == null)
      return false;
    if (held instanceof String text)
      return keepsText(text, value, to);
    if (utc(held) != null)
      return keepsTime(held, value, to);
    if (held instanceof LocalTime time)
      return time.getNano() % 1000 == 0;
    if (held instanceof Number number)
      return value instanceof Number || value instanceof String ? sameNumber(number.toString(), value) : true;
    if (held instanceof Map<?, ?> map)
      return !(value instanceof Map<?, ?> other) || map.size() == other.size() && map.entrySet().stream()
          .allMatch(e -> other.containsKey(e.getKey()) && keeps(e.getValue(), other.get(e.getKey()), ColumnType.JSONB));
    final List<?> items = list(held);
    return items == null || keepsElements(items, value, to);
  }

  private static boolean keepsElements(final List<?> items, final Object value, final ColumnType to) {
    final List<?> out = list(value);
    // a text or a JSON string of the whole list
    if (out == null)
      return true;
    if (out.size() != items.size())
      return false;
    final ColumnType element = to.isArray() ? to.elementType() : to == ColumnType.VECTOR ? ColumnType.FLOAT4 : ColumnType.JSONB;
    for (int i = 0; i < items.size(); i++)
      if (!keeps(items.get(i), out.get(i), element))
        return false;
    return true;
  }

  private static boolean keepsTime(final Object held, final Object value, final ColumnType to) {
    final LocalDateTime utc = utc(held);
    // a column holds microseconds: a write of the row would cut what is below them, also when this statement writes none
    if (to == ColumnType.TIME || utc.getNano() % 1000 != 0)
      return false;
    final boolean zeroOffset = !(held instanceof ZonedDateTime zoned && zoned.getOffset().getTotalSeconds() != 0
        || held instanceof OffsetDateTime offset && offset.getOffset().getTotalSeconds() != 0);
    // a date and a timestamp have no zone, so another one than UTC would be lost
    if (value instanceof LocalDate date)
      return zeroOffset && utc.equals(date.atStartOfDay());
    if (value instanceof LocalDateTime time)
      return zeroOffset && utc.equals(time);
    if (value instanceof OffsetDateTime instant)
      return held instanceof LocalDate || utc.equals(utc(instant));
    return value instanceof String;
  }

  private static boolean keepsText(final String held, final Object value, final ColumnType to) {
    switch (to) {
    case INT2, INT4, INT8, FLOAT4, FLOAT8, NUMERIC:
      return sameNumber(held.strip(), value);
    case TEXT, VARCHAR:
      return held.equals(value.toString());
    case BPCHAR:
      return held.stripTrailing().equals(value.toString().stripTrailing());
    case DATE, TIME, TIMESTAMP, TIMESTAMPTZ:
      return keepsTimeText(held.strip(), to);
    default:
      if (to != ColumnType.VECTOR && !to.isArray())
        return true;
      final List<?> out = list(value);
      final String body = held.strip();
      if (out == null || body.length() < 2)
        return true;
      // the input function has read the text, so its elements are the ones between the commas, quoted ones aside
      final List<?> items = to.isArray() ? ValueInput.parseArray(body, PgType.TEXT) : List.of((Object[]) body.substring(1, body.length() - 1).split(","));
      return keepsElements(items, out, to);
    }
  }

  private static boolean keepsTimeText(final String held, final ColumnType to) {
    // a word such as now or today would be stored as the time of this statement
    if (held.chars().noneMatch(Character::isDigit))
      return held.toLowerCase().endsWith("infinity");
    if (BELOW_MICROSECONDS.matcher(held).find())
      return false;
    final Matcher time = TIME_AND_REST.matcher(held);
    if (to == ColumnType.TIMESTAMPTZ || !time.find())
      return true;
    if (to != ColumnType.TIME && !NO_OFFSET.matcher(time.group(5)).matches())
      return false;
    return to != ColumnType.DATE || (time.group(1) + time.group(2) + (time.group(3) == null ? "" : time.group(3))
        + (time.group(4) == null ? "" : time.group(4))).chars().allMatch(c -> c == '0');
  }

  /** Whether the value is the number that the text says; a text that is no decimal number is left to the input function. */
  private static boolean sameNumber(final String held, final Object value) {
    final String written = value.toString();
    if (held.equals(written))
      return true;
    try {
      final BigDecimal number = new BigDecimal(held);
      if (value instanceof Float || value instanceof Double)
        // the shortest text of the float, or its exact value, which a float4 that was widened to a float8 has
        return Double.isFinite(((Number) value).doubleValue()) && (number.compareTo(new BigDecimal(written)) == 0
            || number.compareTo(BigDecimal.valueOf(((Number) value).doubleValue())) == 0);
      return number.compareTo(new BigDecimal(written)) == 0;
    } catch (final NumberFormatException e) {
      return true;
    }
  }

  private static LocalDateTime utc(final Object value) {
    if (value instanceof LocalDateTime time)
      return time;
    if (value instanceof LocalDate date)
      return date.atStartOfDay();
    if (value instanceof ZonedDateTime zoned)
      return LocalDateTime.ofInstant(zoned.toInstant(), ZoneOffset.UTC);
    if (value instanceof OffsetDateTime offset)
      return LocalDateTime.ofInstant(offset.toInstant(), ZoneOffset.UTC);
    if (value instanceof Instant instant)
      return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    if (value instanceof java.sql.Timestamp timestamp)
      return LocalDateTime.ofInstant(timestamp.toInstant(), ZoneOffset.UTC);
    if (value instanceof Date date)
      return LocalDateTime.ofInstant(Instant.ofEpochMilli(date.getTime()), ZoneOffset.UTC);
    if (value instanceof Calendar calendar)
      return LocalDateTime.ofInstant(calendar.toInstant(), ZoneOffset.UTC);
    return null;
  }

  private static List<?> list(final Object value) {
    if (value instanceof List<?> items)
      return items;
    if (value instanceof Collection<?> items)
      return new ArrayList<>(items);
    if (value == null || !value.getClass().isArray())
      return null;
    final int length = Array.getLength(value);
    final List<Object> out = new ArrayList<>(length);
    for (int i = 0; i < length; i++)
      out.add(Array.get(value, i));
    return out;
  }
}
