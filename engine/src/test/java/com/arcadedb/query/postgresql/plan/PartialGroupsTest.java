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
import com.arcadedb.query.postgresql.plan.SelectPlan.AggregateSpec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The memory of the groups that the workers of a parallel scan make, and the order they are put together in (fork issue #757). */
class PartialGroupsTest {
  private static final Evaluable[] BY_FIRST = { new Evaluable.Slot(PgType.INT4, 0) };

  private static AggregateSpec max() {
    return new AggregateSpec("max", PgType.TEXT, PgType.TEXT, new Evaluable.Slot(PgType.TEXT, 1), false, null);
  }

  private static List<Object[]> rows(final PartialGroups groups) {
    final List<Object[]> rows = new ArrayList<>();
    groups.rows(null).forEachRemaining(rows::add);
    return rows;
  }

  /** Each part has groups of its own, but the parts that are over are put together while the others are read. */
  @Test
  void theMemoryHoldsTheGroupsAndNotTheGroupsOfEveryPart() {
    final PartialGroups groups = new PartialGroups(BY_FIRST, List.of(max()), 64 * 1024, null);
    final PartialGroups.Worker one = groups.newWorker();
    final PartialGroups.Worker two = groups.newWorker();
    for (int part = 0; part < 1000; part++)
      for (int k = 0; k < 100; k++)
        (part % 2 == 0 ? one : two).add(part, new Object[] { 19 - k % 20, "text " + part });
    assertThat(groups.finish()).isEqualTo(100_000);
    final List<Object[]> rows = rows(groups);
    assertThat(rows).hasSize(20);
    // in the order of their first row
    assertThat(rows.get(0)).containsExactly(19, "text 999");
    assertThat(rows.get(19)).containsExactly(0, "text 999");
  }

  /** The worker of an early part is slow: the groups of the parts after it wait, and count. */
  @Test
  void theWorkersGiveUpOverTheMemory() {
    final PartialGroups groups = new PartialGroups(BY_FIRST, List.of(max()), 64 * 1024, null);
    final PartialGroups.Worker slow = groups.newWorker();
    final PartialGroups.Worker fast = groups.newWorker();
    slow.add(0, new Object[] { 1, "a" });
    assertThatThrownBy(() -> {
      for (int part = 1; part < 1000; part++)
        for (int k = 0; k < 20; k++)
          fast.add(part, new Object[] { k, "b" });
    }).isInstanceOf(PartialGroups.GivenUp.class);
    // and the other worker stops with it
    assertThatThrownBy(() -> slow.add(0, new Object[] { 1, "a" })).isInstanceOf(PartialGroups.GivenUp.class);
  }

  /** The days of a year are few groups, though 1,000 rows are nearly all of another day. A group for each row is too many. */
  @Test
  void theWorkersGiveUpWhenThereAreManyGroups() {
    final PartialGroups days = new PartialGroups(BY_FIRST, List.of(max()), 64 * 1024 * 1024, null);
    final PartialGroups.Worker worker = days.newWorker();
    for (int i = 0; i < 100_000; i++)
      worker.add(i / 10_000, new Object[] { i % 365, "a" });
    assertThat(days.finish()).isEqualTo(100_000);
    assertThat(rows(days)).hasSize(365);

    // in one large part, and in parts of a few rows each
    for (final int rowsOfPart : new int[] { 100_000, 100 }) {
      final PartialGroups many = new PartialGroups(BY_FIRST, List.of(max()), 64 * 1024 * 1024, null);
      final PartialGroups.Worker other = many.newWorker();
      assertThatThrownBy(() -> {
        for (int i = 0; i < 100_000; i++)
          other.add(i / rowsOfPart, new Object[] { i, "a" });
      }).as("parts of %d rows", rowsOfPart).isInstanceOf(PartialGroups.GivenUp.class);
    }
  }

  /** Many threads put many groups together, in the order of the first row of each. */
  @Test
  void manyWorkersDoNotGiveUpWhenThereAreManyGroups() throws Exception {
    final int parts = 200;
    final int size = 1_000;
    final PartialGroups groups = new PartialGroups(BY_FIRST, List.of(max()), 256 * 1024 * 1024, null);
    groups.begin(8, 0);
    final AtomicInteger next = new AtomicInteger();
    try (final ExecutorService threads = Executors.newFixedThreadPool(8)) {
      final List<Future<?>> runs = new ArrayList<>();
      for (int w = 0; w < 8; w++) {
        final PartialGroups.Worker worker = groups.newWorker();
        runs.add(threads.submit(() -> {
          for (int part; (part = next.getAndIncrement()) < parts; ) {
            worker.nextUnit(part);
            // half of the keys of a part are those of the one before it
            for (int i = 0; i < size; i++)
              worker.accept(new Object[] { part * size / 2 + i, "text " + part });
          }
          worker.nextUnit(parts);
        }));
      }
      for (final Future<?> run : runs)
        run.get(1, TimeUnit.MINUTES);
      assertThat(groups.finish(tasks -> tasks.stream().map(threads::submit).toList().forEach(task -> {
        try {
          task.get(1, TimeUnit.MINUTES);
        } catch (final Exception e) {
          throw new IllegalStateException(e);
        }
      }))).isEqualTo((long) parts * size);
    }
    final List<Object[]> rows = rows(groups);
    assertThat(rows).hasSize((parts + 1) * size / 2);
    for (int i = 0; i < rows.size(); i++)
      assertThat(rows.get(i)[0]).isEqualTo(i);
    // the largest text of the two parts that a key is in
    assertThat(rows.get(4_999)[1]).isEqualTo("text 9");
    assertThat(rows.get(5_000)[1]).isEqualTo("text 9");
  }

  /** The largest value of each part is kept until the parts are put together, without a GROUP BY too. */
  @Test
  void largeValuesCount() {
    final PartialGroups groups = new PartialGroups(new Evaluable[0], List.of(max()), 1024 * 1024, null);
    final PartialGroups.Worker slow = groups.newWorker();
    final PartialGroups.Worker fast = groups.newWorker();
    slow.add(0, new Object[] { 1, "a" });
    assertThatThrownBy(() -> {
      for (int part = 1; part < 100; part++)
        fast.add(part, new Object[] { 1, "b".repeat(100_000) + part });
    }).isInstanceOf(PartialGroups.GivenUp.class);
  }

  /** Of two equal values the first is the answer, and a group has the key values of its first row, whichever part is over first. */
  @Test
  void theFirstRowDecidesBetweenEqualValues() {
    final AggregateSpec min = new AggregateSpec("min", PgType.NUMERIC, PgType.NUMERIC, new Evaluable.Slot(PgType.NUMERIC, 1), false, null);
    final PartialGroups groups = new PartialGroups(new Evaluable[] { new Evaluable.Slot(PgType.NUMERIC, 0) }, List.of(min), 1024 * 1024, null);
    final PartialGroups.Worker one = groups.newWorker();
    final PartialGroups.Worker two = groups.newWorker();
    two.add(1, new Object[] { new BigDecimal("1.00"), new BigDecimal("2") });
    two.add(2, new Object[] { new BigDecimal("3"), new BigDecimal("4") });
    one.add(0, new Object[] { new BigDecimal("1.0"), new BigDecimal("2.0") });
    assertThat(groups.finish()).isEqualTo(3);
    final List<Object[]> rows = rows(groups);
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0)[0].toString()).isEqualTo("1.0");
    assertThat(rows.get(0)[1].toString()).isEqualTo("2.0");
  }
}
