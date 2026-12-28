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

import com.arcadedb.database.Database;
import com.arcadedb.database.Identifiable;
import com.arcadedb.database.RID;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.Numbers;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.JoinKeys;
import com.arcadedb.query.postgresql.plan.RelationSource;
import com.arcadedb.query.postgresql.plan.RowSteps;
import com.arcadedb.query.postgresql.plan.TableSource;
import com.arcadedb.schema.DocumentType;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

/**
 * The rows of a join of two sources: the columns of the left source followed by those of the right one, and for each pair of
 * rows that matches, the left row followed by the right row. {@code INNER} keeps the matching pairs; {@code LEFT} also keeps
 * every left row that has no partner, with {@code NULL} in the right columns; {@code RIGHT} keeps every right row that has no
 * partner, with {@code NULL} in the left columns; {@code FULL} keeps both. A {@code RIGHT} join is the mirror of {@code LEFT}: it
 * builds the left input and probes with the right one, unless the planner chose the other side. A {@code FULL} join, and a {@code LEFT} or {@code RIGHT} one that builds on the
 * side it preserves, marks each row of its build side that a probe row matched, and after the probe side ends it gives the rows that
 * were not marked (a hash join), or does the same over the right rows it holds (a nested loop). Neither is an index nested loop or a walk, which read the right input for each left row.
 *
 * <p>Two rows match when every equality key is equal on both sides and the residual condition is {@code true}. A key that is
 * {@code NULL} on either side matches nothing, not even another {@code NULL} ({@code NULL = NULL} is not true), so such a row
 * has no partner, in a {@code LEFT} join it is padded. The values of a key are compared in the common type of its two sides,
 * the type the {@code =} operator resolves to ({@code int4} against {@code int8} is {@code int8}, {@code int4} against
 * {@code numeric} is {@code numeric}), so {@code 1} and {@code 1.0} are one key.
 *
 * <p>Four strategies, chosen by {@link JoinPlanner}:
 * <ul>
 * <li>{@link Strategy#TRAVERSE}: the right input is an edge table joined through {@code source_id} or {@code target_id} to the
 * {@code id} of a vertex on the left (fork issue #8). For each left row the vertex is read by its record id and its stored
 * edges of that edge type are walked ({@code Vertex.getEdges}, the call that openCypher's {@code ExpandAll} makes), so the
 * work follows the degree of the vertex and not the size of the edge type. Each edge gives the row a scan of the edge table
 * gives, so the rows are those of the equality join, parallel edges included.</li>
 * <li>{@link Strategy#HASH}: one input is read once into a hash table keyed on the join key (the build side), the other is read
 * once and probed (the probe side). The build side counts against the memory cap ({@link BuildMemory}). Over the cap an
 * {@code INNER} join writes that side to temporary files and keeps the other one when it fits (fork issue #758); else both sides are
 * written by the hash of the key, and each pair of files is joined alone (fork issue #699).</li>
 * <li>{@link Strategy#INDEX_NESTED_LOOP}: for each left row the right table is read through its index (or by record id) on the
 * join key, the {@code FETCH FROM INDEX} and {@code READ RECORD BY ID} paths of the single-table plan. Nothing is built.</li>
 * <li>{@link Strategy#NESTED_LOOP}: the right input is read into memory (under the same cap) and every left row is compared with
 * every right row. It is the strategy of a join with no equality between the two sides.</li>
 * </ul>
 * The order of the rows is the order of the probe side (the left input for every strategy but a hash join that builds on the
 * left), as the order of an unsorted result is not defined; a hash join over the cap gives its rows in the order of its parts, or of
 * its build side when it kept the probe side.
 */
public final class JoinSource implements RelationSource {

  public enum Strategy {
    HASH, INDEX_NESTED_LOOP, NESTED_LOOP, TRAVERSE
  }

  /**
   * One equality of the {@code ON} condition: {@code left} is an expression over a row of the left input, {@code right} one
   * over a row of the right input, both already cast to {@code type}, the common type of the comparison.
   *
   * @param leftSlot  the position in a left row when {@code left} is a column whose values {@link #normalize} takes without the cast,
   *                  else {@code -1}
   * @param rightSlot as {@code leftSlot}, for the right input
   */
  record Key(Evaluable left, Evaluable right, PgType type, int leftSlot, int rightSlot) {
    Key(final Evaluable left, final Evaluable right, final PgType type) {
      this(left, right, type, -1, -1);
    }
  }

  /**
   * One merged column of {@code FULL JOIN ... USING}: the value is {@code left} of the left row, or {@code right} of the right
   * row when the left one is {@code NULL}, both in the common type (PostgreSQL's {@code coalesce(a.x, b.x)}).
   */
  record Merge(Evaluable left, Evaluable right) {
  }

  /**
   * How an index nested loop reads the right table for one left row.
   *
   * @param table  the right table, read by a scan until this probe narrows it
   * @param column the column of the right table the lookup uses: a property with an index, or {@code id}
   * @param key    the position in the key list of the equality that supplies the value to look up
   * @param filter a condition on the right rows that was pushed to the right side, {@code null} for none
   * @param recordSlot the position in a left row of the record at the end of a link that a walk kept, for a join on the key that
   *                   end refers to (fork issue #213): the right row is read from that record, and {@code -1} for a lookup by the
   *                   value
   * @param columns the columns of an index that the lookup reads by its first properties (fork issue #682), {@code null} for the one {@code column}
   * @param keys    the positions in the key list of the equalities that supply their values, in the order of {@code columns}; a
   *                   negative one, {@code -1 - i}, is the value {@code i} of {@code fixed}
   * @param fixed   the values that the terms on the right table alone give some of the {@code columns}, {@code null} for none
   * @param row     the right row for a row of the table, or {@code null}, for a derived table over it (fork issue #990), {@code null} for the table
   */
  record IndexProbe(TableSource table, Column column, int key, Evaluable filter, int recordSlot, List<Column> columns, int[] keys,
      Evaluable fixed, UnaryOperator<Object[]> row) {
    IndexProbe(final TableSource table, final Column column, final int key, final Evaluable filter, final int recordSlot) {
      this(table, column, key, filter, recordSlot, null, null, null, null);
    }

    IndexProbe of(final RelationSource.RowsOfTable derived) {
      return new IndexProbe(table, column, key, filter, recordSlot, columns, keys, fixed, derived.row());
    }
  }

