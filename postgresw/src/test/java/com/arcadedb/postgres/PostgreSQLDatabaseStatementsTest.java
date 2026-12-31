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
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.security.ServerSecurity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    getServer(0).createDatabase("postgres", com.arcadedb.engine.ComponentFile.MODE.READ_WRITE);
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
