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
package com.arcadedb.query.sql.executor;

import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Record;
import com.arcadedb.engine.Bucket;
import com.arcadedb.log.LogManager;
import com.arcadedb.schema.DocumentType;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * A parallel scan of a type for a caller that is not the SQL planner (issue #8725): the openCypher label scan evaluates
 * its filter in the workers of the same {@link ParallelTypeScan} a SQL scan with a WHERE clause uses, so the two languages
 * share the units, the workers, the pool, the sequential row order and the rules for when a scan stays sequential.
 * <p>
 * The caller supplies a factory of {@link RowMapper}s that turn a scanned record into its row, or reject it. Each unit of
 * the scan asks the factory for a mapper of its own, which only the one worker scanning that unit calls, so a mapper may
 * keep state between its calls - the row its filter rejected, to reuse for the next record (issue #10818) - but never
 * share it with another mapper.
 *
 * @author Luca Garulli (l.garulli@arcadedata.com)
 */
public final class ParallelRecordScan {
  private final ParallelTypeScan scan;

  /**
   * Turns a scanned record into the row to hand on, or {@code null} to drop it. Called on a worker, by one thread at a time:
   * every unit of the scan has a mapper of its own.
   */
  @FunctionalInterface
  public interface RowMapper {
    Result map(Record record, CommandContext workerContext);

    /**
     * The row for one of the {@link Positions} at which the bucket gave no record, or {@code null} for none: the record is gone, damaged,
     * or being changed by another transaction, which only a look-up of its address tells.
     */
    default Result missing(final int bucketId, final long position) {
      return null;
    }
  }

  /** With fewer records, or as many, {@link #planPositions} has no work for workers. */
  private static final int MIN_POSITIONS = 1024;

  /** The first {@code count} of {@code positions} are those of some records of one bucket, ascending, each once. */
  public record Positions(int bucketId, long[] positions, int count) {
  }

  /** Consumes, in a worker, the rows of the units that worker scans. */
  @FunctionalInterface
  public interface PartialSink<P> {
    /**
     * @param position where the row is in the sequential scan: positions compare as the sequential scan orders the rows
     */
    void accept(P partial, Result row, long position, CommandContext workerContext);
  }

  private ParallelRecordScan(final ParallelTypeScan scan) {
    this.scan = scan;
  }

  /**
   * Plans a parallel scan of every bucket of the type, or returns {@code null} when it must stay sequential: parallel
   * scans are disabled, the caller is in a transaction, on an async or scan thread, or there is too little to share.
   *
   * @param mapperPerUnit called once per unit of the scan, on the worker that scans it, for that unit's own mapper
   */
  public static ParallelRecordScan plan(final CommandContext context, final String typeName, final Supplier<RowMapper> mapperPerUnit) {
    return plan(context, typeName, true, mapperPerUnit);
  }

  /**
   * {@link #plan(CommandContext, String, Supplier)} of the type and its subtypes when {@code polymorphic}, else of the type alone:
   * what {@code FROM ONLY} of the postgresql language reads (fork issue #695).
   */
  public static ParallelRecordScan plan(final CommandContext context, final String typeName, final boolean polymorphic,
      final Supplier<RowMapper> mapperPerUnit) {
    final DocumentType type = context.getDatabase().getSchema().getType(typeName);
    // IN THE ORDER OF THE TYPE'S BUCKET LIST, AS THE SEQUENTIAL LABEL SCAN (iterateType) MEETS THEM, NOT SORTED BY ID: A ROW'S
    // POSITION BREAKS THE TIES OF A PARALLEL TOP K, WHICH MUST KEEP THE ROWS THE SEQUENTIAL SCAN MEETS FIRST (ISSUE #11873)
    final int[] bucketIds = type.getBuckets(polymorphic).stream().mapToInt(Bucket::getFileId).distinct().toArray();
    final List<ExecutionStep> steps = new ArrayList<>(bucketIds.length);
    for (final int bucketId : bucketIds)
      if (bucketId > 0) // as the SQL planner's scan steps do
        steps.add(new MappedScanStep(bucketId, mapperPerUnit, context));

    final ParallelTypeScan scan = ParallelTypeScan.plan(context, typeName, steps);
    return scan == null ? null : new ParallelRecordScan(scan);
  }

  /**
   * Plans a parallel read of the records of a type at {@code positions}, which an index gave, in the order given, or returns {@code null}
   * when it must stay sequential, as {@link #plan} does.
   */
  public static ParallelRecordScan planPositions(final CommandContext context, final String typeName, final List<Positions> positions,
      final Supplier<RowMapper> mapperPerUnit) {
    if (!ParallelTypeScan.isAllowed(context))
      return null;
    final long count = positions.stream().mapToLong(Positions::count).sum();
    final int perUnit = ParallelTypeScan.entriesPerUnit(context.getDatabase(), count);
    // the records of one unit are read sooner than the workers start, also when they are in several buckets
    if (count <= Math.min(perUnit, MIN_POSITIONS))
      return null;
    final List<MappedScanStep> units = new ArrayList<>();
    for (final Positions inBucket : positions)
      for (int from = 0; from < inBucket.count; from += Math.min(perUnit, inBucket.count - from))
        units.add(new MappedScanStep(inBucket, from, from + Math.min(perUnit, inBucket.count - from), mapperPerUnit, context));
    return units.size() < 2 ? null : new ParallelRecordScan(ParallelTypeScan.ofUnits(context, typeName, units));
  }

  /**
   * The rows, in the order the sequential openCypher label scan would return them: bucket by bucket in the order of the type's
   * bucket list. Closing the result set stops the workers.
   */
  public ResultSet pull(final CommandContext context) {
    return scan.pull(context, Integer.MAX_VALUE);
  }

  /** A partial state that wants to know where its worker is in the scan, see {@link #aggregate}. */
  public interface UnitAware {
    /**
     * Called in the worker, before the first unit too: it is done with every unit before {@code unit} that it took, and from now on
     * scans that one, or none when there are not that many. The units are the high 32 bits of the positions of the rows, and each
     * worker takes them in ascending order.
     */
    void nextUnit(int unit);
  }

  /**
   * Runs every row of the scan, in the workers, through a partial state each worker creates with {@code partialFactory}
   * in its own context, and returns the partials - at most one per worker, the caller being one of them - once every row
   * has gone through one (issue #8797). The caller merges them. Blocks; a worker's failure cancels the others and is
   * rethrown. Takes the place of {@link #pull}: a scan is either pulled or aggregated. A partial state can be {@link UnitAware}.
   *
   * @param onWait called on the caller's thread after every batch it scans and about every 50ms while it waits, e.g. to
   *               enforce a timeout
   */
  public <P> List<P> aggregate(final CommandContext context, final Function<CommandContext, P> partialFactory,
      final PartialSink<P> sink, final Runnable onWait) {
    return scan.aggregate(context, partialFactory, sink::accept, onWait);
  }

  /**
   * Runs independent CPU-bound tasks - the merge of partial aggregations - on the caller and, when {@code inParallel}, on
   * the producer pool too, and returns once all are done.
   */
  public void run(final List<Runnable> tasks, final boolean inParallel) {
    scan.run(tasks, inParallel);
  }

  /** Whether a scan that starts now on this thread may have workers, and {@link #runTasks} other threads. */
  public static boolean isAllowed(final DatabaseInternal database) {
    return ParallelTypeScan.isAllowed(database);
  }

  /**
   * Runs independent CPU-bound tasks that belong to no scan, such as those that make the hash table of a join, as {@link #run} does. They
   * read nothing of the database. The caller runs all of them when it is not {@link #isAllowed allowed} to use other threads.
   *
   * @param what what runs, the subject of the message when it is interrupted
   */
  public static void runTasks(final DatabaseInternal database, final String what, final List<Runnable> tasks) {
    ParallelTypeScan.run(what, tasks, ParallelTypeScan.isAllowed(database));
  }

  /**
   * {@link #runTasks} for tasks that read the database: each thread reads it with the permissions of the caller, and outside of a
   * transaction. When a task fails, others can still run when this returns.
   *
   * @param threads the most to use, the caller included
   */
  public static void runReads(final DatabaseInternal database, final String what, final List<Runnable> tasks, final int threads) {
    ParallelTypeScan.runReads(database, what, tasks, threads);
  }

  /** How many workers the scan runs, the caller included. */
  public int getWorkerCount() {
    return scan.getWorkerCount();
  }

  /** See {@link ParallelTypeScan#getLastRunWorkerCount()}. */
  public int getLastRunWorkerCount() {
    return scan.getLastRunWorkerCount();
  }

  /**
   * How many workers a parallel scan of the buckets {@code bucketIds}, planned now for the command {@code context} belongs to,
   * would run on: 1 when it would stay sequential, under a row of an enclosing statement included, as {@link #plan} decides.
   * What an index range weighs a scan of the type by (issues #8333, #11873).
   */
  public static int plannedWorkers(final CommandContext context, final List<Integer> bucketIds) {
    if (!ParallelTypeScan.isAllowed(context))
      return 1;
    return ParallelTypeScan.plannedWorkers(context.getDatabase(), bucketIds);
  }

  static void warnSkipped(final int bucketId, final long skipped) {
    LogManager.instance().log(ParallelRecordScan.class, Level.WARNING,
        "Scan of bucket %d skipped %d record(s) that could not be read (corrupted or a broken multi-page chain); "
            + "the result may be incomplete, run CHECK DATABASE to investigate", bucketId, skipped);
  }
}
