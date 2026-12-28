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
 * {@code ALTER TABLE ... DROP CONSTRAINT} on the {@code postgresql} language against PostgreSQL 18 (fork issue #230), over JDBC:
 * which constraint goes, what later writes do, the errors, a rollback, and what is refused.
 */
class PostgreSQLDropConstraintTest extends PostgreSQLSideBySideTestBase {
  private static final String CONSTRAINTS = "SELECT table_name, constraint_name, constraint_type FROM"
      + " information_schema.table_constraints WHERE table_schema = 'public' AND constraint_type <> 'CHECK'"
      + " ORDER BY table_name, constraint_name";
  private static final List<String> SETUP = List.of(
      "CREATE TABLE acc (id int PRIMARY KEY, code text UNIQUE, name text CONSTRAINT name_set NOT NULL, lo int,"
          + " CONSTRAINT low CHECK (lo >= 0))",
      "CREATE TABLE child (id int PRIMARY KEY, code text REFERENCES acc (code), acc int REFERENCES acc)",
      "CREATE INDEX child_acc_idx ON child (acc)", "CREATE TABLE tag (word text UNIQUE)",
      "CREATE INDEX tag_word_idx ON tag (word)", "INSERT INTO acc VALUES (1, 'a', 'one', 1)",
      "INSERT INTO child VALUES (1, 'a', 1)", "INSERT INTO tag VALUES ('x')");

  @Test
  void dropConstraintAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String setup : SETUP)
          both(postgres, arcade, setup);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        for (final String[] error : new String[][] { { "ALTER TABLE acc DROP CONSTRAINT nosuch", "42704" },
            { "ALTER TABLE nowhere DROP CONSTRAINT low", "42P01" }, { "ALTER TABLE acc DROP CONSTRAINT acc_pkey", "2BP01" },
            { "ALTER TABLE acc DROP CONSTRAINT acc_code_key RESTRICT", "2BP01" } })
          sameError(postgres, arcade, error[0], error[1]);

        // a rollback brings the constraints back
        postgres.setAutoCommit(false);
        arcade.setAutoCommit(false);
        both(postgres, arcade, "ALTER TABLE acc DROP CONSTRAINT low");
        both(postgres, arcade, "ALTER TABLE tag DROP CONSTRAINT tag_word_key");
        both(postgres, arcade, "INSERT INTO acc VALUES (2, 'b', 'two', -1)");
        both(postgres, arcade, "INSERT INTO tag VALUES ('x')");
        postgres.rollback();
        arcade.rollback();
        postgres.setAutoCommit(true);
        arcade.setAutoCommit(true);
        sameError(postgres, arcade, "INSERT INTO acc VALUES (2, 'b', 'two', -1)", "23514");
        sameError(postgres, arcade, "INSERT INTO tag VALUES ('x')", "23505");
        sameValues(postgres, arcade, CONSTRAINTS);

        for (final String change : List.of("ALTER TABLE IF EXISTS nowhere DROP CONSTRAINT low",
            "ALTER TABLE acc DROP CONSTRAINT IF EXISTS nosuch", "ALTER TABLE acc DROP CONSTRAINT low",
            "INSERT INTO acc VALUES (2, 'b', 'two', -1)", "ALTER TABLE child DROP CONSTRAINT child_acc_fkey",
            "INSERT INTO child VALUES (2, 'a', 99)", "ALTER TABLE tag DROP CONSTRAINT tag_word_key",
            "INSERT INTO tag VALUES ('x')", "ALTER TABLE acc DROP CONSTRAINT acc_code_key CASCADE",
            "INSERT INTO acc VALUES (3, 'a', 'three', 3)", "INSERT INTO child VALUES (3, 'zz', 1)",
            // the key made anew in one statement, and its columns keep NOT NULL
            "ALTER TABLE acc DROP CONSTRAINT acc_pkey, ADD CONSTRAINT acc_pkey PRIMARY KEY (id)",
            "ALTER TABLE acc DROP CONSTRAINT acc_pkey", "INSERT INTO acc VALUES (1, 'c', 'again', 1)"))
          both(postgres, arcade, change);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        sameError(postgres, arcade, "INSERT INTO acc VALUES (NULL, 'd', 'none', 1)", "23502");
        sameError(postgres, arcade, "ALTER TABLE acc DROP CONSTRAINT acc_code_key", "42704");
        sameValues(postgres, arcade, "SELECT * FROM acc ORDER BY id, code");
        sameValues(postgres, arcade, "SELECT * FROM child ORDER BY id");
        sameValues(postgres, arcade, "SELECT word FROM tag");
        sameValues(postgres, arcade, CONSTRAINTS);

        // PostgreSQL drops a NOT NULL by its name, the one written or table_column_not_null
        for (final String change : List.of("ALTER TABLE acc DROP CONSTRAINT name_set",
            "INSERT INTO acc VALUES (4, 'e', NULL, 1)", "ALTER TABLE acc DROP CONSTRAINT IF EXISTS acc_id_not_null",
            "INSERT INTO acc VALUES (NULL, 'f', 'x', 1)"))
          both(postgres, arcade, change);
        sameError(postgres, arcade, "ALTER TABLE acc DROP CONSTRAINT name_set", "42704");
        sameError(postgres, arcade, "ALTER TABLE acc DROP CONSTRAINT acc_id_not_null", "42704");
        sameValues(postgres, arcade, "SELECT * FROM acc ORDER BY id, code");
        sameValues(postgres, arcade, CONSTRAINTS);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
