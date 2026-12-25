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
package com.arcadedb.query.postgresql.plan.join;

import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.ReadTwice;
import com.arcadedb.query.postgresql.plan.RelationScope;
import com.arcadedb.query.postgresql.plan.RelationSource;
import com.arcadedb.query.postgresql.plan.SelectPlanner;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Where a condition of a join query is evaluated. A condition is a top level {@code AND} term (a conjunct) of a {@code WHERE} or
 * {@code ON} clause, and the relations it mentions decide the node of the join tree that can evaluate it. The rule is the one
 * PostgreSQL's planner applies; it is written down here because a wrong placement changes the answer, not only the speed.
 *
 * <p>At a join node with a left input and a right input, an incoming {@code WHERE} term and each term of the node's own
 * {@code ON} clause is placed like this:
 *
 * <table>
 * <caption>Placement of a conjunct at a join node</caption>
 * <tr><th>term</th><th>{@code INNER} join</th><th>{@code LEFT} join</th></tr>
 * <tr><td colspan="3">A {@code RIGHT} join is the mirror of the {@code LEFT} column (left and right swapped). In a {@code FULL}
 * join both inputs are null-supplying: every {@code WHERE} term stays above the join and every {@code ON} term is part of the
 * match condition.</td></tr>
 * <tr><td>{@code WHERE}, mentions only the left input (or nothing)</td><td>pushed into the left input</td>
 * <td>pushed into the left input (the preserved side: the term filters rows that are all kept or all dropped)</td></tr>
 * <tr><td>{@code WHERE}, mentions only the right input</td><td>pushed into the right input</td>
 * <td><b>stays above the join</b>: the right input is the null-supplying side, and a term on it is evaluated on the padded rows
 * (a row of the left input with no match has {@code NULL} there), so pushing it below would keep rows the term drops</td></tr>
 * <tr><td>{@code WHERE}, mentions both inputs</td><td>joins the match condition of the node (an equality becomes a join key, the
 * rest a residual)</td><td>stays above the join</td></tr>
 * <tr><td>{@code ON}, mentions only the left input</td><td>pushed into the left input</td>
 * <td><b>part of the match condition</b>: it decides whether a left row has a partner, it must not drop the left row</td></tr>
 * <tr><td>{@code ON}, mentions only the right input</td><td>pushed into the right input</td><td>pushed into the right input (it
 * only limits which right rows can be partners)</td></tr>
 * <tr><td>{@code ON}, mentions both inputs or no relation</td><td colspan="2">part of the match condition of the node: an
 * equality between an expression over the left input and an expression over the right input is a join key, anything else is the
 * residual that is evaluated on the combined row</td></tr>
 * </table>
 *
 * <p>The descent stops at a null-supplying input: a term is never passed into the right input of a {@code LEFT} join, only an
 * {@code ON} term of that join, so a {@code WHERE} term never moves across the padding. The term that stays above a {@code LEFT}
 * join is applied to the rows of that join, below the next join up if there is one (it mentions only relations of its own
 * subtree) or as the {@code WHERE} filter of the statement. PostgreSQL turns a {@code LEFT} join into an {@code INNER} join when
 * a {@code WHERE} term on the null-supplying side rejects {@code NULL}; this step does not: the term stays above the
 * {@code LEFT} join, which gives the same rows without the faster plan.
 *
 * <p>A term mentions the relations of every column it reads, in a subquery too: {@code a.x IN (SELECT d.y FROM d WHERE d.k = b.g)}
 * mentions {@code a} and {@code b}.
 *
 * <p>A term that mentions no relation ({@code WHERE false}) is placed with the left input, which is valid for both join types. Of
 * those, the planner takes the ones that are no constants out before, as they are tested once ({@code OneTimeFilter}).
 * A comma list ({@code FROM a, b}) is a chain of {@code INNER} joins with no {@code ON} term, so the {@code WHERE} terms that
 * mention both sides become its match condition, which is what PostgreSQL does with them.
 */
public final class Pushdown {
  private static final int SUBQUERY_COST = 1_000_000;

  private Pushdown() {
  }

