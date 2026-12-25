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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.catalog.Column;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A row that a transaction locked is at its commit what it was when it was locked, also when a writer that takes no row locks
 * changed it (fork issue #854).
 */
class LockedRowsTest extends TestHelper {
  private RID row;
  private RID neighbour;

  @BeforeEach
  void rows() {
    database.command("sql", "CREATE VERTEX TYPE acc");
    database.command("sql", "CREATE EDGE TYPE rel");
    database.transaction(() -> {
      row = database.newVertex("acc").set("n", 1).save().getIdentity();
      neighbour = database.newVertex("acc").set("n", 1).save().getIdentity();
    });
  }

  @Test
  void aWriteThatOverwritesAnotherOneFails() {
    for (final Runnable other : new Runnable[] { //
        () -> database.command("sql", "UPDATE " + row + " SET n = 10"), //
        () -> database.command("opencypher", "MATCH (a:acc) WHERE a.n < 100 SET a.n = 20"), //
        () -> database.lookupByRID(row, true).asVertex().modify().set("n", 30).save() }) {
      lock();
      inAnotherTransaction(other);
      final int written = value(row);
      // the literal of a program that computed it from what it read under the lock: the engine alone sees no conflict
      write(row, 5);
      assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class).hasMessageContaining("" + row);
      assertThat(value(row)).isEqualTo(written);
    }
  }

  @Test
  void aWriteToAnotherRowFailsToo() {
    // what the transaction writes elsewhere was computed from the row that it locked
    lock();
    inAnotherTransaction(() -> write(row, 10));
    write(neighbour, 5);
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class);
    assertThat(value(neighbour)).isEqualTo(1);
  }

  @Test
  void aRowThatIsDeletedIsChanged() {
    lock();
    inAnotherTransaction(() -> database.lookupByRID(row, true).delete());
    write(neighbour, 5);
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class);
  }

  @Test
  void whatTheTransactionAndTheWritersOfOtherRowsDoIsNoConflict() {
    lock();
    write(row, 5);
    write(row, 6);
    // the second lock is of the row as the transaction wrote it, which changes nothing about the first
    lockAgain();
    inAnotherTransaction(() -> write(neighbour, 10));
    database.commit();
    assertThat(value(row)).isEqualTo(6);
    assertThat(value(neighbour)).isEqualTo(10);

    lock();
    database.lookupByRID(row, true).delete();
    database.commit();
    assertThat(database.countType("acc", false)).isEqualTo(1);
  }

  @Test
  void aRowThatTheTransactionWroteFirstIsComparedByTheEngine() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    write(row, 5);
    lockAgain();
    database.commit();
    assertThat(value(row)).isEqualTo(5);

    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    write(row, 6);
    lockAgain();
    inAnotherTransaction(() -> write(row, 10));
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class);
    assertThat(value(row)).isEqualTo(10);
  }

  @Test
  void anEdgeOfALockedRowIsNoChangeOfTheRow() {
    lock();
    inAnotherTransaction(() -> {
      final var vertex = database.lookupByRID(row, true).asVertex();
      vertex.newEdge("rel", vertex).save();
    });
    write(neighbour, 5);
    database.commit();
    assertThat(value(neighbour)).isEqualTo(5);
  }

  @Test
  void aTransactionThatWroteNothingCommits() {
    lock();
    inAnotherTransaction(() -> write(row, 10));
    database.commit();
    assertThat(value(row)).isEqualTo(10);
  }

  /** Another transaction may change such a row while it is locked, and only that it is still there is checked. */
  @Test
  void aRowLockedForItsKeyMayChange() {
    for (final RowMode raised : new RowMode[] { null, RowMode.SHARE }) {
      database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
      lockAgain(RowMode.KEY_SHARE);
      if (raised != null)
        lockAgain(raised);
      inAnotherTransaction(() -> write(row, 10 + database.lookupByRID(row, true).asVertex().getInteger("n")));
      write(neighbour, 5);
      if (raised == null)
        database.commit();
      else
        assertThatThrownBy(database::commit).as("a stronger lock that came later").isInstanceOf(ConcurrentModificationException.class);
    }

    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    lockAgain(RowMode.KEY_SHARE);
    inAnotherTransaction(() -> database.lookupByRID(row, true).delete());
    write(neighbour, 6);
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class);
  }

  @Test
  void aMarkTakesBackTheRowsThatCameAfterIt() {
    lock();
    final LockedRows locked = LockedRows.of((DatabaseInternal) database);
    final var mark = locked.mark();
    assertThat(mark.hasGrown()).isFalse();
    locked.add(neighbour, Column.contentOf(database.lookupByRID(neighbour, true).asDocument()), RowMode.UPDATE);
    assertThat(mark.hasGrown()).isTrue();
    mark.restore();
    assertThat(mark.hasGrown()).isFalse();

    inAnotherTransaction(() -> write(neighbour, 10));
    write(row, 5);
    database.commit();
    assertThat(value(row)).isEqualTo(5);
  }

  private void lock() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    lockAgain();
  }

  private void lockAgain() {
    lockAgain(RowMode.UPDATE);
  }

  private void lockAgain(final RowMode mode) {
    LockedRows.of((DatabaseInternal) database).add(row, Column.contentOf(database.lookupByRID(row, true).asDocument()), mode);
  }

  private void write(final RID rid, final int n) {
    database.lookupByRID(rid, true).asVertex().modify().set("n", n).save();
  }

  private int value(final RID rid) {
    return database.lookupByRID(rid, true).asVertex().getInteger("n");
  }

  private void inAnotherTransaction(final Runnable change) {
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Thread thread = new Thread(() -> {
      try {
        database.transaction(change::run);
      } catch (final Throwable e) {
        failure.set(e);
      }
    });
    thread.start();
    try {
      thread.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
    assertThat(failure.get()).isNull();
  }
}
