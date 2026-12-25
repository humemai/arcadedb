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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.postgresql.plan.TableScans;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Several threads make the hash table of a join with many rows (fork issue #800): it is the one that a single thread makes. */
class RowsByKeyTest extends TestHelper {
  private static final int WORKERS = 4;

  /** Runs tasks on four threads, none of which takes a second task before each has one, and keeps which threads ran some. */
  private static final class Pool implements Consumer<List<Runnable>>, AutoCloseable {
    private final ExecutorService threads = Executors.newFixedThreadPool(WORKERS);
    private final Set<Thread>     used    = ConcurrentHashMap.newKeySet();
    private int                   rounds;

    @Override
    public void accept(final List<Runnable> tasks) {
      ++rounds;
      final AtomicInteger next = new AtomicInteger();
      final CyclicBarrier start = new CyclicBarrier(WORKERS);
      final List<Future<?>> runs = new ArrayList<>();
      for (int w = 0; w < WORKERS; w++)
        runs.add(threads.submit(() -> {
          for (int task; (task = next.getAndIncrement()) < tasks.size(); ) {
            if (task < WORKERS && tasks.size() >= WORKERS)
              start.await(1, TimeUnit.MINUTES);
            used.add(Thread.currentThread());
            tasks.get(task).run();
          }
          return null;
        }));
      for (final Future<?> run : runs)
        try {
          run.get(1, TimeUnit.MINUTES);
        } catch (final Exception e) {
          throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
      threads.shutdownNow();
    }
  }

  @Test
  void theTableOfManyThreadsIsThatOfOne() {
    for (final int size : new int[] { 0, 1, RowsByKey.FOR_WORKERS - 1, RowsByKey.FOR_WORKERS, 50_001 })
      for (final int keys : new int[] { 1, 7, 9_000, 1_000_000 }) {
        final List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < size; i++)
          rows.add(new Object[] { (long) (i * 31L % keys), i });
        final IntFunction<Object> keyOf = i -> List.of(rows.get(i)[0], "k");
        final RowsByKey one = RowsByKey.of(rows, keyOf, null);
        try (final Pool pool = new Pool()) {
          final RowsByKey many = RowsByKey.of(rows, keyOf, pool);
          final String as = size + " rows, " + keys + " keys";
          // the keys first, then the parts
          assertThat(pool.rounds).as(as).isEqualTo(size < RowsByKey.FOR_WORKERS ? 0 : 2);
          assertThat(pool.used).as(as).hasSize(size < RowsByKey.FOR_WORKERS ? 0 : WORKERS);
          assertThat(many.isEmpty()).as(as).isEqualTo(size == 0);
          assertThat(many.keys()).as(as).hasSize(Math.min(size, keys)).hasSameSizeAs(one.keys());
          assertThat(new HashSet<>(many.keys())).as(as).isEqualTo(new HashSet<>(one.keys()));
          for (final Object key : one.keys()) {
            // the same rows in the order in which they were read
            assertThat(many.get(key).equals(one.get(key))).as("%s, key %s", as, key).isTrue();
            assertThat(many.keys().contains(key)).isTrue();
          }
          assertThat(many.get(List.of(-1L, "k"))).isNull();
          assertThat(many.keys().contains(List.of(-1L, "k"))).isFalse();
        }
      }
  }

  /** The rows of one file of a join over its cap have the same part in the split of the files, but not here. */
  @Test
  void theRowsOfOneFileAreInManyParts() {
    final List<Object[]> rows = new ArrayList<>();
    for (long i = 0; rows.size() < 20_000; i++)
      if (JoinSource.partitionOf(i, 0) == 3)
        rows.add(new Object[] { i });
    try (final Pool pool = new Pool()) {
      assertThat(RowsByKey.of(rows, i -> rows.get(i)[0], pool).largestPart()).isLessThan(2_000);
    }
  }

  private void createTables() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    // of 20,000 rows both, so either side of a join is enough for the workers
    for (final String name : new String[] { "a", "b" }) {
      database.transaction(() -> database.command("postgresql", "CREATE TABLE " + name
          + " (id integer, k integer, l bigint, n numeric, s text, w text)").close());
      database.transaction(() -> database.command("postgresql", "INSERT INTO " + name
          + " SELECT g, CASE WHEN g % 97 = 0 THEN NULL ELSE g % 7000 END, g % 9, CASE WHEN g % 2 = 0 THEN g + 0.50 ELSE g + 0.5 END, "
          + "CASE WHEN g % 89 = 0 THEN NULL ELSE 's' || g % 9000 END, CASE WHEN g < 6000 THEN repeat('w', 500) END FROM generate_series(" + ("a".equals(name) ? 0 : 2_000) + ", "
          + ("a".equals(name) ? 19_999 : 21_999) + ") g").close());
    }
  }

  private record Answer(List<List<Object>> rows, long written) {
  }

  private Answer run(final String query, final long cap) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final TemporaryFiles files = new TemporaryFiles(database); final TableScans scans = new TableScans(new AtomicLong())) {
      try (final ResultSet result = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), cap).scanningInParallel(scans)
          .planQuery(StatementParser.parse(query)).execute(database)) {
        while (result.hasNext()) {
          final Result row = result.next();
          final List<Object> values = new ArrayList<>();
          for (final String name : row.getPropertyNames())
            values.add(row.getProperty(name));
          rows.add(values);
        }
      }
      assertThat(files.openFiles()).as(query).isZero();
      return new Answer(rows, files.written());
    }
  }

  @Test
  void aJoinHasTheRowsAndTheOrderOfOneThread() {
    createTables();
    for (final String query : new String[] {//
        "SELECT a.id, b.id FROM a JOIN b ON a.k = b.k", //
        "SELECT a.id, b.id FROM a JOIN b ON a.k = b.k AND a.l = b.l", //
        "SELECT a.id, b.id FROM a JOIN b ON a.id = b.l", //
        "SELECT a.id, b.id FROM a JOIN b ON a.n = b.n", //
        "SELECT a.id, b.id FROM a JOIN b ON a.s = b.s", //
        "SELECT a.id, b.id FROM a JOIN b ON a.k + 1 = b.k", //
        "SELECT a.id, b.id FROM a JOIN b ON upper(a.s) = upper(b.s) AND a.k = b.k", //
        "SELECT a.id, b.id FROM a LEFT JOIN b ON a.k = b.k AND a.id > b.id", //
        "SELECT a.id, b.id FROM a RIGHT JOIN b ON a.s = b.s", //
        "SELECT a.id, b.id FROM a FULL JOIN b ON a.id = b.id", //
        // few wide rows that are over the cap of 3,000,000 bytes: they are looked up in the many narrow rows of the other side
        "SELECT b.id, b.k * 2 + a.id, length(a.w) FROM a JOIN b ON a.k = b.k WHERE a.id < 6000" })
      for (final long cap : new long[] { 1L << 30, 3_000_000, 1_000_000 }) {
        final Answer many = run(query, cap);
        database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
        try {
          final Answer one = run(query, cap);
          assertThat(one.rows()).as(query).isNotEmpty();
          assertThat(many.rows().equals(one.rows())).as("%s with %d bytes", query, cap).isTrue();
          assertThat(many.written()).as("%s with %d bytes", query, cap).isEqualTo(one.written());
          if (cap != 3_000_000)
            assertThat(many.written() > 0).as("%s writes files with %d bytes", query, cap).isEqualTo(cap < 3_000_000);
        } finally {
          database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
        }
      }
  }

  @Test
  void theThreadsOfTheScansMakeTheTable() {
    createTables();
    assertThat(hasWorkers()).isTrue();
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    try {
      assertThat(hasWorkers()).isFalse();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
    }
  }

  private boolean hasWorkers() {
    try (final TableScans scans = new TableScans(new AtomicLong())) {
      final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.NONE).scanningInParallel(scans)
          .planQuery(StatementParser.parse("SELECT a.id, b.id FROM a JOIN b ON a.k = b.k"));
      return ((JoinSource) plan.source()).hasWorkers();
    }
  }

  @Test
  void anErrorInAKeyIsThatOfOneThread() {
    createTables();
    for (final String key : new String[] { "1 / (a.id - 15000)", "1 / (b.id - 15000)" })
      assertThatThrownBy(() -> run("SELECT a.id FROM a JOIN b ON " + (key.contains("a.") ? key + " = b.k" : "a.k = " + key), 1L << 30))
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("22012"));
  }
}
