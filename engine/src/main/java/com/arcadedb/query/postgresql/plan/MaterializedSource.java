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

import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.eval.Subquery;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.postgresql.plan.join.RowStore;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * The rows of a derived table or of a common table expression: the answer of a query, computed the first time a reader opens it
 * and kept for every later read, so that a name that the statement reads twice, or the inner side of a join that is read for each
 * outer row, runs its query once. The kept rows are charged to a {@link BuildMemory} of their own. Over the cap the rows of a
 * query that gives them one at a time go to a temporary file (fork issue #699, {@link RowStore}); else the statement stops with
 * SQLSTATE {@code 53200}, and a hint, before it answers from part of its rows.
 *
 * <p>One {@link Materialization} serves every reference to a name; each reference is a {@link MaterializedSource} with its own
 * relation name and column names.
 */
final class MaterializedSource implements RelationSource {

  /** The query and its kept rows, shared by the references of one common table expression. */
  static final class Materialization {
    private final QueryPlan plan;
    private final long      capBytes;
    private final String    holder;
    private final TemporaryFiles files;
    private List<Object[]>  rows;
    private RowStore        store;
    /** Whether a reference read the rows without keeping them. */
    private boolean         passedOn;
    private final List<Runnable> resets = new ArrayList<>();

    /** @param files where the rows that a reference reads may be written, {@code null} for nowhere */
    Materialization(final QueryPlan plan, final long capBytes, final String holder, final TemporaryFiles files) {
      this.files = files;
      this.plan = plan;
      this.capBytes = capBytes;
      this.holder = holder;
    }

    QueryPlan plan() {
      return plan;
    }

    /** Replaces the rows: the rows of the last round, which the recursive term of a recursive query reads through its name. */
    synchronized void set(final List<Object[]> kept) {
      this.rows = kept;
    }

    /** Runs {@code reset} when the rows are dropped by {@link #reset()}: a cache that was built from them goes with them. */
    synchronized void onReset(final Runnable reset) {
      resets.add(reset);
    }

    /** Drops the rows, which the next read runs the query for again, and what was built from them. */
    synchronized void reset() {
      release();
      for (final Runnable reset : resets)
        reset.run();
    }

    /** Drops the rows and the file they are in. */
    synchronized void release() {
      rows = null;
      if (store != null) {
        store.close();
        store = null;
      }
    }

    /** The rows of a subquery, and of a query that needs all of them first: a list in memory. */
    synchronized List<Object[]> rows() {
      if (rows == null)
        rows = plan.rows(new BuildMemory(capBytes, holder, "these rows are kept in memory: the rows of a derived table or a WITH "
            + "query go to temporary files only when its query is not recursive, arcadedb.postgresql.temporaryFileLimit is not 0, "
            + "and the data is not encrypted, and those of a subquery do not; narrow the query with a WHERE condition or a LIMIT, or "
            + "raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)"));
      return rows;
    }

    /** Whether {@link #passOn} can answer. Only the first read can: a query that is read again keeps its rows. */
    synchronized boolean mayPassOn() {
      return rows == null && store == null && !passedOn && plan instanceof SelectPlan select && select.isProjection();
    }

    /** The rows after {@code steps}, not kept, when {@link #mayPassOn}: the query only computes its rows from those of its source. */
    synchronized Iterator<Object[]> passOn(final RowSteps steps) {
      passedOn = true;
      return ((SelectPlan) plan).open(steps);
    }

    /** The rows from the first one, for a reference in {@code FROM}; the query runs on the first call. */
    synchronized Iterator<Object[]> read() {
      if (rows != null || !plan.streams())
        return StatementGuard.over(rows().iterator());
      if (store == null) {
        final RowStore made = new RowStore(files, new BuildMemory(capBytes, holder, "the rows go to temporary files only when "
            + "arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, and the file can keep the values of "
            + "the rows; narrow the query with a WHERE condition or a LIMIT, or raise the cap with the JVM property "
            + BuildMemory.CAP_PROPERTY + " (MiB)"), RowSize.of(plan.outputTypes()));
        plan.forEachRow(null, made::add);
        made.finish();
        store = made;
      }
      return StatementGuard.over(store.read());
    }
  }

  private final Materialization materialization;
  private final List<Field>     columns;
  private final String          description;
  /** Whether this is the one reference to the query, and it is read once: the recursive term of a query is read each round. */
  private final boolean         isOnly;
  /** What plans the query again with conditions in it, {@code null} for a query that takes none from the reader. */
  private final Inner           inner;

  /**
   * The query of a source that can be planned again for one reader (fork issue #990).
   *
   * @param replan     plans another form of the query, with the same columns, and with the plans of the subqueries that came with conditions
   * @param unfinished whether the plan of the source is one of {@link SelectPlanner.Reads#outline} that left out conditions further inside
   */
  record Inner(Statement query, BiFunction<Statement, Map<Statement, SelectPlanner.Planned<Subquery>>, Materialization> replan, boolean unfinished) {
  }

  MaterializedSource(final Materialization materialization, final List<Field> columns, final String description, final boolean isOnly,
      final Inner inner) {
    this.materialization = materialization;
    this.isOnly = isOnly;
    this.inner = inner;
    this.columns = List.copyOf(columns);
    this.description = description;
  }

  /** {@code null} for a source whose query stays as it is. */
  Inner inner() {
    return inner;
  }

  QueryPlan plan() {
    return materialization.plan();
  }

  /** The same rows, or fewer, from this form of the query, which no one else reads. */
  MaterializedSource of(final Statement query, final Map<Statement, SelectPlanner.Planned<Subquery>> subqueries) {
    return new MaterializedSource(inner.replan().apply(query, subqueries), columns, description, true, null);
  }

  @Override
  public RowsOfTable rowsOfTable() {
    // only a query that keeps its rows for several readers is not read through its table
    return (isOnly || inner != null) && plan() instanceof SelectPlan select ? select.rowsOfTable() : null;
  }

  @Override
  public long mostRows() {
    return materialization.plan().mostRows();
  }

  @Override
  public List<Field> columns() {
    return columns;
  }

  @Override
  public Iterator<Object[]> open() {
    return materialization.read();
  }

  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted, final RowSteps steps) {
    if (isOnly && materialization.mayPassOn())
      return materialization.passOn(steps);
    return RowSteps.over(open(), steps);
  }

  @Override
  public String describe() {
    return description;
  }

  @Override
  public List<String> describeTree() {
    final List<String> lines = new ArrayList<>();
    lines.add(description);
    for (final String line : materialization.plan().steps())
      lines.add("  " + line);
    return lines;
  }
}
