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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DataEncryption;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Window functions and {@code DISTINCT ON} over their memory cap (fork issue #699): with a tiny cap they write temporary files and
 * answer what they answer with a large one, in the same order, and no file is left after an answer or an error.
 */
class WindowSpillTest extends TestHelper {
  private static final long TINY  = 6_000;
  /** Holds a few rows of 100000 characters. */
  private static final long SMALL = 1L << 20;
  private static final long LARGE = 1L << 30;

  /** Rows of 100000 characters, over the limit of what one partition may hold in memory. */
  private static final String WIDE = "(SELECT x, repeat('x', 100000) || x AS w FROM generate_series(1, 400) x) d";

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, g int, k int, n numeric, f float8, s text, j jsonb, "
        + "l text[])").close();
    database.transaction(() -> {
      for (int i = 0; i < 700; i++) {
        final int value = i * 37 % 11;
        // partitions of one row, of a few, and of many; NULL is a partition and a peer group of its own
        final String g = i % 23 == 0 ? "NULL" : String.valueOf(i % 7 == 0 ? 1000 + i : i % 2 == 0 ? 1 : i % 12);
        database.command("postgresql", "INSERT INTO t VALUES (" + i + ", " + g + ", " + (i % 29 == 0
            ? "NULL, NULL, NULL, NULL, NULL, NULL" : value + ", " + value + (i % 3 == 0 ? ".0" : ".00") + ", "
                + (value == 0 ? i % 2 == 0 ? "'-0'" : "0" : value) + ", 's" + value % 7 + "', '{\"a\": " + value
                + (i % 2 == 0 ? ".0" : ".00") + "}', ARRAY['x" + value + "', 'y']") + ")").close();
      }
    });
  }

  private static final class Run {
    List<String> rows;
    long         written;
    int          openAfter;
    int          mostOpen;
  }

  private Run run(final String sql, final long cap) {
    final Run run = new Run();
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), cap)
          .planQuery(StatementParser.parse(sql)).execute(database)) {
        run.rows = new ArrayList<>();
        while (resultSet.hasNext()) {
          final Result result = resultSet.next();
          final StringBuilder row = new StringBuilder();
          for (final String name : result.getPropertyNames())
            row.append(Arrays.deepToString(new Object[] { result.getProperty(name) })).append('|');
          run.rows.add(row.toString());
        }
      }
      run.written = files.written();
      run.openAfter = files.openFiles();
      run.mostOpen = files.mostOpenFiles();
    }
    return run;
  }

  /** The query as a derived table answers the same rows in the same order with a tiny cap, and writes files. */
  private Run same(final String query) {
    final String sql = "SELECT * FROM (" + query + ") q";
    final Run large = run(sql, LARGE);
    final Run small = run(sql, TINY);
    assertThat(large.written).as(sql).isZero();
    assertThat(small.written).as("wrote files: %s", sql).isPositive();
    assertThat(large.rows).as(sql).isNotEmpty();
    assertThat(small.rows).as(sql).containsExactlyElementsOf(large.rows);
    // the sorts are closed: what is open is the file of the derived table, and of one inside it
    assertThat(small.openAfter).as(sql).isLessThanOrEqualTo(2);
    assertNoFiles();
    return small;
  }

  /** As {@link #same}, for rows whose order SQL does not say. */
  private void sameInAnyOrder(final String sql) {
    final Run large = run(sql, LARGE);
    final Run small = run(sql, TINY);
    assertThat(large.written).as(sql).isZero();
    assertThat(small.written).as("wrote files: %s", sql).isPositive();
    assertThat(large.rows).as(sql).isNotEmpty();
    assertThat(small.rows).as(sql).containsExactlyInAnyOrderElementsOf(large.rows);
    assertNoFiles();
  }

  private void refused(final String sql, final long cap, final String sqlState, final String message) {
    assertThatThrownBy(() -> run(sql, cap)).as(sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo(sqlState);
      assertThat(e.getMessage()).contains(message);
    });
    assertNoFiles();
  }

  private void assertNoFiles() {
    assertThat(new File(database.getDatabasePath()).list((directory, name) -> name.endsWith(TemporaryFiles.EXTENSION))).isEmpty();
  }

  /** Functions that are computed as the rows come. */
  @Test
  void runningFunctions() {
    for (final String window : new String[] { "PARTITION BY g ORDER BY k", "PARTITION BY g ORDER BY id DESC", "ORDER BY k",
        "ORDER BY k DESC NULLS LAST, s", "PARTITION BY g", "PARTITION BY s, g ORDER BY n NULLS FIRST", "" })
      same("SELECT id, row_number() OVER w, rank() OVER w, dense_rank() OVER w, lag(id) OVER w AS a, "
          + "lag(k, 3, -1) OVER w AS b, lag(k, 0) OVER w AS c, sum(n) OVER w, count(*) OVER w, "
          + "count(k) FILTER (WHERE id % 2 = 0) OVER w AS d, avg(f) OVER w, "
          + "min(s) OVER w, max(id) OVER (" + window + " ROWS UNBOUNDED PRECEDING) FROM t WINDOW w AS (" + window + ")");
    // only calls that do not wait for the peers
    same("SELECT id, row_number() OVER (ORDER BY k), sum(id) OVER (ORDER BY k ROWS UNBOUNDED PRECEDING) FROM t");
  }

  /** Functions that need the whole partition. */
  @Test
  void functionsOverWholePartitions() {
    for (final String window : new String[] { "PARTITION BY g ORDER BY k", "ORDER BY k DESC, id", "PARTITION BY s", "" })
      same("SELECT id, lead(id) OVER w AS a, lead(k, 2, 0) OVER w AS b, lag(id, k) OVER w AS c, lag(id, -1) OVER w AS d, "
          + "first_value(id) OVER w, "
          + "last_value(id) OVER w, nth_value(id, 2) OVER w, ntile(4) OVER w, percent_rank() OVER w, cume_dist() OVER w, "
          + "row_number() OVER w, sum(k) OVER w FROM t WINDOW w AS (" + window + ")");
  }

  @Test
  void frames() {
    for (final String frame : new String[] { "ROWS BETWEEN 2 PRECEDING AND 1 FOLLOWING",
        "ROWS BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING", "RANGE BETWEEN 2 PRECEDING AND 1 FOLLOWING",
        "RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW", "RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING",
        "GROUPS BETWEEN 1 PRECEDING AND 1 FOLLOWING", "ROWS UNBOUNDED PRECEDING" })
      for (final String exclusion : new String[] { "", " EXCLUDE CURRENT ROW", " EXCLUDE GROUP", " EXCLUDE TIES" })
        same("SELECT id, count(*) OVER w, sum(id) OVER w, first_value(id) OVER w, last_value(id) OVER w, rank() OVER w FROM t "
            + "WINDOW w AS (PARTITION BY g ORDER BY k " + frame + exclusion + ")");
  }

  /** A type with no order can be a key of {@code PARTITION BY}: values that are equal are one partition. */
  @Test
  void keysOfEveryType() {
    for (final String key : new String[] { "n", "f", "s", "j", "l", "j, l", "j->'a', g", "k + 1", "f, n", "id" })
      same("SELECT id, row_number() OVER w, count(*) OVER w, sum(id) OVER (w ORDER BY k), ntile(3) OVER (w ORDER BY s) FROM t "
          + "WINDOW w AS (PARTITION BY " + key + ")");
    same("SELECT id, count(*) OVER (PARTITION BY make_interval(0, k % 3)) FROM t");
  }

  /** Each window has a sort of its own, and the rows come in the order of the input after the last one. */
  @Test
  void severalWindows() {
    same("SELECT id, row_number() OVER (ORDER BY k), sum(k) OVER (PARTITION BY g), ntile(5) OVER (ORDER BY s, id), "
        + "rank() OVER (PARTITION BY g ORDER BY k), count(*) OVER () FROM t");
    same("SELECT id, row_number() OVER (PARTITION BY g ORDER BY k) - row_number() OVER (ORDER BY id DESC) AS d FROM t ORDER BY d");
    // a window over the windows of a derived table
    same("SELECT id, r, rank() OVER (ORDER BY r) FROM (SELECT id, row_number() OVER (PARTITION BY g ORDER BY k) AS r FROM t) x");
  }

  @Test
  void overOtherClauses() {
    same("SELECT id % 300 AS m, count(*) AS c, sum(count(*)) OVER (ORDER BY id % 300), rank() OVER (ORDER BY sum(k)) FROM t "
        + "GROUP BY 1 ORDER BY 1");
    same("SELECT DISTINCT k, id % 50 AS m, count(*) OVER (PARTITION BY k) FROM t ORDER BY 1, 2");
    same("SELECT id, row_number() OVER (ORDER BY k) AS r FROM t ORDER BY s, r DESC LIMIT 200 OFFSET 300");
    same("SELECT id, k, row_number() OVER (ORDER BY k) FROM t LIMIT 200 OFFSET 300");
    same("SELECT a.id, lag(b.k) OVER (ORDER BY b.k, a.id) FROM t a JOIN t b ON a.id = b.id ORDER BY 1");
    same("SELECT DISTINCT ON (r) r, id FROM (SELECT id, rank() OVER (PARTITION BY g ORDER BY id) AS r FROM t) x ORDER BY r, id DESC");
  }

  @Test
  void distinctOn() {
    same("SELECT DISTINCT ON (id) id, k, s FROM t");
    for (final String clauses : new String[] { "(k, id % 60) k, id % 60, id FROM t", "(id % 200) id FROM t",
        "(id % 200) id, k FROM t ORDER BY id % 200, k DESC, s", "(k, id % 60) id FROM t ORDER BY id % 60 DESC, k NULLS FIRST, id DESC",
        "(n, id % 60) n, id FROM t", "(f, id % 60) f, id FROM t ORDER BY f DESC" })
      for (final String limit : new String[] { "", " LIMIT 100", " LIMIT 30 OFFSET 50", " OFFSET 100" })
        sameRows("SELECT DISTINCT ON " + clauses + limit);
    // the operand of a set operation has its values converted in place
    sameRows("(SELECT DISTINCT ON (k) k FROM t ORDER BY k, id) UNION ALL SELECT n FROM t WHERE id < 20");
    assertThat(run("SELECT * FROM (SELECT DISTINCT ON (k) k, id FROM t ORDER BY k LIMIT 0) q", TINY).rows).isEmpty();
  }

  /** As {@link #same}, for an answer that can be too small to need the file of the derived table. */
  private void sameRows(final String query) {
    final String sql = "SELECT * FROM (" + query + ") q";
    final Run large = run(sql, LARGE);
    final Run small = run(sql, TINY);
    assertThat(large.written).as(sql).isZero();
    assertThat(small.written).as("wrote files: %s", sql).isPositive();
    assertThat(large.rows).as(sql).isNotEmpty();
    assertThat(small.rows).as(sql).containsExactlyElementsOf(large.rows);
    assertThat(small.openAfter).as(sql).isLessThanOrEqualTo(1);
    assertNoFiles();
  }

  /** {@code 1 mon} and {@code 30 days} are equal and tie, so one of them is shown. */
  @Test
  void distinctOnComparesAsTheSortDoes() {
    final String sql = "SELECT DISTINCT ON (i) i, n FROM (VALUES (interval '1 mon', 1), (interval '30 days', 2), "
        + "(interval '1 mon', 3), (interval '1 day', 4)) v(i, n)";
    for (final String query : new String[] { sql, "SELECT * FROM (" + sql + ") q" })
      assertThat(run("SELECT n FROM (" + query + ") a", LARGE).rows).containsExactly("[4]|", "[1]|");
    assertThat(run(sql, LARGE).rows).hasSize(2);
  }

  @Test
  void withQueriesSetOperationsAndLateral() {
    final String numbered = "SELECT id, row_number() OVER (PARTITION BY g ORDER BY k) AS r FROM t";
    sameInAnyOrder("WITH c AS (" + numbered + ") SELECT x.id, y.r FROM c x JOIN c y ON x.id = y.id");
    for (final String operation : new String[] { "UNION ALL", "UNION", "INTERSECT", "EXCEPT" })
      sameInAnyOrder("(" + numbered + ") " + operation + " (SELECT DISTINCT ON (id) id, k FROM t)");
    // the files of each run of a LATERAL query are given back
    final Run lateral = run("SELECT o.id, l.m FROM t o, LATERAL (SELECT max(r) AS m FROM (SELECT id, ntile(3) OVER (ORDER BY k) "
        + "+ sum(id) OVER (ORDER BY s) AS r FROM t LIMIT 5) x WHERE x.id < o.id) l WHERE o.id < 30", TINY);
    assertThat(lateral.written).isPositive();
    assertThat(lateral.openAfter).isZero();
    assertThat(lateral.mostOpen).isLessThan(80);
    // a reader that stops early
    final Run limited = run("SELECT * FROM (" + numbered + ") d LIMIT 3", TINY);
    assertThat(limited.rows).hasSize(3);
    assertThat(limited.openAfter).isLessThanOrEqualTo(1);
  }

  /** The rows of the statement itself are its answer, which is in memory. */
  @Test
  void theStatementItselfWritesNothing() {
    for (final String sql : new String[] { "SELECT id, ntile(3) OVER (ORDER BY k) FROM t", "SELECT DISTINCT ON (k) k, id FROM t" }) {
      final Run run = run(sql, TINY);
      assertThat(run.written).isZero();
      assertThat(run.rows).isEqualTo(run(sql, LARGE).rows);
    }
  }

  /** {@code lag} evaluates its argument only for a row that is some row's target, as it does in memory. */
  @Test
  void theArgumentOfLagIsNotReadForTheLastRows() {
    same("SELECT id, lag(1 / (id - 699), 1) OVER (ORDER BY id) FROM t");
    refused("SELECT * FROM (SELECT id, lag(1 / (id - 698), 1) OVER (ORDER BY id) FROM t) q", TINY, "22012", "division by zero");
  }

  @Test
  void aLargePartition() {
    final String numbers = "SELECT count(r), max(length(w)) FROM (SELECT w, %s AS r FROM " + WIDE
        + " WINDOW w AS (ORDER BY x)) q";
    for (final String call : new String[] { "row_number() OVER (ORDER BY x)", "lag(x, 5) OVER (ORDER BY x DESC)",
        "sum(x) OVER ()", "count(*) OVER (ORDER BY x / 300)",
        // the same rows are behind all three: they count once
        "lag(x, 150) OVER w + lag(-x, 149) OVER w + lag(x * 2, 150) OVER w" }) {
      final Run run = run(numbers.formatted(call), SMALL);
      assertThat(run.rows).as(call).isEqualTo(run(numbers.formatted(call), LARGE).rows);
      assertThat(run.written).as(call).isPositive();
    }
    for (final String call : new String[] { "ntile(2) OVER (ORDER BY x)", "lag(x, -1) OVER (ORDER BY x)",
        "sum(x) OVER (ORDER BY x ROWS 2 PRECEDING)",
        // the rows of two partitions with a key of a type without an order can come mixed, so a partition is taken whole
        "row_number() OVER (PARTITION BY '{\"a\": 1}'::jsonb ORDER BY x)" })
      refused(numbers.formatted(call), SMALL, "53200", "one partition of a window function holds more than");
    // the values that the calls gave to the rows that lag keeps count as well
    for (final String call : new String[] { "lag(x, 399) OVER w",
        "length(lag(w || 'a', 150) OVER w || lag(w || 'b', 150) OVER w || lag(w || 'c', 150) OVER w)" })
      refused(numbers.formatted(call), SMALL, "53200", "the offset of a lag function holds more than");
    assertThat(run(numbers.formatted("ntile(2) OVER (PARTITION BY x % 4 ORDER BY x)"), SMALL).rows).containsExactly("[400]|[100003]|");
  }

  @Test
  void whatCannotBeWritten() {
    final String window = "SELECT count(*) FROM (SELECT x, row_number() OVER (ORDER BY x) FROM generate_series(1, 700) x) d";
    final String on = "SELECT count(*) FROM (SELECT DISTINCT ON (x) x FROM generate_series(1, 700) x) d";
    // not one row fits
    refused("SELECT * FROM (SELECT count(*) OVER (PARTITION BY w) FROM (SELECT repeat('x', 5000) AS w) v) d", TINY, "53200",
        "a window function holds more than");
    refused("SELECT * FROM (SELECT DISTINCT ON (w) w FROM (SELECT repeat('x', 5000) AS w) v) d", TINY, "53200",
        "the sort of DISTINCT ON holds more than");
    try {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      refused(window, TINY, "53200", "a derived table");
      refused(window.replace(") d", " UNION ALL SELECT 1, 1) d"), TINY, "53200", "an operand of a UNION set operation holds more than");
      refused(on, TINY, "53200", "the sort of DISTINCT ON holds more than");
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
      refused("SELECT count(*) FROM (SELECT x, row_number() OVER (ORDER BY x) FROM generate_series(1, 60000) x) d", TINY, "53400",
          "temporary file limit exceeded");
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
    final DatabaseInternal internal = (DatabaseInternal) database;
    internal.setDataEncryption(new DataEncryption() {
      @Override
      public byte[] encrypt(final byte[] data) {
        return data;
      }

      @Override
      public byte[] decrypt(final byte[] data) {
        return data;
      }
    });
    try {
      refused(window, TINY, "53200", "a derived table");
      refused(on, TINY, "53200", "the sort of DISTINCT ON holds more than");
    } finally {
      internal.setDataEncryption(null);
    }
  }

  @Test
  void anErrorInTheMiddleLeavesNoFile() {
    for (final String call : new String[] { "count(*) OVER (ORDER BY 1 / (id - 650))", "sum(1 / (id - 650)) OVER (ORDER BY k)",
        "ntile(id - 650) OVER (PARTITION BY id ORDER BY k)", "row_number() OVER (ORDER BY k) / (id - 650)",
        "ntile(2) OVER (ORDER BY k), sum(1 / (id - 650)) OVER (ORDER BY s)" }) {
      final String sql = "SELECT * FROM (SELECT id, " + call + " FROM t) d";
      if (call.startsWith("ntile(id"))
        refused(sql, TINY, "22014", "argument of ntile must be greater than zero");
      else
        refused(sql, TINY, "22012", "division by zero");
    }
    refused("SELECT * FROM (SELECT id, rank() OVER (ORDER BY k) FROM (SELECT id, 1 / (id - 650) AS k FROM t) x) d", TINY, "22012",
        "division by zero");
    refused("SELECT * FROM (SELECT id, sum(id) OVER (ORDER BY n RANGE BETWEEN -1 PRECEDING AND CURRENT ROW) FROM t) d", TINY, "22013",
        "invalid preceding or following size in window function");
    refused("SELECT * FROM (SELECT DISTINCT ON (k, id) 1 / (id - 650) FROM t) d", TINY, "22012", "division by zero");
  }
}
