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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** Statements that Rails sends over the wire (fork issues #1002 and #1004), in the simple and the extended protocol. */
class PostgresOrmStatementsIT extends PostgresWireProtocolTestBase {
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aCommentInASessionStatementIsNoWordOfIt(final String mode) throws Exception {
    try (final Connection connection = open(mode); final Statement statement = connection.createStatement()) {
      for (final String set : new String[] { "SET application_name TO 'a' /*application='App'*/",
          "SET application_name = 'b' -- c", "/*a*/ SET /* b /* nested */ */ application_name TO 'c'",
          "-- first\nSET application_name TO '-- kept /* too */'" }) {
        statement.execute(set);
      }
      assertThat(shown(statement, "SHOW application_name /*a*/")).isEqualTo("-- kept /* too */");
      statement.execute("DEALLOCATE ALL /*application='App'*/");
      statement.execute("/*a*/ DISCARD PLANS -- c");
      statement.execute("RESET application_name -- c");
      assertThat(shown(statement, "/*a*/ SHOW application_name")).isNotEqualTo("-- kept /* too */");
    }
  }

  private Connection open(final String mode) throws Exception {
    Class.forName("org.postgresql.Driver");
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    if ("simple".equals(mode))
      properties.setProperty("preferQueryMode", "simple");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  private static String shown(final Statement statement, final String sql) throws Exception {
    try (final ResultSet rows = statement.executeQuery(sql)) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }
}
