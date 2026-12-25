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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A condition that is constantly not true reads no record, as the {@code One-Time Filter: false} of PostgreSQL (fork issue #738).
 * The answers are those of PostgreSQL 18.7.
 */
class ConstantFalseReadsNothingTest extends TestHelper {
  private static final int ROWS = 500;

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE g (k integer, v integer, z integer)").close();
    database.command("postgresql", "CREATE TABLE o (i integer)").close();
    database.transaction(() -> {
      for (int i = 0; i < ROWS; i++)
        database.command("postgresql", "INSERT INTO g VALUES ($1, $2, 0)", i % 50, i).close();
      for (int i = 40; i < 60; i++)
        database.command("postgresql", "INSERT INTO o VALUES ($1)", i).close();
    });
  }

  private long readBy(final String sql, final String... expected) {
    final long before = (Long) database.getStats().get("readRecord");
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    assertThat(rows).as(sql).containsExactly(expected);
    return (Long) database.getStats().get("readRecord") - before;
  }

  @Test
  void aQueryReadsNothing() {
    for (final String condition : new String[] { "false", "NULL", "v > 3 AND false", "1 / z > 0 AND false", "NOT (v > 3 OR true)", "1 = 0", "v > 3 AND 2 < 1",
        "1 = 0 OR 'a' = 'b'", "NOT (1 = 1)", "3 BETWEEN 4 AND 5", "NULL = 1", "NULL IS NOT NULL", "1 IN (2, 3)",
        "1 BETWEEN 0 AND 2 AND 2 BETWEEN 3 AND 4" }) {
      assertThat(readBy("SELECT v FROM g WHERE " + condition)).as(condition).isZero();
      assertThat(readBy("SELECT count(*), sum(v) FROM g WHERE " + condition, "0|null")).as(condition).isZero();
      assertThat(readBy("SELECT k, count(*) FROM g WHERE " + condition + " GROUP BY k")).as(condition).isZero();
      assertThat(readBy("SELECT v, row_number() OVER (ORDER BY v) FROM g WHERE " + condition)).as(condition).isZero();
      assertThat(readBy("SELECT x.v FROM (SELECT v FROM g WHERE " + condition + ") x")).as(condition).isZero();
    }
  }

  @Test
  void aJoinReadsNothing() {
    for (final String join : new String[] { "g JOIN o ON g.k = o.i", "g LEFT JOIN o ON g.k = o.i", "g FULL JOIN o ON g.k = o.i", "g, o" })
      for (final String condition : new String[] { "false", "g.v > 3 AND NULL", "1 / g.z > 0 AND false" })
        assertThat(readBy("SELECT count(*) FROM " + join + " WHERE " + condition, "0")).as(join + " " + condition).isZero();
  }

  @Test
  void aConditionOfAnInnerJoinOrOfHavingToo() {
    assertThat(readBy("SELECT count(*) FROM g JOIN o ON false", "0")).isZero();
    assertThat(readBy("SELECT count(*) FROM g JOIN o ON g.k = o.i AND 1 = 0", "0")).isZero();
    assertThat(readBy("SELECT count(*) FROM g JOIN LATERAL (SELECT i FROM o WHERE o.i = g.k) x ON 1 = 0", "0")).isZero();
    assertThat(readBy("SELECT k, count(*) FROM g GROUP BY k HAVING false")).isZero();
    assertThat(readBy("SELECT sum(v) FROM g HAVING 1 = 0")).isZero();
    // an outer join keeps its rows, and reads the preserved side only (fork issue #730)
    for (final String join : new String[] { "g LEFT JOIN o ON false", "g LEFT JOIN o ON g.k = o.i AND 1 = 0", "o RIGHT JOIN g ON false",
        "g LEFT JOIN LATERAL (SELECT i FROM o WHERE o.i = g.k) o ON 1 = 0" })
      assertThat(readBy("SELECT count(*), count(o.i) FROM " + join, ROWS + "|0")).as(join).isEqualTo(ROWS);
  }

  @Test
  void thePlanSaysSo() {
    final String line = "READ NOTHING, the condition is never true";
    for (final String sql : new String[] { "SELECT v FROM g WHERE 1 = 0", "SELECT sum(v) FROM g HAVING false", "UPDATE g SET v = 1 WHERE false",
        "DELETE FROM g WHERE v > 3 AND NULL" })
      assertThat(plan(sql)).as(sql).contains(line);
    assertThat(plan("SELECT v FROM g WHERE v > 3")).doesNotContain(line);
  }

  private String plan(final String sql) {
    try (final ResultSet resultSet = database.command("postgresql", "EXPLAIN " + sql)) {
      return resultSet.stream().map(row -> row.toJSON().toString()).collect(Collectors.joining());
    }
  }

  /** What can change from row to row, or fails, is no constant. */
  @Test
  void aConditionThatMayChangeOrFailsIsNotFolded() {
    database.command("postgresql", "CREATE SEQUENCE s").close();
    readBy("SELECT count(*) FROM o WHERE nextval('s') <= 5", "5");
    readBy("SELECT count(*) FROM o WHERE random() < 0", "0");
    database.command("postgresql", "CREATE TABLE nothing (a integer)").close();
    // no row is tested, so the division that would fail is not made: i is a value of the outer row
    readBy("SELECT count((SELECT a FROM nothing WHERE 1 / (o.i - 40) > 0)) FROM o", "0");
    // PostgreSQL works from the left: a constant false decides what stands behind it, not what stands before it
    for (final String condition : new String[] { "1 / 0 = 1", "1 / 0 = 1 AND 1 = 0", "1 / 0 = 1 AND false",
        "abs(1 / 0) = 1 AND false" })
      assertThatThrownBy(() -> readBy("SELECT v FROM g WHERE " + condition), condition)
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("22012"));
    assertThat(readBy("SELECT v FROM g WHERE 1 = 0 AND 1 / 0 = 1")).isZero();
  }

  /** The type of a NULL that an operator gives is still checked against the column. */
  @Test
  void aNegatedNullIsABoolean() {
    for (final String sql : new String[] { "UPDATE g SET v = NOT NULL", "INSERT INTO g (v) VALUES (NOT NULL)", "UPDATE g SET v = NOT true" })
      assertThatThrownBy(() -> database.transaction(() -> readBy(sql)), sql)
          .hasStackTraceContaining("is of type integer but expression is of type boolean");
  }

  @Test
  void aWriteReadsNothing() {
    database.transaction(() -> {
      assertThat(readBy("UPDATE g SET v = 1 WHERE v > 3 AND false RETURNING v")).isZero();
      assertThat(readBy("DELETE FROM g WHERE false RETURNING v")).isZero();
    });
    readBy("SELECT count(*) FROM g WHERE v > 1", String.valueOf(ROWS - 2));
  }

  /** The key 50 and the ones after it have no row: the answer over no rows costs no pass over the table. */
  @Test
  void theAnswerOfAKeyWithNoRowReadsNothing() {
    final String sql = "SELECT sum((SELECT count(*) FROM g WHERE g.k = o.i)) FROM o";
    // one row of o, one run for the first key, and one pass for the groups
    assertThat(readBy(sql, "100")).isEqualTo(20 + 2 * ROWS);
  }

  @Test
  void aConditionThatIsTrueOrOnlySometimesFalseReads() {
    assertThat(readBy("SELECT count(*) FROM g WHERE v < 0 OR true", String.valueOf(ROWS))).isGreaterThanOrEqualTo(ROWS);
    assertThat(readBy("SELECT count(*) FROM g WHERE v < 0", "0")).isEqualTo(ROWS);
  }
}
