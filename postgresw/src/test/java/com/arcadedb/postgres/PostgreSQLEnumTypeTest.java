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
 * {@code CREATE TYPE ... AS ENUM}, {@code ALTER TYPE ... ADD VALUE | RENAME VALUE}, and {@code DROP TYPE} of the
 * {@code postgresql} language against PostgreSQL 18 (fork issue #492): the SQLSTATE of every refusal, the order of the labels, and
 * what {@code pg_type} and {@code pg_enum} say about the type.
 */
class PostgreSQLEnumTypeTest extends PostgreSQLSideBySideTestBase {
  @Test
  void theLabelsTheirOrderAndTheCatalog() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'happy')");
        both(postgres, arcade, "CREATE TYPE empty_type AS ENUM ()");
        both(postgres, arcade, "CREATE TYPE public.shape AS ENUM ('circle', 'it''s', 'Square', 'x y')");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'ok' AFTER 'sad'");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'angry' BEFORE 'sad'");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'elated'");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE IF NOT EXISTS 'ok'");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE IF NOT EXISTS 'fine' BEFORE 'ok'");
        both(postgres, arcade, "ALTER TYPE mood RENAME VALUE 'elated' TO 'ecstatic'");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // the labels in the order of the type: PostgreSQL numbers them with fractions, so the order is what is compared
        for (final String type : new String[] { "mood", "shape", "empty_type" })
          sameValues(postgres, arcade, "SELECT e.enumlabel FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid WHERE t.typname = '"
              + type + "' ORDER BY e.enumsortorder");
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM pg_enum");
        sameValues(postgres, arcade, "SELECT typname, typtype, typcategory, typlen, typbyval, typispreferred, typisdefined, typdelim,"
            + " typrelid, typelem, typbasetype, typnotnull, typalign, typstorage, typinput::text AS typinput,"
            + " typoutput::text AS typoutput FROM pg_type WHERE typtype = 'e' ORDER BY typname");
        sameValues(postgres, arcade, "SELECT t.typname, n.nspname FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace"
            + " WHERE t.typtype = 'e' ORDER BY t.typname");
        sameValues(postgres, arcade, "SELECT typname FROM pg_type WHERE typname = 'mood'");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void everySqlStateOfPostgreSQL() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok')");
        both(postgres, arcade, "CREATE TABLE t (a int)");
        both(postgres, arcade, "CREATE VIEW v AS SELECT a FROM t");

        sameError(postgres, arcade, "CREATE TYPE mood AS ENUM ('x')", "42710");
        sameError(postgres, arcade, "CREATE TYPE t AS ENUM ('x')", "42710");
        sameError(postgres, arcade, "CREATE TYPE v AS ENUM ('x')", "42710");
        sameError(postgres, arcade, "CREATE TABLE mood (a int)", "42710");
        sameError(postgres, arcade, "CREATE TABLE IF NOT EXISTS mood (a int)", "42710");
        sameError(postgres, arcade, "CREATE VIEW mood AS SELECT 1", "42710");
        sameError(postgres, arcade, "CREATE TYPE dup AS ENUM ('a', 'a')", "23505");
        sameError(postgres, arcade, "CREATE TYPE long_label AS ENUM ('" + "x".repeat(64) + "')", "42602");
        sameError(postgres, arcade, "CREATE TYPE bad AS ENUM (1)", "42601");
        sameError(postgres, arcade, "CREATE TYPE bad AS ENUM ('a',)", "42601");

        sameError(postgres, arcade, "ALTER TYPE mood ADD VALUE 'ok'", "42710");
        sameError(postgres, arcade, "ALTER TYPE mood ADD VALUE '" + "x".repeat(64) + "'", "42602");
        sameError(postgres, arcade, "ALTER TYPE mood ADD VALUE 'x' BEFORE 'nope'", "22023");
        sameError(postgres, arcade, "ALTER TYPE mood ADD VALUE 'x' AFTER 'nope'", "22023");
        sameError(postgres, arcade, "ALTER TYPE mood RENAME VALUE 'nope' TO 'y'", "22023");
        sameError(postgres, arcade, "ALTER TYPE mood RENAME VALUE 'ok' TO 'sad'", "42710");
        sameError(postgres, arcade, "ALTER TYPE mood RENAME VALUE 'ok' TO 'ok'", "42710");
        sameError(postgres, arcade, "ALTER TYPE nope ADD VALUE 'x'", "42704");
        sameError(postgres, arcade, "ALTER TYPE t ADD VALUE 'x'", "42809");
        sameError(postgres, arcade, "ALTER TYPE v ADD VALUE 'x'", "42809");

        sameError(postgres, arcade, "DROP TYPE nope", "42704");
        sameError(postgres, arcade, "DROP TYPE t", "2BP01");
        sameError(postgres, arcade, "DROP TYPE v", "2BP01");
        both(postgres, arcade, "DROP TYPE IF EXISTS nope");
        both(postgres, arcade, "CREATE TYPE other AS ENUM ('a')");
        both(postgres, arcade, "DROP TYPE IF EXISTS nope, other");
        both(postgres, arcade, "DROP TYPE mood RESTRICT");
        sameError(postgres, arcade, "DROP TYPE mood", "42704");
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM pg_enum");
        both(postgres, arcade, "CREATE TYPE mood AS ENUM ('again')");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void aTypeInATransactionBlockFollowsTheTransaction() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TYPE kept AS ENUM ('a', 'b')");
        both(postgres, arcade, "CREATE TYPE gone AS ENUM ('a')");
        postgres.setAutoCommit(false);
        arcade.setAutoCommit(false);
        both(postgres, arcade, "CREATE TYPE fresh AS ENUM ('a')");
        both(postgres, arcade, "ALTER TYPE kept ADD VALUE 'c' BEFORE 'b'");
        both(postgres, arcade, "DROP TYPE gone");
        postgres.rollback();
        arcade.rollback();
        // a catalog read right after the rollback shows the rolled-back state, with no statement of the language in between
        sameValues(postgres, arcade, "SELECT t.typname, e.enumlabel FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid"
            + " ORDER BY t.typname, e.enumsortorder");
        both(postgres, arcade, "ALTER TYPE kept ADD VALUE 'c' BEFORE 'b'");
        postgres.commit();
        arcade.commit();
        sameValues(postgres, arcade, "SELECT e.enumlabel FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid"
            + " WHERE t.typname = 'kept' ORDER BY e.enumsortorder");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void whatTheLanguageDoesNotTakeIsRefusedWithAWayOut() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection arcade = arcade("")) {
        refused(arcade, "CREATE TYPE pair AS (a int, b int)", "AS ENUM");
        refused(arcade, "CREATE TYPE shell", "AS ENUM");
        refused(arcade, "ALTER TYPE x OWNER TO bob", "ADD VALUE");
        refused(arcade, "ALTER TYPE x RENAME TO y", "ADD VALUE");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
