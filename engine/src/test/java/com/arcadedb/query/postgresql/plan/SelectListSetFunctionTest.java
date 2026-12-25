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
import com.arcadedb.query.postgresql.Answers;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A function that returns rows in a select list (fork issue #489): {@code generate_series}, {@code jsonb_array_elements},
 * {@code jsonb_array_elements_text} and {@code jsonb_object_keys}, read as the same function in {@code FROM}. The answers are the
 * ones PostgreSQL 18.7 gave for the same tables.
 */
class SelectListSetFunctionTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String sql : List.of("CREATE TABLE docs (id int PRIMARY KEY, meta jsonb, n int)",
        "INSERT INTO docs VALUES (1, '{\"aliases\": [\"a\", \"b\"], \"k\": 1, \"z\": 2}', 2), (2, '{\"aliases\": [], \"k\": 3}', 3),"
            + " (3, NULL, NULL), (4, '{\"aliases\": [\"c\"]}', 1)",
        "CREATE TABLE t (id int PRIMARY KEY, v int)"))
      rows(sql);
  }

  private List<List<String>> rows(final String sql) {
    final List<List<String>> rows = new ArrayList<>();
    try (final ResultSet resultSet = Answers.typed(database.command("postgresql", sql))) {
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

  @Test
  void aSetReturningFunctionInASelectListAnswersAsPostgreSQLDoes() {
    assertThat(rows("SELECT generate_series(1, 3)"))
        .containsExactly(row("1"), row("2"), row("3"));
    assertThat(rows("SELECT generate_series(1, 3) AS g, 'a' AS c"))
        .containsExactly(row("1", "a"), row("2", "a"), row("3", "a"));
    assertThat(rows("SELECT id, generate_series(1, n) AS g FROM docs ORDER BY id, g"))
        .containsExactly(row("1", "1"), row("1", "2"), row("2", "1"), row("2", "2"), row("2", "3"), row("4", "1"));
    assertThat(rows("SELECT generate_series(1, 10, 4)"))
        .containsExactly(row("1"), row("5"), row("9"));
    assertThat(rows("SELECT generate_series(3, 1, -1)"))
        .containsExactly(row("3"), row("2"), row("1"));
    assertThat(rows("SELECT generate_series(1, NULL)"))
        .isEmpty();
    assertThat(rows("SELECT DISTINCT jsonb_object_keys(meta) AS key FROM docs ORDER BY key"))
        .containsExactly(row("aliases"), row("k"), row("z"));
    assertThat(rows("SELECT id, jsonb_array_elements_text(meta->'aliases') AS alias FROM docs ORDER BY id, alias"))
        .containsExactly(row("1", "a"), row("1", "b"), row("4", "c"));
    assertThat(rows("SELECT id, jsonb_array_elements(meta->'aliases') AS alias FROM docs ORDER BY id"))
        .containsExactly(row("1", "\"a\""), row("1", "\"b\""), row("4", "\"c\""));
    assertThat(rows("SELECT jsonb_array_elements_text(meta->'aliases') FROM docs WHERE id = 1 ORDER BY 1"))
        .containsExactly(row("a"), row("b"));
    assertThat(rows("SELECT jsonb_object_keys(meta) FROM docs WHERE id = 1 ORDER BY 1"))
        .containsExactly(row("aliases"), row("k"), row("z"));
    assertThat(rows("SELECT count(*) FROM (SELECT id, generate_series(1, 3) FROM docs) s"))
        .containsExactly(row("12"));
    assertThat(rows("SELECT id * 10 AS x, generate_series(1, 2) AS g FROM docs WHERE id < 3 ORDER BY x, g"))
        .containsExactly(row("10", "1"), row("10", "2"), row("20", "1"), row("20", "2"));
    assertThat(rows("SELECT generate_series(1, 3) AS g ORDER BY g DESC"))
        .containsExactly(row("3"), row("2"), row("1"));
    assertThat(rows("SELECT generate_series(1, 5) AS g LIMIT 2"))
        .containsExactly(row("1"), row("2"));
    assertThat(rows("SELECT sum(g) FROM (SELECT generate_series(1, 4) AS g) s"))
        .containsExactly(row("10"));  }

  @Test
  void anInsertSelectFillsATableFromTheRows() {
    rows("INSERT INTO t SELECT generate_series(1, 3), 7");
    assertThat(rows("SELECT id, v FROM t ORDER BY id")).containsExactly(row("1", "7"), row("2", "7"), row("3", "7"));
  }

  @Test
  void twoFunctionsThatReturnRowsInOneSelectListSayWhatToWrite() {
    assertThatThrownBy(() -> rows("SELECT generate_series(1, 3), generate_series(1, 2)")).hasMessageContaining("write one of them in FROM");
    assertThatThrownBy(() -> rows("SELECT generate_series(1, 3), unnest(ARRAY[1, 2])")).hasMessageContaining("in FROM");
  }

  /** Fork issue #554: PostgreSQL refuses a function that returns rows in a VALUES list (0A000), the list is not a select list. */
  @Test
  void aValuesListRefusesAFunctionThatReturnsRows() {
    assertThatThrownBy(() -> rows("VALUES(1, generate_series(1,2))")).hasMessageContaining("VALUES")
        .hasMessageContaining("set-returning");
    assertThatThrownBy(() -> rows("VALUES (1 + generate_series(1,2))")).hasMessageContaining("set-returning");
    assertThatThrownBy(() -> rows("VALUES (1), (unnest(ARRAY[1, 2]))")).hasMessageContaining("set-returning");
    assertThat(rows("VALUES (1, 2), (3, 4)")).containsExactly(row("1", "2"), row("3", "4"));
    assertThat(rows("SELECT * FROM (VALUES (1), (2)) AS v(x), generate_series(1, 2) AS g ORDER BY x, g")).hasSize(4);
  }
}
