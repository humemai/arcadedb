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
import com.arcadedb.query.postgresql.ast.SetOperationStatement;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.query.postgresql.plan.join.SplitFiles;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A planned {@code UNION}, {@code INTERSECT} or {@code EXCEPT}: the rows of two other plans, converted to the result type of each
 * column ({@link SetTypes}), combined by the rule of the operation, then sorted, offset and limited as a whole. The column names
 * are those of the left operand, as in PostgreSQL.
 *
 * <p>Rows are compared the way {@code DISTINCT} compares them: numbers by value, {@code NULL} equal to {@code NULL}. Without
 * {@code ALL} the result has no duplicate; with it the multiplicities count: {@code UNION ALL} keeps every row of both,
 * {@code INTERSECT ALL} keeps a row as often as the smaller of its two counts, {@code EXCEPT ALL} as often as the left count
 * minus the right count.
 *
 * <p>The rows of the operands are taken one at a time. {@code UNION ALL} passes them on. The others keep one entry for each
 * different row, charged to a {@link BuildMemory}; over its cap (fork issue #699) no new entry is made, the rows without one go
 * to files by the hash of the whole row, and each file is then combined alone, and split again when it is still too large. The
 * statement stops with SQLSTATE {@code 53200} when it may not write, when a file cannot keep a value, or when not one row fits.
 * An {@code ORDER BY} of the whole writes sorted runs ({@link ExternalSort}).
 */
final class SetOperationPlan implements QueryPlan {
  private final SetOperationStatement.Kind     kind;
  private final boolean                        all;
  private final QueryPlan                      left;
  private final QueryPlan                      right;
  private final List<PgType>                   leftTypes;
  private final List<PgType>                   rightTypes;
  private final List<PgType>                   types;
  private final List<PostgreSQLResultSet.Column> columns;
  /** The enum type of each column that holds one, {@code null} for the others. */
  private final List<EnumTypes>                enums;
  private final List<SelectPlan.SortKey>       sortKeys;
  private final Evaluable                      limit;
  private final Evaluable                      offset;
  private final List<String>                   steps;
  private final long                           capBytes;
  private final TemporaryFiles                 files;
  /** The {@code LIMIT} of the operation itself in the last run, -1 for none. */
  private       long                           askedFor = -1;

  SetOperationPlan(final SetOperationStatement.Kind kind, final boolean all, final QueryPlan left, final QueryPlan right,
      final List<PgType> types, final List<EnumTypes> enums, final List<PostgreSQLResultSet.Column> columns, final List<SelectPlan.SortKey> sortKeys,
      final Evaluable limit, final Evaluable offset, final long capBytes, final TemporaryFiles files) {
    this.files = files;
    this.kind = kind;
    this.all = all;
    this.left = left;
    this.right = right;
    this.leftTypes = List.copyOf(left.outputTypes());
    this.rightTypes = List.copyOf(right.outputTypes());
    this.types = List.copyOf(types);
    this.enums = new ArrayList<>(enums);
    this.columns = List.copyOf(columns);
    this.sortKeys = List.copyOf(sortKeys);
    this.limit = limit;
    this.offset = offset;
    this.capBytes = capBytes;

    final List<String> lines = new ArrayList<>();
    lines.add(kind + (all ? " ALL" : "") + " of 2 inputs");
    for (final String line : left.steps())
      lines.add("  " + line);
    for (final String line : right.steps())
      lines.add("  " + line);
    if (!this.sortKeys.isEmpty())
      lines.add("SORT " + this.sortKeys.size() + " key(s)");
    if (offset != null)
      lines.add("OFFSET");
    if (limit != null)
      lines.add("LIMIT");
    this.steps = List.copyOf(lines);
    // a literal is read in the type of its column when the statement is planned, as in PostgreSQL, though no row of it may come
    checkLiterals(left);
    checkLiterals(right);
  }

  QueryPlan left() {
    return left;
  }

  QueryPlan right() {
    return right;
  }

  @Override
  public List<PostgreSQLResultSet.Column> columns() {
    return columns;
  }

  @Override
  public List<String> steps() {
    return steps;
  }

  @Override
  public List<String> warnings() {
    final List<String> warnings = new ArrayList<>(left.warnings());
    warnings.addAll(right.warnings());
    return warnings;
  }

  @Override
  public List<PgType> outputTypes() {
    return types;
  }

  @Override
  public boolean holdsRecordIds(final int index) {
    return left.holdsRecordIds(index) || right.holdsRecordIds(index);
  }

  private void checkLiterals(final QueryPlan side) {
    for (int i = 0; i < types.size(); i++) {
      final String literal = side.literal(i);
      if (literal != null)
        convert(literal, PgType.UNKNOWN, PgType.UNKNOWN.typeName(), i);
    }
  }

  @Override
  public void inferParameter(final int index, final PgType type, final String typeName) {
    left.inferParameter(index, type, typeName);
    right.inferParameter(index, type, typeName);
  }

  @Override
  public PostgreSQLResultSet execute(final Database database) {
    return PostgreSQLResultSet.stored(this, database, files, capBytes);
  }

  /** The own {@code LIMIT}; a {@code UNION} without one, both of whose inputs have one, asks for the sum, as in openCypher. */
  @Override
  public long statementLimit() {
    if (askedFor >= 0 || kind != SetOperationStatement.Kind.UNION)
      return askedFor;
    final long first = left.statementLimit();
    final long second = right.statementLimit();
    return first < 0 || second < 0 ? -1 : first > Long.MAX_VALUE - second ? Long.MAX_VALUE : first + second;
  }

  @Override
  public boolean streams() {
    return true;
  }

  @Override
  public void forEachRow(final BuildMemory memory, final Consumer<Object[]> sink) {
    final Long limitValue = count(limit, "LIMIT", "2201W");
    askedFor = limitValue == null ? -1 : limitValue;
    final Long offsetValue = count(offset, "OFFSET", "2201X");
    final long skip = offsetValue == null ? 0L : offsetValue;
    final long wanted = limitValue == null ? Long.MAX_VALUE : limitValue;
    if (!sortKeys.isEmpty()) {
      sorted(files, new BuildMemory(capBytes, "the sort of a set operation", "a sort writes to temporary files only when "
          + "arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values of its rows, "
          + "and one row fits; narrow the operands with a WHERE condition or a LIMIT, or raise the cap with the JVM property "
          + BuildMemory.CAP_PROPERTY + " (MiB)").goingOn(memory != null && memory.goesOn()), skip,
          wanted > Long.MAX_VALUE - skip ? Long.MAX_VALUE : skip + wanted, sink);
      return;
    }
    final long[] read = new long[1];
    combine(row -> {
      final long number = read[0]++;
      if (number >= skip && number - skip < wanted)
        sink.accept(row);
    });
  }

  @Override
  public List<Object[]> rows(final BuildMemory memory) {
    final List<Object[]> kept = new ArrayList<>();
    final Consumer<Object[]> keep = row -> {
      memory.charge(row);
      kept.add(row);
    };
    if (sortKeys.isEmpty()) {
      forEachRow(memory, keep);
      return kept;
    }

    final Long limitValue = count(limit, "LIMIT", "2201W");
    askedFor = limitValue == null ? -1 : limitValue;
    final Long offsetValue = count(offset, "OFFSET", "2201X");
    final long skip = offsetValue == null ? 0L : offsetValue;
    final long wanted = limitValue == null || limitValue > Long.MAX_VALUE - skip ? Long.MAX_VALUE : skip + limitValue;
    // the caller keeps the rows in its memory, so files would not make them fit
    sorted(null, memory, skip, wanted, keep);
    return kept;
  }

  /** Gives the rows of the operation in the order of its {@code ORDER BY}, from number {@code skip} to number {@code wanted}. */
  private void sorted(final TemporaryFiles where, final BuildMemory memory, final long skip, final long wanted,
      final Consumer<Object[]> sink) {
    try (final ExternalSort sort = new ExternalSort(where, memory, (a, b) -> SelectPlan.compareKeys(sortKeys, a, b), wanted)) {
      combine(sort::add);
      sort.forEach(skip, sink);
    }
  }

  /** The rows of the operation, before its sort, offset and limit. The left operand runs first. */
  private void combine(final Consumer<Object[]> sink) {
    if (kind == SetOperationStatement.Kind.UNION) {
      if (all) {
        concatenate(false, sink);
        return;
      }
      final Combination union = combination();
      concatenate(true, row -> union.left(row, sink));
      union.finish(sink);
      return;
    }
    // the right operand is counted first, and the left one runs before it, so its rows wait
    try (final RowStore first = new RowStore(files, newMemory())) {
      feed(left, leftTypes, false, first::add);
      first.finish();
      final Combination combination = combination();
      feed(right, rightTypes, false, combination::right);
      StatementGuard.over(first.read()).forEachRemaining(row -> combination.left(row, sink));
      combination.finish(sink);
    }
  }

  private Combination combination() {
    return new Combination(kind, all, types.size(), false, this::newMemory, files, capBytes, 0);
  }

  /** Gives the rows of the left operand, then those of the right one. */
  private void concatenate(final boolean distinctLater, final Consumer<Object[]> sink) {
    feed(left, leftTypes, distinctLater, sink);
    feed(right, rightTypes, distinctLater, sink);
  }

  private BuildMemory newMemory() {
    return new BuildMemory(capBytes, "a " + kind + " set operation", "a set operation writes to temporary files only when "
        + "arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values of its rows, "
        + "and one row fits; narrow the operands with a WHERE condition or a LIMIT, or raise the cap with the JVM property "
        + BuildMemory.CAP_PROPERTY + " (MiB)");
  }

  /**
   * Gives the rows of an operand with every value in the result type of its column; the arrays are the operand's own, so it is
   * done in place.
   *
   * @param distinctLater whether the caller drops the duplicates of all rows: a {@code UNION} as the operand then gives its rows
   *                      as they are, so that a chain of them keeps its different rows once and not once for each {@code UNION}
   */
  private void feed(final QueryPlan side, final List<PgType> from, final boolean distinctLater, final Consumer<Object[]> sink) {
    boolean same = true;
    for (int i = 0; i < from.size(); i++)
      // arrays of two element types are one type here, so the names are asked too
      same &= from.get(i) == types.get(i)
          && (from.get(i) != PgType.ARRAY && from.get(i) != PgType.ENUM
          || side.columns().get(i).typeName().equals(columns.get(i).typeName()));
    final Consumer<Object[]> target = same ? sink : row -> {
      for (int i = 0; i < row.length; i++)
        // a literal beside an array is an array of the same elements
        row[i] = convert(row[i], from.get(i), side.columns().get(i).typeName(), i);
      sink.accept(row);
    };
    if (distinctLater && side instanceof SetOperationPlan inner && inner.kind == SetOperationStatement.Kind.UNION
        && inner.sortKeys.isEmpty() && inner.limit == null && inner.offset == null)
      inner.concatenate(true, target);
    else
      // the memory is for an operand that needs all of its rows first: with a window that may not write, or recursive
      side.forEachRow(new BuildMemory(capBytes, "an operand of a " + kind + " set operation", "the rows of a recursive "
          + "query are kept in memory, and those of a window function go to temporary files only when "
          + "arcadedb.postgresql.temporaryFileLimit is not 0 and the data is not encrypted; narrow it with a WHERE condition or a "
          + "LIMIT, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)"), target);
  }

  /** A text of no type yet as a value of the type, of the enum type when it is one. */
  static Object read(final String text, final PgType type, final EnumTypes enumType) {
    if (enumType == null)
      return SetTypes.convert(text, PgType.UNKNOWN, type);
    if (enumType.indexOf(text) < 0)
      throw PostgreSQLEvaluationException.invalidEnumLabel(text, enumType.name());
    return enumType.valueOf(text);
  }

  /** A value of an operand as a value of column {@code i} of the result. */
  private Object convert(final Object value, final PgType from, final String fromName, final int i) {
    return convert(value, from, fromName, types.get(i), columns.get(i).typeName(), enums.get(i));
  }

  /** A value of the type {@code from} as one of {@code type}, which the terms of a recursive query need too. */
  static Object convert(final Object value, final PgType from, final String fromName, final PgType type, final String typeName,
      final EnumTypes enumType) {
    // an untyped literal or parameter beside an enum is a label of it
    if (value instanceof String label && type == PgType.ENUM && enumType != null)
      return read(label, type, enumType);
    if (value == null || type != PgType.ARRAY)
      return SetTypes.convert(value, from, type);
    final PgType element = ValueInput.elementType(typeName);
    // a literal beside an array is an array of the same elements
    if (from == PgType.UNKNOWN)
      return enumType == null ? ValueInput.parseArray((String) value, element) : ExpressionCompiler.enumLabels(value, enumType);
    if (element == null || fromName.equals(typeName))
      return value;
    // A list with no declared element type can also come from a nested set operation.
    return enumType == null ? ValueInput.toArray(value, element) : ExpressionCompiler.enumLabels(value, enumType);
  }

  /**
   * {@code SELECT DISTINCT}, or {@code UNION}, {@code INTERSECT} or {@code EXCEPT}, over the rows, or over one file of them:
   * first every row of the right operand ({@code UNION} has none here, both are its left, and {@code DISTINCT} is a
   * {@code UNION} of one), then every row of the left, then {@link #finish}. A row is either counted in memory or, with all
   * rows equal to it, in the files of its hash, where it keeps its place among them: the row that is shown of two equal ones is
   * the same either way.
   */
  static final class Combination {
    private final SetOperationStatement.Kind kind;
    private final boolean               all;
    /** The first values of a row, those that make two rows equal. */
    private final int                   width;
    /** Whether a row that goes to a file gets its number in the input behind its values, for a sort to order equal keys by. */
    private final boolean               numbered;
    private final Supplier<BuildMemory> memories;
    private final TemporaryFiles        files;
    private final long                  capBytes;
    private final int                   splits;
    private final BuildMemory           memory;
    private long                        written;
    /** For each different row how often the right operand has it, or -1 once it is in the answer of INTERSECT. */
    private Map<List<Object>, long[]> counts  = new HashMap<>();
    private SplitFiles                rightOver;
    private SplitFiles                leftOver;

    Combination(final SetOperationStatement.Kind kind, final boolean all, final int width, final boolean numbered,
        final Supplier<BuildMemory> memories, final TemporaryFiles files, final long capBytes, final int splits) {
      this.kind = kind;
      this.all = all;
      this.width = width;
      this.numbered = numbered;
      this.memories = memories;
      this.files = files;
      this.capBytes = capBytes;
      this.memory = memories.get();
      this.splits = splits;
      // the buffer of the file that is read
      if (splits > 0)
        memory.chargeBytes(new SplitFiles(files, memory, splits).bufferSize());
    }

    void right(final Object[] row) {
      final List<Object> key = SelectPlan.distinctKey(row, width);
      long[] count = counts.get(key);
      if (count == null) {
        // once a row is in a file no entry is added: equal rows are in one place
        if (rightOver != null || !memory.tryCharge(row, 0)) {
          if (rightOver == null)
            rightOver = split();
          rightOver.write(key, row);
          return;
        }
        count = new long[1];
        counts.put(key, count);
      }
      count[0]++;
    }

    void left(final Object[] row, final Consumer<Object[]> sink) {
      final List<Object> key = SelectPlan.distinctKey(row, width);
      final long[] count = counts.get(key);
      if (count != null) {
        if (kind == SetOperationStatement.Kind.INTERSECT) {
          if (all && count[0] > 0) {
            // as often as the smaller of the two counts
            count[0]--;
            sink.accept(row);
          } else if (!all && count[0] >= 0) {
            count[0] = -1;
            sink.accept(row);
          }
        } else if (kind == SetOperationStatement.Kind.EXCEPT && all) {
          // each row of the right operand takes away one equal row of the left
          if (count[0] > 0)
            count[0]--;
          else
            sink.accept(row);
        }
        return;
      }
      if (rightOver != null) {
        // the equal rows of the right operand, if there are any, are in a file
        if (kind != SetOperationStatement.Kind.INTERSECT || rightOver.has(rightOver.fileOf(key)))
          writeLeft(key, row, sink);
        return;
      }
      if (kind == SetOperationStatement.Kind.INTERSECT)
        return;
      // UNION and EXCEPT without ALL keep the row, so that it comes once
      if (kind != SetOperationStatement.Kind.EXCEPT || !all) {
        if ((leftOver != null || !memory.tryCharge(row, 0)) && writeLeft(key, row, sink))
          return;
        counts.put(key, new long[1]);
      }
      sink.accept(row);
    }

    /** Writes a row to a file, or answers {@code false} when no file can keep it and the {@code DISTINCT} goes on in memory. */
    private boolean writeLeft(final List<Object> key, final Object[] row, final Consumer<Object[]> sink) {
      if (leftOver == null)
        leftOver = split();
      if (leftOver == null)
        return false;
      Object[] kept = row;
      // only a row of the input: one that is read from a file has its number
      if (numbered && splits == 0) {
        kept = Arrays.copyOf(row, row.length + 1);
        kept[row.length] = written++;
      }
      if (leftOver.tryWrite(key, kept))
        return true;
      memory.refuse();
      // equal rows are in one place, so those that are in files come back, and are given before this one
      final SplitFiles before = leftOver;
      leftOver = null;
      before.finish();
      for (int i = 0; i < SplitFiles.COUNT; i++)
        before.read(i).forEachRemaining(earlier -> left(earlier, sink));
      left(kept, sink);
      return true;
    }

    /** {@code null} when no file can help and the memory is {@link BuildMemory#goingOn}. */
    private SplitFiles split() {
      // without a row in memory, a split would not make the rest smaller
      if (files == null || !files.enabled() || counts.isEmpty() || splits == SplitFiles.MAX_SPLITS) {
        memory.refuse();
        return null;
      }
      files.rowsWritten(capBytes);
      // kept: the query that gives the rows may still be running, and closes its own files when it ends
      return new SplitFiles(files, memory, splits, true);
    }

    /** Combines the rows of each file. */
    void finish(final Consumer<Object[]> sink) {
      finish(sink, () -> false);
    }

    /** @param enough whether the caller wants no more rows: the files that are left are then not read */
    void finish(final Consumer<Object[]> sink, final BooleanSupplier enough) {
      // the next files have their own memory
      counts = null;
      if (rightOver != null)
        rightOver.finish();
      if (leftOver != null)
        leftOver.finish();
      for (int i = 0; i < SplitFiles.COUNT; i++) {
        if (leftOver != null && leftOver.has(i) && !enough.getAsBoolean()) {
          final Combination part = new Combination(kind, all, width, numbered, memories, files, capBytes, splits + 1);
          if (rightOver != null)
            rightOver.read(i).forEachRemaining(part::right);
          leftOver.read(i).forEachRemaining(row -> {
            if (!enough.getAsBoolean())
              part.left(row, sink);
          });
          if (!enough.getAsBoolean())
            part.finish(sink, enough);
        } else {
          if (leftOver != null)
            leftOver.discard(i);
          if (rightOver != null)
            rightOver.discard(i);
        }
      }
    }
  }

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
}
