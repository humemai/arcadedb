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
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Where a {@code NULL} term of an {@code AND} ends the test of a condition, so that a later term raises nothing (fork issue #725).
 * The answers are those of PostgreSQL 18.7.
 */
class NullTermStopsFilterTest extends TestHelper {

  @Override
  protected void beginTest() {
    for (final String sql : new String[] { "CREATE TABLE p (id integer)", "CREATE TABLE l (k integer, qty integer, z integer)",
        "CREATE TABLE c (k int PRIMARY KEY, v int)" })
      database.command("postgresql", sql).close();
    database.transaction(() -> {
      for (final String sql : new String[] { "INSERT INTO p VALUES (1), (NULL)", "INSERT INTO l VALUES (1, 10, 1), (99, 1, 0), (NULL, 3, 0)",
          "INSERT INTO c VALUES (1, NULL)" })
        database.command("postgresql", sql).close();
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

  @Test
  void aFilterStopsAtTheFirstTermThatIsNotTrue() {
    assertThat(rows("SELECT qty FROM l WHERE k > 0 AND k < 50 AND 10 / z > 0")).containsExactly("10");
    assertThat(rows("SELECT qty FROM l WHERE k + NULL > 0 AND 10 / z > 0")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE (k + NULL > 0 AND 10 / z > 0) AND qty > 0")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE NULL AND 10 / z > 0")).isEmpty();
    assertThat(rows("SELECT k, count(*) FROM l GROUP BY k HAVING k + max(NULL::int) > 0 AND 10 / min(z) > 0")).isEmpty();
    assertThat(rows("SELECT id, (SELECT sum(qty) FROM l WHERE l.k = p.id AND 10 / l.z > 0) AS s FROM p"))
        .containsExactlyInAnyOrder("1|10", "null|null");
  }

  @Test
  void aJoinConditionAndAnExistsDoToo() {
    assertThat(rows("SELECT p.id, l.qty FROM p JOIN l ON p.id = 1 AND l.k + p.id * NULL > 0 AND 10 / (l.z * p.id) > 0")).isEmpty();
    assertThat(rows("SELECT p.id, l.qty FROM p LEFT JOIN l ON l.k + p.id + NULL > 0 AND 10 / (l.z * p.id) > 0"))
        .containsExactlyInAnyOrder("1|null", "null|null");
    assertThat(rows("SELECT id FROM p WHERE EXISTS (SELECT 1 FROM l WHERE l.k + p.id * NULL > 0 AND 10 / (l.z * p.id) > 0)")).isEmpty();
  }

  @Test
  void aWriteDoesToo() {
    database.transaction(() -> {
      rows("UPDATE l SET qty = 0 WHERE k + NULL > 0 AND 10 / z > 0");
      rows("DELETE FROM l WHERE k + NULL > 0 AND 10 / z > 0");
      rows("INSERT INTO c VALUES (1, 5) ON CONFLICT (k) DO UPDATE SET v = 7 WHERE c.v > 0 AND 1 / (c.k - 1) > 0");
    });
    assertThat(rows("SELECT qty FROM l")).containsExactlyInAnyOrder("10", "1", "3");
    assertThat(rows("SELECT v FROM c")).containsExactly("null");
  }

  /** {@code BETWEEN} is an {@code AND} of two comparisons, and {@code NOT (a OR b)} one of two negations. */
  @Test
  void aBetweenAndANegatedOrAreTermsToo() {
    assertThat(rows("SELECT qty FROM l WHERE z BETWEEN 5 AND 10 / z")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND qty BETWEEN k AND 10 / z")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND NOT (k > 5 OR 1 / z > 0)")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND NOT (qty > 5 OR NOT (k > 5 AND 1 / z > 0))")).isEmpty();
    // a false first comparison decides the answer everywhere
    assertThat(rows("SELECT z BETWEEN 1 AND 100 / z FROM l")).containsExactlyInAnyOrder("true", "false", "false");
    assertThat(rows("SELECT qty FROM l WHERE z NOT BETWEEN 1 AND 100 / z")).containsExactlyInAnyOrder("1", "3");
    for (final String sql : new String[] { "SELECT qty BETWEEN k AND 10 / z FROM l WHERE k IS NULL",
        "SELECT NOT (k > 5 OR 1 / z > 0) FROM l WHERE k IS NULL", "SELECT qty FROM l WHERE k IS NULL AND NOT (k > 5 AND 1 / z > 0)",
        "SELECT qty FROM l WHERE k IS NULL AND qty NOT BETWEEN k AND 10 / z" })
      assertDivisionByZero(sql);
  }

  /** {@code NOT IN} a list that reads a column is one comparison after the other, and {@code IN} stops at the first true one. */
  @Test
  void theItemsOfAListAreComparedOneByOne() {
    for (final String condition : new String[] { "qty NOT IN (k, 10 / z)", "NOT (qty IN (k, 10 / z))", "qty NOT IN (10 / z, NULL, 1)",
        "qty NOT IN (NULL, 10 / z)", "(qty, k) NOT IN ((3, 1), (10 / z, 1))" })
      assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND " + condition)).as(condition).isEmpty();
    // two or more items that read no column are compared before the others
    assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND qty IN (10 / z, 3, 4)")).containsExactly("3");
    assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND qty NOT IN (10 / z, 3, 4)")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE k IS NULL AND qty NOT IN (10 / z, NULL, (SELECT 1))")).isEmpty();
    assertThatThrownBy(() -> rows("SELECT qty FROM l WHERE k IS NULL AND qty NOT IN (k, (SELECT qty FROM l), 1)")).hasStackTraceContaining(
        "more than one row");
    // where NULL is an answer of its own, the next item is compared
    for (final String sql : new String[] { "SELECT qty NOT IN (k, 10 / z) FROM l WHERE k IS NULL",
        "SELECT qty FROM l WHERE k IS NULL AND qty IN (k, 10 / z)", "SELECT qty FROM l WHERE k IS NULL AND qty IN (10 / z, 3)",
        "SELECT CASE WHEN qty NOT IN (k, 10 / z) THEN 1 ELSE 2 END FROM l WHERE k IS NULL" })
      assertDivisionByZero(sql);
  }

  /** A long list is no deep recursion. */
  @Test
  void aLongList() {
    final String items = IntStream.range(0, 20_000).mapToObj(i -> "z + " + (i + 100)).collect(Collectors.joining(", "));
    assertThat(rows("SELECT count(*) FROM l WHERE qty NOT IN (" + items + ")")).containsExactly("3");
    assertThat(rows("SELECT count(*) FROM l WHERE qty IN (" + items + ", qty)")).containsExactly("3");
  }

  /** A constant that decides an {@code AND} or an {@code OR} is folded before the query runs, wherever it is written. */
  @Test
  void aConstantAfterAFailingTermDecides() {
    assertThat(rows("SELECT qty FROM l WHERE 1 / z > 0 AND NULL")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE 1 / z > 0 AND false")).isEmpty();
    assertThat(rows("SELECT z, count(*) FROM l GROUP BY z HAVING 1 / z > 0 AND false")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE NOT (1 / z > 0 OR true)")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE 1 / z > 0 AND NOT true")).isEmpty();
    assertThat(rows("SELECT NOT NULL::boolean, NOT false FROM p WHERE id = 1")).containsExactly("null|true");
    // the constant ends a join too, before a term that fails
    assertThat(rows("SELECT * FROM p JOIN l ON p.id = l.k WHERE 1 / (l.z - 1) > 0 AND false")).isEmpty();
    assertThat(rows("SELECT qty FROM l WHERE 1 / z > 0 OR true")).hasSize(3);
    assertThat(rows("SELECT 1 / z > 0 AND false FROM l")).containsExactly("false", "false", "false");
    assertThat(rows("SELECT CASE WHEN 1 / z > 0 AND false THEN 1 ELSE 2 END FROM l")).containsExactly("2", "2", "2");
    assertThat(rows("SELECT count(*) FILTER (WHERE 1 / z > 0 AND false) FROM l")).containsExactly("0");
  }

  private void assertDivisionByZero(final String sql) {
    assertThatThrownBy(() -> rows(sql), sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("22012"));
  }

  /** Where {@code NULL} is an answer of its own, the term after it is evaluated, in PostgreSQL too. */
  @Test
  void anywhereElseTheTermAfterANullIsEvaluated() {
    for (final String sql : new String[] { "SELECT qty FROM l WHERE NOT (k + NULL > 0 AND 10 / z > 0)",
        "SELECT count(*) FILTER (WHERE k + NULL > 0 AND 10 / z > 0) FROM l",
        "SELECT CASE WHEN k + NULL > 0 AND 10 / z > 0 THEN 1 ELSE 2 END FROM l", "SELECT k + NULL > 0 AND 10 / z > 0 FROM l" })
      assertDivisionByZero(sql);
    database.command("postgresql", "CREATE TABLE ck (a int, z int, CHECK (a > 0 AND 10 / z > 0))").close();
    assertThatThrownBy(() -> database.transaction(() -> rows("INSERT INTO ck VALUES (NULL, 0)"))).hasStackTraceContaining(
        "division by zero");
    // and a NULL passes a CHECK
    database.transaction(() -> rows("INSERT INTO ck VALUES (NULL, 1)"));
    assertThat(rows("SELECT count(*) FROM ck")).containsExactly("1");
  }
}
