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
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.VertexType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code count(*)} over a whole table is answered from the number of its records, without reading one (fork issue #740). */
class CountWithoutReadingTest extends TestHelper {
  private static final int ROWS = 300;

  @Override
  protected void beginTest() {
    for (final String sql : new String[] { "CREATE TABLE t (a integer, b integer)", "CREATE TABLE u (a integer)" })
      database.command("postgresql", sql).close();
    database.getSchema().createVertexType("sub").addSuperType("t");
    database.transaction(() -> {
      for (int i = 0; i < ROWS; i++)
        database.command("postgresql", "INSERT INTO t VALUES ($1, $2)", i, i % 3 == 0 ? null : i).close();
      for (int i = 0; i < 20; i++)
        database.command("postgresql", "INSERT INTO sub (a, b) VALUES ($1, $1)", 1000 + i).close();
    });
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  private void counted(final String sql, final String... expected) {
    final long before = (Long) database.getStats().get("readRecord");
    assertThat(rows(sql)).as(sql).containsExactly(expected);
    assertThat((Long) database.getStats().get("readRecord") - before).as("records read by %s", sql).isZero();
  }

  private void read(final String sql, final long atLeast, final String... expected) {
    final long before = (Long) database.getStats().get("readRecord");
    assertThat(rows(sql)).as(sql).containsExactly(expected);
    assertThat((Long) database.getStats().get("readRecord") - before).as("records read by %s", sql).isGreaterThanOrEqualTo(atLeast);
  }

  @Test
  void aCountOfTheWholeTableReadsNoRecord() {
    // the first statement of the language reads the records once, for their undeclared properties (fork issue #1096)
    rows("SELECT 1 FROM t LIMIT 0");
    counted("SELECT count(*) FROM t", "320");
    counted("SELECT count(*) FROM ONLY t", "300");
    counted("SELECT count(1), count(*) + 1, -count(*) FROM sub", "20|21|-20");
    counted("SELECT count(*) FROM u", "0");
    counted("SELECT count(*) FROM t HAVING count(*) > 1000");
    counted("SELECT count(*) FROM t HAVING count(*) > 100", "320");
    counted("SELECT count(*) FROM t LIMIT 0");
    counted("SELECT n * 2 FROM (SELECT count(*) AS n FROM t) x", "640");
    counted("SELECT (SELECT count(*) FROM t), (SELECT count(*) FROM u)", "320|0");
    counted("SELECT count(*), sum(count(*)) OVER () FROM t", "320|320");
    counted("SELECT count(*) FROM u UNION ALL SELECT count(*) FROM sub", "0", "20");
  }

  @Test
  void everyOtherCountReads() {
    read("SELECT count(b) FROM t", ROWS, "220");
    read("SELECT count(DISTINCT 1) FROM t", ROWS, "1");
    read("SELECT count(NULL) FROM t", ROWS, "0");
    read("SELECT count(1 ORDER BY a) FROM t", ROWS, "320");
    read("SELECT count(*), max(a) FROM t", ROWS, "320|1019");
    read("SELECT count(*) FILTER (WHERE a < 10) FROM t", ROWS, "10");
    read("SELECT count(*) FROM t WHERE a < 10", ROWS, "10");
    read("SELECT count(*) FROM u GROUP BY a", 0);
  }

  @Test
  void theChangesOfTheOpenTransactionAreCounted() {
    database.begin();
    try {
      rows("INSERT INTO t VALUES (1, 1), (2, 2)");
      rows("DELETE FROM t WHERE a < 5 AND b IS NULL");
      rows("INSERT INTO sub (a, b) VALUES (7, 7)");
      // 0 and 3 are gone
      counted("SELECT count(*) FROM t", "321");
      counted("SELECT count(*) FROM ONLY t", "300");
      assertThat(rows("SELECT count(a) FROM t")).containsExactly("321");
    } finally {
      database.rollback();
    }
    counted("SELECT count(*) FROM t", "320");
  }

  /** Another transaction commits a row between the read of the rows and the count: both are of the moment of the first read. */
  @Test
  void aTransactionWhoseReadsRepeatCountsTheRowsThatItReads() throws Exception {
    for (final boolean rowsFirst : new boolean[] { true, false }) {
      database.begin(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
      try {
        final String first = rowsFirst ? "SELECT a FROM t" : "SELECT count(*) FROM t";
        final String second = rowsFirst ? "SELECT count(*) FROM t" : "SELECT a FROM t";
        final List<String> before = rows(first);
        final Thread other = new Thread(() -> database.transaction(() -> rows("INSERT INTO t VALUES (5000, 1)")));
        other.start();
        other.join();
        final List<String> after = rows(second);
        final List<String> read = rowsFirst ? before : after;
        assertThat(rowsFirst ? after : before).containsExactly(String.valueOf(read.size()));
      } finally {
        database.rollback();
      }
    }
  }

  /** The rows of a statement are those before its writes, or it is refused, as with a scan. */
  @Test
  void aWriteOfTheSameStatementIsNotCounted() {
    database.transaction(() -> assertThat(rows("WITH w AS (INSERT INTO u VALUES (1), (2) RETURNING a) SELECT count(*) FROM w")).containsExactly("2"));
    database.transaction(() -> assertThat(rows("INSERT INTO u SELECT count(*) FROM u RETURNING a")).containsExactly("2"));
    counted("SELECT count(*) FROM u", "3");
  }

  @Test
  void aReadListenerThatHidesARecordIsAsked() {
    final AfterRecordReadListener hidesHalf = record -> record.asDocument().getInteger("a") % 2 == 0 ? record : null;
    database.getSchema().getType("sub").getEvents().registerListener(hidesHalf);
    try {
      assertThat(rows("SELECT count(*) FROM sub")).containsExactly("10");
      assertThat(rows("SELECT count(*) FROM t")).containsExactly("310");
      counted("SELECT count(*) FROM ONLY t", "300");
    } finally {
      database.getSchema().getType("sub").getEvents().unregisterListener(hidesHalf);
    }
  }

  @Test
  void edgesAreCountedToo() {
    final VertexType person = database.getSchema().createVertexType("person");
    final EdgeType knows = database.getSchema().createEdgeType("knows");
    final EdgeType likes = database.getSchema().buildEdgeType().withName("likes").withLightweight(true).create();
    database.transaction(() -> {
      final var a = database.newVertex(person.getName()).save();
      final var b = database.newVertex(person.getName()).save();
      a.newEdge(knows.getName(), b).save();
      b.newEdge(knows.getName(), a).save();
      a.newLightEdge(likes.getName(), b);
    });
    // the first statement of the language in a database reads the records once, for their undeclared properties (fork #1096)
    rows("SELECT 1 FROM person LIMIT 0");
    counted("SELECT count(*) FROM person", "2");
    assertThat(rows("SELECT count(*) FROM knows")).containsExactly("2");
    assertThat(rows("SELECT count(*) FROM likes")).containsExactly("1");
  }
}
