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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

  /** The index with what came beside it: stored generated columns, savepoints, and deferred foreign keys. */
  @Test
  void besideGeneratedColumnsSavepointsAndDeferredKeys() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        // the condition reads a generated column, which an UPDATE of the column it is computed from moves
        both(postgres, arcade, "CREATE TABLE g (id int PRIMARY KEY, code text, price int,"
            + " sold boolean GENERATED ALWAYS AS (price > 0) STORED)");
        both(postgres, arcade, "CREATE UNIQUE INDEX g_code ON g (code) WHERE sold");
        both(postgres, arcade, "INSERT INTO g VALUES (1, 'a', 1), (2, 'a', 0)");
        sameError(postgres, arcade, "UPDATE g SET price = 5 WHERE id = 2", "23505");
        sameError(postgres, arcade, "INSERT INTO g VALUES (3, 'a', 2)", "23505");
        both(postgres, arcade, "UPDATE g SET price = 0 WHERE id = 1");
        both(postgres, arcade, "UPDATE g SET price = 5 WHERE id = 2");
        sameError(postgres, arcade, "UPDATE g SET price = 7 WHERE id = 1", "23505");
        both(postgres, arcade, "INSERT INTO g VALUES (3, 'a', 3) ON CONFLICT (code) WHERE sold DO UPDATE SET price = 0");
        both(postgres, arcade, "INSERT INTO g VALUES (3, 'a', 3)");
        sameValues(postgres, arcade, "SELECT id, price, sold FROM g ORDER BY id");

        // rows that moved in and out of the key go back with the savepoint
        both(postgres, arcade, "CREATE TABLE s (id int PRIMARY KEY, code text, gone int)");
        both(postgres, arcade, "CREATE UNIQUE INDEX s_code ON s (code) WHERE gone IS NULL");
        both(postgres, arcade, "INSERT INTO s VALUES (1, 'a', NULL), (2, 'b', 1)");
        block(postgres, arcade, true);
        both(postgres, arcade, "INSERT INTO s VALUES (3, 'c', NULL)");
        both(postgres, arcade, "SAVEPOINT one");
        both(postgres, arcade, "UPDATE s SET gone = 1 WHERE id = 1");
        both(postgres, arcade, "UPDATE s SET code = 'a', gone = NULL WHERE id = 2");
        both(postgres, arcade, "DELETE FROM s WHERE id = 3");
        both(postgres, arcade, "INSERT INTO s VALUES (4, 'c', NULL)");
        both(postgres, arcade, "ROLLBACK TO SAVEPOINT one");
        sameError(postgres, arcade, "INSERT INTO s VALUES (5, 'a', NULL)", "23505");
        both(postgres, arcade, "ROLLBACK TO SAVEPOINT one");
        sameError(postgres, arcade, "INSERT INTO s VALUES (5, 'c', NULL)", "23505");
        both(postgres, arcade, "ROLLBACK TO SAVEPOINT one");
        both(postgres, arcade, "INSERT INTO s VALUES (5, 'b', NULL)");
        block(postgres, arcade, false);
        sameError(postgres, arcade, "INSERT INTO s VALUES (6, 'a', NULL)", "23505");
        sameError(postgres, arcade, "INSERT INTO s VALUES (6, 'b', NULL)", "23505");
        sameError(postgres, arcade, "INSERT INTO s VALUES (6, 'c', NULL)", "23505");
        sameValues(postgres, arcade, "SELECT id, code, gone FROM s ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // a table that was there before the block takes no index inside it, after a savepoint either; PostgreSQL does
        arcade.setAutoCommit(false);
        run(arcade, "SAVEPOINT one");
        assertThatThrownBy(() -> run(arcade, "CREATE UNIQUE INDEX s_other ON s (id) WHERE gone IS NULL"))
            .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("0A000"));
        run(arcade, "ROLLBACK TO SAVEPOINT one");
        arcade.commit();
        arcade.setAutoCommit(true);
        // the index of a table of the same block goes back with a savepoint taken before it
        block(postgres, arcade, true);
        both(postgres, arcade, "CREATE TABLE n (code text, gone int)");
        both(postgres, arcade, "SAVEPOINT one");
        both(postgres, arcade, "CREATE UNIQUE INDEX n_code ON n (code) WHERE gone IS NULL");
        both(postgres, arcade, "ROLLBACK TO SAVEPOINT one");
        both(postgres, arcade, "INSERT INTO n VALUES ('a', NULL), ('a', NULL)");
        block(postgres, arcade, false);
        sameValues(postgres, arcade, "SELECT indexname FROM pg_indexes WHERE tablename = 'n'");
        sameValues(postgres, arcade, "SELECT count(*) FROM n");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // ON CONFLICT of the partial key in a block that checks a foreign key at its end
        both(postgres, arcade, "CREATE TABLE p (id int PRIMARY KEY)");
        both(postgres, arcade, "CREATE TABLE c (id int PRIMARY KEY, code text, gone int,"
            + " p int REFERENCES p DEFERRABLE INITIALLY DEFERRED)");
        both(postgres, arcade, "CREATE UNIQUE INDEX c_code ON c (code) WHERE gone IS NULL");
        block(postgres, arcade, true);
        both(postgres, arcade, "INSERT INTO c VALUES (1, 'a', NULL, 9)");
        both(postgres, arcade, "INSERT INTO c VALUES (2, 'a', NULL, 8) ON CONFLICT (code) WHERE gone IS NULL DO NOTHING");
        both(postgres, arcade, "INSERT INTO c VALUES (3, 'a', NULL, 7) ON CONFLICT (code) WHERE gone IS NULL DO UPDATE SET p = 6");
        both(postgres, arcade, "INSERT INTO p VALUES (6)");
        block(postgres, arcade, false);
        sameValues(postgres, arcade, "SELECT id, code, p FROM c ORDER BY id");
        block(postgres, arcade, true);
        both(postgres, arcade, "INSERT INTO c VALUES (4, 'a', NULL, 6) ON CONFLICT (code) WHERE gone IS NULL DO UPDATE SET p = 5");
        sameError(postgres, arcade, "COMMIT", "23503");
        block(postgres, arcade, false);
        sameValues(postgres, arcade, "SELECT id, code, p FROM c ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  /** What a lookup through the index answers, beside what PostgreSQL answers. */
  @Test
  void lookupsThroughTheIndex() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE a (id int PRIMARY KEY, email text, gone timestamp, state text)");
        both(postgres, arcade, "CREATE UNIQUE INDEX a_live ON a (email) WHERE gone IS NULL");
        both(postgres, arcade, "INSERT INTO a VALUES (1, 'a', NULL, 'x'), (2, 'a', now(), 'x'), (3, 'b', NULL, 'y'), (4, NULL, NULL, 'x')");
        final String live = "SELECT id FROM a WHERE email = 'a' AND gone IS NULL";
        sameValues(postgres, arcade, live);
        sameValues(postgres, arcade, "SELECT id FROM a WHERE email = 'a' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM a WHERE email = NULL AND gone IS NULL");
        sameValues(postgres, arcade, "SELECT (SELECT count(*) FROM a i WHERE i.email = 'a' AND o.gone IS NULL) FROM a o ORDER BY o.id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // a prepared statement, run past the number after which the driver and PostgreSQL keep its plan
        for (final Connection connection : List.of(postgres, arcade))
          try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM a WHERE email = ? AND gone IS NULL")) {
            for (int i = 0; i < 12; i++) {
              statement.setString(1, i % 2 == 0 ? "a" : "b");
              try (final ResultSet row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(i % 2 == 0 ? 1 : 3);
                assertThat(row.next()).isFalse();
              }
            }
          }

        block(postgres, arcade, true);
        both(postgres, arcade, "UPDATE a SET gone = now() WHERE email = 'a' AND gone IS NULL");
        sameValues(postgres, arcade, live);
        both(postgres, arcade, "INSERT INTO a VALUES (5, 'a', NULL, 'x')");
        sameValues(postgres, arcade, live);
        both(postgres, arcade, "UPDATE a SET state = 'z' WHERE email = 'a' AND gone IS NULL");
        both(postgres, arcade, "DELETE FROM a WHERE email = 'b' AND gone IS NULL");
        block(postgres, arcade, false);
        sameValues(postgres, arcade, "SELECT id, email, gone IS NULL, state FROM a ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // READ COMMITTED: a row that left the condition while the statement waited for it is not changed
        try (final Connection postgresToo = postgres(container, ""); final Connection arcadeToo = arcade("");
            final ExecutorService waiting = Executors.newSingleThreadExecutor()) {
          for (final Connection[] pair : new Connection[][] { { postgres, postgresToo }, { arcade, arcadeToo } }) {
            pair[0].setAutoCommit(false);
            run(pair[0], "UPDATE a SET gone = now() WHERE id = 5");
            final Future<Integer> held = waiting.submit(() -> {
              try (final Statement statement = pair[1].createStatement()) {
                return statement.executeUpdate("UPDATE a SET state = 'late' WHERE email = 'a' AND gone IS NULL");
              }
            });
            Thread.sleep(1500);
            assertThat(held.isDone()).as("the second statement waits").isFalse();
            pair[0].commit();
            pair[0].setAutoCommit(true);
            assertThat(held.get(30, TimeUnit.SECONDS)).isZero();
          }
        }
        sameValues(postgres, arcade, "SELECT id, state FROM a ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  /** Opens a transaction block on both, or commits it. */
  private static void block(final Connection postgres, final Connection arcade, final boolean open) throws Exception {
    for (final Connection connection : List.of(postgres, arcade)) {
      if (open)
        connection.setAutoCommit(false);
      else {
        connection.commit();
        connection.setAutoCommit(true);
      }
    }
  }
}
