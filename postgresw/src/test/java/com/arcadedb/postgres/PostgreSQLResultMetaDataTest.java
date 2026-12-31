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
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What pgjdbc reports of the columns of a result against PostgreSQL 18 (fork issue #425): the type name (a {@code bigserial}
 * column is {@code bigserial} to the driver), whether the column counts up by itself, the table and schema it comes from, and
 * whether it may be null. pgjdbc learns these from the table and the column number of the {@code RowDescription}, with one
 * catalog query, so the test fails as soon as the language answers one of them differently.
 */
class PostgreSQLResultMetaDataTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> TABLES = List.of(
      "CREATE TABLE t425 (id bigserial PRIMARY KEY, n serial, k int GENERATED ALWAYS AS IDENTITY, name text NOT NULL, note text,"
          + " amount numeric(10, 2))",
      "CREATE TABLE u425 (uid int PRIMARY KEY, t_id bigint)");

  private static final List<String> QUERIES = List.of(
      "SELECT id, n, k, name, note, amount FROM t425",
      "SELECT * FROM t425",
      "SELECT t.id AS the_id, name AS label FROM t425 t",
      "SELECT id + 1, count(*) FROM t425 GROUP BY id",
      "SELECT 1 AS one, 'x'::text AS two",
      "SELECT t.id, u.uid, u.t_id FROM t425 t JOIN u425 u ON u.t_id = t.id",
      "SELECT name FROM (SELECT id, name FROM t425) s",
      "WITH c AS (SELECT id, name FROM t425) SELECT name, id FROM c",
      "SELECT s.id, s.c FROM (SELECT id, count(*) AS c FROM t425 GROUP BY id) s",
      "SELECT id FROM t425 UNION ALL SELECT uid FROM u425",
      "INSERT INTO t425 (name) VALUES ('a') RETURNING id, name");

  @Test
  void theDriverReadsTheSameMetaDataOfAResult() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String table : TABLES)
          both(postgres, arcade, table);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        for (final String query : QUERIES)
          compare(query, describe(postgres, query), describe(arcade, query));
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static String describe(final Connection connection, final String query) {
    final StringBuilder out = new StringBuilder();
    try (final Statement statement = connection.createStatement()) {
      statement.execute(query);
      try (final ResultSet rows = statement.getResultSet()) {
        final ResultSetMetaData columns = rows.getMetaData();
        for (int i = 1; i <= columns.getColumnCount(); i++)
          out.append("    ").append(columns.getColumnLabel(i)).append(": type ").append(columns.getColumnTypeName(i))
              .append(", auto ").append(columns.isAutoIncrement(i)).append(", table ").append(columns.getTableName(i))
              .append(", schema ").append(columns.getSchemaName(i)).append(", nullable ").append(columns.isNullable(i))
              .append(", column ").append(columns.getColumnName(i)).append('\n');
      }
    } catch (final SQLException e) {
      out.append("    error ").append(e.getSQLState()).append(' ').append(e.getMessage()).append('\n');
    }
    return out.toString();
  }
}
