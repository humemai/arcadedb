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

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Iterator;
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

  /** What the steps still have when a read that took the rows through them is over. */
  static Iterator<Object[]> leftOf(final RowSteps steps) {
    return over(Collections.emptyIterator(), steps);
  }
}
