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

import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.catalog.UndeclaredColumns;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.TypeModifier;
import com.arcadedb.serializer.json.JSONObject;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * What {@code ADD COLUMN} takes over of the values that records hold already (fork issue #1135): a value of the kind of the column
 * that it holds exactly. Nothing is read from a text into another kind, and nothing is rounded or cut, which the casts and input
 * functions of PostgreSQL do without a word.
 */
final class TakenOverValues {
  /** The answer for a value that the column does not take over. */
  static final Object REFUSED = new Object();

  private TakenOverValues() {
  }

  /** The value of the column for what a record holds, or {@link #REFUSED}. */
  static Object of(final Object held, final Column column) {
    final ColumnType to = column.type();
    final Object source = source(held, to);
    if (source == REFUSED)
      return REFUSED;
    final PgType from = switch (source) {
      case String ignored -> PgType.UNKNOWN;
      case List<?> ignored when to != ColumnType.JSONB -> PgType.UNKNOWN;
      default -> PgType.of(to);
    };
    try {
      final Object value = Assignments.convert(source, from, column);
      // a char(n) cuts the spaces over its length without a word, which here are part of the value
      if (to == ColumnType.BPCHAR && column.modifier() != null && held instanceof String text
          && text.codePointCount(0, text.length()) > column.modifier().size())
        return REFUSED;
      return same(held, value, to) ? value : REFUSED;
    } catch (final PostgreSQLEvaluationException e) {
      // out of range, or longer than the column
      return REFUSED;
    }
  }

  /** What the assignment to the column is given for a value of its kind: a number as its text, and a time in UTC. */
  private static Object source(final Object held, final ColumnType to) {
    if (to == ColumnType.JSONB)
      return held == JSONObject.NULL || (held instanceof Map<?, ?> || list(held) != null) && isJson(held) ?
          Jsonb.ofStored(held) : REFUSED;
    if (to.isArray() || to == ColumnType.VECTOR) {
      final List<?> items = list(held);
      if (items == null)
        return REFUSED;
      final List<Object> out = new ArrayList<>(items.size());
      for (final Object item : items) {
        final Object source = item == null ? null : source(item, elementType(to));
        if (source == REFUSED)
          return REFUSED;
        // a vector is made of numbers, and not of their texts
        out.add(to == ColumnType.VECTOR ? item : source);
      }
      return out;
    }
    return switch (to) {
      case INT2, INT4, INT8, FLOAT4, FLOAT8, NUMERIC -> held instanceof Number number ? text(number) : REFUSED;
      case TEXT, VARCHAR, BPCHAR, ENUM -> held instanceof String ? held : REFUSED;
      case DATE, TIMESTAMP, TIMESTAMPTZ -> {
        final LocalDateTime utc = utc(held);
        // a column holds microseconds, and a date and a timestamp have no zone
        if (utc == null || utc.getNano() % 1000 != 0 || to != ColumnType.TIMESTAMPTZ && hasOffset(held))
          yield REFUSED;
        yield to == ColumnType.DATE ? utc.toLocalDate() : to == ColumnType.TIMESTAMP ? utc : utc.atOffset(ZoneOffset.UTC);
      }
      // boolean, time, uuid and bytea
      default -> UndeclaredColumns.typeOfValue(held) == to ? held : REFUSED;
    };
  }

  /** Whether the assignment kept all of the value: it rounds a number, and cuts a time and the spaces at the end of a string. */
  private static boolean same(final Object held, final Object value, final ColumnType to) {
    if (to == ColumnType.JSONB)
      return true;
    if (to.isArray() || to == ColumnType.VECTOR) {
      final List<?> items = list(held);
      final List<?> out = list(value);
      if (out == null || out.size() != items.size())
        return false;
      for (int i = 0; i < items.size(); i++)
        if (items.get(i) != null && !same(items.get(i), out.get(i), elementType(to)))
          return false;
      return true;
    }
    return switch (to) {
      case INT2, INT4, INT8, FLOAT4, FLOAT8, NUMERIC -> sameNumber(text((Number) held), value);
      case TEXT, VARCHAR, ENUM -> held.equals(value.toString());
      // spaces at the end of a char(n) mean nothing
      case BPCHAR -> TypeModifier.withoutBlanks((String) held).equals(TypeModifier.withoutBlanks(value.toString()));
      case DATE, TIMESTAMP, TIMESTAMPTZ -> utc(held).equals(utc(value));
      default -> true;
    };
  }

  private static ColumnType elementType(final ColumnType to) {
    return to == ColumnType.VECTOR ? ColumnType.FLOAT4 : to.elementType();
  }

  private static String text(final Number number) {
    final String written = number.toString();
    // 2.0 is the integer 2; NaN and Infinity are no decimals
    return written.endsWith("NaN") || written.endsWith("Infinity") ? written
        : new BigDecimal(written).stripTrailingZeros().toPlainString();
  }

  private static boolean sameNumber(final String held, final Object value) {
    final String written = value.toString();
    if (held.equals(written))
      return true;
    final boolean approximate = value instanceof Float || value instanceof Double;
    if (approximate && !Double.isFinite(((Number) value).doubleValue()) || held.endsWith("NaN") || held.endsWith("Infinity"))
      return false;
    final BigDecimal number = new BigDecimal(held);
    // also the exact value of a float, which a float4 that was widened to a float8 has
    return number.compareTo(new BigDecimal(written)) == 0
        || approximate && number.compareTo(BigDecimal.valueOf(((Number) value).doubleValue())) == 0;
  }

  /** Whether the value is one that JSON holds as it is. */
  private static boolean isJson(final Object value) {
    if (value == null || value == JSONObject.NULL || value instanceof String || value instanceof Boolean)
      return true;
    if (value instanceof Number number)
      return Double.isFinite(number.doubleValue());
    if (value instanceof Map<?, ?> map)
      return map.keySet().stream().allMatch(key -> key instanceof String) && map.values().stream().allMatch(TakenOverValues::isJson);
    final List<?> items = list(value);
    return items != null && items.stream().allMatch(TakenOverValues::isJson);
  }

  private static boolean hasOffset(final Object value) {
    return value instanceof ZonedDateTime zoned && zoned.getOffset().getTotalSeconds() != 0
        || value instanceof OffsetDateTime offset && offset.getOffset().getTotalSeconds() != 0;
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
    // bytes are one value
    if (value instanceof byte[])
      return null;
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
