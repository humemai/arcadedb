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
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The session functions inside a query: {@code current_user}, {@code session_user}, {@code user}, {@code current_role},
 * {@code current_database()}, {@code current_catalog}, and {@code version()}, against PostgreSQL 18 (fork issue #242). Alone, the
 * wire answers them already. The names of the user and of the database differ by design (PostgreSQL's {@code postgres} and
 * {@code sidebyside}, ArcadeDB's {@code root} and the database's name), so they are compared with each name in its place.
 */
class PostgreSQLSessionFunctionTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE t (id int PRIMARY KEY, owner text)",
      "INSERT INTO t VALUES (1, 'postgres'), (2, 'root')");

  private static final List<String> QUERIES = List.of(
      "SELECT current_user = session_user AS a, user = current_user AS b, current_role = current_user AS c,"
          + " length(current_user) > 0 AS d, count(*) FROM t",
      "SELECT current_database() = current_catalog AS a, current_database() IS NOT NULL AS b, count(*) FROM t",
      "SELECT version() LIKE 'PostgreSQL%' AS a, count(*) FROM t",
      "SELECT version() LIKE 'PostgreSQL%'",
      "SELECT id FROM t WHERE current_user IS NOT NULL AND session_user <> '' ORDER BY id");

  // the names in their places: the agent measure (W89, G12, K266) and the forms of the keywords
  private static final List<String> NAMED = List.of(
      "SELECT current_user, current_database(), current_schema()",
      "SELECT current_database(), count(*) FROM t",
      "SELECT current_database() AS db, current_schema() AS schema, current_user AS name",
      "SELECT session_user, current_user FROM t WHERE id = 1",
      "SELECT current_catalog AS c, user AS u, current_role AS r, pg_catalog.current_database() AS d FROM t ORDER BY id");

  @Test
  void sessionFunctionsAnswerInsideAQuery() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        for (final String query : NAMED)
          compare(query, named(answer(postgres, query, false), "postgres", "sidebyside"),
              named(answer(arcade, query, false), "root", getDatabaseName()));
        // inside a query, version() is the text that the wire answers for it alone
        compare("version()", answer(arcade, "SELECT version()", false), answer(arcade, "SELECT version() FROM t WHERE id = 1", false));
        refused(arcade, "SELECT system_user FROM t", "current_user");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static String named(final String answer, final String user, final String database) {
    // a cell starts a row, after its indent, or follows a bar, and a bar ends it
    return answer.replaceAll("(?m)(?<=^    |\\|)" + Pattern.quote(user) + "(?=\\|)", "USER")
        .replaceAll("(?m)(?<=^    |\\|)" + Pattern.quote(database) + "(?=\\|)", "DATABASE");
  }
}
