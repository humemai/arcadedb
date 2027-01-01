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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * One connection of the {@code postgresql} language that also sends {@code {sql}} and {@code {opencypher}} statements over the
 * PostgreSQL protocol, as a PostgreSQL user would: autocommit, bound parameters, and transaction blocks of the JDBC driver.
 */
class PostgreSQLLanguageInteropWireTest extends PostgresWireProtocolTestBase {

  @Test
  void rowsWrittenInEveryLanguageAreReadAndChangedInEveryLanguage() throws Exception {
    try (final Connection connection = connect()) {
      run(connection, "CREATE TABLE member (id serial PRIMARY KEY, name text NOT NULL)");
      run(connection, "INSERT INTO member (name) VALUES ('a')");
      run(connection, "{sql} INSERT INTO member SET name = 'b'");
      run(connection, "{opencypher} CREATE (:member {name: 'c'})");

      assertThat(rows(connection, "SELECT id, name FROM member ORDER BY id")).containsExactly("1|a", "2|b", "3|c");
      assertThat(rows(connection, "{sql} SELECT id, name FROM member ORDER BY id")).containsExactly("1|a", "2|b", "3|c");
      assertThat(rows(connection, "{opencypher} MATCH (p:member) RETURN p.id AS id, p.name AS name ORDER BY id"))
          .containsExactly("1|a", "2|b", "3|c");

      try (final PreparedStatement update = connection.prepareStatement("UPDATE member SET name = ? WHERE id = ?")) {
        update.setString(1, "sql row");
        update.setInt(2, 2);
        assertThat(update.executeUpdate()).isEqualTo(1);
      }
      run(connection, "{sql} UPDATE member SET name = 'table row' WHERE id = 1");
      run(connection, "{opencypher} MATCH (p:member {id: 3}) SET p.name = 'cypher row'");
      assertThat(rows(connection, "SELECT id, name FROM member ORDER BY id")).containsExactly("1|table row", "2|sql row",
          "3|cypher row");
      try (final PreparedStatement select = connection.prepareStatement("SELECT name FROM member WHERE id = ?")) {
        select.setInt(1, 3);
        try (final ResultSet resultSet = select.executeQuery()) {
          assertThat(resultSet.next()).isTrue();
          assertThat(resultSet.getString(1)).isEqualTo("cypher row");
          assertThat(resultSet.next()).isFalse();
        }
      }

      run(connection, "{sql} DELETE FROM member WHERE id = 1");
      run(connection, "{opencypher} MATCH (p:member {id: 2}) DELETE p");
      assertThat(rows(connection, "SELECT id, name FROM member")).containsExactly("3|cypher row");

      assertThatThrownBy(() -> run(connection, "INSERT INTO member (id, name) VALUES (3, 'd')"))
          .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23505"));
      assertThat(rows(connection, "INSERT INTO member (id, name) VALUES (3, 'upserted') ON CONFLICT (id) "
          + "DO UPDATE SET name = excluded.name RETURNING id, name")).containsExactly("3|upserted");
      assertThat(rows(connection, "{opencypher} MATCH (p:member) RETURN p.name AS name")).containsExactly("upserted");
    }
  }

  @Test
  void aTransactionBlockOfTheDriverHoldsEveryLanguage() throws Exception {
    try (final Connection connection = connect(); final Connection other = connect()) {
      run(connection, "CREATE TABLE item (id integer PRIMARY KEY)");
      connection.setAutoCommit(false);

      run(connection, "INSERT INTO item VALUES (1)");
      run(connection, "{sql} INSERT INTO item SET id = 2");
      run(connection, "{opencypher} CREATE (:item {id: 3})");
      assertThat(rows(connection, "SELECT id FROM item ORDER BY id")).containsExactly("1", "2", "3");
      assertThat(rows(other, "SELECT id FROM item")).isEmpty();
      connection.rollback();
      assertThat(rows(other, "SELECT id FROM item")).isEmpty();

      run(connection, "INSERT INTO item VALUES (1)");
      run(connection, "{sql} INSERT INTO item SET id = 2");
      run(connection, "{opencypher} CREATE (:item {id: 3})");
      connection.commit();
      assertThat(rows(other, "SELECT id FROM item ORDER BY id")).containsExactly("1", "2", "3");
    }
  }

  @Test
  void aFailedStatementOfAnotherLanguageAbortsTheBlock() throws Exception {
    try (final Connection connection = connect()) {
      run(connection, "CREATE TABLE item (id integer PRIMARY KEY, name text NOT NULL)");
      connection.setAutoCommit(false);
      run(connection, "INSERT INTO item VALUES (1, 'a')");
      assertThatThrownBy(() -> run(connection, "{sql} INSERT INTO item SET id = 2"))
          .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23502"));

      assertThatThrownBy(() -> rows(connection, "SELECT id FROM item"))
          .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("25P02"));

      // the driver reports the COMMIT of a failed block as 25P02; either way nothing of the block may be kept
      try {
        connection.commit();
      } catch (final SQLException e) {
        assertThat(e.getSQLState()).isEqualTo("25P02");
      }
      // the connection that failed is usable again
      assertThat(rows(connection, "SELECT id FROM item")).isEmpty();
      try (final Connection other = connect()) {
        assertThat(rows(other, "SELECT id FROM item")).isEmpty();
      }
    }
  }

  private Connection connect() throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("socketTimeout", "60");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  private static void run(final Connection connection, final String statement) throws SQLException {
    try (final Statement jdbc = connection.createStatement()) {
      jdbc.execute(statement);
    }
  }

  private static List<String> rows(final Connection connection, final String query) throws SQLException {
    final List<String> rows = new ArrayList<>();
    try (final Statement jdbc = connection.createStatement(); final ResultSet resultSet = jdbc.executeQuery(query)) {
      final int columns = resultSet.getMetaData().getColumnCount();
      while (resultSet.next()) {
        final StringBuilder row = new StringBuilder(resultSet.getString(1));
        for (int i = 2; i <= columns; i++)
          row.append('|').append(resultSet.getString(i));
        rows.add(row.toString());
      }
    }
    return rows;
  }
}
