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

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An {@code EXISTS} reads only the keys of the rows that come (fork issue #768). Table {@code item} has 5,000 rows, ten for each
 * {@code k} from 0 to 499. They do not fit in {@link #SMALL}, but those of a few keys do: so a statement that writes no file has read
 * only these. The same condition inside an {@code OR} with {@code false} is an expression, which keeps all rows: the answer to compare with.
 */
class ExistsOfTheComingRowsTest extends TestHelper {
  private static final long SMALL = 40_000;
  private static final long LARGE = 1L << 30;

  @Override
  protected void beginTest() {
    for (final String statement : new String[] {
        "CREATE TABLE part (id integer, n integer, name text, day date, num numeric, z integer)",
        "CREATE TABLE item (id integer PRIMARY KEY, k integer, n integer, name text, day date, z integer)",
        "INSERT INTO item SELECT g, g % 500, g / 500, 'n' || g % 500, date '2024-01-01' + g % 500, CASE WHEN g % 500 = 499 THEN 0 ELSE 1 END "
            + "FROM generate_series(0, 4999) g",
        "INSERT INTO part SELECT g * 20, g % 12, 'n' || g * 20, date '2024-01-01' + g * 20, g * 20, 1 FROM generate_series(0, 39) g",
        "INSERT INTO part (n) VALUES (3)" })
      database.transaction(() -> database.command("postgresql", statement).close());
  }

  private record Run(List<String> rows, long written) {
  }

  private Run run(final String sql, final long cap) {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final List<String> rows = rows(planner(files, cap).planQuery(StatementParser.parse(sql)));
      return new Run(rows, files.written());
    }
  }

  private SelectPlanner planner(final TemporaryFiles files, final long cap) {
    return new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), cap);
  }

  private List<String> rows(final QueryPlan plan) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = plan.execute(database)) {
      while (resultSet.hasNext()) {
        final Result result = resultSet.next();
        rows.add(Arrays.deepToString(result.getPropertyNames().stream().map(name -> result.<Object>getProperty(name)).toArray()));
      }
    }
    return rows;
  }

  private void same(final String from, final String condition, final boolean narrows) {
    final String sql = from + " WHERE " + condition;
    final List<String> expected = run(from + " WHERE (" + condition + ") OR false", LARGE).rows;
    final Run small = run(sql, SMALL);
    assertThat(small.written == 0).as("reads only the keys that come: %s", sql).isEqualTo(narrows);
    assertThat(small.rows).as(sql).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(run(sql, LARGE).rows).as(sql).containsExactlyElementsOf(expected);
  }

  @Test
  void onlyTheKeysOfTheRowsThatComeAreRead() {
    for (final String subquery : new String[] { "SELECT 1 FROM item i WHERE i.k = p.id", "SELECT * FROM item i WHERE p.id = i.k AND i.n > 8",
        "SELECT 1 FROM item i WHERE i.k = p.id AND i.n < p.n - 9", "SELECT 1 FROM item i WHERE i.k = p.id AND (i.n > p.n OR p.id < 100)",
        "SELECT 1 FROM item i WHERE i.name = p.name", "SELECT 1 FROM item i WHERE i.day = p.day AND i.n = p.n",
        // the expression of the subquery is of any form
        "SELECT 1 FROM item i WHERE i.k + 1 = p.id", "SELECT 1 FROM item i WHERE lower(i.name) = p.name",
        // one of two keys is enough
        "SELECT 1 FROM item i WHERE i.n = p.num AND i.k = p.id",
        "SELECT 1 FROM item i JOIN item j ON i.id = j.id WHERE j.k = p.id AND i.n <> p.n" }) {
      same("SELECT id, n FROM part p", "EXISTS (" + subquery + ")", true);
      same("SELECT id, n FROM part p", "NOT EXISTS (" + subquery + ")", true);
    }
    same("SELECT id FROM part p", "n > 2 AND EXISTS (SELECT 1 FROM item i WHERE i.k = p.id) AND NOT EXISTS (SELECT 1 FROM item i WHERE "
        + "i.k = p.id AND i.n > p.n)", true);
    // only a row with no key, and a key that no row of the subquery has
    same("SELECT id, n FROM part p", "id IS NULL AND NOT EXISTS (SELECT 1 FROM item i WHERE i.k = p.id)", true);
    same("SELECT id, n FROM part p", "id = 780 AND NOT EXISTS (SELECT 1 FROM item i WHERE i.k = p.id)", true);
    // above a join, and in a subquery
    same("SELECT p.id, q.id FROM part p JOIN part q ON p.id = q.id", "EXISTS (SELECT 1 FROM item i WHERE i.k = p.id AND i.n = q.n)", true);
    same("SELECT id FROM part o", "id IN (SELECT id FROM part p WHERE EXISTS (SELECT 1 FROM item i WHERE i.k = p.id))", true);
  }

  @Test
  void theWholeSubqueryIsReadWhenItsKeysCannotBeAskedFor() {
    for (final String subquery : new String[] {
        // a type that is no key of a set, and an expression of the outer query, which could raise an error
        "SELECT 1 FROM item i WHERE i.k = p.num", "SELECT 1 FROM item i WHERE i.k = p.id + 1",
        // not a table
        "SELECT 1 FROM (SELECT k FROM item) i WHERE i.k = p.id",
        // a second run of it could give other rows
        "SELECT 1 FROM item i WHERE i.k = p.id AND random() >= 0", "SELECT 1 FROM item i WHERE i.k = p.id AND i.n >= (SELECT min(n) FROM part)" })
      same("SELECT id, n FROM part p", "EXISTS (" + subquery + ")", false);
  }

  /** Under a {@code LIMIT} the rows that come may never be asked for: also a row whose error the statement then does not raise. */
  @Test
  void aLimitReadsNoRowsAhead() {
    database.transaction(() -> database.command("postgresql", "INSERT INTO part (id, n, z) VALUES (40, 6, 0)").close());
    final String sql = "SELECT id FROM part p WHERE 10 / z > 0 AND EXISTS (SELECT 1 FROM item i WHERE i.k = p.id)";
    assertThat(run(sql + " LIMIT 1", LARGE).rows).hasSize(1);
    assertThat(run("SELECT 1 AS one WHERE EXISTS (" + sql + ")", LARGE).rows).containsExactly("[1]");
    assertThatThrownBy(() -> run(sql, LARGE)).isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("division by zero");
    final Run limited = run("SELECT id FROM part p WHERE EXISTS (SELECT 1 FROM item i WHERE i.k = p.id) LIMIT 1", SMALL);
    assertThat(limited.rows).hasSize(1);
    assertThat(limited.written).isPositive();
    // a sort needs every row anyway
    assertThat(run("SELECT id FROM part p WHERE EXISTS (SELECT 1 FROM item i WHERE i.k = p.id) ORDER BY id LIMIT 1", SMALL))
        .isEqualTo(new Run(List.of("[0]"), 0));
  }

  /** The other terms of the subquery are tested before its key is computed: {@code z} is 0 for the key 499. */
  @Test
  void aTermThatGuardsTheKeyIsTestedFirst() {
    same("SELECT id FROM part p", "EXISTS (SELECT 1 FROM item i WHERE i.z <> 0 AND i.k / i.z = p.id)", true);
    // the join drops the row of item whose key cannot be computed
    same("SELECT id FROM part p", "EXISTS (SELECT 1 FROM item i JOIN item j ON i.id = j.id AND j.n = 3 WHERE i.k / (i.n - 4) = p.id)", false);
    // an error of a row whose key no row has is raised as before
    assertThatThrownBy(() -> run("SELECT id FROM part p WHERE EXISTS (SELECT 1 FROM item i WHERE i.k / i.z = p.id)", SMALL))
        .hasMessageContaining("division by zero");
  }

  /** The rows that come do not fit in memory, or are more than the subquery has. */
  @Test
  void moreRowsThanCanBeReadAhead() {
    database.transaction(() -> database.command("postgresql",
        "INSERT INTO part SELECT g % 700, g % 12, 'n' || g % 700, NULL, 1, 1 FROM generate_series(1, 6000) g").close());
    same("SELECT id, n, name FROM part p", "EXISTS (SELECT 1 FROM item i WHERE i.k = p.id AND i.n < p.n)", false);
    same("SELECT id, n, name FROM part p", "NOT EXISTS (SELECT 1 FROM item i WHERE i.k = p.id AND i.n < p.n)", false);
  }

  /** The rows with the keys that come go to files when they do not fit, and those of a query that is run again are read again. */
  @Test
  void theRowsOfTheKeysGoToFiles() {
    final String sql = "SELECT id, n FROM part p WHERE EXISTS (SELECT 1 FROM item i WHERE i.k = p.id AND i.n < p.n)";
    final List<String> expected = run(sql, LARGE).rows;
    final Run tiny = run(sql, 9_000);
    assertThat(tiny.written).isPositive();
    assertThat(tiny.rows).containsExactlyInAnyOrderElementsOf(expected);
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final QueryPlan plan = planner(files, SMALL).planQuery(StatementParser.parse(sql));
      for (int i = 0; i < 3; i++)
        assertThat(rows(plan)).containsExactlyInAnyOrderElementsOf(expected);
      assertThat(files.openFiles()).isZero();
    }
  }

  /** A subquery that runs the step again for each row, and a recursive one, whose rounds have other keys. */
  @Test
  void aStepThatRunsMoreThanOnce() {
    final String counts = "SELECT n, (SELECT count(*) FROM part p WHERE p.n > o.n AND EXISTS (SELECT 1 FROM item i WHERE i.k = p.id AND i.n < "
        + "o.n)) FROM part o ORDER BY id";
    assertThat(run(counts, SMALL).rows).isEqualTo(run(counts.replace("AND EXISTS", "AND NOT NOT EXISTS"), LARGE).rows);
    final String rounds = "WITH RECURSIVE r (x) AS (SELECT 0 UNION ALL SELECT p.id FROM part p, r WHERE p.id = r.x + 20 AND EXISTS (SELECT 1 "
        + "FROM item i WHERE i.k = p.id)) SELECT count(*), max(x) FROM r";
    assertThat(run(rounds, SMALL).rows).containsExactly("[25, 480]");
    assertThat(run(rounds, LARGE).rows).containsExactly("[25, 480]");
  }

  @Test
  void aNameThatALaterWithQueryTakes() {
    // item is the table where the EXISTS is, and a WITH query of one row after it
    assertThat(run("WITH a AS (SELECT id FROM part p WHERE EXISTS (SELECT 1 FROM item i WHERE i.k = p.id)), item AS (SELECT 1 AS k) "
        + "SELECT count(*), (SELECT count(*) FROM item) FROM a", LARGE).rows).containsExactly("[25, 1]");
  }

  /** A statement that writes sees its rows as before. */
  @Test
  void aStatementThatWrites() {
    database.transaction(() -> database.command("postgresql",
        "DELETE FROM item d WHERE d.n = 9 AND EXISTS (SELECT 1 FROM item i WHERE i.k = d.k AND i.n = 0 AND i.k < 100)").close());
    assertThat(run("SELECT count(*) FROM item", LARGE).rows).containsExactly("[4900]");
  }
}
