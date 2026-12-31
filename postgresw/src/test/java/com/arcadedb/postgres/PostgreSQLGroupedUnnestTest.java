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
 * {@code unnest} in the select list of a query that groups by it, which PostgreSQL expands before it groups, against PostgreSQL 18
 * (fork issue #242).
 */
class PostgreSQLGroupedUnnestTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE facts (id int PRIMARY KEY, tags text[], n int)",
      "INSERT INTO facts VALUES (1, ARRAY['a', 'b'], 10), (2, ARRAY['b'], 20), (3, NULL, 30), (4, '{}', 40),"
          + " (5, ARRAY['c', 'b', 'c'], 50)");

  private static final List<String> QUERIES = List.of(
      // statement M50 of the agent measure
      "SELECT unnest(tags) AS tag, count(*) FROM facts GROUP BY tag ORDER BY count(*) DESC, tag",
      // the place in the select list, other aggregates, WHERE, HAVING, and a second key
      "SELECT unnest(tags) AS tag, count(*) FROM facts GROUP BY 1 ORDER BY 1",
      "SELECT unnest(tags) AS tag, count(*) AS c, sum(n) AS s FROM facts WHERE id < 5 GROUP BY tag HAVING count(*) > 1 ORDER BY tag",
      "SELECT id, unnest(tags) AS tag, count(*) FROM facts GROUP BY 1, 2 ORDER BY 1, 2");

  @Test
  void unnestThatTheQueryGroupsByAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        // PostgreSQL expands an array that the query does not group by after the grouping, which unnest in FROM cannot do
        refused(arcade, "SELECT unnest(tags), count(*) FROM facts GROUP BY tags", "write unnest in FROM");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
