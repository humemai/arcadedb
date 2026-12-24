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

import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowFile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The groups of a correlated aggregate, looked up by key in any order (fork issue #731). While they fit the memory they are in a
 * map. When they do not, all of them go to one temporary file, sorted by the hash of the key, and memory keeps for each block of
 * the file where it starts and the hash of its last row: a lookup reads the block that can hold its key, and the next ones only
 * while they can go on with the same hash. Add all groups, {@link #finish()}, then {@link #get}. One thread at a time.
 *
 * <p>The groups can be given up, so their files take at most half of what is left of the limit of the temporary files when they
 * start: a sort or a join of the same statement still has the other half.
 */
final class GroupStore implements AutoCloseable {
  /** A block of the file ends at this many rows, or at this many estimated bytes, fewer under a small cap. */
  private static final int  BLOCK_ROWS  = 64;
  private static final long BLOCK_BYTES = 8192;
  /** What a block takes in the index: an offset and a hash, in arrays that can be twice as long as needed. */
  private static final long INDEX_ENTRY = 24;

  /** A row of the file: the hash of the key, the values of the key, and the aggregates. */
  private static final Comparator<Object[]> BY_HASH = (a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]);

  private final TemporaryFiles files;
  private final BuildMemory    memory;
  private final int            keys;
  /** The groups while they fit, {@code null} once they go to files. */
  private Map<List<Object>, List<Object[]>> map = new HashMap<>();
  private ExternalSort         sort;
  private RowFile              file;
  /** What {@link TemporaryFiles#capOfWrittenRows()} said before the groups were written, while {@link #writing}. */
  private long                 writtenCap;
  private boolean              writing;
  /** The bytes that the files of the groups may still take. */
  private long                 allowance;
  /** The offset of each block, and after the last one the end of the file. */
  private long[]               starts;
  private int[]                lastHashes;
  private int                  blocks;
  /** The block that was read last: neighbouring rows of the outer query often ask for the same key. */
  private List<Object[]>       block;
  private int                  blockNumber;
  private boolean              duplicate;

  /**
   * @param files  where to write, {@code null} for nowhere
   * @param memory what the groups, and later the index and the block that is read, are charged to
   * @param keys   how many values a key has
   */
  GroupStore(final TemporaryFiles files, final BuildMemory memory, final int keys) {
    this.files = files;
    this.memory = memory;
    this.keys = keys;
  }

  /**
   * Keeps the group of a key: {@code row} holds the values of the key as the subquery gave them, then the aggregates.
   *
   * @throws PostgreSQLEvaluationException when neither the memory nor a file can keep it, or the files would take too much
   */
  void add(final List<Object> key, final Object[] row) {
    // two groups of one key: they will not be looked up, so no more of them is kept
    if (duplicate)
      return;
    if (map != null) {
      if (memory.tryCharge(row, 0)) {
        if (map.put(key, Collections.singletonList(Arrays.copyOfRange(row, keys, row.length))) != null)
          duplicate = true;
        return;
      }
      spill();
    }
    write(key, row, keys);
  }

  private void spill() {
    if (files == null || !files.enabled())
      memory.refuse();
    writtenCap = files.capOfWrittenRows();
    writing = true;
    final long remaining = files.remaining();
    allowance = remaining == Long.MAX_VALUE ? remaining : remaining / 2;
    sort = new ExternalSort(files, newMemory(), BY_HASH, Long.MAX_VALUE);
    for (final Iterator<Map.Entry<List<Object>, List<Object[]>>> held = map.entrySet().iterator(); held.hasNext(); ) {
      final Map.Entry<List<Object>, List<Object[]>> group = held.next();
      write(group.getKey(), group.getValue().get(0), 0);
      held.remove();
    }
    map = null;
    memory.releaseTo(0);
  }

  /** Gives the sort the row of the file for a group whose aggregates start at {@code from}. */
  private void write(final List<Object> key, final Object[] row, final int from) {
    final Object[] stored = new Object[1 + keys + row.length - from];
    stored[0] = hashOf(key);
    for (int i = 0; i < keys; i++)
      stored[1 + i] = key.get(i);
    System.arraycopy(row, from, stored, 1 + keys, row.length - from);
    allowed(() -> sort.add(stored));
  }

  /** Writes files of the groups, which count against what they may still take. */
  private void allowed(final Runnable work) {
    final long before = files.written();
    files.allow(allowance);
    try {
      work.run();
    } finally {
      files.allow(Long.MAX_VALUE);
      if (allowance != Long.MAX_VALUE)
        allowance -= files.written() - before;
    }
  }

  /**
   * The hash that the file is sorted by. {@link List#hashCode()} gives one value to many pairs of numbers, {@code (a, b)} and
   * {@code (a + 1, b - 31)} for one, so the bits of each value are mixed first (the finaliser of MurmurHash3).
   */
  static int hashOf(final List<Object> key) {
    int hash = 0;
    for (final Object value : key) {
      int mixed = value.hashCode();
      mixed ^= mixed >>> 16;
      mixed *= 0x85ebca6b;
      mixed ^= mixed >>> 13;
      mixed *= 0xc2b2ae35;
      mixed ^= mixed >>> 16;
      hash = 31 * hash + mixed;
    }
    return hash;
  }

  private BuildMemory newMemory() {
    return new BuildMemory(memory.cap(), "a correlated subquery", "the answers of all keys are kept to be looked up");
  }

  /** Whether the groups can be looked up: not when two of them have one key. */
  boolean finish() {
    if (map == null && !duplicate)
      allowed(this::writeBlocks);
    return !duplicate;
  }

  private void writeBlocks() {
    final int bufferSize = RowFile.bufferSize(memory.cap());
    file = new RowFile(files, bufferSize, true);
    starts = new long[17];
    lastHashes = new int[16];
    final long blockBytes = Math.min(BLOCK_BYTES, memory.cap() / 8);
    // the rows of one hash: two of them with one key are two groups that the common type made one
    final List<Object[]> sameHash = new ArrayList<>(1);
    final BuildMemory sameHashMemory = newMemory();
    int rows = 0;
    long estimate = 0;
    long largest = 0;
    int hash = 0;
    for (final Iterator<Object[]> sorted = sort.rows(); sorted.hasNext(); ) {
      final Object[] row = sorted.next();
      if (!sameHash.isEmpty() && (Integer) row[0] != hash) {
        sameHash.clear();
        sameHashMemory.releaseTo(0);
      }
      hash = (Integer) row[0];
      for (final Object[] other : sameHash)
        if (Arrays.equals(row, 1, 1 + keys, other, 1, 1 + keys)) {
          duplicate = true;
          return;
        }
      sameHashMemory.charge(row);
      sameHash.add(row);
      if (!file.write(row))
        memory.refuse();
      estimate += BuildMemory.sizeOf(row);
      if (++rows == BLOCK_ROWS || estimate >= blockBytes || !sorted.hasNext()) {
        largest = Math.max(largest, estimate + addBlock(hash));
        rows = 0;
        estimate = 0;
      }
    }
    sort.close();
    sort = null;
    file.finish();
    // the block that a lookup reads: its bytes and its rows
    memory.chargeBytes(largest + bufferSize);
    written();
  }

  /** The answer of the statement is the one that a run for each key gives: the files of the groups do not make it larger. */
  private void written() {
    if (writing) {
      files.rowsWritten(writtenCap);
      writing = false;
    }
  }

  /** Ends a block whose last row has this hash, and answers its bytes in the file. */
  private long addBlock(final int hash) {
    memory.chargeBytes(INDEX_ENTRY);
    if (blocks == lastHashes.length) {
      lastHashes = Arrays.copyOf(lastHashes, 2 * blocks);
      starts = Arrays.copyOf(starts, 2 * blocks + 1);
    }
    lastHashes[blocks] = hash;
    starts[blocks + 1] = file.offset();
    blocks++;
    return starts[blocks] - starts[blocks - 1];
  }

  /** The row of aggregates of the key, {@code null} when it has no group. */
  List<Object[]> get(final List<Object> key) {
    if (map != null)
      return map.get(key);
    final int hash = hashOf(key);
    // the first block whose last hash is not below that of the key
    int low = 0;
    for (int high = blocks; low < high; ) {
      final int middle = (low + high) >>> 1;
      if (lastHashes[middle] < hash)
        low = middle + 1;
      else
        high = middle;
    }
    for (int number = low; number < blocks; number++) {
      if (block == null || blockNumber != number) {
        block = null;
        block = file.readBetween(starts[number], starts[number + 1]);
        blockNumber = number;
      }
      for (final Object[] row : block)
        if ((Integer) row[0] == hash && matches(row, key))
          return Collections.singletonList(Arrays.copyOfRange(row, 1 + keys, row.length));
      if (lastHashes[number] != hash)
        break;
    }
    return null;
  }

  private boolean matches(final Object[] row, final List<Object> key) {
    for (int i = 0; i < keys; i++)
      if (!row[1 + i].equals(key.get(i)))
        return false;
    return true;
  }

  /** Deletes the files. */
  @Override
  public void close() {
    if (sort != null) {
      sort.close();
      sort = null;
    }
    if (file != null) {
      file.close();
      file = null;
    }
    // given up while they were written
    written();
    map = null;
    block = null;
  }
}
