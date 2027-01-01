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

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A condition of a join with a subquery that reads a column of the join (fork issue #170): the columns that the subquery reads decide
 * where the condition is evaluated. They were not looked at, so a condition could be moved below the join to one table, where a
 * column of the other table was unknown, or was read from a query around the join. The comparison with PostgreSQL 18 is in
 * {@code PostgreSQLJoinSubqueryTest} of the {@code postgresw} module.
 */
class JoinSubqueryPushdownTest extends TestHelper {
  @Override
  protected void beginTest() {
    // a and b both have a column g, b and o both have a column h
    for (final String statement : List.of("CREATE TABLE a (x int, g int)", "CREATE TABLE b (g int, h int)",
        "CREATE TABLE d (y int, k int)", "CREATE TABLE o (h int)", "INSERT INTO a VALUES (1, 10), (2, 20), (3, 30)",
        "INSERT INTO b VALUES (20, 30), (30, 10)", "INSERT INTO d VALUES (1, 20), (2, 20), (3, 30)", "INSERT INTO o VALUES (20)"))
      database.command("postgresql", statement).close();
  }

  /** The rows are written as {@code x/g} pairs. */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      "FROM a, b WHERE a.x IN (SELECT d.y FROM d WHERE d.k = b.g); 1/20 2/20 3/30",
      "FROM a, b WHERE a.x NOT IN (SELECT d.y FROM d WHERE d.k = b.g); 1/30 2/30 3/20",
      "FROM a, b WHERE b.g IN (SELECT d.k FROM d WHERE d.y = a.x); 1/20 2/20 3/30",
      "FROM a, b WHERE a.x = (SELECT min(d.y) FROM d WHERE d.k = b.g); 1/20 3/30",
      "FROM a, b WHERE 1 = (SELECT count(*) FROM d WHERE d.k = b.g); 1/30 2/30 3/30",
      "FROM a, b WHERE a.x IN (SELECT d.y FROM d WHERE d.k = (SELECT max(e.k) FROM d e WHERE e.k = b.g)); 1/20 2/20 3/30",
      "FROM a, b WHERE EXISTS (SELECT 1 FROM d WHERE d.y = a.x AND d.k = (SELECT max(e.k) FROM d e WHERE e.k = b.g)); 1/20 2/20 3/30",
      "FROM a, b WHERE a.x IN (SELECT d.y FROM d WHERE d.k = h); 3/20",
      "FROM a JOIN b ON a.x IN (SELECT d.y FROM d WHERE d.k = b.g); 1/20 2/20 3/30",
      "FROM a LEFT JOIN b ON b.g IN (SELECT d.k FROM d WHERE d.y = a.x); 1/20 2/20 3/30",
      "FROM a RIGHT JOIN b ON a.x IN (SELECT d.y FROM d WHERE d.k = b.g); 1/20 2/20 3/30",
      "FROM a LEFT JOIN b ON a.x * 10 = b.g WHERE a.x IN (SELECT d.y FROM d WHERE d.k = b.g); 2/20 3/30" })
  void aConditionIsEvaluatedWhereTheColumnsOfItsSubqueryAre(final String from, final String expected) {
    assertThat(rows("SELECT a.x, b.g " + from + " ORDER BY a.x, b.g", "x", "g")).isEqualTo(List.of(expected.split(" ")));
  }

  /** The query around the join has a table or a column of the same name: the join's own one is read. */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      "b; g; a.x IN (SELECT d.y FROM d WHERE d.k = b.g); 20/3 30/3",
      "b; g; a.x = (SELECT min(d.y) FROM d WHERE d.k = b.g); 20/2 30/2",
      "b; g; EXISTS (SELECT 1 FROM d WHERE d.y = a.x AND d.k = (SELECT max(e.k) FROM d e WHERE e.k = b.g)); 20/3 30/3",
      "o; h; a.x IN (SELECT d.y FROM d WHERE d.k = h); 20/1",
      "o; h; a.x IN (SELECT d.y FROM d WHERE d.k = b.g AND d.k = o.h); 20/2" })
  void aColumnOfTheJoinWinsOverOneOfTheQueryAround(final String table, final String column, final String where,
      final String expected) {
    final String statement = "SELECT " + table + "." + column + ", (SELECT count(*) FROM a, b WHERE " + where + ") AS n FROM "
        + table + " ORDER BY " + table + "." + column;
    assertThat(rows(statement, column, "n")).isEqualTo(List.of(expected.split(" ")));
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      // as PostgreSQL: g is in a and in b
      "a.x IN (SELECT d.y FROM d WHERE d.k = g); 42702",
      // PostgreSQL answers: an IN subquery inside an EXISTS that reads both tables is outside the subset
      "EXISTS (SELECT 1 FROM d WHERE d.y = a.x AND d.k IN (SELECT e.k FROM d e WHERE e.k = b.g)); 0A000" })
  void aConditionThatCannotBeAnsweredIsRefused(final String where, final String sqlState) {
    for (final String statement : List.of("SELECT a.x FROM a, b WHERE " + where,
        "SELECT b.g, (SELECT count(*) FROM a, b WHERE " + where + ") AS n FROM b"))
      assertThatThrownBy(() -> rows(statement, "x")).as(statement)
          .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState));
  }

  /**
   * A subquery in a condition of a join is planned a fixed number of times at each level (fork issue #830): these would never end.
   * {@code @} is the next level, {@code #} its number, and {@code ~} the number of the level around it.
   */
  @ParameterizedTest
  @Timeout(60)
  @ValueSource(strings = {
      "SELECT 1 FROM (SELECT 1) a JOIN (SELECT 1) b ON (@) = 1",
      "SELECT 1 FROM (SELECT 1) a, (SELECT 1) b WHERE (@) = 1",
      "SELECT 1 FROM (SELECT 1) a LEFT JOIN (SELECT 1) b ON 1 IN (@)",
      "SELECT 1 FROM a JOIN b ON a.g = b.g AND a.x > (@) WHERE a.x = 2",
      "SELECT 1 FROM a, b WHERE a.g = b.g AND a.x = 2 AND EXISTS (@)",
      "SELECT 1 FROM a a# JOIN b b# ON a#.g = b#.g AND EXISTS (@) WHERE a#.x = 2",
      "SELECT min(a#.x) - 1 FROM a a# JOIN b b# ON a#.g = b#.g AND (@) = 1 WHERE a#.x = a~.x",
      "SELECT 1 FROM a a#, b b# WHERE a#.g = b#.g AND a#.x = a~.x AND 1 IN (@)",
      "SELECT 1 FROM a WHERE a.x = 2 AND EXISTS (SELECT 1 FROM b WHERE b.g / 20 IN (@))",
      "SELECT 1 FROM a a#, b b# WHERE a#.g = b#.g AND EXISTS (SELECT 1 FROM d WHERE d.y = a#.x AND d.k / 20 = (@)) AND a#.x = 2" })
  void subqueriesInsideEachOtherArePlannedOnce(final String level) {
    String query = "SELECT 1";
    for (int i = 40; i > 0; i--)
      query = level.replace("a#", "a" + i).replace("b#", "b" + i).replace("a~", "a" + (i - 1)).replace("@", query);
    assertThat(rows("SELECT a0.x FROM a a0 JOIN b b0 ON a0.g = b0.g AND (" + query + ") = 1 WHERE a0.x = 2", "x")).containsExactly("2");
  }

  /** A correlated {@code EXISTS} in each other. */
  @Test
  @Timeout(60)
  void correlatedExistsInsideEachOtherArePlannedOnce() {
    String query = "SELECT 1";
    for (int i = 40; i > 0; i--)
      query = "SELECT 1 FROM a a" + i + " JOIN b b" + i + " ON a" + i + ".g = b" + i + ".g AND EXISTS (" + query + ") WHERE a" + i
          + ".x = a" + (i - 1) + ".x";
    assertThat(rows("SELECT a0.x FROM a a0 JOIN b b0 ON a0.g = b0.g AND EXISTS (" + query + ") ORDER BY 1", "x")).containsExactly("2", "3");
  }

  /**
   * A correlated {@code EXISTS} in each other whose items are columns, which are planned for their errors, or an aggregate, which runs
   * as it is written (fork issue #1086).
   */
  @ParameterizedTest
  @Timeout(60)
  @ValueSource(strings = { "a#.x", "a#.x, b#.g", "count(*)" })
  void correlatedExistsWithItemsInsideEachOtherArePlannedOnce(final String items) {
    String query = "SELECT 1";
    for (int i = 40; i > 0; i--)
      query = "SELECT " + items.replace("#", String.valueOf(i)) + " FROM a a" + i + " JOIN b b" + i + " ON a" + i + ".g = b" + i
          + ".g AND EXISTS (" + query + ") WHERE a" + i + ".x = a" + (i - 1) + ".x";
    assertThat(rows("SELECT a0.x FROM a a0 JOIN b b0 ON a0.g = b0.g AND EXISTS (" + query + ") ORDER BY 1", "x")).contains("2", "3");
  }

  /** The outer side of an equality in an {@code EXISTS} has the subquery, which reads the row around it. */
  @Test
  @Timeout(60)
  void subqueriesOfAnExistsInsideEachOtherArePlannedOnce() {
    String query = "SELECT 1";
    for (int i = 40; i > 0; i--)
      query = "SELECT 1 FROM a a" + i + " WHERE a" + i + ".x = a" + (i - 1) + ".x AND EXISTS (SELECT 1 FROM b WHERE b.g = a" + i
          + ".g * (" + query + "))";
    assertThat(rows("SELECT a0.x FROM a a0 WHERE (" + query + ") = 1 ORDER BY 1", "x")).containsExactly("2", "3");
  }

  /** A subquery that is planned once is still read where each compilation of it needs it. */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      // h is the one of b, a table of the join, and not the one of o around it
      "SELECT o.h AS v, (SELECT count(*) FROM a JOIN b ON a.g = b.g AND EXISTS (SELECT 1 FROM d WHERE d.k = h) JOIN o p ON true) AS n FROM o; 20/1",
      // b comes after the condition, so there h is the one of o
      "SELECT o.h AS v, (SELECT count(*) FROM a JOIN d ON a.x = d.y AND EXISTS (SELECT 1 FROM d e WHERE e.k = h AND e.y = a.x) JOIN b ON true) AS n FROM o; 20/4",
      "SELECT o.h AS v, (SELECT count(*) FROM a JOIN d ON a.x = d.y AND EXISTS (SELECT 1 FROM d e JOIN d f ON e.k = h AND f.k = h) JOIN b ON true) AS n FROM o; 20/6",
      "SELECT o.h AS v, (SELECT count(*) FROM a JOIN d ON a.x = d.y AND (SELECT max(e.y) FROM d e WHERE e.k = h) = 2 JOIN b ON true) AS n FROM o; 20/6",
      "SELECT o.h AS v, (SELECT count(*) FROM a JOIN d ON a.x = d.y AND a.x IN (SELECT e.y FROM d e WHERE e.k = h) JOIN b ON true) AS n FROM o; 20/4",
      // the merged column of USING is a bigint above the join, and each table has its own type
      "SELECT l.n AS v, count(*) AS n FROM (SELECT x AS n FROM a) l JOIN (SELECT x::bigint AS n FROM a) r USING (n) "
          + "WHERE n = (SELECT max(d.y) FROM d WHERE d.y = n) GROUP BY l.n; 1/1 2/1 3/1",
      "SELECT a.x AS v, b.g AS n FROM a FULL JOIN b ON a.g = b.g WHERE EXISTS (SELECT 1 FROM d WHERE d.k = b.g AND d.y = a.x); 2/20 3/30" })
  void aSubqueryPlannedOnceReadsTheRightColumns(final String statement, final String expected) {
    assertThat(rows(statement, "v", "n")).containsExactlyInAnyOrder(expected.split(" "));
  }

  private List<String> rows(final String statement, final String... columns) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", statement)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> values = new ArrayList<>();
        for (final String column : columns)
          values.add(String.valueOf((Object) row.getProperty(column)));
        rows.add(String.join("/", values));
      }
    }
    return rows;
  }
}
