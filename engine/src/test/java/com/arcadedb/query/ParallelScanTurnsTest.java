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
package com.arcadedb.query;

import com.arcadedb.query.sql.executor.WorkGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** Callers of blocking parallel work beyond the cores take turns (fork issue #962). */
class ParallelScanTurnsTest {
  private final ParallelScanProducerPool pool  = ParallelScanProducerPool.getInstance();
  private final int                      cores = Runtime.getRuntime().availableProcessors();

  private ParallelScanProducerPool.Share share() {
    return pool.share(WorkGuard.forCommandDeadline(null));
  }

  @Test
  @Timeout(60)
  void aWaitingCallerGetsATurnWhenAHolderYields() throws Exception {
    final CountDownLatch held = new CountDownLatch(cores);
    final AtomicBoolean stop = new AtomicBoolean();
    final List<Thread> holders = new ArrayList<>();
    for (int i = 0; i < cores; i++) {
      final Thread holder = new Thread(() -> {
        try (final ParallelScanProducerPool.Share share = share()) {
          held.countDown();
          while (!stop.get())
            pool.yieldTurn();
        }
      });
      holders.add(holder);
      holder.start();
    }
    try {
      assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
      for (int i = 0; i < 5; i++) {
        final long start = System.nanoTime();
        try (final ParallelScanProducerPool.Share share = share()) {
          // FAR UNDER THE BOUND OF THE WAIT, SO A HOLDER HANDED ITS TURN OVER
          assertThat(System.nanoTime() - start).isLessThan(TimeUnit.MILLISECONDS.toNanos(900));
        }
      }
    } finally {
      stop.set(true);
      for (final Thread holder : holders)
        holder.join();
    }
  }

  @Test
  @Timeout(60)
  void aCallerThatGetsNoTurnRunsAfterTheBoundAndLeavesNoneTaken() throws Exception {
    final CountDownLatch held = new CountDownLatch(cores);
    final CountDownLatch release = new CountDownLatch(1);
    final List<Thread> holders = new ArrayList<>();
    for (int i = 0; i < cores; i++) {
      final Thread holder = new Thread(() -> {
        try (final ParallelScanProducerPool.Share share = share()) {
          held.countDown();
          release.await();
        } catch (final InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      holders.add(holder);
      holder.start();
    }
    try {
      assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
      assertThat(pool.getFreeTurns()).isZero();
      // A STATEMENT PAST ITS DEADLINE DOES NOT WAIT: ITS WORK ENDS IT
      final long late = System.nanoTime();
      try (final ParallelScanProducerPool.Share share = pool.share(
          WorkGuard.forDeadline("the test", System.currentTimeMillis() - 1))) {
        assertThat(System.nanoTime() - late).isLessThan(TimeUnit.MILLISECONDS.toNanos(900));
      }
      final long start = System.nanoTime();
      try (final ParallelScanProducerPool.Share share = share()) {
        assertThat(System.nanoTime() - start).isBetween(TimeUnit.MILLISECONDS.toNanos(900), TimeUnit.SECONDS.toNanos(10));
        // THE HOLDERS AND THIS CALLER SHARE THE CONFIGURED WIDTH
        final int width = Math.max(1, pool.getScanWidth() / (cores + 1));
        assertThat(share.width()).isEqualTo(width);
        // A SHARE WITHIN A SHARE DOES NOT WAIT AGAIN
        try (final ParallelScanProducerPool.Share inner = share()) {
          assertThat(inner.width()).isEqualTo(width);
        }
      }
    } finally {
      release.countDown();
      for (final Thread holder : holders)
        holder.join();
    }
    assertThat(pool.getSharingCallers()).isZero();
    // NEITHER OF THE TWO THAT GAVE UP LEFT A TURN TAKEN OR A PLACE IN THE LINE
    assertThat(pool.getFreeTurns()).isEqualTo(cores);
    try (final ParallelScanProducerPool.Share share = share()) {
      assertThat(share.width()).isEqualTo(pool.getScanWidth());
    }
  }
}
