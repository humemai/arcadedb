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
import com.arcadedb.query.RunningQuery;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Properties;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * The wire sends the answer of a query of the {@code postgresql} language from where the language keeps it (fork issue #698), a
 * temporary file for a large one, and holds no second copy: the row cap of the wire, which bounds the rows it holds, does not apply,
 * and the file is gone with the portal.
 */
class PostgreSQLStoredAnswerWireTest extends PostgresWireProtocolTestBase {
  private static final int    ROW_CAP = 50;
  private static final int    ROWS    = 400;
  /** 8 MB of text, over the memory cap of 1 MiB. */
  private static final String QUERY   = "SELECT x AS id, repeat('w', 20000) || x AS w FROM generate_series(1, " + ROWS + ") x";

  private final String cap = System.getProperty(BuildMemory.CAP_PROPERTY);

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
    GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS.setValue(ROW_CAP);
  }

  @BeforeEach
  void lowerTheCap() {
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
  }

  @AfterEach
  void restoreTheCap() {
    GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS.reset();
    if (cap == null)
      System.clearProperty(BuildMemory.CAP_PROPERTY);
    else
      System.setProperty(BuildMemory.CAP_PROPERTY, cap);
  }

  @Test
  void aLargeAnswerIsSentWhole() throws Exception {
    for (final String mode : new String[] { "simple", "extended", "extendedForPrepared" })
      try (final Connection connection = connect(mode); final Statement statement = connection.createStatement()) {
        assertRows(statement.executeQuery("{postgresql} " + QUERY), ROWS);
        try (final PreparedStatement prepared = connection.prepareStatement("{postgresql} " + QUERY + " WHERE x > ?")) {
          // past the prepare threshold of the driver too, where a statement is executed without a Describe
          for (int i = 0; i < 7; i++) {
            prepared.setInt(1, 0);
            assertRows(prepared.executeQuery(), ROWS);
          }
        }
        assertOpenFiles(0);
      }
  }

  @Test
  void aCursorOfTheDriverReadsTheFileInPieces() throws Exception {
    try (final Connection connection = connect("extended"); final Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      for (final int fetchSize : new int[] { 30, ROWS / 4, ROWS, ROWS + 1 }) {
        statement.setFetchSize(fetchSize);
        final ResultSet rows = statement.executeQuery("{postgresql} " + QUERY);
        assertOpenFiles(fetchSize < ROWS ? 1 : 0);
        assertRows(rows, ROWS);
        assertOpenFiles(0);
      }
      connection.commit();
    }
  }

  @Test
  void theFileIsGoneWithThePortal() throws Exception {
    try (final Connection connection = connect("extended"); final Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.setFetchSize(10);
      final ResultSet closed = statement.executeQuery("{postgresql} " + QUERY);
      assertThat(closed.next()).isTrue();
      assertOpenFiles(1);
      closed.close();
      // the driver sends its Close with the next statement
      assertThat(connection.createStatement().execute("{postgresql} SELECT 1")).isTrue();
      assertOpenFiles(0);

      assertThat(statement.executeQuery("{postgresql} " + QUERY).next()).isTrue();
      assertOpenFiles(1);
      connection.rollback();
      assertOpenFiles(0);
    }
    final Connection dropped = connect("extended");
    dropped.setAutoCommit(false);
    final Statement statement = dropped.createStatement();
    statement.setFetchSize(10);
    assertThat(statement.executeQuery("{postgresql} " + QUERY).next()).isTrue();
    assertOpenFiles(1);
    dropped.abort(Runnable::run);
    await().atMost(Duration.ofSeconds(30)).until(() -> openFiles() <= 0);
  }

  /** A cursor of {@code DECLARE} moves in its file, and what it fetches is no second copy that the cap of the wire bounds. */
  @Test
  void aDeclaredCursor() throws Exception {
    for (final String mode : new String[] { "simple", "extended" }) {
      final Connection connection = connect(mode);
      connection.setAutoCommit(false);
      final Statement statement = connection.createStatement();
      statement.execute("{postgresql} DECLARE c SCROLL CURSOR WITH HOLD FOR " + QUERY);
      assertOpenFiles(1);
      assertRows(statement.executeQuery("{postgresql} FETCH ALL FROM c"), ROWS);
      assertThat(statement.executeUpdate("{postgresql} MOVE BACKWARD ALL FROM c")).as(mode).isEqualTo(ROWS);
      connection.commit();
      assertOpenFiles(1);
      assertRows(statement.executeQuery("{postgresql} FETCH 2 FROM c"), 2);
      connection.commit();
      // the cursor holds until the connection ends
      connection.close();
      await().atMost(Duration.ofSeconds(30)).until(() -> openFiles() <= 0);
    }
  }

  /** What the wire writes in another form than the row has it: {@code jsonb}, an array, two columns of one name. */
  @Test
  void valuesInTheirWireForm() throws Exception {
    final String query = "{postgresql} SELECT x AS a, x + 1 AS a, ARRAY[x, 2] AS items, jsonb_build_object('b', x, 'a', 1) AS doc "
        + "FROM generate_series(1, 200) x ORDER BY x";
    try (final Connection connection = connect("extended"); final Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      for (final int fetchSize : new int[] { 0, 7 }) {
        statement.setFetchSize(fetchSize);
        int n = 0;
        try (final ResultSet rows = statement.executeQuery(query)) {
          while (rows.next()) {
            n++;
            assertThat(rows.getInt(1)).isEqualTo(n);
            assertThat(rows.getInt(2)).isEqualTo(n + 1);
            assertThat(rows.getString(3)).isEqualTo("{" + n + ",2}");
            assertThat(rows.getString(4)).isEqualTo("{\"a\": 1, \"b\": " + n + "}");
          }
        }
        assertThat(n).isEqualTo(200);
      }
    }
  }

  /** A query behind a {@code WITH} that writes is read before its commit, and answered with its rows. */
  @Test
  void aQueryBehindAWithThatWrites() throws Exception {
    for (final String mode : new String[] { "simple", "extended" })
      try (final Connection connection = connect(mode); final Statement statement = connection.createStatement()) {
        statement.execute("{postgresql} DROP TABLE IF EXISTS written");
        statement.execute("{postgresql} CREATE TABLE written (id int)");
        try (final ResultSet rows = statement.executeQuery("{postgresql} WITH w AS (INSERT INTO written SELECT g FROM "
            + "generate_series(1, 20) g RETURNING id) SELECT count(*) FROM w")) {
          assertThat(rows.next()).as(mode).isTrue();
          assertThat(rows.getInt(1)).isEqualTo(20);
        }
      }
  }

  /** The rows that a write returns are held by the wire, so the cap still bounds them. */
  @Test
  void theCapStillBoundsTheRowsOfAWrite() throws Exception {
    try (final Connection connection = connect("simple"); final Statement statement = connection.createStatement()) {
      statement.execute("{postgresql} CREATE TABLE returned (id int)");
      assertThatThrownBy(() -> statement.executeQuery("{postgresql} INSERT INTO returned SELECT g FROM generate_series(1, "
          + ROWS + ") g RETURNING id")).hasMessageContaining(GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS.getKey());
      assertThat(count(statement, "returned")).isZero();
    }
  }

  /** The client reads one row of 100 MB and waits, so the server is still sending when its statement is ended. */
  @Test
  void aCancelStopsTheRowsOfASimpleQuery() throws Exception {
    assertThat(terminatedWhileSending("")).isEqualTo('E');
  }

  /**
   * What a message wrote is committed before the first row is sent, so its rows are read before: nothing that comes later, such as a
   * cancel, answers it as failed. The cap bounds these rows.
   */
  @Test
  void theRowsOfAMessageThatWritesAreReadBeforeItsCommit() throws Exception {
    final ContextConfiguration configuration = getServer(0).getConfiguration();
    try (final Connection connection = connect("simple"); final Statement statement = connection.createStatement()) {
      statement.execute("{postgresql} CREATE TABLE written (id int)");
      assertThatThrownBy(() -> statement.execute("{postgresql} INSERT INTO written VALUES (1); {postgresql} " + QUERY))
          .hasMessageContaining(GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS.getKey());
      assertThat(count(statement, "written")).isZero();

      configuration.setValue(GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS, 10_000);
      assertThat(terminatedWhileSending("{postgresql} INSERT INTO written VALUES (1); ")).isEqualTo('C');
      assertThat(count(statement, "written")).isEqualTo(1);
      statement.execute("{postgresql} CREATE TABLE dropped (id int)");
      assertThat(terminatedWhileSending("{postgresql} DROP TABLE dropped; ")).isEqualTo('C');
    } finally {
      configuration.setValue(GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS, ROW_CAP);
    }
  }

  private static int count(final Statement statement, final String table) throws SQLException {
    try (final ResultSet rows = statement.executeQuery("{postgresql} SELECT count(*) FROM " + table)) {
      assertThat(rows.next()).isTrue();
      return rows.getInt(1);
    }
  }

  /** Where no file can be written the rows are in memory, however many: the cap of the wire refuses them as before. */
  @Test
  void theCapBoundsAnAnswerThatNoFileKeeps() throws Exception {
    final ContextConfiguration configuration = getServerDatabase(0, getDatabaseName()).getConfiguration();
    configuration.setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
    try {
      for (final String mode : new String[] { "simple", "extended" })
        try (final Connection connection = connect(mode); final Statement statement = connection.createStatement()) {
          assertThatThrownBy(() -> statement.executeQuery("{postgresql} " + QUERY)).as(mode)
              .hasMessageContaining(GlobalConfiguration.POSTGRES_QUERY_MAX_ROWS.getKey());
          // under the memory cap the rows are few or small, and need no other limit
          try (final ResultSet rows = statement.executeQuery("{postgresql} SELECT x FROM generate_series(1, 200) x")) {
            int n = 0;
            while (rows.next())
              n++;
            assertThat(n).isEqualTo(200);
          }
        }
    } finally {
      configuration.setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
  }

  /** @return the type of the message after the rows that the server had sent, or still sent, when its statement was ended */
  private char terminatedWhileSending(final String before) throws Exception {
    try (final Socket socket = new Socket("localhost", getServerPostgresPort());
        final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        final DataInputStream in = new DataInputStream(socket.getInputStream())) {
      socket.setSoTimeout(60_000);
      sendStartupMessage(out, "root", getDatabaseName());
      readMessage(in);
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readMessageOfType(in, 'Z');

      final ByteArrayOutputStream query = new ByteArrayOutputStream();
      writeCString(query, before + "{postgresql} SELECT repeat('w', 20000) || x AS w FROM generate_series(1, 5000) x");
      out.writeByte('Q');
      out.writeInt(4 + query.size());
      out.write(query.toByteArray());
      out.flush();
      if (!before.isEmpty())
        assertThat((char) readMessageType(in)).isEqualTo('C');
      assertThat((char) readMessageType(in)).isEqualTo('T');
      assertThat((char) readMessageType(in)).isEqualTo('D');

      RunningQuery sending = null;
      for (final RunningQuery running : getServer(0).getRunningQueries().getRunning())
        if (running.getText() != null && running.getText().contains("generate_series(1, 5000)"))
          sending = running;
      if (before.isEmpty())
        assertThat(sending).as("the statement is listed while its rows are sent").isNotNull();
      if (sending != null)
        sending.terminate("test");

      int rows = 1;
      int type = in.readUnsignedByte();
      while (type == 'D') {
        in.skipNBytes(in.readInt() - 4);
        rows++;
        type = in.readUnsignedByte();
      }
      final String text = new String(in.readNBytes(in.readInt() - 4), StandardCharsets.UTF_8);
      if (type == 'E')
        assertThat(text).contains("57014");
      assertThat(rows == 5000).isEqualTo(type == 'C');
      assertThat((char) readMessageType(in)).isEqualTo('Z');
      assertOpenFiles(0);
      return (char) type;
    }
  }

  private static void assertRows(final ResultSet rows, final int expected) throws SQLException {
    try (rows) {
      int n = 0;
      while (rows.next()) {
        n++;
        assertThat(rows.getInt("id")).isEqualTo(n);
        assertThat(rows.getString("w")).hasSize(20_000 + String.valueOf(n).length()).endsWith("w" + n);
      }
      assertThat(n).isEqualTo(expected);
    }
  }

  private void assertOpenFiles(final int expected) {
    assertThat(openFiles()).isIn((long) expected, -1L);
  }

  /** The temporary files that the process has open, or -1 where the system does not tell. Their names are gone at once. */
  private long openFiles() {
    final Path descriptors = Path.of("/proc/self/fd");
    if (!Files.isDirectory(descriptors))
      return -1;
    try (final Stream<Path> links = Files.list(descriptors)) {
      return links.map(PostgreSQLStoredAnswerWireTest::target)
          .filter(target -> target.contains(TemporaryFiles.EXTENSION)).count();
    } catch (final IOException e) {
      throw new AssertionError(e);
    }
  }

  private static String target(final Path link) {
    try {
      return Files.readSymbolicLink(link).toString();
    } catch (final IOException e) {
      // a descriptor that was closed since it was listed
      return "";
    }
  }

  private Connection connect(final String queryMode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("preferQueryMode", queryMode);
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }
}
