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
 * {@code format} with {@code %s}, {@code %I}, {@code %L}, and {@code %%}, positional arguments, and widths, against PostgreSQL 18
 * (fork issue #242).
 */
class PostgreSQLFormatTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE memories (id int PRIMARY KEY, user_id text, content text)",
      "INSERT INTO memories VALUES (1, 'u1', 'likes tea'), (2, 'u2', NULL), (3, 'u1', 'it''s a \\ test')",
      "CREATE TABLE f (id int PRIMARY KEY, name text, n int)",
      "INSERT INTO f VALUES (1, 'ann', 10), (2, 'bob', NULL), (3, NULL, 30)");

  private static final List<String> QUERIES = List.of(
      // statements K104 and F68 of the agent measure
      "SELECT format('%s remembers: %s', user_id, content) AS line FROM memories ORDER BY id",
      "SELECT concat(name, '-', n), concat_ws(', ', name, n), format('%s=%s', name, n), name || '-' || n FROM f ORDER BY id",
      // %I quotes as quote_ident does: a keyword that is not unreserved, a capital, a quote, a digit first, a letter beyond ASCII
      "SELECT format('%I.%I', 'public', 'My Table') AS a, format('%I', 'select') AS b, format('%I', 'user_id') AS c,"
          + " format('%I', 'between') AS d, format('%I', 'name') AS e, format('%I', 'a\"b') AS f, format('%I', '9a') AS g,"
          + " format('%I', 42) AS h, format('%I', 'héllo') AS i, format('%I', 'varchar') AS j, format('%I', 'left') AS k",
      // %L quotes as quote_literal does, and writes NULL for a null
      "SELECT format('%L', 'it''s') AS a, format('%L', NULL) AS b, format('%L', 'a\\b') AS c, format('%L', 42) AS d,"
          + " format('%L', true) AS e, format('INSERT INTO t VALUES (%L, %L)', content, id) AS g FROM memories WHERE id = 3",
      // positional arguments, %%, no argument, and a null
      "SELECT format('%2$s %1$s', 'a', 'b') AS a, format('%1$s %1$s', 'x') AS b, format('%2$s %s', 'a', 'b', 'c') AS c,"
          + " format('%s %1$s %s', 'a', 'b') AS d, format('100%%') AS e, format('abc') AS f, format('%s', NULL) AS g,"
          + " format(NULL, 'a') AS h",
      // widths, from the format and from an argument
      "SELECT format('|%10s|', 'foo') AS a, format('|%-10s|', 'foo') AS b, format('|%*s|', 6, 'x') AS c, format('|%*s|', -6, 'x') AS d,"
          + " format('|%-*s|', 6, 'x') AS e, format('|%3$*1$s|', 5, 'z', 'y') AS f, format('|%2s|', 'long') AS g,"
          + " format('|%5L|', 'a') AS h, format('|%5s|', NULL) AS i, format('|%*s|', NULL, 'x') AS j, format('%-s|', 'x') AS k,"
          + " format('%--5s|', 'x') AS l",
      // values of other types, as their output functions write them
      "SELECT format('%s %s %s %s', 1.50, 1 = 1, ARRAY[1, 2], '{\"a\": 1}'::jsonb) AS a, format('%s', 3.0::float8) AS b,"
          + " format('%s', date '2026-01-05') AS c, format('%s', timestamp '2026-01-05 10:00') AS d");

  @Test
  void formatAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT format('%s')", "22023");
        sameError(postgres, arcade, "SELECT format('%s %s', 'a')", "22023");
        sameError(postgres, arcade, "SELECT format('%x', 1)", "22023");
        sameError(postgres, arcade, "SELECT format('abc %')", "22023");
        sameError(postgres, arcade, "SELECT format('%1$', 1)", "22023");
        sameError(postgres, arcade, "SELECT format('%0$s', 1)", "22023");
        sameError(postgres, arcade, "SELECT format('%*1s', 1, 2)", "22023");
        sameError(postgres, arcade, "SELECT format('%5$s', 1)", "22023");
        sameError(postgres, arcade, "SELECT format('%I', NULL)", "22004");
        sameError(postgres, arcade, "SELECT format()", "42883");
        sameError(postgres, arcade, "SELECT format(1, 2)", "42883");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
