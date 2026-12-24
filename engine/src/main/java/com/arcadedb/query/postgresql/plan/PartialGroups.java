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
import java.util.concurrent.atomic.AtomicLong;

/**
 * The groups of a {@code GROUP BY}, or the one group of an aggregate without it, that the workers of a parallel scan make (fork issue
 * #757). Each part of the scan has groups of its own, and {@link #rows()} puts them together in the order of the parts. So the groups
 * come in the order of their first row, a group has the key values of its first row, and of two equal values {@code min} and
 * {@code max} give the first, as when one thread reads the rows in order. The one difference is the rounding of a sum of
 * {@code real} or {@code double precision} values: it depends on the parts, as it does in PostgreSQL, but not on which worker was
 * faster, so the same table gives the same answer each time.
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

  /** After this many rows of a part, more than one group for each {@link #ROWS_PER_GROUP} rows would leave most of the work to the end. */
  private static final int  FIRST_ROWS     = 1024;
  private static final int  ROWS_PER_GROUP = 4;
  /** The estimated bytes of a group besides its key values: the key list and the hash table entry. */
  private static final long GROUP_BYTES    = 128;
  private static final long STATE_BYTES    = 64;

  private record Group(Object[] values, Accumulator[] states) {
  }

  private final Evaluable[]         keys;
  private final AggregateSpec[]     specs;
  private final long                capBytes;
  /** By the number of the part. */
  private final Map<Integer, Map<List<Object>, Group>> parts = new ConcurrentSkipListMap<>();
  private final AtomicLong          bytes = new AtomicLong();
  private final AtomicLong          rows  = new AtomicLong();

  PartialGroups(final Evaluable[] keys, final List<AggregateSpec> specs, final long capBytes) {
    this.keys = keys;
    this.specs = specs.toArray(new AggregateSpec[0]);
    this.capBytes = capBytes;
  }

  /** What one worker has at hand: the groups of the part that it reads. */
  final class Worker {
    private int                      part = -1;
    private Map<List<Object>, Group> groups;
    private Group                    only;
    private long                     read;

    /** Adds a row of a part. A worker reads one part to its end before the next. */
    void add(final int number, final Object[] row) {
      if (number != part) {
        end();
        part = number;
        groups = new LinkedHashMap<>();
        only = null;
        parts.put(number, groups);
      }
      if (++read == FIRST_ROWS && groups.size() > FIRST_ROWS / ROWS_PER_GROUP)
        throw new GivenUp();
      try {
        final Group group = keys.length == 0 ? theOnly() : groupOf(row);
        for (int a = 0; a < specs.length; a++)
          group.states[a].addRow(specs[a], row, null);
      } catch (final RuntimeException e) {
        // the thread of the statement meets the same row again, and raises its error
        throw new GivenUp();
      }
    }

    /** The part is over. */
    private void end() {
      rows.addAndGet(read);
      read = 0;
    }

    private Group theOnly() {
      if (only == null) {
        only = newGroup(new Object[0]);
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
        if (bytes.addAndGet(BuildMemory.sizeOf(values) + GROUP_BYTES + STATE_BYTES * specs.length) > capBytes)
          throw new GivenUp();
        group = newGroup(values);
        groups.put(key, group);
      }
      return group;
    }
  }

  private Group newGroup(final Object[] values) {
    final Accumulator[] states = new Accumulator[specs.length];
    for (int a = 0; a < states.length; a++)
      states[a] = Accumulator.create(specs[a], null);
    return new Group(values, states);
  }

  /** The rows that the workers added, once all of them are done. */
  long rowsAdded(final List<Worker> workers) {
    workers.forEach(Worker::end);
    return rows.get();
  }

  /** The group rows, each the key values and then the aggregates. Without a {@code GROUP BY} there is one, also when no row was added. */
  List<Object[]> rows() {
    final Map<List<Object>, Group> all = new LinkedHashMap<>();
    for (final Map<List<Object>, Group> part : parts.values())
      part.forEach((key, group) -> {
        final Group first = all.putIfAbsent(key, group);
        if (first != null)
          for (int a = 0; a < specs.length; a++)
            first.states[a].merge(group.states[a]);
      });
    if (keys.length == 0 && all.isEmpty())
      all.put(List.of(), newGroup(new Object[0]));
    final List<Object[]> out = new ArrayList<>(all.size());
    for (final Group group : all.values()) {
      final Object[] row = new Object[keys.length + specs.length];
      System.arraycopy(group.values, 0, row, 0, keys.length);
      for (int a = 0; a < specs.length; a++)
        row[keys.length + a] = group.states[a].result();
      out.add(row);
    }
    return out;
  }
}
