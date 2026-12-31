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
import com.arcadedb.query.postgresql.AdvisoryLocks.RowMode;
import com.arcadedb.query.postgresql.AdvisoryLocks.RowWait;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Locks the rows of a query (fork issue #854). A row can change between its read and its lock, so each locked row is compared
 * with what the query read, and when one differs the query is run again with the locks kept. The rows given are therefore the
 * committed ones. A row that the last run does not give any more stays locked, as in PostgreSQL.
 * <p>
 * {@code LIMIT} and {@code OFFSET} count the rows that {@code SKIP LOCKED} did not skip, so the query is asked for more rows than
 * they say when some were skipped.
 */
final class LockRowsPlan implements QueryPlan {
  private final SelectPlan             query;
  private final String                 clauses;
  private final List<Target>           targets;
  private final boolean                joins;
  private final DatabaseInternal       database;
  private final TemporaryFiles         files;
  private final long                   capBytes;
  private final int                    width;

  /** A table of {@code FROM} whose rows are locked. */
  record Target(TableSource table, RowMode mode, RowWait held) {
  }

  /**
   * @param query   the query, with the record id and the fingerprint of the row of each target as its last outputs
   * @param clauses the locking clauses as they are written
   * @param joins   whether the query joins, so that it can give a row of a table more than once
   */
  LockRowsPlan(final SelectPlan query, final String clauses, final List<Target> targets, final boolean joins,
      final DatabaseInternal database, final TemporaryFiles files, final long capBytes) {
    this.query = query;
    this.clauses = clauses;
    this.targets = targets;
    this.joins = joins;
    this.database = database;
    this.files = files;
    this.capBytes = capBytes;
    this.width = query.columns().size() - 2 * targets.size();
  }

  @Override
  public List<PostgreSQLResultSet.Column> columns() {
    return query.columns().subList(0, width);
  }

  @Override
  public List<String> steps() {
    final List<String> steps = new ArrayList<>(query.steps());
    steps.add("LOCK ROWS " + clauses);
    return steps;
  }

  @Override
  public long mostRows() {
    return query.mostRows();
  }

  @Override
  public List<String> warnings() {
    return query.warnings();
  }

  @Override
  public PostgreSQLResultSet execute(final Database db) {
    return untilLocked(run -> {
      final boolean[] asRead = { true };
      final PostgreSQLResultSet answer = PostgreSQLResultSet.stored(columns(), new PostgreSQLResultSet.Plan(steps()), warnings(),
          rows -> asRead[0] = run.test(rows), db, files);
      if (asRead[0])
        return answer;
      answer.close();
      return null;
    });
  }

  /**
   * @param attempt gives a run a place for its rows, and answers {@code null} when the run says that they are not the committed ones
   */
  private <T> T untilLocked(final Function<Predicate<Consumer<Object[]>>, T> attempt) {
    final RowLocks locks = RowLocks.asked(database);
    // a lock makes the writers wait, so it takes the right to write, as in PostgreSQL
    for (final Target target : targets)
      for (final Bucket bucket : target.table().table().documentType().getBuckets(!target.table().only()))
        database.checkPermissionsOnFile(bucket.getFileId(), SecurityDatabaseUser.ACCESS.UPDATE_RECORD);
    final Long limit = query.limitCount();
    final long offset = query.offsetCount();
    final boolean skips = targets.stream().anyMatch(target -> target.held() == RowWait.SKIP_LOCKED);
    final long wanted = limit == null || limit > Long.MAX_VALUE - offset ? Long.MAX_VALUE : limit == 0 ? 0 : limit + offset;
    // how many rows the next run asks for: a run whose rows were skipped is followed by one that asks for more
    final long[] asked = { wanted };
    return locks.untilLocked(() -> {
      final long written = files.written();
      final T answer = attempt.apply(rows -> skips ? lockFree(locks, asked, wanted, offset, rows) : lock(locks, limit, offset, rows));
      if (answer == null)
        files.forgetWrittenSince(written);
      return answer;
    });
  }

  /**
   * Finds the rows and then locks them: a wait holds no page and no worker of the scan, which the session that has the lock may need.
   * Each run has a memory and a file of its own, which end with it.
   *
   * @return whether every row is still the one that the query read
   */
  private boolean lock(final RowLocks locks, final Long limit, final long offset, final Consumer<Object[]> locked) {
    final Settled settled = joins ? new Settled(capBytes, targets.size()) : null;
    try (final RowStore found = found(limit, offset)) {
      boolean asRead = true;
      for (final Iterator<Object[]> rows = found.read(); rows.hasNext(); ) {
        final Object[] row = rows.next();
        asRead &= lock(locks, settled, row) == RowLocks.Outcome.AS_READ;
        locked.accept(Arrays.copyOf(row, width));
      }
      return asRead;
    }
  }

  /**
   * Locks the first {@code wanted} rows that no other transaction holds, and gives them without the first {@code offset}.
   *
   * @param asked how many rows to ask the query for, raised when they were too few
   *
   * @return whether these are the rows; if not, another run finds them
   */
  private boolean lockFree(final RowLocks locks, final long[] asked, final long wanted, final long offset, final Consumer<Object[]> locked) {
    final Settled settled = joins ? new Settled(capBytes, targets.size()) : null;
    try (final RowStore found = found(asked[0] == Long.MAX_VALUE ? null : asked[0], 0)) {
      long read = 0;
      long taken = 0;
      for (final Iterator<Object[]> rows = found.read(); taken < wanted && rows.hasNext(); ++read) {
        final Object[] row = rows.next();
        final RowLocks.Outcome outcome = lock(locks, settled, row);
        if (outcome == RowLocks.Outcome.CHANGED)
          return false;
        if (outcome == RowLocks.Outcome.AS_READ && ++taken > offset)
          locked.accept(Arrays.copyOf(row, width));
      }
      if (taken == wanted || read < asked[0])
        return true;
      asked[0] = asked[0] > Long.MAX_VALUE / 4 ? Long.MAX_VALUE : asked[0] * 2 + 16;
      return false;
    }
  }

  /**
   * What became of the rows of each target in one run of the query (fork issue #942): a join gives a row once for each row that it
   * joins, and it is locked once. A row that was skipped stays skipped, also when the transaction that held it has ended meanwhile.
   * Past the memory cap no more rows are kept, and one that comes again is locked again.
   */
  private static final class Settled {
    /** An entry of the map with its place in the table, and the fingerprint. */
    private static final long ENTRY_BYTES = 80;

    private final BuildMemory               memory;
    /** For each target the fingerprint that a row was locked with, or what became of a row that is not as it was read. */
    private final List<Map<Object, Object>> rows;

    private Settled(final long capBytes, final int targets) {
      memory = new BuildMemory(capBytes, "the locked rows of a join", "");
      rows = new ArrayList<>(targets);
      for (int i = 0; i < targets; i++)
        rows.add(new HashMap<>());
    }

    /** {@code null} for a row that has to be locked: a new one, or one that the query read again with another content. */
    private RowLocks.Outcome outcome(final int target, final Object rid, final Long content) {
      final Object known = rows.get(target).get(rid);
      return known instanceof RowLocks.Outcome outcome ? outcome : known != null && known.equals(content) ? RowLocks.Outcome.AS_READ : null;
    }

    private void add(final int target, final Object rid, final Long content, final RowLocks.Outcome outcome) {
      final Object kept = outcome == RowLocks.Outcome.AS_READ ? content : outcome;
      if (kept != null && memory.tryChargeBytes(ENTRY_BYTES + BuildMemory.sizeOf(rid)))
        rows.get(target).put(rid, kept);
    }
  }

  private RowStore found(final Long limit, final long offset) {
    final RowStore found = new RowStore(files, memory());
    try {
      query.forEachRow(memory(), limit, offset, found::add);
      found.finish();
      return found;
    } catch (final Throwable e) {
      found.close();
      throw e;
    }
  }

  /** Locks the row of each target that a row of the query was made of. One that is skipped leaves the row out, with the locks before it kept. */
  private RowLocks.Outcome lock(final RowLocks locks, final Settled settled, final Object[] row) {
    RowLocks.Outcome outcome = RowLocks.Outcome.AS_READ;
    for (int i = 0; i < targets.size() && outcome != RowLocks.Outcome.SKIPPED; i++) {
      final Object rid = row[width + 2 * i];
      final Long content = (Long) row[width + 2 * i + 1];
      RowLocks.Outcome one = settled == null ? null : settled.outcome(i, rid, content);
      if (one == null) {
        one = lock(locks, targets.get(i), rid, content);
        if (settled != null)
          settled.add(i, rid, content, one);
      }
      outcome = one == RowLocks.Outcome.AS_READ ? outcome : one;
    }
    return outcome;
  }

  private static RowLocks.Outcome lock(final RowLocks locks, final Target target, final Object rid, final Long content) {
    if (rid == null)
      throw new PostgreSQLFeatureNotSupportedException("A locking clause of the edges of a lightweight edge table, which are no records,"
          + " is not supported by the postgresql language", "Lock the rows of the tables that the edge joins");
    return locks.lock(new RID(rid.toString()), content, target.mode(), target.held(), target.table().table().name());
  }

  /** The rows are the answer of the statement: they go on in memory where no file can keep them. */
  private BuildMemory memory() {
    return new BuildMemory(capBytes, "the rows of a locking clause", "").goingOn(true);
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
    final long before = memory.used();
    return untilLocked(run -> {
      memory.releaseTo(before);
      final List<Object[]> rows = new ArrayList<>();
      return run.test(row -> {
        memory.charge(row);
        rows.add(row);
      }) ? rows : null;
    });
  }
}
