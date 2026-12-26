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
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A condition on a derived table, a view, or a {@code WITH} query reaches the table inside where PostgreSQL moves it (fork issue #990), which
 * the number of records that a statement reads tells. {@code PostgreSQLInnerConditionsAgainstPostgresTest} compares the answers.
 */
class InnerConditionsTest extends TestHelper {
  private static final int ROWS = 2_000;
  /** The rows of one value of g. */
  private static final int GROUP = 20;

  @Override
  public void beginTest() {
    run("CREATE TABLE k (id integer PRIMARY KEY, g integer, x integer, s text)");
    run("INSERT INTO k SELECT i, i % 100, i, CASE WHEN i = 5 THEN 'no' ELSE i::text END FROM generate_series(0, " + (ROWS - 1) + ") i");
    run("CREATE INDEX ON k (g, id)");
    run("CREATE TABLE o (id integer PRIMARY KEY, g integer, x integer, s text)");
    run("INSERT INTO o SELECT i, i % 10, i, 'o' FROM generate_series(0, 99) i");
    run("CREATE VIEW v AS SELECT * FROM k");
    run("CREATE VIEW vv AS SELECT x AS y, id AS i FROM v WHERE x >= 0");
    run("CREATE VIEW totals AS SELECT g, count(*) AS n FROM k GROUP BY g");
  }

  /** The records read, the rows of the answer, and the statement. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "1|1|SELECT x FROM (SELECT * FROM k) q WHERE id = 5",
      "1|1|SELECT q.y FROM (SELECT id AS i, x AS y FROM k) q WHERE 5 = q.i",
      "1|1|SELECT b FROM (SELECT id, x FROM k) q (a, b) WHERE a = 5",
      "1|1|SELECT x FROM (SELECT * FROM (SELECT * FROM k WHERE x >= 0) p WHERE g >= 0) q WHERE id = 5",
      "1|0|SELECT x FROM (SELECT * FROM k WHERE x > 5) q WHERE id = 5",
      "2|2|SELECT x FROM (SELECT * FROM k) q WHERE id IN (5, 7) AND x > 0",
      "1|1|SELECT x FROM (SELECT * FROM k) q WHERE id = 5 AND random() >= 0",
      "2|1|SELECT x FROM (SELECT k.id, o.x FROM k JOIN o ON o.id = k.id) q WHERE id = 5",
      "1|1|SELECT x FROM v WHERE id = 5",
      "1|1|SELECT y FROM vv WHERE i = 5",
      "1|1|WITH w AS (SELECT * FROM k) SELECT x FROM w WHERE id = 5",
      "1|1|WITH w (a, b) AS (SELECT id, x FROM k) SELECT b FROM w AS r WHERE r.a = 5",
      "1|1|WITH a AS (SELECT * FROM k), b AS (SELECT * FROM a WHERE x >= 0), c AS (SELECT * FROM b) SELECT x FROM c WHERE id = 5",
      "2|1|WITH w AS NOT MATERIALIZED (SELECT * FROM k) SELECT a.x FROM w a, w b WHERE a.id = 5 AND b.id = 6",
      "2|2|SELECT x FROM (SELECT * FROM k UNION ALL SELECT * FROM o) q WHERE id = 5",
      "100|100|SELECT x FROM (SELECT 'k' AS part, x FROM k UNION ALL SELECT 'o', x FROM o) q WHERE part = 'o'",
      "2|2|SELECT x FROM (SELECT * FROM k UNION SELECT * FROM o) q WHERE id = 5",
      "2|0|SELECT x FROM (SELECT * FROM k INTERSECT SELECT * FROM o) q WHERE id = 5",
      GROUP + "|1|SELECT n FROM (SELECT g, count(*) AS n FROM k GROUP BY g) q WHERE g = 5",
      GROUP + "|1|SELECT n FROM totals WHERE g = 5 AND n > 1",
      GROUP + "|1|SELECT * FROM (SELECT g AS a, x % 2 AS b, count(*) FROM k GROUP BY 1, 2) q WHERE a = 5 AND b = 1",
      GROUP + "|20|SELECT * FROM (SELECT DISTINCT g, x FROM k) q WHERE g = 5",
      GROUP + "|1|SELECT x FROM (SELECT DISTINCT ON (k.g) g, x FROM k ORDER BY g, x) q WHERE g = 5",
      GROUP + "|1|SELECT x FROM (SELECT DISTINCT ON (a) g AS a, x FROM k ORDER BY a, x) q WHERE a = 5",
      GROUP + "|1|SELECT x FROM (SELECT g, x, row_number() OVER (PARTITION BY k.g ORDER BY x) AS r FROM k) q WHERE g = 5 AND r = 1",
      "101|1|SELECT q.x FROM (SELECT * FROM k) q LEFT JOIN o ON o.id = q.id WHERE q.id = 5",
      "101|100|SELECT q.x FROM o LEFT JOIN (SELECT * FROM k) q ON q.id = o.id AND q.id = 5",
      "101|1|SELECT q.x FROM o JOIN v q ON q.id = o.id WHERE q.id = 5",
      "2|1|SELECT q.x FROM o JOIN v q ON q.id = o.id WHERE o.id = 5",
      "2|1|SELECT q.b FROM o LEFT JOIN (SELECT x + 1 AS b, id AS a FROM (SELECT * FROM k WHERE x >= 0) p) q ON q.a = o.id WHERE o.id = 5",
      "2|0|SELECT q.x FROM o JOIN (SELECT * FROM k WHERE x > 5) q ON q.id = o.id WHERE o.id = 5",
      "2|1|WITH w AS (SELECT id, x FROM k) SELECT w.x FROM o JOIN w ON w.id = o.id WHERE o.id = 5",
      "3|1|WITH w AS NOT MATERIALIZED (SELECT id, x FROM k) SELECT w.x FROM o JOIN w ON w.id = o.id JOIN w u ON u.id = o.id WHERE o.id = 5",
      GROUP + 1 + "|20|SELECT q.x FROM o JOIN v q ON q.g = o.id WHERE o.id = 5",
      "3|3|SELECT x FROM v WHERE g = 5 ORDER BY id LIMIT 3",
      "5|3|SELECT x FROM (SELECT * FROM v) q WHERE g = 5 ORDER BY id DESC OFFSET 2 LIMIT 3",
      "3|3|SELECT x AS a, i AS b FROM (SELECT g, id AS i, x FROM k) q WHERE g = 5 ORDER BY 2 LIMIT 3",
      "101|1|SELECT x FROM v WHERE id = (SELECT min(x) + 5 FROM o)",
      "103|3|SELECT x FROM (SELECT * FROM k) q WHERE id IN (SELECT x FROM o WHERE x < 3)" })
  void theConditionReachesTheTable(final int records, final int rows, final String sql) {
    reads(records, rows, sql);
  }

  /** PostgreSQL leaves these outside too. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "1|SELECT x FROM (SELECT * FROM k ORDER BY id LIMIT 10) q WHERE id = 5",
      "1|SELECT x FROM (SELECT * FROM k ORDER BY id OFFSET 3) q WHERE id = 5",
      "0|SELECT x FROM (SELECT * FROM k ORDER BY id LIMIT 3) q WHERE id = 5",
      "1|SELECT x FROM (SELECT id + floor(random())::int AS i, x FROM k) q WHERE i = 5",
      "1|SELECT x FROM (SELECT * FROM k) q WHERE id = 5 + floor(random())::int",
      "0|SELECT g FROM (SELECT g, count(*) AS n FROM k GROUP BY g) q WHERE n = 5",
      "1|SELECT n FROM (SELECT sum(x) AS n, 5 AS five FROM k) q WHERE five = 5",
      "0|SELECT x FROM (SELECT DISTINCT ON (g) g, id, x FROM k ORDER BY g, x DESC) q WHERE id = 5",
      "1|SELECT r FROM (SELECT id, row_number() OVER (PARTITION BY g ORDER BY x) AS r FROM k) q WHERE id = 5",
      "1|SELECT r FROM (SELECT id, g, row_number() OVER (PARTITION BY g ORDER BY x) AS r, max(x) OVER () AS m FROM k) q WHERE g = 5 AND r = 1",
      "1|WITH w AS MATERIALIZED (SELECT * FROM k) SELECT x FROM w WHERE id = 5",
      "1|WITH w AS (SELECT * FROM k) SELECT a.x FROM w a, w b WHERE a.id = 5 AND b.id = 6" })
  void theConditionStaysOutside(final int rows, final String sql) {
    reads(ROWS, rows, sql);
  }

  @Test
  void theOtherSideOfAnOuterJoinAndAnExceptKeepTheirRows() {
    // every row of o has its partner, which the condition must not take away before the join
    reads(200, 0, "SELECT o.x FROM o LEFT JOIN (SELECT * FROM k) q ON q.id = o.id WHERE q.id IS NULL");
    reads(ROWS + 100, 1, "SELECT o.x FROM (SELECT * FROM k EXCEPT SELECT * FROM o) o WHERE id = 5");
  }

  /** A condition that can raise an error stays outside, where it does not see the rows that the query takes away, whatever they cost. */
  @Test
  void aConditionThatCanFailStaysOutside() {
    reads(ROWS + 100, 2, "SELECT x FROM (SELECT * FROM k UNION ALL SELECT id + 0, g, x, s FROM o) q WHERE id = 5");
    reads(ROWS, 1, "SELECT x FROM (SELECT * FROM k WHERE length(s || s) > 0 AND s ~ '^[0-9]+$') q WHERE s::int = 6");
    reads(1, 1, "SELECT x FROM (SELECT * FROM k) q WHERE s::int = 6 AND id = 6");
    reads(1, 1, "SELECT x FROM (SELECT * FROM k) q WHERE s LIKE '6%' AND id = 6");
    assertThat(rows("SELECT x FROM (SELECT x, s, CASE WHEN x = 5 THEN '\\' ELSE s END AS p FROM k WHERE length(s || s) > 0 AND x <> 5) q WHERE s LIKE p")).hasSize(ROWS - 1);
    assertThat(rows("SELECT q.x FROM (SELECT k.* FROM k JOIN o ON o.id = k.id WHERE o.x <> 5) q WHERE s::int = 6")).hasSize(1);
    assertThat(rows("SELECT x FROM (SELECT x, s::int AS n FROM k WHERE length(s || s) > 0 AND s ~ '^[0-9]+$') q WHERE n = 6")).hasSize(1);
    reads(ROWS, 1, "SELECT x FROM (SELECT * FROM k WHERE id <> 5) q WHERE s::int = 6");
    reads(ROWS, 1, "SELECT x FROM (SELECT x, s::int AS n FROM k WHERE x <> 5) q WHERE n = 6");
    reads(ROWS, ROWS / 2, "SELECT x FROM (SELECT * FROM k WHERE x <> 0) q WHERE 1000 / x < 1 OR x = 1000");
  }

  /** The first rows of an order are not asked of a query that has another condition outside, or whose rows are not those of the table. */
  @Test
  void theFirstRowsAreThoseOfTheAnswer() {
    reads(GROUP, 3, "SELECT x FROM v WHERE g = 5 AND random() >= 0 ORDER BY id LIMIT 3");
    reads(GROUP, 1, "SELECT n FROM (SELECT g, count(*) AS n FROM k GROUP BY g) q WHERE g = 5 ORDER BY g LIMIT 3");
    reads(GROUP, 3, "SELECT DISTINCT g, x FROM v WHERE g = 5 ORDER BY x LIMIT 3");
    reads(GROUP, 3, "SELECT x FROM v WHERE g = 5 ORDER BY id LIMIT 3 + floor(random())::int");
    reads(GROUP, GROUP - 1, "SELECT x FROM v WHERE g = 5 ORDER BY id LIMIT 9223372036854775807 OFFSET 1");
    reads(GROUP, 1, "SELECT count(*) FROM v WHERE g = 5 ORDER BY 1 LIMIT 3");
    assertThat(rows("SELECT x FROM v WHERE g = 5 ORDER BY id DESC LIMIT 2 OFFSET 1").toString()).contains("1805", "1705").doesNotContain("1905", "1605");
  }

  /** A subquery of the inner query still gives the keys of a lookup, and runs once. */
  @Test
  void aSubqueryOfTheQueryRunsOnce() {
    reads(103, 3, "SELECT x FROM (SELECT * FROM k WHERE id IN (SELECT x FROM o WHERE x < 3)) q");
    reads(103, 3, "SELECT x FROM (SELECT * FROM (SELECT * FROM k WHERE id IN (SELECT x FROM o WHERE x < 3)) p WHERE g >= 0) q WHERE x >= 0");
    reads(103 + 100, 3, "SELECT q.x FROM (SELECT * FROM k WHERE id IN (SELECT x FROM o WHERE x < 3)) q JOIN o ON o.id = q.id WHERE q.x >= 0");
  }

  /** A name after the query, and the name of a table around it, are not read by the condition or by the query. */
  @Test
  void namesKeepTheirMeaning() {
    reads(1, 1, "SELECT k.x FROM (SELECT o.id, o.x FROM k AS o) k WHERE k.id = 1999");
    reads(1, 1, "WITH a AS (SELECT * FROM o), o AS (SELECT 1 AS id) SELECT x FROM a WHERE id = 5");
    assertThat(rows("SELECT x FROM ((WITH o AS (SELECT 7 AS id, 7 AS x) SELECT id, x FROM o) UNION ALL SELECT id, x FROM k) q WHERE id IN (SELECT x FROM o WHERE x = 5)"))
        .hasSize(1);
    reads(ROWS, 1, "WITH k AS (SELECT * FROM k) SELECT (SELECT max(x) FROM k) FROM (SELECT 1 AS id) q WHERE id = 1");
    reads(2, 1, "SELECT p.x FROM (SELECT * FROM (SELECT * FROM k) WHERE x >= 0) AS p, (SELECT * FROM o) WHERE p.id = 5 AND unnamed_subquery_1.id = 5");
  }

  /** A query is planned for its columns and once more with the conditions, and not twice at each level. */
  @Test
  void nestedQueriesArePlannedAFewTimes() {
    final StringBuilder nested = new StringBuilder("SELECT * FROM k");
    final StringBuilder with = new StringBuilder("WITH w0 AS (SELECT * FROM k)");
    for (int i = 1; i <= 20; i++) {
      nested.insert(0, "SELECT * FROM (").append(") q").append(i).append(" WHERE x >= ").append(-i);
      with.append(", w").append(i).append(" AS (SELECT * FROM w").append(i - 1).append(" WHERE x >= ").append(-i).append(")");
    }
    reads(1, 1, "SELECT x FROM (" + nested + ") q WHERE id = 5");
    reads(1, 1, with + " SELECT x FROM w20 WHERE id = 5");
    assertThat(queriesPlanned("SELECT x FROM (" + nested + ") q WHERE id = 5")).isLessThan(300);
    assertThat(queriesPlanned(with + " SELECT x FROM w20 WHERE id = 5")).isLessThan(300);
  }

  /** The plan of a join that lifts an EXISTS plans its right side twice, once for all levels, so the plans grow by the level and not by doubling. */
  @Test
  void nestedJoinsWithAnExistsArePlannedAFewTimes() {
    final String exists = " AND EXISTS (SELECT 1 FROM o e WHERE e.id = q.id AND e.x >= 0)";
    final List<UnaryOperator<String>> levels = List.of(
        inner -> "SELECT q.* FROM o JOIN (" + inner + ") q ON q.id = o.id WHERE o.id = 5" + exists,
        inner -> "SELECT l.* FROM (" + inner + ") l JOIN (SELECT * FROM k) q ON q.id = l.id WHERE l.id = 5" + exists,
        inner -> "SELECT q.* FROM o JOIN (SELECT * FROM k) q ON q.id = o.id WHERE o.id = 5 AND EXISTS (SELECT 1 FROM (" + inner + ") z WHERE z.id = q.id)");
    for (final UnaryOperator<String> level : levels) {
      String sql = "SELECT * FROM k";
      int before = 0;
      int more = 0;
      for (int i = 1; i <= 8; i++) {
        sql = level.apply(sql);
        final int plans = queriesPlanned(sql);
        // the step from one level to the next grows by two at most
        assertThat(plans - before).as("level %s of %s", i, level.apply("...")).isLessThanOrEqualTo(i == 1 ? 6 : more + 2);
        more = plans - before;
        before = plans;
      }
    }
  }

  /** A term of HAVING on keys of GROUP BY is tested before the rows are grouped (fork issue #997). */
  @Test
  void aConditionOnTheKeysOfHavingReachesTheTable() {
    reads(1, 1, "SELECT id, sum(x) FROM k GROUP BY id HAVING id = 5");
    reads(GROUP, 1, "SELECT g, count(*) FROM k GROUP BY g HAVING g = 5 AND count(*) = " + GROUP);
    reads(1, 1, "SELECT id, count(*) FROM k WHERE x >= 0 GROUP BY id, lower(s) HAVING lower(s) = 'no' AND id = 5");
    reads(1, 1, "SELECT id FROM k GROUP BY id HAVING x = 5 AND id = 5");
    reads(2, 1, "SELECT k.id, count(*) FROM k JOIN o ON o.id = k.g GROUP BY k.id HAVING k.id = 5");
    reads(ROWS + 100, 1, "SELECT o.id, count(*) FROM k LEFT JOIN o ON o.id = k.id GROUP BY o.id HAVING o.id IS NULL");
    reads(ROWS, 1, "SELECT g, count(*) FROM k GROUP BY ROLLUP (g) HAVING g = 5");
    reads(ROWS, 0, "SELECT g FROM k GROUP BY g HAVING count(*) = 5");
    reads(ROWS, 1, "SELECT g FROM k WHERE x <> 5 GROUP BY g HAVING g = 5 + floor(random())::int");
    reads(ROWS, 1, "SELECT x FROM k WHERE length(s || s) > 0 AND s ~ '^[0-9]+$' AND id >= 1 GROUP BY x, s HAVING s::int = 6");
    assertThatThrownBy(() -> rows("SELECT g FROM k GROUP BY g HAVING x = 5")).hasMessageContaining("must appear in the GROUP BY clause");
    assertThatThrownBy(() -> rows("SELECT nosuch FROM k GROUP BY g HAVING other = 5")).hasMessageContaining("nosuch");
  }

  /** A join looks a derived table up by its own key also when the WHERE of that table has an index of its own (fork issue #997). */
  @Test
  void aJoinTakesTheBetterOfTwoIndexes() {
    reads(2, 1, "SELECT q.x FROM o JOIN (SELECT * FROM k WHERE g = 5) q ON q.id = o.id WHERE o.id = 5");
    reads(1, 0, "SELECT q.x FROM o JOIN (SELECT * FROM k WHERE g = 6) q ON q.id = o.id WHERE o.id = 5");
    reads(1, 1, "SELECT q.x FROM o LEFT JOIN (SELECT * FROM (SELECT * FROM k WHERE g = 6) p WHERE x > 0) q ON q.id = o.id WHERE o.id = 5");
    reads(2, 1, "SELECT q.x FROM o JOIN (SELECT * FROM k WHERE g IN (5, 6)) q ON q.id = o.id WHERE o.id = 5");
    reads(100 + GROUP, 1, "SELECT q.x FROM o JOIN (SELECT * FROM k WHERE g = 5) q ON q.id = o.id");
    reads(1 + GROUP, 0, "SELECT q.x FROM o JOIN (SELECT * FROM k WHERE g = 5) q ON q.x = o.id WHERE o.id = 6");
  }

  /** A numeric beside a floating point number becomes one, for which it can be too large. A constant is not looked at. */
  @Test
  void aNumericColumnBesideAFloatingPointNumberStaysOutside() {
    run("CREATE TABLE m (id integer PRIMARY KEY, g integer, n numeric, f double precision, ns numeric[])");
    run("INSERT INTO m SELECT i, i % 5, i, i, ARRAY[i::numeric] FROM generate_series(0, 99) i");
    run("CREATE INDEX ON m (g, id)");
    run("CREATE VIEW w AS SELECT * FROM m");
    for (final String condition : List.of("f > 0.5", "f IN (5.0, 10.0, 15.0)", "n > 0.5", "n IN (5, 10, 15)", "n = ANY (ARRAY[5.0, 10, 15])",
        "n = ANY ('{5,10,15}')", "n = ANY (ns)", "f = ANY (ARRAY[5.0, 10, 15])", "coalesce(f, 0.5) > 0.5", "CASE WHEN id > 0 THEN n ELSE 0 END > 0.5"))
      assertThat(movesWithItsLimit(condition)).as(condition).isTrue();
    for (final String condition : List.of("f = n", "n > 0.5::float8", "n = ANY (ARRAY[5, 10, 15]::float8[])", "f = ANY (ns)", "coalesce(f, n) > 0.5",
        "CASE WHEN id > 0 THEN n ELSE f END > 0.5", "(ARRAY[n, f])[1] > 0.5"))
      assertThat(movesWithItsLimit(condition)).as(condition).isFalse();
  }

  /** The LIMIT goes into the view only when each condition does. */
  private boolean movesWithItsLimit(final String condition) {
    final String sql = "SELECT id FROM w WHERE g = 0 AND id > 0 AND " + condition + " ORDER BY id LIMIT 3";
    assertThat(rows(sql)).hasSize(3);
    return rows("EXPLAIN " + sql).stream().anyMatch(line -> line.toString().contains("  LIMIT"));
  }

  /** A function or a cast that has a value for every row goes in, and one that can fail does not ({@code NeverFails}). */
  @Test
  void aFunctionThatNeverFailsGoesIn() {
    reads(3, 3, "SELECT x FROM v WHERE g = 5 AND length(s) > 0 ORDER BY id LIMIT 3");
    reads(3, 3, "SELECT x FROM v WHERE g = 5 AND id::text <> lower(coalesce(s, 'a') || 'A') ORDER BY id LIMIT 3");
    reads(3, 3, "SELECT x FROM (SELECT g, id, x, upper(s) AS u FROM k) q WHERE g = 5 AND u <> 'a' ORDER BY id LIMIT 3");
    reads(GROUP, 3, "SELECT x FROM v WHERE g = 5 AND abs(x) >= 0 ORDER BY id LIMIT 3");
    reads(GROUP, 3, "SELECT x FROM v WHERE g = 5 AND x + 1 > 0 ORDER BY id LIMIT 3");
    reads(GROUP, 3, "SELECT x FROM v WHERE g = 5 AND s::varchar(1) <> 'a' ORDER BY id LIMIT 3");
  }

  private int queriesPlanned(final String sql) {
    final SelectPlanner planner = new SelectPlanner(database, Parameters.NONE, BuildMemory.FLOOR_CAP_BYTES);
    planner.planQuery(StatementParser.parse(sql));
    return planner.queriesPlanned();
  }

  private void reads(final int records, final int rows, final String sql) {
    final long before = recordsRead();
    assertThat(rows(sql)).as(sql).hasSize(rows);
    assertThat(recordsRead() - before).as("records read by %s", sql).isEqualTo(records);
  }

  private long recordsRead() {
    return ((Number) database.getStats().get("readRecord")).longValue();
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<Result> rows(final String sql) {
    final List<Result> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", sql)) {
      while (result.hasNext())
        rows.add(result.next());
    }
    return rows;
  }
}
