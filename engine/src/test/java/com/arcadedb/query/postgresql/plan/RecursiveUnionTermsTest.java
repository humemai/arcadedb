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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
}
