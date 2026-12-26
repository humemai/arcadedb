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
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code WHERE state = 'new' ORDER BY id LIMIT 1} with an index on {@code (state, id)} reads the first records of the index and not all
 * rows that match (fork issue #957). The records are counted, and each answer is that of the same statement on a table without an index.
 */
class FirstRowsInIndexOrderTest extends TestHelper {
  private static final int    ROWS   = 2_000;
  private static final int    NEW    = ROWS / 2;
  private static final String FIRST  = "SELECT id FROM job WHERE state = 'new' ORDER BY id LIMIT ";
  private static final String COLUMN = " (id integer PRIMARY KEY, state text, seq bigint NOT NULL,"
      + " small smallint NOT NULL, opt integer, title text NOT NULL, n integer)";

  @Override
  protected void beginTest() {
    for (final String table : List.of("job", "plain")) {
      run("CREATE TABLE " + table + (table.equals("job") ? COLUMN : COLUMN.replace(" PRIMARY KEY", " NOT NULL")));
      // the ids fall while the records are added, so no scan gives them in order
      run("INSERT INTO " + table + " SELECT " + ROWS + " - g, CASE WHEN g % 2 = 0 THEN 'new' ELSE 'done' END, g / 20, (g % 7)::smallint, "
          + "CASE WHEN g % 3 > 0 THEN g END, 't' || g, g % 100 FROM generate_series(0, " + (ROWS - 1) + ") g");
    }
    for (final String columns : List.of("state, id", "state, seq, id", "state, opt", "state, title", "small, id"))
      run("CREATE INDEX ON job (" + columns + ")");
  }

  @AfterEach
  void noLocks() {
    AdvisoryLocks.clear();
  }

  /** The query gives the rows of the table without an index, and reads {@code records} records. */
  private void reads(final int records, final String query, final Object... parameters) {
    final String sql = "SELECT * FROM %s WHERE " + query;
    final List<List<Object>> expected = rows(sql.formatted("plain"), parameters);
    final long before = recordsRead();
    assertThat(rows(sql.formatted("job"), parameters)).as(query).isEqualTo(expected);
    assertThat(recordsRead() - before).as("records read by %s", query).isEqualTo(records);
  }

  @Test
  void onlyTheFirstRecordsAreRead() {
    reads(1, "state = 'new' ORDER BY id LIMIT 1");
    reads(3, "state = 'new' ORDER BY id LIMIT 3");
    reads(3, "state = $1 ORDER BY id ASC NULLS LAST LIMIT $2", "new", 3);
    reads(5, "state = 'new' ORDER BY id LIMIT 2 OFFSET 3");
    reads(NEW, "state = 'new' ORDER BY id LIMIT 5 OFFSET 5000");
    reads(0, "state = 'new' ORDER BY id LIMIT 0");
    reads(0, "state = 'new' ORDER BY id LIMIT 0 OFFSET 7");
    reads(0, "state = 'none' ORDER BY id LIMIT 1");
    reads(0, "state = 'new' AND false ORDER BY id LIMIT 1");
    reads(NEW, "state = 'new' ORDER BY id LIMIT 5000");
    reads(NEW, "state = 'new' ORDER BY id LIMIT 3 OFFSET 10000");
    reads(2, "small = 3 ORDER BY id LIMIT 2");
    // a column that the condition gives one value does not count
    reads(2, "state = 'new' ORDER BY state, id LIMIT 2");
    reads(2, "state = 'new' ORDER BY id, state LIMIT 2");
    // no limit
    reads(NEW, "state = 'new' ORDER BY id");
    reads(NEW, "state = 'new' ORDER BY id LIMIT NULL");
  }

  @Test
  void aConditionOnOtherColumnsDropsRows() {
    // ids 1902, 1802, and 1702 have n = 98, the 951st row of the index is the first with n = 98 and seq < 5
    reads(1, "state = 'new' AND n = 98 ORDER BY id LIMIT 1");
    reads(51, "state = 'new' AND n = 98 ORDER BY id LIMIT 2");
    reads(951, "state = 'new' AND n = 98 AND seq + 0 < 5 ORDER BY id LIMIT 1");
    reads(NEW, "state = 'new' AND n = 99 ORDER BY id LIMIT 1");
    reads(NEW, "state = 'new' AND opt IS NULL AND n < 0 ORDER BY id LIMIT 1");
  }

  @Test
  void aRangeOfTheFirstColumnOfTheOrder() {
    reads(2, "state = 'new' AND id > 500 ORDER BY id LIMIT 2");
    reads(3, "state = 'new' AND id >= 500 AND id < 505 ORDER BY id LIMIT 5");
    reads(2, "state = 'new' AND seq > 10 ORDER BY seq, id LIMIT 2");
    reads(0, "state = 'new' AND id > 500 AND id < 400 ORDER BY id LIMIT 2");
  }

  /** The index is read from its end (fork issue #977). */
  @Test
  void theLastRowsFirst() {
    reads(1, "state = 'new' ORDER BY id DESC LIMIT 1");
    reads(3, "state = $1 ORDER BY id DESC NULLS LAST LIMIT $2", "new", 3);
    reads(5, "state = 'new' ORDER BY id DESC LIMIT 2 OFFSET 3");
    reads(NEW, "state = 'new' ORDER BY id DESC LIMIT 5000");
    reads(0, "state = 'none' ORDER BY id DESC LIMIT 1");
    // the index has the rows of another state behind these
    reads(2, "state = 'done' ORDER BY id DESC LIMIT 2");
    reads(15, "state = 'new' ORDER BY seq DESC, id DESC LIMIT 15");
    reads(2, "small = 3 ORDER BY id DESC LIMIT 2");
    reads(2, "state = 'new' ORDER BY state, id DESC LIMIT 2");
    reads(50, "state = 'new' AND n = 98 ORDER BY id DESC LIMIT 1");
    reads(2, "state = 'new' AND id > 500 ORDER BY id DESC LIMIT 2");
    reads(2, "state = 'new' AND id < 500 ORDER BY id DESC LIMIT 2");
    reads(3, "state = 'new' AND id >= 500 AND id < 505 ORDER BY id DESC LIMIT 5");
    reads(2, "state = 'new' AND seq > 10 AND seq <= 40 ORDER BY seq DESC, id DESC LIMIT 2");
    assertThat(plan("SELECT id FROM job WHERE state = 'new' ORDER BY id DESC LIMIT 1")).contains("ORDER OF AN INDEX");
  }

  /** Ten rows have the same {@code seq}: any of them may come first, and {@code id} makes it one order. */
  @Test
  void duplicatesOfTheKeyOfTheOrder() {
    reads(15, "state = 'new' ORDER BY seq, id LIMIT 15");
    reads(12, "state = 'new' ORDER BY seq, id LIMIT 2 OFFSET 10");
    final long before = recordsRead();
    final List<List<Object>> rows = rows("SELECT seq, id FROM job WHERE state = 'new' ORDER BY seq LIMIT 15");
    assertThat(recordsRead() - before).isEqualTo(15);
    assertThat(rows.stream().map(row -> ((Number) row.get(0)).intValue()).toList()).isEqualTo(
        IntStream.range(0, 15).mapToObj(i -> i / 10).toList());
    assertThat(new HashSet<>(rows)).hasSize(15);
  }

  /** {@code NULL} is first in the index and last in the answer, text can have another order, and a subquery must not run twice. */
  @Test
  void theOtherOrdersSort() {
    for (final String query : List.of("state = 'new' ORDER BY opt, id LIMIT 700", "state = 'new' ORDER BY opt NULLS FIRST, id LIMIT 3",
        "state = 'new' ORDER BY title LIMIT 2", "state = 'new' ORDER BY opt DESC, id DESC LIMIT 400",
        "state = 'new' ORDER BY seq, id DESC LIMIT 2", "state = 'new' ORDER BY seq DESC, id LIMIT 2",
        "state = 'new' ORDER BY id + 0 LIMIT 2", "state = 'new' ORDER BY id, seq LIMIT 2", "state = 'new' AND id > 500 ORDER BY seq, id LIMIT 2")) {
      final String sql = "SELECT * FROM %s WHERE " + query;
      assertThat(rows(sql.formatted("job"))).as(query).isEqualTo(rows(sql.formatted("plain")));
      assertThat(plan(sql.formatted("job"))).as(query).contains("SORT").doesNotContain("ORDER OF AN INDEX");
    }
    for (final String sql : List.of("SELECT DISTINCT n FROM job WHERE state = 'new' ORDER BY n LIMIT 1",
        "SELECT DISTINCT ON (id) id, n FROM job WHERE state = 'new' ORDER BY id LIMIT 1",
        "SELECT id, count(*) FROM job WHERE state = 'new' GROUP BY id ORDER BY id LIMIT 1",
        "SELECT id, count(*) OVER () FROM job WHERE state = 'new' ORDER BY id LIMIT 1",
        "SELECT a.id FROM job a JOIN job b ON a.id = b.id WHERE a.state = 'new' ORDER BY a.id LIMIT 1",
        "SELECT id FROM job WHERE state IN ('new', 'done') ORDER BY id LIMIT 1",
        "SELECT id FROM job WHERE state = 'new' AND n > (SELECT 5) ORDER BY id LIMIT 1",
        "SELECT id FROM job WHERE state = 'new' AND random() < 2 ORDER BY id LIMIT 1")) {
      assertThat(rows(sql)).as(sql).isEqualTo(rows(sql.replace("job", "plain")));
      assertThat(plan(sql)).as(sql).doesNotContain("ORDER OF AN INDEX");
    }
    final String any = "SELECT id FROM %s WHERE state = ANY ($1) ORDER BY id LIMIT 2";
    final List<String> states = List.of("new", "done");
    assertThat(rows(any.formatted("job"), states)).isEqualTo(rows(any.formatted("plain"), states));
    assertThat(rows("EXPLAIN " + any.formatted("job"), states).toString()).doesNotContain("ORDER OF AN INDEX");
    assertThat(plan(FIRST + 1)).contains("SORT 1 key(s), OF THE FIRST ROWS IN THE ORDER OF AN INDEX");
  }

  @Test
  void theRowsThatTheTransactionChanged() {
    database.begin();
    for (final String table : List.of("job", "plain")) {
      run("INSERT INTO " + table + " VALUES (-5, 'new', 0, 0, 0, 'x', 1), (5000, 'new', 0, 0, 0, 'x', 1), (-7, 'done', 0, 0, 0, 'x', 1)");
      run("DELETE FROM " + table + " WHERE id = 2");
      run("UPDATE " + table + " SET state = 'done' WHERE id = 4");
      run("UPDATE " + table + " SET state = 'new' WHERE id = 5");
      run("UPDATE " + table + " SET id = -6 WHERE id = 6");
    }
    reads(5, "state = 'new' ORDER BY id LIMIT 5");
    assertThat(ids(FIRST + 5)).containsExactly(-6, -5, 5, 8, 10);
    reads(3, "state = 'new' ORDER BY id DESC LIMIT 3");
    reads(NEW + 1, "state = 'new' ORDER BY id DESC LIMIT 5000");
    database.rollback();
    reads(3, "state = 'new' ORDER BY id LIMIT 3");
    assertThat(ids(FIRST + 3)).containsExactly(2, 4, 6);
  }

  @Test
  void severalBucketsAndSubtypes() {
    database.command("sql", "CREATE DOCUMENT TYPE Part BUCKETS 5").close();
    database.command("sql", "CREATE PROPERTY Part.state STRING").close();
    database.command("sql", "CREATE PROPERTY Part.id INTEGER (mandatory true, notnull true)").close();
    database.command("sql", "CREATE INDEX ON Part (state, id) NOTUNIQUE").close();
    add("Part", IntStream.range(0, 400).map(i -> (i * 37) % 400));
    final String sql = "SELECT id FROM %s WHERE state = 'new' ORDER BY id LIMIT 20";
    final String part = sql.formatted("\"Part\"");
    assertThat(plan(part)).contains("ORDER OF AN INDEX");
    reads(part, IntStream.range(0, 20).boxed().toList(), 20);
    reads(part.replace("ORDER BY id", "ORDER BY id DESC"), IntStream.range(0, 20).mapToObj(i -> 399 - i).toList(), 20);
    database.transaction(() -> {
      add("Part", IntStream.range(-8, 0));
      reads(part, IntStream.range(-8, 12).boxed().toList(), 20);
    });
    // the index of the type has the rows of a subtype too, and ONLY passes over them
    database.command("sql", "CREATE DOCUMENT TYPE Special EXTENDS Part BUCKETS 3").close();
    add("Special", IntStream.range(-50, -30));
    final String only = sql.formatted("ONLY \"Part\"");
    assertThat(plan(only)).contains("ORDER OF AN INDEX");
    reads(only, IntStream.range(-8, 12).boxed().toList(), 40);
    reads(part, IntStream.range(-50, -30).boxed().toList(), 1_000);
  }

  private void add(final String type, final IntStream ids) {
    database.transaction(() -> ids.forEach(id -> database.newDocument(type).set("state", "new", "id", id).save()));
  }

  /** A row before, at, or behind the place of the read is deleted or gets another key by a commit between two records of one read. */
  @Test
  void anotherTransactionChangesARowDuringTheRead() {
    final List<IntFunction<String>> changes = List.of(i -> "DELETE FROM job WHERE id = 4", i -> "UPDATE job SET id = -4 WHERE id = 4",
        i -> "UPDATE job SET id = 5000 WHERE id = 4", i -> "UPDATE job SET state = 'done' WHERE id = 4", i -> "UPDATE job SET id = -10 WHERE id = 2000",
        i -> "INSERT INTO job VALUES (-1, 'new', 0, 0, 0, 'x', 1)", i -> "UPDATE job SET n = -1 WHERE id = 4");
    for (final IntFunction<String> change : changes)
      for (final boolean always : new boolean[] { false, true }) {
        final AtomicInteger commits = new AtomicInteger();
        // with always each attempt meets a commit, and the rows are sorted
        final List<Integer> read = during(FIRST + 4, always ? 12 : 1, i -> {
          commits.incrementAndGet();
          return i == 0 ? change.apply(i) : "UPDATE job SET n = n + 1 WHERE id = 1999";
        });
        assertThat(commits.get()).as(change.apply(0)).isEqualTo(always ? 12 : 1);
        assertThat(read).as(change.apply(0)).isEqualTo(ids(FIRST + 4));
        run("DELETE FROM job");
        run("INSERT INTO job SELECT * FROM plain");
      }
  }

  /** A read of many entries goes on beside commits that leave the index as it is, and is given up for the sort after one that changes it. */
  @Test
  void anotherTransactionCommitsDuringALongRead() {
    final String sql = FIRST + "400";
    for (final boolean moves : new boolean[] { false, true }) {
      final long before = recordsRead();
      // the first record is read already when it moves
      final List<Integer> read = during(sql, 1, i -> moves ? "UPDATE job SET id = -4 WHERE id = 2" : "UPDATE job SET n = n + 1 WHERE id = 1999");
      final long records = recordsRead() - before;
      assertThat(read).isEqualTo(ids(sql));
      // the update reads a few too
      assertThat(records).isBetween(moves ? 400L + NEW : 400L, moves ? 410L + NEW : 410L);
    }
  }

  /** The answer of the query, while each of the first {@code times} records that it reads is followed by a commit of another thread. */
  private List<Integer> during(final String sql, final int times, final IntFunction<String> change) {
    final Thread reader = Thread.currentThread();
    final AtomicInteger done = new AtomicInteger();
    final AtomicBoolean inside = new AtomicBoolean();
    final AfterRecordReadListener listener = record -> {
      if (Thread.currentThread() == reader && done.get() < times && inside.compareAndSet(false, true)) {
        CompletableFuture.runAsync(() -> database.transaction(() -> run(change.apply(done.get())))).join();
        done.incrementAndGet();
        inside.set(false);
      }
      return record;
    };
    database.getEvents().registerListener(listener);
    try {
      return ids(sql);
    } finally {
      database.getEvents().unregisterListener(listener);
    }
  }

  /** The transaction goes on with what its first statement saw. */
  @Test
  void repeatableRead() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    try {
      final List<Integer> first = ids(FIRST + 4);
      assertThat(first).containsExactly(2, 4, 6, 8);
      for (final String change : List.of("UPDATE job SET id = -4 WHERE id = 4", "DELETE FROM job WHERE id = 6",
          "INSERT INTO job VALUES (6, 'done', 0, 0, 0, 'x', 1)"))
        CompletableFuture.runAsync(() -> database.transaction(() -> run(change))).join();
      assertThat(ids(FIRST + 4)).isEqualTo(first);
    } finally {
      database.rollback();
    }
    assertThat(ids(FIRST + 4)).containsExactly(-4, 2, 8, 10);
  }

  @Test
  void skipLockedReadsPastTheLockedRows() {
    final BusySession session = new BusySession();
    AdvisoryLocks.set(session);
    database.transaction(() -> {
      reads(FIRST + "1 FOR UPDATE SKIP LOCKED", List.of(2), 2);
      try (final ResultSet busy = database.query("sql", "SELECT @rid AS r FROM job WHERE state = 'new' ORDER BY id LIMIT 5")) {
        while (busy.hasNext())
          session.busy.add(busy.next().getProperty("r"));
      }
      assertThat(session.busy).hasSize(5);
      reads(FIRST + "1 FOR UPDATE SKIP LOCKED", List.of(12), 40);
      reads(FIRST + "3 FOR UPDATE SKIP LOCKED", List.of(12, 14, 16), 40);
      reads("UPDATE job SET state = 'taken' WHERE id = (" + FIRST + "1 FOR UPDATE SKIP LOCKED) RETURNING id", List.of(12), 45);
      reads(FIRST + "1 FOR UPDATE SKIP LOCKED", List.of(14), 40);
    });
  }

  private void reads(final String sql, final List<Integer> expected, final int most) {
    final long before = recordsRead();
    assertThat(ids(sql)).as(sql).isEqualTo(expected);
    assertThat(recordsRead() - before).as("records read by %s", sql).isLessThanOrEqualTo(most);
  }

  private static final class BusySession implements AdvisoryLocks.Session {
    private final Set<RID> busy = new HashSet<>();

    @Override
    public AdvisoryLocks.RowLock lockRow(final RID row, final AdvisoryLocks.RowMode mode, final boolean wait) {
      return busy.contains(row) ? AdvisoryLocks.RowLock.BUSY : AdvisoryLocks.RowLock.TAKEN;
    }

    @Override
    public boolean startStatement() {
      return true;
    }

    @Override
    public void runAgain() {
    }

    @Override
    public void endStatement() {
    }

    @Override
    public String leader() {
      return null;
    }

    @Override
    public void lock(final long key, final int space, final boolean shared, final boolean transaction) {
    }

    @Override
    public boolean tryLock(final long key, final int space, final boolean shared, final boolean transaction) {
      return true;
    }

    @Override
    public boolean unlock(final long key, final int space, final boolean shared) {
      return true;
    }

    @Override
    public void unlockAll() {
    }
  }

  private long recordsRead() {
    return (Long) database.getStats().get("readRecord");
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private String plan(final String sql) {
    return rows("EXPLAIN " + sql).toString();
  }

  private List<Integer> ids(final String sql) {
    return rows(sql).stream().map(row -> ((Number) row.get(0)).intValue()).toList();
  }

  private List<List<Object>> rows(final String sql, final Object... parameters) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> (Object) row.getProperty(name)).toList());
      }
    }
    return rows;
  }
}
