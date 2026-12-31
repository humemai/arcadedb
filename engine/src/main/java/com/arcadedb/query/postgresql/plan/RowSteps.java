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

import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.plan.join.RowSize;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/**
 * What happens to each row of a read on its own, one step after the other: a look-up in the hash table of a join, a condition. A step
 * makes no row, one, or several of a row, and the {@link #next} one takes each of them.
 *
 * <p>The steps are given to {@link RelationSource#open(java.util.List, RowSteps)}. When all of them are {@link #isPure pure}, the workers of
 * a parallel scan take the rows through them, each those that it reads. Only what is left reaches the thread of the statement, or not even
 * that when the workers group the rows too. Otherwise the thread of the statement does it. The rows come in the same order either way.
 *
 * <p>There are two ways to go: {@link #into} pushes all that comes of a row at once, and {@link #over} makes the rows as they are asked
 * for, and holds what each step made of one row, not what all steps make of it.
 */
public abstract class RowSteps {
  /** No step: a row stays as it is. */
  public static final RowSteps NONE = new Last(null);

  /** The step after this one, {@code null} for the {@link Last}. */
  protected final RowSteps next;
  /** Where the workers may put the rows after the last step, {@code null} for nowhere. */
  final PartialGroups      parts;

  protected RowSteps(final RowSteps next) {
    this(next, next.parts);
  }

  private RowSteps(final RowSteps next, final PartialGroups parts) {
    this.next = next;
    this.parts = parts;
  }

  /** Gives {@code out} what this step alone makes of a row. Several threads call it at once when the steps are {@link #isPure pure}. */
  protected abstract void make(Object[] row, Consumer<Object[]> out);

  /** Takes a row through this step and the next ones, to {@code out}. */
  public final Consumer<Object[]> into(final Consumer<Object[]> out) {
    if (isEmpty())
      return out;
    final Consumer<Object[]> after = next.into(out);
    return row -> make(row, after);
  }

  /** The rows that this step still has when it was given the last one, for the next step. One thread reads them. */
  protected Iterator<Object[]> left() {
    return Collections.emptyIterator();
  }

  /**
   * How the memory of the rows that this step alone makes is counted: {@link RowSize#ANY} is right for every step.
   *
   * @param input the same for the rows that the step takes
   */
  protected RowSize sizeOfMade(final RowSize input) {
    return RowSize.ANY;
  }

  /** {@link #sizeOfMade} for this step and the next ones. */
  final RowSize sizeAfter(final RowSize input) {
    RowSize size = input;
    for (RowSteps step = this; !step.isEmpty(); step = step.next)
      size = step.sizeOfMade(size);
    return size;
  }

  /** Whether the steps may run on several threads, see {@link Evaluable#isPure}. */
  public abstract boolean isPure();

  /** The same steps for another read from the first row on. */
  public abstract RowSteps again();

  /** Whether there is no step. */
  final boolean isEmpty() {
    return next == null;
  }

  /** The end of the steps. */
  private static final class Last extends RowSteps {
    private Last(final PartialGroups parts) {
      super(null, parts);
    }

    @Override
    protected void make(final Object[] row, final Consumer<Object[]> out) {
      out.accept(row);
    }

    @Override
    public boolean isPure() {
      return true;
    }

    @Override
    public RowSteps again() {
      return this;
    }
  }

  /** No step, for rows that the workers may group. */
  static RowSteps groupedInto(final PartialGroups parts) {
    return new Last(parts);
  }

  /** Drops the rows for which {@code condition} is not true, before {@code next}. */
  public static RowSteps where(final Evaluable condition, final RowSteps next) {
    return new RowSteps(next) {
      @Override
      protected void make(final Object[] row, final Consumer<Object[]> out) {
        if (Boolean.TRUE.equals(condition.eval(row)))
          out.accept(row);
      }

      @Override
      protected RowSize sizeOfMade(final RowSize input) {
        return input;
      }

      @Override
      public boolean isPure() {
        return condition.isPure() && next.isPure();
      }

      @Override
      public RowSteps again() {
        return where(condition, next.again());
      }
    };
  }

