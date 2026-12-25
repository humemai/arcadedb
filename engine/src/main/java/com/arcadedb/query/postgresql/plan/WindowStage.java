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

import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.SortItem;
import com.arcadedb.query.postgresql.eval.Casts;
import com.arcadedb.query.postgresql.eval.Comparison;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The window functions of a {@code SELECT} (fork issue #56): a step between the rows of the {@code FROM} clause ({@code WHERE}
 * applied) and the select list. It reads every input row, computes each window function for each row, and hands on the row with
 * one more value per function, which the select list and {@code ORDER BY} read as a slot after the columns of the input.
 *
 * <p>What it computes is what PostgreSQL computes with the default frame (the rows from the start of the partition to the last
 * peer of the current row; the whole partition when there is no {@code ORDER BY}): {@code row_number}, {@code rank},
 * {@code dense_rank}, {@code lag}, {@code lead}, {@code first_value}, {@code last_value}, and {@code count}, {@code sum},
 * {@code avg}, {@code min}, {@code max} as running aggregates. Two rows are peers when no {@code ORDER BY} key tells them apart.
 * The frame {@code ROWS UNBOUNDED PRECEDING} (also written {@code ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW}) ends at the current
 * row instead of its last peer. {@code DISTINCT} and the aggregates that collect their rows are {@code 0A000}.
 *
 * <p>The rows come out in the order of the last window, by its {@code PARTITION BY} and then its {@code ORDER BY}, as PostgreSQL
 * gives them: SQL does not say this order, but a program that reads a query without an {@code ORDER BY} of its own relies on it.
 * Each window sorts the rows that the one before it gives, and rows that tie keep the order they come in, as in a stable sort.
 * {@link #inOrder} says which window is the last.
 *
 * <p>The rows are kept in memory up to a cap, and over it they are written to temporary files (fork issue #699) and computed one
 * partition at a time ({@link #apply(Iterator, Offsets[], TemporaryFiles, long, boolean)}).
 */
final class WindowStage {
  private static final Set<String> NON_AGGREGATE_FUNCTIONS = Set.of("row_number", "rank", "dense_rank", "lag", "lead",
      "first_value", "last_value", "nth_value", "ntile", "percent_rank", "cume_dist");
  /** The aggregates that collect their rows, which the language does not run over a window. */
  private static final Set<String> LIST_AGGREGATES = Set.of("string_agg", "array_agg", "jsonb_agg", "json_agg",
      "json_object_agg", "jsonb_object_agg");

  /** The functions whose frame PostgreSQL drops, so that their offsets are not even read. */
  private static final Set<String> FRAMELESS_FUNCTIONS = Set.of("row_number", "rank", "dense_rank", "ntile", "percent_rank",
      "cume_dist");

  /** One window function call, typed. */
  record Call(String name, PgType resultType, String resultTypeName, Evaluable[] partition, Evaluable[] orderKeys,
              List<Comparator<Object>> orderings, Evaluable argument, Evaluable offset, Evaluable fallback,
              SelectPlan.AggregateSpec aggregate, Frame frame, Expression.Window over) {
    Call(final String name, final PgType resultType, final String resultTypeName, final Evaluable[] partition,
        final Evaluable[] orderKeys, final List<Comparator<Object>> orderings, final Evaluable argument, final Evaluable offset,
        final Evaluable fallback, final SelectPlan.AggregateSpec aggregate) {
      this(name, resultType, resultTypeName, partition, orderKeys, orderings, argument, offset, fallback, aggregate, null, null);
    }

    /** This call with its {@code OVER} clause, and the frame of it, {@code null} for the default. */
    Call over(final Expression.Window window, final Frame compiled) {
      return new Call(name, resultType, resultTypeName, partition, orderKeys, orderings, argument, offset, fallback, aggregate,
          compiled, window);
    }
  }

  /**
   * The frame clause, typed: {@code null} in a call stands for the default, {@code RANGE UNBOUNDED PRECEDING}. An offset is
   * evaluated once for the statement, as no column of its query may be read in it. Calls over windows of one
   * {@link Expression.Window#identity identity} share its value.
   */
  record Frame(Expression.Window window, Expression.Mode mode, Expression.BoundKind startKind, Evaluable startOffset,
               Expression.BoundKind endKind, Evaluable endOffset, Expression.Exclusion exclusion, boolean descending) {
    /** The default frame, or {@code RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW}: up to the last peer of the row. */
    boolean isDefault() {
      return mode == Expression.Mode.RANGE && startKind == Expression.BoundKind.UNBOUNDED_PRECEDING
          && endKind == Expression.BoundKind.CURRENT_ROW && exclusion == Expression.Exclusion.NO_OTHERS;
    }

    /** {@code ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW}: the rows up to the current one. */
    boolean isRunning() {
      return mode == Expression.Mode.ROWS && startKind == Expression.BoundKind.UNBOUNDED_PRECEDING
          && endKind == Expression.BoundKind.CURRENT_ROW && exclusion == Expression.Exclusion.NO_OTHERS;
    }
  }

  /**
   * The values of the offsets of a frame, {@code null} for a bound with none: a {@code Long} of rows or groups, or a
   * {@code BigDecimal} or {@code Double} of {@code RANGE}, negative when PostgreSQL would refuse it where it compares a key
   * with it.
   */
  record Offsets(Object start, Object end) {
  }

  private static final Offsets NO_OFFSETS = new Offsets(null, null);

  private final int                width;
  private final List<Call>         calls;
  /** The different windows of the calls, in the order they are computed in. */
  private final List<SortedWindow> windows;

  /**
   * @param groupBy the keys of the {@code GROUP BY} of the query, which say with the windows which of them is the last
   * @param keyOf   gives the same for two expressions that are one sort key
   */
  WindowStage(final int width, final List<Call> calls, final List<Expression> groupBy, final Function<Expression, Object> keyOf) {
    this.width = width;
    this.calls = List.copyOf(calls);
    this.windows = inOrder(groupBy, keyOf);
  }

  /**
   * The windows in the order that PostgreSQL computes them in ({@code select_active_windows}). It numbers the expressions of the
   * sort keys as it meets them: those of {@code GROUP BY}, then for each window, those of the {@code WINDOW} clause first, used or
   * not, the keys of its {@code ORDER BY} and of its {@code PARTITION BY}. The window whose first key has the highest number comes
   * first, descending before ascending, and the longer one when one starts with the other, which then needs no sort. So the window
   * that is written first is mostly the last one.
   */
  private List<SortedWindow> inOrder(final List<Expression> groupBy, final Function<Expression, Object> keyOf) {
    final List<SortedWindow> found = new ArrayList<>();
    for (int k = 0; k < calls.size(); k++) {
      final Call call = calls.get(k);
      SortedWindow window = null;
      for (final SortedWindow other : found)
        if (other.isOf(call))
          window = other;
      if (window == null) {
        window = new SortedWindow(call, width + calls.size() + 1, keyOf);
        found.add(window);
      }
      window.members.add(k);
    }
    if (found.size() > 1) {
      final Map<Object, Integer> numbers = new HashMap<>();
      for (final Expression key : groupBy)
        numbers.putIfAbsent(keyOf.apply(key), numbers.size());
      for (final Expression.Window window : calls.getFirst().over().clause())
        number(window, numbers, keyOf);
      for (final SortedWindow window : found)
        number(window.first.over(), numbers, keyOf);
      final Map<SortedWindow, List<SortNumber>> keys = new IdentityHashMap<>();
      for (final SortedWindow window : found)
        keys.put(window, sortNumbers(window.first.over(), numbers, keyOf));
      found.sort((a, b) -> compareSorts(keys.get(a), keys.get(b)));
    }
    return found;
  }

  private static void number(final Expression.Window window, final Map<Object, Integer> numbers,
      final Function<Expression, Object> keyOf) {
    for (final SortItem item : window.orderBy())
      numbers.putIfAbsent(keyOf.apply(item.expression()), numbers.size());
    for (final Expression key : window.partitionBy())
      numbers.putIfAbsent(keyOf.apply(key), numbers.size());
  }

  /** The key of the {@code ORDER BY} of the window that {@code PARTITION BY} has too, which gives it its direction, or -1. */
  private static int orderKeyOf(final Expression partitionKey, final Expression.Window window, final Function<Expression, Object> keyOf) {
    final Object key = keyOf.apply(partitionKey);
    for (int o = 0; o < window.orderBy().size(); o++)
      if (keyOf.apply(window.orderBy().get(o).expression()).equals(key))
        return o;
    return -1;
  }

  /** One key of the sort of a window: the number of its expression, and its direction. */
  private record SortNumber(int expression, boolean descending, boolean nullsFirst) {
    static SortNumber of(final int expression, final SortItem item) {
      final boolean descending = item.direction() == SortItem.Direction.DESC;
      return new SortNumber(expression, descending,
          item.nulls() == SortItem.Nulls.FIRST || descending && item.nulls() != SortItem.Nulls.LAST);
    }
  }

  private static List<SortNumber> sortNumbers(final Expression.Window window, final Map<Object, Integer> numbers,
      final Function<Expression, Object> keyOf) {
    // an expression sorts once, where it is first
    final Map<Integer, SortNumber> keys = new LinkedHashMap<>();
    for (final Expression key : window.partitionBy()) {
      final int number = numbers.get(keyOf.apply(key));
      final int order = orderKeyOf(key, window, keyOf);
      keys.putIfAbsent(number, order < 0 ? new SortNumber(number, false, false) : SortNumber.of(number, window.orderBy().get(order)));
    }
    for (final SortItem item : window.orderBy()) {
      final int number = numbers.get(keyOf.apply(item.expression()));
      keys.putIfAbsent(number, SortNumber.of(number, item));
    }
    return List.copyOf(keys.values());
  }

  private static int compareSorts(final List<SortNumber> a, final List<SortNumber> b) {
    for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
      int order = Integer.compare(b.get(i).expression(), a.get(i).expression());
      if (order == 0)
        order = Boolean.compare(b.get(i).descending(), a.get(i).descending());
      if (order == 0)
        order = Boolean.compare(b.get(i).nullsFirst(), a.get(i).nullsFirst());
      if (order != 0)
        return order;
    }
    return Integer.compare(b.size(), a.size());
  }

  int count() {
    return calls.size();
  }

  // ------------------------------------------------------------------------------------------------ typing

  /**
   * Types a call with an {@code OVER} clause against the columns of the input row; {@code input} compiles over that row,
   * {@code rows} are the columns of the {@code FROM} clause, which a frame offset may not read.
   */
  static Call call(final Expression.FunctionCall call, final ExpressionCompiler input, final RelationScope rows,
      final Parameters parameters) {
    final Call typed = typedCall(call, input);
    if (call.over().frame() == null)
      return typed.over(call.over(), null);
    final ExpressionCompiler offsets = new ExpressionCompiler(rows.frameOffsets(call.over().frame().mode()), parameters);
    try {
      return typed.over(call.over(), frame(call.over(), typed, offsets));
    } catch (final PostgreSQLEvaluationException e) {
      if ("42P10".equals(e.getSqlState()))
        refuseAggregatesInFrame(call.over().frame(), offsets, new ExpressionCompiler(rows, parameters));
      throw e;
    }
  }

  /**
   * A column of the query was read in a frame offset. When a subquery there reads it in an aggregate over columns of this query
   * only, that aggregate is this query's, and PostgreSQL says that first ({@code 42803}). {@code columns} may read them, so the
   * planner gets as far as telling whose the aggregate is. Only the bound that {@code offsets} refuses is asked, as PostgreSQL is
   * done with the start of the frame before it reads the end; any other error there is not the one to report.
   */
  private static void refuseAggregatesInFrame(final Expression.Frame frame, final ExpressionCompiler offsets,
      final ExpressionCompiler columns) {
    final Expression refused = readsAColumn(frame.start(), offsets) ? frame.start().offset() : frame.end().offset();
    if (refused == null)
      return;
    try {
      columns.compile(refused);
    } catch (final PostgreSQLFeatureNotSupportedException e) {
      if (e.getMessage().startsWith(SelectPlanner.OUTER_AGGREGATE))
        throw new PostgreSQLEvaluationException("42803", "aggregate functions are not allowed in window " + frame.mode());
    } catch (final PostgreSQLEvaluationException other) {
      // the caller reports the column that was read
    }
  }

  private static boolean readsAColumn(final Expression.Bound bound, final ExpressionCompiler offsets) {
    if (bound.offset() == null)
      return false;
    try {
      offsets.compile(bound.offset());
      return false;
    } catch (final PostgreSQLEvaluationException e) {
      return "42P10".equals(e.getSqlState());
    }
  }

  private static Frame frame(final Expression.Window over, final Call typed, final ExpressionCompiler input) {
    final Expression.Frame frame = over.frame();
    final Expression.BoundKind start = frame.start().kind();
    final Expression.BoundKind end = frame.end().kind();
    if (start == Expression.BoundKind.UNBOUNDED_FOLLOWING)
      throw new PostgreSQLEvaluationException("42P20", "frame start cannot be UNBOUNDED FOLLOWING");
    if (end == Expression.BoundKind.UNBOUNDED_PRECEDING)
      throw new PostgreSQLEvaluationException("42P20", "frame end cannot be UNBOUNDED PRECEDING");
    if (start == Expression.BoundKind.CURRENT_ROW && end == Expression.BoundKind.PRECEDING)
      throw new PostgreSQLEvaluationException("42P20", "frame starting from current row cannot have preceding rows");
    if (start == Expression.BoundKind.FOLLOWING && end == Expression.BoundKind.PRECEDING)
      throw new PostgreSQLEvaluationException("42P20", "frame starting from following row cannot have preceding rows");
    if (start == Expression.BoundKind.FOLLOWING && end == Expression.BoundKind.CURRENT_ROW)
      throw new PostgreSQLEvaluationException("42P20", "frame starting from following row cannot end with current row");
    final boolean offsets = frame.start().offset() != null || frame.end().offset() != null;
    if (frame.mode() == Expression.Mode.GROUPS && over.orderBy().isEmpty())
      throw new PostgreSQLEvaluationException("42P20", "GROUPS mode requires an ORDER BY clause");
    if (frame.mode() == Expression.Mode.RANGE && offsets) {
      if (typed.orderKeys().length != 1)
        throw new PostgreSQLEvaluationException("42P20", "RANGE with offset PRECEDING/FOLLOWING requires exactly one ORDER BY column");
      if (!typed.orderKeys()[0].type().isNumber())
        throw new PostgreSQLFeatureNotSupportedException("RANGE with an offset over a column of type "
            + typed.orderKeys()[0].type().displayName() + " is not supported", "Order by a number, or use ROWS or GROUPS");
    }
    final PgType key = frame.mode() == Expression.Mode.RANGE && offsets ? typed.orderKeys()[0].type() : null;
    return new Frame(over, frame.mode(), start, offset(frame.start(), frame.mode(), key, input), end,
        offset(frame.end(), frame.mode(), key, input),
        frame.exclusion(), !over.orderBy().isEmpty() && over.orderBy().get(0).direction() == SortItem.Direction.DESC);
  }

  /**
   * The offset of a bound, typed as PostgreSQL types it: {@code ROWS} and {@code GROUPS} assign any number to {@code bigint};
   * {@code RANGE} takes the offset types that have an {@code in_range} function for {@code key}, the type of its {@code ORDER BY}.
   */
  private static Evaluable offset(final Expression.Bound bound, final Expression.Mode mode, final PgType key,
      final ExpressionCompiler input) {
    if (bound.offset() == null)
      return null;
    final Evaluable offset = input.compile(bound.offset());
    final PgType type = offset.type();
    if (mode != Expression.Mode.RANGE) {
      if (type.isInteger())
        return offset;
      if (type == PgType.UNKNOWN)
        return input.coerce(offset, PgType.INT8);
      if (type.isNumber())
        return new Evaluable.Node(PgType.INT8, row -> Casts.cast(offset.eval(row), type, PgType.INT8, null), offset);
      throw new PostgreSQLEvaluationException("42804",
          "argument of " + mode + " must be type bigint, not type " + type.displayName());
    }
    if (type == PgType.UNKNOWN)
      return input.coerce(offset, key.isFloat() ? PgType.FLOAT8 : key);
    final boolean supported = key.isInteger() ? type.isInteger()
        : key == PgType.NUMERIC ? type.isInteger() || type == PgType.NUMERIC : type.isNumber();
    if (!supported)
      throw new PostgreSQLFeatureNotSupportedException("RANGE with offset PRECEDING/FOLLOWING is not supported for column type "
          + key.displayName() + " and offset type " + type.displayName(), "Cast the offset value to an appropriate type");
    return offset;
  }

  private static Call typedCall(final Expression.FunctionCall call, final ExpressionCompiler input) {
    final String name = call.name().get(call.name().size() - 1).value().toLowerCase(java.util.Locale.ROOT);
    final Expression.Window over = call.over();
    if (call.distinct())
      throw new PostgreSQLFeatureNotSupportedException("DISTINCT is not implemented for window functions");
    if (call.filter() != null && NON_AGGREGATE_FUNCTIONS.contains(name))
      throw new PostgreSQLFeatureNotSupportedException("FILTER is not implemented for non-aggregate window functions");
    if (!call.orderBy().isEmpty())
      throw new PostgreSQLFeatureNotSupportedException("aggregate ORDER BY is not implemented for window functions");

    final Evaluable[] partition = new Evaluable[over.partitionBy().size()];
    for (int i = 0; i < partition.length; i++) {
      partition[i] = input.resolveOutput(input.compile(over.partitionBy().get(i)));
      Comparison.requireEquality(partition[i].type());
    }
    final Evaluable[] orderKeys = new Evaluable[over.orderBy().size()];
    final List<Comparator<Object>> orderings = new ArrayList<>();
    for (int i = 0; i < orderKeys.length; i++) {
      final SortItem item = over.orderBy().get(i);
      orderKeys[i] = input.resolveOutput(input.compile(item.expression()));
      Comparison.refuseJsonOrder(orderKeys[i].type());
      if (!Comparison.isComparable(orderKeys[i].type()))
        throw new PostgreSQLFeatureNotSupportedException(
            "ORDER BY a value of type " + orderKeys[i].type().displayName() + " is not supported");
      final Boolean nullsFirst = item.nulls() == SortItem.Nulls.FIRST ? Boolean.TRUE
          : item.nulls() == SortItem.Nulls.LAST ? Boolean.FALSE : null;
      orderings.add(Comparison.ordering(orderKeys[i].type(), item.direction() == SortItem.Direction.DESC, nullsFirst));
    }

    switch (name) {
    case "row_number":
    case "rank":
    case "dense_rank":
      if (call.star() || !call.args().isEmpty())
        throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
      return new Call(name, PgType.INT8, PgType.INT8.typeName(), partition, orderKeys, orderings, null, null, null, null);
    case "lag":
    case "lead": {
      if (call.star() || call.args().isEmpty() || call.args().size() > 3)
        throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
      final Evaluable[] args = arguments(call, input);
      // PostgreSQL picks the signature, then the type of the values, and reads the literals after both
      if (args.length > 1 && !isInteger4(args[1]))
        throw PostgreSQLEvaluationException.noFunction(name, args);
      PgType type = null;
      if (args.length > 2) {
        type = input.compatibleType(args[0], args[2]);
        if (type == null)
          throw PostgreSQLEvaluationException.noCommonTypeFunction(name, args);
      }
      final Evaluable argument = type == null ? elementArgument(call, args[0], input) : input.asCompatible(args[0], type, args[2]);
      final Evaluable offset = args.length > 1 ? input.coerce(args[1], PgType.INT4) : null;
      final Evaluable fallback = type == null ? null : input.asCompatible(args[2], type, args[0]);
      return new Call(name, argument.type(), argument.typeName(), partition, orderKeys, orderings, argument, offset, fallback, null);
    }
    case "first_value":
    case "last_value": {
      if (call.star() || call.args().size() != 1)
        throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
      final Evaluable argument = elementArgument(call, input.compile(call.args().get(0)), input);
      return new Call(name, argument.type(), argument.typeName(), partition, orderKeys, orderings, argument, null, null, null);
    }
    case "nth_value": {
      if (call.star() || call.args().size() != 2)
        throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
      final Evaluable[] args = arguments(call, input);
      if (!isInteger4(args[1]))
        throw PostgreSQLEvaluationException.noFunction(name, args);
      final Evaluable argument = elementArgument(call, args[0], input);
      return new Call(name, argument.type(), argument.typeName(), partition, orderKeys, orderings, argument,
          input.coerce(args[1], PgType.INT4), null, null);
    }
    case "ntile": {
      if (call.star() || call.args().size() != 1)
        throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
      final Evaluable[] args = arguments(call, input);
      if (!isInteger4(args[0]))
        throw PostgreSQLEvaluationException.noFunction(name, args);
      return new Call(name, PgType.INT4, PgType.INT4.typeName(), partition, orderKeys, orderings, null,
          input.coerce(args[0], PgType.INT4), null, null);
    }
    case "percent_rank":
    case "cume_dist":
      if (call.star() || !call.args().isEmpty())
        throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
      return new Call(name, PgType.FLOAT8, PgType.FLOAT8.typeName(), partition, orderKeys, orderings, null, null, null, null);
    case "count":
    case "sum":
    case "avg":
    case "min":
    case "max": {
      final SelectPlan.AggregateSpec spec = SelectPlanner.aggregateSpec(call, input);
      return new Call(name, spec.resultType(), spec.resultTypeName(), partition, orderKeys, orderings, null, null, null,
          spec);
    }
    default:
      if (LIST_AGGREGATES.contains(name))
        throw new PostgreSQLFeatureNotSupportedException("The window function " + name + " is not supported");
      throw PostgreSQLEvaluationException.noFunction(name, input.argumentTypes(call));
    }
  }

  private static Evaluable[] arguments(final Expression.FunctionCall call, final ExpressionCompiler input) {
    final Evaluable[] arguments = new Evaluable[call.args().size()];
    for (int i = 0; i < arguments.length; i++)
      arguments[i] = input.compile(call.args().get(i));
    return arguments;
  }

  /** Whether a parameter of type {@code integer} takes the argument: {@code smallint}, {@code integer} or an untyped one. */
  private static boolean isInteger4(final Evaluable argument) {
    final PgType type = argument.type();
    return type == PgType.INT2 || type == PgType.INT4 || type == PgType.UNKNOWN;
  }

  /**
   * The first argument of the call, which is an {@code anyelement} parameter, whose type a literal or a parameter with no type does
   * not say. A bound {@code NULL} is taken: the type that the client gave it is lost on the way here, and the answer is
   * {@code NULL} for any type.
   */
  private static Evaluable elementArgument(final Expression.FunctionCall call, final Evaluable argument,
      final ExpressionCompiler input) {
    final boolean boundNull = call.args().get(0) instanceof Expression.ParameterRef
        && argument instanceof Evaluable.Constant bound && bound.value() == null && bound.parameter() == null;
    if (argument.type() == PgType.UNKNOWN && argument instanceof Evaluable.Constant && !boundNull)
      throw PostgreSQLEvaluationException.mismatch("could not determine polymorphic type because input has type unknown");
    return input.resolveOutput(argument);
  }

  // ------------------------------------------------------------------------------------------------ running

  /**
   * The values of the frame offsets of each call, read once for the statement: before any input row, and also when there is
   * none, as PostgreSQL reads them when the scan starts.
   */
  Offsets[] readOffsets() {
    final Map<Object, Offsets> shared = new HashMap<>();
    final Offsets[] offsets = new Offsets[calls.size()];
    for (int k = 0; k < calls.size(); k++) {
      final Frame frame = calls.get(k).frame();
      offsets[k] = frame == null || FRAMELESS_FUNCTIONS.contains(calls.get(k).name()) ? NO_OFFSETS
          : shared.computeIfAbsent(Objects.requireNonNullElse(frame.window().identity(), frame.window()),
              ignored -> offsets(frame));
    }
    return offsets;
  }

  /** The input rows, each with the value of every window function after the columns it had; {@code offsets} of {@link #readOffsets}. */
  List<Object[]> apply(final Iterator<Object[]> rows, final Offsets[] offsets) {
    final List<Object[]> input = new ArrayList<>();
    while (rows.hasNext())
      input.add(rows.next());
    return apply(input, offsets);
  }

  private List<Object[]> apply(final List<Object[]> input, final Offsets[] offsets) {
    List<Object[]> out = new ArrayList<>(input.size());
    for (final Object[] row : input)
      out.add(Arrays.copyOf(row, width + calls.size()));
    for (final SortedWindow window : windows)
      out = compute(window, offsets, out);
    return out;
  }

  // ------------------------------------------------------------------------------------------------ over the memory cap

  /**
   * The rows of {@link #apply(Iterator, Offsets[])}, in the same order, for an input that can be over the memory cap (fork issue
   * #699). While the input fits, nothing else is done. Else it goes to a file, and for each different window the rows are sorted
   * by its partition and its {@code ORDER BY} ({@link ExternalSort}), get the values of its calls, and go to the sort of the next
   * window. A window whose calls all need only the rows before the current one is computed as the rows come
   * ({@link RunningWindow}); any other one keeps one partition at a time in memory ({@link PartitionWindow}). The files are closed
   * at the end of the query that this stage belongs to.
   *
   * @param goesOn whether the rows are for the answer of the statement, which goes on in memory where it cannot write
   */
  Iterator<Object[]> apply(final Iterator<Object[]> rows, final Offsets[] offsets, final TemporaryFiles files, final long capBytes,
      final boolean goesOn) {
    final int number = width + calls.size();
    Iterator<Object[]> out;
    // rows that come from files can be more than the memory holds, so then a partition has its limit in the answer too
    rows.hasNext();
    final Limits limits = new Limits(files, capBytes, goesOn,
        goesOn && !(rows instanceof SelectPlan.GroupsOfFiles) && files.capOfWrittenRows() == 0);
    // the keys are computed when the input has ended, as they are in memory
    try (final RowStore input = new RowStore(files, limits.newMemory(), false)) {
      while (rows.hasNext())
        input.add(rows.next());
      input.finish();
      if (input.inMemory() != null)
        return apply(input.inMemory(), offsets).iterator();

      out = computed(windows.getFirst(), StatementGuard.over(input.read()), offsets, limits);
    }
    for (final SortedWindow window : windows.subList(1, windows.size()))
      out = computed(window, out, offsets, limits);
    final Iterator<Object[]> computed = out;
    return new Iterator<>() {
      @Override
      public boolean hasNext() {
        return computed.hasNext();
      }

      @Override
      public Object[] next() {
        // without the keys of the last window
        return Arrays.copyOf(computed.next(), number);
      }
    };
  }

  /**
   * What one run of the stage may keep in memory.
   *
   * @param goesOn           whether its stores and sorts go on in memory where they cannot write
   * @param partitionsGoOn   whether a partition, and what a {@code lag} spans, has no limit
   */
  private record Limits(TemporaryFiles files, long capBytes, boolean goesOn, boolean partitionsGoOn) {
    ExternalSort newSort(final Comparator<Object[]> order) {
      return new ExternalSort(files, newMemory(), order, Long.MAX_VALUE, false);
    }

    BuildMemory newMemory() {
      return new BuildMemory(capBytes, "a window function", "a window function writes to temporary files only when "
          + "arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values of its rows, "
          + "and one row fits; narrow the query with a WHERE condition, or raise the cap with the JVM property "
          + BuildMemory.CAP_PROPERTY + " (MiB)").goingOn(goesOn);
    }

    /**
     * What the rows of one partition are charged to: the limit of an answer, as they are all needed at one time, and without files
     * the input of a window has no limit.
     */
    BuildMemory partitionMemory() {
      return BuildMemory.ofAnswer(capBytes, "one partition of a window function", "the rows of a partition are kept in memory, "
          + "unless every function over the window is row_number, rank, dense_rank, lag with a constant offset of 0 or more, or an "
          + "aggregate with the default frame or ROWS UNBOUNDED PRECEDING, and no key of PARTITION BY is jsonb, jsonpath, "
          + "bytea, a vector, or an array; "
          + "use a PARTITION BY with smaller partitions, narrow the query with a WHERE "
          + "condition, or raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)").goingOn(partitionsGoOn);
    }

    BuildMemory lagMemory() {
      return BuildMemory.ofAnswer(capBytes, "the offset of a lag function", "the rows that it spans are kept in memory; use a "
          + "smaller offset, narrow the query with a WHERE condition, or raise the cap with the JVM property "
          + BuildMemory.CAP_PROPERTY + " (MiB)").goingOn(partitionsGoOn);
    }
  }

  private Iterator<Object[]> computed(final SortedWindow window, final Iterator<Object[]> rows, final Offsets[] offsets,
      final Limits limits) {
    final ExternalSort sort = limits.newSort(window);
    for (long i = 0; rows.hasNext(); i++) {
      final Object[] row = window.withKeys(rows.next());
      row[window.at - 1] = i;
      sort.add(row);
    }
    return window.runs() ? new RunningWindow(window, sort.rows(), limits)
        : new PartitionWindow(window, sort.rows(), offsets, limits.partitionMemory());
  }

  /**
   * The calls over one window, or over windows that differ only in their frame, and the order its rows are sorted in. A row then
   * holds the columns of the input, the values of all calls, its number among the rows this window is given, the hash of its
   * partition, and the values of the keys of {@code PARTITION BY} and {@code ORDER BY}. The hash comes after the keys that have an
   * order: a type with none, such as {@code jsonb}, can be a key of {@code PARTITION BY}, and then the rows of two partitions with
   * one hash are sorted together.
   */
  private final class SortedWindow implements Comparator<Object[]> {
    private final Call          first;
    /** Where the keys are in a row, after its number: the hash, those of {@code PARTITION BY}, then those of {@code ORDER BY}. */
    private final int           at;
    /** The numbers of the calls. */
    private final List<Integer> members = new ArrayList<>();
    /** The order of each key of {@code PARTITION BY}, {@code null} for one whose type has none. */
    private final List<Comparator<Object>> partitionOrder = new ArrayList<>();

    SortedWindow(final Call first, final int at, final Function<Expression, Object> keyOf) {
      this.first = first;
      this.at = at;
      for (int p = 0; p < first.partition().length; p++) {
        final PgType type = first.partition()[p].type();
        final int order = orderKeyOf(first.over().partitionBy().get(p), first.over(), keyOf);
        partitionOrder.add(!Comparison.isComparable(type) ? null
            : order < 0 ? Comparison.ordering(type, false, null) : first.orderings().get(order));
      }
    }

    boolean isOf(final Call call) {
      return first.over().partitionBy().equals(call.over().partitionBy()) && first.over().orderBy().equals(call.over().orderBy());
    }

    /** Whether each value is known from the rows up to the last peer of the current one, with no more than a few of them kept. */
    boolean runs() {
      return !partitionOrder.contains(null) && members.stream().allMatch(k -> isRunning(calls.get(k)));
    }

    /** A copy of the row with the keys of this window in the place of those it had. */
    Object[] withKeys(final Object[] row) {
      final int order = at + 1 + first.partition().length;
      final Object[] out = Arrays.copyOf(row, order + first.orderKeys().length);
      for (int p = 0; p < first.partition().length; p++)
        out[at + 1 + p] = first.partition()[p].eval(row);
      for (int o = 0; o < first.orderKeys().length; o++)
        out[order + o] = first.orderKeys()[o].eval(row);
      out[at] = partitionOf(out).hashCode();
      return out;
    }

    /** What the rows of one partition have in common. */
    List<Object> partitionOf(final Object[] row) {
      return SelectPlan.distinctKey(Arrays.copyOfRange(row, at + 1, at + 1 + first.partition().length), first.partition().length);
    }

    Object[] orderValues(final Object[] row) {
      return Arrays.copyOfRange(row, at + 1 + first.partition().length, row.length);
    }

    int comparePartitions(final Object[] a, final Object[] b) {
      final int result = comparePartitionKeys(a, b, at + 1);
      return result != 0 ? result : Integer.compare((Integer) a[at], (Integer) b[at]);
    }

    /** The order of the keys of {@code PARTITION BY} whose type has one; they start at {@code from}. */
    int comparePartitionKeys(final Object[] a, final Object[] b, final int from) {
      int result = 0;
      for (int p = 0; result == 0 && p < partitionOrder.size(); p++)
        if (partitionOrder.get(p) != null)
          result = partitionOrder.get(p).compare(a[from + p], b[from + p]);
      return result;
    }

    int comparePeers(final Object[] a, final Object[] b) {
      final int order = at + 1 + first.partition().length;
      int result = 0;
      for (int o = 0; result == 0 && o < first.orderings().size(); o++)
        result = first.orderings().get(o).compare(a[order + o], b[order + o]);
      return result;
    }

    @Override
    public int compare(final Object[] a, final Object[] b) {
      int result = comparePartitions(a, b);
      if (result == 0)
        result = comparePeers(a, b);
      // rows that tie come in the order in which the window before this one gave them
      return result != 0 ? result : Long.compare((Long) a[at - 1], (Long) b[at - 1]);
    }
  }

  private static boolean isRunning(final Call call) {
    return switch (call.name()) {
      case "row_number", "rank", "dense_rank" -> true;
      case "lag" -> call.offset() == null
          || call.offset() instanceof Evaluable.Constant offset && offset.value() instanceof Number n && n.longValue() >= 0;
      default -> call.aggregate() != null && (call.frame() == null || call.frame().isDefault() || call.frame().isRunning());
    };
  }

  /** The sorted rows of a window with the values of its calls. */
  private abstract static class ComputedRows implements Iterator<Object[]> {
    final SortedWindow         window;
    private final Iterator<Object[]> sorted;
    /** The rows that have their values. */
    Iterator<Object[]>         ready = Collections.emptyIterator();
    private Object[]           previous;
    private boolean            ended;

    ComputedRows(final SortedWindow window, final Iterator<Object[]> sorted) {
      this.window = window;
      this.sorted = sorted;
    }

    /** Takes the next row; {@code previous} is the one before it, {@code null} for the first. */
    abstract void take(Object[] previous, Object[] row);

    /** Makes the rows that are held {@link #ready}. */
    abstract void complete();

    @Override
    public boolean hasNext() {
      while (!ready.hasNext()) {
        // it is done, and would keep the rows of a partition while those of the next one are taken
        ready = Collections.emptyIterator();
        if (ended)
          return false;
        if (sorted.hasNext()) {
          final Object[] row = sorted.next();
          take(previous, row);
          previous = row;
        } else {
          ended = true;
          previous = null;
          complete();
        }
      }
      return true;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      return ready.next();
    }
  }

  /** Any window: the rows of one partition are in memory at one time. */
  private final class PartitionWindow extends ComputedRows {
    private final Offsets[]   offsets;
    private final BuildMemory memory;
    private List<Object[]>    held = new ArrayList<>();

    PartitionWindow(final SortedWindow window, final Iterator<Object[]> sorted, final Offsets[] offsets,
        final BuildMemory memory) {
      super(window, sorted);
      this.offsets = offsets;
      this.memory = memory;
    }

    @Override
    void take(final Object[] previous, final Object[] row) {
      if (previous != null && window.comparePartitions(previous, row) != 0)
        complete();
      memory.charge(row);
      held.add(row);
    }

    @Override
    void complete() {
      final List<Object[]> rows = held;
      held = new ArrayList<>();
      memory.releaseTo(0);
      // more than one partition when their keys have one hash and no order
      final Map<List<Object>, List<Integer>> partitions = new LinkedHashMap<>();
      final Object[][] orderValues = new Object[rows.size()][];
      for (int i = 0; i < orderValues.length; i++) {
        partitions.computeIfAbsent(window.partitionOf(rows.get(i)), ignored -> new ArrayList<>()).add(i);
        orderValues[i] = window.orderValues(rows.get(i));
      }
      for (final int k : window.members) {
        refuseNegativeRange(offsets[k], orderValues);
        for (final List<Integer> members : partitions.values())
          computePartition(calls.get(k), offsets[k], members.toArray(new Integer[0]), orderValues, rows, rows, width + k);
      }
      if (partitions.size() > 1) {
        final List<Object[]> together = new ArrayList<>(rows.size());
        for (final List<Integer> members : partitions.values())
          for (final int member : members)
            together.add(rows.get(member));
        ready = together.iterator();
      } else
        ready = rows.iterator();
    }
  }

  /**
   * A window whose calls need only the rows before the current one ({@link SortedWindow#runs()}): the rows are given as they come.
   * An aggregate with the default frame has its value at the last peer of a row, so the peers wait, in a file when they do not
   * fit; {@code lag} keeps as many rows as its offset.
   */
  private final class RunningWindow extends ComputedRows {
    private final Limits         limits;
    private final BuildMemory    behindMemory;
    /** By the place of the call in the members of the window: the columns of the input of the rows before, for {@code lag}. */
    private final List<ArrayDeque<Object[]>>     behind       = new ArrayList<>();
    /** The rows of the {@code lag} with the largest offset, which are charged: those of the others are among them. */
    private final ArrayDeque<Object[]>           charged      = new ArrayDeque<>();
    /** The largest offset of a {@code lag}, 0 without one. */
    private long                                 mostBehind;
    /** By the same place: the state of an aggregate. */
    private final SelectPlan.Accumulator[]       accumulators = new SelectPlan.Accumulator[window.members.size()];
    /** Whether a call has the value of the last peer. */
    private final boolean        waits;
    private RowStore             peers;
    private long                 position;
    private long                 firstPeer;
    private long                 groups;

    RunningWindow(final SortedWindow window, final Iterator<Object[]> sorted, final Limits limits) {
      super(window, sorted);
      this.limits = limits;
      this.behindMemory = limits.lagMemory();
      this.waits = window.members.stream().anyMatch(k -> waits(calls.get(k)));
      for (int i = 0; i < accumulators.length; i++) {
        behind.add(new ArrayDeque<>());
        final Call call = calls.get(window.members.get(i));
        if (call.name().equals("lag"))
          mostBehind = Math.max(mostBehind, offsetOf(call));
      }
    }

    /** The offset of a {@code lag} that {@link #isRunning} accepts, a constant. */
    private static long offsetOf(final Call call) {
      return call.offset() == null ? 1 : ((Number) call.offset().eval(null)).longValue();
    }

    private static boolean waits(final Call call) {
      return call.aggregate() != null && (call.frame() == null || !call.frame().isRunning());
    }

    @Override
    void take(final Object[] previous, final Object[] row) {
      final boolean newPartition = previous == null || window.comparePartitions(previous, row) != 0;
      final boolean newPeers = newPartition || window.comparePeers(previous, row) != 0;
      if (newPeers)
        complete();
      if (newPartition) {
        position = 0;
        groups = 0;
        behindMemory.releaseTo(0);
        behind.forEach(ArrayDeque::clear);
        charged.clear();
        for (int i = 0; i < accumulators.length; i++)
          if (calls.get(window.members.get(i)).aggregate() != null)
            accumulators[i] = SelectPlan.Accumulator.create(calls.get(window.members.get(i)).aggregate(), null);
      }
      if (newPeers) {
        firstPeer = position;
        groups++;
      }
      position++;
      // without the values of the calls, which would stay in memory with it and which no lag reads
      final Object[] input = mostBehind > 0 ? Arrays.copyOf(row, width) : null;
      if (input != null) {
        if (charged.size() == mostBehind)
          behindMemory.release(charged.removeFirst());
        behindMemory.charge(input);
        charged.addLast(input);
      }
      for (int i = 0; i < accumulators.length; i++) {
        final int k = window.members.get(i);
        final Call call = calls.get(k);
        switch (call.name()) {
        case "row_number" -> row[width + k] = position;
        case "rank" -> row[width + k] = firstPeer + 1;
        case "dense_rank" -> row[width + k] = groups;
        case "lag" -> row[width + k] = lag(call, behind.get(i), row, input);
        default -> {
          accumulators[i].addRow(call.aggregate(), row, null);
          if (!waits(call))
            row[width + k] = accumulators[i].result();
        }
        }
      }
      if (waits) {
        if (peers == null)
          peers = new RowStore(limits.files(), limits.newMemory(), false);
        peers.add(row);
      } else
        ready = Collections.singletonList(row).iterator();
    }

    private Object lag(final Call call, final ArrayDeque<Object[]> before, final Object[] row, final Object[] input) {
      final long offset = offsetOf(call);
      if (offset == 0)
        return call.argument().eval(row);
      Object value = null;
      if (before.size() == offset)
        value = call.argument().eval(before.removeFirst());
      else if (call.fallback() != null)
        value = call.fallback().eval(row);
      before.addLast(input);
      return value;
    }

    /** The peers get the values that the aggregates have now. */
    @Override
    void complete() {
      if (peers == null)
        return;
      final RowStore complete = peers;
      peers = null;
      complete.finish();
      final Object[] results = new Object[accumulators.length];
      for (int i = 0; i < results.length; i++)
        if (waits(calls.get(window.members.get(i))))
          results[i] = accumulators[i].result();
      final Iterator<Object[]> rows = complete.read();
      ready = new Iterator<>() {
        @Override
        public boolean hasNext() {
          if (rows.hasNext())
            return true;
          complete.close();
          return false;
        }

        @Override
        public Object[] next() {
          final Object[] row = rows.next();
          for (int i = 0; i < results.length; i++)
            if (waits(calls.get(window.members.get(i))))
              row[width + window.members.get(i)] = results[i];
          return row;
        }
      };
    }
  }

  private static int compareOrder(final Call call, final Object[] a, final Object[] b) {
    for (int i = 0; i < a.length; i++) {
      final int order = call.orderings().get(i).compare(a[i], b[i]);
      if (order != 0)
        return order;
    }
    return 0;
  }

  /** The rows of one partition in memory: the values of its keys, their hash, and the numbers of its rows. */
  private record Partition(Object[] key, int hash, List<Integer> members) {
    int firstRow() {
      return members.getFirst();
    }
  }

  /** Computes the calls of a window for all rows, and gives the rows in the order of the window. */
  private List<Object[]> compute(final SortedWindow window, final Offsets[] offsets, final List<Object[]> input) {
    final Call first = window.first;
    final int n = input.size();
    final Map<List<Object>, Partition> partitions = new LinkedHashMap<>();
    final Object[][] orderValues = new Object[n][];
    for (int i = 0; i < n; i++) {
      final Object[] row = input.get(i);
      final Object[] key = new Object[first.partition().length];
      for (int p = 0; p < key.length; p++)
        key[p] = first.partition()[p].eval(row);
      partitions.computeIfAbsent(SelectPlan.distinctKey(key, key.length),
          distinct -> new Partition(key, distinct.hashCode(), new ArrayList<>())).members().add(i);
      final Object[] order = new Object[first.orderKeys().length];
      for (int o = 0; o < order.length; o++)
        order[o] = first.orderKeys()[o].eval(row);
      orderValues[i] = order;
    }
    for (final int k : window.members)
      refuseNegativeRange(offsets[k], orderValues);

    // the partitions are found by their hash, so only one key of each is sorted
    final List<Partition> sorted = new ArrayList<>(partitions.values());
    if (first.orderKeys().length > 0)
      for (final Partition partition : sorted)
        partition.members().sort(StatementGuard.over((a, b) -> compareOrder(first, orderValues[a], orderValues[b])));
    sorted.sort(StatementGuard.over((a, b) -> {
      int order = window.comparePartitionKeys(a.key(), b.key(), 0);
      if (order == 0)
        order = Integer.compare(a.hash(), b.hash());
      // two keys with no order and one hash: as the sort of a file has them
      if (order == 0)
        order = compareOrder(first, orderValues[a.firstRow()], orderValues[b.firstRow()]);
      return order != 0 ? order : Integer.compare(a.firstRow(), b.firstRow());
    }));
    final List<Object[]> out = new ArrayList<>(n);
    for (final Partition partition : sorted) {
      final Integer[] rows = partition.members().toArray(new Integer[0]);
      for (final int k : window.members)
        computePartition(calls.get(k), offsets[k], rows, orderValues, input, input, width + k);
      for (final Integer row : rows)
        out.add(input.get(row));
    }
    return out;
  }

  /** PostgreSQL refuses a negative RANGE offset in the function that compares a key with it, so only where there is a key. */
  private static void refuseNegativeRange(final Offsets offsets, final Object[][] orderValues) {
    if ((isNegativeRange(offsets.start()) || isNegativeRange(offsets.end()))
        && Arrays.stream(orderValues).anyMatch(order -> order[0] != null))
      throw new PostgreSQLEvaluationException("22013", "invalid preceding or following size in window function");
  }

  /**
   * Computes one call over one partition.
   *
   * @param rows        the numbers of the rows of the partition in {@code input} and {@code out}, in the order of the window
   * @param orderValues the values of the {@code ORDER BY} keys of each row, by the same numbers
   */
  private static void computePartition(final Call call, final Offsets offsets, final Integer[] rows, final Object[][] orderValues,
      final List<Object[]> input, final List<Object[]> out, final int slot) {
    final int m = rows.length;
    final StatementGuard guard = StatementGuard.current();

    // the peer groups: the first and the last position of the group of each position, and the number of the group
    final int[] first = new int[m];
    final int[] last = new int[m];
    final int[] group = new int[m];
    final List<int[]> bounds = new ArrayList<>();
    int start = 0;
    int groups = 0;
    for (int p = 1; p <= m; p++)
      if (p == m || (call.orderKeys().length > 0 && compareOrder(call, orderValues[rows[p - 1]], orderValues[rows[p]]) != 0)) {
        for (int q = start; q < p; q++) {
          first[q] = start;
          last[q] = p - 1;
          group[q] = groups;
        }
        bounds.add(new int[] { start, p - 1 });
        groups++;
        start = p;
      }

    final Frame frame = call.frame();
    final boolean running = frame != null && frame.isRunning();
    // ROWS UNBOUNDED PRECEDING: the rows up to the current one, whatever its peers are
    final int[] frameEnd = running ? new int[m] : last;
    if (running)
      for (int q = 0; q < m; q++)
        frameEnd[q] = q;
    final Object[] keys = frame != null && frame.mode() == Expression.Mode.RANGE
        && (offsets.start() != null || offsets.end() != null) ? rangeKeys(rows, orderValues) : null;

    switch (call.name()) {
    case "row_number":
      for (int p = 0; p < m; p++)
        out.get(rows[p])[slot] = (long) p + 1;
      break;
    case "rank":
      for (int p = 0; p < m; p++)
        out.get(rows[p])[slot] = (long) first[p] + 1;
      break;
    case "dense_rank":
      for (int p = 0; p < m; p++)
        out.get(rows[p])[slot] = (long) group[p] + 1;
      break;
    case "percent_rank":
      for (int p = 0; p < m; p++)
        out.get(rows[p])[slot] = m <= 1 ? 0.0d : (double) first[p] / (double) (m - 1);
      break;
    case "cume_dist":
      for (int p = 0; p < m; p++)
        out.get(rows[p])[slot] = (double) (last[p] + 1) / (double) m;
      break;
    case "ntile": {
      final Object buckets = call.offset().eval(input.get(rows[0]));
      if (buckets == null) {
        for (int p = 0; p < m; p++)
          out.get(rows[p])[slot] = null;
        break;
      }
      final long count = ((Number) buckets).longValue();
      if (count <= 0)
        throw new PostgreSQLEvaluationException("22014", "argument of ntile must be greater than zero");
      // the first (m mod count) buckets get one row more
      final long base = m / count;
      final long extra = m % count;
      for (int p = 0; p < m; p++) {
        final long bigRows = extra * (base + 1);
        final long bucket = p < bigRows ? p / (base + 1) : extra + (p - bigRows) / Math.max(base, 1);
        out.get(rows[p])[slot] = (int) (bucket + 1);
      }
      break;
    }
    case "lag":
    case "lead": {
      final int direction = call.name().equals("lag") ? -1 : 1;
      for (int p = 0; p < m; p++) {
        final Object[] current = input.get(rows[p]);
        final Object offset = call.offset() == null ? (Object) 1L : call.offset().eval(current);
        Object value = null;
        if (offset != null) {
          final long target = p + direction * ((Number) offset).longValue();
          if (target >= 0 && target < m)
            value = call.argument().eval(input.get(rows[(int) target]));
          else if (call.fallback() != null)
            value = call.fallback().eval(current);
        }
        out.get(rows[p])[slot] = value;
      }
      break;
    }
    case "first_value":
    case "last_value":
    case "nth_value": {
      for (int p = 0; p < m; p++) {
        final int[] range = frameOf(frame, offsets, p, m, first, last, group, bounds, keys);
        Object value = null;
        if (call.name().equals("nth_value")) {
          final Object at = call.offset().eval(input.get(rows[p]));
          if (at == null) {
            out.get(rows[p])[slot] = null;
            continue;
          }
          final long wanted = ((Number) at).longValue();
          if (wanted <= 0)
            throw new PostgreSQLEvaluationException("22016", "argument of nth_value must be greater than zero");
          long seen = 0;
          for (int q = range[0]; q <= range[1]; q++) {
            guard.tick();
            if (!excluded(frame, p, q, first, last) && ++seen == wanted) {
              value = call.argument().eval(input.get(rows[q]));
              break;
            }
          }
        } else if (call.name().equals("first_value")) {
          for (int q = range[0]; q <= range[1]; q++) {
            guard.tick();
            if (!excluded(frame, p, q, first, last)) {
              value = call.argument().eval(input.get(rows[q]));
              break;
            }
          }
        } else
          for (int q = range[1]; q >= range[0]; q--) {
            guard.tick();
            if (!excluded(frame, p, q, first, last)) {
              value = call.argument().eval(input.get(rows[q]));
              break;
            }
          }
        out.get(rows[p])[slot] = value;
      }
      break;
    }
    default: {
      if (frame == null || frame.isDefault() || running) {
        // an aggregate over the rows from the start of the partition to the last peer of the current row (or to the current one)
        final SelectPlan.Accumulator accumulator = SelectPlan.Accumulator.create(call.aggregate(), null);
        int p = 0;
        while (p < m) {
          final int end = frameEnd[p];
          for (int q = p; q <= end; q++) {
            guard.tick();
            accumulator.addRow(call.aggregate(), input.get(rows[q]), null);
          }
          final Object result = accumulator.result();
          for (int q = p; q <= end; q++)
            out.get(rows[q])[slot] = result;
          p = end + 1;
        }
      } else
        // any other frame: the aggregate of the rows of the frame of each row
        for (int p = 0; p < m; p++) {
          final int[] range = frameOf(frame, offsets, p, m, first, last, group, bounds, keys);
          final SelectPlan.Accumulator accumulator = SelectPlan.Accumulator.create(call.aggregate(), null);
          for (int q = range[0]; q <= range[1]; q++) {
            guard.tick();
            if (!excluded(frame, p, q, first, last))
              accumulator.addRow(call.aggregate(), input.get(rows[q]), null);
          }
          out.get(rows[p])[slot] = accumulator.result();
        }
      break;
    }
    }
  }

  /** Whether the position {@code q} of the frame of {@code p} is left out by its {@code EXCLUDE}. */
  private static boolean excluded(final Frame frame, final int p, final int q, final int[] first, final int[] last) {
    if (frame == null)
      return false;
    return switch (frame.exclusion()) {
      case NO_OTHERS -> false;
      case CURRENT_ROW -> q == p;
      case GROUP -> q >= first[p] && q <= last[p];
      case TIES -> q != p && q >= first[p] && q <= last[p];
    };
  }

  /** The first and the last position of the frame of the position {@code p}, the last before the first for an empty frame. */
  private static int[] frameOf(final Frame frame, final Offsets offsets, final int p, final int m, final int[] first,
      final int[] last, final int[] group, final List<int[]> bounds, final Object[] keys) {
    if (frame == null || frame.isDefault())
      return new int[] { 0, last[p] };
    // no partition has more than m rows or groups, so a larger offset means the same as m, and the sums below cannot overflow
    final long startOffset = offsets.start() instanceof Long n ? Math.min(m, n) : 0;
    final long endOffset = offsets.end() instanceof Long n ? Math.min(m, n) : 0;
    long lo;
    long hi;
    switch (frame.mode()) {
    case ROWS -> {
      lo = switch (frame.startKind()) {
        case UNBOUNDED_PRECEDING -> 0;
        case PRECEDING -> Math.max(0, p - startOffset);
        case CURRENT_ROW -> p;
        case FOLLOWING -> Math.min((long) m, p + startOffset);
        case UNBOUNDED_FOLLOWING -> m;
      };
      hi = switch (frame.endKind()) {
        case UNBOUNDED_FOLLOWING -> m - 1;
        case FOLLOWING -> Math.min(m - 1L, p + endOffset);
        case CURRENT_ROW -> p;
        case PRECEDING -> p - endOffset;
        case UNBOUNDED_PRECEDING -> -1;
      };
    }
    case GROUPS -> {
      final int groups = bounds.size();
      lo = switch (frame.startKind()) {
        case UNBOUNDED_PRECEDING -> 0;
        case PRECEDING -> group[p] - startOffset < 0 ? 0 : bounds.get((int) (group[p] - startOffset))[0];
        case CURRENT_ROW -> first[p];
        case FOLLOWING -> group[p] + startOffset >= groups ? m : bounds.get((int) (group[p] + startOffset))[0];
        case UNBOUNDED_FOLLOWING -> m;
      };
      hi = switch (frame.endKind()) {
        case UNBOUNDED_FOLLOWING -> m - 1;
        case FOLLOWING -> group[p] + endOffset >= groups ? m - 1 : bounds.get((int) (group[p] + endOffset))[1];
        case CURRENT_ROW -> last[p];
        case PRECEDING -> group[p] - endOffset < 0 ? -1 : bounds.get((int) (group[p] - endOffset))[1];
        case UNBOUNDED_PRECEDING -> -1;
      };
    }
    default -> {
      // RANGE: peers of the current row, or the rows whose key is within an offset of its key (one numeric ORDER BY key)
      lo = switch (frame.startKind()) {
        case UNBOUNDED_PRECEDING -> 0;
        case CURRENT_ROW -> first[p];
        case PRECEDING, FOLLOWING -> rangeBound(frame, frame.startKind(), offsets.start(), keys, p, first, last, true);
        case UNBOUNDED_FOLLOWING -> m;
      };
      hi = switch (frame.endKind()) {
        case UNBOUNDED_FOLLOWING -> m - 1;
        case CURRENT_ROW -> last[p];
        case PRECEDING, FOLLOWING -> rangeBound(frame, frame.endKind(), offsets.end(), keys, p, first, last, false);
        case UNBOUNDED_PRECEDING -> -1;
      };
    }
    }
    return new int[] { (int) Math.max(0, lo), (int) Math.min(m - 1L, hi) };
  }

  private static Offsets offsets(final Frame frame) {
    final Object start = frame.startOffset() == null ? null : offsetOf(frame.startOffset(), frame.mode(), "starting");
    final Object end = frame.endOffset() == null ? null : offsetOf(frame.endOffset(), frame.mode(), "ending");
    return new Offsets(start, end);
  }

  private static Object offsetOf(final Evaluable offset, final Expression.Mode mode, final String which) {
    final Object value = offset.eval(new Object[0]);
    if (value == null)
      throw new PostgreSQLEvaluationException("22004", "frame " + which + " offset must not be null");
    if (mode != Expression.Mode.RANGE) {
      final long n = ((Number) value).longValue();
      if (n < 0)
        throw new PostgreSQLEvaluationException("22013", "frame " + which + " offset must not be negative");
      return n;
    }
    if (value instanceof BigDecimal decimal)
      return decimal;
    if (value instanceof Double || value instanceof Float) {
      final double d = ((Number) value).doubleValue();
      // NaN is refused where a negative offset is
      return Double.isNaN(d) || d < 0 ? -1.0d : d;
    }
    return BigDecimal.valueOf(((Number) value).longValue());
  }

  private static boolean isNegativeRange(final Object offset) {
    return offset instanceof BigDecimal decimal && decimal.signum() < 0 || offset instanceof Double d && d < 0;
  }

  /**
   * The key of each position, a {@code Double} for a float key and a {@code BigDecimal} for any other number, {@code null} for
   * what no offset can reach ({@code NULL}, NaN).
   */
  private static Object[] rangeKeys(final Integer[] rows, final Object[][] orderValues) {
    final Object[] keys = new Object[rows.length];
    for (int p = 0; p < rows.length; p++) {
      final Object value = orderValues[rows[p]][0];
      if (value instanceof BigDecimal decimal)
        keys[p] = decimal;
      else if (value instanceof Double || value instanceof Float) {
        final double d = ((Number) value).doubleValue();
        // adding 0.0 turns -0.0 into 0.0, which compareTo tells apart and PostgreSQL does not
        keys[p] = Double.isNaN(d) ? null : d + 0.0d;
      } else if (value instanceof Number number)
        keys[p] = BigDecimal.valueOf(number.longValue());
    }
    return keys;
  }

  /**
   * The first position of the frame (start) or its last (end) for {@code n PRECEDING} and {@code n FOLLOWING} over the sorted key
   * of {@code RANGE}. A row whose key is {@code NULL} or NaN has its peers as its frame, and the rows with no key are not in
   * the frame of another row. As the {@code in_range} functions of PostgreSQL, a float key is added to in double and any other
   * number exactly.
   */
  private static long rangeBound(final Frame frame, final Expression.BoundKind kind, final Object n, final Object[] keys,
      final int p, final int[] first, final int[] last, final boolean start) {
    if (keys[p] == null)
      return start ? first[p] : last[p];
    final int direction = frame.descending() ? -1 : 1;
    final boolean subtract = kind == Expression.BoundKind.PRECEDING != frame.descending();
    // the positions that have a key are one block: the others (NULL, NaN) are at its start or its end
    int low = 0;
    while (low < keys.length && keys[low] == null)
      low++;
    int high = keys.length - 1;
    while (high >= 0 && keys[high] == null)
      high--;
    final Comparable<?> target;
    if (keys[p] instanceof Double base) {
      final double offset = ((Number) n).doubleValue();
      // an infinite offset from an infinity towards the other one has no sum: PostgreSQL takes every key then
      if (Double.isInfinite(offset) && Double.isInfinite(base) && (subtract ? base > 0 : base < 0))
        return start ? low : high;
      target = (subtract ? base - offset : base + offset) + 0.0d;
    } else {
      final BigDecimal base = (BigDecimal) keys[p];
      target = subtract ? base.subtract((BigDecimal) n) : base.add((BigDecimal) n);
    }
    if (start) {
      // the first position at or after the target, in the order of the key
      int from = low;
      int to = high + 1;
      while (from < to) {
        final int middle = (from + to) >>> 1;
        if (direction * compareKey(keys[middle], target) >= 0)
          to = middle;
        else
          from = middle + 1;
      }
      return from;
    }
    // the last position at or before the target
    int from = low;
    int to = high + 1;
    while (from < to) {
      final int middle = (from + to) >>> 1;
      if (direction * compareKey(keys[middle], target) > 0)
        to = middle;
      else
        from = middle + 1;
    }
    return from - 1L;
  }

  @SuppressWarnings("unchecked")
  private static int compareKey(final Object key, final Comparable<?> target) {
    return ((Comparable<Object>) key).compareTo(target);
  }
}
