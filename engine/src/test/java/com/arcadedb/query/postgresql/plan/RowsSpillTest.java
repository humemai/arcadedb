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
 * Derived tables, {@code WITH} queries, and set operations over their memory cap (fork issue #699): with a tiny cap they write
 * temporary files and answer the rows that they answer with a large one, and no file is left after an answer or an error.
 */
class RowsSpillTest extends TestHelper {
  private static final long TINY  = 6_000;
  /** Holds a few rows of 100000 characters. */
  private static final long SMALL = 1L << 20;
  private static final long LARGE = 1L << 30;

  @Override
  protected void beginTest() {
    for (final String table : new String[] { "a", "b" })
      database.command("postgresql",
          "CREATE TABLE " + table + " (id int PRIMARY KEY, k int, n numeric, f float8, s text, j jsonb, l text[])").close();
    database.transaction(() -> {
      for (int i = 0; i < 600; i++) {
        insert("a", i, i % 200, i % 3 == 0 ? ".0" : ".00", i % 2 == 0 ? "'-0'" : "0");
        if (i < 450)
          insert("b", i, 100 + i % 150, i % 4 == 0 ? ".000" : ".0", i % 3 == 0 ? "'-0'" : "0");
      }
    });
  }

  private void insert(final String table, final int id, final int value, final String scale, final String zero) {
    final Integer k = id % 29 == 0 ? null : value;
    database.command("postgresql", "INSERT INTO " + table + " VALUES (" + id + ", " + k + ", "
        + (k == null ? "NULL" : k + scale) + ", " + (k == null ? "NULL" : k == 0 || k == 100 ? zero : k) + ", "
        + (k == null ? "NULL" : "'s" + k % 17 + "'") + ", " + (k == null ? "NULL" : "'{\"a\": " + k + scale + "}'") + ", "
        + (k == null ? "NULL" : "ARRAY['x" + k + "', 'y']") + ")").close();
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
        run.rows.sort(null);
      }
      run.written = files.written();
      run.openAfter = files.openFiles();
      run.mostOpen = files.mostOpenFiles();
    }
    return run;
  }

  private void same(final String sql) {
    final Run large = run(sql, LARGE);
    final Run small = run(sql, TINY);
    assertThat(large.written).as(sql).isZero();
    assertThat(small.written).as("wrote files: %s", sql).isPositive();
    assertThat(large.rows).as(sql).isNotEmpty();
    assertThat(small.rows).as(sql).isEqualTo(large.rows);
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
  void setOperationsAnswerTheRowsOfTheMemoryPath() {
    for (final String operation : new String[] { "UNION", "UNION ALL", "INTERSECT", "INTERSECT ALL", "EXCEPT", "EXCEPT ALL" })
      for (final String columns : new String[] { "k", "n", "f", "j", "l", "s, n", "id", "id, s, j" }) {
        final String sql = "SELECT " + columns + " FROM a " + operation + " SELECT " + columns + " FROM b";
        // UNION ALL keeps only its answer, and a derived table of it keeps its rows
        same(operation.equals("UNION ALL") ? "SELECT * FROM (" + sql + ") d" : sql);
      }
    // the types of the columns are converted before the rows are compared
    same("SELECT k FROM a UNION SELECT n FROM b");
    same("SELECT f, id FROM a INTERSECT SELECT k, id FROM b");
    same("SELECT NULL, id FROM a EXCEPT SELECT s, id FROM b");
    // the left operand has few different rows and the right one many, and the other way round
    same("SELECT id % 3 FROM a INTERSECT ALL SELECT id FROM b");
    same("SELECT id FROM a EXCEPT ALL SELECT id % 3 FROM b");
  }

  @Test
  void nestedSetOperationsSortsAndLimits() {
    same("(SELECT id FROM a EXCEPT SELECT id FROM b) UNION (SELECT id FROM b INTERSECT SELECT id FROM a WHERE id < 100)");
    same("SELECT id FROM a INTERSECT (SELECT id FROM b UNION ALL SELECT id FROM a)");
    same("SELECT id, s FROM a UNION SELECT id, s FROM b ORDER BY 1 DESC LIMIT 5 OFFSET 2");
    same("SELECT * FROM (SELECT id FROM a UNION SELECT id + 300 FROM b OFFSET 3) d WHERE id > 10");
    same("SELECT count(*), sum(id) FROM (SELECT id FROM a UNION ALL SELECT id FROM b LIMIT 700) d");
    same("SELECT k FROM a GROUP BY k UNION SELECT DISTINCT k FROM b WHERE id < 20 UNION SELECT id FROM a");
  }

  @Test
  void derivedTablesAndWithQueries() {
    // OFFSET needs all rows first: a derived table that only computes its rows passes them on, and keeps none
    same("SELECT * FROM (SELECT id, k, n, f, s, j, l FROM a OFFSET 0) d");
    assertThat(run("SELECT count(*), max(s) FROM (SELECT id, k, n, f, s, j, l FROM a) d", TINY).written).isZero();
    same("SELECT count(*), sum(d.id), sum(e.id) FROM (SELECT id, k FROM a OFFSET 0) d JOIN b e ON d.id = e.id");
    same("SELECT count(*), sum(d.id), sum(e.id) FROM a d JOIN (SELECT id, k FROM b OFFSET 0) e ON d.id = e.id");
    // the right side of a nested loop is kept by the join, the left side is read from the file
    same("SELECT count(*) FROM (SELECT id FROM a OFFSET 0) d JOIN (SELECT id FROM b LIMIT 3) e ON d.id > e.id");
    // read twice, and by two readers at once
    same("WITH c AS (SELECT id, k, s FROM a) SELECT x.id, y.s FROM c x JOIN c y ON x.id = y.id");
    same("WITH c AS (SELECT id, k FROM a) SELECT id FROM c UNION ALL SELECT k FROM c");
    same("WITH c AS (SELECT id, k FROM a), d AS (SELECT c.id FROM c JOIN c e ON c.id = e.id) "
        + "SELECT * FROM (SELECT id FROM d) x WHERE id IN (SELECT id FROM c WHERE id < 20)");
    same("SELECT * FROM (WITH c AS (SELECT id FROM a) SELECT id FROM c UNION SELECT id FROM c) x");
    same("SELECT o.id, l.total FROM a o, LATERAL (SELECT count(*) AS total FROM (SELECT id FROM b OFFSET 0) x WHERE x.id < o.id) l "
        + "WHERE o.id < 20");
    same("WITH c AS (SELECT id FROM a) SELECT o.id, (SELECT count(*) FROM c WHERE c.id < o.id) FROM c o WHERE o.id < 20");
    same("SELECT k, count(*) FROM (SELECT k FROM a OFFSET 0) d GROUP BY k");
    same("SELECT DISTINCT s FROM (SELECT s FROM a OFFSET 0) d");
    same("SELECT id, count(*) OVER () FROM (SELECT id FROM a OFFSET 0) d ORDER BY id DESC");

    final Run limited = run("SELECT * FROM (SELECT id FROM a OFFSET 0) d LIMIT 3", TINY);
    assertThat(limited.rows).hasSize(3);
    assertThat(limited.written).isPositive();
    assertNoFiles();
  }

  @Test
  void aRecursiveTermWithADerivedTableOfTheRound() {
    same("WITH RECURSIVE r(x) AS (SELECT 1 UNION ALL SELECT d.x + 1 FROM (SELECT r.x FROM r, generate_series(1, 1) g) d "
        + "WHERE d.x < 5) SELECT * FROM (SELECT x FROM r UNION ALL SELECT id FROM a) e");
  }

  /** A set operation gives its files back with its answer, and the files of a correlated subquery do not add up. */
  @Test
  void filesAreGivenBackBeforeTheStatementEnds() {
    for (final String sql : new String[] { "SELECT id FROM a UNION SELECT id FROM b", "SELECT id FROM a INTERSECT SELECT id FROM b",
        "SELECT id FROM a EXCEPT ALL SELECT id FROM b", "SELECT id FROM a UNION SELECT id FROM b LIMIT 1" }) {
      final Run run = run(sql, TINY);
      assertThat(run.written).as(sql).isPositive();
      assertThat(run.openAfter).as(sql).isZero();
    }
    // 100 outer rows, and each writes the rows of a derived table
    final Run lateral = run("SELECT o.id, l.total FROM a o, LATERAL (SELECT count(*) AS total FROM (SELECT id FROM b OFFSET 0) x "
        + "WHERE x.id < o.id) l WHERE o.id < 100", TINY);
    assertThat(lateral.rows).hasSize(100);
    assertThat(lateral.written).isPositive();
    assertThat(lateral.openAfter).isZero();
    assertThat(lateral.mostOpen).isLessThan(5);
  }

  /** The answer goes to a file too; one partition of a window stays in memory, so files must not turn a refusal into a full heap. */
  @Test
  void anAnswerOverRowsInFiles() {
    final String wide = "SELECT repeat('x', 100000) || x AS w FROM generate_series(1, 500) x";
    assertThat(run(wide + " UNION SELECT 'y'", SMALL).rows).hasSize(501).contains("[y]|");
    assertThat(run(wide + " UNION ALL SELECT 'y'", SMALL).rows).hasSize(501).endsWith("[y]|");
    for (final String sql : new String[] { "SELECT * FROM (" + wide + ") d", "SELECT * FROM (" + wide + ") d ORDER BY w",
        "SELECT DISTINCT w FROM (" + wide + ") d", "SELECT w, count(*) OVER () FROM (" + wide + ") d" })
      assertThat(run(sql, SMALL).rows).as(sql).hasSize(500).doesNotHaveDuplicates();
    refused("SELECT w, ntile(2) OVER () FROM (" + wide + " UNION SELECT repeat('y', 100000) || x FROM generate_series(1, 500) x) d LIMIT 1",
        SMALL, "53200", "one partition of a window function holds more than");
    // the files are written while the rows of the answer are read
    final String lateral = "SELECT o.x, l.w%s FROM generate_series(1, 200) o(x), LATERAL (SELECT w FROM (SELECT repeat('x', 100000) || y "
        + "AS w, y FROM generate_series(1, 20) y) d WHERE d.y <= 3 AND o.x > 0) l%s";
    assertThat(run(lateral.formatted("", ""), SMALL).rows).hasSize(600);
    assertThat(run(lateral.formatted(", count(*) OVER ()", ""), SMALL).rows).hasSize(600);
    assertThat(run(lateral.formatted("", " ORDER BY 1 LIMIT 500"), SMALL).rows).hasSize(500);
    // what is not kept does not count
    assertThat(run("SELECT w FROM (" + wide + ") d ORDER BY w LIMIT 3", SMALL).rows).hasSize(3);
    assertThat(run("SELECT count(*) FROM (" + wide + " UNION ALL " + wide + ") d", SMALL).rows).containsExactly("[1000]|");
  }

  /** A chain of UNIONs keeps its different rows once: eight of them open as many files as one over the same rows. */
  @Test
  void aChainOfUnionsKeepsItsRowsOnce() {
    final Run one = run("SELECT id FROM a UNION SELECT id FROM b", TINY);
    assertThat(one.written).isPositive();
    final String chain = "SELECT id FROM a UNION SELECT id FROM b UNION ALL SELECT id FROM a UNION (SELECT id FROM b UNION SELECT id FROM a)"
        + " UNION SELECT id FROM b UNION SELECT id FROM a UNION SELECT id FROM b UNION SELECT id FROM a";
    same(chain);
    final Run all = run(chain, TINY);
    assertThat(all.rows).isEqualTo(one.rows);
    assertThat(all.mostOpen).isEqualTo(one.mostOpen);
    // a UNION ALL after the UNION keeps its duplicates, and the types are converted at each step
    same("SELECT id FROM b UNION SELECT id FROM b UNION ALL SELECT id FROM a");
    same("SELECT k FROM a UNION SELECT k FROM b UNION SELECT n FROM a UNION SELECT f FROM b");
    // a LIMIT inside belongs to its own UNION
    same("(SELECT id FROM a UNION SELECT id FROM a ORDER BY 1 LIMIT 7) UNION SELECT id FROM b");
  }

  /** With ORDER BY and LIMIT only the wanted rows of the answer are kept. */
  @Test
  void aSortedSetOperationKeepsTheWantedRows() {
    final String wide = "SELECT repeat('x', 100000) || x AS w FROM generate_series(1000, 1500) x";
    final Run first = run(wide + " UNION " + wide + " ORDER BY w LIMIT 2 OFFSET 1", SMALL);
    assertThat(first.rows).hasSize(2);
    assertThat(first.rows.get(0)).endsWith("x1001]|");
    assertThat(first.rows.get(1)).endsWith("x1002]|");
    assertThat(run("SELECT id FROM a UNION SELECT id FROM b ORDER BY 1 LIMIT 0", TINY).rows).isEmpty();
    refused("SELECT id FROM a UNION SELECT id FROM b ORDER BY 1 LIMIT -1", TINY, "2201W", "LIMIT must not be negative");
  }

  /** Each operand that needs all of its rows first has the cap for itself. */
  @Test
  void twoOperandsThatEachFit() {
    final String half = "SELECT DISTINCT id FROM a WHERE id < 35";
    assertThat(run(half + " UNION ALL " + half, TINY).rows).hasSize(70);
    // over the cap an operand writes files
    final String on = "SELECT DISTINCT ON (id) id FROM a UNION ALL " + half;
    assertThat(run(on, TINY).rows).isEqualTo(run(on, LARGE).rows);
  }

  /** What an aggregate collects from rows in files has the limit of an answer, and only its different values count with DISTINCT. */
  @Test
  void whatAnAggregateCollectsHasALimit() {
    final String wide = "(SELECT repeat('x', 100000) || x AS w, x FROM generate_series(1, 500) x) d";
    for (final String aggregate : new String[] { "array_agg(w)", "string_agg(w, ',')", "jsonb_agg(w)", "json_agg(w)", "count(DISTINCT w)",
        "string_agg(DISTINCT w, ',')", "jsonb_object_agg(x, w)", "json_object_agg(x, w)" })
      refused("SELECT " + aggregate + " FROM " + wide, SMALL, "53200", "an aggregate that collects values");
    // lists that fit one by one are an answer that does not
    refused("SELECT array_agg(w) FROM " + wide + " GROUP BY x", SMALL, "53200", "holds more than");
    assertThat(run("SELECT max(w), count(*) FROM " + wide, SMALL).rows).hasSize(1);
    // without files there is no new limit
    final Run plain = run("SELECT count(DISTINCT repeat('x', 100000) || x) FROM generate_series(1, 500) x", SMALL);
    assertThat(plain.rows).containsExactly("[500]|");
    assertThat(plain.written).isZero();
    assertThat(run("SELECT count(DISTINCT left(w, 50000)) FROM " + wide + ", generate_series(1, 5)", SMALL).rows).containsExactly("[1]|");
  }

  @Test
  void whatStillCannotBeWritten() {
    refused("WITH RECURSIVE c(x) AS (SELECT id FROM a UNION ALL SELECT x + 1000 FROM c WHERE x < 1000) SELECT * FROM c", TINY, "53200",
        "holds more than");
    refused("SELECT id FROM a WHERE id IN (SELECT id FROM b)", 2_000, "53200", "holds more than");
    // not one row fits
    refused("SELECT repeat('x', 5000) UNION SELECT repeat('y', 5000)", TINY, "53200", "a UNION set operation holds more than");
  }

  @Test
  void anErrorInTheMiddleLeavesNoFile() {
    refused("SELECT * FROM (SELECT 1 / (id - 500) FROM a) d", TINY, "22012", "division by zero");
    refused("SELECT id FROM a UNION SELECT 1 / (id - 400) FROM b", TINY, "22012", "division by zero");
    refused("SELECT 1 / (id - 500) FROM a EXCEPT SELECT id FROM b", TINY, "22012", "division by zero");
    refused("WITH c AS (SELECT id FROM a) SELECT 1 / (id - 500) FROM c", TINY, "22012", "division by zero");
  }

  @Test
  void theLimitOfTheFilesAndEncryption() {
    final String derived = "SELECT * FROM (SELECT x FROM generate_series(1, 700) x OFFSET 0) d";
    final String union = "SELECT x FROM generate_series(1, 700) x UNION SELECT 1";
    try {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      refused(derived, TINY, "53200", "a derived table holds more than");
      refused(union, TINY, "53200", "a UNION set operation holds more than");
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
      final String wide = "SELECT repeat('x', 2000) || x AS w FROM generate_series(1, 700) x";
      refused("SELECT * FROM (" + wide + ") d", TINY, "53400", "temporary file limit exceeded");
      refused(wide + " UNION SELECT 'y'", TINY, "53400", "temporary file limit exceeded");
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
      // sources that read no record: the records of this database were not written with this encryption
      assertThat(run(derived, LARGE).rows).hasSize(700);
      refused(derived, TINY, "53200", "a derived table holds more than");
      refused(union, TINY, "53200", "a UNION set operation holds more than");
    } finally {
      internal.setDataEncryption(null);
    }
  }
}
