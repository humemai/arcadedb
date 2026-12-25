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
 * The type of an output column with its modifier, as {@code format_type} of PostgreSQL writes it ({@code numeric(5,2)},
 * {@code timestamp(0) without time zone}): {@code null} when the column has no modifier, {@link #UNKNOWN} when the planner cannot
 * tell. PostgreSQL finds it with {@code exprTypmod}; a recursive query compares it between its two terms (fork issue #826).
 */
public final class TypeModifiers {
  public static final String UNKNOWN = "?";

  private TypeModifiers() {
  }

  /** The type of a column of a table. */
  static String of(final PgType type, final TypeModifier modifier) {
    // the catalog view does not say how many dimensions a vector column has
    if (type == PgType.VECTOR)
      return UNKNOWN;
    return modifier == null ? null : modifier.isNumeric() ? text(type, modifier.size(), modifier.scale()) : text(type, modifier.size());
  }

  /** The type of an expression over the columns of the scope: a column, a cast, and what gives one of its operands as it is. */
  static String of(final Expression expression, final RelationScope scope) {
    return switch (expression) {
      case Expression.ColumnRef reference -> scope.modifiedType(reference);
      case Expression.Cast cast -> {
        if (cast.type().modifiers().isEmpty())
          yield null;
        final PgType type = PgType.byName(cast.type().name());
        yield text(type, ExpressionCompiler.typeModifiers(cast.type(), type));
      }
      case Expression.Case choice -> {
        // without an ELSE the last result is NULL, which has no modifier
        String found = choice.otherwise() == null ? null : of(choice.otherwise(), scope);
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
        final String element = array.elements().isEmpty() ? null : common(array.elements(), scope);
        yield element == null || element.equals(UNKNOWN) || element.endsWith("[]") ? element : element + "[]";
      }
      case Expression.Subscript subscript -> {
        final String base = of(subscript.base(), scope);
        yield base == null || subscript.slice() || !base.endsWith("[]") ? base : base.substring(0, base.length() - 2);
      }
      case Expression.ScalarSubquery ignored -> UNKNOWN;
      default -> null;
    };
  }

  /** The type of {@code CURRENT_TIMESTAMP(p)} and the like. */
  private static String precise(final PgType type, final List<Expression> precision) {
    return precision.isEmpty() ? null : precision.get(0) instanceof Expression.IntegerLiteral digits
        ? text(type, digits.value().min(BigInteger.valueOf(6)).intValue()) : UNKNOWN;
  }

  /** The modifier stays when all have the same one. */
  public static String common(final String left, final String right) {
    if (left == null || right == null)
      return null;
    return left.equals(UNKNOWN) || right.equals(UNKNOWN) ? UNKNOWN : left.equals(right) ? left : null;
  }

  private static String common(final List<Expression> values, final RelationScope scope) {
    String found = of(values.get(0), scope);
    for (int i = 1; i < values.size(); i++)
      found = common(found, of(values.get(i), scope));
    return found;
  }

  /** Whether a column of the type is known to have no modifier. */
  static boolean isNone(final String modified, final PgType type) {
    return modified == null || modified.equals(UNKNOWN) && switch (type) {
      case VARCHAR, BPCHAR, NUMERIC, TIMESTAMP, TIMESTAMPTZ, TIME, VECTOR, ARRAY -> false;
      default -> true;
    };
  }

  /** The same type without the modifier. PostgreSQL calls a {@code character} without one {@code bpchar}. */
  static String without(final String modified) {
    final String type = modified.replaceFirst("\\(.*\\)", "");
    return type.equals("character") ? "bpchar" : type;
  }

  private static String text(final PgType type, final int... modifier) {
    final String name = type.displayName();
    final int zone = name.indexOf(" with");
    final int end = zone < 0 ? name.length() : zone;
    return name.substring(0, end) + "(" + modifier[0]
        + (type == PgType.NUMERIC ? "," + (modifier.length > 1 ? modifier[1] : 0) : "") + ")" + name.substring(end);
  }
}
