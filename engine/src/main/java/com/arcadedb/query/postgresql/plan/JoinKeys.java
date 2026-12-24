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

import com.arcadedb.query.postgresql.eval.PgType;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * The keys of the complete hash table of a join, for the scan of the other side: a row whose key is not among them has no partner, so
 * the scan can drop it (fork issue #773). The join looks up each row that comes anyway, so letting one pass is never wrong.
 *
 * <p>The threads of a parallel scan share it: they only read the keys, which nobody changes any more. When more than three quarters of
 * the first rows pass, it lets all others pass without a look.
 */
public final class JoinKeys {
  /** After this many rows the scan knows whether the keys drop enough. */
  private static final int SAMPLE = 4096;

  private final int[]                               slots;
  private final PgType[]                            types;
  private final Set<Object>                         keys;
  private final BiFunction<Object, PgType, Object>  normalize;
  /** Counted by all threads without a lock: a row that is not counted changes nothing. */
  private int                                       tested;
  private int                                       passed;
  private volatile boolean                          off;

  /**
   * @param slots     the positions in a row of the values of the key
   * @param types     the types in which the join compares them
   * @param keys      the keys: one value, or for several a list
   * @param normalize gives the value of a key part as it is in the set
   */
  public JoinKeys(final int[] slots, final PgType[] types, final Set<Object> keys, final BiFunction<Object, PgType, Object> normalize) {
    this.slots = slots;
    this.types = types;
    this.keys = keys;
    this.normalize = normalize;
  }

  /** The same keys for a side of a join, whose columns are {@code width} columns of the row from {@code first} on; {@code null} when not all are its. */
  public JoinKeys of(final int first, final int width) {
    final int[] moved = new int[slots.length];
    for (int i = 0; i < slots.length; i++) {
      moved[i] = slots[i] - first;
      if (moved[i] < 0 || moved[i] >= width)
        return null;
    }
    return new JoinKeys(moved, types, keys, normalize);
  }

  public int[] slots() {
    return slots;
  }

  public int size() {
    return keys.size();
  }

  /** Whether the keys drop too few rows to be worth a look. */
  public boolean isOff() {
    return off;
  }

  /** How many rows were tested, up to the size of the sample (for the tests). */
  public int tested() {
    return tested;
  }

  /** Whether a row can have a partner. */
  public boolean passes(final Object[] row) {
    if (off)
      return true;
    final boolean found = isAmong(row);
    if (tested < SAMPLE) {
      if (found)
        ++passed;
      if (++tested == SAMPLE && passed > SAMPLE / 4 * 3)
        off = true;
    }
    return found;
  }

  private boolean isAmong(final Object[] row) {
    if (slots.length == 1) {
      final Object value = row[slots[0]];
      return value != null && keys.contains(normalize.apply(value, types[0]));
    }
    final List<Object> key = new ArrayList<>(slots.length);
    for (int i = 0; i < slots.length; i++) {
      final Object value = row[slots[i]];
      if (value == null)
        return false;
      key.add(normalize.apply(value, types[i]));
    }
    return keys.contains(key);
  }
}
