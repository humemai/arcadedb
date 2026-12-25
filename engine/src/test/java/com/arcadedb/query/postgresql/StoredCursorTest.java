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
package com.arcadedb.query.postgresql;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A cursor of {@code DECLARE} leaves the rows of its query where the answer keeps them, in a temporary file when they are over the
 * memory cap (fork issue #698), moves in that file, and owns it: it is gone with the cursor, however that ends.
 */
class StoredCursorTest extends TestHelper {
  private static final int    ROWS  = 2_000;
  /** Rows of a few bytes, of 3000, and now and then of 200000: 27 MB, over the cap of 1 MiB. */
  private static final String QUERY = "SELECT x AS id, repeat('w', CASE WHEN x % 20 = 0 THEN 200000 WHEN x % 3 = 0 THEN 3000 "
      + "ELSE x % 7 END) || x AS w FROM generate_series(1, " + ROWS + ") x";

  private final String cap = System.getProperty(BuildMemory.CAP_PROPERTY);

  @Override
  protected void beginTest() {
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
  }

  @AfterEach
  void restoreTheCap() {
    if (cap == null)
      System.clearProperty(BuildMemory.CAP_PROPERTY);
    else
      System.setProperty(BuildMemory.CAP_PROPERTY, cap);
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  /** The ids of the rows that a {@code FETCH} answers. */
  private List<Integer> fetch(final String sql) {
    return ids(database.command("postgresql", sql));
  }

  private static List<Integer> ids(final ResultSet answer) {
    final List<Integer> ids = new ArrayList<>();
    try (answer) {
      while (answer.hasNext()) {
        final Result row = answer.next();
        final int id = row.getProperty("id");
        assertThat(row.<String>getProperty("w")).isEqualTo("w".repeat(id % 20 == 0 ? 200_000 : id % 3 == 0 ? 3_000 : id % 7) + id);
        ids.add(id);
      }
    }
    return ids;
  }

  private static List<Integer> range(final int from, final int to) {
    return IntStream.rangeClosed(from, to).boxed().toList();
  }

  /** The files of the database that the process has open: their names are gone at once. */
  private void assertOpenFiles(final int expected) {
    final Path descriptors = Path.of("/proc/self/fd");
    if (!Files.isDirectory(descriptors))
      return;
    try (final Stream<Path> links = Files.list(descriptors)) {
      assertThat(links.map(StoredCursorTest::target).filter(
          target -> target.contains(database.getDatabasePath()) && target.contains(TemporaryFiles.EXTENSION)).count())
          .isEqualTo(expected);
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

  private static long usedHeap() {
    System.gc();
    return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
  }

  @Test
  void theRowsAreNotHeldInMemory() {
    database.begin();
    final long before = usedHeap();
    // 100 MB of text; the bounds leave room for what other threads of the JVM allocate
    run("DECLARE c CURSOR FOR SELECT x AS id, repeat('w', 100000) || x AS w FROM generate_series(1, 1000) x");
    assertThat(usedHeap() - before).isLessThan(50_000_000);
    try (final ResultSet all = database.command("postgresql", "FETCH ALL FROM c")) {
      assertThat(usedHeap() - before).isLessThan(50_000_000);
      assertOpenFiles(2);
      int n = 0;
      while (all.hasNext())
        assertThat(all.next().<Integer>getProperty("id")).isEqualTo(++n);
      assertThat(n).isEqualTo(1000);
    }
    assertOpenFiles(1);
    database.rollback();
    assertOpenFiles(0);
  }

  @Test
  void theCursorMovesInItsFile() {
    database.begin();
    run("DECLARE c SCROLL CURSOR FOR " + QUERY);
    assertOpenFiles(1);
    assertThat(fetch("FETCH 45 FROM c")).isEqualTo(range(1, 45));
    assertThat(fetch("FETCH FORWARD ALL FROM c")).isEqualTo(range(46, ROWS));
    assertThat(fetch("FETCH NEXT FROM c")).isEmpty();
    assertThat(fetch("FETCH BACKWARD ALL FROM c")).isEqualTo(range(1, ROWS).reversed());
    assertThat(fetch("FETCH PRIOR FROM c")).isEmpty();
    // every row by its number, near and far from the one before
    for (int i = 0; i < ROWS; i++) {
      final int row = i * 773 % ROWS + 1;
      assertThat(fetch("FETCH ABSOLUTE " + row + " FROM c")).containsExactly(row);
    }
    assertThat(fetch("FETCH ABSOLUTE 700 FROM c")).containsExactly(700);
    assertThat(fetch("FETCH RELATIVE 0 FROM c")).containsExactly(700);
    assertThat(fetch("FETCH RELATIVE -300 FROM c")).containsExactly(400);
    assertThat(fetch("FETCH BACKWARD 50 FROM c")).isEqualTo(range(350, 399).reversed());
    assertThat(fetch("FETCH RELATIVE 100 FROM c")).containsExactly(450);
    assertThat(fetch("FETCH LAST FROM c")).containsExactly(ROWS);
    assertThat(fetch("FETCH ABSOLUTE -5 FROM c")).containsExactly(ROWS - 4);
    assertThat(fetch("FETCH FIRST FROM c")).containsExactly(1);
    try (final ResultSet moved = database.command("postgresql", "MOVE FORWARD ALL FROM c")) {
      assertThat(((PostgreSQLResultSet) moved).affectedRows()).isEqualTo(ROWS - 1);
    }
    assertOpenFiles(1);
    database.commit();
    assertOpenFiles(0);
  }

  @Test
  void theFileIsGoneWithTheCursor() {
    database.begin();
    run("DECLARE a CURSOR FOR " + QUERY);
    run("DECLARE b CURSOR FOR " + QUERY);
    run("DECLARE c CURSOR FOR " + QUERY);
    assertOpenFiles(3);
    run("CLOSE b");
    assertOpenFiles(2);
    assertThat(fetch("FETCH 1 FROM a")).containsExactly(1);
    run("CLOSE ALL");
    assertOpenFiles(0);
    assertThatThrownBy(() -> fetch("FETCH 1 FROM a")).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("cursor \"a\" does not exist");
    database.rollback();

    // in a block of the language, which an error fails
    run("BEGIN");
    run("DECLARE a CURSOR FOR " + QUERY);
    assertThatThrownBy(() -> run("SELECT 1 / 0")).isInstanceOf(PostgreSQLEvaluationException.class);
    run("ROLLBACK");
    assertOpenFiles(0);
  }

  @Test
  void aHeldCursorKeepsItsFile() {
    run("BEGIN");
    run("DECLARE h CURSOR WITH HOLD FOR " + QUERY);
    run("DECLARE closed CURSOR WITH HOLD FOR " + QUERY);
    run("DECLARE c CURSOR FOR " + QUERY);
    assertThat(fetch("FETCH 2 FROM h")).isEqualTo(range(1, 2));
    run("CLOSE closed");
    run("COMMIT");
    assertOpenFiles(1);
    assertThat(fetch("FETCH 2 FROM h")).isEqualTo(range(3, 4));
    // one that was closed before the commit does not come back with it
    assertThatThrownBy(() -> fetch("FETCH 1 FROM closed")).hasMessageContaining("cursor \"closed\" does not exist");
    run("CLOSE h");
    assertOpenFiles(0);

    run("BEGIN");
    run("DECLARE h CURSOR WITH HOLD FOR " + QUERY);
    run("ROLLBACK");
    assertOpenFiles(0);

    // DISCARD ALL, and the end of a session
    run("DECLARE h CURSOR WITH HOLD FOR " + QUERY);
    assertOpenFiles(1);
    PostgreSQLQueryEngine.discardCursors(database);
    assertOpenFiles(0);
    run("DECLARE h CURSOR WITH HOLD FOR " + QUERY);
    SessionState.leave();
    assertOpenFiles(0);
  }

  /** An asynchronous command has no session of its own, but the next one runs in the same transaction. */
  @Test
  void aCursorOutlivesASessionThatEndsInItsTransaction() {
    database.begin();
    run("DECLARE c CURSOR FOR " + QUERY);
    run("DECLARE h CURSOR WITH HOLD FOR " + QUERY);
    SessionState.leave();
    assertThat(fetch("FETCH 2 FROM c")).isEqualTo(range(1, 2));
    // of the next session
    run("DECLARE i CURSOR WITH HOLD FOR " + QUERY);
    database.commit();
    assertOpenFiles(1);
    assertThat(fetch("FETCH 2 FROM i")).isEqualTo(range(1, 2));
    run("CLOSE i");
    assertOpenFiles(0);
  }

  @Test
  void theFilesAreGoneWhenTheDatabaseCloses() {
    run("DECLARE h CURSOR WITH HOLD FOR " + QUERY);
    assertOpenFiles(1);
    reopenDatabase();
    assertOpenFiles(0);
  }

  @Test
  void aFetchThatFailsDoesNotMoveTheCursor() {
    run("DECLARE h NO SCROLL CURSOR WITH HOLD FOR " + QUERY);
    assertThat(fetch("FETCH 3 FROM h")).isEqualTo(range(1, 3));
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 2L);
    try {
      assertThatThrownBy(() -> fetch("FETCH 1000 FROM h")).isInstanceOf(PostgreSQLEvaluationException.class)
          .hasMessageContaining("temporary file limit exceeded");
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
    assertThat(fetch("FETCH 2 FROM h")).isEqualTo(range(4, 5));
    run("CLOSE h");
    assertOpenFiles(0);
  }

  @Test
  void whatAFetchAnsweredOutlivesTheCursor() {
    database.begin();
    run("DECLARE c CURSOR FOR " + QUERY);
    final ResultSet many = database.command("postgresql", "FETCH 1500 FROM c");
    final ResultSet few = database.command("postgresql", "FETCH 2 FROM c");
    run("CLOSE c");
    database.commit();
    assertThat(ids(many)).isEqualTo(range(1, 1500));
    assertThat(ids(few)).isEqualTo(range(1501, 1502));
    assertOpenFiles(0);
  }

  @Test
  void theTimeZoneIsTheOneOfTheDeclare() {
    try {
      SessionTimeZone.set("Asia/Seoul");
      database.begin();
      run("DECLARE c CURSOR FOR SELECT TIMESTAMPTZ '2026-01-01 00:00:00+00' AS t");
      SessionTimeZone.set("UTC");
      try (final ResultSet answer = database.command("postgresql", "FETCH c")) {
        assertThat(answer.next().<Object>getProperty("t")).hasToString("2026-01-01T09:00+09:00");
      }
      database.commit();
    } finally {
      SessionTimeZone.clear();
    }
  }
}
