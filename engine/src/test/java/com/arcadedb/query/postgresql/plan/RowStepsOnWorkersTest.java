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
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.plan.join.RowSize;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Several threads take rows that are read already through the steps after them (fork issue #809): the rows are those of one thread. */
class RowStepsOnWorkersTest {
  /** The rows of a batch, as {@code RowSteps} reads them ahead. */
  private static final int BATCH = 512 * 32;

  /** Makes {@code times} rows of a row, and fails at the number {@code failing}. */
  private static final class Repeat extends RowSteps {
    private final int           times;
    private final int           failing;
    private final boolean       pure;
    private final AtomicInteger taken     = new AtomicInteger();
    private final Thread        test      = Thread.currentThread();
    private final AtomicInteger takenHere = new AtomicInteger();
    private final Set<Thread>   threads   = ConcurrentHashMap.newKeySet();

    private Repeat(final int times, final int failing, final boolean pure, final RowSteps next) {
      super(next);
      this.times = times;
      this.failing = failing;
      this.pure = pure;
    }

    @Override
    protected void make(final Object[] row, final Consumer<Object[]> out) {
      taken.incrementAndGet();
      if (Thread.currentThread() == test)
        takenHere.incrementAndGet();
      threads.add(Thread.currentThread());
      final int number = (Integer) row[0];
      // every third row is dropped
      for (int i = 0; i < (number % 3 == 0 ? 0 : times); i++) {
        if (number == failing && i == times - 1)
          throw new IllegalArgumentException("row " + number);
        out.accept(new Object[] { number, i });
      }
    }

    @Override
    protected Iterator<Object[]> left() {
      return Collections.singletonList(new Object[] { -1, times }).iterator();
    }

    @Override
    public boolean isPure() {
      return pure && next.isPure();
    }

    @Override
    public RowSteps again() {
      return new Repeat(times, failing, pure, next.again());
    }
  }

  private static Iterator<Object[]> input(final int rows) {
    return IntStream.range(0, rows).mapToObj(i -> new Object[] { i }).iterator();
  }

  private static List<List<Object>> read(final Iterator<Object[]> rows) {
    final List<List<Object>> all = new ArrayList<>();
    rows.forEachRemaining(row -> all.add(List.of(row)));
    return all;
  }

  /** Runs the tasks on four threads, and counts how often. */
  private static Consumer<List<Runnable>> on(final ExecutorService threads, final AtomicInteger rounds) {
    return tasks -> {
      rounds.incrementAndGet();
      for (final Future<?> run : tasks.stream().map(threads::submit).toList())
        try {
          run.get(1, TimeUnit.MINUTES);
        } catch (final Exception e) {
          throw new IllegalStateException(e);
        }
    };
  }

  @Test
  void theRowsAndTheirOrderAreThoseOfOneThread() {
    try (final ExecutorService threads = Executors.newFixedThreadPool(4)) {
      for (final int size : new int[] { 0, 1, 512, 513, BATCH, BATCH + 1, 3 * BATCH + 700 })
        for (final int times : new int[] { 1, 3, 40 }) {
          final Repeat steps = new Repeat(times, -1, true, RowSteps.where(new Even(), RowSteps.NONE));
          final AtomicInteger rounds = new AtomicInteger();
          final List<List<Object>> many = read(RowSteps.over(input(size), 0, RowSize.ANY, steps, on(threads, rounds)));
          final String as = size + " rows, each " + times + " times";
          assertThat(many.equals(read(RowSteps.over(input(size), steps.again())))).as(as).isTrue();
          // a batch of one piece is left to this thread
          if (times < 40)
            assertThat(rounds).as(as).hasValue(size <= 512 ? 0 : size <= BATCH + 1 ? 1 : 4);
          else if (size > BATCH + 1)
            // each worker finishes few rows of its first piece, so the next pieces are smaller, and the workers finish most of them
            assertThat(steps.takenHere.get()).as(as).isLessThan(BATCH + BATCH / 8);
          assertThat(steps.taken).as(as).hasValue(size);
          assertThat(steps.threads.contains(Thread.currentThread())).as(as).isEqualTo(size > 0 && (size <= 512 || times == 40 || size == BATCH + 1));
        }
    }
  }

  private record Even() implements Evaluable {
    @Override
    public PgType type() {
      return PgType.BOOL;
    }

    @Override
    public boolean isPure() {
      return true;
    }

    @Override
    public Object eval(final Object[] row) {
      return (Integer) row[1] % 2 == 0;
    }
  }

  /** A row that gives very many is not made of all the rows that are read ahead before the first one is asked for. */
  @Test
  void theWorkersStopWhenTheyMadeMany() {
    try (final ExecutorService threads = Executors.newFixedThreadPool(4)) {
      final Repeat steps = new Repeat(1_000, -1, true, RowSteps.NONE);
      final Iterator<Object[]> rows = RowSteps.over(input(BATCH), 0, RowSize.ANY, steps, on(threads, new AtomicInteger()));
      assertThat(rows.hasNext()).isTrue();
      // 2,048 rows for each of the 32 pieces, of which a row gives 1,000 or none
      assertThat(steps.taken.get()).isBetween(32 * 3, 32 * 5);
    }
  }

  /** A row that makes more rows than a worker may hold is given up there, and none of its rows comes twice. */
  @Test
  void aRowThatMakesVeryManyIsLeftToTheStatementsThread() {
    try (final ExecutorService threads = Executors.newFixedThreadPool(4)) {
      final Repeat steps = new Repeat(5_000, -1, true, RowSteps.NONE);
      final Iterator<Object[]> rows = RowSteps.over(input(1_100), 0, RowSize.ANY, steps, on(threads, new AtomicInteger()));
      final int[] next = { 1, 0 };
      long count = 0;
      for (; rows.hasNext(); count++) {
        final Object[] row = rows.next();
        if ((Integer) row[0] < 0)
          break;
        assertThat((Integer) row[0] == next[0] && (Integer) row[1] == next[1]).as("row %d", count).isTrue();
        if (++next[1] == 5_000) {
          next[1] = 0;
          next[0] += next[0] % 3;
        }
      }
      assertThat(count).isEqualTo(733L * 5_000);
      // the first rows of the three pieces were tried by the workers too: 0 and 1, 512, and 1,024
      assertThat(steps.taken).hasValue(1_100 + 3);
    }
  }

  /** Wide rows are not read ahead by the thousand. */
  @Test
  void theRowsReadAheadAreLimitedByTheirBytes() {
    final String wide = "x".repeat(500_000);
    final AtomicInteger read = new AtomicInteger();
    final AtomicInteger rounds = new AtomicInteger();
    try (final ExecutorService threads = Executors.newFixedThreadPool(4)) {
      final Iterator<Object[]> input = IntStream.range(0, 5_000).mapToObj(i -> {
        read.incrementAndGet();
        return new Object[] { i, wide };
      }).iterator();
      final Iterator<Object[]> rows = RowSteps.over(input, 1_000, RowSize.ANY, new Repeat(1, -1, true, RowSteps.NONE), on(threads, rounds));
      assertThat(rows.hasNext()).isTrue();
      // those in memory already are not counted
      assertThat(read.get()).isBetween(1_010, 1_020);
      for (int i = 0; i < 1_000; i++)
        rows.next();
      assertThat(read.get()).isBetween(1_500, 1_540);
      assertThat(read(rows)).hasSize(5_000 - 1_667 + 1 - 1_000);
      // a piece ends early when its rows are wide, so several threads have some of them
      assertThat(rounds.get()).isGreaterThan(200);
    }
  }

  @Test
  void anErrorComesAfterTheRowsBeforeIt() {
    try (final ExecutorService threads = Executors.newFixedThreadPool(4)) {
      final int failing = BATCH + 1_000;
      assertThat(failing % 3).isNotZero();
      final Iterator<Object[]> rows = RowSteps.over(input(3 * BATCH), 0, RowSize.ANY, new Repeat(2, failing, true, RowSteps.NONE), on(threads, new AtomicInteger()));
      final List<Integer> numbers = new ArrayList<>();
      assertThatThrownBy(() -> rows.forEachRemaining(row -> numbers.add((Integer) row[0]))).isInstanceOf(IllegalArgumentException.class)
          .hasMessage("row " + failing);
      assertThat(numbers).isEqualTo(
          IntStream.range(0, failing).filter(number -> number % 3 != 0).flatMap(number -> IntStream.of(number, number)).boxed().toList());
    }
  }

  @Test
  void stepsOfTheStatementsThreadStayThere() {
    final Repeat steps = new Repeat(1, -1, false, RowSteps.NONE);
    final List<List<Object>> rows = read(RowSteps.over(input(2 * BATCH), 0, RowSize.ANY, steps, tasks -> {
      throw new IllegalStateException("on other threads");
    }));
    assertThat(rows).hasSize(2 * BATCH - (2 * BATCH + 2) / 3 + 1);
    assertThat(steps.threads).containsExactly(Thread.currentThread());
  }
}
