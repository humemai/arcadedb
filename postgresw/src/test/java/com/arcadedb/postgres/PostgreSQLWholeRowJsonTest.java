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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A whole row passed to {@code to_jsonb}, {@code to_json}, {@code row_to_json}, {@code json_agg}, and {@code jsonb_agg}, against
 * PostgreSQL 18 (fork issue #387). Any other use of a whole row stays refused.
 */
class PostgreSQLWholeRowJsonTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE memories (id bigint PRIMARY KEY, user_id text, kind text, content text, score float8, ok bool, at timestamp,"
          + " meta jsonb, n numeric)",
      "INSERT INTO memories VALUES (1, 'u1', 'fact', 'Berlin \"x\"', 1.5, true, '2026-01-02 03:04:05', '{\"b\": 1, \"a\": [1, 2]}', 10.50),"
          + " (2, 'u1', 'note', 'coffee', NULL, NULL, NULL, NULL, NULL), (3, 'u2', 'fact', 'tea', 2, false, '2026-02-03 00:00:00', '\"s\"', 3)",
      "CREATE TABLE entities (id bigint PRIMARY KEY, name text, type text)",
      "INSERT INTO entities VALUES (1, 'Bob', 'person'), (2, 'Acme', 'org')");

  private static final List<String> QUERIES = List.of(
      "SELECT to_jsonb(m) AS doc FROM (SELECT id, user_id, kind FROM memories ORDER BY id LIMIT 2) m",
      "SELECT coalesce(json_agg(row_to_json(m) ORDER BY m.id), '[]') AS items FROM (SELECT id, content FROM memories WHERE user_id = 'nobody') m",
      "SELECT coalesce(json_agg(row_to_json(m) ORDER BY m.id), '[]') AS items FROM (SELECT id, content FROM memories) m",
      "WITH page AS (SELECT id, content FROM memories ORDER BY id LIMIT 2) SELECT (SELECT count(*) FROM memories) AS total,"
          + " json_agg(page ORDER BY page.id) AS items FROM page",
      "SELECT json_agg(t) FROM (SELECT name, type FROM entities ORDER BY name) t",
      "SELECT row_to_json(t) FROM (SELECT id, name, type FROM entities WHERE name = 'Bob') t",
      "SELECT row_to_json(m), to_json(m), to_jsonb(m) FROM memories m ORDER BY id",
      "SELECT jsonb_agg(t) FROM (SELECT id, content FROM memories ORDER BY id) t",
      "SELECT kind, json_agg(m ORDER BY id) AS rows FROM memories m GROUP BY kind ORDER BY kind",
      "SELECT e.name, (SELECT json_agg(x ORDER BY x.id) FROM (SELECT id, kind FROM memories WHERE id > e.id) x) AS later FROM entities e"
          + " ORDER BY e.id",
      "SELECT to_jsonb(v) FROM (VALUES (1, 'a')) v(x, y)",
      "SELECT row_to_json(m) FROM memories m JOIN entities e ON e.id = m.id WHERE m.id = 1");

  @Test
  void wholeRowsAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
      }
      for (final String parameters : List.of("", "?prepareThreshold=-1"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          for (final String query : QUERIES)
            same(postgres, arcade, query);
          refused(arcade, "SELECT m FROM memories m", "a reference to a whole row");
          refused(arcade, "SELECT count(m) FROM memories m", "a reference to a whole row");
        }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
