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

import com.arcadedb.exception.ValidationException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.ColumnType;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.JsonbText;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.postgresql.eval.PgInterval;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.ValueInput;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * The rule that decides which value a column takes, as PostgreSQL's assignment casts have it: a string literal (and a text
 * parameter) is read with the input function of the type of the column ({@code 22P02} for a bad text, {@code 22003} out of
 * range); the numeric types convert to one another, with rounding to an integer and the range of the target checked; anything
 * converts to {@code text} and {@code varchar}; {@code date} and {@code timestamp} convert to one another. Everything else
 * (text to a number, a number to a boolean) is {@code 42804}, and needs a cast in the statement, as in PostgreSQL.
 *
 * <p>A column of {@code jsonb}, {@code bytea}, an array or {@code vector} takes a value of its own type or one of unknown type (a
 * string literal, a parameter), which {@link ValueInput} reads. An array also takes an array whose elements can be assigned to
 * its element type, and a {@code vector} takes an array of numbers, as pgvector's assignment casts do. How the record holds such
 * a value is the business of {@link StoredValues}.
 */
final class Assignments {
  private Assignments() {
  }

  static PgType typeOf(final Column column) {
    return PgType.of(column.type());
  }

  /** A parameter of a described statement that goes into the column has the type of the column. */
  static void inferParameter(final Evaluable value, final Column column) {
    if (column.type().isArray())
      ExpressionCompiler.inferArrayParameter(value, arrayName(column));
    else
      ExpressionCompiler.inferParameter(value, typeOf(column));
  }

  /** The name of the type of an array column, {@code _text}. */
  static String arrayName(final Column column) {
    return "_" + column.type().elementType().typeName();
  }

  /**
   * Checks at plan time that a value of type {@code from} can go into the column, so that the error comes before any row is
   * read, and for an empty table too.
   */
  static void check(final PgType from, final String fromTypeName, final Column column) {
    final PgType to = typeOf(column);
    if (to == PgType.ENUM) {
      // a string literal is read by the input function of the type; text and the other enum types have no assignment cast to it
      if (from == PgType.UNKNOWN || from == PgType.ENUM && column.typeName().equals(fromTypeName))
        return;
      throw PostgreSQLEvaluationException.mismatch("column \"" + column.name() + "\" is of type " + column.typeName()
          + " but expression is of type " + nameOf(from, fromTypeName));
    }
    if (to == PgType.ARRAY || to == PgType.VECTOR) {
      if (from == PgType.UNKNOWN || (from == to && to == PgType.VECTOR) || assignableArray(from, fromTypeName, column))
        return;
      throw PostgreSQLEvaluationException.mismatch(
          "column \"" + column.name() + "\" is of type " + column.type() + " but expression is of type " + nameOf(from, fromTypeName));
    }
    if (from == to || from == PgType.UNKNOWN || to.isText())
      return;
    if (from.isNumber() && to.isNumber())
      return;
    if (from.isDateTime() && to.isDateTime())
      return;
    // the assignment casts of PostgreSQL 18 from timestamp and timestamptz to time
    if (to == PgType.TIME && (from == PgType.TIMESTAMP || from == PgType.TIMESTAMPTZ))
      return;
    // PostgreSQL has an assignment cast from json to jsonb and from jsonb to json
    if ((from == PgType.JSON && to == PgType.JSONB) || (from == PgType.JSONB && to == PgType.JSON))
      return;
    throw PostgreSQLEvaluationException.mismatch(
        "column \"" + column.name() + "\" is of type " + to.displayName() + " but expression is of type "
            + nameOf(from, fromTypeName));
  }

  /** The type of a value as a message names it: an enum type by its own name, an array by the type of its elements. */
  private static String nameOf(final PgType type, final String typeName) {
    if (type == PgType.ENUM)
      return typeName;
    if (type != PgType.ARRAY || !typeName.startsWith("_"))
      return type.displayName();
    if (ValueInput.isEnumArray(typeName))
      return ValueInput.shownType(typeName);
    final PgType element = ValueInput.elementType(typeName);
    return (element == null ? typeName.substring(1) : element.displayName()) + "[]";
  }

  private static boolean assignableArray(final PgType from, final String fromTypeName, final Column column) {
    if (column.type() == ColumnType.VECTOR) {
      if (from != PgType.ARRAY)
        return false;
      final PgType element = ValueInput.elementType(fromTypeName);
      // pgvector has assignment casts from integer[], real[], double precision[] and numeric[]
      return element == null || (element.isNumber() && element != PgType.INT8);
    }
    final PgType target = PgType.of(column.type().elementType());
    if (from == PgType.VECTOR)
      return target == PgType.FLOAT4;
    if (from != PgType.ARRAY)
      return false;
    final PgType element = ValueInput.elementType(fromTypeName);
    return element == null || element == target || target.isString() || (element.isNumber() && target.isNumber())
        || (element.isDateTime() && target.isDateTime());
  }

