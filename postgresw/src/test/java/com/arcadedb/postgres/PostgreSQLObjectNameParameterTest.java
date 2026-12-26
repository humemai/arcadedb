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

import java.sql.DriverManager;
import java.util.Properties;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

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
      for (final String known : new String[] { "'point'", "'money[]'", "'bit varying(3)'", "'-'", "'pg_class'" })
        assertThat(column(arcade, byType + known + "::regtype")).as(known).isEmpty();
      // the array types of the types of the schema (fork issue #952)
      for (final String own : new String[] { "mood", "t", "v" })
        assertThat(column(arcade, byType + "'" + own + "[]'::regtype")).as(own).containsExactly("_" + own);
    }
  }

  /**
   * The spellings of a type name (fork issue #927): the name, then what {@code SELECT typname FROM pg_type WHERE oid = name::regtype}
   * answers with public on the search_path and with an empty one, "" for no row and else a SQLSTATE. The answers are those of
   * PostgreSQL 18 with pgvector, but for these. No row where pg_type here has none: the row type of pg_class, point, a domain of
   * information_schema. A name that is not quoted finds a type in another case, as the
   * language does. No row and no error for information_schema.nosuch, and where the parser of the language reads no type name.
   */
  private static final String[][] SPELLINGS = {
      { "\"pg_catalog\".\"point\"", "", "" },
      { "pg_catalog.\"point\"", "", "" },
      { "pg_catalog.point", "", "" },
      { "point", "", "" },
      { "nosuch", "42704", "42704" },
      { "nosuch[]", "42704", "42704" },
      { "Person[]", "_Person", "42704" },
      { "\"Person\"[]", "_Person", "42704" },
      { "\"Person\"", "Person", "42704" },
      { "person", "Person", "42704" },
      { "mood", "mood", "42704" },
      { "\"Mood\"", "Mood", "42704" },
      { "MOOD", "mood", "42704" },
      { "mood[]", "_mood", "42704" },
      { "mood[][]", "_mood", "42704" },
      { "mood []", "_mood", "42704" },
      { "mood[3]", "_mood", "42704" },
      { "mood ARRAY", "_mood", "42704" },
      { "\"mood\"", "mood", "42704" },
      { "public.mood", "mood", "mood" },
      { "public.\"Mood\"", "Mood", "Mood" },
      { "public.mood[]", "_mood", "_mood" },
      { "nosuchschema.mood", "3F000", "3F000" },
      { "pg_catalog.v", "42704", "42704" },
      { "v", "v", "42704" },
      { "public.v", "v", "v" },
      { "V", "v", "42704" },
      { "\"V\"", "42704", "42704" },
      { "public.vector", "vector", "vector" },
      { "public.vector(3)", "vector", "vector" },
      { "public.vector[]", "", "" },
      { "vector(3)", "vector", "42704" },
      { "pg_catalog.vector", "42704", "42704" },
      { "information_schema.sql_identifier", "", "" },
      { "information_schema.yes_or_no", "", "" },
      { "sql_identifier", "42704", "42704" },
      { "information_schema.nosuch", "", "" },
      { "integer ARRAY", "_int4", "_int4" },
      { "text array[3]", "_text", "_text" },
      { "text[]", "_text", "_text" },
      { "\"float\"", "42704", "42704" },
      { "\"dec\"", "42704", "42704" },
      { "\"char varying\"", "42704", "42704" },
      { "\"integer\"", "42704", "42704" },
      { "\"INT4\"", "42704", "42704" },
      { "\"int4\"", "int4", "int4" },
      { "_integer", "42704", "42704" },
      { "_boolean", "42704", "42704" },
      { "_int4", "_int4", "_int4" },
      { "_point", "", "" },
      { "_int4[]", "42704", "42704" },
      { "int4[]", "_int4", "_int4" },
      { "int4[][]", "_int4", "_int4" },
      { "integer []", "_int4", "_int4" },
      { "varchar(10)", "varchar", "varchar" },
      { "character varying(10)[]", "_varchar", "_varchar" },
      { "numeric(10,2)", "numeric", "numeric" },
      { "float(53)", "float8", "float8" },
      { "double precision", "float8", "float8" },
      { "timestamp(3) with time zone", "timestamptz", "timestamptz" },
      { "interval day to second", "interval", "interval" },
      { "\"char\"", "char", "char" },
      { "char", "bpchar", "bpchar" },
      { "national character varying", "varchar", "varchar" },
      { "nchar", "bpchar", "bpchar" },
      { "bit varying", "", "" },
      { "pg_class", "", "" },
      { "pg_catalog.pg_class", "", "" },
      { "pg_catalog.integer", "42704", "42704" },
      { "pg_catalog.int4", "int4", "int4" },
      { "public.int4", "42704", "42704" },
      { "public.boolean", "42704", "42704" },
      { "BOOLEAN", "bool", "bool" },
      { "int4 int4", "", "" },
      { "int4)", "", "" },
      { "(int4", "", "" },
      { "bit", "bit", "bit" },
      { "bit[]", "_bit", "_bit" },
      { "bit(3)", "bit", "bit" },
      { "\"bit\"", "bit", "bit" },
      { "_bit", "_bit", "_bit" },
      { "float(99999999999)", "", "" },
      { "int4) --", "", "" },
      { "int4); --", "", "" },
      { "int4) LIMIT 1 --", "", "" },
      { "int4;", "", "" },
      { "int4 --", "int4", "int4" },
      { "int4 /* x */", "int4", "int4" },
      { "nchar varying", "varchar", "varchar" },
      { "national char", "bpchar", "bpchar" },
  };

  @Test
  void aRegtypeReadsEverySpellingOfATypeName() throws Exception {
    try (final Connection arcade = arcade("")) {
      execute(arcade, "CREATE TYPE mood AS ENUM ('b')");
      execute(arcade, "CREATE TYPE \"Mood\" AS ENUM ('a')");
      execute(arcade, "CREATE TABLE \"Person\" (a int)");
      execute(arcade, "CREATE VIEW v AS SELECT a FROM \"Person\"");
      final SoftAssertions softly = new SoftAssertions();
      for (int path = 1; path <= 2; path++) {
        for (final String[] spelling : SPELLINGS)
          softly.assertThat(answer(arcade, spelling[0])).as("%s, search_path %d", spelling[0], path).isEqualTo(spelling[path]);
        execute(arcade, "SET search_path TO ''");
      }
      softly.assertAll();
    }
  }

  /** Every name that a type of the protocol is found by resolves, as a scalar and as an array (fork issue #927). */
  @Test
  void everyNameOfATypeOfTheProtocolResolves() throws Exception {
    final Map<String, PostgresType> names = new LinkedHashMap<>();
    for (final PostgresType type : PostgresType.values())
      names.put(type.typeName, type);
    for (final String spelling : new String[] { "smallint", "integer", "int", "bigint", "real", "double precision", "boolean",
        "character varying", "character", "decimal", "timestamp without time zone", "timestamp with time zone",
        "time without time zone", "time with time zone" })
      names.put(spelling, PostgresType.byName(spelling));
    try (final Connection arcade = arcade("")) {
      final SoftAssertions softly = new SoftAssertions();
      names.forEach((name, type) -> {
        // in quotes "char" is the type of one byte, and unquoted it is character(1), as in PostgreSQL
        final String written = type == PostgresType.CHAR ? "\"char\"" : name;
        softly.assertThat(answer(arcade, written)).as(written).isEqualTo(type.typeName);
        final PostgresType array = PostgresType.byCode(type.arrayCode);
        if (!type.isArrayType())
          softly.assertThat(answer(arcade, written + "[]")).as(written + "[]").isEqualTo(array == null ? "" : array.typeName);
      });
      softly.assertThat(answer(arcade, "char")).isEqualTo("bpchar");
      softly.assertAll();
    }
  }

  /** A connection of the default language is answered as before fork issue #927: a name that no type has is no row, not an error. */
  @Test
  void aConnectionOfTheDefaultLanguageHasNoErrorForARegtype() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("sslmode", "disable");
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties)) {
      execute(connection, "CREATE DOCUMENT TYPE Person");
      for (final String[] spelling : SPELLINGS)
        assertThat(answer(connection, spelling[0])).as(spelling[0]).doesNotMatch("[0-9A-Z]{5}");
      assertThat(answer(connection, "Person")).isEqualTo("Person");
      assertThat(answer(connection, "int4")).isEqualTo("int4");
      assertThat(answer(connection, "Person[]")).isEmpty();
    }
  }

  private static String answer(final Connection connection, final String typeName) {
    try {
      final List<String> names = column(connection,
          "SELECT typname FROM pg_catalog.pg_type WHERE oid = '" + typeName.replace("'", "''") + "'::regtype");
      return names.isEmpty() ? "" : String.join(",", names);
    } catch (final SQLException e) {
      return e.getSQLState();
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
