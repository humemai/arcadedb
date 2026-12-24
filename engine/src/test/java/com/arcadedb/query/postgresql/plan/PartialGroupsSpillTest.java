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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.SelectPlan.AggregateSpec;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.SplitFiles;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The groups that the workers of a parallel scan make go to temporary files when they are over the memory cap (fork issue #766). Each
 * answer is compared with the one for a cap that holds all groups.
 */
class PartialGroupsSpillTest extends TestHelper {
  private static final long       LARGE = 1L << 30;
  private static final Evaluable  KEY   = new Evaluable.Slot(PgType.NUMERIC, 0);
  private static final Evaluable  TEXT  = new Evaluable.Slot(PgType.TEXT, 1);
  private static final Evaluable  VALUE = new Evaluable.Slot(PgType.NUMERIC, 2);
  private static final List<AggregateSpec> SPECS = List.of(new AggregateSpec("count", PgType.INT8, PgType.TEXT, TEXT, false, null),
      new AggregateSpec("sum", PgType.NUMERIC, PgType.NUMERIC, VALUE, false, null),
      new AggregateSpec("avg", PgType.NUMERIC, PgType.NUMERIC, VALUE, false, null),
      new AggregateSpec("min", PgType.NUMERIC, PgType.NUMERIC, VALUE, false, null),
      new AggregateSpec("max", PgType.TEXT, PgType.TEXT, TEXT, false, null));

  private record Run(List<String> rows, long written) {
  }

  /** Three workers read {@code parts} parts in turn, each of {@code size} rows whose keys are met again in later parts. */
  private Run run(final int parts, final int size, final int keys, final long cap, final Evaluable having) {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY, TEXT }, SPECS, cap, files);
      final PartialGroups.Worker[] workers = { groups.newWorker(), groups.newWorker(), groups.newWorker() };
      for (int part = 0; part < parts; part++) {
        for (int i = 0; i < size; i++) {
          final int key = (part * size / 4 + i / 4) % keys;
          // the scale of a key differs between the rows of its group: the answer has that of the first row
          final BigDecimal number = BigDecimal.valueOf(key).setScale((part + i) % 3);
          workers[part % 3].add(part, new Object[] { key % 97 == 0 ? null : number, key % 5 == 0 ? null : "t" + key,
              i % 7 == 0 ? null : BigDecimal.valueOf(part * i, part % 2) });
        }
        // on one thread none can wait for another
        workers[part % 3].nextUnit(part + 3);
      }
      assertThat(groups.finish()).isEqualTo((long) parts * size);
      final List<String> rows = new ArrayList<>();
      groups.rows(having).forEachRemaining(row -> rows.add(Arrays.toString(row)));
      final long written = files.written();
      // each file is deleted when it is read
      assertThat(files.openFiles()).isZero();
      rows.sort(null);
      return new Run(rows, written);
    }
  }

  @Test
  void theGroupsOfFilesAreThoseOfTheMemory() {
    for (final long cap : new long[] { 400_000, 100_000 }) {
      final Run large = run(300, 40, 2_000, LARGE, null);
      final Run small = run(300, 40, 2_000, cap, null);
      assertThat(large.written()).isZero();
      assertThat(small.written()).as("cap %d", cap).isPositive();
      assertThat(large.rows()).hasSizeGreaterThan(1_500);
      assertThat(small.rows()).as("cap %d", cap).isEqualTo(large.rows());
    }
  }

  @Test
  void havingIsTestedOnWholeGroups() {
    // min(value) = 0: a part of a group can have it when the group has not, and the other way round
    final Evaluable having = new Evaluable.Node(PgType.BOOL, row -> ((Long) row[2]) > 5 && row[5] != null && ((BigDecimal) row[5]).signum() > 0);
    final Run large = run(300, 40, 2_000, LARGE, having);
    assertThat(large.rows()).isNotEmpty().hasSizeLessThan(run(300, 40, 2_000, LARGE, null).rows().size());
    assertThat(run(300, 40, 2_000, 100_000, having).rows()).isEqualTo(large.rows());
  }

  /** One worker is slow, and what the others read does not fit until its part is done: they wait for it. */
  @Test
  void theWorkersWaitForTheFirstPart() throws Exception {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, SPECS.subList(0, 1), 100_000, files);
      groups.waitAtMost(TimeUnit.MINUTES.toNanos(1));
      final PartialGroups.Worker slow = groups.newWorker();
      final PartialGroups.Worker fast = groups.newWorker();
      slow.add(0, new Object[] { BigDecimal.ZERO, "a" });
      final CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> {
        for (int i = 0; i < 8_000; i++)
          fast.add(1 + i / 100, new Object[] { BigDecimal.valueOf(i / 4), "b" });
      });
      assertThatThrownBy(() -> reading.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
      // it takes no other part: that is told too
      slow.nextUnit(81);
      reading.get(1, TimeUnit.MINUTES);
      assertThat(groups.finish()).isEqualTo(8_001);
      final List<Object[]> rows = new ArrayList<>();
      groups.rows(null).forEachRemaining(rows::add);
      assertThat(files.written()).isPositive();
      assertThat(rows).hasSize(2_000);
      assertThat(rows).contains(new Object[] { BigDecimal.ZERO, 5L }, new Object[] { BigDecimal.TEN, 4L });
    }
  }

  /** Many threads put many groups together, in the order of the first row of each. */
  @Test
  void manyWorkersDoNotGiveUpWhenThereAreManyGroups() throws Exception {
    final int parts = 200;
    final int size = 1_000;
    final TemporaryFiles files = new TemporaryFiles(database);
    final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, SPECS.subList(SPECS.size() - 1, SPECS.size()), 256 * 1024 * 1024, files);
    final AtomicInteger next = new AtomicInteger();
    try (final ExecutorService threads = Executors.newFixedThreadPool(8)) {
      final List<Future<?>> runs = new ArrayList<>();
      // all of them before the first one runs: with fewer than four it would give up
      final List<PartialGroups.Worker> workers = IntStream.range(0, 8).mapToObj(w -> groups.newWorker()).toList();
      for (final PartialGroups.Worker worker : workers) {
        runs.add(threads.submit(() -> {
          for (int part; (part = next.getAndIncrement()) < parts; ) {
            worker.nextUnit(part);
            // half of the keys of a part are those of the one before it
            for (int i = 0; i < size; i++)
              worker.accept(new Object[] { BigDecimal.valueOf(part * size / 2 + i), "text " + part });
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
    final List<Object[]> rows = new ArrayList<>();
    groups.rows(null).forEachRemaining(rows::add);
    assertThat(files.written()).isZero();
    files.close();
    assertThat(rows).hasSize((parts + 1) * size / 2);
    for (int i = 0; i < rows.size(); i++)
      assertThat(rows.get(i)[0]).isEqualTo(BigDecimal.valueOf(i));
    // the largest text of the two parts that a key is in
    assertThat(rows.get(4_999)[1]).isEqualTo("text 9");
    assertThat(rows.get(5_000)[1]).isEqualTo("text 9");
  }

  /** The parts of {@link #addOnThreads}, their rows, and the threads. */
  private static final int PARTS   = 300;
  private static final int SIZE    = 1_000;
  private static final int THREADS = 8;

  /** Eight threads add rows with many keys: half of those of a part are in the one before it too. */
  private static List<Future<?>> addOnThreads(final PartialGroups groups, final ExecutorService threads) {
    groups.waitAtMost(TimeUnit.MINUTES.toNanos(1));
    final List<PartialGroups.Worker> workers = IntStream.range(0, THREADS).mapToObj(w -> groups.newWorker()).toList();
    final AtomicInteger next = new AtomicInteger();
    final List<Future<?>> runs = new ArrayList<>();
    for (final PartialGroups.Worker worker : workers)
      runs.add(threads.submit(() -> {
        for (int part; (part = next.getAndIncrement()) < PARTS; ) {
          worker.nextUnit(part);
          for (int i = 0; i < SIZE; i++)
            worker.accept(new Object[] { BigDecimal.valueOf(part * SIZE / 2 + i), "text " + part % 7, BigDecimal.valueOf(i) });
        }
        worker.nextUnit(PARTS);
        return null;
      }));
    return runs;
  }

  /** Several threads write to the files at the same time, each to those of the slices whose locks it has. */
  @Test
  void theGroupsThatManyThreadsWriteAreThoseOfTheMemory() throws Exception {
    final List<List<String>> answers = new ArrayList<>();
    for (final long cap : new long[] { LARGE, 16 * 1024 * 1024 })
      try (final TemporaryFiles files = new TemporaryFiles(database); final ExecutorService threads = Executors.newFixedThreadPool(THREADS)) {
        final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, SPECS, cap, files);
        for (final Future<?> run : addOnThreads(groups, threads))
          run.get(1, TimeUnit.MINUTES);
        assertThat(groups.finish()).isEqualTo((long) PARTS * SIZE);
        final List<String> rows = new ArrayList<>();
        groups.rows(null).forEachRemaining(row -> rows.add(Arrays.toString(row)));
        rows.sort(null);
        answers.add(rows);
        assertThat(files.written() > 0).as("cap %d", cap).isEqualTo(cap < LARGE);
        assertThat(files.openFiles()).isZero();
      }
    assertThat(answers.get(0)).hasSize((PARTS + 1) * SIZE / 2);
    assertThat(answers.get(1).equals(answers.get(0))).isTrue();
  }

  /** The work is given up while other threads still write: none of them opens a file, or counts bytes, after that. */
  @Test
  void nothingIsWrittenAfterTheWorkIsGivenUp() {
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 2L);
    try (final TemporaryFiles files = new TemporaryFiles(database); final ExecutorService threads = Executors.newFixedThreadPool(THREADS)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, SPECS, 16 * 1024 * 1024, files);
      final List<Future<?>> runs = addOnThreads(groups, threads);
      while (files.openFiles() < SplitFiles.COUNT / 2 && !runs.stream().allMatch(Future::isDone))
        Thread.onSpinWait();
      assertThat(files.openFiles()).isPositive();
      groups.discard();
      assertThat(files.openFiles()).isZero();
      for (final Future<?> run : runs)
        assertThatThrownBy(() -> run.get(1, TimeUnit.MINUTES)).hasCauseInstanceOf(PartialGroups.GivenUp.class);
      assertThat(files.openFiles()).isZero();
      assertThat(files.written()).isZero();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
  }

  /** The rows of an outer join without a partner come after those of all workers: their groups go to files like the others. */
  @Test
  void theLastRowsAreGroupedInFilesToo() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, SPECS.subList(0, 1), 8_000_000, files);
      final PartialGroups.Worker worker = groups.newWorker();
      worker.add(0, new Object[] { BigDecimal.ZERO, "a" });
      worker.nextUnit(1);
      groups.addLast(IntStream.range(0, 100_000).mapToObj(i -> new Object[] { BigDecimal.valueOf(i), "b" }).iterator());
      assertThat(groups.finish()).isEqualTo(100_001);
      final List<Object[]> rows = new ArrayList<>();
      groups.rows(null).forEachRemaining(rows::add);
      assertThat(files.written()).isPositive();
      assertThat(rows).hasSize(100_000).contains(new Object[] { BigDecimal.ZERO, 2L });
    }
  }

  /** The limit of the files is met when the last buffers are written: that is work given up too, not an error of the statement. */
  @Test
  void overTheLimitOfTheFilesAtTheEnd() {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY, TEXT }, SPECS, 200_000, files);
      final PartialGroups.Worker worker = groups.newWorker();
      int i = 0;
      for (; files.openFiles() == 0; i++)
        worker.add(i / 100, new Object[] { BigDecimal.valueOf(i / 4), "text " + i / 4, BigDecimal.ONE });
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
      assertThatThrownBy(groups::finish).isInstanceOf(PartialGroups.GivenUp.class);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
  }

  /** The limit of the files is met by a worker: it gives up, the thread of the statement goes on without this, and no file is left. */
  @Test
  void overTheLimitOfTheFilesTheWorkersGiveUp() {
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 1L);
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY, TEXT }, SPECS, 200_000, files);
      final PartialGroups.Worker worker = groups.newWorker();
      // a join below the groups writes a file before the first group: that counts on
      final SplitFiles ofJoin = new SplitFiles(files, new BuildMemory(200_000), 0);
      for (int i = 0; i < 1_000; i++)
        ofJoin.write(i, new Object[] { "row " + i });
      ofJoin.finish();
      final long before = files.written();
      final int open = files.openFiles();
      assertThat(before).isPositive();
      assertThatThrownBy(() -> {
        for (int i = 0; i < 1_000_000; i++)
          worker.add(i / 100, new Object[] { BigDecimal.valueOf(i / 4), "text " + i / 4, BigDecimal.ONE });
      }).isInstanceOf(PartialGroups.GivenUp.class);
      assertThat(files.written()).isGreaterThan(before);
      groups.discard();
      assertThat(files.openFiles()).isEqualTo(open);
      // the statement has all that was left of the limit for doing it another way
      assertThat(files.written()).isEqualTo(before);
      // a worker that has not stopped yet, as after a cancel of the statement, opens no file
      assertThatThrownBy(() -> worker.add(1_000_001, new Object[] { BigDecimal.ONE, "a", BigDecimal.ONE })).isInstanceOf(PartialGroups.GivenUp.class);
      assertThat(files.openFiles()).isEqualTo(open);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
  }
}
