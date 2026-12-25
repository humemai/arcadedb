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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code CREATE INDEX} with {@code CONCURRENTLY}, {@code DESC}, a {@code WHERE} clause, and a pattern operator class, against
 * PostgreSQL 18 (fork issue #380): the setup of LangGraph and the indexes of an agent's memory run, the catalog shows each index
 * as it was written, and what would change the meaning of an index stays refused.
 */
class PostgreSQLCreateIndexOptionsTest extends PostgreSQLSideBySideTestBase {
  /**
   * What the {@code setup()} of langgraph-checkpoint-postgres 3.2.1 sends for its index and its store, as the agent measure
   * recorded it ({@code L63}, {@code L68}, and {@code L81} to {@code L84} of {@code agentmeasure/corpus.sql}).
   */
  private static final List<String> LANGGRAPH = List.of(//
      """
          CREATE TABLE IF NOT EXISTS checkpoints (
              thread_id TEXT NOT NULL,
              checkpoint_ns TEXT NOT NULL DEFAULT '',
              checkpoint_id TEXT NOT NULL,
              parent_checkpoint_id TEXT,
              type TEXT,
              checkpoint JSONB NOT NULL,
              metadata JSONB NOT NULL DEFAULT '{}',
              PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id)
          );""", //
      "CREATE INDEX CONCURRENTLY IF NOT EXISTS checkpoints_thread_id_idx ON checkpoints(thread_id);", //
      """
          CREATE TABLE IF NOT EXISTS store (
              -- 'prefix' represents the doc's 'namespace'
              prefix text NOT NULL,
              key text NOT NULL,
              value jsonb NOT NULL,
              created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
              updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (prefix, key)
          );""", //
      """
          -- For faster lookups by prefix
          CREATE INDEX CONCURRENTLY IF NOT EXISTS store_prefix_idx ON store USING btree (prefix text_pattern_ops);""", //
      """
          -- Add expires_at column to store table
          ALTER TABLE store
          ADD COLUMN IF NOT EXISTS expires_at TIMESTAMP WITH TIME ZONE,
          ADD COLUMN IF NOT EXISTS ttl_minutes INT;""", //
      """
          -- Add indexes for efficient TTL sweeping
          CREATE INDEX IF NOT EXISTS idx_store_expires_at ON store (expires_at)
          WHERE expires_at IS NOT NULL;""");

  /** The statements of the issue that run, and one partial index of the soft delete of a memory. */
  private static final List<String> MEMORY = List.of(//
      "CREATE TABLE memories (id bigserial PRIMARY KEY, user_id text, kind text, content text, created_at timestamptz,"
          + " deleted_at timestamptz, n int)", //
      "CREATE INDEX CONCURRENTLY IF NOT EXISTS memories_kind ON memories (kind)", //
      "CREATE INDEX IF NOT EXISTS memories_user_created ON memories (user_id, created_at DESC)", //
      "CREATE INDEX memories_live ON memories (content) WHERE deleted_at IS NULL AND (kind = 'fact' OR kind IS NULL)");

  /** How the catalog shows the indexes of a table, without their names: one of {@code CREATE INDEX} has the engine's. */
  private static final List<String> DEFINITIONS = List.of(//
      "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = '%s'",
      "SELECT pg_get_indexdef(i.indexrelid, 0, true) AS def, i.indoption FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid"
          + " WHERE c.relname = '%s'");

  @Test
  void theSetupOfLangGraphRuns() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        // setup() runs on every start, so twice
        for (int round = 0; round < 2; round++)
          for (final String statement : LANGGRAPH)
            both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        both(postgres, arcade, "INSERT INTO store (prefix, key, value, expires_at) VALUES ('users.a', '1', '{}',"
            + " '2026-01-01 00:00:00+00'), ('users.a', '2', '{}', NULL), ('users.b', '3', '{}', '2026-02-01 00:00:00+00')");
        sameValues(postgres, arcade, "SELECT key FROM store WHERE expires_at IS NOT NULL ORDER BY key");
        sameValues(postgres, arcade, "SELECT key FROM store WHERE expires_at IS NULL ORDER BY key");
        sameValues(postgres, arcade, "SELECT key FROM store WHERE prefix LIKE 'users.a%' ORDER BY key");
        for (final String table : List.of("checkpoints", "store"))
          for (final String query : DEFINITIONS)
            compare(query.formatted(table), definitions(postgres, query.formatted(table)),
                definitions(arcade, query.formatted(table)));
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void theIndexesOfAMemoryRunAndShowAsWritten() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : MEMORY)
          both(postgres, arcade, statement);
        both(postgres, arcade, "INSERT INTO memories (user_id, kind, content, created_at, deleted_at) VALUES"
            + " ('u', 'fact', 'a', '2026-01-01 00:00:00+00', NULL), ('u', 'fact', 'b', '2026-02-01 00:00:00+00', NULL),"
            + " ('u', NULL, 'c', '2026-03-01 00:00:00+00', '2026-03-02 00:00:00+00')");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        sameValues(postgres, arcade, "SELECT content FROM memories WHERE user_id = 'u' ORDER BY created_at DESC");
        sameValues(postgres, arcade, "SELECT content FROM memories WHERE deleted_at IS NULL ORDER BY content");
        for (final String query : DEFINITIONS)
          compare(query.formatted("memories"), definitions(postgres, query.formatted("memories")),
              definitions(arcade, query.formatted("memories")));
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  /**
   * The condition of each partial index as {@code pg_get_expr} prints it from {@code pg_index.indpred} (fork issue #413), and
   * whether a non-partial index has none, by table and first column: an index of the engine has the engine's name. The node tree
   * that PostgreSQL keeps in {@code indpred} itself is not compared.
   */
  private static final String PREDICATES = "SELECT t.relname, pg_get_indexdef(i.indexrelid, 1, true) AS first, i.indpred IS NULL"
      + " AS whole, pg_get_expr(i.indpred, i.indrelid), pg_get_expr(i.indpred, i.indrelid, true) AS pretty FROM pg_index i"
      + " JOIN pg_class t ON t.oid = i.indrelid WHERE t.relname IN ('store', 'memories') AND NOT i.indisprimary ORDER BY 1, 2";

  /**
   * What SQLAlchemy reflects of the indexes of a table, without their names: the condition of a partial index reads
   * {@code indpred}.
   */
  private static final String REFLECTION = """
      import sys
      import psycopg
      from sqlalchemy import create_engine, inspect

      engine = create_engine("postgresql+psycopg://", creator=lambda: psycopg.connect(sys.argv[1]))
      inspector = inspect(engine)
      for table in ("store", "memories"):
          for index in sorted(inspector.get_indexes(table), key=lambda index: index["column_names"]):
              print(table, index["column_names"], index["dialect_options"].get("postgresql_where"))
      """;

  @Test
  void theConditionOfAPartialIndexIsReadFromIndpred() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : LANGGRAPH)
          both(postgres, arcade, statement);
        for (final String statement : MEMORY)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        sameValues(postgres, arcade, PREDICATES);
        python(container, REFLECTION);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void concurrentlyRefusesATransactionBlock() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("");
          final Connection postgresSimple = postgres(container, "?preferQueryMode=simple");
          final Connection arcadeSimple = arcade("?preferQueryMode=simple")) {
        both(postgres, arcade, MEMORY.get(0));
        final String concurrently = "CREATE INDEX CONCURRENTLY memories_n ON memories (n)";

        // a block of JDBC
        for (final Connection connection : List.of(postgres, arcade)) {
          connection.setAutoCommit(false);
          compare("in a block: " + connection.getMetaData().getURL(), "25001", state(connection, concurrently));
          connection.rollback();
          connection.setAutoCommit(true);
        }
        // after a write before the same Sync
        sameError(postgres, arcade, "INSERT INTO memories (n) VALUES (1); " + concurrently, "25001");
        // a simple query message with several statements, wherever it is in the message
        sameError(postgresSimple, arcadeSimple, concurrently + "; SELECT 1", "25001");
        sameError(postgresSimple, arcadeSimple, "SELECT 1; " + concurrently, "25001");
        sameValues(postgres, arcade, "SELECT count(*) FROM memories");

        // PostgreSQL runs one that comes first in the messages before a Sync; the language refuses it, as it does DROP
        compare("first of a run", "00000 25001",
            state(postgres, concurrently + "; SELECT 1") + " " + state(arcade, concurrently + "; SELECT 1"));
        run(postgres, "DROP INDEX memories_n");
        // after a read before the same Sync PostgreSQL refuses it; the language has no trace of the read, and runs it
        compare("after a read of a run", "25001 00000",
            state(postgres, "SELECT count(*) FROM memories; " + concurrently) + " " + state(arcade,
                "SELECT count(*) FROM memories; " + concurrently));
        run(arcade, "DROP INDEX memories_n");

        // on its own it runs
        both(postgres, arcade, concurrently);
        both(postgres, arcade, "DROP INDEX memories_n");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void whatWouldChangeTheMeaningStaysRefused() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE EXTENSION IF NOT EXISTS vector");
        both(postgres, arcade, MEMORY.get(0));
        both(postgres, arcade, "CREATE TABLE facts (id int PRIMARY KEY, embedding vector(3))");

        // PostgreSQL runs these; a unique partial index and an expression index accept other rows than the engine's would
        final String[][] refusedHere = {
            { "CREATE UNIQUE INDEX IF NOT EXISTS memories_live_content ON memories (user_id, content) WHERE deleted_at IS NULL",
                "A unique index with a WHERE clause" },
            { "CREATE INDEX IF NOT EXISTS memories_lower_content ON memories (lower(content))", "An index on an expression" },
            { "CREATE INDEX memories_n_first ON memories (n NULLS FIRST)", "NULLS" } };
        for (final String[] each : refusedHere) {
          compare(each[0], "00000", state(postgres, each[0]));
          refused(arcade, each[0], each[1]);
        }

        // and both refuse these
        sameError(postgres, arcade, "CREATE INDEX ON facts USING hnsw (embedding vector_l2_ops DESC)", "0A000");
        sameError(postgres, arcade, "CREATE INDEX ON memories (n) WHERE kind", "42804");
        sameError(postgres, arcade, "CREATE INDEX ON memories (n) WHERE nope > 1", "42703");
        sameError(postgres, arcade, "CREATE INDEX ON memories (n) WHERE count(*) > 1", "42803");
        sameError(postgres, arcade, "CREATE INDEX ON memories (n) WHERE n IN (SELECT 1)", "0A000");
        sameError(postgres, arcade, "CREATE INDEX ON memories (n) WHERE created_at > now()", "42P17");
        sameError(postgres, arcade, "CREATE INDEX ON memories (n text_pattern_ops)", "42804");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  /** The rows of the query, sorted, each with its values joined and without the name of the index. */
  private static String definitions(final Connection connection, final String query) throws SQLException {
    final List<String> found = new ArrayList<>();
    try (final Statement statement = connection.createStatement(); final ResultSet rows = statement.executeQuery(query)) {
      while (rows.next()) {
        final StringBuilder row = new StringBuilder();
        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++)
          row.append(i > 1 ? " | " : "").append(rows.getString(i));
        found.add(row.toString().replaceFirst("^(CREATE (UNIQUE )?INDEX )\\S+ ON ", "$1ON "));
      }
    }
    Collections.sort(found);
    return String.join("\n", found) + "\n";
  }
}
