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
 * The comments of {@code COMMENT ON} as clients read them from the catalog, and the sizes of the relations there, against PostgreSQL 18
 * (fork issue #852).
 */
class PostgreSQLCommentAndSizeTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE notes (id int PRIMARY KEY, body text)",
      "CREATE TABLE plain (id int PRIMARY KEY)", "CREATE INDEX notes_body_idx ON notes (body)", "CREATE VIEW short AS SELECT id FROM notes",
      "COMMENT ON TABLE notes IS 'it''s the memory'", "COMMENT ON COLUMN notes.body IS 'the text'",
      "COMMENT ON INDEX notes_body_idx IS 'for search'", "COMMENT ON VIEW short IS 'ids'", "INSERT INTO notes VALUES (1, 'a')");

  private static final List<String> QUERIES = List.of(
      "SELECT obj_description('notes'::regclass) AS a, col_description('notes'::regclass, 2) AS b",
      // psql \dt+ and \d+
      "SELECT c.relname, pg_catalog.obj_description(c.oid, 'pg_class') AS d FROM pg_catalog.pg_class c"
          + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' AND c.relkind IN ('r', 'v') ORDER BY 1",
      "SELECT a.attname, pg_catalog.col_description(a.attrelid, a.attnum) AS d FROM pg_catalog.pg_attribute a"
          + " WHERE a.attrelid = 'notes'::regclass AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum",
      // SQLAlchemy: get_table_comment and the comments of get_columns
      "SELECT c.relname, d.description FROM pg_catalog.pg_class c LEFT OUTER JOIN pg_catalog.pg_description d ON c.oid = d.objoid"
          + " AND d.objsubid = 0 AND d.classoid = 'pg_catalog.pg_class'::regclass WHERE c.relkind IN ('r', 'v') AND c.relname IN"
          + " ('notes', 'plain', 'short') ORDER BY 1",
      "SELECT a.attname, d.description FROM pg_catalog.pg_class c JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid"
          + " LEFT JOIN pg_catalog.pg_description d ON d.objoid = a.attrelid AND d.objsubid = a.attnum WHERE c.relname = 'notes'"
          + " AND a.attnum > 0 ORDER BY a.attnum",
      "SELECT c.relname, d.objsubid, d.description FROM pg_description d JOIN pg_class c ON c.oid = d.objoid"
          + " JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public' ORDER BY 1, 2",
      // the sizes themselves differ
      "SELECT c.relname, pg_total_relation_size(c.oid) > pg_relation_size(c.oid) AS t, pg_table_size(c.oid) > 0 AS r,"
          + " pg_size_pretty(pg_indexes_size(c.oid)) IS NOT NULL AS p FROM pg_class c WHERE c.relname = 'notes'",
      "SELECT pg_total_relation_size(quote_ident(c.relname)) = 0 AS z FROM pg_class c WHERE c.relname = 'short'",
      "SELECT obj_description('short'::regclass) AS d FROM pg_class c WHERE c.relname = 'short'",
      "SELECT pg_total_relation_size(c.oid) IS NULL AS n FROM pg_class c WHERE c.relname = 'short'",
      "SELECT pg_size_pretty(pg_database_size(datname)) IS NOT NULL AS p FROM pg_database WHERE datname = current_database()",
      "SELECT pg_total_relation_size('public.notes') > pg_relation_size('notes') AS t");

  private static final List<String> CONSTRAINTS_AND_SEQUENCES = List.of("CREATE TABLE owners (id int PRIMARY KEY)",
      "CREATE TABLE things (a int CONSTRAINT uq UNIQUE, b int CONSTRAINT positive CHECK (b > 0), c int REFERENCES owners,"
          + " d int NOT NULL)", "CREATE SEQUENCE counter", "CREATE TABLE numbered (id serial)",
      "COMMENT ON CONSTRAINT uq ON things IS 'unique'", "COMMENT ON CONSTRAINT positive ON things IS 'check'",
      "COMMENT ON CONSTRAINT things_c_fkey ON things IS 'key'", "COMMENT ON CONSTRAINT things_d_not_null ON things IS 'not null'",
      "COMMENT ON CONSTRAINT owners_pkey ON owners IS 'primary'", "COMMENT ON SEQUENCE counter IS 'own'",
      "COMMENT ON SEQUENCE numbered_id_seq IS 'serial'");

  private static final List<String> CONSTRAINT_AND_SEQUENCE_QUERIES = List.of(
      "SELECT conname, obj_description(oid, 'pg_constraint') AS a, obj_description(oid) AS b,"
          + " obj_description(oid, 'pg_class') AS c FROM pg_constraint WHERE conname IN ('uq', 'positive', 'things_c_fkey',"
          + " 'things_d_not_null', 'owners_pkey') ORDER BY 1",
      "SELECT c.conname, d.objsubid, d.description FROM pg_constraint c JOIN pg_description d ON d.objoid = c.oid"
          + " AND d.classoid = 'pg_constraint'::regclass ORDER BY 1",
      "SELECT c.relname, obj_description(c.oid, 'pg_class') AS a, d.description FROM pg_class c LEFT JOIN pg_description d"
          + " ON d.objoid = c.oid AND d.classoid = 'pg_class'::regclass WHERE c.relkind = 'S' ORDER BY 1",
      "SELECT obj_description('counter'::regclass) AS a, obj_description('numbered_id_seq'::regclass) AS b");

  @Test
  void aClientReadsTheCommentsOfConstraintsAndSequences() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : CONSTRAINTS_AND_SEQUENCES)
          both(postgres, arcade, statement);
        for (final String query : CONSTRAINT_AND_SEQUENCE_QUERIES)
          sameValues(postgres, arcade, query);
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  @Test
  void aClientReadsTheCommentsAndTheSizes() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          sameValues(postgres, arcade, query);
        // the name of a fork is read for each relation that is there
        sameError(postgres, arcade, "SELECT pg_relation_size(oid, 'nope') AS s FROM pg_class WHERE relname = 'notes'", "22023");
        sameError(postgres, arcade, "SELECT pg_relation_size(oid, 'MAIN') AS s FROM pg_class WHERE relname = 'notes'", "22023");
        sameValues(postgres, arcade, "SELECT pg_relation_size(oid, 'nope') AS s FROM pg_class WHERE relname = 'none'");
        sameValues(postgres, arcade, "SELECT pg_relation_size(oid, 'init') AS s FROM pg_class WHERE relname = 'notes'");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
