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
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.ReadTwice;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Puts conditions on the rows of a derived table, a view, or a {@code WITH} query into the {@code WHERE} of its query, where they can use an
 * index (fork issue #990). The rules are those of {@code subquery_is_pushdown_safe} and {@code qual_is_pushdown_safe} in PostgreSQL's
 * {@code allpaths.c}; {@link SelectPlan#takesConditions} has those that need the plan of the query. A condition goes in after the conditions of
 * the query itself, as in PostgreSQL, so that of two that cost the same the inner one is tested first and may guard the other from an error.
 *
 * <p>One rule is stricter: a condition that can raise an error for the value of a column, as a cast of a text and a division can, stays outside.
 * Inside it could be tested on a row that a join, or a costlier condition of the query, takes away.
 *
 * <p>The query around still tests the condition on the rows that come out: what is added here only makes them fewer.
 */
final class InnerConditions {
  private InnerConditions() {
  }

  /**
   * A condition on the rows of a query.
   *
   * @param columns    the number of the output column of the query, from 0, that each of its references reads
   * @param subqueries the subqueries in it, each of which runs once
   */
  record Condition(Expression expression, Map<Expression.ColumnRef, Integer> columns, List<Statement> subqueries) {
    /**
     * @param scope the scope of the condition, whose columns are those of the query and no others
     *
     * @param once  whether a subquery is run once, as it reads nothing of the query around it
     *
     * @return {@code null} for a condition that has to stay: it calls a volatile function, can raise an error, has a subquery that reads its row, or reads no column of
     *     the query or one of a query around
     */
    static Condition of(final Expression term, final RelationScope scope, final Predicate<Statement> once) {
      if (ReadTwice.callsVolatile(term) || ReadTwice.readsSession(term) || !isSafe(term))
        return null;
      final Map<Expression.ColumnRef, Integer> columns = new IdentityHashMap<>();
      final Expression known = replace(term, reference -> {
        final int column = scope.positionOf(reference);
        columns.put(reference, column);
        return column < 0 ? null : reference;
      });
      final List<Statement> subqueries = new ArrayList<>();
      return known == null || columns.isEmpty() || !subqueriesOf(term, subqueries).stream().allMatch(once) ? null
          : new Condition(term, columns, subqueries);
    }

    private static List<Statement> subqueriesOf(final Expression expression, final List<Statement> out) {
      if (expression instanceof Expression.ScalarSubquery scalar)
        out.add(scalar.query());
      else if (expression instanceof Expression.InSubquery in)
        out.add(in.query());
      for (final Expression child : ExpressionCompiler.children(expression))
        subqueriesOf(child, out);
      return out;
    }
  }

  /** Whether an expression has a value for every row. What reads no column has one for all of them, which is not looked at. */
  private static boolean isSafe(final Expression expression) {
    return switch (expression) {
      case Expression.BinaryOp op -> switch (op.operator()) {
        case AND, OR, EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL, IS_DISTINCT_FROM, IS_NOT_DISTINCT_FROM, CONTAINS,
             CONTAINED_BY, OVERLAPS, JSON_FIELD, JSON_FIELD_TEXT, JSON_PATH, JSON_PATH_TEXT, JSON_EXISTS, JSON_EXISTS_ANY, JSON_EXISTS_ALL ->
            areSafe(expression);
        default -> !readsColumn(expression);
      };
      case Expression.UnaryOp op -> op.operator() == Expression.UnaryOperator.NOT || op.operator().isCollation() ? areSafe(expression)
          : !readsColumn(expression);
      case Expression.SpecialFunction call -> call.kind() == Expression.SpecialFunctionKind.COALESCE ? areSafe(expression) : !readsColumn(expression);
      // a pattern that ends in its escape character is an error
      case Expression.Like like -> isSafe(like.operand()) && !readsColumn(like.pattern()) && (like.escape() == null || !readsColumn(like.escape()));
      case Expression.Cast cast -> !readsColumn(cast);
      case Expression.FunctionCall call -> !readsColumn(call);
      default -> areSafe(expression);
    };
  }

  private static boolean areSafe(final Expression expression) {
    return ExpressionCompiler.children(expression).stream().allMatch(InnerConditions::isSafe);
  }

  private static boolean readsColumn(final Expression expression) {
    return expression instanceof Expression.ColumnRef || ExpressionCompiler.children(expression).stream().anyMatch(InnerConditions::readsColumn);
  }

  /** The first rows of an order that the query around asks for: by output column of the query, with the direction of each. */
  record FirstRows(List<Integer> columns, List<SortItem> items, Expression limit) {
  }

  /**
   * The query with those of the conditions that it can take, the query itself when it can take none.
   *
   * @param first what the query around keeps of the rows that meet the conditions, {@code null} when that is all, or when it has a condition
   *              that is not among them
   */
  static Statement into(final Statement query, final QueryPlan plan, final List<Condition> conditions, final FirstRows first) {
    final List<Condition> moving = new ArrayList<>(conditions.size());
    if (readsRelation(query))
      for (final Condition condition : conditions)
        // the names in a subquery would be looked up among those of the WITH
        if ((condition.subqueries().isEmpty() || !hasWith(query)) && condition.columns().values().stream().allMatch(
            column -> takes(query, plan, column, plan.outputTypes().get(column), plan.columns().get(column).typeName())))
          moving.add(condition);
    if (moving.isEmpty())
      return query;
    final Statement narrowed = with(query, plan, moving);
    return first != null && moving.size() == conditions.size() && narrowed instanceof SelectStatement select ? firstOf(select, (SelectPlan) plan, first)
        : narrowed;
  }

  /**
   * The query with the {@code ORDER BY} and the {@code LIMIT} of the query around it, when each of its rows is made of one row of a table by columns:
   * an index that has the rows in that order then gives the first ones alone. The query around sorts them again.
   */
  private static SelectStatement firstOf(final SelectStatement select, final SelectPlan plan, final FirstRows first) {
    if (!plan.isProjection())
      return select;
    final List<SortItem> order = new ArrayList<>(first.items().size());
    for (int i = 0; i < first.items().size(); i++) {
      if (!(plan.takesConditions().get(first.columns().get(i)) instanceof Expression.ColumnRef column))
        return select;
      final SortItem item = first.items().get(i);
      order.add(new SortItem(item.position(), column, item.direction(), item.nulls()));
    }
    return select.withFirst(order, first.limit());
  }

  private static boolean hasWith(final Statement query) {
    return query instanceof WithStatement || query instanceof SetOperationStatement set && (hasWith(set.left()) || hasWith(set.right()));
  }

  /** Whether the query reads anything: the rows of {@code VALUES} are here already. */
  private static boolean readsRelation(final Statement query) {
    return switch (query) {
      case SelectStatement select -> !select.from().isEmpty();
      case SetOperationStatement set -> readsRelation(set.left()) || readsRelation(set.right());
      case WithStatement with -> readsRelation(with.body());
      default -> false;
    };
  }

  /**
   * Whether a condition on an output column can be tested before the query does anything else.
   *
   * @param type the type that the condition reads the column in: an input of a set operation that has it in another type takes none
   */
  private static boolean takes(final Statement query, final QueryPlan plan, final int column, final PgType type, final String typeName) {
    return switch (query) {
      case SelectStatement select when plan instanceof SelectPlan planned && SelectListUnnest.rewrite(select) == select -> {
        final Expression value = planned.takesConditions().get(column);
        yield value instanceof Expression.StringLiteral ? type == PgType.TEXT
            : value != null && isSafe(value) && plan.outputTypes().get(column) == type && plan.columns().get(column).typeName().equals(typeName);
      }
      case SetOperationStatement set when plan instanceof SetOperationPlan planned -> set.kind() != SetOperationStatement.Kind.EXCEPT
          && set.limit() == null && set.offset() == null && takes(set.left(), planned.left(), column, type, typeName)
          && takes(set.right(), planned.right(), column, type, typeName);
      case WithStatement with -> takes(with.body(), plan, column, type, typeName);
      default -> false;
    };
  }

  private static Statement with(final Statement query, final QueryPlan plan, final List<Condition> conditions) {
    return switch (query) {
      case SelectStatement select -> {
        final List<Expression> values = ((SelectPlan) plan).takesConditions();
        Expression where = select.where();
        for (final Condition condition : conditions) {
          final Expression term = replace(condition.expression(), reference -> valueOf(values.get(condition.columns().get(reference))));
          where = where == null ? term : new Expression.BinaryOp(term.position(), Expression.BinaryOperator.AND, where, term);
        }
        yield select.withWhere(where);
      }
      case SetOperationStatement set -> new SetOperationStatement(set.position(), set.kind(), set.all(),
          with(set.left(), ((SetOperationPlan) plan).left(), conditions), with(set.right(), ((SetOperationPlan) plan).right(), conditions),
          set.orderBy(), set.limit(), set.offset());
      case WithStatement with -> new WithStatement(with.position(), with.ctes(), with(with.body(), plan, conditions), with.recursive());
      default -> throw new IllegalStateException("takes no condition: " + query);
    };
  }

  /** A string literal is text where it comes out of the query, and would take the type of what it is compared with inside. */
  private static Expression valueOf(final Expression value) {
    return value instanceof Expression.StringLiteral
        ? new Expression.Cast(value.position(), value, new TypeName(value.position(), List.of("text"), List.of(), null, 0)) : value;
  }

  /**
   * The expression with other expressions in the place of its columns, {@code null} when {@code by} gives none for one of them, or for a kind of
   * expression that is not moved: an {@code EXISTS}, an aggregate with a clause of its own, or a window function.
   */
  private static Expression replace(final Expression expression, final Function<Expression.ColumnRef, Expression> by) {
    return switch (expression) {
      case Expression.ColumnRef e -> by.apply(e);
      case Expression.IntegerLiteral e -> e;
      case Expression.DecimalLiteral e -> e;
      case Expression.StringLiteral e -> e;
      case Expression.BooleanLiteral e -> e;
      case Expression.NullLiteral e -> e;
      case Expression.ParameterRef e -> e;
      case Expression.UnaryOp e -> {
        final Expression operand = replace(e.operand(), by);
        yield operand == null ? null : new Expression.UnaryOp(e.position(), e.operator(), operand);
      }
      case Expression.BinaryOp e -> {
        final List<Expression> parts = replaceAll(List.of(e.left(), e.right()), by);
        yield parts == null ? null : new Expression.BinaryOp(e.position(), e.operator(), parts.get(0), parts.get(1));
      }
      case Expression.IsNull e -> {
        final Expression operand = replace(e.operand(), by);
        yield operand == null ? null : new Expression.IsNull(e.position(), operand, e.negated());
      }
      case Expression.BooleanTest e -> {
        final Expression operand = replace(e.operand(), by);
        yield operand == null ? null : new Expression.BooleanTest(e.position(), operand, e.truth(), e.negated());
      }
      case Expression.InList e -> {
        final Expression operand = replace(e.operand(), by);
        final List<Expression> values = replaceAll(e.values(), by);
        yield operand == null || values == null ? null : new Expression.InList(e.position(), operand, values, e.negated());
      }
      case Expression.Quantified e -> {
        final List<Expression> parts = replaceAll(List.of(e.operand(), e.array()), by);
        yield parts == null ? null : new Expression.Quantified(e.position(), e.operator(), parts.get(0), parts.get(1), e.all());
      }
      case Expression.Between e -> {
        final List<Expression> parts = replaceAll(List.of(e.operand(), e.low(), e.high()), by);
        yield parts == null ? null : new Expression.Between(e.position(), parts.get(0), parts.get(1), parts.get(2), e.negated());
      }
      case Expression.Like e -> {
        final List<Expression> parts = replaceAll(e.escape() == null ? List.of(e.operand(), e.pattern())
            : List.of(e.operand(), e.pattern(), e.escape()), by);
        yield parts == null ? null : new Expression.Like(e.position(), parts.get(0), parts.get(1), e.escape() == null ? null : parts.get(2),
            e.negated(), e.ignoreCase(), e.array(), e.all());
      }
      case Expression.Cast e -> {
        final Expression operand = replace(e.operand(), by);
        yield operand == null ? null : new Expression.Cast(e.position(), operand, e.type());
      }
      case Expression.Case e -> replaceCase(e, by);
      case Expression.FunctionCall e -> {
        final boolean plain = e.over() == null && e.filter() == null && e.orderBy().isEmpty() && !e.distinct() && !e.star();
        final List<Expression> arguments = plain ? replaceAll(e.args(), by) : null;
        yield arguments == null ? null : new Expression.FunctionCall(e.position(), e.name(), arguments, false, false);
      }
      case Expression.ArrayConstructor e -> {
        final List<Expression> elements = replaceAll(e.elements(), by);
        yield elements == null ? null : new Expression.ArrayConstructor(e.position(), elements);
      }
      case Expression.SpecialFunction e -> {
        final List<Expression> arguments = replaceAll(e.args(), by);
        yield arguments == null ? null : new Expression.SpecialFunction(e.position(), e.kind(), arguments);
      }
      case Expression.ScalarSubquery e -> e;
      case Expression.InSubquery e -> {
        final Expression operand = replace(e.operand(), by);
        yield operand == null ? null : new Expression.InSubquery(e.position(), operand, e.query(), e.negated(), e.comparison(), e.all());
      }
      default -> null;
    };
  }

  private static Expression replaceCase(final Expression.Case choice, final Function<Expression.ColumnRef, Expression> by) {
    final Expression operand = choice.operand() == null ? null : replace(choice.operand(), by);
    final Expression otherwise = choice.otherwise() == null ? null : replace(choice.otherwise(), by);
    if (choice.operand() != null && operand == null || choice.otherwise() != null && otherwise == null)
      return null;
    final List<Expression.WhenClause> whens = new ArrayList<>(choice.whens().size());
    for (final Expression.WhenClause when : choice.whens()) {
      final List<Expression> parts = replaceAll(List.of(when.condition(), when.result()), by);
      if (parts == null)
        return null;
      whens.add(new Expression.WhenClause(when.position(), parts.get(0), parts.get(1)));
    }
    return new Expression.Case(choice.position(), operand, whens, otherwise);
  }

  private static List<Expression> replaceAll(final List<Expression> expressions, final Function<Expression.ColumnRef, Expression> by) {
    final List<Expression> out = new ArrayList<>(expressions.size());
    for (final Expression expression : expressions) {
      final Expression replaced = replace(expression, by);
      if (replaced == null)
        return null;
      out.add(replaced);
    }
    return out;
  }
}
