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
 * The identifiers that the language answers are of the type {@code name}, and the answers of {@code pg_typeof} and
 * {@code to_regclass} are {@code regtype} and {@code regclass}, as in PostgreSQL 18, so a client that maps types by name or by OID
 * sees the same type (fork issue #560). The values and the types of the columns are compared with a PostgreSQL 18 container.
 */
class PostgreSQLNameTypeTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> QUERIES = List.of(
      "SELECT current_schema AS s, pg_typeof(0) AS t, pg_typeof(pg_typeof(0)) AS tt, pg_typeof('x'::text) AS tx",
      "SELECT to_regclass('f') AS r, to_regclass('missing') AS m, 'f'::regclass AS c, pg_typeof(to_regclass('f')) AS rt",
      "SELECT pg_typeof(current_database()) AS d, pg_typeof(current_user) AS u, pg_typeof(current_schema) AS s",
      // the casts to name and regtype (fork issue #560)
      "SELECT 'abc'::name AS n, pg_typeof('abc'::name) AS t, pg_typeof(current_user::name) AS u, 'abc'::name = 'abc' AS e",
      "SELECT length(repeat('a', 100)::name::text) AS ascii, length(repeat('\u00e9', 40)::name::text) AS accents",
      "SELECT 'int4'::regtype AS a, 'integer'::regtype AS b, 'varchar'::regtype AS c, 'timestamptz'::regtype AS d, "
          + "'float8'::regtype AS e, 'pg_catalog.text'::regtype AS f, pg_typeof('int4'::regtype) AS t",
      "SELECT 'text[]'::regtype AS a, 'name'::regtype AS b, 'REGCLASS'::regtype AS c, NULL::regtype AS d");

  @Test
  void nameAndRegTypesAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE f (id int PRIMARY KEY)");
        for (final String query : QUERIES)
          same(postgres, arcade, query);
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
