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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The length of the text of a statement over the PostgreSQL protocol (fork issues #175 and #367). An authenticated connection
 * may send a statement up to {@code arcadedb.postgres.maxStatementSize} bytes (16 MB by default), as PostgreSQL 18 takes
 * statements far longer than the 32,767 bytes the server used to read. A longer one is refused with {@code 54000} (program limit
 * exceeded), says how long a statement may be, and the connection goes on, in both query protocols and inside a transaction
 * block. Before the connection has authenticated, a string of a message stays at the small limit.
 */
class PostgreSQLLongStatementTest extends PostgresWireProtocolTestBase {
  private static final String IMAGE    = System.getProperty("pgexamples.image", "pgvector/pgvector:pg18");
  private static final String PASSWORD = "longstatement";
  /** The setting, by its name. */
  private static final String SETTING  = "arcadedb.postgres.maxStatementSize";
  /** The largest numeric literal, 147,463 bytes, which PostgreSQL 18 answers. */
  private static final String LITERAL  = "9".repeat(131_072) + "." + "9".repeat(16_383);
  /** The most bytes that one string of a message may hold before the connection has authenticated. */
  private static final int    SMALL    = 32_767;

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  /** The database starts with no type. */
  @Override
  protected void populateDatabase() {
  }

  @Test
  void theDefaultLimitIsSixteenMegabytes() {
    final GlobalConfiguration setting = GlobalConfiguration.findByKey(SETTING);
    assertThat(setting).as(SETTING).isNotNull();
    assertThat(getServer(0).getConfiguration().getValueAsInteger(setting)).isEqualTo(16 * 1024 * 1024);
  }

  /**
   * A bulk insert of about 1 MB, the largest numeric literal, and a string literal over the old limit, on PostgreSQL 18 and on
   * this server, over the simple and the extended query protocol: the answers are the same.
   */
  @Test
  void aOneMegabyteInsertAnswersAsOnPostgreSql() throws Exception {
    requireDocker();
    final String insert = bulkInsert(8_700);
    assertThat(insert.length()).isGreaterThan(1_000_000);
    final List<String> statements = List.of(
        "CREATE TABLE memory (id integer PRIMARY KEY, kind text, body text)",
        insert,
        "SELECT count(*), sum(length(body)), min(id), max(id) FROM memory",
        "SELECT " + LITERAL,
        "SELECT length('" + "x".repeat(40_000) + "')",
        "DROP TABLE memory");
    final List<String> failures = new ArrayList<>();
    try (final GenericContainer<?> container = new GenericContainer<>(IMAGE).withExposedPorts(5432)
        .withEnv(Map.of("POSTGRES_PASSWORD", PASSWORD, "POSTGRES_DB", "longstatement", "POSTGRES_INITDB_ARGS",
            "--locale=C --encoding=UTF8"))
        .withCommand("postgres", "-c", "fsync=off")
        .withStartupTimeout(Duration.ofSeconds(180))
        .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))) {
      container.start();
      final String url = "jdbc:postgresql://" + container.getHost() + ":" + container.getMappedPort(5432) + "/longstatement";
      for (final String mode : new String[] { "simple", "extended" })
        try (final Connection postgres = postgres(url, mode); final Connection arcade = connect(mode)) {
          for (final String statement : statements) {
            final String expected = run(postgres, statement);
            final String actual = run(arcade, statement);
            System.out.println("pg-long-statement " + mode + " " + statement.length() + " bytes | postgresql " + shortened(expected)
                + " | server " + shortened(actual));
            if (!expected.equals(actual))
              failures.add(mode + " " + shortened(statement) + "\n  PostgreSQL: " + shortened(expected) + "\n  ArcadeDB:   "
                  + shortened(actual));
          }
        }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  @Test
  void theLargestNumericLiteralRunsInBothProtocols() throws Exception {
    for (final String mode : new String[] { "simple", "extended" })
      try (final Connection connection = connect(mode)) {
        assertThat(answer(connection, "SELECT " + LITERAL)).as(mode).isEqualTo(LITERAL);
        assertThat(answer(connection, "SELECT 1")).as(mode).isEqualTo("1");
      }
  }

  /** The setting is the most bytes of the text of one statement: one more is refused, and the connection goes on. */
  @Test
  void theLimitIsTheSettingAndIsExact() throws Exception {
    final int limit = 65_536;
    final Object previous = getServer(0).getConfiguration().setValue(SETTING, limit);
    try {
      for (final String mode : new String[] { "simple", "extended" })
        try (final Connection connection = connect(mode)) {
          final String longest = "SELECT " + "1".repeat(limit - "SELECT ".length());
          assertThat(answer(connection, longest)).as(mode).isEqualTo(longest.substring("SELECT ".length()));
          assertThat(answer(connection, longest + "1")).as(mode).startsWith("error 54000: ").contains("65537 bytes")
              .contains("65536 bytes").contains(SETTING).contains("parameter");
          assertThat(answer(connection, "SELECT 2")).as(mode).isEqualTo("2");
        }
    } finally {
      getServer(0).getConfiguration().setValue(SETTING, previous);
    }
  }

  @Test
  void inATransactionBlockTheRefusalAbortsTheBlockAsAnyError() throws Exception {
    final Object previous = getServer(0).getConfiguration().setValue(SETTING, 65_536);
    try {
      for (final String mode : new String[] { "simple", "extended" })
        try (final Connection connection = connect(mode)) {
          connection.setAutoCommit(false);
          assertThat(answer(connection, "SELECT 1")).as(mode).isEqualTo("1");
          assertThat(answer(connection, "SELECT " + LITERAL)).as(mode).startsWith("error 54000: ");
          assertThat(answer(connection, "SELECT 2")).as(mode).startsWith("error 25P02: ");
          // a long statement in the aborted block is discarded or refused like a short one, and the block can still be ended
          assertThat(answer(connection, "SELECT " + LITERAL)).as(mode).startsWith("error ");
          connection.rollback();
          assertThat(answer(connection, "SELECT 3")).as(mode).isEqualTo("3");
        }
    } finally {
      getServer(0).getConfiguration().setValue(SETTING, previous);
    }
  }

  /** Before authentication a string of a message stays at the small limit: a longer password closes the connection. */
  @Test
  void beforeAuthenticationAStringStaysAtTheSmallLimit() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", "p".repeat(SMALL + 1));
    properties.setProperty("ssl", "false");
    properties.setProperty("socketTimeout", "30");
    properties.setProperty("connectTimeout", "30");
    assertThatThrownBy(() -> DriverManager.getConnection(getServerPostgresJdbcUrl(), properties).close())
        .isInstanceOf(SQLException.class);
    try (final Connection connection = connect("simple")) {
      assertThat(answer(connection, "SELECT 4")).isEqualTo("4");
    }
  }

  /**
   * The same kind of value as a parameter. A parameter in the text format is read up to {@code NumberUtils.MAX_DECIMAL_TEXT_LENGTH}
   * characters, the bound that upstream put on every numeric parameter of the wire module (ArcadeData/arcadedb#14614), so this
   * language reads it too: a value inside the bound is answered as it is, a longer one is refused (the differences page lists it).
   */
  @Test
  void aNumericParameterInTheTextFormatIsReadUpToTheUpstreamBound() throws Exception {
    final String inside = "9".repeat(2_000) + "." + "9".repeat(2_000);
    try (final Connection connection = connect("extended");
        final PreparedStatement run = connection.prepareStatement("SELECT ?::numeric")) {
      run.setBigDecimal(1, new BigDecimal(inside));
      try (final java.sql.ResultSet rows = run.executeQuery()) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo(inside);
      }
      run.setBigDecimal(1, new BigDecimal(LITERAL));
      assertThatThrownBy(run::executeQuery).isInstanceOf(SQLException.class).hasMessageContaining("out of range");
    }
  }
    }
  }

  /** The language reads the literal: only the protocol limits it. */
  @Test
  void theLanguageItselfReadsTheLiteral() {
    try (final ResultSet rows = getServerDatabase(0, getDatabaseName()).query("postgresql", "SELECT " + LITERAL + " AS n")) {
      assertThat(((BigDecimal) rows.next().getProperty("n")).toPlainString()).isEqualTo(LITERAL);
    }
  }

  /** {@code INSERT ... VALUES} of {@code rows} rows with a body of 100 characters each. */
  private static String bulkInsert(final int rows) {
    final StringBuilder insert = new StringBuilder("INSERT INTO memory (id, kind, body) VALUES ");
    for (int i = 1; i <= rows; i++) {
      if (i > 1)
        insert.append(", ");
      final String number = Integer.toString(i);
      insert.append('(').append(i).append(", 'note', '").append(number).append("x".repeat(100 - number.length())).append("')");
    }
    return insert.toString();
  }

  /** The rows, the update count, or {@code error} and the SQLSTATE, of one statement. */
  private static String run(final Connection connection, final String statement) {
    try (final Statement run = connection.createStatement()) {
      if (!run.execute(statement))
        return "count " + run.getUpdateCount();
      try (final java.sql.ResultSet rows = run.getResultSet()) {
        final List<String> out = new ArrayList<>();
        while (rows.next()) {
          final List<String> row = new ArrayList<>();
          for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++)
            row.add(rows.getString(i));
          out.add(String.join(",", row));
        }
        return "rows " + out;
      }
    } catch (final SQLException e) {
      return "error " + e.getSQLState();
    }
  }

  /** The first value of the first row, or {@code error}, the SQLSTATE and the message. */
  private static String answer(final Connection connection, final String statement) {
    try (final PreparedStatement run = connection.prepareStatement(statement); final java.sql.ResultSet rows = run.executeQuery()) {
      rows.next();
      return rows.getString(1);
    } catch (final SQLException e) {
      return "error " + e.getSQLState() + ": " + e.getMessage();
    }
  }

  private static String shortened(final String text) {
    return text.length() <= 120 ? text : text.substring(0, 100) + "... (" + text.length() + " characters)";
  }

  private static Connection postgres(final String url, final String mode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "postgres");
    properties.setProperty("password", PASSWORD);
    properties.setProperty("preferQueryMode", mode);
    properties.setProperty("binaryTransfer", "false");
    properties.setProperty("socketTimeout", "90");
    return DriverManager.getConnection(url, properties);
  }

  private Connection connect(final String mode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("preferQueryMode", mode);
    properties.setProperty("binaryTransfer", "false");
    properties.setProperty("socketTimeout", "90");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  private static void requireDocker() {
    boolean available;
    try {
      available = DockerClientFactory.instance().isDockerAvailable();
    } catch (final RuntimeException e) {
      available = false;
    }
    assumeTrue(available, "Docker is needed to run PostgreSQL 18");
  }
}
