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

import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The isolation level that a session sets, for the transactions that begin after it and for the open block (fork issue #873),
 * against PostgreSQL.
 */
class PostgreSQLSessionIsolationTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final String SESSION      = "SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL ";
  private static final String BLOCK        = "SET TRANSACTION ISOLATION LEVEL ";
  private static final String SHOW         = "SHOW transaction_isolation";
  private static final String SHOW_DEFAULT = "SHOW default_transaction_isolation";
  /** What the level of the transaction is that runs the statement. */
  private static final String OWN          = "SELECT current_setting('transaction_isolation')";

  /** Statements whose every answer, SQLSTATEs included, is that of PostgreSQL. */
  private static final List<List<String>> SAME_AS_POSTGRESQL = List.of(
      // the default of the session: every later transaction, a block or one statement
      List.of(SESSION + "REPEATABLE READ", SHOW, SHOW_DEFAULT, OWN, "BEGIN", SHOW, OWN, "COMMIT", OWN,
          "INSERT INTO lev VALUES (1) RETURNING current_setting('transaction_isolation')", "DELETE FROM lev"),
      List.of("SET default_transaction_isolation = 'Repeatable Read'", SHOW_DEFAULT, OWN,
          "SET default_transaction_isolation TO DEFAULT", SHOW_DEFAULT, OWN),
      // a level that BEGIN names wins, and changes no default
      List.of(SESSION + "REPEATABLE READ", "BEGIN ISOLATION LEVEL READ COMMITTED", OWN, SHOW_DEFAULT, "COMMIT", OWN),
      // a default that is set in a block is not of that block, and a rollback takes it back
      List.of(SESSION + "REPEATABLE READ", "BEGIN", SESSION + "READ COMMITTED", SHOW, SHOW_DEFAULT, "ROLLBACK", SHOW_DEFAULT),
      List.of(SESSION + "REPEATABLE READ", "BEGIN", "SET LOCAL default_transaction_isolation = 'read committed'", SHOW_DEFAULT,
          "COMMIT", SHOW_DEFAULT, "RESET default_transaction_isolation", SHOW_DEFAULT),
      List.of(SESSION + "REPEATABLE READ", "RESET ALL", SHOW_DEFAULT, SESSION + "REPEATABLE READ", "DISCARD ALL", SHOW_DEFAULT),
      List.of("SET default_transaction_isolation = 'nonsense'", SHOW_DEFAULT, SESSION + "READ UNCOMMITTED", SHOW_DEFAULT),
      // the level of the open block, until its first query
      List.of("BEGIN", BLOCK + "REPEATABLE READ", SHOW, OWN, SHOW_DEFAULT, "COMMIT", SHOW),
      List.of("BEGIN", SHOW, BLOCK + "REPEATABLE READ", "SET transaction_isolation = 'read committed'", SHOW, "ROLLBACK"),
      List.of("BEGIN", "SELECT 1", BLOCK + "REPEATABLE READ", "SELECT 1", "ROLLBACK", SHOW),
      List.of("BEGIN", "INSERT INTO lev VALUES (2)", BLOCK + "REPEATABLE READ", "COMMIT", "SELECT count(*) FROM lev"),
      List.of("BEGIN", "SELECT 1", BLOCK + "READ COMMITTED", SHOW, "ROLLBACK"),
      List.of("BEGIN", BLOCK + "REPEATABLE READ", "INSERT INTO lev VALUES (3)", "ROLLBACK", "SELECT count(*) FROM lev"),
      List.of("BEGIN", "SELECT 1", "ROLLBACK", "BEGIN", BLOCK + "REPEATABLE READ", OWN, "COMMIT"));

  @Test
  void theLevelIsKeptShownAndTakenBackAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> {
      final List<String> failures = new ArrayList<>();
      try (final Connection pg = postgres.connect(false); final Connection own = arcade.connect(false)) {
        answer(pg, "CREATE TABLE lev (id int)");
        assertThat(answer(own, "CREATE TABLE lev (id int)")).doesNotStartWith("error");
      }
      for (final boolean simple : new boolean[] { false, true })
        for (final List<String> script : SAME_AS_POSTGRESQL)
          try (final Connection pg = postgres.connect(simple); final Connection own = arcade.connect(simple)) {
            final List<String> expected = answers(pg, script);
            final List<String> actual = answers(own, script);
            if (!expected.equals(actual))
              failures.add("simple=" + simple + " " + script + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual);
          }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    });
  }

  @Test
  void aBlockOfTheSessionReadsOneStateOfTheTable() throws Exception {
    compare((postgres, arcade) -> {
      for (final Side server : List.of(postgres, arcade))
        for (final boolean simple : new boolean[] { false, true })
          try (final Connection reader = server.connect(simple); final Connection writer = server.connect(simple)) {
            answer(writer, "CREATE TABLE seen (id int PRIMARY KEY, n int)");
            answer(writer, "INSERT INTO seen VALUES (1, 0) ON CONFLICT (id) DO UPDATE SET n = 0");

            // the block of the driver, which sends BEGIN with no level
            reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            assertThat(reader.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
            reader.setAutoCommit(false);
            assertThat(answer(reader, "SELECT n FROM seen")).isEqualTo("rows [0]");
            answer(writer, "UPDATE seen SET n = 1");
            assertThat(answer(reader, "SELECT n FROM seen")).isEqualTo("rows [0]");
            reader.commit();

            reader.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            assertThat(answer(reader, "SELECT n FROM seen")).isEqualTo("rows [1]");
            answer(writer, "UPDATE seen SET n = 2");
            assertThat(answer(reader, "SELECT n FROM seen")).isEqualTo("rows [2]");
            reader.commit();

            // the level that the first statement of the block sets
            answer(reader, BLOCK + "REPEATABLE READ");
            assertThat(answer(reader, "SELECT n FROM seen")).isEqualTo("rows [2]");
            answer(writer, "UPDATE seen SET n = 3");
            assertThat(answer(reader, "SELECT n FROM seen")).isEqualTo("rows [2]");
            reader.commit();
          }
    });
  }

  /** A write that the server does not run again, and that has no transaction of its own for it, has the level of the session too. */
  @Test
  void aWriteThatIsNotRunAgainHasTheLevelOfTheSession() throws Exception {
    final ContextConfiguration configuration = getServerDatabase(0, getDatabaseName()).getConfiguration();
    compare((postgres, arcade) -> {
      configuration.setValue(GlobalConfiguration.POSTGRESQL_AUTOCOMMIT_RETRIES, 0);
      try {
        for (final boolean simple : new boolean[] { false, true })
          try (final Connection own = arcade.connect(simple)) {
            answer(own, "CREATE TABLE once (id int)");
            answer(own, SESSION + "REPEATABLE READ");
            assertThat(answer(own, "INSERT INTO once VALUES (1) RETURNING current_setting('transaction_isolation')")).as("simple=" + simple)
                .isEqualTo("rows [repeatable read]");
            assertThat(answer(own, "SELEC 1")).isEqualTo("error 42601");
            assertThat(answer(own, "SELECT count(*) > 0 FROM once")).isEqualTo("rows [t]");
          }
      } finally {
        configuration.setValue(GlobalConfiguration.POSTGRESQL_AUTOCOMMIT_RETRIES,
            GlobalConfiguration.POSTGRESQL_AUTOCOMMIT_RETRIES.getDefValue());
      }
    });
  }

  @Test
  void whatThisServerDoesNotHaveIsRefused() throws Exception {
    compare((postgres, arcade) -> {
      try (final Connection own = arcade.connect(true)) {
        assertThat(answer(own, SESSION + "SERIALIZABLE")).isEqualTo("error 0A000");
        assertThatThrownBy(() -> own.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE)).hasMessageContaining(
            "transactions run at \"read committed\" or \"repeatable read\"");
        // PostgreSQL answers this one with a warning and changes nothing
        assertThat(errorMessage(own, BLOCK + "REPEATABLE READ")).contains("send BEGIN first", "SET SESSION CHARACTERISTICS");
        assertThat(answer(own, SHOW)).isEqualTo("rows [read committed]");
        // the statements of one message share the default of the session too
        assertThat(answer(own, SESSION + "REPEATABLE READ")).isEqualTo("count 0");
        assertThat(answer(own, "BEGIN")).isEqualTo("count 0");
        assertThat(answer(own, BLOCK + "SERIALIZABLE")).isEqualTo("error 0A000");
        assertThat(answer(own, "ROLLBACK")).isEqualTo("count 0");
        assertThat(answer(own, SHOW_DEFAULT)).isEqualTo("rows [repeatable read]");
      }
    });
  }
}
