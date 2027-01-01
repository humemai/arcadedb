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

import com.arcadedb.engine.timeseries.ColumnDefinition;
import com.arcadedb.engine.timeseries.FieldFilter;
import com.arcadedb.engine.timeseries.TagFilter;
import com.arcadedb.engine.timeseries.TimeSeriesEngine;
import com.arcadedb.query.postgresql.ast.Expression.BinaryOperator;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.schema.Type;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * What the time series engine is asked for, from the comparisons of a column with a constant that the {@code WHERE} clause joins by
 * {@code AND} (fork issue #36). The clause stays as a filter on top, so the engine may give more samples than pass it, and must
 * never leave out one that does. Anything this class is not sure of is therefore not passed on.
 *
 * @param comparisons {@code column operator value}, the operator one of {@code =}, {@code <}, {@code <=}, {@code >}, {@code >=}
 */
record SeriesScan(List<Comparison> comparisons) {
  /** @param column the name of the column in the type */
  record Comparison(String column, BinaryOperator operator, Evaluable value) {
  }

  /** The bounds of one field, {@code null} for an open end. */
  private static final class Range {
    private final int              index;
    private final ColumnDefinition column;
    private final List<Number>     low  = new ArrayList<>();
    private final List<Number>     high = new ArrayList<>();

    private Range(final int index, final ColumnDefinition column) {
      this.index = index;
      this.column = column;
    }
  }

  Iterator<Object[]> read(final TimeSeriesEngine engine, final List<ColumnDefinition> columns) throws IOException {
    // both ends are inclusive, in the milliseconds that the engine stores the timestamp of a sample in
    long from = Long.MIN_VALUE;
    long to = Long.MAX_VALUE;
    TagFilter tags = null;
    final List<Range> ranges = new ArrayList<>();

    for (final Comparison comparison : comparisons) {
      final Object value;
      try {
        value = comparison.value().eval(new Object[0]);
      } catch (final RuntimeException e) {
        // the filter on top raises it when a sample asks for the value. The other bounds could leave no sample to ask, so the
        // whole series is read
        return engine.iterateQuery(Long.MIN_VALUE, Long.MAX_VALUE, null, null, null, null);
      }
      if (value == null)
        continue;

      int index = 0;
      ColumnDefinition column = null;
      for (final ColumnDefinition candidate : columns) {
        if (candidate.getName().equals(comparison.column())) {
          column = candidate;
          break;
        }
        if (candidate.getRole() != ColumnDefinition.ColumnRole.TIMESTAMP)
          ++index;
      }
      if (column == null)
        continue;

      final BinaryOperator operator = comparison.operator();
      final boolean bindsLow = operator == BinaryOperator.EQUAL || operator == BinaryOperator.GREATER
          || operator == BinaryOperator.GREATER_OR_EQUAL;
      final boolean bindsHigh = operator == BinaryOperator.EQUAL || operator == BinaryOperator.LESS
          || operator == BinaryOperator.LESS_OR_EQUAL;

      switch (column.getRole()) {
      case TIMESTAMP -> {
        final LocalDateTime time = value instanceof LocalDateTime timestamp ? timestamp
            : value instanceof LocalDate date ? date.atStartOfDay() : null;
        if (time == null)
          continue;
        // rounded down, so that a bound finer than a millisecond keeps the sample of its millisecond: the filter decides about it
        final long millis;
        try {
          millis = time.toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (final ArithmeticException e) {
          // farther than any sample can be: the filter compares with it
          continue;
        }
        if (bindsLow)
          from = Math.max(from, millis);
        if (bindsHigh)
          to = Math.min(to, millis);
      }
      case TAG -> {
        // the empty text is also what a compacted sample without the tag holds
        if (operator == BinaryOperator.EQUAL && column.getDataType() == Type.STRING && value instanceof String text && !text.isEmpty())
          tags = tags == null ? TagFilter.eq(index, text) : tags.and(index, text);
      }
      case FIELD -> {
        if (!(value instanceof Number number))
          continue;
        final Number low;
        final Number high;
        if (column.getDataType() == Type.DOUBLE) {
          // one step wider: a numeric or a long operand need not be a double
          final double operand = number.doubleValue();
          low = Math.nextDown(operand);
          high = Math.nextUp(operand);
          if (Double.isNaN(operand))
            continue;
        } else {
          low = number;
          high = number;
        }
        if (!FieldFilter.supports(column, low) || !FieldFilter.supports(column, high))
          continue;
        final int at = index;
        Range range = ranges.stream().filter(r -> r.index == at).findFirst().orElse(null);
        if (range == null)
          ranges.add(range = new Range(index, column));
        if (bindsLow)
          range.low.add(low);
        if (bindsHigh)
          range.high.add(high);
      }
      }
    }

    FieldFilter fields = null;
    for (final Range range : ranges) {
      // a lower bound alone is not passed on. NaN, the only value for which the engine and the filter on top could differ there,
      // marks no value and reads as NULL, so it could be
      if (range.column.getDataType() == Type.DOUBLE && range.high.isEmpty())
        continue;
      // a strict comparison is passed on as an inclusive one: the filter on top drops the bound itself
      for (final Number low : range.low)
        fields = and(fields, FieldFilter.range(range.index, range.column, low, true, null, false));
      for (final Number high : range.high)
        fields = and(fields, FieldFilter.range(range.index, range.column, null, false, high, true));
    }

    return from > to ? Collections.emptyIterator() : engine.iterateQuery(from, to, null, tags, fields, null);
  }

  private static FieldFilter and(final FieldFilter filter, final FieldFilter next) {
    return filter == null ? next : filter.and(next);
  }
}
