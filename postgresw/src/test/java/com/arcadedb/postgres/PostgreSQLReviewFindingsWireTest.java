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
import org.postgresql.PGStatement;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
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

  /** Fork issue #840: what a cast to regclass prints is read again, with its schema or without. */
  @Test
  void theDefinitionOfAMaterializedViewIsFoundByItsPrintedName() throws Exception {
    getServerDatabase(0, getDatabaseName()).command("sql", "CREATE DOCUMENT TYPE Source840");
    getServerDatabase(0, getDatabaseName()).command("sql", "CREATE MATERIALIZED VIEW Mv840 AS SELECT FROM Source840");
    raw((out, in) -> {
      query(out, in, "SET search_path TO ''");
      for (final String argument : List.of("c.oid::regclass", "c.oid::regclass::text"))
        assertThat(query(out, in, "SELECT pg_catalog.pg_get_viewdef(" + argument
            + ") FROM pg_catalog.pg_class c WHERE c.relname = 'Mv840'")).as(argument).singleElement().asString().contains("Source840");
    });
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
    final PostgresAdvisoryLocks.Session session = table.newSession(() -> 0, () -> 0, () -> null);
    final PostgresAdvisoryLocks.Session other = table.newSession(() -> 0, () -> 0, () -> null);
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
  void aRegclassAndARegtypeAreTheirOidInTheBinaryFormat() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE numbered (a int)");
      final int table = Integer.parseInt(query(out, in, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 'numbered'").get(0));
      final int type = Integer.parseInt(query(out, in, "SELECT oid FROM pg_catalog.pg_type WHERE typname = 'int4'").get(0));

      sendParse(out, "", "SELECT 'numbered'::regclass, 'int4'::regtype");
      sendBinaryBind(out, null);
      sendExecute(out, "");
      sendSync(out);
      final ByteBuffer row = ByteBuffer.wrap(onlyRow(readUntilReadyForQuery(in)));
      assertThat(row.getShort()).isEqualTo((short) 2);
      assertThat(List.of(row.getInt(), row.getInt(), row.getInt(), row.getInt())).containsExactly(4, table, 4, type);

      // a parameter of each type, its OID in the binary format, and in the text format its name or its OID
      for (final Object[] parameter : new Object[][] { { 2205, table, "numbered", "regclass" }, { 2206, type, "integer", "regtype" } }) {
        final int declared = (int) parameter[0];
        final int oid = (int) parameter[1];
        final String name = (String) parameter[2];
        for (final String sql : List.of("SELECT $1", "SELECT $1::" + parameter[3])) {
          // PostgreSQL 18 answers the OID, 0 and the OID of no object among them
          for (final int sent : new int[] { oid, 0, 4_000_000 }) {
            sendParseWithTypes(out, "", sql, declared);
            sendBinaryBind(out, sent);
            sendExecute(out, "");
            sendSync(out);
            assertThat(secondInt(readUntilReadyForQuery(in))).as(sql).isEqualTo(sent);
          }
          for (final String sent : List.of(name, Integer.toString(oid))) {
            sendParseWithTypes(out, "", sql, declared);
            sendBindWithFormats(out, "", "", new int[0], sent);
            sendExecute(out, "");
            sendSync(out);
            assertThat(firstValues(readUntilReadyForQuery(in))).as(sql).containsExactly(name);
          }
        }
        // the OID 0 prints as a dash, and the text of a parameter that is read as this type stays of it
        sendParseWithTypes(out, "", "SELECT $1::text", declared);
        sendBinaryBind(out, 0);
        sendExecute(out, "");
        sendSync(out);
        final List<WireMessage> dash = readUntilReadyForQuery(in);
        assertThat(onlyRow(dash)).as(types(dash).toString()).endsWith((byte) '-');

        // a parameter with no declared type is announced as PostgreSQL announces it, and read in both formats
        sendParse(out, "announced_" + declared, "SELECT $1::" + parameter[3]);
        sendDescribe(out, 'S', "announced_" + declared);
        sendSync(out);
        final byte[] described = readUntilReadyForQuery(in).stream().filter(message -> message.type() == 't').findFirst().orElseThrow()
            .body();
        assertThat(ByteBuffer.wrap(described).getInt(2)).isEqualTo(declared);
        sendBindWithFormats(out, "", "announced_" + declared, new int[0], Integer.toString(oid));
        sendExecute(out, "");
        sendSync(out);
        assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly(name);
      }
    });
  }

  @Test
  void aRegclassParameterIsReadByItsTypeWhateverTheTextOfTheStatement() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE \"order\" (a int)");
      query(out, in, "CREATE TABLE text (a int)");
      query(out, in, "CREATE TABLE \"Date\" (a int)");
      final int table = Integer.parseInt(query(out, in, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 'order'").get(0));

      // announced, and sent as the number in the text format
      sendParse(out, "cast", "SELECT CAST($1 AS regclass)");
      sendDescribe(out, 'S', "cast");
      sendSync(out);
      readUntilReadyForQuery(in);
      sendBindWithFormats(out, "", "cast", new int[0], Integer.toString(table));
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("order");

      // the parameter and the cast of one table are equal
      sendParseWithTypes(out, "", "SELECT $1 = 'order'::regclass", 2205);
      sendBinaryBind(out, table);
      sendExecute(out, "");
      sendSync(out);
      final byte[] equal = onlyRow(readUntilReadyForQuery(in));
      assertThat(equal[equal.length - 1]).isEqualTo((byte) 1);

      // a query of the catalog takes the number
      sendParseWithTypes(out, "", "SELECT relname FROM pg_catalog.pg_class WHERE oid = $1", 2205);
      sendBindWithFormats(out, "", "", new int[0], Integer.toString(table));
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("order");

      // a built-in type wins over a table of its name, whose row type keeps its own name
      sendParse(out, "", "SELECT 'text'::regtype");
      sendBinaryBind(out, null);
      sendExecute(out, "");
      sendSync(out);
      assertThat(secondInt(readUntilReadyForQuery(in))).isEqualTo(25);
      final int rowType = Integer.parseInt(query(out, in, "SELECT reltype FROM pg_catalog.pg_class WHERE relname = 'Date'").get(0));
      sendParseWithTypes(out, "", "SELECT $1::text", 2206);
      sendBinaryBind(out, rowType);
      sendExecute(out, "");
      sendSync(out);
      assertThat(new String(onlyRow(readUntilReadyForQuery(in)), StandardCharsets.UTF_8)).endsWith("\"Date\"");
    });
  }

  @Test
  void aDeclaredRegclassOrRegtypeParameterIsReadAsItsInputFunctionReadsIt() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE numbered (a int)");
      final int table = Integer.parseInt(query(out, in, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 'numbered'").get(0));

      // any spelling of a name is the object
      for (final Object[] spelled : new Object[][] { { 2205, "NUMBERED", "numbered" }, { 2206, "int4", "integer" } }) {
        sendParseWithTypes(out, "", "SELECT $1::text", (int) spelled[0]);
        sendBindWithFormats(out, "", "", new int[0], (String) spelled[1]);
        sendExecute(out, "");
        sendSync(out);
        assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly((String) spelled[2]);
      }
      sendParseWithTypes(out, "", "SELECT $1", 2205);
      sendBindWithTextAndBinaryResult(out, "NUMBERED");
      sendExecute(out, "");
      sendSync(out);
      assertThat(secondInt(readUntilReadyForQuery(in))).isEqualTo(table);

      // a printed name of two words or more is kept by the cast to its type (1083 is time without time zone)
      sendParseWithTypes(out, "", "SELECT $1::regtype", 2206);
      sendBinaryBind(out, 1083);
      sendExecute(out, "");
      sendSync(out);
      assertThat(secondInt(readUntilReadyForQuery(in))).isEqualTo(1083);

      sendParse(out, "", "SELECT pg_typeof('x')");
      sendBinaryBind(out, null);
      sendExecute(out, "");
      sendSync(out);
      assertThat(secondInt(readUntilReadyForQuery(in))).isEqualTo(705);

      // the codes of PostgreSQL 18
      for (final Object[] refused : new Object[][] { { 2205, "nothing", "42P01" }, { 2206, "nothing", "42704" },
          { 2205, "9999999999", "22003" } }) {
        sendParseWithTypes(out, "", "SELECT $1", (int) refused[0]);
        sendBindWithFormats(out, "", "", new int[0], (String) refused[1]);
        sendSync(out);
        assertThat(errorBody(readUntilReadyForQuery(in))).as((String) refused[1]).contains("C" + refused[2] + "\0");
      }
      sendParseWithTypes(out, "", "SELECT $1", 2205);
      sendShortBinaryBind(out);
      sendSync(out);
      assertThat(errorBody(readUntilReadyForQuery(in))).contains("C22P03\0");
    });
  }

  /** Fork issue #844: the answers are those of PostgreSQL 18. */
  @Test
  void aNumberSentAsTextAndARowTypeOfABuiltInNameAreReadAsTheirType() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE numbered (a int)");
      query(out, in, "CREATE TABLE date (a int)");
      final String table = query(out, in, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 'numbered'").get(0);
      // no declared type and no Describe of the statement
      sendParse(out, "", "SELECT CAST($1 AS regclass)");
      sendBindWithFormats(out, "", "", new int[0], table);
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("numbered");

      final int rowType = Integer.parseInt(query(out, in, "SELECT reltype FROM pg_catalog.pg_class WHERE relname = 'date'").get(0));
      sendParseWithTypes(out, "", "SELECT $1", 2206);
      sendBinaryBind(out, rowType);
      sendExecute(out, "");
      sendSync(out);
      assertThat(secondInt(readUntilReadyForQuery(in))).isEqualTo(rowType);
      sendParseWithTypes(out, "", "SELECT $1::text", 2206);
      sendBinaryBind(out, rowType);
      sendExecute(out, "");
      sendSync(out);
      assertThat(new String(onlyRow(readUntilReadyForQuery(in)), StandardCharsets.UTF_8)).endsWith("public.date");
    });
  }

  /** Fork issue #844: a Bind that the protocol discards reads no parameter, so one failed pipeline has one error. */
  @Test
  void aDiscardedBindOfAnObjectParameterAnswersNothing() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE gone (a int)");
      sendParse(out, "undeclared", "SELECT $1::regclass FROM gone");
      sendParseWithTypes(out, "declared", "SELECT $1", 2205);
      sendSync(out);
      readUntilReadyForQuery(in);
      query(out, in, "DROP TABLE gone");
      for (final String statement : List.of("undeclared", "declared")) {
        final String sent = "undeclared".equals(statement) ? "123" : "nothing";
        sendParse(out, "", "SELEC 1");
        sendBindWithFormats(out, "", statement, new int[0], sent);
        sendSync(out);
        final List<WireMessage> answer = readUntilReadyForQuery(in);
        assertThat(answer.stream().filter(message -> message.type() == 'E')).as(statement + " " + types(answer)).hasSize(1);
      }
    });
  }

  /** Fork issue #844: a name is read the same before and after a number on one prepared statement. */
  @Test
  void aNameSentAsTextForAnUndeclaredObjectParameterIsReadAsOne() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE named (a int)");
      sendParse(out, "both", "SELECT $1, $1::regclass");
      sendBindWithFormats(out, "", "both", new int[0], "PUBLIC.NAMED");
      sendExecute(out, "");
      sendSync(out);
      // the two values of the row, with the length of the second between them
      assertThat(firstValues(readUntilReadyForQuery(in))).singleElement().asString().matches("named\\W+named");
    });
  }

  /** Fork issue #844: a statement refused under one search_path is asked again under the next. */
  @Test
  void aRefusedStatementIsNotTakenToCastNothing() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE later (a int)");
      query(out, in, "INSERT INTO later VALUES (1)");
      final String table = query(out, in, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 'later'").get(0);
      sendParse(out, "asked", "SELECT $1::regclass FROM later");
      sendSync(out);
      readUntilReadyForQuery(in);
      query(out, in, "SET search_path TO ''");
      sendBindWithFormats(out, "", "asked", new int[0], table);
      sendExecute(out, "");
      sendSync(out);
      readUntilReadyForQuery(in);
      query(out, in, "RESET search_path");
      sendBindWithFormats(out, "", "asked", new int[0], table);
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("later");
    });
  }

  private static String errorBody(final List<WireMessage> messages) {
    return messages.stream().filter(message -> message.type() == 'E').map(message -> new String(message.body(), StandardCharsets.UTF_8))
        .findFirst().orElse("no error: " + types(messages));
  }

  private static void sendBindWithTextAndBinaryResult(final DataOutputStream out, final String parameter) throws Exception {
    final byte[] value = parameter.getBytes(StandardCharsets.UTF_8);
    out.writeByte('B');
    out.writeInt(4 + 2 + 2 + 2 + 4 + value.length + 4);
    out.writeShort(0);
    out.writeShort(0);
    out.writeShort(1);
    out.writeInt(value.length);
    out.write(value);
    out.writeShort(1);
    out.writeShort(1);
  }

  private static void sendShortBinaryBind(final DataOutputStream out) throws Exception {
    out.writeByte('B');
    out.writeInt(4 + 2 + 4 + 2 + 4 + 2 + 2);
    out.writeShort(0);
    out.writeShort(1);
    out.writeShort(1);
    out.writeShort(1);
    out.writeInt(2);
    out.writeShort(7);
    out.writeShort(0);
  }

  /** The value of the only row, which is one column of 4 bytes. */
  private static int secondInt(final List<WireMessage> messages) {
    final ByteBuffer row = ByteBuffer.wrap(onlyRow(messages));
    assertThat(row.getShort()).isEqualTo((short) 1);
    assertThat(row.getInt()).isEqualTo(4);
    return row.getInt();
  }

  /** Bind of the unnamed statement, with every result in the binary format, and one 4-byte binary parameter or none. */
  private static void sendBinaryBind(final DataOutputStream out, final Integer parameter) throws Exception {
    final ByteBuffer body = ByteBuffer.allocate(64);
    body.put((byte) 0).put((byte) 0);
    if (parameter == null)
      body.putShort((short) 0).putShort((short) 0);
    else
      body.putShort((short) 1).putShort((short) 1).putShort((short) 1).putInt(4).putInt(parameter);
    body.putShort((short) 1).putShort((short) 1);
    out.writeByte('B');
    out.writeInt(4 + body.position());
    out.write(body.array(), 0, body.position());
  }

  private static byte[] onlyRow(final List<WireMessage> messages) {
    final List<WireMessage> rows = messages.stream().filter(message -> message.type() == 'D').toList();
    assertThat(rows).as(types(messages).toString()).hasSize(1);
    return rows.get(0).body();
  }

  /** Fork issue #867: the answers are those of PostgreSQL 18. */
  @Test
  void aRowTypeIsReadUnderTheSearchPathAsARelationIs() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE plain (a int)");
      query(out, in, "CREATE TABLE \"boolean\" (a int)");
      final String rowTypeOf = "SELECT reltype FROM pg_catalog.pg_class WHERE relname = ";
      final int plain = Integer.parseInt(query(out, in, rowTypeOf + "'plain'").get(0));
      final int bool = Integer.parseInt(query(out, in, rowTypeOf + "'boolean'").get(0));
      final String named = "SELECT oid FROM pg_catalog.pg_type WHERE oid = ";

      // the schema of the tables and quotes leave out the SQL spellings of the built-in types
      assertThat(query(out, in, named + "'public.boolean'::regtype")).containsExactly(Integer.toString(bool));
      assertThat(query(out, in, named + "'\"boolean\"'::regtype")).containsExactly(Integer.toString(bool));
      assertThat(query(out, in, named + "'boolean'::regtype")).containsExactly("16");
      assertThat(query(out, in, named + "to_regtype('\"PLAIN\"')")).isEmpty();
      // pgvector's type is in public
      assertThat(query(out, in, "SELECT typname FROM pg_catalog.pg_type WHERE oid = to_regtype('public.vector')")).containsExactly("vector");
      assertThat(sentBack(out, in, bool)).isEqualTo(bool);
      sendParseWithTypes(out, "", "SELECT $1", 2206);
      sendBindWithFormats(out, "", "", new int[0], Integer.toString(bool));
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("\"boolean\"");

      query(out, in, "SET search_path TO ''");
      for (final String name : List.of("plain", "\"boolean\"")) {
        sendSimpleQuery(out, named + "'" + name + "'::regtype");
        assertThat(errorBody(readUntilReadyForQuery(in))).contains("C42704\0",
            "type \"" + name.replace("\"", "") + "\" does not exist");
      }
      assertThat(query(out, in, named + "to_regtype('plain')")).isEmpty();
      assertThat(query(out, in, named + "'public.plain'::regtype")).containsExactly(Integer.toString(plain));
      assertThat(query(out, in, named + "'int4'::regtype")).containsExactly("23");
      for (final Object[] table : new Object[][] { { "plain", "public.plain" }, { "boolean", "public.\"boolean\"" } }) {
        final String of = " FROM pg_catalog.pg_class c WHERE c.relname = '" + table[0] + "'";
        assertThat(query(out, in, "SELECT c.reltype::regtype::text" + of)).containsExactly((String) table[1]);
        assertThat(query(out, in, "SELECT pg_catalog.format_type(c.reltype, NULL)" + of)).containsExactly((String) table[1]);
      }

      // and so for a parameter
      assertThat(sentBack(out, in, plain)).isEqualTo(plain);
      assertThat(sentBack(out, in, bool)).isEqualTo(bool);
      sendParseWithTypes(out, "", "SELECT $1", 2206);
      sendBindWithFormats(out, "", "", new int[0], "public.plain");
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("public.plain");
      sendParseWithTypes(out, "", "SELECT $1", 2206);
      sendBindWithFormats(out, "", "", new int[0], "plain");
      sendSync(out);
      assertThat(errorBody(readUntilReadyForQuery(in))).contains("C42704\0");
    });
  }

  /** The OID that comes back for a binary regtype parameter, read in the binary format. */
  private static int sentBack(final DataOutputStream out, final DataInputStream in, final int oid) throws Exception {
    sendParseWithTypes(out, "", "SELECT $1", 2206);
    sendBinaryBind(out, oid);
    sendExecute(out, "");
    sendSync(out);
    return secondInt(readUntilReadyForQuery(in));
  }

  @Test
  void aDescribeOfAPortalRunsNoFunctionThatChangesSomething() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE SEQUENCE taken");
      for (final String sql : List.of("SELECT nextval('taken')", "SELECT setval('taken', 41)", "SELECT pg_advisory_lock(7)",
          "SELECT pg_try_advisory_lock(7)", "SELECT \"NEXTVAL\"('taken')")) {
        sendParse(out, "", sql);
        sendBind(out, "", "");
        sendDescribe(out, 'P', "");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).as(sql).contains('T').doesNotContain('D', 'E');
      }
      // no lock is held: there is none to release
      assertThat(query(out, in, "SELECT pg_advisory_unlock(7)")).containsExactly("f");

      // and the Execute that follows a Describe takes one value, the first
      sendParse(out, "", "SELECT nextval('taken')");
      sendBind(out, "", "");
      sendDescribe(out, 'P', "");
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("1");
      assertThat(query(out, in, "SELECT nextval('taken')")).containsExactly("2");
    });
  }

  @Test
  void aDescribeOfAPortalDrawsNoRandomNumber() throws Exception {
    raw((out, in) -> {
      query(out, in, "SELECT setseed(0.5)");
      final List<String> first = query(out, in, "SELECT random()");
      query(out, in, "SELECT setseed(0.5)");
      sendParse(out, "", "SELECT random()");
      sendBind(out, "", "");
      sendDescribe(out, 'P', "");
      sendSync(out);
      assertThat(types(readUntilReadyForQuery(in))).contains('T').doesNotContain('D', 'E');
      assertThat(query(out, in, "SELECT random()")).isEqualTo(first);
    });
  }

  @Test
  void aDescribeOfAPortalRunsNoViewThatChangesSomething() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE SEQUENCE viewed");
      query(out, in, "CREATE VIEW next_viewed AS SELECT nextval('viewed') AS n");
      query(out, in, "CREATE VIEW over_viewed AS SELECT n FROM next_viewed");
      for (final String sql : List.of("SELECT * FROM next_viewed", "SELECT n FROM over_viewed")) {
        sendParse(out, "", sql);
        sendBind(out, "", "");
        sendDescribe(out, 'P', "");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).as(sql).contains('T').doesNotContain('D', 'E');
      }
      assertThat(query(out, in, "SELECT nextval('viewed')")).containsExactly("1");
    });
  }

  @Test
  void aDescribeOfAPortalLeavesACursorAsItIs() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE cursored (a int)");
      query(out, in, "INSERT INTO cursored VALUES (1), (2), (3)");
      query(out, in, "BEGIN");
      query(out, in, "DECLARE c CURSOR FOR SELECT a FROM cursored ORDER BY a");
      for (final String sql : List.of("FETCH 1 FROM c", "MOVE 1 FROM c", "CLOSE c", "DECLARE d CURSOR FOR SELECT 1")) {
        sendParse(out, "", sql);
        sendBind(out, "", "");
        sendDescribe(out, 'P', "");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).as(sql).doesNotContain('D', 'E');
      }
      // the cursor is open and before its first row, and the one of the described DECLARE was not made
      assertThat(query(out, in, "FETCH 1 FROM c")).containsExactly("1");
      sendParse(out, "", "FETCH 1 FROM c");
      sendBind(out, "", "");
      sendDescribe(out, 'P', "");
      sendExecute(out, "");
      sendSync(out);
      assertThat(firstValues(readUntilReadyForQuery(in))).containsExactly("2");
      query(out, in, "DECLARE d CURSOR FOR SELECT 1");
      query(out, in, "COMMIT");
    });
  }

  @Test
  void aPortalOfAPreparedStatementIsDescribedAsItRunsNow() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE changed (a int, b int, d int)");
      query(out, in, "INSERT INTO changed VALUES (1, 2, 3)");
      query(out, in, "BEGIN");
      query(out, in, "DECLARE c CURSOR FOR SELECT a FROM changed");
      sendParse(out, "fetched", "FETCH 1 FROM c");
      sendDescribe(out, 'S', "fetched");
      sendSync(out);
      assertThat(fields(readUntilReadyForQuery(in))).containsExactly("a");
      assertThat(fields(describedAndRun(out, in, "fetched"))).containsExactly("a");
      query(out, in, "CLOSE c");
      query(out, in, "DECLARE c CURSOR FOR SELECT b, d FROM changed");
      // PostgreSQL 18 answers the columns of the new cursor
      assertThat(fields(describedAndRun(out, in, "fetched"))).containsExactly("b", "d");
      query(out, in, "COMMIT");

      sendParse(out, "all", "SELECT *, random() FROM changed");
      sendDescribe(out, 'S', "all");
      sendSync(out);
      assertThat(fields(readUntilReadyForQuery(in))).containsExactly("a", "b", "d", "random");
      query(out, in, "ALTER TABLE changed ADD COLUMN z int");
      assertRefused(bound(out, in, "all", false));
    });
  }

  @Test
  void aPortalOfAPreparedReadKeepsWhereItsColumnsComeFrom() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE came (id int)");
      final int table = Integer.parseInt(query(out, in, "SELECT oid FROM pg_catalog.pg_class WHERE relname = 'came'").get(0));
      sendParse(out, "from", "SELECT id, random() FROM came");
      sendDescribe(out, 'S', "from");
      sendSync(out);
      readUntilReadyForQuery(in);
      final byte[] described = describedAndRun(out, in, "from").stream().filter(message -> message.type() == 'T').findFirst()
          .orElseThrow().body();
      // the count of fields, the name "id" and its zero, then the table and the number of the column in it
      final ByteBuffer field = ByteBuffer.wrap(described, 2 + 3, 6);
      assertThat(field.getInt()).isEqualTo(table);
      assertThat(field.getShort()).isEqualTo((short) 1);
    });
  }

  @Test
  void aPreparedFetchSendsTheColumnsOfTheCursorThatIsOpen() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE fetched (a int, b int, d int)");
      query(out, in, "INSERT INTO fetched VALUES (1, 2, 3)");
      query(out, in, "BEGIN");
      query(out, in, "DECLARE c CURSOR FOR SELECT a FROM fetched");
      sendParse(out, "f", "FETCH 1 FROM c");
      assertThat(fields(described(out, in, "f"))).containsExactly("a");
      query(out, in, "CLOSE c");
      query(out, in, "DECLARE c CURSOR FOR SELECT b, d FROM fetched");
      assertThat(run(out, in, "f", false)).containsExactly("2", "3");
      // a change of the schema does not make it a statement whose columns changed
      query(out, in, "CREATE TABLE fetched_beside (a int)");
      // the same name with another type
      query(out, in, "CLOSE c");
      query(out, in, "DECLARE c CURSOR FOR SELECT 'x'::text AS a");
      assertThat(run(out, in, "f", true)).containsExactly("x");
      // PostgreSQL 18 describes the statement as it was prepared
      assertThat(fields(described(out, in, "f"))).containsExactly("a");
      query(out, in, "COMMIT");
    });
  }

  @Test
  void aPreparedStatementWhoseColumnsChangedIsRefused() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE widened (a int, b int)");
      query(out, in, "INSERT INTO widened VALUES (1, 2)");
      sendParse(out, "all", "SELECT * FROM widened");
      sendParse(out, "some", "SELECT *, $1 AS p FROM widened WHERE a = $1");
      sendParse(out, "written", "INSERT INTO widened (a) VALUES ($1) RETURNING *");
      sendParse(out, "typed", "SELECT b FROM widened");
      for (final String statement : List.of("all", "some", "written", "typed"))
        described(out, in, statement);
      // described through its portal in the exchange that prepares it, as the JDBC driver does
      sendParse(out, "ported", "SELECT * FROM widened");
      describedAndRun(out, in, "ported");
      sendParse(out, "never", "SELECT * FROM widened");
      // its run announces the parameter as text, and its plan types it int4
      sendParse(out, "context", "SELECT $1 AS p, b FROM widened WHERE a = $1");
      sendBind(out, "", "context", "1");
      sendDescribe(out, 'P', "");
      sendExecute(out, "");
      sendSync(out);
      assertThat(types(readUntilReadyForQuery(in))).contains('T', 'D').doesNotContain('E');

      // a change of the schema that leaves the columns as they are
      query(out, in, "CREATE TABLE beside (a int)");
      assertThat(run(out, in, "all", false)).containsExactly("1", "2");
      assertThat(run(out, in, "some", false, "1")).containsExactly("1", "2", "1");
      assertThat(run(out, in, "context", true, "1")).containsExactly("1", "\0\0\0\2");

      query(out, in, "ALTER TABLE widened ADD COLUMN z int DEFAULT 9");
      assertRefused(bound(out, in, "all", false));
      assertRefused(bound(out, in, "ported", false));
      assertRefused(bound(out, in, "some", false, "1"));
      assertRefused(bound(out, in, "written", false, "5"));
      assertThat(query(out, in, "SELECT count(*) FROM widened")).containsExactly("1");
      sendDescribe(out, 'S', "all");
      sendSync(out);
      assertRefused(readUntilReadyForQuery(in));
      // no client has an old description of this one; PostgreSQL 18 refuses it too
      assertThat(run(out, in, "never", false)).containsExactly("1", "2", "9");

      // the columns are again those that were announced
      query(out, in, "ALTER TABLE widened DROP COLUMN z");
      assertThat(run(out, in, "all", false)).containsExactly("1", "2");
      assertThat(run(out, in, "typed", false)).containsExactly("2");
      query(out, in, "ALTER TABLE widened ALTER COLUMN b TYPE text");
      assertRefused(bound(out, in, "typed", false));
    });
  }

  @Test
  void aBoundPortalWhoseColumnsChangedBeforeItRunsIsRefused() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE late (a int, b int)");
      query(out, in, "INSERT INTO late VALUES (1, 2)");
      sendParse(out, "l", "SELECT b FROM late WHERE a = $1");
      described(out, in, "l");
      sendParse(out, "w", "INSERT INTO late VALUES ($1, 3) RETURNING *");
      described(out, in, "w");
      for (final String statement : List.of("l", "w")) {
        query(out, in, "BEGIN");
        sendBind(out, "p", statement, "1");
        sendSync(out);
        assertThat(types(readUntilReadyForQuery(in))).doesNotContain('E');
        query(out, in, "ALTER TABLE late ALTER COLUMN b TYPE text");
        sendExecute(out, "p");
        sendSync(out);
        assertRefused(readUntilReadyForQuery(in));
        query(out, in, "ROLLBACK");
      }
      assertThat(query(out, in, "SELECT count(*) FROM late")).containsExactly("1");
    });
  }

  @Test
  void aRepeatedDescribeSaysWhereTheColumnsComeFromNow() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE placed (a int, b int)");
      sendParse(out, "old", "SELECT b FROM placed");
      described(out, in, "old");
      query(out, in, "ALTER TABLE placed DROP COLUMN a");
      sendParse(out, "new", "SELECT b FROM placed");
      final List<WireMessage> now = described(out, in, "new");
      final List<WireMessage> again = described(out, in, "old");
      assertThat(rowDescription(again)).isEqualTo(rowDescription(now));
    });
  }

  private static byte[] rowDescription(final List<WireMessage> answer) {
    return answer.stream().filter(message -> message.type() == 'T').findFirst().orElseThrow().body();
  }

  @Test
  void theJdbcDriverPreparesAgainWhenTheColumnsChanged() throws Exception {
    try (final Connection connection = open(); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE driven (a int, b int)");
      statement.execute("INSERT INTO driven VALUES (1, 2)");
      try (final PreparedStatement all = connection.prepareStatement("SELECT * FROM driven WHERE a = ?")) {
        all.unwrap(PGStatement.class).setPrepareThreshold(1);
        all.setInt(1, 1);
        for (int i = 0; i < 3; i++)
          assertThat(row(all)).containsExactly("1", "2");
        statement.execute("ALTER TABLE driven ADD COLUMN z int DEFAULT 9");
        for (int i = 0; i < 3; i++)
          assertThat(row(all)).containsExactly("1", "2", "9");
        statement.execute("ALTER TABLE driven DROP COLUMN b");
        for (int i = 0; i < 3; i++)
          assertThat(row(all)).containsExactly("1", "9");
      }
    }
  }

  private static List<String> row(final PreparedStatement statement) throws SQLException {
    try (final ResultSet rows = statement.executeQuery()) {
      assertThat(rows.next()).isTrue();
      final List<String> values = new ArrayList<>();
      for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++)
        values.add(rows.getString(i));
      return values;
    }
  }

  private static void assertRefused(final List<WireMessage> answer) {
    assertThat(types(answer)).containsExactly('E', 'Z');
    assertThat(new String(answer.getFirst().body(), StandardCharsets.UTF_8)).contains("C0A000\0",
        "Mcached plan must not change result type\0");
  }

  @Test
  void aParameterKeepsTheTypeItsStatementWasDescribedWith() throws Exception {
    raw((out, in) -> {
      query(out, in, "CREATE TABLE typed (a int)");
      query(out, in, "INSERT INTO typed VALUES (5)");
      sendParse(out, "p", "SELECT $1 AS p, a FROM typed WHERE a = $1");
      assertThat(fields(described(out, in, "p"))).containsExactly("p", "a");
      // the four bytes of an int4, which the Describe announced, before and after a change of the schema
      final String five = "\0\0\0\5";
      assertThat(run(out, in, "p", true, "5")).containsExactly(five, five);
      query(out, in, "ALTER TABLE typed ADD COLUMN z int");
      assertThat(run(out, in, "p", true, "5")).containsExactly(five, five);
    });
  }

  private static List<WireMessage> described(final DataOutputStream out, final DataInputStream in, final String statement)
      throws Exception {
    sendDescribe(out, 'S', statement);
    sendSync(out);
    final List<WireMessage> answer = readUntilReadyForQuery(in);
    assertThat(types(answer)).as(statement).doesNotContain('E');
    return answer;
  }

  /** The answer to a Bind and an Execute of a prepared statement with no Describe, in the text or binary format. */
  private static List<WireMessage> bound(final DataOutputStream out, final DataInputStream in, final String statement, final boolean binary,
      final String... parameters) throws Exception {
    final ByteBuffer bind = ByteBuffer.allocate(256);
    bind.put((byte) 0).put(statement.getBytes(StandardCharsets.UTF_8)).put((byte) 0).putShort((short) 0)
        .putShort((short) parameters.length);
    for (final String parameter : parameters)
      bind.putInt(parameter.length()).put(parameter.getBytes(StandardCharsets.UTF_8));
    bind.putShort((short) 1).putShort((short) (binary ? 1 : 0));
    out.writeByte('B');
    out.writeInt(4 + bind.position());
    out.write(bind.array(), 0, bind.position());
    sendExecute(out, "");
    sendSync(out);
    return readUntilReadyForQuery(in);
  }

  /** The values of the first row of {@link #bound}. */
  private static List<String> run(final DataOutputStream out, final DataInputStream in, final String statement, final boolean binary,
      final String... parameters) throws Exception {
    return firstRow(bound(out, in, statement, binary, parameters));
  }

  private static List<String> firstRow(final List<WireMessage> answer) {
    assertThat(types(answer)).contains('D').doesNotContain('E', 'T');
    final ByteBuffer row = ByteBuffer.wrap(answer.stream().filter(message -> message.type() == 'D').findFirst().orElseThrow().body());
    final List<String> values = new ArrayList<>();
    for (int i = row.getShort(); i > 0; i--) {
      final int length = row.getInt();
      final byte[] value = new byte[Math.max(length, 0)];
      row.get(value);
      values.add(length < 0 ? null : new String(value, StandardCharsets.UTF_8));
    }
    return values;
  }

  /** Bind, Describe of the portal, and Execute of a prepared statement. */
  private List<WireMessage> describedAndRun(final DataOutputStream out, final DataInputStream in, final String statement)
      throws Exception {
    sendBind(out, "", statement);
    sendDescribe(out, 'P', "");
    sendExecute(out, "");
    sendSync(out);
    final List<WireMessage> answer = readUntilReadyForQuery(in);
    assertThat(types(answer)).doesNotContain('E');
    return answer;
  }

  /** The names of the columns of the row description of an answer. */
  private static List<String> fields(final List<WireMessage> messages) {
    final ByteBuffer body = ByteBuffer.wrap(
        messages.stream().filter(message -> message.type() == 'T').findFirst().orElseThrow().body());
    final List<String> names = new ArrayList<>();
    for (int i = body.getShort(); i > 0; i--) {
      final StringBuilder name = new StringBuilder();
      for (byte c = body.get(); c != 0; c = body.get())
        name.append((char) c);
      names.add(name.toString());
      body.position(body.position() + 18);
    }
    return names;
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