  /** The rows that the steps make of {@code rows}, on the thread that reads them, with those that the steps have {@link #left}. */
  public static Iterator<Object[]> over(final Iterator<Object[]> rows, final RowSteps steps) {
    return over(rows, steps, true);
  }

  /**
   * {@link #over(Iterator, RowSteps)} for rows that are read already, or come from a file, when several threads may take them through the
   * steps: up to some thousand rows are read ahead, and no more than 16 MiB. Not for rows that are computed as they are read, as an error
   * would come before the rows of the answer that are due first.
   *
   * @param inMemory how many of the first rows are in memory already, and counted there: their bytes do not matter here
   * @param size     how the memory of the rows is counted
   * @param workers  runs tasks on several threads and returns when all are done, {@code null} when there is only this thread
   */
  public static Iterator<Object[]> over(final Iterator<Object[]> rows, final int inMemory, final RowSize size, final RowSteps steps,
      final Consumer<List<Runnable>> workers) {
    return workers == null || steps.isEmpty() || !steps.isPure() ? over(rows, steps)
        : new MadeByWorkers(rows, inMemory, size, steps, workers);
  }

  /** The rows that the steps make of one row. */
  static Iterator<Object[]> of(final Object[] row, final RowSteps steps) {
    return over(Collections.singletonList(row).iterator(), steps, false);
  }

  private static Iterator<Object[]> over(final Iterator<Object[]> rows, final RowSteps steps, final boolean withLeft) {
    Iterator<Object[]> result = rows;
    for (RowSteps step = steps; !step.isEmpty(); step = step.next)
      result = new Made(result, step, withLeft);
    return result;
  }

  /** The rows that one step makes. */
  private static final class Made implements Iterator<Object[]> {
    private final ArrayDeque<Object[]> made = new ArrayDeque<>();
    private final Iterator<Object[]>   input;
    private final RowSteps             step;
    private final boolean              withLeft;
    /** What the step has after the last row, {@code null} before that. */
    private Iterator<Object[]>         left;

    private Made(final Iterator<Object[]> input, final RowSteps step, final boolean withLeft) {
      this.input = input;
      this.step = step;
      this.withLeft = withLeft;
    }

    @Override
    public boolean hasNext() {
      while (made.isEmpty()) {
        if (left != null)
          return left.hasNext();
        if (input.hasNext())
          step.make(input.next(), made::add);
        else
          left = withLeft ? step.left() : Collections.emptyIterator();
      }
      return true;
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      return made.isEmpty() ? left.next() : made.poll();
    }
  }

  /**
   * The rows that the steps make, some thousand rows of the input at a time. They come in the order of the input. What is held besides the
   * memory of the join is limited by rows and by bytes. A row that makes very many is left to the thread of the statement, which holds what
   * each step makes of it, as without workers.
   */
  private static final class MadeByWorkers implements Iterator<Object[]> {
    /** The most rows that a worker takes at once, the fewest after chunks that it could not finish, and how many chunks are read ahead. */
    private static final int  CHUNK       = 512;
    private static final int  LEAST       = 16;
    private static final int  CHUNKS      = 32;
    /** The estimated bytes of the rows that are read ahead, over which no more are read. */
    private static final long AHEAD_BYTES = 16L * 1024 * 1024;
    /**
     * A worker that made this many rows of a chunk, or bytes, stops: the thread of the statement makes the others as they are asked for. A
     * row of the input that makes twice as many is left to that thread as well.
     */
    private static final int  MOST        = 4 * CHUNK;
    private static final long MOST_BYTES  = 1024L * 1024;

    private final Iterator<Object[]>        input;
    private final RowSize                   size;
    private final RowSize                   madeSize;
    private final RowSteps                  steps;
    private final Consumer<List<Runnable>>  workers;
    private final ArrayDeque<Chunk>         chunks  = new ArrayDeque<>();
    private Iterator<Object[]>              current = Collections.emptyIterator();
    /** The rows after those of {@link #current} that no worker took through the steps, {@code null} for none. */
    private Iterator<Object[]>              rest;
    /** The rows of the next chunks. */
    private int                             chunkRows = CHUNK;
    /** How many of the next rows of the input are in memory already. */
    private int                             inMemory;
    private boolean                         ended;

