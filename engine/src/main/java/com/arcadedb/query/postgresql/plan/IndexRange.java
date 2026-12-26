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
import com.arcadedb.query.postgresql.StatementGuard;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

/**
 * The part of an indexed column that the terms of a {@code WHERE} clause leave: {@code d >= DATE '1995-09-01' AND d < DATE
 * '1995-10-01'} (fork issue #686). Both bounds are values of the column that belong to the range, as whole numbers: the days of a
 * {@code date}, the microseconds of a {@code timestamp} or a {@code timestamptz}, the value of an integer.
 * <p>
 * The range only says which records are worth reading. The filter of the statement stays on top, so a range that keeps too much
 * costs time and not a wrong answer.
 *
 * @param column the column, a property of type {@code date}, {@code timestamp}, {@code timestamptz}, or an integer, with an index of its own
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
   * The largest share of a table that its {@code workers} read through the index. It falls with their number: it was measured when they
   * shared the load of the records, but one thread read the entries. A large range has its entries read by several threads now (fork issue
   * #815), so a larger share may pay.
   */
  static double maxShare(final int workers) {
    return MAX_SHARE * 2 * 5 / (4 + workers);
  }

  /** A table with fewer rows is scanned: the scan costs less than the look at the index. */
  static final long   MIN_ROWS  = 1000;

  /** The entries that a part of a range has at least, if they are spread evenly: opening a cursor costs more than reading a few. */
  static final long   MIN_PART  = 5_000;
  /** The parts for each thread: the entries are not spread evenly over the values, so a thread that is done early takes another part. */
  private static final int PARTS_PER_THREAD = 4;
  /** The entries that a thread counts on its own before it adds them to the count of all. */
  private static final int COUNTED_ALONE    = 1024;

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
    return isTime(type) || type == Type.DATE || type == Type.INTEGER || type == Type.LONG || type == Type.SHORT;
  }

  /** Whether a property of this type holds a {@code timestamp} or a {@code timestamptz}, whose range is in microseconds. */
  static boolean isTime(final Type type) {
    return type == Type.DATETIME_MICROS || type == Type.DATETIME || type == Type.DATETIME_SECOND;
  }

  // the infinities are the first and the last day of PostgreSQL's date, and the first and the last microsecond of its timestamp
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
    } else if (isTime(type)) {
      // a time of the other type depends on the time zone of the session
      final Object time = bound.type() == PgType.of(column.type()) ? bound.eval(new Object[0]) : null;
      if (time == null || PgInfinity.isInfinite(time))
        return this;
      value = DateUtils.dateTimeToTimestamp(time, ChronoUnit.MICROS);
      // the index has the precision of the property, a record from before the property had it can have more, and is after its key then
      if (operator == Expression.BinaryOperator.GREATER || operator == Expression.BinaryOperator.GREATER_OR_EQUAL)
        return from(value - Math.floorMod(value, DateUtils.getPrecisionFromType(type).getDuration().toNanos() / 1_000));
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

  boolean isEmpty() {
    return low > high;
  }

  private Object[] key(final long value) {
    return new Object[] { stored(value) };
  }

  /** The lowest or the highest value of the range as an index on the column holds it. The range is not empty. */
  Object bound(final boolean lowest) {
    return stored(lowest ? low : high);
  }

  private Object stored(final long value) {
    // no chain of ?: here: it would make one number type of them all
    return switch (type) {
      case DATE -> LocalDate.ofEpochDay(value);
      case INTEGER -> (int) value;
      case SHORT -> (short) value;
      // the ends are those of the property, which has more years than a count of microseconds
      case DATETIME, DATETIME_SECOND, DATETIME_MICROS -> value == Long.MIN_VALUE || value == Long.MAX_VALUE
          ? DateUtils.dateTime(null, value, ChronoUnit.MILLIS, LocalDateTime.class, ChronoUnit.MILLIS)
          : DateUtils.dateTime(null, value, ChronoUnit.MICROS, LocalDateTime.class, ChronoUnit.MICROS);
      default -> value;
    };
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
    // an infinity is cut to the precision of the property, a second at most
    final int finite = isTime(type) ? 1_000_000 : type == Type.DATE ? 1 : 0;
    final Object[] lowest = key(lowest(type) + finite);
    final Object[] highest = key(highest(type) - finite);
    try (final IndexCursor cursor = index.rangeForQuery(first, first ? lowest : highest, true, first ? highest : lowest, true)) {
      if (!cursor.hasNext())
        return null;
      cursor.next();
      final Object value = cursor.getKeys()[0];
      if (isTime(type))
        return DateUtils.dateTimeToTimestamp(value, ChronoUnit.MICROS);
      // arcadedb.dateImplementation decides the class of a date. No chain of ?: here: it is a long, which makes a new object of UNREADABLE
      return switch (value) {
        case Number number -> number.longValue();
        case LocalDate date -> date.toEpochDay();
        case Date date -> Math.floorDiv(date.getTime(), DateUtils.MS_IN_A_DAY);
        case null, default -> UNREADABLE;
      };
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
    try (final IndexCursor cursor = open(index)) {
      final Entries entries = entries(cursor, most, new AtomicLong(), StatementGuard.current());
      return entries == null ? null : byBucket(entries.ids, entries.count);
    } catch (final IndexException e) {
      return null;
    }
  }

  /**
   * The same, read by several threads when the range is large, each one a part of it. The cursors of the parts are opened before the first
   * one is read, and only when the index did not change meanwhile are they read: they then show one moment, as a single cursor does. A
   * record whose key moves from one part to another while they are read would be missed otherwise.
   *
   * @param rows    of the table
   * @param threads that {@code runner} runs its tasks on at most
   */
  List<Positions> records(final TypeIndex index, final long most, final long rows, final int threads, final Consumer<List<Runnable>> runner) {
    try {
      final List<IndexRange> parts = parts(index, rows, threads);
      final long[] state = parts.size() == 1 ? null : index.getReadState();
      if (state != null)
        try (final Cursors cursors = new Cursors(parts.size())) {
          runner.accept(cursors.tasks(part -> cursors.put(part, parts.get(part).open(index))));
          if (Arrays.equals(state, index.getReadState())) {
            final Entries[] found = new Entries[parts.size()];
            final AtomicLong counted = new AtomicLong();
            final StatementGuard guard = StatementGuard.current();
            runner.accept(cursors.tasks(part -> {
              try (final IndexCursor cursor = cursors.take(part)) {
                if (cursor != null)
                  found[part] = entries(cursor, most, counted, guard);
              }
            }));
            return merged(found);
          }
        }
    } catch (final IndexException e) {
      return null;
    }
    return records(index, most);
  }

  /** The cursors of the parts of a range, each until a thread takes it. A thread can still be at work when the read has failed. */
  private static final class Cursors implements AutoCloseable {
    private final AtomicReferenceArray<IndexCursor> cursors;
    private volatile boolean                        closed;

    private Cursors(final int count) {
      cursors = new AtomicReferenceArray<>(count);
    }

    private List<Runnable> tasks(final IntConsumer ofPart) {
      return IntStream.range(0, cursors.length()).<Runnable>mapToObj(part -> () -> ofPart.accept(part)).toList();
    }

    private void put(final int part, final IndexCursor cursor) {
      cursors.set(part, cursor);
      if (closed)
        close(part);
    }

    /** The cursor of the part, which the caller closes, {@code null} when it was closed. */
    private IndexCursor take(final int part) {
      return cursors.getAndSet(part, null);
    }

    private void close(final int part) {
      final IndexCursor cursor = take(part);
      if (cursor != null)
        cursor.close();
    }

    @Override
    public void close() {
      closed = true;
      for (int part = 0; part < cursors.length(); part++)
        close(part);
    }
  }

  /** This range in parts of as many values each, which together have the same values: a key is in one of them. */
  List<IndexRange> parts(final TypeIndex index, final long rows, final int threads) {
    final Long first = threads < 2 || isEmpty() ? null : end(index, true);
    final Long last = first == null ? null : end(index, false);
    if (last == null || first == UNREADABLE || last == UNREADABLE)
      return List.of(this);
    final long from = Math.max(low, first);
    final long to = Math.min(high, last);
    final double values = (double) to - from + 1;
    final double entries = values / ((double) last - first + 1) * rows;
    final int count = (int) Math.min(Math.min(values, entries / MIN_PART), (double) threads * PARTS_PER_THREAD);
    if (count < 2)
      return List.of(this);
    // The number of the values can need the whole 64 bits, so it is divided as an unsigned one, less 1. The first parts get what is left
    // over, one value each.
    final long step = Long.divideUnsigned(to - from, count);
    final long longer = Long.remainderUnsigned(to - from, count) + 1;
    final List<IndexRange> parts = new ArrayList<>(count);
    // the parts at the ends reach as far as the range, for the infinities and for what is written while this runs
    long next = low;
    for (int i = 1; i < count; i++) {
      final long start = from + step * i + Math.min(i, longer);
      parts.add(new IndexRange(column, type, next, start - 1));
      next = start;
    }
    parts.add(new IndexRange(column, type, next, high));
    return parts;
  }

  private IndexCursor open(final TypeIndex index) {
    return index.rangeForQuery(true, key(low), true, key(high), true);
  }

  private static List<Positions> merged(final Entries[] found) {
    int count = 0;
    for (final Entries entries : found) {
      if (entries == null)
        return null;
      count += entries.count;
    }
    final long[] all = new long[count];
    int next = 0;
    for (int part = 0; part < found.length; part++) {
      final Entries entries = found[part];
      System.arraycopy(entries.ids, 0, all, next, entries.count);
      next += entries.count;
      // not kept while the others are copied and sorted
      found[part] = null;
    }
    // it merges the sorted parts
    Arrays.sort(all);
    return byBucket(all, count);
  }

  /** The first {@code count} of {@code ids} are the entries of a cursor as numbers. */
  private record Entries(long[] ids, int count) {
  }

  /**
   * The entries of a cursor as numbers, sorted: the bucket, then the position in it.
   *
   * @param counted the entries of all cursors
   * @param guard   of the statement, whose thread this may not be
   *
   * @return {@code null} when all cursors have more than {@code most}, or for an entry that is no record of a bucket
   */
  private static Entries entries(final IndexCursor cursor, final long most, final AtomicLong counted, final StatementGuard guard) {
    long[] found = new long[1024];
    int count = 0;
    int alone = 0;
    while (cursor.hasNext()) {
      final RID rid = cursor.next().getIdentity();
      if (++alone == COUNTED_ALONE) {
        guard.check();
        if (counted.addAndGet(alone) > most)
          return null;
        alone = 0;
      }
      if (rid.getBucketId() < 0 || rid.getBucketId() >= MAX_BUCKET || rid.getPosition() < 0 || rid.getPosition() >>> POSITION_BITS != 0)
        return null;
      if (count == found.length)
        found = Arrays.copyOf(found, count * 2);
      found[count++] = (long) rid.getBucketId() << POSITION_BITS | rid.getPosition();
    }
    if (counted.addAndGet(alone) > most)
      return null;
    Arrays.sort(found, 0, count);
    return new Entries(found, count);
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
