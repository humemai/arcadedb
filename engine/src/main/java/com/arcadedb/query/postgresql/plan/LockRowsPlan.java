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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.engine.Bucket;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;

/**
 * Locks the rows of a query (fork issue #854). A row can change between its read and its lock, so each locked row is compared
 * with what the query read, and when one differs the query is run again with the locks kept. The rows given are therefore the
 * committed ones. A row that the last run does not give any more stays locked, as in PostgreSQL.
 */
final class LockRowsPlan implements QueryPlan {
  private final QueryPlan        query;
  private final TableSource      table;
  private final DatabaseInternal database;
  private final TemporaryFiles   files;
  private final long             capBytes;
  private final int              width;

  /**
   * @param query the query, with the record id and the fingerprint of the row as its last two outputs
   * @param table the table whose rows it reads
   */
  LockRowsPlan(final QueryPlan query, final TableSource table, final DatabaseInternal database, final TemporaryFiles files,
      final long capBytes) {
    this.query = query;
    this.table = table;
    this.database = database;
    this.files = files;
    this.capBytes = capBytes;
    this.width = query.columns().size() - 2;
  }

  @Override
  public List<PostgreSQLResultSet.Column> columns() {
    return query.columns().subList(0, width);
  }

  @Override
  public List<String> steps() {
    final List<String> steps = new ArrayList<>(query.steps());
    steps.add("LOCK ROWS");
    return steps;
  }

  @Override
  public List<String> warnings() {
    return query.warnings();
  }

  @Override
  public PostgreSQLResultSet execute(final Database db) {
    final RowLocks locks = RowLocks.asked(database);
    // a lock makes the writers wait, so it takes the right to write, as in PostgreSQL
    for (final Bucket bucket : table.table().documentType().getBuckets(!table.only()))
      database.checkPermissionsOnFile(bucket.getFileId(), SecurityDatabaseUser.ACCESS.UPDATE_RECORD);
    return locks.untilLocked(() -> {
      final long written = files.written();
      final boolean[] asRead = { true };
      final PostgreSQLResultSet answer = PostgreSQLResultSet.stored(columns(), new PostgreSQLResultSet.Plan(steps()), warnings(),
          rows -> asRead[0] = lock(locks, rows), db, files);
      if (asRead[0])
        return answer;
      answer.close();
      files.forgetWrittenSince(written);
      return null;
    });
  }

  /**
   * Finds the rows and then locks them: a wait holds no page and no worker of the scan, which the session that has the lock may need.
   * Each run has a memory and a file of its own, which end with it.
   *
   * @return whether every row is still the one that the query read
   */
  private boolean lock(final RowLocks locks, final Consumer<Object[]> locked) {
    try (final RowStore found = new RowStore(files, memory())) {
      query.forEachRow(memory(), found::add);
      found.finish();
      boolean asRead = true;
      for (final Iterator<Object[]> rows = found.read(); rows.hasNext(); ) {
        final Object[] row = rows.next();
        if (row[width] == null)
          throw new PostgreSQLFeatureNotSupportedException("FOR UPDATE of the edges of a lightweight edge table, which are no records,"
              + " is not supported by the postgresql language");
        asRead &= locks.lock(new RID(row[width].toString()), (Long) row[width + 1]);
        locked.accept(Arrays.copyOf(row, width));
      }
      return asRead;
    }
  }

  /** The rows are the answer of the statement: they go on in memory where no file can keep them. */
  private BuildMemory memory() {
    return new BuildMemory(capBytes, "the rows of a FOR UPDATE", "").goingOn(true);
  }

  @Override
  public List<PgType> outputTypes() {
    return query.outputTypes().subList(0, width);
  }

  @Override
  public boolean holdsRecordIds(final int index) {
    return query.holdsRecordIds(index);
  }

  @Override
  public void inferParameter(final int index, final PgType type, final String typeName) {
    query.inferParameter(index, type, typeName);
  }

  @Override
  public List<Object[]> rows(final BuildMemory memory) {
    throw new IllegalStateException("A query that locks its rows is no part of another one");
  }
}
