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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code nextval}, {@code setval} and {@code pg_get_serial_sequence} of the sequence behind a {@code serial} or identity column
 * (fork issue #477). Each answer in the sequence of statements below is the one PostgreSQL 18.7 gave for the same statements in the
 * same order.
 */
class SequenceFunctionTest extends TestHelper {
  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(String.join("|", cells));
      }
    }
    return rows;
  }

  private void assertState(final String sql, final String sqlState, final String message) {
    assertThatThrownBy(() -> rows(sql)).as(sql).isInstanceOfSatisfying(RuntimeException.class, e -> {
      assertThat(e.getMessage()).contains(message);
      try {
        assertThat(e.getClass().getMethod("getSqlState").invoke(e)).as(String.valueOf(e.getMessage())).isEqualTo(sqlState);
      } catch (final ReflectiveOperationException noState) {
        throw new AssertionError("no SQLSTATE on " + e, noState);
      }
    });
  }

  @Test
  void aSerialColumnsSequenceIsReadAndSet() {
    rows("CREATE TABLE users (id bigserial PRIMARY KEY, name text NOT NULL)");
    rows("CREATE TABLE ident (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v int)");

    assertThat(rows("SELECT nextval('users_id_seq')")).containsExactly("1");
    assertThat(rows("SELECT nextval('users_id_seq'::regclass)")).containsExactly("2");
    assertThat(rows("INSERT INTO users (name) VALUES ('a') RETURNING id")).containsExactly("3");
    assertThat(rows("SELECT pg_get_serial_sequence('users', 'id')")).containsExactly("public.users_id_seq");
    assertThat(rows("SELECT pg_get_serial_sequence('users', 'name') IS NULL")).containsExactly("true");
    assertThat(rows("SELECT setval('users_id_seq', 10)")).containsExactly("10");
    assertThat(rows("INSERT INTO users (name) VALUES ('b') RETURNING id")).containsExactly("11");
    assertThat(rows("SELECT setval('users_id_seq', 20, false)")).containsExactly("20");
    assertThat(rows("INSERT INTO users (name) VALUES ('c') RETURNING id")).containsExactly("20");

    // the habitual repair after rows were loaded with chosen ids
    rows("INSERT INTO users (id, name) VALUES (100, 'x')");
    assertThat(rows("SELECT setval(pg_get_serial_sequence('users', 'id'), (SELECT coalesce(max(id), 1) FROM users))"))
        .containsExactly("100");
    assertThat(rows("INSERT INTO users (name) VALUES ('d') RETURNING id")).containsExactly("101");

    assertThat(rows("SELECT nextval('ident_id_seq')")).containsExactly("1");
    assertThat(rows("SELECT pg_get_serial_sequence('ident', 'id')")).containsExactly("public.ident_id_seq");
    assertThat(rows("SELECT nextval(NULL)")).containsExactly("null");
    // a call is made for every row and every time, never folded
    assertThat(rows("SELECT setval('users_id_seq', 5, true), setval('users_id_seq', 6, true)")).containsExactly("5|6");
    assertThat(rows("SELECT id FROM (SELECT nextval('users_id_seq') AS id UNION ALL SELECT nextval('users_id_seq')) s ORDER BY id"))
        .containsExactly("7", "8");
  }

  @Test
  void theErrorsAreThoseOfPostgreSQL() {
    rows("CREATE TABLE users (id bigserial PRIMARY KEY, name text NOT NULL)");

    assertState("SELECT nextval('nosuch')", "42P01", "relation \"nosuch\" does not exist");
    assertState("SELECT nextval('users')", "42809", "cannot open relation \"users\"");
    assertState("SELECT setval('users_id_seq', 0)", "22003",
        "setval: value 0 is out of bounds for sequence \"users_id_seq\" (1..9223372036854775807)");
    assertState("SELECT pg_get_serial_sequence('users', 'nope')", "42703", "column \"nope\" of relation \"users\" does not exist");
    assertState("SELECT pg_get_serial_sequence('nosuch', 'id')", "42P01", "relation \"nosuch\" does not exist");
  }
}
