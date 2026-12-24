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
import com.arcadedb.query.postgresql.plan.SelectPlan.Accumulator;
import com.arcadedb.query.postgresql.plan.SelectPlan.AggregateSpec;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The groups of a {@code GROUP BY}, or the one group of an aggregate without it, that the workers of a parallel scan make (fork issue
 * #757). Each part of the scan has groups of its own, and they are put together in the order of the parts. So the groups
 * come in the order of their first row, a group has the key values of its first row, and of two equal values {@code min} and
 * {@code max} give the first, as when one thread reads the rows in order. The one difference is the rounding of a sum of
 * {@code real} or {@code double precision} values: it depends on the parts, as it does in PostgreSQL, but not on which worker was
 * faster. Only when the groups are close to the cap of the memory can the workers give up in one run and not in another.
 *
 * <p>A worker that cannot go on throws {@link GivenUp}: the caller then groups the rows on its own thread, which can write files,
 * and raises the error of a row only if the statement gets there.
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
  /** The estimated bytes of a group besides its key values: the key list and the hash table entry. */
  private static final long GROUP_BYTES    = 128;
  private static final long STATE_BYTES    = 64;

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
  /** The groups of all parts that were put together, in the order of the parts. */
  private final Groups          all      = new Groups();
  /** The parts that are read to their end and not in {@link #all}, by their number. */
  private final ConcurrentSkipListMap<Integer, Groups> finished = new ConcurrentSkipListMap<>();
  private final List<Worker>    workers  = new CopyOnWriteArrayList<>();
  private final ReentrantLock   merging  = new ReentrantLock();
  /** What all groups are estimated to hold, those of a part twice until it is put together with the others. */
  private final AtomicLong      bytes    = new AtomicLong();
  private volatile boolean      givenUp;

  PartialGroups(final Evaluable[] keys, final List<AggregateSpec> specs, final long capBytes) {
    this.keys = keys;
    this.specs = specs.toArray(new AggregateSpec[0]);
    this.capBytes = capBytes;
  }

  Worker newWorker() {
    final Worker worker = new Worker();
    workers.add(worker);
    return worker;
  }

  GivenUp giveUp() {
    givenUp = true;
    return new GivenUp();
  }

  /** What one worker has at hand: the groups of the part that it reads. It takes the parts in the order of their numbers. */
  final class Worker {
    /** The last part a row came from. The worker is done with every part before it. */
    private volatile int part = -1;
    private Groups       groups;
    private Group        only;
    private long         rows;
    /** The groups that this worker made, the same one again for each part. */
    private long         made;

    private Worker() {
    }

    /** Adds a row of a part. */
    void add(final int number, final Object[] row) {
      // the other workers stop too: what they still did would be done again
      if (givenUp)
        throw new GivenUp();
      if (number != part) {
        finish();
        part = number;
        groups = new Groups();
        only = null;
        mergeFinished();
      }
      if (++rows == FIRST_ROWS && made > FIRST_ROWS / ROWS_PER_GROUP)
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

    private void finish() {
      if (groups == null)
        return;
      // the values that min and max keep: counted when the part is over, as they change from row to row
      for (final Group group : groups.byKey.values())
        charge(groups, keptBytes(group));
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
        charge(groups, sizeOf(values));
        group = newGroup(values);
        groups.byKey.put(key, group);
        ++made;
      }
      return group;
    }
  }

  private void charge(final Groups to, final long more) {
    to.bytes += more;
    if (bytes.addAndGet(more) > capBytes)
      throw giveUp();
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
    final Accumulator[] states = new Accumulator[specs.length];
    for (int a = 0; a < states.length; a++)
      states[a] = Accumulator.create(specs[a], null);
    return new Group(values, states);
  }

  /**
   * Puts the parts together that no part still being read comes before, so that the memory holds the groups and a few parts, not all
   * parts. The parts are taken in the order of their numbers, so those before the part of every worker are done.
   */
  private void mergeFinished() {
    // another worker does it, and this one goes on reading
    if (!merging.tryLock())
      return;
    try {
      int first = Integer.MAX_VALUE;
      for (final Worker worker : workers)
        first = Math.min(first, worker.part);
      mergeBefore(first);
    } finally {
      merging.unlock();
    }
  }

  private void mergeBefore(final int end) {
    for (Map.Entry<Integer, Groups> next; (next = finished.firstEntry()) != null && next.getKey() < end; ) {
      final Groups part = finished.remove(next.getKey());
      part.byKey.forEach((key, group) -> {
        final Group before = all.byKey.get(key);
        if (before == null) {
          charge(all, sizeOf(group.values) + keptBytes(group));
          all.byKey.put(key, group);
          return;
        }
        final long held = keptBytes(before);
        for (int a = 0; a < specs.length; a++)
          before.states[a].merge(group.states[a]);
        charge(all, keptBytes(before) - held);
      });
      bytes.addAndGet(-part.bytes);
    }
  }

  /** The workers are done: answers how many rows they added. */
  long finish() {
    long rows = 0;
    for (final Worker worker : workers) {
      worker.finish();
      rows += worker.rows;
    }
    mergeBefore(Integer.MAX_VALUE);
    return rows;
  }

  /** The group rows, each the key values and then the aggregates. Without a {@code GROUP BY} there is one, also when no row was added. */
  List<Object[]> rows() {
    if (keys.length == 0 && all.byKey.isEmpty())
      all.byKey.put(List.of(), newGroup(new Object[0]));
    final List<Object[]> out = new ArrayList<>(all.byKey.size());
    for (final Group group : all.byKey.values()) {
      final Object[] row = new Object[keys.length + specs.length];
      System.arraycopy(group.values, 0, row, 0, keys.length);
      for (int a = 0; a < specs.length; a++)
        row[keys.length + a] = group.states[a].result();
      out.add(row);
    }
    return out;
  }
}
