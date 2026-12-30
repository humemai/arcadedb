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

import com.arcadedb.query.postgresql.ast.Expression;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.arcadedb.query.postgresql.eval.PgType.*;

/**
 * Which expressions have a value for every row, and never an error: only a condition of such a kind may be tested on more rows than the
 * statement says, as when it moves into a query of {@code FROM} or from {@code HAVING} to {@code WHERE} (fork issues #990 and #997).
 *
 * <p>{@link #FUNCTIONS} and {@link #CASTS} are the whole list. {@code NeverFailsTest} and {@code PostgreSQLNeverFailsAgainstPostgresTest} run
 * each entry over the edge values of its types, here and on PostgreSQL 18: an entry that fails for one of them does not belong here. So
 * {@code extract(year FROM ...)} is missing, as an infinite date has no year in a {@code numeric} here, and {@code abs} of an integer, as
 * the smallest one has none. The edges of a date and a timestamp are the years 1 and 9999, as the language has no others.
 */
public final class NeverFails {
  private static final Set<PgType> TEXTS     = Set.of(TEXT, VARCHAR, BPCHAR);
  private static final Set<PgType> TIMESTAMPS = Set.of(TIMESTAMP, TIMESTAMPTZ);
  private static final Set<PgType> DATES     = Set.of(DATE, TIMESTAMP, TIMESTAMPTZ);
  /** The types for which {@link #canFailBeside} has another one. */
  private static final Set<PgType> MAY_NOT_CONVERT = Set.of(DATE, TIMESTAMP);

  /**
   * A function, or the operator {@code ||}.
   *
   * @param units     the values of a first argument that is a constant, {@code null} for a function without one
   * @param arguments the types that each of the other arguments may have
   */
  public record Signature(String name, Set<String> units, List<Set<PgType>> arguments) {
    private boolean takes(final List<Expression> given, final Function<Expression, Evaluable> compiled) {
      final int first = units == null ? 0 : 1;
      if (given.size() != first + arguments.size()
          || units != null && !(given.get(0) instanceof Expression.StringLiteral unit && units.contains(unit.value().toLowerCase(Locale.ROOT))))
        return false;
      for (int i = 0; i < arguments.size(); i++)
        if (!takes(arguments.get(i), given.get(first + i), compiled))
          return false;
      return true;
    }

    /** A text in quotes is one value for all rows. */
    private static boolean takes(final Set<PgType> types, final Expression argument, final Function<Expression, Evaluable> compiled) {
      return argument instanceof Expression.StringLiteral && types.contains(TEXT) || types.contains(compiled.apply(argument).type());
    }
  }

  public static final List<Signature> FUNCTIONS = List.of(
      new Signature("lower", null, List.of(TEXTS)),
      new Signature("upper", null, List.of(TEXTS)),
      new Signature("length", null, List.of(TEXTS)),
      new Signature("char_length", null, List.of(TEXTS)),
      new Signature("character_length", null, List.of(TEXTS)),
      new Signature("btrim", null, List.of(TEXTS)),
      new Signature("btrim", null, List.of(TEXTS, TEXTS)),
      new Signature("ltrim", null, List.of(TEXTS)),
      new Signature("ltrim", null, List.of(TEXTS, TEXTS)),
      new Signature("rtrim", null, List.of(TEXTS)),
      new Signature("rtrim", null, List.of(TEXTS, TEXTS)),
      new Signature("||", null, List.of(TEXTS, TEXTS)),
      new Signature("abs", null, List.of(Set.of(NUMERIC, FLOAT4, FLOAT8))),
      new Signature("date_trunc", Set.of("microseconds", "milliseconds", "second", "minute", "hour", "day", "week", "month", "quarter", "year",
          "decade", "century", "millennium"), List.of(DATES)),
      new Signature("date_part", Set.of("microseconds", "milliseconds", "second", "minute", "hour", "day", "dow", "isodow", "doy", "week", "month",
          "quarter", "year", "isoyear", "decade", "century", "millennium", "epoch"), List.of(DATES)),
      new Signature("extract", Set.of("day", "dow", "isodow", "doy", "week", "month", "quarter"), List.of(DATES)),
      new Signature("extract", Set.of("microseconds", "milliseconds", "second", "minute", "hour"), List.of(TIMESTAMPS)));

