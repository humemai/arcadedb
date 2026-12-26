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
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.TableReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What a {@code WHEN NOT MATCHED} clause of a {@code MERGE} reads (fork issue #621): in PostgreSQL there is no row of the target
 * there, so an unqualified column name is a column of the source, also when the target has a column of that name. The query that
 * reads the rows has both tables, so the clause is planned with the name qualified by the source.
 */
final class MergeSourceNames {
  private MergeSourceNames() {
  }

  /** The name that the source of a {@code MERGE} has in the query, {@code null} when it has none, as a join of two items. */
  static Name relationOf(final TableReference source) {
    return switch (source) {
      case TableReference.Table table -> table.alias() != null ? table.alias() : table.name().get(table.name().size() - 1);
      case TableReference.Subquery subquery -> subquery.alias();
      case TableReference.Function function -> function.alias() != null ? function.alias()
          : function.call().name().get(function.call().name().size() - 1);
      case TableReference.Join ignored -> null;
    };
  }

  /**
   * The expression with each unqualified column reference whose name is one of {@code columns} qualified by {@code relation}. The
   * references inside a subquery stay as written. Every case of the sealed {@link Expression} is spelled out, with no reflection,
   * so that the copy also works in a native image and a new case does not compile until it is handled here.
   */
  static Expression qualify(final Expression expression, final Name relation, final Set<String> columns) {
    return new Qualifier(relation, columns).expression(expression);
  }

  private record Qualifier(Name relation, Set<String> columns) {
    Expression expression(final Expression e) {
      if (e == null)
        return null;
      return switch (e) {
        case Expression.IntegerLiteral literal -> literal;
        case Expression.DecimalLiteral literal -> literal;
        case Expression.StringLiteral literal -> literal;
        case Expression.BooleanLiteral literal -> literal;
        case Expression.NullLiteral literal -> literal;
        case Expression.ParameterRef parameter -> parameter;
        case Expression.ColumnRef reference -> reference.qualifier().isEmpty() && columns.contains(reference.column().value()) ?
            new Expression.ColumnRef(reference.position(), List.of(new Name(reference.position(), relation.value(), true)),
                reference.column()) :
            reference;
        case Expression.UnaryOp op -> new Expression.UnaryOp(op.position(), op.operator(), expression(op.operand()));
        case Expression.BinaryOp op ->
            new Expression.BinaryOp(op.position(), op.operator(), expression(op.left()), expression(op.right()));
        case Expression.Subscript subscript -> new Expression.Subscript(subscript.position(), expression(subscript.base()),
            expression(subscript.index()), subscript.slice(), expression(subscript.upper()));
        case Expression.BooleanTest test ->
            new Expression.BooleanTest(test.position(), expression(test.operand()), test.truth(), test.negated());
        case Expression.IsNull isNull ->
            new Expression.IsNull(isNull.position(), expression(isNull.operand()), isNull.negated());
        case Expression.InList in ->
            new Expression.InList(in.position(), expression(in.operand()), expressions(in.values()), in.negated());
        case Expression.Exists exists -> exists;
        case Expression.ScalarSubquery subquery -> subquery;
        case Expression.InSubquery in -> new Expression.InSubquery(in.position(), expression(in.operand()), in.query(),
            in.negated(), in.comparison(), in.all());
        case Expression.Quantified quantified -> new Expression.Quantified(quantified.position(), quantified.operator(),
            expression(quantified.operand()), expression(quantified.array()), quantified.all());
        case Expression.Between between -> new Expression.Between(between.position(), expression(between.operand()),
            expression(between.low()), expression(between.high()), between.negated());
        case Expression.Like like -> new Expression.Like(like.position(), expression(like.operand()),
            expression(like.pattern()), expression(like.escape()), like.negated(), like.ignoreCase(), like.array(), like.all());
        case Expression.Case caseExpression -> {
          final List<Expression.WhenClause> whens = new ArrayList<>(caseExpression.whens().size());
          for (final Expression.WhenClause when : caseExpression.whens())
            whens.add(new Expression.WhenClause(when.position(), expression(when.condition()), expression(when.result())));
          yield new Expression.Case(caseExpression.position(), expression(caseExpression.operand()), whens,
              expression(caseExpression.otherwise()));
        }
        case Expression.Cast cast -> new Expression.Cast(cast.position(), expression(cast.operand()), cast.type());
        case Expression.FunctionCall call -> new Expression.FunctionCall(call.position(), call.name(), expressions(call.args()),
            call.distinct(), call.star(), window(call.over()), sortItems(call.orderBy()), expression(call.filter()));
        case Expression.ArrayConstructor array ->
            new Expression.ArrayConstructor(array.position(), expressions(array.elements()));
        case Expression.SpecialFunction function ->
            new Expression.SpecialFunction(function.position(), function.kind(), expressions(function.args()));
      };
    }

    List<Expression> expressions(final List<Expression> list) {
      final List<Expression> result = new ArrayList<>(list.size());
      for (final Expression element : list)
        result.add(expression(element));
      return result;
    }

    List<SortItem> sortItems(final List<SortItem> items) {
      final List<SortItem> result = new ArrayList<>(items.size());
      for (final SortItem item : items)
        result.add(new SortItem(item.position(), expression(item.expression()), item.direction(), item.nulls()));
      return result;
    }

    Expression.Window window(final Expression.Window window) {
      if (window == null)
        return null;
      final Expression.Frame frame = window.frame();
      return new Expression.Window(window.position(), expressions(window.partitionBy()), sortItems(window.orderBy()),
          frame == null ? null :
              new Expression.Frame(frame.mode(), bound(frame.start()), bound(frame.end()), frame.exclusion()), window.identity(),
          window.clause().stream().map(this::window).toList());
    }

    Expression.Bound bound(final Expression.Bound bound) {
      return new Expression.Bound(bound.kind(), expression(bound.offset()));
    }
  }
}
