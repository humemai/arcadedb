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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The name of a function in {@code FROM} that returns one value stands for that value, where the name of any other relation is a row
 * (fork issue #852). Each expected value is what PostgreSQL 18 answers.
 */
class FunctionScalarNameTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, x jsonb, a int[], name text)").close();
    database.command("postgresql", "INSERT INTO t VALUES (1, '[{\"k\":\"b\"},{\"k\":\"a\"}]', '{3,1}', 'abc'), (2, '[\"p\"]', '{5}', 'a%c')")
        .close();
  }

  @Test
  void theNameIsTheElementOfAnArray() {
    assertThat(rows("SELECT id, elem->>'k' AS k FROM t, jsonb_array_elements(x) AS elem WHERE elem->>'k' = 'a'")).containsExactly("1|a");
    assertThat(rows("SELECT id, elem FROM t, jsonb_array_elements_text(x) AS elem WHERE id = 2")).containsExactly("2|p");
    assertThat(rows("SELECT id, e FROM t CROSS JOIN LATERAL unnest(a) AS e ORDER BY id, e")).containsExactly("1|1", "1|3", "2|5");
    assertThat(rows("SELECT e.id, jsonb_array_elements FROM t e, jsonb_array_elements(x) WHERE id = 2")).containsExactly("2|\"p\"");
    assertThat(rows("SELECT k FROM jsonb_object_keys('{\"a\": 1, \"b\": 2}') AS k ORDER BY k")).containsExactly("a", "b");
  }

  @Test
  void theColumnTakesTheNameThatTheStatementWrote() {
    try (final ResultSet result = database.query("postgresql", "SELECT elem FROM jsonb_array_elements('[7]') AS elem")) {
      assertThat(result.next().getPropertyNames()).containsExactly("elem");
    }
    try (final ResultSet result = database.query("postgresql", "SELECT * FROM jsonb_array_elements('[7]') AS elem")) {
      assertThat(result.next().getPropertyNames()).containsExactly("value");
    }
  }

  @Test
  void aNameWithAColumnListIsTheValueToo() {
    assertThat(rows("SELECT u FROM unnest(ARRAY[1, 2]) AS u(v)")).containsExactly("1", "2");
    assertThat(rows("SELECT g + 1 FROM generate_series(1, 2) AS g(n)")).containsExactly("2", "3");
  }

  /** These four took the row: {@code to_jsonb(elem)} was {@code {"value": 1}}. */
  @Test
  void aJsonFunctionTakesTheValueAndNotARow() {
    assertThat(rows("SELECT to_jsonb(elem) FROM jsonb_array_elements('[1]') AS elem")).containsExactly("1");
    assertThat(rows("SELECT to_json(elem) FROM jsonb_array_elements_text('[\"p\"]') AS elem")).containsExactly("\"p\"");
    assertThat(rows("SELECT jsonb_agg(elem) FROM jsonb_array_elements('[1, {\"k\": 2}]') AS elem")).containsExactly("[1, {\"k\": 2}]");
    assertThat(rows("SELECT json_agg(elem) FROM jsonb_array_elements('[1, 2]') AS elem")).containsExactly("[1, 2]");
    assertState("SELECT row_to_json(elem) FROM jsonb_array_elements('[1]') AS elem", "42883");
  }

  @Test
  void groupsAndOrdersReadTheValue() {
    assertThat(rows("SELECT count(elem), elem FROM t, jsonb_array_elements_text(x) AS elem GROUP BY elem ORDER BY elem DESC LIMIT 1"))
        .containsExactly("1|{\"k\": \"b\"}");
    assertThat(rows("SELECT elem, row_number() OVER (ORDER BY elem) FROM unnest(ARRAY[4, 3]) AS elem ORDER BY elem"))
        .containsExactly("3|1", "4|2");
    assertThat(rows("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM jsonb_array_elements(x) AS e WHERE e->>'k' = 'a')"))
        .containsExactly("1");
    assertThat(rows("SELECT id, (SELECT max(e) FROM unnest(a) AS e) FROM t ORDER BY id")).containsExactly("1|3", "2|5");
  }

  /** PostgreSQL looks for a column in every query around before it reads a relation name. */
  @Test
  void aColumnOfThatNameComesFirst() {
    assertThat(rows("SELECT name FROM t, jsonb_array_elements(x) AS name WHERE id = 2")).containsExactly("a%c");
    assertThat(rows("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM jsonb_array_elements_text(x) AS name WHERE name = 'abc')"))
        .containsExactly("1");
    // and a relation of the inner query before one of the outer
    assertThat(rows("SELECT e, (SELECT sum(e) FROM unnest(ARRAY[10, 20]) AS e) FROM unnest(ARRAY[1]) AS e")).containsExactly("1|30");
    assertThat(rows("SELECT e, (SELECT e + n FROM generate_series(5, 5) AS n) FROM unnest(ARRAY[1]) AS e")).containsExactly("1|6");
  }

  @Test
  void anyOtherRelationNameIsStillARow() {
    assertState("SELECT t FROM t", "0A000");
    assertState("SELECT e FROM jsonb_array_elements('[1]') WITH ORDINALITY AS e", "0A000");
    assertState("SELECT s FROM (SELECT 1 AS a) AS s", "0A000");
  }

  private List<String> rows(final String sql) {
    return Answers.rows(database, sql);
  }

  private void assertState(final String sql, final String state) {
    Answers.assertRefused(database, sql, state, "");
  }
}