  /**
   * One term of an {@code AND} chain and the relations it reads.
   *
   * @param expression the term
   * @param relations  the names (alias or table name) of the relations whose columns it mentions, in order of appearance
   * @param derived    whether it was taken out of an {@code OR} ({@link #partsOfOrs}), which is tested too: see {@link DerivedFilter}
   */
  public record Conjunct(Expression expression, Set<String> relations, boolean derived) {
    Conjunct(final Expression expression, final Set<String> relations) {
      this(expression, relations, false);
    }

    /** True when every relation the term mentions is in {@code side}; a term that mentions none is within every side. */
    boolean within(final Set<String> side) {
      return side.containsAll(relations);
    }

    boolean mentionsAny() {
      return !relations.isEmpty();
    }
  }

  /**
   * The placement of the terms of one join node.
   *
   * @param toLeft   terms pushed into the left input
   * @param toRight  terms pushed into the right input
   * @param matching terms that decide which row pairs match: join keys and the residual
   * @param above    terms that stay above this node
   */
  public record Placement(List<Conjunct> toLeft, List<Conjunct> toRight, List<Conjunct> matching, List<Conjunct> above) {
  }

  /**
   * Places the incoming {@code WHERE} terms and the {@code ON} terms of a join node by the table of the class comment.
   *
   * @param incoming the {@code WHERE} terms this node may evaluate, each within the relations of the node
   * @param on       the {@code ON} terms of the node
   */
  public static Placement place(final TableReference.JoinType type, final Set<String> left, final Set<String> right,
      final List<Conjunct> incoming, final List<Conjunct> on) {
    final boolean inner = type == TableReference.JoinType.INNER;
    final List<Conjunct> toLeft = new ArrayList<>();
    final List<Conjunct> toRight = new ArrayList<>();
    final List<Conjunct> matching = new ArrayList<>();
    final List<Conjunct> above = new ArrayList<>();
    if (type == TableReference.JoinType.FULL) {
      // both inputs are null-supplying and preserved: nothing moves below the join, and every ON term decides the match
      above.addAll(incoming);
      matching.addAll(on);
      return new Placement(toLeft, toRight, matching, above);
    }
    if (type == TableReference.JoinType.RIGHT) {
      // the mirror of LEFT: the right input is preserved, the left one is null-supplying
      for (final Conjunct term : incoming) {
        if (term.within(right))
          toRight.add(term);
        else
          above.add(term);
      }
      for (final Conjunct term : on) {
        if (term.mentionsAny() && term.within(left))
          toLeft.add(term);
        else
          matching.add(term);
      }
      return new Placement(toLeft, toRight, matching, above);
    }
    // the terms of the node come first, as in PostgreSQL: one of them may guard a term from above from an error
    for (final Conjunct term : on) {
      if (inner && term.mentionsAny() && term.within(left))
        toLeft.add(term);
      else if (term.mentionsAny() && term.within(right))
        toRight.add(term);
      else
        matching.add(term);
    }
    for (final Conjunct term : incoming) {
      if (term.within(left))
        toLeft.add(term);
      else if (inner && term.within(right))
        toRight.add(term);
      else if (inner)
        matching.add(term);
      else
        above.add(term);
    }
    return new Placement(toLeft, toRight, matching, above);
  }

  /** Whether a term is an {@code EXISTS}, with any number of {@code NOT} before it. */
  static boolean isExists(final Expression expression) {
    return expression instanceof Expression.Exists
        || expression instanceof Expression.UnaryOp op && op.operator() == Expression.UnaryOperator.NOT && isExists(op.operand());
  }

  /**
   * Whether a term compares with an aggregate subquery that reads the tables of the join, by any operator but {@code =}, which can be a key of the join. Above an inner join it is a
   * step that can look at the rows that come ({@code SubqueryComparison}, fork issue #762).
   */
  static boolean comparesWithSubquery(final Expression expression, final RelationScope scope, final Parameters parameters) {
    if (!(expression instanceof Expression.BinaryOp op))
      return false;
    return switch (op.operator()) {
      case NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL -> hasCorrelatedSubquery(op, scope, parameters);
      default -> false;
    };
  }

