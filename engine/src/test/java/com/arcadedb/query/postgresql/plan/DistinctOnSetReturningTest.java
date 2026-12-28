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

/**
 * {@code DISTINCT ON} beside a set-returning function in the select list (fork issue #554): when {@code ORDER BY} and
 * {@code DISTINCT ON} name no call, PostgreSQL keeps one row for each key and then expands the call over it. The rows below are
 * the answers of PostgreSQL 18, from {@code tsrf.sql} and {@code join.sql} of its regression files and the cases beside them.
 */
class DistinctOnSetReturningTest extends TestHelper {
  private static final String T = "FROM (VALUES (3, 2), (3,1), (1,1), (1,4), (5,3), (5,1)) AS t(a, b)";

  private List<String> rows(final String sql) {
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
    return rows;
  }

  @Test
  void theRowsAreKeptBeforeTheCallIsExpanded() {
    assertThat(rows("SELECT DISTINCT ON (a) a, b, generate_series(1,3) g " + T + " ORDER BY a, b DESC"))
        .containsExactly("1,4,1", "1,4,2", "1,4,3", "3,2,1", "3,2,2", "3,2,3", "5,3,1", "5,3,2", "5,3,3");
  }

  @Test
  void aKeyThatNamesTheCallExpandsItFirst() {
    assertThat(rows("SELECT DISTINCT ON (a) a, b, generate_series(1,3) g " + T + " ORDER BY a, b DESC, g DESC"))
        .containsExactly("1,4,3", "3,2,3", "5,3,3");
    // without ORDER BY the call is part of the order of PostgreSQL, so the first value of it is kept
    assertThat(rows("SELECT DISTINCT ON (a) a, b, generate_series(1,3) g " + T)).containsExactly("1,1,1", "3,2,1", "5,3,1");
    assertThat(rows("SELECT DISTINCT ON (g) a, generate_series(1,2) g FROM (VALUES (1),(2)) t(a) ORDER BY g, a DESC"))
        .containsExactly("2,1", "2,2");
  }

  @Test
  void aKeyThatNamesTheCallByItsDefaultName() {
    assertThat(rows("SELECT DISTINCT ON (a) a, generate_series(1,3) " + T + " ORDER BY a, generate_series DESC"))
        .containsExactly("1,3", "3,3", "5,3");
  }

  @Test
  void limitAndOffsetCountTheExpandedRows() {
    assertThat(rows("SELECT DISTINCT ON (a) a, b, generate_series(1,3) g " + T + " ORDER BY a, b DESC LIMIT 4 OFFSET 2"))
        .containsExactly("1,4,3", "3,2,1", "3,2,2", "3,2,3");
  }

  @Test
  void aNumberOfTheSelectListAndAColumnAfterTheCall() {
    assertThat(rows("SELECT DISTINCT ON (a) a, generate_series(1,3) AS g, b FROM (VALUES (3, 2), (3,1), (1,1)) AS t(a, b)"
        + " ORDER BY 1, 3 DESC")).containsExactly("1,1,1", "1,2,1", "1,3,1", "3,1,2", "3,2,2", "3,3,2");
    assertThat(rows("SELECT DISTINCT ON (1) a, generate_series(1,2) FROM (VALUES (3, 2), (3,1), (1,1)) AS t(a, b) ORDER BY 1, b"))
        .containsExactly("1,1", "1,2", "3,1", "3,2");
  }

  @Test
  void aSubqueryOfAJoin() {
    database.command("postgresql", "CREATE TABLE b (id int)");
    database.command("postgresql", "CREATE TABLE d (a int, x int)");
    database.command("postgresql", "INSERT INTO b VALUES (1), (1), (2)");
    database.command("postgresql", "INSERT INTO d VALUES (1, 10), (2, 20), (3, 30)");
    assertThat(rows("SELECT d.* FROM d LEFT JOIN (SELECT DISTINCT ON (id) id, generate_series(1, 2) AS g FROM b ORDER BY id) s"
        + " ON d.a = s.id ORDER BY 1, 2")).containsExactly("1,10", "1,10", "2,20", "2,20", "3,30");
  }

  @Test
  void plainDistinctAndLimitStayAsTheyWere() {
    assertThat(rows("SELECT DISTINCT a, generate_series(1,2) g FROM (VALUES (1),(1)) t(a) ORDER BY g")).containsExactly("1,1", "1,2");
    assertThat(rows("SELECT a, generate_series(1,3) g FROM (VALUES (1),(2)) t(a) ORDER BY g DESC, a LIMIT 3"))
        .containsExactly("1,3", "2,3", "1,2");
    assertThat(rows("SELECT a, generate_series(1,3) g FROM (VALUES (1),(2)) t(a) LIMIT 4 OFFSET 1"))
        .containsExactly("1,2", "1,3", "2,1", "2,2");
  }
}
