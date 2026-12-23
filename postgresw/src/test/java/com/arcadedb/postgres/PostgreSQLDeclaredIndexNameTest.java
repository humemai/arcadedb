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
 * An index that {@code CREATE INDEX} makes is listed under the name the statement gave, against PostgreSQL 18 (fork issue #424):
 * SQLAlchemy and Alembic autogenerate compare these names with their models. The name of the engine's index stays internal.
 */
class PostgreSQLDeclaredIndexNameTest extends PostgreSQLSideBySideTestBase {
  /** The table of LangGraph's store and its index ({@code L84} of {@code agentmeasure/corpus.sql}, without the condition). */
  private static final List<String> STORE = List.of(//
      "CREATE TABLE store (prefix text NOT NULL, key text NOT NULL, value jsonb NOT NULL, expires_at timestamptz,"
          + " PRIMARY KEY (prefix, key))", //
      "CREATE INDEX IF NOT EXISTS idx_store_expires_at ON store (expires_at)", //
      "CREATE UNIQUE INDEX store_key_idx ON store (key)");

  /** The indexes of the table as the catalog shows them. */
  private static final List<String> CATALOG = List.of(//
      "SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'store' ORDER BY 1",
      "SELECT c.relname, pg_get_indexdef(i.indexrelid), i.indisunique, i.indisprimary FROM pg_index i"
          + " JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_class t ON t.oid = i.indrelid WHERE t.relname = 'store' ORDER BY 1",
      "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.relkind = 'i'"
          + " AND n.nspname = 'public' ORDER BY 1",
      "SELECT 'idx_store_expires_at'::regclass::oid = i.indexrelid FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid"
          + " WHERE c.relname = 'idx_store_expires_at'");

  @Test
  void anIndexIsListedUnderTheNameThatCreateIndexGave() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : STORE)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        for (final String query : CATALOG)
          sameValues(postgres, arcade, query);

        // the name goes with DROP INDEX, and the listing follows
        both(postgres, arcade, "DROP INDEX idx_store_expires_at");
        for (final String query : CATALOG.subList(0, 3))
          sameValues(postgres, arcade, query);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}

