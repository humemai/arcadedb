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
 * Catalog queries that filter by the name of the database or of the schema, which {@code current_database()} and
 * {@code current_schema()} answer, against PostgreSQL 18: K267 of the agent measure answered no row, because the function gave the
 * name of the schema. Each query counts or lists what the name finds, so the names themselves need not be equal on both sides.
 */
class PostgreSQLCatalogNameFilterTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE a (id int PRIMARY KEY, name text UNIQUE)",
      "CREATE VIEW v AS SELECT id FROM a");

  private static final List<String> QUERIES = List.of(
      "SELECT 1 AS found FROM pg_database WHERE datname = current_database()",
      "SELECT 1 AS found FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database()",
      "SELECT 1 AS found FROM pg_database WHERE datname = current_catalog",
      "SELECT count(*) AS n FROM pg_database WHERE datname = 'public'",
      "SELECT table_name FROM information_schema.tables WHERE table_catalog = current_database() AND table_schema = 'public'"
          + " AND table_type = 'BASE TABLE' ORDER BY table_name",
      "SELECT column_name FROM information_schema.columns WHERE table_catalog = current_database() AND udt_catalog = current_catalog"
          + " AND table_name = 'a' ORDER BY ordinal_position",
      "SELECT table_name FROM information_schema.views WHERE table_catalog = current_database() AND table_schema = 'public'",
      "SELECT constraint_type FROM information_schema.table_constraints WHERE constraint_catalog = current_database()"
          + " AND table_catalog = current_database() AND table_name = 'a' AND constraint_type IN ('PRIMARY KEY', 'UNIQUE') ORDER BY 1",
      "SELECT column_name FROM information_schema.key_column_usage WHERE table_catalog = current_database()"
          + " AND constraint_catalog = current_database() AND table_name = 'a' ORDER BY 1",
      "SELECT schema_name FROM information_schema.schemata WHERE catalog_name = current_database() AND schema_name = 'public'",
      "SELECT count(*) AS n FROM information_schema.tables WHERE table_catalog = 'public'",
      "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = current_schema()"
          + " AND c.relkind = 'r'",
      "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ANY(current_schemas(false))"
          + " AND c.relkind = 'r'");

  @Test
  void aFilterByTheNameOfTheDatabaseOrOfTheSchemaFindsItsRows() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          sameValues(postgres, arcade, query);
        // a search_path without the schema leaves the connection without a current one; the views of information_schema are
        // refused then, as every table is
        both(postgres, arcade, "SET search_path TO app");
        for (final String query : QUERIES)
          if (query.contains("pg_"))
            sameValues(postgres, arcade, query);
        // a schema of the catalog before the one of the tables
        both(postgres, arcade, "SET search_path TO pg_catalog, public");
        for (final String schemas : List.of("current_schemas(false)", "current_schemas(true)", "ARRAY[current_schema()]"))
          sameValues(postgres, arcade, "SELECT n.nspname FROM pg_namespace n WHERE n.nspname = ANY(" + schemas + ") ORDER BY n.nspname");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
