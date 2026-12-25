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
package com.arcadedb.query.postgresql.plan.join;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Stream;

/**
 * The hash table of a join: its rows by key, those of one key in the order in which they were read. When they are many, several threads
 * make it: each gives the keys of some rows and sorts them into {@link #PARTS} parts by key, and then each makes the table of a part.
 * Nobody changes it after that, so several threads may read it.
 */
final class RowsByKey {
  /** From so many rows on the other threads are asked. */
  static final int FOR_WORKERS = 16_384;

  private static final int PARTS = JoinSource.PARTITIONS;
  /** For the part of a key: no split into files has this number, so the rows of one file are spread over the parts too. */
  private static final int SPLIT = -1;
  /** The rows of which one task gives the keys. */
  private static final int CHUNK = 8_192;

  /** One table, or {@link #PARTS} of them, each with the keys of its {@link JoinSource#partitionOf part}. */
  private final List<Map<Object, List<Object[]>>> tables;
  private final int                               size;

  private RowsByKey(final List<Map<Object, List<Object[]>>> tables) {
    this.tables = tables;
    this.size = tables.stream().mapToInt(Map::size).sum();
  }

  /** The rows of a table that one thread made with {@link #add}. */
  static RowsByKey of(final Map<Object, List<Object[]>> table) {
    return new RowsByKey(List.of(table));
  }

  /**
   * @param rows    the rows, none of which has {@code NULL} in its key
   * @param keyOf   gives the key of the row at a position, on any thread
   * @param workers runs tasks on several threads and returns when all are done, {@code null} when there is only this thread
   */
  static RowsByKey of(final List<Object[]> rows, final IntFunction<Object> keyOf, final Consumer<List<Runnable>> workers) {
    if (workers == null || rows.size() < FOR_WORKERS) {
      final Map<Object, List<Object[]>> table = new HashMap<>();
      for (int i = 0; i < rows.size(); i++)
        add(table, keyOf.apply(i), rows.get(i));
      return of(table);
    }

    final Sorted[] chunks = new Sorted[(rows.size() + CHUNK - 1) / CHUNK];
    final List<Runnable> sorts = new ArrayList<>();
    for (int i = 0; i < chunks.length; i++) {
      final int chunk = i;
      sorts.add(() -> chunks[chunk] = Sorted.of(rows, chunk * CHUNK, Math.min(rows.size(), (chunk + 1) * CHUNK), keyOf));
    }
    workers.accept(sorts);

    final List<Map<Object, List<Object[]>>> tables = new ArrayList<>();
    final List<Runnable> fills = new ArrayList<>();
    for (int i = 0; i < PARTS; i++) {
      final int part = i;
      final Map<Object, List<Object[]>> table = new HashMap<>();
      tables.add(table);
      fills.add(() -> {
        for (final Sorted chunk : chunks)
          for (int at = chunk.ends[part]; at < chunk.ends[part + 1]; at++)
            add(table, chunk.keys[at], chunk.rows[at]);
      });
    }
    workers.accept(fills);
    return new RowsByKey(tables);
  }

  static void add(final Map<Object, List<Object[]>> table, final Object key, final Object[] row) {
    // mostly a key has one row
    table.computeIfAbsent(key, k -> new ArrayList<>(1)).add(row);
  }

  /**
   * Some rows with their keys, sorted by part and in each part in the order in which they were read.
   *
   * @param ends the rows of part {@code i} are those from {@code ends[i]} up to {@code ends[i + 1]}
   */
  private record Sorted(Object[] keys, Object[][] rows, int[] ends) {
    static Sorted of(final List<Object[]> rows, final int from, final int to, final IntFunction<Object> keyOf) {
      final int count = to - from;
      final Object[] keys = new Object[count];
      final byte[] parts = new byte[count];
      final int[] ends = new int[PARTS + 1];
      for (int i = 0; i < count; i++) {
        keys[i] = keyOf.apply(from + i);
        parts[i] = (byte) JoinSource.partitionOf(keys[i], SPLIT);
        ++ends[parts[i] + 1];
      }
      for (int i = 0; i < PARTS; i++)
        ends[i + 1] += ends[i];
      final int[] next = ends.clone();
      final Object[] sortedKeys = new Object[count];
      final Object[][] sortedRows = new Object[count][];
      for (int i = 0; i < count; i++) {
        final int at = next[parts[i]]++;
        sortedKeys[at] = keys[i];
        sortedRows[at] = rows.get(from + i);
      }
      return new Sorted(sortedKeys, sortedRows, ends);
    }
  }

  /** The rows with this key, {@code null} for none. */
  List<Object[]> get(final Object key) {
    return tableOf(key).get(key);
  }

  boolean isEmpty() {
    return size == 0;
  }

  /** For a test: how many keys the part with the most of them has. */
  int largestPart() {
    return tables.stream().mapToInt(Map::size).max().orElse(0);
  }

  private Map<Object, List<Object[]>> tableOf(final Object key) {
    return tables.size() == 1 ? tables.get(0) : tables.get(JoinSource.partitionOf(key, SPLIT));
  }

  /** The keys, for a look whether one is among them. */
  Set<Object> keys() {
    return new AbstractSet<>() {
      @Override
      public boolean contains(final Object key) {
        return tableOf(key).containsKey(key);
      }

      @Override
      public Iterator<Object> iterator() {
        return tables.stream().flatMap(table -> (Stream<Object>) table.keySet().stream()).iterator();
      }

      @Override
      public int size() {
        return size;
      }
    };
  }
}
