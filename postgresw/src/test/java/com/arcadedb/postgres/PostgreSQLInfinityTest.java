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
import org.postgresql.PGStatement;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code 'infinity'} and {@code '-infinity'} of {@code date}, {@code timestamp} and {@code timestamptz} of the {@code postgresql}
 * language against PostgreSQL 18 (fork issue #481, step 4 of 4), over JDBC in text and in binary: a column and its default, the
 * order of its values, a bound infinity read back and compared, and the errors of the input functions.
 */
class PostgreSQLInfinityTest extends PostgreSQLSideBySideTestBase {
  @Test
  void infinityAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE ev (id int PRIMARY KEY, d date DEFAULT 'infinity', ts timestamp DEFAULT '-infinity',"
            + " tz timestamptz DEFAULT 'infinity')");
        both(postgres, arcade, "INSERT INTO ev (id) VALUES (1)");
        both(postgres, arcade, "INSERT INTO ev VALUES (2, '2020-01-01', '2020-01-01 10:00', '2020-01-01 10:00+00')");
        both(postgres, arcade, "INSERT INTO ev VALUES (3, '-infinity', 'infinity', '-infinity'), (4, 'infinity', '2030-06-01 12:00:00.5',"
            + " '2030-06-01 12:00+00'), (5, NULL, NULL, NULL)");
        for (final String query : List.of("SELECT * FROM ev ORDER BY id", "SELECT id FROM ev ORDER BY d, id",
            "SELECT id FROM ev ORDER BY ts DESC NULLS LAST, id", "SELECT id FROM ev ORDER BY tz, id",
            "SELECT id FROM ev WHERE d = 'infinity' ORDER BY id", "SELECT id FROM ev WHERE ts > '-infinity' ORDER BY id",
            "SELECT id FROM ev WHERE isfinite(tz) ORDER BY id", "SELECT max(d), min(d), max(ts), min(ts), max(tz), min(tz) FROM ev",
            "SELECT count(*) FROM (SELECT d FROM ev GROUP BY d) g", "SELECT d::text, ts::text, tz::text FROM ev ORDER BY id", "SELECT array[d, 'infinity'::date] FROM ev WHERE id = 3", "SELECT array[ts, '-infinity'::timestamp] FROM ev WHERE id = 3",
            "SELECT 'infinity'::date, '-infinity'::timestamp, 'infinity'::timestamptz, 'epoch'::timestamptz",
            "SELECT 'infinity'::timestamp + interval '1 day', '-infinity'::date + 3, 'infinity'::timestamptz > now()",
            "SELECT date_part('year', 'infinity'::date)::text, date_part('month', 'infinity'::date) IS NULL",
            "SELECT to_jsonb(ev)::text FROM ev WHERE id = 3", "SELECT array[d, ts::date]::text FROM ev WHERE id = 3", "SELECT pg_typeof(d)::text, pg_typeof(tz)::text FROM ev WHERE id = 1"))
          sameValues(postgres, arcade, query);
        same(postgres, arcade, "SELECT d, ts, tz FROM ev ORDER BY id");

        // a bound infinity, read back and compared, in text and in binary
        for (final String parameters : List.of("", "?prepareThreshold=-1", "?binaryTransfer=true&prepareThreshold=1")) {
          try (final Connection first = postgres(container, parameters); final Connection second = arcade(parameters)) {
            for (int run = 0; run < 3; run++)
              compare("a bound infinity " + parameters, bound(first), bound(second));
          }
        }

        for (final String[] error : new String[][] { { "SELECT 'infinity'::date - '2020-01-01'::date", "22008" },
            { "SELECT 'infinity'::timestamp - 'infinity'::timestamp", "22008" }, { "SELECT 'inf'::timestamp", "22007" },
            { "SELECT 'infinity 1'::date", "22007" }, { "INSERT INTO ev VALUES (9, 'infinite', NULL, NULL)", "22007" } })
          sameError(postgres, arcade, error[0], error[1]);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static String bound(final Connection connection) throws SQLException {
    final StringBuilder out = new StringBuilder();
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM ev WHERE d = ? ORDER BY id")) {
      statement.setDate(1, new Date(PGStatement.DATE_POSITIVE_INFINITY));
      rows(statement, out);
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM ev WHERE ts = ? ORDER BY id")) {
      statement.setTimestamp(1, new Timestamp(PGStatement.DATE_NEGATIVE_INFINITY));
      rows(statement, out);
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM ev WHERE tz < ? ORDER BY id")) {
      statement.setTimestamp(1, new Timestamp(PGStatement.DATE_POSITIVE_INFINITY));
      rows(statement, out);
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT ?::date, ?::timestamp, ?::timestamptz")) {
      statement.setString(1, "-infinity");
      statement.setString(2, "infinity");
      statement.setString(3, "infinity");
      rows(statement, out);
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT d, ts, tz FROM ev WHERE id IN (3, 4) ORDER BY id")) {
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          out.append(rows.getString(1)).append(',').append(rows.getString(2)).append(',').append(rows.getString(3)).append(',')
              .append(rows.getDate(1).getTime() == PGStatement.DATE_POSITIVE_INFINITY).append(',')
              .append(rows.getTimestamp(2).getTime() == PGStatement.DATE_POSITIVE_INFINITY).append(',')
              .append(rows.getTimestamp(3).getTime() == PGStatement.DATE_NEGATIVE_INFINITY).append(';');
        }
      }
    }
    return out.toString();
  }

  private static void rows(final PreparedStatement statement, final StringBuilder out) throws SQLException {
    try (final ResultSet rows = statement.executeQuery()) {
      final int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        for (int column = 1; column <= columns; column++)
          out.append(rows.getString(column)).append(',');
        out.append(';');
      }
    }
  }
}
