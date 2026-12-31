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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The types and values that catalog queries of a {@code postgresql} connection answer for {@code unnest}, {@code sum} and OIDs,
 * as PostgreSQL 18.7 answers them (fork issues #1067, #1068 and #1069).
 */
class PostgreSQLCatalogValueTypesTest extends PostgresWireProtocolTestBase {
  private static final String FROM = " FROM pg_namespace WHERE nspname = 'public'";

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  private Connection connect() throws SQLException {
    final Properties props = new Properties();
    props.setProperty("user", "root");
    props.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    props.setProperty("ssl", "false");
    props.setProperty("socketTimeout", "60");
    props.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), props);
  }

  /** The type of the one column, then the values of the rows. */
  private static List<String> typeAndValues(final Connection connection, final String sql) throws SQLException {
    try (final Statement statement = connection.createStatement(); final ResultSet resultSet = statement.executeQuery(sql)) {
      final List<String> answer = new ArrayList<>();
      answer.add(resultSet.getMetaData().getColumnTypeName(1));
      while (resultSet.next())
        answer.add(resultSet.getString(1));
      return answer;
    }
  }

  @Test
  void unnestIsAnnouncedWithTheElementTypeOfTheArray() throws Exception {
    try (final Connection connection = connect()) {
      assertThat(typeAndValues(connection, "SELECT unnest('{1,2}'::bigint[]) AS n" + FROM)).containsExactly("int8", "1", "2");
      assertThat(typeAndValues(connection, "SELECT unnest('{1,3000000000}'::bigint[]) AS n" + FROM))
          .containsExactly("int8", "1", "3000000000");
      assertThat(typeAndValues(connection, "SELECT unnest('{}'::bigint[]) AS n" + FROM)).containsExactly("int8");
      assertThat(typeAndValues(connection, "SELECT unnest('{NULL}'::bigint[]) AS n" + FROM)).containsExactly("int8", null);
      assertThat(typeAndValues(connection, "SELECT unnest('{1,2}'::smallint[]) AS n" + FROM)).containsExactly("int2", "1", "2");
      assertThat(typeAndValues(connection, "SELECT unnest('{1,2}'::int[]) AS n" + FROM)).containsExactly("int4", "1", "2");
    }
  }

  @Test
  void sumOfBigintIsNumericAndDoesNotOverflow() throws Exception {
    try (final Connection connection = connect()) {
      try (final Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE a (id bigserial PRIMARY KEY)");
      }
      assertThat(typeAndValues(connection, "SELECT sum(seqmax) FROM pg_sequence")).containsExactly("numeric", "9223372036854775807");
      try (final Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE b (id bigserial PRIMARY KEY)");
      }
      assertThat(typeAndValues(connection, "SELECT sum(seqmax) FROM pg_sequence")).containsExactly("numeric", "18446744073709551614");
      // a group that fits comes before the one that does not, in an expression whose type is read from the values
      assertThat(typeAndValues(connection, "SELECT sum(coalesce(seqmax, 0)) AS s FROM pg_sequence GROUP BY seqrelid = 0 ORDER BY 1"))
          .containsExactly("numeric", "18446744073709551614");
      // no row: the type of the column is the same
      assertThat(typeAndValues(connection, "SELECT sum(seqmax) FROM pg_sequence WHERE seqrelid = 0")).containsExactly("numeric",
          null);
      assertThat(typeAndValues(connection, "SELECT sum(seqtypid) FROM pg_sequence")).containsExactly("int8", "40");
    }
  }

  @Test
  void anOidIsUnsigned() throws Exception {
    try (final Connection connection = connect()) {
      for (final String[] check : new String[][] { //
          { "(-1)::regclass::text", "4294967295" }, //
          { "(-1)::regclass", "4294967295" }, //
          { "(-1)::int4::regclass::text", "4294967295" }, //
          { "(-2147483648)::regclass::text", "2147483648" }, //
          { "(-1)::regtype::text", "4294967295" }, //
          { "(-1)::regnamespace::text", "4294967295" }, //
          { "(-1)::oid::regclass::text", "4294967295" }, //
          { "(-1)::oid::text", "4294967295" }, //
          { "'-1'::oid::text", "4294967295" } })
        assertThat(typeAndValues(connection, "SELECT " + check[0] + " AS v" + FROM).get(1)).as(check[0]).isEqualTo(check[1]);
      assertThat(typeAndValues(connection, "SELECT (-1)::oid::text AS v" + FROM)).containsExactly("text", "4294967295");
      assertThat(typeAndValues(connection, "SELECT (-1)::oid AS v" + FROM)).containsExactly("oid", "4294967295");
    }
  }
}
