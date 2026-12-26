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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** The statistics views that benchmark and monitoring programs read (fork issue #946), with the columns of PostgreSQL 18. */
class PostgreSQLStatisticsViewWireTest extends PostgresWireProtocolTestBase {

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Test
  void eachViewAnswersWithTheColumnsOfPostgreSql() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE p (id int PRIMARY KEY)");
      statement.execute("INSERT INTO p VALUES (1), (2)");

      // the number of columns of each view on PostgreSQL 18, and one row for the server, the database, the table, or the index
      for (final String[] view : new String[][] { { "pg_stat_archiver", "7" }, { "pg_stat_bgwriter", "4" },
          { "pg_stat_database", "30" }, { "pg_stat_database_conflicts", "8" }, { "pg_stat_user_tables", "30" },
          { "pg_statio_user_tables", "11" }, { "pg_stat_user_indexes", "9" }, { "pg_statio_user_indexes", "7" } })
        try (final ResultSet result = statement.executeQuery("SELECT * FROM " + view[0])) {
          assertThat(result.getMetaData().getColumnCount()).as(view[0]).isEqualTo(Integer.parseInt(view[1]));
          assertThat(result.next()).as(view[0]).isTrue();
        }

      assertThat(rows(statement, "SELECT schemaname, relname, n_live_tup, seq_scan, last_analyze FROM pg_stat_user_tables"
          + " WHERE relname = 'p'"))
          .containsExactly("public p 2 null null");
      assertThat(rows(statement, "SELECT relname, indexrelname, idx_scan FROM pg_stat_user_indexes"
          + " WHERE relname = 'p'"))
          .containsExactly("p p_pkey null");
      assertThat(rows(statement, "SELECT s.relname, c.relkind FROM pg_statio_user_indexes s JOIN pg_class c ON c.oid ="
          + " s.indexrelid WHERE s.relname = 'p'")).containsExactly("p i");
      try (final ResultSet result = statement.executeQuery("SELECT n_live_tup, last_vacuum, total_vacuum_time, relname"
          + " FROM pg_stat_user_tables WHERE relname = 'p'")) {
        assertThat(result.next()).isTrue();
        final ResultSetMetaData columns = result.getMetaData();
        assertThat(List.of(columns.getColumnTypeName(1), columns.getColumnTypeName(2), columns.getColumnTypeName(3)))
            .containsExactly("int8", "timestamptz", "float8");
      }
    }
  }

  /** A view read only through a sub-select of a SELECT that has no FROM (fork issue #985). The answers are those of PostgreSQL 18. */
  @Test
  void aViewIsReadThroughASubSelectWithoutFrom() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE s (id int PRIMARY KEY)");
      statement.execute("INSERT INTO s VALUES (1), (2)");

      assertThat(rows(statement, "SELECT (SELECT count(*) FROM pg_stat_user_tables WHERE relname = 's') AS a,"
          + " (SELECT n_live_tup FROM pg_catalog.pg_stat_user_tables WHERE relname = 's') AS b")).containsExactly("1 2");
      assertThat(rows(statement, "SELECT EXISTS (SELECT 1 FROM pg_stat_user_indexes WHERE relname = 'none') AS e,"
          + " 1 IN (SELECT 1 FROM pg_stat_database) AS i")).containsExactly("f t");
    }
  }

  private static List<String> rows(final Statement statement, final String query) throws SQLException {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = statement.executeQuery(query)) {
      while (result.next()) {
        final StringBuilder row = new StringBuilder(result.getString(1));
        for (int i = 2; i <= result.getMetaData().getColumnCount(); i++)
          row.append(' ').append(result.getString(i));
        rows.add(row.toString());
      }
    }
    return rows;
  }
}
