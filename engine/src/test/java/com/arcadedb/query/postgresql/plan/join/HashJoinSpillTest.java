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
import com.arcadedb.database.DataEncryption;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The hash join over its memory cap (fork issue #699): with a tiny cap it writes temporary files and answers the rows that it
 * answers with a large one, and no file is left, open or by name, after an answer, an error, or a {@code LIMIT}.
 */
class HashJoinSpillTest extends TestHelper {
  private static final long TINY  = 6_000;
  private static final long LARGE = 1L << 30;

  @Override
  protected void beginTest() {
    for (final String name : new String[] { "a", "b" }) {
      final DocumentType type = database.getSchema().createDocumentType(name);
      type.createProperty("id", Type.INTEGER);
      type.createProperty("k", Type.INTEGER);
      type.createProperty("l", Type.LONG);
      type.createProperty("n", Type.DECIMAL);
      type.createProperty("f", Type.DOUBLE);
      type.createProperty("s", Type.STRING);
    }
    database.transaction(() -> {
      load("a", 700, 97);
      load("b", 500, 131);
    });
  }

  /** Keys with duplicates, some {@code NULL}, and some that only one of the two sides has. */
  private void load(final String type, final int count, final int keys) {
    for (int i = 0; i < count; i++) {
      final Integer key = i % 23 == 0 ? null : i % keys;
      database.newDocument(type).set("id", i).set("k", key).set("l", key == null ? null : (long) key)
          .set("n", key == null ? null : new BigDecimal(key + (i % 2 == 0 ? ".0" : ".00"))).set("f", key == null ? null : (double) key)
          .set("s", i % 31 == 0 ? null : "s" + i % 7).save();
    }
  }

  private static final class Run {
    List<String> rows;
    long         written;
    int          openAfter;
  }

  /** Runs a statement with a cap of its own, and files that stay open after it unless the plan releases them. */
  private Run run(final String sql, final long cap) {
    final Run run = new Run();
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final Parameters parameters = Parameters.NONE.at(Instant.now(), files);
      try (final ResultSet resultSet = new SelectPlanner(database, parameters, cap).planQuery(StatementParser.parse(sql))
          .execute(database)) {
        run.rows = sorted(resultSet);
      }
      run.written = files.written();
      run.openAfter = files.openFiles();
    }
    return run;
  }

  private static List<String> sorted(final ResultSet resultSet) {
    final List<String> rows = new ArrayList<>();
    while (resultSet.hasNext()) {
      final Result result = resultSet.next();
      final StringBuilder row = new StringBuilder();
      for (final String name : result.getPropertyNames())
        // an array by its elements, not by its identity
        row.append(Arrays.deepToString(new Object[] { result.getProperty(name) })).append('|');
      rows.add(row.toString());
    }
    rows.sort(null);
    return rows;
  }

  private void sameWithATinyCap(final String sql, final long cap) {
    final Run large = run(sql, LARGE);
    final Run tiny = run(sql, cap);
    assertThat(large.written).as(sql).isZero();
    assertThat(tiny.written).as("wrote files: %s", sql).isPositive();
    assertThat(large.rows).as(sql).isNotEmpty();
    assertThat(tiny.rows).as(sql).isEqualTo(large.rows);
    assertThat(tiny.openAfter).as("files open after %s", sql).isZero();
    assertNoFiles();
  }

  private void assertNoFiles() {
    assertThat(new File(database.getDatabasePath()).list((directory, name) -> name.endsWith(TemporaryFiles.EXTENSION))).isEmpty();
    final Path descriptors = Path.of("/proc/self/fd");
    if (Files.isDirectory(descriptors))
      try (final Stream<Path> links = Files.list(descriptors)) {
        assertThat(links.map(HashJoinSpillTest::target).filter(
            target -> target.contains(database.getDatabasePath()) && target.contains(TemporaryFiles.EXTENSION))).isEmpty();
      } catch (final IOException e) {
        throw new AssertionError(e);
      }
  }

  private static String target(final Path link) {
    try {
      return Files.readSymbolicLink(link).toString();
    } catch (final IOException e) {
      // a descriptor that was closed since it was listed
      return "";
    }
  }

  @Test
  void everyJoinTypeAndBothBuildSidesAnswerTheSameRows() {
    // the planner builds the smaller side of an INNER or FULL join, a LEFT join builds its right and a RIGHT join its left input
    for (final String type : new String[] { "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN" })
      for (final String[] inputs : new String[][] { { "a", "b" }, { "b", "a" } }) {
        final String from = "SELECT x.id, x.k, y.id, y.s FROM " + inputs[0] + " x " + type + " " + inputs[1] + " y ON ";
        sameWithATinyCap(from + "x.k = y.k", TINY);
        sameWithATinyCap(from + "x.k = y.k AND x.id < y.id", TINY);
        sameWithATinyCap(from + "x.k = y.k AND x.s = y.s", TINY);
      }
  }

  /**
   * The planner takes a subquery for 1,000 rows and so builds on the 500 rows of the table, which are over the cap. The few rows of
   * the subquery fit, and are kept instead (fork issue #758). Only an INNER join can do so.
   */
  @Test
  void theOtherSideIsKeptWhenItFits() {
    for (final String[] sides : new String[][] { { "", " d JOIN b" }, { "b JOIN ", " d" } }) {
      final String few = "SELECT b.id, b.s, d.id FROM " + sides[0] + "(SELECT id, k FROM a WHERE id < 12 OR id = 23)" + sides[1]
          + " ON b.k = d.k";
      sameWithATinyCap(few, TINY);
      sameWithATinyCap(few + " AND b.id > d.id * 20", TINY);
      // all rows of the table have one key, which no split makes smaller: this join is possible only with the other side in memory
      sameWithATinyCap(few.replace("b.k = d.k", "b.k * 0 = d.k * 0"), TINY);
      final String outer = few.replace("JOIN", sides[0].isEmpty() ? "LEFT JOIN" : "RIGHT JOIN");
      sameWithATinyCap(outer, TINY);
      assertThatThrownBy(() -> run(outer.replace("b.k = d.k", "b.k * 0 = d.k * 0"), TINY)).isInstanceOfSatisfying(
          PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));

      final Run limited = run(few + " LIMIT 2", TINY);
      assertThat(limited.rows).hasSize(2);
      assertThat(limited.openAfter).isZero();
      final Run none = run(few.replace("id < 12 OR id = 23", "id < 0"), TINY);
      assertThat(none.rows).isEmpty();
      assertThat(none.openAfter).isZero();
      assertNoFiles();
    }
  }

  @Test
  void keysOfDifferentNumberTypesMatchAsTheyDoInMemory() {
    for (final String condition : new String[] { "a.k = b.l", "a.l = b.n", "a.n = b.n", "a.k = b.f", "a.f = b.n" })
      for (final String type : new String[] { "JOIN", "FULL JOIN" })
        sameWithATinyCap("SELECT a.id, b.id FROM a " + type + " b ON " + condition, TINY);
  }

  /** The classes that the columns of a table hand out, read back from the files. */
  @Test
  void theValuesOfEveryColumnTypeComeThroughTheFiles() {
    database.command("postgresql", "CREATE TABLE v (k int, j jsonb, js json, words text[], nums int[], d date, t time, "
        + "ts timestamp, tz timestamptz, b bytea, n numeric(10,2), u uuid, i interval, r real, big bigint, sm smallint, ok boolean)")
        .close();
    database.transaction(() -> {
      for (int i = 0; i < 200; i++)
        database.command("postgresql", "INSERT INTO v VALUES (" + i % 50 + ", '{\"a\": [1, 2.50, null, \"x\"], \"b\": {}}', "
            + "'{ \"z\" : 1 }', ARRAY['p', 'q'], ARRAY[1, " + i + "], '2026-01-02', '03:04:05.000006', 'infinity', "
            + "'2026-01-02 03:04:05+02', '\\x00ff', 1.50, '00000000-0000-0000-0000-000000000001', '1 month 2 days', 1.5, "
            + i + ", 7, true)").close();
    });
    for (final String type : new String[] { "JOIN", "FULL JOIN" })
      sameWithATinyCap("SELECT * FROM v x " + type + " v y ON x.k = y.k AND x.big <= y.big", 20_000);
    sameWithATinyCap("SELECT x.big, y.big FROM v x JOIN v y ON x.k = y.k AND x.j = y.j AND x.n = y.n AND x.ts = y.ts AND x.d = y.d "
        + "WHERE x.big < 40", TINY);
  }

  /** A join whose input is a join that wrote files too, each with its own files. */
  @Test
  void joinsOverJoinsAnswerTheSameRows() {
    for (final String type : new String[] { "JOIN", "LEFT JOIN", "FULL JOIN" })
      sameWithATinyCap("SELECT x.id, y.id, z.id FROM a x " + type + " b y ON x.k = y.k " + type + " b z ON z.id = x.id", TINY);
  }

  @Test
  void oneKeyThatIsOverTheCapIsRefused() {
    final String sql = "SELECT count(*) FROM a JOIN b ON a.k * 0 = b.k * 0";
    assertThatThrownBy(() -> run(sql, TINY)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("53200"));
    assertNoFiles();
    // one common key among many others: the others are split away from it
    assertThatThrownBy(() -> run("SELECT count(*) FROM a JOIN b ON CASE WHEN a.id < 400 THEN 0 ELSE a.id END = "
        + "CASE WHEN b.id < 400 THEN 0 ELSE b.id END", TINY)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
            e -> assertThat(e.getSqlState()).isEqualTo("53200"));
    assertNoFiles();
  }

  /** Two keys that each fit the cap and together do not, and that the first split leaves in one file. */
  @Test
  void keysThatOneSplitLeavesTogetherAreSplitAgain() {
    final int first = 1_000_000;
    int second = first + 1;
    while (JoinSource.partitionOf((long) second, 0) != JoinSource.partitionOf((long) first, 0))
      second++;
    final int[] keys = { first, second };
    database.command("postgresql", "CREATE TABLE two (id int, k int)").close();
    database.transaction(() -> {
      for (int i = 0; i < 60; i++)
        database.command("postgresql", "INSERT INTO two VALUES (" + i + ", " + keys[i % 2] + ")").close();
    });
    for (final String type : new String[] { "JOIN", "LEFT JOIN", "FULL JOIN" })
      sameWithATinyCap("SELECT x.id, y.id FROM two x " + type + " two y ON x.k = y.k", 6_000);
  }

  /** PostgreSQL 18.7 joins on such a term with a nested loop, 9 calls for 3 rows by 3, and has no FULL join on it alone. */
  @Test
  void aVolatileFunctionInTheConditionIsNoKey() {
    database.command("postgresql", "CREATE SEQUENCE s").close();
    database.command("postgresql", "CREATE TABLE p (x int)").close();
    database.command("postgresql", "INSERT INTO p VALUES (1), (2), (3)").close();
    assertThat(one("SELECT count(*) AS c FROM p a JOIN p b ON a.x + 0 * nextval('s') = b.x")).isEqualTo(3);
    assertThat(one("SELECT nextval('s') AS c")).isEqualTo(10);
    assertThatThrownBy(() -> one("SELECT count(*) AS c FROM p a FULL JOIN p b ON a.x + 0 * nextval('s') = b.x"))
        .hasMessageContaining("FULL JOIN is only supported with merge-joinable or hash-joinable join conditions");
    assertThat(one("SELECT count(*) AS c FROM p a FULL JOIN p b ON a.x = b.x AND a.x + 0 * nextval('s') = b.x")).isEqualTo(3);
  }

  @Test
  void aKeyWithASubqueryWritesNoFile() {
    final String sql = "SELECT a.id, b.id FROM a JOIN b ON (SELECT a.k) = b.k";
    assertThat(run(sql, LARGE).rows).isEqualTo(run("SELECT a.id, b.id FROM a JOIN b ON a.k = b.k", LARGE).rows);
    assertThatThrownBy(() -> run(sql, TINY)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }

  /** The key is computed again for a row that is read back, and {@code nextval} of an answer row may have come in between. */
  @Test
  void aKeyThatReadsTheSessionWritesNoFile() {
    database.command("postgresql", "CREATE SEQUENCE s").close();
    assertThat(one("SELECT nextval('s') AS c")).isEqualTo(1);
    final String sql = "SELECT nextval('s') - nextval('s') AS d, a.id, b.id FROM a JOIN b ON a.k = b.k - 1 + ";
    assertThat(run(sql + "currval('s')", LARGE).rows).isNotEmpty();
    assertThatThrownBy(() -> run(sql + "currval('s')", TINY)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("53200"));
    assertThat(run(sql + "1", TINY).written).isPositive();
    // also when the other side would fit: the rows in memory would get their key a second time
    assertThatThrownBy(() -> run("SELECT nextval('s') AS n, b.id FROM (SELECT id, k FROM a WHERE id < 12) d JOIN b"
        + " ON b.k = d.k - 1 + currval('s')", TINY)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
            e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }

  /** Every pair of the first split is over the cap too: they are split one after the other, not all at once. */
  @Test
  void onlyTheFilesOfOneSplitOfEachLevelAreOpen() {
    database.getSchema().createDocumentType("many").createProperty("k", Type.INTEGER);
    database.transaction(() -> {
      for (int i = 0; i < 8_000; i++)
        database.newDocument("many").set("k", i).save();
    });
    int rows = 0;
    final int open;
    try (final TemporaryFiles files = new TemporaryFiles(database);
        final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), TINY)
            .planQuery(StatementParser.parse("SELECT x.k FROM many x JOIN many y ON x.k = y.k")).execute(database)) {
      for (; resultSet.hasNext(); rows++)
        resultSet.next();
      open = files.mostOpenFiles();
    }
    assertThat(rows).isEqualTo(8_000);
    // more than one split was needed, and two levels of 32 pairs are the most that is open
    assertThat(open).isGreaterThan(2 * JoinSource.PARTITIONS).isLessThanOrEqualTo(4 * JoinSource.PARTITIONS);
    assertNoFiles();
  }

  /** No split helps a row that is over the cap alone, and an array that {@code ||} makes from one element is kept in a file. */
  @Test
  void aRowOverTheCapIsRefusedAtOnceAndAnArrayOfOneElementIsWritten() {
    database.transaction(() -> database.newDocument("b").set("id", 9_999).set("k", 3).set("s", "x".repeat(20_000)).save());
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      assertThatThrownBy(() -> {
        try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), TINY)
            .planQuery(StatementParser.parse("SELECT a.id, b.s FROM a LEFT JOIN b ON a.k = b.k")).execute(database)) {
          while (resultSet.hasNext())
            resultSet.next();
        }
      }).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
    }
    sameWithATinyCap("SELECT t.w, b.id FROM (SELECT k, id || NULL::int[] AS w FROM a WHERE id < 12) t LEFT JOIN b ON t.k = b.k", 12_000);
  }

  @Test
  void aNegativeOrVeryLargeLimitIsNone() {
    try {
      for (final long limit : new long[] { -1, Long.MAX_VALUE }) {
        database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, limit);
        sameWithATinyCap("SELECT a.id, b.id FROM a JOIN b ON a.k = b.k", TINY);
      }
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  @Test
  void anErrorInTheMiddleLeavesNoFile() {
    assertThatThrownBy(() -> run("SELECT 1 / (a.id - 500) FROM a JOIN b ON a.k = b.k", TINY))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("22012"));
    assertNoFiles();
  }

  @Test
  void aLimitThatStopsEarlyGivesTheFilesBack() {
    final Run run = run("SELECT a.id FROM a JOIN b ON a.k = b.k LIMIT 3", TINY);
    assertThat(run.rows).hasSize(3);
    assertThat(run.written).isPositive();
    assertThat(run.openAfter).isZero();
    assertNoFiles();
  }

  @Test
  void aSubqueryThatRunsTheJoinManyTimesGivesTheFilesBack() {
    final String join = "FROM a JOIN b ON a.k = b.k WHERE a.id >= o.id AND b.id >= o.id";
    sameWithATinyCap("SELECT o.id, (SELECT count(*) " + join + ") FROM b o WHERE o.id < 40", TINY);
    sameWithATinyCap("SELECT o.id, (SELECT 1 " + join + " LIMIT 1) FROM b o WHERE o.id < 40", TINY);
  }

  @Test
  void theStatementsOfTheLanguageKeepToTheLimitAndLeaveNoFile() {
    database.transaction(() -> {
      for (int i = 0; i < 20_000; i++)
        database.newDocument("a").set("id", 1000 + i).set("k", 1000 + i).set("s", "x".repeat(100)).save();
    });
    final String sql = "SELECT count(*) AS c, max(x.s), max(y.s) FROM a x JOIN a y ON x.id = y.id";
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    try {
      assertThat(one(sql)).isEqualTo(20_700L);
      assertNoFiles();
      database.command("postgresql", "CREATE TABLE copy AS SELECT x.id FROM a x JOIN a y ON x.id = y.id").close();
      assertThat(one("SELECT count(*) AS c FROM copy")).isEqualTo(20_700L);
      database.transaction(() -> {
        database.command("postgresql", "DECLARE c CURSOR FOR " + sql).close();
        try (final ResultSet resultSet = database.command("postgresql", "FETCH ALL FROM c")) {
          assertThat((Long) resultSet.next().getProperty("c")).isEqualTo(20_700L);
        }
      });
      database.command("postgresql", "DELETE FROM copy USING a x, a y WHERE copy.id = x.id AND x.id = y.id").close();
      assertThat(one("SELECT count(*) AS c FROM copy")).isZero();
      assertNoFiles();

      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
      assertThatThrownBy(() -> one(sql)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
        assertThat(e.getSqlState()).isEqualTo("53400");
        assertThat(e.getMessage()).contains("arcadedb.postgresql.temporaryFileLimit");
      });
      assertNoFiles();
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      assertThatThrownBy(() -> one(sql)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
          e -> assertThat(e.getSqlState()).isEqualTo("53200"));
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
  }

  private long one(final String sql) {
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      return resultSet.next().getProperty("c");
    }
  }

  @Test
  void aDatabaseWithDataEncryptionWritesNoFile() {
    final DatabaseInternal internal = (DatabaseInternal) database;
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      assertThat(files.enabled()).isTrue();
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
        assertThat(files.enabled()).isFalse();
      } finally {
        internal.setDataEncryption(null);
      }
    }
  }

  /** The shape of a TPC-H join at a size where a cap of a few MiB is a fraction of the build side. */
  @Test
  void aLargerJoinUnderACapOfAFewMiB() {
    final DocumentType orders = database.getSchema().createDocumentType("ord");
    orders.createProperty("okey", Type.LONG);
    orders.createProperty("total", Type.DECIMAL);
    orders.createProperty("comment", Type.STRING);
    final DocumentType items = database.getSchema().createDocumentType("item");
    items.createProperty("okey", Type.LONG);
    items.createProperty("price", Type.DECIMAL);
    database.transaction(() -> {
      for (long i = 0; i < 25_000; i++)
        database.newDocument("ord").set("okey", i).set("total", BigDecimal.valueOf(i, 2)).set("comment", "c".repeat(60)).save();
      for (long i = 0; i < 100_000; i++)
        database.newDocument("item").set("okey", i % 30_000).set("price", BigDecimal.valueOf(i % 1000, 2)).save();
    });
    final String sql = "SELECT count(*), sum(i.price), sum(o.total), count(o.okey) FROM item i LEFT JOIN ord o ON i.okey = o.okey";
    sameWithATinyCap(sql, 2L * 1024 * 1024);
  }
}
