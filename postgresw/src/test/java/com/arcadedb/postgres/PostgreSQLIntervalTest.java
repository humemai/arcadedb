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
import org.postgresql.util.PGInterval;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code interval} column of the {@code postgresql} language against PostgreSQL 18 (fork issue #481, step 3 of 4), over JDBC
 * in text and in binary: a column, its default, the order of its values (a month is 30 days, so {@code '25 hours'} and
 * {@code '1 day 1 hour'} are equal and each prints as written), grouping, {@code min} and {@code max}, a bound interval, and the
 * errors of the input function. A key and an index over such a column are {@code 0A000} here and work in PostgreSQL.
 */
class PostgreSQLIntervalTest extends PostgreSQLSideBySideTestBase {
  @Test
  void intervalAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE s (id int PRIMARY KEY, ttl interval NOT NULL, k interval DEFAULT '1 day')");
        both(postgres, arcade, "INSERT INTO s VALUES (1, '25 hours', '1 mon'), (2, '1 day 1 hour', '30 days'), (3, '-1 days +02:00:00', NULL),"
            + " (4, '1 year 2 mons 3 days 04:05:06.789', DEFAULT), (5, '-1 mon +5 days', '1 day'), (6, '0', '24 hours'),"
            + " (7, '1 day -2 hours', NULL)");
        both(postgres, arcade, "UPDATE s SET ttl = '2 weeks' WHERE id = 7");
        for (final String query : List.of("SELECT * FROM s ORDER BY id", "SELECT id FROM s ORDER BY ttl, id",
            "SELECT id FROM s ORDER BY k DESC NULLS LAST, id", "SELECT id FROM s WHERE ttl = '1 day 1 hour' ORDER BY id",
            "SELECT id FROM s WHERE ttl < '30 days' ORDER BY id", "SELECT id FROM s WHERE k = interval '1 mon' ORDER BY id",
            "SELECT count(*), k IS NULL FROM s GROUP BY k IS NULL ORDER BY 2", "SELECT count(*) FROM (SELECT k FROM s GROUP BY k) g",
            "SELECT count(DISTINCT k) FROM s", "SELECT max(ttl), min(ttl) FROM s",
            "SELECT ttl::text, k::text FROM s ORDER BY id", "SELECT pg_typeof(ttl)::text, to_jsonb(s)::text FROM s WHERE id = 1",
            "SELECT '25 hours'::interval = '1 day 1 hour', '1 mon'::interval = '30 days', '1 mon'::interval::text",
            "SELECT '-1 mon -1 day -01:00:00'::interval, '1 day -02:00:00'::interval, '-02:00:00'::interval",
            "SELECT data_type, udt_name, datetime_precision FROM information_schema.columns WHERE table_name = 's'"
                + " AND column_name = 'ttl'"))
          sameValues(postgres, arcade, query);
        same(postgres, arcade, "SELECT ttl, k FROM s ORDER BY id");

        // a bound interval, read back, in text and in binary
        for (final String parameters : List.of("", "?prepareThreshold=-1")) {
          try (final Connection first = postgres(container, parameters); final Connection second = arcade(parameters)) {
            for (int run = 0; run < 3; run++)
              compare("a bound interval " + parameters, bound(first), bound(second));
          }
        }

        for (final String[] error : new String[][] { { "SELECT 'abc'::interval", "22007" }, { "SELECT ''::interval", "22007" },
            { "INSERT INTO s VALUES (9, 'bad', NULL)", "22007" }, { "INSERT INTO s VALUES (10, 5, NULL)", "42804" },
            { "SELECT * FROM s WHERE ttl = 'x'::text", "42883" }, { "SELECT ttl::int FROM s", "42846" },
            { "SELECT ttl = 86400 FROM s", "42883" } })
          sameError(postgres, arcade, error[0], error[1]);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static String bound(final Connection connection) throws SQLException {
    final StringBuilder out = new StringBuilder();
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM s WHERE ttl = ? ORDER BY id")) {
      statement.setObject(1, new PGInterval("1 day 1 hour"));
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          out.append(rows.getInt(1)).append(';');
      }
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT ?::interval AS i")) {
      statement.setObject(1, new PGInterval("1 mon 2 days 03:04:05.5"));
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          out.append(rows.getObject(1)).append(';');
      }
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM s WHERE ttl > ? ORDER BY id")) {
      statement.setObject(1, new PGInterval("30 days"));
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          out.append(rows.getInt(1)).append(';');
      }
    }
    return out.toString();
  }
}
