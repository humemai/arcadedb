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
import com.arcadedb.engine.PublicationPause;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A statement of the {@code postgresql} language that finds a row by a unique key while another transaction is committing a
 * change to that key (fork issue #371). A commit makes its pages visible one at a time, so the entry of the index and the
 * record that it names can belong to two states: the statement answered {@code P0002} "Record not found". Each test holds
 * the other commit with half of its pages visible and runs the statement then, which waits for the commit and answers
 * from the state after it. PostgreSQL 18.7 gives the three upserts the same answers when they meet the other transaction
 * while it is open; an {@code UPDATE} of the replaced row changes no row there.
 */
class KeyReadDuringCommitTest extends TestHelper {
  private static final String UPSERT = "INSERT INTO tally (name, n) VALUES ('a', 1) "
      + "ON CONFLICT (name) DO UPDATE SET n = tally.n + 1 RETURNING n";
  /** One commit that gives the key another record: the second insert takes the slot that the delete may have freed. */
  private static final List<String> REPLACE = List.of("DELETE FROM tally WHERE name = 'a'",
      "INSERT INTO tally (name, n) VALUES ('z', 0)", "INSERT INTO tally (name, n) VALUES ('a', 20)");

  @Override
  protected void beginTest() {
    run("CREATE TABLE tally (name text PRIMARY KEY, code text UNIQUE, n int)");
  }

  @Override
  protected void endTest() {
    PublicationPause.clear();
  }

  @Test
  void anUpsertDuringTheInsertOfTheRowUpdatesIt() throws Exception {
    assertThat(duringTheCommitOf(List.of("INSERT INTO tally (name, code, n) VALUES ('a', 'c', 10)"), UPSERT))
        .containsExactly(11);
    assertThat(table()).containsExactly("a=11");
  }

  @Test
  void anUpsertDuringTheReplacementOfTheRowUpdatesTheNewOne() throws Exception {
    run("INSERT INTO tally (name, n) VALUES ('a', 10)");
    assertThat(duringTheCommitOf(REPLACE, UPSERT)).containsExactly(21);
    assertThat(table()).containsExactly("a=21", "z=0");
  }

  @Test
  void anUpsertDuringTheDeletionOfTheRowInsertsIt() throws Exception {
    run("INSERT INTO tally (name, n) VALUES ('a', 10)");
    assertThat(duringTheCommitOf(List.of("DELETE FROM tally WHERE name = 'a'"), UPSERT)).containsExactly(1);
    assertThat(table()).containsExactly("a=1");
  }

  @Test
  void aSelectByKeyDuringTheReplacementOfTheRowReadsTheNewOne() throws Exception {
    run("INSERT INTO tally (name, n) VALUES ('a', 10)");
    assertThat(duringTheCommitOf(REPLACE, "SELECT n FROM tally WHERE name = 'a'")).containsExactly(20);
  }

  /** The values of a list are looked up one after the other, and all of them are read from one commit (fork issue #846). */
  @Test
  void aSelectByAListOfKeysDuringTheReplacementOfTheRowReadsTheNewOne() throws Exception {
    for (int i = 0; i < 20; i++)
      run("INSERT INTO tally (name, n) VALUES ('other" + i + "', 0)");
    run("INSERT INTO tally (name, n) VALUES ('a', 10)");
    final String select = "SELECT n FROM tally WHERE name IN ('z', 'a') ORDER BY n";
    try (final ResultSet rows = database.query("postgresql", "EXPLAIN " + select)) {
      final StringBuilder plan = new StringBuilder();
      while (rows.hasNext())
        plan.append(rows.next().toJSON());
      assertThat(plan.toString()).contains("FETCH FROM INDEX tally[name]").contains("for 2 keys");
    }
    assertThat(duringTheCommitOf(REPLACE, select)).containsExactly(0, 20);
  }

  @Test
  void anUpdateByKeyDuringTheReplacementOfTheRowChangesTheNewOne() throws Exception {
    run("INSERT INTO tally (name, n) VALUES ('a', 10)");
    assertThat(duringTheCommitOf(REPLACE, "UPDATE tally SET n = n + 1 WHERE name = 'a' RETURNING n")).containsExactly(21);
    assertThat(table()).containsExactly("a=21", "z=0");
  }

  @Test
  void anEdgeInsertDuringTheReplacementOfTheRowItNamesJoinsTheNewOne() throws Exception {
    run("CREATE TABLE likes (source_id text NOT NULL REFERENCES tally (name), target_id text NOT NULL REFERENCES tally (name), PRIMARY KEY (source_id, target_id))");
    run("INSERT INTO tally (name, n) VALUES ('a', 10)");
    duringTheCommitOf(REPLACE, "INSERT INTO likes (source_id, target_id) VALUES ('a', 'a')");
    try (final ResultSet rows = database.query("sql", "SELECT out.n AS source, in.n AS target FROM likes")) {
      final var edge = rows.next();
      assertThat(List.of(edge.<Object>getProperty("source"), edge.<Object>getProperty("target"))).containsExactly(20, 20);
      assertThat(rows.hasNext()).isFalse();
    }
  }

  /** The join reads the pairs of a name through the first column of their key (fork issue #682). */
  @Test
  void aJoinByAPrefixOfAKeyDuringTheReplacementOfTheRowReadsTheNewOne() throws Exception {
    run("CREATE TABLE wanted (name text PRIMARY KEY)");
    run("CREATE TABLE pairs (name text, kind text, n int, PRIMARY KEY (name, kind))");
    run("INSERT INTO wanted VALUES ('a')");
    run("INSERT INTO pairs VALUES ('a', 'k', 10)");
    for (int i = 0; i < 20; i++)
      run("INSERT INTO pairs VALUES ('other" + i + "', 'k', 0)");
    final String join = "SELECT p.n AS n FROM wanted w JOIN pairs p ON p.name = w.name";
    try (final ResultSet rows = database.query("postgresql", "EXPLAIN " + join)) {
      final StringBuilder plan = new StringBuilder();
      while (rows.hasNext())
        plan.append(rows.next().toJSON());
      assertThat(plan.toString()).contains("FETCH FROM INDEX pairs[name]");
    }
    assertThat(duringTheCommitOf(List.of("DELETE FROM pairs WHERE name = 'a'", "INSERT INTO pairs VALUES ('z', 'k', 0)",
        "INSERT INTO pairs VALUES ('a', 'k', 20)"), join)).containsExactly(20);
  }

  /** The column {@code n} of the rows that a statement returns, run in a transaction of its own that is not run again. */
  private List<Object> run(final String statement) {
    final List<Object> values = new ArrayList<>();
    database.begin();
    try {
      try (final ResultSet rows = database.command("postgresql", statement)) {
        while (rows.hasNext())
          values.add(rows.next().getProperty("n"));
      }
      database.commit();
    } finally {
      if (database.isTransactionActive())
        database.rollback();
    }
    return values;
  }

  private List<String> table() {
    final List<String> table = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", "SELECT name, n FROM tally ORDER BY name")) {
      while (rows.hasNext()) {
        final var row = rows.next();
        table.add(row.getProperty("name") + "=" + row.getProperty("n"));
      }
    }
    return table;
  }

  /**
   * Commits {@code theirs} as one transaction and runs {@code mine} on a third thread while half of the pages of that commit
   * are visible. A statement that waits for the commit to end is let go after a second.
   */
  private List<Object> duringTheCommitOf(final List<String> theirs, final String mine) throws Exception {
    final ExecutorService other = Executors.newSingleThreadExecutor();
    final ExecutorService reader = Executors.newSingleThreadExecutor();
    final AtomicReference<Thread> committer = new AtomicReference<>();
    final AtomicReference<Future<List<Object>>> answer = new AtomicReference<>();
    try {
      PublicationPause.midway(() -> {
        if (Thread.currentThread() != committer.get() || answer.get() != null)
          return;
        answer.set(reader.submit(() -> run(mine)));
        try {
          answer.get().get(1, TimeUnit.SECONDS);
        } catch (final TimeoutException | ExecutionException waitsOrFails) {
          // a statement that waits ends after the commit, and the error of one that failed is thrown below
        } catch (final InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      other.submit(() -> {
        committer.set(Thread.currentThread());
        database.transaction(() -> {
          for (final String statement : theirs)
            try (final ResultSet rows = database.command("postgresql", statement)) {
              while (rows.hasNext())
                rows.next();
            }
        });
      }).get(30, TimeUnit.SECONDS);
      assertThat(answer.get()).as("the statement ran while the commit was half visible").isNotNull();
      return answer.get().get(30, TimeUnit.SECONDS);
    } finally {
      PublicationPause.clear();
      reader.shutdownNow();
      other.shutdownNow();
    }
  }
}
