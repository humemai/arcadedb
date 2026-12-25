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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The two terms of a {@code WITH RECURSIVE} union, the statements of PostgreSQL's {@code with.sql} that are left of fork issue #613:
 * a column that the two terms declare with another type modifier (line 1073), and a recursive term that has a {@code WITH} of its
 * own (line 1218). The answers and the message are those of PostgreSQL 18.7.
 */
class RecursiveUnionTermsTest extends TestHelper {
  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(String.join(",", cells));
      }
    }
    return rows;
  }

  @Test
  void aNestedWithInTheRecursiveTermOfAUnionAllAndOfAUnion() {
    for (final String union : List.of("UNION ALL", "UNION")) {
      final List<String> answer = rows("""
          WITH RECURSIVE
            tab(id_key,link) AS (VALUES (1,17), (2,17), (3,17), (4,17), (6,17), (5,17)),
            iter (id_key, row_type, link) AS (
                SELECT 0, 'base', 17
              %s (
                WITH remaining(id_key, row_type, link, min) AS (
                  SELECT tab.id_key, 'true'::text, iter.link, MIN(tab.id_key) OVER ()
                  FROM tab INNER JOIN iter USING (link)
                  WHERE tab.id_key > iter.id_key
                ),
                first_remaining AS (
                  SELECT id_key, row_type, link
                  FROM remaining
                  WHERE id_key=min
                ),
                effect AS (
                  SELECT tab.id_key, 'new'::text, tab.link
                  FROM first_remaining e INNER JOIN tab ON e.id_key=tab.id_key
                  WHERE e.row_type = 'false'
                )
                SELECT * FROM first_remaining
                UNION ALL SELECT * FROM effect
              )
            )
          SELECT * FROM iter ORDER BY id_key
          """.formatted(union));
      assertThat(answer).as(union).containsExactly("0,base,17", "1,true,17", "2,true,17", "3,true,17", "4,true,17", "5,true,17",
          "6,true,17");
    }
  }

  @Test
  void twoTermsWithAnotherTypeModifierAreRefused() {
    assertThatThrownBy(() -> rows("""
        WITH RECURSIVE foo(i) AS
           (SELECT i::numeric(3,0) FROM (VALUES(1),(2)) t(i)
           UNION ALL
           SELECT (i+1)::numeric(10,0) FROM foo WHERE i < 10)
        SELECT * FROM foo""")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
          assertThat(e.getSqlState()).isEqualTo("42804");
          assertThat(e.getMessage()).startsWith(
              "recursive query \"foo\" column 1 has type numeric(3,0) in non-recursive term but type numeric overall");
        });
  }

  @Test
  void twoTermsWithTheSameTypeModifierRun() {
    assertThat(rows("""
        WITH RECURSIVE foo(i) AS
           (SELECT i::numeric(10,0) FROM (VALUES(1),(2)) t(i)
           UNION ALL
           SELECT (i+1)::numeric(10,0) FROM foo WHERE i < 3)
        SELECT * FROM foo ORDER BY i""")).containsExactly("1", "2", "2", "3", "3");
  }

  @Test
  void aVarcharOfAnotherLengthIsRefused() {
    assertThatThrownBy(() -> rows("""
        WITH RECURSIVE foo(i) AS
           (SELECT i::varchar(3) FROM (VALUES(1),(2)) t(i)
           UNION ALL
           SELECT (i::int+1)::varchar(5) FROM foo WHERE i::int < 3)
        SELECT * FROM foo""")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
          assertThat(e.getSqlState()).isEqualTo("42804");
          assertThat(e.getMessage()).startsWith("recursive query \"foo\" column 1 has type character varying(3) in non-recursive"
              + " term but type character varying overall");
        });
  }

  @Test
  void aModifierOnlyOnTheStepOrWithoutTheScaleIsAccepted() {
    // as PostgreSQL 18.7: numeric(3) is numeric(3,0), and a modifier on the step alone leaves the union without one, as the item has
    assertThat(rows("""
        WITH RECURSIVE foo(i) AS
           (SELECT i::numeric(3) FROM (VALUES(1),(2)) t(i)
           UNION ALL
           SELECT (i+1)::numeric(3,0) FROM foo WHERE i < 3)
        SELECT * FROM foo ORDER BY i""")).containsExactly("1", "2", "2", "3", "3");
    assertThat(rows("""
        WITH RECURSIVE foo(i) AS
           (SELECT i::numeric FROM (VALUES(1),(2)) t(i)
           UNION ALL
           SELECT (i+1)::numeric(10,0) FROM foo WHERE i < 3)
        SELECT * FROM foo ORDER BY i""")).containsExactly("1", "2", "2", "3", "3");
  }

  @Test
  void aDerivedTableInTheRecursiveTermReadsEachRound() {
    for (final String step : List.of("SELECT n+1 FROM (SELECT n FROM t) AS d WHERE n < 3", """
        WITH a AS (SELECT n + 1 AS n FROM (SELECT n FROM t) AS d WHERE n < 3)
        SELECT n FROM a""")) {
      for (final String union : List.of("UNION", "UNION ALL"))
        assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 " + union + " (" + step + ")) SELECT n FROM t ORDER BY n")).as(union + step)
            .containsExactly("1", "2", "3");
    }
  }

  @Test
  void aSubqueryInTheRecursiveTermReadsEachRound() {
    assertThat(rows("""
        WITH RECURSIVE t(n) AS (
          SELECT 1
          UNION ALL (
            WITH a AS (SELECT n FROM t)
            SELECT n+1 FROM a
            WHERE n<3
              AND EXISTS (SELECT 1 FROM a z WHERE z.n=a.n)))
        SELECT n FROM t ORDER BY n""")).containsExactly("1", "2", "3");
  }

  @Test
  void anInSubqueryOfANestedWithReadsEachRound() {
    assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT s.c FROM (WITH a AS (SELECT n FROM t) SELECT (SELECT max(a.n) + 1 FROM a) AS c FROM (VALUES (0)) k(x) WHERE k.x IN (SELECT a.n - a.n FROM a)) s WHERE s.c < 5) SELECT n FROM t ORDER BY n;")).containsExactly("1", "2", "3", "4");
  }

  @Test
  void anExistsWithAConstantOuterKeyReadsEachRound() {
    assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT a.n + 1 FROM (WITH a AS (SELECT n FROM t) SELECT a.n FROM a, (VALUES (0)) k(x) WHERE EXISTS (SELECT 1 FROM a z WHERE z.n >= k.x)) a WHERE a.n < 4) SELECT n FROM t ORDER BY n;")).containsExactly("1", "2", "3", "4");
  }

  @Test
  void aCorrelatedScalarSubqueryWithAConstantOuterKeyReadsEachRound() {
    assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL (WITH a AS (SELECT n FROM t) SELECT (SELECT max(z.n) + 1 FROM a z WHERE z.n >= k.x) FROM (VALUES (0)) k(x) WHERE (SELECT max(z.n) FROM a z WHERE z.n >= k.x) < 4)) SELECT n FROM t ORDER BY n;")).containsExactly("1", "2", "3", "4");
  }

  @Test
  void aMembershipTestOfASubqueryReadsEachRound() {
    // one outer value and a subquery over the rounds: a set kept from round 1 ({1}) would accept the value in every round
    assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT s.c FROM (WITH a AS (SELECT n FROM t) SELECT (SELECT max(a.n) + 1"
        + " FROM a) AS c FROM (VALUES (1)) k(x) WHERE k.x IN (SELECT a.n FROM a)) s WHERE s.c < 5) SELECT n FROM t ORDER BY n"))
        .containsExactly("1", "2");
  }

  private void prices() {
    database.command("postgresql", "CREATE TABLE prices (id int, price numeric, cost numeric(5,2), fee numeric(5,2), sizes int[])").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO prices VALUES (1, 1.5, 2.5, 3.5, '{1,2}')").close());
  }

  private long[] countWithStep(final String anchor, final String step) {
    try (final ResultSet rows = database.query("postgresql", "WITH RECURSIVE r(x, n) AS (SELECT " + anchor + " UNION ALL SELECT " + step
        + ", n + 1 FROM r WHERE n < 2) SELECT count(*) AS a, count(x) AS b FROM r")) {
      final Result row = rows.next();
      return new long[] { row.<Number>getProperty("a").longValue(), row.<Number>getProperty("b").longValue() };
    }
  }

  /** Fork issue #826: a column of a table, an array, and what passes them on have no modifier, so a NULL takes their type. */
  @Test
  void aNullTakesTheTypeOfAColumnWithoutAModifier() {
    prices();
    for (final String anchor : new String[] { "price, 1 FROM prices", "ARRAY[1], 1", "ARRAY['a'], 1", "sizes, 1 FROM prices",
        "(SELECT id FROM prices), 1", "cost + 1, 1 FROM prices", "cost::numeric, 1 FROM prices", "max(cost), 1 FROM prices", "COALESCE(cost, 1), 1 FROM prices",
        "CASE WHEN id = 1 THEN cost END, 1 FROM prices", "q.p, 1 FROM (SELECT price AS p FROM prices) q",
        "v, 1 FROM (VALUES (1.5), (2)) w(v) WHERE v = 2", "price, 1 FROM prices AS a JOIN prices AS b USING (price)" })
      assertThat(countWithStep(anchor, "NULL")).as(anchor).containsExactly(2, 1);
    assertThat(countWithStep("sizes, 1 FROM prices", "'{7,8}'")).containsExactly(2, 2);
  }

  /** The modifier is known through a subquery, an expression that gives an operand as it is, and an array; the answers are PostgreSQL's. */
  @Test
  void aColumnWithAModifierNeedsTheSameInBothTerms() {
    prices();
    for (final String anchor : new String[] { "cost, 1 FROM prices", "q.c, 1 FROM (SELECT cost AS c FROM prices) q",
        "COALESCE(cost, fee), 1 FROM prices", "CASE WHEN id = 1 THEN cost ELSE fee END, 1 FROM prices", "(ARRAY[cost])[1], 1 FROM prices",
        "NULLIF(cost, price), 1 FROM prices", "z, 1 FROM (SELECT cost AS z FROM prices UNION SELECT cost FROM prices) k",
        "cost, 1 FROM prices AS a JOIN prices AS b USING (cost)" }) {
      for (final String step : new String[] { "NULL", "x + 1", "x::numeric" })
        assertThatThrownBy(() -> countWithStep(anchor, step)).as(anchor + " / " + step)
            .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("42804"))
            .hasMessageContaining(
                "recursive query \"r\" column 1 has type numeric(5,2) in non-recursive term but type numeric overall");
      assertThat(countWithStep(anchor, "x")).as(anchor).containsExactly(2, 2);
      assertThat(countWithStep(anchor, "(x + 1)::numeric(5,2)")).as(anchor).containsExactly(2, 2);
    }
    assertThatThrownBy(() -> countWithStep("ARRAY[cost], 1 FROM prices", "NULL"))
        .hasMessageContaining("has type numeric(5,2)[] in non-recursive term but type numeric[] overall");
  }

  /** The merged column of {@code USING} has a modifier when both columns have the same one, by its name and in {@code *}. */
  @Test
  void aMergedColumnKeepsAModifierThatBothSidesHave() {
    prices();
    database.command("postgresql", "CREATE TABLE plain (cost numeric)").close();
    database.command("postgresql", "CREATE TABLE same (cost numeric(5,2))").close();
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO plain VALUES (2.5)").close();
      database.command("postgresql", "INSERT INTO same VALUES (2.5)").close();
    });
    for (final String join : new String[] { "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN" })
      for (final String column : new String[] { "cost", "*" }) {
        final String from = ", 1 FROM (SELECT cost FROM prices) a " + join;
        assertThat(countWithStep(column + from + " plain USING (cost)", "x + 1")).as(join + column).containsExactly(2, 2);
        assertThat(countWithStep(column + from + " plain USING (cost)", "NULL")).as(join + column).containsExactly(2, 1);
        assertThatThrownBy(() -> countWithStep(column + from + " same USING (cost)", "x + 1")).as(join + column)
            .hasMessageContaining("has type numeric(5,2) in non-recursive term but type numeric overall");
      }
    assertThatThrownBy(() -> countWithStep("a.cost, 1 FROM prices AS a JOIN plain USING (cost)", "x + 1"))
        .hasMessageContaining("has type numeric(5,2) in non-recursive term but type numeric overall");
  }

  @Test
  void theTimeOfTheStatementHasThePrecisionItIsWrittenWith() {
    for (final String[] c : new String[][] { { "current_timestamp(0)", "timestamp(0) with time zone" },
        { "localtimestamp(9)", "timestamp(6) without time zone" }, { "localtime(2)", "time(2) without time zone" } }) {
      assertThatThrownBy(() -> countWithStep(c[0] + ", 1", "NULL")).as(c[0]).hasMessageContaining("has type " + c[1] + " in");
      assertThat(countWithStep(c[0] + ", 1", c[0])).as(c[0]).containsExactly(2, 2);
    }
    assertThat(countWithStep("current_timestamp, 1", "NULL")).containsExactly(2, 1);
  }

  /** The operands of each level are looked at once: 60 levels would take 2 to the power of 60 steps if the first were read twice. */
  @Test
  void nestedCoalesceIsPlannedInOnePass() {
    prices();
    assertThat(assertTimeoutPreemptively(Duration.ofSeconds(60),
        () -> rows("SELECT " + "COALESCE(".repeat(60) + "cost" + ", 0)".repeat(60) + " FROM prices"))).containsExactly("2.50");
  }

  /** Fork issue #861: {@code price} is its own column beside {@code "Price"}, with its own modifier. */
  @Test
  void aColumnBesideOneOfAnotherCaseKeepsItsModifier() {
    database.command("postgresql", "CREATE TABLE prices (price numeric(5,2), \"Price\" numeric(7,3))").close();
    database.command("postgresql", "INSERT INTO prices VALUES (1, 1)").close();
    for (final String[] column : new String[][] { { "price", "numeric(5,2)" }, { "PRICE", "numeric(5,2)" },
        { "\"Price\"", "numeric(7,3)" } })
      assertThatThrownBy(() -> rows("WITH RECURSIVE r(x, n) AS (SELECT " + column[0]
          + ", 1 FROM prices UNION ALL SELECT x * 2, n + 1 FROM r WHERE n < 2) SELECT x FROM r")).as(column[0])
          .hasMessageStartingWith("recursive query \"r\" column 1 has type " + column[1]
              + " in non-recursive term but type numeric overall");
    assertThat(rows("WITH RECURSIVE r(x, n) AS (SELECT price, 1 FROM prices UNION ALL SELECT x, n + 1 FROM r WHERE n < 2)"
        + " SELECT n FROM r ORDER BY n")).containsExactly("1", "2");
  }

  /** The message names the type as {@code format_type} writes it, of an array and of a type with words behind the modifier. */
  @Test
  void theModifierIsWrittenAsPostgreSQLWritesIt() {
    database.command("postgresql", "CREATE TABLE costs (cost numeric(5,2))").close();
    for (final String[] type : new String[][] { { "NULL::timestamp(0)", "NULL::timestamp",
        "timestamp(0) without time zone", "timestamp without time zone" },
        { "ARRAY[cost]", "ARRAY[cost * 2]", "numeric(5,2)[]", "numeric[]" } })
      assertThatThrownBy(() -> rows("WITH RECURSIVE r(x, n) AS (SELECT " + type[0] + ", 1 FROM costs UNION ALL SELECT " + type[1]
          + ", n + 1 FROM r, costs WHERE n < 2) SELECT x FROM r")).as(type[0])
          .hasMessageStartingWith("recursive query \"r\" column 1 has type " + type[2] + " in non-recursive term but type "
              + type[3] + " overall");
  }
}
