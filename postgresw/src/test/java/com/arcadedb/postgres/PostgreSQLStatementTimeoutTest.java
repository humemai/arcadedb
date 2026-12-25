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

import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;

import static com.arcadedb.postgres.PostgresWireMessages.readUntilReadyForQuery;
import static com.arcadedb.postgres.PostgresWireMessages.readWireMessage;
import static com.arcadedb.postgres.PostgresWireMessages.sendSimpleQuery;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code statement_timeout} and a cancel stop a statement of the {@code postgresql} language where they stop it in PostgreSQL 18, with
 * its error, and leave the same behind (fork issue #875). A statement that is to be stopped needs far more time than it gets; every
 * other one runs without a time.
 */
class PostgreSQLStatementTimeoutTest extends PostgreSQLSessionAgainstPostgresTestBase {
  /** Ten thousand million pairs. */
  private static final String LONG  = "SELECT count(*) FROM generate_series(1, 100000) x, generate_series(1, 100000) y WHERE x + y < 0";
  private static final String SHORT = "SET statement_timeout = '300ms'";
  private static final String NONE  = "SET statement_timeout = 0";
  private static final String STATE = "SELECT count(*), sum(a), (SELECT count(*) FROM information_schema.columns WHERE table_name "
      + "IN ('t', 'u')) FROM t";

  private static final List<String> SETUP = List.of("CREATE TABLE t (id int PRIMARY KEY, a int)",
      "INSERT INTO t SELECT x, x FROM generate_series(1, 100) x");

  @Test
  void whatTheTimeStopsAndWhatIsLeft() throws Exception {
    same(List.of(
        "SHOW statement_timeout", SHORT, "SHOW statement_timeout", LONG, LONG, NONE, "SELECT 1", STATE,
        // writes, and a table made from a query
        SHORT, "INSERT INTO t SELECT x + 1000, 1 FROM generate_series(1, 100000) x, generate_series(1, 100000) y WHERE x + y < 0",
        "UPDATE t SET a = 0 WHERE (" + LONG + " + t.a) = 0", "DELETE FROM t WHERE (" + LONG + " + t.a) = 0",
        "CREATE TABLE u AS " + LONG, NONE, STATE,
        // a block is aborted, and its settings go with it
        "BEGIN", "INSERT INTO t VALUES (200, 1)", "SET LOCAL statement_timeout = '300ms'", "SHOW statement_timeout", LONG, "SELECT 1",
        "ROLLBACK", "SHOW statement_timeout", STATE,
        "BEGIN", SHORT, LONG, "COMMIT", "SHOW statement_timeout",
        "BEGIN", "SET LOCAL statement_timeout = '300ms'", "COMMIT", "SHOW statement_timeout",
        "BEGIN", SHORT, "COMMIT", LONG, "RESET statement_timeout", "SHOW statement_timeout",
        // a time that is set in a statement is that of the next one
        "SELECT set_config('statement_timeout', '300ms', false)", LONG, NONE));
  }

  @Test
  void theValuesOfTheSetting() throws Exception {
    final List<String> statements = new ArrayList<>();
    for (final String value : List.of("1500", "'1.5s'", "'2min'", "'1h'", "'1 d'", "'1500us'", "'0.6'", "2147483647", "0", "'0'",
        "'25d'", "2147483648", "-1", "'-5s'", "'forever'", "''", "'5 parsecs'", "DEFAULT")) {
      statements.add("SET statement_timeout = " + value);
      statements.add("SHOW statement_timeout");
    }
    same(statements);
  }

  /** Each statement of a message has a time of its own, and one that is stopped takes the message back. */
  @Test
  void aMessageOfSeveralStatements() throws Exception {
    compare((postgres, arcade) -> {
      final List<String> statements = List.of(
          "INSERT INTO t VALUES (201, 1); " + SHORT + "; " + LONG + "; INSERT INTO t VALUES (202, 1)", "SHOW statement_timeout", STATE,
          SHORT + "; " + LONG, NONE);
      assertThat(ran(arcade, true, statements)).isEqualTo(ran(postgres, true, statements));
    });
  }

  /** The statements before one Sync. */
  @Test
  void aBatch() throws Exception {
    compare((postgres, arcade) -> assertThat(batch(arcade)).isEqualTo(batch(postgres)));
  }

  private static List<String> batch(final Side side) throws SQLException {
    try (final Connection connection = side.connect(false)) {
      setUp(connection);
      answer(connection, SHORT);
      final List<String> answers = new ArrayList<>();
      try (final Statement batch = connection.createStatement()) {
        batch.addBatch("INSERT INTO t VALUES (201, 1)");
        batch.addBatch("DELETE FROM t WHERE (" + LONG + " + t.a) = 0");
        batch.addBatch("INSERT INTO t VALUES (202, 1)");
        batch.executeBatch();
        answers.add("ran");
      } catch (final BatchUpdateException e) {
        answers.add(shown((SQLException) e.getCause()));
      }
      answers.add(detailed(connection, NONE));
      answers.add(detailed(connection, STATE));
      return answers;
    }
  }

  /** Each Execute of a portal has a time of its own: what the client does between two of them does not count. */
  @Test
  @Tag("slow")
  void aPortalThatIsReadInParts() throws Exception {
    compare((postgres, arcade) -> {
      for (final Side side : List.of(postgres, arcade))
        try (final Connection connection = side.connect(false); final Statement statement = connection.createStatement()) {
          connection.setAutoCommit(false);
          statement.execute("SET statement_timeout = '3s'");
          statement.setFetchSize(10);
          int read = 0;
          try (final ResultSet rows = statement.executeQuery("SELECT x FROM generate_series(1, 100) x")) {
            while (rows.next())
              if (++read == 10)
                Thread.sleep(3_500);
          }
          assertThat(read).isEqualTo(100);
          connection.rollback();
        }
    });
  }

  @Test
  void aCancelStopsWhatTheTimeStops() throws Exception {
    compare((postgres, arcade) -> {
      for (final boolean simple : new boolean[] { true, false }) {
        final List<List<String>> answers = new ArrayList<>();
        for (final Side side : List.of(postgres, arcade))
          try (final Connection connection = side.connect(simple)) {
            setUp(connection);
            final List<String> answer = new ArrayList<>();
            for (final String sql : List.of(LONG, "UPDATE t SET a = 0 WHERE (" + LONG + " + t.a) = 0", "CREATE TABLE u AS " + LONG))
              answer.add(cancelled(connection, sql));
            answer.add(detailed(connection, STATE));
            answers.add(answer);
          }
        assertThat(answers.get(1)).as("simple %s", simple).isEqualTo(answers.get(0));
        assertThat(answers.get(1).get(0)).contains("57014", "user request");
      }
    });
  }

  private static String cancelled(final Connection connection, final String sql) throws Exception {
    try (final Statement statement = connection.createStatement()) {
      final CompletableFuture<String> answer = CompletableFuture.supplyAsync(() -> {
        try {
          statement.execute(sql);
          return "ran";
        } catch (final SQLException e) {
          return shown(e);
        }
      });
      // again until it arrives while the statement runs
      while (!answer.isDone()) {
        Thread.sleep(200);
        if (!answer.isDone())
          statement.cancel();
      }
      return answer.get();
    }
  }

  @Test
  void theTimeThatAConnectionStartsWith() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql -c statement_timeout=300");
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties)) {
      assertThat(answers(connection, List.of("SHOW statement_timeout", LONG, NONE, "RESET statement_timeout", "SHOW statement_timeout",
          LONG))).containsExactly("SHOW statement_timeout -> rows [300ms]", LONG + " -> error 57014", NONE + " -> count 0",
          "RESET statement_timeout -> count 0", "SHOW statement_timeout -> rows [300ms]", LONG + " -> error 57014");
    }
  }

  /** The rows are sent in the time of the statement, as in PostgreSQL: a client that does not read them does not hold it. */
  @Test
  @Tag("slow")
  void aClientThatDoesNotReadTheRows() throws Exception {
    final String cap = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    try (final Socket socket = new Socket("localhost", getServerPostgresPort())) {
      socket.setSoTimeout(60_000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "root", getDatabaseName());
      readMessage(in);
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readMessageOfType(in, 'Z');
      sendSimpleQuery(out, "SET arcadedb.language = 'postgresql'; SET statement_timeout = '5s'");
      readUntilReadyForQuery(in);
      // 100 MB, which no buffer of a connection holds
      sendSimpleQuery(out, "SELECT repeat('w', 100000) FROM generate_series(1, 1000)");
      Thread.sleep(6_000);
      int rows = 0;
      String error = null;
      for (PostgresWireMessages.WireMessage message = readWireMessage(in); message.type() != 'Z'; message = readWireMessage(in))
        if (message.type() == 'D')
          rows++;
        else if (message.type() == 'E')
          error = new String(message.body());
      assertThat(error).contains("57014", "canceling statement due to statement timeout");
      assertThat(rows).isBetween(1, 999);
    } finally {
      if (cap == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, cap);
    }
  }

  private void same(final List<String> statements) throws Exception {
    compare((postgres, arcade) -> {
      for (final boolean simple : new boolean[] { true, false })
        assertThat(ran(arcade, simple, statements)).as("simple %s", simple).isEqualTo(ran(postgres, simple, statements));
    });
  }

  private static List<String> ran(final Side side, final boolean simple, final List<String> statements) throws SQLException {
    try (final Connection connection = side.connect(simple)) {
      setUp(connection);
      final List<String> answers = new ArrayList<>();
      for (final String statement : statements)
        answers.add(statement + " -> " + detailed(connection, statement));
      return answers;
    }
  }

  private static void setUp(final Connection connection) {
    answer(connection, "DROP TABLE IF EXISTS u");
    answer(connection, "DROP TABLE IF EXISTS t");
    for (final String statement : SETUP)
      assertThat(answer(connection, statement)).doesNotStartWith("error");
  }

  /** {@link #answer}, and for an error its message and its hint. */
  private static String detailed(final Connection connection, final String sql) {
    try (final Statement statement = connection.createStatement()) {
      boolean rows = statement.execute(sql);
      final StringBuilder answer = new StringBuilder();
      while (rows || statement.getUpdateCount() >= 0) {
        if (rows)
          try (final ResultSet result = statement.getResultSet()) {
            while (result.next())
              for (int i = 1; i <= result.getMetaData().getColumnCount(); i++)
                answer.append(result.getString(i)).append('|');
          }
        answer.append(';');
        rows = statement.getMoreResults();
      }
      return answer.toString();
    } catch (final SQLException e) {
      return shown(e);
    }
  }

  /** Without the words that the wire puts before the error of every setting. */
  private static String shown(final SQLException error) {
    final ServerErrorMessage message = error instanceof PSQLException e ? e.getServerErrorMessage() : null;
    return (error.getSQLState() + " " + (message == null ? error.getMessage() : message.getMessage() + " " + message.getHint()))
        .replace("Error on executing query: ", "");
  }
}