  /** By type, the types without a length or a precision that each of its values can be cast to. */
  public static final Map<PgType, Set<PgType>> CASTS = Map.ofEntries(
      Map.entry(BOOL, Set.of(TEXT, VARCHAR)),
      Map.entry(INT2, Set.of(INT2, INT4, INT8, NUMERIC, FLOAT4, FLOAT8, TEXT, VARCHAR)),
      Map.entry(INT4, Set.of(INT4, INT8, NUMERIC, FLOAT4, FLOAT8, TEXT, VARCHAR)),
      Map.entry(INT8, Set.of(INT8, NUMERIC, FLOAT4, FLOAT8, TEXT, VARCHAR)),
      Map.entry(NUMERIC, Set.of(NUMERIC, TEXT, VARCHAR)),
      Map.entry(FLOAT4, Set.of(FLOAT4, FLOAT8, TEXT, VARCHAR)),
      Map.entry(FLOAT8, Set.of(FLOAT8, TEXT, VARCHAR)),
      Map.entry(TEXT, Set.of(TEXT, VARCHAR)),
      Map.entry(VARCHAR, Set.of(TEXT, VARCHAR)),
      Map.entry(BPCHAR, Set.of(TEXT, VARCHAR)),
      Map.entry(DATE, Set.of(DATE, TIMESTAMP, TEXT, VARCHAR)),
      Map.entry(TIMESTAMP, Set.of(TIMESTAMP, DATE, TEXT, VARCHAR)),
      Map.entry(TIMESTAMPTZ, Set.of(TIMESTAMPTZ, TIMESTAMP, DATE, TEXT, VARCHAR)),
      Map.entry(TIME, Set.of(TIME, TEXT, VARCHAR)),
      Map.entry(INTERVAL, Set.of(INTERVAL, TEXT, VARCHAR)),
      Map.entry(UUID, Set.of(UUID, TEXT, VARCHAR)),
      Map.entry(JSON, Set.of(JSON, TEXT, VARCHAR)),
      Map.entry(JSONB, Set.of(JSONB, TEXT, VARCHAR)),
      Map.entry(ENUM, Set.of(TEXT, VARCHAR)));

  private NeverFails() {
  }

  /**
   * Whether an expression never fails. A part that reads no column has one value for all rows, which is not looked at.
   *
   * @param compiled compiles a part of it, for its type
   */
  public static boolean test(final Expression expression, final Function<Expression, Evaluable> compiled) {
    return !readsColumn(expression) || switch (expression) {
      case Expression.BinaryOp op -> partsOf(op, compiled) && switch (op.operator()) {
        case AND, OR, CONTAINS, CONTAINED_BY, OVERLAPS, JSON_FIELD, JSON_FIELD_TEXT, JSON_PATH, JSON_PATH_TEXT, JSON_EXISTS, JSON_EXISTS_ANY,
             JSON_EXISTS_ALL -> true;
        case EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL, IS_DISTINCT_FROM, IS_NOT_DISTINCT_FROM ->
            areComparable(List.of(op.left(), op.right()), compiled);
        case CONCAT -> isListed("||", List.of(op.left(), op.right()), compiled);
        default -> false;
      };
      case Expression.UnaryOp op -> (op.operator() == Expression.UnaryOperator.NOT || op.operator().isCollation()) && partsOf(op, compiled);
      case Expression.SpecialFunction call -> (call.kind() == Expression.SpecialFunctionKind.COALESCE || call.kind() == Expression.SpecialFunctionKind.NULLIF)
          && partsOf(call, compiled) && areComparable(call.args(), compiled);
      case Expression.InList in -> partsOf(in, compiled) && areComparable(Stream.concat(Stream.of(in.operand()), in.values().stream()).toList(), compiled);
      case Expression.Between between -> partsOf(between, compiled) && areComparable(List.of(between.operand(), between.low(), between.high()), compiled);
      case Expression.Quantified any -> partsOf(any, compiled) && isComparable(any, compiled);
      // the type of the column of the subquery is not looked at
      case Expression.InSubquery in -> partsOf(in, compiled) && !MAY_NOT_CONVERT.contains(compiled.apply(in.operand()).type());
      // a pattern that ends in its escape character is an error
      case Expression.Like like -> test(like.operand(), compiled) && !readsColumn(like.pattern()) && (like.escape() == null || !readsColumn(like.escape()));
      case Expression.Cast cast -> partsOf(cast, compiled) && isListed(cast, compiled);
      case Expression.FunctionCall call -> !call.star() && !call.distinct() && call.over() == null && call.filter() == null && call.orderBy().isEmpty()
          && partsOf(call, compiled) && isListed(call.name().get(call.name().size() - 1).value(), call.args(), compiled);
      case Expression.Case choice -> partsOf(choice, compiled) && areComparable(ExpressionCompiler.children(choice), compiled);
      case Expression.ArrayConstructor array -> partsOf(array, compiled) && areComparable(array.elements(), compiled);
      default -> partsOf(expression, compiled);
    };
  }

