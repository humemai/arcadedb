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

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.SelectPlan.AggregateSpec;
import com.arcadedb.query.postgresql.plan.join.SplitFiles;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Several threads test {@code HAVING} and read the files of groups that did not fit in memory (fork issue #808). Which
 * groups are in files differs from run to run, so an answer is compared with the groups that are to come, and its order with that of the
 * files.
 */
class GroupFilesReadByManyTest extends TestHelper {
  private static final Evaluable           KEY   = new Evaluable.Slot(PgType.INT4, 0);
  private static final Evaluable           VALUE = new Evaluable.Slot(PgType.INT4, 1);
  private static final List<AggregateSpec> SPECS = List.of(new AggregateSpec("count", PgType.INT8, PgType.INT4, VALUE, false, null),
      new AggregateSpec("max", PgType.INT4, PgType.INT4, VALUE, false, null));

  /** The condition {@code test(key)}, which says itself whether any thread may test it. */
  private record Having(IntPredicate test, boolean isPure) implements Evaluable {
    @Override
    public PgType type() {
      return PgType.BOOL;
    }

    @Override
    public Object eval(final Object[] row) {
      return test.test((Integer) row[0]);
    }
  }

  /**
   * @param batches how many files were read at the same time, for each such time
   * @param after   the row of the answer that was the last one taken when that began, -1 for none
   */
  private record Answer(List<Object[]> rows, RuntimeException error, List<Integer> batches, List<Integer> after, long written) {
    int key(final int row) {
      return (Integer) rows.get(row)[0];
    }

    /** Where the rows of files begin, or a later one of the first file: the rows of the memory come first, in the order of their keys. */
    int rowsOfFiles() {
      int row = 1;
      while (row < rows.size() && key(row) > key(row - 1))
        ++row;
      return row;
    }

    /** Whether the rows are those of keys that are {@code asked}, each with its two rows counted. */
    void isOf(final int[] keys, final IntPredicate asked) {
      final Map<Integer, Integer> last = new HashMap<>();
      for (int i = 0; i < keys.length; i++)
        if (asked.test(keys[i]))
          last.put(keys[i], keys.length + i);
      assertThat(rows).hasSize(last.size()).allMatch(row -> (Long) row[1] == 2 && row[2].equals(last.remove((Integer) row[0])));
    }

    /** Whether the files come one after the other, each in the order of its keys. */
    void isInOrderOfFiles() {
      final int from = rowsOfFiles();
      assertThat(from).isLessThan(rows.size());
      for (int row = from + 1; row < rows.size(); row++) {
        final int file = fileOf(key(row)) - fileOf(key(row - 1));
        assertThat(file > 0 || file == 0 && key(row) > key(row - 1)).as("row %d", row).isTrue();
      }
    }
  }

  private static int fileOf(final int key) {
    return SplitFiles.fileOf(List.of(key), 0);
  }

  /** The groups of the keys, each with two rows that are far apart. */
  private Answer answer(final int[] keys, final long cap, final Evaluable having) throws Exception {
    final List<Integer> batches = new ArrayList<>();
    final List<Integer> after = new ArrayList<>();
    final List<Object[]> rows = new ArrayList<>();
    try (final TemporaryFiles files = new TemporaryFiles(database); final ExecutorService threads = Executors.newFixedThreadPool(4)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, SPECS, cap, files);
      groups.answerWith(tasks -> {
        batches.add(tasks.size());
        after.add(rows.size() - 1);
        for (final Future<?> task : tasks.stream().map(threads::submit).toList())
          try {
            task.get(1, TimeUnit.MINUTES);
          } catch (final Exception e) {
            throw new IllegalStateException(e);
          }
      });
      // with fewer than four workers it would give up
      final PartialGroups.Worker worker = groups.newWorker();
      for (int i = 0; i < 3; i++)
        groups.newWorker().nextUnit(Integer.MAX_VALUE);
      for (int i = 0; i < 2 * keys.length; i++)
        worker.add(i / 500, new Object[] { keys[i % keys.length], i });
      groups.finish();
      RuntimeException error = null;
      try {
        for (final Iterator<Object[]> left = groups.rows(having); left.hasNext(); )
          rows.add(left.next());
        // each file is deleted when it is read
        assertThat(files.openFiles()).isZero();
      } catch (final IllegalArgumentException e) {
        error = e;
      }
      return new Answer(rows, error, batches, after, files.written());
    }
  }

  @Test
  void theFilesThatFitTogetherAreReadAtTheSameTime() throws Exception {
    final int[] keys = IntStream.range(0, 20_000).toArray();
    for (final IntPredicate asked : List.<IntPredicate>of(key -> true, key -> key % 3 == 1)) {
      final Answer answer = answer(keys, 2_000_000, new Having(asked, true));
      assertThat(answer.written()).isPositive();
      answer.isOf(keys, asked);
      answer.isInOrderOfFiles();
      // the first file alone, and the other 31 in batches
      assertThat(answer.batches()).hasSizeBetween(2, 15);
      assertThat(answer.batches().stream().mapToInt(Integer::intValue).sum()).isBetween(30, 31);
    }
  }

  /** One file has more groups than fit in a share of the memory, and in all of it: it is read alone in its turn, and split again. */
  @Test
  void aFileThatIsLargerThanTheOthersIsReadAlone() throws Exception {
    final int[] keys = IntStream.range(0, 400_000).filter(key -> key < 10_000 || fileOf(key) == 9).toArray();
    final Answer answer = answer(keys, 1_500_000, null);
    answer.isOf(keys, key -> true);
    assertThat(answer.batches()).isNotEmpty();
    // while the files of its split are read, the answers of the files after it are in memory: no others are read ahead
    assertThat(answer.after()).noneMatch(row -> fileOf(answer.key(row)) == 9);
    for (int row = answer.rowsOfFiles() + 1; row < answer.rows().size(); row++)
      assertThat(fileOf(answer.key(row))).isGreaterThanOrEqualTo(fileOf(answer.key(row - 1)));
  }

  /** The largest text of each key comes last and is long, so a file needs far more memory at its end than its first rows tell. */
  @Test
  void theTextsThatMaxKeepsAreCounted() throws Exception {
    final Evaluable text = new Evaluable.Slot(PgType.TEXT, 1);
    final List<AggregateSpec> max = List.of(new AggregateSpec("max", PgType.TEXT, PgType.TEXT, text, false, null));
    // the memory is full before the first key whose text gets longer
    final int keys = 10_000;
    final int growing = 5_000;
    final List<Integer> batches = new ArrayList<>();
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      final PartialGroups groups = new PartialGroups(new Evaluable[] { KEY }, max, 2_000_000, files);
      groups.answerWith(tasks -> {
        batches.add(tasks.size());
        tasks.forEach(Runnable::run);
      });
      final PartialGroups.Worker worker = groups.newWorker();
      for (int i = 0; i < 3; i++)
        groups.newWorker().nextUnit(Integer.MAX_VALUE);
      for (int i = 0; i < 2 * keys; i++)
        worker.add(i / 100, new Object[] { i % keys, i < keys || i % keys < growing ? "a" : "b".repeat(2_000) });
      groups.finish();
      final Map<Integer, Integer> lengths = new HashMap<>();
      groups.rows(null).forEachRemaining(row -> lengths.put((Integer) row[0], ((String) row[1]).length()));
      assertThat(lengths).hasSize(keys).allSatisfy((key, length) -> assertThat(length).isEqualTo(key < growing ? 1 : 2_000));
      assertThat(files.openFiles()).isZero();
    }
    // a file has about 160 texts of 4,000 bytes: two or three such files fit, and not the 25 or so that short texts would let through
    assertThat(batches).isNotEmpty().allMatch(size -> size <= 4);
  }

  @Test
  void anErrorComesAfterTheRowsOfTheFilesBefore() throws Exception {
    final int[] keys = IntStream.range(0, 20_000).toArray();
    final int failing = IntStream.range(19_000, 20_000).filter(key -> fileOf(key) == 20).findFirst().orElseThrow();
    final Answer answer = answer(keys, 2_000_000, new Having(key -> {
      if (key == failing)
        throw new IllegalArgumentException("key " + key);
      return true;
    }, true));
    assertThat(answer.error()).hasMessage("key " + failing);
    assertThat(answer.batches()).isNotEmpty();
    answer.isInOrderOfFiles();
    assertThat(fileOf(answer.key(answer.rows().size() - 1))).isEqualTo(19);
    assertThat(answer.rows().stream().mapToInt(row -> (Integer) row[0]).filter(key -> fileOf(key) < 20))
        .containsExactlyInAnyOrderElementsOf(IntStream.range(0, 20_000).filter(key -> fileOf(key) < 20).boxed().toList());
  }

  /** The groups are all in memory, where they are tested once by the threads and the ones that are left once more in their order. */
  @Test
  void theGroupsInMemoryAreDroppedByTheWorkers() throws Exception {
    final Thread test = Thread.currentThread();
    final int[] keys = IntStream.range(0, 20_000).toArray();
    final AtomicInteger here = new AtomicInteger();
    final Answer answer = answer(keys, 1L << 30, new Having(key -> {
      if (Thread.currentThread() == test)
        here.incrementAndGet();
      return key % 100 == 7;
    }, true));
    assertThat(answer.written()).isZero();
    answer.isOf(keys, key -> key % 100 == 7);
    assertThat(answer.rowsOfFiles()).as("rows in the order of their keys").isEqualTo(200);
    assertThat(here).hasValue(200);
    assertThat(answer.batches()).containsExactly(SplitFiles.COUNT);

    final Answer failed = answer(keys, 1L << 30, new Having(key -> {
      if (key > 5_000)
        throw new IllegalArgumentException("key " + key);
      return true;
    }, true));
    assertThat(failed.error()).hasMessage("key 5001");
  }

  @Test
  void aConditionOfTheStatementsThreadStaysThere() throws Exception {
    final Thread test = Thread.currentThread();
    final Answer answer = answer(IntStream.range(0, 20_000).toArray(), 2_000_000, new Having(key -> {
      if (Thread.currentThread() != test)
        throw new IllegalStateException("on another thread");
      return true;
    }, false));
    assertThat(answer.rows()).hasSize(20_000);
    assertThat(answer.batches()).isEmpty();
  }
}