  /**
   * The value in the class of the type of the column; {@code from} is {@link PgType#UNKNOWN} for a string literal and for a
   * parameter whose Java value the column types. A column with a length, or a precision and a scale, then takes it as the engine
   * does for every language (fork issue #226): a number rounded to the scale ({@code 22003} when it does not fit), a string of at
   * most that many characters, spaces over the limit cut off ({@code 22001} otherwise).
   */
  static Object convert(final Object value, final PgType from, final Column column) {
    final Object converted = cut(converted(value, from, column), column.fractionDigits());
    if (converted == null || column.modifier() == null)
      return converted;
    try {
      return column.modifier().assign(converted);
    } catch (final ValidationException e) {
      throw new PostgreSQLEvaluationException(WriteErrors.validationState(e.getKind()), e.getMessage(), e);
    }
  }

  /**
   * A value of a datetime type cut to {@code digits} digits of a second, as the engine and the {@code sql} language cut it (fork
   * issue #1107), so that a lookup asks for what a record holds. {@code infinity} is refused below microseconds: the microseconds
   * that make the value infinity would be cut, which would leave a date.
   */
  static Object cut(final Object value, final int digits) {
    if (digits == Column.MICROSECONDS || value == null)
      return value;
    if (PgInfinity.isInfinite(value))
      throw new PostgreSQLFeatureNotSupportedException("infinity in a column of type timestamp(" + digits + ") is not supported by"
          + " the postgresql language", "Declare the column timestamp, which keeps infinity, or write NULL");
    final ChronoUnit unit = digits == 0 ? ChronoUnit.SECONDS : ChronoUnit.MILLIS;
    if (value instanceof LocalDateTime time)
      return time.truncatedTo(unit);
    return value instanceof OffsetDateTime instant ? instant.truncatedTo(unit) : value;
  }

  private static Object converted(final Object value, final PgType from, final Column column) {
    if (value == null)
      return null;
    final PgType to = typeOf(column);
    // an array of the labels of an enum type is written to a text column as array_out writes it (fork issue #999)
    if (from == PgType.ARRAY && to.isText() && value instanceof List<?> items
        && items.stream().allMatch(item -> item == null || item instanceof EnumValue))
      return ExpressionCompiler.arrayText(items, PgType.ENUM);
    switch (to) {
    case JSONB:
      return ValueInput.toJson(value);
    case JSON:
      return jsonText(value, from);
    case TIME:
      // the text that the STRING property of a time column holds (fork issue #481)
      return Casts.formatTime(value instanceof java.time.LocalTime time ? time
          : from == PgType.TIMESTAMP || from == PgType.TIMESTAMPTZ ? (java.time.LocalTime) Casts.cast(value, from, PgType.TIME, null)
          : (java.time.LocalTime) Casts.parse(value.toString(), PgType.TIME));
    case INTERVAL:
      // the text that the STRING property of an interval column holds (fork issue #481)
      return (value instanceof PgInterval interval ? interval : (PgInterval) Casts.parse(value.toString(), PgType.INTERVAL)).toText();
    case BYTEA:
      return ValueInput.toBytes(value);
    case ARRAY:
      return ValueInput.toArray(value, PgType.of(column.type().elementType()));
    case VECTOR:
      return ValueInput.toVector(value);
    case ENUM:
      return enumLabel(value, column);
    case BPCHAR:
      // the text that the property holds; the modifier of the column takes the spaces at its end
      return value instanceof PaddedText padded ? padded.toString() : value instanceof String ? value
          : Casts.toText(value, from);
    default:
      break;
    }
    if (from == to)
      return value;
    if (from == PgType.UNKNOWN) {
      if (!(value instanceof String text))
        throw PostgreSQLEvaluationException.mismatch("column \"" + column.name() + "\" is of type " + to.displayName()
            + " and the value of the parameter is not");
      return to.isString() ? value : Casts.parse(text, to);
    }
    if (from.isString() && to.isString())
      return value;
    return Casts.cast(value, from, to, null);
  }

  /** What the {@code STRING} property of an enum column holds: the label, which has to be one of the type ({@code 22P02}). */
  private static String enumLabel(final Object value, final Column column) {
    if (value instanceof EnumValue enumValue)
      return enumValue.label();
    final String label = value.toString();
    if (column.enumType() == null || column.enumType().indexOf(label) < 0)
      throw PostgreSQLEvaluationException.invalidEnumLabel(label, column.typeName());
    return label;
  }

  /**
   * What the {@code STRING} property of a {@code json} column holds: the text as written, which has to be JSON ({@code 22P02}),
   * and for a {@code jsonb} value its text, by the assignment cast of PostgreSQL (fork issue #388).
   */
  private static String jsonText(final Object value, final PgType from) {
    if (value instanceof Json.Value json)
      return json.text();
    if (value instanceof JsonbText sent)
      return ((Json.Value) Casts.parse(sent.text(), PgType.JSON)).text();
    if (value instanceof String text && from != PgType.JSONB)
      return ((Json.Value) Casts.parse(text, PgType.JSON)).text();
    return ((Json.Value) Casts.cast(value, PgType.JSONB, PgType.JSON, null)).text();
  }
}
