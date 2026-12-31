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

import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.exception.NeedRetryException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a transaction owes the schema is done when it has committed from Java, without a statement after it (fork issue #831).
 */
class OwedAfterTransactionTest extends TestHelper {
  private List<Object> rows(final String sql) {
    final List<Object> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext())
        rows.add(resultSet.next().toMap());
    }
    return rows;
  }

  private long hiddenTables() {
    return database.getSchema().getTypes().stream()
        .filter(type -> TablesSetAside.isSetAside(type.getName()) && !TablesSetAside.MARKS.equals(type.getName())).count();
  }

  private interface Action {
    void run() throws Exception;
  }

  /**
   * Runs {@code action} while this thread holds the lock under which the engine does what ended transactions owe, as a session
   * does that is building an index again. Taken by reflection: whoever really holds it also holds the database lock at every
   * point where a test can stop it.
   */
  private void whileASettleIsHeldUp(final Action action) throws Exception {
    rows("SELECT 1");
    final Field field = PostgreSQLQueryEngine.class.getDeclaredField("settling");
    field.setAccessible(true);
    final ReentrantLock settling = (ReentrantLock) field.get(
        ((DatabaseInternal) database).getQueryEngine(PostgreSQLQueryEngine.ENGINE_NAME));
    settling.lock();
    try {
      action.run();
    } finally {
      settling.unlock();
    }
  }

  private void tableWithARow() {
    rows("CREATE TABLE t (id integer)");
    rows("INSERT INTO t VALUES (1)");
  }

  @Test
  void transactionDropsTheTableThatItDropped() {
    tableWithARow();
    database.transaction(() -> rows("DROP TABLE t"));
    assertThat(hiddenTables()).isZero();
  }

  @Test
  void commitDropsTheTableThatWasDropped() {
    tableWithARow();
    database.begin();
    rows("DROP TABLE t");
    assertThat(hiddenTables()).isOne();
    database.commit();
    assertThat(hiddenTables()).isZero();
  }

  @Test
  void aLaterStatementDropsTheTableThatAnAsynchronousTransactionDropped() {
    tableWithARow();
    database.async().transaction(() -> rows("DROP TABLE t"));
    database.async().waitCompletion();
    // a worker leaves it: it cannot do all that may be owed, such as building an index again
    assertThat(hiddenTables()).isOne();
    rows("SELECT 1");
    assertThat(hiddenTables()).isZero();
  }

  @Test
  void aCommitOnAnAsynchronousWorkerDoesNotWaitForASettle() throws Exception {
    rows("CREATE TABLE u (id integer)");
    whileASettleIsHeldUp(() -> {
      database.async().transaction(() -> rows("DROP TABLE u"));
      assertThat(database.async().waitCompletion(10_000)).isTrue();
    });
  }

  @Test
  void aCommitWithNothingToFinishDoesNotWaitForASettle() throws Exception {
    whileASettleIsHeldUp(() -> {
      final FutureTask<Void> commit = new FutureTask<>(() -> {
        database.transaction(() -> {
          rows("CREATE TABLE v (id integer)");
          rows("CREATE INDEX v_i ON v (id)");
        });
        return null;
      });
      final Thread other = new Thread(commit);
      other.setDaemon(true);
      other.start();
      commit.get(10, TimeUnit.SECONDS);
    });
  }

  @Test
  void aTransactionStartedByACompletionCallbackRecognizesItsOwnIndex() throws Exception {
    rows("CREATE TABLE t (id integer)");
    rows("CREATE INDEX i ON t (id)");
    final FutureTask<Void> rename = new FutureTask<>(() -> {
      database.transaction(() -> {
        rows("ALTER INDEX i RENAME TO j");
        rows("ALTER INDEX j RENAME TO k");
      });
      return null;
    });
    database.begin();
    ((DatabaseInternal) database).getTransaction().addAfterCompletionCallbackIfAbsent("rename", rename);
    // Commit runs callbacks under the read lock. Take the write lock first so the two renames can reenter it.
    database.executeInWriteLock(() -> {
      database.commit();
      return null;
    });
    // Surface the original exception if the synchronous callback failed.
    rename.get(0, TimeUnit.SECONDS);
    rows("DROP INDEX k");
    assertThat(database.getSchema().getType("t").getPolymorphicIndexByProperties("id")).isNull();
  }

  @Test
  void anAlterThatStillOwesAnIndexRestoreKeepsTheHoldThroughCommit() throws Exception {
    rows("CREATE TABLE t (a int, b int)");
    rows("CREATE INDEX ib ON t (b)");
    rows("INSERT INTO t VALUES (-1, 1)");
    final AtomicBoolean held = new AtomicBoolean();
    try (final var other = Executors.newSingleThreadExecutor()) {
      other.submit(() -> rows("BEGIN")).get(10, TimeUnit.SECONDS);
      try {
        database.begin();
        rows("CREATE TABLE x (i int)");
        assertThatThrownBy(() -> rows("ALTER TABLE t DROP COLUMN b, ADD CHECK (a > 0)"))
            .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("23514"));
        assertThatThrownBy(() -> rows("CREATE UNIQUE INDEX i ON t (a)"))
            .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("55P03"));
        database.transaction(() -> assertThatThrownBy(() -> rows("CREATE INDEX ib ON t (a)"))
            .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("55P03")), false);
        rows("CREATE INDEX x_i ON x (i)");
        final var type = database.getSchema().getType("t");
        // After the transaction has ended but before it can restore the old index declarations.
        ((DatabaseInternal) database).getTransaction().addAfterCompletionCallbackIfAbsent("test", () -> {
          try {
            held.set(other.submit(() -> {
              try {
                PostgreSQLQueryEngine.requireSettledIndexes(database, type);
                return false;
              } catch (final RuntimeException failure) {
                return "55P03".equals(PostgreSQLErrors.sqlState(failure));
              }
            }).get(10, TimeUnit.SECONDS));
          } catch (final Exception failure) {
            throw new AssertionError(failure);
          }
        });
        database.commit();
        assertThat(held).isTrue();
        other.submit(() -> rows("CREATE UNIQUE INDEX i ON t (a)")).get(10, TimeUnit.SECONDS);
      } finally {
        other.submit(() -> rows("ROLLBACK")).get(10, TimeUnit.SECONDS);
      }
    }
    rows("DROP INDEX ib");
  }

  @Test
  void aCommittedIndexDoesNotWaitForTheNextAutocommitStatement() throws Exception {
    rows("CREATE TABLE t (id integer)");
    rows("CREATE INDEX i ON t (id)");
    whileASettleIsHeldUp(() -> {
      database.async().transaction(() -> rows("ALTER INDEX i RENAME TO j"));
      assertThat(database.async().waitCompletion(10_000)).isTrue();
    });
    database.transaction(() -> rows("ALTER INDEX j RENAME TO k"));
    rows("DROP INDEX k");
  }

  @Test
  void aForeignRollbackReleasesTheIndexWithoutRunningTheAbandonedRenameUndo() throws Exception {
    rows("CREATE TABLE t (id integer)");
    rows("CREATE INDEX i ON t (id)");
    // Keep the worker idle so an actual sweep cannot race this foreign rollback.
    try (final var owner = Executors.newSingleThreadExecutor()) {
      final TransactionContext transaction = owner.submit(() -> {
        database.begin();
        rows("ALTER INDEX i RENAME TO j");
        return ((DatabaseInternal) database).getTransaction();
      }).get(10, TimeUnit.SECONDS);
      transaction.rollback();
    }
    rows("ALTER INDEX j RENAME TO k");
    rows("DROP INDEX k");
  }

  @Test
  void transactionFinishesAlterTable() {
    rows("CREATE TABLE t (id serial, v integer)");
    assertThat(database.countType(Sequences.TYPE_NAME, false)).isOne();
    database.transaction(() -> rows("ALTER TABLE t DROP COLUMN id"));
    assertThat(database.countType(Sequences.TYPE_NAME, false)).isZero();
  }

  @Test
  void aFinishingStepThatFailsLeavesTheCommitAndRunsNothingAgain() {
    tableWithARow();
    final AfterRecordReadListener refuse = record -> {
      if (TablesSetAside.isSetAside(record.asDocument().getTypeName()))
        throw new IllegalStateException("cannot read a row of the dropped table");
      return record;
    };
    database.getEvents().registerListener(refuse);
    try {
      final AtomicInteger runs = new AtomicInteger();
      final AtomicInteger committed = new AtomicInteger();
      database.transaction(() -> {
        runs.incrementAndGet();
        rows("DROP TABLE t");
      }, false, 3, committed::incrementAndGet, null);
      assertThat(runs).hasValue(1);
      assertThat(committed).hasValue(1);
      assertThat(database.getSchema().existsType("t")).isFalse();
      // it stayed: the step did fail
      assertThat(hiddenTables()).isOne();
    } finally {
      database.getEvents().unregisterListener(refuse);
    }
    // kept for a later statement
    rows("SELECT 1");
    assertThat(hiddenTables()).isZero();
  }

  @Test
  void aCommitDoesNothingOfWhatOtherTransactionsOwe() {
    database.begin();
    rows("CREATE TABLE made (id integer)");
    // rolled back under the database lock, which the take-back needs: it is left to a later statement
    ((DatabaseInternal) database).executeInReadLock(() -> {
      database.rollback();
      return null;
    });

    database.transaction(() -> database.command("sql", "CREATE DOCUMENT TYPE other").close());
    assertThat(database.getSchema().existsType("made")).isTrue();
    rows("SELECT 1");
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void aStatementOfAnotherSessionDoesNotRunBeforeWhatACommitFinishes() throws Exception {
    tableWithARow();
    final AtomicLong seen = new AtomicLong(-1);
    final Thread other = new Thread(() -> {
      rows("SELECT 1");
      seen.set(hiddenTables());
    });
    other.setDaemon(true);
    database.transaction(() -> {
      rows("DROP TABLE t");
      // runs after what the engine registered, while this commit still holds the database lock
      ((DatabaseInternal) database).getTransaction().addAfterCompletionCallbackIfAbsent("test", () -> {
        other.start();
        // until the other statement is done, or waits for a lock
        final long deadline = System.nanoTime() + 10_000_000_000L;
        while (other.isAlive() && other.getState() != Thread.State.WAITING && other.getState() != Thread.State.TIMED_WAITING
            && System.nanoTime() < deadline)
          Thread.onSpinWait();
      });
    });
    other.join(10_000);
    assertThat(seen).hasValue(0);
  }

  @Test
  void aDropThatFailsAtTheCountersIsFinishedByALaterStatement() {
    rows("CREATE TABLE t (id serial)");
    rows("INSERT INTO t DEFAULT VALUES");
    final AtomicInteger refused = new AtomicInteger();
    final BeforeRecordDeleteListener refuse = record -> {
      if (Sequences.TYPE_NAME.equals(record.asDocument().getTypeName()) && refused.incrementAndGet() == 1)
        throw new IllegalStateException("refused");
      return true;
    };
    database.getEvents().registerListener(refuse);
    try {
      database.transaction(() -> rows("DROP TABLE t"));
      rows("SELECT 1");
    } finally {
      database.getEvents().unregisterListener(refuse);
    }
    assertThat(refused).hasPositiveValue();
    assertThat(hiddenTables()).isZero();
    assertThat(database.countType(Sequences.TYPE_NAME, false)).isZero();
  }

  @Test
  void theFinishOfAnInterruptedCommitRunsWithTheFlagCleared() {
    tableWithARow();
    final AtomicBoolean seen = new AtomicBoolean();
    final AtomicBoolean interrupted = new AtomicBoolean();
    final AfterRecordReadListener look = record -> {
      if (TablesSetAside.isSetAside(record.asDocument().getTypeName())) {
        seen.set(true);
        interrupted.compareAndSet(false, Thread.currentThread().isInterrupted());
      }
      return record;
    };
    database.getEvents().registerListener(look);
    try {
      database.transaction(() -> {
        rows("DROP TABLE t");
        ((DatabaseInternal) database).getTransaction()
            .addAfterCompletionCallbackIfAbsent("test", () -> Thread.currentThread().interrupt());
      });
      assertThat(Thread.interrupted()).isTrue();
    } finally {
      database.getEvents().unregisterListener(look);
    }
    assertThat(seen).isTrue();
    assertThat(interrupted).isFalse();
  }
  @Test
  void rollbackTakesBackTheTableThatWasMade() {
    database.begin();
    rows("CREATE TABLE made (id integer)");
    database.rollback();
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void rollbackGivesTheDroppedTableItsNameBack() {
    tableWithARow();
    database.begin();
    rows("DROP TABLE t");
    database.rollback();
    assertThat(database.getSchema().existsType("t")).isTrue();
    assertThat(hiddenTables()).isZero();
  }

  @Test
  void aCommitThatFailsTakesBackWhatItsTransactionChanged() {
    database.begin();
    rows("CREATE TABLE made (id integer)");
    ((DatabaseInternal) database).getTransaction().addBeforeCommitCallbackIfAbsent("test", () -> {
      throw new IllegalStateException("refused");
    });
    assertThatThrownBy(() -> database.commit()).hasMessageContaining("refused");
    if (database.isTransactionActive())
      database.rollback();
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void aTransactionThatMetAConflictAfterASchemaChangeIsRunAgain() {
    final AtomicInteger runs = new AtomicInteger();
    database.transaction(() -> {
      rows("CREATE TABLE made (id integer)");
      if (runs.incrementAndGet() == 1)
        throw new NeedRetryException("conflict");
    });
    assertThat(runs).hasValue(2);
    assertThat(database.getSchema().existsType("made")).isTrue();
  }
}
