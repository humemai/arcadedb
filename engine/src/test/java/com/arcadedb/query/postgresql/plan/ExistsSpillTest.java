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
import com.arcadedb.query.postgresql.VecSmallFixture;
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
 * Correlated {@code EXISTS} and {@code NOT EXISTS} over their memory cap (fork issue #716): with a tiny cap they write temporary
 * files and answer what they answer with a large one, and no file is left after an answer or an error. A term inside an {@code OR}
 * with {@code false} stays an expression, so it is the answer to compare with.
 */
class ExistsSpillTest extends TestHelper {
  private static final long TINY  = 6_000;
  private static final long LARGE = 1L << 30;

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE o (id int PRIMARY KEY, k int, b bigint, n numeric, s text, v int)").close();
    database.command("postgresql", "CREATE TABLE i (id int PRIMARY KEY, k int, b bigint, n numeric, s text, v int)").close();
    database.command("postgresql", "CREATE TABLE e (k int)").close();
    database.transaction(() -> {
      for (int x = 0; x < 600; x++)
        database.command("postgresql", "INSERT INTO o VALUES (" + x + ", " + row(x, x % 17 == 0, x % 400) + ")").close();
      // keys 0 to 299, most of them twice or more; key 7 is heavy
      for (int x = 0; x < 900; x++)
        database.command("postgresql", "INSERT INTO i VALUES (" + x + ", "
            + row(x, x % 13 == 0, x % 3 == 0 ? 7 : x * 7 % 300) + ")").close();
    });
  }

  private static String row(final int x, final boolean missing, final int key) {
    return missing ? "NULL, NULL, NULL, NULL, " + x % 5
        : key + ", " + key + ", " + key % 11 + (x % 2 == 0 ? ".0" : ".00") + ", 's" + key % 9 + "', " + x % 5;
  }

  private static final class Run {
    List<String> rows;
    long         written;
    int          openAfter;
  }

  private Run run(final String sql, final long cap) {
    final Run run = new Run();
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      run.rows = rows(planner(files, cap).planQuery(StatementParser.parse(sql)));
      run.written = files.written();
      run.openAfter = files.openFiles();
    }
    return run;
  }

  private SelectPlanner planner(final TemporaryFiles files, final long cap) {
    return new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), cap);
  }

  private List<String> rows(final QueryPlan plan) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = plan.execute(database)) {
      while (resultSet.hasNext()) {
        final Result result = resultSet.next();
        final StringBuilder row = new StringBuilder();
        for (final String name : result.getPropertyNames())
          row.append(Arrays.deepToString(new Object[] { result.getProperty(name) })).append('|');
        rows.add(row.toString());
      }
    }
    return rows;
  }

  /**
   * The query with its condition as a step, with a large and a tiny cap, against the same condition as an expression: in memory the
   * same rows in the same order, over the cap the same rows, and files that are gone.
   */
  private Run same(final String from, final String condition) {
    return same(from, condition, true);
  }

  private Run same(final String from, final String condition, final boolean writes) {
    final String step = from + " WHERE " + condition;
    final Run expected = run(from + " WHERE (" + condition + ") OR false", LARGE);
    final Run large = run(step, LARGE);
    final Run small = run(step, TINY);
    // the rows of the answer are in a file too when they do not fit: with one row as the answer, what is left is the file of the step
    final Run counted = run("SELECT count(*)" + step.substring(step.indexOf(" FROM ")), TINY);
    assertThat(large.written).as(step).isZero();
    assertThat(large.rows).as(step).containsExactlyElementsOf(expected.rows);
    assertThat(small.rows).as(step).containsExactlyInAnyOrderElementsOf(expected.rows);
    if (writes)
      assertThat(counted.written).as("wrote files: %s", step).isPositive();
    else
      assertThat(counted.written).as("wrote no file: %s", step).isZero();
    assertThat(small.openAfter).as(step).isZero();
    assertNoFiles();
    return small;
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
  void keysWithAndWithoutOtherTerms() {
    for (final String subquery : new String[] { "SELECT 1 FROM i WHERE i.k = o.k", "SELECT * FROM i WHERE o.k = i.k AND i.v > 2",
        "SELECT 1 FROM i WHERE i.k = o.k AND i.v <> o.v", "SELECT 1 FROM i WHERE i.k = o.k AND (i.v > o.v OR o.id < 10)",
        "SELECT 1 FROM i WHERE i.k = o.k AND i.b = o.b AND i.n = o.n AND i.s = o.s",
        // keys of different types on the two sides
        "SELECT 1 FROM i WHERE i.b = o.k", "SELECT 1 FROM i WHERE i.n = o.b AND i.k = o.n",
        "SELECT 1 FROM i WHERE i.k + 1 = o.k - 1 AND i.v < o.v",
        "SELECT 1 FROM i WHERE i.b / 10.0 = o.k::real / 10", "SELECT 1 FROM i WHERE i.k::real / 10 = o.b / 10.0 AND i.v <> o.v",
        "SELECT 1 FROM i, i j WHERE i.id = j.id AND j.k = o.k AND i.v <> o.v" }) {
      same("SELECT id, k FROM o", "EXISTS (" + subquery + ")");
      same("SELECT id, k FROM o", "NOT EXISTS (" + subquery + ")");
    }
  }

  @Test
  void severalTermsAndOtherConditions() {
    same("SELECT id FROM o", "v > 0 AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k) AND id % 2 = 0 "
        + "AND NOT EXISTS (SELECT 1 FROM i WHERE i.b = o.k AND i.v <> o.v)");
    same("SELECT id FROM o", "NOT NOT EXISTS (SELECT 1 FROM i WHERE i.k = o.k)");
    // a subquery inside the subquery
    same("SELECT id FROM o",
        "EXISTS (SELECT 1 FROM i WHERE i.k = o.k AND NOT EXISTS (SELECT 1 FROM i j WHERE j.id = i.id AND j.v = 3))");
    // nothing to probe: an empty subquery, and an empty outer query
    same("SELECT id FROM o", "NOT EXISTS (SELECT 1 FROM e WHERE e.k = o.k)", false);
    assertThat(run("SELECT id FROM o WHERE EXISTS (SELECT 1 FROM e WHERE e.k = o.k)", TINY).rows).isEmpty();
    assertThat(run("SELECT k FROM e WHERE NOT EXISTS (SELECT 1 FROM i WHERE i.k = e.k)", TINY).written).isZero();
  }

  /** A term over one side of a join stays where the join planner puts it, one over two sides runs above the join. */
  @Test
  void overJoins() {
    final String from = "SELECT a.id, c.id AS c FROM o a JOIN o c ON a.id = c.id";
    same(from, "EXISTS (SELECT 1 FROM i WHERE i.k = a.k)");
    same(from, "NOT EXISTS (SELECT 1 FROM i WHERE i.k = c.k AND i.v <> c.v) AND a.v > 1");
    same(from, "EXISTS (SELECT 1 FROM i WHERE i.k = a.k AND i.b = c.b)");
    same("SELECT a.id FROM o a LEFT JOIN i c ON a.id = c.id", "NOT EXISTS (SELECT 1 FROM i WHERE i.k = c.k)");
  }

  /** ORDER BY, DISTINCT, GROUP BY, and a LIMIT above see the rows in another order and answer the same. */
  @Test
  void underOtherClauses() {
    for (final String sql : new String[] { "SELECT id FROM o WHERE %s ORDER BY id", "SELECT DISTINCT v FROM o WHERE %s ORDER BY 1",
        "SELECT v, count(*), sum(id), min(id) FROM o WHERE %s GROUP BY v ORDER BY v",
        "SELECT id, row_number() OVER (ORDER BY id) FROM o WHERE %s ORDER BY id",
        "SELECT DISTINCT ON (v) v, id FROM o WHERE %s ORDER BY v, id", "SELECT id FROM o WHERE %s ORDER BY id LIMIT 7 OFFSET 3",
        "SELECT * FROM (SELECT id FROM o WHERE %s LIMIT 5000) d ORDER BY id",
        "WITH w AS (SELECT id FROM o WHERE %s) SELECT count(*), sum(id) FROM w" }) {
      final String condition = "EXISTS (SELECT 1 FROM i WHERE i.k = o.k AND i.v <> o.v)";
      final Run small = run(sql.formatted(condition), TINY);
      assertThat(small.written).as(sql).isPositive();
      assertThat(small.rows).as(sql).containsExactlyElementsOf(run(sql.formatted("(" + condition + ") OR false"), LARGE).rows);
      assertNoFiles();
    }
    // a LIMIT that stops early closes nothing late, also with a second step
    final Run stopped = run("SELECT id FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.k = o.k) "
        + "AND NOT EXISTS (SELECT 1 FROM i WHERE i.b = o.k AND i.v <> o.v) LIMIT 1", TINY);
    assertThat(stopped.written).isPositive();
    assertThat(stopped.rows).hasSize(1);
    assertThat(stopped.openAfter).isZero();
    assertNoFiles();
  }

  /** In memory a LIMIT stops the read of the outer rows: a row after it raises nothing, as before. */
  @Test
  void aLimitStopsTheOuterRows() {
    final String sql = "SELECT id FROM o WHERE 1 / (id - 500) < 1 AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k) LIMIT 3";
    assertThat(run(sql, LARGE).rows).hasSize(3);
    // no outer row asks, so the subquery does not run and raises nothing
    assertThat(run("SELECT id FROM o WHERE id < 0 AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k AND 1 / (i.v - i.v) = 1)", LARGE).rows)
        .isEmpty();
  }

  @Test
  void recursiveRounds() {
    // the subquery is over the cap, so each round runs it and writes its rows again: files are not kept between rounds
    final String sql = "WITH RECURSIVE r (x) AS (SELECT 1 UNION ALL SELECT o.id FROM o, r WHERE o.id = r.x + 1 AND o.id < 12 "
        + "AND NOT EXISTS (SELECT 1 FROM i WHERE i.id = o.id AND i.k IS NULL)) SELECT * FROM r";
    final Run large = run(sql, LARGE);
    assertThat(large.rows).hasSizeGreaterThan(5);
    final Run small = run(sql, TINY);
    assertThat(small.written).isPositive();
    assertThat(small.rows).containsExactlyElementsOf(large.rows);
    assertNoFiles();
    // a WITH query inside the recursive term that reads the round, and an EXISTS that reads it: a new answer for each round
    final String round = "WITH RECURSIVE r (x) AS (SELECT 1 UNION ALL SELECT s.x FROM (WITH q AS (SELECT x FROM r) "
        + "SELECT o.id AS x FROM o, q WHERE o.id = q.x + 1 AND o.id < 30 AND EXISTS (SELECT 1 FROM q p WHERE p.x = o.id - 1)) s) "
        + "SELECT * FROM r";
    assertThat(run(round, LARGE).rows).hasSize(29);
  }

  /** A subquery around the step runs it once for each row, and a plan can be run again. */
  @Test
  void correlatedAroundAndRunAgain() {
    final String sql = "SELECT v, (SELECT count(*) FROM o a WHERE a.v = x.v AND EXISTS (SELECT 1 FROM i WHERE i.k = a.k)) "
        + "FROM (SELECT DISTINCT v FROM o) x ORDER BY v";
    assertThat(run(sql, TINY).rows).containsExactlyElementsOf(run(sql, LARGE).rows);
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final QueryPlan plan = planner(files, TINY).planQuery(
          StatementParser.parse("SELECT id FROM o WHERE NOT EXISTS (SELECT 1 FROM i WHERE i.k = o.k) ORDER BY id"));
      final List<String> first = rows(plan);
      assertThat(first).isNotEmpty();
      assertThat(rows(plan)).containsExactlyElementsOf(first);
      assertThat(files.written()).isPositive();
      assertThat(files.openFiles()).isZero();
    }
    assertNoFiles();
  }

  /** Without other terms one row for each key is kept: a key that repeats is never too large. */
  @Test
  void oneKeyOverTheCap() {
    final String repeated = "(SELECT g, g % 2 AS two FROM generate_series(1, 20000) g) r";
    assertThat(run("SELECT id FROM o WHERE EXISTS (SELECT 1 FROM " + repeated + " WHERE r.two = o.v)", TINY * 8).rows).isNotEmpty();
    assertThat(run("SELECT count(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.v = o.v)", TINY).written).isZero();
    // with another term, the rows under one key that differ are all kept
    refused("SELECT id FROM o WHERE EXISTS (SELECT 1 FROM generate_series(1, 2000) g WHERE g.g % 1 = o.v AND g.g > o.id)", TINY,
        "53200", "an EXISTS subquery");
    // and those that are equal are kept once
    assertThat(run("SELECT id FROM o WHERE EXISTS (SELECT 1 FROM generate_series(1, 20000) g WHERE g.g % 2 = o.v "
        + "AND g.g % 3 > o.v)", TINY).rows).isNotEmpty();
  }

  @Test
  void whereNoFileCanBeWritten() {
    final String sql = "SELECT id FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.k = o.k)";
    // inside an OR, and in the select list, it stays an expression
    refused(sql + " OR false", TINY, "53200", "an EXISTS subquery");
    refused("SELECT EXISTS (SELECT 1 FROM i WHERE i.k = o.k) FROM o", TINY, "53200", "an EXISTS subquery");
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
    try {
      refused(sql, TINY, "53200", "an EXISTS subquery");
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
      refused("SELECT id FROM o WHERE EXISTS (SELECT 1 FROM generate_series(1, 300000) g WHERE g.g = o.k)", TINY * 100, "53400",
          "temporary file limit");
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
      // over generated rows: the test cipher does not read the stored records back
      refused("SELECT x.x FROM generate_series(1, 10) x WHERE EXISTS (SELECT 1 FROM generate_series(1, 1000) g WHERE g.g = x.x)",
          TINY, "53200", "an EXISTS subquery");
    } finally {
      internal.setDataEncryption(null);
    }
    // an error after files were written leaves none
    refused(sql + " AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k AND 1 / (i.id - 800) < 5)", TINY, "22012", "division by zero");
  }

  @Test
  void thePlanShowsTheSteps() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      assertThat(planner(files, TINY).planQuery(StatementParser.parse("SELECT id FROM o WHERE v > 0 "
          + "AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k) AND NOT EXISTS (SELECT 1 FROM i WHERE i.b = o.b AND i.v <> o.v)")).steps())
          .containsSubsequence("FILTER WHERE", "SEMI JOIN (EXISTS) on 1 key(s)",
              "ANTI JOIN (NOT EXISTS) on 1 key(s), other terms tested on the matches");
      assertThat(String.join("\n", planner(files, TINY).planQuery(StatementParser.parse(
          "SELECT a.id FROM o a, o c WHERE a.id = c.id AND EXISTS (SELECT 1 FROM i WHERE i.k = a.k)")).steps()))
          .contains("SEMI JOIN (EXISTS) on 1 key(s)");
      // the right side of an index lookup tests the term for each row it reads: that is no step
      assertThat(String.join("\n", planner(files, TINY).planQuery(StatementParser.parse(
          "SELECT a.id FROM o a LEFT JOIN i c ON a.id = c.id AND EXISTS (SELECT 1 FROM e WHERE e.k = c.k)")).steps()))
          .contains("INDEX NESTED LOOP").contains("EXISTS").doesNotContain("SEMI JOIN");
    }
    try (final ResultSet resultSet = database.query("postgresql", "SELECT id FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.k = o.k)")) {
      assertThat(resultSet.getExecutionPlan().orElseThrow().prettyPrint(0, 2)).contains("SEMI JOIN (EXISTS) on 1 key(s)");
    }
  }

  /** A volatile function in a term over both sides is called for each row, also for rows that are equal (5 in PostgreSQL 18.7). */
  @Test
  void aVolatileTermIsTestedForEqualRowsToo() {
    database.command("postgresql", "CREATE SEQUENCE calls").close();
    database.command("postgresql", "CREATE TABLE eq (k int, v int)").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO eq VALUES (1, 0), (1, 0), (1, 0), (1, 0), (1, 0)").close());
    database.transaction(() -> {
      assertThat(run("SELECT x.k FROM (VALUES (1, 0)) x (k, v) WHERE EXISTS "
          + "(SELECT 1 FROM eq WHERE eq.k = x.k AND (eq.v > x.v OR nextval('calls') < 0))", LARGE).rows).isEmpty();
      assertThat(run("SELECT nextval('calls')", LARGE).rows).containsExactly("[6]|");
    });
  }

  /** A step is a WHERE clause to the choice of a vector search: the index would cut the rows before the step. */
  @Test
  void aVectorOrderStaysAnExactScan() {
    VecSmallFixture.createSchema(database);
    VecSmallFixture.load(database);
    VecSmallFixture.createIndex(database, "EUCLIDEAN");
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      assertThat(planner(files, TINY).planQuery(StatementParser.parse("SELECT iid FROM item t WHERE EXISTS "
          + "(SELECT 1 FROM item u WHERE u.iid = t.iid) ORDER BY embedding <-> '[1,0,0]' LIMIT 2")).steps())
          .contains("SCAN + SORT exact distance (a WHERE clause is an exact scan)");
    }
  }

  /**
   * An EXISTS of {@code ON} that an inner join applies above itself is applied with and without a {@code WHERE} clause, at that
   * join, in a query and in a write. The rows are those of PostgreSQL 18.7.
   */
  @Test
  void anExistsOfOnIsNeverLost() {
    database.transaction(() -> database.command("postgresql", "INSERT INTO e VALUES (1), (2), (3)").close());
    final String none = "o a JOIN i c ON a.id = c.id AND EXISTS (SELECT 1 FROM e WHERE e.k = c.k AND e.k > 9)";
    final String some = "o a JOIN i c ON a.id = c.id AND EXISTS (SELECT 1 FROM e WHERE e.k = c.k)";
    for (final long cap : new long[] { LARGE, TINY }) {
      assertThat(run("SELECT count(*), sum(a.id) FROM " + none, cap).rows).containsExactly("[0]|[null]|");
      assertThat(run("SELECT count(*), sum(a.id) FROM " + some, cap).rows).containsExactly("[4]|[858]|");
      for (final String from : new String[] { "o a JOIN i c ON a.id = c.id AND EXISTS (SELECT 1 FROM e WHERE e.k = c.k AND e.k = a.k)",
          "o a, i c WHERE a.id = c.id AND EXISTS (SELECT 1 FROM e WHERE e.k = c.k AND e.k = a.k)" })
        assertThat(run("SELECT count(*), sum(a.id) FROM " + from, cap).rows).as(from).containsExactly("[0]|[null]|");
      // one over both sides that rows pass
      assertThat(run("SELECT count(*), sum(a.id) FROM o a JOIN i c ON a.id = c.id AND EXISTS "
          + "(SELECT 1 FROM e WHERE e.k = c.k AND a.id >= 0)", cap).rows).containsExactly("[4]|[858]|");
      assertThat(run("SELECT count(*), count(a.id), sum(x.id) FROM o x LEFT JOIN (" + some + ") ON x.id = a.id", cap).rows)
          .containsExactly("[600]|[4]|[179700]|");
    }
    // no equality over the two sides but the one of EXISTS: a join that keeps its right side in memory
    assertThat(run("SELECT count(*), sum(a.id) FROM o a JOIN i c ON a.v = c.v AND EXISTS "
        + "(SELECT 1 FROM e WHERE e.k = c.k AND e.k = a.k)", LARGE).rows).containsExactly("[0]|[null]|");
    write("INSERT INTO e SELECT a.id + 1000 FROM " + some, "SELECT count(*), sum(k) FROM e", "[7]|[4864]|");
    write("UPDATE o SET v = 9 FROM " + none, "SELECT count(*) FROM o WHERE v = 9", "[0]|");
    write("UPDATE o SET v = 9 FROM " + some + " WHERE o.id = a.id", "SELECT count(*), sum(id) FROM o WHERE v = 9", "[4]|[858]|");
    write("DELETE FROM o USING " + some + " WHERE o.id = a.id", "SELECT count(*), sum(id) FROM o", "[596]|[178842]|");
  }

  /** Runs a write, checks what it left, and takes it back. */
  private void write(final String sql, final String check, final String expected) {
    database.begin();
    try {
      database.command("postgresql", sql).close();
      assertThat(run(check, LARGE).rows).as(sql).containsExactly(expected);
    } finally {
      database.rollback();
    }
  }

  /** A key or a term of the outer query that cannot be read again keeps the expression form, which writes no file. */
  @Test
  void anOuterValueThatMayChangeWritesNoFile() {
    for (final String subquery : new String[] { "SELECT 1 FROM i WHERE i.k = o.k + length(current_schema()) * 0",
        "SELECT 1 FROM i WHERE i.k = o.k AND i.v <> o.v + length(current_schema()) * 0",
        "SELECT 1 FROM i WHERE i.k = o.k + (SELECT 0)" }) {
      final String sql = "SELECT id FROM o WHERE EXISTS (" + subquery + ")";
      assertThat(run(sql, LARGE).rows).as(sql).isNotEmpty();
      refused(sql, TINY, "53200", "an EXISTS subquery");
    }
  }

  /** Values that are equal and give different answers are all kept: {@code 1 mon} equals {@code 30 days}. */
  @Test
  void equalIntervalsAreNotOneRow() {
    database.command("postgresql", "CREATE TABLE iv (k int, d interval)").close();
    database.command("postgresql", "CREATE TABLE ov (k int, d date, t timestamp)").close();
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO iv VALUES (1, '1 mon'), (1, '30 days')").close();
      database.command("postgresql",
          "INSERT INTO ov VALUES (1, '2024-01-31', '2024-03-01'), (1, '2024-01-31', '2024-02-29'), (1, '2024-01-31', '2024-03-02')")
          .close();
    });
    assertThat(run("SELECT id FROM (SELECT extract(day FROM o.t)::int AS id FROM ov o WHERE EXISTS "
        + "(SELECT 1 FROM iv WHERE iv.k = o.k AND o.d + iv.d = o.t)) q ORDER BY 1", LARGE).rows).containsExactly("[1]|", "[29]|");
  }

  @Test
  void updateAndDelete() {
    // UPDATE ... FROM and DELETE ... USING plan a query and run the step; the plain forms test each record with the expression
    database.transaction(() -> database.command("postgresql", "UPDATE o SET v = 9 FROM o c WHERE o.id = c.id "
        + "AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k)").close());
    final Run updated = run("SELECT id FROM o WHERE v = 9 ORDER BY id", LARGE);
    assertThat(updated.rows)
        .containsExactlyElementsOf(run("SELECT id FROM o WHERE (EXISTS (SELECT 1 FROM i WHERE i.k = o.k)) OR false ORDER BY id",
            LARGE).rows);
  }
}
