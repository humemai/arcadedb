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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A column of an enum type of the {@code postgresql} language against PostgreSQL 18 (fork issue #492, stage 2): the SQLSTATE of
 * every refusal on {@code INSERT}, {@code UPDATE} and {@code COPY}, the cast {@code 'x'::mood}, the labels a column returns, a
 * label added or renamed under a column that holds it, and what {@code pg_attribute} and {@code information_schema.columns} say.
 */
class PostgreSQLEnumColumnTest extends PostgreSQLSideBySideTestBase {
  @Test
  void writesAndCasts() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
        both(postgres, arcade, "CREATE TYPE other AS ENUM ('sad', 'x')");
        both(postgres, arcade, "CREATE TABLE person (id int PRIMARY KEY, m mood, t text)");
        both(postgres, arcade, "INSERT INTO person VALUES (1, 'sad', 'a'), (2, 'happy', 'b'), (3, NULL, 'c')");
        both(postgres, arcade, "INSERT INTO person VALUES (4, 'ok'::mood, 'd')");
        both(postgres, arcade, "INSERT INTO person (id, m) VALUES (5, 'ok'::text::mood)");
        both(postgres, arcade, "UPDATE person SET m = 'ok' WHERE id = 1");
        both(postgres, arcade, "UPDATE person SET m = NULL WHERE id = 2");
        sameValues(postgres, arcade, "SELECT id, m::text AS m FROM person ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, t FROM person WHERE m IS NULL ORDER BY id");
        sameValues(postgres, arcade, "SELECT m::text || '!' AS s FROM person WHERE id = 1");
        sameValues(postgres, arcade, "SELECT m || '!' AS s FROM person WHERE id = 1");
        sameValues(postgres, arcade, "SELECT m::varchar AS v FROM person WHERE id = 1");
        sameValues(postgres, arcade, "SELECT 'happy'::mood::text AS s");
        sameValues(postgres, arcade, "SELECT NULL::mood IS NULL AS s");
        sameValues(postgres, arcade, "SELECT m FROM person WHERE id = 4");
        sameValues(postgres, arcade, "SELECT * FROM person WHERE id = 1");
        // a text column takes the label of an enum column
        both(postgres, arcade, "UPDATE person SET t = m WHERE id = 1");
        sameValues(postgres, arcade, "SELECT t FROM person WHERE id = 1");

        sameError(postgres, arcade, "INSERT INTO person VALUES (9, 'angry', 'z')", "22P02");
        sameError(postgres, arcade, "INSERT INTO person VALUES (9, 'Sad', 'z')", "22P02");
        sameError(postgres, arcade, "INSERT INTO person VALUES (9, '', 'z')", "22P02");
        sameError(postgres, arcade, "UPDATE person SET m = 'angry' WHERE id = 1", "22P02");
        sameError(postgres, arcade, "SELECT 'angry'::mood", "22P02");
        sameError(postgres, arcade, "SELECT 'angry'::text::mood", "22P02");
        sameError(postgres, arcade, "INSERT INTO person VALUES (9, 1, 'z')", "42804");
        sameError(postgres, arcade, "INSERT INTO person VALUES (9, 'x'::text, 'z')", "42804");
        sameError(postgres, arcade, "INSERT INTO person VALUES (9, 'x'::other, 'z')", "42804");
        sameError(postgres, arcade, "INSERT INTO person VALUES (9, true, 'z')", "42804");
        sameError(postgres, arcade, "SELECT 1::mood", "42846");
        sameError(postgres, arcade, "SELECT 'sad'::other::mood", "42846");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void columnsDefaultsAndAlter() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok')");
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, m mood NOT NULL DEFAULT 'ok')");
        both(postgres, arcade, "INSERT INTO t (id) VALUES (1)");
        both(postgres, arcade, "INSERT INTO t VALUES (2, 'sad')");
        both(postgres, arcade, "ALTER TABLE t ADD COLUMN n mood DEFAULT 'sad'");
        both(postgres, arcade, "ALTER TABLE t ADD COLUMN o mood");
        both(postgres, arcade, "INSERT INTO t (id) VALUES (3)");
        sameValues(postgres, arcade, "SELECT id, m::text AS m, n::text AS n, o::text AS o FROM t ORDER BY id");
        sameError(postgres, arcade, "INSERT INTO t VALUES (4, NULL)", "23502");
        sameError(postgres, arcade, "CREATE TABLE u (m mood DEFAULT 'bad')", "22P02");
        sameError(postgres, arcade, "ALTER TABLE t ADD COLUMN p mood DEFAULT 'bad'", "22P02");
        both(postgres, arcade, "CREATE TABLE u (m mood DEFAULT 'ok'::mood)");
        both(postgres, arcade, "CREATE TABLE w (m public.mood)");
        sameValues(postgres, arcade, "SELECT column_name, column_default FROM information_schema.columns"
            + " WHERE table_name = 't' ORDER BY ordinal_position");
        sameValues(postgres, arcade, "SELECT column_name, data_type, udt_schema, udt_name FROM information_schema.columns"
            + " WHERE table_name = 't' ORDER BY ordinal_position");
        sameValues(postgres, arcade, "SELECT a.attname, t.typname, t.typtype, a.attlen, a.attnotnull FROM pg_attribute a"
            + " JOIN pg_class c ON c.oid = a.attrelid JOIN pg_type t ON t.oid = a.atttypid"
            + " WHERE c.relname = 't' AND a.attnum > 0 ORDER BY a.attnum");
        sameValues(postgres, arcade, "SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type FROM pg_attribute a"
            + " JOIN pg_class c ON c.oid = a.attrelid WHERE c.relname = 'u' AND a.attnum > 0 ORDER BY a.attnum");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void aTypeThatColumnsUseFollowsAddRenameAndDrop() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok')");
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, m mood)");
        both(postgres, arcade, "INSERT INTO t VALUES (1, 'ok'), (2, 'sad')");
        sameError(postgres, arcade, "INSERT INTO t VALUES (3, 'happy')", "22P02");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'happy'");
        both(postgres, arcade, "INSERT INTO t VALUES (3, 'happy')");
        both(postgres, arcade, "ALTER TYPE mood RENAME VALUE 'ok' TO 'fine'");
        sameValues(postgres, arcade, "SELECT id, m::text AS m FROM t ORDER BY id");
        sameError(postgres, arcade, "INSERT INTO t VALUES (4, 'ok')", "22P02");
        both(postgres, arcade, "INSERT INTO t VALUES (4, 'fine')");
        sameError(postgres, arcade, "DROP TYPE mood", "2BP01");
        sameError(postgres, arcade, "DROP TYPE mood RESTRICT", "2BP01");
        sameError(postgres, arcade, "DROP TYPE IF EXISTS mood", "2BP01");
        both(postgres, arcade, "DROP TABLE t");
        both(postgres, arcade, "DROP TYPE mood");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void copyAndTheTransactionBlock() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok')");
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, m mood)");
        postgres.setAutoCommit(false);
        arcade.setAutoCommit(false);
        both(postgres, arcade, "INSERT INTO t VALUES (1, 'sad')");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'happy'");
        both(postgres, arcade, "INSERT INTO t VALUES (2, 'ok')");
        postgres.rollback();
        arcade.rollback();
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM t");
        sameError(postgres, arcade, "INSERT INTO t VALUES (3, 'happy')", "22P02");
        postgres.rollback();
        arcade.rollback();
        both(postgres, arcade, "INSERT INTO t VALUES (3, 'ok')");
        postgres.commit();
        arcade.commit();
        sameValues(postgres, arcade, "SELECT id, m::text AS m FROM t ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void refusedWithAWayOut() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection arcade = arcade("")) {
        run(arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok')");
        run(arcade, "CREATE TABLE t (id int PRIMARY KEY, m mood, s text)");
        for (final String statement : new String[] { "CREATE TABLE a (m mood[])", "ALTER TABLE t ALTER COLUMN s TYPE mood USING s::mood",
            "ALTER TABLE t ALTER COLUMN m TYPE text", "DROP TYPE mood CASCADE" }) {
          try {
            run(arcade, statement);
            failures.add("not refused: " + statement);
          } catch (final java.sql.SQLException e) {
            assertThat(e.getSQLState()).as(statement).isEqualTo("0A000");
            assertThat(e.getMessage()).as(statement).containsIgnoringCase("hint");
          }
        }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
