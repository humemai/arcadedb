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
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.sql.executor.ParallelRecordScan;
import com.arcadedb.query.sql.executor.ParallelRecordScan.Positions;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The entries of a large range of an index are read by several threads, a part of the range each (fork issue #815). Table {@code fact}
 * has 150,000 rows, {@code plain} is the same without an index.
 */
class RangeEntriesByManyThreadsTest extends TestHelper {
  private static final int ROWS = 150_000;

  @Override
  protected void beginTest() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    create("fact");
    for (final String column : new String[] { "n", "big", "day" })
      database.command("postgresql", "CREATE INDEX ON fact (" + column + ")").close();
  }

  private void create(final String table) {
    run("CREATE TABLE " + table + " (id int, n int, big bigint, day date)");
    // the values of n are not spread evenly: half of the rows have one of 100 values
    run("INSERT INTO " + table + " SELECT g, CASE WHEN g % 2 = 0 THEN g % 200 ELSE g * 7 % 50000 END, g::bigint * 7919 % 1000003, "
        + "DATE '2000-01-01' + (g * 13 % 7000) FROM generate_series(0, " + (ROWS - 1) + ") g");
    run("INSERT INTO " + table + " VALUES (200001, NULL, NULL, NULL), (200002, 7, 7, 'infinity'), (200003, 8, 8, '-infinity')");
  }

  private void run(final String sql) {
    database.transaction(() -> database.command("postgresql", sql).close());
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(Arrays.deepToString(row.getPropertyNames().stream().map(name -> row.<Object>getProperty(name)).toArray()));
      }
    }
    return rows;
  }

  private TypeIndex index(final String column) {
    return database.getSchema().getType("fact").getPolymorphicIndexByProperties(column);
  }

  private static List<String> flat(final List<Positions> positions) {
    return positions == null ? null : positions.stream()
        .map(bucket -> bucket.bucketId() + Arrays.toString(Arrays.copyOf(bucket.positions(), bucket.count()))).toList();
  }

  private static IndexRange range(final Type type, final long low, final long high) {
    return new IndexRange(null, type, low, high);
  }

  /** The parts follow each other, reach from one end of the range to the other, and have as many values each. */
  private static void isCut(final IndexRange range, final List<IndexRange> parts, final int count) {
    assertThat(parts).as(range.toString()).hasSize(count);
    assertThat(parts.get(0).low()).isEqualTo(range.low());
    assertThat(parts.get(count - 1).high()).isEqualTo(range.high());
    for (int i = 1; i < count; i++)
      assertThat(parts.get(i).low()).isEqualTo(parts.get(i - 1).high() + 1);
    // the first and the last part can also have values that the column does not
    if (count > 3) {
      final long[] values = parts.subList(1, count - 1).stream().mapToLong(part -> part.high() - part.low()).sorted().toArray();
      assertThat(values[values.length - 1] - values[0]).as(parts.toString()).isBetween(0L, 1L);
    }
  }

  @Test
  void thePartsHaveTheValuesOfTheRange() {
    isCut(range(Type.INTEGER, Integer.MIN_VALUE, Integer.MAX_VALUE), range(Type.INTEGER, Integer.MIN_VALUE, Integer.MAX_VALUE).parts(index("n"), ROWS, 4), 16);
    isCut(range(Type.INTEGER, 5, 40_000), range(Type.INTEGER, 5, 40_000).parts(index("n"), ROWS, 4), 16);
    isCut(range(Type.INTEGER, -3, 100_000), range(Type.INTEGER, -3, 100_000).parts(index("n"), ROWS, 3), 12);
    isCut(range(Type.INTEGER, 0, 9_999), range(Type.INTEGER, 0, 9_999).parts(index("n"), ROWS, 4), 6);
    isCut(range(Type.LONG, 100, 600_000), range(Type.LONG, 100, 600_000).parts(index("big"), ROWS, 4), 16);
    isCut(range(Type.DATE, Integer.MIN_VALUE, Integer.MAX_VALUE), range(Type.DATE, Integer.MIN_VALUE, Integer.MAX_VALUE).parts(index("day"), ROWS, 4), 16);
    isCut(range(Type.DATE, 11_000, 14_000), range(Type.DATE, 11_000, 14_000).parts(index("day"), ROWS, 4), 12);
    // as many values as parts, one more, and fewer
    isCut(range(Type.INTEGER, 5, 20), range(Type.INTEGER, 5, 20).parts(index("n"), 10_000_000_000L, 4), 16);
    isCut(range(Type.INTEGER, 5, 21), range(Type.INTEGER, 5, 21).parts(index("n"), 10_000_000_000L, 4), 16);
    isCut(range(Type.INTEGER, 5, 7), range(Type.INTEGER, 5, 7).parts(index("n"), 10_000_000_000L, 4), 3);
  }

  /** The column has the first and the last number there is: the distance between them is no {@code long}. */
  @Test
  void theWidestRange() {
    run("INSERT INTO fact VALUES (300001, 1, 9223372036854775807, NULL), (300002, 1, -9223372036854775808, NULL)");
    final IndexRange range = range(Type.LONG, Long.MIN_VALUE, Long.MAX_VALUE);
    isCut(range, range.parts(index("big"), ROWS, 4), 16);
    isCut(range, range.parts(index("big"), ROWS, 3), 12);
    assertThat(flat(records(range, "big", ROWS * 2))).isEqualTo(flat(range.records(index("big"), ROWS * 2)));
  }

  @Test
  void aSmallRangeAndASingleThreadHaveOnePart() {
    assertThat(range(Type.INTEGER, 5, 40_000).parts(index("n"), ROWS, 1)).hasSize(1);
    assertThat(range(Type.INTEGER, 5, 400).parts(index("n"), ROWS, 4)).hasSize(1);
    assertThat(range(Type.INTEGER, 5, 5).parts(index("n"), 10_000_000_000L, 4)).hasSize(1);
    assertThat(range(Type.INTEGER, 1, 0).parts(index("n"), ROWS, 4)).hasSize(1);
    assertThat(range(Type.INTEGER, 60_000, 90_000).parts(index("n"), ROWS, 4)).hasSize(1);
  }

  /** The records of the range, read by the threads of the engine. */
  private List<Positions> records(final IndexRange range, final String column, final long most) {
    final AtomicInteger parts = new AtomicInteger();
    final List<Positions> found = range.records(index(column), most, ROWS, 4, tasks -> {
      parts.set(tasks.size());
      ParallelRecordScan.runReads((DatabaseInternal) database, "test", tasks, 4);
    });
    assertThat(parts.get()).isGreaterThan(3);
    return found;
  }

  @Test
  void theEntriesAreThoseOfOneThread() {
    for (final IndexRange range : List.of(range(Type.INTEGER, 0, 15_000), range(Type.INTEGER, 150, 49_999))) {
      final List<Positions> one = range.records(index("n"), ROWS);
      final int count = one.stream().mapToInt(Positions::count).sum();
      // as many as may be read, and one more
      for (final int most : new int[] { ROWS, count, count - 1 })
        assertThat(flat(records(range, "n", most))).isEqualTo(most < count ? null : flat(one));
      assertThat(flat(range.records(index("n"), count - 1))).isNull();
    }
  }

  /**
   * A row whose key moves from the last part to the first is in the range all the time. The cursor of the first part, opened before,
   * does not show the new key, and the one of the last part, opened after, does not show the old one.
   */
  @Test
  void aKeyThatMovesWhileTheCursorsAreOpened() {
    final IndexRange range = range(Type.INTEGER, 0, 15_000);
    final int count = range.records(index("n"), ROWS).stream().mapToInt(Positions::count).sum();
    final AtomicInteger runs = new AtomicInteger();
    final List<Positions> found = range.records(index("n"), ROWS, ROWS, 4, tasks -> {
      if (runs.getAndIncrement() == 0) {
        tasks.subList(0, 3).forEach(Runnable::run);
        run("UPDATE fact SET n = 1 WHERE n BETWEEN 14990 AND 15000");
        tasks.subList(3, tasks.size()).forEach(Runnable::run);
      } else
        tasks.forEach(Runnable::run);
    });
    assertThat(found.stream().mapToInt(Positions::count).sum()).isEqualTo(count);
    assertThat(flat(found)).isEqualTo(flat(range.records(index("n"), ROWS)));
    // the parts were not read
    assertThat(runs.get()).isEqualTo(1);
  }

  /** The cursors show the moment when they were opened. */
  @Test
  void aKeyThatMovesWhileTheCursorsAreRead() {
    final IndexRange range = range(Type.INTEGER, 0, 15_000);
    final List<String> before = flat(range.records(index("n"), ROWS));
    final AtomicInteger runs = new AtomicInteger();
    final List<Positions> found = range.records(index("n"), ROWS, ROWS, 4, tasks -> {
      if (runs.getAndIncrement() == 0)
        tasks.forEach(Runnable::run);
      else {
        tasks.subList(0, 3).forEach(Runnable::run);
        run("UPDATE fact SET n = 1 WHERE n BETWEEN 14990 AND 15000");
        run("DELETE FROM fact WHERE n BETWEEN 14980 AND 14989");
        tasks.subList(3, tasks.size()).forEach(Runnable::run);
      }
    });
    assertThat(flat(found)).isEqualTo(before);
    assertThat(runs.get()).isEqualTo(2);
  }

  /** A date that is read as another class has no known first and last value: the range counts as the whole index, and is not cut. */
  @Test
  void aDateOfAnotherClass() {
    final IndexRange range = range(Type.DATE, 11_000, 14_000);
    assertThat(range.share(index("day"))).isLessThan(0.5);
    ((DatabaseInternal) database).getSerializer().setDateImplementation(Calendar.class);
    try {
      assertThat(range.share(index("day"))).isEqualTo(1);
      assertThat(range.parts(index("day"), ROWS, 4)).hasSize(1);
    } finally {
      ((DatabaseInternal) database).getSerializer().setDateImplementation(LocalDate.class);
    }
  }

  /** The two tasks wait for each other, so a second thread runs one of them. */
  @Test
  void aHelperReadsAsTheCaller() {
    final CountDownLatch both = new CountDownLatch(2);
    final ConcurrentLinkedQueue<String> seen = new ConcurrentLinkedQueue<>();
    final Runnable task = () -> {
      both.countDown();
      try {
        assertThat(both.await(30, TimeUnit.SECONDS)).isTrue();
      } catch (final InterruptedException e) {
        throw new IllegalStateException(e);
      }
      final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContextIfExists(database.getDatabasePath());
      seen.add(Thread.currentThread().getName() + (context == null ? " unbound" : " bound"));
    };
    ParallelRecordScan.runReads((DatabaseInternal) database, "test", List.of(task, task), 2);
    assertThat(seen).hasSize(2).doesNotHaveDuplicates().allMatch(thread -> thread.endsWith(" bound"));
  }

  /** Each range has more entries than one thread reads and, but for the one of {@code n < 100}, few enough for 16 threads to use the index. */
  @Test
  void theAnswersOfTheStatements() {
    create("plain");
    for (final String where : new String[] { "n BETWEEN 40000 AND 48000", "n < 100", "big BETWEEN 1000 AND 90000",
        "day >= '2003-01-01' AND day < '2004-07-01'", "day > '2017-08-15'", "day < '2001-07-01'" }) {
      final String select = "SELECT count(*), sum(id), min(day), max(big) FROM %s WHERE " + where;
      assertThat(rows(select.replace("%s", "fact"))).as(where).isEqualTo(rows(select.replace("%s", "plain")));
      final String all = "SELECT id FROM %s WHERE " + where;
      assertThat(rows(all.replace("%s", "fact"))).as(where).isEqualTo(rows(all.replace("%s", "plain")));
    }
  }

  /** Only the thread of the statement sees what its transaction wrote. */
  @Test
  void theRowsOfTheOpenTransaction() {
    create("plain");
    final String select = "SELECT count(*), sum(id) FROM %s WHERE big BETWEEN 1000 AND 90000";
    database.transaction(() -> {
      for (final String table : new String[] { "fact", "plain" }) {
        database.command("postgresql", "UPDATE " + table + " SET big = 2000 WHERE id < 500").close();
        database.command("postgresql", "DELETE FROM " + table + " WHERE id BETWEEN 600 AND 900").close();
      }
      assertThat(rows(select.replace("%s", "fact"))).isEqualTo(rows(select.replace("%s", "plain")));
    });
    assertThat(rows(select.replace("%s", "fact"))).isEqualTo(rows(select.replace("%s", "plain")));
  }
}
