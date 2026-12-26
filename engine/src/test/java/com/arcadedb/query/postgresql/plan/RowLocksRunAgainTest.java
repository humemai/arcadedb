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
import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A statement that finds its rows again because another transaction changed one gives back what the run before held (fork issue
 * #854): the runs together need more than the statement may use, each alone does not.
 */
class RowLocksRunAgainTest extends TestHelper {
  private static final int RUNS = 10;

  private final String cap = System.getProperty(BuildMemory.CAP_PROPERTY);

  @Override
  protected void beginTest() {
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
  }

  @AfterEach
  void restore() {
    AdvisoryLocks.clear();
    if (cap == null)
      System.clearProperty(BuildMemory.CAP_PROPERTY);
    else
      System.setProperty(BuildMemory.CAP_PROPERTY, cap);
  }

  /** One run writes about 6 MB to files. */
  @Test
  void aSelectForUpdate() {
    rows(5_000, 500);
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 16);
    final ChangingSession session = new ChangingSession();
    AdvisoryLocks.set(session);
    try (final ResultSet answer = database.command("postgresql", "SELECT id, n, s FROM t FOR UPDATE")) {
      long rows = 0;
      long changes = 0;
      for (; answer.hasNext(); rows++)
        changes += answer.next().<Number>getProperty("n").longValue();
      assertThat(rows).isEqualTo(5_000);
      assertThat(changes).isEqualTo(RUNS - 1);
    }
    assertThat(session.runs).isEqualTo(RUNS);
  }

  /** One run keeps about 13 MB, and such a list may have 64 MiB at the least. */
  @Test
  void anUpdateAndADelete() {
    rows(200, 64 * 1024);
    for (final String sql : new String[] { "UPDATE t SET n = n + 1", "DELETE FROM t" }) {
      final ChangingSession session = new ChangingSession();
      AdvisoryLocks.set(session);
      database.transaction(() -> database.command("postgresql", sql).close());
      assertThat(session.runs).as(sql).isEqualTo(RUNS);
      AdvisoryLocks.clear();
      try (final ResultSet answer = database.query("postgresql", "SELECT count(*) AS c, sum(n) AS n FROM t")) {
        final var row = answer.next();
        assertThat(row.<Number>getProperty("c").longValue()).isEqualTo(sql.startsWith("UPDATE") ? 200 : 0);
        if (sql.startsWith("UPDATE"))
          assertThat(row.<Number>getProperty("n").longValue()).isEqualTo(200 + RUNS - 1);
      }
    }
  }

  /** A join gives a parent once for each child, and the parent is locked once in a run (fork issue #942). */
  @Test
  void aRowThatAJoinGivesAgainIsLockedOnce() {
    family(3, 100);
    final CountingSession session = new CountingSession();
    AdvisoryLocks.set(session);
    for (final String clause : List.of("FOR UPDATE", "FOR UPDATE SKIP LOCKED")) {
      session.asked.clear();
      assertThat(count("SELECT c.id FROM p JOIN c ON c.pid = p.id " + clause)).as(clause).isEqualTo(300);
      assertThat(session.asked).as(clause).hasSize(303).allSatisfy((row, times) -> assertThat(times).as(clause + " " + row).isEqualTo(1));
    }
    // each table of a self join is asked for in its own mode
    session.asked.clear();
    assertThat(count("SELECT x.id FROM p AS x, p AS y FOR UPDATE OF x FOR KEY SHARE OF y")).isEqualTo(9);
    assertThat(session.asked).hasSize(3).allSatisfy((row, times) -> assertThat(times).isEqualTo(2));
  }

  /** The transaction that holds the parent ends between two children: the parent was skipped, and stays so for all of them. */
  @Test
  void aRowThatIsSkippedStaysSkippedForTheStatement() {
    family(2, 50);
    final CountingSession session = new CountingSession();
    session.busyOnce = true;
    AdvisoryLocks.set(session);
    assertThat(count("SELECT c.id FROM p JOIN c ON c.pid = p.id ORDER BY c.id FOR UPDATE OF p SKIP LOCKED")).isEqualTo(50);
    assertThat(session.asked).hasSize(2).allSatisfy((row, times) -> assertThat(times).isEqualTo(1));
  }

  /** The rows that are remembered stay within the memory cap, here 1 MiB: past it a row is locked again, and the answer is the same. */
  @Test
  void theLockedRowsAreRememberedWithinTheMemoryCap() {
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 64);
    family(20_000, 2);
    final CountingSession session = new CountingSession();
    AdvisoryLocks.set(session);
    assertThat(count("SELECT c.id FROM p JOIN c ON c.pid = p.id FOR UPDATE OF p")).isEqualTo(40_000);
    assertThat(session.asked).hasSize(20_000);
    assertThat(session.asked.values().stream().mapToInt(Integer::intValue).sum()).isBetween(20_001, 39_999);
  }

  private void family(final int parents, final int children) {
    database.command("postgresql", "CREATE TABLE p (id int PRIMARY KEY, n int)").close();
    database.command("postgresql", "CREATE TABLE c (id int PRIMARY KEY, pid int)").close();
    database.command("postgresql", "INSERT INTO p SELECT g, 0 FROM generate_series(1, " + parents + ") g").close();
    database.command("postgresql", "INSERT INTO c SELECT g, 1 + (g - 1) % " + parents + " FROM generate_series(1, " + parents * children + ") g")
        .close();
  }

  private long count(final String sql) {
    try (final ResultSet answer = database.command("postgresql", sql)) {
      long rows = 0;
      for (; answer.hasNext(); rows++)
        answer.next();
      return rows;
    }
  }

  private void rows(final int count, final int width) {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, n int, s text)").close();
    database.command("postgresql", "INSERT INTO t SELECT g, 0, repeat('s', " + width + ") || g FROM generate_series(1, " + count + ") g")
        .close();
  }

  /** Another transaction commits a change of the first row of each run but the last, just before the statement has its lock. */
  private final class ChangingSession extends LocksOnly {
    private int     runs;
    private boolean running;

    @Override
    public AdvisoryLocks.RowLock lockRow(final RID row, final AdvisoryLocks.RowMode mode, final boolean wait) {
      if (!running) {
        running = true;
        if (++runs < RUNS)
          CompletableFuture.runAsync(
              () -> database.transaction(() -> database.command("sql", "UPDATE " + row + " SET n = n + 1").close())).join();
      }
      return AdvisoryLocks.RowLock.TAKEN;
    }

    @Override
    public void runAgain() {
      running = false;
    }
  }

  /** Counts how often each row is asked for. */
  private static final class CountingSession extends LocksOnly {
    private final Map<RID, Integer> asked = new HashMap<>();
    private boolean                 busyOnce;

    @Override
    public AdvisoryLocks.RowLock lockRow(final RID row, final AdvisoryLocks.RowMode mode, final boolean wait) {
      asked.merge(row, 1, Integer::sum);
      final boolean busy = busyOnce;
      busyOnce = false;
      return busy ? AdvisoryLocks.RowLock.BUSY : AdvisoryLocks.RowLock.TAKEN;
    }
  }

  /** A session of a statement that takes no advisory lock. */
  private abstract static class LocksOnly implements AdvisoryLocks.Session {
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
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean tryLock(final long key, final int space, final boolean shared, final boolean transaction) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean unlock(final long key, final int space, final boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void unlockAll() {
    }
  }
}
