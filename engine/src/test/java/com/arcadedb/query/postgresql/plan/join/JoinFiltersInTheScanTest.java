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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The scan of a table of a join tests the conditions on that table (fork issue #771). Table {@code i} has 12,000 rows, which are read
 * in parallel, and {@code b} has 100. In an {@code OR} with {@code random() < 0} a condition stays as a whole with the thread of the
 * statement, which gives the answer to compare with.
 */
class JoinFiltersInTheScanTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    for (final String statement : new String[] {
        "CREATE TABLE b (id integer PRIMARY KEY, name text)",
        "CREATE TABLE i (id integer, b integer, n integer, name text, day date, at timestamptz)",
        "INSERT INTO b SELECT g, 'b' || g FROM generate_series(0, 99) g",
        "INSERT INTO i SELECT g, nullif(g % 110, 105), nullif(g % 13, 12), 'item-' || g % 500, date '2024-01-01' + g % 700, "
            + "timestamptz '2024-01-01 00:00:00+00' + g * interval '1 hour' FROM generate_series(0, 11999) g" })
      database.transaction(() -> database.command("postgresql", statement).close());
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(Arrays.deepToString(row.getPropertyNames().stream().map(name -> row.<Object>getProperty(name)).toArray()));
      }
    }
    return rows;
  }

  /** The source of table {@code i} in a join with {@code b}. */
  private FilteredSource filtered(final String condition) {
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.NONE).planQuery(
        StatementParser.parse("SELECT b.name, i.id FROM b JOIN i ON b.id = i.b WHERE " + condition));
    final JoinSource join = (JoinSource) plan.source();
    return (FilteredSource) (join.left() instanceof FilteredSource ? join.left() : join.right());
  }

  private static String onOneThread(final String condition) {
    return "((" + condition + ") OR random() < 0)";
  }

  private void same(final String select, final String condition) {
    final List<String> expected = rows(select + onOneThread(condition));
    assertThat(rows(select + condition)).as(condition).isNotEmpty().containsExactlyInAnyOrderElementsOf(expected);
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    try {
      assertThat(rows(select + condition)).as(condition).containsExactlyInAnyOrderElementsOf(expected);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "i.n = 3", "i.n > 3 AND i.name LIKE '%7'", "i.name NOT LIKE '%1%' AND i.day < DATE '2024-05-01'", "i.n IS NULL",
      "(i.n = 1 OR i.n IS NULL) AND i.id % 2 = 0", "i.n <> 0 AND 10 / i.n > 2",
      // tested by the scan, but on the thread of the statement: the type is read in the time zone of the session
      "i.at < TIMESTAMPTZ '2024-03-01 00:00:00+01'" })
  void theScanTestsTheWholeCondition(final String condition) {
    final FilteredSource source = filtered(condition);
    assertThat(source.scan()).isNotNull();
    assertThat(source.rest()).isNull();
    same("SELECT b.name, i.id, i.n FROM b JOIN i ON b.id = i.b WHERE ", condition);
    same("SELECT b.name, i.* FROM i JOIN b ON b.id = i.b WHERE ", condition);
    // the condition of an outer join drops rows of its table only
    assertThat(rows("SELECT b.id, i.id FROM b LEFT JOIN i ON b.id = i.b AND " + condition)).containsExactlyInAnyOrderElementsOf(
        rows("SELECT b.id, i.id FROM b LEFT JOIN i ON b.id = i.b AND " + onOneThread(condition)));
    assertThat(filtered(onOneThread(condition)).scan()).isNull();
  }

  @Test
  void aSubqueryGuardsATermThatCostsMore() {
    final String select = "SELECT b.name, i.id FROM b JOIN i ON b.id = i.b WHERE ";
    final FilteredSource behind = filtered("i.name < 'item-3' AND i.n <> (SELECT min(id) FROM b) AND 10 / i.n > 2");
    assertThat(behind.scan()).isNotNull();
    assertThat(behind.rest()).isNotNull();
    // n is 0 in some rows, which the subquery drops
    assertThat(rows(select + "i.name < 'item-3' AND i.n <> (SELECT min(id) FROM b) AND 10 / i.n > 2")).isNotEmpty()
        .containsExactlyInAnyOrderElementsOf(rows(select + "i.name < 'item-3' AND i.n BETWEEN 1 AND 3"));
    assertThat(filtered("i.n <> (SELECT min(id) FROM b) AND 10 / i.n > 2").scan()).isNull();
    assertThat(filtered("i.id + random() >= 0 AND 10 / (i.n + 1) > 2").scan()).isNull();
    // a cheap term is tested first, by the scan
    for (final String condition : new String[] { "i.n <> (SELECT min(id) FROM b) AND i.n = 1", "i.id + random() >= 0 AND i.n = 1" }) {
      assertThat(filtered(condition).scan()).as(condition).isNotNull();
      assertThat(filtered(condition).rest()).as(condition).isNotNull();
      assertThat(rows(select + condition)).as(condition).containsExactlyInAnyOrderElementsOf(rows(select + "i.n = 1"));
    }
    // an EXISTS runs after the other terms wherever it is written
    final FilteredSource exists = filtered("EXISTS (SELECT 1 FROM b x WHERE x.id = i.n) AND i.id < 6000");
    assertThat(exists.scan()).isNotNull();
    assertThat(exists.rest()).isNotNull();
    same(select, "EXISTS (SELECT 1 FROM b x WHERE x.id = i.n AND x.id > 5) AND i.id < 6000");
  }

  @Test
  void anErrorOfTheConditionIsRaisedWhenTheStatementGetsThere() {
    final String select = "SELECT i.id FROM i JOIN b ON b.id = i.b WHERE 100 / (i.id - 9000) < 0";
    assertThatThrownBy(() -> rows(select)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("22012"));
    assertThat(rows(select + " LIMIT 5")).hasSize(5);
    // the term before it drops the row
    assertThat(rows("SELECT i.id FROM i JOIN b ON b.id = i.b WHERE i.id < 9000 AND 100 / (i.id - 9000) < -50")).hasSize(1);
  }

  /** A table that is read by an index for each row of the other one tests its condition as before. */
  @Test
  void anIndexOnTheTable() {
    database.command("postgresql", "CREATE INDEX ON i (b)").close();
    same("SELECT b.name, i.id FROM b JOIN i ON b.id = i.b WHERE b.id = 7 AND ", "i.n = 3");
    same("SELECT b.name, i.id FROM b JOIN i ON b.id = i.b WHERE ", "i.b = 7 AND i.n = 3");
    same("SELECT b.name, i.id FROM b JOIN i ON b.id = i.b WHERE ", "i.b BETWEEN 7 AND 9 AND i.n = 3");
  }

  @Test
  void aJoinThatRunsForEachRow() {
    assertThat(rows("SELECT o.id, (SELECT count(*) FROM i JOIN b ON b.id = i.b WHERE i.n = o.id) FROM b o WHERE o.id < 14 ORDER BY 1"))
        .isEqualTo(rows("SELECT o.id, (SELECT count(*) FROM i JOIN b ON b.id = i.b WHERE ((i.n = o.id) OR random() < 0)) FROM b o WHERE o.id < 14 "
            + "ORDER BY 1"));
  }
}
