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

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A statement longer than the server reads over the PostgreSQL protocol (fork issue #175): the largest {@code numeric} literal,
 * which PostgreSQL 18 answers, is such a statement. The server refuses it with {@code 54000} (program limit exceeded), says how
 * long a statement may be, and the connection goes on, in both query protocols and inside a transaction block.
 */
class PostgreSQLLongStatementTest extends PostgresWireProtocolTestBase {
  /** The most bytes of the text of a statement that one message may hold. */
  private static final int    LIMIT   = 32_767;
  private static final String LITERAL = "9".repeat(131_072) + "." + "9".repeat(16_383);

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
  void theLargestNumericLiteralIsRefusedWithAClearSqlStateAndTheConnectionGoesOn() throws Exception {
    for (final String mode : new String[] { "simple", "extended" })
      try (final Connection connection = connect(mode)) {
        assertThat(answer(connection, "SELECT " + LITERAL)).as(mode).startsWith("error 54000: ")
            .contains("147463 bytes").contains("32767 bytes").contains("parameter");
        assertThat(answer(connection, "SELECT 1")).as(mode).isEqualTo("1");
      }
  }

  @Test
  void theLimitIsExact() throws Exception {
    for (final String mode : new String[] { "simple", "extended" })
      try (final Connection connection = connect(mode)) {
        final String longest = "SELECT " + "1".repeat(LIMIT - "SELECT ".length());
        assertThat(answer(connection, longest)).as(mode).isEqualTo(longest.substring("SELECT ".length()));
        assertThat(answer(connection, longest + "1")).as(mode).startsWith("error 54000: ").contains("32768 bytes");
        assertThat(answer(connection, "SELECT 2")).as(mode).isEqualTo("2");
      }
  }

  @Test
  void inATransactionBlockTheRefusalAbortsTheBlockAsAnyError() throws Exception {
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
  }

  /** What the error points at: the same value as a parameter, which may be far longer than a statement. */
  @Test
  void theSameValueIsTakenAsAParameter() throws Exception {
    try (final Connection connection = connect("extended");
        final PreparedStatement run = connection.prepareStatement("SELECT ?::numeric")) {
      run.setBigDecimal(1, new BigDecimal(LITERAL));
      try (final java.sql.ResultSet rows = run.executeQuery()) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getString(1)).isEqualTo(LITERAL);
      }
    }
  }

  /** The language reads the literal: only the protocol refuses it. */
  @Test
  void theLanguageItselfReadsTheLiteral() {
    try (final ResultSet rows = getServerDatabase(0, getDatabaseName()).query("postgresql", "SELECT " + LITERAL + " AS n")) {
      assertThat(((BigDecimal) rows.next().getProperty("n")).toPlainString()).isEqualTo(LITERAL);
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

  private Connection connect(final String mode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("preferQueryMode", mode);
    properties.setProperty("binaryTransfer", "false");
    properties.setProperty("socketTimeout", "60");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }
}
