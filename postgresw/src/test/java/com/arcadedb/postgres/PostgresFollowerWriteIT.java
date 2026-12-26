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

import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.math.BigDecimal;
import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.server.ha.raft.BaseRaftHATest;
import org.postgresql.PGConnection;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.Supplier;

import static com.arcadedb.postgres.PostgresWireMessages.readUntilReadyForQuery;
import static com.arcadedb.postgres.PostgresWireMessages.sendSimpleQuery;
import static com.arcadedb.postgres.PostgresWireProtocolTestBase.readMessageOfType;
import static com.arcadedb.postgres.PostgresWireProtocolTestBase.sendPasswordMessage;
import static com.arcadedb.postgres.PostgresWireProtocolTestBase.sendStartupMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A write of the {@code postgresql} language that a follower sends to its leader answers as one that the leader runs (fork issues
 * #868 and #721): the number of rows and no result, and a Describe that writes nothing.
 */
@Tag("slow")
class PostgresFollowerWriteIT extends BaseRaftHATest {
  private final int[] postgresPorts = allocateFixturePorts(3);

  @Override
  protected void onServerConfiguration(final ContextConfiguration config) {
    super.onServerConfiguration(config);
    final int index = serverIndexOf(config);
    config.setValue(GlobalConfiguration.SERVER_PLUGINS.getKey(), "Postgres:com.arcadedb.postgres.PostgresProtocolPlugin");
    config.setValue(GlobalConfiguration.POSTGRES_PORT.getKey(), String.valueOf(postgresPorts[index]));
    config.setValue(GlobalConfiguration.POSTGRES_LANGUAGES.getKey(), "cypher,postgresql");
    config.setValue(GlobalConfiguration.SERVER_HTTP_QUERY_MAX_RESULT_ROWS.getKey(), "30000");
  }

  @Override
  protected int getServerCount() {
    return 3;
  }

  @Test
  @Timeout(300)
  void aWriteSentToAFollowerAnswersTheNumberOfRows() throws Exception {
    final int leader = requireLeaderIndex();
    for (final String queryMode : List.of("extended", "simple"))
      try (final Connection connection = connect(firstFollowerOf(leader), queryMode, "postgresql");
          final Statement statement = connection.createStatement()) {
        final String t = "counted_" + queryMode;
        assertThat(statement.executeUpdate("CREATE TABLE " + t + " (id int PRIMARY KEY, x int)")).isZero();
        waitForAllServers();
        try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO " + t + " VALUES (?, ?)")) {
          // past the threshold at which the driver prepares on the server and describes the statement alone
          for (int i = 1; i <= 8; i++) {
            insert.setInt(1, i);
            insert.setInt(2, i);
            assertThat(insert.executeUpdate()).isEqualTo(1);
          }
          insert.setInt(1, 9);
          insert.setInt(2, 9);
          assertThat(insert.execute()).isFalse();
          assertThat(insert.getUpdateCount()).isEqualTo(1);
          for (int i = 10; i <= 12; i++) {
            insert.setInt(1, i);
            insert.setInt(2, i);
            insert.addBatch();
          }
          assertThat(insert.executeBatch()).containsExactly(1, 1, 1);
        }
        waitForAllServers();
        assertThat(statement.executeUpdate("INSERT INTO " + t + " VALUES (13, 13), (14, 14)")).isEqualTo(2);
        waitForAllServers();
        assertThat(statement.executeUpdate("INSERT INTO " + t + " SELECT id + 100, x FROM " + t + " WHERE id <= 3")).isEqualTo(3);
        waitForAllServers();
        assertThat(statement.executeUpdate("UPDATE " + t + " SET x = 0 WHERE id <= 4")).isEqualTo(4);
        waitForAllServers();
        assertThat(statement.executeUpdate("DELETE FROM " + t + " WHERE id > 100")).isEqualTo(3);
        waitForAllServers();
        assertThat(statement.executeUpdate("WITH old AS (SELECT 1) DELETE FROM " + t + " WHERE id = 14")).isEqualTo(1);
        waitForAllServers();
        assertThat(statement.executeUpdate("UPDATE " + t + " SET x = 1 WHERE id = 999")).isZero();
        // inside a transaction of the client the write runs on the follower, as before
        connection.setAutoCommit(false);
        assertThat(statement.executeUpdate("INSERT INTO " + t + " VALUES (200, 200)")).isEqualTo(1);
        connection.rollback();
        connection.setAutoCommit(true);
        waitForAllServers();
        assertThat(rows(statement, "SELECT count(*) FROM " + t)).containsExactly("13");
        assertThat(statement.executeUpdate("DROP TABLE " + t)).isZero();
        waitForAllServers();
      }
    // the other languages of the port answer as they did
    try (final Connection connection = connect(firstFollowerOf(leader), "extended", null);
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE DOCUMENT TYPE SqlWritten");
      waitForAllServers();
      assertThat(statement.executeUpdate("INSERT INTO SqlWritten SET a = 1")).isEqualTo(1);
    }
  }

  /** A follower would send each row of a COPY to the leader, to be committed by itself, so it refuses the load before the data. */
  @Test
  @Timeout(300)
  void copyFromIsForTheLeaderAndCopyToRunsAnywhere() throws Exception {
    final int leader = requireLeaderIndex();
    final int follower = firstFollowerOf(leader);
    try (final Connection connection = connect(leader, "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE loaded (id int PRIMARY KEY)");
      assertThat(connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY loaded FROM STDIN",
          new ByteArrayInputStream("1\n2\n".getBytes(StandardCharsets.UTF_8)))).isEqualTo(2);
    }
    waitForAllServers();
    try (final Connection connection = connect(follower, "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY loaded FROM STDIN",
          new ByteArrayInputStream("3\n".getBytes(StandardCharsets.UTF_8))))
          .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("0A000"))
          .hasMessageContaining("connect to the leader");
      final ByteArrayOutputStream out = new ByteArrayOutputStream();
      connection.unwrap(PGConnection.class).getCopyAPI().copyOut("COPY loaded TO STDOUT", out);
      assertThat(out.toString(StandardCharsets.UTF_8).lines()).containsExactlyInAnyOrder("1", "2");
      // the connection is in step, and nothing of the refused load is there
      assertThat(rows(statement, "SELECT count(*) FROM loaded")).containsExactly("2");
    }
  }

  /** A statement that the leader refuses has the same SQLSTATE on a follower. */
  @Test
  @Timeout(300)
  void aWriteFailsAsOnTheLeader() throws Exception {
    final int leader = requireLeaderIndex();
    try (final Connection connection = connect(leader, "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE typed (id int PRIMARY KEY, b bigint, n numeric(10,2), f double precision, t text, o boolean,"
          + " d date, s timestamp, z timestamptz, u uuid, j jsonb, a int[], y bytea)");
    }
    waitForAllServers();
    getServerDatabase(leader, getDatabaseName()).command("postgresql", "INSERT INTO typed (id) VALUES (1)");
    waitForAllServers();
    for (final String sql : List.of("INSERT INTO typed (id) VALUES (1)", "INSERT INTO nowhere VALUES (1)",
        "UPDATE typed SET nothing = 1", "INSERT INTO typed (id) VALUES ('x')", "COPY nowhere TO STDOUT")) {
      final List<String> states = new ArrayList<>();
      for (final int server : new int[] { leader, firstFollowerOf(leader) })
        try (final Connection connection = connect(server, "extended", "postgresql");
            final Statement statement = connection.createStatement()) {
          String state = "none";
          try {
            statement.executeUpdate(sql);
          } catch (final SQLException refused) {
            state = refused.getSQLState();
          }
          states.add(state);
        }
      assertThat(states.get(1)).as(sql).isNotEqualTo("none").isEqualTo(states.get(0));
    }
  }

  /** The rule of a unique key over NULLs (fork issue #982) reaches the followers with the schema. */
  @Test
  @Timeout(300)
  void aUniqueKeyTakesTwoNullsOnEveryServer() throws Exception {
    final int leader = requireLeaderIndex();
    try (final Connection connection = connect(leader, "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE keyed (a int, b int, UNIQUE (a, b))");
    }
    waitForAllServers();
    for (final int server : new int[] { firstFollowerOf(leader), leader })
      try (final Connection connection = connect(server, "extended", "postgresql");
          final Statement statement = connection.createStatement()) {
        assertThat(statement.executeUpdate("INSERT INTO keyed VALUES (1, NULL), (1, NULL)")).isEqualTo(2);
      }
    waitForAllServers();
    for (int server = 0; server < getServerCount(); server++)
      assertThat(getServerDatabase(server, getDatabaseName()).countType("keyed", true)).isEqualTo(4);
  }

  /**
   * Every type in the RETURNING of a follower's write is what the leader answers for the same statement, in the text and in the
   * binary format, in a session of another time zone, with values that JSON has no form for.
   */
  @Test
  @Timeout(300)
  void returningAnswersEveryTypeAsOnTheLeader() throws Exception {
    final int leader = requireLeaderIndex();
    final int follower = firstFollowerOf(leader);
    final var database = getServerDatabase(leader, getDatabaseName());
    database.command("postgresql", "CREATE TYPE mood AS ENUM ('sad', 'happy')");
    database.command("postgresql", "CREATE TABLE every (i int, l bigint, h smallint, n numeric(10,2), r real,"
        + " f double precision, t text, v varchar(5), o boolean, d date, tm time, s timestamp, z timestamptz, iv interval,"
        + " u uuid, j jsonb, js json, a int[], na numeric[], za timestamp[], da date[], g double precision[], y bytea,"
        + " ys bytea[], m mood, e text, c char(5))");
    waitForAllServers();

    final String returning = " RETURNING *";
    final List<String> statements = List.of(
        "INSERT INTO every VALUES (1, 5000000000, 7, 12.50, 1.5, 0.1, 'a b', 'cd', true, '2026-03-01', '10:11:12.5',"
            + " '2026-03-01 10:11:12.123456', '2026-03-01 10:11:12+02', '1 year 2 days 3 seconds',"
            + " '00000000-0000-0000-0000-000000000001', '{\"k\": [1, null], \"a\": 1.50}', '{\"k\":  1}', '{1,2}',"
            + " '{1.50,2}', ARRAY['2026-03-01 10:11:12'::timestamp], ARRAY['2026-03-01'::date], '{1.5,2}', '\\x0102',"
            + " ARRAY['\\x0102'::bytea, '\\x'::bytea], 'happy', '', 'ab')" + returning,
        "INSERT INTO every VALUES (2, -5, -1, -0.10, 'NaN', 'Infinity', 'NaN', 'x', false, 'infinity', '00:00',"
            + " '-infinity', 'infinity', '-1 day', NULL, '[1, 2]', 'null', '{}', NULL, ARRAY['infinity'::timestamp],"
            + " ARRAY['-infinity'::date], '{-Infinity,NaN}', '\\x', NULL, 'sad', 'Infinity', 'abcde')" + returning,
        "INSERT INTO every (i, d, s, z, f) VALUES (3, '0001-01-01'::date - 400, '0001-01-01'::timestamp, '9999-12-31 23:00:00+00'::timestamptz,"
            + " '-0')" + returning,
        "INSERT INTO every (i) VALUES (4)" + returning,
        "UPDATE every SET l = 1 WHERE i = 4 RETURNING i, i, l, n + 0.000, z, c, now() IS NOT NULL, ARRAY[1, NULL, 2], 'x'");

    // a negative prepareThreshold asks for the binary format
    for (final String mode : List.of("extended", "simple", "binary")) {
      final List<List<String>> answers = new ArrayList<>();
      for (final int server : new int[] { leader, follower }) {
        database.command("postgresql", "DELETE FROM every");
        waitForAllServers();
        try (final Connection connection = connect(server, "simple".equals(mode) ? "simple" : "extended", "postgresql");
            final Statement statement = connection.createStatement()) {
          if ("binary".equals(mode))
            connection.unwrap(PGConnection.class).setPrepareThreshold(-1);
          statement.execute("SET TimeZone = 'America/New_York'");
          final List<String> answer = new ArrayList<>();
          for (final String sql : statements) {
            try (final PreparedStatement prepared = connection.prepareStatement(sql)) {
              answer.addAll(rows(prepared.executeQuery()));
            }
          }
          answers.add(answer);
        }
        waitForAllServers();
      }
      assertThat(answers.get(1)).as(mode).isEqualTo(answers.get(0));
    }
  }

  /** The parameters of a follower's write and the values that it returns are those of the leader. */
  @Test
  @Timeout(300)
  void parametersOfAFollowersWriteAreStoredAsOnTheLeader() throws Exception {
    final int leader = requireLeaderIndex();
    getServerDatabase(leader, getDatabaseName()).command("postgresql",
        "CREATE TABLE bound (y bytea, z timestamptz, n numeric(10,2), d date)");
    waitForAllServers();
    final List<List<String>> answers = new ArrayList<>();
    for (final int server : new int[] { leader, firstFollowerOf(leader) })
      try (final Connection connection = connect(server, "extended", "postgresql");
          final PreparedStatement prepared = connection.prepareStatement("INSERT INTO bound VALUES (?, ?, ?, ?) RETURNING *")) {
        prepared.setBytes(1, new byte[] { 1, 2 });
        prepared.setObject(2, OffsetDateTime.parse("2026-03-01T10:11:12+02:00"));
        prepared.setBigDecimal(3, new BigDecimal("12.50"));
        prepared.setObject(4, LocalDate.of(2026, 3, 1));
        answers.add(rows(prepared.executeQuery()));
        waitForAllServers();
      }
    assertThat(answers.get(1)).isEqualTo(answers.get(0));
  }

  /**
   * A follower's write answers more rows than the default limit of the HTTP endpoint that it goes through, and one that would pass
   * the hard ceiling of a response is refused and writes nothing.
   */
  @Test
  @Timeout(300)
  void aLargeAnswerIsWholeOrRefused() throws Exception {
    final int leader = requireLeaderIndex();
    getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE many (a int)");
    waitForAllServers();
    try (final Connection connection = connect(firstFollowerOf(leader), "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      assertThat(rows(statement, "INSERT INTO many SELECT g FROM generate_series(1, 25000) g RETURNING a")).hasSize(25000);
      assertThatThrownBy(() -> statement.executeQuery("INSERT INTO many SELECT g FROM generate_series(1, 30001) g RETURNING a"))
          .hasMessageContaining(GlobalConfiguration.SERVER_HTTP_QUERY_MAX_RESULT_ROWS.getKey());
    }
    waitForAllServers();
    assertThat(getServerDatabase(leader, getDatabaseName()).countType("many", false)).isEqualTo(25000);
  }

  /**
   * A statement that was described before the leader changed the table, and that the follower has not seen change, is not
   * answered under the old columns: the error says that the write is done.
   */
  @Test
  @Timeout(300)
  void otherColumnsThanDescribedAreAnErrorThatSaysTheWriteIsDone() throws Exception {
    final int leader = requireLeaderIndex();
    final int follower = firstFollowerOf(leader);
    getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE widening (a int)");
    waitForAllServers();
    final Object stateMachine = getRaftPlugin(follower).getRaftHAServer().getStateMachine();
    final Field field = stateMachine.getClass().getDeclaredField("replacement");
    field.setAccessible(true);
    final Object replacement = field.get(stateMachine);
    final Method gateOf = replacement.getClass().getDeclaredMethod("installApplyGate", String.class);
    gateOf.setAccessible(true);
    try (final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", postgresPorts[follower]), 2000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "root", getDatabaseName());
      readMessageOfType(in, 'R');
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readUntilReadyForQuery(in);
      sendSimpleQuery(out, "SET arcadedb.language = 'postgresql'");
      readUntilReadyForQuery(in);
      PostgresWireMessages.sendParse(out, "s", "INSERT INTO widening (a) VALUES (1) RETURNING *");
      PostgresWireMessages.sendDescribe(out, 'S', "s");
      PostgresWireMessages.sendSync(out);
      assertThat(PostgresWireMessages.messageTypesOf(readUntilReadyForQuery(in))).doesNotContain('E');

      final Lock gate = (Lock) gateOf.invoke(replacement, getDatabaseName());
      gate.lock();
      try {
        getServerDatabase(leader, getDatabaseName()).command("postgresql", "ALTER TABLE widening ADD COLUMN c int DEFAULT 7");
        PostgresWireMessages.sendBind(out, "", "s");
        PostgresWireMessages.sendExecute(out, "");
        PostgresWireMessages.sendSync(out);
        final var answer = PostgresWireMessages.readUntilReadyForQuery(in);
        assertThat(PostgresWireMessages.sqlStateOf(answer)).isEqualTo("0A000");
        assertThat(PostgresWireMessages.messageTypesOf(answer)).doesNotContain('D');
      } finally {
        gate.unlock();
      }
    }
    waitForAllServers();
    assertThat(getServerDatabase(leader, getDatabaseName()).countType("widening", false)).isEqualTo(1);
  }

  /** A Describe of a portal of a write, with no Execute, writes nothing on a follower as on the leader. */
  @Test
  @Timeout(300)
  void aDescribeOfAWriteOnAFollowerWritesNothing() throws Exception {
    final int leader = requireLeaderIndex();
    getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE untouched (a int)");
    waitForAllServers();
    try (final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", postgresPorts[firstFollowerOf(leader)]), 2000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "root", getDatabaseName());
      readMessageOfType(in, 'R');
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readUntilReadyForQuery(in);
      sendSimpleQuery(out, "SET arcadedb.language = 'postgresql'");
      readUntilReadyForQuery(in);
      for (final String sql : List.of("INSERT INTO untouched VALUES (1)", "INSERT INTO untouched VALUES (2) RETURNING a")) {
        send(out, 'P', "", sql, "\0\0");
        send(out, 'B', "", "", "\0\0\0\0\0\0");
        send(out, 'D', "P", null, "");
        send(out, 'S', null, null, "");
        assertThat(PostgresWireMessages.messageTypesOf(readUntilReadyForQuery(in))).as(sql).doesNotContain('E');
      }
    }
    waitForAllServers();
    assertThat(getServerDatabase(leader, getDatabaseName()).countType("untouched", false)).isZero();
  }

  /** A table that the follower has not applied yet is waited for, not refused. */
  @Test
  @Timeout(300)
  void aWriteToATableTheFollowerDoesNotHaveYetIsPlannedOnceItHasIt() throws Exception {
    final int leader = requireLeaderIndex();
    final int follower = firstFollowerOf(leader);
    final Object stateMachine = getRaftPlugin(follower).getRaftHAServer().getStateMachine();
    final Field field = stateMachine.getClass().getDeclaredField("replacement");
    field.setAccessible(true);
    final Object replacement = field.get(stateMachine);
    final Method gateOf = replacement.getClass().getDeclaredMethod("installApplyGate", String.class);
    gateOf.setAccessible(true);
    try (final Connection connection = connect(follower, "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      final Lock gate = (Lock) gateOf.invoke(replacement, getDatabaseName());
      final CompletableFuture<Integer> written;
      // holds back the apply of this database on the follower
      gate.lock();
      try {
        getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE behind (a int)");
        written = onItsOwnThread(() -> {
          try {
            return statement.executeUpdate("INSERT INTO behind VALUES (1)");
          } catch (final SQLException e) {
            throw new IllegalStateException(e);
          }
        });
        // long enough for the write to be planned while the table is missing; a shorter wait only tests less
        Thread.sleep(2_000);
      } finally {
        gate.unlock();
      }
      assertThat(written.get(60, TimeUnit.SECONDS)).isEqualTo(1);
    }
  }

  /** A column that the follower does not have yet is among those of RETURNING *. */
  @Test
  @Timeout(300)
  void returningNamesTheColumnsThatTheLeaderHas() throws Exception {
    final int leader = requireLeaderIndex();
    final int follower = firstFollowerOf(leader);
    getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE growing (a int)");
    waitForAllServers();
    final Object stateMachine = getRaftPlugin(follower).getRaftHAServer().getStateMachine();
    final Field field = stateMachine.getClass().getDeclaredField("replacement");
    field.setAccessible(true);
    final Object replacement = field.get(stateMachine);
    final Method gateOf = replacement.getClass().getDeclaredMethod("installApplyGate", String.class);
    gateOf.setAccessible(true);
    try (final Connection connection = connect(follower, "extended", "postgresql");
        final Statement statement = connection.createStatement()) {
      final Lock gate = (Lock) gateOf.invoke(replacement, getDatabaseName());
      final CompletableFuture<List<String>> written;
      gate.lock();
      try {
        getServerDatabase(leader, getDatabaseName()).command("postgresql", "ALTER TABLE growing ADD COLUMN c int DEFAULT 7");
        written = onItsOwnThread(() -> {
          try {
            return rows(statement, "INSERT INTO growing (a) VALUES (1) RETURNING *");
          } catch (final SQLException e) {
            throw new IllegalStateException(e);
          }
        });
        Thread.sleep(2_000);
      } finally {
        gate.unlock();
      }
      assertThat(written.get(60, TimeUnit.SECONDS)).containsExactly("a int4|c int4|", "1|7");
    }
  }

  /** What JSON has no form for, a float that is not finite and bytes, is the same in the RETURNING of a follower's write. */
  @Test
  @Timeout(300)
  void returningAnswersNotFiniteFloatsAndArraysOfBytesAsOnTheLeader() throws Exception {
    final int leader = requireLeaderIndex();
    getServerDatabase(leader, getDatabaseName()).command("postgresql",
        "CREATE TABLE edges (r real, f double precision, g double precision[], y bytea[])");
    waitForAllServers();
    final String sql = "INSERT INTO edges VALUES ('NaN', 'Infinity', '{-Infinity,NaN,1.5}', ARRAY['\\x0102'::bytea, '\\x'::bytea])"
        + " RETURNING *";
    for (final String queryMode : List.of("extended", "simple")) {
      final List<List<String>> answers = new ArrayList<>();
      for (final int server : new int[] { leader, firstFollowerOf(leader) }) {
        try (final Connection connection = connect(server, queryMode, "postgresql");
            final Statement statement = connection.createStatement()) {
          answers.add(rows(statement, sql));
        }
        waitForAllServers();
      }
      assertThat(answers.get(1)).as(queryMode).isEqualTo(answers.get(0));
    }
  }

  /**
   * A follower that cannot catch up runs nothing and says that the statement can be sent again, also for a write behind a read in
   * the same pipeline, whose implicit transaction is open by then.
   */
  @Test
  @Timeout(300)
  void aWriteOnAFollowerThatCannotCatchUpCanBeSentAgain() throws Exception {
    final int leader = requireLeaderIndex();
    final int follower = firstFollowerOf(leader);
    final Object stateMachine = getRaftPlugin(follower).getRaftHAServer().getStateMachine();
    final Field field = stateMachine.getClass().getDeclaredField("replacement");
    field.setAccessible(true);
    final Object replacement = field.get(stateMachine);
    final Method gateOf = replacement.getClass().getDeclaredMethod("installApplyGate", String.class);
    gateOf.setAccessible(true);
    try (final Connection connection = connect(follower, "extended", "postgresql");
        final Statement statement = connection.createStatement();
        final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", postgresPorts[follower]), 2000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "root", getDatabaseName());
      readMessageOfType(in, 'R');
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readUntilReadyForQuery(in);
      sendSimpleQuery(out, "SET arcadedb.language = 'postgresql'");
      readUntilReadyForQuery(in);

      statement.execute("CREATE TABLE seen (a int)");
      waitForAllServers();
      final Lock gate = (Lock) gateOf.invoke(replacement, getDatabaseName());
      gate.lock();
      try {
        getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE unseen (a int)");
        assertThat(statement.executeUpdate("INSERT INTO seen VALUES (1)")).isEqualTo(1);
        String state = "none";
        try {
          statement.executeUpdate("INSERT INTO unseen VALUES (1)");
        } catch (final SQLException refused) {
          state = refused.getSQLState();
        }
        assertThat(state).isEqualTo("40001");

        PostgresWireMessages.sendParse(out, "", "SELECT 1");
        PostgresWireMessages.sendBind(out, "", "");
        PostgresWireMessages.sendExecute(out, "");
        PostgresWireMessages.sendParse(out, "", "INSERT INTO unseen VALUES (2)");
        PostgresWireMessages.sendBind(out, "", "");
        PostgresWireMessages.sendDescribe(out, 'P', "");
        PostgresWireMessages.sendExecute(out, "");
        PostgresWireMessages.sendSync(out);
        assertThat(PostgresWireMessages.sqlStateOf(PostgresWireMessages.readUntilReadyForQuery(in))).isEqualTo("40001");
      } finally {
        gate.unlock();
      }
    }
    waitForAllServers();
    assertThat(getServerDatabase(leader, getDatabaseName()).countType("unseen", false)).isZero();
  }

  /** The column types and then each row, its values joined. */
  private static List<String> rows(final Statement statement, final String sql) throws SQLException {
    return rows(statement.executeQuery(sql));
  }

  private static List<String> rows(final ResultSet result) throws SQLException {
    final List<String> rows = new ArrayList<>();
    try (result) {
      final ResultSetMetaData columns = result.getMetaData();
      if (columns.getColumnCount() > 1) {
        final StringBuilder types = new StringBuilder();
        for (int i = 1; i <= columns.getColumnCount(); i++)
          types.append(columns.getColumnName(i)).append(' ').append(columns.getColumnTypeName(i)).append('|');
        rows.add(types.toString());
      }
      while (result.next()) {
        final StringBuilder row = new StringBuilder();
        for (int i = 1; i <= columns.getColumnCount(); i++)
          // pgjdbc names the array of the bytes of a bytea in the binary format, not the bytes
          row.append(i > 1 ? "|" : "").append("bytea".equals(columns.getColumnTypeName(i)) && result.getBytes(i) != null
              ? HexFormat.of().formatHex(result.getBytes(i)) : result.getString(i));
        rows.add(row.toString());
      }
    }
    return rows;
  }

  /**
   * A statement that waits for the server, on a thread of its own. The common pool has one thread on a host with two cores, and the
   * cluster in this JVM completes its requests to the leader there: held by the test, none of them is answered.
   */
  private static <T> CompletableFuture<T> onItsOwnThread(final Supplier<T> statement) {
    return CompletableFuture.supplyAsync(statement, command -> new Thread(command, "test-statement").start());
  }

  /** A message of the extended protocol: up to two strings and then bytes. */
  private static void send(final DataOutputStream out, final char type, final String first, final String second, final String rest)
      throws IOException {
    final ByteArrayOutputStream body = new ByteArrayOutputStream();
    if (first != null) {
      body.write(first.getBytes(StandardCharsets.UTF_8));
      // the kind of a Describe is one byte, not a string
      if (type != 'D')
        body.write(0);
    }
    if (type == 'D')
      body.write(0);
    if (second != null) {
      body.write(second.getBytes(StandardCharsets.UTF_8));
      body.write(0);
    }
    body.write(rest.getBytes(StandardCharsets.UTF_8));
    out.writeByte(type);
    out.writeInt(4 + body.size());
    body.writeTo(out);
    out.flush();
  }

  private Connection connect(final int serverIndex, final String queryMode, final String language) throws SQLException {
    final Properties props = new Properties();
    props.setProperty("user", "root");
    props.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    props.setProperty("sslmode", "disable");
    props.setProperty("preferQueryMode", queryMode);
    if (language != null)
      props.setProperty("options", "-c arcadedb.language=" + language);
    return DriverManager.getConnection("jdbc:postgresql://localhost:" + postgresPorts[serverIndex] + "/" + getDatabaseName(), props);
  }
}
