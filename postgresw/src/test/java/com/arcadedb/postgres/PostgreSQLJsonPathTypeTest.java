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
 * {@code jsonpath} is a type of the language (fork issue #564): a cast, {@code pg_typeof}, the functions and operators that take a
 * path, a path that is no path, and a column of the type answer as in PostgreSQL 18, values and column types compared with a container.
 */
class PostgreSQLJsonPathTypeTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> QUERIES = List.of(
      "SELECT pg_typeof('$.a'::jsonpath) AS t, '$.a'::jsonpath IS NULL AS n",
      "SELECT jsonb_path_exists('{\"a\": 1}', '$.a'::jsonpath) AS e, jsonb_path_match('{\"a\": 1}', '$.a == 1'::jsonpath) AS m",
      "SELECT jsonb_path_query_array('{\"a\": [1, 2, 3]}', '$.a[*] ? (@ > 1)'::jsonpath) AS q",
      "SELECT jsonb_path_query_first('{\"a\": [1, 2, 3]}', '$.a[*] ? (@ > 1)') AS f",
      "SELECT '{\"a\": 12}'::jsonb @? '$.a'::jsonpath AS x, '{\"a\": 12}'::jsonb @@ '$.a == 12'::jsonpath AS y",
      "SELECT jsonb_path_query('{\"a\": [1, 2, 3]}', '$.a[*]') AS v",
      "SELECT id, pg_typeof(p) AS t FROM g ORDER BY id",
      "SELECT id, jsonb_path_exists('{\"b\": [1, 2]}', p) AS e FROM g ORDER BY id");

  @Test
  void jsonpathAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE g (id int PRIMARY KEY, p jsonpath)");
        both(postgres, arcade, "INSERT INTO g VALUES (1, '$.a'), (2, '$.b[*] ? (@ > 1)')");
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT 'a b'::jsonpath", "42601");
        sameError(postgres, arcade, "INSERT INTO g VALUES (3, 'a b')", "42601");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
