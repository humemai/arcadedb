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
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * {@code unnest} as a whole item of a select list (fork issue #233), read as the same function in {@code FROM}:
 * {@code SELECT id, unnest(tags) FROM f} is {@code SELECT id, u.x FROM f, unnest(tags) AS u(x)}. A row whose array is empty or
 * {@code NULL} gives no row, and several calls run side by side, the shorter ones padded with {@code NULL}, as the arguments of one
 * {@code unnest} in {@code FROM} do. A call inside another expression stays refused.
 * <p>
 * The functions that return one column, {@code generate_series}, {@code jsonb_array_elements}, {@code jsonb_array_elements_text},
 * {@code jsonb_object_keys} and {@code jsonb_path_query}, are read the same way (fork issues #390 and #489), one of them in a select
 * list: {@code SELECT id, generate_series(1, 3) FROM t} is {@code SELECT id, g.x FROM t, generate_series(1, 3) AS g(x)}. A second
 * call that returns rows beside it is refused, because PostgreSQL runs them in step and a function in {@code FROM} cannot.
 * <p>
 * PostgreSQL expands the arrays after it has grouped the rows and computed the window functions, which a function in {@code FROM}
 * comes before, so a query with either is refused, unless it groups by each call (its alias or its place in the select list):
 * PostgreSQL then expands the arrays before it groups, as a function in {@code FROM} does. A bare {@code *} is refused, which
 * would show the column of the function.
 */
final class SelectListUnnest {
  /**
   * The names of the function and of its columns, which {@code EXPLAIN} shows. No statement writes them by chance, so a name that
   * the statement writes is found, or is missing, as without them.
   */
  private static final String RELATION = "unnest (select list)";
  private static final String COLUMN   = "unnest (select list) ";

  private static final String WAY_OUT = ": write unnest in FROM, as in SELECT t.id, tag FROM t, unnest(t.tags) AS tag";

  /** The start of the alias of a column that {@code DISTINCT ON} hands up before its name is known. */
  static final String PLANNED_NAME = "distinct on (select list) column ";

  private SelectListUnnest() {
  }

  /** The statement with the calls moved into {@code FROM}; the statement itself when its select list has none. */
  static SelectStatement rewrite(final SelectStatement select) {
    if (select.items().stream().noneMatch(SelectListUnnest::isUnnest))
      return select;
    final SelectStatement distinctFirst = distinctOnFirst(select);
    if (distinctFirst != null)
      return distinctFirst;
    final List<Expression> computed = Stream.concat(Stream.concat(select.items().stream()
        .filter(SelectItem.Projection.class::isInstance).map(item -> ((SelectItem.Projection) item).expression()),
        select.orderBy().stream().map(SortItem::expression)), select.distinctOn().stream()).toList();
    // a call that the query groups by is expanded before the grouping, as PostgreSQL does (fork issue #242): a key of GROUP BY
    // that is its alias or its place in the select list
    final boolean grouped = !select.groupBy().isEmpty() || select.having() != null
        || computed.stream().anyMatch(ExpressionCompiler::containsAggregate);
    final boolean keysOnly = !select.groupBy().isEmpty() && allCallsAreKeys(select);
    if (grouped && !keysOnly || computed.stream().anyMatch(SelectListUnnest::hasWindow))
      throw PostgreSQLEvaluationException.unsupported("unnest in the select list of a query with GROUP BY, HAVING, an aggregate or"
          + " a window function is not supported by the postgresql language, unless the query groups by its alias or its place in"
          + " the select list, as in SELECT unnest(tags) AS tag, count(*) FROM t GROUP BY tag" + WAY_OUT);

    final List<SelectItem> items = new ArrayList<>(select.items().size());
    final List<Expression> arrays = new ArrayList<>();
    final List<Name> columns = new ArrayList<>();
    Expression.FunctionCall first = null;
    for (final SelectItem item : select.items()) {
      if (item instanceof SelectItem.Star star && star.qualifier().isEmpty())
        throw PostgreSQLEvaluationException.unsupported(
            "SELECT * beside unnest in a select list is not supported by the postgresql language: name the table, as in t.*");
      if (!isUnnest(item)) {
        items.add(item);
        continue;
      }
      final SelectItem.Projection projection = (SelectItem.Projection) item;
      final Expression.FunctionCall call = (Expression.FunctionCall) projection.expression();
      final SourcePosition position = call.position();
      if (first == null)
        first = call;
      else if (isWholeCall(first) || isWholeCall(call))
        throw PostgreSQLEvaluationException.unsupported(functionName(isWholeCall(first) ? first : call)
            + " beside another function that returns rows in a select list is not supported by the postgresql language:"
            + " write one of them in FROM, as in SELECT t.id, v FROM t, " + functionName(isWholeCall(first) ? first : call)
            + "(...) AS v");
      final Name column = new Name(position, COLUMN + (columns.size() + 1), true);
      columns.add(column);
      if (isWholeCall(call))
        arrays.addAll(call.args());
      else
        arrays.add(call.args().get(0));
      items.add(new SelectItem.Projection(projection.position(),
          new Expression.ColumnRef(position, List.of(new Name(position, RELATION, true)), column),
          projection.alias() != null ? projection.alias()
              : new Name(position, isWholeCall(call) ? functionName(call) : "unnest", true)));
    }
    final SourcePosition position = first.position();
    final List<TableReference> from = new ArrayList<>(select.from());
    from.add(new TableReference.Function(position,
        new Expression.FunctionCall(position, first.name(), arrays, false, false), new Name(position, RELATION, true), columns,
        false));
    return new SelectStatement(select.position(), select.distinct(), select.distinctOn(), items, from, select.where(),
        select.groupBy(), select.having(), select.orderBy(), select.limit(), select.offset(), select.windows());
  }

  /**
   * {@code DISTINCT ON} with an {@code ORDER BY} that names no call: PostgreSQL drops the rows before it expands the calls, so each
   * kept row gives all its values of the call (fork issue #554). The statement becomes the query without the calls, which keeps
   * the rows, and an outer query that expands the call over the arguments that the inner one hands up. {@code null} when this does
   * not hold: a call that a key names, a {@code DISTINCT ON} without {@code ORDER BY} (PostgreSQL sorts by the calls as well, so
   * the first row of a group has the first value of the call), grouping, a star, or two items with the same output name.
   */
  private static SelectStatement distinctOnFirst(final SelectStatement select) {
    if (select.distinctOn().isEmpty() || select.orderBy().isEmpty() || !select.groupBy().isEmpty() || select.having() != null)
      return null;
    final List<SelectItem> items = new ArrayList<>();
    final List<SelectItem> arguments = new ArrayList<>();
    final List<SelectItem> outer = new ArrayList<>();
    final java.util.Set<String> names = new java.util.HashSet<>();
    final SourcePosition position = select.position();
    final Name source = new Name(position, "distinct on (select list)", true);
    for (int i = 0; i < select.items().size(); i++) {
      final SelectItem item = select.items().get(i);
      if (!(item instanceof SelectItem.Projection projection))
        return null;
      if (!isUnnest(item)) {
        final String name = projection.alias() != null ? projection.alias().value() : SelectPlanner.outputName(projection.expression());
        if (name == null || !names.add(name) || containsCall(projection.expression()))
          return null;
        // the name of a column of a * is not known yet: the planner puts it on the column after it has planned the subquery
        final boolean planned = projection.alias() == null && SelectPlanner.isNamedByItsPlan(projection.expression());
        final Name column = new Name(position, planned ? PLANNED_NAME + (i + 1) : name, true);
        items.add(planned ? new SelectItem.Projection(projection.position(), projection.expression(), column) : item);
        outer.add(new SelectItem.Projection(projection.position(), new Expression.ColumnRef(position, List.of(source), column), column));
        continue;
      }
      final Expression.FunctionCall call = (Expression.FunctionCall) projection.expression();
      final int place = i + 1;
      for (final Expression key : select.distinctOn())
        if (names(key, outputName(projection, call), place))
          return null;
      for (final SortItem key : select.orderBy())
        if (names(key.expression(), outputName(projection, call), place))
          return null;
      items.add(new SelectItem.Projection(projection.position(), new Expression.IntegerLiteral(position, java.math.BigInteger.ZERO),
          new Name(position, "distinct on (select list) slot " + place, true)));
      final List<Expression> references = new ArrayList<>();
      for (final Expression argument : isWholeCall(call) ? call.args() : List.of(call.args().get(0))) {
        final Name hidden = new Name(position, "distinct on (select list) argument " + (arguments.size() + 1), true);
        arguments.add(new SelectItem.Projection(projection.position(), argument, hidden));
        references.add(new Expression.ColumnRef(position, List.of(source), hidden));
      }
      outer.add(new SelectItem.Projection(projection.position(),
          new Expression.FunctionCall(call.position(), call.name(), references, false, false), projection.alias()));
    }
    // the hidden columns come last, so that the places of the select list that ORDER BY and DISTINCT ON write stay what they are
    items.addAll(arguments);
    final SelectStatement query = new SelectStatement(position, false, select.distinctOn(), items, select.from(), select.where(),
        select.groupBy(), null, select.orderBy(), null, null, select.windows());
    final SelectStatement expanded = new SelectStatement(position, false, List.of(), outer,
        List.of(new TableReference.Subquery(position, query, source, List.of())), null, List.of(), null, List.of(), select.limit(),
        select.offset());
    return rewrite(expanded);
  }

  /** The name that the output column of a call has: its alias, or the name of the function. */
  private static Name outputName(final SelectItem.Projection projection, final Expression.FunctionCall call) {
    return projection.alias() != null ? projection.alias()
        : new Name(call.position(), isWholeCall(call) ? functionName(call) : "unnest", false);
  }

  /** Whether the key of {@code ORDER BY} or {@code DISTINCT ON} is the select item at the place, by alias or number, or has a call. */
  private static boolean names(final Expression key, final Name alias, final int place) {
    return key instanceof Expression.IntegerLiteral ordinal && ordinal.value().intValue() == place
        || alias != null && key instanceof Expression.ColumnRef ref && ref.qualifier().isEmpty() && sameName(ref.column(), alias)
        || containsCall(key);
  }

  private static boolean containsCall(final Expression expression) {
    if (expression instanceof Expression.FunctionCall call && (isWholeCall(call) || "unnest".equals(functionName(call))))
      return true;
    return ExpressionCompiler.children(expression).stream().anyMatch(SelectListUnnest::containsCall);
  }

  /** Whether the item is a plain call of {@code unnest} with one argument, the only form a select list has. */
  private static boolean isUnnest(final SelectItem item) {
    if (!(item instanceof SelectItem.Projection projection) || !(projection.expression() instanceof Expression.FunctionCall call))
      return false;
    final List<Name> name = call.name();
    return (name.size() == 1 || name.size() == 2 && "pg_catalog".equals(name.get(0).value()))
        && ("unnest".equals(functionName(call)) && call.args().size() == 1
        || isWholeCall(call) && call.args().size() >= minimumArguments(call) && call.args().size() <= maximumArguments(call))
        && !call.distinct()
        && !call.star() && call.over() == null && call.orderBy().isEmpty() && call.filter() == null;
  }

  private static String functionName(final Expression.FunctionCall call) {
    return call.name().get(call.name().size() - 1).value().toLowerCase(Locale.ROOT);
  }

  /**
   * Whether the call is of a function that returns one column and that a select list reads as it reads {@code unnest}, with all
   * its arguments in the function of {@code FROM}: {@code jsonb_path_query} (fork issue #390), {@code generate_series},
   * {@code jsonb_array_elements}, {@code jsonb_array_elements_text}, and {@code jsonb_object_keys} (fork issue #489).
   */
  private static boolean isWholeCall(final Expression.FunctionCall call) {
    return switch (functionName(call)) {
      case "jsonb_path_query", "generate_series", "jsonb_array_elements", "jsonb_array_elements_text", "jsonb_object_keys" -> true;
      default -> false;
    };
  }

  private static int minimumArguments(final Expression.FunctionCall call) {
    return switch (functionName(call)) {
      case "jsonb_path_query", "generate_series" -> 2;
      default -> 1;
    };
  }

  private static int maximumArguments(final Expression.FunctionCall call) {
    return switch (functionName(call)) {
      case "jsonb_path_query" -> 4;
      case "generate_series" -> 3;
      default -> 1;
    };
  }

  /** Whether the expression has a window function anywhere in it. */
  private static boolean hasWindow(final Expression expression) {
    if (expression instanceof Expression.FunctionCall call && call.over() != null)
      return true;
    return ExpressionCompiler.children(expression).stream().anyMatch(SelectListUnnest::hasWindow);
  }

  /**
   * Whether each call of the select list is a key of {@code GROUP BY}: the key is the alias of the call, unqualified, or its place in
   * the select list. A key that names a column of a table of {@code FROM} as well is that column, in PostgreSQL and in the
   * planner.
   */
  private static boolean allCallsAreKeys(final SelectStatement select) {
    final List<SelectItem> items = select.items();
    for (int i = 0; i < items.size(); i++) {
      if (!isUnnest(items.get(i)))
        continue;
      final Name alias = ((SelectItem.Projection) items.get(i)).alias();
      final int place = i + 1;
      final boolean key = select.groupBy().stream().anyMatch(group ->
          group instanceof Expression.IntegerLiteral ordinal && ordinal.value().intValue() == place
              || alias != null && group instanceof Expression.ColumnRef ref && ref.qualifier().isEmpty() && sameName(ref.column(), alias));
      if (!key)
        return false;
    }
    return true;
  }

  private static boolean sameName(final Name a, final Name b) {
    final String left = a.quoted() ? a.value() : a.value().toLowerCase(Locale.ROOT);
    final String right = b.quoted() ? b.value() : b.value().toLowerCase(Locale.ROOT);
    return left.equals(right);
  }
}
