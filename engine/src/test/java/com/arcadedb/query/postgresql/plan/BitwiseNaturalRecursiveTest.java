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
 * The bit operators {@code & | # ~ << >>}, {@code U&'...'} strings, {@code NATURAL JOIN}, and {@code WITH RECURSIVE} (fork issue
 * #498). The expected rows are the ones PostgreSQL 18.7 gave for the same statements; the wire-level comparison is
 * {@code PostgreSQLBitNaturalRecursiveTest} in the {@code postgresw} module.
 */
class BitwiseNaturalRecursiveTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String sql : List.of("CREATE TABLE a (id int, x text)", "CREATE TABLE b (id int, y text)", "CREATE TABLE c (z int)",
        "INSERT INTO a VALUES (1, 'a1'), (2, 'a2'), (3, 'a3')", "INSERT INTO b VALUES (1, 'b1'), (3, 'b3'), (4, 'b4')",
        "INSERT INTO c VALUES (10), (20)", "CREATE TABLE emp (id int, boss int, name text)",
        "INSERT INTO emp VALUES (1, NULL, 'ceo'), (2, 1, 'vp1'), (3, 1, 'vp2'), (4, 2, 'dev1'), (5, 4, 'intern')"))
      rows(sql);
  }

  private List<List<String>> rows(final String sql) {
    final List<List<String>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(cells);
      }
    }
    return rows;
  }

  private static List<String> row(final String... cells) {
    return List.of(cells);
  }

  private void fails(final String sql, final String sqlState) {
    assertThatThrownBy(() -> rows(sql)).as(sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).as(sql + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  @Test
  void theBitOperatorsAnswerAsPostgreSQLDoes() {
    assertThat(rows("SELECT 5 & 3, 5 | 3, 5 # 3, ~5, 1 << 4, 256 >> 2")).containsExactly(row("1", "7", "6", "-6", "16", "64"));
    assertThat(rows("SELECT ~(5::smallint), ~(5::bigint), (5::smallint) & 3, (12::bigint) | 3::int, 1::bigint << 40, (-16) >> 2,"
        + " 1 << 33, (1::smallint) << 15, (1::smallint) << 16, 7::bigint # 2::smallint"))
        .containsExactly(row("-6", "-6", "1", "15", "1099511627776", "-4", "2", "-32768", "0", "5"));
    assertThat(rows("SELECT NULL::int & 3, ~NULL::int, 5 & NULL")).containsExactly(row("null", "null", "null"));
    assertThat(rows("SELECT pg_typeof(5::smallint & 3::smallint), pg_typeof(5 & 3), pg_typeof(5::smallint & 3), pg_typeof(5 & 3::bigint),"
        + " pg_typeof(1::bigint << 2), pg_typeof(1::smallint << 2), pg_typeof(~1::smallint)"))
        .containsExactly(row("smallint", "integer", "integer", "bigint", "bigint", "smallint", "smallint"));
    // the regular expression operator keeps its meaning beside the new prefix operator
    assertThat(rows("SELECT 'abc' ~ 'b', 'abc' ~ '^b', ~ 1")).containsExactly(row("true", "false", "-2"));
    fails("SELECT 1.5 & 1", "42883");
    fails("SELECT 1 << 1::bigint", "42883");
  }

  @Test
  void aUnicodeEscapeStringIsItsText() {
    assertThat(rows("SELECT U&'d\\0061t\\+000061' AS a, U&'a\\\\b' AS b, U&'!0041!!' UESCAPE '!' AS c, 'x' || U&'\\00e9' AS d,"
        + " length(U&'\\+01F600') AS e")).containsExactly(row("data", "a\\b", "A!", "xé", "1"));
  }

  @Test
  void aNaturalJoinIsAJoinOverTheColumnsBothSidesHave() {
    assertThat(rows("SELECT * FROM a NATURAL JOIN b ORDER BY id")).containsExactly(row("1", "a1", "b1"), row("3", "a3", "b3"));
    assertThat(rows("SELECT * FROM a NATURAL LEFT JOIN b ORDER BY id"))
        .containsExactly(row("1", "a1", "b1"), row("2", "a2", "null"), row("3", "a3", "b3"));
    assertThat(rows("SELECT * FROM a NATURAL RIGHT JOIN b ORDER BY id"))
        .containsExactly(row("1", "a1", "b1"), row("3", "a3", "b3"), row("4", "null", "b4"));
    assertThat(rows("SELECT * FROM a NATURAL FULL JOIN b ORDER BY id"))
        .containsExactly(row("1", "a1", "b1"), row("2", "a2", "null"), row("3", "a3", "b3"), row("4", "null", "b4"));
    assertThat(rows("SELECT id, x, y FROM a NATURAL INNER JOIN b ORDER BY id")).containsExactly(row("1", "a1", "b1"), row("3", "a3", "b3"));
    // no column in common: every pair of rows
    assertThat(rows("SELECT * FROM a NATURAL JOIN c ORDER BY id, z")).hasSize(6).first().isEqualTo(row("1", "a1", "10"));
    assertThat(rows("SELECT a.id, count(*) FROM a NATURAL JOIN b GROUP BY a.id ORDER BY 1")).containsExactly(row("1", "1"), row("3", "1"));
    assertThat(rows("SELECT * FROM a NATURAL JOIN b NATURAL JOIN a AS a2 ORDER BY id"))
        .containsExactly(row("1", "a1", "b1"), row("3", "a3", "b3"));
  }

  @Test
  void aRecursiveQueryRunsRoundByRound() {
    assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 5) SELECT n FROM t ORDER BY n"))
        .containsExactly(row("1"), row("2"), row("3"), row("4"), row("5"));
    // UNION drops a row that an earlier round gave, so a cycle ends
    assertThat(rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION SELECT (n % 3) + 1 FROM t) SELECT n FROM t ORDER BY n"))
        .containsExactly(row("1"), row("2"), row("3"));
    assertThat(rows("WITH RECURSIVE t(n, path) AS (SELECT 1, 'a' UNION ALL SELECT n + 1, path || '>' || n FROM t WHERE n < 3)"
        + " SELECT * FROM t ORDER BY n")).containsExactly(row("1", "a"), row("2", "a>1"), row("3", "a>1>2"));
    assertThat(rows("WITH RECURSIVE chain AS (SELECT id, boss, name, 0 AS depth FROM emp WHERE boss IS NULL UNION ALL SELECT e.id,"
        + " e.boss, e.name, c.depth + 1 FROM emp e JOIN chain c ON e.boss = c.id) SELECT name, depth FROM chain ORDER BY depth, name"))
        .containsExactly(row("ceo", "0"), row("vp1", "1"), row("vp2", "1"), row("dev1", "2"), row("intern", "3"));
    assertThat(rows("WITH RECURSIVE up AS (SELECT id, boss FROM emp WHERE id = 5 UNION ALL SELECT e.id, e.boss FROM emp e JOIN up ON"
        + " e.id = up.boss) SELECT id FROM up ORDER BY id")).containsExactly(row("1"), row("2"), row("4"), row("5"));
    assertThat(rows("WITH RECURSIVE t AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM t WHERE n < 3), u AS (SELECT sum(n) AS s FROM t)"
        + " SELECT * FROM u")).containsExactly(row("6"));
    assertThat(rows("WITH RECURSIVE t(n) AS (VALUES (1) UNION ALL SELECT n * 2 FROM t WHERE n < 100) SELECT max(n), count(*) FROM t"))
        .containsExactly(row("128", "8"));
    // RECURSIVE on a query that does not read itself is an ordinary one
    assertThat(rows("WITH RECURSIVE x AS (SELECT 1 AS a) SELECT * FROM x")).containsExactly(row("1"));
    fails("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 0.5 FROM t WHERE n < 2) SELECT n FROM t", "42804");
  }

  @Test
  void aRecursionThatNeverEndsStopsAtTheMemoryCap() {
    assertThatThrownBy(() -> rows("WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t) SELECT count(*) FROM t"))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }
}
