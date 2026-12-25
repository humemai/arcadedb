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

import com.arcadedb.database.BaseRecord;
import com.arcadedb.database.EmbeddedDocument;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.PaddedText;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * The memory cap of the rows a join keeps while it runs: the build side of a hash join and the right side of a nested loop. Each
 * row that is kept is charged an estimate of its size in bytes; when the total goes over the cap the join stops with SQLSTATE
 * {@code 53200} ({@code out_of_memory}) and a hint, and never answers from part of its input.
 *
 * <p>A hash join whose build side is over the cap writes both inputs to temporary files by the hash of the key and joins them
 * in parts (fork issue #699, {@link JoinSource}). An {@code INNER} join reads up to a cap of its other input into memory first, so that
 * it holds up to twice the cap for that time, and keeps it when it fits (fork issue #758). So does an outer join that began with the
 * side it preserves. It is refused only when it may not write (the limit of
 * {@code arcadedb.postgresql.temporaryFileLimit} is 0, or the data is encrypted), when a row holds a value the file cannot
 * keep, or when the rows of one key alone are over the cap. A {@code GROUP BY} writes files in the same way, and so do a
 * derived table, a {@code WITH} query, and a set operation ({@link RowStore}), and {@code DISTINCT}, {@code DISTINCT ON},
 * {@code ORDER BY}, and the window functions where one of those reads their rows, and the groups of a correlated aggregate that is
 * computed for all keys at once (fork issue #731). A nested loop join, a subquery, and a recursive
 * query do not spill to disk: over the cap they are refused, the way PostgreSQL refuses when it has no memory left. One partition
 * of a window whose functions need all of it is kept in memory up to {@link #ofAnswer}. The answer of a statement goes to a file
 * too, and is never refused: where no file can be written it stays in memory (fork issue #698).
 *
 * <p>The cap of a planner made without one is a share of the heap of the JVM, {@link #defaultCapBytes}: a sixteenth of the maximum
 * heap, never under {@link #FLOOR_CAP_BYTES} and never over {@link #CEILING_CAP_BYTES}, or the number of MiB in the JVM property
 * {@link #CAP_PROPERTY}. It is the cap of each operator that keeps rows (each hash join build, derived table, common table
 * expression, set operation and subquery key set), not of the statement, and the estimate it counts is about 1.5 times the real
 * heap of the rows (fork issue #50 measured 205 estimated against 137 real bytes for the two-column rows of a friendship list).
 * The engine's {@code GlobalConfiguration} has no setting for the memory of a query operator (the two memory settings it has
 * belong to the {@code FACETS} counters and to the openCypher algorithm procedures), so the planner takes the cap as a
 * constructor argument.
 *
 * <p>The estimate is the size of the Java objects of one row: the array, the reference of each value, and the object behind it
 * (a string by its length, a number by its class), plus a fixed share for the hash table entry. It is an estimate, kept on the
 * safe side, not a measurement. A step that knows the types of its columns counts with a {@link RowSize}, which gives the same number and
 * does not look at a value whose type has one size.
 */
public final class BuildMemory {
  /** The least that the default cap is, whatever the heap: 64 MiB of estimated row bytes. */
  public static final long FLOOR_CAP_BYTES = 64L * 1024 * 1024;

  /** The most that the default cap is, whatever the heap: 1 GiB of estimated row bytes. */
  public static final long CEILING_CAP_BYTES = 1024L * 1024 * 1024;

  /** The default cap is one part in this many of the maximum heap of the JVM. */
  public static final int HEAP_SHARE = 16;

  /** The JVM property that raises or lowers the cap of a planner made without an explicit one, in MiB. */
  public static final String CAP_PROPERTY = "arcadedb.postgresql.joinMemoryMb";

  private static final long ROW_OVERHEAD = 16 + 64;

  /** For {@link #sizeOfEach}: the values of the type have several sizes. */
  static final int LOOK = -1;

  /** The most digits of a {@code numeric} that is counted as one of the usual size. */
  private static final int USUAL_DIGITS = 18;

  private long         cap;
  private final String holder;
  private final String hint;
  private long         used;
  /** What a step does instead of stopping when a charge goes over the cap, {@code null} to stop. */
  private Runnable     whenFull;
  private boolean      goesOn;

  /**
   * The cap of a planner made without one for a JVM with this maximum heap: {@code maxHeapBytes / }{@link #HEAP_SHARE}, between
   * {@link #FLOOR_CAP_BYTES} and {@link #CEILING_CAP_BYTES}. A server with a small heap keeps the floor, a large one is not
   * allowed more than the ceiling per operator. Fork issue #50: the symmetric friendship list of LDBC SF1 (361,246 rows of two
   * record ids) is 74 million estimated bytes, over the 64 MiB that was the constant default, so every statement that read it as a
   * {@code WITH} stopped with {@code 53200}; a heap of 2 GiB gives it 128 MiB.
   */
  public static long defaultCapBytes(final long maxHeapBytes) {
    return Math.max(FLOOR_CAP_BYTES, Math.min(CEILING_CAP_BYTES, maxHeapBytes / HEAP_SHARE));
  }

  /**
   * The cap of a planner made without one: {@link #defaultCapBytes} of the maximum heap of this JVM, or the number of MiB in the
   * JVM property {@link #CAP_PROPERTY}. TPC-H at scale factor 1 builds the 200000 rows of {@code part}, about 95 MiB by the
   * estimate below, so the timed run of fork issue #13 sets it; a value that is not a positive number is an error, never a silent
   * default.
   */
  public static long configuredCapBytes() {
    final String value = System.getProperty(CAP_PROPERTY);
    if (value == null || value.isBlank())
      return defaultCapBytes(Runtime.getRuntime().maxMemory());
    try {
      final long mebibytes = Long.parseLong(value.strip());
      if (mebibytes > 0 && mebibytes <= Long.MAX_VALUE / (1024L * 1024L))
        return mebibytes * 1024L * 1024L;
    } catch (final NumberFormatException e) {
      // reported below
    }
    throw new IllegalArgumentException("The JVM property " + CAP_PROPERTY + " is " + value + ": a positive number of MiB is expected");
  }

  /** The cap of one join. */
  public BuildMemory(final long capBytes) {
    this(capBytes, "a join", "a nested loop join does not spill to disk, and a hash join writes to temporary files only when "
        + "arcadedb.postgresql.temporaryFileLimit is not 0, the data is not encrypted, the file can keep the values of its rows, "
        + "and the rows of one key fit; narrow the smaller side with a WHERE condition on its own columns, "
        + "join on a column that has an index, or raise the cap with the JVM property " + CAP_PROPERTY + " (MiB)");
  }

  /**
   * The cap of any other step that keeps rows: a derived table, a common table expression or a set operation.
   *
   * @param holder what holds the rows, for the message: {@code a derived table}
   * @param hint   what to do about it, for the message
   */
  public BuildMemory(final long capBytes, final String holder, final String hint) {
    this.cap = capBytes;
    this.holder = holder;
    this.hint = hint;
  }

  /**
   * The memory of the rows of an answer that can be larger than the cap of the operator that gives them, because it wrote
   * temporary files: four times the cap, at least {@link #FLOOR_CAP_BYTES}, which is up to a quarter of the heap.
   */
  public static BuildMemory ofAnswer(final long capBytes, final String holder, final String hint) {
    return new BuildMemory(Math.max(FLOOR_CAP_BYTES, 4 * Math.min(capBytes, Long.MAX_VALUE / 4)), holder, hint);
  }

  /**
   * A step that can write what it keeps to files gives what to do when a charge goes over the cap: it is run, and the statement
   * goes on. The step stops the statement itself, with {@link #refuse}, when it cannot.
   */
  public BuildMemory whenFull(final Runnable action) {
    this.whenFull = action;
    return this;
  }

  /**
   * For what the answer of a statement needs, which had no limit before its rows could go to files (fork issue #698): where they
   * cannot, {@link #refuse} lifts the cap and returns, and the step keeps its rows in memory.
   */
  public BuildMemory goingOn(final boolean on) {
    this.goesOn = on;
    return this;
  }

  /** Whether {@link #refuse} returns, see {@link #goingOn}. */
  public boolean goesOn() {
    return goesOn;
  }

  public long cap() {
    return cap;
  }

  public long used() {
    return used;
  }

  /** Gives back what was charged since {@link #used} was this, without estimating each row again. */
  public void releaseTo(final long usedBefore) {
    used = usedBefore;
  }

  /**
   * Charges one kept row.
   *
   * @throws PostgreSQLEvaluationException with SQLSTATE {@code 53200} when the rows kept so far are over the cap
   */
  public void charge(final Object[] row) {
    chargeBytes(sizeOf(row));
  }

  /**
   * Charges one kept row, and {@code extra} bytes with it, when that stays within the cap; else charges nothing, for a step
   * that can do something other than stop.
   */
  public boolean tryCharge(final Object[] row, final long extra) {
    return tryChargeBytes(sizeOf(row) + extra);
  }

  /** {@link #tryCharge} for a step that knows how many bytes it is about. */
  public boolean tryChargeBytes(final long bytes) {
    final long total = used + bytes;
    if (total > cap)
      return false;
    used = total;
    return true;
  }

  /** Whether the row can be charged without going over the cap. */
  public boolean fits(final Object[] row) {
    return used + sizeOf(row) <= cap;
  }

  /** Takes back the charge of a row that is no longer kept. */
  public void release(final Object[] row) {
    used -= sizeOf(row);
  }

  /**
   * Charges bytes that a step keeps besides its rows (the matched flag of a build row of a {@code FULL} join).
   *
   * @throws PostgreSQLEvaluationException with SQLSTATE {@code 53200} when the bytes kept so far are over the cap
   */
  public void chargeBytes(final long bytes) {
    used += bytes;
    if (used > cap) {
      if (whenFull == null)
        refuse();
      else
        whenFull.run();
    }
  }

  /**
   * Stops the statement: the rows are over the cap and the step cannot do without keeping them.
   *
   * @throws PostgreSQLEvaluationException with SQLSTATE {@code 53200}, always but for a memory that is {@link #goingOn}
   */
  public void refuse() {
    if (goesOn) {
      cap = Long.MAX_VALUE;
      return;
    }
    throw new PostgreSQLEvaluationException("53200",
        "out of memory: " + holder + " holds more than " + cap + " bytes of rows in memory (estimated). Hint: " + hint);
  }

  /** The estimated size in bytes of one row, with the share of the hash table entry that holds it. */
  public static long sizeOf(final Object[] row) {
    long bytes = sizeOfEmpty(row.length);
    for (final Object value : row)
      bytes += sizeOf(value);
    return bytes;
  }

  /** The estimated size in bytes of a row of so many {@code NULL} values. */
  static long sizeOfEmpty(final int width) {
    return ROW_OVERHEAD + 8L * width;
  }

  /** What {@link #sizeOf(Object)} says of every value of the type, {@link #LOOK} when that depends on the value. */
  static int sizeOfEach(final PgType type) {
    return switch (type) {
      case BOOL, INT2, INT4, FLOAT4 -> 16;
      case INT8, FLOAT8, DATE -> 24;
      case TIMESTAMP -> 48;
      case TIMESTAMPTZ -> 64;
      // a text of 36 characters
      case UUID -> 40 + 2 * 36;
      case TIME, INTERVAL -> 256;
      case UNKNOWN, NUMERIC, TEXT, VARCHAR, BPCHAR, JSONB, BYTEA, ARRAY, VECTOR, JSON, JSONPATH, VOID, ENUM -> LOOK;
    };
  }

  /** The estimated size in bytes of one value: a list, a map, and an array count what they hold. */
  public static long sizeOf(final Object value) {
    if (value == null)
      return 0;
    if (value instanceof String text)
      return 40 + 2L * text.length();
    if (value instanceof PaddedText padded)
      return 24 + sizeOf(padded.text());
    if (value instanceof Integer || value instanceof Short || value instanceof Boolean || value instanceof Float)
      return 16;
    if (value instanceof Long || value instanceof Double || value instanceof LocalDate)
      return 24;
    if (value instanceof BigDecimal decimal) {
      final int digits = decimal.precision();
      return digits <= USUAL_DIGITS ? 72 : 104 + digits / 2;
    }
    if (value instanceof LocalDateTime)
      return 48;
    if (value instanceof OffsetDateTime)
      return 64;
    if (value instanceof List<?> list) {
      long bytes = 40;
      for (final Object item : list)
        bytes += 8 + sizeOf(item);
      return bytes;
    }
    if (value instanceof Map<?, ?> map) {
      long bytes = 64;
      for (final Map.Entry<?, ?> entry : map.entrySet())
        bytes += 48 + sizeOf(entry.getKey()) + sizeOf(entry.getValue());
      return bytes;
    }
    if (value instanceof Json.Value json)
      return 56 + 2L * json.text().length();
    if (value instanceof Jsonb.Scalar scalar)
      return 16 + sizeOf(scalar.value());
    if (value instanceof byte[] bytes)
      return 16 + bytes.length;
    if (value instanceof float[] vector)
      return 16 + 4L * vector.length;
    if (value instanceof Object[] array) {
      long bytes = 40;
      for (final Object item : array)
        bytes += 8 + sizeOf(item);
      return bytes;
    }
    // an array of numbers is read as a list of them
    if (value.getClass().isArray())
      return 40 + 80L * Array.getLength(value);
    if (value instanceof EmbeddedDocument document) {
      // what it was read from, and the values that this transaction gave it
      final int read = document instanceof BaseRecord record ? record.getLoadedSize() : 0;
      final boolean given = read == 0 || document instanceof MutableDocument mutable && mutable.isDirty();
      return 256 + read + (given ? sizeOf(document.toMap(false)) : 0);
    }
    // the vertex of a walk over edges is one object for all rows of the vertex, so it is not counted with each of them
    return 256;
  }
}
