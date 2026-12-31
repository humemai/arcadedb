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
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL refuses a {@code WITH RECURSIVE} query when a column has another collation than in its non-recursive term
 * ({@code analyzeCTE} of {@code parse_cte.c}, {@code 42P21}). The planner keeps no collations (every one that it takes orders text
 * the same way), so this reads them from the text of the two terms, and only where that says for certain: {@code COLLATE},
 * constants, casts to a text type, {@code ||}, and the columns of a subquery or {@code VALUES} list in {@code FROM}. Anything else,
 * such as a column of a table, whose declared collation is not kept, is unknown, and an unknown collation refuses nothing.
 */
final class RecursiveCollations {
  private static final String DEFAULT = "default";

  /** A collation and whether {@code COLLATE} gave it, which in PostgreSQL beats one that comes from a column. */
  private record Collation(String name, boolean explicit) {
    private static final Collation NONE_WRITTEN = new Collation(DEFAULT, false);
  }

  /** What is known of the columns of each query already, unknown ones too: a query is read once however often it is referred to. */
  private final Map<Statement, Map<Integer, Collation>> known = new IdentityHashMap<>();

  private RecursiveCollations() {
  }

  /** Refuses column {@code column}, of a text type, of the recursive query {@code name}. */
  static void check(final String name, final SetOperationStatement set, final int column) {
    final RecursiveCollations collations = new RecursiveCollations();
    // only COLLATE in the recursive term: the collation that it gets from a column of its FROM is not looked for
    final Collation recursive = collations.column(set.right(), column);
    if (recursive == null || !recursive.explicit)
      return;
    final Collation anchor = collations.column(set.left(), column);
    if (anchor == null || anchor.name.equals(recursive.name))
      return;
    if (anchor.explicit)
      throw new PostgreSQLEvaluationException("42P21",
          "collation mismatch between explicit collations \"" + anchor.name + "\" and \"" + recursive.name + "\"");
    throw new PostgreSQLEvaluationException("42P21", "recursive query \"" + name + "\" column " + (column + 1) + " has collation \""
        + anchor.name + "\" in non-recursive term but collation \"" + recursive.name + "\" overall. Hint: Use the COLLATE clause to"
        + " set the collation of the non-recursive term.");
  }

  /** The collation of a column of a query, {@code null} when it is not known. */
  private Collation column(final Statement query, final int column) {
    final Map<Integer, Collation> columns = known.computeIfAbsent(query, each -> new HashMap<>());
    if (!columns.containsKey(column))
      columns.put(column, read(query, column));
    return columns.get(column);
  }

  private Collation read(final Statement query, final int column) {
    if (query instanceof SelectStatement select)
      return selected(select, column);
    // a VALUES list is a chain of UNION ALL to the left, as deep as it has rows: no recursion down the chain
    final Deque<Statement> right = new ArrayDeque<>();
    Statement first = query;
    while (first instanceof SetOperationStatement set) {
      right.push(set.right());
      first = set.left();
    }
    if (!(first instanceof SelectStatement select))
      return null;
    Collation found = selected(select, column);
    while (!right.isEmpty()) {
      found = combine(found, column(right.pop(), column));
      if (found == null)
        return null;
      // the column of a set operation is a column to what reads it, also to the next operation of the chain
      found = new Collation(found.name, false);
    }
    return found;
  }

  /** The collation of an item of a select list. */
  private Collation selected(final SelectStatement select, final int column) {
    if (column >= select.items().size())
      return null;
    // a star before the item moves it
    for (int i = 0; i < column; i++)
      if (!(select.items().get(i) instanceof SelectItem.Projection))
        return null;
    return select.items().get(column) instanceof SelectItem.Projection projection ? of(projection.expression(), select) : null;
  }

  private Collation of(final Expression expression, final SelectStatement select) {
    return switch (expression) {
      case Expression.UnaryOp unary when unary.operator().isCollation() -> new Collation(written(unary.operator()), true);
      case Expression.StringLiteral ignored -> Collation.NONE_WRITTEN;
      case Expression.NullLiteral ignored -> Collation.NONE_WRITTEN;
      case Expression.IntegerLiteral ignored -> Collation.NONE_WRITTEN;
      case Expression.DecimalLiteral ignored -> Collation.NONE_WRITTEN;
      case Expression.BooleanLiteral ignored -> Collation.NONE_WRITTEN;
      case Expression.ParameterRef ignored -> Collation.NONE_WRITTEN;
      // only to these types: "name" has the C collation, and a type without collations drops the one of its operand
      case Expression.Cast cast -> {
        final PgType type = cast.type().arrayDimensions() == 0 ? PgType.byName(cast.type().name()) : null;
        yield type != null && type.isText() ? of(cast.operand(), select) : null;
      }
      case Expression.BinaryOp binary when binary.operator() == Expression.BinaryOperator.CONCAT ->
          combine(of(binary.left(), select), of(binary.right(), select));
      case Expression.ColumnRef reference -> referenced(reference, select);
      default -> null;
    };
  }

  private static String written(final Expression.UnaryOperator operator) {
    return switch (operator) {
      case COLLATE_C -> "C";
      case COLLATE_POSIX -> "POSIX";
      case COLLATE_UCS_BASIC -> "ucs_basic";
      default -> DEFAULT;
    };
  }

  /** A column of the only item of {@code FROM}, when that is a subquery. */
  private Collation referenced(final Expression.ColumnRef reference, final SelectStatement select) {
    if (select.from().size() != 1 || !(select.from().get(0) instanceof TableReference.Subquery subquery))
      return null;
    final List<Name> qualifier = reference.qualifier();
    if (!qualifier.isEmpty()
        && (qualifier.size() > 1 || subquery.alias() == null || !qualifier.get(0).value().equals(subquery.alias().value())))
      return null;
    // the names of the subquery are those of its first term
    Statement first = subquery.query();
    while (first instanceof SetOperationStatement set)
      first = set.left();
    if (!(first instanceof SelectStatement inner))
      return null;
    for (int i = 0; i < inner.items().size(); i++) {
      if (!(inner.items().get(i) instanceof SelectItem.Projection projection))
        return null;
      final Name given = i < subquery.columns().size() ? subquery.columns().get(i)
          : projection.alias() != null ? projection.alias()
          : projection.expression() instanceof Expression.ColumnRef named ? named.column() : null;
      if (given != null && given.value().equals(reference.column().value())) {
        final Collation found = column(subquery.query(), i);
        return found == null ? null : new Collation(found.name, false);
      }
    }
    return null;
  }

  /** Whether {@code written} is {@code COLLATE "default"} and the other side has, or may have, another collation of its own. */
  private static boolean yields(final Collation written, final Collation other) {
    return written != null && written.explicit && written.name.equals(DEFAULT)
        && (other == null || !other.explicit && !other.name.equals(DEFAULT));
  }

  /** The collation of two operands together, as {@code select_common_collation} of PostgreSQL finds it. */
  private static Collation combine(final Collation left, final Collation right) {
    // a VALUES list of one row is a plain SELECT here, but its COLLATE does not count as one in PostgreSQL: "default" then yields
    if (yields(left, right) || yields(right, left))
      return null;
    // COLLATE decides whatever the other side is; two different ones are refused elsewhere or left alone here
    if (left != null && left.explicit)
      return right != null && right.explicit && !right.name.equals(left.name) ? null : left;
    if (right != null && right.explicit)
      return right;
    if (left == null || right == null)
      return null;
    if (left.name.equals(DEFAULT))
      return right;
    return right.name.equals(DEFAULT) || right.name.equals(left.name) ? left : null;
  }
}
