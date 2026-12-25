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

  /** Fork issue #927: a name that no type has fails a catalog query, as the cast of PostgreSQL does. */
  @Test
  void aRegtypeOfNoTypeFailsACatalogQuery() throws Exception {
    try (final Connection arcade = arcade("")) {
      execute(arcade, "CREATE TYPE mood AS ENUM ('sad')");
      final String byType = "SELECT typname FROM pg_catalog.pg_type WHERE oid = ";
      for (final String unknown : new String[] { "'nosuch'", "'public.nosuch'", "'nosuch[]'" })
        assertThatThrownBy(() -> column(arcade, byType + unknown + "::regtype")).as(unknown).isInstanceOf(SQLException.class)
            .hasFieldOrPropertyWithValue("SQLState", "42704");
      assertThat(column(arcade, byType + "to_regtype('nosuch')")).isEmpty();
      assertThat(column(arcade, byType + "'int4'::regtype")).containsExactly("int4");
      assertThat(column(arcade, byType + "'mood'::regtype")).containsExactly("mood");
      execute(arcade, "CREATE TABLE t (a int)");
      execute(arcade, "CREATE VIEW v AS SELECT a FROM t");
      assertThat(column(arcade, "SELECT relname FROM pg_catalog.pg_class WHERE reltype = 'v'::regtype")).containsExactly("v");
      // types of PostgreSQL that this server has no rows for are no error
      for (final String known : new String[] { "'point'", "'money[]'", "'bit varying(3)'", "'-'", "'mood[]'", "'t[]'", "'v[]'",
          "'pg_class'", "'nchar varying'" })
        assertThat(column(arcade, byType + known + "::regtype")).as(known).isEmpty();
    }
  }

  /** An enum type and a view follow the search_path and the quoting of a name as a table does (fork issues #867 and #927). */
  @Test
  void aRegtypeOfAnEnumOrAViewFollowsThePathAndTheQuotes() throws Exception {
    try (final Connection arcade = arcade("")) {
      execute(arcade, "CREATE TYPE mood AS ENUM ('sad')");
      execute(arcade, "CREATE TABLE t (a int)");
      execute(arcade, "CREATE VIEW v AS SELECT a FROM t");
      final String ofEnum = "SELECT typname FROM pg_catalog.pg_type WHERE oid = ";
      final String ofView = "SELECT relname FROM pg_catalog.pg_class WHERE reltype = ";
      assertThat(column(arcade, ofEnum + "'MOOD'::regtype")).containsExactly("mood");
      assertThat(column(arcade, ofEnum + "'\"mood\"'::regtype")).containsExactly("mood");
      assertThat(column(arcade, ofView + "'V'::regtype")).containsExactly("v");
      for (final String other : new String[] { "'\"Mood\"'", "'\"V\"'", "'\"Mood\"[]'" })
        assertUndefined(arcade, ofEnum + other + "::regtype");
      // in quotes an SQL spelling names no type
      assertUndefined(arcade, "SELECT '\"integer\"'::regtype");

      execute(arcade, "SET search_path TO ''");
      for (final String bare : new String[] { "'mood'", "'v'", "'mood[]'", "'\"mood\"'" })
        assertUndefined(arcade, ofEnum + bare + "::regtype");
      assertThat(column(arcade, ofEnum + "to_regtype('mood')")).isEmpty();
      assertThat(column(arcade, ofView + "to_regtype('v')")).isEmpty();
      assertThat(column(arcade, ofEnum + "'public.mood'::regtype")).containsExactly("mood");
      assertThat(column(arcade, ofView + "'public.v'::regtype")).containsExactly("v");
      assertThat(column(arcade, ofEnum + "'public.mood[]'::regtype")).isEmpty();
    }
  }

  private static void assertUndefined(final Connection connection, final String sql) {
    assertThatThrownBy(() -> column(connection, sql)).as(sql).isInstanceOf(SQLException.class)
        .hasFieldOrPropertyWithValue("SQLState", "42704");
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
