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
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.SessionTimeZone;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The answer of a query (fork issue #698) is complete before its first row is taken, is held in memory up to the cap and in one
 * temporary file over it, and owns that file: it is gone at the last row, when the answer is closed, and when the statement fails.
 */
class StoredAnswerTest extends TestHelper {
  /** Holds a few rows of 100000 characters. */
  private static final long   SMALL = 1L << 20;
  private static final long   LARGE = 1L << 30;
  private static final int    WIDE  = 2_000;
  /** 2000 rows, 200 MB of text; the numbers do not come in order. */
  private static final String ROWS  = "(SELECT x * 37 % 2001 AS n, repeat('x', 100000) || x AS w FROM generate_series(1, " + WIDE + ") x) d";

  private final String cap = System.getProperty(BuildMemory.CAP_PROPERTY);

  @Override
  protected void beginTest() {
    // the smallest cap for the statements that run through the database
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, x int, s text)").close();
    database.command("postgresql", "INSERT INTO t SELECT g, g, repeat('s', 500) || g FROM generate_series(1, 5000) g").close();
  }

  @AfterEach
  void restoreTheCap() {
    if (cap == null)
      System.clearProperty(BuildMemory.CAP_PROPERTY);
    else
      System.setProperty(BuildMemory.CAP_PROPERTY, cap);
  }

  private PostgreSQLResultSet answer(final String sql, final TemporaryFiles files, final long capBytes) {
    return new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), capBytes).planQuery(StatementParser.parse(sql))
        .execute(database);
  }

  private static long usedHeap() {
    System.gc();
    return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
  }

  /** The files of the database that the process has open, or -1 where the system does not tell. Their names are gone at once. */
  private long openFiles() {
    assertThat(new File(database.getDatabasePath()).list((directory, name) -> name.endsWith(TemporaryFiles.EXTENSION))).isEmpty();
    final Path descriptors = Path.of("/proc/self/fd");
    if (!Files.isDirectory(descriptors))
      return -1;
    try (final Stream<Path> links = Files.list(descriptors)) {
      return links.map(StoredAnswerTest::target).filter(
          target -> target.contains(database.getDatabasePath()) && target.contains(TemporaryFiles.EXTENSION)).count();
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

  private void assertOpenFiles(final int expected) {
    assertThat(openFiles()).isIn((long) expected, -1L);
  }

  /** The first column of all rows. */
  private static List<Object> values(final ResultSet answer) {
    final List<Object> values = new ArrayList<>();
    while (answer.hasNext()) {
      final Result row = answer.next();
      values.add(row.getProperty(row.getPropertyNames().iterator().next()));
    }
    return values;
  }

  // ------------------------------------------------------------------------------------------------ memory

  @Test
  void aLargeAnswerIsNotHeldInMemory() {
    for (final String sql : new String[] { "SELECT n, w FROM " + ROWS, "SELECT n, w FROM " + ROWS + " ORDER BY n",
        "SELECT DISTINCT n, w FROM " + ROWS, "SELECT DISTINCT ON (n) n, w FROM " + ROWS,
        "SELECT n, w, row_number() OVER (ORDER BY n) FROM " + ROWS, "SELECT n, w, ntile(2) OVER (PARTITION BY n) FROM " + ROWS,
        "SELECT n, w FROM " + ROWS + " UNION ALL SELECT 0, 'y'", "SELECT n, w FROM " + ROWS + " UNION SELECT 0, 'y' ORDER BY n",
        "SELECT n, max(w) FROM " + ROWS + " GROUP BY n" }) {
      try (final TemporaryFiles files = new TemporaryFiles(database)) {
        final long before = usedHeap();
        try (final PostgreSQLResultSet answer = answer(sql, files, SMALL)) {
          final long rows = Math.max(0, usedHeap() - before) / 100_000;
          assertThat(rows).as("rows held in memory of %s", sql).isLessThan(WIDE / 10);
          assertThat(files.written()).as(sql).isPositive();
          // that of the answer, and that of a derived table, which stays until the end of the statement
          final int open = files.openFiles();
          assertThat(open).as(sql).isBetween(1, 2);
          final long all = sql.contains("UNION") ? WIDE + 1 : WIDE;
          assertThat(answer.countEntries()).as(sql).isEqualTo(all);

          final List<Object> numbers = values(answer);
          assertThat(numbers).as(sql).hasSize((int) all).doesNotHaveDuplicates();
          if (sql.endsWith("ORDER BY n") || sql.contains("DISTINCT ON"))
            assertThat(numbers).as(sql).isSortedAccordingTo((a, b) -> Integer.compare((Integer) a, (Integer) b));
          assertThat(files.openFiles()).as("files open after the last row of %s", sql).isEqualTo(open - 1);
        }
      }
    }
  }

  @Test
  void aSmallAnswerWritesNoFile() {
    for (final String sql : new String[] { "SELECT id, x FROM t WHERE id < 100", "SELECT id FROM t WHERE id < 100 ORDER BY s",
        "SELECT DISTINCT id FROM t WHERE id < 100", "SELECT id, count(*) OVER () FROM t WHERE id < 100" })
      try (final TemporaryFiles files = new TemporaryFiles(database); final PostgreSQLResultSet answer = answer(sql, files, SMALL)) {
        assertThat(values(answer)).as(sql).hasSize(99);
        assertThat(files.mostOpenFiles()).as(sql).isZero();
        // as for any answer in memory, the rows can be read again
        answer.reset();
        assertThat(values(answer)).as(sql).hasSize(99);
      }
  }

  // ------------------------------------------------------------------------------------------------ the file

  @Test
  void theFileIsGoneAfterTheLastRow() {
    try (final ResultSet answer = database.query("postgresql", "SELECT * FROM t")) {
      assertOpenFiles(1);
      for (int i = 1; i < 5000; i++)
        answer.next();
      assertOpenFiles(1);
      assertThat(answer.next().<Integer>getProperty("id")).isEqualTo(5000);
      assertOpenFiles(0);
      assertThat(answer.hasNext()).isFalse();
      assertThatThrownBy(answer::reset).isInstanceOf(IllegalStateException.class).hasMessageContaining("cannot be read again");
    }
  }

  @Test
  void theFileIsGoneWhenTheAnswerIsClosedEarly() {
    for (final String sql : new String[] { "SELECT * FROM t", "SELECT * FROM t ORDER BY s DESC", "SELECT DISTINCT s, id FROM t",
        "SELECT id, s, count(*) OVER () FROM t", "SELECT * FROM (SELECT * FROM t OFFSET 1) d" }) {
      final ResultSet answer = database.query("postgresql", sql);
      assertOpenFiles(1);
      answer.next();
      answer.close();
      assertOpenFiles(0);
      assertThat(answer.hasNext()).as(sql).isFalse();
      answer.close();
    }
  }

  @Test
  void theFileIsGoneAfterAnError() {
    // the last row fails, when the others are in a file
    for (final String sql : new String[] { "SELECT s, 1 / (id - 5000) FROM t", "SELECT s, 1 / (id - 5000) FROM t ORDER BY s" }) {
      assertThatThrownBy(() -> database.query("postgresql", sql)).as(sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
          e -> assertThat(e.getSqlState()).isEqualTo("22012"));
      assertOpenFiles(0);
    }
  }

  /** A server that cancels a statement interrupts its thread. */
  @Test
  void theFileIsGoneAfterACancelledStatement() {
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> database.query("postgresql", "SELECT repeat('x', 10000) FROM generate_series(1, 1000)")).isInstanceOf(
          RuntimeException.class);
    } finally {
      Thread.interrupted();
    }
    assertOpenFiles(0);
  }

  @Test
  void theFileIsGoneAfterATimeout() {
    final String path = getDatabasePath() + "-timeout";
    FileUtils.deleteRecursively(new File(path));
    try (final DatabaseFactory secured = new DatabaseFactory(path).setSecurity(db -> {
    })) {
      final Database mine = secured.create();
      final Database other = database;
      try {
        mine.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, s text)").close();
        mine.command("postgresql", "INSERT INTO t SELECT g, repeat('s', 100) FROM generate_series(1, 20000) g").close();
        DatabaseContext.INSTANCE.getContext(mine.getDatabasePath()).setCurrentUser(new ImpatientUser());
        database = mine;
        // the first operand is in the file when the scan of the second one is out of time
        assertThatThrownBy(() -> mine.query("postgresql",
            "SELECT 1, repeat('x', 10000) FROM generate_series(1, 1000) UNION ALL SELECT id, s || repeat('y', 1000) FROM t")).hasStackTraceContaining(
            "TimeoutException");
        assertOpenFiles(0);
      } finally {
        database = other;
        DatabaseContext.INSTANCE.getContext(mine.getDatabasePath()).setCurrentUser(null);
        mine.drop();
      }
    }
  }

  /** The limit of all files of the statement holds for the answer too, and the error names the setting. */
  @Test
  void anAnswerOverTheLimitOfTheFiles() {
    limit(1L);
    try {
      assertThatThrownBy(() -> database.query("postgresql", "SELECT * FROM t")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
        assertThat(e.getSqlState()).isEqualTo("53400");
        assertThat(e.getMessage()).contains("raise arcadedb.postgresql.temporaryFileLimit");
      });
      assertOpenFiles(0);
    } finally {
      limit(10_240L);
    }
  }

  private void limit(final long mebibytes) {
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, mebibytes);
  }

  // ------------------------------------------------------------------------------------------------ a snapshot

  @Test
  void laterWritesDoNotChangeTheAnswer() throws Exception {
    final Runnable writes = () -> {
      database.command("postgresql", "UPDATE t SET x = -1 WHERE id = 4000").close();
      database.command("postgresql", "DELETE FROM t WHERE id = 4001").close();
      database.command("postgresql", "INSERT INTO t VALUES (9000, 9000, 'new')").close();
    };
    // the same transaction, which then ends
    database.begin();
    ResultSet answer = database.query("postgresql", "SELECT x, s FROM t");
    assertThat(answer.next().<Integer>getProperty("x")).isEqualTo(1);
    writes.run();
    database.rollback();
    assertThat(values(answer)).containsExactlyElementsOf(IntStream.rangeClosed(2, 5000).boxed().toList());

    // another one
    answer = database.query("postgresql", "SELECT x, s FROM t");
    assertThat(answer.next().<Integer>getProperty("x")).isEqualTo(1);
    final Thread other = new Thread(() -> database.transaction(writes::run));
    other.start();
    other.join();
    assertThat(values(answer)).containsExactlyElementsOf(IntStream.rangeClosed(2, 5000).boxed().toList());
    assertThat(values(database.query("postgresql", "SELECT x, s FROM t"))).contains(-1, 9000).doesNotContain(4000, 4001).hasSize(5000);
    assertOpenFiles(0);
  }

  @Test
  void theTimeZoneIsTheOneOfTheStatement() {
    try {
      SessionTimeZone.set("Asia/Seoul");
      final ResultSet answer = database.query("postgresql", "SELECT TIMESTAMPTZ '2026-01-01 00:00:00+00' AS t");
      SessionTimeZone.set("UTC");
      assertThat(answer.next().<Object>getProperty("t")).hasToString("2026-01-01T09:00+09:00");
    } finally {
      SessionTimeZone.clear();
    }
  }

  /** The answer is read after the commit of the statement. */
  @Test
  void theQueryBehindAWithThatWrites() {
    try (final ResultSet answer = database.command("postgresql",
        "WITH d AS (DELETE FROM t WHERE id > 4990 RETURNING id) SELECT g, repeat('x', 1000) FROM generate_series(1, 5000) g")) {
      assertOpenFiles(1);
      assertThat(values(answer)).hasSize(5000);
    }
    assertOpenFiles(0);
    assertThat(values(database.query("postgresql", "SELECT count(*) FROM t"))).containsExactly(4990L);
  }

  // ------------------------------------------------------------------------------------------------ where no file can be written

  /** What was answered from memory before is not refused. */
  private void assertGoesOnInMemory() {
    for (final String sql : new String[] { "SELECT g, repeat('x', 5000) FROM generate_series(1, 700) g",
        "SELECT g, repeat('x', 5000) FROM generate_series(1, 700) g ORDER BY g DESC",
        "SELECT DISTINCT g, repeat('x', 5000) FROM generate_series(1, 700) g",
        "SELECT DISTINCT ON (g) g, repeat('x', 5000) FROM generate_series(1, 700) g",
        "SELECT g, repeat('x', 5000), ntile(2) OVER () FROM generate_series(1, 700) g",
        "SELECT g, repeat('x', 5000) FROM generate_series(1, 700) g UNION ALL SELECT 0, 'y' ORDER BY 1" })
      try (final TemporaryFiles files = new TemporaryFiles(database); final PostgreSQLResultSet answer = answer(sql, files, SMALL)) {
        assertThat(files.written()).as(sql).isZero();
        assertThat(values(answer)).as(sql).hasSize(sql.contains("UNION") ? 701 : 700).doesNotHaveDuplicates();
      }
  }

  @Test
  void withALimitOfZero() {
    limit(0L);
    try {
      assertGoesOnInMemory();
    } finally {
      limit(10_240L);
    }
  }

  @Test
  void withEncryptedData() {
    ((DatabaseInternal) database).setDataEncryption(new DataEncryption() {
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
      assertGoesOnInMemory();
    } finally {
      ((DatabaseInternal) database).setDataEncryption(null);
    }
  }

  @Test
  void inADirectoryThatCannotBeWritten() {
    final File directory = new File(database.getDatabasePath());
    try {
      assumeTrue(directory.setWritable(false) && !Files.isWritable(directory.toPath()), "the user of the test may write everywhere");
      assertGoesOnInMemory();
    } finally {
      directory.setWritable(true);
    }
  }

  /** The columns that only the sort reads are not a part of the answer. */
  @Test
  void theHiddenColumnsOfASortAreNotKept() {
    try (final TemporaryFiles files = new TemporaryFiles(database);
        final PostgreSQLResultSet answer = answer("SELECT id FROM t ORDER BY s", files, SMALL)) {
      // the runs of the sort are gone, and 5000 numbers fit in memory
      assertThat(files.written()).isPositive();
      assertThat(files.openFiles()).isZero();
      assertThat(values(answer)).hasSize(5000);
    }
  }

  /** One partition of a window that needs all its rows had no limit in the answer of a statement that wrote no file. */
  @Test
  void aLargePartitionOfTheStatementItself() {
    final String large = "SELECT x, ntile(2) OVER (ORDER BY x), repeat('x', 100000) || x AS w, count(*) OVER () FROM generate_series(1, 700) x "
        + "WHERE length(repeat('x', 100000) || x) > 0";
    try (final TemporaryFiles files = new TemporaryFiles(database); final PostgreSQLResultSet answer = answer(large, files, SMALL)) {
      assertThat(values(answer)).hasSize(700);
    }
  }

  /** The values that no file keeps are such as whole records: the steps are given them directly. */
  private record Unwritable(int number) {
  }

  private static BuildMemory goingOn() {
    return new BuildMemory(6_000, "a test", "none").goingOn(true);
  }

  /** Row 0 to 299, of which only number {@code at} has a value that no file keeps. */
  private static Object[] row(final int i, final int at) {
    return new Object[] { i * 37 % 300, i == at ? new Unwritable(i) : "text " + i };
  }

  @Test
  void aValueThatAFileCannotKeep() {
    // in the first rows, which are moved to the file together, and after them
    for (final int at : new int[] { 3, 150, 299 })
      try (final TemporaryFiles files = new TemporaryFiles(database)) {
        final RowStore store = new RowStore(files, goingOn());
        final ExternalSort sort = new ExternalSort(files, goingOn(), (a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]),
            Long.MAX_VALUE);
        final SetOperationPlan.Combination distinct = new SetOperationPlan.Combination(SetOperationStatement.Kind.UNION, false, 2, true,
            StoredAnswerTest::goingOn, files, 6_000, 0);
        final List<Object[]> different = new ArrayList<>();
        // each row twice
        for (int i = 0; i < 600; i++) {
          distinct.left(row(i % 300, at), different::add);
          if (i < 300) {
            store.add(row(i, at));
            sort.add(row(i, at));
          }
        }
        assertThat(files.written()).isPositive();
        store.finish();
        final List<Object[]> stored = new ArrayList<>();
        store.read().forEachRemaining(stored::add);
        assertThat(stored).usingRecursiveComparison().isEqualTo(IntStream.range(0, 300).mapToObj(i -> row(i, at)).toList());

        final List<Object[]> sorted = new ArrayList<>();
        sort.forEach(0, sorted::add);
        assertThat(sorted).extracting(row -> row[0]).containsExactlyElementsOf(IntStream.range(0, 300).boxed().toList());
        assertThat(sorted).extracting(row -> row[1]).contains(new Unwritable(at));

        distinct.finish(different::add);
        assertThat(different).extracting(row -> row[0]).hasSize(300).doesNotHaveDuplicates();
        store.close();
        assertThat(files.openFiles()).isZero();
      }
  }

  private static final class ImpatientUser implements SecurityDatabaseUser {
    @Override
    public String getName() {
      return "impatient";
    }

    @Override
    public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
      return true;
    }

    @Override
    public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
      return true;
    }

    @Override
    public boolean requestAccessOnType(final String typeName, final ACCESS access) {
      return true;
    }

    @Override
    public long getResultSetLimit() {
      return -1L;
    }

    @Override
    public long getReadTimeout() {
      return 1L;
    }
  }

  /** The limit of the files can end the first write of the rows that were held: whoever closes the rows closes that file too. */
  @Test
  void theFileOfAWriteThatIsRefusedIsClosed() {
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final BuildMemory memory = new BuildMemory(3 * SMALL, "a test", "none");
      try (final RowStore store = new RowStore(files, memory)) {
        assertThatThrownBy(() -> fill(store::add)).hasMessageContaining("temporary file limit exceeded");
      }
      assertThat(files.openFiles()).as("a store").isZero();
    }
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final BuildMemory memory = new BuildMemory(3 * SMALL, "a test", "none");
      try (final ExternalSort sort = new ExternalSort(files, memory, (a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]),
          Long.MAX_VALUE)) {
        assertThatThrownBy(() -> fill(sort::add)).hasMessageContaining("temporary file limit exceeded");
      }
      assertThat(files.openFiles()).as("a sort").isZero();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 10_240L);
    }
  }

  private static void fill(final Consumer<Object[]> rows) {
    for (int i = 0; i < 200; i++)
      rows.accept(new Object[] { i, "x".repeat(100_000) + i });
  }
}
