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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The age of a row and a number of days as an interval (fork issue #384): the difference of two timestamps is an
 * {@code interval}, a number times an interval is one, and an interval is a value a client reads, compares and takes
 * {@code extract} of. The answers are those of PostgreSQL 18, over the PostgreSQL protocol, in the text format and with every
 * statement prepared on the server.
 */
class PostgreSQLIntervalArithmeticTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE memories (id int PRIMARY KEY, content text, created_at timestamptz, seen timestamp)",
      "INSERT INTO memories VALUES (1, 'a', '2026-01-01 12:00:00+00', '2026-01-01 12:00:00'),"
          + " (2, 'b', '2025-12-31 23:59:59.5+00', '2026-03-01 00:00:00'), (3, 'c', NULL, NULL),"
          + " (4, 'd', '1990-06-15 08:30:00+00', '1990-06-15 08:30:00')");

  private static final List<String> QUERIES = List.of(
      // the statements of the issue, as an agent writes them
      "SELECT content FROM memories WHERE created_at > now() - 36500 * interval '1 day' ORDER BY id",
      "SELECT id, extract(epoch FROM (timestamptz '2026-04-01' - created_at)) / 86400 AS age_days FROM memories ORDER BY id",
      "SELECT id, now() - created_at > interval '0' AS past, current_date - created_at::date > 0 AS days FROM memories ORDER BY id",
      "SELECT id, timestamptz '2026-04-01' - created_at AS age, date '2026-04-01' - created_at::date AS days FROM memories"
          + " ORDER BY id",
      "SELECT now() - now() AS a",
      // the difference of two timestamps, of a timestamp and a date, and of two timestamps with time zone
      "SELECT id, seen - timestamp '2026-01-01' AS a, timestamp '2026-01-01' - seen AS b, seen - date '2026-01-01' AS c"
          + " FROM memories ORDER BY id",
      "SELECT timestamptz '2026-04-01' - timestamptz '2026-01-01 12:00' AS a,"
          + " timestamp '2026-01-01' - timestamp '2026-04-01 00:00:00.5' AS b,"
          + " timestamp '2026-01-01 10:00' - timestamp '2026-01-01 12:30' AS c,"
          + " timestamp '2026-01-02 10:00' - timestamp '2026-01-01 12:30' AS d",
      "SELECT date '2026-03-01' - timestamp '2026-01-01 06:00' AS a, timestamp '2026-03-01' - date '2026-01-01' AS b,"
          + " timestamptz '2026-03-01 00:00+02' - date '2026-01-01' AS c, timestamptz '2026-03-01' - timestamp '2026-01-01' AS d,"
          + " timestamp '2026-01-01' - '2025-12-31' AS e",
      // a number times an interval, and an interval divided by a number
      "SELECT 30 * interval '1 day' AS a, interval '1 day' * 30 AS b, 1.5 * interval '1 month' AS c, interval '1 day' * 0.3 AS d,"
          + " 2.5 * interval '1 year 1 month 1 day 01:00:01' AS e, -1 * interval '1 day 02:00' AS f,"
          + " interval '1 mon' * 0.0001 AS g, 0.1::float4 * interval '1 day' AS h, 3::int8 * interval '1 hour' AS i,"
          + " 2::int2 * interval '1 hour' AS j, interval '1 day' * 0 AS k",
      "SELECT interval '1 day' / 2 AS a, interval '1 mon' / 3 AS b, interval '1 year 1 day' / 7 AS c, interval '-1 day' / 1.5 AS d",
      "SELECT interval '1 day' + interval '1 hour' AS a, interval '1 day' - interval '1 mon' AS b, - interval '1 day 01:00' AS c,"
          + " (timestamp '2026-01-02' - timestamp '2026-01-01') + interval '1 hour' AS d",
      // the text of an interval, its signs among them
      "SELECT interval '1 year 2 months 3 days 04:05:06.789' AS a, interval '-1 day 02:00' AS b, interval '0' AS c,"
          + " interval '-1 year -2 mons +3 days' AS d, interval '-04:05:06' AS e, interval '1 day -00:00:01' AS f,"
          + " interval '100 hours' AS g, interval '0.000001 sec' AS h, interval '-1 mon' AS i, interval '1 day' AS j,"
          + " interval '2 days' AS k, (timestamp '2026-01-02' - timestamp '2026-01-01')::text AS l",
      // extract and date_part of an interval
      "SELECT extract(epoch FROM interval '1 day 12:00') AS a, extract(epoch FROM interval '1 year 1 month') AS b,"
          + " extract(epoch FROM interval '1.5 seconds') AS c, extract(day FROM interval '3 days 04:00') AS d,"
          + " extract(hour FROM interval '3 days 04:00') AS e, date_part('epoch', interval '1 day') AS f,"
          + " extract(minute FROM interval '-01:02:03') AS g, extract(second FROM interval '00:00:03.25') AS h,"
          + " extract(month FROM interval '14 months') AS i, extract(year FROM interval '-14 months') AS j",
      // intervals compared and sorted by their length, a month being 30 days and a day 24 hours
      "SELECT interval '1 day' = interval '24 hours' AS a, interval '1 mon' = interval '30 days' AS b,"
          + " interval '1 day' < interval '25 hours' AS c, interval '1 year' > interval '364 days' AS d,"
          + " timestamptz '2026-04-01' - timestamptz '2026-01-01' < interval '7 days' AS e, interval '1 day' < '25 hours' AS f",
      "SELECT id FROM memories WHERE timestamptz '2026-04-01' - created_at < interval '100 days' ORDER BY id",
      "SELECT id, timestamptz '2026-04-01' - created_at AS age FROM memories ORDER BY age DESC NULLS LAST, id");

  @Test
  void intervalsAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT interval '1 day' * interval '1 day'", "42883");
        sameError(postgres, arcade, "SELECT 'x'::text * interval '1 day'", "42883");
        sameError(postgres, arcade, "SELECT interval '1 day' * 1e10", "22008");
        sameError(postgres, arcade, "SELECT interval '1 day' / 0", "22012");
        sameError(postgres, arcade, "SELECT 2 / interval '1 day'", "42883");
      }
      try (final Connection postgres = postgres(server, "?prepareThreshold=-1");
          final Connection arcade = arcade("?prepareThreshold=-1")) {
        for (final String query : QUERIES)
          compare("prepared: " + query, answer(postgres, query, true), answer(arcade, query, true));
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
