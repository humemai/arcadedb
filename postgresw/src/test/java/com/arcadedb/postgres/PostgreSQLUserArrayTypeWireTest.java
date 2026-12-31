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

import com.arcadedb.GlobalConfiguration;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The array types of the types that a user makes (fork issue #952), as PostgreSQL 18 shows them. */
class PostgreSQLUserArrayTypeWireTest extends PostgresWireProtocolTestBase {

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Test
  void anEnumATableAndAViewEachHaveAnArrayType() throws Exception {
    try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TYPE e AS ENUM ('a')");
      statement.execute("CREATE TABLE t (x int)");
      statement.execute("CREATE VIEW v AS SELECT x FROM t");

      assertThat(rows(statement, "SELECT t.typname, t.typtype, t.typcategory, t.typlen, t.typalign, t.typstorage, t.typinput,"
          + " t.typarray FROM pg_type t JOIN pg_type el ON el.typarray = t.oid AND t.typelem = el.oid"
          + " WHERE el.typname IN ('e', 't', 'v') ORDER BY t.typname")).containsExactly("_e b A -1 i x array_in 0",
          "_t b A -1 d x array_in 0", "_v b A -1 d x array_in 0");
      assertThat(rows(statement, "SELECT 'e[]'::regtype, '_e'::regtype, 'public.e[]'::regtype")).containsExactly("e[] e[] e[]");
      assertThat(rows(statement, "SELECT format_type(typarray, -1) FROM pg_type WHERE typname IN ('e', 't', 'v') ORDER BY typname"))
          .containsExactly("e[]", "t[]", "v[]");
      // the types that psql lists with \dT leave the array types out
      assertThat(rows(statement, "SELECT t.typname FROM pg_type t WHERE t.typname IN ('e', '_e') AND NOT EXISTS (SELECT 1"
          + " FROM pg_type el WHERE el.oid = t.typelem AND el.typarray = t.oid)")).containsExactly("e");
    }
  }

  @Test
  void anArrayTypeTakesANameThatNoTypeHas() throws Exception {
    try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE orders (x int)");
      statement.execute("CREATE TABLE _orders (x int)");
      assertThat(rows(statement, "SELECT a.typname, el.typname FROM pg_type a JOIN pg_type el ON el.typarray = a.oid"
          + " WHERE el.typname IN ('orders', '_orders') ORDER BY el.typname")).containsExactly("___orders _orders", "__orders orders");
      assertThat(rows(statement, "SELECT typname FROM pg_type WHERE oid = 'orders[]'::regtype")).containsExactly("__orders");
      // each array type is found under the name that pg_type lists for it
      assertThat(rows(statement, "SELECT typname FROM pg_type WHERE oid = '__orders'::regtype")).containsExactly("__orders");
      assertThat(rows(statement, "SELECT typname FROM pg_type WHERE oid = '___orders'::regtype")).containsExactly("___orders");
    }
  }

  @Test
  void theSchemaIsWalkedOnceForAThousandArrayParameters() throws Exception {
    try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TYPE mood AS ENUM ('sad', 'ok')");
      final PGobject moods = new PGobject();
      moods.setType("_mood");
      moods.setValue("{ok}");
      final String sql = "SELECT greatest(" + "cardinality(CAST(? AS text[])), ".repeat(999) + "cardinality(CAST(? AS text[])))";
      final AtomicInteger walks = new AtomicInteger();
      PostgresCatalog.TEST_SCHEMA_ARRAY_OIDS_BUILD = walks::incrementAndGet;
      try (final PreparedStatement query = connection.prepareStatement(sql)) {
        for (int i = 1; i <= 1_000; i++)
          query.setObject(i, moods);
        try (final ResultSet rows = query.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isEqualTo(1);
        }
      } finally {
        PostgresCatalog.TEST_SCHEMA_ARRAY_OIDS_BUILD = null;
      }
      assertThat(walks).hasValue(1);
    }
  }

  @Test
  void theArrayTypeNamesAreBuiltOnceForAStatement() throws Exception {
    try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TYPE mood AS ENUM ('sad', 'ok')");
      for (int i = 0; i < 20; i++)
        statement.execute("CREATE TABLE t" + i + " (x int)");
      final AtomicInteger builds = new AtomicInteger();
      PostgresCatalog.TEST_ARRAY_NAMES_BUILD = builds::incrementAndGet;
      try {
        // each row of pg_class asks for the array type under its own name
        assertThat(rows(statement, "SELECT count(('_' || relname)::regtype) FROM pg_class WHERE relname LIKE 't%' AND relkind = 'r'"))
            .containsExactly("20");
      } finally {
        PostgresCatalog.TEST_ARRAY_NAMES_BUILD = null;
      }
      // once as the statement is parsed and once as it runs, not once for each of the 20 rows
      assertThat(builds).hasValue(2);
    }
  }

  /**
   * A client declares the array type once it can find it. The language has no value of that type, so the parameter is one of no
   * type, as it was while the array type was not there, and is read by its context.
   */
  @Test
  void aParameterDeclaredAsAnArrayOfAnEnumIsReadByItsContext() throws Exception {
    try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TYPE mood AS ENUM ('sad', 'ok')");
      statement.execute("CREATE TABLE row_of (x int)");
      final PGobject rowList = new PGobject();
      rowList.setType("_row_of");
      rowList.setValue("{a,b,c}");
      try (final PreparedStatement query = connection.prepareStatement("SELECT cardinality(CAST(? AS text[]))")) {
        query.setObject(1, rowList);
        try (final ResultSet result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getInt(1)).isEqualTo(3);
        }
      }
      final PGobject list = new PGobject();
      list.setType("_mood");
      list.setValue("{sad,ok}");
      try (final PreparedStatement query = connection.prepareStatement("SELECT cardinality(CAST(? AS text[]))")) {
        query.setObject(1, list);
        try (final ResultSet result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getInt(1)).isEqualTo(2);
        }
      }
    }
  }

  private Connection connect() throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  private static List<String> rows(final Statement statement, final String query) throws SQLException {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = statement.executeQuery(query)) {
      while (result.next()) {
        final StringBuilder row = new StringBuilder(result.getString(1));
        for (int i = 2; i <= result.getMetaData().getColumnCount(); i++)
          row.append(' ').append(result.getString(i));
        rows.add(row.toString());
      }
    }
    return rows;
  }
}
