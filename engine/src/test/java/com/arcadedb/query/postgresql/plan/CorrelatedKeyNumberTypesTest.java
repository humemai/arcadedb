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
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The keys of a correlated subquery whose two sides are numbers of different types (fork issue #717): they match where {@code =}
 * matches them, so an integer or a numeric meets a real as double precision. Each query is asked for every pair of the six number
 * types; the expected answers are those of PostgreSQL 18.7 on the same rows.
 */
class CorrelatedKeyNumberTypesTest extends TestHelper {
  private static final String[] COLUMNS = { "s", "i", "b", "n", "r", "d" };

  @Override
  protected void beginTest() {
    for (final String table : new String[] { "a", "t" }) {
      database.command("postgresql", "CREATE TABLE " + table
          + " (id integer, s smallint, i integer, b bigint, n numeric, r real, d double precision)");
      database.transaction(() -> database.command("postgresql", "INSERT INTO " + table
          + " VALUES (1, 1, 1, 1, 1, 1, 1), (2, 2, 16777217, 16777217, 0.1, 0.1, 0.1),"
          + " (3, 3, 16777216, 16777216, 16777216, 16777216, 16777216), (4, 4, 4, 4, 16777217, 16777217, 16777217),"
          + " (5, 5, 5, 9007199254740993, 9007199254740993, 9007199254740992, 9007199254740992)"));
    }
  }

  /** The rows of the answer as PostgreSQL's {@code psql -A} prints them, on one line. */
  private String answer(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name)))
            .collect(Collectors.joining("|")));
      }
    }
    return String.join(" ", rows);
  }

  /** {@code expected}: the answer for each inner column {@code {x}} and, within it, each outer column {@code {y}}. */
  private void assertPairs(final String query, final String... expected) {
    final List<String> wrong = new ArrayList<>();
    for (int x = 0; x < COLUMNS.length; x++)
      for (int y = 0; y < COLUMNS.length; y++) {
        final String sql = query.replace("{x}", COLUMNS[x]).replace("{y}", COLUMNS[y]);
        final String answer = answer(sql);
        if (!answer.equals(expected[x * COLUMNS.length + y]))
          wrong.add(sql + " gives " + answer + ", PostgreSQL " + expected[x * COLUMNS.length + y]);
      }
    assertThat(wrong).isEmpty();
  }

  @Test
  void aScalarSubqueryComparesNumbersOfAnyTwoTypesAsEqualDoes() {
    assertPairs("SELECT a.id, (SELECT count(*) FROM t WHERE t.{x} = a.{y}) FROM a ORDER BY a.id",
        "1|1 2|1 3|1 4|1 5|1", "1|1 2|0 3|0 4|1 5|1", "1|1 2|0 3|0 4|1 5|0", "1|1 2|0 3|0 4|0 5|0", "1|1 2|0 3|0 4|0 5|0", "1|1 2|0 3|0 4|0 5|0",
        "1|1 2|0 3|0 4|1 5|1", "1|1 2|1 3|1 4|1 5|1", "1|1 2|1 3|1 4|1 5|0", "1|1 2|0 3|1 4|1 5|0", "1|1 2|0 3|1 4|1 5|0", "1|1 2|0 3|1 4|1 5|0",
        "1|1 2|0 3|0 4|1 5|0", "1|1 2|1 3|1 4|1 5|0", "1|1 2|1 3|1 4|1 5|1", "1|1 2|0 3|1 4|1 5|1", "1|1 2|0 3|1 4|1 5|1", "1|1 2|0 3|1 4|1 5|1",
        "1|1 2|0 3|0 4|0 5|0", "1|1 2|1 3|1 4|0 5|0", "1|1 2|1 3|1 4|0 5|1", "1|1 2|1 3|1 4|1 5|1", "1|1 2|0 3|1 4|1 5|1", "1|1 2|1 3|1 4|1 5|1",
        "1|1 2|0 3|0 4|0 5|0", "1|1 2|0 3|2 4|0 5|0", "1|1 2|0 3|2 4|0 5|1", "1|1 2|0 3|2 4|0 5|1", "1|1 2|1 3|2 4|2 5|1", "1|1 2|0 3|2 4|0 5|1",
        "1|1 2|0 3|0 4|0 5|0", "1|1 2|1 3|1 4|0 5|0", "1|1 2|1 3|1 4|0 5|1", "1|1 2|1 3|1 4|1 5|1", "1|1 2|0 3|1 4|1 5|1", "1|1 2|1 3|1 4|1 5|1");
  }

  @Test
  void existsComparesNumbersOfAnyTwoTypesAsEqualDoes() {
    assertPairs("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM t WHERE t.{x} = a.{y}) ORDER BY a.id",
        "1 2 3 4 5", "1 4 5", "1 4", "1", "1", "1",
        "1 4 5", "1 2 3 4 5", "1 2 3 4", "1 3 4", "1 3 4", "1 3 4",
        "1 4", "1 2 3 4", "1 2 3 4 5", "1 3 4 5", "1 3 4 5", "1 3 4 5",
        "1", "1 2 3", "1 2 3 5", "1 2 3 4 5", "1 3 4 5", "1 2 3 4 5",
        "1", "1 3", "1 3 5", "1 3 5", "1 2 3 4 5", "1 3 5",
        "1", "1 2 3", "1 2 3 5", "1 2 3 4 5", "1 3 4 5", "1 2 3 4 5");
  }

  @Test
  void notExistsComparesNumbersOfAnyTwoTypesAsEqualDoes() {
    assertPairs("SELECT a.id FROM a WHERE NOT EXISTS (SELECT 1 FROM t WHERE t.{x} = a.{y}) ORDER BY a.id",
        "", "2 3", "2 3 5", "2 3 4 5", "2 3 4 5", "2 3 4 5",
        "2 3", "", "5", "2 5", "2 5", "2 5",
        "2 3 5", "5", "", "2", "2", "2",
        "2 3 4 5", "4 5", "4", "", "2", "",
        "2 3 4 5", "2 4 5", "2 4", "2 4", "", "2 4",
        "2 3 4 5", "4 5", "4", "", "2", "");
  }

  @Test
  void inComparesNumbersOfAnyTwoTypesAsEqualDoes() {
    assertPairs("SELECT a.id FROM a WHERE a.{y} IN (SELECT t.{x} FROM t) ORDER BY a.id",
        "1 2 3 4 5", "1 4 5", "1 4", "1", "1", "1",
        "1 4 5", "1 2 3 4 5", "1 2 3 4", "1 3 4", "1 3 4", "1 3 4",
        "1 4", "1 2 3 4", "1 2 3 4 5", "1 3 4 5", "1 3 4 5", "1 3 4 5",
        "1", "1 2 3", "1 2 3 5", "1 2 3 4 5", "1 3 4 5", "1 2 3 4 5",
        "1", "1 3", "1 3 5", "1 3 5", "1 2 3 4 5", "1 3 5",
        "1", "1 2 3", "1 2 3 5", "1 2 3 4 5", "1 3 4 5", "1 2 3 4 5");
  }

  @Test
  void aJoinComparesNumbersOfAnyTwoTypesAsEqualDoes() {
    assertPairs("SELECT a.id, t.id FROM a, t WHERE t.{x} = a.{y} ORDER BY a.id, t.id",
        "1|1 2|2 3|3 4|4 5|5", "1|1 4|4 5|5", "1|1 4|4", "1|1", "1|1", "1|1",
        "1|1 4|4 5|5", "1|1 2|2 3|3 4|4 5|5", "1|1 2|2 3|3 4|4", "1|1 3|3 4|2", "1|1 3|3 4|3", "1|1 3|3 4|2",
        "1|1 4|4", "1|1 2|2 3|3 4|4", "1|1 2|2 3|3 4|4 5|5", "1|1 3|3 4|2 5|5", "1|1 3|3 4|3 5|5", "1|1 3|3 4|2 5|5",
        "1|1", "1|1 2|4 3|3", "1|1 2|4 3|3 5|5", "1|1 2|2 3|3 4|4 5|5", "1|1 3|3 4|3 5|5", "1|1 2|2 3|3 4|4 5|5",
        "1|1", "1|1 3|3 3|4", "1|1 3|3 3|4 5|5", "1|1 3|3 3|4 5|5", "1|1 2|2 3|3 3|4 4|3 4|4 5|5", "1|1 3|3 3|4 5|5",
        "1|1", "1|1 2|4 3|3", "1|1 2|4 3|3 5|5", "1|1 2|2 3|3 4|4 5|5", "1|1 3|3 4|3 5|5", "1|1 2|2 3|3 4|4 5|5");
  }
}
