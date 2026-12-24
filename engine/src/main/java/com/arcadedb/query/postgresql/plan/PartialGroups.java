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
import com.arcadedb.query.postgresql.plan.join.SplitFiles;
import com.arcadedb.query.sql.executor.ParallelRecordScan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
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
 * faster. Only when the groups are close to the cap of the memory can the workers give up in one run and not in another.
 *
 * <p>When half of the cap holds the groups that are put together, or three quarters of it these and the parts that wait, a group that is
 * not among them goes to a file, chosen by the hash of its key, as a row of the key values and the states of the aggregates (fork issue
 * #766). So putting a part together gives its memory back from then on.
 * One worker at a time puts groups together, under a lock, so one thread at a time uses the files. A file holds its groups in the order
 * of the parts too, and {@link #rows} puts them together, one file after the other.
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
  /** When a worker has read this many rows of its table to get so far, as below a join that drops most, too much would be read twice. */
  private static final int  FIRST_SCANNED  = 4 * FIRST_ROWS;
  /** How often a worker looks whether the statement is stopped, in rows; a power of two. */
  private static final int  CHECKED_ROWS   = 4096;
  /** The estimated bytes of a group besides its key values: the key list and the hash table entry. */
  private static final long GROUP_BYTES    = 128;
  private static final long STATE_BYTES    = 64;
  /** The longest that a worker waits for the one that reads the first part, while that does not finish it. */
  private static final long LONGEST_WAIT   = TimeUnit.SECONDS.toNanos(1);

  private record Group(Object[] values, Accumulator[] states) {
  }

  /** The groups of one part, or of all parts put together so far, and what they are estimated to hold. */
  private static final class Groups {
    private final Map<List<Object>, Group> byKey = new LinkedHashMap<>();
    private long                           bytes;
  }

  private final Evaluable[]     keys;
  private final AggregateSpec[] specs;
  private final long            capBytes;
  /** The number of values that the states of a group are in a file. */
  private final int             savedWidth;
  /** Where groups over the cap go, {@code null} for nowhere. */
  private final TemporaryFiles  files;
  /** What the statement had written before {@link #over}. */
  private long                  writtenBefore;
  /** The groups of all parts that were put together, in the order of the parts, without those in {@link #over}. */
  private final Groups          all      = new Groups();
  /** The groups for which {@link #all} had no room, {@code null} for none. No group is added to {@link #all} once there are such. */
  private SplitFiles            over;
  /** The parts that are read to their end and not in {@link #all}, by their number. */
  private final ConcurrentSkipListMap<Integer, Groups> finished = new ConcurrentSkipListMap<>();
  private final List<Worker>    workers  = new CopyOnWriteArrayList<>();
  private final ReentrantLock   merging  = new ReentrantLock();
  /** What all groups are estimated to hold, those of a part twice until it is put together with the others. */
  private final AtomicLong      bytes    = new AtomicLong();
  private volatile boolean      givenUp;
  private volatile long         longestWait = LONGEST_WAIT;
  private volatile long         deadline;

  PartialGroups(final Evaluable[] keys, final List<AggregateSpec> specs, final long capBytes, final TemporaryFiles files) {
    this.keys = keys;
    this.specs = specs.toArray(new AggregateSpec[0]);
    this.capBytes = capBytes;
    this.files = files;
    this.savedWidth = Arrays.stream(newStates()).mapToInt(Accumulator::savedWidth).sum();
  }

  /** @param deadline when the statement is out of time, in milliseconds since the epoch, 0 for never */
  void until(final long deadline) {
    this.deadline = deadline;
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
    private Groups       groups;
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
      ++scanned;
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
        groups = new Groups();
      // one row of the table can come here many times, below joins
      if ((rows & CHECKED_ROWS - 1) == 0 && (Thread.currentThread().isInterrupted() || deadline > 0 && System.currentTimeMillis() > deadline))
        throw giveUp();
      if (++rows == FIRST_ROWS && made > FIRST_ROWS / ROWS_PER_GROUP && scanned <= FIRST_SCANNED && mayStop)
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
      // the values that min and max keep: counted when the part is over, as they change from row to row
      long kept = 0;
      for (final Group group : groups.byKey.values())
        kept += keptBytes(group);
      if (kept > 0)
        chargePart(part, groups, kept);
      finished.put(part, groups);
      groups = null;
    }

    private Group theOnly() {
      if (only == null) {
        only = newGroup(new Object[0]);
        groups.byKey.put(List.of(), only);
      }
      return only;
    }

    private Group groupOf(final Object[] row) {
      final Object[] values = new Object[keys.length];
      for (int i = 0; i < values.length; i++)
        values[i] = keys[i].eval(row);
      final List<Object> key = SelectPlan.distinctKey(values, values.length);
      Group group = groups.byKey.get(key);
      if (group == null) {
        chargePart(part, groups, sizeOf(values));
        group = newGroup(values);
        groups.byKey.put(key, group);
        ++made;
      }
      return group;
    }
  }

  private void charge(final Groups to, final long more) {
    to.bytes += more;
    if (bytes.addAndGet(more) > mostBytes())
      throw giveUp();
  }

  /**
   * {@link #charge} for the part that a worker reads. When three quarters of the memory are full, also of parts that wait for the first
   * one, the worker waits too. The one that reads the first part goes on, up to a quarter over the cap.
   */
  private void chargePart(final int part, final Groups to, final long more) {
    to.bytes += more;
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
      mergeFinished(true);
      final int first = firstPart();
      if (bytes.get() <= (part == first ? mostBytes() : most))
        return;
      if (givenUp)
        throw new GivenUp();
      if (first != waitedFor) {
        waitedFor = first;
        since = System.nanoTime();
      }
      if (part == first || Thread.currentThread().isInterrupted() || System.nanoTime() - since > longestWait
          || deadline > 0 && System.currentTimeMillis() > deadline)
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
    return BuildMemory.sizeOf(values) + GROUP_BYTES + STATE_BYTES * specs.length;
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
   */
  private void mergeFinished(final boolean wait) {
    if (wait)
      merging.lock();
    else if (!merging.tryLock())
      return;
    try {
      mergeBefore(firstPart());
    } finally {
      merging.unlock();
    }
  }

  private void mergeBefore(final int end) {
    for (Map.Entry<Integer, Groups> next; (next = finished.firstEntry()) != null && next.getKey() < end; ) {
      final Groups part = finished.remove(next.getKey());
      // its groups are charged again, one by one, or are in a file
      bytes.addAndGet(-part.bytes);
      part.byKey.forEach((key, group) -> {
        final Group before = all.byKey.get(key);
        if (before == null) {
          final long size = sizeOf(group.values) + keptBytes(group);
          if (over != null || mayWrite() && (all.bytes + size > capBytes / 2 || bytes.get() + size > capBytes - capBytes / 4)) {
            write(key, group);
            return;
          }
          charge(all, size);
          all.byKey.put(key, group);
          return;
        }
        final long held = keptBytes(before);
        for (int a = 0; a < specs.length; a++)
          before.states[a].merge(group.states[a]);
        charge(all, keptBytes(before) - held);
      });
    }
  }

  private void write(final List<Object> key, final Group group) {
    if (givenUp)
      throw new GivenUp();
    try {
      if (over == null) {
        writtenBefore = files.written();
        over = new SplitFiles(files, GroupStage.newMemory(capBytes), 0);
        charge(all, (long) SplitFiles.COUNT * over.bufferSize());
      }
      final Object[] row = Arrays.copyOf(group.values, keys.length + savedWidth);
      int at = keys.length;
      for (final Accumulator state : group.states) {
        state.save(row, at);
        at += state.savedWidth();
      }
      over.write(key, row);
    } catch (final PostgreSQLEvaluationException e) {
      // a value that no file keeps, no space, or the limit of the files: the thread of the statement answers without this, or raises it
      throw giveUp();
    }
  }

  /**
   * Ends work that was given up, or that failed: a worker that still runs writes nothing from here on, and the statement does it again on
   * its own thread, with all of the memory and of the limit of the files.
   */
  void discard() {
    givenUp = true;
    merging.lock();
    try {
      if (over != null) {
        for (int i = 0; i < SplitFiles.COUNT; i++)
          over.discard(i);
        files.forgetWrittenSince(writtenBefore);
        over = null;
      }
      all.byKey.clear();
      finished.clear();
      workers.clear();
    } finally {
      merging.unlock();
    }
  }

  /** The workers are done: adds rows that come after those of all parts. */
  void addLast(final Iterator<Object[]> rows) {
    for (final Worker worker : workers) {
      worker.finish();
      worker.part = Integer.MAX_VALUE;
    }
    final Worker last = newWorker();
    last.mayStop = false;
    last.nextUnit(Integer.MAX_VALUE - 1);
    rows.forEachRemaining(last);
  }

  /** How many rows of the table the workers read. */
  long scanned() {
    return workers.stream().mapToLong(worker -> worker.scanned).sum();
  }

  /** The workers are done: answers how many rows they added. */
  long finish() {
    long rows = 0;
    for (final Worker worker : workers) {
      worker.finish();
      rows += worker.rows;
    }
    mergeBefore(Integer.MAX_VALUE);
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
    if (keys.length == 0 && all.byKey.isEmpty())
      all.byKey.put(List.of(), newGroup(new Object[0]));
    final List<Object[]> first = answersOf(all.byKey, having);
    return over == null ? first.iterator() : new RowsOfFiles(first, having);
  }

  /** The rows of these groups that pass {@code having}. The groups are given up. */
  private List<Object[]> answersOf(final Map<List<Object>, Group> groups, final Evaluable having) {
    final List<Object[]> out = new ArrayList<>(having == null ? groups.size() : 16);
    for (final Group group : groups.values()) {
      final Object[] row = new Object[keys.length + specs.length];
      System.arraycopy(group.values, 0, row, 0, keys.length);
      for (int a = 0; a < specs.length; a++)
        row[keys.length + a] = group.states[a].result();
      if (having == null || Boolean.TRUE.equals(having.eval(row)))
        out.add(row);
    }
    groups.clear();
    return out;
  }

  /** The group rows when some groups are in files: first those that were in memory, then those of one file after the other. */
  private final class RowsOfFiles implements SelectPlan.GroupsOfFiles {
    /** One file of a split, which was the {@code splits}th of its rows. */
    private record File(SplitFiles split, int number, int splits) {
    }

    private final Evaluable        having;
    private final ArrayDeque<File> pending = new ArrayDeque<>();
    private Iterator<Object[]>     current;

    RowsOfFiles(final List<Object[]> first, final Evaluable having) {
      this.having = having;
      this.current = first.iterator();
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
        final File file = pending.poll();
        if (file == null)
          return false;
        // the rows that are read out are not held while the next file is read
        current = Collections.emptyIterator();
        current = read(file).iterator();
      }
      return true;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      return current.next();
    }

    /** Puts the groups of a file together. Those that do not fit are split into files again. */
    private List<Object[]> read(final File file) {
      final int splits = file.splits + 1;
      final BuildMemory memory = GroupStage.newMemory(capBytes);
      memory.chargeBytes(file.split.bufferSize());
      final Map<List<Object>, Group> groups = new LinkedHashMap<>();
      SplitFiles rest = null;
      for (final Iterator<Object[]> rows = file.split.read(file.number); rows.hasNext(); ) {
        final Object[] row = rows.next();
        final List<Object> key = SelectPlan.distinctKey(row, keys.length);
        Group group = groups.get(key);
        if (group == null) {
          if (rest != null || !memory.tryCharge(row, GROUP_BYTES + STATE_BYTES * specs.length)) {
            if (rest == null) {
              // no group fits, or the hashes do not tell the keys apart: a split would not make the rest smaller
              if (groups.isEmpty() || file.splits == SplitFiles.MAX_SPLITS)
                memory.refuse();
              rest = new SplitFiles(files, memory, splits);
            }
            rest.write(key, row);
            continue;
          }
          group = newGroup(Arrays.copyOf(row, keys.length));
          groups.put(key, group);
        }
        int at = keys.length;
        for (final Accumulator state : group.states) {
          state.mergeSaved(row, at);
          at += state.savedWidth();
        }
      }
      if (rest != null) {
        rest.finish();
        queue(rest, splits);
      }
      return answersOf(groups, having);
    }
  }
}
