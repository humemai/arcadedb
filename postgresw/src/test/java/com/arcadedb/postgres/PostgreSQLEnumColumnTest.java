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
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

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

  // fork issue #1015
  @Test
  void aValueThatAQueryGives() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : new String[] { "CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')", "CREATE TYPE other AS ENUM ('sad', 'x')",
            "CREATE TABLE e (id int PRIMARY KEY, v mood, o other, n int, t text)", "CREATE TABLE c (id int PRIMARY KEY, v mood)",
            "INSERT INTO e VALUES (1, 'happy', 'x', 1, 'a'), (2, 'sad', 'sad', 2, 'ok'), (3, NULL, NULL, 3, NULL)",
            "INSERT INTO c SELECT id, v FROM e", "INSERT INTO c SELECT 4, 'ok'::mood", "INSERT INTO c SELECT 5, 'ok'", "INSERT INTO c SELECT 6, NULL",
            "INSERT INTO c SELECT 7, 'sad'::mood UNION SELECT 8, 'ok'::mood", "INSERT INTO c SELECT 9, 'sad'::mood UNION ALL SELECT 10, 'ok'",
            "INSERT INTO c SELECT 11, v FROM e WHERE id = 1 UNION ALL SELECT 12, NULL", "INSERT INTO c SELECT 13, max(v) FROM e",
            "INSERT INTO c SELECT 14, coalesce(v, 'ok'::mood) FROM e WHERE id = 3", "INSERT INTO c SELECT 15, t::mood FROM e WHERE id = 2",
            "INSERT INTO c SELECT 16, (SELECT v FROM e WHERE id = 1)",
            "INSERT INTO c SELECT 19, (SELECT e.v) FROM e WHERE id = 1", "DELETE FROM c WHERE id = 19",
            "INSERT INTO c WITH w AS (SELECT v FROM e WHERE id = 2) SELECT 17, v FROM w",
            "INSERT INTO c SELECT 18, v FROM (SELECT DISTINCT v FROM e WHERE v > 'sad') s",
            "INSERT INTO e (id, t) SELECT 20, v FROM e WHERE id = 1", "INSERT INTO e (id, t) SELECT 21, 'e'::name",
            "INSERT INTO c SELECT id, v FROM e WHERE id < 4 ON CONFLICT (id) DO UPDATE SET v = greatest(excluded.v, 'ok'::mood)",
            "UPDATE c SET v = e.v FROM e WHERE e.id = c.id AND e.id = 2", "UPDATE c SET v = 'happy'::mood FROM e WHERE e.id + 3 = c.id AND e.id = 1",
            "MERGE INTO c USING (SELECT id + 17 AS id, v FROM e WHERE id < 4) s ON c.id = s.id WHEN MATCHED THEN UPDATE SET v = 'sad'::mood"
                + " WHEN NOT MATCHED THEN INSERT VALUES (s.id, s.v)",
            "WITH w AS (UPDATE c SET id = id + 100 WHERE id > 15 RETURNING id, v) INSERT INTO e (id, v) SELECT id, v FROM w WHERE v > 'sad'",
            "CREATE TABLE a AS SELECT id, v, o FROM e", "CREATE TABLE b AS SELECT v FROM e WITH NO DATA", "INSERT INTO b SELECT v FROM a" })
          both(postgres, arcade, statement);
        sameValues(postgres, arcade, "SELECT id, v FROM c ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, v, o, t FROM e ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, v, o FROM a ORDER BY v DESC NULLS LAST, id");
        sameValues(postgres, arcade, "SELECT v, count(*) AS n FROM b GROUP BY v ORDER BY v");
        sameValues(postgres, arcade, "SELECT table_name, column_name, udt_name FROM information_schema.columns WHERE table_name IN ('a', 'b')"
            + " ORDER BY table_name, ordinal_position");
        // a parameter without a type, as a driver sends a value that it does not know, and with the types of the parameters asked first
        for (final String write : new String[] { "INSERT INTO c SELECT 40, ?", "INSERT INTO c SELECT 41, ? UNION ALL SELECT 42, 'sad'::mood",
            "UPDATE c SET v = ? FROM e WHERE e.id = c.id AND e.id = 3",
            "MERGE INTO c USING e ON c.id = e.id AND e.id = 1 WHEN MATCHED THEN UPDATE SET v = ?" })
          for (final Connection connection : new Connection[] { postgres, arcade })
            try (final PreparedStatement prepared = connection.prepareStatement(write)) {
              prepared.getParameterMetaData();
              prepared.setObject(1, "ok", Types.OTHER);
              prepared.executeUpdate();
            } catch (final SQLException e) {
              failures.add(write + "\n  " + (connection == postgres ? "PostgreSQL: " : "ArcadeDB:   ") + e.getSQLState() + " " + e.getMessage());
            }
        sameValues(postgres, arcade, "SELECT id, v FROM c ORDER BY id");
        for (final String query : new String[] { "SELECT 30, o FROM e", "SELECT 30, (SELECT e.o) FROM e", "SELECT 30, t FROM e",
            "SELECT 30, n FROM e", "SELECT 30, true",
            "SELECT 30, ARRAY['sad']", "SELECT 30, 'sad'::name", "SELECT 30, o FROM e UNION ALL SELECT 31, 'x'" })
          sameError(postgres, arcade, "INSERT INTO c " + query, "42804");
        sameError(postgres, arcade, "INSERT INTO c SELECT 30, 'angry'", "22P02");
        sameError(postgres, arcade, "INSERT INTO c SELECT 30, v FROM e UNION ALL SELECT 31, o FROM e", "42846");
        sameError(postgres, arcade, "INSERT INTO e (id, n) SELECT 30, v FROM c", "42804");
        sameError(postgres, arcade, "UPDATE c SET v = e.o FROM e WHERE e.id = c.id", "42804");
        sameError(postgres, arcade, "MERGE INTO c USING e ON c.id = e.id WHEN MATCHED THEN UPDATE SET v = e.o", "42804");
        sameError(postgres, arcade, "WITH w AS (DELETE FROM e RETURNING o) INSERT INTO c SELECT 30, o FROM w", "42804");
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
