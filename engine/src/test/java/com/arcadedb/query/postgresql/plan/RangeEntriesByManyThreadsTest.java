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

import java.util.ArrayList;
import java.util.Arrays;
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
    for (final String table : new String[] { "fact", "plain" }) {
      run("CREATE TABLE " + table + " (id int, n int, big bigint, day date)");
      if (table.equals("fact"))
        for (final String column : new String[] { "n", "big", "day" })
          database.command("postgresql", "CREATE INDEX ON fact (" + column + ")").close();
      // the values of n are not spread evenly: half of the rows have one of 100 values
      run("INSERT INTO " + table + " SELECT g, CASE WHEN g % 2 = 0 THEN g % 200 ELSE g * 7 % 50000 END, g::bigint * 7919 % 1000003, "
          + "DATE '2000-01-01' + (g * 13 % 7000) FROM generate_series(0, " + (ROWS - 1) + ") g");
      run("INSERT INTO " + table + " VALUES (200001, NULL, NULL, NULL), (200002, 7, 7, 'infinity'), (200003, 8, 8, '-infinity')");
    }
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

  @Test
  void thePartsHaveTheValuesOfTheRange() {
    for (final IndexRange range : List.of(range(Type.INTEGER, Integer.MIN_VALUE, Integer.MAX_VALUE), range(Type.INTEGER, 5, 40_000),
        range(Type.INTEGER, -3, 100_000), range(Type.INTEGER, 0, 9_999), range(Type.LONG, Long.MIN_VALUE, Long.MAX_VALUE),
        range(Type.LONG, 100, 600_000), range(Type.DATE, Integer.MIN_VALUE, Integer.MAX_VALUE), range(Type.DATE, 11_000, 14_000))) {
      final List<IndexRange> parts = range.parts(index(switch (range.type()) {
        case INTEGER -> "n";
        case LONG -> "big";
        default -> "day";
      }), ROWS, 4);
      assertThat(parts).as(range.toString()).hasSize(16);
      assertThat(parts.get(0).low()).isEqualTo(range.low());
      assertThat(parts.get(15).high()).isEqualTo(range.high());
      for (int i = 0; i < 16; i++) {
        assertThat(parts.get(i).low()).isLessThanOrEqualTo(parts.get(i).high());
        if (i > 0)
          assertThat(parts.get(i).low()).isEqualTo(parts.get(i - 1).high() + 1);
      }
    }
  }

  /** The column has the first and the last number there is: the distance between them is no {@code long}. */
  @Test
  void theWidestRange() {
    run("INSERT INTO fact VALUES (300001, 1, 9223372036854775807, NULL), (300002, 1, -9223372036854775808, NULL)");
    final IndexRange range = range(Type.LONG, Long.MIN_VALUE, Long.MAX_VALUE);
    final List<IndexRange> parts = range.parts(index("big"), ROWS, 4);
    assertThat(parts).hasSize(16);
    assertThat(flat(range.records(index("big"), ROWS * 2, ROWS, 4, tasks -> tasks.forEach(Runnable::run)))).isEqualTo(
        flat(range.records(index("big"), ROWS * 2)));
  }

  @Test
  void aSmallRangeAndASingleThreadHaveOnePart() {
    assertThat(range(Type.INTEGER, 5, 40_000).parts(index("n"), ROWS, 1)).hasSize(1);
    assertThat(range(Type.INTEGER, 5, 400).parts(index("n"), ROWS, 4)).hasSize(1);
    assertThat(range(Type.INTEGER, 5, 5).parts(index("n"), 10_000_000_000L, 4)).hasSize(1);
    assertThat(range(Type.INTEGER, 1, 0).parts(index("n"), ROWS, 4)).hasSize(1);
    assertThat(range(Type.INTEGER, 60_000, 90_000).parts(index("n"), ROWS, 4)).hasSize(1);
    // fewer values than parts
    assertThat(range(Type.INTEGER, 5, 7).parts(index("n"), 10_000_000_000L, 4)).hasSize(3);
  }

  @Test
  void theEntriesAreThoseOfOneThread() {
    for (final IndexRange range : List.of(range(Type.INTEGER, 0, 15_000), range(Type.INTEGER, 150, 49_999))) {
      final List<Positions> one = range.records(index("n"), ROWS);
      final int count = one.stream().mapToInt(Positions::count).sum();
      final AtomicInteger parts = new AtomicInteger();
      // as many as may be read, and one more
      for (final int most : new int[] { ROWS, count, count - 1 })
        assertThat(flat(range.records(index("n"), most, ROWS, 4, tasks -> {
          parts.set(tasks.size());
          ParallelRecordScan.runReads((DatabaseInternal) database, "test", tasks);
        }))).isEqualTo(most < count ? null : flat(one));
      assertThat(flat(range.records(index("n"), count - 1))).isNull();
      assertThat(parts.get()).isEqualTo(16);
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
    ParallelRecordScan.runReads((DatabaseInternal) database, "test", List.of(task, task));
    assertThat(seen).hasSize(2).doesNotHaveDuplicates().allMatch(thread -> thread.endsWith(" bound"));
  }

  /** Each range has more entries than one thread reads and, but for the one of {@code n < 100}, few enough for 16 threads to use the index. */
  @Test
  void theAnswersOfTheStatements() {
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
