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
import com.arcadedb.event.AfterRecordCreateListener;
import com.arcadedb.event.AfterRecordDeleteListener;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.event.AfterRecordUpdateListener;
import com.arcadedb.exception.QueryTerminatedException;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.query.RunningQuery;
import com.arcadedb.query.RunningQueryRegistry;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.CommandTimeoutOverride;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A statement stops when its time is over and when it is cancelled, whatever it is doing, and leaves nothing behind (fork issue #875).
 * The statements that have a time need far more than they get, on any machine; those that are cancelled are cancelled before they begin,
 * or by the record that they write.
 */
// ends a run against code that does not stop
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class StatementTimeoutTest extends TestHelper {
  private static final int ROWS = 3_000;

  private final RunningQueryRegistry registry = new RunningQueryRegistry();

  @Override
  protected void beginTest() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, s text)");
    run("INSERT INTO t SELECT x, x % 7, 'row ' || x FROM generate_series(1, " + ROWS + ") x");
    // a table whose rows are deleted one by one when it is dropped, as they are links
    run("CREATE TABLE v (id int PRIMARY KEY)");
    run("INSERT INTO v SELECT x FROM generate_series(1, 200) x");
    run("CREATE TABLE w (source_id int REFERENCES v (id), target_id int REFERENCES v (id), PRIMARY KEY (source_id, target_id))");
    run("INSERT INTO w SELECT x, x FROM generate_series(1, 200) x");
  }

  @AfterEach
  void noTimeout() {
    CommandTimeoutOverride.clear();
    database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 0L);
  }

  private List<Map<String, Object>> run(final String sql) {
    final List<Map<String, Object>> rows = new ArrayList<>();
    try (final ResultSet answer = database.command("postgresql", sql)) {
      while (answer.hasNext())
        rows.add(answer.next().toMap());
    }
    return rows;
  }

  private void assertStopped(final String sql, final String message, final Class<? extends Exception> cause) {
    assertThatThrownBy(() -> run(sql)).as(sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getMessage()).as(sql).isEqualTo(message);
      assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("57014");
      // what tells the servers the kind of the error
      assertThat(e).hasRootCauseInstanceOf(cause);
    });
  }

  private RunningQuery open() {
    return registry.open(database.getName(), "root", "test", null, null, RunningQuery.Client.NONE);
  }

  private void assertCancelled(final String sql) {
    try (final RunningQuery running = open(); final RunningQuery.Binding ignored = running.bind()) {
      running.terminate("root");
      assertStopped(sql, "canceling statement due to user request", QueryTerminatedException.class);
    }
  }

  /** The rows and the definitions of the tables. */
  private Map<String, Object> state() {
    final Map<String, Object> state = new TreeMap<>();
    state.put("tables", run("SELECT table_name, column_name, data_type, is_nullable FROM information_schema.columns "
        + "WHERE table_schema = 'public' ORDER BY 1, 2"));
    state.put("constraints", run("SELECT table_name, constraint_name, constraint_type FROM information_schema.table_constraints "
        + "WHERE table_schema = 'public' ORDER BY 1, 2"));
    state.put("t", run("SELECT * FROM t ORDER BY id"));
    state.put("w", run("SELECT count(*), sum(source_id) FROM w JOIN v ON v.id = target_id"));
    state.put("indexes", indexes("t"));
    return state;
  }

  private List<String> indexes(final String table) {
    return database.getSchema().getType(table).getAllIndexes(false).stream()
        .map(index -> index.getPropertyNames() + " " + index.isUnique()).sorted().toList();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      // the rows of a function, a nested loop, and the pairs of a hash join with one key
      "SELECT count(*) FROM generate_series(1, 1000000000000)",
      "SELECT count(*) FROM generate_series(1, 100000) x, generate_series(1, 100000) y WHERE (x + y) % 7 = 3",
      "SELECT count(*) FROM generate_series(1, 100000) x JOIN generate_series(1, 100000) y ON x % 2 = y % 2 AND x + y < 0",
      "SELECT count(*) FROM generate_series(1, 100000) x LEFT JOIN generate_series(1, 100000) y ON x % 2 = y % 2 AND x + y < 0",
      "SELECT count(*) FROM generate_series(1, 100000) x FULL JOIN generate_series(1, 100000) y ON x % 2 = y % 2 AND x + y < 0",
      "SELECT count(*) FROM generate_series(1, 1000000) x, LATERAL generate_series(1, x) y WHERE y < 0",
      // a table read for each row, and one that a subquery reads
      "SELECT count(*) FROM t a, t b, t c WHERE a.a + b.a + c.a < 0",
      "SELECT count(*) FROM generate_series(1, 1000000) x WHERE EXISTS (SELECT 1 FROM t WHERE t.a + x < 0)",
      "SELECT count(*) FROM generate_series(1, 100000) x WHERE EXISTS (SELECT 1 FROM generate_series(1, 100000) y "
          + "WHERE y % 2 = x % 2 AND x + y < 0)",
      // the frames of a window, and rounds of a recursion
      "SELECT sum(n) FROM (SELECT count(*) OVER (ORDER BY x ROWS BETWEEN 50000 PRECEDING AND 50000 FOLLOWING) n "
          + "FROM generate_series(1, 100000) x) w",
      "WITH RECURSIVE r(n) AS (SELECT 1 UNION SELECT (n + 1) % 10000 FROM r, generate_series(1, 100000) x) SELECT count(*) FROM r",
      // writes
      "INSERT INTO t SELECT -x - y * 100000 FROM generate_series(1, 100000) x, generate_series(1, 100000) y WHERE (x + y) % 7 < 0",
      "UPDATE t SET a = 1 FROM generate_series(1, 100000) x WHERE t.a + x < 0",
      "DELETE FROM t WHERE (SELECT count(*) FROM generate_series(1, 1000000000) x WHERE x + t.a < 0) > 0",
      "CREATE TABLE u AS SELECT x FROM generate_series(1, 1000000000000) x WHERE x < 0" })
  void theTimeOfAStatementEndsIt(final String sql) {
    final Map<String, Object> before = state();
    database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 100L);
    assertStopped(sql, "canceling statement due to statement timeout (arcadedb.command.timeout is 100 ms)", TimeoutException.class);
    // the statement_timeout of a session, which a server gives the thread, comes before it
    CommandTimeoutOverride.set(50);
    assertStopped(sql, "canceling statement due to statement timeout", TimeoutException.class);
    noTimeout();
    assertThat(state()).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "SELECT * FROM t WHERE a < 0",
      "SELECT * FROM t WHERE id > 10 ORDER BY s",
      "SELECT DISTINCT a FROM t",
      "SELECT a, count(*) FROM t GROUP BY a",
      "SELECT * FROM t a JOIN t b ON a.id = b.id",
      "SELECT x FROM generate_series(1, 1000) x",
      "SELECT row_number() OVER (ORDER BY s) FROM t",
      "DECLARE c CURSOR WITH HOLD FOR SELECT * FROM t",
      "INSERT INTO t SELECT -id FROM t",
      "UPDATE t SET a = a + 1",
      "DELETE FROM t",
      "TRUNCATE t",
      "DROP TABLE v, w",
      "MERGE INTO t USING generate_series(1, 5000) x ON t.id = x WHEN MATCHED THEN UPDATE SET a = 0 "
          + "WHEN NOT MATCHED THEN INSERT (id) VALUES (x)",
      "CREATE TABLE u AS SELECT * FROM t",
      "CREATE INDEX i ON t (a)",
      "CREATE UNIQUE INDEX i ON t (s)",
      "ALTER TABLE t ADD CONSTRAINT k UNIQUE (s)",
      "ALTER TABLE t ADD CONSTRAINT k CHECK (a >= 0)",
      "ALTER TABLE t ADD COLUMN b int DEFAULT 5",
      "ALTER TABLE t ALTER COLUMN a SET NOT NULL",
      "ALTER TABLE t ALTER COLUMN a TYPE text",
      "ALTER TABLE t RENAME COLUMN a TO b",
      "ALTER TABLE t DROP COLUMN a" })
  void aCancelledStatementChangesNothing(final String sql) {
    final Map<String, Object> before = state();
    if (!sql.startsWith("DECLARE")) {
      assertCancelled(sql);
      assertThat(state()).isEqualTo(before);
    }
    // the language makes no index of a table that was there before a block in it, and drops no link table in one
    if (sql.contains(" INDEX ") || sql.startsWith("DROP")) {
      run(sql);
      return;
    }
    // in a block, which is aborted until it ends
    run("BEGIN");
    assertCancelled(sql);
    assertThatThrownBy(() -> run("SELECT 1")).satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("25P02"));
    run("ROLLBACK");
    assertThat(state()).isEqualTo(before);
    // the statement itself is a good one
    run("BEGIN");
    run(sql);
    run("ROLLBACK");
    assertThat(state()).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "INSERT INTO t SELECT -id FROM t",
      "INSERT INTO t SELECT id, 1 FROM t ON CONFLICT (id) DO UPDATE SET a = excluded.a",
      "UPDATE t SET a = 1",
      "UPDATE t SET a = 1 FROM t u WHERE u.id = t.id",
      "DELETE FROM t",
      "DELETE FROM t USING t u WHERE u.id = t.id",
      "TRUNCATE t",
      "MERGE INTO t USING t u ON t.id = u.id WHEN MATCHED THEN UPDATE SET a = 0",
      "MERGE INTO t USING generate_series(5000, 9000) x ON t.id = x WHEN NOT MATCHED THEN INSERT (id) VALUES (x)",
      "CREATE TABLE u AS SELECT * FROM t",
      "ALTER TABLE t ADD COLUMN b int DEFAULT 5",
      "ALTER TABLE t ALTER COLUMN a TYPE text",
      "ALTER TABLE t RENAME COLUMN a TO b",
      "ALTER TABLE t DROP COLUMN a" })
  void aCancelStopsTheWritesThatHaveBegun(final String sql) {
    final Map<String, Object> before = state();
    cancelOnceItWrites(sql);
    assertThat(state()).isEqualTo(before);
  }

  private void cancelOnceItWrites(final String sql) {
    cancelOnceItWrites(sql, ROWS / 2);
  }

  private void cancelOnceItWrites(final String sql, final int most) {
    final AtomicInteger written = new AtomicInteger();
    try (final RunningQuery running = open(); final RunningQuery.Binding ignored = running.bind()) {
      final Runnable one = () -> {
        written.incrementAndGet();
        running.terminate("root");
      };
      final AfterRecordCreateListener created = record -> one.run();
      final AfterRecordUpdateListener updated = record -> one.run();
      final AfterRecordDeleteListener deleted = record -> one.run();
      database.getEvents().registerListener(created).registerListener(updated).registerListener(deleted);
      try {
        assertStopped(sql, "canceling statement due to user request", QueryTerminatedException.class);
      } finally {
        database.getEvents().unregisterListener(created).unregisterListener(updated).unregisterListener(deleted);
      }
    }
    assertThat(written.get()).as("records written after the cancel").isPositive().isLessThan(most);
  }

  /** An index that the statement dropped is built again, which the cancel that ended the statement must not stop. */
  @ParameterizedTest
  @ValueSource(strings = {
      "ALTER TABLE t RENAME COLUMN a TO b",
      "ALTER TABLE t RENAME COLUMN s TO b",
      "ALTER TABLE t ALTER COLUMN a TYPE text",
      "ALTER TABLE t ALTER COLUMN s TYPE varchar(100)",
      "ALTER TABLE t DROP COLUMN s",
      "ALTER TABLE t DROP CONSTRAINT k, ADD COLUMN b int DEFAULT 5",
      "ALTER TABLE t DROP CONSTRAINT k, ADD CHECK (a >= 0)",
      "ALTER TABLE t ADD CONSTRAINT f FOREIGN KEY (a) REFERENCES v (id)",
      "ALTER TABLE c DROP CONSTRAINT c_pkey" })
  void aCancelledStatementGivesTheIndexesBack(final String sql) {
    run("UPDATE t SET a = a + 1");
    run("CREATE INDEX i ON t (a)");
    run("ALTER TABLE t ADD CONSTRAINT k UNIQUE (s)");
    run("CREATE TABLE c (id int PRIMARY KEY REFERENCES t (id))");
    run("INSERT INTO c SELECT id FROM t");
    final Map<String, Object> before = state();
    final List<?> indexes = indexes("c");
    // before the statement, and once it has written
    assertCancelled(sql);
    assertThat(state()).isEqualTo(before);
    assertThat(indexes("c")).isEqualTo(indexes);
    if (sql.contains(" TYPE ") || sql.contains("RENAME") || sql.contains("DROP COLUMN") || sql.contains("DEFAULT")) {
      cancelOnceItWrites(sql);
      assertThat(state()).isEqualTo(before);
    }
    assertThatThrownBy(() -> run("INSERT INTO t VALUES (-1, 1, 'row 1')")).as("the key of s")
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("23505"));
    assertThat(run("SELECT count(*) AS n FROM t WHERE a = 1")).isEqualTo(List.of(Map.of("n", (long) ROWS / 7)));
    // the statement itself is a good one
    run(sql);
  }

  /** An hnsw index is built in another way: one that is stopped leaves nothing, and one that was dropped is built again. */
  @Test
  void aCancelledStatementLeavesTheVectorIndexAsItWas() {
    run("CREATE TABLE q (id int PRIMARY KEY, a int, e vector(2))");
    run("INSERT INTO q SELECT x, x % 7, ('[' || x || ',1]')::vector FROM generate_series(1, 500) x");
    final String create = "CREATE INDEX i ON q USING hnsw (e vector_l2_ops)";
    final List<?> none = indexes("q");
    assertCancelled(create);
    assertThat(indexes("q")).isEqualTo(none);
    run(create);
    final List<?> made = indexes("q");
    assertThat(made).hasSize(none.size() + 1);
    for (final String sql : List.of("ALTER TABLE q RENAME COLUMN e TO f", "ALTER TABLE q ALTER COLUMN a TYPE text",
        "ALTER TABLE q DROP COLUMN e")) {
      assertCancelled(sql);
      assertThat(indexes("q")).as(sql).isEqualTo(made);
      cancelOnceItWrites(sql, 250);
      assertThat(indexes("q")).as(sql).isEqualTo(made);
      assertThat(run("SELECT id FROM q ORDER BY e <-> '[42,1]' LIMIT 1")).as(sql).isEqualTo(List.of(Map.of("id", 42)));
    }
  }

  /** A scan with a condition that no row holds ends early too, here where the workers may not read, as in a block with changes. */
  @Test
  void aCancelStopsAScanThatFindsNothing() {
    for (final String sql : List.of("SELECT * FROM t WHERE a < 0", "DECLARE c CURSOR WITH HOLD FOR SELECT * FROM t WHERE a < 0")) {
      final AtomicInteger reads = new AtomicInteger();
      try (final RunningQuery running = open(); final RunningQuery.Binding ignored = running.bind()) {
        final AfterRecordReadListener read = record -> {
          reads.incrementAndGet();
          running.terminate("root");
          return record;
        };
        database.getEvents().registerListener(read);
        try {
          assertStopped(sql, "canceling statement due to user request", QueryTerminatedException.class);
        } finally {
          database.getEvents().unregisterListener(read);
        }
      }
      assertThat(reads.get()).as(sql).isPositive().isLessThan(ROWS / 2);
    }
  }

  /** So is what an ended transaction left to take back, when the next statement of the session is cancelled. */
  @Test
  void aCancelDoesNotStopWhatAnEndedTransactionLeft() {
    run("CREATE INDEX i ON t (a)");
    final Map<String, Object> before = state();
    database.begin();
    run("ALTER TABLE t ALTER COLUMN a TYPE text");
    database.rollback();
    assertCancelled("SELECT * FROM t");
    assertThat(state()).isEqualTo(before);
  }

  /** The rows of a cursor are there when it is read, but there can be many. */
  @Test
  void aCancelStopsAFetch() {
    run("DECLARE c CURSOR WITH HOLD FOR SELECT * FROM t");
    assertCancelled("FETCH ALL FROM c");
    assertCancelled("FETCH ALL FROM c");
    assertThat(run("FETCH ALL FROM c")).hasSize(ROWS);
    assertCancelled("FETCH BACKWARD ALL FROM c");
    run("CLOSE c");
  }

  /** The time is that of the statement: reading its answer, whose rows can be in a file, has none here. */
  @Test
  @Tag("slow")
  void anAnswerIsReadAfterTheTimeOfItsStatement() throws Exception {
    final String cap = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    // far more than the statement needs
    database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 10_000L);
    try (final ResultSet answer = database.query("postgresql",
        "SELECT x AS id, repeat('w', 3000) AS w FROM generate_series(1, 1000) x ORDER BY x DESC")) {
      final long start = System.nanoTime();
      while (System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(10_100))
        Thread.sleep(100);
      int expected = 1000;
      while (answer.hasNext()) {
        final Result row = answer.next();
        assertThat(row.<Integer>getProperty("id")).isEqualTo(expected--);
      }
      assertThat(expected).isZero();
    } finally {
      if (cap == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, cap);
    }
  }

  /** The workers of a scan have what is left of the time, and the thread has no guard once its statement is over. */
  @Test
  void theGuardEndsWithItsStatement() {
    database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 100L);
    assertStopped("SELECT count(*) FROM generate_series(1, 1000000000000)",
        "canceling statement due to statement timeout (arcadedb.command.timeout is 100 ms)", TimeoutException.class);
    StatementGuard.current().check();
    assertThat(StatementGuard.current().work().canAbort()).isFalse();
    noTimeout();
    assertThat(run("SELECT count(*) AS n FROM t")).isEqualTo(List.of(Map.of("n", (long) ROWS)));
  }
}
