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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The names of relations and types over the PostgreSQL protocol; the answers are those of PostgreSQL 18. */
class PostgreSQLObjectNameParameterTest extends PostgreSQLSideBySideTestBase {

  /** Fork issue #926: a {@code regclass} parameter is printed for the {@code search_path} of the session, and read with it. */
  @Test
  void aRegclassParameterFollowsTheSearchPath() throws Exception {
    try (final Connection arcade = arcade("")) {
      execute(arcade, "CREATE TABLE t (a int)");
      final String oid = column(arcade, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 't'").get(0);
      assertThat(printed(arcade, "t")).isEqualTo("t");
      assertThat(printed(arcade, oid)).isEqualTo("t");
      execute(arcade, "SET search_path TO ''");
      assertThat(printed(arcade, oid)).isEqualTo("public.t");
      assertThat(printed(arcade, "public.t")).isEqualTo("public.t");
      assertThat(printed(arcade, "0")).isEqualTo("-");
      assertThatThrownBy(() -> printed(arcade, "t")).isInstanceOf(SQLException.class)
          .hasFieldOrPropertyWithValue("SQLState", "42P01");
    }
  }

  private static void execute(final Connection connection, final String sql) throws SQLException {
    try (final Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String printed(final Connection connection, final String sent) throws SQLException {
    final PGobject value = new PGobject();
    value.setType("regclass");
    value.setValue(sent);
    try (final PreparedStatement statement = connection.prepareStatement("SELECT ?::text")) {
      statement.setObject(1, value);
      try (final ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getString(1);
      }
    }
  }

  private static List<String> column(final Connection connection, final String sql) throws SQLException {
    final List<String> values = new ArrayList<>();
    try (final Statement statement = connection.createStatement(); final ResultSet rows = statement.executeQuery(sql)) {
      while (rows.next())
        values.add(rows.getString(1));
    }
    return values;
  }
}
