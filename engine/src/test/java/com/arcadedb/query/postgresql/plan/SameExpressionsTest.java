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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Expressions are compared by the columns they resolve to, not as they are written (fork issue #901). The rows and the SQLSTATEs
 * are those of PostgreSQL 18.
 */
class SameExpressionsTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String sql : new String[] { "CREATE TABLE t (id int, a int)", "INSERT INTO t VALUES (1, 1), (2, 1), (3, 2)",
        "CREATE TABLE s (id int, a int)", "INSERT INTO s VALUES (1, 5), (2, 6), (3, 6)",
        "CREATE TABLE m (a int, b int, c char(8), d char)",
        "INSERT INTO m VALUES (0, 1, 'A', 'x'), (1, 2, 'ABAB', 'y'), (1, 3, 'abab', 'z')",
        "CREATE TABLE h (a int)", "INSERT INTO h VALUES (0)" })
      database.command("postgresql", sql).close();
  }

  @Test
  void aKeyOfGroupByWrittenAnotherWay() {
    assertRows("SELECT a % 2, count(b) FROM m GROUP BY m.a % 2 ORDER BY m.a % 2", "0,1", "1,2");
    assertRows("SELECT lower(m.c), count(c) FROM m GROUP BY lower(c) ORDER BY lower(c)", "a,1", "abab,2");
    assertRows("SELECT CASE WHEN t.a > 1 THEN t.a::text ELSE 'x' END, count(*) FROM t"
        + " GROUP BY CASE WHEN a > 1 THEN a::text ELSE 'x' END ORDER BY 1", "2,1", "x,2");
    assertRows("SELECT coalesce(t.a, 0), t.a IS NULL, t.a IN (1, 2), t.a BETWEEN 1 AND 2, -t.a FROM t"
        + " GROUP BY coalesce(a, 0), a IS NULL, a IN (1, 2), a BETWEEN 1 AND 2, -a ORDER BY 1",
        "1,false,true,true,-1", "2,false,true,true,-2");
    assertRows("SELECT count(*) FROM t GROUP BY a + 1 HAVING t.a + 1 > 2", "1");
    assertRows("SELECT t.a IN (SELECT 1) FROM t GROUP BY a IN (SELECT 1) ORDER BY 1", "false", "true");
    assertRows("SELECT public.t.a + 1 FROM t GROUP BY a + 1 ORDER BY sum(t.id), a + 1", "2", "3");
    // another value is another key
    assertRefused("SELECT a + 1.0, count(*) FROM t GROUP BY a + 1", "42803");
    assertRefused("SELECT t.a + 1, count(*) FROM t, s GROUP BY s.a + 1", "42803");
    assertRefused("SELECT (SELECT s.a + 1 FROM s GROUP BY t.a + 1) FROM t", "42803");
    assertRows("SELECT id, (SELECT s.a + 1 FROM s GROUP BY a + 1 ORDER BY a + 1 LIMIT 1) FROM t ORDER BY 1", "1,6", "2,6", "3,6");
  }

  @Test
  void grouping() {
    assertRows("SELECT a, grouping(t.a) FROM t GROUP BY ROLLUP (a)", "1,0", "2,0", "null,1");
    assertRows("SELECT t.a, grouping(a) FROM t GROUP BY ROLLUP (t.a)", "1,0", "2,0", "null,1");
    assertRows("SELECT grouping(t.a + 1), a + 1 FROM t GROUP BY ROLLUP (a + 1) ORDER BY 2", "0,2", "0,3", "1,null");
    // one column written twice is one key: it is null only where neither is in the set
    assertRows("SELECT a, t.a FROM t GROUP BY ROLLUP (a), t.a ORDER BY 1", "1,1", "1,1", "2,2", "2,2");
    assertRows("SELECT a, t.a, grouping(a, t.a) FROM t GROUP BY ROLLUP (a, t.a) ORDER BY 1, 2, 3",
        "1,1,0", "1,1,0", "2,2,0", "2,2,0", "null,null,3");
    assertRows("SELECT a AS x, t.a AS y FROM t GROUP BY GROUPING SETS ((x), (y)) ORDER BY 1, 2",
        "1,null", "2,null", "null,1", "null,2");
  }

  @Test
  void outputColumnsOfOneName() {
    assertRows("SELECT a, a FROM m ORDER BY a");
    assertRows("SELECT a + 1 AS x, t.a + 1 AS x FROM t ORDER BY x");
    assertRows("SELECT t.a AS x, a AS x, count(*) FROM t GROUP BY x ORDER BY x", "1,1,2", "2,2,1");
    assertRows("SELECT *, a FROM t ORDER BY a, id");
    assertRefused("SELECT a AS x, id AS x FROM t ORDER BY x", "42702");
    assertRefused("SELECT t.a, s.a FROM t, s ORDER BY a", "42702");
    assertRefused("SELECT x.id, y.id FROM t x JOIN s y USING (id) ORDER BY id", "42702");
  }

  @Test
  void orderByAndDistinct() {
    assertRows("SELECT DISTINCT a + 1 FROM t ORDER BY t.a + 1", "2", "3");
    assertRows("SELECT DISTINCT ON (t.a + 1) a + 1, id FROM t ORDER BY a + 1, id", "2,1", "3,3");
    assertRows("SELECT DISTINCT ON (a + 1) a + 1, id FROM t ORDER BY t.a + 1, id", "2,1", "3,3");
    assertRows("SELECT DISTINCT sum(a) FROM t ORDER BY sum(t.a)", "4");
    // the OVER of a window call is compared as it is written
    assertRefused("SELECT DISTINCT count(*) OVER (PARTITION BY a) FROM t ORDER BY count(*) OVER (PARTITION BY t.a)", "42P10");
  }

  @Test
  void columnsOfAJoin() {
    assertRows("SELECT x.id, count(*) FROM t x JOIN s y USING (id) GROUP BY id ORDER BY 1", "1,1", "2,1", "3,1");
    assertRefused("SELECT y.id, count(*) FROM t x JOIN s y USING (id) GROUP BY id", "42803");
    assertRefused("SELECT x.id, count(*) FROM t x FULL JOIN s y USING (id) GROUP BY id", "42803");
    assertRefused("SELECT a, count(*) FROM t x JOIN s y USING (id) GROUP BY y.a", "42702");
  }

  /** A merged column of USING of two types is read in the common type, and is still one column. */
  @Test
  void aMergedColumnOfTwoTypes() {
    for (final String sql : new String[] { "CREATE TABLE i4 (id int)", "CREATE TABLE i8 (id bigint)", "INSERT INTO i4 VALUES (1)",
        "INSERT INTO i8 VALUES (1)" })
      database.command("postgresql", sql).close();
    assertRows("SELECT *, id FROM i4 JOIN i8 USING (id) ORDER BY id", "1,1");
    assertRows("SELECT id, count(*) FROM i4 JOIN i8 USING (id) GROUP BY \"id\"", "1,1");
    // read as bigint, it is not the int column of the left side (fork issue #905)
    assertRefused("SELECT i4.id FROM i4 JOIN i8 USING (id) GROUP BY id", "42803");
    assertRefused("SELECT id FROM i4 JOIN i8 USING (id) GROUP BY i4.id", "42803");
  }

  /** The plan that only tries whether a name is one of the subquery's own tables leaves no error behind. */
  @Test
  void anArgumentOfAnAggregateOfASubqueryIsNoColumnOfTheQueryAround() {
    assertRows("SELECT a, (SELECT sum(id + (SELECT 0)) FROM s WHERE s.a = t.a + 4) FROM t WHERE id = 1 GROUP BY a", "1,1");
  }

  @Test
  void anUnknownNameComesBeforeAColumnThatIsNotGrouped() {
    assertRefused("SELECT id, nope, count(*) FROM t GROUP BY a", "42703");
    assertRefused("SELECT id, count(*) FROM t GROUP BY a ORDER BY nope", "42703");
    assertRefused("SELECT id, count(*) FROM t GROUP BY a", "42803");
    assertRefused("SELECT id + 1 FROM t GROUP BY a HAVING a > 0", "42803");
    assertRefused("UPDATE t SET a = 2 FROM (SELECT 1 AS k) q WHERE q.k = t.id RETURNING nope", "42703");
    assertRefused("DELETE FROM t USING (SELECT 1 AS k) q WHERE q.k = t.id RETURNING nope", "42703");
    assertRefused("UPDATE t SET a = 2 FROM (SELECT 1 AS k) q WHERE q.k = t.id RETURNING k", "0A000");
  }

  @Test
  void havingWithoutKeysAndAggregatesReadsNoRow() {
    assertRows("SELECT 1 AS one FROM h WHERE 1 / a = 1 HAVING 1 < 2", "1");
    assertRows("SELECT 1 AS one FROM h WHERE 1 / a = 1 HAVING true", "1");
    assertRows("SELECT 1 AS one FROM h WHERE 1 / a = 1 HAVING 1 > 2");
    assertRows("SELECT 1 AS one FROM h WHERE 1 / a = 1 GROUP BY ()", "1");
    assertRows("SELECT 1 AS one FROM h WHERE false HAVING true", "1");
    assertRefused("SELECT count(*) FROM h WHERE 1 / a = 1 HAVING 1 < 2", "22012");
    assertRefused("SELECT 1 FROM h WHERE 1 / 0 = 1 HAVING true", "22012");
    assertRefused("SELECT a FROM h WHERE 1 / 0 = 1 HAVING true", "42803");
    assertRefused("SELECT 1 FROM h WHERE 1 / a = 1 HAVING true WINDOW w AS (ORDER BY count(*))", "22012");
    assertRefused("SELECT 1 FROM h WHERE 1 / a = 1 HAVING true ORDER BY count(*)", "22012");
  }

  /** Fork issue #905: one column of a query around is one, however it is written. */
  @Test
  void aColumnOfTheQueryAroundWrittenAnotherWay() {
    final String around = " FROM (SELECT id AS k FROM t) q ORDER BY q.k";
    assertRows("SELECT (SELECT s.a + k FROM s GROUP BY s.a + q.k ORDER BY 1 LIMIT 1)" + around, "6", "7", "8");
    assertRows("SELECT (SELECT s.a + q.k FROM s GROUP BY s.a + k ORDER BY 1 LIMIT 1)" + around, "6", "7", "8");
    assertRows("SELECT (SELECT h.a + id FROM h GROUP BY h.a + public.t.id) FROM t ORDER BY t.id", "1", "2", "3");
    // id is the one of s, so it is not the one of the query around
    assertRefused("SELECT (SELECT s.a + id FROM s GROUP BY s.a + t.id) FROM t", "42803");
    assertRefused("SELECT (SELECT s.id + q.k FROM s GROUP BY s.id + r.k) FROM (SELECT 1 AS k) q, (SELECT 1 AS k) r", "42803");
  }

  @Test
  void anUnknownNameComesBeforeAnArgumentOfGrouping() {
    assertRefused("SELECT grouping(id), nope FROM t GROUP BY a", "42703");
    assertRefused("SELECT grouping(id, nope) FROM t GROUP BY a", "42703");
    assertRefused("SELECT grouping(id) FROM t GROUP BY a", "42803");
    assertRefused("SELECT id, grouping(id) FROM t GROUP BY a", "42803");
  }

  @Test
  void havingWithoutKeysAndAggregatesReadsNoRowOfAJoin() {
    database.command("postgresql", "INSERT INTO s VALUES (0, 0)").close();
    database.command("postgresql", "INSERT INTO h VALUES (1)").close();
    assertRows("SELECT 1 AS one FROM h JOIN t ON h.a = t.id WHERE 1 / h.a = 1 HAVING 1 < 2", "1");
    assertRows("SELECT 1 AS one FROM h, t WHERE 1 / h.a = 1 HAVING true", "1");
    assertRows("SELECT 1 AS one FROM h JOIN s ON 1 / h.a = 1 HAVING true", "1");
    assertRows("SELECT 1 AS one FROM h LEFT JOIN s ON h.a = s.id WHERE 1 / h.a = 1 HAVING 1 > 2");
    assertRefused("SELECT count(*) FROM h JOIN s ON h.a = s.id WHERE 1 / h.a = 1 HAVING true", "22012");
    assertRefused("SELECT 1 FROM h JOIN s ON h.a = s.id WHERE 1 / 0 = 1 HAVING true", "22012");
    database.command("postgresql", "INSERT INTO h VALUES (0)").close();
    assertRows("SELECT 1 AS one FROM (SELECT a FROM h WHERE 1 / a = 1) q HAVING true", "1");
  }

  /** The rows in their order; without expected rows only that the statement runs, or for one with HAVING that it has none. */
  private void assertRows(final String sql, final String... expected) {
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
    if (expected.length > 0 || sql.contains("HAVING"))
      assertThat(rows).as(sql).containsExactly(expected);
  }

  private void assertRefused(final String sql, final String sqlState) {
    final Throwable error = catchThrowable(() -> database.command("postgresql", sql).stream().count());
    assertThat(error).as(sql).isNotNull();
    assertThat(error).as(sql).hasFieldOrPropertyWithValue("sqlState", sqlState);
  }
}
