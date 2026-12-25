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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.parser.StatementParser;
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
 * The scan of the one table of a query tests the terms of its {@code WHERE} that come before a subquery (fork issue #814). Table
 * {@code i} has 12,000 rows, which are read in parallel, and {@code b} has 100. A condition in an {@code OR} with
 * {@code random() < 0} stays as a whole with the thread of the statement, which gives the answer to compare with.
 */
class ScanFilterBesideSubqueryTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    for (final String statement : new String[] {
        "CREATE TABLE b (id integer PRIMARY KEY, name text)",
        "CREATE TABLE i (id integer, b integer, n integer, name text, at timestamptz)",
        "INSERT INTO b SELECT g, 'b' || g FROM generate_series(0, 99) g",
        "INSERT INTO i SELECT g, nullif(g % 110, 105), nullif(g % 13, 12), 'item-' || g % 500, "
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

  private TableSource scan(final String sql) {
    return (TableSource) ((SelectPlan) new SelectPlanner(database, Parameters.NONE).planQuery(StatementParser.parse(sql))).source();
  }

  private static String onOneThread(final String condition) {
    return "((" + condition + ") OR random() < 0)";
  }

  private void same(final String select, final String condition, final String rest) {
    final List<String> expected = rows(select + onOneThread(condition) + rest);
    assertThat(rows(select + condition + rest)).as(condition).isNotEmpty().containsExactlyInAnyOrderElementsOf(expected);
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    try {
      assertThat(rows(select + condition + rest)).as(condition).containsExactlyInAnyOrderElementsOf(expected);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "i.id < 3000 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)",
      "EXISTS (SELECT * FROM b WHERE b.id = i.b) AND i.id < 3000",
      "i.id < 3000 AND NOT EXISTS (SELECT * FROM b WHERE b.id = i.b)",
      "i.id < 3000 AND i.b IN (SELECT id FROM b WHERE id > 50)",
      "i.id < 3000 AND i.n = (SELECT min(id) + 3 FROM b)",
      "i.id < 3000 AND i.n = (SELECT min(id) FROM b WHERE b.id > i.n - 1)",
      "i.n IS NULL AND i.id % 2 = 0 AND EXISTS (SELECT * FROM b WHERE b.id = i.b AND b.name <> i.name)",
      // tested by the scan, but on the thread of the statement: the type is read in the time zone of the session
      "i.at < TIMESTAMPTZ '2024-03-01 00:00:00+01' AND EXISTS (SELECT * FROM b WHERE b.id = i.b)" })
  void theScanTestsTheTermsBeforeASubquery(final String condition) {
    assertThat(scan("SELECT i.id FROM i WHERE " + condition).scanFilter()).isNotNull();
    same("SELECT i.id, i.name FROM i WHERE ", condition, "");
    same("SELECT * FROM i WHERE ", condition, "");
    same("SELECT i.n, count(*), max(i.name) FROM i WHERE ", condition, " GROUP BY i.n");
    same("SELECT count(*) FROM i WHERE ", condition, "");
    same("SELECT i.id, row_number() OVER (PARTITION BY i.n ORDER BY i.id) FROM i WHERE ", condition, "");
  }

  @Test
  void aSubqueryOutsideOfTheCondition() {
    final String select = "SELECT i.id, (SELECT b.name FROM b WHERE b.id = i.b) FROM i WHERE ";
    assertThat(scan(select + "i.n = 3").scanFilter()).isNotNull();
    same(select, "i.n = 3", "");
    same("SELECT i.n, (SELECT max(id) FROM b) FROM i WHERE ", "i.n > 3", " GROUP BY i.n HAVING count(*) > (SELECT min(id) FROM b)");
  }

  /** The columns that only the select list reads are read for the rows that pass the terms of the scan. */
  @Test
  void readsTheOtherColumnsOfTheRowsThatPass() {
    final SelectPlan plan = (SelectPlan) new SelectPlanner(database, Parameters.NONE).planQuery(
        StatementParser.parse("SELECT i.name FROM i WHERE i.id < 100 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)"));
    plan.execute(database);
    // id of every row, then name and b
    assertThat(((TableSource) plan.source()).columnsRead()).isEqualTo(12_000 + 2 * 100);
  }

  @Test
  void aSubqueryGuardsATermThatCostsMore() {
    final String select = "SELECT i.id FROM i WHERE ";
    // n is 0 in some rows, which the subquery drops
    final String guarded = "i.name < 'item-3' AND i.n <> (SELECT min(id) FROM b) AND 10 / i.n > 2";
    assertThat(scan(select + guarded).scanFilter()).isNotNull();
    assertThat(rows(select + guarded)).isNotEmpty().containsExactlyInAnyOrderElementsOf(rows(select + "i.name < 'item-3' AND i.n BETWEEN 1 AND 3"));
    assertThat(scan(select + "i.n <> (SELECT min(id) FROM b) AND 10 / i.n > 2").scanFilter()).isNull();
    assertThat(scan(select + "i.id + random() >= 0 AND 10 / (i.n + 1) > 2").scanFilter()).isNotNull();
  }

  @Test
  void anErrorOfTheConditionIsRaisedWhenTheStatementGetsThere() {
    final String select = "SELECT i.id FROM i WHERE 100 / (i.id - 9000) <= 0 AND i.n IN (SELECT id FROM b)";
    assertThat(scan(select).scanFilter()).isNotNull();
    assertThatThrownBy(() -> rows(select)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("22012"));
    assertThat(rows(select + " LIMIT 5")).hasSize(5);
  }

  @Test
  void theReferenceIsNotTestedByTheScan() {
    assertThat(scan("SELECT i.id FROM i WHERE " + onOneThread("i.id < 3000 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)")).scanFilter()).isNull();
  }

  /** A term without a column is no reason for a scan that reads none to have a condition. */
  @Test
  void aConstantIsNotTestedByTheScan() {
    assertThat(scan("SELECT (SELECT max(id) FROM b) FROM i WHERE 1 = 1").scanFilter()).isNull();
    assertThat(rows("SELECT count(*), (SELECT max(id) FROM b) FROM i WHERE 1 = 1")).containsExactly("[12000, 99]");
  }

  /** The query of a subquery reads the row around it, which no worker may do. */
  @Test
  void aQueryThatRunsForEachRow() {
    for (final String condition : new String[] { "i.n = o.id AND i.b < 50", "i.b < 50 AND i.n < o.id", "i.b < 50 AND i.n = o.id AND EXISTS (SELECT 1 FROM b x WHERE x.id = i.b)" })
      assertThat(rows("SELECT o.id, (SELECT count(*) FROM i WHERE " + condition + ") FROM b o WHERE o.id < 6 ORDER BY 1")).isEqualTo(
          rows("SELECT o.id, (SELECT count(*) FROM i WHERE " + onOneThread(condition) + ") FROM b o WHERE o.id < 6 ORDER BY 1"));
  }

  @Test
  void anIndexOnTheTable() {
    database.command("postgresql", "CREATE INDEX ON i (id)").close();
    same("SELECT i.id, i.name FROM i WHERE ", "i.id = 77 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)", "");
    same("SELECT i.id, i.name FROM i WHERE ", "i.id BETWEEN 70 AND 90 AND i.n = 3 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)", "");
  }

  @Test
  void aConditionThatIsNeverTrue() {
    assertThat(rows("SELECT count(*) FROM i WHERE 1 = 2 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)")).containsExactly("[0]");
    assertThat(rows("SELECT count(*) FROM i WHERE i.n = NULL AND EXISTS (SELECT * FROM b WHERE b.id = i.b)")).containsExactly("[0]");
    same("SELECT count(*) FROM i WHERE ", "1 = 1 AND EXISTS (SELECT * FROM b WHERE b.id = i.b)", "");
  }
}
