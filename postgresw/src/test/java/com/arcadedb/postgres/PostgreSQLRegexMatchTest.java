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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The regular expression operators {@code ~}, {@code ~*}, {@code !~}, and {@code !~*}, and {@code LIKE} and {@code ILIKE} with
 * {@code ANY} and {@code ALL}, against PostgreSQL 18 (fork issue #385). A pattern that Java's regular expressions read differently
 * is refused with a message that says what to write.
 */
class PostgreSQLRegexMatchTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE memories (id int PRIMARY KEY, content text, prefix text)",
      "INSERT INTO memories VALUES (1, 'Moved to Berlin', 'users.alice'), (2, 'likes COFFEE', 'users'), (3, 'tea time', 'usersx.bob'),"
          + " (4, NULL, 'docs.users'), (5, 'a.b', 'users.a.b'), (6, E'two\\nlines 42', E'users\\n')");

  private static final List<String> QUERIES = List.of(
      "SELECT id FROM memories WHERE content ~* 'berlin|coffee' ORDER BY id",
      "SELECT id, content ~ '^[A-Z]' AS a, content !~ 'e$' AS b, content !~* 'TEA' AS c, content ~ '\\d' AS d,"
          + " content ~ 'two.lines' AS e, content ~ '^lines' AS f FROM memories ORDER BY id",
      "SELECT id FROM memories WHERE prefix ~ '^users(\\.|\\Z)' ORDER BY id",
      "SELECT id FROM memories WHERE prefix ~ '^users$' ORDER BY id",
      "SELECT id FROM memories WHERE content ILIKE ANY (ARRAY['%berlin%', '%coffee%']) ORDER BY id",
      "SELECT id FROM memories WHERE content LIKE ANY (ARRAY['%a%', 'tea%']) ORDER BY id",
      "SELECT id FROM memories WHERE content NOT ILIKE ALL (ARRAY['%berlin%', '%coffee%']) ORDER BY id",
      "SELECT id FROM memories WHERE content ILIKE ALL (ARRAY['%e%', '%o%']) ORDER BY id",
      "SELECT id FROM memories WHERE content LIKE ANY ('{%a%}') ORDER BY id",
      "SELECT 'a.b' ~ '[[:alpha:]]\\.[[:alpha:]]' AS a, 'ab cd' ~ '\\mcd\\M' AS b, 'x' ~ '\\Ax\\Z' AS c, 'aaa' ~ 'a{2}' AS d,"
          + " 'A' ~* '[a-c]' AS e, 'a]' ~ '[]a]+' AS f, 'a&b' ~ '^[a&]+b$' AS g, 'abab' ~ '^(ab)\\1$' AS h, 'é' ~* 'É' AS i",
      "SELECT 'abc' ~ NULL AS a, NULL ~ 'a' AS b, 'abc' !~* NULL AS c");

  @Test
  void matchesAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT 'abc' ~ '('", "2201B");
        sameError(postgres, arcade, "SELECT 1 ~ 'a'", "42883");
        // forms that Java reads differently, and that the language refuses with what to write
        refused(arcade, "SELECT 'a' ~ '[[.a.]]'", "Write");
        refused(arcade, "SELECT 'a' ~ 'a*+'", "Write");
        refused(arcade, "SELECT 'a' ~ '(?<n>a)'", "Write");
        refused(arcade, "SELECT 'a' ~ '\\Qa\\E'", "Write");
      }
      for (final String parameters : List.of("", "?prepareThreshold=-1"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          // the LangGraph store lists namespaces with a bound pattern
          final String query = "SELECT id FROM memories WHERE prefix ~ ? ORDER BY id";
          compare(query + parameters, bound(postgres, query, "^users(\\.|\\Z)"), bound(arcade, query, "^users(\\.|\\Z)"));
          final String any = "SELECT id FROM memories WHERE content ILIKE ANY (?) ORDER BY id";
          compare(any + parameters, boundArray(postgres, any), boundArray(arcade, any));
        }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static String bound(final Connection connection, final String query, final String value) {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      statement.setString(1, value);
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, false);
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + "\n";
    }
  }

  private static String boundArray(final Connection connection, final String query) {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      statement.setArray(1, connection.createArrayOf("text", new Object[] { "%BERLIN%", "%tea%" }));
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, false);
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + "\n";
    }
  }
}
