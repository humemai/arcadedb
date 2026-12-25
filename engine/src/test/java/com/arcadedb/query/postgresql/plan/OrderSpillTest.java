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
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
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
 * {@code ORDER BY} and {@code DISTINCT} over their memory cap (fork issue #699): with a tiny cap they write temporary files and
 * answer what they answer with a large one, in the same order, and no file is left after an answer or an error.
 */
class OrderSpillTest extends TestHelper {
  private static final long TINY  = 6_000;
  /** Holds a few rows of 100000 characters. */
  private static final long SMALL = 1L << 20;
  private static final long LARGE = 1L << 30;

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, k int, n numeric, f float8, s text, j jsonb, l text[], "
        + "v vector(3))").close();
    database.transaction(() -> {
      for (int i = 0; i < 900; i++) {
        // many ties, in an order that is not that of the keys
        final int value = i * 37 % 11;
        final boolean none = i % 29 == 0;
        database.command("postgresql", "INSERT INTO t VALUES (" + i + ", " + (none ? "NULL, NULL, NULL, NULL, NULL, NULL, NULL"
            : value + ", " + value + (i % 3 == 0 ? ".0" : ".00") + ", " + (value == 0 ? i % 2 == 0 ? "'-0'" : "0" : value) + ", 's"
                + value % 7 + "', '{\"a\": " + value + (i % 2 == 0 ? ".0" : ".00") + "}', ARRAY['x" + value + "', 'y'], '["
                + value + ",1," + i % 5 + "]'") + ")").close();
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
    // the runs are closed: what is open is the file of the derived table, and of one inside it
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

  @Test
  void orderByGivesTheOrderOfTheMemorySort() {
    for (final String keys : new String[] { "k", "k DESC", "k NULLS FIRST", "k DESC NULLS LAST", "n", "f", "f DESC", "s, k DESC",
        "(j->>'a')::numeric DESC", "k, s, id DESC" })
      same("SELECT id, k, n, f, s, j, l, v FROM t ORDER BY " + keys);
    // keys that are not in the select list are stored behind the row
    same("SELECT id FROM t ORDER BY k, n DESC");
    same("SELECT id, v FROM t ORDER BY k * -1, upper(s)");
    same("SELECT k, count(*) FROM t CROSS JOIN generate_series(1, 2) g GROUP BY k, id ORDER BY k");
  }

  /** More runs than are merged at one time: the merge takes passes, with a bounded number of files open. */
  @Test
  void manyRunsAreMergedInPasses() {
    final Run run = same("SELECT x % 13, x FROM generate_series(1, 9000) x ORDER BY 1");
    assertThat(run.mostOpen).isBetween(2, 70);
    // wide rows: fewer runs are merged at once
    same("SELECT x % 3 AS g, repeat('x', 1000) || x AS w FROM generate_series(1, 200) x ORDER BY g");
  }

  @Test
  void limitAndOffsetOverTheCap() {
    for (final String clauses : new String[] { "LIMIT 700", "LIMIT 500 OFFSET 300", "OFFSET 600", "LIMIT 3 OFFSET 850" }) {
      same("SELECT id, k FROM t ORDER BY k " + clauses);
      same("SELECT DISTINCT k, id % 100 FROM t ORDER BY k " + clauses.replace("700", "200").replace("850", "500"));
    }
    // the wanted rows fit, so they are kept in memory and nothing is written
    final Run first = run("SELECT * FROM (SELECT id FROM t ORDER BY k LIMIT 5) q", TINY);
    assertThat(first.rows).hasSize(5);
    assertThat(first.written).isZero();
    assertThat(run("SELECT * FROM (SELECT id FROM t ORDER BY k LIMIT 0) q", TINY).rows).isEmpty();
    // nothing is read, as in PostgreSQL 18, so nothing fails
    assertThat(run("SELECT * FROM (SELECT 1 / (id - 500) FROM t ORDER BY k LIMIT 0) q", TINY).rows).isEmpty();
  }

  /** The ten wanted rows fit: a later row that is wider than the room left, and not wanted, does not make the sort write them. */
  @Test
  void aWideRowThatIsNotWantedWritesNothing() {
    final String sql = "SELECT * FROM (SELECT x, repeat('x', CASE WHEN x > 500 THEN 2500 ELSE 1 END) FROM generate_series(1, 600) x "
        + "ORDER BY x LIMIT 10) q";
    final Run run = run(sql, TINY);
    assertThat(run.rows).hasSize(10).isEqualTo(run(sql, LARGE).rows);
    assertThat(run.written).isZero();
  }

  /** Once the wanted rows are given the rest is read, so its errors show, but nothing is written for it. */
  @Test
  void distinctWithALimitThatIsReachedWritesNothing() {
    final Run run = run("SELECT * FROM (SELECT DISTINCT id FROM t LIMIT 5 OFFSET 2) q", TINY);
    assertThat(run.rows).hasSize(5);
    assertThat(run.written).isZero();
    refused("SELECT * FROM (SELECT DISTINCT 1 / (id - 800), id FROM t LIMIT 5) q", TINY, "22012", "division by zero");
    // the limit is reached in the first of the files: the others are not split again
    final String many = "SELECT * FROM (SELECT DISTINCT x FROM generate_series(1, 20000) x LIMIT ";
    final Run early = run(many + "100) q", TINY);
    final Run all = run(many + "20000) q", TINY);
    assertThat(early.rows).hasSize(100).doesNotHaveDuplicates();
    assertThat(all.rows).hasSize(20_000).doesNotHaveDuplicates();
    assertThat(early.written).isPositive().isLessThan(all.written * 2 / 3);
  }

  @Test
  void distinctWithoutOrderByShowsTheFirstOfEqualRows() {
    for (final String columns : new String[] { "n, id % 90", "f, id % 90", "j, id % 90", "l, id % 90", "v", "s, k, n, f, j, l" })
      sameInAnyOrder("SELECT * FROM (SELECT DISTINCT " + columns + " FROM t) q");
    // 1.0 and 1.00 are one value, and so are -0 and 0: the one of the first row is shown
    sameInAnyOrder("SELECT * FROM (SELECT DISTINCT n, f, id % 30 FROM t, generate_series(1, 3) g) q");
    sameInAnyOrder("SELECT * FROM (SELECT DISTINCT id FROM t LIMIT 2000) q");
  }

  @Test
  void distinctWithOrderByKeepsTiedRowsInTheOrderOfTheInput() {
    same("SELECT DISTINCT k, id % 90 FROM t ORDER BY k");
    same("SELECT DISTINCT n, f, id % 90 FROM t ORDER BY n DESC, f NULLS FIRST");
    same("SELECT DISTINCT id % 200, j, l FROM t ORDER BY 1 DESC");
    same("SELECT DISTINCT k, id % 200, v FROM t ORDER BY k NULLS FIRST LIMIT 400 OFFSET 100");
  }

  @Test
  void setOperations() {
    // the order by of the whole, read by a derived table
    for (final String operation : new String[] { "UNION", "UNION ALL", "INTERSECT", "EXCEPT ALL" }) {
      same("SELECT k, id FROM t " + operation + " SELECT k, id FROM t WHERE id % 3 = 0 ORDER BY 1, 2");
      same("SELECT k, id FROM t " + operation + " SELECT k, id FROM t WHERE id % 3 = 0 ORDER BY 1, 2 LIMIT 300 OFFSET 200");
    }
    same("SELECT k, id FROM t UNION ALL SELECT k, id FROM t ORDER BY 1 DESC NULLS LAST");
    // operands that sort, and that drop duplicates
    sameInAnyOrder("(SELECT DISTINCT k, id % 90 FROM t) UNION ALL (SELECT k, id FROM t ORDER BY k, id LIMIT 400)");
    sameInAnyOrder("(SELECT DISTINCT id FROM t) INTERSECT (SELECT id FROM t ORDER BY k)");
    sameInAnyOrder("(SELECT id FROM t ORDER BY k) EXCEPT (SELECT DISTINCT id FROM t WHERE id > 400 ORDER BY id)");
    // the operands have other types than the result
    sameInAnyOrder("(SELECT DISTINCT id FROM t) UNION (SELECT n FROM t ORDER BY n)");
  }

  /** The order by of a statement that is a set operation: the answer is in memory, the rows before an OFFSET need not be. */
  @Test
  void theOrderByOfAWholeSetOperation() {
    final String wide = "SELECT repeat('x', 100000) || x AS w FROM generate_series(1000, 1800) x";
    final Run run = run(wide + " UNION ALL SELECT 'y' ORDER BY w OFFSET 800", SMALL);
    assertThat(run.written).isPositive();
    assertThat(run.openAfter).isZero();
    assertThat(run.rows).containsExactly(run(wide + " UNION ALL SELECT 'y' ORDER BY w OFFSET 800", LARGE).rows.get(0),
        "[y]|");
    refused(wide + " UNION ALL SELECT 'y' ORDER BY w", SMALL, "53200", "the answer of a set operation holds more than");
    refused(wide + " UNION ALL SELECT 'y' ORDER BY w OFFSET 1", SMALL, "53200", "the answer of a set operation holds more than");
    assertNoFiles();
  }

  @Test
  void derivedTablesAndWithQueries() {
    same("SELECT k, id FROM (SELECT k, id FROM t ORDER BY k) d");
    same("WITH c AS (SELECT id, k FROM t ORDER BY k DESC) SELECT x.id, y.k FROM c x JOIN c y ON x.id = y.id ORDER BY x.id");
    same("WITH c AS (SELECT DISTINCT k, id % 90 AS m FROM t ORDER BY k) SELECT * FROM c UNION ALL SELECT * FROM c");
    // a sort of a sort, and the rows of a GROUP BY and of a join that wrote files
    same("SELECT * FROM (SELECT id, k FROM t ORDER BY s) d ORDER BY k");
    same("SELECT id % 300 AS m, count(*) AS c FROM t GROUP BY 1 ORDER BY c, m DESC");
    same("SELECT a.id, b.k FROM t a JOIN t b ON a.id = b.id ORDER BY b.k, a.id");
    // a sort for each outer row gives its files back
    final Run lateral = run("SELECT o.id, l.first FROM t o, LATERAL (SELECT max(id) AS first FROM (SELECT id FROM t ORDER BY k) x "
        + "WHERE x.id < o.id) l WHERE o.id < 30", TINY);
    assertThat(lateral.written).isPositive();
    assertThat(lateral.openAfter).isZero();
    assertThat(lateral.mostOpen).isLessThan(40);
    final Run limited = run("SELECT * FROM (SELECT DISTINCT id FROM t) d LIMIT 3", TINY);
    assertThat(limited.rows).hasSize(3);
    // the file of the derived table
    assertThat(limited.openAfter).isLessThanOrEqualTo(1);
  }

  @Test
  void whatCannotBeWritten() {
    final String sorted = "SELECT * FROM (SELECT x FROM generate_series(1, 700) x ORDER BY x DESC) d";
    final String distinct = "SELECT * FROM (SELECT DISTINCT x FROM generate_series(1, 700) x) d";
    final String union = "SELECT x FROM generate_series(1, 700) x UNION ALL SELECT 1 ORDER BY 1";
    // not one row fits
    refused("SELECT * FROM (SELECT repeat('x', 5000) AS w ORDER BY w) d", TINY, "53200", "the sort of ORDER BY holds more than");
    refused("SELECT * FROM (SELECT DISTINCT repeat('x', 5000)) d", TINY, "53200", "SELECT DISTINCT holds more than");
    refused("SELECT * FROM (SELECT repeat('x', 5000) AS w UNION ALL SELECT 'y' ORDER BY w) d", TINY, "53200",
        "the sort of a set operation holds more than");
    try {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      refused(sorted, TINY, "53200", "the sort of ORDER BY holds more than");
      refused(distinct, TINY, "53200", "SELECT DISTINCT holds more than");
      refused("SELECT * FROM (" + union + ") d", TINY, "53200", "the sort of a set operation holds more than");
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
      final String wide = "SELECT repeat('x', 2000) || x AS w FROM generate_series(1, 700) x";
      refused("SELECT * FROM (" + wide + " ORDER BY w) d", TINY, "53400", "temporary file limit exceeded");
      refused("SELECT * FROM (SELECT DISTINCT repeat('x', 2000) || x FROM generate_series(1, 700) x) d", TINY, "53400",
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
      refused(sorted, TINY, "53200", "the sort of ORDER BY holds more than");
      refused(distinct, TINY, "53200", "SELECT DISTINCT holds more than");
    } finally {
      internal.setDataEncryption(null);
    }
  }

  /** A query gives no value that a file cannot keep but a whole record, so the sort is given one directly. */
  @Test
  void aValueThatAFileCannotKeep() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      try (final ExternalSort sort = new ExternalSort(files, new BuildMemory(TINY, "a test sort", "none"), (a, b) -> 0,
          Long.MAX_VALUE)) {
        assertThatThrownBy(() -> {
          for (int i = 0; i < 100; i++)
            sort.add(new Object[] { new Object() });
        }).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
          assertThat(e.getSqlState()).isEqualTo("53200");
          assertThat(e.getMessage()).contains("a test sort holds more than");
        });
      }
      assertThat(files.openFiles()).isZero();
    }
    assertNoFiles();
  }

  /** Rows that tie come out in the order they went in, over runs that are merged in passes. */
  @Test
  void theSortIsStableOverManyMergePasses() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      try (final ExternalSort sort = new ExternalSort(files, new BuildMemory(1L << 16, "a test sort", "none"),
          (a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]), Long.MAX_VALUE)) {
        final List<int[]> expected = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) {
          sort.add(new Object[] { i * 37 % 5, i });
          expected.add(new int[] { i * 37 % 5, i });
        }
        expected.sort((a, b) -> Integer.compare(a[0], b[0]));
        final List<int[]> rows = new ArrayList<>();
        sort.forEach(7, row -> rows.add(new int[] { (Integer) row[0], (Integer) row[1] }));
        assertThat(rows).containsExactlyElementsOf(expected.subList(7, expected.size()));
      }
      // far more runs were written than were open at one time
      assertThat(files.mostOpenFiles()).isBetween(32, 70);
      assertThat(files.openFiles()).isZero();
    }
    assertNoFiles();
  }

  /** Wide rows at the end leave many runs and let only two be merged at one time: no row is written again for each of the runs. */
  @Test
  void wideRowsThatComeLateDoNotWriteTheOthersOverAndOver() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final List<Integer> rows = new ArrayList<>();
      final long[] before = new long[1];
      try (final ExternalSort sort = new ExternalSort(files, new BuildMemory(1L << 16, "a test sort", "none"),
          (a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]), Long.MAX_VALUE)) {
        for (int i = 0; i < 9_000; i++)
          sort.add(new Object[] { i * 37 % 5, i, "" });
        for (int i = 9_000; i < 9_003; i++)
          sort.add(new Object[] { i * 37 % 5, i, "x".repeat(25_000) });
        before[0] = files.written();
        sort.forEach(0, row -> rows.add((Integer) row[0] * 100_000 + (Integer) row[1]));
      }
      // tied rows come in the order they were added, so the numbers only go up
      assertThat(rows).hasSize(9_003).isSorted();
      assertThat(files.written() - before[0]).isLessThan(8 * before[0]);
      assertThat(files.openFiles()).isZero();
    }
    assertNoFiles();
  }

  @Test
  void anErrorInTheMiddleLeavesNoFile() {
    refused("SELECT * FROM (SELECT 1 / (id - 800) FROM t ORDER BY k) d", TINY, "22012", "division by zero");
    refused("SELECT * FROM (SELECT DISTINCT 1 / (id - 800), id FROM t) d", TINY, "22012", "division by zero");
    // raised by the reader of the sorted rows, while the runs are merged
    refused("SELECT * FROM (SELECT 1 / (x - 800) FROM (SELECT id AS x FROM t ORDER BY k) d) e", TINY, "22012", "division by zero");
    refused("SELECT id FROM t UNION SELECT 1 / (id - 800) FROM t ORDER BY 1", TINY, "22012", "division by zero");
  }
}
