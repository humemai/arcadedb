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

/** A unique index with a {@code WHERE} holds over the rows the condition is true of, as in PostgreSQL 18 (fork issue #978). */
class PostgreSQLUniquePartialTest extends PostgreSQLSideBySideTestBase {
  @Test
  void theKeyHoldsOverTheRowsOfTheCondition() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE u (id int PRIMARY KEY, email text, gone timestamp, active boolean)");
        both(postgres, arcade, "INSERT INTO u VALUES (1, 'a', NULL, true), (2, 'a', now(), true), (3, 'a', now(), false)");
        sameError(postgres, arcade, "CREATE UNIQUE INDEX u_all ON u (email) WHERE active", "23505");
        both(postgres, arcade, "CREATE UNIQUE INDEX u_live ON u (email) WHERE gone IS NULL");
        sameError(postgres, arcade, "INSERT INTO u VALUES (4, 'a', NULL, true)", "23505");
        both(postgres, arcade, "INSERT INTO u VALUES (4, 'a', now(), true), (5, 'b', NULL, true)");
        // a row enters and leaves the key
        sameError(postgres, arcade, "UPDATE u SET gone = NULL WHERE id = 2", "23505");
        both(postgres, arcade, "UPDATE u SET gone = now() WHERE id = 1");
        both(postgres, arcade, "UPDATE u SET gone = NULL WHERE id = 2");
        sameError(postgres, arcade, "UPDATE u SET email = 'a' WHERE id = 5", "23505");
        both(postgres, arcade, "DELETE FROM u WHERE id = 2");
        both(postgres, arcade, "UPDATE u SET email = 'a' WHERE id = 5");

        // ON CONFLICT names the index by its columns and its condition
        both(postgres, arcade, "INSERT INTO u VALUES (6, 'a', NULL, true) ON CONFLICT (email) WHERE gone IS NULL DO NOTHING");
        both(postgres, arcade, "INSERT INTO u VALUES (6, 'a', NULL, true) ON CONFLICT (email) WHERE gone IS NULL AND active DO NOTHING");
        both(postgres, arcade, "INSERT INTO u VALUES (6, 'a', NULL, false) ON CONFLICT (email) WHERE gone IS NULL"
            + " DO UPDATE SET active = excluded.active");
        both(postgres, arcade, "INSERT INTO u VALUES (7, 'a', now(), true) ON CONFLICT (email) WHERE gone IS NULL DO NOTHING");
        both(postgres, arcade, "INSERT INTO u VALUES (8, 'a', NULL, true) ON CONFLICT DO NOTHING");
        sameError(postgres, arcade, "INSERT INTO u VALUES (9, 'a', NULL, true) ON CONFLICT (email) DO NOTHING", "42P10");
        sameError(postgres, arcade, "INSERT INTO u VALUES (9, 'a', NULL, true) ON CONFLICT (email) WHERE active DO NOTHING", "42P10");
        sameValues(postgres, arcade, "SELECT id, email, gone IS NULL, active FROM u ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // what a client reads about it
        sameValues(postgres, arcade, "SELECT indexname, indexdef FROM pg_indexes WHERE tablename = 'u' ORDER BY indexname");
        sameValues(postgres, arcade, "SELECT c.relname, i.indisunique, i.indisprimary, i.indpred IS NULL,"
            + " pg_get_expr(i.indpred, i.indrelid) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid"
            + " WHERE i.indrelid = 'u'::regclass ORDER BY c.relname");
        sameValues(postgres, arcade, "SELECT conname, contype FROM pg_constraint WHERE conrelid = 'u'::regclass"
            + " AND contype <> 'n' ORDER BY conname");
        sameValues(postgres, arcade, "SELECT constraint_name, constraint_type FROM information_schema.table_constraints"
            + " WHERE table_name = 'u' AND constraint_type <> 'CHECK' ORDER BY constraint_name");
        sameValues(postgres, arcade, "SELECT pg_relation_size('u_live') > 0");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // an index of a message that fails is taken back, also where another has the same condition over another column
        both(postgres, arcade, "CREATE TABLE w (a int, b int, gone int)");
        both(postgres, arcade, "CREATE UNIQUE INDEX w_a ON w (a) WHERE gone IS NULL");
        sameError(postgres, arcade, "CREATE UNIQUE INDEX w_b ON w (b) WHERE gone IS NULL; SELECT 1/0", "22012");
        both(postgres, arcade, "INSERT INTO w VALUES (1, 7, NULL), (2, 7, NULL)");
        sameValues(postgres, arcade, "SELECT indexname FROM pg_indexes WHERE tablename = 'w' ORDER BY indexname");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // a transaction moves a key from one row to another
        for (final Connection connection : List.of(postgres, arcade)) {
          connection.setAutoCommit(false);
          run(connection, "UPDATE u SET gone = now() WHERE id = 5");
          run(connection, "INSERT INTO u VALUES (10, 'a', NULL, true)");
          connection.commit();
          connection.setAutoCommit(true);
        }
        sameError(postgres, arcade, "INSERT INTO u VALUES (11, 'a', NULL, true)", "23505");
        both(postgres, arcade, "DROP INDEX u_live");
        both(postgres, arcade, "INSERT INTO u VALUES (11, 'a', NULL, true)");
        sameValues(postgres, arcade, "SELECT indexname FROM pg_indexes WHERE tablename = 'u' ORDER BY indexname");
        sameValues(postgres, arcade, "SELECT id FROM u WHERE email = 'a' AND gone IS NULL ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
