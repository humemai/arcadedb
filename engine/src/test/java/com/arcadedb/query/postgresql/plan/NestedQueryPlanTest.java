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
import com.arcadedb.query.postgresql.SmallFixture;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Queries inside queries on the {@code small} fixture: derived tables, common table expressions and set operations. What they
 * answer is checked against PostgreSQL 18 by the corpus ({@code answers.tsv}, cases {@code c1-...}); this class checks what the
 * corpus cannot: the memory cap of the rows that these steps keep, the plan text, and the column types of a set operation.
 */
class NestedQueryPlanTest extends TestHelper {

  @Override
  protected void beginTest() {
    SmallFixture.createSchema(database);
    SmallFixture.load(database);
  }

  private QueryPlan planned(final String sql, final long cap) {
    return new SelectPlanner(database, Parameters.NONE, cap).planQuery(StatementParser.parse(sql));
  }

  private void assertCapStops(final String sql, final String holder) {
    assertThatThrownBy(() -> planned(sql, 100L).execute(database)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo("53200");
      assertThat(e.getMessage()).contains("out of memory").contains(holder).contains("Hint:").contains(BuildMemory.CAP_PROPERTY);
    });
    assertThat(planned(sql, BuildMemory.FLOOR_CAP_BYTES).execute(database).hasNext()).as("the default cap holds the small fixture")
        .isTrue();
  }

  @Test
  void theSymmetricListOfAnEdgeTypeRunsUnderTheDefaultCapAndStopsUnderASmallOne() {
    // fork issue #50: the shape that the correctness arm wrote over the friendship list, here over works_at
    final String sql = "WITH sym AS (SELECT source_id AS a, target_id AS b FROM works_at UNION ALL SELECT target_id, source_id FROM works_at) "
        + "SELECT count(*) FROM sym s JOIN person p ON p.rid = s.a";
    assertCapStops(sql, "holds more than");
    assertThat(planned(sql, BuildMemory.configuredCapBytes()).execute(database).next().<Long>getProperty("count")).isEqualTo(5L);
  }

  @Test
  void aDerivedTableOverTheCapStopsWithOutOfMemory() {
    // OFFSET needs all rows first: a derived table that only computes its rows keeps none
    assertCapStops("SELECT count(*) FROM (SELECT name FROM person OFFSET 0) t", "a derived table");
    assertThat(planned("SELECT count(*) FROM (SELECT name FROM person) t", 100L).execute(database).next().<Long>getProperty("count")).isPositive();
  }

  @Test
  void aCommonTableExpressionOverTheCapStopsWithOutOfMemory() {
    assertCapStops("WITH t AS (SELECT name FROM person) SELECT count(*) FROM t", "a common table expression");
  }

  @Test
  void aSetOperationOverTheCapStopsWithOutOfMemory() {
    assertCapStops("SELECT name FROM person UNION SELECT name FROM company", "set operation");
    assertCapStops("SELECT name FROM person INTERSECT SELECT name FROM person", "set operation");
    assertCapStops("SELECT name FROM person EXCEPT ALL SELECT name FROM company", "set operation");
  }

  @Test
  void aSubqueryOfInOverTheCapStopsWithOutOfMemory() {
    assertCapStops("SELECT name FROM person WHERE pid IN (SELECT pid FROM orders)", "a subquery");
    assertCapStops("SELECT name FROM person WHERE name NOT IN (SELECT name FROM company)", "a subquery");
  }

  @Test
  void aScalarSubqueryOverTheCapStopsWithOutOfMemory() {
    assertCapStops("SELECT (SELECT max(age) FROM person) AS m", "a subquery");
  }

  @Test
  void aScalarSubqueryHasThePostgreSQLColumnName() {
    assertThat(planned("SELECT (SELECT max(age) FROM person)", BuildMemory.FLOOR_CAP_BYTES).columns().get(0).name()).isEqualTo("max");
    assertThat(planned("SELECT (SELECT 1 AS x)", BuildMemory.FLOOR_CAP_BYTES).columns().get(0).name()).isEqualTo("x");
    assertThat(planned("SELECT (SELECT 1)", BuildMemory.FLOOR_CAP_BYTES).columns().get(0).name()).isEqualTo("?column?");
  }

  @Test
  void aCorrelatedExistsOverTheCapStopsWithOutOfMemory() {
    assertCapStops("SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE o.pid = p.pid)", "an EXISTS subquery");
  }

  @Test
  void aCorrelationThatIsNotAnEqualityIsRefused() {
    for (final String sql : new String[] {
        "SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE o.pid = p.pid AND abs(o.oid - p.age) > 3)",
        "SELECT name FROM person p WHERE EXISTS (SELECT count(*) FROM orders o WHERE o.pid = p.pid)",
        "SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE o.pid = p.pid OFFSET 1)" })
      assertThatThrownBy(() -> planned(sql, BuildMemory.FLOOR_CAP_BYTES)).as(sql)
          .isInstanceOfSatisfying(com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException.class,
              e -> assertThat(e.getSqlState()).isEqualTo("0A000"));
  }

  /** A term that is no key equality is tested on the rows that the equalities select (fork issue #72); the answers are the corpus's. */
  @Test
  void aCorrelationThatIsNotAnEqualityIsTestedOnTheCandidateRows() {
    for (final String sql : new String[] {
        "SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE o.total > p.age)",
        "SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE o.pid = p.pid OR o.oid = 1)",
        "SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE o.pid = p.pid + o.oid)",
        "SELECT name FROM person p WHERE EXISTS (SELECT 1 FROM orders o WHERE p.age = 36)" })
      assertThat(planned(sql, BuildMemory.FLOOR_CAP_BYTES)).as(sql).isNotNull();
  }

  @Test
  void anUncorrelatedExistsIsRunOnceWithLimitOne() {
    // the inner query has five rows; with LIMIT 1 the kept rows are one, which fits a cap that five rows do not
    final long oneRow = 80 + 8 + 16;
    assertThat(planned("SELECT name FROM person WHERE EXISTS (SELECT pid FROM person)", oneRow + 1).execute(database).hasNext()).isTrue();
  }

  /**
   * A term that is tested once is compiled once, or each level of subqueries in it would double the plans (fork issue #797). No
   * shape with a join: its planner plans a subquery of a condition several times at each level.
   */
  @Test
  @Timeout(60)
  void subqueriesInTermsThatAreTestedOnceArePlannedOnce() {
    for (final String[] shape : new String[][] { { "SELECT 1 WHERE (@) = 1", "SELECT 1", "SELECT (@)" },
        { "SELECT 1 WHERE EXISTS (@)", "SELECT 1", "SELECT count(*) FROM (@) t" },
        { "SELECT 1 HAVING (@) = 1", "SELECT 1", "SELECT (@)" },
        { "SELECT 1 WHERE 1 = 1 AND (@) = 1", "SELECT 1", "SELECT (@)" } }) {
      String query = shape[1];
      for (int i = 0; i < 40; i++)
        query = shape[0].replace("@", query);
      assertThat(planned(shape[2].replace("@", query), BuildMemory.FLOOR_CAP_BYTES).execute(database).hasNext()).as(shape[0]).isTrue();
    }
    for (final String write : new String[] { "UPDATE person SET age = age WHERE (@) = 1", "DELETE FROM person WHERE pid < 0 AND (@) = 1" }) {
      String query = "SELECT 1";
      for (int i = 0; i < 40; i++)
        query = "SELECT 1 WHERE (@) = 1".replace("@", query);
      final String sql = write.replace("@", query);
      database.transaction(() -> database.command("postgresql", sql).close());
    }
  }

  @Test
  void aSetOperationInsideADerivedTableChargesTheMemoryOfTheDerivedTable() {
    assertCapStops("SELECT count(*) FROM (SELECT name FROM person UNION ALL SELECT name FROM company) t", "a derived table");
  }

  @Test
  void theColumnsOfASetOperationHaveTheTypesPostgreSQLResolves() {
    assertThat(types("SELECT 1 AS a UNION SELECT 2")).containsExactly("a:int4");
    assertThat(types("SELECT 1 AS a UNION SELECT 2::int8")).containsExactly("a:int8");
    assertThat(types("SELECT pid AS a FROM person UNION ALL SELECT total FROM orders")).containsExactly("a:numeric");
    assertThat(types("SELECT 1 AS a, NULL AS b UNION ALL SELECT 2, 'x'")).containsExactly("a:int4", "b:text");
    assertThat(types("SELECT 1 AS a UNION SELECT '2'")).containsExactly("a:int4");
    // varchar and text convert to each other implicitly, so the type of the left operand stays
    assertThat(types("SELECT name FROM person UNION SELECT 'z'::text")).containsExactly("name:varchar");
    assertThat(types("SELECT 'z'::text AS name UNION SELECT name FROM person")).containsExactly("name:text");
    assertThat(types("SELECT name FROM person UNION SELECT name FROM company")).containsExactly("name:varchar");
    assertThat(types("SELECT placed AS d FROM orders UNION ALL SELECT '2026-01-01'::timestamp")).containsExactly("d:timestamp");
  }

  private List<String> types(final String sql) {
    final List<String> out = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : planned(sql, BuildMemory.FLOOR_CAP_BYTES).columns())
      out.add(column.name() + ":" + column.typeName());
    return out;
  }

  @Test
  void theColumnNamesAreThoseOfTheLeftOperand() {
    try (final ResultSet resultSet = database.query("postgresql", "SELECT pid AS a FROM person UNION ALL SELECT oid AS b FROM orders")) {
      final Result first = resultSet.next();
      assertThat(first.getPropertyNames()).containsExactly("a");
    }
  }

  @Test
  void theExplainOfANestedQueryShowsItsParts() {
    final List<String> union = planned("SELECT 1 UNION ALL SELECT 2 ORDER BY 1 LIMIT 1", BuildMemory.FLOOR_CAP_BYTES).steps();
    assertThat(union).first().isEqualTo("UNION ALL of 2 inputs");
    assertThat(union).contains("SORT 1 key(s)", "LIMIT");

    final List<String> cte = planned("WITH d AS (SELECT pid FROM person) SELECT a.pid FROM d a JOIN d b ON a.pid = b.pid",
        BuildMemory.FLOOR_CAP_BYTES).steps();
    assertThat(String.join("\n", cte)).contains("SCAN CTE d AS a").contains("SCAN CTE d AS b").contains("HASH JOIN INNER");

    final List<String> derived = planned("SELECT * FROM (SELECT pid FROM person) t", BuildMemory.FLOOR_CAP_BYTES).steps();
    assertThat(derived).first().isEqualTo("SCAN SUBQUERY t");
  }

  @Test
  void aWithClauseIsPlannedInOrderAndRead() {
    final List<Integer> pids = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql",
        "WITH a AS (SELECT pid FROM person), b AS (SELECT pid FROM a WHERE pid > 3) SELECT pid FROM b ORDER BY pid")) {
      while (resultSet.hasNext())
        pids.add(resultSet.next().<Integer>getProperty("pid"));
    }
    assertThat(pids).containsExactly(4, 5);
  }
}
