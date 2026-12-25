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

import com.arcadedb.database.CommitCheck;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.utility.IntHashSet;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The rows that a transaction locked to change them later, checked at its commit (fork issue #854). Every write of the language
 * waits for the lock of a row, but a write of {@code sql}, openCypher, the Java API, or another server does not. A program that
 * reads a row under its lock, computes, and writes a literal would overwrite such a write without an error, because the engine
 * compares a row with what it was when it was written, not when it was locked. So the commit finds every locked row as it was when
 * it was locked, or fails with {@code 40001}. What the transaction wrote to the row itself is not committed yet, so it does not
 * count.
 */
final class LockedRows implements CommitCheck {
  private final DatabaseInternal database;
  /** Of a row that was locked with {@code FOR KEY SHARE}: another transaction may change it, only not delete it. */
  private static final Object THERE = new Object();

  /** The fingerprint of the content of each row when it was locked, or {@link #THERE}. */
  private final Map<RID, Object> rows = new LinkedHashMap<>();

  private LockedRows(final DatabaseInternal database) {
    this.database = database;
  }

  /** The locked rows of the transaction of this thread. */
  static LockedRows of(final DatabaseInternal database) {
    return database.getTransaction().commitCheck(LockedRows.class.getName(), () -> new LockedRows(database));
  }

  /**
   * Adds a row, unless the transaction locked or wrote it before: the engine compares a row that it wrote with what it was then.
   *
   * @param content the fingerprint of its content as the transaction reads it once it has the lock, see {@link Column#contentOf}: what
   *                the transaction that held the lock before committed is no change
   * @param mode    the mode it is locked in
   */
  void add(final RID row, final Long content, final AdvisoryLocks.RowMode mode) {
    if ((!rows.containsKey(row) || rows.get(row) == THERE) && database.getTransaction().getWrittenRecord(row) == null)
      rows.put(row, mode == AdvisoryLocks.RowMode.KEY_SHARE ? THERE : content);
  }

  @Override
  public void filesToLock(final IntHashSet files) {
    for (final RID row : rows.keySet())
      files.add(row.getBucketId());
  }

  @Override
  public void checkCommitted() {
    for (final Map.Entry<RID, Object> row : rows.entrySet()) {
      final Long now = contentNow(row.getKey());
      if (row.getValue() == THERE ? now == null : !Objects.equals(row.getValue(), now))
        throw new ConcurrentModificationException("Row " + row.getKey()
            + ", which this transaction locked, was changed by a transaction that takes no row locks. Please retry the operation");
    }
  }

  private Long contentNow(final RID row) {
    try {
      return Column.contentOf(database.lookupByRID(row, true).asDocument());
    } catch (final RecordNotFoundException deleted) {
      return null;
    }
  }

  @Override
  public RuntimeException replicaRefusal() {
    // only the leader locks rows, so it stopped being that since: another transaction may have changed them on the new one
    return new ConcurrentModificationException("The server is no longer the leader of the cluster, so the rows that this transaction"
        + " locked are not locked any more. Please retry the operation on the leader");
  }

  /** A statement that is taken back keeps its locks but not its rows: over the protocol only a rollback can follow it. */
  @Override
  public Mark mark() {
    final int size = rows.size();
    return new Mark() {
      @Override
      public boolean hasGrown() {
        return rows.size() > size;
      }

      @Override
      public void restore() {
        int index = 0;
        for (final Iterator<RID> iterator = rows.keySet().iterator(); iterator.hasNext(); ++index) {
          iterator.next();
          if (index >= size)
            iterator.remove();
        }
      }
    };
  }
}
