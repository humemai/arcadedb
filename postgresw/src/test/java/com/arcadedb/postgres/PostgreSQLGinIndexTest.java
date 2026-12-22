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
 * {@code CREATE INDEX ... USING gin} over a {@code jsonb} column against PostgreSQL 18 (fork issue #411): the index of the vector
 * store of LangChain and of an agent's memory run, the engine builds nothing and answers the same, the catalog shows each index as
 * it was written, and {@code gin} over a column of another type is refused with PostgreSQL's SQLSTATE.
 */
class PostgreSQLGinIndexTest extends PostgreSQLSideBySideTestBase {
  /**
   * The table of the vector store of langchain-postgres and its index ({@code L97} and {@code L98} of
   * {@code agentmeasure/corpus.sql}), without the foreign key to its collection table, whose {@code json} column is fork issue #388,
   * and with the dimensions of the vector written.
   */
  private static final List<String> LANGCHAIN = List.of(//
      "CREATE EXTENSION IF NOT EXISTS vector", //
      "CREATE TABLE langchain_pg_embedding (id VARCHAR NOT NULL, collection_id UUID, embedding VECTOR(3), document VARCHAR,"
          + " cmetadata JSONB, PRIMARY KEY (id))", //
      "CREATE INDEX ix_cmetadata_gin ON langchain_pg_embedding USING gin (cmetadata jsonb_path_ops)");

  /** The memory of the agent measure ({@code M07}), with the other operator class and the default name. */
  private static final List<String> MEMORY = List.of(//
      "CREATE TABLE IF NOT EXISTS entities (id BIGSERIAL PRIMARY KEY, name TEXT NOT NULL UNIQUE, type TEXT NOT NULL,"
          + " metadata JSONB NOT NULL DEFAULT '{}'::jsonb, tags text[], n int)", //
      "CREATE INDEX IF NOT EXISTS idx_entities_metadata ON entities USING gin (metadata)", //
      "CREATE INDEX IF NOT EXISTS idx_entities_metadata ON entities USING gin (metadata)", //
      "CREATE INDEX ON entities USING gin (metadata jsonb_ops)", //
      "CREATE INDEX entities_typed ON entities USING GIN (metadata jsonb_path_ops) WHERE type = 'person'");

  /** The gin indexes of a table as the catalog shows them. */
  private static final List<String> CATALOG = List.of(//
      "SELECT indexname, indexdef FROM pg_indexes WHERE tablename = '%s' AND indexdef LIKE '%% USING gin %%' ORDER BY 1",
      "SELECT c.relname, a.amname, pg_get_indexdef(i.indexrelid, 0, true), i.indisunique, i.indnatts, i.indoption"
          + " FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid JOIN pg_am a ON a.oid = c.relam"
          + " JOIN pg_class t ON t.oid = i.indrelid WHERE t.relname = '%s' AND a.amname = 'gin' ORDER BY 1");

  @Test
  void theGinIndexesOfLangChainAndOfAMemoryRun() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : LANGCHAIN)
          both(postgres, arcade, statement);
        for (final String statement : MEMORY)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        sameError(postgres, arcade, LANGCHAIN.get(2), "42P07");

        both(postgres, arcade, "INSERT INTO langchain_pg_embedding (id, embedding, document, cmetadata) VALUES"
            + " ('a', '[1,0,0]', 'one', '{\"topic\": \"x\", \"page\": 1}'), ('b', '[0,1,0]', 'two', '{\"topic\": \"y\"}'),"
            + " ('c', '[0,0,1]', 'three', NULL)");
        both(postgres, arcade, "INSERT INTO entities (name, type, metadata) VALUES ('Ada', 'person', '{\"role\": \"admin\"}'),"
            + " ('Bob', 'person', '{}'), ('Acme', 'company', '{\"role\": \"admin\"}')");
        for (final String query : List.of("SELECT id FROM langchain_pg_embedding WHERE cmetadata @> '{\"topic\": \"x\"}' ORDER BY id",
            "SELECT id FROM langchain_pg_embedding WHERE cmetadata ->> 'topic' = 'y' ORDER BY id",
            "SELECT name FROM entities WHERE metadata @> '{\"role\": \"admin\"}' ORDER BY name",
            "SELECT count(*) FROM entities WHERE metadata = '{}'"))
          sameValues(postgres, arcade, query);

        for (final String table : List.of("langchain_pg_embedding", "entities"))
          for (final String query : CATALOG)
            sameValues(postgres, arcade, query.formatted(table));

        // DROP INDEX takes the name, and the name is free again
        both(postgres, arcade, "DROP INDEX ix_cmetadata_gin");
        both(postgres, arcade, "DROP INDEX IF EXISTS ix_cmetadata_gin");
        both(postgres, arcade, LANGCHAIN.get(2));
        // a dropped column takes its index, as in PostgreSQL
        both(postgres, arcade, "ALTER TABLE langchain_pg_embedding DROP COLUMN cmetadata");
        both(postgres, arcade, "ALTER TABLE entities RENAME COLUMN metadata TO meta");
        for (final String table : List.of("langchain_pg_embedding", "entities"))
          for (final String query : CATALOG)
            sameValues(postgres, arcade, query.formatted(table));
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void ginOverAnotherTypeIsRefusedAsInPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, MEMORY.get(0));
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (name)", "42704");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (n)", "42704");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (metadata, name)", "42704");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (name jsonb_path_ops)", "42804");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (metadata text_pattern_ops)", "42704");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (metadata DESC)", "0A000");
        sameError(postgres, arcade, "CREATE UNIQUE INDEX ON entities USING gin (metadata)", "0A000");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (nope)", "42703");
        sameError(postgres, arcade, "CREATE INDEX ON entities USING gin (metadata) WHERE nope > 1", "42703");
        // PostgreSQL builds a gin index over an array; the language does not
        compare("gin over text[]", "00000", state(postgres, "CREATE INDEX entities_tags ON entities USING gin (tags)"));
        refused(arcade, "CREATE INDEX entities_tags ON entities USING gin (tags)", "gin");
        sameValues(postgres, arcade, "SELECT count(*) FROM pg_indexes WHERE tablename = 'entities' AND indexdef LIKE '% USING gin %'"
            + " AND indexname <> 'entities_tags'");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