  private static boolean hasCorrelatedSubquery(final Expression expression, final RelationScope scope, final Parameters parameters) {
    if (expression instanceof Expression.ScalarSubquery subquery)
      return subquery.query() instanceof SelectStatement select && SelectPlanner.oneRowOfAggregates(select)
          && !relations(expression, scope, parameters).isEmpty();
    return ExpressionCompiler.children(expression).stream().anyMatch(child -> hasCorrelatedSubquery(child, scope, parameters));
  }

  /** The top level {@code AND} terms of a condition, left to right. */
  public static List<Expression> conjuncts(final Expression expression) {
    final List<Expression> out = new ArrayList<>();
    if (expression instanceof Expression.BinaryOp op && op.operator() == Expression.BinaryOperator.AND) {
      out.addAll(conjuncts(op.left()));
      out.addAll(conjuncts(op.right()));
    } else
      out.add(expression);
    return out;
  }

  /** The terms of a condition with the relations each one reads, resolved in {@code scope}. */
  static List<Conjunct> terms(final Expression condition, final RelationScope scope, final Parameters parameters) {
    final List<Conjunct> out = new ArrayList<>();
    for (final Expression term : conjuncts(condition))
      out.add(new Conjunct(term, relations(term, scope, parameters)));
    return out;
  }

  /**
   * What the {@code OR} terms that read several relations say about each one of {@code filterable} alone: {@code (a.x = 1 AND b.y = 2)
   * OR (a.x = 3 AND b.y = 4)} can only be true for a row of {@code a} with {@code a.x = 1 OR a.x = 3}. These terms are added to the
   * others and take the place of none, so they filter an input of a join early and change no row of the answer (fork issue #764). It
   * is {@code extract_restriction_or_clauses} of PostgreSQL's {@code orclauses.c}. A part is tested without the terms on the other
   * relations beside it, which may guard it, so a row for which it fails passes ({@link DerivedFilter}). PostgreSQL leaves out a part
   * that its statistics say most rows pass; here a part is left out unless every branch of it has an equality or an {@code IN}. A term
   * with a subquery, a volatile function, or a function of the session gives none.
   */
  static List<Conjunct> partsOfOrs(final List<Conjunct> terms, final Set<String> filterable, final RelationScope scope,
      final Parameters parameters) {
    final List<Conjunct> out = new ArrayList<>();
    for (final Conjunct term : terms) {
      final Expression expression = term.expression();
      if (term.relations().size() < 2 || !(expression instanceof Expression.BinaryOp op) || op.operator() != Expression.BinaryOperator.OR
          || ReadTwice.callsVolatile(expression) || ReadTwice.mayChange(expression))
        continue;
      partsOf(expression, scope, parameters).byRelation().forEach((relation, part) -> {
        if (part.narrow() && filterable.contains(relation))
          out.add(new Conjunct(part.condition(), Set.of(relation), true));
      });
    }
    return out;
  }

  /** A condition on one relation, and whether it is likely to keep few rows: each way for it to be true has an equality. */
  private record Part(Expression condition, boolean narrow) {
  }

  /**
   * What a condition says about single relations.
   *
   * @param read       the relations that the condition reads
   * @param byRelation for a relation, a condition that reads it alone and is true whenever the whole condition is
   */
  private record Parts(Set<String> read, Map<String, Part> byRelation) {
  }

  private static Parts partsOf(final Expression expression, final RelationScope scope, final Parameters parameters) {
    if (!(expression instanceof Expression.BinaryOp op)
        || op.operator() != Expression.BinaryOperator.AND && op.operator() != Expression.BinaryOperator.OR) {
      final Set<String> read = relations(expression, scope, parameters);
      final boolean narrow = expression instanceof Expression.BinaryOp compared && compared.operator() == Expression.BinaryOperator.EQUAL
          || expression instanceof Expression.InList in && !in.negated();
      return new Parts(read, read.size() == 1 ? Map.of(read.iterator().next(), new Part(expression, narrow)) : Map.of());
    }
    final Parts left = partsOf(op.left(), scope, parameters);
    final Parts right = partsOf(op.right(), scope, parameters);
    final Set<String> read = new LinkedHashSet<>(left.read());
    read.addAll(right.read());
    final boolean and = op.operator() == Expression.BinaryOperator.AND;
    final Map<String, Part> byRelation = new LinkedHashMap<>();
    for (final String relation : read) {
      final Part first = left.byRelation().get(relation);
      final Part second = right.byRelation().get(relation);
      if (first != null && second != null)
        byRelation.put(relation, new Part(new Expression.BinaryOp(op.position(), op.operator(), first.condition(), second.condition()),
            and ? first.narrow() || second.narrow() : first.narrow() && second.narrow()));
      else if (and && (first != null || second != null))
        byRelation.put(relation, first != null ? first : second);
    }
    return new Parts(read, byRelation);
  }

