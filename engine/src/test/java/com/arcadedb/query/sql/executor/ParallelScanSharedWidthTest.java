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
package com.arcadedb.query.sql.executor;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.ParallelScanProducerPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * Callers of blocking parallel work that run at the same time share the width of a scan (fork issue #962).
 */
class ParallelScanSharedWidthTest extends TestHelper {
  private final ParallelScanProducerPool pool    = ParallelScanProducerPool.getInstance();
  private final CountDownLatch           release = new CountDownLatch(1);
  private final List<Thread>             others  = new ArrayList<>();

  /** A pool that was set to one thread has no helpers. */
  @BeforeEach
  void helpersArePossible() {
    assumeThat(pool.getScanWidth()).isGreaterThan(1);
  }

  @AfterEach
  void endOtherCallers() throws InterruptedException {
    release.countDown();
    for (final Thread other : others)
      other.join(10_000);
    others.clear();
  }

  /** Starts {@code count} threads that hold a share until the test ends. */
  private void otherCallers(final int count) throws InterruptedException {
    final CountDownLatch held = new CountDownLatch(count);
    for (int i = 0; i < count; i++) {
      final Thread other = new Thread(() -> {
        try (final ParallelScanProducerPool.Share ignored = pool.share(WorkGuard.forCommandDeadline(null))) {
          held.countDown();
          release.await();
        } catch (final InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      others.add(other);
      other.start();
    }
    assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
  }

  private int widthNow() {
    try (final ParallelScanProducerPool.Share share = pool.share(WorkGuard.forCommandDeadline(null))) {
      return share.width();
    }
  }

  /** Two tasks that each wait for the other: they end only when a helper runs beside the caller. */
  private void runTwoAtOnce() {
    final CyclicBarrier both = new CyclicBarrier(2);
    final Runnable task = () -> {
      try {
        both.await(10, TimeUnit.SECONDS);
      } catch (final Exception e) {
        throw new IllegalStateException("no helper", e);
      }
    };
    ParallelRecordScan.runTasks((DatabaseInternal) database, "Two tasks", List.of(task, task));
  }

  private Set<Thread> threadsOfTasks() {
    final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    final List<Runnable> tasks = new ArrayList<>();
    for (int i = 0; i < 64; i++)
      tasks.add(() -> threads.add(Thread.currentThread()));
    ParallelRecordScan.runTasks((DatabaseInternal) database, "Some tasks", tasks);
    return threads;
  }

  @Test
  void oneCallerHasTheFullWidth() {
    assertThat(widthNow()).isEqualTo(pool.getScanWidth());
    runTwoAtOnce();
    assertThat(pool.getSharingCallers()).isZero();
  }

  @Test
  void callersShareTheWidth() throws InterruptedException {
    final int width = pool.getScanWidth();
    otherCallers(1);
    assertThat(widthNow()).isEqualTo(Math.max(1, width / 2));
    otherCallers(width);
    assertThat(widthNow()).isEqualTo(1);
    // no helper: the caller does all of it
    assertThat(threadsOfTasks()).containsExactly(Thread.currentThread());
    assertThat(pool.getSharingCallers()).isEqualTo(width + 1);
  }

  @Test
  void workInsideOtherWorkIsNotAnotherCaller() {
    try (final ParallelScanProducerPool.Share outer = pool.share(WorkGuard.forCommandDeadline(null))) {
      try (final ParallelScanProducerPool.Share inner = pool.share(WorkGuard.forCommandDeadline(null))) {
        assertThat(inner.width()).isEqualTo(outer.width()).isEqualTo(pool.getScanWidth());
        assertThat(pool.getSharingCallers()).isEqualTo(1);
      }
      assertThat(pool.getSharingCallers()).isEqualTo(1);
      runTwoAtOnce();
    }
    assertThat(pool.getSharingCallers()).isZero();
  }

  @Test
  void aScanLeftOpenIsNotCountedAndWorkInsideItHasHelpers() {
    documents();
    try (final ResultSet rows = database.query("sql", "SELECT FROM doc")) {
      assertThat(rows.hasNext()).isTrue();
      rows.next();
      assertThat(pool.getSharingCallers()).isZero();
      runTwoAtOnce();
    }
    // an aggregation by the workers, through a statement
    try (final ResultSet rows = database.query("sql", "SELECT k, count(*) AS c FROM doc GROUP BY k")) {
      assertThat(rows.stream().mapToLong(row -> row.<Long>getProperty("c")).sum()).isEqualTo(20_000);
    }
    assertThat(pool.getSharingCallers()).isZero();
  }

  @Test
  void thePlanSaysHowManyWorkersThereWere() throws InterruptedException {
    documents();
    final String[] statements = { "SELECT k, count(*) AS c FROM doc GROUP BY k", "SELECT n FROM doc ORDER BY n LIMIT 3" };
    for (final String statement : statements)
      assertThat(planOf(statement)).contains("parallel: ").doesNotContain("parallel: 1 workers");
    otherCallers(pool.getScanWidth());
    for (final String statement : statements)
      assertThat(planOf(statement)).contains("parallel: 1 workers");
  }

  private String planOf(final String statement) {
    try (final ResultSet rows = database.query("sql", statement)) {
      assertThat(rows.stream().count()).isPositive();
      return rows.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
  }

  private void documents() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    database.transaction(() -> {
      database.getSchema().buildDocumentType().withName("doc").withTotalBuckets(4).create();
      for (int i = 0; i < 20_000; i++)
        database.newDocument("doc").set("n", i).set("k", i % 7).save();
    });
  }

  @Test
  void theCountGoesDownWhenTheWorkFails() {
    final Runnable fails = () -> {
      throw new IllegalArgumentException("failed task");
    };
    assertThatThrownBy(() -> ParallelRecordScan.runTasks((DatabaseInternal) database, "Failing tasks", List.of(fails, fails)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(pool.getSharingCallers()).isZero();
    assertThat(widthNow()).isEqualTo(pool.getScanWidth());
  }

  @Test
  void theCountGoesDownWhenTheCallerIsInterrupted() {
    final Thread caller = Thread.currentThread();
    final CyclicBarrier both = new CyclicBarrier(2);
    final Runnable task = () -> {
      try {
        both.await(10, TimeUnit.SECONDS);
        if (Thread.currentThread() == caller)
          caller.interrupt();
        else
          Thread.sleep(10_000);
      } catch (final Exception e) {
        throw new IllegalStateException(e);
      }
    };
    assertThatThrownBy(() -> ParallelRecordScan.runTasks((DatabaseInternal) database, "Interrupted tasks", List.of(task, task)))
        .hasMessageContaining("interrupted");
    assertThat(Thread.interrupted()).isTrue();
    assertThat(pool.getSharingCallers()).isZero();
  }
}
