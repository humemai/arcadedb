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

import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.ast.WithStatement;
import com.arcadedb.query.postgresql.ast.WriteStatement;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The well-formedness rules of a {@code WITH RECURSIVE} item, as PostgreSQL 18 checks them in {@code checkWellFormedRecursion} of
 * {@code parse_cte.c} (fork issue #613): an item that reads its own name has the form {@code non_recursive_term UNION [ALL]
 * recursive_term}, reads the name once and only in a place where the rows of the last round can stand for it. Each refusal has
 * SQLSTATE {@code 42P19} and PostgreSQL's text.
 */
final class RecursiveWithCheck {
  private static final String HINT = "Put it on the query that reads the name: WITH RECURSIVE t AS (...) SELECT * FROM t ORDER BY ... LIMIT ...";

  private enum Context {
    OK, NON_RECURSIVE_TERM, SUBLINK, OUTER_JOIN, INTERSECT, EXCEPT
  }

  private final String             name;
  private final boolean            detect;
  private final Deque<Set<String>> inner = new ArrayDeque<>();
  private       Context            context = Context.OK;
  private       int                references;

  private RecursiveWithCheck(final String name, final boolean detect) {
    this.name = name;
    this.detect = detect;
  }

  /**
   * Refuses items of a {@code WITH RECURSIVE} that read each other in a cycle, as PostgreSQL does in {@code makeDependencyGraph} of
   * {@code parse_cte.c} (fork issue #613): {@code 0A000}. An item that reads only itself is no mutual recursion.
   */
  static void noMutualRecursion(final List<WithStatement.Cte> items) {
    final int count = items.size();
    final boolean[][] reads = new boolean[count][count];
    for (int i = 0; i < count; i++)
      for (int j = 0; j < count; j++)
        if (i != j) {
          final RecursiveWithCheck finder = new RecursiveWithCheck(items.get(j).name().value(), true);
          // the target of a write is a table of the catalog, never an item of the WITH
          if (items.get(i).query() instanceof WriteStatement write)
            finder.skip = write.table();
          finder.walk(items.get(i).query());
          reads[i][j] = finder.references > 0;
        }
    for (int k = 0; k < count; k++)
      for (int i = 0; i < count; i++)
        for (int j = 0; j < count; j++)
          reads[i][j] |= reads[i][k] && reads[k][j];
    for (int i = 0; i < count; i++)
      for (int j = i + 1; j < count; j++)
        if (reads[i][j] && reads[j][i])
          throw new PostgreSQLFeatureNotSupportedException("mutual recursion between WITH items is not implemented",
              "Write one recursive item that does both, or let an item read the other only in a query after it");
  }

  /**
   * The type modifiers of the two terms of a recursive union, as PostgreSQL's {@code analyzeCTE} compares them (fork issue #613,
   * line 1073 of {@code with.sql}): a column that the non-recursive term gives a {@code numeric(p,s)} or a {@code varchar(n)} keeps
   * that modifier only when the recursive term gives the same, else the union has none, and the item is refused with {@code 42804}.
   * The planner carries no modifier on an output column, so only a column that is a cast in the select list of each term is known
   * here; a column that is not (an arithmetic result, a column of a table) is not judged, which accepts what PostgreSQL may refuse.
   *
   * @param untyped the columns where the recursive term has a literal, {@code NULL} or a parameter of no type, which has no modifier
   * @return the message of the refusal, or {@code null} when no pair of columns is known to differ
   */
  static String modifierMismatch(final String name, final Statement nonRecursive, final Statement recursive,
      final BitSet untyped) {
    final List<TypeName> declared = castTypes(nonRecursive);
    final List<TypeName> produced = castTypes(recursive);
    if (declared == null)
      return null;
    for (int i = 0; i < declared.size(); i++) {
      final TypeName first = declared.get(i);
      final TypeName second = produced == null || produced.size() != declared.size() ? null : produced.get(i);
      if (first == null || !untyped.get(i) && (second == null || !first.name().equals(second.name())))
        continue;
      final String type = first.name().get(first.name().size() - 1);
      final String shown = "numeric".equals(type) ? "numeric" : "varchar".equals(type) ? "character varying" : null;
      final String modifier = shown == null ? null : modifier(first, "numeric".equals(type));
      if (modifier == null || modifier.isEmpty() || !untyped.get(i) && modifier.equals(modifier(second, "numeric".equals(type))))
        continue;
      return "recursive query \"" + name + "\" column " + (i + 1) + " has type " + shown + modifier
          + " in non-recursive term but type " + shown + " overall. Hint: Cast the output of the non-recursive term to the correct"
          + " type.";
    }
    return null;
  }

