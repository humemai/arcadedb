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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The operators {@code ?}, {@code ?|} and {@code ?&} of {@code jsonb} (fork issue #232), against PostgreSQL 18. On the wire a
 * {@code ?} is an operator wherever it stands, as in PostgreSQL: the extended protocol writes its parameters {@code $1},
 * {@code $2}, and a client that lets a statement write {@code ?} for a parameter turns it into {@code $n} before it sends the
 * statement (pgjdbc, which takes {@code ??} for the operator). A {@code ?} where a value begins is an error, as in PostgreSQL,
 * and the message of the language says how to write a parameter.
 */
class PostgreSQLJsonbKeyExistsTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE f (id int PRIMARY KEY, meta jsonb)",
      "INSERT INTO f VALUES (1, '{\"a\": 1, \"b\": {\"c\": \"x\"}, \"l\": [\"p\", \"q\"], \"s\": \"5\", \"t\": true, \"n\": null}'),"
          + " (2, '{\"a\": 2, \"l\": []}'), (3, '[\"a\", \"b\", 1, null, {\"a\": 1}]'), (4, '\"a\"'), (5, '5'), (6, NULL),"
          + " (7, '{}')");

  private static final List<String> QUERIES = List.of(
      "SELECT id, meta ? 'a' AS a, meta ? 'c' AS c, meta ? 'n' AS n, meta ? '' AS e, meta ? 'a'::varchar AS v FROM f ORDER BY id",
      "SELECT id, meta->'l' ? 'p' AS l, meta->'b' ? 'c' AS b, meta->'s' ? '5' AS s, meta->'a' ? '1' AS n FROM f ORDER BY id",
      "SELECT id FROM f WHERE meta ? 'a' ORDER BY id",
      "SELECT id FROM f WHERE meta?'b' ORDER BY id",
      "SELECT id FROM f WHERE NOT meta ? 'a' ORDER BY id",
      "SELECT id FROM f WHERE meta ? 'a' AND meta ? 'l' OR meta ? 'b' ORDER BY id",
      "SELECT id, meta ? 'a' = true AS p, (meta ? 'a') IS NULL AS q, meta ? 'a' = meta ? 'l' AS r FROM f ORDER BY id",
      "SELECT id, meta ? (meta->>'s') AS d, CASE WHEN meta ? 'b' THEN meta->'b' ? 'c' END AS c FROM f ORDER BY id",
      "SELECT id, meta ?| ARRAY['x', 't'] AS a, meta ?| '{a,zz}' AS b, meta ?| '{}' AS c, meta ?| ARRAY[NULL, 'l'] AS d"
          + " FROM f ORDER BY id",
      "SELECT id, meta ?& ARRAY['a', 'l'] AS a, meta ?& '{a,zz}' AS b, meta ?& '{}' AS c, meta ?& ARRAY['a', NULL] AS d"
          + " FROM f ORDER BY id",
      "SELECT id FROM f WHERE meta?|'{s,b}' ORDER BY id",
      "SELECT id FROM f WHERE meta?&'{a,l}' ORDER BY id",
      "SELECT id FROM f WHERE meta->'l' ?| ARRAY['q', 'z'] ORDER BY id",
      "SELECT meta ? 'a' FROM f WHERE id = 1",
      "SELECT '{\"a\": 1}' ? 'a' AS u, '[\"a\"]'::jsonb ? 'a' AS v, NULL::jsonb ? 'a' AS w, '{}'::jsonb ? NULL AS x,"
          + " '{\"a\": 1}'::jsonb ?| NULL AS y, '{\"a\": 1}'::jsonb ?& ARRAY[]::text[] AS z");

  /** Statements that PostgreSQL 18 refuses, and the SQLSTATE it gives. */
  private static final List<String[]> ERRORS = List.of(
      new String[] { "SELECT '{\"a\": 1}'::json ? 'a'", "42883" },
      new String[] { "SELECT id FROM f WHERE meta ? 1", "42883" },
      new String[] { "SELECT id FROM f WHERE id ? 'a'", "42883" },
      new String[] { "SELECT id FROM f WHERE meta ?| 'a'::text", "42883" },
      new String[] { "SELECT id FROM f WHERE meta ?& ARRAY[1, 2]", "42883" },
      new String[] { "SELECT id FROM f WHERE meta ?| 'a'", "22P02" },
      // a ? where a value begins is a prefix operator, which PostgreSQL does not have
      new String[] { "SELECT id FROM f WHERE id = ?", "42601" },
      new String[] { "SELECT id FROM f WHERE meta ? ?", "42601" });

  @Test
  void theKeyOperatorsOfJsonbAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        for (final String[] error : ERRORS)
          sameError(postgres, arcade, error[0], error[1]);
        // the message of a ? where a value begins says how parameters are written
        for (final String statement : List.of("SELECT id FROM f WHERE id = ?", "SELECT id FROM f WHERE meta ? ?"))
          try (final Statement run = arcade.createStatement()) {
            run.execute(statement);
          } catch (final SQLException e) {
            if (!e.getMessage().contains("$1"))
              failures.add(statement + "\n  expected a message that names $1\n  ArcadeDB:   " + e.getMessage());
          }
        // a ? that follows a value is an operator, also in a statement that fails for another reason
        try (final Statement run = arcade.createStatement()) {
          run.execute("SELECT id FROM f WHERE meta ? 1");
        } catch (final SQLException e) {
          if (e.getMessage().contains("$1"))
            failures.add("SELECT id FROM f WHERE meta ? 1\n  the error names parameters: " + e.getMessage());
        }
      }

      // pgjdbc sends ?? as the operator ? and a ? as $n: the extended protocol (server prepared or not) and the simple one
      for (final String parameters : List.of("", "?prepareThreshold=-1", "?preferQueryMode=simple"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          for (final Object[] bound : List.of(
              new Object[] { "SELECT id FROM f WHERE meta ?? ? ORDER BY id", "a" },
              new Object[] { "SELECT id, meta ?? ? AS k FROM f ORDER BY id", "l" },
              new Object[] { "SELECT id FROM f WHERE meta ??| ? ORDER BY id", new String[] { "s", "b" } },
              new Object[] { "SELECT id FROM f WHERE meta ??& ? ORDER BY id", new String[] { "a", "l" } },
              new Object[] { "SELECT id FROM f WHERE meta ??& ?::text[] ORDER BY id", "{a,l}" },
              new Object[] { "SELECT id FROM f WHERE meta->'l' ?? ? ORDER BY id", "p" }))
            compare(bound[0] + " " + parameters, bound(postgres, (String) bound[0], bound[1]),
                bound(arcade, (String) bound[0], bound[1]));
          if (parameters.isEmpty())
            for (final String query : List.of("SELECT id FROM f WHERE meta ?? ?", "SELECT id FROM f WHERE meta ??| ?",
                "SELECT id FROM f WHERE meta ??& ?"))
              compare(query + " (the type of the parameter)", parameterType(postgres, query), parameterType(arcade, query));
        }

      python(server, """
          import sys
          import psycopg

          with psycopg.connect(sys.argv[1], autocommit=True) as connection:
              for binary in (False, True):
                  cursor = connection.cursor(binary=binary)
                  cursor.execute("SELECT id, meta ? 'l' FROM f ORDER BY id")
                  print(cursor.fetchall())
                  cursor.execute("SELECT id FROM f WHERE meta ? %s ORDER BY id", ["a"])
                  print(cursor.fetchall())
                  cursor.execute("SELECT id FROM f WHERE meta ?| %s ORDER BY id", [["s", "b"]])
                  print(cursor.fetchall())
                  cursor.execute("SELECT id FROM f WHERE meta ?& %s ORDER BY id", [["a", "l"]])
                  print(cursor.fetchall())
              # binding in the client: the statement goes in the simple protocol with the values in its text
              cursor = psycopg.ClientCursor(connection)
              cursor.execute("SELECT id FROM f WHERE meta ? %s OR meta ?| %s ORDER BY id", ["b", ["a"]])
              print(cursor.fetchall())
          """);
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static String bound(final Connection connection, final String query, final Object value) {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      if (value instanceof String[] names)
        statement.setArray(1, connection.createArrayOf("text", names));
      else
        statement.setString(1, (String) value);
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, true);
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + " " + e.getMessage() + "\n";
    }
  }

  private static String parameterType(final Connection connection, final String query) {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      return statement.getParameterMetaData().getParameterTypeName(1);
    } catch (final SQLException e) {
      return "error " + e.getSQLState() + " " + e.getMessage();
    }
  }
}
