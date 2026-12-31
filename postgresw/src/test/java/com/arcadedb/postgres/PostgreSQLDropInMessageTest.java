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
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code DROP TABLE} followed by more statements of one message (fork issue #339), against PostgreSQL 18. PostgreSQL runs the
 * statements of one simple query message, and the messages before one {@code Sync}, as one transaction: a later failure keeps the
 * table and its rows, and only a {@code COMMIT} inside the message ends that transaction early. The script that agents and
 * migration tools send, {@code DROP TABLE IF EXISTS t; CREATE TABLE t ...}, runs in one round trip.
 */
class PostgreSQLDropInMessageTest extends PostgreSQLSideBySideTestBase {

  private static final String KEYS = "SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = '%s'"
      + " AND constraint_type = 'PRIMARY KEY'";

  @Test
  void aMessageWithADropRunsAsPostgreSQLRunsIt() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      // one simple query message (psql -c), and a JDBC statement string, which is messages before one Sync
      for (final String mode : new String[] { "?preferQueryMode=simple", "" }) {
        try (final Connection postgres = postgres(container, mode); final Connection arcade = arcade(mode)) {
          final String t = mode.isEmpty() ? "ext" : "simple";

          // a later statement fails: the old table and its row stay
          table(postgres, arcade, t);
          sameError(postgres, arcade, "DROP TABLE IF EXISTS " + t + "; CREATE TABLE " + t + " (id int PRIMARY KEY); SELECT 1/0",
              "22012");
          kept(postgres, arcade, t);

          // a statement after the DROP sees the table gone
          sameError(postgres, arcade, "DROP TABLE " + t + "; SELECT * FROM " + t, "42P01");
          kept(postgres, arcade, t);

          // every statement succeeds: the new table, under the names PostgreSQL gives it
          both(postgres, arcade, "DROP TABLE IF EXISTS " + t + "; CREATE TABLE " + t + " (id int PRIMARY KEY, w int); INSERT INTO "
              + t + " VALUES (2, 20)");
          sameValues(postgres, arcade, "SELECT * FROM " + t + " ORDER BY id");
          sameValues(postgres, arcade, KEYS.formatted(t));
          sameError(postgres, arcade, "INSERT INTO " + t + " VALUES (2, 21)", "23505");
          both(postgres, arcade, "DROP TABLE " + t);
        }
      }

      // a COMMIT inside the message ends its transaction: the drop stays, and the new table goes with the failure
      try (final Connection postgres = postgres(container, "?preferQueryMode=simple");
          final Connection arcade = arcade("?preferQueryMode=simple")) {
        table(postgres, arcade, "committed");
        sameError(postgres, arcade, "DROP TABLE committed; COMMIT; CREATE TABLE committed (id int PRIMARY KEY); SELECT 1/0",
            "22012");
        sameError(postgres, arcade, "SELECT * FROM committed", "42P01");
      }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  /** A table of one row, {@code (1, 'old')}, on both servers. */
  private void table(final Connection postgres, final Connection arcade, final String name) throws SQLException {
    both(postgres, arcade, "CREATE TABLE " + name + " (id int PRIMARY KEY, v text)");
    both(postgres, arcade, "INSERT INTO " + name + " VALUES (1, 'old')");
  }

  /** The old table is there with its row, its key holds, and its key has its name. */
  private void kept(final Connection postgres, final Connection arcade, final String name) {
    sameValues(postgres, arcade, "SELECT id, v FROM " + name + " ORDER BY id");
    sameError(postgres, arcade, "INSERT INTO " + name + " VALUES (1, 'x')", "23505");
    sameValues(postgres, arcade, KEYS.formatted(name));
  }
}
