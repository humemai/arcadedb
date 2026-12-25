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
package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.database.async.DatabaseAsyncExecutorImpl;
import com.arcadedb.event.BeforeRecordCreateListener;
import com.arcadedb.event.BeforeRecordUpdateListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The loops of {@code database.async()} run their work again after a conflict that a statement of the {@code postgresql} language
 * finds itself, and take back the schema changes of the failed attempt first, as {@code database.transaction()} does (fork issue
 * #824).
 */
class AsyncTransactionRetryTest extends TestHelper {

  private final List<Throwable>      failures = new CopyOnWriteArrayList<>();
  private BeforeRecordCreateListener conflict;

  @AfterEach
  void removeHooks() {
    DatabaseAsyncExecutorImpl.TEST_BEFORE_BATCH_COMMIT_HOOK = null;
    if (conflict != null)
      database.getEvents().unregisterListener(conflict);
  }

  @Test
  void aBlockWhoseStatementFindsTheConflictRunsAgain() {
    sql("CREATE TABLE t (id integer)");
    conflictAtCreation(1);
    final AtomicInteger attempts = new AtomicInteger();

    async(3, () -> {
      attempts.incrementAndGet();
      sql("INSERT INTO t VALUES (1)");
    });

    assertThat(failures).isEmpty();
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(ids()).containsExactly("1");
  }

  @Test
  void aFailedAttemptLeavesNoSchemaChangeForTheNextOne() {
    sql("CREATE TABLE t (id integer)");
    conflictAtCreation(1);
    final AtomicInteger attempts = new AtomicInteger();

    async(3, () -> {
      attempts.incrementAndGet();
      sql("CREATE TABLE made (id integer)");
      sql("ALTER TABLE t ADD COLUMN s text");
      sql("INSERT INTO t VALUES (1, 'x')");
    });

    assertThat(failures).isEmpty();
    assertThat(attempts.get()).isEqualTo(2);
    assertThat(database.getSchema().existsType("made")).isTrue();
    assertThat(ids()).containsExactly("1");
  }

  @Test
  void aBlockWithNoAttemptLeftLeavesNoSchemaChange() {
    sql("CREATE TABLE t (id integer)");
    conflictAtCreation(1);

    async(0, () -> {
      sql("CREATE TABLE made (id integer)");
      sql("INSERT INTO t VALUES (1)");
    });

    assertThat(failures).singleElement().satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("40001"));
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void aBlockThatThrowsLeavesNoSchemaChange() {
    async(0, () -> {
      sql("CREATE TABLE made (id integer)");
      throw new IllegalStateException("give up");
    });

    assertThat(failures).isNotEmpty();
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  /** The thread that takes schema changes back may be building an index, which waits for the workers. */
  @Test
  void aWorkerDoesNotWaitForEverForAnotherThreadThatTakesSchemaChangesBack() throws InterruptedException {
    sql("CREATE SEQUENCE s");
    final CountDownLatch taking = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final Thread other = new Thread(() -> {
      database.begin();
      sql("ALTER SEQUENCE s RESTART WITH 10");
      database.getEvents().registerListener((BeforeRecordUpdateListener) record -> {
        taking.countDown();
        awaitQuietly(release);
        return true;
      });
      database.rollback();
    });
    other.start();
    try {
      assertThat(taking.await(30, TimeUnit.SECONDS)).isTrue();

      database.async().transaction(() -> {
        throw new IllegalStateException("give up");
      }, 0, null, failures::add);

      assertThat(database.async().waitCompletion(30_000)).isTrue();
      assertThat(other.isAlive()).isTrue();
    } finally {
      release.countDown();
      other.join();
    }
  }

  @Test
  void aReplayedBatchRunsAgainWhenItsStatementFindsTheConflict() {
    sql("CREATE TABLE t (id integer)");
    // the first run of the command creates, the commit of the batch conflicts, and then the replay does
    conflictAtCreation(2);
    conflictAtFirstCommit();

    database.async().command("postgresql", "INSERT INTO t VALUES (1)", null);
    database.async().waitCompletion();

    assertThat(ids()).containsExactly("1");
  }

  @Test
  void aReplayedBatchFindsTheCountersAsItsFirstRunDid() {
    sql("CREATE TABLE t (id integer GENERATED BY DEFAULT AS IDENTITY, v text)");
    sql("INSERT INTO t (v) VALUES ('a'), ('b'), ('c')");
    conflictAtFirstCommit();

    database.async().command("postgresql", "TRUNCATE TABLE t RESTART IDENTITY", null);
    database.async().waitCompletion();
    sql("INSERT INTO t (v) VALUES ('d')");

    assertThat(ids()).containsExactly("1");
  }

  private static void awaitQuietly(final CountDownLatch latch) {
    try {
      latch.await(60, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** The n-th record that is created from here on meets a conflict, which the statement that creates it reports as its own. */
  private void conflictAtCreation(final int n) {
    final AtomicInteger created = new AtomicInteger();
    conflict = record -> {
      if (created.incrementAndGet() == n)
        throw new ConcurrentModificationException("forced");
      return true;
    };
    database.getEvents().registerListener(conflict);
  }

  private void conflictAtFirstCommit() {
    final AtomicInteger commits = new AtomicInteger();
    DatabaseAsyncExecutorImpl.TEST_BEFORE_BATCH_COMMIT_HOOK = call -> {
      if (commits.incrementAndGet() == 1)
        throw new ConcurrentModificationException("forced");
    };
  }

  private void async(final int retries, final Runnable block) {
    database.async().transaction(block::run, retries, null, failures::add);
    database.async().waitCompletion();
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> ids() {
    try (final ResultSet result = database.query("postgresql", "SELECT id FROM t")) {
      return result.stream().map(row -> String.valueOf(row.<Object>getProperty("id"))).collect(Collectors.toList());
    }
  }
}
