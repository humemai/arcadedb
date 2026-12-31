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

import java.nio.file.Path;
import java.nio.file.Files;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.engine.ComponentFile;
import com.arcadedb.engine.MaintenanceCoordinator;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.HAServerPlugin;
import com.arcadedb.server.ServerControlPlane;
import com.arcadedb.server.security.ServerSecurity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static com.arcadedb.postgres.PostgresWireMessages.readUntilReadyForQuery;
import static com.arcadedb.postgres.PostgresWireMessages.readWireMessage;
import static com.arcadedb.postgres.PostgresWireMessages.sendBind;
import static com.arcadedb.postgres.PostgresWireMessages.sendExecute;
import static com.arcadedb.postgres.PostgresWireMessages.sendParse;
import static com.arcadedb.postgres.PostgresWireMessages.sendSimpleQuery;
import static com.arcadedb.postgres.PostgresWireMessages.sendSync;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * {@code CREATE DATABASE} and {@code DROP DATABASE} of the {@code postgresql} language (fork issue #1010), which the test runners
 * of Django and Rails send from a connection to the database {@code postgres}. The SQLSTATEs are those of PostgreSQL 18.
 */
class PostgreSQLDatabaseStatementsTest extends PostgresWireProtocolTestBase {

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sql,postgresql");
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void theStatementsOfTheTestRunners(final String mode) throws Exception {
    getServer(0).createDatabase("postgres", ComponentFile.MODE.READ_WRITE);
    try (final Connection maintenance = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "postgres", mode)) {
      // Django
      execute(maintenance, "CREATE DATABASE \"test_d\" ");
      assertThat(getServer(0).isDatabaseOfServer("test_d")).isTrue();
      assertRefused(maintenance, "CREATE DATABASE \"test_d\" ", "42P04", "database \"test_d\" already exists");
      try (final Connection test = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "test_d", mode)) {
        execute(test, "CREATE TABLE t (id int PRIMARY KEY)");
        execute(test, "INSERT INTO t VALUES (1)");
      }
      execute(maintenance, "DROP DATABASE \"test_d\"");
      assertThat(getServer(0).isDatabaseOfServer("test_d")).isFalse();
      assertThat(directory("test_d")).doesNotExist();

      // Rails, whose development environment appends a comment
      assertThat(execute(maintenance, "DROP DATABASE IF EXISTS \"d\"")).contains("database \"d\" does not exist, skipping");
      execute(maintenance, "CREATE DATABASE \"d\" ENCODING = 'utf8' /*application='D'*/");
      assertThat(execute(maintenance, "DROP DATABASE IF EXISTS \"d\" /*application='D'*/")).isNull();
      assertThat(getServer(0).isDatabaseOfServer("d")).isFalse();
      assertRefused(maintenance, "DROP DATABASE d", "3D000", "database \"d\" does not exist");
      // the parallel workers of Rails connect first, and create the database when the refusal names it
      assertThatThrownBy(() -> connect("root", DEFAULT_PASSWORD_FOR_TESTS, "d_0", mode)).isInstanceOfSatisfying(SQLException.class,
          e -> {
            assertThat(e.getSQLState()).isEqualTo("3D000");
            assertThat(e.getMessage()).contains("database \"d_0\" does not exist");
          });
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void optionsAndNames(final String mode) throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      execute(connection, "create database TestDb with owner = root template template0 encoding 'UNICODE' connection limit -1");
      assertThat(getServer(0).isDatabaseOfServer("testdb")).isTrue();
      execute(connection, "DROP /* c /* nested */ */ DATABASE -- d\n TESTDB WITH (FORCE)");
      execute(connection, "CREATE DATABASE \"A b\"");
      try (final Connection other = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "A b", mode)) {
        assertThat(query(other, "SELECT current_database()")).isEqualTo("A b");
      }
      execute(connection, "DROP DATABASE \"A b\" (force)");

      for (final String[] refused : new String[][] {
          { "CREATE DATABASE x ENCODING 'latin1'", "22023" },
          { "CREATE DATABASE x TEMPLATE " + getDatabaseName(), "0A000" },
          { "CREATE DATABASE x TEMPLATE nope", "3D000" },
          { "CREATE DATABASE x OWNER someone", "0A000" },
          { "CREATE DATABASE x CONNECTION LIMIT 5", "0A000" },
          { "CREATE DATABASE x LC_COLLATE 'C'", "0A000" },
          { "CREATE DATABASE x bogus_option 1", "42601" },
          { "CREATE DATABASE x ENCODING 'utf8' ENCODING 'utf8'", "42601" },
          { "CREATE DATABASE IF NOT EXISTS x", "42601" },
          { "CREATE DATABASE \"\"", "42601" },
          { "DROP DATABASE x, y", "42601" },
          { "DROP DATABASE x CASCADE", "42601" },
          { "DROP DATABASE x WITH", "42601" } })
        assertRefused(connection, refused[0], refused[1], "");
      assertThat(getServer(0).isDatabaseOfServer("x")).isFalse();

      final File outside = directory("x").getParentFile().getAbsoluteFile().getParentFile();
      for (final String name : new String[] { "../escaped", "a/b", "a\\b", "..", ".", ".hidden", "a?b", "a*" }) {
        assertRefused(connection, "CREATE DATABASE \"" + name + "\"", "42602", "");
        assertRefused(connection, "DROP DATABASE \"" + name + "\"", "3D000", "");
        assertThat(execute(connection, "DROP DATABASE IF EXISTS \"" + name + "\"")).contains("skipping");
      }
      assertThat(new File(outside, "escaped")).doesNotExist();
      assertThat(directory(getDatabaseName())).exists();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void transactionBlocksAndDatabasesInUse(final String mode) throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      execute(connection, "CREATE DATABASE busy");

      connection.setAutoCommit(false);
      for (final String statement : new String[] { "CREATE DATABASE x", "DROP DATABASE busy", "DROP DATABASE IF EXISTS nope" }) {
        assertRefused(connection, statement, "25001", "cannot run inside a transaction block");
        connection.rollback();
      }
      connection.setAutoCommit(true);

      assertRefused(connection, "DROP DATABASE " + getDatabaseName(), "55006", "cannot drop the currently open database");

      try (final Connection other = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "busy", mode)) {
        assertRefused(connection, "DROP DATABASE busy", "55006", "database \"busy\" is being accessed by other users");
        assertThat(query(other, "SELECT 1")).isEqualTo("1");
        execute(connection, "DROP DATABASE busy WITH (FORCE)");
        assertThatThrownBy(() -> query(other, "SELECT 1")).isInstanceOf(SQLException.class);
      }
      assertThat(getServer(0).isDatabaseOfServer("busy")).isFalse();
      assertThat(getServer(0).isDatabaseOfServer("x")).isFalse();
    }
  }

  /** A simple query of several statements is a transaction block, which neither statement runs in. */
  @ParameterizedTest
  @ValueSource(strings = { "simple" })
  void severalStatementsInOneMessage(final String mode) throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      assertRefused(connection, "SELECT 1; CREATE DATABASE x", "25001", "cannot run inside a transaction block");
      assertRefused(connection, "CREATE DATABASE x; SELECT 1", "25001", "cannot run inside a transaction block");
      assertThat(getServer(0).isDatabaseOfServer("x")).isFalse();
    }
  }

  /** As over HTTP, only the server administrator creates and drops databases, whatever a user may do inside one. */
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void anotherUserIsRefused(final String mode) throws Exception {
    final ServerSecurity security = getServer(0).getSecurity();
    security.createUser(new JSONObject().put("name", "low").put("password", security.encodePassword("lowpassword"))
        .put("databases", new JSONObject().put(getDatabaseName(), new JSONArray(List.of("admin")))));
    try (final Connection connection = connect("low", "lowpassword", getDatabaseName(), mode)) {
      for (final String statement : new String[] { "CREATE DATABASE x", "CREATE DATABASE " + getDatabaseName(),
          "CREATE DATABASE \"../x\"", "DROP DATABASE " + getDatabaseName(), "DROP DATABASE nope", "DROP DATABASE IF EXISTS nope",
          "DROP DATABASE " + getDatabaseName() + " WITH (FORCE)" })
        assertRefused(connection, statement, "42501", "permission denied to");
      assertThat(query(connection, "SELECT 1")).isEqualTo("1");
    } finally {
      security.dropUser("low");
    }
    assertThat(getServer(0).isDatabaseOfServer("x")).isFalse();
    assertThat(getServer(0).isDatabaseOfServer(getDatabaseName())).isTrue();
  }

  /** Unquoted names and values are read as PostgreSQL reads them: ASCII folding, its reserved words, its DEFAULT. */
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void namesAndValuesAsPostgreSQLReadsThem(final String mode) throws Exception {
    for (final String name : new String[] { "Ädb", "select", "join" })
      getServer(0).createDatabase(name, ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      // only the ASCII letters fold
      execute(connection, "DROP DATABASE ÄDB");
      assertThat(getServer(0).isDatabaseOfServer("Ädb")).isFalse();

      for (final String[] refused : new String[][] {
          { "DROP DATABASE select", "42601" },
          { "DROP DATABASE IF EXISTS Join", "42601" },
          { "CREATE DATABASE user", "42601" },
          { "CREATE DATABASE x OWNER select", "42601" },
          { "CREATE DATABASE x TEMPLATE \"default\"", "3D000" },
          { "CREATE DATABASE x OWNER \"default\"", "0A000" },
          { "CREATE DATABASE x ENCODING 'default'", "22023" } })
        assertRefused(connection, refused[0], refused[1], "");
      assertThat(getServer(0).isDatabaseOfServer("select")).isTrue();
      assertThat(getServer(0).isDatabaseOfServer("join")).isTrue();
      assertThat(getServer(0).isDatabaseOfServer("x")).isFalse();

      execute(connection, "DROP DATABASE \"select\"");
      execute(connection, "CREATE DATABASE x TEMPLATE DEFAULT OWNER DEFAULT ENCODING DEFAULT CONNECTION LIMIT DEFAULT");
      assertThat(getServer(0).isDatabaseOfServer("select")).isFalse();
      assertThat(getServer(0).isDatabaseOfServer("x")).isTrue();
    }
  }

  @Test
  void terminatorsAndCommentsInAParseMessage() throws Exception {
    try (final Socket socket = new Socket()) {
      final DataOutputStream out = login(socket, getDatabaseName());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      assertThat(parseAndExecute(out, in, "{postgresql}CREATE DATABASE d; -- comment")).isNull();
      assertThat(getServer(0).isDatabaseOfServer("d")).isTrue();
      assertThat(parseAndExecute(out, in, "{postgresql}DROP DATABASE d;; /* comment */")).isNull();
      assertThat(getServer(0).isDatabaseOfServer("d")).isFalse();
    }
  }

  /** The statements of a pgjdbc batch are pipelined: one Sync ends them all. */
  @Test
  void aPipelineBehindAnotherStatement() throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), "extended")) {
      execute(connection, "CREATE DATABASE kept");
      for (final String first : new String[] { "SET application_name = 'x'", "RESET application_name" })
        assertThatThrownBy(() -> batch(connection, first, "DROP DATABASE kept")).as(first)
            .hasMessageContaining("cannot run inside a transaction block");
      assertThat(getServer(0).isDatabaseOfServer("kept")).isTrue();

      // as PostgreSQL 18: each commits its own, so another one may follow it
      batch(connection, "CREATE DATABASE a", "CREATE DATABASE b", "DROP DATABASE a");
      assertThat(getServer(0).isDatabaseOfServer("a")).isFalse();
      assertThat(getServer(0).isDatabaseOfServer("b")).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aWaitingDropIsStoppedByTheStatementTimeoutAndByACancel(final String mode) throws Exception {
    getServer(0).createDatabase("busy", ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode);
        final Connection other = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "busy", mode)) {
      execute(connection, "SET statement_timeout = '300ms'");
      assertRefused(connection, "DROP DATABASE busy", "57014", "statement timeout");
      execute(connection, "SET statement_timeout = 0");

      try (final Statement statement = connection.createStatement()) {
        final CompletableFuture<Void> drop = runAsync(statement, "DROP DATABASE busy");
        awaitListed("DROP DATABASE busy");
        statement.cancel();
        assertThatThrownBy(() -> drop.get(20, TimeUnit.SECONDS)).hasRootCauseInstanceOf(PSQLException.class)
            .rootCause().satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("57014"));
      }
      assertThat(getServer(0).isDatabaseOfServer("busy")).isTrue();
      assertThat(query(other, "SELECT 1")).isEqualTo("1");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void ifExistsWhenAnotherDropComesFirst(final String mode) throws Exception {
    getServer(0).createDatabase("busy", ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode);
        final Statement statement = connection.createStatement()) {
      final CompletableFuture<Void> drop;
      try (final Connection ignored = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "busy", mode)) {
        drop = runAsync(statement, "DROP DATABASE IF EXISTS busy");
        awaitListed("DROP DATABASE busy");
        new ServerControlPlane(getServer(0)).dropDatabase("busy");
      }
      drop.get(20, TimeUnit.SECONDS);
      assertThat(statement.getWarnings().getMessage()).contains("database \"busy\" does not exist, skipping");
    }
  }

  /** The database the statement named is gone: one created under its name since is another, which the drop leaves alone. */
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aWaitingDropKeepsADatabaseCreatedUnderItsNameSince(final String mode) throws Exception {
    getServer(0).createDatabase("busy", ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode);
        final Statement statement = connection.createStatement()) {
      final CompletableFuture<Void> drop;
      try (final Connection ignored = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "busy", mode)) {
        drop = runAsync(statement, "DROP DATABASE IF EXISTS busy");
        awaitListed("DROP DATABASE busy");
        new ServerControlPlane(getServer(0)).dropDatabase("busy");
        getServer(0).createDatabase("busy", ComponentFile.MODE.READ_WRITE);
      }
      assertThatThrownBy(() -> drop.get(20, TimeUnit.SECONDS)).rootCause()
          .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("55006"));
      assertThat(getServer(0).isDatabaseOfServer("busy")).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aConnectionLimitWithItsSignApart(final String mode) throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      execute(connection, "CREATE DATABASE a CONNECTION LIMIT - 1");
      execute(connection, "CREATE DATABASE b CONNECTION LIMIT = -/* c */01");
      assertThat(getServer(0).isDatabaseOfServer("a")).isTrue();
      assertThat(getServer(0).isDatabaseOfServer("b")).isTrue();
      assertRefused(connection, "CREATE DATABASE x CONNECTION LIMIT + 1", "0A000", "");
      assertRefused(connection, "CREATE DATABASE x CONNECTION LIMIT - DEFAULT", "42601", "");
      assertRefused(connection, "CREATE DATABASE x CONNECTION LIMIT + DEFAULT", "42601", "");
      assertThat(getServer(0).isDatabaseOfServer("x")).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aDollarAndDigitsInANameAreNoParameter(final String mode) throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      execute(connection, "CREATE DATABASE test$1");
      assertThat(getServer(0).isDatabaseOfServer("test$1")).isTrue();
      execute(connection, "DROP DATABASE test$1");
      assertThat(getServer(0).isDatabaseOfServer("test$1")).isFalse();
      // a number past the most parameters a Bind carries
      execute(connection, "CREATE DATABASE test$65536");
      execute(connection, "DROP DATABASE test$65536");
    }
  }

  /** The extended protocol lets a ROLLBACK through behind the failure of its pipeline, and it ends the block there. */
  @Test
  void aRollbackOfAnAbortedBlockEndsThePipeline() throws Exception {
    try (final Socket socket = new Socket()) {
      final DataOutputStream out = login(socket, getDatabaseName());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      for (final String sql : new String[] { "BEGIN", "SELECT FROM nope", "ROLLBACK", "{postgresql}CREATE DATABASE d" }) {
        sendParse(out, "", sql);
        sendBind(out, "", "");
        sendExecute(out, "", 0);
      }
      sendSync(out);
      assertThat(errors(readUntilReadyForQuery(in))).singleElement().asString().contains("nope");
      assertThat(getServer(0).isDatabaseOfServer("d")).isTrue();
    }
  }

  /** A Parse refused by the database parser drops the unnamed statement, and one behind a failure is discarded unanswered. */
  @Test
  void aRefusedParseLeavesNoEarlierDrop() throws Exception {
    getServer(0).createDatabase("old", ComponentFile.MODE.READ_WRITE);
    try (final Socket socket = new Socket()) {
      final DataOutputStream out = login(socket, getDatabaseName());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendParse(out, "", "{postgresql}DROP DATABASE old");
      sendSync(out);
      assertThat(errors(readUntilReadyForQuery(in))).isEmpty();
      sendParse(out, "", "{postgresql}CREATE DATABASE");
      sendSync(out);
      assertThat(errors(readUntilReadyForQuery(in))).singleElement().asString().contains("42601");
      sendBind(out, "", "");
      sendExecute(out, "", 0);
      sendSync(out);
      assertThat(errors(readUntilReadyForQuery(in))).isNotEmpty();
      assertThat(getServer(0).isDatabaseOfServer("old")).isTrue();

      sendParse(out, "", "SELECT FROM nope");
      sendBind(out, "", "");
      sendExecute(out, "", 0);
      sendParse(out, "", "{postgresql}CREATE DATABASE");
      sendSync(out);
      assertThat(errors(readUntilReadyForQuery(in))).singleElement().asString().contains("nope");
    }
  }

  /** A second name for one directory, as a file system that ignores case gives, is the same database to DROP DATABASE. */
  @Test
  void aDatabaseReachedByAnotherNameIsInUse() throws Exception {
    getServer(0).createDatabase("real", ComponentFile.MODE.READ_WRITE);
    final Path directory = Path.of(getServer(0).getConfiguration().getValueAsString(GlobalConfiguration.SERVER_DATABASE_DIRECTORY));
    Files.createSymbolicLink(directory.resolve("alias"), Path.of("real"));
    try (final Connection aliased = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "alias", "simple");
        final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), "simple")) {
      assertRefused(aliased, "DROP DATABASE real", "55006", "currently open");
      assertRefused(connection, "DROP DATABASE real", "55006", "being accessed");
      assertThat(getServer(0).isDatabaseOfServer("real")).isTrue();
    } finally {
      Files.delete(directory.resolve("alias"));
    }
  }

  /** As PostgreSQL, whose identifiers take every character outside ASCII as a letter (fork issue #1066). */
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void anUnquotedNameMayStartWithANonAsciiDigit(final String mode) throws Exception {
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), mode)) {
      for (final String name : new String[] { "\u0661db", "\uFF11db" }) {
        execute(connection, "CREATE DATABASE " + name);
        assertThat(getServer(0).isDatabaseOfServer(name)).isTrue();
        execute(connection, "DROP DATABASE IF EXISTS " + name);
        assertThat(getServer(0).isDatabaseOfServer(name)).isFalse();
      }
      assertRefused(connection, "CREATE DATABASE 1db", "42601", "");
    }
  }

  @Test
  void anEmptyExecuteOpensNoPipeline() throws Exception {
    try (final Socket socket = new Socket()) {
      final DataOutputStream out = login(socket, getDatabaseName());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      for (final String sql : new String[] { "", "{postgresql}CREATE DATABASE d" }) {
        sendParse(out, "", sql);
        sendBind(out, "", "");
        sendExecute(out, "", 0);
      }
      sendSync(out);
      assertThat(errors(readUntilReadyForQuery(in))).isEmpty();
      assertThat(getServer(0).isDatabaseOfServer("d")).isTrue();
    }
  }

  private static List<String> errors(final List<PostgresWireMessages.WireMessage> messages) {
    return messages.stream().filter(message -> message.type() == 'E')
        .map(message -> new String(message.body(), StandardCharsets.UTF_8)).toList();
  }

  /** A connection that comes while the database is dropped is refused, rather than left on a database that goes. */
  @Test
  void aDatabaseBeingDroppedTakesNoConnection() throws Exception {
    getServer(0).createDatabase("going", ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), "simple");
        final Statement statement = connection.createStatement()) {
      final CompletableFuture<Void> drop;
      // the drop stops short of its end while the registry is locked
      synchronized (getServer(0).getDatabasesLock()) {
        drop = runAsync(statement, "DROP DATABASE going");
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
          try (final Socket socket = new Socket()) {
            socket.setSoTimeout(2000);
            socket.connect(new InetSocketAddress("localhost", getServerPostgresPort()), 2000);
            final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            final DataInputStream in = new DataInputStream(socket.getInputStream());
            sendStartupMessage(out, "root", "going");
            readMessage(in);
            sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
            final PostgresWireMessages.WireMessage answer = readWireMessage(in);
            assertThat(new String(answer.body(), StandardCharsets.UTF_8)).contains("57P03", "is being dropped");
          }
        });
      }
      drop.get(20, TimeUnit.SECONDS);
      assertThat(getServer(0).isDatabaseOfServer("going")).isFalse();
    }
  }

  /** The terminated connection is writing to a client that reads nothing: FORCE does not wait for it. */
  @Test
  void forceDoesNotWaitForAClientThatStoppedReading() throws Exception {
    final Database busy = getServer(0).createDatabase("busy", ComponentFile.MODE.READ_WRITE);
    busy.transaction(() -> {
      busy.getSchema().createDocumentType("Large");
      for (int i = 0; i < 200; i++)
        busy.newDocument("Large").set("payload", "x".repeat(100_000)).save();
    });
    try (final Socket socket = new Socket(); final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS,
        getDatabaseName(), "simple")) {
      socket.setReceiveBufferSize(4096);
      final DataOutputStream out = login(socket, "busy");
      sendSimpleQuery(out, "SELECT payload FROM Large");
      // the first row is on its way, and the rest does not fit in the buffers of the socket
      await().atMost(20, TimeUnit.SECONDS).until(() -> socket.getInputStream().available() > 0);
      Thread.sleep(1000);

      assertTimeoutPreemptively(Duration.ofSeconds(20), () -> execute(connection, "DROP DATABASE busy WITH (FORCE)"));
      assertThat(getServer(0).isDatabaseOfServer("busy")).isFalse();
    }
  }

  /** The maintenance slot is taken before any session is terminated: a drop it refuses costs no client its work. */
  @Test
  void forceRefusedByARunningBackupTerminatesNobody() throws Exception {
    getServer(0).createDatabase("busy", ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), "simple");
        final Connection other = connect("root", DEFAULT_PASSWORD_FOR_TESTS, "busy", "simple")) {
      getServer(0).getBackupCoordinator().begin("busy", MaintenanceCoordinator.Operation.BACKUP);
      try {
        assertRefused(connection, "DROP DATABASE busy WITH (FORCE)", "55006", "backup");
        assertThat(query(other, "SELECT 1")).isEqualTo("1");
      } finally {
        getServer(0).getBackupCoordinator().end("busy", MaintenanceCoordinator.Operation.BACKUP);
      }
      execute(connection, "DROP DATABASE busy WITH (FORCE)");
      assertThat(getServer(0).isDatabaseOfServer("busy")).isFalse();
    }
  }

  /** The sessions on the other servers of a cluster cannot be seen, so only FORCE drops a database there. */
  @Test
  void aClusterDropsADatabaseWithForceOnly() throws Exception {
    getServer(0).createDatabase("shared", ComponentFile.MODE.READ_WRITE);
    try (final Connection connection = connect("root", DEFAULT_PASSWORD_FOR_TESTS, getDatabaseName(), "simple")) {
      final HAServerPlugin ha = getServer(0).getHA();
      // a leader, as far as the statement asks
      getServer(0).setHA((HAServerPlugin) Proxy.newProxyInstance(getClass().getClassLoader(),
          new Class<?>[] { HAServerPlugin.class }, (proxy, method, args) -> "isLeader".equals(method.getName()) ? true : null));
      try {
        assertRefused(connection, "DROP DATABASE shared", "0A000", "WITH (FORCE)");
        assertRefused(connection, "DROP DATABASE IF EXISTS shared", "0A000", "WITH (FORCE)");
        assertThat(getServer(0).isDatabaseOfServer("shared")).isTrue();
        assertThat(execute(connection, "DROP DATABASE IF EXISTS nope")).contains("skipping");
        execute(connection, "DROP DATABASE shared WITH (FORCE)");
        assertThat(getServer(0).isDatabaseOfServer("shared")).isFalse();
      } finally {
        getServer(0).setHA(ha);
      }
    }
  }

  /** A simple COMMIT ends the transaction of a pipeline that has sent no Sync yet. */
  @Test
  void aSimpleCommitEndsThePipeline() throws Exception {
    try (final Socket socket = new Socket()) {
      final DataOutputStream out = login(socket, getDatabaseName());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendParse(out, "", "SET application_name = 'x'");
      sendBind(out, "", "");
      sendExecute(out, "", 0);
      for (final String sql : new String[] { "COMMIT", "{postgresql}CREATE DATABASE d" }) {
        sendSimpleQuery(out, sql);
        assertThat(readUntilReadyForQuery(in)).as(sql).noneMatch(message -> message.type() == 'E');
      }
      assertThat(getServer(0).isDatabaseOfServer("d")).isTrue();
    }
  }

  private DataOutputStream login(final Socket socket, final String database) throws Exception {
    socket.connect(new InetSocketAddress("localhost", getServerPostgresPort()), 2000);
    socket.setSoTimeout(30_000);
    final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
    final DataInputStream in = new DataInputStream(socket.getInputStream());
    sendStartupMessage(out, "root", database);
    readMessage(in);
    sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
    readMessageOfType(in, 'Z');
    return out;
  }

  /** @return the body of the ErrorResponse of the run, or null */
  private static String parseAndExecute(final DataOutputStream out, final DataInputStream in, final String sql) throws Exception {
    sendParse(out, "", sql);
    sendBind(out, "", "");
    sendExecute(out, "", 0);
    sendSync(out);
    String error = null;
    PostgresWireMessages.WireMessage message;
    do {
      message = readWireMessage(in);
      if (message.type() == 'E')
        error = new String(message.body(), StandardCharsets.UTF_8);
    } while (message.type() != 'Z');
    return error;
  }

  private static void batch(final Connection connection, final String... statements) throws SQLException {
    try (final Statement statement = connection.createStatement()) {
      for (final String sql : statements)
        statement.addBatch(sql);
      statement.executeBatch();
    }
  }

  private static CompletableFuture<Void> runAsync(final Statement statement, final String sql) {
    return CompletableFuture.runAsync(() -> {
      try {
        statement.execute(sql);
      } catch (final SQLException e) {
        throw new CompletionException(e);
      }
    });
  }

  private void awaitListed(final String text) {
    await().atMost(20, TimeUnit.SECONDS)
        .until(() -> getServer(0).getRunningQueries().getRunning().stream().anyMatch(query -> text.equals(query.getText())));
  }

  private File directory(final String name) {
    return new File(getServer(0).getConfiguration().getValueAsString(GlobalConfiguration.SERVER_DATABASE_DIRECTORY), name);
  }

  private Connection connect(final String user, final String password, final String database, final String mode)
      throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", user);
    properties.setProperty("password", password);
    properties.setProperty("sslmode", "disable");
    properties.setProperty("preferQueryMode", mode);
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(
        "jdbc:postgresql://localhost:" + getServerPostgresPort() + "/" + database.replace(" ", "%20"), properties);
  }

  /** @return the notice of the statement, or null */
  private static String execute(final Connection connection, final String sql) throws SQLException {
    try (final Statement statement = connection.createStatement()) {
      statement.execute(sql);
      final SQLWarning warning = statement.getWarnings();
      return warning == null ? null : warning.getMessage();
    }
  }

  private static String query(final Connection connection, final String sql) throws SQLException {
    try (final Statement statement = connection.createStatement(); final ResultSet rows = statement.executeQuery(sql)) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }

  private static void assertRefused(final Connection connection, final String sql, final String sqlState, final String message) {
    assertThatThrownBy(() -> execute(connection, sql)).as(sql).isInstanceOfSatisfying(SQLException.class, e -> {
      assertThat(e.getSQLState()).as(sql + ": " + e.getMessage()).isEqualTo(sqlState);
      assertThat(e.getMessage()).contains(message);
    });
  }
}
