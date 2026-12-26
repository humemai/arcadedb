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

import com.arcadedb.database.Database;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Comparison;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.Numbers;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.SemiJoin;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.eval.Text;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.postgresql.plan.join.SplitFiles;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * A planned {@code SELECT}: a {@link RelationSource}, then the steps PostgreSQL applies to its rows, in the order of its
 * evaluation: the {@code WHERE} filter, grouping and the {@code HAVING} filter, the select list, {@code DISTINCT},
 * {@code ORDER BY}, {@code DISTINCT ON}, {@code OFFSET} and {@code LIMIT}. {@link #execute(Database)} runs it and answers a
 * {@link PostgreSQLResultSet}. Every expression is an {@link Evaluable} that was typed when the plan was built, so a type error
 * is raised before the first row is read.
 *
 * <p>A sort key is read from the output row ({@code ORDER BY 2}, {@code ORDER BY alias}) or computed from the input row and
 * kept behind the output values until the sort is done. Without {@code ORDER BY} and {@code DISTINCT}, and without grouping, the
 * read stops as soon as {@code OFFSET + LIMIT} rows are in.
 */
public final class SelectPlan implements QueryPlan {
  /** More rows than this are sorted, which can write them to files: those of an index are held in memory. */
  private static final int MOST_IN_INDEX_ORDER = 10_000;

  /** One key of the sort: where its value is in the row (output values first, then the extra keys), and its order. */
  record SortKey(int position, Comparator<Object> ordering) {
  }

  /**
   * One aggregate call: of a grouping query, or of a window.
   *
   * @param resultTypeName the name of the result type, which for an array says the element type ({@code _int4})
   * @param delimiter      the second argument of {@code string_agg}, evaluated per row; {@code null} for the aggregates of one
   *                       argument
   * @param filter         the condition of {@code FILTER (WHERE ...)}: a row for which it is not true is not given to the
   *                       aggregate, and its arguments are not evaluated; {@code null} for none
   * @param orderKeys      the keys of the {@code ORDER BY} of the call, evaluated per row, empty for none
   * @param orderings      the order of each key
   */
  record AggregateSpec(String name, PgType argumentType, PgType resultType, String resultTypeName, Evaluable argument,
                       boolean distinct, Evaluable delimiter, Evaluable filter, Evaluable[] orderKeys,
                       List<Comparator<Object>> orderings) {
    AggregateSpec(final String name, final PgType argumentType, final PgType resultType, final Evaluable argument,
        final boolean distinct, final Evaluable delimiter) {
      this(name, argumentType, resultType, resultType.typeName(), argument, distinct, delimiter, null, new Evaluable[0], List.of());
    }

    /** This aggregate with the {@code FILTER} and the {@code ORDER BY} of its call. */
    AggregateSpec with(final Evaluable condition, final Evaluable[] keys, final List<Comparator<Object>> order) {
      return new AggregateSpec(name, argumentType, resultType, resultTypeName, argument, distinct, delimiter, condition, keys, order);
    }

    /** An aggregate whose result grows with its rows. */
    boolean keepsValues() {
      return collects() || "string_agg".equals(name) || "json_object_agg".equals(name) || "jsonb_object_agg".equals(name);
    }

    /** An aggregate whose result depends on the order its rows come in, so that DISTINCT has to give them in PostgreSQL's order. */
    boolean collects() {
      return "array_agg".equals(name) || "jsonb_agg".equals(name) || "json_agg".equals(name);
    }
  }

  private final RelationSource source;
  /** Tested before anything is read, {@code null} for none. */
  private final OneTimeFilter  once;
  private final Evaluable      where;
  private final GroupStage     group;
  private final Evaluable      having;
  private final Evaluable[]    outputs;
  private final Evaluable[]    extras;
  private final List<PostgreSQLResultSet.Column> columns;
  private final boolean        distinct;
  private final List<SortKey>  sortKeys;
  /** Where the values of the keys of {@code DISTINCT ON} are in a row, empty when there is none; the sort starts with them. */
  private final int[]          distinctOn;
  /** The sort keys that are keys of {@code DISTINCT ON}. */
  private final List<SortKey>  distinctOnOrder;
  /** The columns of the sort keys when an index has the rows in their order, {@code null} otherwise. */
  private final TableSource.IndexOrder indexOrder;
  private final Evaluable      limit;
  private final Evaluable      offset;
  /** The {@code LIMIT} as the last run evaluated it, -1 for none. */
  private       long           askedFor = -1;
  private final Supplier<List<String>> steps;
  private final List<String>   warnings;
  private final WindowStage    windows;
  /** The output columns that are columns of record ids. */
  private final BitSet         recordIds;

  /** Where the joins and the grouping of this query write, {@code null} for a plan that is not run. */
  private final TemporaryFiles temporaryFiles;
  private final TableScans     scans;
  /** The memory cap of {@code DISTINCT}, of the sort, and of the windows, when their rows are given one at a time. */
  private final long           capBytes;
  /** {@link #takesConditions}, computed when it is asked for first. */
  private Supplier<List<Expression>> takesConditions;

  SelectPlan(final RelationSource source, final OneTimeFilter once, final Evaluable where, final GroupStage group, final Evaluable having,
      final Evaluable[] outputs, final Evaluable[] extras, final List<PostgreSQLResultSet.Column> columns, final boolean distinct,
      final List<SortKey> sortKeys, final int[] distinctOn, final TableSource.IndexOrder indexOrder, final Evaluable limit, final Evaluable offset,
      final Supplier<List<String>> steps, final List<String> warnings, final WindowStage windows, final BitSet recordIds,
      final TemporaryFiles temporaryFiles, final TableScans scans, final long capBytes, final Supplier<List<Expression>> takesConditions) {
    this.takesConditions = takesConditions;
    this.temporaryFiles = temporaryFiles;
    this.scans = scans;
    this.capBytes = capBytes;
    this.distinctOn = distinctOn;
    this.windows = windows;
    this.recordIds = recordIds;
    this.source = source;
    this.once = once;
    this.where = where;
    this.group = group;
    this.having = having;
    this.outputs = outputs;
    this.extras = extras;
    this.columns = List.copyOf(columns);
    this.distinct = distinct;
    this.sortKeys = List.copyOf(sortKeys);
    this.distinctOnOrder = this.sortKeys.stream()
        .filter(key -> Arrays.stream(distinctOn).anyMatch(position -> position == key.position())).toList();
    this.indexOrder = indexOrder;
    this.limit = limit;
    this.offset = offset;
    this.steps = SemiJoin.withPlanLines(steps, where);
    this.warnings = List.copyOf(warnings);
  }

  /**
   * By output column, the expression that a condition on it can test in the {@code WHERE} of the query with the same answer, {@code null} where
   * there is none ({@link InnerConditions}).
   */
  List<Expression> takesConditions() {
    final List<Expression> taken = takesConditions.get();
    takesConditions = () -> taken;
    return taken;
  }

  /** The lines of the plan, the way the source reads first. */
  @Override
  public List<String> steps() {
    return List.copyOf(steps.get());
  }

  /**
   * The warnings of the plan (fork issue #9): one sentence for each join that no edge, link or index supports. The plan lists
   * each as a {@code WARNING} line at its end; the engine writes them to the log once per statement.
   */
  @Override
  public List<String> warnings() {
    return warnings;
  }

  @Override
  public List<PostgreSQLResultSet.Column> columns() {
    return columns;
  }

  public RelationSource source() {
    return source;
  }

  @Override
  public PostgreSQLResultSet execute(final Database database) {
    return PostgreSQLResultSet.stored(this, database, temporaryFiles, capBytes);
  }

  /**
   * Puts other expressions in the place of the outputs, which are computed from the first to the last for each row. The types stay:
   * {@code MERGE} computes only the outputs of the clause that a row takes.
   */
  void replaceOutputs(final UnaryOperator<Evaluable[]> change) {
    final Evaluable[] changed = change.apply(outputs.clone());
    System.arraycopy(changed, 0, outputs, 0, outputs.length);
  }

  @Override
  public void inferParameter(final int index, final PgType type, final String typeName) {
    if (type == PgType.ARRAY)
      ExpressionCompiler.inferArrayParameter(outputs[index], typeName);
    else
      ExpressionCompiler.inferParameter(outputs[index], type);
  }

  @Override
  public String literal(final int index) {
    return outputs[index] instanceof Evaluable.Constant constant && constant.parameter() == null
        && constant.type() == PgType.UNKNOWN && constant.value() instanceof String text ? text : null;
  }

  @Override
  public void typeLiteral(final int index, final PgType type, final Object value) {
    outputs[index] = new Evaluable.Constant(type, value);
  }

  @Override
  public boolean holdsRecordIds(final int index) {
    return recordIds.get(index);
  }

  @Override
  public List<PgType> outputTypes() {
    final List<PgType> types = new ArrayList<>(outputs.length);
    for (final Evaluable output : outputs)
      types.add(output.type());
    return types;
  }

  /**
   * The rows of the answer, each as wide as the select list. The rows that are kept while the statement runs (before the sort, and
   * the rows of the answer) are charged to the memory: the caller that keeps the answer, a derived table or a set operation, gives
   * its own. A sort with a {@code LIMIT} keeps only the rows that can still be in the answer (fork issue #698).
   */
  @Override
  public List<Object[]> rows(final BuildMemory memory) {
    // the answer is a list: a join or a scan that a LIMIT stopped reading early gives its files and its workers back here
    final long filesMark = temporaryFiles == null ? 0 : temporaryFiles.mark();
    final int scansMark = scans == null ? 0 : scans.mark();
    try {
      return keptRows(memory);
    } finally {
      release(filesMark, scansMark);
    }
  }

  private void release(final long filesMark, final int scansMark) {
    try {
      if (temporaryFiles != null)
        temporaryFiles.releaseSince(filesMark);
    } finally {
      if (scans != null)
        scans.releaseSince(scansMark);
    }
  }

  @Override
  public long statementLimit() {
    return askedFor;
  }

  /** A window that may not write keeps its rows in memory. */
  @Override
  public boolean streams() {
    return windows == null || temporaryFiles != null && temporaryFiles.enabled();
  }

  @Override
  public void forEachRow(final BuildMemory memory, final Consumer<Object[]> sink) {
    if (!streams()) {
      QueryPlan.super.forEachRow(memory, sink);
      return;
    }
    final Long limitValue = limitCount();
    askedFor = limitValue == null ? -1 : limitValue;
    forEachRow(memory, limitValue, offsetCount(), sink);
  }

  @Override
  public long mostRows() {
    if (limit == null || !limit.isConstant())
      return -1;
    try {
      final Long most = limitCount();
      return most == null ? -1 : most;
    } catch (final PostgreSQLEvaluationException e) {
      // LIMIT -1 or 1 / 0: the error is of the run
      return -1;
    }
  }

  /** The {@code LIMIT}, {@code null} for none. */
  Long limitCount() {
    return count(limit, "LIMIT", "2201W");
  }

  /** The {@code OFFSET}, 0 for none. */
  long offsetCount() {
    final Long count = count(offset, "OFFSET", "2201X");
    return count == null ? 0L : count;
  }

  /** The rows of a query that {@link #streams()} with another {@code LIMIT} and {@code OFFSET} than its own. */
  void forEachRow(final BuildMemory memory, final Long limitValue, final long skip, final Consumer<Object[]> sink) {
    final long filesMark = temporaryFiles == null ? 0 : temporaryFiles.mark();
    final int scansMark = scans == null ? 0 : scans.mark();
    try {
      final long wanted = limitValue == null || limitValue > Long.MAX_VALUE - skip ? Long.MAX_VALUE : skip + limitValue;
      // a limit of 0 reads nothing, sorted or not: PostgreSQL never runs what is under it, a one-time filter neither
      if (limitValue != null && limitValue == 0)
        return;
      final boolean goesOn = memory != null && memory.goesOn();
      final Iterator<Object[]> input = inputRows(wanted, true, goesOn);
      if (distinct || !sortKeys.isEmpty()) {
        distinctAndSorted(input, skip, wanted, goesOn, sink);
        return;
      }
      long read = 0;
      while (read < wanted && input.hasNext()) {
        final Object[] row = project(input.next());
        if (++read > skip)
          sink.accept(row);
      }
    } finally {
      release(filesMark, scansMark);
    }
  }

  /**
   * Gives the rows of a query with {@code DISTINCT} or {@code ORDER BY} one at a time: {@code DISTINCT} is a {@code UNION} of
   * one operand, and the sort writes sorted runs, so both can write temporary files (fork issue #699). {@code DISTINCT ON} takes
   * the first of the sorted rows of each key as they come.
   *
   * @param goesOn whether the rows are the answer of the statement, which goes on in memory where it cannot write
   */
  private void distinctAndSorted(final Iterator<Object[]> input, final long skip, final long wanted, final boolean goesOn,
      final Consumer<Object[]> sink) {
    final boolean sorted = !sortKeys.isEmpty();
    final boolean on = distinctOn.length > 0;
    final int width = outputs.length + extras.length;
    final Consumer<Object[]> give = row -> sink.accept(row.length == outputs.length ? row : Arrays.copyOf(row, outputs.length));
    // DISTINCT gives the rows that it wrote to files in another order: their numbers keep tied rows in the order of the input
    final Comparator<Object[]> order = !distinct ? this::compareKeys : (a, b) -> {
      final int result = compareKeys(a, b);
      return result != 0 ? result : Long.compare(a.length > width ? (Long) a[width] : -1L, b.length > width ? (Long) b[width] : -1L);
    };
    try (final ExternalSort sort = !sorted ? null
        : new ExternalSort(temporaryFiles, new BuildMemory(capBytes, on ? "the sort of DISTINCT ON" : "the sort of ORDER BY",
            "a sort writes to temporary files only when arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values "
            + "of its rows, and one row fits; narrow the query with a WHERE condition or a LIMIT, or raise the cap with the JVM "
            + "property " + BuildMemory.CAP_PROPERTY + " (MiB)").goingOn(goesOn), order, on && wanted > 0 ? Long.MAX_VALUE : wanted)) {
      final long[] number = new long[1];
      final Consumer<Object[]> next = sorted ? sort::add : row -> {
        final long read = number[0]++;
        if (read >= skip && read < wanted)
          give.accept(row);
      };
      if (distinct) {
        final SetOperationPlan.Combination different = new SetOperationPlan.Combination(SetOperationStatement.Kind.UNION, false,
            outputs.length, sorted, () -> distinctMemory().goingOn(goesOn), temporaryFiles, capBytes, 0);
        // without a sort the LIMIT can be reached early: the rest is read, for its errors, but not kept
        while (input.hasNext()) {
          final Object[] row = project(input.next());
          if (sorted || number[0] < wanted)
            different.left(row, next);
        }
        if (sorted || number[0] < wanted)
          different.finish(next, () -> !sorted && number[0] >= wanted);
      } else
        while (input.hasNext())
          next.accept(project(input.next()));
      if (on)
        firstOfEach(sort.rows(), skip, wanted, give);
      else if (sorted)
        sort.forEach(skip, give);
    }
  }

  /** Whether each row of the answer comes from one row of the source alone, by expressions that any thread can compute. */
  boolean isProjection() {
    return group == null && having == null && windows == null && !distinct && sortKeys.isEmpty() && limit == null && offset == null
        && extras.length == 0 && (where == null || where.isPure()) && Arrays.stream(outputs).allMatch(Evaluable::isPure);
  }

  /** {@link RelationSource#rowsOfTable} of the answer. */
  RelationSource.RowsOfTable rowsOfTable() {
    if (once != null || !isProjection())
      return null;
    final RelationSource.RowsOfTable inner = source.rowsOfTable();
    if (inner == null)
      return null;
    final int[] columns = Arrays.stream(outputs)
        .mapToInt(output -> output instanceof Evaluable.Slot slot && slot.index() < inner.columns().length ? inner.columns()[slot.index()] : -1).toArray();
    return new RelationSource.RowsOfTable(inner.table(), columns, read -> {
      final Object[] row = inner.row().apply(read);
      return row == null || where != null && !Boolean.TRUE.equals(where.eval(row)) ? null : project(row);
    });
  }

  /** The rows of the answer of a {@link #isProjection projection} as they are read, after {@code steps}. */
  Iterator<Object[]> open(final RowSteps steps) {
    if (readsNothing())
      return RowSteps.leftOf(steps);
    final RowSteps projected = new Projection(steps);
    return source.open(List.of(), where == null ? projected : RowSteps.where(where, projected));
  }

  /** Whether no row of the source can pass, which is known without reading one; asked once for each read of the source. */
  private boolean readsNothing() {
    return where != null && where.isNeverTrue() || once != null && !once.passes();
  }

  /** The select list, as a step of a read. */
  private final class Projection extends RowSteps {
    private Projection(final RowSteps next) {
      super(next);
    }

    @Override
    protected void make(final Object[] row, final Consumer<Object[]> out) {
      out.accept(project(row));
    }

    @Override
    public boolean isPure() {
      return next.isPure();
    }

    @Override
    public RowSteps again() {
      return new Projection(next.again());
    }
  }

  private BuildMemory distinctMemory() {
    return new BuildMemory(capBytes, "SELECT DISTINCT", "DISTINCT writes to temporary files only when "
        + "arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values of its rows, "
        + "and one row fits; narrow the query with a WHERE condition or a LIMIT, or raise the cap with the JVM property "
        + BuildMemory.CAP_PROPERTY + " (MiB)");
  }

  private Object[] project(final Object[] in) {
    final Object[] out = new Object[outputs.length + extras.length];
    for (int i = 0; i < outputs.length; i++)
      out[i] = outputs[i].eval(in);
    for (int j = 0; j < extras.length; j++)
      out[outputs.length + j] = extras[j].eval(in);
    return out;
  }

  /** The memory of an answer over rows that were written to files, {@code null} when none were. */
  private BuildMemory answerOfWrittenRows() {
    final long capBytes = temporaryFiles == null ? 0 : temporaryFiles.capOfWrittenRows();
    return capBytes == 0 ? null : BuildMemory.ofAnswer(capBytes, "the answer of a query over rows in temporary files",
        "the rows of an answer are kept in memory until the last one is ready; return fewer rows with a WHERE condition or with "
            + "ORDER BY and LIMIT, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)");
  }

  private List<Object[]> keptRows(final BuildMemory memory) {
    final Long limitValue = count(limit, "LIMIT", "2201W");
    askedFor = limitValue == null ? -1 : limitValue;
    final Long offsetValue = count(offset, "OFFSET", "2201X");
    final long skip = offsetValue == null ? 0L : offsetValue;
    final boolean sorted = !sortKeys.isEmpty();
    final long wanted = limitValue == null || limitValue > Long.MAX_VALUE - skip ? Long.MAX_VALUE : skip + limitValue;
    // a limit of 0 reads nothing, sorted or not
    if (limitValue != null && limitValue == 0)
      return new ArrayList<>();
    final long cap = !sorted && !distinct ? wanted : Long.MAX_VALUE;
    final Iterator<Object[]> input = inputRows(wanted, false, false);
    final long usedBefore = memory.used();
    // DISTINCT ON takes the first row of each key after the sort, so it needs them all
    final FirstRows first = sorted && distinctOn.length == 0 && wanted <= FirstRows.MOST
        ? new FirstRows((int) wanted, distinct ? null : memory, StatementGuard.over(this::compareKeys)) : null;

    final List<Object[]> rows = first == null ? new ArrayList<>() : first.rows;
    if (cap > 0) {
      final Set<List<Object>> seen = distinct ? new HashSet<>() : null;
      while (input.hasNext()) {
        final Object[] out = project(input.next());
        if (seen != null && !seen.add(distinctKey(out, outputs.length)))
          continue;
        // the values of every different row stay in the set of DISTINCT, so a row that the limit drops stays charged there
        if (first == null || distinct)
          memory.charge(out);
        if (first != null) {
          first.add(out);
          continue;
        }
        rows.add(out);
        if (rows.size() >= cap)
          break;
      }
    }

    if (first != null)
      first.trim();
    else if (sorted)
      rows.sort(StatementGuard.over(this::compareKeys));

    final List<Object[]> kept = distinctOn.length == 0 ? rows : new ArrayList<>();
    if (distinctOn.length > 0)
      firstOfEach(rows.iterator(), 0, Long.MAX_VALUE, kept::add);
    final int from = (int) Math.min(skip, (long) kept.size());
    final int to = limitValue == null || limitValue >= kept.size() - from ? kept.size() : from + (int) (long) limitValue;

    final List<Object[]> answer = new ArrayList<>(Math.max(0, to - from));
    for (int r = from; r < to; r++)
      answer.add(extras.length == 0 ? kept.get(r) : Arrays.copyOf(kept.get(r), outputs.length));
    // a memory of the caller is shared with what runs next, so only the answer stays charged: not the rows that OFFSET skips, those
    // that DISTINCT has seen, or the hidden columns of a sort
    if (distinct || extras.length > 0 || answer.size() < rows.size()) {
      memory.releaseTo(usedBefore);
      answer.forEach(memory::charge);
    }
    return answer;
  }

  private int compareKeys(final Object[] a, final Object[] b) {
    return compareKeys(sortKeys, a, b);
  }

  static int compareKeys(final List<SortKey> sortKeys, final Object[] a, final Object[] b) {
    for (final SortKey key : sortKeys) {
      final int order = key.ordering().compare(a[key.position()], b[key.position()]);
      if (order != 0)
        return order;
    }
    return 0;
  }

  /**
   * The first rows in the order of the sort, without keeping the others: when twice the wanted number are held, or the memory is
   * full, they are sorted and the ones past the wanted number are dropped. When that does not make room, the wanted rows become a
   * heap with the last of them on top, which each later row that is before it replaces. The sort is stable and a later row that ties with the last
   * wanted one is dropped, so tied rows come in the order of the input, as they do when every row is kept and sorted.
   */
  static final class FirstRows {
    /** The largest number of wanted rows for which twice as many are a list. */
    static final int         MOST    = 1 << 29;
    /** Not sorted more often than once in this many rows, however few are wanted. */
    private static final int LEAST   = 64;

    final List<Object[]>         rows = new ArrayList<>();
    private final int            wanted;
    private final int            full;
    private final BuildMemory    memory;
    private final Comparator<Object[]> order;
    /** The last wanted row at the time of the last sort, {@code null} before it: a row that is not before it is not in the answer. */
    private Object[]             last;
    /** Whether the rows are still in the order of the last sort. */
    private boolean              inOrder;
    /**
     * While the rows are a heap, the number of each in the input, which orders the rows that tie; {@code null} while they are a
     * list. The numbers are charged to the memory.
     */
    private long[]               numbers;
    private long                 nextNumber;

    FirstRows(final int wanted, final BuildMemory memory, final Comparator<Object[]> order) {
      this.order = order;
      this.wanted = wanted;
      this.full = Math.max(LEAST, 2 * wanted);
      this.memory = memory;
    }

    void add(final Object[] row) {
      // the wanted rows with this one are over the cap
      if (!addOrReplace(row)) {
        memory.refuse();
        addOrReplace(row);
      }
    }

    /**
     * As {@link #addIfFits}, but all that is past the wanted number is dropped first, however little it is; {@code false}, and the
     * row not kept, only when the wanted rows with this one do not fit the memory.
     */
    boolean addOrReplace(final Object[] row) {
      if (addIfFits(row))
        return true;
      trim();
      if (drops(row))
        return true;
      if (rows.size() < wanted)
        return addIfFits(row);
      final Object[] dropped = rows.get(wanted - 1);
      if (order.compare(row, dropped) >= 0) {
        last = dropped;
        return true;
      }
      memory.release(dropped);
      if (!memory.tryCharge(row, (long) Long.BYTES * wanted)) {
        memory.charge(dropped);
        return false;
      }
      // the sorted rows from the last to the first are a heap
      Collections.reverse(rows);
      numbers = new long[wanted];
      for (int i = 0; i < wanted; i++)
        numbers[i] = wanted - 1 - i;
      nextNumber = wanted;
      replaceTop(row);
      return true;
    }

    /** Puts a row, which is before the last wanted one, in the place of that one, on top of the heap. */
    private void replaceTop(final Object[] row) {
      rows.set(0, row);
      numbers[0] = nextNumber++;
      siftDown(rows.size());
      last = rows.get(0);
    }

    /** Moves the top of the heap of the first {@code size} rows down to its place. */
    private void siftDown(final int size) {
      int at = 0;
      for (int child = 1; child < size; child = 2 * at + 1) {
        if (child + 1 < size && isAfter(child + 1, child))
          child++;
        if (!isAfter(child, at))
          return;
        swap(at, child);
        at = child;
      }
    }

    private boolean isAfter(final int a, final int b) {
      final int result = order.compare(rows.get(a), rows.get(b));
      return result != 0 ? result > 0 : numbers[a] > numbers[b];
    }

    private void swap(final int a, final int b) {
      Collections.swap(rows, a, b);
      final long number = numbers[a];
      numbers[a] = numbers[b];
      numbers[b] = number;
    }

    /** Keeps the row, or drops it when it is not wanted; {@code false}, and not kept, when it does not fit the memory. */
    boolean addIfFits(final Object[] row) {
      if (wanted == 0 || drops(row))
        return true;
      if (numbers != null) {
        final Object[] dropped = rows.get(0);
        memory.release(dropped);
        if (!memory.tryCharge(row, 0)) {
          memory.charge(dropped);
          return false;
        }
        replaceTop(row);
        return true;
      }
      if (rows.size() >= full) {
        trim();
        if (drops(row))
          return true;
      }
      if (memory != null && !memory.tryCharge(row, 0)) {
        // with little memory a sort drops at least a fifth of the rows, so that it is not repeated for every row
        if (rows.size() <= wanted + wanted / 4)
          return false;
        trim();
        if (drops(row))
          return true;
        if (!memory.tryCharge(row, 0))
          return false;
      }
      rows.add(row);
      inOrder = false;
      return true;
    }

    /** Whether the row is certainly not among the wanted ones. */
    boolean drops(final Object[] row) {
      return last != null && order.compare(row, last) >= 0;
    }

    /** The wanted rows, sorted. */
    List<Object[]> sorted() {
      trim();
      return rows;
    }

    /** Sorts the rows that are held and drops the ones past the wanted number. */
    void trim() {
      if (numbers != null) {
        // the top of the heap goes behind the rest of it, until the rows are sorted
        for (int end = rows.size() - 1; end > 0; end--) {
          swap(0, end);
          siftDown(end);
        }
        memory.chargeBytes(-(long) Long.BYTES * numbers.length);
        numbers = null;
        inOrder = true;
      }
      if (!inOrder) {
        rows.sort(order);
        inOrder = true;
      }
      if (rows.size() <= wanted)
        return;
      final List<Object[]> dropped = rows.subList(wanted, rows.size());
      if (memory != null)
        dropped.forEach(memory::release);
      dropped.clear();
      last = rows.get(wanted - 1);
    }
  }

  /**
   * Gives the first row of each different value of the keys of {@code DISTINCT ON}, from number {@code skip} to number
   * {@code wanted}. The sort starts with these keys, so the rows of one value come one after the other.
   */
  private void firstOfEach(final Iterator<Object[]> sorted, final long skip, final long wanted, final Consumer<Object[]> sink) {
    Object[] first = null;
    for (long number = 0; number < wanted && sorted.hasNext(); ) {
      final Object[] row = sorted.next();
      if (first != null && compareKeys(distinctOnOrder, first, row) == 0)
        continue;
      // a copy: what takes the row may convert its values in place
      first = row.clone();
      if (number++ >= skip)
        sink.accept(row);
    }
  }

  /**
   * The rows the select list reads: the filtered rows of the source, or the rows of the groups that pass {@code HAVING}.
   *
   * @param mayWrite whether the windows have a memory cap and write temporary files over it
   * @param goesOn   with {@code mayWrite}, whether they go on in memory where they cannot write
   */
  private Iterator<Object[]> inputRows(final boolean mayWrite, final boolean goesOn) {
    // PostgreSQL reads the frame offsets of the windows before it reads any input
    final WindowStage.Offsets[] offsets = windows == null ? null : windows.readOffsets();
    // PostgreSQL folds a HAVING that is constantly false into WHERE, so then nothing else is tested
    final boolean closed = having != null && having.isNeverTrue() || readsNothing();
    final long counted = !closed && group != null && where == null && group.countsRowsOnly() && source instanceof TableSource table
        ? table.countWithoutReading() : -1;
    Iterator<Object[]> rows;
    if (having != null && having.isNeverTrue())
      rows = Collections.emptyIterator();
    else if (counted >= 0)
      rows = group.ofRowCount(counted, having);
    else {
      final PartialGroups parts = group != null && group.mayGroupInParts() ? group.inParts(temporaryFiles) : null;
      final RowSteps grouped = parts == null ? RowSteps.NONE : RowSteps.groupedInto(parts);
      if (closed)
        rows = Collections.emptyIterator();
      else if (where == null)
        rows = source.open(List.of(), grouped);
      else if (where.isPure())
        rows = source.open(List.of(), RowSteps.where(where, grouped));
      else
        rows = SemiJoin.filtered(source.open(), where, source::types);
      if (rows == null)
        rows = group.ofParts(parts, having);
      else if (group != null)
        rows = group.groups(rows, having, temporaryFiles);
    }
    if (windows == null)
      return rows;
    if (mayWrite)
      return windows.apply(rows, offsets, temporaryFiles, capBytes, goesOn);
    // the windows keep every row they are given
    return windows.apply(charged(rows, rows instanceof GroupsOfFiles ? group.answerMemory() : null), offsets).iterator();
  }

  /** {@link #inputRows(boolean, boolean)}, or of rows that an index has in the order of the sort only the first ones that are wanted. */
  private Iterator<Object[]> inputRows(final long wanted, final boolean mayWrite, final boolean goesOn) {
    final List<Object[]> first = indexOrder == null || wanted > MOST_IN_INDEX_ORDER || readsNothing() ? null
        : ((TableSource) source).firstInOrder(indexOrder, where, wanted, new BuildMemory(capBytes, "the first rows of an index", ""));
    return first == null ? inputRows(mayWrite, goesOn) : first.iterator();
  }

  /** @param given what the rows are charged to, {@code null} for the memory of an answer once rows were written to files */
  private Iterator<Object[]> charged(final Iterator<Object[]> rows, final BuildMemory given) {
    return new Iterator<>() {
      private BuildMemory memory = given;

      @Override
      public boolean hasNext() {
        return rows.hasNext();
      }

      @Override
      public Object[] next() {
        final Object[] row = rows.next();
        if (memory == null)
          memory = answerOfWrittenRows();
        if (memory != null)
          memory.charge(row);
        return row;
      }
    };
  }

  /** The value of a {@code LIMIT} or {@code OFFSET}: {@code null} for none or for {@code NULL}, an error when negative. */
  private static Long count(final Evaluable expression, final String clause, final String negativeSqlState) {
    if (expression == null)
      return null;
    final Object value = expression.eval(new Object[0]);
    if (value == null)
      return null;
    final long number = ((Number) value).longValue();
    if (number < 0)
      throw new PostgreSQLEvaluationException(negativeSqlState, clause + " must not be negative");
    return number;
  }

  /**
   * What makes two rows the same for {@code DISTINCT} and {@code GROUP BY}: numbers by value, also those inside a {@code jsonb}
   * value or an array ({@link Jsonb#key}), {@code NULL} equal to itself.
   */
  static List<Object> distinctKey(final Object[] row, final int count) {
    final List<Object> key = new ArrayList<>(count);
    for (int i = 0; i < count; i++)
      key.add(normalize(row[i]));
    return key;
  }

  static Object normalize(final Object value) {
    if (value instanceof BigDecimal decimal)
      return decimal.signum() == 0 ? BigDecimal.ZERO : decimal.stripTrailingZeros();
    if (value instanceof Float || value instanceof Double)
      return ((Number) value).doubleValue() == 0.0 ? (Object) 0.0 : value;
    if (value instanceof Map<?, ?> || value instanceof List<?> || value instanceof Jsonb.Scalar)
      return Jsonb.key(value);
    // two equal bytea values are two arrays: the key compares the bytes, not the array references (fork issue #647)
    if (value instanceof byte[] bytes)
      return ByteBuffer.wrap(bytes);
    // the same for a vector, where 0 and -0 are equal, and for the arrays of numbers that are read as jsonb (fork issue #709)
    if (value instanceof float[] vector)
      return VectorKey.of(vector);
    if (value != null && value.getClass().isArray())
      return Jsonb.key(value);
    return value;
  }

  /** The numbers of a vector as a key. Not a {@code FloatBuffer}: its hash drops the fractions, so all embeddings would share one. */
  private record VectorKey(float[] numbers) {
    static VectorKey of(final float[] vector) {
      final float[] numbers = new float[vector.length];
      // -0 + 0 is 0
      for (int i = 0; i < numbers.length; i++)
        numbers[i] = vector[i] + 0.0f;
      return new VectorKey(numbers);
    }

    @Override
    public boolean equals(final Object other) {
      return other instanceof VectorKey key && Arrays.equals(numbers, key.numbers);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(numbers);
    }
  }

  // ---- grouping ----

  /**
   * Groups the rows by the key expressions and computes the aggregates: a group row is the keys, then the aggregates. A group is
   * kept in memory until the input ends, so each new group of a {@code GROUP BY} is charged to a {@link BuildMemory} under the
   * same cap as a join. What the groups collect as they grow (the values of a {@code DISTINCT} aggregate, the text of
   * {@code string_agg}) does not go to files: once the statement has written files, it has the limit of an answer,
   * {@link BuildMemory#ofAnswer}, and before that none.
   *
   * <p>Over the cap (fork issue #699) no new group is kept: the input rows of the other groups go to files by the hash of the
   * key, and each file is then grouped alone, and split again when it is still too large. A group is therefore either kept or in
   * one file, with its rows in the order of the input. The rows that an ordered aggregate keeps for the kept groups go to files
   * too, by group, when they are over the cap. The statement stops with SQLSTATE {@code 53200} when it may not write, when a
   * file cannot keep a value, when a key or an aggregate call may give another value later in the statement, or when one group
   * alone is over the cap.
   */
  static final class GroupStage {
    /** The estimated bytes of one group besides its key values: the key list and the two hash table entries. */
    private static final long GROUP_BYTES       = 128;
    /** The estimated bytes of the state of one aggregate in one group. */
    private static final long ACCUMULATOR_BYTES = 64;

    private final Evaluable[]          keys;
    private final GroupKeys            groupKeys;
    private final RowSize              keySize;
    private final List<AggregateSpec>  specs;
    /** The columns that the keys determine through a primary key: a group row holds them after the aggregates. */
    private final Evaluable[]          determined;
    private final long                 capBytes;
    /**
     * The grouping sets of {@code ROLLUP}, {@code CUBE} and {@code GROUPING SETS}, as the indexes of the keys each one groups by, or
     * {@code null} for a plain {@code GROUP BY}. The group row then ends with the ordinal of its set (read by {@code GROUPING}).
     */
    private final int[][]                sets;
    /** Whether a row can be read back from a file and give the keys and the arguments that it gives now. */
    private final boolean                mayWrite;

    GroupStage(final Evaluable[] keys, final List<AggregateSpec> specs, final Evaluable[] determined, final long capBytes,
        final int[][] sets, final boolean mayWrite) {
      this.sets = sets;
      this.keys = keys;
      this.groupKeys = new GroupKeys(keys);
      this.keySize = RowSize.ofValues(keys);
      this.specs = List.copyOf(specs);
      this.determined = determined;
      this.capBytes = capBytes;
      this.mayWrite = mayWrite;
    }

    int keyCount() {
      return keys.length;
    }

    /** The values in a group row: the keys, the aggregates, the columns that the keys determine, and the ordinal of the set. */
    int rowWidth() {
      return keys.length + specs.size() + determined.length + (sets == null ? 0 : 1);
    }

    int aggregateCount() {
      return specs.size();
    }

    /**
     * Whether the one group row depends on nothing but the number of the input rows: every aggregate is {@code count(*)}, or
     * {@code count} of a constant that is not {@code NULL}, such as {@code count(1)}.
     */
    boolean countsRowsOnly() {
      return keys.length == 0 && sets == null && determined.length == 0 && !specs.isEmpty() && specs.stream().allMatch(
          spec -> spec.name().equals("count") && spec.filter() == null && !spec.distinct() && spec.orderKeys().length == 0
              && (spec.argument() == null || spec.argument() instanceof Evaluable.Constant constant && constant.value() != null));
    }

    /**
     * Whether the workers of a parallel scan can group parts of the input, for {@link PartialGroups} to put together: every key and
     * every argument gives the same value on every thread, and every aggregate keeps a state that two parts of a group can be made
     * one of.
     */
    boolean mayGroupInParts() {
      return sets == null && determined.length == 0 && Arrays.stream(keys).allMatch(Evaluable::isPureKey) && specs.stream().allMatch(
          spec -> Accumulator.MERGED.contains(spec.name()) && !spec.distinct() && spec.orderKeys().length == 0 && spec.delimiter() == null
              && spec.resultType() != PgType.VECTOR && (spec.argument() == null || spec.argument().isPure()) && (spec.filter() == null || spec.filter().isPure()));
    }

    /** @param files where groups over the cap may be written, {@code null} for nowhere */
    PartialGroups inParts(final TemporaryFiles files) {
      return new PartialGroups(keys, specs, capBytes, mayWrite && files != null && files.enabled() ? files : null);
    }

    /** {@link #groups} of an input that the workers grouped. */
    Iterator<Object[]> ofParts(final PartialGroups parts, final Evaluable having) {
      return parts.rows(having);
    }

    /** {@link #groups} of an input of {@code count} rows, when {@link #countsRowsOnly()}. */
    Iterator<Object[]> ofRowCount(final long count, final Evaluable having) {
      final Object[] row = new Object[specs.size()];
      Arrays.fill(row, count);
      return having == null || Boolean.TRUE.equals(having.eval(row)) ? Collections.singletonList(row).iterator()
          : Collections.emptyIterator();
    }

    /**
     * The group rows that pass {@code HAVING}. Without a {@code GROUP BY} the whole input is one group, even when it is empty;
     * with one, an empty input has no group. The groups of {@code GROUPING SETS} come set by set, unless files were written.
     *
     * @param files where to write, {@code null} for nowhere
     * @throws PostgreSQLEvaluationException with SQLSTATE {@code 53200} when the groups are over the cap and cannot be written
     */
    Iterator<Object[]> groups(final Iterator<Object[]> rows, final Evaluable having, final TemporaryFiles files) {
      final Grouping grouping = new Grouping(mayWrite ? files : null);
      final List<Object[]> first = grouping.aggregate(rows, 0);
      if (!grouping.pending.isEmpty()) {
        grouping.having = having;
        grouping.current = first.iterator();
        return grouping;
      }
      if (having != null)
        first.removeIf(row -> !Boolean.TRUE.equals(having.eval(row)));
      return first.iterator();
    }

    /** One group: its number in the order the groups were made, its grouping set, the values of its first row, and its state. */
    private record Group(int number, int set, Object[] values, Object[] determinedValues, Accumulator[] states) {
    }

    /** What the rows of an answer are charged to when the groups were written to files: up to a quarter of the heap. */
    BuildMemory answerMemory() {
      return BuildMemory.ofAnswer(capBytes, "the answer of a GROUP BY that wrote temporary files",
          "the rows of an answer are kept in memory until the last one is ready; return fewer groups with HAVING or with ORDER BY "
              + "and LIMIT, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)");
    }

    /** What the groups of a {@code GROUP BY} are charged to. */
    static BuildMemory newMemory(final long capBytes) {
      return new BuildMemory(capBytes, "a GROUP BY",
          "a GROUP BY writes to temporary files only when arcadedb.postgresql.temporaryFileLimit is not 0, the data is not "
              + "encrypted, the file can keep the values of its rows, no key calls a volatile function, no key or aggregate has a "
              + "subquery or calls currval, lastval, or current_setting, and one group fits; group by fewer or shorter columns, "
              + "narrow the input with a WHERE condition, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY
              + " (MiB)");
    }

    /** The groups of one input, and of the files it was split into; as an iterator the group rows that pass {@code HAVING}. */
    private final class Grouping implements GroupsOfFiles {
      private final TemporaryFiles                       files;
      /** What is left to do with files, each answering the group rows that it completes: the next one first. */
      private final ArrayDeque<Supplier<List<Object[]>>> pending = new ArrayDeque<>();
      private Iterator<Object[]>                         current;
      private Evaluable                                  having;
      private Object[]                                   ready;

      Grouping(final TemporaryFiles files) {
        this.files = files;
      }

      @Override
      public boolean hasNext() {
        while (ready == null) {
          if (current.hasNext()) {
            final Object[] row = current.next();
            if (having == null || Boolean.TRUE.equals(having.eval(row)))
              ready = row;
            continue;
          }
          final Supplier<List<Object[]>> next = pending.poll();
          if (next == null)
            return false;
          // the rows that are read out are not held while the next file is grouped
          current = Collections.emptyIterator();
          current = next.get().iterator();
        }
        return true;
      }

      @Override
      public Object[] next() {
        if (!hasNext())
          throw new NoSuchElementException();
        final Object[] row = ready;
        ready = null;
        return row;
      }

      private void requireFiles(final BuildMemory memory) {
        if (files == null || !files.enabled())
          memory.refuse();
      }

      /**
       * Groups the rows of the input, or of one file of rows that did not fit. A row of a file of grouping sets ends with the
       * ordinal of the set it is for.
       *
       * @param splits how often the rows have been split into files, 0 for the input
       * @return the rows of the groups that are complete; the others are left in {@link #pending}
       */
      List<Object[]> aggregate(final Iterator<Object[]> rows, final int splits) {
        final int setCount = sets == null ? 1 : sets.length;
        final List<Map<Object, Group>> groups = new ArrayList<>(setCount);
        for (int s = 0; s < setCount; s++)
          groups.add(new LinkedHashMap<>());
        final BuildMemory memory = newMemory(capBytes);
        final BuildMemory collected = BuildMemory.ofAnswer(capBytes, "an aggregate that collects values, such as array_agg, string_agg, "
            + "or one with DISTINCT,", "the values are kept in memory; narrow the input with a WHERE condition, or raise the cap with the "
            + "JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)");
        collected.whenFull(() -> {
          if (files != null && files.wroteWhatItNeeds())
            collected.refuse();
        });
        final List<Group> made = new ArrayList<>();
        final OrderedRows ordered = new OrderedRows(made, 0, memory);
        if (files != null) {
          memory.whenFull(ordered::write);
          // the buffer of the file that is read
          if (splits > 0)
            memory.chargeBytes(new SplitFiles(files, memory, splits).bufferSize());
        }
        SplitFiles over = null;
        // whether a group that is charged to the memory is kept: without one, a split would not make the rest smaller
        boolean charged = false;

        while (rows.hasNext()) {
          Object[] row = rows.next();
          int first = 0;
          int end = setCount;
          if (splits > 0 && sets != null) {
            first = (Integer) row[row.length - 1];
            end = first + 1;
            row = Arrays.copyOf(row, row.length - 1);
          }
          final Object[] all = new Object[keys.length];
          for (int i = 0; i < keys.length; i++)
            all[i] = keys[i].eval(row);
          for (int s = first; s < end; s++) {
            Object[] values = all;
            if (sets != null) {
              values = new Object[keys.length];
              for (final int index : sets[s])
                values[index] = all[index];
            }
            final Object key = groupKeys.of(values);
            Group group = groups.get(s).get(key);
            if (group == null) {
              final Object[] dependent = determined.length > 0 ? determinedOf(row) : null;
              // without a GROUP BY, or in an empty grouping set, there is one group whatever the input: nothing grows with it
              if ((sets == null ? keys.length : sets[s].length) > 0) {
                // once a row is in a file, or rows of kept groups are, no group is added: a group is in one place
                if (over != null || ordered.written != null || !memory.tryChargeBytes(keySize.of(values)
                    + GROUP_BYTES + ACCUMULATOR_BYTES * specs.size() + vectorBytes(row) + (dependent == null ? 0 : BuildMemory.sizeOf(dependent)))) {
                  if (over == null) {
                    requireFiles(memory);
                    if (!charged && ordered.written == null || splits == SplitFiles.MAX_SPLITS)
                      memory.refuse();
                    over = new SplitFiles(files, memory, splits);
                  }
                  Object[] spilled = row;
                  if (sets != null) {
                    spilled = Arrays.copyOf(row, row.length + 1);
                    spilled[row.length] = s;
                  }
                  over.write(sets == null ? key : 31 * key.hashCode() + s, spilled);
                  continue;
                }
                charged = true;
              }
              group = new Group(made.size(), s, values, dependent, newAccumulators(collected));
              groups.get(s).put(key, group);
              made.add(group);
            } else if (determined.length > 0)
              requireSame(group.determinedValues(), determinedOf(row));
            for (int a = 0; a < specs.size(); a++)
              group.states()[a].addRow(specs.get(a), row, ordered.memory);
          }
        }

        if (splits == 0)
          for (int s = 0; s < setCount; s++)
            if ((sets == null ? keys.length : sets[s].length) == 0 && groups.get(s).isEmpty()) {
              final Group group = new Group(made.size(), s, new Object[keys.length], null, newAccumulators(collected));
              groups.get(s).put(List.of(), group);
              made.add(group);
            }
        // the steps below hold the memory: it must not hold the groups that are answered by then
        memory.whenFull(null);
        // the steps go to the front: the files of the kept groups come before those of the other rows, and free their memory
        if (over != null) {
          over.finish();
          final SplitFiles written = over;
          for (int i = SplitFiles.COUNT - 1; i >= 0; i--)
            if (written.has(i)) {
              final int number = i;
              pending.addFirst(() -> aggregate(written.read(number), splits + 1));
            }
        }
        if (ordered.written != null) {
          ordered.finish();
          return List.of();
        }
        final List<Object[]> out = new ArrayList<>(made.size());
        for (final Map<Object, Group> set : groups)
          for (final Group group : set.values())
            out.add(rowOf(group));
        return out;
      }

      private Object[] rowOf(final Group group) {
        final Object[] row = new Object[rowWidth()];
        System.arraycopy(group.values(), 0, row, 0, keys.length);
        for (int a = 0; a < specs.size(); a++)
          row[keys.length + a] = group.states()[a].result();
        if (determined.length > 0)
          System.arraycopy(group.determinedValues(), 0, row, keys.length + specs.size(), determined.length);
        if (sets != null)
          row[row.length - 1] = group.set();
        return row;
      }

      /**
       * The rows that the ordered aggregates of some groups keep. While they fit they are in memory; else they go to files by the
       * number of their group, and the groups of one file are completed together.
       */
      private final class OrderedRows {
        private final List<Group> groups;
        private final int         splits;
        /** What the rows that are kept are charged to. */
        private BuildMemory       memory;
        private SplitFiles        written;

        OrderedRows(final List<Group> groups, final int splits, final BuildMemory memory) {
          this.groups = groups;
          this.splits = splits;
          this.memory = memory;
        }

        /** Writes the rows that are kept, and from then on keeps at most a quarter of the cap before writing again. */
        void write() {
          requireFiles(memory);
          // the rows of one group are over the cap, which no split changes
          if (groups.size() < 2 || splits > SplitFiles.MAX_SPLITS)
            memory.refuse();
          if (written == null)
            written = new SplitFiles(files, memory, splits);
          for (final Group group : groups)
            for (int a = 0; a < specs.size(); a++)
              if (group.states()[a] instanceof SortedAccumulator sorted) {
                for (final Object[] kept : sorted.rows) {
                  final Object[] row = new Object[kept.length + 2];
                  row[0] = group.number();
                  row[1] = a;
                  System.arraycopy(kept, 0, row, 2, kept.length);
                  written.write(group.number(), row);
                }
                sorted.rows = new ArrayList<>();
              }
          final BuildMemory next = newMemory(capBytes).whenFull(this::write);
          next.chargeBytes(capBytes - capBytes / 4);
          memory = next;
        }

        /** Writes what is still kept and leaves one step for the groups of each file. */
        void finish() {
          write();
          final SplitFiles parts = written;
          parts.finish();
          final List<List<Group>> byFile = new ArrayList<>(SplitFiles.COUNT);
          for (int i = 0; i < SplitFiles.COUNT; i++)
            byFile.add(new ArrayList<>());
          for (final Group group : groups)
            byFile.get(parts.fileOf(group.number())).add(group);
          for (int i = SplitFiles.COUNT - 1; i >= 0; i--)
            if (!byFile.get(i).isEmpty()) {
              final int number = i;
              final List<Group> part = byFile.get(i);
              pending.addFirst(() -> complete(part, parts.read(number), splits + 1));
            }
        }
      }

      /** Reads the kept rows of the groups of one file back into them, or splits the file again when they are over the cap. */
      private List<Object[]> complete(final List<Group> groups, final Iterator<Object[]> rows, final int splits) {
        final BuildMemory memory = newMemory(capBytes);
        final OrderedRows ordered = new OrderedRows(groups, splits, memory);
        memory.whenFull(ordered::write);
        final Map<Integer, Group> byNumber = new HashMap<>();
        for (final Group group : groups)
          byNumber.put(group.number(), group);
        while (rows.hasNext()) {
          final Object[] row = rows.next();
          final Object[] kept = Arrays.copyOfRange(row, 2, row.length);
          ordered.memory.charge(kept);
          ((SortedAccumulator) byNumber.get((Integer) row[0]).states()[(Integer) row[1]]).rows.add(kept);
        }
        memory.whenFull(null);
        if (ordered.written != null) {
          ordered.finish();
          return List.of();
        }
        final List<Object[]> out = new ArrayList<>(groups.size());
        for (final Group group : groups) {
          out.add(rowOf(group));
          // the state of a group that has its row is not needed any more
          Arrays.fill(group.states(), null);
        }
        return out;
      }
    }

    private Object[] determinedOf(final Object[] row) {
      final Object[] values = new Object[determined.length];
      for (int i = 0; i < determined.length; i++)
        values[i] = determined[i].eval(row);
      return values;
    }

    /**
     * The rows of one value of a primary key are one record, so they hold one value of each of its columns. Only a key that is
     * {@code NULL} can break that, in a type that the {@code sql} language made: the statement then fails and picks no value.
     */
    private static void requireSame(final Object[] first, final Object[] values) {
      for (int i = 0; i < values.length; i++)
        if (!Objects.deepEquals(normalize(first[i]), normalize(values[i])))
          throw new PostgreSQLEvaluationException("42803", "a column that is not in the GROUP BY clause has several values in one"
              + " group: the primary key is NULL in these rows, so group by the column too");
    }

    /** What the sums and averages of vectors take in the group that {@code row} begins, which can be most of its memory. */
    private long vectorBytes(final Object[] row) {
      long bytes = 0;
      for (final AggregateSpec spec : specs)
        if (spec.resultType() == PgType.VECTOR && (spec.name().equals("sum") || spec.name().equals("avg"))
            && (spec.filter() == null || Boolean.TRUE.equals(spec.filter().eval(row)))
            && spec.argument().eval(row) instanceof float[] vector)
          bytes += 16 + 8L * vector.length;
      return bytes;
    }

    private Accumulator[] newAccumulators(final BuildMemory collected) {
      final Accumulator[] out = new Accumulator[specs.size()];
      for (int i = 0; i < out.length; i++)
        out[i] = Accumulator.create(specs.get(i), collected);
      return out;
    }
  }

  /** Group rows of which some come from temporary files, so that they can be more than the cap of the memory holds. */
  interface GroupsOfFiles extends Iterator<Object[]> {
  }

  /** The state of one aggregate in one group. */
  interface Accumulator {
    /** The aggregates that {@link #merge} is for. */
    Set<String> MERGED = Set.of("count", "sum", "avg", "min", "max");

    /** @param value the argument for a row, {@code TRUE} for {@code count(*)}; {@code null} is skipped by every aggregate */
    void add(Object value);

    /** The row of an aggregate of two arguments: {@code string_agg(value, delimiter)}. The others ignore the second one. */
    default void add(final Object value, final Object second) {
      add(value);
    }

    Object result();

    /** A value of the input that the state holds, whose size may matter; {@code null} for none. */
    default Object kept() {
      return null;
    }

    /** Adds the rows of another state of the same aggregate, which come after the rows of this one. */
    default void merge(final Accumulator later) {
      throw new UnsupportedOperationException();
    }

    /** The number of values of {@link #save}. */
    default int savedWidth() {
      return 1;
    }

    /** Writes the state of an aggregate of {@link #MERGED} into a row that a temporary file can keep. */
    default void save(final Object[] row, final int at) {
      throw new UnsupportedOperationException();
    }

    /** As {@link #merge}, for a state that {@link #save} wrote. */
    default void mergeSaved(final Object[] row, final int at) {
      throw new UnsupportedOperationException();
    }

    /**
     * One input row of the aggregate {@code spec}: its {@code FILTER} first, then its arguments.
     *
     * @param memory what an aggregate that keeps rows charges them to, {@code null} for none
     */
    default void addRow(final AggregateSpec spec, final Object[] row, final BuildMemory memory) {
      if (spec.filter() != null && !Boolean.TRUE.equals(spec.filter().eval(row)))
        return;
      add(spec.argument() == null ? Boolean.TRUE : spec.argument().eval(row),
          spec.delimiter() == null ? null : spec.delimiter().eval(row));
    }

    /** @param collected what the values that the aggregate keeps are charged to, {@code null} for none */
    static Accumulator create(final AggregateSpec spec, final BuildMemory collected) {
      // an ORDER BY, and the order that DISTINCT gives to the rows of a list, need every row before the first is aggregated
      if (spec.orderKeys().length > 0 || spec.distinct() && spec.collects())
        return new SortedAccumulator(spec);
      final Accumulator accumulator = plain(spec);
      if (!spec.distinct())
        return collected == null || !spec.keepsValues() ? accumulator : new Accumulator() {
          @Override
          public void add(final Object value) {
            add(value, null);
          }

          @Override
          public void add(final Object value, final Object second) {
            collected.chargeBytes(8 + BuildMemory.sizeOf(value) + BuildMemory.sizeOf(second));
            accumulator.add(value, second);
          }

          @Override
          public Object result() {
            return accumulator.result();
          }
        };
      if (spec.name().equals("string_agg"))
        return new DistinctStringAgg(collected);
      final Set<Object> seen = new HashSet<>();
      return new Accumulator() {
        @Override
        public void add(final Object value) {
          if (value != null && seen.add(normalize(value))) {
            if (collected != null)
              collected.charge(new Object[] { value });
            accumulator.add(value);
          }
        }

        @Override
        public Object result() {
          return accumulator.result();
        }
      };
    }

    /** The accumulator of an aggregate over its rows as they come, without {@code DISTINCT}. */
    private static Accumulator plain(final AggregateSpec spec) {
      if (StatisticalAggregates.handles(spec.name()))
        return StatisticalAggregates.create(spec);
      return switch (spec.name()) {
        case "count" -> new Count();
        case "string_agg" -> new Accumulator() {
          private StringBuilder joined;

          @Override
          public void add(final Object value) {
            add(value, null);
          }

          /** A null value is skipped and brings no delimiter; a null delimiter joins without one. The first value has none before it. */
          @Override
          public void add(final Object value, final Object delimiter) {
            if (value == null)
              return;
            if (joined == null)
              joined = new StringBuilder();
            else if (delimiter != null)
              joined.append((String) delimiter);
            joined.append((String) value);
          }

          @Override
          public Object result() {
            return joined == null ? null : joined.toString();
          }
        };
        case "sum" -> spec.resultType() == PgType.VECTOR ? new VectorTotal(false) : new Sum(spec.resultType());
        case "avg" -> spec.resultType() == PgType.VECTOR ? new VectorTotal(true) : new Average(spec.resultType());
        // NULL is an element like any other, and no row at all is NULL and not an empty list
        case "array_agg", "jsonb_agg" -> new Accumulator() {
          private final boolean json = spec.name().equals("jsonb_agg");
          private final boolean arrays = !json && spec.argument().type() == PgType.ARRAY;
          private List<Object> items;

          @Override
          public void add(final Object value) {
            if (items == null)
              items = new ArrayList<>();
            items.add(json && value != null ? Jsonb.of(value, spec.argument().type(), spec.argument().typeName()) : value);
          }

          @Override
          public Object result() {
            if (items == null)
              return null;
            return arrays ? ValueInput.arrayOfArrays(new ArrayList<>(items)) : new ArrayList<>(items);
          }
        };
        case "json_agg" -> new Accumulator() {
          private StringBuilder out;

          @Override
          public void add(final Object value) {
            if (out == null)
              out = new StringBuilder("[");
            else {
              out.append(", ");
              // PostgreSQL starts a new line before an element that is an array
              if (value != null && (spec.argument().type() == PgType.ARRAY
                  || ExpressionCompiler.RECORD.equals(spec.argument().typeName())))
                out.append("\n ");
            }
            Json.append(out, value, spec.argument().type(), spec.argument().typeName());
          }

          @Override
          public Object result() {
            return out == null ? null : new Json.Value(out + "]");
          }
        };
        case "json_object_agg" -> new Accumulator() {
          private StringBuilder out;

          @Override
          public void add(final Object key) {
            add(key, null);
          }

          @Override
          public void add(final Object key, final Object value) {
            if (key == null)
              throw new PostgreSQLEvaluationException("22004", "null value not allowed for object key");
            if (out == null)
              out = new StringBuilder("{ ");
            else
              out.append(", ");
            Json.appendKey(out, key, spec.argument().type(), spec.argument().typeName());
            out.append(" : ");
            Json.append(out, value, spec.delimiter().type(), spec.delimiter().typeName());
          }

          @Override
          public Object result() {
            return out == null ? null : new Json.Value(out + " }");
          }
        };
        // a name that comes twice keeps its last value, as jsonb does
        case "jsonb_object_agg" -> new Accumulator() {
          private Map<String, Object> members;

          @Override
          public void add(final Object key) {
            add(key, null);
          }

          @Override
          public void add(final Object key, final Object value) {
            if (key == null)
              throw new PostgreSQLEvaluationException("22023", "field name must not be null");
            if (members == null)
              members = new LinkedHashMap<>();
            final PgType type = spec.argument().type();
            final String name = type.isNumber() || type == PgType.BOOL ? Casts.toText(key, type)
                : String.valueOf(Jsonb.of(key, type, spec.argument().typeName()));
            members.put(name, value == null ? null : Jsonb.of(value, spec.delimiter().type(), spec.delimiter().typeName()));
          }

          @Override
          public Object result() {
            return members == null ? null : new LinkedHashMap<>(members);
          }
        };
        default -> new Extreme(spec.argumentType(), spec.name().equals("max"));
      };
    }
  }

  private static final class Count implements Accumulator {
    private long count;

    @Override
    public void add(final Object value) {
      if (value != null)
        ++count;
    }

    @Override
    public void merge(final Accumulator later) {
      count += ((Count) later).count;
    }

    @Override
    public void save(final Object[] row, final int at) {
      row[at] = count;
    }

    @Override
    public void mergeSaved(final Object[] row, final int at) {
      count += (Long) row[at];
    }

    @Override
    public Object result() {
      return count;
    }
  }

  private static final class Sum implements Accumulator {
    private final PgType type;
    private Object       total;

    Sum(final PgType type) {
      this.type = type;
    }

    @Override
    public void add(final Object value) {
      if (value != null)
        addWidened(Numbers.widen(value, type));
    }

    private void addWidened(final Object value) {
      total = total == null ? value : Numbers.add(type, total, value);
    }

    @Override
    public void merge(final Accumulator later) {
      mergeTotal(((Sum) later).total);
    }

    private void mergeTotal(final Object other) {
      if (other != null)
        addWidened(other);
    }

    @Override
    public void save(final Object[] row, final int at) {
      row[at] = total;
    }

    @Override
    public void mergeSaved(final Object[] row, final int at) {
      mergeTotal(row[at]);
    }

    @Override
    public Object result() {
      return total;
    }
  }

  /**
   * {@code sum} and {@code avg} of vectors, as pgvector has them (fork issue #852): the sum adds in {@code float4} and can overflow,
   * the average adds in {@code float8}. Its state is not merged, so the workers of a parallel scan do not group for it.
   */
  private static final class VectorTotal implements Accumulator {
    private final boolean average;
    private double[]      total;
    private long          count;

    VectorTotal(final boolean average) {
      this.average = average;
    }

    @Override
    public void add(final Object value) {
      if (value == null)
        return;
      final float[] vector = (float[]) value;
      if (total == null)
        total = new double[vector.length];
      else if (total.length != vector.length)
        throw new PostgreSQLEvaluationException("22000", average
            ? "expected " + total.length + " dimensions, not " + vector.length
            : "different vector dimensions " + total.length + " and " + vector.length);
      for (int i = 0; i < total.length; i++) {
        total[i] = average ? total[i] + vector[i] : (float) total[i] + vector[i];
        if (Double.isInfinite(total[i]))
          throw new PostgreSQLEvaluationException("22003", "value out of range: overflow");
      }
      ++count;
    }

    @Override
    public Object result() {
      if (total == null)
        return null;
      final float[] out = new float[total.length];
      for (int i = 0; i < out.length; i++)
        out[i] = (float) (average ? total[i] / count : total[i]);
      return out;
    }
  }

  private static final class Average implements Accumulator {
    private final PgType sumType;
    private final Sum    sum;
    private long         count;

    Average(final PgType resultType) {
      sumType = resultType == PgType.FLOAT8 ? PgType.FLOAT8 : PgType.NUMERIC;
      sum = new Sum(sumType);
    }

    @Override
    public void add(final Object value) {
      if (value == null)
        return;
      sum.add(value);
      ++count;
    }

    @Override
    public void merge(final Accumulator later) {
      final Average other = (Average) later;
      sum.merge(other.sum);
      count += other.count;
    }

    @Override
    public int savedWidth() {
      return 2;
    }

    @Override
    public void save(final Object[] row, final int at) {
      sum.save(row, at);
      row[at + 1] = count;
    }

    @Override
    public void mergeSaved(final Object[] row, final int at) {
      sum.mergeSaved(row, at);
      count += (Long) row[at + 1];
    }

    @Override
    public Object result() {
      if (count == 0)
        return null;
      if (sumType == PgType.FLOAT8)
        return Numbers.divide(PgType.FLOAT8, sum.total, (double) count);
      return Numbers.divideNumeric((BigDecimal) sum.total, BigDecimal.valueOf(count));
    }
  }

  /** {@code min} or {@code max}: of values that compare equal, the first. */
  private static final class Extreme implements Accumulator {
    private final PgType  type;
    private final boolean wantMax;
    private Object        best;

    Extreme(final PgType type, final boolean wantMax) {
      this.type = type;
      this.wantMax = wantMax;
    }

    @Override
    public void add(final Object value) {
      if (value == null)
        return;
      if (best == null) {
        best = value;
        return;
      }
      final int order = Comparison.compare(type, value, best);
      if (wantMax ? order > 0 : order < 0)
        best = value;
    }

    @Override
    public void merge(final Accumulator later) {
      add(((Extreme) later).best);
    }

    @Override
    public void save(final Object[] row, final int at) {
      row[at] = best;
    }

    @Override
    public void mergeSaved(final Object[] row, final int at) {
      add(row[at]);
    }

    @Override
    public Object kept() {
      return best;
    }

    @Override
    public Object result() {
      return best;
    }
  }

  /**
   * An aggregate that sees its rows in an order: the one of its {@code ORDER BY}, and for {@code DISTINCT} the order of its
   * arguments after those keys (every key is one of them, as PostgreSQL requires), which is how PostgreSQL implements it: sort,
   * then skip a row equal to the one before. The rows are kept until the input ends, and are charged to the memory of the
   * grouping.
   */
  private static final class SortedAccumulator implements Accumulator {
    private final AggregateSpec  spec;
    /** The value, the second argument, then the keys of one row. */
    private List<Object[]> rows = new ArrayList<>();

    SortedAccumulator(final AggregateSpec spec) {
      this.spec = spec;
    }

    @Override
    public void addRow(final AggregateSpec ignored, final Object[] row, final BuildMemory memory) {
      if (spec.filter() != null && !Boolean.TRUE.equals(spec.filter().eval(row)))
        return;
      final Evaluable[] keys = spec.orderKeys();
      final Object[] kept = new Object[2 + keys.length];
      kept[0] = spec.argument() == null ? Boolean.TRUE : spec.argument().eval(row);
      kept[1] = spec.delimiter() == null ? null : spec.delimiter().eval(row);
      for (int i = 0; i < keys.length; i++)
        kept[2 + i] = keys[i].eval(row);
      if (memory != null)
        memory.charge(kept);
      rows.add(kept);
    }

    @Override
    public void add(final Object value) {
      throw new IllegalStateException("A sorted aggregate reads its rows");
    }

    @Override
    public Object result() {
      final List<Object[]> sorted = new ArrayList<>(rows);
      final Comparator<Object> arguments = spec.distinct() ? Comparison.ordering(spec.argumentType(), false, null) : null;
      final Comparator<Object> delimiters = spec.distinct() && spec.delimiter() != null
          ? Comparison.ordering(PgType.TEXT, false, null) : null;
      sorted.sort(StatementGuard.over((a, b) -> {
        for (int i = 0; i < spec.orderings().size(); i++) {
          final int order = spec.orderings().get(i).compare(a[2 + i], b[2 + i]);
          if (order != 0)
            return order;
        }
        if (arguments == null)
          return 0;
        final int order = arguments.compare(a[0], b[0]);
        return order != 0 || delimiters == null ? order : delimiters.compare(a[1], b[1]);
      }));
      final Accumulator accumulator = Accumulator.plain(spec);
      final Set<List<Object>> seen = spec.distinct() ? new HashSet<>() : null;
      for (final Object[] row : sorted)
        if (seen == null || seen.add(Arrays.asList(normalize(row[0]), row[1])))
          accumulator.add(row[0], row[1]);
      return accumulator.result();
    }
  }

  /**
   * {@code string_agg(DISTINCT value, delimiter)}. PostgreSQL implements DISTINCT in an aggregate by sorting the argument rows
   * and skipping a row equal to the one before, so the pieces come in the order of the values (the {@code C} collation for text,
   * a {@code NULL} delimiter after the others), and not in the order of the input.
   */
  private static final class DistinctStringAgg implements Accumulator {
    private final Set<List<Object>> seen = new HashSet<>();
    private final List<String[]>    rows = new ArrayList<>();
    private final BuildMemory       collected;

    DistinctStringAgg(final BuildMemory collected) {
      this.collected = collected;
    }

    @Override
    public void add(final Object value) {
      add(value, null);
    }

    @Override
    public void add(final Object value, final Object delimiter) {
      if (value != null && seen.add(Arrays.asList(value, delimiter))) {
        final String[] row = { (String) value, (String) delimiter };
        if (collected != null)
          collected.charge(row);
        rows.add(row);
      }
    }

    @Override
    public Object result() {
      if (rows.isEmpty())
        return null;
      rows.sort(StatementGuard.over((a, b) -> {
        final int order = Text.compare(a[0], b[0]);
        if (order != 0)
          return order;
        if (a[1] == null)
          return b[1] == null ? 0 : 1;
        return b[1] == null ? -1 : Text.compare(a[1], b[1]);
      }));
      final StringBuilder joined = new StringBuilder();
      for (int i = 0; i < rows.size(); i++) {
        if (i > 0 && rows.get(i)[1] != null)
          joined.append(rows.get(i)[1]);
        joined.append(rows.get(i)[0]);
      }
      return joined.toString();
    }
  }

  @Override
  public String toString() {
    return String.join("\n", steps()) + " " + Arrays.toString(outputs);
  }
}
