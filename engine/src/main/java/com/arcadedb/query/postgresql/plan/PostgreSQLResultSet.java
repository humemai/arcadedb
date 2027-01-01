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
import com.arcadedb.database.ProtocolContext;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.PgInterval;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.query.sql.executor.ExecutionPlan;
import com.arcadedb.query.sql.executor.ExecutionStep;
import com.arcadedb.query.sql.executor.InternalResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The answer of a {@code postgresql} query: ArcadeDB's rows, and the description of the columns the rows of a {@code Result}
 * cannot carry. PostgreSQL allows two output columns with one name ({@code SELECT p.name, c.name}), a {@code Result} is a map,
 * so the row gives the second and later duplicate a suffix ({@code name}, {@code name_1}, {@code name_2}) while {@link #columns()}
 * keeps the names as PostgreSQL labels them, in order, each with its PostgreSQL type name ({@code int4}, {@code varchar},
 * {@code _text}). The plan is {@link #getExecutionPlan()}: one step per line of {@link Plan#prettyPrint(int, int)}.
 *
 * <p>The answer of a query keeps its rows in a {@link RowStore}, so in a temporary file when they are over the memory cap, and makes
 * a {@code Result} of a row when it is taken (fork issue #698). All rows are there before the first one is taken: nothing that is
 * written later changes them. The file is gone when the last row is taken or the answer is closed.
 */
public final class PostgreSQLResultSet extends InternalResultSet {

  /**
   * The label and the type of one output column; the label is the name PostgreSQL would send. {@code table} and {@code ordinal} say
   * which column of which table the column is, for the {@code RowDescription} (fork issue #425): {@code null} and 0 for a column
   * that is any other value. {@code modified} is the type with its modifier ({@link TypeModifiers}), {@code null} without one.
   */
  public record Column(String name, String typeName, String table, int ordinal, TypeModifiers modified) {
    public Column(final String name, final String typeName) {
      this(name, typeName, null, 0, null);
    }
  }

  /** The plan of a query as text: how the table is read, then the steps applied to its rows. */
  public static final class Plan implements ExecutionPlan {
    private final Supplier<List<String>> later;
    private       List<String>           lines;

    public Plan(final List<String> lines) {
      this.later = null;
      this.lines = List.copyOf(lines);
    }

    /** A plan whose lines are built the first time they are read. */
    public Plan(final Supplier<List<String>> later) {
      this.later = later;
    }

    public synchronized List<String> lines() {
      if (lines == null)
        lines = List.copyOf(later.get());
      return lines;
    }

    @Override
    public List<ExecutionStep> getSteps() {
      final List<ExecutionStep> steps = new ArrayList<>();
      for (final String line : lines())
        steps.add(new Step(line));
      return steps;
    }

    @Override
    public String prettyPrint(final int depth, final int indent) {
      final String margin = " ".repeat(depth * indent);
      final StringBuilder out = new StringBuilder();
      for (final String line : lines()) {
        if (!out.isEmpty())
          out.append('\n');
        out.append(margin).append("+ ").append(line);
      }
      return out.toString();
    }

    @Override
    public Result toResult() {
      final ResultInternal result = new ResultInternal();
      result.setProperty("type", "PostgreSQLExecutionPlan");
      result.setProperty("prettyPrint", prettyPrint(0, 2));
      return result;
    }

    @Override
    public String toString() {
      return prettyPrint(0, 2);
    }
  }

  /** One line of a plan as a step. */
  private record Step(String description) implements ExecutionStep {
    @Override
    public String getName() {
      final int space = description.indexOf(' ');
      return space < 0 ? description : description.substring(0, space);
    }

    @Override
    public String getType() {
      return "PostgreSQLStep";
    }

    @Override
    public String getDescription() {
      return description;
    }

    @Override
    public List<ExecutionStep> getSubSteps() {
      return List.of();
    }
  }

  private final List<Column> columns;
  private List<String> notices = List.of();
  private final List<String> warnings;
  private       long         affectedRows = -1;
  private       boolean      returnsRows  = true;
  private       boolean      forwarded;
  private       int          statementLimit;
  private       boolean      plainValues;
  /** The rows of a query, {@code null} for an answer whose rows were given to {@link #add}. */
  private       RowStore            stored;
  private       Database            database;
  private       List<String>        keys;
  /** The rows that are not taken yet, {@code null} when the answer is closed or its file is gone. */
  private       Iterator<Object[]>  rest;
  private       long                taken;
  /** The columns that {@link #shown} changes. */
  private       boolean[]           changed;
  private       UnaryOperator<Object> shown;

  public PostgreSQLResultSet(final List<Column> columns, final Plan plan) {
    this(columns, plan, List.of());
  }

  public PostgreSQLResultSet(final List<Column> columns, final Plan plan, final List<String> warnings) {
    this.columns = List.copyOf(columns);
    this.warnings = List.copyOf(warnings);
    setPlan(plan);
  }

  /** Runs a query to its end and keeps its rows; the files are of the statement until {@link #outliveStatement()}. */
  static PostgreSQLResultSet stored(final QueryPlan plan, final Database database, final TemporaryFiles files, final long capBytes) {
    final RowStore rows = new RowStore(files, ofAnswer(capBytes), RowSize.of(plan.outputTypes()));
    plan.forEachRow(ofAnswer(capBytes), rows::add);
    return new PostgreSQLResultSet(plan.columns(), new Plan(plan.steps()), plan.warnings()).keep(rows, database)
        .withStatementLimit(plan.statementLimit());
  }

  /** The answer with the rows that {@code giver} gives, kept as those of a query are: see {@link #outliveStatement()}. */
  public static PostgreSQLResultSet stored(final List<Column> columns, final Plan plan, final Consumer<Consumer<Object[]>> giver,
      final Database database, final TemporaryFiles files) {
    return stored(columns, plan, List.of(), giver, database, files);
  }

  static PostgreSQLResultSet stored(final List<Column> columns, final Plan plan, final List<String> warnings,
      final Consumer<Consumer<Object[]>> giver, final Database database, final TemporaryFiles files) {
    final RowStore rows = new RowStore(files, ofAnswer(BuildMemory.configuredCapBytes()));
    giver.accept(rows::add);
    return new PostgreSQLResultSet(columns, plan, warnings).keep(rows, database);
  }

  private PostgreSQLResultSet keep(final RowStore rows, final Database database) {
    rows.finish();
    this.stored = rows;
    this.database = database;
    this.keys = uniqueKeys(columns);
    this.rest = rows.read();
    return this;
  }

  private static BuildMemory ofAnswer(final long capBytes) {
    return new BuildMemory(capBytes, "the answer of a statement", "").goingOn(true);
  }

  /** The answer is read after its statement: from now on it closes its file itself. */
  public PostgreSQLResultSet outliveStatement() {
    if (stored != null)
      stored.outliveStatement();
    return this;
  }

  /** Gives every value of the columns whose type name contains {@code typeName} as {@code change} makes it, when its row is taken. */
  public PostgreSQLResultSet shown(final String typeName, final UnaryOperator<Object> change) {
    for (int i = 0; i < columns.size(); i++)
      if (columns.get(i).typeName().contains(typeName)) {
        if (changed == null)
          changed = new boolean[columns.size()];
        if (keys == null)
          keys = uniqueKeys(columns);
        changed[i] = true;
        shown = change;
      }
    return this;
  }

  @Override
  public boolean hasNext() {
    return stored == null ? super.hasNext() : rest != null && rest.hasNext();
  }

  @Override
  public Result next() {
    if (stored == null) {
      final Result row = super.next();
      if (changed != null)
        for (int i = 0; i < changed.length; i++)
          if (changed[i])
            ((ResultInternal) row).setProperty(keys.get(i), shown.apply(row.getProperty(keys.get(i))));
      if (plainValues)
        for (final String name : row.getPropertyNames()) {
          final Object value = row.getProperty(name);
          final Object plain = plain(value);
          if (plain != value)
            ((ResultInternal) row).setProperty(name, plain);
        }
      return row;
    }
    if (!hasNext())
      throw new NoSuchElementException();
    final Object[] values;
    try {
      values = rest.next();
    } catch (final RuntimeException e) {
      // the file cannot be read
      close();
      throw e;
    }
    taken++;
    if (stored.inMemory() == null && !rest.hasNext())
      close();
    return resultOf(values);
  }

  private ResultInternal resultOf(final Object[] stored) {
    final Object[] values = asShown(stored);
    final ResultInternal row = new ResultInternal(database);
    for (int i = 0; i < keys.size(); i++)
      row.setProperty(keys.get(i), plainValues ? plain(values[i]) : values[i]);
    return row;
  }

  /**
   * The value as a caller outside the PostgreSQL protocol gets it: the classes the evaluator computes with are no part of the
   * API. A {@code char(n)} is a string with its spaces, an {@code interval} and a {@code json} value their text, an enum its label,
   * and a {@code jsonb} string, number, boolean or {@code null} the value itself. What a {@code jsonb} object or array holds, and
   * the elements of an array, are plain already, but for the labels of an enum type.
   */
  private static Object plain(final Object value) {
    return switch (value) {
      case PaddedText padded -> padded.toString();
      case PgInterval interval -> interval.toText();
      case Json.Value json -> json.text();
      case EnumValue label -> label.label();
      // the array of an enum type holds its values (fork issue #999)
      case List<?> items when items.stream().anyMatch(x -> x instanceof EnumValue
          || x instanceof List<?> nested && nested.stream().anyMatch(EnumValue.class::isInstance)) ->
          items.stream().map(PostgreSQLResultSet::plain).toList();
      case Jsonb.Scalar scalar -> scalar.value() == JSONObject.NULL ? null : scalar.value();
      case null, default -> value;
    };
  }

  /**
   * For the answer that the language hands to its caller: gives {@link #plain} values from now on, unless the statement came over
   * the PostgreSQL protocol, which writes each value by its type.
   */
  public PostgreSQLResultSet forCaller() {
    this.plainValues = !"postgres".equals(ProtocolContext.get());
    return this;
  }

  /** Gives the values with their classes again, for a reader that needs the types: it sends them on to another server. */
  public PostgreSQLResultSet typed() {
    this.plainValues = false;
    return this;
  }

  /** The values of a row of {@link #block} as {@link #next()} gives them. */
  public Object[] asShown(final Object[] values) {
    if (changed == null)
      return values;
    final Object[] row = values.clone();
    for (int i = 0; i < changed.length; i++)
      if (changed[i])
        row[i] = shown.apply(row[i]);
    return row;
  }

  /**
   * The rows around the row {@code number}, counted from 0, for a cursor, which moves in the answer of a query instead of taking its
   * rows: only {@link #close()} closes the file then.
   */
  public RowStore.Block block(final long number) {
    return stored.block(number);
  }

  @Override
  public void close() {
    super.close();
    rest = null;
    if (stored != null)
      stored.close();
  }

  /** @throws IllegalStateException when the rows were in a file, which is gone */
  @Override
  public void reset() {
    super.reset();
    if (stored == null)
      return;
    rest = readAgain();
    taken = 0;
  }

  private Iterator<Object[]> readAgain() {
    if (rest == null)
      throw new IllegalStateException("The rows of this answer cannot be read again: it is closed, or the last row of its temporary "
          + "file was read");
    return stored.read();
  }

  @Override
  public long countEntries() {
    return stored == null ? super.countEntries() : stored.size();
  }

  @Override
  public long estimateSize() {
    return countEntries();
  }

  @Override
  public long getBrowsed() {
    return stored == null ? super.getBrowsed() : taken;
  }

  @Override
  public InternalResultSet copy() {
    if (stored == null)
      return super.copy();
    final InternalResultSet copy = new InternalResultSet();
    readAgain().forEachRemaining(values -> copy.add(resultOf(values)));
    return copy;
  }

  @Override
  public String toString() {
    return stored == null ? super.toString() : countEntries() + " rows of " + columns;
  }

  /**
   * The warnings of the statement: one sentence for each join that no edge, link or index supports (fork issue #9), the same
   * sentences that the plan lists as {@code WARNING} lines. Empty for a statement that has none.
   */
  public List<String> warnings() {
    return warnings;
  }

  /**
   * The rows an {@code INSERT}, {@code UPDATE} or {@code DELETE} changed, the number in the command tag of PostgreSQL; {@code -1}
   * for the answer of a {@code SELECT}. A write without {@code RETURNING} answers one row with this number in the column
   * {@code count}; with {@code RETURNING} the rows are the returned ones and this is their number.
   */
  public long affectedRows() {
    return affectedRows;
  }

  /** What the statement tells the client beside its answer, as a PostgreSQL {@code NOTICE} does (fork issue #1100). */
  public PostgreSQLResultSet withNotices(final List<String> told) {
    this.notices = List.copyOf(told);
    return this;
  }

  public List<String> notices() {
    return notices;
  }

  public PostgreSQLResultSet withAffectedRows(final long affected) {
    this.affectedRows = affected;
    return this;
  }

  /**
   * The rows the statement itself asks for at most, its {@code LIMIT}, or the rows a {@code FETCH} moved past; 0 when it says none. The
   * HTTP endpoints raise their default row limit to it, so that they do not cut what was asked for.
   */
  @Override
  public int getStatementLimit() {
    return statementLimit;
  }

  /** @param limit as {@link QueryPlan#statementLimit()} gives it, negative for none */
  public PostgreSQLResultSet withStatementLimit(final long limit) {
    this.statementLimit = (int) Math.clamp(limit, 0, Integer.MAX_VALUE);
    return this;
  }

  /**
   * False for the answer of an {@code INSERT}, {@code UPDATE} or {@code DELETE} without {@code RETURNING}: its one row
   * {@code count} only repeats {@link #affectedRows()}, and PostgreSQL answers such a statement with a command tag and no row.
   * True for every other answer.
   */
  public boolean returnsRows() {
    return returnsRows;
  }

  /**
   * Whether the rows are kept in one place until they are taken, and what they hold of the memory is bounded: the answer of a query,
   * but for one over the memory cap that no file could keep.
   */
  public boolean keepsItsRows() {
    return stored != null && !stored.overMemory();
  }

  /** Marks the answer as a write without {@code RETURNING}, see {@link #returnsRows()}. */
  public PostgreSQLResultSet rowless() {
    this.returnsRows = false;
    return this;
  }

  /** True for the answer that a replica rebuilt from what the leader ran for it (fork issue #868). */
  public boolean isForwarded() {
    return forwarded;
  }

  public PostgreSQLResultSet forwarded() {
    this.forwarded = true;
    return this;
  }

  /** The output columns in order: the labels PostgreSQL sends and their PostgreSQL type names. */
  public List<Column> columns() {
    return columns;
  }

  /**
   * The keys of a row for these labels: a label that is already used gets {@code _1}, {@code _2} and so on until it is free.
   */
  public static List<String> uniqueKeys(final List<Column> columns) {
    final List<String> keys = new ArrayList<>(columns.size());
    for (final Column column : columns) {
      String key = column.name();
      int suffix = 0;
      while (keys.contains(key))
        key = column.name() + "_" + (++suffix);
      keys.add(key);
    }
    return keys;
  }
}
