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
package com.arcadedb.database;

import com.arcadedb.TestHelper;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Two transactions make different records of one page longer, and the page has room for only one of them (fork issue #944): the commit
 * that comes last keeps its record too, with the part that does not fit on another page.
 */
class GrowingRecordsOfOnePageTest extends TestHelper {
  private static final int ROWS = 100;

  private final List<RID> rows = new ArrayList<>();

  @BeforeEach
  void rowsOfOnePage() {
    database.getSchema().buildDocumentType().withName("t").withTotalBuckets(1).create();
    database.transaction(() -> {
      for (int i = 0; i < ROWS; i++)
        rows.add(database.newDocument("t").set("d", "x".repeat(300)).save().getIdentity());
    });
    assertThat(rows.getLast().getPosition()).as("all rows are on the first page").isLessThan(2048);
  }

  @Test
  void bothRowsStay() {
    begin();
    write(0, 'a', 20_000);
    inAnotherTransaction(() -> write(1, 'b', 20_000));
    database.commit();
    assertRows("a20000", "b20000");
  }

  @Test
  void theLastRowOfThePageStays() {
    begin();
    write(ROWS - 1, 'a', 20_000);
    inAnotherTransaction(() -> write(1, 'b', 20_000));
    database.commit();
    assertThat(value(ROWS - 1)).isEqualTo("a20000");
    assertRows("x300", "b20000");
  }

  /** The row does not fit its page when it is written, so it is in two parts before the other transaction takes the room of the first. */
  @Test
  void theLastRowThatIsInPartsAlreadyStays() {
    begin();
    write(ROWS - 1, 'a', 40_000);
    inAnotherTransaction(() -> write(1, 'b', 20_000));
    database.commit();
    assertThat(value(ROWS - 1)).isEqualTo("a40000");
    assertRows("x300", "b20000");
    database.transaction(() -> write(ROWS - 1, 'c', 10));
    assertThat(value(ROWS - 1)).isEqualTo("c10");
    assertRows("x300", "b20000");
  }

  @Test
  void manyRowsOfOneCommitStay() {
    begin();
    for (int i = 0; i < 40; i += 2)
      write(i, 'a', 1_500);
    inAnotherTransaction(() -> {
      for (int i = 1; i < 40; i += 2)
        write(i, 'b', 1_500);
    });
    database.commit();
    for (int i = 0; i < 40; i++)
      assertThat(value(i)).isEqualTo((i % 2 == 0 ? "a" : "b") + 1_500);
    assertRows("a1500", "b1500");
  }

  @Test
  void aRowLongerThanAPageStaysBesideOneThatFillsThePage() {
    begin();
    write(0, 'a', 25_000);
    write(2, 'c', 2_000);
    inAnotherTransaction(() -> write(1, 'b', 200_000));
    inAnotherTransaction(() -> write(3, 'd', 25_000));
    database.commit();
    assertThat(value(2)).isEqualTo("c2000");
    assertThat(value(3)).isEqualTo("d25000");
    assertRows("a25000", "b200000");
  }

  @Test
  void theRestGoesToAPageThatTheTransactionDidNotTouch() {
    final List<RID> second = new ArrayList<>();
    database.transaction(() -> {
      for (int i = 0; i < 4; i++)
        second.add(database.newDocument("t").set("d", "s".repeat(14_000)).save().getIdentity());
    });
    assertThat(second.getLast().getPosition()).as("the last one is on the second page").isGreaterThanOrEqualTo(2048);
    begin();
    write(0, 'a', 8_000);
    inAnotherTransaction(() -> write(1, 'b', 8_000));
    database.commit();
    for (final RID rid : second)
      assertThat(database.lookupByRID(rid, true).asDocument().getString("d")).isEqualTo("s".repeat(14_000));
    assertThat(value(0)).isEqualTo("a8000");
    assertThat(value(1)).isEqualTo("b8000");
    assertSound();
  }

  /** Fork issue #956: the rest of a row lands on a page where the transaction changed one row and another transaction changes another. */
  @Test
  void theRestStaysOnAPageThatAnotherTransactionChanged() {
    final List<RID> second = rowsUntilTheSecondPageIsHalfFull();
    for (final int length : new int[] { 10_000, 90_000 }) {
      final int row = length / 10_000;
      database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
      writeTo(second.get(row), "w");
      write(row, 'a', length);
      inAnotherTransaction(() -> writeTo(second.get(row + 20), "z"));
      database.commit();
      assertThat(value(row)).isEqualTo("a" + length);
      assertThat(database.lookupByRID(second.get(row), true).asDocument().getString("d")).isEqualTo("w");
      assertThat(database.lookupByRID(second.get(row + 20), true).asDocument().getString("d")).isEqualTo("z");
      assertSound();
      // the parts are found again by a later change
      database.transaction(() -> write(row, 'c', length + 5_000));
      assertThat(value(row)).isEqualTo("c" + (length + 5_000));
      database.transaction(() -> write(row, 'e', 10));
      assertSound();
    }
  }

  /** The transaction keeps the second page as it read it. The rest of its row must not be put on that old image. */
  @Test
  void theRestKeepsOffAnOldImageOfAPageUnderRepeatableRead() {
    final List<RID> second = rowsUntilTheSecondPageIsHalfFull();
    database.transaction(() -> {
      for (int i = 80; i < ROWS - 1; i++)
        database.lookupByRID(rows.get(i), true).delete();
    });
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    assertThat(database.lookupByRID(second.get(0), true).asDocument().getString("d")).hasSize(300);
    write(0, 'a', 5_000);
    inAnotherTransaction(() -> {
      write(1, 'b', 5_000);
      writeTo(second.get(1), "z");
    });
    database.commit();
    assertThat(value(0)).isEqualTo("a5000");
    assertThat(value(1)).isEqualTo("b5000");
    assertThat(database.lookupByRID(second.get(1), true).asDocument().getString("d")).isEqualTo("z");
    assertSound();
  }

  @Test
  void aRestThatFindsItsPlaceTakenIsAConflictThatSaysSo() {
    final List<RID> second = rowsUntilTheSecondPageIsHalfFull();
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    writeTo(second.get(0), "w");
    write(0, 'a', 20_000);
    inAnotherTransaction(() -> writeTo(second.get(1), "z".repeat(25_000)));
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class).hasMessageContaining("took the place of a new record");
    assertThat(value(0)).isEqualTo("x300");
    assertThat(database.lookupByRID(second.get(1), true).asDocument().getString("d")).hasSize(25_000);
    assertSound();
  }

  /** Fills the first page and puts rows on the second one, which are returned. */
  private List<RID> rowsUntilTheSecondPageIsHalfFull() {
    final List<RID> second = new ArrayList<>();
    database.transaction(() -> {
      while (second.size() < 90) {
        final RID rid = database.newDocument("t").set("d", "x".repeat(300)).save().getIdentity();
        if (rid.getPosition() >= 2048)
          second.add(rid);
      }
    });
    return second;
  }

  private void writeTo(final RID rid, final String value) {
    database.lookupByRID(rid, true).asDocument().modify().set("d", value).save();
  }

  @Test
  void verticesKeepTheirEdges() {
    database.getSchema().buildVertexType().withName("v").withTotalBuckets(1).create();
    database.getSchema().buildEdgeType().withName("e").withTotalBuckets(1).create();
    rows.clear();
    database.transaction(() -> {
      for (int i = 0; i < ROWS; i++)
        rows.add(database.newVertex("v").set("d", "x".repeat(300)).save().getIdentity());
      for (int i = 0; i < 2; i++)
        rows.get(i).asVertex().newEdge("e", rows.get(5));
    });
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    database.newVertex("v").set("d", "x").save().delete();
    write(0, 'a', 20_000);
    inAnotherTransaction(() -> write(1, 'b', 20_000));
    database.commit();
    assertThat(value(0)).isEqualTo("a20000");
    assertThat(value(1)).isEqualTo("b20000");
    for (int i = 0; i < 2; i++)
      assertThat(rows.get(i).asVertex(true).getVertices(Vertex.DIRECTION.OUT, "e")).hasSize(1);
    assertSound();
  }

  @Test
  void aRowThatWasMovedCanBeChangedAndDeleted() {
    bothRowsStay();
    database.transaction(() -> write(0, 'c', 30_000));
    assertRows("c30000", "b20000");
    database.transaction(() -> write(0, 'e', 10));
    assertRows("e10", "b20000");
    database.transaction(() -> database.lookupByRID(rows.get(0), true).delete());
    assertThat(database.countType("t", false)).isEqualTo(ROWS - 1);
  }

  @Test
  void theSameRowIsStillAConflict() {
    begin();
    write(0, 'a', 20_000);
    inAnotherTransaction(() -> write(0, 'b', 20_000));
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class);
    assertRows("b20000", "x300");
  }

  private void begin() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    // the insert takes the page into the transaction, as it is now
    database.newDocument("t").set("d", "x").save().delete();
  }

  private void write(final int row, final char with, final int length) {
    database.lookupByRID(rows.get(row), true).asDocument().modify().set("d", String.valueOf(with).repeat(length)).save();
  }

  /** The letter of a row and how often it stands there. */
  private String value(final int row) {
    final String value = database.lookupByRID(rows.get(row), true).asDocument().getString("d");
    assertThat(value.chars().allMatch(c -> c == value.charAt(0))).isTrue();
    return value.charAt(0) + "" + value.length();
  }

  private void assertRows(final String first, final String second) {
    assertThat(value(0)).isEqualTo(first);
    assertThat(value(1)).isEqualTo(second);
    assertThat(database.countType("t", false)).isEqualTo(ROWS);
    assertSound();
  }

  private void assertSound() {
    try (final ResultSet check = database.command("sql", "check database")) {
      final Result result = check.next();
      assertThat(result.<Number>getProperty("totalErrors").longValue()).isZero();
      assertThat(result.<Number>getProperty("autoFix").longValue()).isZero();
    }
  }

  private void inAnotherTransaction(final Runnable change) {
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Thread thread = new Thread(() -> {
      try {
        database.transaction(change::run, false, 1);
      } catch (final Throwable e) {
        failure.set(e);
      }
    });
    thread.start();
    try {
      thread.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
    assertThat(failure.get()).isNull();
  }
}
