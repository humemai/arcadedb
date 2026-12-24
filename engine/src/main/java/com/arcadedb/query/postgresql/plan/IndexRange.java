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

import com.arcadedb.database.RID;
import com.arcadedb.index.IndexCursor;
import com.arcadedb.index.IndexException;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.sql.executor.ParallelRecordScan.Positions;
import com.arcadedb.schema.Type;
import com.arcadedb.utility.DateUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

/**
 * The part of an indexed column that the terms of a {@code WHERE} clause leave: {@code d >= DATE '1995-09-01' AND d < DATE
 * '1995-10-01'} (fork issue #686). Both bounds are values of the column that belong to the range, as whole numbers: the days of a
 * {@code date}, the value of an integer.
 * <p>
 * The range only says which records are worth reading. The filter of the statement stays on top, so a range that keeps too much
 * costs time and not a wrong answer.
 *
 * @param column the column, a property of type {@code date} or an integer, with an index of its own
 * @param type   the type of the property
 * @param low    the lowest value of the range
 * @param high   the highest value of the range, lower than {@code low} when no value is in it
 */
record IndexRange(Column column, Type type, long low, long high) {
  /**
   * The share of a table up to which its records are read through the index. The records are loaded in the order they are stored, so
   * a page is read once, but each load still finds its page and its slot, which a scan does not.
   */
  static final double MAX_SHARE = 0.2;
  /**
   * The largest share of a table that its {@code workers} read through the index. They share the load of the records, but one thread reads
   * the entries, so the share falls with their number.
   */
  static double maxShare(final int workers) {
    return MAX_SHARE * 2 * 5 / (4 + workers);
  }

  /** A table with fewer rows is scanned: the scan costs less than the look at the index. */
  static final long   MIN_ROWS  = 1000;

  private static final int  POSITION_BITS = 44;
  private static final long MAX_BUCKET    = 1L << 63 - POSITION_BITS;
  /** A key of a class that is not read as a number here; the object is compared, not its value. */
  private static final Long UNREADABLE    = Long.valueOf(Long.MIN_VALUE);

  /** The whole column: a start for {@link #narrow}. */
  static IndexRange all(final Column column, final Type type) {
    return new IndexRange(column, type, lowest(type), highest(type));
  }

  /** Whether the columns of this property type have ranges. */
  static boolean has(final Type type) {
    return type == Type.DATE || type == Type.INTEGER || type == Type.LONG || type == Type.SHORT;
  }

  // the infinities are the first and the last day of PostgreSQL's date
  private static long lowest(final Type type) {
    return switch (type) {
      case DATE, INTEGER -> Integer.MIN_VALUE;
      case SHORT -> Short.MIN_VALUE;
      default -> Long.MIN_VALUE;
    };
  }

  private static long highest(final Type type) {
    return switch (type) {
      case DATE, INTEGER -> Integer.MAX_VALUE;
      case SHORT -> Short.MAX_VALUE;
      default -> Long.MAX_VALUE;
    };
  }

  /**
   * The range that {@code column operator bound} leaves of this one, or this one when the bound says nothing the index can use: a
   * {@code NULL}, an infinity, a fraction, a value that has to be computed for an integer (it may be {@code nextval}).
   */
  IndexRange narrow(final Expression.BinaryOperator operator, final Evaluable bound) {
    final long value;
    boolean between = false; // the bound lies between this value and the next one
    if (type == Type.DATE) {
      if (bound.type() != PgType.DATE && bound.type() != PgType.TIMESTAMP)
        return this;
      final Object day = bound.eval(new Object[0]);
      if (day == null || PgInfinity.isInfinite(day))
        return this;
      if (day instanceof LocalDate date)
        value = date.toEpochDay();
      else if (day instanceof LocalDateTime time) {
        value = time.toLocalDate().toEpochDay();
        between = !time.toLocalTime().equals(LocalTime.MIDNIGHT);
      } else
        return this;
    } else if (bound instanceof Evaluable.Constant constant && bound.type().isInteger() && constant.value() instanceof Number number)
      value = number.longValue();
    else
      return this;

    return switch (operator) {
      case GREATER -> value >= high ? none() : from(value + 1);
      case GREATER_OR_EQUAL -> between ? value >= high ? none() : from(value + 1) : from(value);
      case LESS -> between ? to(value) : value <= low ? none() : to(value - 1);
      case LESS_OR_EQUAL -> to(value);
      default -> this;
    };
  }

  private IndexRange from(final long value) {
    return value <= low ? this : value > high ? none() : new IndexRange(column, type, value, high);
  }

