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
 * The indexes that the catalog of a {@code postgresql} connection lists for a table with a foreign key, against PostgreSQL 18
 * (fork issue #379): PostgreSQL has none over the referring columns until {@code CREATE INDEX} makes one.
 */
class PostgreSQLForeignKeyIndexTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> TABLES = List.of(//
      "CREATE TABLE memories (id bigserial PRIMARY KEY, content text)",
      "CREATE TABLE memory_tags (memory_id bigint NOT NULL REFERENCES memories(id) ON DELETE CASCADE, tag text NOT NULL,"
          + " PRIMARY KEY (memory_id, tag))",
      "CREATE TABLE notes (id int PRIMARY KEY, memory bigint REFERENCES memories, parent int REFERENCES notes)",
      "CREATE TABLE loose (memory bigint REFERENCES memories, note int)");

  private static final List<String> QUERIES = List.of(//
      "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'memory_tags' ORDER BY indexname",
      "SELECT tablename, indexname FROM pg_indexes WHERE schemaname = 'public' ORDER BY tablename, indexname",
      "SELECT t.relname, c.relname, i.indisunique FROM pg_catalog.pg_index i, pg_catalog.pg_class c, pg_catalog.pg_class t"
          + " WHERE c.oid = i.indexrelid AND t.oid = i.indrelid AND t.relname IN ('memories', 'memory_tags', 'notes', 'loose')"
          + " ORDER BY t.relname, c.relname",
      "SELECT relname, relhasindex FROM pg_catalog.pg_class WHERE relname IN ('memories', 'memory_tags', 'notes', 'loose')"
          + " ORDER BY relname");

  /** How many indexes the table has: the name of one that {@code CREATE INDEX} made is that of the engine. */
  private static final String COUNT = "SELECT indisunique, indisprimary FROM pg_catalog.pg_index"
      + " WHERE indrelid = '%s'::regclass ORDER BY indisprimary, indisunique";

  @Test
  void aForeignKeyAddsNoIndexToTheCatalog() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String table : TABLES)
          both(postgres, arcade, table);
        both(postgres, arcade, "ALTER TABLE loose ADD CONSTRAINT loose_note FOREIGN KEY (note) REFERENCES notes (id)");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        for (final String query : QUERIES)
          sameValues(postgres, arcade, query);

        // an index that a statement makes over the referring column is listed, and goes with its name
        both(postgres, arcade, "CREATE INDEX notes_memory_idx ON notes (memory)");
        both(postgres, arcade, "CREATE INDEX memories_content ON memories (content)");
        for (final String table : List.of("memories", "notes", "loose"))
          sameValues(postgres, arcade, COUNT.formatted(table));
        both(postgres, arcade, "DROP INDEX notes_memory_idx");
        sameValues(postgres, arcade, COUNT.formatted("notes"));

        // the key still holds without a listed index
        sameError(postgres, arcade, "INSERT INTO notes VALUES (1, 99, NULL)", "23503");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
