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

import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowLock;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static com.arcadedb.query.postgresql.AdvisoryLocks.RowMode.KEY_SHARE;
import static com.arcadedb.query.postgresql.AdvisoryLocks.RowMode.NO_KEY_UPDATE;
import static com.arcadedb.query.postgresql.AdvisoryLocks.RowMode.SHARE;
import static com.arcadedb.query.postgresql.AdvisoryLocks.RowMode.UPDATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The locks of rows in the table of the advisory locks (fork issue #854). */
class PostgresRowLockTableTest {
  private static final RID ROW = new RID(3, 7);

  /** The common pool has one thread on a machine with two cores, and two sessions that wait for each other need two. */
  private static final Executor OWN_THREAD = task -> new Thread(task).start();

  private final PostgresAdvisoryLocks         table  = PostgresAdvisoryLocks.of("rows", "table");
  // nothing here waits that long: a wait that never ends fails the test
  private final PostgresAdvisoryLocks.Session holder = table.newSession(() -> 20_000, () -> 0, () -> null);
  // a request that conflicts ends with 55P03 instead of waiting for ever
  private final PostgresAdvisoryLocks.Session other  = table.newSession(() -> 1, () -> 0, () -> null);

  @AfterEach
  void close() {
    holder.close();
    other.close();
  }

  /** The table of PostgreSQL's manual, "Conflicting Row-Level Locks". */
  @Test
  void theModesConflictAsInPostgreSql() {
    final boolean[][] conflicts = { //
        { false, false, false, true }, //
        { false, false, true, true }, //
        { false, true, true, true }, //
        { true, true, true, true } };
    for (final RowMode held : RowMode.values())
      for (final RowMode wanted : RowMode.values()) {
        assertThat(holder.lockRow(ROW, held, true)).isEqualTo(RowLock.TAKEN);
        if (conflicts[wanted.ordinal()][held.ordinal()])
          assertRefused(wanted);
        else
          assertThat(other.lockRow(ROW, wanted, true)).as("%s beside %s", wanted, held).isEqualTo(RowLock.TAKEN);
        holder.endTransaction();
        other.endTransaction();
      }
  }

  @Test
  void aRowKeepsItsStrongestModeUntilTheTransactionEnds() {
    holder.lockRow(ROW, KEY_SHARE, true);
    assertThat(other.lockRow(ROW, NO_KEY_UPDATE, true)).isEqualTo(RowLock.TAKEN);
    other.endTransaction();
    holder.lockRow(ROW, UPDATE, true);
    holder.lockRow(ROW, SHARE, true);
    assertRefused(KEY_SHARE);
    // the functions release locks of their own only
    holder.unlockAll();
    assertRefused(KEY_SHARE);
    holder.endTransaction();
    assertThat(other.lockRow(ROW, UPDATE, true)).isEqualTo(RowLock.TAKEN);
  }

  @Test
  void aRowIsNoAdvisoryLock() {
    holder.lockRow(ROW, UPDATE, true);
    for (final int space : new int[] { AdvisoryLocks.BIGINT, AdvisoryLocks.TWO_INTEGERS })
      assertThat(other.tryLock(ROW.getPosition(), space, false, true)).isTrue();
    assertThat(other.lockRow(new RID(4, 7), UPDATE, true)).isEqualTo(RowLock.TAKEN);
    assertThat(other.lockRow(new RID(3, 8), UPDATE, true)).isEqualTo(RowLock.TAKEN);
    assertRefused(UPDATE);
  }

  @Test
  void aStatementThatIsRunAgainKeepsItsRows() {
    holder.startStatement();
    holder.lockRow(ROW, UPDATE, true);
    holder.runAgain();
    holder.lockRow(ROW, UPDATE, true);
    holder.endStatement();
    assertRefused(UPDATE);
    holder.endTransaction();
    assertThat(other.lockRow(ROW, UPDATE, true)).isEqualTo(RowLock.TAKEN);
  }

  @Test
  void aTransactionLocksAFixedNumberOfRows() {
    for (int i = 0; i < AdvisoryLocks.MAX_ROW_LOCKS; i++)
      assertThat(holder.lockRow(new RID(3, i), SHARE, true)).isEqualTo(RowLock.TAKEN);
    assertThat(holder.lockRow(new RID(3, AdvisoryLocks.MAX_ROW_LOCKS), SHARE, true)).isEqualTo(RowLock.FULL);
    // it did not lock the row, and it still raises the mode of one that it has
    assertThat(other.lockRow(new RID(3, AdvisoryLocks.MAX_ROW_LOCKS), UPDATE, true)).isEqualTo(RowLock.TAKEN);
    assertThat(holder.lockRow(ROW, UPDATE, true)).isEqualTo(RowLock.TAKEN);
    assertRefused(KEY_SHARE);
    assertThat(holder.lockRow(new RID(3, AdvisoryLocks.MAX_ROW_LOCKS), UPDATE, false)).as("SKIP LOCKED leaves it out").isEqualTo(RowLock.BUSY);
    // the limit is one of a transaction
    holder.endTransaction();
    assertThat(holder.lockRow(ROW, UPDATE, true)).isEqualTo(RowLock.TAKEN);
  }

  @Test
  void twoSessionsThatRaiseOneRowAreADeadlock() throws Exception {
    final PostgresAdvisoryLocks.Session second = table.newSession(() -> 20_000, () -> 0, () -> null);
    try {
      holder.lockRow(ROW, SHARE, true);
      second.lockRow(ROW, SHARE, true);
      final CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(() -> raise(holder), OWN_THREAD);
      final CompletableFuture<Boolean> next = CompletableFuture.supplyAsync(() -> raise(second), OWN_THREAD);
      // the one that finds the cycle fails and lets its lock go, so the other one goes on
      assertThat(first.get(1, TimeUnit.MINUTES)).isNotEqualTo(next.get(1, TimeUnit.MINUTES));
    } finally {
      second.close();
    }
  }

  /** Whether the session got the row for itself; if not it was the victim of a deadlock, and its transaction ended. */
  private static boolean raise(final PostgresAdvisoryLocks.Session session) {
    try {
      return session.lockRow(ROW, UPDATE, true) == RowLock.TAKEN;
    } catch (final PostgreSQLEvaluationException e) {
      assertThat(e.getSqlState()).isEqualTo("40P01");
      session.endTransaction();
      return false;
    }
  }

  @Test
  void aRequestThatDoesNotWaitIsAnsweredAtOnce() throws Exception {
    holder.lockRow(ROW, SHARE, true);
    assertThat(other.lockRow(ROW, SHARE, false)).isEqualTo(RowLock.TAKEN);
    assertThat(other.lockRow(ROW, UPDATE, false)).isEqualTo(RowLock.BUSY);
    // it left no place in the queue behind, and what it had it still has
    other.endTransaction();
    assertThat(holder.lockRow(ROW, UPDATE, false)).isEqualTo(RowLock.TAKEN);
    assertThat(other.lockRow(ROW, KEY_SHARE, false)).isEqualTo(RowLock.BUSY);
    assertThat(holder.lockRow(ROW, UPDATE, false)).as("its own").isEqualTo(RowLock.TAKEN);
  }

  private void assertRefused(final RowMode mode) {
    assertThatThrownBy(() -> other.lockRow(ROW, mode, true)).as("%s", mode).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("55P03"));
  }
}
