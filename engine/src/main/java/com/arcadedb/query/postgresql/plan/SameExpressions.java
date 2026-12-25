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

import com.arcadedb.query.postgresql.PostgreSQLCatalogException;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Whether two expressions of one query are one expression for {@code GROUP BY}, {@code GROUPING}, {@code ORDER BY},
 * {@code DISTINCT ON} and the keys of a window: PostgreSQL compares them after it has resolved their columns, so {@code a},
 * {@code t.a} and {@code public.t.a} of one column are one, and two columns of one name are two (fork issue #901). The rest is
 * compared as written, and so are the query of a subquery and the {@code OVER} of a window function, as PostgreSQL compares that.
 */
final class SameExpressions {
  private final RelationScope            columns;
  private final ExpressionCompiler.Scope outer;
  /** The column that a reference reads, by the reference: a wide GROUP BY asks for each one many times. */
  private final Map<Expression.ColumnRef, Integer> slots = new IdentityHashMap<>();

  /**
   * @param columns the columns of the query alone, apart from the scope that records which columns the statement reads
   * @param outer   the scope of the query around, {@code null} without one
   */
  SameExpressions(final RelationScope columns, final ExpressionCompiler.Scope outer) {
    this.columns = columns;
    this.outer = outer;
  }

  /** The first of the expressions that is the same one, else -1. */
  int indexOf(final List<Expression> expressions, final Expression expression) {
    for (int i = 0; i < expressions.size(); i++)
      if (same(expressions.get(i), expression))
        return i;
    return -1;
  }

  boolean same(final Expression left, final Expression right) {
    if (Objects.equals(left, right))
      return true;
    if (left == null || right == null || left.getClass() != right.getClass())
      return false;
    return switch (left) {
      case Expression.ColumnRef column -> {
        final Expression.ColumnRef other = (Expression.ColumnRef) right;
        // one name without a qualifier is one column, also a merged column of USING that no slot of the input holds
        if (column.qualifier().isEmpty() && other.qualifier().isEmpty() && column.column().value().equals(other.column().value()))
          yield true;
        final int slot = slots.computeIfAbsent(column, this::slotOf);
        yield slot >= 0 && slot == slots.computeIfAbsent(other, this::slotOf);
      }
      case Expression.UnaryOp op -> right instanceof Expression.UnaryOp other && op.operator() == other.operator()
          && same(op.operand(), other.operand());
      case Expression.BinaryOp op -> right instanceof Expression.BinaryOp other && op.operator() == other.operator()
          && same(op.left(), other.left()) && same(op.right(), other.right());
      case Expression.Subscript subscript -> right instanceof Expression.Subscript other && subscript.slice() == other.slice()
          && same(subscript.base(), other.base()) && same(subscript.index(), other.index()) && same(subscript.upper(), other.upper());
      case Expression.IsNull test -> right instanceof Expression.IsNull other && test.negated() == other.negated()
          && same(test.operand(), other.operand());
      case Expression.InList in -> right instanceof Expression.InList other && in.negated() == other.negated()
          && same(in.operand(), other.operand()) && sameAll(in.values(), other.values());
      // the operand is of this query, the subquery is compared as written
      case Expression.InSubquery in -> right instanceof Expression.InSubquery other && in.negated() == other.negated()
          && in.comparison() == other.comparison() && in.all() == other.all() && in.query().equals(other.query())
          && same(in.operand(), other.operand());
      case Expression.Quantified any -> right instanceof Expression.Quantified other && any.operator() == other.operator()
          && any.all() == other.all() && same(any.operand(), other.operand()) && same(any.array(), other.array());
      case Expression.Between between -> right instanceof Expression.Between other && between.negated() == other.negated()
          && same(between.operand(), other.operand()) && same(between.low(), other.low()) && same(between.high(), other.high());
      case Expression.Like like -> right instanceof Expression.Like other && like.negated() == other.negated()
          && like.ignoreCase() == other.ignoreCase() && like.array() == other.array() && like.all() == other.all()
          && same(like.operand(), other.operand()) && same(like.pattern(), other.pattern()) && same(like.escape(), other.escape());
      case Expression.Case choice -> right instanceof Expression.Case other && same(choice.operand(), other.operand())
          && sameWhens(choice.whens(), other.whens()) && same(choice.otherwise(), other.otherwise());
      case Expression.Cast cast -> right instanceof Expression.Cast other && cast.type().equals(other.type())
          && same(cast.operand(), other.operand());
      case Expression.FunctionCall call -> right instanceof Expression.FunctionCall other && call.name().equals(other.name())
          && call.distinct() == other.distinct() && call.star() == other.star() && Objects.equals(call.over(), other.over())
          && sameAll(call.args(), other.args()) && sameSort(call.orderBy(), other.orderBy()) && same(call.filter(), other.filter());
      case Expression.ArrayConstructor array -> right instanceof Expression.ArrayConstructor other
          && sameAll(array.elements(), other.elements());
      case Expression.SpecialFunction function -> right instanceof Expression.SpecialFunction other && function.kind() == other.kind()
          && sameAll(function.args(), other.args());
      default -> false;
    };
  }

  private boolean sameAll(final List<Expression> left, final List<Expression> right) {
    if (left.size() != right.size())
      return false;
    for (int i = 0; i < left.size(); i++)
      if (!same(left.get(i), right.get(i)))
        return false;
    return true;
  }

  private boolean sameWhens(final List<Expression.WhenClause> left, final List<Expression.WhenClause> right) {
    if (left.size() != right.size())
      return false;
    for (int i = 0; i < left.size(); i++)
      if (!same(left.get(i).condition(), right.get(i).condition()) || !same(left.get(i).result(), right.get(i).result()))
        return false;
    return true;
  }

  private boolean sameSort(final List<SortItem> left, final List<SortItem> right) {
    if (left.size() != right.size())
      return false;
    for (int i = 0; i < left.size(); i++)
      if (left.get(i).direction() != right.get(i).direction() || left.get(i).nulls() != right.get(i).nulls()
          || !same(left.get(i).expression(), right.get(i).expression()))
        return false;
    return true;
  }

  /** The column of this query that the name reads, -1 for one of a query around and for what is no column. */
  private int slotOf(final Expression.ColumnRef reference) {
    // a column that the catalog does not list gives way to one that a query around shows
    if (outer != null && reference.qualifier().isEmpty() && !columns.showsHere(reference.column()) && outer.shows(reference.column()))
      return -1;
    try {
      return columns.column(reference) instanceof Evaluable.Slot slot ? slot.index() : -1;
    } catch (final PostgreSQLEvaluationException | PostgreSQLCatalogException notAColumn) {
      return -1;
    }
  }
}
