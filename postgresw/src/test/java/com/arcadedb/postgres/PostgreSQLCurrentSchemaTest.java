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
import java.sql.DriverManager;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code current_schema} of a {@code postgresql} connection against PostgreSQL 18 (fork issue #377), in both query modes of the
 * protocol: it answers {@code public}, the schema that the catalog lists the tables in, alone and inside a query. A {@code sql}
 * connection answers the name of the database, as before.
 */
class PostgreSQLCurrentSchemaTest extends PostgreSQLSideBySideTestBase {
  /** The statement alone, which the protocol answers itself. */
  private static final List<String> ALONE = List.of("SELECT current_schema()", "select current_schema() ;", "SELECT CURRENT_SCHEMA",
      "SELECT current_schema() AS schema", "SELECT current_schema AS \"Schema\"", "SELECT pg_catalog.current_schema()",
      "SELECT CURRENT_SCHEMA();");

  /** The function inside a query, over the catalog, over a table, and over neither. */
  private static final List<String> INSIDE = List.of(//
      "SELECT current_schema() || '.memories'",//
      "SELECT upper(current_schema()), length(CURRENT_SCHEMA)",//
      "SELECT current_schema(), CURRENT_SCHEMA",//
      "SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema() ORDER BY table_name",//
      "SELECT table_name FROM information_schema.tables WHERE table_schema = CURRENT_SCHEMA ORDER BY table_name",//
      "SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'memories'"
          + " ORDER BY ordinal_position",//
      "SELECT c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
          + " WHERE n.nspname = current_schema() AND c.relkind = 'r'",//
      "SELECT content, current_schema(), CURRENT_SCHEMA FROM memories ORDER BY id",//
      "SELECT content FROM memories WHERE current_schema() = 'public' ORDER BY id",//
      "SELECT content FROM memories WHERE pg_catalog.current_schema() = 'public' ORDER BY id");

  @Test
  void currentSchemaAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE memories (id bigint PRIMARY KEY, content text)");
        both(postgres, arcade, "INSERT INTO memories VALUES (1, 'a'), (2, 'b')");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
      for (final String mode : List.of("", "?preferQueryMode=simple"))
        try (final Connection postgres = postgres(container, mode); final Connection arcade = arcade(mode)) {
          for (final String query : ALONE)
            sameValues(postgres, arcade, query);
          for (final String query : INSIDE)
            sameValues(postgres, arcade, query);
          // pgjdbc asks the same on its own
          assertThat(arcade.getSchema()).isEqualTo(postgres.getSchema()).isEqualTo("public");
          sameError(postgres, arcade, "SELECT current_schema(1)", "42883");
          // a search_path that leaves every schema out has no current schema
          both(postgres, arcade, "SET search_path TO app");
          sameValues(postgres, arcade, "SELECT current_schema()");
          both(postgres, arcade, "RESET search_path");
          sameValues(postgres, arcade, "SELECT current_schema()");
          // the regression file expressions: a path with no schema that exists, and one with only the catalog
          both(postgres, arcade, "SET search_path = 'notme'");
          sameValues(postgres, arcade, "SELECT current_schema");
          both(postgres, arcade, "SET search_path = 'pg_catalog'");
          sameValues(postgres, arcade, "SELECT current_schema");
          both(postgres, arcade, "RESET search_path");
          sameValues(postgres, arcade, "SELECT current_schema");
        }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  @Test
  void aSqlConnectionStillAnswersTheNameOfTheDatabase() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    for (final String mode : List.of("", "?preferQueryMode=simple"))
      try (final Connection sql = DriverManager.getConnection(getServerPostgresJdbcUrl() + mode, properties)) {
        for (final String query : List.of("SELECT current_schema()", "SELECT CURRENT_SCHEMA AS s"))
          assertThat(answer(sql, query, false)).contains("    " + getDatabaseName() + "|\n");
      }
  }
}
