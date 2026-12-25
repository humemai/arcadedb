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
 * {@code GROUP BY} over its memory cap (fork issue #699): with a tiny cap it writes temporary files and answers the rows that it
 * answers with a large one, and no file is left after an answer, an error, or a {@code LIMIT}.
 */
class GroupBySpillTest extends TestHelper {
  private static final long TINY  = 6_000;
  /** Holds the rows of one group of an ordered aggregate, and not those of all groups. */
  private static final long SMALL = 20_000;
  private static final long LARGE = 1L << 30;

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, k int, n numeric, f float8, r real, s text, j jsonb)")
        .close();
    database.transaction(() -> {
      for (int i = 0; i < 700; i++) {
        final Integer key = i % 29 == 0 ? null : i % 89;
        // the scale of a numeric and the sign of a zero differ between the rows of one group: the answer shows the first row's
        final String scale = i % 3 == 0 ? ".0" : ".00";
        final String zero = i % 2 == 0 ? "'-0'" : "0";
        database.command("postgresql", "INSERT INTO t VALUES (" + i + ", " + key + ", " + (key == null ? "NULL" : key + scale)
            + ", " + (key == null ? "NULL" : key == 0 ? zero : key) + ", " + (key == null ? "NULL" : key == 0 ? zero : key)
            + ", " + (i % 31 == 0 ? "NULL" : "'s" + i % 7 + "'") + ", " + (key == null ? "NULL" : "'{\"a\": " + key + scale + "}'")
            + ")").close();
      }
    });
  }

  private static final class Run {
    List<String> rows;
    long         written;
    int          openAfter;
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
    }
    return run;
  }

  private void same(final String sql, final long cap) {
    final Run large = run(sql, LARGE);
    final Run small = run(sql, cap);
    assertThat(large.written).as(sql).isZero();
    assertThat(small.written).as("wrote files: %s", sql).isPositive();
    assertThat(large.rows).as(sql).isNotEmpty();
    assertThat(small.rows).as(sql).isEqualTo(large.rows);
    assertThat(small.openAfter).as("files open after %s", sql).isZero();
    assertNoFiles();
  }

  private void refused(final String sql, final long cap, final String sqlState) {
    assertThatThrownBy(() -> run(sql, cap)).as(sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo(sqlState));
    assertNoFiles();
  }

  private void assertNoFiles() {
    assertThat(new File(database.getDatabasePath()).list((directory, name) -> name.endsWith(TemporaryFiles.EXTENSION))).isEmpty();
  }

  @Test
  void keysOfEveryKindMakeTheSameGroups() {
    for (final String key : new String[] { "k", "n", "f", "r", "j", "k, s", "n, s, f", "id", "id % 100" })
      same("SELECT " + key + ", count(*), count(s), sum(id), avg(n), min(s), max(id) FROM t GROUP BY " + key, TINY);
  }

  /** The answer goes to a file too; one partition of a window stays in memory, so files must not turn a refusal into a full heap. */
  @Test
  void theAnswerOfAGroupByThatWroteFiles() {
    final String wide = "SELECT x, repeat('x', 100000) || x AS w FROM generate_series(1, 2000) x GROUP BY x";
    final Run all = run(wide.replace("AS w", "AS w, length(repeat('x', 100000) || x) AS n"), SMALL);
    assertThat(all.rows).hasSize(2000);
    assertThat(all.openAfter).isZero();
    // the rows that a window keeps count, whatever the limit
    final String window = "SELECT x, max(repeat('x', 100000) || x), ntile(2) OVER () FROM generate_series(1, 2000) x GROUP BY x LIMIT 1";
    assertThatThrownBy(() -> run(window, SMALL)).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("one partition of a window function");
    refused(window, SMALL, "53200");
    same("SELECT k, count(*), count(*) OVER (), sum(count(*)) OVER (ORDER BY k) FROM t GROUP BY k", TINY);
    // what is not kept does not count
    final Run few = run(wide + " ORDER BY x LIMIT 3", SMALL);
    assertThat(few.rows).hasSize(3);
    assertThat(few.written).isPositive();
    assertThat(run("SELECT x FROM generate_series(1, 2000) x GROUP BY x HAVING length(repeat('x', 100000) || x) = 100001", SMALL).rows)
        .hasSize(9);
  }

  @Test
  void aggregatesThatDependOnTheOrderOfTheInputKeepIt() {
    same("SELECT k, string_agg(s, ','), array_agg(id), jsonb_agg(s), json_agg(id) FROM t GROUP BY k", TINY);
    same("SELECT n, array_agg(n), array_agg(f) FROM t GROUP BY n", TINY);
  }

  @Test
  void distinctFilterAndHaving() {
    same("SELECT k, count(DISTINCT s), string_agg(DISTINCT s, ','), sum(DISTINCT id % 5), "
        + "count(*) FILTER (WHERE id % 2 = 0), sum(id) FILTER (WHERE s = 's1') FROM t GROUP BY k", TINY);
    same("SELECT k, count(*) FROM t GROUP BY k HAVING sum(id) > 2000", TINY);
    same("SELECT id, s FROM t GROUP BY id", TINY);
  }

  @Test
  void orderedAggregatesOfManyGroups() {
    same("SELECT k, array_agg(id ORDER BY s DESC, id), string_agg(s, ',' ORDER BY id DESC), array_agg(DISTINCT s), count(*) "
        + "FROM t GROUP BY k", SMALL);
    same("SELECT n, array_agg(n ORDER BY s), percentile_cont(0.5) WITHIN GROUP (ORDER BY id), mode() WITHIN GROUP (ORDER BY s) "
        + "FROM t GROUP BY n HAVING count(*) > 1", SMALL);
  }

  /** The groups fit and the rows that their ordered aggregates keep do not: tied rows still come in the order of the input. */
  @Test
  void orderedAggregatesOfFewGroups() {
    same("SELECT id % 24, array_agg(id ORDER BY s), jsonb_agg(n ORDER BY s), count(*), sum(id), "
        + "array_agg(id ORDER BY id) FILTER (WHERE id % 24 = 1) FROM t GROUP BY id % 24", SMALL);
  }

  @Test
  void groupingSets() {
    for (final String sets : new String[] { "ROLLUP (k, s)", "CUBE (n, s)", "GROUPING SETS ((k), (s), (f, s), ())" }) {
      final String columns = sets.startsWith("CUBE") ? "n, s, GROUPING(n, s)" : "s, GROUPING(s)";
      same("SELECT " + columns + ", count(*), sum(id), min(id) FROM t GROUP BY " + sets, TINY);
    }
    same("SELECT k, n, array_agg(id ORDER BY s) FROM t GROUP BY GROUPING SETS ((k), (n))", SMALL);
  }

  @Test
  void theStepsAfterTheGroupingReadTheGroupsFromTheFiles() {
    same("SELECT k, count(*) AS c FROM t GROUP BY k ORDER BY c DESC, k LIMIT 7", TINY);
    same("SELECT DISTINCT count(*) FROM t GROUP BY k", TINY);
    same("SELECT k, sum(count(*)) OVER () FROM t GROUP BY k", TINY);
    same("SELECT a.k, count(*) FROM t a JOIN t b ON a.id = b.id GROUP BY a.k", TINY);
    same("SELECT o.id, (SELECT count(*) FROM (SELECT k FROM t WHERE id >= o.id GROUP BY k) x) FROM t o WHERE o.id < 5", SMALL);

    final Run limited = run("SELECT k, count(*) FROM t GROUP BY k LIMIT 3", TINY);
    assertThat(limited.rows).hasSize(3);
    assertThat(limited.written).isPositive();
    assertThat(limited.openAfter).isZero();
    assertNoFiles();
  }

  @Test
  void anErrorInTheMiddleLeavesNoFile() {
    refused("SELECT k, sum(1 / (id - 600)) FROM t GROUP BY k", TINY, "22012");
    refused("SELECT k, array_agg(id ORDER BY 1 / (id - 600)) FROM t GROUP BY k", SMALL, "22012");
  }

  @Test
  void oneGroupThatIsOverTheCapIsRefused() {
    refused("SELECT array_agg(id ORDER BY s) FROM t", TINY, "53200");
    refused("SELECT k * 0, array_agg(id ORDER BY s) FROM t GROUP BY k * 0", TINY, "53200");
    // one large group among many small ones
    refused("SELECT CASE WHEN id < 400 THEN 0 ELSE id END, array_agg(id ORDER BY s) FROM t GROUP BY 1", TINY, "53200");
  }

  /** A row that is read back from a file must give the key and the arguments that it gave. */
  @Test
  void aKeyOrAnAggregateThatMayChangeWritesNoFile() {
    database.command("postgresql", "CREATE SEQUENCE q").close();
    database.command("postgresql", "SELECT nextval('q')").close();
    for (final String sql : new String[] { "SELECT id + 0 * random(), count(*) FROM t GROUP BY 1",
        "SELECT (SELECT t.id), count(*) FROM t GROUP BY 1", "SELECT id, sum(currval('q')) FROM t GROUP BY id" }) {
      assertThat(run(sql, LARGE).rows).hasSize(700);
      refused(sql, TINY, "53200");
    }
    // a volatile argument is computed once for each row, as in memory
    assertThat(run("SELECT id, sum(random()) FROM t GROUP BY id", TINY).written).isPositive();
  }

  @Test
  void theLimitOfTheFilesAndEncryption() {
    final String sql = "SELECT id, repeat('x', 3000), count(*) FROM t GROUP BY id, repeat('x', 3000)";
    try {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      refused(sql, TINY, "53200");
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
      database.transaction(() -> database.command("postgresql", "UPDATE t SET s = repeat('y', 2000)").close());
      refused("SELECT id, s, count(*) FROM t GROUP BY id, s", SMALL, "53400");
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
      // a source that reads no record: the records of this database were not written with this encryption
      final String series = "SELECT x, count(*) FROM generate_series(1, 700) x GROUP BY x";
      assertThat(run(series, LARGE).rows).hasSize(700);
      refused(series, TINY, "53200");
    } finally {
      internal.setDataEncryption(null);
    }
  }
}