  /**
   * The relations whose columns an expression mentions, itself or in a subquery of it. Every column reference is resolved in
   * {@code scope}, so an unknown or ambiguous name is the error PostgreSQL gives ({@code 42703}, {@code 42702}, {@code 42P01}).
   */
  static Set<String> relations(final Expression expression, final RelationScope scope, final Parameters parameters) {
    final Set<String> out = new LinkedHashSet<>();
    collect(expression, scope, parameters, false, out);
    return out;
  }

  /** @param compared whether the expression is an operand of a comparison */
  private static void collect(final Expression expression, final RelationScope scope, final Parameters parameters, final boolean compared,
      final Set<String> out) {
    if (expression instanceof Expression.ColumnRef reference) {
      final RelationScope asked = scope.unused();
      // the values of two integer types compare the same way, but a computation can be out of range in one of them only
      final boolean integer = asked.column(reference).type().isInteger();
      addRead(asked, compared && integer, out);
      return;
    }
    if (expression instanceof Expression.ScalarSubquery || expression instanceof Expression.InSubquery) {
      readByPlanning(expression, scope, parameters, out);
      return;
    }
    if (expression instanceof Expression.Exists) {
      // the references of the subquery that this scope knows are the ones that read the outer query (or are taken for them, which only
      // keeps the term higher than it could be); the others belong to the subquery and are its own business
      for (final Expression child : ExpressionCompiler.children(expression)) {
        try {
          collect(child, scope, parameters, false, out);
        } catch (final RuntimeException ignored) {
          // not a column of this scope
        }
      }
      // those references do not include the ones of a scalar or IN subquery inside it
      readByPlanning(expression, scope, parameters, out);
      return;
    }
    final boolean comparesThem = compares(expression);
    for (final Expression child : ExpressionCompiler.children(expression))
      collect(child, scope, parameters, comparesThem, out);
  }

  /**
   * Adds the relations that an expression with a subquery reads, by planning it (fork issue #170): a name that neither the subquery
   * nor a query inside it has is resolved in a copy of the scope, which records the column that answers it. A column of a query
   * around the join is not recorded.
   */
  private static void readByPlanning(final Expression expression, final RelationScope scope, final Parameters parameters,
      final Set<String> out) {
    final RelationScope asked = scope.unused();
    new ExpressionCompiler(asked, parameters).compile(expression);
    addRead(asked, false, out);
  }

  /**
   * Adds the relations of the columns that a scope recorded. A column of {@code USING} whose two sides have different types has a type of
   * its own above their join only, so it is of both sides, unless one of them alone gives the same.
   */
  private static void addRead(final RelationScope asked, final boolean oneSideDoes, final Set<String> out) {
    final BitSet converted = asked.convertedColumns();
    // none for a column of a query around this one
    for (final int index : asked.usedColumns().stream().toArray()) {
      final RelationSource.Field field = asked.fields().get(index);
      out.add(field.relation());
      // a text is the same in both of its types
      if (converted.get(index) && !field.type().isString() && !(oneSideDoes && field.type().isInteger()))
        for (final RelationSource.Field side : asked.fields())
          if (side.name().equalsIgnoreCase(field.name()))
            out.add(side.relation());
    }
  }

  /** {@link #relations} of an operand of a comparison that is a join key. */
  static Set<String> relationsOfOperand(final Expression operand, final RelationScope scope, final Parameters parameters) {
    final Set<String> out = new LinkedHashSet<>();
    collect(operand, scope, parameters, true, out);
    return out;
  }

