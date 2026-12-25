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

import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.SemiJoin;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.postgresql.plan.join.SplitFiles;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A correlated {@code EXISTS} or {@code NOT EXISTS} with at least one key equality: a row of the query around it passes when a row
 * of the subquery has its keys and passes the other terms (for {@code NOT EXISTS}, when none does). The subquery runs once, when
 * the first row with keys that are not {@code NULL} asks, and its rows are kept by key: without other terms one row for each key,
 * with them each row, equal ones once where that cannot change an answer. A row of either side with a {@code NULL} key matches nothing.
 *
 * <p>When the rows of the query around it that are still to come fit in memory, the step over them first reads them all, and the
 * subquery then reads only their keys (fork issue #768, {@link Narrowing}).
 *
 * <p>Over the memory cap the step over the rows ({@link #filter}) writes the rows of the subquery to files by the hash of the key
 * (fork issue #716), then the rows of the outer query, and tests each pair of files alone; a pair that is still over the cap is split
 * again. A row that is decided without its file (a {@code NULL} key, or a file with no row of the subquery) is not written. The
 * rows then come in another order. The expression form ({@link #eval}) writes nothing and stops with SQLSTATE {@code 53200}.
 */
final class ExistsSemiJoin implements SemiJoin {

  /** Plans the subquery for the keys of some rows of the query around it. */
  interface Narrowing {
    /** The rows of the tables of the subquery: it is not narrowed to the keys of more rows than that. */
    long rows();

    /** The subquery, with the same columns, that leaves out rows whose keys none of these rows has. */
    QueryPlan plan(List<Object[]> rows);
  }

  /** What the two forms of one term, {@code EXISTS} and {@code NOT EXISTS}, share. */
  static final class Subquery {
    private final MaterializedSource.Materialization rows;
    /** The values of the keys of an outer row, and each as the common type of the two sides. */
    private final Evaluable[]                        outerKeys;
    private final List<Function<Object, Object>>     outerToCommon;
    /** As {@code outerToCommon}, for the keys of a row of the subquery, which are its first columns. */
    private final List<Function<Object, Object>>     innerToCommon;
    /** The terms that are not key equalities, over [outer leaves..., subquery leaves...], {@code null} for none. */
    private final Evaluable                          test;
    private final Evaluable[]                        outerLeaves;
    /** The columns of a row of the subquery after its keys, which {@code test} reads. */
    private final int                                leaves;
    /** Whether rows whose columns are equal are tested the same way, so that one of them is enough. */
    private final boolean                            exact;
    /** How the memory of the rows of the subquery is counted. */
    private final RowSize                            size;
    private final long                               capBytes;
    private final TemporaryFiles                     files;
    /** The rows by key, while they fit in memory; {@code null} before the first read and after a reset. */
    private Map<Object, Bucket>                      table;
    /** {@code null} when the subquery is always read as a whole. */
    private Narrowing                                narrowing;
    /** Whether a step read only the keys of its rows since the last reset. The next one reads the whole table, which is then kept. */
    private boolean                                  narrowed;

    /**
     * @param repeatable whether {@code test} gives the same answer for equal values: it calls no volatile function
     * @param files      where the step may write, {@code null} for nowhere
     */
    Subquery(final MaterializedSource.Materialization rows, final Evaluable[] outerKeys,
        final List<Function<Object, Object>> outerToCommon, final List<Function<Object, Object>> innerToCommon, final Evaluable test,
        final Evaluable[] outerLeaves, final List<PgType> leafTypes, final boolean repeatable, final long capBytes,
        final TemporaryFiles files) {
      this.rows = rows;
      this.size = RowSize.of(rows.plan().outputTypes());
      this.outerKeys = outerKeys;
      this.outerToCommon = outerToCommon;
      this.innerToCommon = innerToCommon;
      this.test = test;
      this.outerLeaves = outerLeaves;
      this.leaves = leafTypes.size();
      this.exact = repeatable && leafTypes.stream().allMatch(Subquery::equalsIsExact);
      this.capBytes = capBytes;
      this.files = files;
      rows.onReset(this::forget);
    }

    /**
     * Whether {@code equals} of two values of the type says that no expression tells them apart: not for {@code interval}, where
     * {@code 1 mon} equals {@code 30 days} and a date plus each differs, nor for the types that are or can hold one, nor for those
     * whose values are arrays.
     */
    private static boolean equalsIsExact(final PgType type) {
      return switch (type) {
        case BOOL, INT2, INT4, INT8, NUMERIC, FLOAT4, FLOAT8, TEXT, VARCHAR, UUID, DATE, TIME, TIMESTAMP, TIMESTAMPTZ -> true;
        default -> false;
      };
    }

    private synchronized void forget() {
      table = null;
      narrowed = false;
    }

    void narrowedBy(final Narrowing narrowing) {
      this.narrowing = narrowing;
    }

    /** Whether the step that asks is the one that reads its rows ahead: the first one, while no rows are kept. */
    private synchronized boolean narrows() {
      if (narrowing == null || narrowed || table != null)
        return false;
      narrowed = true;
      return true;
    }

    /** The keys of an outer row, one value or a list, {@code null} when one is {@code NULL}: the ones after it are then not evaluated. */
    private Object outerKey(final Object[] row) {
      if (outerKeys.length == 1) {
        final Object value = outerKeys[0].eval(row);
        return value == null ? null : outerToCommon.get(0).apply(value);
      }
      final List<Object> key = new ArrayList<>(outerKeys.length);
      for (int i = 0; i < outerKeys.length; i++) {
        final Object value = outerKeys[i].eval(row);
        if (value == null)
          return null;
        key.add(outerToCommon.get(i).apply(value));
      }
      return key;
    }

    private Object innerKey(final Object[] row) {
      if (innerToCommon.size() == 1)
        return row[0] == null ? null : innerToCommon.get(0).apply(row[0]);
      final List<Object> key = new ArrayList<>(innerToCommon.size());
      for (int i = 0; i < innerToCommon.size(); i++) {
        if (row[i] == null)
          return null;
        key.add(innerToCommon.get(i).apply(row[i]));
      }
      return key;
    }

    private BuildMemory memory() {
      return new BuildMemory(capBytes, "an EXISTS subquery", "its rows go to temporary files only when the EXISTS or NOT EXISTS is a "
          + "term of WHERE that AND joins to the others, it has an equality between the two queries, the join does not read it row by "
          + "row, no key or term of the outer query calls a volatile function or has a subquery, arcadedb.postgresql."
          + "temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values of the rows, and the rows of one "
          + "key fit; narrow the subquery with a WHERE condition, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY
          + " (MiB)");
    }

    /**
     * Keeps a row of the subquery, unless it says nothing new: without other terms its key is enough, with them a row whose columns
     * were kept under the key already would be tested the same way, when their types are such ({@link #equalsIsExact}).
     * {@code false}, and not kept, when it does not fit.
     */
    private boolean keep(final Map<Object, Bucket> kept, final Object key, final Object[] row, final BuildMemory memory) {
      Bucket bucket = kept.get(key);
      if (bucket != null && (test == null || exact && bucket.holds(row, innerToCommon.size())))
        return true;
      if (!memory.tryChargeBytes(size.of(row)))
        return false;
      if (bucket == null) {
        bucket = new Bucket();
        kept.put(key, bucket);
      }
      bucket.add(row, innerToCommon.size(), exact);
      return true;
    }

    /** Moves the rows that are kept to the files of a split, giving up each as it goes. */
    private void write(final Map<Object, Bucket> kept, final SplitFiles split) {
      for (final Iterator<Map.Entry<Object, Bucket>> entries = kept.entrySet().iterator(); entries.hasNext(); ) {
        final Map.Entry<Object, Bucket> entry = entries.next();
        for (final Object[] row : entry.getValue().rows)
          split.write(entry.getKey(), row);
        entries.remove();
      }
    }

    /**
     * Runs the subquery, unless its rows are in {@link #table} already. {@code null} when they are there after this, else the files
     * that hold them, which belong to the caller.
     *
     * @param mayWrite whether the caller can read files; else rows over the cap stop the statement
     */
    private synchronized SplitFiles load(final boolean mayWrite) {
      if (table != null)
        return null;
      final Map<Object, Bucket> kept = new HashMap<>();
      final SplitFiles split = read(rows.plan(), kept, mayWrite);
      if (split == null)
        table = kept;
      return split;
    }

    /** Runs a plan of the subquery into {@code kept}, or into the files that it returns when the rows do not fit. */
    private SplitFiles read(final QueryPlan plan, final Map<Object, Bucket> kept, final boolean mayWrite) {
      final BuildMemory memory = memory();
      final SplitFiles[] split = new SplitFiles[1];
      final Consumer<Object[]> sink = row -> {
        final Object key = innerKey(row);
        if (key == null)
          return;
        if (split[0] == null) {
          if (keep(kept, key, row, memory))
            return;
          if (!mayWrite || files == null || !files.enabled())
            memory.refuse();
          // kept: the query that gives the rows closes the other files opened while it runs
          split[0] = new SplitFiles(files, memory, 0, true);
          write(kept, split[0]);
        }
        split[0].write(key, row);
      };
      if (plan.streams())
        plan.forEachRow(null, sink);
      else
        plan.rows(memory()).forEach(sink);
      if (split[0] == null)
        return null;
      split[0].finish();
      // from here they go as the files of any step do, also when a LIMIT stops the read early
      split[0].unkeep();
      return split[0];
    }

    /** Whether a row of the subquery under the keys of the outer row passes the other terms. */
    private boolean matches(final Map<Object, Bucket> kept, final Object key, final Object[] row) {
      final Bucket candidates = kept.get(key);
      if (candidates == null)
        return false;
      if (test == null)
        return true;
      final Object[] combined = new Object[outerLeaves.length + leaves];
      for (int i = 0; i < outerLeaves.length; i++)
        combined[i] = outerLeaves[i].eval(row);
      final StatementGuard guard = StatementGuard.current();
      for (final Object[] candidate : candidates.rows) {
        guard.tick();
        System.arraycopy(candidate, innerToCommon.size(), combined, outerLeaves.length, leaves);
        if (Boolean.TRUE.equals(test.eval(combined)))
          return true;
      }
      return false;
    }
  }

  /** The rows of the subquery under one key. */
  private static final class Bucket {
    /** Up to this many rows a new one is compared with each of them; past it they are in a set too. */
    private static final int LINEAR = 8;

    final List<Object[]>      rows = new ArrayList<>(1);
    private Set<List<Object>> seen;

    boolean holds(final Object[] row, final int from) {
      if (seen != null)
        return seen.contains(Arrays.asList(row).subList(from, row.length));
      for (final Object[] held : rows)
        if (Arrays.equals(held, from, held.length, row, from, row.length))
          return true;
      return false;
    }

    /** @param compared whether {@link #holds} is asked about later rows */
    void add(final Object[] row, final int from, final boolean compared) {
      rows.add(row);
      if (seen != null)
        seen.add(Arrays.asList(row).subList(from, row.length));
      else if (compared && rows.size() > LINEAR) {
        seen = new HashSet<>();
        for (final Object[] held : rows)
          seen.add(Arrays.asList(held).subList(from, held.length));
      }
    }
  }

  /** The files of one key hash: of the subquery and of the outer query. */
  private record Pair(SplitFiles inner, SplitFiles outer, int number, int splits) {
  }

  private final Subquery subquery;
  private final boolean  anti;

  ExistsSemiJoin(final Subquery subquery, final boolean anti) {
    this.subquery = subquery;
    this.anti = anti;
  }

  @Override
  public PgType type() {
    return PgType.BOOL;
  }

  @Override
  public SemiJoin negated() {
    return new ExistsSemiJoin(subquery, !anti);
  }

  @Override
  public String planLine() {
    return (anti ? "ANTI JOIN (NOT EXISTS) on " : "SEMI JOIN (EXISTS) on ") + subquery.outerKeys.length + " key(s)"
        + (subquery.test == null ? "" : ", other terms tested on the matches");
  }

  @Override
  public Object eval(final Object[] row) {
    final Object key = subquery.outerKey(row);
    if (key == null)
      return anti;
    subquery.load(false);
    return subquery.matches(subquery.table, key, row) != anti;
  }

  @Override
  public Iterator<Object[]> filter(final Iterator<Object[]> rows, final Supplier<List<PgType>> types) {
    return new Step(rows, types);
  }

  /**
   * The step over the outer rows. It streams them while the rows of the subquery are in memory. When those are in files, it writes
   * the outer rows to files too, and then tests one pair of files after the other.
   */
  private final class Step implements Iterator<Object[]> {
    /** The types of the columns of an outer row. */
    private final Supplier<List<PgType>> types;
    /** The rows that are being tested or written: the outer rows first, then those of a pair that is split again. */
    private Iterator<Object[]> routed;
    /** The files of the subquery and of the rows of {@code routed}, {@code null} while the subquery's rows are in memory. */
    private SplitFiles         inner;
    private SplitFiles         outer;
    private int                splits;
    /** The rows of the subquery with the keys of the outer rows, when only these were read and they are in memory. */
    private Map<Object, Bucket>       asked;
    private final ArrayDeque<Pair> pending = new ArrayDeque<>();
    /** The outer rows of the pair that is being tested, and the rows of the subquery of that pair. */
    private Iterator<Object[]>        probed;
    private Map<Object, Bucket>       matched;
    private Object[]                  next;

    Step(final Iterator<Object[]> rows, final Supplier<List<PgType>> types) {
      this.types = types;
      routed = rows;
    }

    @Override
    public boolean hasNext() {
      if (next == null)
        next = advance();
      return next != null;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      final Object[] result = next;
      next = null;
      return result;
    }

    /** The next row that passes, {@code null} when there is none left. */
    private Object[] advance() {
      while (true) {
        if (routed != null) {
          while (routed.hasNext()) {
            final Object[] row = routed.next();
            if (route(row))
              return row;
          }
          routed = null;
          queue();
        }
        while (probed != null && probed.hasNext()) {
          final Object[] row = probed.next();
          if (subquery.matches(matched, subquery.outerKey(row), row) != anti)
            return row;
        }
        probed = null;
        matched = null;
        final Pair pair = pending.poll();
        if (pair == null)
          return null;
        start(pair);
      }
    }

    /** Whether the row passes now; a row that is not decided yet is written to the file of its key. */
    private boolean route(final Object[] row) {
      final Object key = subquery.outerKey(row);
      if (key == null)
        return anti;
      if (inner == null) {
        if (asked == null && subquery.narrows())
          readAhead(row);
        if (asked == null && inner == null)
          inner = subquery.load(true);
        if (inner == null)
          return subquery.matches(asked != null ? asked : subquery.table, key, row) != anti;
        outer = new SplitFiles(subquery.files, subquery.memory(), 0);
      }
      if (!inner.has(inner.fileOf(key)))
        return anti;
      outer.write(key, row);
      return false;
    }

    /** Reads the rows after this one into memory and, when these are all, the rows of the subquery that have a key of theirs. */
    private void readAhead(final Object[] row) {
      final RowsAhead ahead = RowsAhead.read(row, routed, subquery.narrowing.rows(), subquery.memory(), RowSize.of(types.get()));
      routed = ahead.rest();
      if (ahead.all() == null)
        return;
      final Map<Object, Bucket> kept = new HashMap<>();
      inner = subquery.read(subquery.narrowing.plan(ahead.all()), kept, true);
      if (inner == null)
        asked = kept;
    }

    /** The pairs of the split that was just written come before those of an earlier one, so that few files are open. */
    private void queue() {
      if (inner == null)
        return;
      outer.finish();
      for (int i = SplitFiles.COUNT - 1; i >= 0; i--)
        if (outer.has(i))
          pending.addFirst(new Pair(inner, outer, i, splits));
        else
          inner.discard(i);
      inner = null;
      outer = null;
    }

    /** Reads the rows of the subquery of a pair and starts to test the outer ones, or splits the pair again. */
    private void start(final Pair pair) {
      final BuildMemory memory = subquery.memory();
      memory.chargeBytes(pair.inner().bufferSize());
      final Map<Object, Bucket> kept = new HashMap<>();
      final Iterator<Object[]> input = pair.inner().read(pair.number());
      while (input.hasNext()) {
        final Object[] row = input.next();
        final Object key = subquery.innerKey(row);
        if (subquery.keep(kept, key, row, memory))
          continue;
        // the rows of one key are over the cap, which no split changes
        if (kept.isEmpty() || kept.size() == 1 && kept.containsKey(key) || pair.splits() == SplitFiles.MAX_SPLITS)
          memory.refuse();
        splits = pair.splits() + 1;
        inner = new SplitFiles(subquery.files, memory, splits);
        subquery.write(kept, inner);
        inner.write(key, row);
        while (input.hasNext()) {
          final Object[] rest = input.next();
          inner.write(subquery.innerKey(rest), rest);
        }
        inner.finish();
        outer = new SplitFiles(subquery.files, memory, splits);
        routed = pair.outer().read(pair.number());
        return;
      }
      matched = kept;
      probed = pair.outer().read(pair.number());
    }
  }
}