    private MadeByWorkers(final Iterator<Object[]> input, final int inMemory, final RowSize size, final RowSteps steps,
        final Consumer<List<Runnable>> workers) {
      this.size = size;
      this.madeSize = steps.sizeAfter(size);
      this.input = input;
      this.inMemory = inMemory;
      this.steps = steps;
      this.workers = workers;
    }

    /** One row of the input makes too many to hold. Never leaves this class. */
    private static final class TooMany extends RuntimeException {
      private TooMany() {
        super("a row makes too many rows", null, false, false);
      }
    }

    /** Some rows of the input, and what a worker made of the first {@code done} ones. */
    private static final class Chunk {
      private final List<Object[]> rows = new ArrayList<>();
      private final List<Object[]> made = new ArrayList<>();
      private int                  done;
      private long                 bytes;

      private void add(final Object[] row, final RowSize size) {
        bytes += size.of(row);
        if (made.size() >= 2 * MOST || bytes > 2 * MOST_BYTES)
          throw new TooMany();
        made.add(row);
      }

      private void make(final RowSteps steps, final RowSize size) {
        final Consumer<Object[]> into = steps.into(row -> add(row, size));
        while (done < rows.size() && made.size() < MOST && bytes < MOST_BYTES) {
          final int before = made.size();
          try {
            into.accept(rows.get(done));
          } catch (final RuntimeException e) {
            // the thread of the statement meets the row again, and raises the error, if it is one, when it gets there
            made.subList(before, made.size()).clear();
            return;
          }
          ++done;
        }
      }
    }

    @Override
    public boolean hasNext() {
      while (!current.hasNext()) {
        if (rest != null) {
          current = over(rest, steps, false);
          rest = null;
          continue;
        }
        if (ended)
          return false;
        if (chunks.isEmpty())
          readAhead();
        final Chunk chunk = chunks.poll();
        if (chunk == null) {
          ended = true;
          current = leftOf(steps);
        } else {
          current = chunk.made.iterator();
          rest = chunk.rows.listIterator(chunk.done);
        }
      }
      return true;
    }

    private void readAhead() {
      long bytes = 0;
      while (chunks.size() < CHUNKS && bytes < AHEAD_BYTES && input.hasNext()) {
        final Chunk chunk = new Chunk();
        final long most = bytes + AHEAD_BYTES / CHUNKS;
        while (chunk.rows.size() < chunkRows && bytes < most && input.hasNext()) {
          final Object[] row = input.next();
          if (inMemory > 0)
            --inMemory;
          else
            bytes += size.of(row);
          chunk.rows.add(row);
        }
        chunks.add(chunk);
      }
      // a few rows are sooner done here
      if (chunks.size() < 2)
        return;
      workers.accept(chunks.stream().<Runnable>map(chunk -> () -> chunk.make(steps, madeSize)).toList());
      // rows that make many, or wide ones: the workers finish smaller chunks of them
      final int done = chunks.stream().mapToInt(chunk -> chunk.done).sum() / chunks.size();
      if (chunks.stream().anyMatch(chunk -> chunk.done < chunk.rows.size()))
        chunkRows = Math.max(LEAST, done);
      else if (chunks.stream().allMatch(chunk -> chunk.made.size() < MOST / 2 && chunk.bytes < MOST_BYTES / 2))
        chunkRows = Math.min(CHUNK, 2 * chunkRows);
    }

    @Override
    public Object[] next() {
      if (!hasNext())
        throw new NoSuchElementException();
      return current.next();
    }
  }

  /** What the steps still have when a read that took the rows through them is over. */
  static Iterator<Object[]> leftOf(final RowSteps steps) {
    return over(Collections.emptyIterator(), steps);
  }
}