  private static boolean partsOf(final Expression expression, final Function<Expression, Evaluable> compiled) {
    return ExpressionCompiler.children(expression).stream().allMatch(part -> test(part, compiled));
  }

  private static boolean readsColumn(final Expression expression) {
    return expression instanceof Expression.ColumnRef || ExpressionCompiler.children(expression).stream().anyMatch(NeverFails::readsColumn);
  }

  private static boolean isListed(final String name, final List<Expression> arguments, final Function<Expression, Evaluable> compiled) {
    return FUNCTIONS.stream().anyMatch(function -> function.name().equals(name) && function.takes(arguments, compiled));
  }

  private static boolean isListed(final Expression.Cast cast, final Function<Expression, Evaluable> compiled) {
    final Evaluable to = compiled.apply(cast);
    // a regclass is a text here, and has a name of its own
    return cast.type().modifiers().isEmpty() && to.typeName().equals(to.type().typeName())
        && CASTS.getOrDefault(compiled.apply(cast.operand()).type(), Set.of()).contains(to.type());
  }

  /** Whether each value can take the type that they are compared in. One that reads no column is not looked at. */
  private static boolean areComparable(final List<Expression> values, final Function<Expression, Evaluable> compiled) {
    final Set<PgType> read = values.stream().filter(NeverFails::readsColumn).map(value -> compiled.apply(value).type()).collect(Collectors.toSet());
    return read.stream().noneMatch(MAY_NOT_CONVERT::contains)
        || values.stream().map(value -> compiled.apply(value).type()).noneMatch(other -> read.stream().anyMatch(type -> canFailBeside(type, other)));
  }

  /** {@link #areComparable} for a value and the elements of an array. */
  private static boolean isComparable(final Expression.Quantified any, final Function<Expression, Evaluable> compiled) {
    final PgType operand = compiled.apply(any.operand()).type();
    final String array = compiled.apply(any.array()).typeName();
    final PgType element = ValueInput.elementType(array);
    // An untyped array literal takes the operand's type. Only a value read from a column might need a conversion.
    if (element == null)
      return !readsColumn(any.array());
    return !(readsColumn(any.operand()) && canFailBeside(operand, element)) && !(readsColumn(any.array()) && canFailBeside(element, operand));
  }

  /**
   * Whether a value of this type can be an error where it is compared with one of the other type: it becomes one of that type, and the
   * first or the last day can be outside the years 1 to 9999 in the time zone of the session. A {@code numeric} that is too large for a
   * {@code double precision} is infinite there, and an error only in PostgreSQL.
   */
  public static boolean canFailBeside(final PgType type, final PgType other) {
    return MAY_NOT_CONVERT.contains(type) && other == TIMESTAMPTZ;
  }
}
