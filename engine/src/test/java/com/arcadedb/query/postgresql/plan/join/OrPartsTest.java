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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An {@code OR} over two tables filters each of them before the join (fork issue #764). Table {@code a} has the rows {@code (id, x, y)} for
 * all {@code x} and {@code y} of 0, 1, 2, and {@code NULL}, and {@code b} the same, so that every branch meets every value.
 */
class OrPartsTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String table : new String[] { "a", "b", "c" }) {
      database.command("postgresql", "CREATE TABLE " + table + " (id integer, x integer, y integer)").close();
      database.transaction(() -> rows("INSERT INTO " + table + " SELECT g, nullif(g % 4, 3), nullif(g / 4, 3) FROM generate_series(0, 15) g"));
    }
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf(row.<Object>getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  private String plan(final String sql) {
    return String.join("\n", rows("EXPLAIN " + sql));
  }

  /** Each condition gives the rows that it gives inside a {@code CASE}, which nothing is taken out of. */
  @ParameterizedTest
  @ValueSource(strings = {
      "(a.x = 1 AND b.y = 2) OR (a.x = 0 AND b.y = 1)",
      "(a.id = b.id AND a.x = 1 AND b.y = 2) OR (a.id = b.id AND a.x = 0 AND b.y = 1)",
      "(a.x = 1 AND b.y = 2) OR a.y = 0",
      "(a.x = 1 AND a.y IS NULL AND b.y = 2) OR (b.x IS NULL AND a.x IS NULL)",
      "(a.x = 1 AND b.y = a.x + 1) OR (a.y > b.y AND a.x = 2)",
      "(a.x = 1 AND (b.y = 2 OR (a.y = 0 AND b.x = 1))) OR (a.x = 2 AND (b.y = 0 OR b.y = a.y))",
      "coalesce((a.x = 1 AND b.y = 2) OR (a.x = 0 AND b.y = 1), false) = false",
      "NOT ((a.x = 1 AND b.y = 2) OR (a.x = 0 AND b.y = 1))",
      "(a.x = 1 AND b.y = 2) OR (a.x = 0 AND 1 = 1)",
      "(a.x = 1 AND b.y = 2) OR false",
      "a.x = 1 OR b.y = 2",
      "(a.x = 1 AND b.y = 2) OR (a.x = 0 AND b.y = (SELECT max(x) FROM c))" })
  void theAnswerIsThatOfTheCondition(final String condition) {
    final String same = "CASE WHEN " + condition + " THEN true ELSE false END";
    final String select = "SELECT a.id, b.id AS other FROM a ";
    for (final String join : new String[] { "JOIN b ON ", "LEFT JOIN b ON ", "RIGHT JOIN b ON ", "FULL JOIN b ON a.id = b.id AND " })
      assertThat(rows(select + join + "(" + condition + ")")).as(join + condition).isNotEmpty()
          .containsExactlyInAnyOrderElementsOf(rows(select + join + same));
    for (final String join : new String[] { ", b", "LEFT JOIN b ON a.id = b.id + 1", "RIGHT JOIN b ON a.id = b.id + 1",
        "FULL JOIN b ON a.id = b.id + 1", "JOIN c ON a.id = c.id LEFT JOIN b ON c.id = b.id + 1" })
      assertThat(rows(select + join + " WHERE " + condition)).as(join + " WHERE " + condition)
          .containsExactlyInAnyOrderElementsOf(rows(select + join + " WHERE " + same));
  }

  @Test
  void bothTablesAreFiltered() {
    final String condition = "(a.id = b.id AND a.x = 1 AND b.y = 2) OR (a.id = b.id AND a.x = 0 AND b.y = 1)";
    for (final String sql : new String[] { "SELECT a.id FROM a, b WHERE " + condition, "SELECT a.id FROM a JOIN b ON " + condition })
      assertThat(plan(sql)).as(sql).contains("HASH JOIN INNER ON (a.id = b.id)").contains("FILTER pushed to a: ((a.x = 1) OR (a.x = 0))")
          .contains("FILTER pushed to b: ((b.y = 2) OR (b.y = 1))");
  }

  @Test
  void aTableThatABranchSaysNothingAboutIsNotFiltered() {
    assertThat(plan("SELECT a.id FROM a, b WHERE a.id = b.id AND ((a.x = 1 AND b.y = 2) OR a.x = 0)"))
        .contains("FILTER pushed to a: ").doesNotContain("FILTER pushed to b: ");
    assertThat(plan("SELECT a.id FROM a, b WHERE a.id = b.id AND (a.x = 1 OR b.y = 2)")).doesNotContain("FILTER pushed");
    // ranges alone can keep every row
    assertThat(plan("SELECT a.id FROM a, b WHERE a.id = b.id AND ((a.x >= 1 AND b.y = 2) OR (a.x < 1 AND a.y > 0 AND b.y IN (0, 1)))"))
        .contains("FILTER pushed to b: ").doesNotContain("FILTER pushed to a: ");
  }

  /** The table that an outer join fills with {@code NULL} is filtered by {@code ON}, and the other one by {@code WHERE}. */
  @Test
  void anOuterJoinIsFilteredOnOneSide() {
    final String condition = "((a.x = 1 AND b.y = 2) OR (a.x = 0 AND b.y = 1))";
    assertThat(plan("SELECT a.id FROM a LEFT JOIN b ON a.id = b.id WHERE " + condition))
        .contains("FILTER pushed to a: ").doesNotContain("FILTER pushed to b: ");
    assertThat(plan("SELECT a.id FROM a LEFT JOIN b ON a.id = b.id AND " + condition))
        .contains("FILTER pushed to b: ").doesNotContain("FILTER pushed to a: ");
    assertThat(plan("SELECT a.id FROM a RIGHT JOIN b ON a.id = b.id AND " + condition))
        .contains("FILTER pushed to a: ").doesNotContain("FILTER pushed to b: ");
    assertThat(plan("SELECT a.id FROM a FULL JOIN b ON a.id = b.id AND " + condition)).doesNotContain("FILTER pushed");
  }

  @Test
  void aVolatileFunctionAndASubqueryStayInTheJoin() {
    assertThat(plan("SELECT a.id FROM a, b WHERE a.id = b.id AND ((a.x < random() AND b.y = 2) OR (a.x = 0 AND b.y = 1))"))
        .doesNotContain("FILTER pushed");
    assertThat(plan("SELECT a.id FROM a, b WHERE a.id = b.id AND ((a.x < (SELECT 1) AND b.y = 2) OR (a.x = 0 AND b.y = 1))"))
        .doesNotContain("FILTER pushed");
  }

  /** What is taken out of an {@code OR} is tested after the conditions that are written, wherever they are. */
  @Test
  void aWrittenConditionGuardsTheOneFromTheOr() {
    final String or = "((10 / a.x = 10 AND b.y = 2) OR (10 / a.x = 5 AND b.y = 1))";
    for (final String sql : new String[] { "SELECT a.id FROM a JOIN b ON a.id = b.id AND a.x > 0 WHERE " + or,
        "SELECT a.id FROM b JOIN a ON a.id = b.id AND a.x > 0 WHERE " + or,
        "SELECT a.id FROM (a JOIN c ON a.id = c.id AND a.x > 0) JOIN b ON a.id = b.id AND " + or,
        "SELECT a.id FROM a, b WHERE " + or + " AND a.id = b.id AND a.x > 0" })
      assertThat(rows(sql)).as(sql).containsExactlyInAnyOrder("9", "6");
  }

  /** Nor is a condition that reads no table left out beside those that it may guard. */
  @Test
  void aConditionOnNoTableStaysInTheBranch() {
    final String select = "SELECT a.id FROM a, b WHERE a.id = b.id AND ";
    for (final String guard : new String[] { "(o.n <> 0 AND a.x / o.n = 1 AND b.y = 2)", "((o.n <> 0 AND b.y = 2) AND a.x / o.n = 1)",
        "(b.y = 2 AND (o.n <> 0 AND a.x / o.n = 1))" })
      assertThat(rows("SELECT o.n, array(" + select + "(" + guard + " OR (a.x = 0 AND b.y = 1)) ORDER BY 1) AS ids FROM (VALUES (0), (1)) o(n)"))
          .as(guard).hasSize(2);
    assertThat(plan(select + "((1 = 1 AND a.x = 1 AND b.y = 2) OR (a.x = 0 AND b.y = 1))")).contains("FILTER pushed to a: ");
    // it does not make a branch narrow
    assertThat(plan(select + "((1 = 1 AND a.x > 1 AND b.y = 2) OR (a.x = 0 AND b.y = 1))")).doesNotContain("FILTER pushed to a: ");
  }

  /** A column of {@code USING} with two types is of both tables. */
  @Test
  void aColumnOfUsingWithTwoTypes() {
    database.command("postgresql", "CREATE TABLE v (k integer, x integer)").close();
    database.command("postgresql", "CREATE TABLE w (k bigint)").close();
    database.transaction(() -> {
      rows("INSERT INTO v SELECT g, g % 4 FROM generate_series(0, 15) g");
      rows("INSERT INTO w SELECT g FROM generate_series(0, 15) g");
    });
    assertThat(rows("SELECT k FROM v JOIN w USING (k) WHERE k = 5")).containsExactly("5");
    assertThat(rows("SELECT k, c.id FROM v JOIN w USING (k), c WHERE k = c.y AND c.x = 0 AND v.x = 1")).containsExactly("1|4");
    final String or = "(k = c.y AND v.x = 1) OR (c.id = 9 AND v.x = 2)";
    final String same = "CASE WHEN " + or + " THEN true ELSE false END";
    for (final String from : new String[] { "SELECT k, c.id FROM v JOIN w USING (k), c WHERE ",
        "SELECT k, c.id FROM (v JOIN w USING (k)) JOIN c ON " })
      assertThat(rows(from + or)).as(from).hasSize(8).containsExactlyInAnyOrderElementsOf(rows(from + same));
  }

  /** The two nations of TPC-H Q7: one table twice, with two names. */
  @Test
  void aTableThatIsReadTwice() {
    final String sql = "SELECT m.id, n.id AS other FROM a m JOIN c ON m.id = c.id JOIN a n ON c.id = n.id + 4 WHERE (m.y = 2 AND n.y = 1) OR (m.y = "
        + "1 AND n.y = 2)";
    assertThat(plan(sql)).contains("FILTER pushed to m: ((m.y = 2) OR (m.y = 1))").contains("FILTER pushed to n: ((n.y = 1) OR (n.y = 2))");
    assertThat(rows(sql)).containsExactlyInAnyOrder("8|4", "9|5", "10|6", "11|7");
  }
}
