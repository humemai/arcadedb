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
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.event.BeforeRecordReadListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.ParallelRecordScan.Positions;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rows of an index range are loaded page by page, in storage order, as {@code sql} loads them (fork issue #696). What a lookup of
 * each record alone gives stays: the order, the changes of the running transaction, a record removed after the index was read, the
 * read events, and records that are not whole on their own page.
 */
class RangeReadByPageTest extends TestHelper {
  private static final int    ROWS  = 3_000;
  private static final String RANGE = "SELECT k, s FROM t WHERE k >= 100 AND k < 400";

  private int buckets = 3;

  private void create() {
    database.transaction(() -> {
      database.command("sql", "CREATE DOCUMENT TYPE t BUCKETS " + buckets);
      database.command("sql", "CREATE PROPERTY t.k INTEGER");
      database.command("sql", "CREATE PROPERTY t.s STRING");
      database.command("sql", "CREATE INDEX ON t (k) NOTUNIQUE");
    });
    database.transaction(() -> {
      // the order of the keys is not that of storage
      for (int i = 0; i < ROWS; i++)
        database.newDocument("t").set("k", i * 7919 % ROWS).set("s", "v" + i * 7919 % ROWS).save();
    });
  }

  private List<String> run(final String text) {
    try (final ResultSet rs = database.query("postgresql", text)) {
      final List<String> out = new ArrayList<>();
      while (rs.hasNext()) {
        final Result row = rs.next();
        out.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name)))
            .collect(Collectors.joining("|")));
      }
      return out;
    }
  }

  private TableSource source(final String text) {
    final Statement statement = StatementParser.parse(text);
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.of(new Object[0])).planQuery(statement);
    final TableSource source = (TableSource) plan.source();
    assertThat(source.describe()).contains("in a range, read in storage order");
    return source;
  }

  /** The rows of the range in storage order, one lookup each, as a scan of the type by the engine gives the record ids. */
  private List<String> expected(final int low, final int high) {
    final List<Document> found = new ArrayList<>();
    database.iterateType("t", false).forEachRemaining(record -> {
      final Document document = (Document) record;
      final Integer k = document.getInteger("k");
      if (k != null && k >= low && k < high)
        found.add(document);
    });
    found.sort(Comparator.comparing((Document d) -> d.getIdentity().getBucketId()).thenComparing(d -> d.getIdentity().getPosition()));
    return found.stream().map(d -> d.getInteger("k") + "|" + d.getString("s")).toList();
  }

  private static List<Document> drain(final Iterator<Document> records) {
    final List<Document> out = new ArrayList<>();
    records.forEachRemaining(out::add);
    return out;
  }

  @Test
  void theRecordsOfARangeAreLoadedByPageInStorageOrder() {
    create();
    database.transaction(() -> assertThat(run(RANGE)).hasSize(300).containsExactlyElementsOf(expected(100, 400)));

    final TableSource source = source(RANGE);
    database.transaction(() -> {
      assertThat(drain(source.readRecords())).hasSize(300);
      assertThat(source.pageLoadedRecords()).isEqualTo(300);
    });
  }

  @Test
  void recordsDeletedAndChangedInTheRunningTransaction() {
    create();
    database.transaction(() -> {
      database.command("sql", "DELETE FROM t WHERE k = 150");
      database.command("sql", "UPDATE t SET s = 'changed' WHERE k = 200");
      database.command("sql", "UPDATE t SET k = 5000 WHERE k = 250");
      database.command("sql", "UPDATE t SET k = 399, s = 'moved in' WHERE k = 2000");
      database.command("sql", "INSERT INTO t SET k = 101, s = 'new'");

      final List<String> rows = run(RANGE);
      assertThat(rows).containsExactlyElementsOf(expected(100, 400)).contains("200|changed", "399|moved in", "101|new")
          .doesNotContain("150|v150", "250|v250").hasSize(300);
    });
  }

  @Test
  void recordsRemovedOrChangedAfterTheIndexWasRead() {
    create();
    final TableSource source = source(RANGE);
    database.transaction(() -> {
      final List<Document> before = drain(source.readRecords());
      final RID deleted = before.get(10).getIdentity();
      final RID changed = before.get(20).getIdentity();

      final Iterator<Document> records = source.readRecords();
      database.deleteRecord(database.lookupByRID(deleted, true));
      database.lookupByRID(changed, true).asDocument().modify().set("s", "changed").save();

      final List<Document> after = drain(records);
      assertThat(after).hasSize(299).extracting(Document::getIdentity).doesNotContain(deleted);
      assertThat(after).filteredOn(d -> d.getIdentity().equals(changed)).extracting(d -> d.getString("s")).containsExactly("changed");
    });
  }

  @Test
  void aRowThatAnotherTransactionCommittedOnAPageThisOneWroteIsRead() throws Exception {
    buckets = 1;
    create();
    database.begin();
    try {
      // this transaction takes its own image of the last page of the bucket, then another one commits a row there
      database.command("sql", "INSERT INTO t SET k = 5000, s = 'mine'");
      final RID mine = database.query("sql", "SELECT FROM t WHERE k = 5000").next().getIdentity().orElseThrow();
      final RID[] theirs = new RID[1];
      final Thread other = new Thread(() -> database.transaction(
          () -> theirs[0] = database.newDocument("t").set("k", 200).set("s", "theirs").save().getIdentity()));
      other.start();
      other.join();
      final long perPage = ((LocalBucket) database.getSchema().getBucketById(mine.getBucketId())).getMaxRecordsInPage();
      assertThat(theirs[0].getBucketId()).isEqualTo(mine.getBucketId());
      assertThat(theirs[0].getPosition() / perPage).as("the same page").isEqualTo(mine.getPosition() / perPage);
      assertThat(database.lookupByRID(theirs[0], true).asDocument().getString("s")).isEqualTo("theirs");

      final List<String> rows = run(RANGE);
      assertThat(rows).hasSize(301).contains("200|theirs");
      final List<RID> order = drain(source(RANGE).readRecords()).stream().map(Document::getIdentity).toList();
      assertThat(order).isSortedAccordingTo(Comparator.comparing(RID::getBucketId).thenComparing(RID::getPosition)).contains(theirs[0]);
    } finally {
      database.rollback();
    }
  }

  @Test
  void theReadEventsRunOnceForEachRecordAndCanDropIt() {
    create();
    final AtomicInteger calls = new AtomicInteger();
    final AfterRecordReadListener filter = record -> {
      calls.incrementAndGet();
      final Document document = (Document) record;
      return document.getInteger("k") % 2 == 0 ? record : null;
    };
    final TableSource source = source(RANGE);
    database.getSchema().getType("t").getEvents().registerListener(filter);
    try {
      database.transaction(() -> assertThat(drain(source.readRecords())).hasSize(150));
      assertThat(calls).hasValue(300);
      // none ahead of what is asked for
      calls.set(0);
      database.transaction(() -> assertThat(source.readRecords().next()).isNotNull());
      assertThat(calls.get()).isLessThanOrEqualTo(2);
      assertThat(source.pageLoadedRecords()).isZero();
    } finally {
      database.getSchema().getType("t").getEvents().unregisterListener(filter);
    }
  }

  @Test
  void aListenerOfTheDatabaseAndABeforeReadListenerMakeTheReadOneByOne() {
    create();
    final AtomicInteger calls = new AtomicInteger();
    final BeforeRecordReadListener counter = rid -> {
      calls.incrementAndGet();
      return true;
    };
    final TableSource source = source(RANGE);
    database.getEvents().registerListener(counter);
    try {
      database.transaction(() -> assertThat(drain(source.readRecords())).hasSize(300));
      assertThat(calls).hasValue(300);
      assertThat(source.pageLoadedRecords()).isZero();
    } finally {
      database.getEvents().unregisterListener(counter);
    }
  }

  @Test
  void aWriteKeepsRecordsThatHoldTheirOwnBytes() {
    create();
    final TableSource source = source(RANGE);
    database.transaction(() -> assertThat(drain(source.openRecords())).hasSize(300));
    assertThat(source.pageLoadedRecords()).isZero();
  }

  @Test
  void theRecordsOfABucketThatTheTransactionWroteAreLookedUp() {
    create();
    database.transaction(() -> database.command("sql", "CREATE DOCUMENT TYPE other BUCKETS 1"));
    final TableSource source = source(RANGE);
    database.transaction(() -> {
      database.command("sql", "INSERT INTO other SET n = 1");
      assertThat(drain(source.readRecords())).hasSize(300);
      assertThat(source.pageLoadedRecords()).isEqualTo(300);
      // one of the three buckets, with a third of the records
      database.command("sql", "INSERT INTO t SET k = 5000");
      assertThat(drain(source.readRecords())).hasSize(300);
      assertThat(source.pageLoadedRecords()).isEqualTo(500);
    });
  }

  @Test
  void theRecordsLeftAreLookedUpOnceTheTransactionWritesTheBucket() {
    buckets = 1;
    create();
    database.transaction(() -> database.command("sql", "CREATE DOCUMENT TYPE other BUCKETS 1"));
    final TableSource source = source(RANGE);
    database.transaction(() -> {
      final List<Document> before = drain(source.readRecords());
      assertThat(source.pageLoadedRecords()).isEqualTo(300);
      final Iterator<Document> records = source.readRecords();
      assertThat(records.next().getIdentity()).isEqualTo(before.getFirst().getIdentity());
      // a write to another bucket changes nothing
      database.command("sql", "INSERT INTO other SET n = 1");
      records.next();
      records.next();
      assertThat(source.pageLoadedRecords()).isEqualTo(303);
      // rows of the batch in hand: the change and the deletion are seen, as with a lookup of each
      database.lookupByRID(before.get(10).getIdentity(), true).asDocument().modify().set("s", "changed").save();
      database.deleteRecord(database.lookupByRID(before.get(20).getIdentity(), true));
      final List<Document> after = drain(records);
      assertThat(source.pageLoadedRecords()).isEqualTo(303);
      assertThat(after).hasSize(296).extracting(Document::getIdentity).doesNotContain(before.get(20).getIdentity());
      assertThat(after.get(7).getString("s")).isEqualTo("changed");
    });
  }

  /** The next transaction has written as many pages as the one before it had, but in the bucket of the range. */
  @Test
  void aTransactionBegunWhileTheResultIsConsumedIsAskedAgain() {
    buckets = 1;
    create();
    database.transaction(() -> database.command("sql", "CREATE DOCUMENT TYPE other BUCKETS 1"));
    final TableSource source = source(RANGE);
    database.begin();
    try {
      final RID changed = drain(source.readRecords()).get(10).getIdentity();
      database.command("sql", "INSERT INTO other SET n = 1");
      final Iterator<Document> records = source.readRecords();
      records.next();
      final int written = ((DatabaseInternal) database).getTransaction().getModifiedPages();
      database.commit();
      database.begin();
      database.lookupByRID(changed, true).asDocument().modify().set("s", "changed").save();
      assertThat(((DatabaseInternal) database).getTransaction().getModifiedPages()).as("the case the test is for").isEqualTo(written);
      assertThat(drain(records)).filteredOn(d -> d.getIdentity().equals(changed)).extracting(d -> d.getString("s"))
          .containsExactly("changed");
    } finally {
      database.rollback();
    }
  }

  @Test
  void aRecordReadAheadThatAnotherTransactionIsChangingFailsNoRowBeforeIt() {
    buckets = 1;
    create();
    final TableSource source = source(RANGE);
    database.transaction(() -> {
      final List<Document> all = drain(source.readRecords());
      final long[] positions = all.stream().mapToLong(d -> d.getIdentity().getPosition()).toArray();
      // the iterator gives two records and fails on the batch after them
      final Iterator<Record> two = new Iterator<>() {
        private int at;

        @Override
        public boolean hasNext() {
          return true;
        }

        @Override
        public Record next() {
          if (at == 2)
            throw new ConcurrentModificationException("being changed");
          return all.get(at++);
        }
      };
      final Iterator<Record> records = source.new BucketRecords(
          new Positions(all.getFirst().getIdentity().getBucketId(), positions, positions.length), two);
      final List<RID> read = new ArrayList<>();
      records.forEachRemaining(record -> read.add(record.getIdentity()));
      assertThat(read).containsExactlyElementsOf(all.stream().map(Document::getIdentity).toList());
      assertThat(source.pageLoadedRecords()).isEqualTo(302);
    });
  }

  /** The index of a type holds the records of the types under it too: with ONLY they are not read, so no event runs for them. */
  @Test
  void theRecordsOfATypeUnderTheTableAreNotReadWithOnly() throws Exception {
    create();
    database.transaction(() -> database.command("sql", "CREATE DOCUMENT TYPE child EXTENDS t BUCKETS 1"));
    database.transaction(() -> {
      for (int i = 100; i < 200; i++)
        database.newDocument("child").set("k", i).set("s", "child").save();
    });
    final String text = RANGE.replace("FROM t", "FROM ONLY t");
    final TableSource only = source(text);
    final AtomicInteger calls = new AtomicInteger();
    final AfterRecordReadListener counter = record -> {
      calls.incrementAndGet();
      return record;
    };
    database.getSchema().getType("child").getEvents().registerListener(counter);
    try {
      database.transaction(() -> assertThat(drain(only.readRecords())).hasSize(300).allMatch(d -> d.getTypeName().equals("t")));
    } finally {
      database.getSchema().getType("child").getEvents().unregisterListener(counter);
    }
    assertThat(calls).hasValue(0);
    assertThat(only.pageLoadedRecords()).isEqualTo(300);
    assertThat(run(RANGE)).as("without ONLY").hasSize(400);

    // another transaction commits a row of the child type on a page that this one wrote: the commit goes through
    database.begin();
    database.newDocument("child").set("k", 5000).save();
    final Thread other = new Thread(() -> database.transaction(() -> database.newDocument("child").set("k", 201).set("s", "theirs").save()));
    other.start();
    other.join();
    assertThat(run(text)).hasSize(300).doesNotContain("201|theirs");
    database.commit();
  }

  @Test
  void aRepeatableReadTransactionAnswersAsALookupDoes() throws Exception {
    buckets = 1;
    create();
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    try {
      database.command("sql", "INSERT INTO t SET k = 5000, s = 'mine'");
      assertThat(run(RANGE)).hasSize(300);
      final RID theirs = commitElsewhere(200);
      final List<String> rows = run(RANGE);
      boolean seen = true;
      try {
        database.lookupByRID(theirs, true);
      } catch (final RecordNotFoundException e) {
        seen = false;
      }
      assertThat(rows).hasSize(seen ? 301 : 300);
    } finally {
      database.rollback();
    }
  }

  @Test
  void theCommitAfterReadingAnotherTransactionsRowGoesAsAfterALookupOfIt() throws Exception {
    buckets = 1;
    create();
    final String afterLookups = commitAfter(200, theirs -> database.lookupByRID(theirs, true));
    final String afterRange = commitAfter(201, theirs -> assertThat(run(RANGE)).contains("201|theirs"));
    assertThat(afterRange).isEqualTo(afterLookups);
  }

  /** Writes a row, lets another transaction commit one on the same page, reads it and commits: how the commit ended. */
  private String commitAfter(final int key, final Consumer<RID> read) throws Exception {
    database.begin();
    database.command("sql", "INSERT INTO t SET k = 5000, s = 'mine'");
    read.accept(commitElsewhere(key));
    try {
      database.commit();
      return "committed";
    } catch (final RuntimeException e) {
      return e.getClass().getSimpleName();
    }
  }

  private RID commitElsewhere(final int key) throws InterruptedException {
    final RID[] theirs = new RID[1];
    final Thread other = new Thread(
        () -> database.transaction(() -> theirs[0] = database.newDocument("t").set("k", key).set("s", "theirs").save().getIdentity()));
    other.start();
    other.join();
    return theirs[0];
  }

  @Test
  void recordsThatAreNotWholeOnTheirOwnPageAndExternalValues() {
    create();
    database.transaction(() -> {
      database.getSchema().getType("t").createProperty("x", String.class).setExternal(true);
    });
    database.transaction(() -> {
      // longer than a page, moved off its full page, and a value kept in another bucket
      database.command("sql", "UPDATE t SET s = ? WHERE k = 110", "m".repeat(300_000));
      database.command("sql", "UPDATE t SET s = ? WHERE k = 120", "p".repeat(3_000));
      database.command("sql", "UPDATE t SET x = 'outside' WHERE k = 130");
    });

    database.transaction(() -> assertThat(run(RANGE)).hasSize(300).containsExactlyElementsOf(expected(100, 400)));
    assertThat(run("SELECT k, x, length(s) FROM t WHERE k >= 110 AND k <= 130 AND k % 10 = 0"))
        .containsExactlyInAnyOrder("110|null|300000", "120|null|3000", "130|outside|4");
    final TableSource source = source(RANGE);
    database.transaction(() -> assertThat(drain(source.readRecords())).hasSize(300));
    assertThat(source.pageLoadedRecords()).isEqualTo(300);
  }
}