  /**
   * Whether column {@code index} of the term is known to have no type modifier: a type that takes none, a cast that gives none, a
   * decimal literal, or the result of a function. An output column carries no modifier here, so another expression is not known.
   */
  static boolean hasNoModifier(final Statement term, final int index, final PgType type) {
    switch (type) {
    case VARCHAR, NUMERIC, TIMESTAMP, TIMESTAMPTZ, TIME, INTERVAL, VECTOR -> {
      final List<Expression> columns = columns(term);
      if (columns == null || index >= columns.size())
        return false;
      final Expression column = columns.get(index);
      return column instanceof Expression.Cast cast ? cast.type().modifiers().isEmpty()
          : column instanceof Expression.DecimalLiteral || column instanceof Expression.FunctionCall;
    }
    default -> {
      return true;
    }
    }
  }

  /** {@code (3,0)} for {@code numeric(3)} or {@code numeric(3,0)}, {@code (3)} for {@code varchar(3)}, {@code null} for none. */
  private static String modifier(final TypeName type, final boolean numeric) {
    final List<Expression> modifiers = type.modifiers();
    if (modifiers.isEmpty() || !(modifiers.get(0) instanceof Expression.IntegerLiteral first))
      return modifiers.isEmpty() ? "" : null;
    if (modifiers.size() == 1)
      return "(" + first.value() + (numeric ? ",0" : "") + ")";
    return modifiers.get(1) instanceof Expression.IntegerLiteral second ? "(" + first.value() + "," + second.value() + ")" : null;
  }

  /**
   * The type of the cast that each column of a term is, {@code null} for a column that is no cast; {@code null} for a term that is
   * not one {@code SELECT} with no {@code *}, where the columns cannot be told apart from the items.
   */
  private static List<TypeName> castTypes(final Statement term) {
    final List<Expression> columns = columns(term);
    if (columns == null)
      return null;
    final List<TypeName> types = new ArrayList<>(columns.size());
    for (final Expression column : columns)
      types.add(column instanceof Expression.Cast cast && cast.type().arrayDimensions() == 0 ? cast.type() : null);
    return types;
  }

  private static List<Expression> columns(final Statement term) {
    Statement core = term;
    while (core instanceof WithStatement with)
      core = with.body();
    if (!(core instanceof SelectStatement select))
      return null;
    final List<Expression> columns = new ArrayList<>();
    for (final SelectItem item : select.items()) {
      if (!(item instanceof SelectItem.Projection projection))
        return null;
      columns.add(projection.expression());
    }
    return columns;
  }

  /**
   * Checks one item of a {@code WITH RECURSIVE}.
   *
   * @return {@code true} when the item reads its own name (it is a recursive query and passed the checks), {@code false} when it
   * does not (it is an ordinary query)
   */
  static boolean check(final WithStatement.Cte definition) {
    final String name = definition.name().value();
    final RecursiveWithCheck finder = new RecursiveWithCheck(name, true);
    finder.walk(definition.query());
    if (finder.references == 0)
      return false;

    Statement core = definition.query();
    List<WithStatement.Cte> wrapped = List.of();
    if (core instanceof WithStatement with) {
      wrapped = with.ctes();
      core = with.body();
    }
    if (core instanceof WriteStatement)
      throw invalid("recursive query \"" + name + "\" must not contain data-modifying statements");
    if (!(core instanceof SetOperationStatement set) || set.kind() != SetOperationStatement.Kind.UNION)
      throw invalid("recursive query \"" + name + "\" does not have the form non-recursive-term UNION [ALL] recursive-term");

    // PostgreSQL insists that a WITH on top of the UNION does not read the name, and says so before it looks at the terms
    final RecursiveWithCheck withs = new RecursiveWithCheck(name, false);
    withs.context = Context.SUBLINK;
    withs.walk(wrapped);
    if (!set.orderBy().isEmpty())
      throw new PostgreSQLFeatureNotSupportedException("ORDER BY in a recursive query is not implemented",
          HINT);
    if (set.offset() != null)
      throw new PostgreSQLFeatureNotSupportedException("OFFSET in a recursive query is not implemented",
          HINT);
    if (set.limit() != null)
      throw new PostgreSQLFeatureNotSupportedException("LIMIT in a recursive query is not implemented",
          HINT);

    final RecursiveWithCheck left = new RecursiveWithCheck(name, false);
    left.context = Context.NON_RECURSIVE_TERM;
    left.walk(set.left());
    final RecursiveWithCheck right = new RecursiveWithCheck(name, false);
    right.walk(set.right());
    noAggregates(set.right());
    return true;
  }

  /** An aggregate in the select list or the {@code HAVING} of the recursive term, which runs once for each round. */
  private static void noAggregates(final Statement term) {
    if (term instanceof SetOperationStatement set) {
      noAggregates(set.left());
      noAggregates(set.right());
    } else if (term instanceof WithStatement with) {
      noAggregates(with.body());
    } else if (term instanceof SelectStatement select) {
      final RecursiveWithCheck aggregates = new RecursiveWithCheck("", true);
      aggregates.findAggregates = true;
      aggregates.walk(select.items());
      aggregates.walk(select.having());
      if (aggregates.aggregate)
        throw invalid("aggregate functions are not allowed in a recursive query's recursive term");
    }
  }

