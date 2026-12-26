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
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code oid}, {@code regclass}, {@code regtype}, and {@code regnamespace} on the wire (fork issue #1011): the language answers
 * the numbers that the catalog lists, and types them as PostgreSQL 18 does.
 */
class PostgreSQLObjectIdentifierTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SCHEMA = List.of(//
      "CREATE TABLE author (id serial PRIMARY KEY, name text UNIQUE)", //
      "CREATE TABLE book (id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY, title text)", //
      "CREATE INDEX book_title_idx ON book (title)", //
      "CREATE TYPE mood AS ENUM ('a')", //
      "CREATE VIEW titles AS SELECT title FROM book", //
      "CREATE SEQUENCE s");

  @Test
  void theLanguageAnswersTheNumbersOfTheCatalog() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SCHEMA)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        sameValues(postgres, arcade, "SELECT 'integer'::regtype::oid, 'int4[]'::regtype::oid, 'public'::regnamespace::oid,"
            + " 'pg_catalog'::regnamespace::int, 23::regtype, 2200::regnamespace, (-1)::oid, 5::oid::int");
        sameValues(postgres, arcade, "SELECT 'author'::regclass::oid = 'author'::regclass, pg_typeof(1) = 'integer'::regtype");
        sameError(postgres, arcade, "SELECT 'author'::regclass = 'author'", "22P02");
        sameError(postgres, arcade, "SELECT 'author'::regclass = 'author'::text", "42883");
        sameError(postgres, arcade, "SELECT 1::oid + 1", "42883");

        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        final List<String> sequences = values(arcade, "SELECT relname FROM pg_class WHERE relkind = 'S' ORDER BY 1");
        assertThat(sequences).containsExactlyElementsOf(values(postgres,
            "SELECT relname FROM pg_class WHERE relkind = 'S' ORDER BY 1"));
        assertThat(values(arcade, "SELECT relname FROM pg_class WHERE relnamespace = 'public'::regnamespace ORDER BY 1"))
            .contains("author", "book", "book_id_seq", "book_title_idx", "titles");
        assertThat(values(arcade, "SELECT pg_get_viewdef(c.oid) FROM pg_class c WHERE c.relname = 'titles'"))
            .isEqualTo(values(arcade, "SELECT definition FROM pg_views WHERE viewname = 'titles'"));

        // every relation and type that the catalog lists has the same number in the language
        for (final String[] relation : pairs(arcade, "SELECT relname, oid FROM pg_class WHERE relnamespace = 2200"))
          assertThat(values(arcade, "SELECT '" + relation[0] + "'::regclass::oid")).as(relation[0]).containsExactly(relation[1]);
        for (final String type : new String[] { "author", "mood" })
          assertThat(values(arcade, "SELECT '" + type + "'::regtype::oid")).as(type)
              .isEqualTo(values(arcade, "SELECT oid FROM pg_type WHERE typname = '" + type + "'"));

        sameValues(postgres, arcade, "SELECT '2200'::regnamespace, '-'::regnamespace::oid");
        assertThat(values(arcade, "SELECT count(*) FROM pg_class WHERE relnamespace = '2200'::regnamespace"))
            .isEqualTo(values(arcade, "SELECT count(*) FROM pg_class WHERE relnamespace = 'public'::regnamespace"));
        // a parameter with no declared type is described as PostgreSQL describes it
        for (final String cast : new String[] { "?::oid", "?::regnamespace" })
          try (final PreparedStatement postgresStatement = postgres.prepareStatement("SELECT " + cast);
              final PreparedStatement arcadeStatement = arcade.prepareStatement("SELECT " + cast)) {
            assertThat(arcadeStatement.getParameterMetaData().getParameterTypeName(1)).as(cast)
                .isEqualTo(postgresStatement.getParameterMetaData().getParameterTypeName(1));
          }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // a parameter and a binary result of each type
        try (final PreparedStatement statement = arcade.prepareStatement("SELECT ?::oid, ?::regnamespace, 'book'::regclass::oid")) {
          statement.setInt(1, 23);
          statement.setString(2, "public");
          for (int i = 0; i < 8; i++)
            try (final ResultSet result = statement.executeQuery()) {
              assertThat(result.next()).isTrue();
              assertThat(result.getLong(1)).isEqualTo(23);
              assertThat(result.getString(2)).isEqualTo("public");
              assertThat(result.getLong(3)).isPositive();
            }
        }
      }
    }
  }

  private static List<String> values(final Connection connection, final String sql) throws SQLException {
    return pairs(connection, sql).stream().map(row -> row[0]).toList();
  }

  private static List<String[]> pairs(final Connection connection, final String sql) throws SQLException {
    final List<String[]> rows = new ArrayList<>();
    try (final Statement statement = connection.createStatement(); final ResultSet result = statement.executeQuery(sql)) {
      final int columns = result.getMetaData().getColumnCount();
      while (result.next()) {
        final String[] row = new String[columns];
        for (int i = 0; i < columns; i++)
          row[i] = result.getString(i + 1);
        rows.add(row);
      }
    }
    return rows;
  }
}
