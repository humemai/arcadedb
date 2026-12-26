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
package com.arcadedb.query.postgresql.ast;

import java.util.List;
import java.util.Objects;

/**
 * A query: {@code SelectStmt} of {@code gram.y}, the {@code select_no_parens} form that is a single {@code simple_select} with
 * its {@code sort_clause} and {@code select_limit}; a set operation is a {@link SetOperationStatement} and a query with common
 * table expressions a {@link WithStatement}. It holds the clauses in the order PostgreSQL evaluates their meaning:
 * {@code FROM}, {@code WHERE}, {@code GROUP BY}, {@code HAVING}, the select list, {@code DISTINCT}, {@code ORDER BY},
 * {@code DISTINCT ON}, {@code OFFSET}, {@code LIMIT}. {@code FETCH FIRST n ROWS ONLY} is the {@code LIMIT}. Not in the subset,
 * and refused with SQLSTATE 0A000: {@code WITH RECURSIVE}, {@code TABLE}, {@code SELECT INTO}, {@code WINDOW},
 * {@code GROUPING SETS}, {@code ROLLUP} and {@code CUBE}, and {@code FETCH FIRST ... WITH TIES}. A query with a locking
 * clause is a {@link LockingSelectStatement}.
 *
 * @param distinct   true for {@code SELECT DISTINCT}; {@code SELECT ALL}, {@code SELECT DISTINCT ON} and nothing are false
 * @param distinctOn the keys of {@code DISTINCT ON (...)}, empty when there is none
 * @param items      the select list; empty only in the query of an {@code EXISTS}, where nobody reads a value
 * @param from       the {@code FROM} items separated by commas, empty when there is no {@code FROM} clause
 * @param where      the {@code WHERE} condition, or {@code null}
 * @param groupBy    the {@code GROUP BY} expressions, empty when there is no {@code GROUP BY} clause
 * @param having     the {@code HAVING} condition, or {@code null}
 * @param orderBy    the {@code ORDER BY} keys, empty when there is none
 * @param limit      the {@code LIMIT} count, or {@code null} for no {@code LIMIT} clause and for {@code LIMIT ALL}
 * @param offset     the {@code OFFSET} count, or {@code null}
 * @param windows    the windows of the {@code WINDOW} clause, used or not, so that one no call uses is checked too
 */
public record SelectStatement(SourcePosition position, boolean distinct, List<Expression> distinctOn, List<SelectItem> items,
                              List<TableReference> from, Expression where, List<Expression> groupBy, Expression having,
                              List<SortItem> orderBy, Expression limit, Expression offset, List<Expression.Window> windows) implements Statement {
  public SelectStatement(final SourcePosition position, final boolean distinct, final List<Expression> distinctOn,
      final List<SelectItem> items, final List<TableReference> from, final Expression where, final List<Expression> groupBy,
      final Expression having, final List<SortItem> orderBy, final Expression limit, final Expression offset) {
    this(position, distinct, distinctOn, items, from, where, groupBy, having, orderBy, limit, offset, List.of());
  }

  /** The same query with these windows in its {@code WINDOW} clause. */
  public SelectStatement withWindows(final List<Expression.Window> others) {
    return new SelectStatement(position, distinct, distinctOn, items, from, where, groupBy, having, orderBy, limit, offset, others);
  }

  /** The same query with this condition, or {@code null} for none. */
  public SelectStatement withWhere(final Expression other) {
    return new SelectStatement(position, distinct, distinctOn, items, from, other, groupBy, having, orderBy, limit, offset, windows);
  }

  /** The same query with this order and this {@code LIMIT}. */
  public SelectStatement withFirst(final List<SortItem> order, final Expression most) {
    return new SelectStatement(position, distinct, distinctOn, items, from, where, groupBy, having, order, most, offset, windows);
  }

  public SelectStatement {
    Objects.requireNonNull(position, "position");
    distinctOn = List.copyOf(distinctOn);
    items = List.copyOf(items);
    from = List.copyOf(from);
    groupBy = List.copyOf(groupBy);
    orderBy = List.copyOf(orderBy);
    windows = List.copyOf(windows);
  }
}
