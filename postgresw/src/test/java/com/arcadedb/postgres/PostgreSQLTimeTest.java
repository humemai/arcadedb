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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code time} type of the {@code postgresql} language against PostgreSQL 18 (fork issue #481, step 2 of 4), over JDBC in
 * text and in binary: a column, its default, the order of its values, {@code LOCALTIME}, a bound {@link LocalTime}, and the
 * errors of the input function.
 */
class PostgreSQLTimeTest extends PostgreSQLSideBySideTestBase {
  @Test
  void timeAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE shop (id int PRIMARY KEY, opens time NOT NULL, closes time DEFAULT '18:00')");
        both(postgres, arcade, "CREATE INDEX shop_opens ON shop (opens)");
        for (final String write : List.of(
            "INSERT INTO shop VALUES (1, '09:00', '17:30:00.5'), (2, '7:05', DEFAULT), (3, '12:00:00.123456789', NULL),"
                + " (4, '1:02 PM', '23:59:59.999999')",
            "UPDATE shop SET opens = '08:30' WHERE id = 3"))
          both(postgres, arcade, write);
        for (final String query : List.of("SELECT * FROM shop ORDER BY opens", "SELECT id FROM shop ORDER BY closes DESC NULLS LAST",
            "SELECT id FROM shop WHERE opens < '10:00' AND opens >= time '07:05' ORDER BY id",
            "SELECT id FROM shop WHERE opens = '09:00:00' ", "SELECT max(opens), min(closes) FROM shop",
            "SELECT opens, count(*) FROM shop GROUP BY opens ORDER BY opens", "SELECT opens::text, closes::text FROM shop ORDER BY id",
            "SELECT '12:30:00.123456'::time(3), '12:30:00.5'::time(0), '2026-03-09 10:11:12.5'::timestamp::time",
            "SELECT '12:30'::time, pg_typeof('12:30'::time)::text, to_jsonb('12:30:00.5'::time)::text",
            "SELECT data_type, udt_name, datetime_precision FROM information_schema.columns WHERE table_name = 'shop'"
                + " ORDER BY ordinal_position"))
          sameValues(postgres, arcade, query);
        same(postgres, arcade, "SELECT opens FROM shop WHERE id = 1");

        // the clock: one value for the statement, of the type time
        sameValues(postgres, arcade, "SELECT pg_typeof(localtime)::text, localtime = localtime(6), 'now'::time = localtime");

        // a bound time, read back, in text and in binary
        for (final String parameters : List.of("", "?prepareThreshold=-1")) {
          try (final Connection first = postgres(container, parameters); final Connection second = arcade(parameters)) {
            for (int run = 0; run < 3; run++)
              compare("a bound time " + parameters, bound(first), bound(second));
          }
        }

        for (final String[] error : new String[][] { { "SELECT '25:00'::time", "22008" }, { "SELECT '12:60'::time", "22008" },
            { "SELECT 'abc'::time", "22007" }, { "INSERT INTO shop VALUES (9, 'noon', NULL)", "22007" },
            { "SELECT * FROM shop WHERE opens = id::text", "42883" }, { "SELECT opens::int FROM shop", "42846" },
            { "SELECT opens::timestamp FROM shop", "42846" }, { "SELECT opens + 1 FROM shop", "42883" },
            { "INSERT INTO shop VALUES (10, 12, NULL)", "42804" } })
          sameError(postgres, arcade, error[0], error[1]);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static String bound(final Connection connection) throws SQLException {
    final StringBuilder out = new StringBuilder();
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM shop WHERE opens = ? ORDER BY id")) {
      statement.setObject(1, LocalTime.of(9, 0));
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          out.append(rows.getInt(1)).append(';');
      }
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT ?::time AS t")) {
      statement.setObject(1, LocalTime.of(12, 30, 15, 123_456_000));
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          out.append(rows.getObject(1, LocalTime.class)).append(';');
      }
    }
    try (final PreparedStatement statement = connection.prepareStatement("SELECT id FROM shop WHERE opens < ? ORDER BY id")) {
      statement.setTime(1, Time.valueOf("10:00:00"));
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          out.append(rows.getInt(1)).append(';');
      }
    }
    return out.toString();
  }
}
