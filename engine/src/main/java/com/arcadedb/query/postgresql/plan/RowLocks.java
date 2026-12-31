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

import com.arcadedb.database.Binary;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.RID;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.query.postgresql.AdvisoryLocks;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * The row locks of a statement (fork issue #854): taken in the lock table of the session, on the leader of a cluster, and held until
 * the transaction ends.
 */
final class RowLocks {
  private final DatabaseInternal      database;
  private final AdvisoryLocks.Session session;
  /** Whether the statement asks for the locks, and is no write that takes them on its way. */
  private final boolean                asked;

  /**
   * A row that a statement read and wants to write.
   *
   * @param content its fingerprint as the statement read it
   */
  record Read(RID row, Long content, AdvisoryLocks.RowMode mode) {
  }

  /** What became of a row. */
  enum Outcome {
    /** Locked, and still the one that the statement read. */
    AS_READ,
    /** Locked, but another transaction changed it since: the statement has to read again, and then reads the committed row. */
    CHANGED,
    /** Not locked: another transaction holds it, and the clause says {@code SKIP LOCKED}. */
    SKIPPED
  }

  private RowLocks(final DatabaseInternal database, final AdvisoryLocks.Session session, final boolean asked) {
    this.database = database;
    this.session = session;
    this.asked = asked;
  }

  /** For a locking clause: refused where the lock would hold nothing, without a session and on a follower. */
  static RowLocks asked(final DatabaseInternal database) {
    final AdvisoryLocks.Session session = AdvisoryLocks.current();
    if (session == null)
      throw new PostgreSQLFeatureNotSupportedException("A locking clause takes locks of the session, which only a connection over the"
          + " PostgreSQL protocol has", "Connect with a PostgreSQL driver, or leave the clause out");
    if (database.isFollower()) {
      final String leader = session.leader();
      throw new PostgreSQLFeatureNotSupportedException("A locking clause is not supported on a follower: only the leader of the cluster"
          + " locks rows", "Connect to the leader" + (leader == null ? "" : ", which is server '" + leader + "'"));
    }
    return new RowLocks(database, session, true);
  }

  /**
   * For a write: {@code null} without a session, as through the Java API, and on a follower. The commit alone finds a conflict there.
   */
  static RowLocks ofWrite(final DatabaseInternal database) {
    final AdvisoryLocks.Session session = AdvisoryLocks.current();
    return session == null || database.isFollower() ? null : new RowLocks(database, session, false);
  }

  /**
   * Runs {@code attempt}, which finds rows and locks each with {@link #lock}, until none of them changed between its read and its
   * lock. The locks are kept from one run to the next, those of the advisory lock functions that it calls too.
   *
   * @param attempt answers {@code null} when a row changed
   */
  <T> T untilLocked(final Supplier<T> attempt) {
    final boolean started = session.startStatement();
    try {
      while (true) {
        final T answer = attempt.get();
        if (answer != null)
          return answer;
        session.runAgain();
      }
    } finally {
      if (started)
        session.endStatement();
    }
  }

  /** Locks a row for a write, which waits while another transaction holds it. */
  boolean lock(final Read read) {
    return lock(read.row(), read.content(), read.mode(), AdvisoryLocks.RowWait.WAIT, null) == Outcome.AS_READ;
  }

  /**
   * Locks a row.
   *
   * @param held    what to do while another transaction holds it
   * @param content the fingerprint of the row as the statement read it
   * @param table   the name of its table
   */
  Outcome lock(final RID row, final Long content, final AdvisoryLocks.RowMode mode, final AdvisoryLocks.RowWait held, final String table) {
    // a lightweight edge is no record: nothing can change it
    if (row.getPosition() < 0)
      return Outcome.AS_READ;
    final AdvisoryLocks.RowLock lock = session.lockRow(row, mode, held == AdvisoryLocks.RowWait.WAIT);
    if (lock == AdvisoryLocks.RowLock.BUSY) {
      if (held == AdvisoryLocks.RowWait.SKIP_LOCKED)
        return Outcome.SKIPPED;
      throw new PostgreSQLEvaluationException("55P03", "could not obtain lock on row in relation \"" + table + "\"");
    }
    if (lock == AdvisoryLocks.RowLock.FULL) {
      if (asked)
        throw new PostgreSQLEvaluationException("53200", "a transaction cannot lock more than " + AdvisoryLocks.MAX_ROW_LOCKS
            + " rows. Hint: Lock fewer rows, or take one lock for all of them with pg_advisory_xact_lock(key)");
      // a write of more rows goes on without locks: its commit fails when another transaction changed one of them
      return Outcome.AS_READ;
    }
    final boolean asRead = isStill(row, content);
    // a write is compared by the engine. Without a transaction the locks end with the statement, so there is nothing to protect
    if (asRead && asked && database.isTransactionActive())
      LockedRows.of(database).add(row, content, mode);
    return asRead ? Outcome.AS_READ : Outcome.CHANGED;
  }

  /** Whether the committed row is the one that the statement read. */
  private boolean isStill(final RID row, final Long content) {
    if (database.isTransactionActive()) {
      final TransactionContext transaction = database.getTransaction();
      // a row that the transaction wrote is its own: the commit compares it with what it was then
      if (transaction.getWrittenRecord(row) != null || transaction.isDeletedInTransaction(row) || transaction.isCreatedInTransaction(row))
        return true;
      final LocalBucket bucket = (LocalBucket) database.getSchema().getBucketById(row.getBucketId());
      if (bucket.isPageHeldInTransaction(transaction, row.getPosition())) {
        // the transaction reads the page as it was when it first wrote to it, which can be older than the commit just waited for
        final Binary committed = bucket.getRecordFromCommittedPage(row);
        final Binary own = readOwn(bucket, row);
        if (committed == null ? own == null
            : own != null && committed.size() == own.size() && committed.isSameRegionAs(0, own, 0, own.size()))
          return true;
        transaction.refreshPage(bucket, row);
        return false;
      }
    }
    try {
      return Objects.equals(content, Column.contentOf(database.lookupByRID(row, true).asDocument()));
    } catch (final RecordNotFoundException deleted) {
      return false;
    }
  }

  private static Binary readOwn(final LocalBucket bucket, final RID row) {
    try {
      return bucket.getRecord(row);
    } catch (final RecordNotFoundException deleted) {
      return null;
    }
  }
}
