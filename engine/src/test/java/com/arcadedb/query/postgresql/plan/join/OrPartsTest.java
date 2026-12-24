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
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

  /** What is taken out of an {@code OR} raises no error that the statement does not raise. */
  @Test
  void aGuardOfTheOr() {
    final String or = "((10 / a.x = 10 AND b.y = 2) OR (10 / a.x = 5 AND b.y = 1))";
    for (final String sql : new String[] { "SELECT a.id FROM a JOIN b ON a.id = b.id AND a.x > 0 WHERE " + or,
        "SELECT a.id FROM b JOIN a ON a.id = b.id AND a.x > 0 WHERE " + or,
        "SELECT a.id FROM (a JOIN c ON a.id = c.id AND a.x > 0) JOIN b ON a.id = b.id AND " + or,
        "SELECT a.id FROM a, b WHERE a.id = b.id AND a.x > 0 AND " + or,
        // a condition on the other table
        "SELECT a.id FROM a JOIN c ON a.id = c.id AND c.x > 0 JOIN b ON a.id = b.id WHERE " + or })
      assertThat(rows(sql)).as(sql).containsExactlyInAnyOrder("9", "6");
    // the rows of the join raise it
    assertThatThrownBy(() -> rows("SELECT a.id FROM a JOIN b ON a.id = b.id WHERE " + or)).hasMessageContaining("division by zero");
  }

  /** The guard is a condition on no table, in the branch or beside the {@code OR}. */
  @Test
  void aGuardThatReadsNoTable() {
    final String other = " OR (a.x = 0 AND b.y = 1))";
    for (final String condition : new String[] { "JOIN b ON a.id = b.id WHERE ((o.n <> 0 AND a.x / o.n = 1 AND b.y = 2)" + other,
        "JOIN b ON a.id = b.id WHERE ((b.y = 2 AND (o.n <> 0 AND a.x / o.n = 1))" + other,
        "JOIN b ON a.id = b.id WHERE o.n <> 0 AND ((a.x / o.n = 1 AND b.y = 2)" + other,
        "LEFT JOIN b ON a.id = b.id AND o.n <> 0 AND ((a.x = 1 AND b.y / o.n = 2)" + other,
        "RIGHT JOIN b ON a.id = b.id AND o.n <> 0 AND ((a.x / o.n = 1 AND b.y = 2)" + other })
      assertThat(rows("SELECT o.n, (SELECT count(*) FROM a " + condition + ") AS found FROM (VALUES (0), (1)) o(n)")).as(condition).hasSize(2);
  }

  /** After many errors the filter lets all rows pass, on any thread. */
  @Test
  void manyErrors() {
    final DerivedFilter filter = new DerivedFilter(new Evaluable.Node(PgType.BOOL, row -> {
      if (row[0] == null)
        throw new IllegalStateException("no value");
      return row[0];
    }));
    assertThat(filter.eval(new Object[] { false })).isEqualTo(false);
    for (int i = 0; i < 1000; i++)
      assertThat(filter.eval(new Object[] { null })).isEqualTo(true);
    assertThat(filter.eval(new Object[] { false })).isEqualTo(true);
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

  /** The type that a column of {@code USING} has above the join decides, not that of one table. */
  @Test
  void aColumnOfUsingIsNotReadInTheTypeOfOneTable() {
    database.command("postgresql", "CREATE TABLE v (k integer, x integer)").close();
    database.command("postgresql", "CREATE TABLE w (k numeric)").close();
    database.transaction(() -> {
      rows("INSERT INTO v SELECT g, g % 4 FROM generate_series(0, 15) g");
      rows("INSERT INTO w SELECT g FROM generate_series(0, 15) g");
    });
    for (final String join : new String[] { "v JOIN w USING (k)", "v LEFT JOIN w USING (k)", "w JOIN v USING (k)", "w RIGHT JOIN v USING (k)" }) {
      assertThat(rows("SELECT v.k FROM " + join + " WHERE k / 2 = 0.5")).as(join).containsExactly("1");
      assertThat(rows("SELECT v.k, c.id FROM " + join + ", c WHERE (k / 2 = 0.5 AND c.id = 1) OR (k = 9 AND c.id = 2)")).as(join)
          .containsExactlyInAnyOrder("1|1", "9|2");
      assertThat(rows("SELECT v.k FROM " + join + " JOIN c ON k / 2 = c.id + 0.5 WHERE v.k < 6")).as(join)
          .containsExactlyInAnyOrder("1", "3", "5");
    }
  }

  /** In a subquery neither, nor where a computation is out of range for one of two integer types. */
  @Test
  void aColumnOfUsingInASubqueryAndInAComputation() {
    database.command("postgresql", "CREATE TABLE v (k integer PRIMARY KEY)").close();
    database.command("postgresql", "CREATE TABLE w (k numeric)").close();
    database.command("postgresql", "CREATE TABLE l (k bigint)").close();
    database.transaction(() -> {
      for (final String table : new String[] { "v", "w", "l" })
        rows("INSERT INTO " + table + " VALUES (1), (5)");
    });
    for (final String condition : new String[] { "k / 2 IN (SELECT 0.5)", "k / 2 = (SELECT 0.5)", "EXISTS (SELECT 1 FROM a WHERE a.id + 0.5 = k / 2)" })
      assertThat(rows("SELECT v.k FROM v JOIN w USING (k) WHERE " + condition)).as(condition).startsWith("1");
    assertThat(rows("SELECT k FROM v JOIN l USING (k) WHERE k * 1000000000 > 0")).containsExactlyInAnyOrder("1", "5");
    assertThat(rows("SELECT k FROM v JOIN l USING (k) WHERE k + 2147483647 IN (2147483648, 0)")).containsExactly("1");
    // a text in quotes has the type of the column, which is bigint
    assertThat(rows("SELECT k FROM v JOIN l USING (k) WHERE k = '5000000000'")).isEmpty();
    assertThat(rows("SELECT k FROM v JOIN l USING (k) WHERE k IN ('5000000000', '5')")).containsExactly("5");
    assertThat(plan("SELECT k FROM v JOIN l USING (k) JOIN a ON k = a.id")).contains("HASH JOIN INNER ON (k = a.id)");
    // a comparison is still a lookup in the index of one table
    assertThat(plan("SELECT k FROM v JOIN l USING (k) WHERE k = 5")).contains("FETCH FROM INDEX v[k]");
    assertThat(rows("SELECT k FROM v JOIN l USING (k) WHERE k = 5")).containsExactly("5");
  }

  /** A condition from above is tested after those of the join inside. */
  @Test
  void aConditionOfTheInnerJoinGuardsOneFromAbove() {
    assertThat(rows("SELECT b.id, a.x FROM b LEFT JOIN (a JOIN c ON a.id = c.id AND a.x > 0) ON a.id = b.id AND 10 / a.x = 10 WHERE b.id < 2"))
        .containsExactlyInAnyOrder("0|null", "1|1");
    for (final String sql : new String[] { "a.x > 0 WHERE 10 / a.x = 10", "10 / a.x = 10 WHERE a.x > 0", "10 / a.x = 10 AND a.x > 0 WHERE true",
        "a.x <> (SELECT min(x) FROM b) WHERE 10 / a.x = 10", "a.x > 1000 - 999 - 1 WHERE 10 / a.x = 10", "10 / a.x = 10 WHERE a.x > 1000 - 999 - 1", "10 / (a.x * c.y) = 10 WHERE a.x * c.y > 0",
        "a.x = a.x + 0 * 1 WHERE a.x > 0 AND 10 / a.x = 10 AND a.id = ANY (ARRAY[1, 5, 9, 13])" })
      assertThat(rows("SELECT a.id FROM a JOIN c ON a.id = c.id AND " + sql + " AND a.id < 6")).as(sql).contains("5");
    // above an outer join, on the rows of a LATERAL item, and with a constant that is converted
    final String guarded = " WHERE 10 / c.x = 10 AND c.x > CAST(0 AS integer) AND a.id < 6";
    for (final String from : new String[] { "a LEFT JOIN c ON a.id = c.id", "a, LATERAL (SELECT c.* FROM c WHERE c.id = a.id LIMIT 1) c",
        "a JOIN c ON a.id = c.id" })
      assertThat(rows("SELECT a.id FROM " + from + guarded)).as(from).containsExactlyInAnyOrder("1", "5");
    assertThat(rows("SELECT a.id FROM a JOIN c ON a.id = c.id AND a.x > 0 WHERE 10 / a.x = 10 AND a.id < 6")).containsExactlyInAnyOrder("1", "5");
    assertThat(rows("SELECT a.id FROM c JOIN a ON a.id = c.id AND a.x > 0 WHERE 10 / a.x = 10 AND a.id < 6")).containsExactlyInAnyOrder("1", "5");
  }

  /** The lookup in a unique index is taken, wherever its condition is written. */
  @Test
  void aUniqueIndexIsPreferred() {
    database.command("postgresql", "CREATE TABLE u (id integer PRIMARY KEY, status integer)").close();
    database.command("postgresql", "CREATE INDEX ON u (status)").close();
    database.transaction(() -> rows("INSERT INTO u SELECT g, g % 2 FROM generate_series(0, 15) g"));
    for (final String sql : new String[] { "SELECT u.id FROM u JOIN a ON a.id = u.id AND u.status = 1 WHERE u.id = 5",
        "SELECT u.id FROM u JOIN a ON a.id = u.id AND u.id = 5 WHERE u.status = 1", "SELECT id FROM u WHERE status = 1 AND id = 5" }) {
      assertThat(plan(sql)).as(sql).contains("FETCH FROM INDEX u[id]");
      assertThat(rows(sql)).as(sql).containsExactly("5");
    }
    // nor does an index on more columns take its place, and of two others the one with fewer rows is read
    database.command("postgresql", "CREATE TABLE t (id integer PRIMARY KEY, status integer, kind integer, customer integer)").close();
    for (final String columns : new String[] { "status, kind", "status", "customer" })
      database.command("postgresql", "CREATE INDEX ON t (" + columns + ")").close();
    database.transaction(() -> rows("INSERT INTO t SELECT g, g % 2, g % 2, g % 100 FROM generate_series(0, 999) g"));
    assertThat(plan("SELECT id FROM t WHERE status = 1 AND kind = 1 AND id = 5")).contains("FETCH FROM INDEX t[id]");
    for (final String sql : new String[] { "SELECT t.id FROM a JOIN t ON a.id = t.id AND t.status = 1 WHERE t.customer = 5",
        "SELECT t.id FROM a JOIN t ON a.id = t.id AND t.customer = 5 WHERE t.status = 1", "SELECT id FROM t WHERE status = 1 AND customer = 5 AND id < 9" }) {
      assertThat(plan(sql)).as(sql).contains("FETCH FROM INDEX t[customer]");
      assertThat(rows(sql)).as(sql).containsExactly("5");
    }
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