  /**
   * How a traversal reads the edges of one left vertex.
   *
   * @param database    the database, to read the vertex by its record id
   * @param edges       the edge table; whatever access path a pushed term gave it, the walk reads the edges of the vertex
   * @param direction   {@code OUT} when the join key is {@code source_id}, {@code IN} when it is {@code target_id}
   * @param key         the position in the key list of the equality that joins the edge endpoint to the id
   * @param filter      a condition on the edge rows that was pushed to the right side, {@code null} for none
   * @param sourceGuard a type the out vertex of every edge has to be an instance of, {@code null} for none: the scan of an edge
   *                    table that can hold lightweight edges walks the declared source table only, so an incoming walk must
   *                    drop an edge from anywhere else to give the rows of the scan
   * @param from        the left vertex table the walk starts at, for the plan line
   * @param startSlot   the position in a left row of the record id of the start vertex, for an end that refers to a key (fork
   *                    issue #213); {@code -1} for an end that holds record ids, where the key value is the record id
   */
  record Traversal(Database database, TableSource edges, Vertex.DIRECTION direction, int key, Evaluable filter,
                   String sourceGuard, TableSource from, int startSlot) {
    String[] edgeTypes() {
      return edges.edgeTypeNames();
    }
  }

  private final Strategy                  strategy;
  private final TableReference.JoinType   type;
  private final RelationSource            left;
  private final RelationSource            right;
  private final List<Key>                 keys;
  private final Evaluable                 residual;
  private final boolean                   buildLeft;
  /** Whether a row of the side that is looked up in the hash table is in the answer without a partner too. */
  private final boolean                   keepsProbed;
  private final IndexProbe                probe;
  private final Traversal                 traversal;
  private final AtomicLong                edgesRead = new AtomicLong();
  /** Counts the pairs of rows that are tried, {@code null} for a statement that does not bound them. */
  private final RowCounter                tried;
  private final long                      capBytes;
  /** Where a hash join over the cap writes, {@code null} for a statement that may not. */
  private final TemporaryFiles            files;
  /** Runs tasks on several threads, {@code null} when the statement has only its own. */
  private final Consumer<List<Runnable>>  workers;
  private final Supplier<String>          header;
  private final Supplier<List<String>>    rightLines;
  private final JoinSupport               support;
  private final String                    warning;
  private final long                      estimatedRows;
  private final List<Field>               columns;
  private final List<Merge>               merges;

  JoinSource(final Strategy strategy, final TableReference.JoinType type, final RelationSource left, final RelationSource right,
      final List<Key> keys, final Evaluable residual, final boolean buildLeft, final IndexProbe probe, final Traversal traversal,
      final long capBytes, final Supplier<String> header, final Supplier<List<String>> rightLines, final JoinSupport support,
      final String warning, final long estimatedRows, final List<Field> hidden, final List<Merge> merges,
      final TemporaryFiles files, final RowCounter tried, final Consumer<List<Runnable>> workers) {
    this.workers = workers;
    this.tried = tried;
    this.strategy = strategy;
    this.type = type;
    this.left = left;
    this.right = right;
    this.keys = List.copyOf(keys);
    this.residual = residual;
    this.buildLeft = buildLeft;
    this.keepsProbed = type == TableReference.JoinType.FULL
        || type == (buildLeft ? TableReference.JoinType.RIGHT : TableReference.JoinType.LEFT);
    this.probe = probe;
    this.traversal = traversal;
    this.capBytes = capBytes;
    this.files = files;
    this.header = header;
    this.rightLines = rightLines;
    this.support = support;
    this.warning = warning;
    this.estimatedRows = estimatedRows;
    final List<Field> all = new ArrayList<>(left.columns());
    all.addAll(right.columns());
    all.addAll(hidden);
    this.columns = List.copyOf(all);
    this.merges = List.copyOf(merges);
  }

  public Strategy strategy() {
    return strategy;
  }

  /** The left input of the join. */
  RelationSource left() {
    return left;
  }

  /** The right input of the join. */
  RelationSource right() {
    return right;
  }

  /**
   * The sentence of the warning for a join that no edge, link or index supports (fork issue #9), {@code null} for a join that
   * something supports. The plan lists it as a {@code WARNING} line and the engine writes it to the log once per statement.
   */
  public String warning() {
    return warning;
  }

  /** How the edges are walked when the strategy is {@link Strategy#TRAVERSE}, {@code null} for any other strategy. */
  Traversal traversal() {
    return traversal;
  }

  /** Whether the right input is read for each left row, by an index or by a walk, and its filter tested row by row. */
  boolean readsRightByRow() {
    return probe != null || traversal != null;
  }

  /**
   * The edge entries a traversal took from the adjacency lists of vertices since this source was built, before any condition
   * dropped one: what a test reads to tell the work of a walk from the size of the edge type. Zero for any other strategy.
   */
  public long edgesRead() {
    return edgesRead.get();
  }

  /** What supports this join: an index, a link, an edge pattern, or nothing (fork issue #9 raises its warning from this). */
  public JoinSupport support() {
    return support;
  }

  long estimatedRows() {
    return estimatedRows;
  }

  @Override
  public List<Field> columns() {
    return columns;
  }

  private List<Output> outputs;
  /** Whether the condition has a side effect, as {@code nextval()} has one: it is evaluated for each pair, whatever is above. */
  private boolean      isVolatile;

  JoinSource withVolatile(final boolean isVolatile) {
    this.isVolatile = isVolatile;
    return this;
  }

  /** The columns an unqualified name reads: the merged columns of a {@code USING} first. */
  JoinSource withOutputs(final List<Output> outputs) {
    this.outputs = outputs;
    return this;
  }

  @Override
  public List<Output> outputs() {
    return outputs;
  }

  @Override
  public String describe() {
    return header.get();
  }

  @Override
  public List<String> describeTree() {
    return planLines().get();
  }

  @Override
  public Supplier<List<String>> planLines() {
    final Supplier<String> first = header;
    final Supplier<List<String>> above = left.planLines();
    final Supplier<List<String>> below = rightLines;
    return () -> {
      final List<String> lines = new ArrayList<>();
      lines.add(first.get());
      for (final String line : above.get())
        lines.add("  " + line);
      for (final String line : below.get())
        lines.add("  " + line);
      return lines;
    };
  }

