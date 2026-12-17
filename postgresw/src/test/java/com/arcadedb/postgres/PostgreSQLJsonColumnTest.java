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
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A column of type {@code json} (fork issue #388), against PostgreSQL 18: it keeps the text as written (the order of the keys,
 * a key written twice, the spaces), and the casts between {@code json}, {@code jsonb} and {@code text} answer as there. The schema
 * that LangChain's PostgreSQL vector store ({@code langchain-postgres}) makes has such a column.
 */
class PostgreSQLJsonColumnTest extends PostgreSQLSideBySideTestBase {
  /** The two tables of {@code langchain-postgres}, as its SQLAlchemy models write them. */
  private static final List<String> LANGCHAIN = List.of(
      "CREATE EXTENSION IF NOT EXISTS vector",
      "CREATE TABLE langchain_pg_collection (uuid UUID NOT NULL, name VARCHAR NOT NULL, cmetadata JSON, PRIMARY KEY (uuid),"
          + " UNIQUE (name))",
      "CREATE TABLE langchain_pg_embedding (id VARCHAR NOT NULL, collection_id UUID, embedding VECTOR, document VARCHAR,"
          + " cmetadata JSONB, PRIMARY KEY (id), FOREIGN KEY(collection_id) REFERENCES langchain_pg_collection (uuid)"
          + " ON DELETE CASCADE)");

  private static final List<String> SETUP = List.of(
      "CREATE TABLE j (id int PRIMARY KEY, doc json)",
      "INSERT INTO j VALUES (1, '{\"b\": 1, \"a\": 2, \"a\": 3}'), (2, '  [1,  2 ,{\"x\" :null}]  '), (3, '\"x\"'), (4, 'null'),"
          + " (5, NULL), (6, '{\"n\": 1.50, \"e\": 1e2, \"u\": \"\\u00e9\"}'), (7, '{}')",
      "INSERT INTO langchain_pg_collection (uuid, name, cmetadata) VALUES ('6f1c2a52-0d3e-4c55-9d7c-2b8f3a1e4b6d', 'docs',"
          + " '{\"owner\": \"ada\", \"owner\": \"bob\"}')");

  private static final List<String> QUERIES = List.of(
      "SELECT id, doc FROM j ORDER BY id",
      "SELECT id, doc::text AS t, doc::jsonb AS b, doc::jsonb::json AS r, doc::jsonb::text AS bt FROM j ORDER BY id",
      "SELECT id, doc IS NULL AS n, length(doc::text) AS l FROM j ORDER BY id",
      "SELECT id FROM j WHERE doc::jsonb @> '{\"a\": 3}' ORDER BY id",
      "SELECT id FROM j WHERE doc IS NOT NULL AND doc::text LIKE '%x%' ORDER BY id",
      "SELECT id, to_jsonb(doc) AS b, to_json(doc::jsonb) AS j FROM j ORDER BY id",
      "SELECT '{\"z\": 1, \"a\": 2}'::json AS j, '{\"z\": 1, \"a\": 2}'::json::jsonb AS b, '[1, 2]'::jsonb::json AS r",
      "SELECT name, cmetadata, cmetadata::jsonb->>'owner' AS owner FROM langchain_pg_collection",
      "SELECT column_name, data_type, udt_name FROM information_schema.columns WHERE table_name IN ('j',"
          + " 'langchain_pg_collection', 'langchain_pg_embedding') ORDER BY table_name, ordinal_position");

  /** Statements whose SQLSTATE has to be the one of PostgreSQL 18, {@code 00000} when it runs. */
  private static final List<String> STATES = List.of(
      "INSERT INTO j VALUES (20, '{bad')",
      "INSERT INTO j VALUES (21, '{\"a\": 1}'::jsonb)",
      "INSERT INTO j VALUES (22, '[1]'::text)",
      "UPDATE j SET doc = '{\"k\":   [true]}' WHERE id = 3",
      "UPDATE j SET doc = doc::jsonb || '{\"k\": 1}' WHERE id = 7",
      "SELECT id FROM j WHERE doc = '{}'",
      "SELECT DISTINCT doc FROM j",
      "SELECT id FROM j ORDER BY doc",
      "SELECT id FROM j GROUP BY doc",
      "CREATE INDEX j_doc ON j (doc)",
      "SELECT '{bad'::json");

  @Test
  void aJsonColumnKeepsTheTextAsWrittenAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : LANGCHAIN)
          both(postgres, arcade, statement);
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        for (final String statement : STATES)
          compare(statement, state(postgres, statement), state(arcade, statement));
        same(postgres, arcade, "SELECT id, doc FROM j ORDER BY id");
      }
      // parameters, in the text and in the binary format
      for (final String parameters : List.of("", "?prepareThreshold=-1"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          final int id = parameters.isEmpty() ? 30 : 31;
          for (final Object[] bound : List.of(
              new Object[] { "INSERT INTO j VALUES (" + id + ", ?)", json("{\"q\":  1, \"q\": 2}") },
              new Object[] { "INSERT INTO j VALUES (" + (id + 10) + ", ?::json)", "[ \"p\" ]" },
              new Object[] { "SELECT id FROM j WHERE doc::text = ? ORDER BY id", "{\"q\":  1, \"q\": 2}" }))
            compare(bound[0] + " " + parameters, bound(postgres, (String) bound[0], bound[1]),
                bound(arcade, (String) bound[0], bound[1]));
          same(postgres, arcade, "SELECT id, doc FROM j WHERE id >= 30 ORDER BY id");
        }
      python(server, """
          import json, sys
          import psycopg
          from psycopg.types.json import Json

          with psycopg.connect(sys.argv[1], autocommit=True) as connection:
              for binary in (False, True):
                  cursor = connection.cursor(binary=binary)
                  cursor.execute("SELECT id, doc, doc::text FROM j ORDER BY id")
                  for row in cursor.fetchall():
                      print(json.dumps(row, sort_keys=True))
                  cursor.execute("SELECT cmetadata FROM langchain_pg_collection WHERE name = %s", ["docs"])
                  print(cursor.fetchall())
              connection.execute("INSERT INTO j VALUES (50, %s)", [Json({"from": "psycopg"})])
              print(connection.execute("SELECT doc::text FROM j WHERE id = 50").fetchall())
          """);
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static PGobject json(final String text) throws SQLException {
    final PGobject value = new PGobject();
    value.setType("json");
    value.setValue(text);
    return value;
  }

  private static String bound(final Connection connection, final String query, final Object value) {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      statement.setObject(1, value);
      if (!statement.execute())
        return statement.getUpdateCount() + " row\n";
      try (final ResultSet rows = statement.getResultSet()) {
        return text(rows, true);
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + " " + e.getMessage() + "\n";
    }
  }
}
