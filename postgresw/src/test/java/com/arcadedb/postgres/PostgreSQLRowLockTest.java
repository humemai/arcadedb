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
package com.arcadedb.postgres;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.security.ServerSecurity;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code SELECT ... FOR UPDATE} of the {@code postgresql} language (fork issue #854): the lock lasts until the transaction ends, a
 * plain {@code UPDATE} and {@code DELETE} wait for it, and what waited reads the committed row. The answers are those of
 * PostgreSQL 18. No assertion depends on how long a statement waits: whether it waits at all is asked with {@code lock_timeout}.
 */
class PostgreSQLRowLockTest extends PostgresWireProtocolTestBase {
  private static final String LOCK = "SELECT n FROM t WHERE id = 1 FOR UPDATE";

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Override
  protected void populateDatabase() {
  }

  /** Sends a statement that has to wait for a lock, and answers once its thread of the server waits. */
  private static Future<String> waits(final ExecutorService thread, final Connection connection, final String sql) throws Exception {
    final Future<String> sent = thread.submit(() -> run(connection, sql));
    while (Thread.getAllStackTraces().values().stream().flatMap(Arrays::stream).noneMatch(
        frame -> frame.getClassName().equals(PostgresAdvisoryLocks.class.getName()) && frame.getMethodName().equals("await"))) {
      assertThat(sent.isDone()).as("ended without a wait: " + sql).isFalse();
      Thread.sleep(5);
    }
    return sent;
  }

  @Test
  void otherSessionsCannotLockOrWriteALockedRow() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "BEGIN");
      assertThat(run(a, LOCK)).isEqualTo("1");
      run(b, "SET lock_timeout = '200ms'");
      assertThat(run(b, LOCK)).isEqualTo("55P03");
      assertThat(run(b, "UPDATE t SET n = 5 WHERE id = 1")).isEqualTo("55P03");
      assertThat(run(b, "DELETE FROM t WHERE id = 1")).isEqualTo("55P03");
      assertThat(run(b, "UPDATE t SET n = 5 WHERE id = 2")).as("another row of the page").isEqualTo("ok");
      assertThat(run(b, "SELECT n FROM t WHERE id = 1")).as("a read takes no lock").isEqualTo("1");
      run(a, "COMMIT");
      assertThat(run(b, LOCK)).isEqualTo("1");
    }
  }

  @Test
  void whatWaitedReadsTheCommittedRowOnAPageItHadWrittenTo() throws Exception {
    final ExecutorService thread = Executors.newSingleThreadExecutor();
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(b, "BEGIN");
      run(b, "UPDATE t SET n = 5 WHERE id = 2");
      // an insert is on its page at once, so from here on this session reads the page as it is now: enough of them for every bucket
      assertThat(run(b, "INSERT INTO t SELECT i, i FROM generate_series(101, 164) AS i")).isEqualTo("ok");
      run(a, "BEGIN");
      run(a, LOCK);
      final Future<String> waiting = waits(thread, b, LOCK);
      run(a, "UPDATE t SET n = 11 WHERE id = 1");
      run(a, "COMMIT");
      assertThat(waiting.get(60, TimeUnit.SECONDS)).isEqualTo("11");
      assertThat(run(b, "UPDATE t SET n = n + 1 WHERE id = 1")).isEqualTo("ok");
      assertThat(run(b, "COMMIT")).isEqualTo("ok");
      assertThat(run(a, "SELECT n FROM t WHERE id < 4 ORDER BY id")).isEqualTo("12,5,1");
      assertThat(run(a, "SELECT count(*) FROM t")).isEqualTo("67");
    } finally {
      thread.shutdownNow();
    }
  }

  /** In a block, where nothing runs a statement again after a 40001: each waits, and then writes to the committed row. */
  @Test
  void everyWriteWaitsAndGoesOnWithTheCommittedRow() throws Exception {
    final ExecutorService thread = Executors.newSingleThreadExecutor();
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "CREATE TABLE s (id int PRIMARY KEY, n int)");
      run(a, "INSERT INTO s VALUES (1, 100), (4, 100)");
      final String upsert = "INSERT INTO t VALUES (1, 7) ON CONFLICT (id) DO UPDATE SET n = t.n + 100";
      for (final String[] c : new String[][] { //
          { "UPDATE t SET n = 10 WHERE id = 1", "UPDATE t SET n = t.n + s.n FROM s WHERE t.id = s.id", "110,1,1" }, //
          { "UPDATE t SET n = 10 WHERE id = 1", "UPDATE t SET n = t.n + s.n FROM s WHERE t.id = s.id AND t.n < 5", "10,1,1" }, //
          { "UPDATE t SET n = 10 WHERE id = 1", "DELETE FROM t USING s WHERE t.id = s.id AND t.n < 5", "10,1,1" }, //
          { "DELETE FROM t WHERE id = 1", "DELETE FROM t USING s WHERE t.id = s.id", "1,1" }, //
          { "UPDATE t SET n = 10 WHERE id = 1", "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED AND t.n < 5 THEN DELETE"
              + " WHEN MATCHED THEN UPDATE SET n = t.n + s.n", "110,1,1" }, //
          { "UPDATE t SET n = 10 WHERE id = 1", upsert, "110,1,1" }, //
          { "DELETE FROM t WHERE id = 1", upsert, "7,1,1" } }) {
        run(a, "DELETE FROM t");
        run(a, "INSERT INTO t VALUES (1, 1), (2, 1), (3, 1)");
        run(a, "BEGIN");
        assertThat(run(a, c[0])).isEqualTo("ok");
        run(b, "BEGIN");
        final Future<String> waiting = waits(thread, b, c[1]);
        assertThat(run(a, "COMMIT")).as(c[1]).isEqualTo("ok");
        assertThat(waiting.get(60, TimeUnit.SECONDS)).as(c[1]).isEqualTo("ok");
        assertThat(run(b, "COMMIT")).as(c[1]).isEqualTo("ok");
        assertThat(run(a, "SELECT n FROM t ORDER BY id")).as(c[1]).isEqualTo(c[2]);
      }
    } finally {
      thread.shutdownNow();
    }
  }

  @Test
  void aLockOfAJoinIsOneOfTheTablesThatItNames() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "CREATE TABLE item (id int PRIMARY KEY, tid int)");
      run(a, "INSERT INTO item VALUES (10, 1), (20, 2), (21, 2)");
      run(b, "SET lock_timeout = '200ms'");
      final String join = "SELECT i.id FROM t JOIN item AS i ON i.tid = t.id ";
      run(a, "BEGIN");
      assertThat(run(a, join + "WHERE t.id = 1 FOR UPDATE")).isEqualTo("10");
      assertThat(run(a, join + "WHERE t.id = 2 ORDER BY i.id FOR UPDATE OF t FOR KEY SHARE OF i")).isEqualTo("20,21");
      assertThat(run(b, "UPDATE t SET n = 5 WHERE id = 1")).isEqualTo("55P03");
      assertThat(run(b, "UPDATE item SET tid = tid WHERE id = 10")).isEqualTo("55P03");
      assertThat(run(b, "UPDATE t SET n = 5 WHERE id = 2")).isEqualTo("55P03");
      assertThat(run(b, "UPDATE item SET tid = tid WHERE id = 20")).isEqualTo("ok");
      assertThat(run(b, join + "ORDER BY i.id LIMIT 1 FOR SHARE OF i SKIP LOCKED")).isEqualTo("20");
      assertThat(run(b, join + "FOR UPDATE SKIP LOCKED")).isEmpty();
      assertThat(run(b, "SELECT x.id FROM t AS x, t AS y WHERE x.id = 3 AND y.id = 1 FOR UPDATE OF x")).isEqualTo("3");
      run(a, "COMMIT");
    }
  }

  @Test
  void anAbortedBlockLetsItsLocksGo() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "BEGIN");
      run(a, LOCK);
      assertThat(run(a, "SELECT 1 / 0")).isEqualTo("22012");
      run(b, "SET lock_timeout = '200ms'");
      assertThat(run(b, LOCK)).isEqualTo("1");
    }
  }

  /** More sessions than query slots: a waiting statement gives its slot back, or the holder could not go on. */
  @Test
  void noAdditionIsLostAndNoneFails() throws Exception {
    final int before = GlobalConfiguration.QUERY_MAX_CONCURRENT.getValueAsInteger();
    GlobalConfiguration.QUERY_MAX_CONCURRENT.setValue(2);
    final ExecutorService threads = Executors.newFixedThreadPool(8);
    try (final Connection setup = open()) {
      table(setup);
      final List<Future<?>> sessions = new ArrayList<>();
      for (int s = 0; s < 8; s++)
        sessions.add(threads.submit(() -> {
          try (final Connection c = open()) {
            for (int i = 0; i < 10; i++) {
              assertThat(run(c, "BEGIN")).isEqualTo("ok");
              final int n = Integer.parseInt(run(c, LOCK));
              assertThat(run(c, "UPDATE t SET n = " + (n + 1) + " WHERE id = 1")).isEqualTo("ok");
              assertThat(run(c, "COMMIT")).isEqualTo("ok");
            }
          }
          return null;
        }));
      for (final Future<?> session : sessions)
        session.get(120, TimeUnit.SECONDS);
      assertThat(run(setup, "SELECT n FROM t WHERE id = 1")).isEqualTo("81");
    } finally {
      threads.shutdownNow();
      GlobalConfiguration.QUERY_MAX_CONCURRENT.setValue(before);
    }
  }

  /** The queue of jobs: every worker takes the first job that no other one has, and no job is done twice or left. */
  @Test
  void manyWorkersTakeEachJobOnce() throws Exception {
    final int workers = 8;
    final int jobs = 80;
    final ExecutorService threads = Executors.newFixedThreadPool(workers);
    try (final Connection setup = open()) {
      run(setup, "CREATE TABLE job (id int PRIMARY KEY, state text, taken int)");
      run(setup, "INSERT INTO job SELECT i, 'new', 0 FROM generate_series(1, " + jobs + ") AS i");
      final List<Future<List<String>>> sessions = new ArrayList<>();
      for (int w = 0; w < workers; w++)
        sessions.add(threads.submit(() -> {
          final List<String> done = new ArrayList<>();
          try (final Connection c = open()) {
            // a skipped row is not waited for, so nothing here waits
            run(c, "SET lock_timeout = '1ms'");
            while (true) {
              assertThat(run(c, "BEGIN")).isEqualTo("ok");
              final String id = run(c, "SELECT id FROM job WHERE state = 'new' ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED");
              if (!id.isEmpty()) {
                assertThat(run(c, "UPDATE job SET state = 'done', taken = taken + 1 WHERE id = " + id)).as("job " + id).isEqualTo("ok");
                done.add(id);
              }
              assertThat(run(c, "COMMIT")).isEqualTo("ok");
              if (id.isEmpty())
                return done;
            }
          }
        }));
      final List<String> done = new ArrayList<>();
      for (final Future<List<String>> session : sessions)
        done.addAll(session.get(120, TimeUnit.SECONDS));
      assertThat(done).hasSize(jobs).doesNotHaveDuplicates();
      assertThat(run(setup, "SELECT count(*) FROM job WHERE state = 'done' AND taken = 1")).isEqualTo("" + jobs);
    } finally {
      threads.shutdownNow();
    }
  }

  /** The queue in one statement, with each form of it: no job is done twice or left, and no statement fails. */
  @Test
  void manyWorkersTakeEachJobOnceInOneStatement() throws Exception {
    final int workers = 8;
    final int jobs = 80;
    final String free = "SELECT id FROM job WHERE state = 'new' ORDER BY id LIMIT ";
    final String take = "UPDATE job SET state = 'done', taken = taken + 1 ";
    final ExecutorService threads = Executors.newFixedThreadPool(workers);
    try (final Connection setup = open()) {
      run(setup, "CREATE TABLE job (id int PRIMARY KEY, state text, taken int)");
      for (final String statement : List.of(take + "WHERE id = (" + free + "1 FOR UPDATE SKIP LOCKED) RETURNING id",
          take + "WHERE id IN (" + free + "3 FOR UPDATE SKIP LOCKED) RETURNING id",
          take + "WHERE id = ANY(ARRAY(" + free + "3 FOR UPDATE SKIP LOCKED)) RETURNING id",
          "DELETE FROM job WHERE id = ANY(ARRAY(" + free + "2 FOR UPDATE SKIP LOCKED)::int[]) RETURNING id",
          "WITH next AS (" + free + "1 FOR UPDATE SKIP LOCKED) " + take + "FROM next WHERE job.id = next.id RETURNING job.id")) {
        run(setup, "DELETE FROM job");
        run(setup, "INSERT INTO job SELECT i, 'new', 0 FROM generate_series(1, " + jobs + ") AS i");
        final List<Future<List<String>>> sessions = new ArrayList<>();
        for (int w = 0; w < workers; w++)
          sessions.add(threads.submit(() -> {
            final List<String> done = new ArrayList<>();
            try (final Connection c = open()) {
              // in a block, where the server does not run a statement again after a 40001
              while (true) {
                assertThat(run(c, "BEGIN")).isEqualTo("ok");
                final String ids = run(c, statement);
                assertThat(run(c, "COMMIT")).as(statement).isEqualTo("ok");
                if (ids.isEmpty())
                  return done;
                done.addAll(List.of(ids.split(",")));
              }
            }
          }));
        final List<String> done = new ArrayList<>();
        for (final Future<List<String>> session : sessions)
          done.addAll(session.get(120, TimeUnit.SECONDS));
        assertThat(done).as(statement).hasSize(jobs).doesNotHaveDuplicates();
        assertThat(run(setup, "SELECT count(*) FROM job WHERE state = 'done' AND taken = 1")).as(statement)
            .isEqualTo(statement.startsWith("DELETE") ? "0" : "" + jobs);
        assertThat(run(setup, "SELECT count(*) FROM job WHERE state = 'new'")).as(statement).isEqualTo("0");
      }
    } finally {
      threads.shutdownNow();
    }
  }

  @Test
  void aSubqueryThatLocksDoesNotRunWhenAParameterIsFalse() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "BEGIN");
      try (final PreparedStatement update = a.prepareStatement(
          "UPDATE t SET n = 5 WHERE ?::boolean AND id = (SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)")) {
        update.setBoolean(1, false);
        assertThat(update.executeUpdate()).isZero();
        assertThat(run(b, "SELECT id FROM t ORDER BY id FOR UPDATE SKIP LOCKED")).isEqualTo("1,2,3");
        update.setBoolean(1, true);
        assertThat(update.executeUpdate()).isEqualTo(1);
        assertThat(run(b, "SELECT id FROM t ORDER BY id FOR UPDATE SKIP LOCKED")).isEqualTo("2,3");
      }
      run(a, "COMMIT");
    }
  }

  /** The write waits for its row and looks for its rows again: the subquery keeps the row that it took, and takes no other one. */
  @Test
  void aSubqueryThatLocksRunsOnceWhenTheWriteLooksAgain() throws Exception {
    final ExecutorService thread = Executors.newSingleThreadExecutor();
    try (final Connection a = open(); final Connection b = open(); final Connection c = open()) {
      table(a);
      run(a, "CREATE TABLE item (id int PRIMARY KEY, tid int)");
      run(a, "INSERT INTO item VALUES (10, 1), (20, 1), (30, 1)");
      run(a, "CREATE SEQUENCE runs");
      run(a, "BEGIN");
      assertThat(run(a, "UPDATE t SET n = 10 WHERE id = 1")).isEqualTo("ok");
      run(b, "BEGIN");
      final Future<String> waiting = waits(thread, b,
          "UPDATE t SET n = n + 1 WHERE id = (SELECT tid FROM item WHERE nextval('runs') > 0 ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)");
      assertThat(run(a, "COMMIT")).isEqualTo("ok");
      assertThat(waiting.get(60, TimeUnit.SECONDS)).isEqualTo("ok");
      assertThat(run(c, "SELECT id FROM item ORDER BY id FOR UPDATE SKIP LOCKED")).isEqualTo("20,30");
      assertThat(run(c, "SELECT nextval('runs')")).as("the subquery read the three items once").isEqualTo("4");
      assertThat(run(b, "COMMIT")).isEqualTo("ok");
      assertThat(run(c, "SELECT n FROM t WHERE id = 1")).isEqualTo("11");
    } finally {
      thread.shutdownNow();
    }
  }

  @Test
  void aRowThatIsLockedForItsKeyCanBeChangedButNotItsKey() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(b, "SET lock_timeout = '200ms'");
      run(a, "BEGIN");
      assertThat(run(a, "SELECT n FROM t WHERE id = 1 FOR KEY SHARE")).isEqualTo("1");
      assertThat(run(b, "UPDATE t SET n = 5 WHERE id = 1")).isEqualTo("ok");
      assertThat(run(b, "UPDATE t SET id = 9 WHERE id = 1")).isEqualTo("55P03");
      assertThat(run(b, "DELETE FROM t WHERE id = 1")).isEqualTo("55P03");
      assertThat(run(b, "SELECT n FROM t WHERE id = 1 FOR UPDATE NOWAIT")).isEqualTo("55P03");
      assertThat(run(b, "SELECT n FROM t WHERE id = 1 FOR SHARE NOWAIT")).isEqualTo("5");
      run(a, "UPDATE t SET n = 2 WHERE id = 2");
      assertThat(run(a, "COMMIT")).as("the change of the row is no conflict").isEqualTo("ok");
    }
  }

  /** More rows are held than the query is asked for at first, and the rows that OFFSET leaves out are locked too, as in PostgreSQL. */
  @Test
  void limitCountsTheRowsThatAreFree() throws Exception {
    try (final Connection a = open(); final Connection b = open(); final Connection c = open()) {
      table(a);
      run(a, "INSERT INTO t SELECT i, 1 FROM generate_series(4, 100) AS i");
      run(a, "BEGIN");
      run(a, "SELECT id FROM t WHERE id <= 90 FOR UPDATE");
      run(b, "BEGIN");
      assertThat(run(b, "SELECT id FROM t ORDER BY id LIMIT 2 OFFSET 1 FOR UPDATE SKIP LOCKED")).isEqualTo("92,93");
      assertThat(run(c, "SELECT id FROM t ORDER BY id LIMIT 3 FOR UPDATE SKIP LOCKED")).isEqualTo("94,95,96");
      assertThat(run(c, "SELECT id FROM t WHERE id > 88 ORDER BY id OFFSET 5 FOR UPDATE SKIP LOCKED")).isEqualTo("99,100");
      assertThat(run(c, "SELECT count(*) FROM (SELECT 1) AS x")).isEqualTo("1");
      assertThat(run(c, "SELECT id FROM t WHERE id < 90 LIMIT 5 FOR UPDATE SKIP LOCKED")).isEmpty();
      assertThat(run(c, "SELECT id FROM t LIMIT 0 FOR UPDATE SKIP LOCKED")).isEmpty();
    }
  }

  @Test
  void whatWaitedLooksForItsRowsAgain() throws Exception {
    final ExecutorService thread = Executors.newSingleThreadExecutor();
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "UPDATE t SET n = id");
      // the first row leaves the condition, the order, and the table while the other session waits for it
      for (final String[] change : new String[][] { //
          { "UPDATE t SET n = 100 WHERE id = 1", "SELECT id FROM t ORDER BY n LIMIT 1 FOR UPDATE", "2" }, //
          { "UPDATE t SET n = 102 WHERE id = 2", "SELECT id FROM t WHERE n < 50 FOR UPDATE", "3" }, //
          { "DELETE FROM t WHERE id = 3", "SELECT id FROM t WHERE id = 3 FOR UPDATE", "" }, //
          { "UPDATE t SET n = 1 WHERE id = 1", "UPDATE t SET n = n + 1 WHERE n = 100 RETURNING id", "" }, //
          { "UPDATE t SET n = 3 WHERE id = 2", "DELETE FROM t WHERE n = 102 RETURNING id", "" } }) {
        run(a, "BEGIN");
        run(a, "SELECT id FROM t ORDER BY id FOR UPDATE");
        final Future<String> waiting = waits(thread, b, change[1]);
        assertThat(run(a, change[0])).isEqualTo("ok");
        assertThat(run(a, "COMMIT")).isEqualTo("ok");
        assertThat(waiting.get(60, TimeUnit.SECONDS)).as(change[1]).isEqualTo(change[2]);
      }
      assertThat(run(a, "SELECT id FROM t ORDER BY id")).isEqualTo("1,2");
    } finally {
      thread.shutdownNow();
    }
  }

  @Test
  void aWriterThatTakesNoLockMakesTheCommitFail() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "BEGIN");
      assertThat(run(a, LOCK)).isEqualTo("1");
      assertThat(run(b, "{sql}UPDATE t SET n = 9 WHERE id = 1")).isEqualTo("ok");
      run(a, "UPDATE t SET n = 2 WHERE id = 1");
      assertThat(run(a, "COMMIT")).isEqualTo("40001");
      assertThat(run(a, "SELECT n FROM t WHERE id = 1")).isEqualTo("9");
    }
  }

  @Test
  void twoSessionsThatWaitForEachOtherAreADeadlock() throws Exception {
    final ExecutorService thread = Executors.newSingleThreadExecutor();
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      // only so that a lock that is not taken fails the test and does not hang it: the deadlock is found long before
      run(a, "SET lock_timeout = '60s'");
      run(b, "SET lock_timeout = '60s'");
      run(a, "BEGIN");
      run(b, "BEGIN");
      run(a, "SELECT n FROM t WHERE id = 1 FOR UPDATE");
      run(b, "UPDATE t SET n = 5 WHERE id = 2");
      final Future<String> first = thread.submit(() -> run(a, "SELECT n FROM t WHERE id = 2 FOR UPDATE"));
      final String second = run(b, "SELECT n FROM t WHERE id = 1 FOR UPDATE");
      // one of them fails and lets its locks go, so the other goes on: b had written nothing that was committed
      assertThat(List.of(first.get(120, TimeUnit.SECONDS), second)).containsExactlyInAnyOrder("40P01", "1");
      run(a, "ROLLBACK");
      run(b, "ROLLBACK");
    } finally {
      thread.shutdownNow();
    }
  }

  /** Past the limit a write takes no lock, so it does not wait for the session that holds one: that session's commit fails. */
  @Test
  void aBulkWriteGoesOnPastTheLimit() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      run(a, "CREATE TABLE bulk (id int PRIMARY KEY, n int)");
      run(a, "INSERT INTO bulk SELECT i, 0 FROM generate_series(1, " + (AdvisoryLocks.MAX_ROW_LOCKS + 1) + ") AS i");
      final String last = "WHERE id = " + (AdvisoryLocks.MAX_ROW_LOCKS + 1);
      run(b, "BEGIN");
      assertThat(run(b, "SELECT n FROM bulk " + last + " FOR UPDATE")).isEqualTo("0");

      run(a, "SET lock_timeout = '200ms'");
      run(a, "BEGIN");
      assertThat(run(a, "UPDATE bulk SET n = 1 WHERE id <= " + AdvisoryLocks.MAX_ROW_LOCKS)).isEqualTo("ok");
      assertThat(run(a, "UPDATE bulk SET n = 1 " + last)).isEqualTo("ok");
      assertThat(run(a, "COMMIT")).isEqualTo("ok");

      assertThat(run(b, "UPDATE bulk SET n = 5 " + last)).isEqualTo("ok");
      assertThat(run(b, "COMMIT")).isEqualTo("40001");
      assertThat(run(b, "SELECT n FROM bulk " + last)).isEqualTo("1");

      assertThat(run(b, "SELECT id FROM bulk FOR UPDATE")).isEqualTo("53200");
      assertThat(run(a, "UPDATE bulk SET n = 2 " + last)).as("the statement that failed holds no lock").isEqualTo("ok");
    }
  }

  @Test
  void theColumnsAreDescribedWithoutALock() throws Exception {
    try (final Connection a = open(); final Connection b = open()) {
      table(a);
      run(a, "BEGIN");
      run(b, "SET lock_timeout = '200ms'");
      try (final PreparedStatement lock = a.prepareStatement("SELECT n, id FROM t WHERE id = ? FOR UPDATE")) {
        assertThat(lock.getMetaData().getColumnCount()).isEqualTo(2);
        assertThat(lock.getParameterMetaData().getParameterCount()).isEqualTo(1);
        assertThat(run(b, LOCK)).isEqualTo("1");
        for (int id = 1; id <= 2; id++) {
          lock.setInt(1, id);
          try (final ResultSet rows = lock.executeQuery()) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt("id")).isEqualTo(id);
          }
        }
      }
      assertThat(run(b, LOCK)).isEqualTo("55P03");
      run(a, "ROLLBACK");
    }
  }

  /** A lock makes the writers wait, so a user who may only read the table takes none. */
  @Test
  void aLockTakesTheRightToWrite() throws Exception {
    final ServerSecurity security = getServer(0).getSecurity();
    security.saveGroup(getDatabaseName(), "readers854", new JSONObject().put("access", new JSONArray()).put("resultSetLimit", -1)
        .put("readTimeout", -1).put("types", new JSONObject().put("*", new JSONObject().put("access", new JSONArray().put("readRecord")))));
    security.createUser(new JSONObject().put("name", "reader854").put("password", security.encodePassword("readerPassword854"))
        .put("databases", new JSONObject().put(getDatabaseName(), new JSONArray().put("readers854"))));
    try (final Connection a = open()) {
      table(a);
      try (final Connection reader = DriverManager.getConnection(getServerPostgresJdbcUrl() + "?options=-c%20arcadedb.language%3Dpostgresql",
          "reader854", "readerPassword854")) {
        run(reader, "BEGIN");
        assertThat(run(reader, "SELECT n FROM t WHERE id = 1")).isEqualTo("1");
        assertThat(run(reader, LOCK)).isEqualTo("42501");
      }
    } finally {
      security.dropUser("reader854");
      security.deleteGroup(getDatabaseName(), "readers854");
    }
  }

  @Test
  void whatCannotBeLockedIsRefused() throws Exception {
    try (final Connection a = open()) {
      table(a);
      run(a, "CREATE VIEW v AS SELECT id FROM t");
      run(a, "CREATE TABLE other (id int PRIMARY KEY)");
      for (final String statement : List.of("SELECT id FROM v FOR UPDATE",
          "SELECT x.id FROM t AS x LEFT JOIN t AS y ON x.id = y.id FOR UPDATE", "SELECT id FROM (SELECT id FROM t FOR UPDATE) AS s",
          "SELECT id FROM (SELECT id FROM t) AS s FOR UPDATE", "WITH s AS (SELECT 1) SELECT id FROM t FOR UPDATE",
          "SELECT oid FROM pg_catalog.pg_class FOR UPDATE", "SELECT i FROM generate_series(1, 2) AS i FOR UPDATE OF i",
          "SELECT t.id FROM t, (SELECT id FROM t) AS s FOR SHARE SKIP LOCKED",
          "INSERT INTO t SELECT id + 10 FROM t FOR UPDATE", "CREATE TABLE c AS SELECT id FROM t FOR UPDATE",
          "DECLARE c CURSOR WITH HOLD FOR SELECT id FROM t FOR UPDATE",
          // a subquery that can run for each row, or not at all
          "UPDATE t SET n = 1 WHERE id = (SELECT x.id FROM t AS x WHERE x.n = t.n LIMIT 1 FOR UPDATE)",
          "UPDATE t SET n = 1 WHERE id IN (SELECT x.id FROM t AS x WHERE x.n = t.n FOR UPDATE)",
          "UPDATE t SET n = 1 WHERE id = ANY(ARRAY(SELECT x.id FROM t AS x WHERE x.n = t.n FOR UPDATE))",
          "UPDATE t SET n = 1 WHERE id <> ALL(ARRAY(SELECT id FROM t FOR UPDATE))", "UPDATE t SET n = 1 WHERE id > ANY(ARRAY(SELECT id FROM t FOR UPDATE))",
          "UPDATE t SET n = 1 WHERE id = ANY(ARRAY(SELECT id FROM t FOR UPDATE) || 3)", "UPDATE t SET n = 1 WHERE ARRAY(SELECT id FROM t FOR UPDATE) = ARRAY[1]",
          "SELECT id FROM t WHERE id = ANY(ARRAY(SELECT id FROM t FOR UPDATE))",
          "UPDATE t SET n = 1 WHERE id NOT IN (SELECT id FROM t FOR UPDATE)", "UPDATE t SET n = 1 WHERE id > (SELECT id FROM t LIMIT 1 FOR UPDATE)",
          "UPDATE t SET n = 1 WHERE n = 2 OR id = (SELECT id FROM t LIMIT 1 FOR UPDATE)", "DELETE FROM t WHERE EXISTS (SELECT 1 FROM t FOR UPDATE)",
          "UPDATE t SET n = (SELECT id FROM t LIMIT 1 FOR UPDATE)", "DELETE FROM t WHERE id = (SELECT id FROM t FOR UPDATE) + 1",
          "DELETE FROM t WHERE id IN (SELECT id FROM t FOR UPDATE UNION SELECT 1)", "DELETE FROM t WHERE id IN ((SELECT id FROM t FOR UPDATE) LIMIT 1)",
          "UPDATE t SET n = 1 FROM v WHERE t.id = v.id AND t.id = (SELECT id FROM t LIMIT 1 FOR UPDATE)",
          "SELECT id FROM t WHERE id = (SELECT id FROM t LIMIT 1 FOR UPDATE)", "SELECT (SELECT id FROM t LIMIT 1 FOR UPDATE)",
          "CREATE VIEW w AS SELECT id FROM t FOR UPDATE", "CREATE VIEW w AS WITH s AS (SELECT id FROM t FOR UPDATE) SELECT id FROM s",
          "WITH RECURSIVE s AS (SELECT id FROM t FOR UPDATE) SELECT id FROM s",
          "WITH s AS (WITH r AS (SELECT id FROM t FOR UPDATE) SELECT id FROM r) SELECT id FROM s",
          "WITH s AS (SELECT id FROM t WHERE id = (SELECT id FROM t LIMIT 1 FOR UPDATE)) SELECT id FROM s",
          "WITH s AS (UPDATE t SET n = 1 WHERE id = (SELECT id FROM t LIMIT 1 FOR UPDATE) RETURNING id) SELECT id FROM s",
          "WITH s AS (INSERT INTO t VALUES (9, 9) RETURNING id), r AS (SELECT o.id FROM other AS o JOIN s ON s.id = o.id FOR UPDATE OF o)"
              + " SELECT id FROM r", "SELECT id FROM (WITH s AS (SELECT id FROM t FOR UPDATE) SELECT id FROM s) AS x"))
        assertThat(run(a, statement)).as(statement).isEqualTo("0A000");
    }
    try (final Connection a = open()) {
      run(a, "BEGIN READ ONLY");
      assertThat(run(a, LOCK)).as("in a read-only transaction").isEqualTo("25006");
    }
    try (final Connection a = open()) {
      run(a, "BEGIN READ ONLY");
      assertThat(run(a, "EXPLAIN " + LOCK)).as("an EXPLAIN locks nothing").contains("LOCK ROWS FOR UPDATE");
      assertThat(run(a, "WITH s AS (" + LOCK + ") SELECT n FROM s")).as("in a read-only transaction").isEqualTo("25006");
    }
    // the lock table belongs to the connections of the protocol
    final Database database = getServerDatabase(0, getDatabaseName());
    assertThatThrownBy(() -> database.query("postgresql", LOCK)).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("only a connection over the PostgreSQL protocol has");
    assertThatThrownBy(() -> database.command("postgresql", "UPDATE t SET n = 5 WHERE n = (" + LOCK + ")"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("only a connection over the PostgreSQL protocol has");
  }

  private static void table(final Connection c) {
    assertThat(run(c, "CREATE TABLE t (id int PRIMARY KEY, n int)")).isEqualTo("ok");
    assertThat(run(c, "INSERT INTO t VALUES (1, 1), (2, 1), (3, 1)")).isEqualTo("ok");
  }

  private Connection open() throws SQLException {
    return DriverManager.getConnection(getServerPostgresJdbcUrl() + "?options=-c%20arcadedb.language%3Dpostgresql", "root",
        DEFAULT_PASSWORD_FOR_TESTS);
  }

  /** The first column of the rows, {@code ok}, or the SQLSTATE. */
  private static String run(final Connection c, final String sql) {
    try (final Statement statement = c.createStatement()) {
      if (!statement.execute(sql))
        return "ok";
      final List<String> values = new ArrayList<>();
      try (final ResultSet rows = statement.getResultSet()) {
        while (rows.next())
          values.add(rows.getString(1));
      }
      return String.join(",", values);
    } catch (final SQLException e) {
      return e.getSQLState();
    }
  }
}
