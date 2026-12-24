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
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The type that the client declares for a bound parameter reaches the {@code postgresql} language (fork issue #502): pgjdbc
 * declares {@code setString} as {@code varchar}, so {@code SELECT ? AS v} answers a {@code varchar} column, as PostgreSQL 18
 * does; a parameter that is cast to {@code text} answers {@code text}, and one the client declared no type for ({@code
 * stringtype=unspecified}) is {@code unknown}, which PostgreSQL announces as {@code text}.
 */
class PostgresDeclaredParameterTypeIT extends PostgresWireProtocolTestBase {

  @Test
  void aBoundStringKeepsTheTypeTheClientDeclared() throws Exception {
    try (final Connection connection = open("")) {
      assertThat(typeOf(connection, "SELECT ? AS v")).isEqualTo("varchar:x");
      assertThat(typeOf(connection, "SELECT ?::text AS v")).isEqualTo("text:x");
      assertThat(typeOf(connection, "SELECT ? || 'y' AS v")).isEqualTo("text:xy");
    }
    try (final Connection connection = open("&stringtype=unspecified")) {
      assertThat(typeOf(connection, "SELECT ? AS v")).isEqualTo("text:x");
    }
  }

  @Test
  void aVarcharParameterStillComparesAndConcatenatesAsText() throws Exception {
    try (final Connection connection = open("")) {
      try (final PreparedStatement statement = connection.prepareStatement("SELECT ? = 'x' AS same, upper(?) AS u")) {
        statement.setString(1, "x");
        statement.setString(2, "ab");
        try (final ResultSet rows = statement.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getBoolean(1)).isTrue();
          assertThat(rows.getString(2)).isEqualTo("AB");
        }
      }
    }
  }

  private static String typeOf(final Connection connection, final String query) throws Exception {
    try (final PreparedStatement statement = connection.prepareStatement(query)) {
      statement.setString(1, "x");
      try (final ResultSet rows = statement.executeQuery()) {
        assertThat(rows.next()).isTrue();
        return rows.getMetaData().getColumnTypeName(1) + ":" + rows.getString(1);
      }
    }
  }

  private Connection open(final String urlParameters) throws Exception {
    Class.forName("org.postgresql.Driver");
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl() + (urlParameters.isEmpty() ? "" : "?" + urlParameters.substring(1)),
        properties);
  }
}
