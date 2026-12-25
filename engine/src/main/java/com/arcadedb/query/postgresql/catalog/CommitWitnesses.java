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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.Document;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.schema.Schema;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What tells whether a commit of high availability happened, when its reply was lost (fork issue #899). Only a commit that writes and
 * whose outcome decides what happens to the schema has one: a record, committed as {@code pending} before the commit, which the commit
 * itself updates to {@code committed}. To learn the outcome, the record is updated from {@code pending} to {@code aborted} in a
 * transaction of its own (the fence). Both write the one record, so only one of the two can commit: the second one was prepared on a
 * version of the record's page that is no longer the last one. So either the record says {@code committed}, or the commit can never
 * happen any more. The states are one character each, so that an update leaves the record where it is.
 * <p>
 * The record is deleted once the outcome is settled. One that a server which stopped left behind is deleted when the language is first
 * used after a later open, once it is older than any retry of its owner.
 */
public final class CommitWitnesses {
  public static final String TYPE_NAME = "_postgresql_commits";

  private static final String STATE     = "state";
  private static final String MADE_AT   = "madeAt";
  private static final String PENDING   = "p";
  private static final String COMMITTED = "c";
  private static final String ABORTED   = "a";
  private static final Object NEW_TYPE  = new Object();
  /** Longer than the retries of what a transaction owes go on. */
  private static final long   LEFTOVER  = TimeUnit.DAYS.toMillis(1);

  private CommitWitnesses() {
  }

  /** Commits a pending record, in a transaction of its own. */
  public static RID pending(final Database database) {
    synchronized (NEW_TYPE) {
      if (!database.getSchema().existsType(TYPE_NAME))
        database.getSchema().buildDocumentType().withName(TYPE_NAME).withTotalBuckets(1).create();
    }
    final RID[] made = new RID[1];
    alone(database, () -> {
      final MutableDocument record = database.newDocument(TYPE_NAME).set(STATE, PENDING).set(MADE_AT, System.currentTimeMillis());
      record.save();
      made[0] = record.getIdentity();
    });
    return made[0];
  }

  /** In the transaction whose commit the record tells of. */
  public static void markCommitted(final Database database, final RID witness) {
    set(database, witness, COMMITTED);
  }

  /**
   * The fence: whether the commit happened. Once this has returned {@code false}, it never will.
   *
   * @throws RuntimeException when it cannot be told now, and has to be asked again, or when the record is gone
   */
  public static boolean hasCommitted(final Database database, final RID witness) {
    final String[] state = new String[1];
    alone(database, () -> {
      state[0] = database.lookupByRID(witness, true).asDocument().getString(STATE);
      if (PENDING.equals(state[0]))
        set(database, witness, ABORTED);
    });
    return COMMITTED.equals(state[0]);
  }

  public static void delete(final Database database, final RID witness) {
    alone(database, () -> {
      try {
        database.deleteRecord(database.lookupByRID(witness, true));
      } catch (final RecordNotFoundException e) {
        // deleted as a leftover
      }
    });
  }

  public static void deleteLeftovers(final Database database) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(TYPE_NAME))
      return;
    final long before = System.currentTimeMillis() - LEFTOVER;
    final List<RID> old = new ArrayList<>();
    for (final Iterator<Record> records = database.iterateType(TYPE_NAME, false); records.hasNext(); ) {
      final Document record = records.next().asDocument();
      if (record.getLong(MADE_AT) < before)
        old.add(record.getIdentity());
    }
    old.forEach(witness -> delete(database, witness));
  }

  private static void set(final Database database, final RID witness, final String state) {
    database.lookupByRID(witness, true).asDocument().modify().set(STATE, state).save();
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
