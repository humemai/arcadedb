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
package com.arcadedb.query.postgresql.catalog;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.exception.NeedRetryException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.query.opencypher.procedures.dbms.DbmsInfo;
import com.arcadedb.schema.Schema;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * What tells whether a commit of high availability happened, when its reply was lost (fork issue #899). Only a commit that writes and
 * whose outcome decides what happens to the schema has one: a record, committed as {@code pending} before the commit, which the commit
 * itself updates to {@code committed}. To learn the outcome, the record is updated from {@code pending} to {@code aborted} in a
 * transaction of its own (the fence). Both write the one record, so only one of the two can commit: the second one was prepared on a
 * version of the record's page that is no longer the last one. So either the record says {@code committed}, or the commit can never
 * happen any more. The states are one character each, so that an update leaves the record where it is.
 * <p>
 * The record is deleted once the outcome is settled. One that a server left behind when it stopped is deleted by the same server, when
 * the language is first used after the database is open again: what would have asked for it is gone. Only its owner deletes it, since
 * another node cannot tell whether the owner has asked yet.
 * <p>
 * The record is written for the engine, not for the user whose transaction it tells of, so no permission of that user is asked.
 */
public final class CommitWitnesses {
  public static final String TYPE_NAME = "_postgresql_commits";

  private static final String STATE     = "state";
  private static final String MADE_AT   = "madeAt";
  private static final String NODE      = "node";
  private static final String PENDING   = "p";
  private static final String COMMITTED = "c";
  private static final String ABORTED   = "a";
  private static final Object NEW_TYPE  = new Object();

  private CommitWitnesses() {
  }

  /** Commits a pending record, in a transaction of its own. */
  public static RID pending(final Database database) {
    final RID[] made = new RID[1];
    asEngine(database, () -> {
      // looked at first: creating the type waits for the cluster, and no commit of another database is to wait with it
      if (!database.getSchema().existsType(TYPE_NAME))
        synchronized (NEW_TYPE) {
          if (!database.getSchema().existsType(TYPE_NAME))
            database.getSchema().buildDocumentType().withName(TYPE_NAME).withTotalBuckets(1).create();
        }
      alone(database, () -> {
        final MutableDocument record = database.newDocument(TYPE_NAME).set(STATE, PENDING).set(NODE, node(database))
            .set(MADE_AT, System.currentTimeMillis());
        record.save();
        made[0] = record.getIdentity();
      });
    });
    return made[0];
  }

  /** In the transaction whose commit the record tells of. */
  public static void markCommitted(final Database database, final RID witness) {
    lockToo(database, witness);
    asEngine(database, () -> set(database, witness, COMMITTED));
  }

  /**
   * A transaction under explicit locks has to lock the file of the records as well. All such commits of a database share it, so one
   * waits for the other, as long as a commit waits for its locks. The record is written after every other lock is held, so the one
   * that holds this file waits for nothing that the waiting one has.
   */
  private static void lockToo(final Database database, final RID witness) {
    final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
    if (!transaction.holdsExplicitLocks())
      return;
    final int[] file = { witness.getBucketId() };
    final long deadline = System.currentTimeMillis() + database.getConfiguration().getValueAsLong(GlobalConfiguration.COMMIT_LOCK_TIMEOUT);
    while (!transaction.tryExtendExplicitLock(file)) {
      if (System.currentTimeMillis() >= deadline)
        throw new NeedRetryException("Cannot lock the records of commit outcomes, which another transaction holds. Retry the transaction");
      try {
        Thread.sleep(5);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new NeedRetryException("Interrupted while waiting to lock the records of commit outcomes");
      }
    }
  }

  /**
   * The fence: whether the commit happened. Once this has returned {@code false}, it never will.
   *
   * @throws RuntimeException when it cannot be told now, and has to be asked again, or when the record is gone
   */
  public static boolean hasCommitted(final Database database, final RID witness) {
    final String[] state = new String[1];
    asEngine(database, () -> alone(database, () -> {
      state[0] = database.lookupByRID(witness, true).asDocument().getString(STATE);
      if (PENDING.equals(state[0]))
        set(database, witness, ABORTED);
    }));
    return COMMITTED.equals(state[0]);
  }

  public static void delete(final Database database, final RID witness) {
    asEngine(database, () -> alone(database, () -> {
      try {
        database.deleteRecord(database.lookupByRID(witness, true));
      } catch (final RecordNotFoundException e) {
        // a commit of the delete whose reply was lost
      }
    }));
  }

  /** Deletes the records that this server made before {@code openedAt}. */
  public static void deleteLeftovers(final Database database, final long openedAt) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(TYPE_NAME))
      return;
    final String node = node(database);
    final List<RID> left = new ArrayList<>();
    asEngine(database, () -> {
      for (final Iterator<Record> records = database.iterateType(TYPE_NAME, false); records.hasNext(); ) {
        final Document record = records.next().asDocument();
        if (node.equals(record.getString(NODE)) && record.getLong(MADE_AT) < openedAt)
          left.add(record.getIdentity());
      }
    });
    left.forEach(witness -> delete(database, witness));
  }

  /** The name of the server, which the server binds to every database it opens. */
  private static String node(final Database database) {
    return ((DatabaseInternal) database).getWrappers().get(DbmsInfo.SERVER_NAME_WRAPPER) instanceof String bound ? bound
        : database.getConfiguration().getValueAsString(GlobalConfiguration.SERVER_NAME);
  }

  private static void asEngine(final Database database, final Runnable work) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(database.getDatabasePath());
    final SecurityDatabaseUser user = context == null ? null : context.getCurrentUser();
    if (user == null) {
      work.run();
      return;
    }
    context.setCurrentUser(null);
    try {
      work.run();
    } finally {
      context.setCurrentUser(user);
    }
  }

  private static void set(final Database database, final RID witness, final String state) {
    // written at once: save() would leave the write to the commit, which asks the permissions of the user then
    ((DatabaseInternal) database).updateRecordNoLock(database.lookupByRID(witness, true).asDocument().modify().set(STATE, state),
        false);
  }

  /** In a transaction of its own, nested in the one of the caller when there is one, also where the caller used all it may nest. */
  private static void alone(final Database database, final Database.TransactionScope work) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(database.getDatabasePath());
    final int allowed = context == null ? 0 : context.getMaxNested();
    final boolean full = context != null && database.getNestedTransactions() >= allowed;
    if (full)
      context.setMaxNested(allowed + 1);
    try {
      database.transaction(work, false, 1);
    } finally {
      if (full)
        context.setMaxNested(allowed);
    }
  }
}
