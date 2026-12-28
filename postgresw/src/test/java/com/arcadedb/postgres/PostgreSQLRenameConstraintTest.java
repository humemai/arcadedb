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
 * {@code ALTER TABLE ... RENAME CONSTRAINT} on the {@code postgresql} language against PostgreSQL 18 (fork issue #397), over JDBC:
 * a key, a foreign key, a check and the name of a {@code NOT NULL}, the names that are taken, a rollback, and what the catalog shows.
 */
class PostgreSQLRenameConstraintTest extends PostgreSQLSideBySideTestBase {
  private static final String CONSTRAINTS = "SELECT table_name, constraint_name, constraint_type FROM"
      + " information_schema.table_constraints WHERE table_schema = 'public' AND constraint_type <> 'CHECK'"
      + " ORDER BY table_name, constraint_name";

  @Test
  void renameConstraintAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String setup : List.of(
            "CREATE TABLE r (id int PRIMARY KEY, code text UNIQUE, qty int NOT NULL, lo int, CONSTRAINT low CHECK (lo >= 0))",
            "CREATE TABLE s (id int PRIMARY KEY, r int CONSTRAINT s_r REFERENCES r)", "INSERT INTO r VALUES (1, 'a', 1, 1)"))
          both(postgres, arcade, setup);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        for (final String[] error : new String[][] { { "ALTER TABLE r RENAME CONSTRAINT nosuch TO x", "42704" },
            { "ALTER TABLE nowhere RENAME CONSTRAINT low TO x", "42P01" }, { "ALTER TABLE r RENAME CONSTRAINT low TO r_pkey", "42710" },
            { "ALTER TABLE r RENAME CONSTRAINT r_pkey TO s", "42P07" }, { "ALTER TABLE r RENAME CONSTRAINT r_pkey TO r_code_key", "42P07" } })
          sameError(postgres, arcade, error[0], error[1]);

        // a rollback brings the names back
        postgres.setAutoCommit(false);
        arcade.setAutoCommit(false);
        both(postgres, arcade, "ALTER TABLE r RENAME CONSTRAINT low TO gone_again");
        postgres.rollback();
        arcade.rollback();
        postgres.setAutoCommit(true);
        arcade.setAutoCommit(true);
        sameError(postgres, arcade, "ALTER TABLE r RENAME CONSTRAINT gone_again TO x", "42704");

        for (final String change : List.of("ALTER TABLE r RENAME CONSTRAINT low TO floor_check",
            "ALTER TABLE r RENAME CONSTRAINT r_pkey TO r_key", "ALTER TABLE r RENAME CONSTRAINT r_code_key TO r_code_unique",
            "ALTER TABLE s RENAME CONSTRAINT s_r TO s_ref", "ALTER TABLE r RENAME CONSTRAINT r_qty_not_null TO qty_required",
            "ALTER TABLE IF EXISTS r RENAME CONSTRAINT qty_required TO qty_needed"))
          both(postgres, arcade, change);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        sameValues(postgres, arcade, CONSTRAINTS);
        sameValues(postgres, arcade, "SELECT constraint_name FROM information_schema.check_constraints"
            + " WHERE constraint_name LIKE 'floor%' ORDER BY 1");
        sameError(postgres, arcade, "INSERT INTO r VALUES (2, 'b', 1, -1)", "23514");
        sameError(postgres, arcade, "INSERT INTO s VALUES (1, 99)", "23503");
        sameError(postgres, arcade, "ALTER TABLE r RENAME CONSTRAINT low TO x", "42704");

        // the new name is the one that DROP CONSTRAINT takes, and the old one is free again
        for (final String change : List.of("ALTER TABLE r DROP CONSTRAINT floor_check", "ALTER TABLE r DROP CONSTRAINT qty_needed",
            "ALTER TABLE r ADD CONSTRAINT low CHECK (lo >= 0)", "INSERT INTO r VALUES (3, 'c', NULL, 1)"))
          both(postgres, arcade, change);
        sameValues(postgres, arcade, "SELECT * FROM r ORDER BY id");
        sameValues(postgres, arcade, CONSTRAINTS);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
