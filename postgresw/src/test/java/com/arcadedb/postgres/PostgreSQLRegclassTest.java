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
 * {@code to_regclass} and the {@code regclass} cast in a statement of the language, against PostgreSQL 18 (fork issue #247): an
 * agent asks whether a table exists with them ({@code C11}, {@code K023}, and {@code K274} of {@code agentmeasure/corpus.sql}).
 */
class PostgreSQLRegclassTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SCHEMA = List.of(//
      "CREATE TABLE users (id serial PRIMARY KEY, name text)", //
      "CREATE TABLE memory_tags (memory_id integer, tag text)", //
      "CREATE INDEX users_name_idx ON users (name)", //
      "INSERT INTO users (name) VALUES ('a'), ('b')");

  private static final List<String> QUERIES = List.of(//
      "SELECT to_regclass('public.users') IS NOT NULL AS users_exists, to_regclass('public.nope') IS NOT NULL AS nope_exists",
      "SELECT to_regclass('public.users') IS NOT NULL AS has_table",
      "SELECT to_regclass('memory_tags')::text AS name, to_regclass('missing') IS NULL AS missing",
      "SELECT to_regclass('users'), 'users'::regclass::text, 'public.users'::regclass::text, CAST('memory_tags' AS regclass)::text",
      "SELECT to_regclass('users_name_idx')::text, to_regclass('users_id_seq')::text, to_regclass('USERS')::text,"
          + " to_regclass('\"Users\"') IS NULL",
      "SELECT to_regclass('users') = 'users'::regclass, to_regclass('users') = to_regclass('memory_tags')",
      "SELECT name FROM users WHERE to_regclass('public.users') IS NOT NULL ORDER BY name",
      "SELECT to_regclass(NULL) IS NULL");

  @Test
  void toRegclassAndTheRegclassCastAnswerAsPostgreSQL() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SCHEMA)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        for (final String query : QUERIES)
          sameValues(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT 'nope'::regclass", "42P01");
        sameError(postgres, arcade, "SELECT 'public.nope'::regclass::text", "42P01");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
