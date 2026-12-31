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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Arrays of {@code uuid} (a driver binds them for {@code id = ANY(?)}), {@code ||} with arrays, and {@code unnest} as a whole item
 * of a select list, against PostgreSQL 18 (fork issue #233).
 */
class PostgreSQLArrayUnnestTest extends PostgreSQLSideBySideTestBase {
  private static final String ANN = "11111111-1111-1111-1111-111111111111";
  private static final String BOB = "22222222-2222-2222-2222-222222222222";
  private static final String DI  = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";

  private static final List<String> SETUP = List.of(
      "CREATE TABLE u (id uuid PRIMARY KEY, name text, tags text[], nums int[])",
      "INSERT INTO u VALUES ('" + ANN + "', 'ann', ARRAY['red', 'blue'], ARRAY[1, 2]), ('" + BOB + "', 'bob', '{blue}', '{3}'),"
          + " ('33333333-3333-3333-3333-333333333333', 'cy', '{}', NULL), ('" + DI + "', 'di', NULL, '{}')");

  private static final List<String> UUID_QUERIES = List.of(
      "SELECT name FROM u WHERE id = ANY(ARRAY['" + ANN + "', '" + BOB + "']::uuid[]) ORDER BY name",
      "SELECT name FROM u WHERE id = ANY('{" + ANN + "," + DI.toUpperCase() + "}') ORDER BY name",
      "SELECT name FROM u WHERE id <> ALL('{" + ANN + "}'::uuid[]) ORDER BY name",
      "SELECT name FROM u WHERE id = ANY(ARRAY[id]) ORDER BY name",
      "SELECT '{" + DI.toUpperCase() + ",NULL}'::uuid[] AS a, ARRAY['" + ANN + "'::uuid] AS b",
      "SELECT array_agg(id ORDER BY name) AS ids FROM u",
      "SELECT array_agg(id ORDER BY name) @> ARRAY['" + ANN + "'::uuid] AS has FROM u",
      "SELECT ARRAY['" + ANN + "']::uuid[]::text[] AS a, ARRAY['" + ANN + "']::uuid[] = '{" + ANN + "}' AS b,"
          + " ARRAY['" + ANN + "']::uuid[] && ARRAY['" + BOB + "']::uuid[] AS c");

  private static final List<String> CONCAT_QUERIES = List.of(
      "SELECT json_build_object('ids', array_agg(id ORDER BY name)) AS a, jsonb_build_object('ids', array_agg(id ORDER BY name))"
          + " AS b FROM u",
      "SELECT 'x'::varchar || ARRAY['a'] AS a, ARRAY['a'] || 'x'::varchar AS b",
      "SELECT name, tags || ARRAY['x'] AS a, tags || 'x'::text AS b, 'x'::text || tags AS c, ARRAY['x'] || tags AS d"
          + " FROM u ORDER BY name",
      "SELECT name, nums || 9 AS a, 9 || nums AS b, nums || ARRAY[9] AS c, nums || NULL AS d, nums || NULL::int AS e"
          + " FROM u ORDER BY name",
      "SELECT ARRAY[1] || 2147483648 AS a, ARRAY[1] || ARRAY[2.5] AS b, ARRAY['a'::varchar] || 'b'::text AS c,"
          + " ARRAY[date '2026-01-01'] || timestamp '2026-01-02 10:00:00' AS d",
      "SELECT '{}'::int[] || '{}' AS a, ARRAY[1] || '{2,3}' AS b, NULL::int[] || NULL::int[] AS c, NULL::int[] || 1 AS d,"
          + " ARRAY['a'] || NULL::text AS e",
      "SELECT ARRAY['" + ANN + "']::uuid[] || '" + BOB + "'::uuid AS a",
      "SELECT name FROM u WHERE 'x' = ANY(tags || ARRAY['x']) ORDER BY name");

  private static final List<String> WRITES = List.of(
      "UPDATE u SET tags = tags || ARRAY['new'] WHERE name = 'bob'",
      "UPDATE u SET tags = tags || 'more'::text WHERE name = 'cy'",
      "UPDATE u SET nums = nums || 7 WHERE name = 'ann'");

  private static final List<String> UNNEST_QUERIES = List.of(
      "SELECT unnest(tags) FROM u WHERE name = 'ann'",
      "SELECT name, unnest(tags) AS tag FROM u ORDER BY name, tag",
      "SELECT unnest(tags) AS tag, name FROM u ORDER BY 1, 2",
      "SELECT DISTINCT unnest(tags) AS t FROM u ORDER BY t",
      "SELECT name, unnest(tags), unnest(nums) FROM u ORDER BY name, 2, 3",
      "SELECT unnest(ARRAY[1, 2, 3]) AS x, 'k' AS k",
      "SELECT unnest(ARRAY[1, 2]), unnest(ARRAY['a', 'b', 'c'])",
      "SELECT unnest(NULL::int[]) AS x",
      "SELECT unnest('{}'::int[]) AS x, 1 AS y",
      "SELECT u.*, unnest(nums) AS n FROM u ORDER BY name, n",
      "SELECT name, unnest(tags) AS tag FROM u WHERE name <> 'zz' ORDER BY tag DESC, name LIMIT 2 OFFSET 1",
      "SELECT name FROM u WHERE EXISTS (SELECT unnest(u.tags)) ORDER BY name",
      "SELECT name FROM u o WHERE EXISTS (SELECT unnest(tags) FROM u i WHERE i.name = o.name) ORDER BY name",
      "SELECT name, (SELECT unnest(u.tags) ORDER BY 1 LIMIT 1) AS first FROM u ORDER BY name",
      "SELECT x FROM (SELECT unnest(tags) AS x FROM u) s ORDER BY x",
      "SELECT name, unnest(tags) AS tag FROM u UNION ALL SELECT 'zz', unnest(ARRAY['q']) ORDER BY 1, 2",
      "SELECT a.name, unnest(a.tags) AS tag FROM u a JOIN u b ON a.id = b.id ORDER BY 1, 2",
      "SELECT unnest(ids) FROM (SELECT ARRAY['" + ANN + "'::uuid] AS ids) s");

  /** An array that the driver binds with {@code setArray}. */
  private record Bound(String type, Object... items) {
  }

  /** A statement with parameters and the values that are bound to them. */
  private record Call(String statement, Object... values) {
  }

  private static final List<Call> CALLS = List.of(
      new Call("SELECT name FROM u WHERE id = ANY(?) ORDER BY name", new Bound("uuid", uuid(ANN), uuid(BOB))),
      new Call("SELECT name FROM u WHERE id <> ALL(?) ORDER BY name", new Bound("uuid", uuid(ANN))),
      new Call("SELECT name FROM u WHERE id = ANY(?) ORDER BY name", new Bound("uuid")),
      new Call("SELECT name FROM u WHERE id = ANY(?) ORDER BY name", new Bound("uuid", uuid(DI), null)),
      new Call("SELECT name FROM u WHERE id = ANY(?::uuid[]) ORDER BY name", new Bound("uuid", uuid(BOB))),
      new Call("SELECT name FROM u WHERE id = ANY(?) ORDER BY name", new Bound("text", ANN)),
      new Call("SELECT name FROM u WHERE name = ANY(?) ORDER BY name", new Bound("uuid", uuid(ANN))),
      new Call("SELECT name FROM u WHERE name = ANY(?) ORDER BY name", new Bound("uuid")),
      new Call("SELECT unnest(?::uuid[]) AS x", new Bound("uuid", uuid(BOB), uuid(ANN))),
      new Call("SELECT name, tags || ? AS t FROM u ORDER BY name", new Bound("text", "p", "q")),
      new Call("SELECT name, tags || ? AS t FROM u ORDER BY name", "p"),
      new Call("SELECT name, nums || ? AS n FROM u ORDER BY name", 5));

  /** Python lists, which psycopg binds as arrays, in the text and in the binary format, for values and for results. */
  private static final String SCRIPT = """
      import sys
      import uuid
      import psycopg

      a = uuid.UUID("11111111-1111-1111-1111-111111111111")
      b = uuid.UUID("22222222-2222-2222-2222-222222222222")
      calls = [
          ("SELECT name FROM u WHERE id = ANY(%s) ORDER BY name", ([a, b],)),
          ("SELECT name FROM u WHERE id = ANY(%s) ORDER BY name", ([],)),
          ("SELECT name FROM u WHERE id <> ALL(%s) ORDER BY name", ([a],)),
          ("SELECT name FROM u WHERE id = ANY(%s) ORDER BY name", ([str(b)],)),
          ("SELECT name FROM u WHERE id = ANY(%s::uuid[]) ORDER BY name", ([a],)),
          ("SELECT name FROM u WHERE tags && %s ORDER BY name", (["red", "q"],)),
          ("SELECT array_agg(id ORDER BY name) FROM u WHERE name < %s", ("c",)),
          ("SELECT unnest(%s::uuid[]) AS x", ([b, a],)),
      ]
      with psycopg.connect(sys.argv[1], autocommit=True) as connection:
          for statement, values in calls:
              for placeholder in ("%s", "%b"):
                  for binary in (False, True):
                      with connection.cursor(binary=binary) as cursor:
                          try:
                              cursor.execute(statement.replace("%s", placeholder), values)
                              print(cursor.fetchall())
                          except psycopg.Error as error:
                              print(error.sqlstate)
      """;

  @Test
  void uuidArraysConcatAndUnnestAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : UUID_QUERIES)
          same(postgres, arcade, query);
        for (final String query : CONCAT_QUERIES)
          same(postgres, arcade, query);
        for (final String statement : WRITES)
          both(postgres, arcade, statement);
        same(postgres, arcade, "SELECT name, tags, nums FROM u ORDER BY name");
        for (final String query : UNNEST_QUERIES)
          same(postgres, arcade, query);

        sameError(postgres, arcade, "SELECT name FROM u WHERE id = ANY(ARRAY['a'])", "42883");
        sameError(postgres, arcade, "SELECT name FROM u WHERE name = ANY(ARRAY[gen_random_uuid()])", "42883");
        sameError(postgres, arcade, "SELECT name FROM u WHERE id = ANY('{abc}')", "22P02");
        sameError(postgres, arcade, "SELECT ARRAY[1]::uuid[]", "42846");
        sameError(postgres, arcade, "SELECT ARRAY[1] || '2'", "22P02");
        sameError(postgres, arcade, "SELECT ARRAY[1] || 'x'::text", "42883");
        sameError(postgres, arcade, "SELECT ARRAY['a'] || ARRAY[1]", "42883");
        sameError(postgres, arcade, "SELECT unnest(tags) AS t FROM u WHERE t = 'red'", "42703");
        sameError(postgres, arcade, "SELECT CASE WHEN true THEN unnest(tags) END FROM u", "0A000");
        // the query groups by the elements that unnest gives (#242)
        same(postgres, arcade, "SELECT unnest(tags) AS t, count(*) FROM u GROUP BY t ORDER BY t");

        // PostgreSQL answers these, the language says how to write them
        refused(arcade, "SELECT upper(unnest(tags)) FROM u", "write it in FROM");
        refused(arcade, "SELECT unnest(ARRAY[1, 2]), count(*) FROM u", "write unnest in FROM");
        refused(arcade, "SELECT unnest(tags), row_number() OVER () FROM u", "write unnest in FROM");
        refused(arcade, "SELECT *, unnest(tags) FROM u", "t.*");
      }
      // as text, and with every statement prepared on the server and its values in the binary format
      for (final String parameters : List.of("", "?prepareThreshold=-1"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          for (final Call call : CALLS)
            compare(call.statement() + " " + parameters, bound(postgres, call), bound(arcade, call));
          for (final String statement : List.of("SELECT name FROM u WHERE id = ANY(?)",
              "SELECT name FROM u WHERE id = ANY(?::uuid[])", "SELECT tags || ? FROM u"))
            compare("the parameter of " + statement, parameterType(postgres, statement), parameterType(arcade, statement));
        }
      python(server, SCRIPT);
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static UUID uuid(final String text) {
    return UUID.fromString(text);
  }

  private static String bound(final Connection connection, final Call call) {
    try (final PreparedStatement statement = connection.prepareStatement(call.statement())) {
      for (int i = 0; i < call.values().length; i++) {
        final Object value = call.values()[i];
        if (value instanceof Bound array)
          statement.setArray(i + 1, connection.createArrayOf(array.type(), array.items()));
        else
          statement.setObject(i + 1, value);
      }
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, true);
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + "\n";
    }
  }

  private static String parameterType(final Connection connection, final String query) {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      return "    " + statement.getParameterMetaData().getParameterTypeName(1) + "\n";
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + " " + e.getMessage() + "\n";
    }
  }
}
