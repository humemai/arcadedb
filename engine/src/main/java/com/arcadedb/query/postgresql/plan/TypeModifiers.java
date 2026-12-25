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

import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.schema.TypeModifier;

import java.math.BigInteger;
import java.util.List;

/**
 * The type of an output column with its modifier: {@code null} when the column has no modifier, {@link #UNKNOWN} when the planner
 * cannot tell. PostgreSQL finds it with {@code exprTypmod}; a recursive query compares it between its two terms (fork issue #826).
 * Every column of a table that a statement reads gets one, so its text is written only when an error shows it (fork issue #861).
 *
 * @param size       the length or the precision
 * @param scale      the scale of a {@code numeric}, else 0
 * @param dimensions how often it is an array of that type
 */
public record TypeModifiers(PgType type, int size, int scale, int dimensions) {
  public static final TypeModifiers UNKNOWN = new TypeModifiers(null, 0, 0, 0);

  /** The type of a column of a table. */
  static TypeModifiers of(final PgType type, final TypeModifier modifier) {
    // the catalog view does not say how many dimensions a vector column has
    if (type == PgType.VECTOR)
      return UNKNOWN;
    return modifier == null ? null : modifier.isNumeric() ? with(type, modifier.size(), modifier.scale()) : with(type, modifier.size());
  }

  /** The type of an expression over the columns of the scope: a column, a cast, and what gives one of its operands as it is. */
  static TypeModifiers of(final Expression expression, final RelationScope scope) {
    return switch (expression) {
      case Expression.ColumnRef reference -> scope.modifiedType(reference);
      case Expression.UnaryOp unary when unary.operator().isCollation() -> of(unary.operand(), scope);
      case Expression.Cast cast -> {
        if (cast.type().modifiers().isEmpty())
          yield null;
        final PgType type = PgType.byName(cast.type().name());
        yield with(type, ExpressionCompiler.typeModifiers(cast.type(), type));
      }
      case Expression.Case choice -> {
        // without an ELSE the last result is NULL, which has no modifier
        TypeModifiers found = choice.otherwise() == null ? null : of(choice.otherwise(), scope);
        for (final Expression.WhenClause when : choice.whens())
          found = common(found, of(when.result(), scope));
        yield found;
      }
      case Expression.SpecialFunction function -> switch (function.kind()) {
        case COALESCE, GREATEST, LEAST -> common(function.args(), scope);
        case NULLIF -> of(function.args().get(0), scope);
        case CURRENT_TIMESTAMP -> precise(PgType.TIMESTAMPTZ, function.args());
        case LOCALTIMESTAMP -> precise(PgType.TIMESTAMP, function.args());
        case LOCALTIME -> precise(PgType.TIME, function.args());
        default -> null;
      };
      case Expression.ArrayConstructor array -> {
        final TypeModifiers element = array.elements().isEmpty() ? null : common(array.elements(), scope);
        yield element == null || element == UNKNOWN || element.dimensions > 0 ? element : element.dimensions(1);
      }
      case Expression.Subscript subscript -> {
        final TypeModifiers base = of(subscript.base(), scope);
        yield base == null || subscript.slice() || base.dimensions == 0 ? base : base.dimensions(base.dimensions - 1);
      }
      case Expression.ScalarSubquery ignored -> UNKNOWN;
      default -> null;
    };
  }

  /** The type of {@code CURRENT_TIMESTAMP(p)} and the like. */
  private static TypeModifiers precise(final PgType type, final List<Expression> precision) {
    return precision.isEmpty() ? null : precision.get(0) instanceof Expression.IntegerLiteral digits
        ? with(type, digits.value().min(BigInteger.valueOf(6)).intValue()) : UNKNOWN;
  }

  /** The modifier stays when all have the same one. */
  public static TypeModifiers common(final TypeModifiers left, final TypeModifiers right) {
    if (left == null || right == null)
      return null;
    return left == UNKNOWN || right == UNKNOWN ? UNKNOWN : left.equals(right) ? left : null;
  }

  private static TypeModifiers common(final List<Expression> values, final RelationScope scope) {
    TypeModifiers found = of(values.get(0), scope);
    for (int i = 1; i < values.size(); i++)
      found = common(found, of(values.get(i), scope));
    return found;
  }

  /** Whether a column of the type is known to have no modifier. */
  static boolean isNone(final TypeModifiers modified, final PgType type) {
    return modified == null || modified == UNKNOWN && switch (type) {
      case VARCHAR, BPCHAR, NUMERIC, TIMESTAMP, TIMESTAMPTZ, TIME, VECTOR, ARRAY -> false;
      default -> true;
    };
  }

  /** The same type without the modifier. PostgreSQL calls a {@code character} without one {@code bpchar}. */
  String without() {
    final String name = type == PgType.BPCHAR ? "bpchar" : type.displayName();
    return name + "[]".repeat(dimensions);
  }

  /** As {@code format_type} of PostgreSQL writes it: {@code numeric(5,2)}, {@code timestamp(0) without time zone}. */
  @Override
  public String toString() {
    if (type == null)
      return "?";
    final String name = type.displayName();
    final int zone = name.indexOf(" with");
    final int end = zone < 0 ? name.length() : zone;
    return name.substring(0, end) + "(" + size + (type == PgType.NUMERIC ? "," + scale : "") + ")" + name.substring(end)
        + "[]".repeat(dimensions);
  }

  private TypeModifiers dimensions(final int count) {
    return new TypeModifiers(type, size, scale, count);
  }

  private static TypeModifiers with(final PgType type, final int... modifier) {
    return new TypeModifiers(type, modifier[0], type == PgType.NUMERIC && modifier.length > 1 ? modifier[1] : 0, 0);
  }
}
