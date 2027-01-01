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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A correlated {@code EXISTS} with a scalar or {@code IN} subquery inside a term of its {@code WHERE} clause (fork issue #164): the
 * columns that this subquery reads decide whether the term belongs to the {@code EXISTS} subquery, to the query around it, or to
 * both. They were not looked at, and a column of the {@code EXISTS} subquery was then read from the query around. The comparison with
 * PostgreSQL 18 is in {@code PostgreSQLCorrelatedExistsTest} of the {@code postgresw} module.
 */
class CorrelatedExistsSubqueryTest extends TestHelper {
  @Override
  protected void beginTest() {
    // a and b both have a column g, d has none
    for (final String statement : List.of("CREATE TABLE a (x int, g int)", "CREATE TABLE b (g int)", "CREATE TABLE d (y int, k int)",
        "INSERT INTO a VALUES (1, 10), (2, 20), (3, 30)", "INSERT INTO b VALUES (20)",
        "INSERT INTO d VALUES (1, 20), (2, 10), (3, 30)"))
      database.command("postgresql", statement).close();
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      // the subquery of the term reads a column of the EXISTS subquery
      "a.x = (SELECT min(d.y) FROM d WHERE d.k = g); 1",
      "a.x = (SELECT min(d.y) FROM d WHERE d.k = b.g); 1",
      "a.x < (SELECT max(d.y) FROM d WHERE d.k = g) + 1; 1",
      "a.x = (SELECT min(d.y) FROM d WHERE d.k = (SELECT max(e.k) FROM d e WHERE e.k = b.g)); 1",
      // it reads the query around the EXISTS
      "b.g = (SELECT max(d.k) FROM d WHERE d.y = a.x); 1",
      "1 = (SELECT count(*) FROM d WHERE d.y = a.x); 1,2,3",
      // it reads only the query around, only its own tables, or the EXISTS subquery beside a term of it
      "a.x IN (SELECT d.y FROM d WHERE d.k = a.g); 3",
      "a.x IN (SELECT d.y FROM d WHERE d.k = 30); 3",
      "b.g IN (SELECT d.k FROM d); 1,2,3",
      "b.g IN (SELECT d.k FROM d WHERE d.k = b.g) AND a.x > 1; 2,3" })
  void aTermIsAnsweredByTheColumnsThatItsSubqueryReads(final String where, final String expected) {
    assertThat(values("SELECT x FROM a WHERE EXISTS (SELECT 1 FROM b WHERE " + where + ") ORDER BY x"))
        .isEqualTo(List.of(expected.split(",")));
  }

  @Test
  void notExistsIsTheNegation() {
    assertThat(values("SELECT x FROM a WHERE NOT EXISTS (SELECT 1 FROM b WHERE a.x = (SELECT min(d.y) FROM d WHERE d.k = g))"
        + " ORDER BY x")).containsExactly("2", "3");
  }

  /** A term that reads both queries and cannot be split at a comparison: refused, and never answered with another column. */
  @ParameterizedTest
  @ValueSource(strings = {
      "a.x IN (SELECT d.y FROM d WHERE d.k = g)",
      "a.x NOT IN (SELECT d.y FROM d WHERE d.k = b.g)",
      "b.g IN (SELECT d.k FROM d WHERE d.y = a.x)",
      "1 = (SELECT count(*) FROM d WHERE d.k = b.g AND d.y = a.x)" })
  void aTermThatCannotBeSplitIsRefused(final String where) {
    final String statement = "SELECT x FROM a WHERE EXISTS (SELECT 1 FROM b WHERE " + where + ") ORDER BY x";
    assertThatThrownBy(() -> values(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo("0A000"));
  }

  /**
   * Inside a correlated subquery, a column of a query further out counts as one of the query around the {@code EXISTS}, as a
   * direct reference to it does: a comparison is answered, and an {@code IN} subquery beside a column of the {@code EXISTS}
   * subquery is refused.
   */
  @Test
  void aColumnTwoQueriesOutCountsAsOneOfTheQueryAround() {
    final String head = "SELECT x FROM a WHERE (SELECT count(*) FROM b b1 WHERE EXISTS (SELECT 1 FROM b WHERE ";
    assertThat(values(head + "b.g = (SELECT max(d.k) FROM d WHERE d.y = a.x))) > 0 ORDER BY x")).containsExactly("1");
    final String refused = head + "b.g IN (SELECT d.k FROM d WHERE d.y = a.x))) > 0 ORDER BY x";
    assertThatThrownBy(() -> values(refused)).as(refused)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo("0A000"));
  }

  /** A {@code LIMIT} of one or more does not change whether the subquery finds a row (fork issue #1078). */
  @ParameterizedTest
  @ValueSource(strings = { "LIMIT 1", "LIMIT 5", "ORDER BY b.g LIMIT 1", "FETCH FIRST 1 ROW ONLY" })
  void aLimitOfOneOrMoreDoesNotChangeTheAnswer(final String limit) {
    final String subquery = "EXISTS (SELECT 1 FROM b WHERE b.g = a.g " + limit + ")";
    assertThat(values("SELECT x FROM a WHERE " + subquery + " ORDER BY x")).containsExactly("2");
    assertThat(values("SELECT x FROM a WHERE NOT " + subquery + " ORDER BY x")).containsExactly("1", "3");
    assertThat(values("SELECT " + subquery + " AS x FROM a ORDER BY a.x")).containsExactly("false", "true", "false");
  }

  /** A {@code LIMIT} of zero or an {@code OFFSET} can change the answer: refused, never ignored. */
  @ParameterizedTest
  @ValueSource(strings = { "LIMIT 0", "OFFSET 1", "LIMIT 1 OFFSET 1" })
  void anyOtherLimitOrOffsetIsRefused(final String limit) {
    final String statement = "SELECT x FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.g = a.g " + limit + ") ORDER BY x";
    assertThatThrownBy(() -> values(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo("0A000"));
  }

  @Test
  void aBoundConstantInTheItemsIsAnsweredWithALimit() {
    try (final ResultSet resultSet = database.query("postgresql",
        "SELECT x FROM a WHERE EXISTS (SELECT $1 AS y FROM b WHERE b.g = a.g LIMIT 1) ORDER BY x", 1)) {
      assertThat(String.valueOf((Object) resultSet.next().getProperty("x"))).isEqualTo("2");
      assertThat(resultSet.hasNext()).isFalse();
    }
  }

  /** What would make another answer than the rows that the equalities find is refused, with a LIMIT that is left out too. */
  @ParameterizedTest
  @ValueSource(strings = {
      "SELECT 1 + generate_series(1, 0) FROM b WHERE b.g = a.g LIMIT 1",
      "SELECT 1 FROM b WHERE b.g = a.g ORDER BY generate_series(1, 0) LIMIT 1",
      "SELECT regexp_matches('x', 'y') FROM b WHERE b.g = a.g LIMIT 1",
      "SELECT 1 FROM b WHERE b.g = a.g LIMIT 9223372036854775808" })
  void aSubqueryThatIsNotItsMatchingRowsIsRefused(final String subquery) {
    final String statement = "SELECT x FROM a WHERE EXISTS (" + subquery + ") ORDER BY x";
    assertThatThrownBy(() -> values(statement)).as(statement).satisfies(
        e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isIn("0A000", "22003"));
  }

  /** An aggregate makes one row whether or not a row matches, in a window that reads both queries too (fork issue #1086). */
  @ParameterizedTest
  @ValueSource(strings = {
      "SELECT 1 FROM b WHERE b.g = a.g ORDER BY count(*)",
      "SELECT 1 FROM b WHERE b.g = a.g ORDER BY count(*) LIMIT 1",
      "SELECT count(*) FROM b WHERE b.g = a.g",
      "SELECT 1 FROM b WHERE b.g = a.g WINDOW w AS (ORDER BY count(b.g + a.g))",
      "SELECT 1 FROM b WHERE b.g = a.g WINDOW w AS (ORDER BY count(b.g + a.g)) LIMIT 1" })
  void anAggregateMakesARowForEveryOuterRow(final String subquery) {
    assertThat(values("SELECT x FROM a WHERE EXISTS (" + subquery + ") ORDER BY x")).containsExactly("1", "2", "3");
    assertThat(values("SELECT x FROM a WHERE NOT EXISTS (" + subquery + ") ORDER BY x")).isEmpty();
  }

  /** The items and ORDER BY are not read, and have the errors that they have elsewhere (fork issue #1086). */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      "SELECT 1 FROM b WHERE b.g = a.g ORDER BY 2; 42P10",
      "SELECT 1 FROM b WHERE b.g = a.g ORDER BY 2 LIMIT 1; 42P10",
      "SELECT DISTINCT b.g FROM b WHERE b.g = a.g ORDER BY a.x; 42P10",
      "SELECT b.missing FROM b WHERE b.g = a.g; 42703",
      "SELECT b.missing FROM b WHERE b.g = a.g LIMIT 1; 42703",
      "SELECT 1 FROM b WHERE b.g = a.g ORDER BY missing; 42703" })
  void whatIsNotReadIsChecked(final String subquery, final String state) {
    final String statement = "SELECT x FROM a WHERE EXISTS (" + subquery + ") ORDER BY x";
    assertThatThrownBy(() -> values(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(state));
  }

  @ParameterizedTest
  @ValueSource(strings = { "", " LIMIT 1", " ORDER BY 1" })
  void aParameterThatOnlyTheItemsReadIsText(final String tail) {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    assertThat(engine.describeStatement("SELECT x FROM a WHERE EXISTS (SELECT $1 FROM b WHERE b.g = a.g" + tail + ")")
        .parameterTypes()).containsExactly(PgType.TEXT);
  }

  /** The terms give a parameter its type before the items and ORDER BY are checked, as in PostgreSQL. */
  @Test
  void aParameterTakesItsTypeFromTheTermsFirst() {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    assertThat(engine.describeStatement("SELECT x FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.g = a.g + $1 ORDER BY $1::text)")
        .parameterTypes()).containsExactly(PgType.INT4);
  }

  /** A column or a constant in the items and in ORDER BY leaves the LIMIT as harmless as SELECT 1 does. */
  @ParameterizedTest
  @ValueSource(strings = { "SELECT * FROM b WHERE b.g = a.g LIMIT 1", "SELECT b.g, 'x', NULL, true FROM b WHERE b.g = a.g ORDER BY 1 LIMIT 1" })
  void plainItemsAreAnsweredWithALimit(final String subquery) {
    assertThat(values("SELECT x FROM a WHERE EXISTS (" + subquery + ") ORDER BY x")).containsExactly("2");
  }

  /** A star may name a table of a query around the subquery, at any level: its values are not read (fork issue #1086). */
  @ParameterizedTest
  @CsvSource(delimiter = ';', value = {
      "SELECT a.* FROM b WHERE b.g = a.g; 2",
      "SELECT public.a.* FROM b WHERE b.g = a.g; 2",
      "SELECT a.*, b.g FROM b WHERE b.g = a.g LIMIT 1; 2",
      "SELECT DISTINCT a.* FROM b WHERE b.g = a.g; 2",
      "SELECT a.* FROM b; 1,2,3",
      "SELECT 1 FROM d WHERE d.k = a.g AND EXISTS (SELECT a.* FROM b WHERE b.g = d.k); 2" })
  void aStarMayNameATableOfTheQueryAround(final String subquery, final String expected) {
    assertThat(values("SELECT x FROM a WHERE EXISTS (" + subquery + ") ORDER BY x")).isEqualTo(List.of(expected.split(",")));
  }

  @Test
  void aStarMayNameATableOfAGroupingQueryAround() {
    assertThat(values("SELECT a.g AS x FROM a GROUP BY a.g HAVING EXISTS (SELECT a.* FROM b WHERE b.g = a.g)"))
        .containsExactly("20");
  }

  @ParameterizedTest
  @ValueSource(strings = { "SELECT nosuch.* FROM b WHERE b.g = a.g", "SELECT nosuch.* FROM b",
      "SELECT 1 FROM b WHERE b.g = a.g AND EXISTS (SELECT nosuch.* FROM d)" })
  void aStarOfATableThatIsNowhereIsRefused(final String subquery) {
    final String statement = "SELECT x FROM a WHERE EXISTS (" + subquery + ") ORDER BY x";
    assertThatThrownBy(() -> values(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo("42P01"));
  }

  /** Each level of aggregate subqueries inside each other is not planned twice as often as the one around it. */
  @Test
  void nestedAggregateSubqueriesArePlannedABoundedNumberOfTimes() {
    String sql = "SELECT count(*) AS x FROM b";
    for (int level = 0; level < 12; level++)
      sql = "SELECT count(*) AS x FROM b WHERE EXISTS (" + sql + ")";
    final SelectPlanner planner = new SelectPlanner((DatabaseInternal) database, Parameters.NONE, BuildMemory.FLOOR_CAP_BYTES);
    planner.planQuery(StatementParser.parse(sql));
    assertThat(planner.queriesPlanned()).isLessThan(200);
    assertThat(values(sql)).containsExactly("1");
  }

  private List<String> values(final String statement) {
    final List<String> values = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", statement)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        values.add(String.valueOf((Object) row.getProperty("x")));
      }
    }
    return values;
  }
}