  private IndexRange to(final long value) {
    return value >= high ? this : value < low ? none() : new IndexRange(column, type, low, value);
  }

  private IndexRange none() {
    return new IndexRange(column, type, 1, 0);
  }

  boolean isAll() {
    return low == lowest(type) && high == highest(type);
  }

  private boolean isEmpty() {
    return low > high;
  }

  private Object[] key(final long value) {
    return new Object[] { switch (type) {
      case DATE -> LocalDate.ofEpochDay(value);
      case INTEGER -> (int) value;
      case SHORT -> (short) value;
      default -> value;
    } };
  }

  /**
   * The share of the entries of the index that are in the range, if its values are spread evenly between the first and the last one:
   * two short reads. The infinities of a date are not counted, one of them would make any range of days look small. {@code 1} when
   * the index cannot say.
   */
  double share(final TypeIndex index) {
    if (isEmpty())
      return 0;
    try {
      final Long first = end(index, true);
      if (first == null)
        return 0;
      final Long last = end(index, false);
      if (last == null || first == UNREADABLE || last == UNREADABLE)
        return 1;
      final double from = Math.max(low, first);
      final double to = Math.min(high, last);
      return to < from ? 0 : (to - from + 1) / ((double) last - first + 1);
    } catch (final IndexException e) {
      // the index is being built or dropped
      return 1;
    }
  }

  /** The first or the last value in the index that is finite, {@code null} when there is none. */
  private Long end(final TypeIndex index, final boolean first) {
    final int finite = type == Type.DATE ? 1 : 0;
    final Object[] lowest = key(lowest(type) + finite);
    final Object[] highest = key(highest(type) - finite);
    try (final IndexCursor cursor = index.rangeForQuery(first, first ? lowest : highest, true, first ? highest : lowest, true)) {
      if (!cursor.hasNext())
        return null;
      cursor.next();
      final Object value = cursor.getKeys()[0];
      // arcadedb.dateImplementation decides the class of a date
      return value instanceof Number number ? number.longValue()
          : value instanceof LocalDate date ? date.toEpochDay()
          : value instanceof Date date ? Math.floorDiv(date.getTime(), DateUtils.MS_IN_A_DAY) : UNREADABLE;
    }
  }

  /**
   * The positions of the records of the entries in the range, in the order the records are stored: the order a scan gives its rows in.
   *
   * @return {@code null} when there are more than {@code most}, or when the index cannot be read now: the table is then scanned
   */
  List<Positions> records(final TypeIndex index, final long most) {
    if (isEmpty())
      return List.of();
    long[] found = new long[1024];
    int count = 0;
    try (final IndexCursor cursor = index.rangeForQuery(true, key(low), true, key(high), true)) {
      while (cursor.hasNext()) {
        final RID rid = cursor.next().getIdentity();
        if (count >= most || rid.getBucketId() < 0 || rid.getBucketId() >= MAX_BUCKET || rid.getPosition() < 0
            || rid.getPosition() >>> POSITION_BITS != 0)
          return null;
        if (count == found.length)
          found = Arrays.copyOf(found, count * 2);
        found[count++] = (long) rid.getBucketId() << POSITION_BITS | rid.getPosition();
      }
    } catch (final IndexException e) {
      return null;
    }
    Arrays.sort(found, 0, count);
    return byBucket(found, count);
  }

  /** The positions of the records, bucket by bucket: {@code ids} are the first {@code count}, in storage order. */
  private static List<Positions> byBucket(final long[] ids, final int count) {
    final List<Positions> buckets = new ArrayList<>();
    for (int next = 0; next < count; ) {
      final int bucketId = (int) (ids[next] >>> POSITION_BITS);
      int end = next;
      while (end < count && (int) (ids[end] >>> POSITION_BITS) == bucketId)
        ++end;
      final long[] positions = new long[end - next];
      int size = 0;
      for (; next < end; ++next) {
        final long position = ids[next] & (1L << POSITION_BITS) - 1;
        // an entry read while its record moved to another key may be there twice
        if (size == 0 || positions[size - 1] != position)
          positions[size++] = position;
      }
      buckets.add(new Positions(bucketId, positions, size));
    }
    return buckets;
  }

  /** The plan line of the read. */
  String line(final String table, final String alias) {
    return "FETCH FROM INDEX " + table + "[" + column.property() + "]" + (table.equals(alias) ? "" : " AS " + alias) + " (" + column.name()
        + " in a range, read in storage order)";
  }
}
