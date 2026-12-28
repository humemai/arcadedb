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
 * A unique key over several columns takes any number of rows with a {@code NULL} in one of them, as PostgreSQL 18 does
 * (fork issue #982), however the key was made.
 */
class PostgreSQLUniqueNullsTest extends PostgreSQLSideBySideTestBase {
  @Test
  void everyWayToMakeAKeyTakesTwoNulls() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE made (a int, b int, UNIQUE (a, b))");
        both(postgres, arcade, "CREATE TABLE indexed (a int, b int)");
        both(postgres, arcade, "CREATE TABLE altered (a int, b int)");
        both(postgres, arcade, "CREATE TABLE added (a int)");
        // over rows that are there, two of them with the same values and a NULL
        for (final String table : List.of("indexed", "altered"))
          both(postgres, arcade, "INSERT INTO " + table + " VALUES (1, NULL), (1, NULL), (NULL, 2), (NULL, 2), (1, 2)");
        both(postgres, arcade, "CREATE UNIQUE INDEX indexed_key ON indexed (a, b)");
        both(postgres, arcade, "ALTER TABLE altered ADD CONSTRAINT altered_key UNIQUE (a, b)");
        both(postgres, arcade, "ALTER TABLE added ADD COLUMN b int");
        both(postgres, arcade, "ALTER TABLE added ADD UNIQUE (a, b)");
        both(postgres, arcade, "INSERT INTO made VALUES (1, 2)");
        both(postgres, arcade, "INSERT INTO added VALUES (1, 2)");

        for (final String table : List.of("made", "indexed", "altered", "added")) {
          both(postgres, arcade, "INSERT INTO " + table + " VALUES (1, NULL), (1, NULL), (NULL, NULL), (NULL, NULL)");
          both(postgres, arcade, "INSERT INTO " + table + " VALUES (1, NULL)");
          sameError(postgres, arcade, "INSERT INTO " + table + " VALUES (1, 2)", "23505");
          sameError(postgres, arcade, "INSERT INTO " + table + " VALUES (3, 3), (3, 3)", "23505");
          sameValues(postgres, arcade, "SELECT count(*) FROM " + table + " WHERE a = 1 AND b IS NULL");
          sameValues(postgres, arcade, "SELECT a, b FROM " + table + " ORDER BY a, b");
        }
        // and the names change
        both(postgres, arcade, "ALTER TABLE made RENAME COLUMN b TO c");
        both(postgres, arcade, "ALTER TABLE made RENAME TO renamed");
        both(postgres, arcade, "INSERT INTO renamed VALUES (1, NULL), (1, NULL)");
        sameError(postgres, arcade, "INSERT INTO renamed VALUES (1, 2)", "23505");
        both(postgres, arcade, "ALTER TABLE altered ALTER COLUMN b TYPE bigint");
        both(postgres, arcade, "INSERT INTO altered VALUES (1, NULL)");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        refused(arcade, "CREATE UNIQUE INDEX ON indexed (b, a) NULLS NOT DISTINCT", "NULLS NOT DISTINCT");
        refused(arcade, "CREATE TABLE n (a int, b int, UNIQUE NULLS NOT DISTINCT (a, b))", "NULLS NOT DISTINCT");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void statementsAndTransactionsTakeTwoNulls() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, a int, b int, note text, UNIQUE (a, b))");
        both(postgres, arcade, "INSERT INTO t VALUES (1, 1, NULL, 'x'), (2, 1, 2, 'y')");
        // no conflict for a key with a NULL, so the row is inserted
        both(postgres, arcade, "INSERT INTO t VALUES (3, 1, NULL, 'z') ON CONFLICT (a, b) DO NOTHING");
        both(postgres, arcade, "INSERT INTO t VALUES (4, 1, NULL, 'z') ON CONFLICT (a, b) DO UPDATE SET note = 'changed'");
        both(postgres, arcade, "INSERT INTO t VALUES (5, 1, NULL, 'z'), (6, 1, NULL, 'z') ON CONFLICT DO NOTHING");
        both(postgres, arcade, "INSERT INTO t VALUES (7, 1, 2, 'z') ON CONFLICT (a, b) DO UPDATE SET note = 'changed'");
        sameValues(postgres, arcade, "SELECT * FROM t ORDER BY id");

        for (final Connection connection : List.of(postgres, arcade)) {
          connection.setAutoCommit(false);
          run(connection, "INSERT INTO t VALUES (8, 2, NULL, 'x')");
          run(connection, "INSERT INTO t VALUES (9, 2, NULL, 'x')");
          // a key gets a NULL, and another row takes what it held
          run(connection, "UPDATE t SET b = NULL WHERE id = 2");
          run(connection, "INSERT INTO t VALUES (10, 1, 2, 'x')");
          run(connection, "DELETE FROM t WHERE id = 8");
          run(connection, "UPDATE t SET a = 3 WHERE id = 1");
          connection.commit();
          connection.setAutoCommit(true);
        }
        sameValues(postgres, arcade, "SELECT * FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE a = 1 AND b IS NULL ORDER BY id");
        sameError(postgres, arcade, "UPDATE t SET b = 2 WHERE id = 3", "23505");
        sameError(postgres, arcade, "INSERT INTO t VALUES (11, 1, 2, 'x')", "23505");
        both(postgres, arcade, "UPDATE t SET b = NULL");
        both(postgres, arcade, "DELETE FROM t WHERE a = 1 AND b IS NULL");
        sameValues(postgres, arcade, "SELECT * FROM t ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void foreignKeysToSuchAKeyActAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE p (a int, b int, note text, UNIQUE (a, b))");
        both(postgres, arcade, "CREATE TABLE c (id int PRIMARY KEY, a int, b int,"
            + " FOREIGN KEY (a, b) REFERENCES p (a, b) ON DELETE CASCADE ON UPDATE CASCADE)");
        both(postgres, arcade, "INSERT INTO p VALUES (1, NULL, 'x'), (1, NULL, 'y'), (1, 2, 'z')");
        // a key with a NULL refers to nothing
        both(postgres, arcade, "INSERT INTO c VALUES (1, 1, NULL), (2, 1, 2), (3, 7, NULL)");
        sameError(postgres, arcade, "INSERT INTO c VALUES (4, 7, 7)", "23503");
        both(postgres, arcade, "DELETE FROM p WHERE note = 'x'");
        both(postgres, arcade, "UPDATE p SET a = 5 WHERE note = 'y'");
        sameValues(postgres, arcade, "SELECT * FROM c ORDER BY id");
        both(postgres, arcade, "UPDATE p SET a = 4 WHERE note = 'z'");
        sameValues(postgres, arcade, "SELECT * FROM c ORDER BY id");
        both(postgres, arcade, "DELETE FROM p WHERE a = 4");
        sameValues(postgres, arcade, "SELECT * FROM c ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
