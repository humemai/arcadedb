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
import com.arcadedb.database.Database;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.database.RecordEvents;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.event.BeforeRecordUpdateListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A write that joins its table with others reads a row first and writes it later: what another transaction commits to the row in
 * between is not lost, and the statement ends in a conflict, as a plain {@code UPDATE} does (fork issue #747).
 */
class WriteOfAJoinedRowTest extends TestHelper {
  private static final int ROWS = 20;

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE a (id integer, v integer, s text)").close();
    database.command("postgresql", "CREATE TABLE d (id integer, more integer)").close();
    // two rows or fewer on a page of 64 KB, so that two rows are on two pages
    database.transaction(() -> {
      rows("INSERT INTO a SELECT i, 0, repeat('x', 30000) FROM generate_series(0, " + (ROWS - 1) + ") AS i");
      rows("INSERT INTO d SELECT i, 1 FROM generate_series(0, " + (ROWS - 1) + ") AS i");
    });
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  private static final String[] WRITES = { "UPDATE a SET v = a.v + d.more FROM d WHERE d.id = a.id", "DELETE FROM a USING d WHERE d.id = a.id AND a.v = 0",
      "MERGE INTO a USING d ON a.id = d.id WHEN MATCHED THEN UPDATE SET v = a.v + d.more",
      "MERGE INTO a USING d ON a.id = d.id WHEN MATCHED AND a.v = 0 THEN DELETE",
      "MERGE INTO a USING d ON a.id = d.id + 1000 WHEN NOT MATCHED BY SOURCE THEN UPDATE SET v = a.v + 1",
      "WITH w AS (SELECT * FROM d) UPDATE a SET v = a.v + w.more FROM w WHERE w.id = a.id" };

  @Test
  void aChangeCommittedAfterTheJoinIsNotOverwritten() {
    for (final String sql : WRITES) {
      final int other = conflict(sql, "UPDATE a SET v = 1000 WHERE id = ");
      assertThat(rows("SELECT v FROM a WHERE id = " + other)).as(sql).containsExactly("1000");
      assertThat(rows("SELECT count(*) FROM a WHERE v = 0")).as(sql).containsExactly(String.valueOf(ROWS - 1));
      database.transaction(() -> rows("UPDATE a SET v = 0"));
    }
  }

  @Test
  void aRowDeletedAfterTheJoinIsAConflictToo() {
    int left = ROWS;
    for (final String sql : WRITES) {
      conflict(sql, "DELETE FROM a WHERE id = ");
      assertThat(rows("SELECT count(*), sum(v) FROM a")).as(sql).containsExactly(--left + "|0");
    }
  }

  /** Runs the write; when it changes its first row, another transaction changes a row of another page. Returns the id of that row. */
  private int conflict(final String sql, final String change) {
    final List<Integer> ids = rows("SELECT id FROM a ORDER BY id").stream().map(Integer::valueOf).toList();
    final AtomicBoolean once = new AtomicBoolean(true);
    final int[] other = new int[1];
    final Predicate<Record> first = record -> {
      if (once.getAndSet(false)) {
        other[0] = record.asDocument().getInteger("id") < ROWS / 2 ? ids.getLast() : ids.getFirst();
        changeInAnotherThread(change + other[0]);
      }
      return true;
    };
    final BeforeRecordUpdateListener update = first::test;
    final BeforeRecordDeleteListener delete = first::test;
    final RecordEvents events = database.getSchema().getType("a").getEvents();
    events.registerListener(update);
    events.registerListener(delete);
    try {
      assertThatThrownBy(() -> {
        database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
        try {
          rows(sql);
          database.commit();
        } finally {
          if (database.isTransactionActive())
            database.rollback();
        }
      }, sql).hasStackTraceContaining(ConcurrentModificationException.class.getSimpleName());
    } finally {
      events.unregisterListener(update);
      events.unregisterListener(delete);
    }
    assertThat(once).isFalse();
    return other[0];
  }

  @Test
  void sessionsThatAddAtTheSameTimeLoseNothing() throws Exception {
    final int sessions = 4;
    final int writes = 50;
    final ExecutorService pool = Executors.newFixedThreadPool(sessions);
    try {
      final List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < sessions; i++) {
        final String sql = i % 2 == 0 ? "UPDATE a SET v = a.v + d.more FROM d WHERE d.id = a.id AND a.id = 7"
            : "MERGE INTO a USING d ON a.id = d.id AND d.id = 7 WHEN MATCHED THEN UPDATE SET v = a.v + d.more";
        running.add(pool.submit(() -> {
          for (int write = 0; write < writes; write++)
            untilNoConflict(sql);
        }));
      }
      for (final Future<?> session : running)
        session.get();
    } finally {
      pool.shutdownNow();
    }
    assertThat(rows("SELECT v FROM a WHERE id = 7")).containsExactly(String.valueOf(sessions * writes));
  }

  /** As a client does after 40001. */
  private void untilNoConflict(final String sql) {
    while (true)
      try {
        database.transaction(() -> rows(sql), false, 10_000);
        return;
      } catch (final PostgreSQLEvaluationException e) {
        if (!"40001".equals(e.getSqlState()))
          throw e;
      }
  }

  /** A listener may answer a scan and a lookup with a record of its own making, which is not a change of the transaction. */
  @Test
  void aChangeOfARowThatAListenerRewritesIsNotOverwrittenEither() {
    final AfterRecordReadListener listener = record -> record.asDocument().modify().set("s", "rewritten");
    final RecordEvents events = database.getSchema().getType("a").getEvents();
    events.registerListener(listener);
    try {
      aChangeCommittedAfterTheJoinIsNotOverwritten();
      final RID rid = new RID(rows("SELECT rid FROM a WHERE id = 1").getFirst());
      final Long before = fingerprint(rid);
      assertThat(before).isNotNull().isEqualTo(fingerprint(rid));
      changeInAnotherThread("UPDATE a SET v = 1000 WHERE id = 1");
      assertThat(fingerprint(rid)).isNotNull().isNotEqualTo(before);
    } finally {
      events.unregisterListener(listener);
    }
  }

  private Long fingerprint(final RID rid) {
    final Long[] result = new Long[1];
    database.transaction(() -> {
      final Record record = database.lookupByRID(rid, true);
      assertThat(record.asDocument().getString("s")).isEqualTo("rewritten");
      result[0] = Column.contentOf(record.asDocument());
    });
    return result[0];
  }

  private void changeInAnotherThread(final String sql) {
    final Thread writer = new Thread(() -> database.transaction(() -> rows(sql)));
    writer.start();
    try {
      writer.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A row that the transaction itself changed or inserted before is no conflict. */
  @Test
  void theChangesOfTheTransactionItselfAreNone() {
    database.transaction(() -> {
      rows("UPDATE a SET v = 5 WHERE id < 10");
      rows("INSERT INTO a VALUES (100, 5, 'new')");
      rows("INSERT INTO d VALUES (100, 1)");
      for (final String sql : new String[] { WRITES[0], WRITES[2], WRITES[0] })
        assertThat(rows(sql)).as(sql).containsExactly(String.valueOf(ROWS + 1));
      assertThat(rows("DELETE FROM a USING d WHERE d.id = a.id AND a.v = 8")).containsExactly("11");
      assertThat(rows("MERGE INTO a USING d ON a.id = d.id WHEN MATCHED THEN DELETE")).containsExactly("10");
    });
    assertThat(rows("SELECT count(*) FROM a")).containsExactly("0");
  }

  /** Deleting a vertex deletes its edges, which changes the records of its neighbours: no other transaction did that. */
  @Test
  void rowsThatAreLinkedToEachOtherAreWrittenInOneStatement() {
    database.command("postgresql", "CREATE TABLE knows (source_id text NOT NULL REFERENCES a (rid) ON DELETE CASCADE, target_id text NOT NULL REFERENCES a (rid) ON DELETE CASCADE)").close();
    for (final String sql : new String[] { "MERGE INTO a USING d ON a.id = d.id WHEN MATCHED AND a.id % 2 = 0 THEN DELETE "
        + "WHEN MATCHED THEN UPDATE SET v = a.v + 1", "DELETE FROM a USING d WHERE d.id = a.id" }) {
      database.transaction(() -> rows("INSERT INTO knows (source_id, target_id) SELECT x.rid, y.rid FROM a x JOIN a y ON x.id <> y.id"));
      database.transaction(() -> rows(sql));
      if (sql.startsWith("MERGE")) {
        assertThat(rows("SELECT count(*), min(v), max(v) FROM a")).containsExactly(ROWS / 2 + "|1|1");
        assertThat(rows("SELECT count(*) FROM knows")).containsExactly(String.valueOf(ROWS / 2 * (ROWS / 2 - 1)));
        assertThat(rows("SELECT count(*) FROM a x JOIN knows k ON k.source_id = x.rid JOIN a y ON k.target_id = y.rid")).containsExactly(
            String.valueOf(ROWS / 2 * (ROWS / 2 - 1)));
        database.transaction(() -> rows("DELETE FROM knows"));
      }
    }
    assertThat(rows("SELECT count(*) FROM a")).containsExactly("0");
    assertThat(rows("SELECT count(*) FROM knows")).containsExactly("0");
  }

  /** The rules of a foreign key of the table on itself change rows that the statement also writes. */
  @Test
  void rowsThatTheRulesOfAForeignKeyChangeToo() {
    database.command("postgresql", "CREATE TABLE tree (id integer PRIMARY KEY, up integer REFERENCES tree ON DELETE SET NULL, v integer)").close();
    database.transaction(() -> {
      rows("INSERT INTO tree VALUES (0, NULL, 0)");
      for (int i = 1; i < ROWS; i++)
        rows("INSERT INTO tree VALUES (" + i + ", " + (i - 1) + ", 0)");
    });
    database.transaction(() -> rows(
        "MERGE INTO tree USING d ON tree.id = d.id WHEN MATCHED AND tree.id % 2 = 0 THEN DELETE WHEN MATCHED THEN UPDATE SET v = tree.v + 1"));
    assertThat(rows("SELECT count(*), count(up), min(v) FROM tree")).containsExactly(ROWS / 2 + "|0|1");
    database.transaction(() -> rows("DELETE FROM tree USING d WHERE d.id = tree.id"));
    assertThat(rows("SELECT count(*) FROM tree")).containsExactly("0");
  }

  /** The hidden column is in no answer and in no list of columns. */
  @Test
  void theFingerprintIsNotSeen() {
    database.transaction(() -> {
      assertThat(rows("UPDATE a SET s = 'y' FROM d WHERE d.id = a.id AND a.id = 1 RETURNING a.*")).containsExactly("1|0|y");
      assertThatThrownBy(() -> rows("UPDATE a SET v = a.nothing FROM d WHERE d.id = a.id")).hasMessageNotContaining("content");
      assertThatThrownBy(() -> rows("UPDATE a SET v = a.\"\u0000content\" FROM d WHERE d.id = a.id")).isInstanceOf(RuntimeException.class);
    });
  }
}
