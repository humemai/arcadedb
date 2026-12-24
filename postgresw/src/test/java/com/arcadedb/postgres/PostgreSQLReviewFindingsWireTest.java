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

import com.arcadedb.GlobalConfiguration;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.sql.Types;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

import static com.arcadedb.postgres.PostgresWireMessages.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The confirmed findings of the review of the language that the PostgreSQL protocol shows (fork issue #651). Each expected
 * behaviour is that of PostgreSQL 18.
 */
class PostgreSQLReviewFindingsWireTest extends PostgresWireProtocolTestBase {
  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Override
  protected void populateDatabase() {
  }

  private Connection open() throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  private static String one(final Statement statement, final String sql) throws SQLException {
    try (final ResultSet rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getString(1);
    }
  }

  private interface Exchange {
    void run(DataOutputStream out, DataInputStream in) throws Exception;
  }

  /** A connection of the postgresql language that speaks the protocol message by message. */
  private void raw(final Exchange exchange) throws Exception {
    try (final Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", getServerPostgresPort()), 2000);
      socket.setSoTimeout(30_000);
      final DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      final DataInputStream in = new DataInputStream(socket.getInputStream());
      sendStartupMessage(out, "root", getDatabaseName());
      readMessage(in);
      sendPasswordMessage(out, DEFAULT_PASSWORD_FOR_TESTS);
      readUntilReadyForQuery(in);
      sendSimpleQuery(out, "SET arcadedb.language = 'postgresql'");
      assertThat(types(readUntilReadyForQuery(in))).doesNotContain('E');
      exchange.run(out, in);
    }
  }

  private static List<Character> types(final List<WireMessage> messages) {
    return messages.stream().map(WireMessage::type).toList();
  }

  private static List<String> firstValues(final List<WireMessage> messages) {
    return messages.stream().filter(message -> message.type() == 'D').map(message -> {
      final byte[] body = message.body();
      return new String(body, 6, body.length - 6, StandardCharsets.UTF_8);
    }).toList();
  }

  private static List<String> query(final DataOutputStream out, final DataInputStream in, final String sql) throws Exception {
    sendSimpleQuery(out, sql);
    final List<WireMessage> answer = readUntilReadyForQuery(in);
    assertThat(types(answer)).as(sql).doesNotContain('E');
    return firstValues(answer);
  }

  @Test
  void aDescribeOfAPortalWritesNothing() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE written (a int)");
      for (final String sql : List.of("INSERT INTO written VALUES (1) RETURNING a", "INSERT INTO written VALUES (1)")) {
        sendParse(out, "", sql);
        sendBind(out, "", "");
        sendDescribe(out, 'P', "");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).as(sql).doesNotContain('E', 'D');
        assertThat(query(out, in, "SELECT count(*) FROM written")).as(sql).containsExactly("0");
      }

      // and the Execute that follows a Describe writes once
      sendParse(out, "", "INSERT INTO written VALUES (2) RETURNING a");
      sendBind(out, "", "");
      sendDescribe(out, 'P', "");
      sendExecute(out, "");
      sendSync(out);
      final List<WireMessage> answer = readUntilReadyForQuery(in);
      assertThat(types(answer)).containsExactly('1', '2', 'T', 'D', 'C', 'Z');
      assertThat(firstValues(answer)).containsExactly("2");
      assertThat(query(out, in, "SELECT count(*) FROM written")).containsExactly("1");
    });
  }

  @Test
  void aRenamedEnumLabelIsRenamedInPgGetExpr() throws Exception {
    try (final Connection connection = open(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TYPE feel AS ENUM ('a', 'b')");
      statement.execute("CREATE TABLE feels (x feel DEFAULT 'a'::feel)");
      statement.execute("ALTER TYPE feel RENAME VALUE 'a' TO 'z'");
      assertThat(one(statement, "SELECT pg_get_expr(adbin, adrelid) FROM pg_attrdef WHERE adrelid = 'feels'::regclass"))
          .isEqualTo("'z'::feel");
    }
  }

  @Test
  void aDescribeOfAStatementWithAParameterSetsNothing() throws Exception {
    raw((out, in) -> {
      query(out, in, "SET application_name = 'before'");
      sendParse(out, "", "SELECT set_config('application_name', $1, false)");
      sendDescribe(out, 'S', "");
      sendSync(out);
      assertThat(types(readUntilReadyForQuery(in))).containsExactly('1', 't', 'T', 'Z');
      assertThat(query(out, in, "SHOW application_name")).containsExactly("before");
    });
  }

  @Test
  void aPreparedSetConfigChangesNothingBeforeItsExecute() throws Exception {
    raw((out, in) -> {
      for (final String sql : List.of("SELECT pg_catalog.set_config('application_name', 'prepared', false)",
          "SELECT set_config('application_name', 'prepared', false)")) {
        query(out, in, "SET application_name = 'before'");
        sendParse(out, "", sql);
        sendDescribe(out, 'S', "");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).as(sql).doesNotContain('E');
        assertThat(query(out, in, "SHOW application_name")).as(sql).containsExactly("before");

        sendBind(out, "", "");
        sendExecute(out, "");
        sendSync(out);
        assertThat(firstValues(readUntilReadyForQuery(in))).as(sql).containsExactly("prepared");
        assertThat(query(out, in, "SHOW application_name")).as(sql).containsExactly("prepared");
      }
    });
  }

  @Test
  void aSetConfigInABranchThatIsNotTakenSetsNothing() throws Exception {
    try (final Connection connection = open(); final Statement statement = connection.createStatement()) {
      assertThat(one(statement, "SELECT CASE WHEN false THEN set_config('app.x', '1', false) ELSE 'no' END")).isEqualTo("no");
      assertThat(one(statement, "SELECT current_setting('app.x', true) IS NULL")).isEqualTo("t");
    }
  }

  @Test
  void anUnlockDoesNotReleaseWhatOnlyAFailedRunTook() {
    final PostgresAdvisoryLocks table = PostgresAdvisoryLocks.of("review", "findings");
    final PostgresAdvisoryLocks.Session session = table.newSession(() -> 0, () -> 0);
    final PostgresAdvisoryLocks.Session other = table.newSession(() -> 0, () -> 0);
    try {
      session.startStatement();
      session.lock(1, 1, false, false);
      session.runAgain();
      // the run again takes another way: it has not locked the key when it unlocks it
      assertThat(session.unlock(1, 1, false)).isFalse();
      session.lock(1, 1, false, false);
      session.endStatement();
      assertThat(other.tryLock(1, 1, false, false)).as("the lock of the run that ended is held").isFalse();
    } finally {
      session.close();
      other.close();
    }
  }

  @Test
  void theCatalogTypesOpcdefaultAsBoolean() throws Exception {
    try (final Connection connection = open(); final Statement statement = connection.createStatement();
        final ResultSet rows = statement.executeQuery("SELECT opcdefault AS d FROM pg_opclass LIMIT 1")) {
      assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("bool");
    }
  }

  @Test
  void nowIsTheTimeTheBlockBegan() throws Exception {
    try (final Connection connection = open(); final Statement statement = connection.createStatement()) {
      final String before = one(statement, "SELECT now()");
      statement.execute("BEGIN");
      Thread.sleep(20);
      final String first = one(statement, "SELECT now() < statement_timestamp()");
      final String begun = one(statement, "SELECT now()");
      assertThat(first).isEqualTo("t");
      assertThat(begun).isNotEqualTo(before);
      statement.execute("COMMIT");
      assertThat(one(statement, "SELECT now() = statement_timestamp()")).isEqualTo("t");
    }
  }

  @Test
  void anUntypedParameterBesideAnEnumIsDescribed() throws Exception {
    try (final Connection connection = open(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TYPE shade AS ENUM ('a', 'b')");
      statement.execute("CREATE TABLE shades (m shade)");
      statement.execute("INSERT INTO shades VALUES ('a')");
      final String plain;
      try (final ResultSet rows = statement.executeQuery("SELECT m FROM shades")) {
        plain = rows.getMetaData().getColumnTypeName(1);
      }
      for (final String sql : List.of("SELECT coalesce(?, m) FROM shades", "SELECT CASE WHEN true THEN ? ELSE m END FROM shades",
          "SELECT greatest(?, m) FROM shades", "SELECT coalesce(m, ?) FROM shades", "SELECT m FROM shades UNION SELECT ? ORDER BY 1",
          "SELECT ? UNION SELECT m FROM shades ORDER BY 1"))
        try (final PreparedStatement prepared = connection.prepareStatement(sql)) {
          prepared.setObject(1, "b", Types.OTHER);
          assertThat(prepared.getMetaData().getColumnTypeName(1)).as(sql).isEqualTo(plain);
          final List<String> values = new ArrayList<>();
          try (final ResultSet rows = prepared.executeQuery()) {
            while (rows.next())
              values.add(rows.getString(1));
          }
          if (sql.contains("UNION"))
            assertThat(values).as(sql).containsExactly("a", "b");
          else
            assertThat(values).as(sql).containsExactly(sql.contains("coalesce(m") ? "a" : "b");
        }
    }
  }

  @Test
  void aDescribeOfAPortalWithAParameterSetsNothing() throws Exception {
    raw((out, in) -> {
      // the first is run by the language, the second is a query of the catalog emulation
      for (final String sql : List.of("SELECT set_config('application_name', $1, false)",
          "SELECT set_config('application_name', 'after', false) FROM pg_catalog.pg_namespace WHERE nspname = $1")) {
        final String parameter = sql.contains("nspname") ? "public" : "after";
        query(out, in, "SET application_name = 'before'");
        sendParse(out, "", sql);
        sendBindWithFormats(out, "", "", new int[0], parameter);
        sendDescribe(out, 'P', "");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).as(sql).contains('T').doesNotContain('D', 'E');
        assertThat(query(out, in, "SHOW application_name")).as(sql).containsExactly("before");

        // and the Execute that follows sets it
        sendParse(out, "", sql);
        sendBindWithFormats(out, "", "", new int[0], parameter);
        sendDescribe(out, 'P', "");
        sendExecute(out, "");
        sendSync(out);
        final List<WireMessage> answer = readUntilReadyForQuery(in);
        assertThat(types(answer)).as(sql).contains('T', 'D').doesNotContain('E');
        assertThat(firstValues(answer)).as(sql).containsExactly("after");
        assertThat(query(out, in, "SHOW application_name")).as(sql).containsExactly("after");
      }
    });
  }
}
