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
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An {@code INSERT} from any query and a {@code WITH} in front of a write over the protocol, against PostgreSQL 18 (fork issue
 * #719): the counts of the command tag and the columns that {@code Describe} gives. The driver reports a count for any tag, so the
 * words of the tag are checked in {@code PostgresCommandTagTest}.
 */
class PostgreSQLInsertSourceWireTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> WRITES = List.of(//
      "INSERT INTO t SELECT 1 UNION ALL SELECT 2", //
      "INSERT INTO t WITH w AS (SELECT 3 AS a) SELECT a FROM w", //
      "INSERT INTO t (SELECT 4 EXCEPT SELECT 5)", //
      "WITH w AS (SELECT 6 AS a) INSERT INTO t SELECT a FROM w", //
      "/* note */ WITH w (x) AS (SELECT ') select' AS a) INSERT INTO t SELECT length(x) FROM w", //
      "WITH v AS (SELECT 1 AS a), w AS (SELECT a FROM v) UPDATE t SET a = a WHERE a IN (SELECT a FROM w)", //
      "WITH w AS (SELECT 2 AS a) DELETE FROM t WHERE a IN (SELECT a FROM w)", //
      "WITH w AS (SELECT 9 AS a) MERGE INTO t USING w ON t.a = w.a WHEN NOT MATCHED THEN INSERT VALUES (w.a)", //
      "WITH w AS (DELETE FROM t WHERE a = 9 RETURNING a) INSERT INTO u SELECT a FROM w", //
      "WITH/* note */w AS (SELECT 20 AS a) INSERT INTO t SELECT a FROM w", //
      "WITH\"w\" AS (SELECT 21 AS a) INSERT INTO t SELECT a FROM \"w\"");

  private static final String RETURNING = "INSERT INTO t (a) SELECT ? UNION SELECT 8 ORDER BY 1 RETURNING a AS x";

  @Test
  void theTagAndTheDescriptionAreThoseOfPostgreSQL() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : List.of("CREATE TABLE t (a int)", "CREATE TABLE u (a int)"))
          both(postgres, arcade, statement);
        // by the extended protocol, then by the simple one
        for (final String statement : WRITES)
          compare(statement, count(postgres, statement), count(arcade, statement));
        try (final Connection simplePostgres = postgres(container, "?preferQueryMode=simple");
            final Connection simpleArcade = arcade("?preferQueryMode=simple")) {
          for (final String statement : WRITES)
            compare("simple: " + statement, count(simplePostgres, statement), count(simpleArcade, statement));
        }
        compare(RETURNING, described(postgres), described(arcade));
        sameValues(postgres, arcade, "SELECT a FROM t ORDER BY a");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static String count(final Connection connection, final String statement) {
    try (final Statement run = connection.createStatement()) {
      return "count " + run.executeUpdate(statement);
    } catch (final SQLException e) {
      return e.getSQLState();
    }
  }

  private static String described(final Connection connection) throws SQLException {
    try (final PreparedStatement statement = connection.prepareStatement(RETURNING)) {
      final ResultSetMetaData columns = statement.getMetaData();
      return columns.getColumnCount() + " " + columns.getColumnLabel(1) + " " + columns.getColumnTypeName(1);
    }
  }
}
