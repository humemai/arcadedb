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
package com.arcadedb.database;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.exception.TransactionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link TransactionContext#refreshPage}: a transaction that wrote to a page reads the record that another transaction changed on it
 * since, and keeps what it wrote itself (fork issue #854).
 */
class TransactionRefreshPageTest extends TestHelper {
  private final List<RID> rows = new ArrayList<>();

  @BeforeEach
  void rowsOfOnePage() {
    database.getSchema().buildDocumentType().withName("t").withTotalBuckets(1).create();
    database.transaction(() -> {
      for (int i = 0; i < 5; i++)
        rows.add(insert(0));
    });
  }

  @Test
  void anUpdateOfTheTransactionStays() {
    begin();
    write(1, 5);
    inAnotherTransaction(() -> write(0, 7));
    assertThat(value(0)).as("the image of the page is as old as the first write to it").isZero();
    refresh(0);
    assertThat(value(0)).isEqualTo(7);
    assertThat(value(1)).isEqualTo(5);
    write(0, value(0) + 1);
    write(1, 6);
    database.commit();
    assertThat(values()).containsExactly(8, 6, 0, 0, 0);
  }

  @Test
  void anInsertOfTheTransactionStays() {
    begin();
    rows.add(insert(5));
    inAnotherTransaction(() -> write(0, 7));
    refresh(0);
    assertThat(value(0)).isEqualTo(7);
    assertThat(value(5)).isEqualTo(5);
    write(0, 8);
    database.commit();
    assertThat(values()).containsExactly(8, 0, 0, 0, 0, 5);
  }

  @Test
  void theInsertsOfBothTransactionsStay() {
    begin();
    final RID own = insert(5);
    inAnotherTransaction(() -> rows.add(insert(6)));
    refresh(0);
    rows.add(own);
    assertThat(values()).containsExactly(0, 0, 0, 0, 0, 6, 5);
    database.commit();
    assertThat(values()).containsExactly(0, 0, 0, 0, 0, 6, 5);
  }

  @Test
  void aDeleteOfTheTransactionStays() {
    begin();
    database.lookupByRID(rows.get(1), true).delete();
    inAnotherTransaction(() -> write(0, 7));
    refresh(0);
    assertThat(value(0)).isEqualTo(7);
    assertThatThrownBy(() -> value(1)).isInstanceOf(RecordNotFoundException.class);
    write(0, 8);
    database.commit();
    rows.remove(1);
    assertThat(values()).containsExactly(8, 0, 0, 0);
    assertThat(database.countType("t", false)).isEqualTo(4);
  }

  @Test
  void aRecordThatAnotherTransactionDeletedIsGone() {
    begin();
    write(1, 5);
    inAnotherTransaction(() -> database.lookupByRID(rows.get(0), true).delete());
    assertThat(value(0)).isZero();
    refresh(0);
    assertThatThrownBy(() -> value(0)).isInstanceOf(RecordNotFoundException.class);
    database.commit();
    rows.removeFirst();
    assertThat(values()).containsExactly(5, 0, 0, 0);
  }

  @Test
  void aPageIsRefreshedAsOftenAsItIsAsked() {
    begin();
    write(1, 5);
    for (int n = 1; n <= 3; n++) {
      final int written = n;
      inAnotherTransaction(() -> write(0, written));
      refresh(0);
      assertThat(value(0)).isEqualTo(n);
    }
    // the last change comes after the last refresh: the commit still merges it, as without a refresh
    inAnotherTransaction(() -> write(2, 9));
    database.commit();
    assertThat(values()).containsExactly(3, 5, 9, 0, 0);
  }

  @Test
  void aWriteToTheRecordThatAnotherTransactionChangedIsAConflict() {
    begin();
    write(1, 5);
    inAnotherTransaction(() -> {
      write(0, 7);
      write(1, 7);
    });
    assertThatThrownBy(() -> refresh(0)).isInstanceOf(ConcurrentModificationException.class);
    // its own page is gone by then, so what it wrote cannot be committed
    assertThatThrownBy(database::commit).isInstanceOf(TransactionException.class);
    if (database.isTransactionActive())
      database.rollback();
    assertThat(values()).containsExactly(7, 7, 0, 0, 0);
  }

  @Test
  void aPageThatCannotBeReplayedIsAConflict() {
    // as for a transaction whose writes are more than what is kept to replay them
    ((DatabaseInternal) database).getConfiguration().setValue(GlobalConfiguration.TX_PAGE_SLOT_MERGE, false);
    begin();
    // an insert is on the page at once, an update waits for the commit
    insert(9);
    inAnotherTransaction(() -> write(0, 7));
    assertRefused();
    assertThat(values()).containsExactly(7, 0, 0, 0, 0);
  }

  @Test
  void aSnapshotStaysAsItIs() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    write(1, 5);
    inAnotherTransaction(() -> write(0, 7));
    assertThat(value(0)).isZero();
    assertRefused();
    assertThat(values()).containsExactly(7, 0, 0, 0, 0);
  }

  private void assertRefused() {
    assertThatThrownBy(() -> refresh(0)).isInstanceOf(ConcurrentModificationException.class);
    database.rollback();
  }

  private void begin() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
  }

  private void refresh(final int row) {
    final RID rid = rows.get(row);
    ((DatabaseInternal) database).getTransaction().refreshPage((LocalBucket) database.getSchema().getBucketById(rid.getBucketId()), rid);
  }

  private RID insert(final int n) {
    return database.newDocument("t").set("n", n).save().getIdentity();
  }

  private void write(final int row, final int n) {
    database.lookupByRID(rows.get(row), true).asDocument().modify().set("n", n).save();
  }

  private int value(final int row) {
    return database.lookupByRID(rows.get(row), true).asDocument().getInteger("n");
  }

  private List<Integer> values() {
    final List<Integer> values = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++)
      values.add(value(i));
    return values;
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
