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

import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowFile;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.Consumer;

/**
 * A sort that can write to temporary files (fork issue #699): add all rows, then take them in order, once. While the rows fit the
 * memory they are sorted there, with the stable sort of a list. When the memory is full the rows that are held are sorted and
 * written to a file as one run, and at the end the runs are merged, with one row of each in memory. Rows that tie come in the order
 * they were added, as they do in memory: a run holds rows that were added one after the other, only neighbouring runs are merged,
 * and of two equal rows the one of the earlier run is first. With a limit, only the rows that can still be wanted are kept
 * ({@link SelectPlan.FirstRows}), and files are written only when the wanted rows do not fit.
 */
final class ExternalSort implements AutoCloseable {
  /** The most runs that are merged at one time. */
  private static final int MOST_MERGED = 32;

  /** A sorted file with this many rows; its level is how often its rows have been merged. */
  private record Run(RowFile file, int level, long rows) {
  }

  private final TemporaryFiles       files;
  private final BuildMemory          memory;
  private final Comparator<Object[]> order;
  private final long                 wanted;
  private final SelectPlan.FirstRows held;
  /** The runs in the order of their rows. */
  private final List<Run>            runs = new ArrayList<>();
  /** The estimated bytes of the largest row that was written. */
  private long                       largest;

  /**
   * @param files  where to write, {@code null} for nowhere
   * @param memory what the rows that are held are charged to; over its cap they are written, or the statement is refused by it
   * @param wanted how many of the first rows are taken
   */
  ExternalSort(final TemporaryFiles files, final BuildMemory memory, final Comparator<Object[]> order, final long wanted) {
    this.files = files;
    this.memory = memory;
    this.order = order;
    this.wanted = wanted;
    this.held = new SelectPlan.FirstRows((int) Math.min(wanted, SelectPlan.FirstRows.MOST), memory, order);
  }

  void add(final Object[] row) {
    // a row that is not in the answer needs no room
    if (wanted == 0 || held.drops(row))
      return;
    if (!memory.fits(row)) {
      // as FirstRows does: a sort that drops at least a fifth of the rows makes room without a file
      if (held.rows.size() - wanted > wanted / 4) {
        held.trim();
        if (held.drops(row))
          return;
      }
      if (!memory.fits(row) && !held.rows.isEmpty())
        writeRun();
    }
    held.add(row);
  }

  /**
   * Gives the wanted rows after the first {@code skip} ones, in order, and lets go of each row that it has given: the row and its
   * charge, so that what takes the rows can charge them to the same memory.
   */
  void forEach(final long skip, final Consumer<Object[]> sink) {
    if (runs.isEmpty()) {
      held.trim();
      for (int i = 0; i < held.rows.size(); i++) {
        final Object[] row = held.rows.set(i, null);
        memory.release(row);
        if (i >= skip)
          sink.accept(row);
      }
      held.rows.clear();
      return;
    }
    // the rows that are left go to a file too: what takes the rows of the merge has the memory to itself
    if (!held.rows.isEmpty())
      writeRun();
    final int most = mostMerged();
    while (runs.size() > most)
      mergeSmallest(Math.min(most, runs.size() - most + 1));
    final long[] number = new long[1];
    merge(runs, row -> {
      if (number[0]++ >= skip)
        sink.accept(row);
    });
  }

  private void writeRun() {
    if (files == null || !files.enabled())
      memory.refuse();
    held.trim();
    final RowFile file = newFile();
    runs.add(new Run(file, 0, held.rows.size()));
    for (final Object[] row : held.rows) {
      largest = Math.max(largest, BuildMemory.sizeOf(row));
      write(file, row);
      memory.release(row);
    }
    held.rows.clear();
    file.finish();
    // from here on an answer can be larger than what the cap let through before
    files.rowsWritten(memory.cap());
    // merged as they come, so that few files are open: as many runs of one level make one of the next
    for (int most = mostMerged(); runs.size() >= most && runs.get(runs.size() - most).level() == runs.getLast().level(); )
      merge(runs.size() - most, most);
  }

  /** Fewer than {@link #MOST_MERGED} when rows are wide: the rows that a merge holds, one of each run, stay within half the cap. */
  private int mostMerged() {
    return (int) Math.max(2, Math.min(MOST_MERGED, memory.cap() / 2 / (largest + RowFile.bufferSize(memory.cap()))));
  }

  /**
   * Merges the {@code count} neighbouring runs with the fewest rows. Many runs can be left when wide rows came late, and then only
   * few are merged at one time: always taking the last ones would write the rows of those again with every merge.
   */
  private void mergeSmallest(final int count) {
    int from = 0;
    long fewest = Long.MAX_VALUE;
    for (int i = 0; i + count <= runs.size(); i++) {
      final long rows = runs.subList(i, i + count).stream().mapToLong(Run::rows).sum();
      if (rows < fewest) {
        fewest = rows;
        from = i;
      }
    }
    merge(from, count);
  }

  /** Replaces {@code count} runs, from number {@code from}, by their merge. */
  private void merge(final int from, final int count) {
    final List<Run> replaced = runs.subList(from, from + count);
    final List<Run> merged = new ArrayList<>(replaced);
    final RowFile file = newFile();
    replaced.clear();
    runs.add(from, new Run(file, merged.getLast().level() + 1, Math.min(wanted, merged.stream().mapToLong(Run::rows).sum())));
    try {
      merge(merged, row -> write(file, row));
      file.finish();
    } finally {
      for (final Run run : merged)
        run.file().close();
    }
  }

  /** The wanted rows of the runs, in order. A run is closed, and so deleted, when its last row is read. */
  private void merge(final List<Run> inputs, final Consumer<Object[]> sink) {
    final Object[][] heads = new Object[inputs.size()][];
    final List<Iterator<Object[]>> rows = new ArrayList<>(inputs.size());
    final PriorityQueue<Integer> next = new PriorityQueue<>(inputs.size(), (a, b) -> {
      final int result = order.compare(heads[a], heads[b]);
      return result != 0 ? result : Integer.compare(a, b);
    });
    for (int i = 0; i < inputs.size(); i++) {
      rows.add(inputs.get(i).file().read());
      heads[i] = rows.get(i).next();
      next.add(i);
    }
    for (long given = 0; given < wanted && !next.isEmpty(); given++) {
      final int i = next.poll();
      final Object[] row = heads[i];
      heads[i] = null;
      if (rows.get(i).hasNext()) {
        heads[i] = rows.get(i).next();
        next.add(i);
      }
      sink.accept(row);
    }
  }

  private RowFile newFile() {
    // kept: the query that gives the rows may still be running, and closes its own files when it ends
    return new RowFile(files, RowFile.bufferSize(memory.cap()), true);
  }

  private void write(final RowFile file, final Object[] row) {
    if (!file.write(row))
      memory.refuse();
  }

  /** Deletes the files. */
  @Override
  public void close() {
    for (final Run run : runs)
      run.file().close();
    runs.clear();
  }
}
