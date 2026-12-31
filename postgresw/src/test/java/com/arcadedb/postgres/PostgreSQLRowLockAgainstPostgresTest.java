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

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code SELECT ... FOR UPDATE}, and the writes that take the same lock, against PostgreSQL 18 in sessions that run beside each other
 * (fork issue #854). No statement has to be caught while it waits: a session that would wait gives up at its {@code lock_timeout}.
 */
class PostgreSQLRowLockAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE t (id int PRIMARY KEY, n int, note text)",
      "INSERT INTO t VALUES (1, 1, 'a'), (2, 2, 'b'), (3, 3, 'c'), (4, 4, 'd')",
      "CREATE TABLE nokey (n int)",
      "INSERT INTO nokey VALUES (1), (2)",
      "CREATE VIEW v AS SELECT id, n FROM t",
      "CREATE TABLE item (id int PRIMARY KEY, tid int, qty int)",
      "INSERT INTO item VALUES (10, 1, 5), (20, 2, 5), (21, 2, 5), (90, 9, 5)");

  /** The session (a or b) and its statement. Every group ends with no block open. */
  private static final List<List<String>> SCENARIOS = List.of(
      // who waits for whom
      List.of("a:BEGIN", "a:SELECT n FROM t WHERE id = 1 FOR UPDATE", "b:SELECT n FROM t WHERE id = 1 FOR UPDATE",
          "b:UPDATE t SET n = 9 WHERE id = 1", "b:DELETE FROM t WHERE id = 1", "b:UPDATE t SET n = 9 WHERE id = 2",
          "b:SELECT n FROM t WHERE id = 1", "b:SELECT id FROM t ORDER BY id FOR UPDATE", "a:COMMIT",
          "b:SELECT n FROM t WHERE id = 1 FOR UPDATE", "b:UPDATE t SET n = n + 1 WHERE id = 1 RETURNING n"),
      // an UPDATE and a DELETE hold the lock too, until the end of the block
      List.of("a:BEGIN", "a:UPDATE t SET n = 5 WHERE id = 1", "b:SELECT n FROM t WHERE id = 1 FOR UPDATE", "b:UPDATE t SET n = 6 WHERE id = 1",
          "a:ROLLBACK", "b:SELECT n FROM t WHERE id = 1 FOR UPDATE", "a:BEGIN", "a:DELETE FROM t WHERE id = 4",
          "b:SELECT n FROM t WHERE id = 4 FOR UPDATE", "a:COMMIT", "b:SELECT n FROM t WHERE id = 4 FOR UPDATE"),
      // autocommit: the lock ends with the statement
      List.of("a:SELECT n FROM t WHERE id = 1 FOR UPDATE", "b:UPDATE t SET n = 7 WHERE id = 1", "b:SELECT n FROM t WHERE id = 1"),
      // an error ends the block and its locks
      List.of("a:BEGIN", "a:SELECT n FROM t WHERE id = 1 FOR UPDATE", "a:SELECT 1 / 0", "b:SELECT n FROM t WHERE id = 1 FOR UPDATE",
          "a:SELECT 1", "a:ROLLBACK"),
      // the row as committed, on a page that the session wrote to before: the inserts go to every bucket
      List.of("b:BEGIN", "b:UPDATE t SET n = 20 WHERE id = 2", "b:INSERT INTO t SELECT i, i, 'z' FROM generate_series(101, 164) AS i",
          "a:UPDATE t SET n = 11 WHERE id = 1",
          "b:SELECT n FROM t WHERE id = 1 FOR UPDATE", "b:UPDATE t SET n = 12 WHERE id = 1", "b:COMMIT", "a:SELECT id, n FROM t ORDER BY id"),
      // its own rows
      List.of("a:BEGIN", "a:INSERT INTO t VALUES (11, 1, 'own')", "a:SELECT n FROM t WHERE id = 11 FOR UPDATE",
          "a:UPDATE t SET n = 2 WHERE id = 11", "a:SELECT n FROM t WHERE id = 11 FOR UPDATE", "a:DELETE FROM t WHERE id = 11",
          "a:SELECT n FROM t WHERE id = 11 FOR UPDATE", "a:COMMIT"),
      // a snapshot
      List.of("a:BEGIN ISOLATION LEVEL REPEATABLE READ", "a:SELECT n FROM t WHERE id = 2", "b:UPDATE t SET n = 21 WHERE id = 2",
          "a:SELECT n FROM t WHERE id = 2 FOR UPDATE", "a:ROLLBACK", "a:BEGIN ISOLATION LEVEL REPEATABLE READ",
          "a:SELECT n FROM t WHERE id = 2 FOR UPDATE", "b:UPDATE t SET n = 22 WHERE id = 2", "a:UPDATE t SET n = 23 WHERE id = 2", "a:COMMIT",
          "b:SELECT n FROM t WHERE id = 2"),
      // which rows: only those that the query gives, a table without a key, an alias, a subquery, positions, nothing
      List.of("a:BEGIN", "a:SELECT id FROM t WHERE id > 1 ORDER BY id LIMIT 1 FOR UPDATE", "b:UPDATE t SET n = 1 WHERE id = 1",
          "b:UPDATE t SET n = 1 WHERE id = 2", "a:SELECT x.id, x.* FROM t AS x WHERE x.id IN (SELECT id FROM v WHERE id = 3) ORDER BY 1 FOR UPDATE",
          "b:UPDATE t SET n = 1 WHERE id = 3", "a:SELECT n FROM nokey WHERE n = 2 FOR UPDATE", "b:UPDATE nokey SET n = 3 WHERE n = 2",
          "b:UPDATE nokey SET n = 3 WHERE n = 1", "a:SELECT id FROM t WHERE false FOR UPDATE", "a:SELECT id FROM t ORDER BY id DESC FOR UPDATE LIMIT 1",
          "a:COMMIT"),
      // a row that is held: skipped and not counted, or an error
      List.of("a:BEGIN", "a:SELECT id FROM t WHERE id <= 2 FOR UPDATE", "b:SELECT id FROM t ORDER BY id FOR UPDATE NOWAIT",
          "b:SELECT id FROM t WHERE id > 2 ORDER BY id FOR UPDATE NOWAIT", "b:BEGIN", "b:SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED",
          "a:SELECT id FROM t ORDER BY id FOR NO KEY UPDATE SKIP LOCKED", "b:SELECT id FROM t ORDER BY id LIMIT 1 OFFSET 1 FOR SHARE SKIP LOCKED",
          "b:SELECT id FROM t WHERE id = 1 FOR KEY SHARE SKIP LOCKED", "b:SELECT id FROM t ORDER BY id FOR UPDATE SKIP LOCKED FOR SHARE NOWAIT", "b:ROLLBACK",
          "a:COMMIT", "b:SELECT id FROM t ORDER BY id LIMIT 2 FOR SHARE NOWAIT"),
      // a key share lets the row change, and the change does not make its transaction fail
      List.of("a:BEGIN", "a:SELECT n FROM t WHERE id = 1 FOR KEY SHARE", "b:UPDATE t SET n = 31 WHERE id = 1", "b:UPDATE t SET id = 71 WHERE id = 1",
          "b:DELETE FROM t WHERE id = 1", "a:UPDATE t SET n = 32 WHERE id = 2", "a:COMMIT", "b:SELECT id, n FROM t ORDER BY id"),
      List.of("a:BEGIN ISOLATION LEVEL REPEATABLE READ", "a:SELECT n FROM t WHERE id = 2", "b:UPDATE t SET n = 33 WHERE id = 2",
          "a:SELECT n FROM t WHERE id = 2 FOR SHARE", "a:ROLLBACK"),
      // a join: the rows of every table, or of those that OF names, each in its own mode
      List.of("a:BEGIN", "a:SELECT t.id, i.id FROM t JOIN item AS i ON i.tid = t.id WHERE t.id = 1 FOR UPDATE",
          "b:SELECT id FROM t WHERE id = 1 FOR SHARE NOWAIT",
          "b:SELECT id FROM item WHERE id = 10 FOR SHARE NOWAIT", "b:SELECT id FROM t WHERE id = 2 FOR UPDATE NOWAIT",
          "b:SELECT i.id FROM t JOIN item AS i ON i.tid = t.id ORDER BY i.id LIMIT 1 FOR UPDATE SKIP LOCKED",
          "b:SELECT i.id FROM t JOIN item AS i ON i.tid = t.id ORDER BY i.id FOR UPDATE OF t NOWAIT", "a:COMMIT"),
      List.of("a:BEGIN", "a:SELECT t.id, i.id FROM t, item AS i WHERE i.tid = t.id AND t.id = 2 ORDER BY 2 FOR UPDATE OF i FOR KEY SHARE OF t",
          "b:SELECT id FROM t WHERE id = 2 FOR NO KEY UPDATE NOWAIT", "b:SELECT id FROM t WHERE id = 2 FOR UPDATE NOWAIT",
          "b:SELECT id FROM item WHERE tid = 2 FOR KEY SHARE NOWAIT", "a:COMMIT"),
      List.of("a:BEGIN", "a:SELECT x.id, y.id FROM t AS x, t AS y WHERE x.id = 1 AND y.id = 2 FOR UPDATE OF y",
          "b:SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT",
          "b:SELECT id FROM t WHERE id = 2 FOR UPDATE NOWAIT", "a:COMMIT"),
      // the tables of a row are locked in the order of the clauses, and what was locked before a skipped one stays locked
      List.of("a:BEGIN", "a:SELECT id FROM item WHERE id = 10 FOR UPDATE", "b:BEGIN",
          "b:SELECT t.id FROM t JOIN item AS i ON i.tid = t.id WHERE t.id = 1 FOR UPDATE OF i, t SKIP LOCKED",
          "a:SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT", "b:COMMIT", "a:COMMIT"),
      List.of("a:BEGIN", "a:SELECT id FROM item WHERE id = 10 FOR UPDATE", "b:BEGIN",
          "b:SELECT t.id FROM t JOIN item AS i ON i.tid = t.id WHERE t.id = 1 FOR UPDATE OF t, i SKIP LOCKED",
          "a:SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT", "b:COMMIT", "a:ROLLBACK"),
      // the side of an outer join that is always there can be locked, and a function has no rows to lock
      List.of("a:BEGIN", "a:SELECT i.id, t.id FROM item AS i LEFT JOIN t ON i.tid = t.id ORDER BY i.id FOR UPDATE OF i",
          "b:SELECT id FROM t ORDER BY id FOR UPDATE NOWAIT",
          "b:SELECT id FROM item WHERE id = 90 FOR UPDATE NOWAIT", "a:COMMIT", "a:SELECT i.id FROM item AS i LEFT JOIN t ON i.tid = t.id FOR UPDATE",
          "a:SELECT i.id FROM t RIGHT JOIN item AS i ON i.tid = t.id FOR UPDATE OF t",
          "a:SELECT i.id FROM t FULL JOIN item AS i ON i.tid = t.id FOR SHARE OF i",
          "a:BEGIN", "a:SELECT id, g FROM t, generate_series(1, 2) AS g WHERE id = 1 ORDER BY g FOR UPDATE",
          "b:SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT",
          "a:COMMIT", "a:SELECT 1 FOR UPDATE", "a:SELECT g FROM generate_series(1, 2) AS g FOR UPDATE",
          "a:SELECT g FROM generate_series(1, 2) AS g FOR UPDATE OF g",
          "a:SELECT id FROM t FOR UPDATE OF nope", "a:SELECT id FROM t AS x FOR UPDATE OF t", "a:SELECT id FROM t FOR UPDATE OF public.t"),
      // the other writes lock the rows of their target, and only those that they write
      List.of("a:BEGIN", "a:SELECT id FROM t WHERE id = 1 FOR UPDATE", "b:UPDATE t SET n = 0 FROM item AS i WHERE i.tid = t.id AND i.id = 10",
          "b:UPDATE t SET n = n FROM item AS i WHERE i.tid = t.id AND i.id = 20", "b:DELETE FROM t USING item AS i WHERE i.tid = t.id AND i.id = 10",
          "b:MERGE INTO t USING item AS i ON i.tid = t.id AND i.id = 10 WHEN MATCHED THEN UPDATE SET n = 0",
          "b:MERGE INTO t USING item AS i ON i.tid = t.id AND i.id = 10 WHEN MATCHED THEN DELETE",
          "b:MERGE INTO t USING item AS i ON i.tid = t.id AND i.id = 10 WHEN MATCHED THEN DO NOTHING",
          "b:MERGE INTO t USING (SELECT * FROM item WHERE id = 20) AS i ON i.tid = t.id WHEN MATCHED THEN UPDATE SET n = n",
          "b:INSERT INTO t VALUES (1, 0) ON CONFLICT (id) DO UPDATE SET n = 0",
          "b:INSERT INTO t VALUES (1, 0) ON CONFLICT (id) DO UPDATE SET n = 0 WHERE false",
          "b:INSERT INTO t VALUES (1, 0) ON CONFLICT DO NOTHING", "b:INSERT INTO t VALUES (2, 0) ON CONFLICT (id) DO UPDATE SET n = t.n", "a:COMMIT"),
      List.of("a:BEGIN", "a:UPDATE t SET n = n FROM item AS i WHERE i.tid = t.id AND i.id = 10",
          "a:INSERT INTO t VALUES (2, 0) ON CONFLICT (id) DO UPDATE SET n = 0 WHERE false",
          "a:MERGE INTO t USING (SELECT 3 AS id) AS i ON i.id = t.id WHEN MATCHED THEN UPDATE SET n = n", "b:SELECT id FROM t WHERE id = 1 FOR SHARE NOWAIT",
          "b:SELECT id FROM t WHERE id = 1 FOR KEY SHARE NOWAIT", "b:SELECT id FROM t WHERE id = 2 FOR SHARE NOWAIT",
          "b:SELECT id FROM t WHERE id = 3 FOR SHARE NOWAIT",
          "b:SELECT id FROM item WHERE id = 10 FOR UPDATE NOWAIT", "a:ROLLBACK"),
      // the queue in one statement: a subquery that locks, and what is locked when the write looks at nothing or stops
      List.of("a:BEGIN", "a:UPDATE t SET note = 'taken' WHERE id = (SELECT id FROM t WHERE n < 90 ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *",
          "b:BEGIN", "b:UPDATE t SET note = 'taken' WHERE id = (SELECT id FROM t WHERE n < 90 ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *",
          "b:UPDATE t SET note = 'taken' WHERE id IN (SELECT id FROM t ORDER BY id LIMIT 2 FOR UPDATE SKIP LOCKED)",
          "a:SELECT id FROM t ORDER BY id FOR UPDATE SKIP LOCKED LIMIT 3", "a:ROLLBACK", "b:ROLLBACK",
          "a:SELECT count(*) FROM t WHERE note = 'taken'"),
      List.of("a:BEGIN", "a:DELETE FROM t WHERE id IN (SELECT id FROM t ORDER BY id LIMIT 2 FOR UPDATE SKIP LOCKED)",
          "b:DELETE FROM t WHERE id = (SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE NOWAIT)",
          "b:DELETE FROM t WHERE id = (SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE)", "b:BEGIN",
          "b:DELETE FROM t WHERE n > 0 AND (SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED) = id RETURNING id", "b:ROLLBACK", "a:ROLLBACK"),
      List.of("a:BEGIN", "a:UPDATE t SET n = 0 WHERE false AND id = (SELECT id FROM t WHERE id = 2 FOR UPDATE)",
          "b:SELECT id FROM t WHERE id = 2 FOR UPDATE NOWAIT",
          "a:EXPLAIN UPDATE t SET n = 0 WHERE id = (SELECT id FROM t WHERE id = 3 FOR UPDATE)", "b:SELECT id FROM t WHERE id = 3 FOR UPDATE NOWAIT",
          "a:UPDATE t SET n = 0 WHERE id = (SELECT id FROM t FOR UPDATE)", "a:ROLLBACK",
          "a:UPDATE t SET n = 0 WHERE id = (SELECT id FROM t WHERE id = 77 FOR UPDATE)", "a:UPDATE t SET n = 0 WHERE id IN (SELECT id, n FROM t FOR UPDATE)"),
      List.of("a:BEGIN", "a:UPDATE t SET note = 'taken' WHERE id = ANY(ARRAY(SELECT id FROM t ORDER BY id LIMIT 2 FOR UPDATE SKIP LOCKED)) RETURNING id",
          "b:BEGIN", "b:UPDATE t SET note = 'taken' WHERE id = ANY(ARRAY(SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED)::int[]) RETURNING id",
          "b:DELETE FROM t WHERE id = SOME(ARRAY(SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE NOWAIT))", "b:ROLLBACK", "b:BEGIN",
          "b:DELETE FROM t WHERE id = ANY(ARRAY(SELECT id FROM t WHERE id > 2 ORDER BY id LIMIT 1 FOR UPDATE)) RETURNING id", "b:ROLLBACK",
          "b:UPDATE t SET n = 0 WHERE id = ANY(ARRAY(SELECT id FROM t WHERE id = 77 FOR UPDATE)) RETURNING id",
          "b:UPDATE t SET n = 0 WHERE id = ANY(ARRAY(SELECT id, n FROM t FOR UPDATE))", "a:ROLLBACK", "a:SELECT count(*) FROM t WHERE note = 'taken'"),
      // a query of a WITH locks when something reads it, and once
      List.of("a:BEGIN", "a:WITH next AS (SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED) UPDATE t SET note = 'taken' FROM next"
          + " WHERE t.id = next.id RETURNING t.id, t.note",
          "b:WITH next AS (SELECT id FROM t ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED) SELECT x.id, y.id FROM next AS x, next AS y",
          "b:WITH next AS (SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT) SELECT * FROM next",
          "b:WITH next AS (SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT) SELECT 1",
          "b:WITH next AS (SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT), more AS (SELECT * FROM next) SELECT 1",
          "b:WITH next AS (SELECT id FROM t WHERE id = 1 FOR UPDATE NOWAIT), more AS (SELECT * FROM next) SELECT * FROM more", "a:ROLLBACK"),
      List.of("a:BEGIN", "a:WITH next AS (SELECT id FROM t WHERE id = 2 FOR UPDATE), gone AS (DELETE FROM t USING next WHERE t.id = next.id"
          + " RETURNING t.id) INSERT INTO nokey SELECT id + 50 FROM gone", "b:SELECT id FROM t WHERE id = 2 FOR UPDATE NOWAIT",
          "a:SELECT n FROM nokey WHERE n = 52", "a:ROLLBACK", "a:BEGIN", "a:WITH kept AS (SELECT id FROM t WHERE id = 3 FOR SHARE) SELECT * FROM kept",
          "b:SELECT id FROM t WHERE id = 3 FOR SHARE NOWAIT", "b:SELECT id FROM t WHERE id = 3 FOR UPDATE NOWAIT", "a:COMMIT"),
      List.of("a:BEGIN", "a:EXPLAIN SELECT n FROM t WHERE id = 1 FOR UPDATE", "b:SELECT n FROM t WHERE id = 1 FOR UPDATE", "a:COMMIT"),
      // what PostgreSQL refuses too
      List.of("a:SELECT DISTINCT n FROM t FOR UPDATE", "a:SELECT DISTINCT ON (n) n FROM t FOR UPDATE", "a:SELECT n FROM t GROUP BY n FOR UPDATE",
          "a:SELECT count(*) FROM t FOR UPDATE", "a:SELECT 1 FROM t HAVING true FOR UPDATE",
          "a:SELECT row_number() OVER (ORDER BY id) FROM t FOR UPDATE", "a:SELECT unnest(ARRAY[1, 2]) FROM t FOR UPDATE",
          "a:SELECT id FROM t UNION SELECT 1 FOR UPDATE", "a:SELECT nope FROM t FOR UPDATE", "a:SELECT id FROM nope FOR UPDATE",
          "a:SELECT id FROM t FOR UPDATE LIMIT 1 FOR UPDATE", "a:SELECT DISTINCT n FROM t FOR KEY SHARE", "a:SELECT count(*) FROM t FOR SHARE NOWAIT"));

  /** Every mode beside every mode, and beside the writes. */
  private static List<List<String>> modes() {
    final List<List<String>> scenarios = new ArrayList<>();
    final List<String> modes = List.of("FOR UPDATE", "FOR NO KEY UPDATE", "FOR SHARE", "FOR KEY SHARE");
    final List<String> writes = List.of("UPDATE t SET n = n WHERE id = 3", "UPDATE t SET id = 30, n = n WHERE id = 3", "DELETE FROM t WHERE id = 3");
    for (final String held : modes) {
      final List<String> steps = new ArrayList<>(List.of("a:BEGIN", "a:SELECT n FROM t WHERE id = 3 " + held));
      for (final String asked : modes)
        steps.add("b:SELECT n FROM t WHERE id = 3 " + asked + " NOWAIT");
      for (final String write : writes)
        steps.addAll(List.of("b:BEGIN", "b:" + write, "b:ROLLBACK"));
      steps.add("a:COMMIT");
      scenarios.add(steps);
    }
    for (final String write : writes) {
      final List<String> steps = new ArrayList<>(List.of("a:BEGIN", "a:" + write));
      for (final String asked : modes)
        steps.add("b:SELECT n FROM t WHERE id = 3 " + asked + " NOWAIT");
      steps.add("a:ROLLBACK");
      scenarios.add(steps);
    }
    return scenarios;
  }

  @Test
  void everyStepAnswersAsInPostgreSql() throws Exception {
    for (final boolean simple : new boolean[] { false, true })
      compare((postgres, arcade) -> {
        final List<String> expected = play(postgres, simple);
        assertThat(play(arcade, simple)).as("simple=" + simple).containsExactlyElementsOf(expected);
        // the scenarios wait where they are meant to
        assertThat(expected.stream().filter(line -> line.endsWith("55P03")).count()).isEqualTo(72);
      });
  }

  private static List<String> play(final Side side, final boolean simple) throws Exception {
    final List<String> answers = new ArrayList<>();
    try (final Connection a = side.connect(simple); final Connection b = side.connect(simple)) {
      for (final String table : List.of("VIEW IF EXISTS v", "TABLE IF EXISTS t", "TABLE IF EXISTS nokey", "TABLE IF EXISTS item"))
        answer(a, "DROP " + table);
      for (final String statement : SETUP)
        assertThat(answer(a, statement)).as(statement).doesNotStartWith("error");
      for (final Connection session : List.of(a, b))
        answer(session, "SET lock_timeout = '100ms'");
      final List<List<String>> scenarios = new ArrayList<>(SCENARIOS);
      scenarios.addAll(modes());
      for (final List<String> scenario : scenarios)
        for (final String step : scenario) {
          final String answer = answer(step.startsWith("a:") ? a : b, step.substring(2));
          // the plan is each server's own
          answers.add(step + " -> " + (step.contains("EXPLAIN") ? answer.substring(0, 4) : answer));
        }
    }
    return answers;
  }
}
