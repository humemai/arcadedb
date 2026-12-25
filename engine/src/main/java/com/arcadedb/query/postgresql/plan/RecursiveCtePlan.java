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

import com.arcadedb.database.Database;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.ResultInternal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A recursive common table expression, {@code WITH RECURSIVE name AS (non_recursive_term UNION [ALL] recursive_term)} (fork issue
 * #498), run as PostgreSQL runs it: the non-recursive term gives the first rows, the recursive term reads the rows of the last round
 * through the name, and each round gives the rows of the next, until a round gives none. Without {@code ALL} a row that an earlier
 * round gave is dropped, so a cycle ends. The rows are kept in memory and charged to a {@link BuildMemory}, so a recursion that
 * never ends stops with SQLSTATE {@code 53200}. A {@code WITH} inside the recursive term that reads the name is run again in each
 * round, as PostgreSQL runs it (fork issue #613). The result has the names, the types and the order of rounds of the terms.
 */
final class RecursiveCtePlan implements QueryPlan {
  private final String                         name;
  private final boolean                        all;
  private final QueryPlan                      anchor;
  private final QueryPlan                      recursive;
  private final MaterializedSource.Materialization working;
  private final List<MaterializedSource.Materialization> dependents;
  private final long                           capBytes;
  private final List<String>                   steps;

  RecursiveCtePlan(final String name, final boolean all, final QueryPlan anchor, final QueryPlan recursive,
      final MaterializedSource.Materialization working, final List<MaterializedSource.Materialization> dependents,
      final long capBytes) {
    this.name = name;
    this.all = all;
    this.anchor = anchor;
    this.recursive = recursive;
    this.working = working;
    this.dependents = List.copyOf(dependents);
    this.capBytes = capBytes;
    final List<String> lines = new ArrayList<>();
    lines.add("RECURSIVE " + name + " UNION" + (all ? " ALL" : ""));
    lines.add("  NON-RECURSIVE TERM");
    for (final String line : anchor.steps())
      lines.add("    " + line);
    lines.add("  RECURSIVE TERM");
    for (final String line : recursive.steps())
      lines.add("    " + line);
    this.steps = List.copyOf(lines);
  }

  @Override
  public List<PostgreSQLResultSet.Column> columns() {
    return anchor.columns();
  }

  @Override
  public List<String> steps() {
    return steps;
  }

  @Override
  public List<String> warnings() {
    final List<String> warnings = new ArrayList<>(anchor.warnings());
    warnings.addAll(recursive.warnings());
    return warnings;
  }

  @Override
  public List<PgType> outputTypes() {
    return anchor.outputTypes();
  }

  @Override
  public boolean holdsRecordIds(final int index) {
    return anchor.holdsRecordIds(index);
  }

  @Override
  public void inferParameter(final int index, final PgType type, final String typeName) {
    anchor.inferParameter(index, type, typeName);
    recursive.inferParameter(index, type, typeName);
  }

  @Override
  public PostgreSQLResultSet execute(final Database database) {
    final List<Object[]> rows = rows(null);
    final List<String> keys = PostgreSQLResultSet.uniqueKeys(columns());
    final PostgreSQLResultSet result = new PostgreSQLResultSet(columns(), new PostgreSQLResultSet.Plan(steps), warnings());
    for (final Object[] values : rows) {
      final ResultInternal row = new ResultInternal(database);
      for (int i = 0; i < keys.size(); i++)
        row.setProperty(keys.get(i), values[i]);
      result.add(row);
    }
    return result;
  }

  @Override
  public List<Object[]> rows(final BuildMemory memory) {
    final BuildMemory used = memory != null ? memory
        : new BuildMemory(capBytes, "the recursive query " + name, "the rows are kept in memory and do not spill to disk; stop the"
            + " recursion with a condition in the recursive term, use UNION instead of UNION ALL where a row can come twice, or"
            + " raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)");
    final Set<List<Object>> seen = all ? null : new HashSet<>();
    final List<Object[]> result = new ArrayList<>();
    List<Object[]> round = new ArrayList<>();
    for (final Object[] row : rowsOf(anchor, used))
      if (seen == null || seen.add(SelectPlan.distinctKey(row, row.length))) {
        used.charge(row);
        result.add(row);
        round.add(row);
      }
    while (!round.isEmpty()) {
      working.set(round);
      // a common table expression inside the recursive term that reads the rows of the round is run again for this one
      for (final MaterializedSource.Materialization dependent : dependents)
        dependent.reset();
      final List<Object[]> next = new ArrayList<>();
      for (final Object[] row : rowsOf(recursive, used))
        if (seen == null || seen.add(SelectPlan.distinctKey(row, row.length))) {
          used.charge(row);
          result.add(row);
          next.add(row);
        }
      round = next;
    }
    working.set(List.of());
    return result;
  }

  /** The rows of a term, which count while it runs; after it, only those that are kept are charged, by the caller. */
  private static List<Object[]> rowsOf(final QueryPlan term, final BuildMemory used) {
    final long before = used.used();
    final List<Object[]> rows = term.rows(used);
    used.releaseTo(before);
    return rows;
  }
}
