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

import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.SelectPlan.Accumulator;
import com.arcadedb.query.postgresql.plan.SelectPlan.AggregateSpec;
import com.arcadedb.query.postgresql.plan.SelectPlan.GroupStage;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.postgresql.plan.join.SplitFiles;
import com.arcadedb.query.sql.executor.ParallelRecordScan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The groups of a {@code GROUP BY}, or the one group of an aggregate without it, that the workers of a parallel scan make (fork issue
 * #757). Each part of the scan has groups of its own, and they are put together in the order of the parts. So the groups
 * come in the order of their first row, a group has the key values of its first row, and of two equal values {@code min} and
 * {@code max} give the first, as when one thread reads the rows in order. The one difference is the rounding of a sum of
 * {@code real} or {@code double precision} values: it depends on the parts, as it does in PostgreSQL, but not on which worker was
 * faster. The workers can give up in one run and not in another when the groups are close to the cap of the memory, or when there are many
 * groups and only a few workers found a free thread in time.
 *
 * <p>When half of the cap holds the groups that are put together, or three quarters of it these and the parts that wait, a group that is
 * not among them goes to a file, chosen by the hash of its key, as a row of the key values and the states of the aggregates (fork issue
 * #766). So putting a part together gives its memory back from then on.
 * A file holds its groups in the order of the parts too, and {@link #rows} puts them together, one file after the other, or as many at the
 * same time as fit in memory. Which groups are in files, and so the order of all, depends on which worker was faster.
 *
 * <p>The groups that are put together are cut by their keys in {@link Slice}s, which go to one file each. One worker at a time adds to a
 * slice, under its lock, and several work on different slices, so many groups are put together by many threads.
 *
 * <p>A worker that cannot go on throws {@link GivenUp}: the caller then groups the rows on its own thread, and raises the error of a row
 * only if the statement gets there.
 */
final class PartialGroups {
  /** The work is given up, the statement goes on another way. Never reaches a client. */
  static final class GivenUp extends RuntimeException {
    GivenUp() {
      super("the workers cannot group the rows", null, false, false);
    }
  }

  /**
   * After this many rows of a worker, more than one group for each {@link #ROWS_PER_GROUP} of them would leave too much of the work to
   * the end. Not fewer rows: 1,000 rows are nearly all of another day when a year of them is grouped by the day.
   */
  private static final int  FIRST_ROWS     = 8192;
  private static final int  ROWS_PER_GROUP = 2;
  /**
   * From this many workers on they are sooner done with any number of groups than one thread is, as they put them together too. That is
   * when groups can go to files: without these, all of the work can be for nothing, as the groups of each part need memory as well.
   */
  private static final int  ENOUGH_WORKERS = 4;
  /** When a worker has read this many rows of its table to get so far, as below a join that drops most, too much would be read twice. */
  private static final int  FIRST_SCANNED  = 4 * FIRST_ROWS;
  /** How often a worker looks whether the statement is stopped, in rows; a power of two. */
  private static final int  CHECKED_ROWS   = 4096;
  private static final int  CHECKED_SCANNED = 64;
  /** The rows of a part of {@link #addLast}, and the number of the first such part: no scan has so many. */
  private static final int  LAST_ROWS      = 10_000;
  private static final int  LAST_PARTS     = 1 << 30;
  /** With fewer groups in memory, {@code HAVING} is tested on them sooner than the workers start. */
  private static final int  GROUPS_FOR_WORKERS = 4096;
  /** The estimated bytes of a group besides its key values: the key list and the hash table entry. */
  private static final long GROUP_BYTES    = 128;
  private static final long STATE_BYTES    = 64;
  /** The longest that a worker waits for the one that reads the first part, while that does not finish it. */
  private static final long LONGEST_WAIT   = TimeUnit.SECONDS.toNanos(1);

  /** A group of one part, or of all parts put together so far. */
  private static final class Group {
    private final Object[]      values;
    private final Accumulator[] states;
    /** Where the group has its first row: the part, and its number among the groups of that. */
    private long                first;

    private Group(final Object[] values, final Accumulator[] states) {
      this.values = values;
      this.states = states;
    }
  }

  /** The groups of a part that go to one slice, in the order of their first rows, and what they are estimated to hold. */
  private static final class Chunk {
    private final List<List<Object>> keys   = new ArrayList<>();
    private final List<Group>        groups = new ArrayList<>();
    private long                     bytes;
  }

  /** The groups whose keys go to the same file, put together in the order of the parts. */
  private static final class Slice {
    /** The groups without those in {@link #over}. */
    private final Map<List<Object>, Group>              byKey    = new LinkedHashMap<>();
    /** What is to be added of the parts that are read to their end, by the number of the part. */
    private final ConcurrentSkipListMap<Integer, Chunk> finished = new ConcurrentSkipListMap<>();
    private final ReentrantLock                         merging  = new ReentrantLock();
  }

  private final Evaluable[]     keys;
  private final AggregateSpec[] specs;
  private final RowSize         keySize;
  private final long            capBytes;
  /** The number of values that the states of a group are in a file. */
  private final int             savedWidth;
  /** Where groups over the cap go, {@code null} for nowhere. */
  private final TemporaryFiles  files;
  /** What the statement had written before {@link #over}. */
  private long                  writtenBefore;
  private final Slice[]         slices;
  /** What the groups in all slices are estimated to hold. */
  private final AtomicLong      mergedBytes = new AtomicLong();
  /**
   * The groups for which the memory had no room, {@code null} for none. No group is added to a slice once there are such. The groups of a
   * slice go to one file, so who has the lock of the slice is the only one that writes it.
   */
  private volatile SplitFiles   over;
  private final List<Worker>    workers  = new CopyOnWriteArrayList<>();
  /** What all groups are estimated to hold, those of a part twice until it is put together with the others. */
  private final AtomicLong      bytes    = new AtomicLong();
  private volatile boolean      givenUp;
  private volatile long         longestWait = LONGEST_WAIT;
  private volatile long         deadline;
  /** Runs tasks that do not depend on each other for {@link #rows}, {@code null} for one thread. */
  private Consumer<List<Runnable>> runner;

  PartialGroups(final Evaluable[] keys, final List<AggregateSpec> specs, final long capBytes, final TemporaryFiles files) {
    this.keys = keys;
    this.keySize = RowSize.ofValues(keys);
    this.specs = specs.toArray(new AggregateSpec[0]);
    this.capBytes = capBytes;
    this.files = files;
    this.slices = new Slice[keys.length == 0 ? 1 : SplitFiles.COUNT];
    Arrays.setAll(slices, i -> new Slice());
    this.savedWidth = Arrays.stream(newStates()).mapToInt(Accumulator::savedWidth).sum();
  }

  /**
   * @param deadline when the statement is out of time, in milliseconds since the epoch, 0 for never
   */
  void until(final long deadline) {
    this.deadline = deadline;
  }

  /**
   * @param runner runs tasks that do not depend on each other, on as many threads as it likes. They test {@code HAVING} and read groups from
   *               files, from {@link #rows} on until the last row of it is taken
   */
  void answerWith(final Consumer<List<Runnable>> runner) {
    this.runner = runner;
  }

  private boolean isStopped() {
    return Thread.currentThread().isInterrupted() || deadline > 0 && System.currentTimeMillis() > deadline;
  }

  /** For a test, whose slow worker may be slower than one that works. */
  void waitAtMost(final long nanos) {
    longestWait = nanos;
  }

  Worker newWorker() {
    final Worker worker = new Worker();
    workers.add(worker);
    return worker;
  }

  /** A worker that takes the rows of its table through {@code steps} first. */
  Worker newWorker(final RowSteps steps) {
    final Worker worker = newWorker();
    worker.steps = steps.into(worker);
    return worker;
  }

  GivenUp giveUp() {
    givenUp = true;
    return new GivenUp();
  }

  /** What one worker has at hand: the groups of the part that it reads. It takes the parts in the order of their numbers. */
  final class Worker implements ParallelRecordScan.UnitAware, Consumer<Object[]> {
    /** The part that the worker reads, or one after the last when it is done. It is done with every part before it. */
    private volatile int part = -1;
    /** The groups of the part, {@code null} before its first row. */
    private Map<List<Object>, Group> groups;
    private Group        only;
    private long         rows;
    /** The groups that this worker made, the same one again for each part. */
    private long         made;
    /** The rows of the table that the worker read, of which the steps after the scan made those that it added. */
    private long         scanned;
    private Consumer<Object[]> steps = this;
    /** Whether it can be better to group the rows on one thread. */
    private boolean      mayStop = true;

    private Worker() {
    }

    /** Takes a row of the table. */
    void take(final Object[] row) {
      // the steps can drop all that they make of a row, after a long time
      if ((++scanned & CHECKED_SCANNED - 1) == 0 && isStopped())
        throw giveUp();
      steps.accept(row);
    }

    /** Adds a row of the part that the worker reads. */
    @Override
    public void accept(final Object[] row) {
      add(part, row);
    }

    /** Adds a row of a part. */
    void add(final int number, final Object[] row) {
      // the other workers stop too: what they still did would be done again
      if (givenUp)
        throw new GivenUp();
      if (number != part)
        nextUnit(number);
      if (groups == null)
        groups = new LinkedHashMap<>();
      // one row of the table can come here many times, below joins
      if ((rows & CHECKED_ROWS - 1) == 0 && isStopped())
        throw giveUp();
      if (++rows == FIRST_ROWS && made > FIRST_ROWS / ROWS_PER_GROUP && scanned <= FIRST_SCANNED && mayStop
          && (workers.size() < ENOUGH_WORKERS || !mayWrite()))
        throw giveUp();
      try {
        final Group group = keys.length == 0 ? theOnly() : groupOf(row);
        for (int a = 0; a < specs.length; a++)
          group.states[a].addRow(specs[a], row, null);
      } catch (final GivenUp e) {
        throw e;
      } catch (final RuntimeException e) {
        // the thread of the statement meets the same row again, and raises its error
        throw giveUp();
      }
    }

    @Override
    public void nextUnit(final int number) {
      finish();
      part = number;
      only = null;
      mergeFinished(false);
    }

    private void finish() {
      if (groups == null)
        return;
      final Chunk[] chunks = new Chunk[slices.length];
      long kept = 0;
      long number = (long) part << 32;
      for (final Map.Entry<List<Object>, Group> entry : groups.entrySet()) {
        final Group group = entry.getValue();
        group.first = number++;
        final int slice = slices.length == 1 ? 0 : SplitFiles.fileOf(entry.getKey(), 0);
        if (chunks[slice] == null)
          chunks[slice] = new Chunk();
        final Chunk chunk = chunks[slice];
        chunk.keys.add(entry.getKey());
        chunk.groups.add(group);
        // the values that min and max keep are counted when the part is over, as they change from row to row
        final long keptHere = keptBytes(group);
        kept += keptHere;
        chunk.bytes += sizeOf(group.values) + keptHere;
      }
      if (kept > 0)
        chargePart(part, kept);
      for (int i = 0; i < chunks.length; i++)
        if (chunks[i] != null)
          slices[i].finished.put(part, chunks[i]);
      groups = null;
    }

    private Group theOnly() {
      if (only == null) {
        only = newGroup(new Object[0]);
        chargePart(part, sizeOf(only.values));
        groups.put(List.of(), only);
      }
      return only;
    }

    private Group groupOf(final Object[] row) {
      final Object[] values = new Object[keys.length];
      for (int i = 0; i < values.length; i++)
        values[i] = keys[i].eval(row);
      final List<Object> key = SelectPlan.distinctKey(values, values.length);
      Group group = groups.get(key);
      if (group == null) {
        chargePart(part, sizeOf(values));
        group = newGroup(values);
        groups.put(key, group);
        ++made;
      }
      return group;
    }
  }

  private void charge(final long more) {
    mergedBytes.addAndGet(more);
    if (bytes.addAndGet(more) > mostBytes())
      throw giveUp();
  }

  /**
   * {@link #charge} for the part that a worker reads. When three quarters of the memory are full, also of parts that wait for the first
   * one, the worker waits too. The one that reads the first part goes on, up to a quarter over the cap.
   */
  private void chargePart(final int part, final long more) {
    final long now = bytes.addAndGet(more);
    if (!mayWrite()) {
      if (now > capBytes)
        throw giveUp();
      return;
    }
    final long most = capBytes - capBytes / 4;
    if (now <= most)
      return;
    long since = System.nanoTime();
    for (int waitedFor = firstPart(); ; LockSupport.parkNanos(100_000)) {
      final int end = mergeFinished(true);
      final int first = firstPart();
      if (bytes.get() <= (part == first ? mostBytes() : most))
        return;
      if (givenUp)
        throw new GivenUp();
      if (first != waitedFor) {
        waitedFor = first;
        since = System.nanoTime();
      }
      // more parts can be put together by now
      if (first > end && !isStopped())
        continue;
      if (part == first || System.nanoTime() - since > longestWait || isStopped())
        throw giveUp();
    }
  }

  private long mostBytes() {
    return mayWrite() ? capBytes + capBytes / 4 : capBytes;
  }

  /** Whether groups over the cap can go to files. */
  private boolean mayWrite() {
    return files != null && keys.length > 0;
  }

  /** The first part that a worker may still be reading. */
  private int firstPart() {
    int first = Integer.MAX_VALUE;
    for (final Worker worker : workers)
      first = Math.min(first, worker.part);
    return first;
  }

  private long sizeOf(final Object[] values) {
    return keySize.of(values) + GROUP_BYTES + STATE_BYTES * specs.length;
  }

  private static long keptBytes(final Group group) {
    long kept = 0;
    for (final Accumulator state : group.states)
      kept += BuildMemory.sizeOf(state.kept());
    return kept;
  }

  private Group newGroup(final Object[] values) {
    return new Group(values, newStates());
  }

  private Accumulator[] newStates() {
    final Accumulator[] states = new Accumulator[specs.length];
    for (int a = 0; a < states.length; a++)
      states[a] = Accumulator.create(specs[a], null);
    return states;
  }

  /**
   * Puts the parts together that no part still being read comes before, so that the memory holds the groups and a few parts, not all
   * parts. The parts are taken in the order of their numbers, so those before the part of every worker are done.
   *
   * @param wait whether to wait for another worker that does it, instead of going on reading
   * @return the first part that was not put together, as a worker may still have been reading it
   */
  private int mergeFinished(final boolean wait) {
    final int end = firstPart();
    // the workers begin at different slices, so that they seldom meet
    final int from = slices.length == 1 ? 0 : ThreadLocalRandom.current().nextInt(slices.length);
    for (int i = 0; i < slices.length; i++) {
      final Slice slice = slices[(from + i) % slices.length];
      if (!wait) {
        if (slice.finished.isEmpty() || !slice.merging.tryLock())
          continue;
      } else if (slice.finished.isEmpty() && !slice.merging.isLocked())
        continue;
      else
        slice.merging.lock();
      try {
        mergeBefore(slice, end);
      } finally {
        slice.merging.unlock();
      }
    }
    return end;
  }

  private void mergeBefore(final Slice slice, final int end) {
    for (Map.Entry<Integer, Chunk> next; (next = slice.finished.firstEntry()) != null && next.getKey() < end; ) {
      if (givenUp)
        throw new GivenUp();
      if (isStopped())
        throw giveUp();
      final Chunk chunk = slice.finished.remove(next.getKey());
      // its groups are charged again, one by one, or are in a file
      bytes.addAndGet(-chunk.bytes);
      for (int i = 0; i < chunk.groups.size(); i++)
        merge(slice, chunk.keys.get(i), chunk.groups.get(i));
    }
  }

  private void merge(final Slice slice, final List<Object> key, final Group group) {
    final Group before = slice.byKey.get(key);
    if (before == null) {
      final long size = sizeOf(group.values) + keptBytes(group);
      if (over != null || mayWrite() && (mergedBytes.get() + size > capBytes / 2 || bytes.get() + size > capBytes - capBytes / 4)) {
        write(key, group);
        return;
      }
      charge(size);
      slice.byKey.put(key, group);
      return;
    }
    final long held = keptBytes(before);
    for (int a = 0; a < specs.length; a++)
      before.states[a].merge(group.states[a]);
    charge(keptBytes(before) - held);
  }

  private void write(final List<Object> key, final Group group) {
    final Object[] row = Arrays.copyOf(group.values, keys.length + savedWidth);
    int at = keys.length;
    for (final Accumulator state : group.states) {
      state.save(row, at);
      at += state.savedWidth();
    }
    if (givenUp)
      throw new GivenUp();
    try {
      (over == null ? firstOver() : over).write(key, row);
    } catch (final PostgreSQLEvaluationException e) {
      // a value that no file keeps, no space, or the limit of the files: the thread of the statement answers without this, or raises it
      throw giveUp();
    }
  }

  private synchronized SplitFiles firstOver() {
    if (over == null) {
      writtenBefore = files.written();
      final SplitFiles split = new SplitFiles(files, GroupStage.newMemory(capBytes), 0);
      charge((long) SplitFiles.COUNT * split.bufferSize());
      over = split;
    }
    return over;
  }

  /**
   * Ends work that was given up, or that failed: a worker that still runs writes nothing from here on, and the statement does it again on
   * its own thread, with all of the memory and of the limit of the files.
   */
  void discard() {
    givenUp = true;
    for (final Slice slice : slices) {
      slice.merging.lock();
      try {
        slice.byKey.clear();
        slice.finished.clear();
      } finally {
        slice.merging.unlock();
      }
    }
    // nobody writes any more: who gets the lock of a slice after this sees that the work is given up
    if (over != null) {
      for (int i = 0; i < SplitFiles.COUNT; i++)
        over.discard(i);
      files.forgetWrittenSince(writtenBefore);
      over = null;
    }
    workers.clear();
  }

  /** The workers are done: adds rows that come after those of all parts. */
  void addLast(final Iterator<Object[]> rows) {
    for (final Worker worker : workers) {
      worker.finish();
      worker.part = Integer.MAX_VALUE;
    }
    final Worker last = newWorker();
    last.mayStop = false;
    // in parts, so that their groups can go to files too
    for (int number = LAST_PARTS; rows.hasNext(); number++) {
      last.nextUnit(number);
      for (int i = 0; i < LAST_ROWS && rows.hasNext(); i++)
        last.accept(rows.next());
    }
  }

  /** How many rows of the table the workers read. */
  long scanned() {
    return workers.stream().mapToLong(worker -> worker.scanned).sum();
  }

  /** {@link #finish(Consumer)} on this thread. */
  long finish() {
    return finish(tasks -> tasks.forEach(Runnable::run));
  }

  /**
   * The workers are done: puts the parts together that are left, and answers how many rows the workers added.
   *
   * @param runner runs tasks that do not depend on each other, on as many threads as it likes
   */
  long finish(final Consumer<List<Runnable>> runner) {
    long rows = 0;
    for (final Worker worker : workers) {
      worker.finish();
      rows += worker.rows;
    }
    final List<Runnable> tasks = new ArrayList<>();
    for (final Slice slice : slices)
      if (!slice.finished.isEmpty())
        tasks.add(() -> {
          slice.merging.lock();
          try {
            mergeBefore(slice, Integer.MAX_VALUE);
          } finally {
            slice.merging.unlock();
          }
        });
    runner.accept(tasks);
    if (over != null)
      try {
        over.finish();
      } catch (final PostgreSQLEvaluationException e) {
        throw giveUp();
      }
    return rows;
  }

  /**
   * The group rows that pass {@code having} ({@code null} for all), each the key values and then the aggregates. Without a
   * {@code GROUP BY} there is one group, also when no row was added.
   */
  Iterator<Object[]> rows(final Evaluable having) {
    if (keys.length == 0 && slices[0].byKey.isEmpty())
      slices[0].byKey.put(List.of(), newGroup(new Object[0]));
    if (runner != null && having != null && having.isPure()
        && Arrays.stream(slices).mapToInt(slice -> slice.byKey.size()).sum() >= GROUPS_FOR_WORKERS)
      runner.accept(Arrays.stream(slices).<Runnable>map(slice -> () -> dropGroups(slice, having)).toList());
    // all of them now: an error in having comes before the first row of the answer
    final List<Object[]> first = new ArrayList<>();
    new RowsInOrder(having).forEachRemaining(first::add);
    return over == null ? first.iterator() : new RowsOfFiles(first.iterator(), having);
  }

  /** On a worker: drops the groups of a slice that do not pass {@code having}. */
  private void dropGroups(final Slice slice, final Evaluable having) {
    int tested = 0;
    try {
      for (final Iterator<Group> groups = slice.byKey.values().iterator(); groups.hasNext(); ) {
        if ((tested++ & CHECKED_ROWS - 1) == 0 && isStopped())
          return;
        if (answerOf(groups.next(), having) == null)
          groups.remove();
      }
    } catch (final RuntimeException e) {
      // this group and those after it stay, and the thread of the statement raises the error in its turn
    }
  }

  /** The rows of the groups in memory, in the order of the first row of each. */
  private final class RowsInOrder implements Iterator<Object[]> {
    /** The groups of a slice that are left. Within a slice they have the order already. */
    private record Left(Group next, Iterator<Group> others) {
    }

    private final Evaluable           having;
    private final PriorityQueue<Left> left = new PriorityQueue<>(Comparator.comparingLong(slice -> slice.next.first));
    private Object[]                  row;

    RowsInOrder(final Evaluable having) {
      this.having = having;
      for (final Slice slice : slices)
        add(slice.byKey.values().iterator());
    }

    private void add(final Iterator<Group> groups) {
      if (!groups.hasNext())
        return;
      left.add(new Left(groups.next(), groups));
      // a group is not held once its row is out: the groups of the files come after these
      groups.remove();
    }

    @Override
    public boolean hasNext() {
      while (row == null) {
        final Left first = left.poll();
        if (first == null)
          return false;
        add(first.others);
        row = answerOf(first.next, having);
      }
      return true;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      final Object[] result = row;
      row = null;
      return result;
    }
  }

  /** The row of a group, {@code null} when it does not pass {@code having}. */
  private Object[] answerOf(final Group group, final Evaluable having) {
    final Object[] row = new Object[keys.length + specs.length];
    System.arraycopy(group.values, 0, row, 0, keys.length);
    for (int a = 0; a < specs.length; a++)
      row[keys.length + a] = group.states[a].result();
    return having == null || Boolean.TRUE.equals(having.eval(row)) ? row : null;
  }

  /** The rows of these groups that pass {@code having}. The groups are given up. */
  private List<Object[]> answersOf(final Map<List<Object>, Group> groups, final Evaluable having) {
    final List<Object[]> out = new ArrayList<>(having == null ? groups.size() : 16);
    for (final Group group : groups.values()) {
      final Object[] row = answerOf(group, having);
      if (row != null)
        out.add(row);
    }
    groups.clear();
    return out;
  }

  /**
   * The group rows when some groups are in files: first those that were in memory, then those of one file after the other. The first file is
   * read alone, and its groups tell how many of the next files fit in memory at the same time: workers read these. A file that a worker could
   * not read, as it has more groups than the one before or a row fails, is read again alone when its turn comes. Only then can it be split
   * again, and only then is an error raised. While it is read, the answers of the files after it are held too, so the memory can be twice the
   * cap for that time.
   */
  private final class RowsOfFiles implements SelectPlan.GroupsOfFiles {
    /** One file of a split, which was the {@code splits}th of its rows. */
    private static final class File {
      private final SplitFiles split;
      private final int        number;
      private final int        splits;
      /** Whether a worker had the file, and its answer when that worked. */
      private boolean          tried;
      private List<Object[]>   answer;

      private File(final SplitFiles split, final int number, final int splits) {
        this.split = split;
        this.number = number;
        this.splits = splits;
      }
    }

    private final Evaluable        having;
    private final ArrayDeque<File> pending = new ArrayDeque<>();
    /** What the groups of the last file held that was read alone, 0 before the first one. */
    private long                   lastBytes;
    /** How often the rows of that file had been split. */
    private int                    lastSplits;
    private Iterator<Object[]>     current;

    RowsOfFiles(final Iterator<Object[]> first, final Evaluable having) {
      this.having = having;
      this.current = first;
      queue(over, 0);
    }

    /** The files of a split come before those of an earlier one, so that few are open. */
    private void queue(final SplitFiles split, final int splits) {
      for (int i = SplitFiles.COUNT - 1; i >= 0; i--)
        if (split.has(i))
          pending.addFirst(new File(split, i, splits));
    }

    @Override
    public boolean hasNext() {
      while (!current.hasNext()) {
        // the rows that are read out are not held while the next file is read
        current = Collections.emptyIterator();
        if (pending.isEmpty())
          return false;
        readAhead();
        final File file = pending.removeFirst();
        if (file.answer == null)
          current = read(file).iterator();
        else {
          current = file.answer.iterator();
          // not by the worker: after a cancel one may still run while the statement closes its files
          file.split.discard(file.number);
        }
      }
      return true;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      return current.next();
    }

    /** Lets workers read the next files that none had yet, as many as fit in memory together. */
    private void readAhead() {
      // the answers of files that workers read before are in memory until they are taken
      if (runner == null || lastBytes == 0 || having != null && !having.isPure() || pending.stream().anyMatch(file -> file.answer != null))
        return;
      // the files of one split are cut by a hash, so most are about as large as the one before
      final List<File> next = pending.stream().takeWhile(file -> !file.tried && file.splits == lastSplits)
          .limit(capBytes / (lastBytes + lastBytes / 4)).toList();
      if (next.size() < 2)
        return;
      final List<Runnable> tasks = new ArrayList<>(next.size());
      for (final File file : next) {
        file.tried = true;
        tasks.add(() -> tryRead(file, capBytes / next.size()));
      }
      runner.accept(tasks);
    }

    /** On a worker: puts the groups of a file together if they fit in {@code most} bytes. */
    private void tryRead(final File file, final long most) {
      int read = 0;
      try {
        final BuildMemory memory = memoryFor(file, most);
        final Map<List<Object>, Group> groups = new LinkedHashMap<>();
        for (final Iterator<Object[]> rows = file.split.readAgain(file.number); rows.hasNext(); ) {
          if ((read++ & CHECKED_ROWS - 1) == 0 && isStopped())
            return;
          final Object[] row = rows.next();
          if (!add(SelectPlan.distinctKey(row, keys.length), row, groups, memory))
            return;
        }
        file.answer = answersOf(groups, having);
      } catch (final RuntimeException e) {
        // the thread of the statement meets it again, if it gets there
        file.answer = null;
      }
    }

    private BuildMemory memoryFor(final File file, final long most) {
      final BuildMemory memory = GroupStage.newMemory(most);
      memory.chargeBytes(file.split.bufferSize());
      return memory;
    }

    /**
     * Adds a row of a file to its group, or answers {@code false} when the memory has no room for a new one. A value that {@code min} or
     * {@code max} keeps can get longer: that is charged too.
     */
    private boolean add(final List<Object> key, final Object[] row, final Map<List<Object>, Group> groups, final BuildMemory memory) {
      final Group before = groups.get(key);
      if (before == null && !memory.tryCharge(row, GROUP_BYTES + STATE_BYTES * specs.length))
        return false;
      final Group group = before == null ? newGroup(Arrays.copyOf(row, keys.length)) : before;
      final long held = before == null ? 0 : keptBytes(before);
      int at = keys.length;
      for (final Accumulator state : group.states) {
        state.mergeSaved(row, at);
        at += state.savedWidth();
      }
      if (before == null)
        groups.put(key, group);
      else
        memory.chargeBytes(keptBytes(group) - held);
      return true;
    }

    /** Puts the groups of a file together. Those that do not fit are split into files again. */
    private List<Object[]> read(final File file) {
      final int splits = file.splits + 1;
      // over the cap no new group is made, and those that are there may still grow
      final BuildMemory memory = memoryFor(file, capBytes).whenFull(() -> {
      });
      final Map<List<Object>, Group> groups = new LinkedHashMap<>();
      SplitFiles rest = null;
      for (final Iterator<Object[]> rows = file.split.read(file.number); rows.hasNext(); ) {
        final Object[] row = rows.next();
        final List<Object> key = SelectPlan.distinctKey(row, keys.length);
        // once a group did not fit, no new one is made: the groups in memory come before those of the files
        if ((rest == null || groups.containsKey(key)) && add(key, row, groups, memory))
          continue;
        if (rest == null) {
          // no group fits, or the hashes do not tell the keys apart: a split would not make the rest smaller
          if (groups.isEmpty() || file.splits == SplitFiles.MAX_SPLITS)
            memory.refuse();
          rest = new SplitFiles(files, memory, splits);
        }
        rest.write(key, row);
      }
      lastBytes = memory.used();
      lastSplits = file.splits;
      if (rest != null) {
        rest.finish();
        queue(rest, splits);
      }
      return answersOf(groups, having);
    }
  }
}