  private       Object             skip;
  private       boolean            findAggregates;
  private       boolean            aggregate;

  private static PostgreSQLEvaluationException invalid(final String message) {
    return new PostgreSQLEvaluationException("42P19", message);
  }

  private void reference(final TableReference.Table table) {
    if (table.name().size() != 1 || !table.name().get(0).value().equals(name))
      return;
    for (final Set<String> names : inner)
      if (names.contains(name))
        return;
    if (detect) {
      references++;
      return;
    }
    if (context != Context.OK)
      throw invalid("recursive reference to query \"" + name + "\" must not appear within " + switch (context) {
        case NON_RECURSIVE_TERM -> "its non-recursive term";
        case SUBLINK -> "a subquery";
        case OUTER_JOIN -> "an outer join";
        case INTERSECT -> "INTERSECT";
        default -> "EXCEPT";
      });
    if (++references > 1)
      throw invalid("recursive reference to query \"" + name + "\" must not appear more than once");
  }

  /** Walks a node as PostgreSQL's walker does, the nodes that change what a reference means first, the rest through their parts. */
  private void walk(final Object node) {
    if (node == null || node == skip)
      return;
    if (node instanceof List<?> list) {
      for (final Object element : list)
        walk(element);
    } else if (node instanceof TableReference.Table table) {
      reference(table);
    } else if (node instanceof Expression.FunctionCall call && findAggregates && ExpressionCompiler.isAggregate(call)
        && call.over() == null) {
      aggregate = true;
    } else if (findAggregates && (node instanceof Statement)) {
      // an aggregate of a subquery belongs to the subquery
    } else if (node instanceof WithStatement with) {
      walkWith(with);
    } else if (node instanceof SetOperationStatement set && !detect && context == Context.OK) {
      walkSetOperation(set);
    } else if (node instanceof TableReference.Join join && !detect) {
      walkJoin(join);
    } else if (node instanceof Expression.Exists exists && !detect) {
      sublink(exists.query(), null);
    } else if (node instanceof Expression.ScalarSubquery scalar && !detect) {
      sublink(scalar.query(), null);
    } else if (node instanceof Expression.InSubquery in && !detect) {
      sublink(in.query(), in.operand());
    } else if (node instanceof Record record) {
      for (final RecordComponent component : record.getClass().getRecordComponents())
        try {
          walk(component.getAccessor().invoke(record));
        } catch (final ReflectiveOperationException e) {
          throw new IllegalStateException("cannot read " + component.getName() + " of " + record.getClass().getName(), e);
        }
    }
  }

  /** A subquery of an expression is independent of the place it stands in: a reference in it is never allowed. */
  private void sublink(final Statement query, final Expression operand) {
    final Context saved = context;
    context = Context.SUBLINK;
    walk(query);
    context = saved;
    walk(operand);
  }

  private void walkWith(final WithStatement with) {
    final Set<String> names = new HashSet<>();
    if (with.recursive()) {
      // every name is visible to every item and to the body
      for (final WithStatement.Cte cte : with.ctes())
        names.add(cte.name().value());
      inner.push(names);
      for (final WithStatement.Cte cte : with.ctes())
        walk(cte.query());
    } else {
      // a name is visible to the items after it and to the body
      inner.push(names);
      for (final WithStatement.Cte cte : with.ctes()) {
        walk(cte.query());
        names.add(cte.name().value());
      }
    }
    walk(with.body());
    inner.pop();
  }

  private void walkSetOperation(final SetOperationStatement set) {
    final Context saved = context;
    switch (set.kind()) {
    case UNION -> {
      walk(set.left());
      walk(set.right());
    }
    case INTERSECT -> {
      if (set.all())
        context = Context.INTERSECT;
      walk(set.left());
      walk(set.right());
    }
    case EXCEPT -> {
      if (set.all())
        context = Context.EXCEPT;
      walk(set.left());
      context = Context.EXCEPT;
      walk(set.right());
    }
    }
    context = saved;
    walk(set.orderBy());
    walk(set.limit());
    walk(set.offset());
  }

  private void walkJoin(final TableReference.Join join) {
    final Context saved = context;
    final Context outer = saved == Context.OK ? Context.OUTER_JOIN : saved;
    switch (join.type()) {
    case INNER -> {
      walk(join.left());
      walk(join.right());
    }
    case LEFT -> {
      walk(join.left());
      context = outer;
      walk(join.right());
    }
    case FULL -> {
      context = outer;
      walk(join.left());
      walk(join.right());
    }
    case RIGHT -> {
      context = outer;
      walk(join.left());
      context = saved;
      walk(join.right());
    }
    }
    context = saved;
    walk(join.condition());
  }
}
