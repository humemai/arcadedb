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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.ParallelScanProducerPool;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.RowSteps;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.postgresql.plan.TableScans;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The workers of a parallel scan look up their rows in the hash tables of the joins above it, and group what comes out (fork issue #790).
 * Table {@code fact} has 60,000 rows, enough for an outer join to build the other side, {@code dim} one row for each key, and {@code many} 20 rows for each of its keys. Some keys are
 * {@code NULL} or have no partner on both sides.
 */
class JoinsOnTheWorkersTest extends TestHelper {
  @BeforeEach
  void createTables() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    for (final String statement : new String[] { "CREATE TABLE fact (id integer, k integer, m integer, price numeric, name text)",
        "CREATE TABLE dim (id integer, region integer, name text)", "CREATE TABLE many (id integer, k integer, n integer)",
        "INSERT INTO fact SELECT g, CASE WHEN g % 97 = 0 THEN NULL ELSE g % 600 END, g % 90, (g % 1000) / 100.0, 'fact ' || g % 13 "
            + "FROM generate_series(0, 59999) g",
        "INSERT INTO dim SELECT CASE WHEN g % 100 = 99 THEN NULL ELSE g END, g % 5, 'dim ' || g FROM generate_series(50, 699) g",
        "INSERT INTO many SELECT g, g % 100, g % 7 FROM generate_series(0, 1999) g" })
      database.transaction(() -> database.command("postgresql", statement).close());
  }

  /** Each query, and whether the workers group its rows too. */
  @Test
  void sameRowsInTheSameOrderAsOnOneThread() {
    for (final Object[] test : new Object[][] {//
        { "SELECT f.id, d.name FROM fact f JOIN dim d ON f.k = d.id", false },
        { "SELECT f.id, d.name FROM fact f LEFT JOIN dim d ON f.k = d.id", false },
        { "SELECT f.id, d.name FROM dim d LEFT JOIN fact f ON f.k = d.id", false },
        { "SELECT f.id, d.name FROM dim d RIGHT JOIN fact f ON f.k = d.id AND f.id % 3 = d.region", false },
        { "SELECT id, f.k, d.name FROM fact f FULL JOIN dim d USING (id)", false },
        { "SELECT f.id, d.id, m.id FROM fact f JOIN dim d ON f.k = d.id JOIN many m ON m.k = f.m AND m.n > f.id % 9", false },
        { "SELECT f.id, m.id FROM fact f LEFT JOIN many m ON m.k = f.k AND m.n = 3 JOIN dim d ON d.id = f.k", false },
        { "SELECT f.id FROM fact f LEFT JOIN dim d ON f.k = d.id WHERE coalesce(d.region, -1) < 1", false },
        { "SELECT f.id FROM fact f JOIN dim d ON f.k = d.id WHERE random() >= 0 AND f.price > d.region", false },
        { "SELECT f.id FROM fact f JOIN dim d ON f.k = d.id WHERE EXISTS (SELECT 1 FROM many m WHERE m.k = d.id)", false },
        { "SELECT f.id, d.name FROM fact f JOIN dim d ON f.k = d.id LIMIT 7 OFFSET 29000", false },
        { "SELECT count(*), sum(f.price), min(d.name) FROM fact f JOIN dim d ON f.k = d.id", true },
        { "SELECT d.region, count(*), sum(f.price) FROM fact f JOIN dim d ON f.k = d.id WHERE f.price > 1 GROUP BY d.region", true },
        { "SELECT d.region, m.n, count(*) FROM fact f JOIN dim d ON f.k = d.id JOIN many m ON m.k = f.m GROUP BY 1, 2", true },
        { "SELECT f.name, count(d.id), count(*) FROM fact f LEFT JOIN dim d ON f.k = d.id GROUP BY f.name", true },
        // the rows of dim without a partner come after those of all workers
        { "SELECT d.id / 20, count(f.id), count(*) FROM dim d LEFT JOIN fact f ON f.k = d.id GROUP BY 1", true },
        { "SELECT d.region, count(m.id), count(f.id), count(*) FROM dim d LEFT JOIN fact f ON f.k = d.id LEFT JOIN many m ON m.k = f.m "
            + "GROUP BY d.region", true },
        // 5,700 rows of each row of fact are too many for a worker to keep, but not to group
        { "SELECT f.id, m.id, n.id FROM fact f JOIN many m ON m.k = f.m JOIN many n ON n.n = m.n WHERE f.id % 5000 = 0", false },
        { "SELECT n.n, count(*) FROM fact f JOIN many m ON m.k = f.m JOIN many n ON n.n = m.n WHERE f.id % 5000 = 0 GROUP BY n.n", true },
        // more than one group for each two rows: a few workers give up, and the rows are read again
        { "SELECT d.id, f.id, count(*) FROM fact f RIGHT JOIN dim d ON f.k = d.id GROUP BY 1, 2", ParallelScanProducerPool.getInstance().getScanWidth() >= 4 },
        // derived tables: one that only computes its rows, and others that need all of them
        { "SELECT r, sum(v), count(*) FROM (SELECT d.region AS r, f.price * 2 AS v FROM fact f JOIN dim d ON f.k = d.id) t GROUP BY r", true },
        { "SELECT v + 1 FROM (SELECT f.price * 2 AS v, f.id FROM fact f JOIN dim d ON f.k = d.id WHERE f.price > d.region) t WHERE v < 9", false },
        { "SELECT r, count(*) FROM (SELECT d.region AS r, random() AS v FROM fact f JOIN dim d ON f.k = d.id) t WHERE v >= 0 GROUP BY r", false },
        { "SELECT a.v, b.v FROM (SELECT price AS v, id FROM fact WHERE id < 50) a, (SELECT id AS v FROM dim WHERE region = 1) b", false },
        { "SELECT r, count(*) FROM (SELECT DISTINCT d.region AS r, f.name FROM fact f JOIN dim d ON f.k = d.id) t GROUP BY r", false } }) {
      final String query = (String) test[0];
      final long scans = engine().parallelScans();
      final long grouped = engine().groupedScans();
      final List<List<Object>> rows = rows(query);
      assertThat(engine().parallelScans()).as("parallel scans of %s", query).isGreaterThan(scans);
      assertThat(engine().groupedScans() - grouped).as("grouped scans of %s", query).isEqualTo((boolean) test[1] ? 1 : 0);
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
      try {
        assertThat(rows(query)).as(query).isNotEmpty().isEqualTo(rows);
      } finally {
        database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
      }
    }
  }

  @Test
  void anErrorOfAPairOfRowsIsRaisedWhenTheStatementGetsThere() {
    final String join = " FROM fact f JOIN dim d ON f.k = d.id AND 100 / (f.id - 15100 - d.id + f.k) > -1000";
    for (final String select : new String[] { "SELECT f.id", "SELECT count(*)", "SELECT d.region, sum(f.price)" })
      assertThat(catchThrowableOfType(PostgreSQLEvaluationException.class,
          () -> rows(select + join + (select.contains("region") ? " GROUP BY 1" : ""))).getSqlState()).as(select).isEqualTo("22012");
    assertThat(rows("SELECT f.id" + join + " LIMIT 5")).hasSize(5);
    assertThat(catchThrowableOfType(PostgreSQLEvaluationException.class,
        () -> rows("SELECT sum(v) FROM (SELECT 1 / (f.id - 15100) AS v FROM fact f JOIN dim d ON f.k = d.id) t")).getSqlState()).isEqualTo("22012");
  }

  /** One row of a join above another one can have millions of partners: they are made as they are asked for. */
  @Test
  void theStepsMakeOnlyTheRowsThatAreAskedFor() {
    final AtomicLong made = new AtomicLong();
    final class Thousand extends RowSteps {
      private Thousand(final RowSteps next) {
        super(next);
      }

      @Override
      protected void make(final Object[] row, final Consumer<Object[]> out) {
        for (int i = 0; i < 1000; i++) {
          made.incrementAndGet();
          out.accept(new Object[] { row[0], i });
        }
      }

      @Override
      public boolean isPure() {
        return true;
      }

      @Override
      public RowSteps again() {
        return this;
      }
    }
    final RowSteps steps = new Thousand(new Thousand(new Thousand(RowSteps.NONE)));
    final Iterator<Object[]> rows = RowSteps.over(List.of(new Object[] { "a" }, new Object[] { "b" }).iterator(), steps);
    for (int i = 0; i < 1001; i++)
      assertThat(rows.next()).containsExactly("a", i % 1000);
    assertThat(made).hasValue(4000);
  }

  @Test
  void aDerivedTableWhoseConditionIsNeverTrueReadsNothing() {
    final long scans = engine().parallelScans();
    assertThat(rows("SELECT * FROM (SELECT id, price FROM fact WHERE false) t")).isEmpty();
    assertThat(rows("SELECT d.id, t.id FROM (SELECT id, k FROM fact WHERE false) t FULL JOIN dim d ON d.id = t.k")).hasSize(650);
    assertThat(rows("SELECT r, count(*) FROM (SELECT price AS r FROM fact WHERE false) t GROUP BY r")).isEmpty();
    assertThat(engine().parallelScans()).isEqualTo(scans);
  }

  /** Each round of a recursive query reads the derived tables of its term. */
  @Test
  void aDerivedTableInARecursiveTermIsReadOnce() {
    final long scans = engine().parallelScans();
    assertThat(rows("WITH RECURSIVE r AS (SELECT 0 AS id UNION ALL SELECT t.id + 1 FROM r JOIN (SELECT id, k FROM fact) t ON t.id = r.id "
        + "WHERE t.id < 5) SELECT id FROM r")).hasSize(6);
    assertThat(engine().parallelScans() - scans).isEqualTo(1);
  }

  /** A row that the joins drop was read: the cost of a correlated subquery is known by the rows. */
  @Test
  void theRowsThatTheStepsDropAreCounted() {
    // no price is over 10, and no id under 50
    final String sql = "SELECT f.price FROM fact f JOIN dim d ON f.k = d.id AND f.price > d.id";
    try (final TemporaryFiles files = new TemporaryFiles(database); final TableScans scans = new TableScans(new AtomicLong())) {
      final SelectPlanner planner = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files));
      final SelectPlan plan = (SelectPlan) planner.scanningInParallel(scans).planQuery(StatementParser.parse(sql));
      assertThat(plan.source().open().hasNext()).isFalse();
      assertThat(planner.rowsRead().rows()).isGreaterThan(50_000);
    }
  }

  /** The step after the join runs where the look-up runs. */
  @Test
  void theWorkersTakeTheStepsWhenAllAreThePureOnes() {
    final String join = "SELECT 1 FROM fact f JOIN dim d ON f.k = d.id JOIN many m ON m.k = f.m";
    assertThat(threadsOf(join, true)).as("workers").contains(true);
    assertThat(threadsOf(join, false)).as("a step that is not pure").containsOnly(false);
    assertThat(threadsOf(join + " AND random() >= 0", true)).as("a condition that is not pure").containsOnly(false);
  }

  /** Whether a step above the joins of a query ran on a worker, on the thread of the statement, or on both. */
  private Set<Boolean> threadsOf(final String sql, final boolean pure) {
    final Set<Boolean> onWorkers = ConcurrentHashMap.newKeySet();
    final class Look extends RowSteps {
      private Look() {
        super(RowSteps.NONE);
      }

      @Override
      protected void make(final Object[] row, final Consumer<Object[]> out) {
        onWorkers.add(Thread.currentThread() instanceof ParallelScanProducerPool.ProducerThread);
        out.accept(row);
      }

      @Override
      public boolean isPure() {
        return pure;
      }

      @Override
      public RowSteps again() {
        return this;
      }
    }
    try (final TemporaryFiles files = new TemporaryFiles(database); final TableScans scans = new TableScans(new AtomicLong())) {
      final SelectPlanner planner = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files));
      final SelectPlan plan = (SelectPlan) planner.scanningInParallel(scans).planQuery(StatementParser.parse(sql));
      final Iterator<Object[]> rows = plan.source().open(List.of(), new Look());
      long count = 0;
      for (; rows.hasNext(); rows.next())
        ++count;
      assertThat(count).isGreaterThan(100_000);
    }
    return onWorkers;
  }

  private PostgreSQLQueryEngine engine() {
    return (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
  }

  private List<List<Object>> rows(final String query) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", query)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<Object> values = new ArrayList<>();
        row.getPropertyNames().forEach(name -> values.add(row.getProperty(name)));
        rows.add(values);
      }
    }
    return rows;
  }
}
