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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code ORDER BY} with a {@code LIMIT} keeps only the rows that can be in the answer (fork issue #698): the answer is the one of
 * the whole sort, with tied rows in the order of the input, and the rows that are dropped do not count against the memory cap.
 */
class SortWithLimitTest extends TestHelper {
  private static final int ROWS = 1000;

  @Override
  protected void beginTest() {
    command("CREATE TABLE s (id int PRIMARY KEY, k int, t text)");
    final Random random = new Random(698);
    final StringBuilder insert = new StringBuilder("INSERT INTO s VALUES ");
    for (int i = 0; i < ROWS; i++)
      insert.append(i == 0 ? "" : ", ").append('(').append(i).append(", ").append(random.nextInt(10) == 0 ? "NULL" : random.nextInt(20))
          .append(", 'x").append(random.nextInt(50)).append("')");
    command(insert.toString());
  }

  private void command(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final StringBuilder text = new StringBuilder();
        for (final String name : row.getPropertyNames())
          text.append((Object) row.getProperty(name)).append('|');
        rows.add(text.toString());
      }
    }
    return rows;
  }

  @Test
  void theAnswerIsTheFirstPartOfTheWholeSort() {
    for (final String query : List.of("SELECT id, k FROM s ORDER BY k", "SELECT id, k FROM s ORDER BY k DESC",
        "SELECT id FROM s ORDER BY k NULLS FIRST, t DESC", "SELECT id FROM s ORDER BY id DESC", "SELECT id FROM s ORDER BY id",
        "SELECT DISTINCT k, t FROM s ORDER BY t, k", "SELECT DISTINCT ON (k) k, id FROM s ORDER BY k, t",
        "SELECT k, count(*) FROM s GROUP BY k ORDER BY count(*) DESC, k",
        "SELECT id, row_number() OVER (ORDER BY id) FROM s ORDER BY k")) {
      final List<String> whole = rows(query);
      for (final int limit : new int[] { 0, 1, 2, 31, 32, 33, 64, 500, ROWS - 1, ROWS, ROWS + 1 })
        for (final int offset : new int[] { 0, 1, 40, ROWS - 1, ROWS + 5 }) {
          final int from = Math.min(offset, whole.size());
          assertThat(rows(query + " LIMIT " + limit + " OFFSET " + offset)).as(query + " LIMIT " + limit + " OFFSET " + offset)
              .isEqualTo(whole.subList(from, Math.min(from + limit, whole.size())));
        }
      assertThat(rows(query + " LIMIT 9223372036854775807 OFFSET 3")).isEqualTo(whole.subList(3, whole.size()));
    }
  }

  @Test
  void droppedRowsDoNotCountAgainstTheMemoryCap() {
    // the rows that are held at one time are far under the cap, all of them together are far over it
    final long cap = 32 * 1024;
    // the worst order of the input: every row is before the ones that are held
    assertThat(derived("SELECT id, t FROM s ORDER BY id DESC LIMIT 5", cap)).hasSize(5);
    assertThat(derived("SELECT id, t FROM s ORDER BY k LIMIT 5", cap)).hasSize(5);
    assertThatThrownBy(() -> derived("SELECT id, t FROM s ORDER BY k", cap)).isInstanceOfSatisfying(
        PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("53200"));
  }

  /** The rows of the query as a derived table, whose rows count against the cap. */
  private List<Object> derived(final String query, final long cap) {
    final List<Object> rows = new ArrayList<>();
    try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE, cap).planQuery(
        StatementParser.parse("SELECT * FROM (" + query + ") q")).execute(database)) {
      while (resultSet.hasNext())
        rows.add(resultSet.next());
    }
    return rows;
  }
}