  @Override
  public Iterator<Object[]> open() {
    return open(List.of());
  }

  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted) {
    return open(wanted, RowSteps.NONE);
  }

  /** A hash join is a step for the rows of the side that is looked up, so the steps of several joins are taken in one read. */
  @Override
  public Iterator<Object[]> open(final List<JoinKeys> wanted, final RowSteps steps) {
    return openRows(wanted, merges.isEmpty() ? steps : new MergedColumns(steps));
  }

  /**
   * What of {@code wanted} a side can test before the join: a side that the join only keeps rows of when the row of the answer has them.
   * Without a row of the other side the join gives {@code NULL} in its place, which is no key.
   */
  private List<JoinKeys> wantedOf(final List<JoinKeys> wanted, final boolean leftSide) {
    if (wanted.isEmpty() || isVolatile || type != TableReference.JoinType.INNER
        && type != (leftSide ? TableReference.JoinType.LEFT : TableReference.JoinType.RIGHT))
      return List.of();
    final int leftWidth = left.columns().size();
    final List<JoinKeys> found = new ArrayList<>();
    for (final JoinKeys keysOfAnother : wanted) {
      final JoinKeys its = leftSide ? keysOfAnother.of(0, leftWidth) : keysOfAnother.of(leftWidth, right.columns().size());
      if (its != null)
        found.add(its);
    }
    return found;
  }

  /** The rows of the side that is looked up in the hash table. One whose key is not in it is of use only when the join preserves it. */
  private Iterator<Object[]> openProbed(final Set<Object> table, final List<JoinKeys> wanted, final RowSteps steps) {
    final boolean leftSide = !buildLeft;
    final List<JoinKeys> all = new ArrayList<>(wantedOf(wanted, leftSide));
    final int[] slots = keys.stream().mapToInt(key -> leftSide ? key.leftSlot() : key.rightSlot()).toArray();
    if (!keepsProbed && IntStream.of(slots).allMatch(slot -> slot >= 0))
      all.add(new JoinKeys(slots, keys.stream().map(Key::type).toArray(PgType[]::new), table, JoinSource::normalize));
    return (leftSide ? left : right).open(all, steps);
  }

  private Iterator<Object[]> openRows(final List<JoinKeys> wanted, final RowSteps steps) {
    if (residual != null && residual.isNeverTrue()) {
      // no pair matches, so the side that the join does not preserve is not read, as in PostgreSQL
      if (type == TableReference.JoinType.INNER)
        return RowSteps.over(Collections.emptyIterator(), steps);
      if (type != TableReference.JoinType.FULL)
        return RowSteps.over(preservedOnly(type == TableReference.JoinType.LEFT, wanted), steps);
    }
    final BuildMemory memory = new BuildMemory(capBytes);
    switch (strategy) {
    case HASH:
      if (type == TableReference.JoinType.FULL)
        return RowSteps.over(fullHashJoin(memory), steps);
      if (type == (buildLeft ? TableReference.JoinType.LEFT : TableReference.JoinType.RIGHT))
        return hashJoinBuildingPreserved(memory, wanted, steps);
      return hashJoin(memory, wanted, steps);
    case INDEX_NESTED_LOOP:
      return RowSteps.over(indexNestedLoop(wanted), steps);
    case TRAVERSE:
      return RowSteps.over(traverse(wanted), steps);
    default:
      return RowSteps.over(nestedLoop(memory, wanted), steps);
    }
  }

  /** Appends the merged columns of {@code FULL ... USING} to a row: {@code coalesce(left, right)} of each pair. */
  private final class MergedColumns extends RowSteps {
    private MergedColumns(final RowSteps next) {
      super(next);
    }

    @Override
    protected void make(final Object[] row, final Consumer<Object[]> out) {
      final int leftWidth = left.columns().size();
      final int rightWidth = right.columns().size();
      final Object[] l = Arrays.copyOfRange(row, 0, leftWidth);
      final Object[] r = Arrays.copyOfRange(row, leftWidth, leftWidth + rightWidth);
      final Object[] merged = Arrays.copyOf(row, leftWidth + rightWidth + merges.size());
      for (int i = 0; i < merges.size(); i++) {
        final Object value = merges.get(i).left().eval(l);
        merged[leftWidth + rightWidth + i] = value != null ? value : merges.get(i).right().eval(r);
      }
      out.accept(merged);
    }

    @Override
    protected RowSize sizeOfMade(final RowSize input) {
      return RowSize.of(types());
    }

    @Override
    public boolean isPure() {
      return next.isPure() && merges.stream().allMatch(merge -> merge.left().isPure() && merge.right().isPure());
    }

    @Override
    public RowSteps again() {
      return new MergedColumns(next.again());
    }
  }

  // ---- the strategies ----

  /** A join that builds a side it does not preserve, and looks up each row of the other one. */
  private Iterator<Object[]> hashJoin(final BuildMemory memory, final List<JoinKeys> wanted, final RowSteps steps) {
    final BuildRows rows = new BuildRows(buildLeft);
    final Iterator<Object[]> input = (buildLeft ? left : right).open(wantedOf(wanted, buildLeft));
    final Object[] over = rows.read(input, memory);
    if (over != null)
      return partitioned(rows.drained(), rows.size(), over, input, memory,
          () -> (buildLeft ? right : left).open(wantedOf(wanted, !buildLeft)), steps);
    final RowsByKey table = rows.byKey();
    return openProbed(table.keys(), wanted, new Probe(table, !buildLeft, steps));
  }

  /** For a test: whether several threads make the hash table of many rows. */
  boolean hasWorkers() {
    return workers != null;
  }

  /** Whether the look-up of a row of one side may run on the workers of a scan. */
  private boolean isPureProbe(final boolean leftSide) {
    return tried == null && (residual == null || residual.isPure()) && keys.stream()
        .allMatch(key -> (leftSide ? key.left() : key.right()).isPureKey());
  }

  /** One row can have very many partners: after so many of them, a power of two less one, the guard of the statement is asked. */
  private static final int CHECKED = 255;

  /** Looks up a row in the hash table of the other side, which nobody changes any more. */
  private final class Probe extends RowSteps {
    private final RowsByKey table;
    private final boolean   probesLeft;
    /** Of the thread of the statement, which makes the step: a worker has none of its own. */
    private final StatementGuard guard = StatementGuard.current();

    /** @param probesLeft whether the rows that are looked up are those of the left side */
    private Probe(final RowsByKey table, final boolean probesLeft, final RowSteps next) {
      super(next);
      this.table = table;
      this.probesLeft = probesLeft;
    }

    @Override
    protected void make(final Object[] row, final Consumer<Object[]> out) {
      boolean matched = false;
      final Object key = keyOf(row, probesLeft);
      final List<Object[]> bucket = key == null ? null : table.get(key);
      if (bucket != null)
        for (int i = 0; i < bucket.size(); i++) {
          if ((i & CHECKED) == CHECKED)
            guard.check();
          final Object[] other = bucket.get(i);
          final Object[] joined = probesLeft ? concat(row, other) : concat(other, row);
          if (accepts(joined)) {
            matched = true;
            out.accept(joined);
          }
        }
      if (!matched && keepsProbed)
        out.accept(probesLeft ? pad(row) : padLeft(row));
    }

    @Override
    protected RowSize sizeOfMade(final RowSize input) {
      return sizeOfPair();
    }

    @Override
    public boolean isPure() {
      return isPureProbe(probesLeft) && next.isPure();
    }

    @Override
    public RowSteps again() {
      return new Probe(table, probesLeft, next.again());
    }
  }

  /** The rows of the preserved side of an outer join that matches nothing, each padded for the other side. */
  private Iterator<Object[]> preservedOnly(final boolean keepsLeft, final List<JoinKeys> wanted) {
    final Iterator<Object[]> input = (keepsLeft ? left : right).open(wantedOf(wanted, keepsLeft));
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return input.hasNext();
      }

      @Override
      public Object[] next() {
        return keepsLeft ? pad(input.next()) : padLeft(input.next());
      }
    };
  }

  private Iterator<Object[]> nestedLoop(final BuildMemory memory, final List<JoinKeys> wanted) {
    final List<Object[]> rows = new ArrayList<>();
    final Iterator<Object[]> input = right.open(wantedOf(wanted, false));
    final RowSize size = sizeOfSide(false);
    while (input.hasNext()) {
      final Object[] row = input.next();
      memory.chargeBytes(size.of(row));
      rows.add(row);
    }
    final Iterator<Object[]> outer = left.open(wantedOf(wanted, true));
    // RIGHT and FULL give the right rows that no left row matched, after the last left row
    final boolean keepsRight = type == TableReference.JoinType.RIGHT || type == TableReference.JoinType.FULL;
    final boolean keepsLeft = type == TableReference.JoinType.LEFT || type == TableReference.JoinType.FULL;
    final boolean[] matchedRight = new boolean[keepsRight ? rows.size() : 0];
    final StatementGuard guard = StatementGuard.current();
    return new Expanding() {
      private boolean flushed;

      @Override
      boolean produce(final ArrayDeque<Object[]> out) {
        if (!outer.hasNext()) {
          if (keepsRight && !flushed) {
            flushed = true;
            for (int i = 0; i < matchedRight.length; i++)
              if (!matchedRight[i])
                out.add(padLeft(rows.get(i)));
            return !out.isEmpty();
          }
          return false;
        }
        final Object[] l = outer.next();
        boolean matched = false;
        for (int i = 0; i < rows.size(); i++) {
          guard.tick();
          final Object[] row = concat(l, rows.get(i));
          if (accepts(row)) {
            out.add(row);
            matched = true;
            if (keepsRight)
              matchedRight[i] = true;
          }
        }
        if (!matched && keepsLeft)
          out.add(pad(l));
        return true;
      }
    };
  }

  /** One row of a build side that the join preserves, and its number, by which a read marks it as matched. */
  private record Tracked(Object[] row, int number) {
  }

  /** The bytes that the matched flag of a build row adds: the object, its reference in the table and in the list of all rows. */
  private static final long TRACKED_BYTES = 24 + 8 + 8;

  /**
   * A {@code FULL} join: one input is kept in a hash table by key (rows with a {@code NULL} key too, as they can never match but
   * have to come out), the other is probed. A probe row without a partner comes out padded; after the probe side ends, every kept
   * row that no probe row matched comes out padded on the other side.
   */
  private Iterator<Object[]> fullHashJoin(final BuildMemory memory) {
    final Map<Object, List<Tracked>> table = new HashMap<>();
    final List<Tracked> all = new ArrayList<>();
    final Iterator<Object[]> input = (buildLeft ? left : right).open();
    final Object[] over = buildTracked(input, memory, table, all);
    final RelationSource probed = buildLeft ? right : left;
    if (over != null) {
      table.clear();
      return partitioned(drained(all), all.size(), over, input, memory, probed::open, RowSteps.NONE);
    }
    return probeTracked(table, all, probed.open());
  }

  /**
   * A {@code LEFT} or {@code RIGHT} join that builds on the side it preserves, as the smaller one, and marks its rows as a {@code FULL}
   * join does. When they are over the cap, the other side is built, as if the planner had chosen it, and the rows that were read are the
   * first ones that probe it. So for that time the join holds at most twice the cap.
   */
  private Iterator<Object[]> hashJoinBuildingPreserved(final BuildMemory memory, final List<JoinKeys> wanted, final RowSteps steps) {
    final Map<Object, List<Tracked>> table = new HashMap<>();
    final List<Tracked> all = new ArrayList<>();
    final Iterator<Object[]> preserved = (buildLeft ? left : right).open(wantedOf(wanted, buildLeft));
    final Object[] over = buildTracked(preserved, memory, table, all);
    if (over == null)
      return openProbed(table.keySet(), wanted, new TrackingProbe(table, all, steps));
    table.clear();
    return RowSteps.over(new JoinSource(strategy, type, left, right, keys, residual, !buildLeft, probe, traversal, capBytes, header, rightLines,
        support, warning, estimatedRows, List.of(), merges, files, tried, workers).probeWith(concatenated(drained(all), over, preserved)), steps);
  }

  /** An outer join that builds the side it does not preserve, for rows of the other side that are read already. */
  private Iterator<Object[]> probeWith(final Iterator<Object[]> preserved) {
    final BuildMemory memory = new BuildMemory(capBytes);
    final BuildRows rows = new BuildRows(buildLeft);
    final Iterator<Object[]> input = (buildLeft ? left : right).open();
    final Object[] over = rows.read(input, memory);
    if (over != null)
      return partitioned(rows.drained(), rows.size(), over, input, memory, () -> preserved, RowSteps.NONE);
    return RowSteps.over(preserved, new Probe(rows.byKey(), !buildLeft, RowSteps.NONE));
  }

  /** Reads a build side that the join preserves; the row that does not fit the cap, or {@code null} when all fit. */
  private Object[] buildTracked(final Iterator<Object[]> input, final BuildMemory memory, final Map<Object, List<Tracked>> table,
      final List<Tracked> all) {
    final RowSize size = sizeOfSide(buildLeft);
    while (input.hasNext()) {
      final Object[] row = input.next();
      if (!memory.tryChargeBytes(size.of(row) + TRACKED_BYTES))
        return row;
      final Tracked tracked = new Tracked(row, all.size());
      all.add(tracked);
      final Object key = keyOf(row, buildLeft);
      if (key != null)
        table.computeIfAbsent(key, k -> new ArrayList<>()).add(tracked);
    }
    return null;
  }

  private Iterator<Object[]> probeTracked(final Map<Object, List<Tracked>> table, final List<Tracked> all,
      final Iterator<Object[]> probing) {
    return RowSteps.over(probing, new TrackingProbe(table, all, RowSteps.NONE));
  }

  /** {@link Probe} in the hash table of a side that the join preserves: the rows that no row matched come at the end. */
  private final class TrackingProbe extends RowSteps {
    private final Map<Object, List<Tracked>> table;
    private final List<Tracked>              all;
    /** By the number of a row of the build side. Threads only ever set a flag, and the one that reads them does it when they are done. */
    private final boolean[]                  matched;
    /** As that of {@link Probe}. */
    private final StatementGuard             guard = StatementGuard.current();

    private TrackingProbe(final Map<Object, List<Tracked>> table, final List<Tracked> all, final RowSteps next) {
      super(next);
      this.table = table;
      this.all = all;
      this.matched = new boolean[all.size()];
    }

    @Override
    protected void make(final Object[] row, final Consumer<Object[]> out) {
      boolean found = false;
      final Object key = keyOf(row, !buildLeft);
      final List<Tracked> bucket = key == null ? null : table.get(key);
      if (bucket != null)
        for (int i = 0; i < bucket.size(); i++) {
          if ((i & CHECKED) == CHECKED)
            guard.check();
          final Tracked other = bucket.get(i);
          final Object[] joined = buildLeft ? concat(other.row, row) : concat(row, other.row);
          if (accepts(joined)) {
            matched[other.number] = true;
            found = true;
            out.accept(joined);
          }
        }
      if (!found && keepsProbed)
        out.accept(buildLeft ? padLeft(row) : pad(row));
    }

    @Override
    protected RowSize sizeOfMade(final RowSize input) {
      return sizeOfPair();
    }

    @Override
    protected Iterator<Object[]> left() {
      return all.stream().filter(tracked -> !matched[tracked.number]).map(tracked -> buildLeft ? pad(tracked.row) : padLeft(tracked.row))
          .iterator();
    }

    @Override
    public boolean isPure() {
      return isPureProbe(!buildLeft) && next.isPure();
    }

    @Override
    public RowSteps again() {
      return new TrackingProbe(table, all, next.again());
    }
  }

  private Iterator<Object[]> indexNestedLoop(final List<JoinKeys> wanted) {
    final Object[] holder = new Object[1];
    final Key lookupKey = keys.get(probe.key());
    final Evaluable value = new Evaluable.Node(lookupKey.type(), row -> holder[0]);
    final int recordSlot = probe.recordSlot();
    final List<Column> prefix = probe.columns();
    final Object[] values = new Object[prefix == null ? 0 : prefix.size()];
    final Evaluable all = new Evaluable.Node(lookupKey.type(), row -> values.clone());
    final TableSource lookup = prefix != null ? probe.table().withIndexPrefixLookup(prefix, all) : recordSlot >= 0 ? probe.table()
        : probe.column().kind() == Column.Kind.IDENTITY ? probe.table().withIdLookup(probe.column(), value)
            : probe.table().withIndexLookup(probe.column(), value);
    final Iterator<Object[]> outer = left.open(wantedOf(wanted, true));
    final RowsRead read = prefix == null && (recordSlot >= 0 || probe.column().kind() == Column.Kind.IDENTITY) ? rowsRead() : null;
    return new Expanding() {
      /** The values of {@link IndexProbe#fixed}, computed for the first left row that looks one up, as a scan would. */
      private Object[] constants;

      @Override
      boolean produce(final ArrayDeque<Object[]> out) {
        if (!outer.hasNext())
          return false;
        final Object[] l = outer.next();
        boolean matched = false;
        final Object key = keyOf(l, true);
        Object lookupValue = key == null ? null : lookupKey.left().eval(l);
        if (lookupValue != null && prefix != null) {
          for (int i = 0; i < values.length && lookupValue != null; i++) {
            final int from = probe.keys()[i];
            if (from >= 0)
              lookupValue = keys.get(from).left().eval(l);
            else {
              if (constants == null)
                constants = (Object[]) probe.fixed().eval(new Object[0]);
              lookupValue = constants[-1 - from];
            }
            values[i] = lookupValue;
          }
        }
        if (lookupValue != null) {
          holder[0] = lookupValue;
          final Object record = read == null ? null : read.keyOf(recordSlot >= 0 ? l[recordSlot] : key, key);
          final Boolean known = read == null ? null : read.join(record, l, out);
          if (known != null)
            matched = known;
          else {
            final Iterator<Object[]> candidates = recordSlot >= 0 ? lookup.openRecord(l[recordSlot]) : lookup.open();
            while (candidates.hasNext()) {
              final Object[] found = candidates.next();
              final Object[] r = probe.row() == null ? found : probe.row().apply(found);
              if (r == null || probe.filter() != null && !Boolean.TRUE.equals(probe.filter().eval(r)))
                continue;
              if (!Objects.equals(key, keyOf(r, false)))
                continue;
              matched |= join(l, r, out);
              if (read != null)
                read.add(r);
            }
            if (read != null)
              read.end(record);
          }
        }
        if (!matched && type == TableReference.JoinType.LEFT)
          out.add(pad(l));
        return true;
      }
    };
  }

  /**
   * For each left row, the edges of the vertex whose id the key holds, in the direction of the endpoint column. A key that is
   * {@code NULL} or not the id of a vertex has no edges; a {@code LEFT} join pads such a row once. Every edge entry is checked
   * against the whole key and the residual, so the rows are those of the equality join: one row per edge, so two parallel edges
   * give two rows.
   */
  private Iterator<Object[]> traverse(final List<JoinKeys> wanted) {
    final Traversal walk = traversal;
    final StatementGuard guard = StatementGuard.current();
    final Key lookupKey = keys.get(walk.key());
    final Iterator<Object[]> outer = left.open(wantedOf(wanted, true));
    final RowsRead read = rowsRead();
    return new Expanding() {
      @Override
      boolean produce(final ArrayDeque<Object[]> out) {
        if (!outer.hasNext())
          return false;
        final Object[] l = outer.next();
        boolean matched = false;
        final Object key = keyOf(l, true);
        // the start vertex is named by the key itself when it is a record id, else by the record id its row keeps
        final Object id = key == null ? null : walk.startSlot() < 0 ? lookupKey.left().eval(l) : l[walk.startSlot()];
        final Object start = read == null || id == null ? null : read.keyOf(id, key);
        final Boolean known = start == null ? null : read.join(start, l, out);
        final Vertex vertex = id == null || known != null ? null : vertexOf(walk, id);
        if (known != null)
          matched = known;
        else if (vertex != null) {
          final Iterator<Edge> edges = vertex.getEdges(walk.direction(), walk.edgeTypes()).iterator();
          while (edges.hasNext()) {
            guard.tick();
            final Edge edge = edges.next();
            edgesRead.incrementAndGet();
            final Object[] r = edgeRow(walk, edge, vertex);
            if (r == null || !Objects.equals(key, keyOf(r, false)))
              continue;
            matched |= join(l, r, out);
            if (read != null)
              read.add(r);
          }
          if (read != null)
            read.end(start);
        }
        if (!matched && type == TableReference.JoinType.LEFT)
          out.add(pad(l));
        return true;
      }
    };
  }

  /** Adds the pair of the two rows when the residual accepts it; gives whether it does. */
  private boolean join(final Object[] l, final Object[] r, final ArrayDeque<Object[]> out) {
    final Object[] row = concat(l, r);
    return accepts(row) && out.add(row);
  }

  /**
   * For a later step of a walk, where many edges can lead to one vertex. {@code null} for the first, whose left rows are the starts, and
   * for a condition with a side effect, which is evaluated each time.
   */
  private RowsRead rowsRead() {
    return left instanceof JoinSource && !isVolatile ? new RowsRead() : null;
  }

  /**
   * The right rows of the vertices that a step of a walk was at (fork issue #878). A vertex with very many edges leads to the same few
   * vertices again and again, and without this each time reads the record, or its edges, once more. It keeps a part of the cap of a join.
   * The rows of a vertex that do not fit are read each time: this saves reads, and the join does not need it.
   */
  private final class RowsRead {
    private final StatementGuard              guard  = StatementGuard.current();
    private final Map<Object, List<Object[]>> rows   = new HashMap<>();
    private final BuildMemory                 memory = new BuildMemory(capBytes / 8);
    private final RowSize                     size   = sizeOfSide(false);
    /** The rows of the vertex that is read now, {@code null} when they do not fit. */
    private List<Object[]>                    reading = new ArrayList<>();
    private long                              usedBefore;

    /** What the rows are kept under: the record they are read from, with the key when that is another value. */
    private Object keyOf(final Object record, final Object key) {
      return record == null || record == key ? key : List.of(record instanceof Identifiable found ? found.getIdentity() : record, key);
    }

    /** Joins the rows of a vertex that was read before; {@code null} when it was not, or its rows are not kept. */
    private Boolean join(final Object key, final Object[] l, final ArrayDeque<Object[]> out) {
      final List<Object[]> found = rows.get(key);
      if (found == null)
        return null;
      boolean matched = false;
      for (final Object[] r : found) {
        guard.tick();
        matched |= JoinSource.this.join(l, r, out);
      }
      return matched;
    }

    private void add(final Object[] row) {
      if (reading != null && memory.tryChargeBytes(size.of(row)))
        reading.add(row);
      else
        reading = null;
    }

    /** The rows since the last call are all of this vertex. */
    private void end(final Object key) {
      if (reading != null && memory.tryChargeBytes(BuildMemory.sizeOf(new Object[] { key })))
        rows.put(key, reading);
      else
        memory.releaseTo(usedBefore);
      reading = new ArrayList<>();
      usedBefore = memory.used();
    }
  }

  /** The vertex a record id names, {@code null} when it is not a record id, not a record, or not a vertex. */
  private static Vertex vertexOf(final Traversal walk, final Object id) {
    if (!(id instanceof String || id instanceof RID))
      return null;
    try {
      final RID rid = id instanceof RID value ? value : new RID((String) id);
      if (!TableSource.isLocal(rid))
        return null;
      final Object found = walk.database().lookupByRID(rid, true);
      return found instanceof Vertex vertex ? vertex : null;
    } catch (final RuntimeException e) {
      // not a record id, or a record that does not exist: no edge starts or ends there
      return null;
    }
  }

  /** The row of the edge table for one edge, {@code null} when the edge is not a row of the table or fails the pushed condition. */
  private static Object[] edgeRow(final Traversal walk, final Edge edge, final Vertex near) {
    try {
      if (!walk.edges().holds(edge))
        return null;
      if (walk.sourceGuard() != null) {
        final RID source = edge.getOut();
        if (!TableSource.isLocal(source))
          return null;
        final DocumentType from = walk.database().getSchema().getTypeByBucketId(source.getBucketId());
        if (from == null || !from.instanceOf(walk.sourceGuard()))
          return null;
      }
      final Object[] row = walk.edges().rowOfWalk(edge, near);
      return walk.filter() == null || Boolean.TRUE.equals(walk.filter().eval(row)) ? row : null;
    } catch (final RecordNotFoundException e) {
      // an entry of an adjacency list whose edge record is gone: a scan of the edge table does not see it either
      return null;
    }
  }

  // ---- helpers ----

  /** The rows of a build side that the join does not preserve. A row with a {@code NULL} key can never match, so it is not kept. */
  private final class BuildRows {
    private final boolean        leftSide;
    /** Where the values of the key are in a row, {@code null} when one of them is computed, or only one thread may look into it. */
    private final int[]          slots;
    private final List<Object[]> rows = new ArrayList<>();
    /** The rows by key when {@link #slots} is {@code null}: computing a key may fail, so that is done as the rows are read. */
    private Map<Object, List<Object[]>> table;

    private BuildRows(final boolean leftSide) {
      this.leftSide = leftSide;
      final int[] positions = keys.stream().mapToInt(key -> leftSide ? key.leftSlot() : key.rightSlot()).toArray();
      this.slots = IntStream.of(positions).allMatch(slot -> slot >= 0)
          && keys.stream().allMatch(key -> (leftSide ? key.left() : key.right()).isPureKey()) ? positions : null;
      this.table = slots == null ? new HashMap<>() : null;
    }

    /** Reads the rows; gives the one that does not fit the cap, or {@code null} when all fit. */
    private Object[] read(final Iterator<Object[]> input, final BuildMemory memory) {
      final RowSize size = sizeOfSide(leftSide);
      while (input.hasNext()) {
        final Object[] row = input.next();
        final Object key = slots == null ? keyOf(row, leftSide) : null;
        if (slots == null ? key == null : hasNull(row))
          continue;
        if (!memory.tryChargeBytes(size.of(row)))
          return row;
        rows.add(row);
        if (slots == null)
          RowsByKey.add(table, key, row);
      }
      return null;
    }

    private boolean hasNull(final Object[] row) {
      for (final int slot : slots)
        if (row[slot] == null)
          return true;
      return false;
    }

    private boolean isEmpty() {
      return rows.isEmpty();
    }

    private int size() {
      return rows.size();
    }

    private RowsByKey byKey() {
      return slots == null ? RowsByKey.of(table) : RowsByKey.of(rows, position -> keyOf(rows.get(position), leftSide), workers);
    }

    /** Whether all rows have the key of this one, also when there is none. */
    private boolean haveKeyOf(final Object[] other) {
      final Object key = keyOf(other, leftSide);
      if (slots == null)
        return table.isEmpty() || table.size() == 1 && table.containsKey(key);
      return rows.stream().allMatch(row -> key.equals(keyOf(row, leftSide)));
    }

    /** The rows, each given up as it is read: what is in a file is not kept in memory too. */
    private Iterator<Object[]> drained() {
      table = null;
      return new Iterator<>() {
        private int next;

        @Override
        public boolean hasNext() {
          return next < rows.size();
        }

        @Override
        public Object[] next() {
          if (!hasNext())
            throw new NoSuchElementException();
          return rows.set(next++, null);
        }
      };
    }
  }

  // ---- the hash join over the cap (fork issue #699) ----

  /** The files one split writes for each input. */
  static final int PARTITIONS = 32;

  /** The most times the rows of one pair of files are split again. */
  static final int MAX_SPLITS = 6;

  /**
   * The rows of the build side and of the probe side whose keys have one hash: {@code null} for a side with no rows.
   *
   * @param splits how often these rows have been split
   */
  private record Pair(RowFile build, RowFile probe, int splits) {
  }

  /**
   * The join whose build side is over the cap: it goes to files by the hash of the key, then the probe side does, and each pair of
   * files is joined alone.
   *
   * <p>The planner picks the build side by the size of the tables, and cannot see how few rows a condition leaves of the other one
   * (fork issue #758). So an {@code INNER} join reads the other side into memory before it writes a row of it, and keeps that one when
   * it fits. The rows of the build side that are in memory stay there until this is known, so for that time the join holds at most twice
   * the cap. While the other side runs joins of its own, that is one cap, as for a build side that fits. The rest of the build side is in files by then: a scan of it that was left in part read would keep its workers from the
   * scan of the other side.
   *
   * @throws PostgreSQLEvaluationException {@code 53200} when the statement may not write
   */
  private Iterator<Object[]> partitioned(final Iterator<Object[]> kept, final int keptCount, final Object[] over, final Iterator<Object[]> rest,
      final BuildMemory memory, final Supplier<Iterator<Object[]>> probed, final RowSteps steps) {
    if (files == null || !files.enabled())
      memory.refuse();
    final Partitioned join = new Partitioned(memory);
    if (type != TableReference.JoinType.INNER) {
      join.split(concatenated(kept, over, rest), probed, 0, memory);
      return RowSteps.over(join, steps);
    }
    final RowFile[] built = new RowFile[PARTITIONS];
    join.writeBuild(built, concatenated(Collections.emptyIterator(), over, rest), 0, memory);
    final BuildRows rows = new BuildRows(!buildLeft);
    final Iterator<Object[]> input = probed.get();
    final Object[] overToo = rows.read(input, new BuildMemory(capBytes));
    if (overToo != null) {
      join.writeBuild(built, kept, 0, memory);
      join.writeProbe(built, () -> concatenated(rows.drained(), overToo, input), 0, memory);
      return RowSteps.over(join, steps);
    }
    for (final RowFile file : built)
      if (file != null)
        if (rows.isEmpty())
          file.close();
        else
          // an error of the last write is raised before the first row of the answer
          file.finish();
    if (rows.isEmpty())
      return RowSteps.over(Collections.emptyIterator(), steps);
    return RowSteps.over(concatenated(kept, null, rowsOf(built)), keptCount, sizeOfSide(buildLeft),
        new Probe(rows.byKey(), buildLeft, steps), workers);
  }

  /** The rows of the files, one file after the other, each closed when it is read. */
  private static Iterator<Object[]> rowsOf(final RowFile[] files) {
    return new Iterator<>() {
      private int                next;
      private Iterator<Object[]> rows = Collections.emptyIterator();

      @Override
      public boolean hasNext() {
        while (!rows.hasNext() && next < files.length) {
          final RowFile file = files[next++];
          if (file != null)
            rows = file.read();
        }
        return rows.hasNext();
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        return rows.next();
      }
    };
  }

  /** The rows of a build side that the join preserves, last one first, each given up as it is read. */
  private static Iterator<Object[]> drained(final List<Tracked> all) {
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return !all.isEmpty();
      }

      @Override
      public Object[] next() {
        return all.removeLast().row;
      }
    };
  }

  private static Iterator<Object[]> concatenated(final Iterator<Object[]> kept, final Object[] over, final Iterator<Object[]> rest) {
    return new Iterator<>() {
      private Object[] middle = over;

      @Override
      public boolean hasNext() {
        return kept.hasNext() || middle != null || rest.hasNext();
      }

      @Override
      public Object[] next() {
        if (kept.hasNext())
          return kept.next();
        if (middle == null)
          return rest.next();
        final Object[] row = middle;
        middle = null;
        return row;
      }
    };
  }

  /** The buffer of each file; all the files of one split together stay within an eighth of the cap. */
  static int bufferSize(final long cap) {
    return (int) Math.max(256, Math.min(8192, cap / (8 * PARTITIONS)));
  }

  /** The file of a key: a mix of its hash that is another one for each split, so that the keys of one file spread out again. */
  static int partitionOf(final Object key, final int splits) {
    int hash = key.hashCode() ^ splits * 0x9E3779B9;
    hash = (hash ^ hash >>> 16) * 0x85EBCA6B;
    hash = (hash ^ hash >>> 13) * 0xC2B2AE35;
    return (hash ^ hash >>> 16) & PARTITIONS - 1;
  }

  private final class Partitioned extends Expanding {
    private final ArrayDeque<Pair> pending = new ArrayDeque<>();
    private final int              bufferSize;
    /** The build rows of a {@code FULL} join with a {@code NULL} key, which match nothing: they come out last, padded. */
    private RowFile                keyless;
    /** The rows of the pair that is being joined. */
    private Iterator<Object[]>     current;

    Partitioned(final BuildMemory memory) {
      bufferSize = bufferSize(memory.cap());
    }

    /** Writes both sides into the files of one split and keeps the pairs that can give a row. */
    void split(final Iterator<Object[]> buildRows, final Supplier<Iterator<Object[]>> probeRows, final int splits,
        final BuildMemory memory) {
      final RowFile[] built = new RowFile[PARTITIONS];
      writeBuild(built, buildRows, splits, memory);
      writeProbe(built, probeRows, splits, memory);
    }

    /** Writes rows of the build side into the files of one split, which are made when they get their first row. */
    void writeBuild(final RowFile[] built, final Iterator<Object[]> buildRows, final int splits, final BuildMemory memory) {
      while (buildRows.hasNext()) {
        final Object[] row = buildRows.next();
        final Object key = keyOf(row, buildLeft);
        if (key == null) {
          // only a FULL join keeps such a row, and only before the first split
          if (type == TableReference.JoinType.FULL) {
            if (keyless == null)
              keyless = new RowFile(files, bufferSize);
            write(keyless, row, memory);
          }
          continue;
        }
        final int number = partitionOf(key, splits);
        if (built[number] == null)
          built[number] = new RowFile(files, bufferSize);
        write(built[number], row, memory);
      }
    }

    /** The build side is written: writes the probe side, and keeps the pairs that can give a row. */
    void writeProbe(final RowFile[] built, final Supplier<Iterator<Object[]>> probeRows, final int splits, final BuildMemory memory) {
      if (keyless != null)
        keyless.finish();
      for (final RowFile file : built)
        if (file != null)
          file.finish();

      final RowFile[] probes = new RowFile[PARTITIONS];
      int unkeyed = 0;
      final Iterator<Object[]> rows = probeRows.get();
      while (rows.hasNext()) {
        final Object[] row = rows.next();
        final Object key = keyOf(row, !buildLeft);
        if (key == null && !keepsProbed)
          continue;
        // a row with a NULL key matches nothing in whatever file it is
        final int number = key == null ? unkeyed++ & PARTITIONS - 1 : partitionOf(key, splits);
        if (built[number] == null && !keepsProbed)
          continue;
        if (probes[number] == null)
          probes[number] = new RowFile(files, bufferSize);
        write(probes[number], row, memory);
      }

      // the new pairs come before the ones of an earlier split, so that only the files of one split of each level are open
      for (int i = PARTITIONS - 1; i >= 0; i--) {
        if (probes[i] != null)
          probes[i].finish();
        if (probes[i] != null || built[i] != null && type == TableReference.JoinType.FULL)
          pending.addFirst(new Pair(built[i], probes[i], splits));
        else if (built[i] != null)
          built[i].close();
      }
    }

    private void write(final RowFile file, final Object[] row, final BuildMemory memory) {
      // a value that the file cannot keep: the join stops as it does when it may not write at all
      if (!file.write(row))
        memory.refuse();
    }

    /** Reads the build rows of a pair and starts to probe them, or splits the pair again when they are over the cap. */
    private void join(final Pair pair) {
      final BuildMemory memory = new BuildMemory(capBytes);
      memory.chargeBytes(bufferSize);
      final Iterator<Object[]> input = pair.build() == null ? Collections.emptyIterator() : pair.build().read();
      final Supplier<Iterator<Object[]>> probing = () -> pair.probe() == null ? Collections.emptyIterator() : pair.probe().read();
      final Object[] over;
      final Iterator<Object[]> kept;
      final boolean oneKey;
      if (type == TableReference.JoinType.FULL) {
        final Map<Object, List<Tracked>> table = new HashMap<>();
        final List<Tracked> all = new ArrayList<>();
        over = buildTracked(input, memory, table, all);
        if (over == null) {
          current = probeTracked(table, all, probing.get());
          return;
        }
        oneKey = isOnlyKey(table, over);
        table.clear();
        kept = drained(all);
      } else {
        final BuildRows rows = new BuildRows(buildLeft);
        over = rows.read(input, memory);
        if (over == null) {
          current = RowSteps.over(probing.get(), 0, sizeOfSide(!buildLeft), new Probe(rows.byKey(), !buildLeft, RowSteps.NONE),
              workers);
          return;
        }
        oneKey = rows.haveKeyOf(over);
        kept = rows.drained();
      }
      // the rows of one key are over the cap, which no split changes
      if (oneKey || pair.splits() == MAX_SPLITS)
        memory.refuse();
      split(concatenated(kept, over, input), probing, pair.splits() + 1, memory);
    }

    /** Whether the kept rows and the row that did not fit all have one key, also when that row alone is over the cap. */
    private boolean isOnlyKey(final Map<Object, List<Tracked>> table, final Object[] over) {
      return table.isEmpty() || table.size() == 1 && table.containsKey(keyOf(over, buildLeft));
    }

    @Override
    boolean produce(final ArrayDeque<Object[]> out) {
      while (current == null || !current.hasNext()) {
        current = null;
        final Pair pair = pending.poll();
        if (pair != null)
          join(pair);
        else if (keyless != null) {
          final Iterator<Object[]> rows = keyless.read();
          keyless = null;
          current = new Iterator<>() {
            @Override
            public boolean hasNext() {
              return rows.hasNext();
            }

            @Override
            public Object[] next() {
              return buildLeft ? pad(rows.next()) : padLeft(rows.next());
            }
          };
        } else
          return false;
      }
      out.add(current.next());
      return true;
    }
  }

  /** How the memory of the rows of one side is counted. */
  private RowSize sizeOfSide(final boolean leftSide) {
    return RowSize.of((leftSide ? left : right).types());
  }

  /** The same for a left row followed by a right row. */
  private RowSize sizeOfPair() {
    return RowSize.of(types().subList(0, left.columns().size() + right.columns().size()));
  }

  /** The join key of a row as one hash key, {@code null} when any part of it is {@code NULL}. */
  private Object keyOf(final Object[] row, final boolean leftSide) {
    if (keys.size() == 1) {
      final Key key = keys.get(0);
      final Object value = (leftSide ? key.left() : key.right()).eval(row);
      return value == null ? null : normalize(value, key.type());
    }
    final List<Object> parts = new ArrayList<>(keys.size());
    for (final Key key : keys) {
      final Object value = (leftSide ? key.left() : key.right()).eval(row);
      if (value == null)
        return null;
      parts.add(normalize(value, key.type()));
    }
    return parts;
  }

  /**
   * A value as the hash key of its common type: integers in the class of the type, {@code numeric} without trailing zeros (so
   * {@code 1.0} and {@code 1.00} are one key), floats as {@code Double} with {@code -0.0} as {@code 0.0}. Other types are
   * already values whose {@code equals} is the equality of the type. A value that has this form already is the key, with no new object
   * (fork issue #880): only one that comes from a row without the cast can be of another class.
   */
  static Object normalize(final Object value, final PgType type) {
    return switch (type) {
      case INT8 -> value instanceof Long ? value : (Object) ((Number) value).longValue();
      case INT4 -> value instanceof Integer ? value : integerKey(((Number) value).longValue(), Integer.MIN_VALUE, Integer.MAX_VALUE, type);
      case INT2 -> value instanceof Short ? value : integerKey(((Number) value).longValue(), Short.MIN_VALUE, Short.MAX_VALUE, type);
      case NUMERIC -> {
        final BigDecimal decimal = Numbers.toBigDecimal(value);
        yield decimal.signum() == 0 ? BigDecimal.ZERO : decimal.stripTrailingZeros();
      }
      case FLOAT4, FLOAT8 -> {
        final double number = ((Number) value).doubleValue();
        yield number == 0.0 ? 0.0 : value instanceof Double ? value : (Object) number;
      }
      case JSONB -> Jsonb.key(value);
      default -> value;
    };
  }

  /** The number in the class of the type, or as a {@code Long}, which equals no value of the type, when it is out of its range. */
  private static Object integerKey(final long number, final long least, final long most, final PgType type) {
    if (number < least || number > most)
      return number;
    return type == PgType.INT4 ? (Object) (int) number : (Object) (short) number;
  }

  private boolean accepts(final Object[] row) {
    return residual == null || Boolean.TRUE.equals(residual.eval(row));
  }

  private Object[] concat(final Object[] l, final Object[] r) {
    // every pair that a join tries, also one that the residual condition drops
    if (tried != null)
      tried.add();
    final Object[] row = Arrays.copyOf(l, l.length + r.length);
    System.arraycopy(r, 0, row, l.length, r.length);
    return row;
  }

  /** A left row with {@code NULL} in every right column. */
  private Object[] pad(final Object[] l) {
    return Arrays.copyOf(l, l.length + right.columns().size());
  }

  /** A right row with {@code NULL} in every left column. */
  private Object[] padLeft(final Object[] r) {
    final int leftWidth = left.columns().size();
    final Object[] row = new Object[leftWidth + r.length];
    System.arraycopy(r, 0, row, leftWidth, r.length);
    return row;
  }

  /** An iterator whose input step may produce no row, one row or several rows. */
  private abstract static class Expanding implements Iterator<Object[]> {
    private final ArrayDeque<Object[]> buffer = new ArrayDeque<>();

    /** Reads the next input and adds the rows it gives; false when there is no more input. */
    abstract boolean produce(ArrayDeque<Object[]> out);

    @Override
    public boolean hasNext() {
      while (buffer.isEmpty())
        if (!produce(buffer))
          return false;
      return true;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      return buffer.poll();
    }
  }
}
