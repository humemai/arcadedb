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
 * A statement of the language that joins {@code information_schema.columns} with {@code pg_attribute} and {@code pg_attrdef}, against
 * PostgreSQL 18 (fork issue #247): an ORM reads the formatted type and the default of each column with it ({@code C26} of
 * {@code agentmeasure/corpus.sql}), naming the table through {@code quote_ident} and a {@code regclass} cast.
 */
class PostgreSQLInformationSchemaJoinTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SCHEMA = List.of(//
      "CREATE TABLE users (id uuid PRIMARY KEY DEFAULT gen_random_uuid(), email text NOT NULL UNIQUE, full_name varchar(100),"
          + " is_active boolean NOT NULL DEFAULT true, created_at timestamp with time zone NOT NULL DEFAULT CURRENT_TIMESTAMP)",
      "CREATE TABLE tags (id serial PRIMARY KEY, label varchar(32) NOT NULL, weight integer DEFAULT 0)");

  /** C26 of the agent measure, as the ORM sends it, and the same statement for a table with a {@code serial} column. */
  private static final String C26 = "SELECT info.table_name, info.column_name, format_type(att.atttypid, att.atttypmod) AS formatted_type,"
      + " info.data_type, info.udt_name, pg_get_expr(attdef.adbin, attdef.adrelid) AS column_default, info.is_nullable,"
      + " info.is_identity, info.character_maximum_length FROM information_schema.columns info JOIN pg_attribute att"
      + " ON att.attname = info.column_name AND att.attrelid = (quote_ident(info.table_schema) || '.' || quote_ident(info.table_name))::regclass"
      + " LEFT OUTER JOIN pg_attrdef attdef ON attdef.adrelid = att.attrelid AND attdef.adnum = att.attnum"
      + " WHERE info.table_schema = 'public' AND info.table_name = '%s' ORDER BY info.ordinal_position";

  private static final List<String> QUERIES = List.of(//
      C26.formatted("users"), //
      C26.formatted("tags"), //
      "SELECT a.attname FROM pg_attribute a WHERE a.attrelid = (quote_ident('public') || '.' || quote_ident('users'))::regclass"
          + " AND a.attnum > 0 ORDER BY a.attnum");

  @Test
  void informationSchemaJoinedWithTheCatalogAnswersAsPostgreSQL() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SCHEMA)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        for (final String query : QUERIES)
          sameValues(postgres, arcade, query);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