  /**
   * The terms in the order in which they are tested: the cheap ones first, as in PostgreSQL ({@code order_qual_clauses}), and terms of
   * one cost as they come. So {@code x > 0} is tested before {@code 10 / x = 5} wherever the two are written.
   */
  static List<Conjunct> inOrderOfCost(final List<Conjunct> terms, final RelationScope scope, final Parameters parameters) {
    return inOrderOfCost(terms, Conjunct::expression, subquery -> !relations(subquery, scope, parameters).isEmpty());
  }

  /**
   * {@link #inOrderOfCost(List, RelationScope, Parameters)} for terms of any kind.
   *
   * @param expressionOf the expression of a term
   * @param readsRow     whether a subquery reads the row that is tested
   */
  public static <T> List<T> inOrderOfCost(final List<T> terms, final Function<T, Expression> expressionOf,
      final Predicate<Expression.ScalarSubquery> readsRow) {
    if (terms.size() < 2)
      return terms;
    final Map<T, Integer> cost = new IdentityHashMap<>();
    for (final T term : terms) {
      final Expression expression = expressionOf.apply(term);
      // of two terms of one cost, the one without a subquery can be tested by the threads of a scan
      cost.put(term, 2 * cost(expression, readsRow, SUBQUERY_COST) + (ReadTwice.hasSubquery(expression) ? 1 : 0));
    }
    return terms.stream().sorted(Comparator.comparingInt(cost::get)).toList();
  }

  /**
   * {@link #inOrderOfCost} for terms that are tested once in a statement without {@code FROM}, which PostgreSQL sorts: a subquery
   * that runs once is a value by then, also an {@code EXISTS}, and terms of one cost stay as they come.
   */
  public static <T> List<T> inOrderOfCostOnce(final List<T> terms, final Function<T, Expression> expressionOf) {
    return terms.stream().sorted(Comparator.comparingInt(term -> cost(expressionOf.apply(term), subquery -> false, 0))).toList();
  }

  /** The operators, functions, and casts of an expression. A subquery that reads the row costs more than all of them, and one that does not runs once. */
  private static int cost(final Expression expression, final Predicate<Expression.ScalarSubquery> readsRow, final int exists) {
    if (expression instanceof Expression.ScalarSubquery subquery)
      return readsRow.test(subquery) ? SUBQUERY_COST : 0;
    if (expression instanceof Expression.Exists)
      return exists;
    if (expression instanceof Expression.InSubquery)
      return SUBQUERY_COST;
    // a constant is computed once
    if (JoinPlanner.fixed(expression))
      return 0;
    int cost = switch (expression) {
      case Expression.BinaryOp op -> op.operator() == Expression.BinaryOperator.AND || op.operator() == Expression.BinaryOperator.OR ? 0 : 1;
      case Expression.UnaryOp op -> op.operator() == Expression.UnaryOperator.NOT ? 0 : 1;
      case Expression.Between between -> 2;
      case Expression.InList in -> Math.max(1, in.values().size() / 2);
      case Expression.FunctionCall call -> 1;
      case Expression.SpecialFunction call -> 1;
      case Expression.Cast cast -> 1;
      case Expression.Like like -> 1;
      case Expression.Quantified quantified -> 1;
      default -> 0;
    };
    for (final Expression child : ExpressionCompiler.children(expression))
      cost = Math.min(SUBQUERY_COST, cost + cost(child, readsRow, exists));
    return cost;
  }

  /**
   * Whether an expression only compares the values of its operands. Not with a text in quotes, which is read in the type of the other
   * operand and can be out of range there.
   */
  private static boolean compares(final Expression expression) {
    return ExpressionCompiler.children(expression).stream().noneMatch(Expression.StringLiteral.class::isInstance)
        && (expression instanceof Expression.InList || expression instanceof Expression.Quantified || expression instanceof Expression.Between || expression instanceof Expression.IsNull
        || expression instanceof Expression.BinaryOp op && switch (op.operator()) {
          case EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL, IS_DISTINCT_FROM, IS_NOT_DISTINCT_FROM -> true;
          default -> false;
        });
  }
}
