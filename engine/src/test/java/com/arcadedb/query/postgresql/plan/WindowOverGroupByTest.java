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
 * A window function in a query with {@code GROUP BY}, {@code HAVING} or an aggregate (fork issue #482): the window sees the grouped
 * rows, and its {@code PARTITION BY} and {@code ORDER BY} may use aggregates and grouped columns. The expected rows are the ones
 * PostgreSQL 18.7 gave on the same table.
 */
class WindowOverGroupByTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String sql : List.of(
        "CREATE TABLE orders (id bigserial PRIMARY KEY, user_id bigint, total numeric(10,2), status text, placed date)",
        "INSERT INTO orders (user_id, total, status, placed) VALUES (1, 10.50, 'paid', '2026-01-05'), (1, 20, 'paid', '2026-02-05'),"
            + " (2, 5.25, 'open', '2026-02-07'), (3, 99.99, 'paid', '2026-03-01'), (4, NULL, 'void', '2026-03-02')"))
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
  void aRankingOverAnAggregate() {
    assertThat(rows("SELECT status, count(*) AS n, rank() OVER (ORDER BY count(*) DESC) AS r FROM orders GROUP BY status"
        + " ORDER BY r, status")).containsExactly(row("paid", "3", "1"), row("open", "1", "2"), row("void", "1", "2"));
    assertThat(rows("SELECT status, count(*), dense_rank() OVER (ORDER BY count(*) DESC) FROM orders GROUP BY status"
        + " HAVING count(*) >= 1 ORDER BY status"))
        .containsExactly(row("open", "1", "2"), row("paid", "3", "1"), row("void", "1", "2"));
  }

  @Test
  void anAggregateOfAnAggregateOverTheWholeResult() {
    assertThat(rows("SELECT status, sum(total), sum(sum(total)) OVER () AS grand FROM orders GROUP BY status ORDER BY status"))
        .containsExactly(row("open", "5.25", "135.74"), row("paid", "130.49", "135.74"), row("void", "null", "135.74"));
    assertThat(rows("SELECT status, sum(total) AS s, round(sum(total) / sum(sum(total)) OVER (), 4) AS share FROM orders"
        + " GROUP BY status ORDER BY status"))
        .containsExactly(row("open", "5.25", "0.0387"), row("paid", "130.49", "0.9613"), row("void", "null", "null"));
    assertThat(rows("SELECT count(*), sum(count(*)) OVER () FROM orders")).containsExactly(row("5", "5"));
  }

  @Test
  void aWindowReadsGroupedColumnsAndAggregates() {
    assertThat(rows("SELECT user_id, count(*) AS n, row_number() OVER (ORDER BY user_id) AS rn, lag(count(*)) OVER (ORDER BY user_id)"
        + " AS prev FROM orders GROUP BY user_id ORDER BY user_id")).containsExactly(row("1", "2", "1", "null"),
        row("2", "1", "2", "2"), row("3", "1", "3", "1"), row("4", "1", "4", "1"));
    assertThat(rows("SELECT status, user_id, count(*) AS n, rank() OVER (PARTITION BY status ORDER BY count(*) DESC, user_id) AS r"
        + " FROM orders GROUP BY status, user_id ORDER BY status, r")).containsExactly(row("open", "2", "1", "1"),
        row("paid", "1", "2", "1"), row("paid", "3", "1", "2"), row("void", "4", "1", "1"));
    assertThat(rows("SELECT status, max(total) AS m, first_value(status) OVER (ORDER BY max(total) DESC NULLS LAST) AS top FROM orders"
        + " GROUP BY status ORDER BY status")).containsExactly(row("open", "5.25", "paid"), row("paid", "99.99", "paid"),
        row("void", "null", "paid"));
    assertThat(rows("SELECT sum(total) AS s, sum(sum(total)) OVER (ORDER BY date_trunc('month', placed)::date) AS running FROM orders"
        + " GROUP BY date_trunc('month', placed)::date ORDER BY date_trunc('month', placed)::date"))
        .containsExactly(row("10.50", "10.50"), row("25.25", "35.75"), row("99.99", "135.74"));
  }

  @Test
  void aWindowInOrderByAndDistinct() {
    assertThat(rows("SELECT status, count(*) FROM orders GROUP BY status ORDER BY rank() OVER (ORDER BY count(*) DESC), status"))
        .containsExactly(row("paid", "3"), row("open", "1"), row("void", "1"));
    assertThat(rows("SELECT DISTINCT count(*) OVER () FROM orders GROUP BY status")).containsExactly(row("3"));
  }

  @Test
  void theErrorsAreThoseOfPostgreSQL() {
    // a window in HAVING
    fails("SELECT status, count(*) AS n FROM orders GROUP BY status HAVING rank() OVER (ORDER BY count(*)) = 1", "42P20");
    // a column that is neither grouped nor aggregated
    fails("SELECT status, rank() OVER (ORDER BY total) FROM orders GROUP BY status", "42803");
  }
}
