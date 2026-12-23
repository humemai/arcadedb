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
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code inet_server_addr()}: the address of the server on the connection, written as PostgreSQL 18 writes the {@code inet} of
 * one host (fork issue #242).
 */
class PostgreSQLInetServerAddrTest extends PostgreSQLSideBySideTestBase {
  @Test
  void inetServerAddrAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        same(postgres, arcade, "SELECT inet_server_addr() IS NULL AS a, inet_server_addr() = inet_server_addr() AS b");
        // the server in its container has an address of its own, so only the form of the text is the same there
        assertThat(address(postgres)).matches("[0-9a-f.:]+");
        assertThat(address(arcade)).isIn("127.0.0.1", "::1");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static String address(final Connection connection) throws Exception {
    try (final Statement statement = connection.createStatement();
        final ResultSet rows = statement.executeQuery("SELECT inet_server_addr()")) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }
}
