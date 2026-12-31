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
 * {@code to_char} of an interval, and the pattern {@code TZ} in the time zones that a session can have, against PostgreSQL 18
 * (fork issue #242).
 */
class PostgreSQLToCharIntervalTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE f (id int PRIMARY KEY, at timestamp, atz timestamptz, d date)",
      "INSERT INTO f VALUES (1, '2026-01-05 10:00:00', '2026-01-05 10:00:00+00', '2026-01-05'),"
          + " (2, '2026-07-10 23:30:15', '2026-07-10 23:30:15+00', '2026-07-10'), (3, NULL, NULL, NULL),"
          + " (4, '2021-01-03 00:00:01', '2021-01-03 06:07:08+00', '2021-01-03')");

  /** Positive, negative, and mixed intervals, of more than a day of hours, and of whole years. */
  private static final List<String> INTERVALS = List.of("1 day 02:03:04.567891", "-1 day -02:03:04.5", "100 hours 5 minutes",
      "1 year 2 months 3 days", "-1 year -2 months -3 days", "13 months", "12 months", "-12 months", "0", "-13 hours", "-12 hours",
      "1234 years 5 months", "-1234 years", "-0.5 seconds", "25 hours", "2026 years 11 months 28 days", "5 days");

  /** Named zones with and without daylight saving time, with a numeric abbreviation, and of a quarter hour. */
  private static final List<String> ZONES = List.of("'UTC'", "'Europe/Amsterdam'", "'America/New_York'", "'America/Sao_Paulo'",
      "'Asia/Kathmandu'", "'Asia/Kolkata'", "'Australia/Sydney'", "'Etc/GMT+5'",
      // an offset, as an interval and as hours, and POSIX values, whose abbreviation is the text before the offset
      "INTERVAL '+05:30' HOUR TO MINUTE", "9", "-3.5", "'utc+3'", "'<+0545>-05:45'", "'+09:00'");

  @Test
  void toCharOfAnIntervalAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String interval : INTERVALS) {
          final String value = "interval '" + interval + "'";
          same(postgres, arcade, "SELECT to_char(" + value + ", 'HH24|HH12|HH|MI|SS|MS|US|FF1|FF3|FF6|SSSS') AS t,"
              + " to_char(" + value + ", 'DD|DDD|MM|YYYY|YYY|YY|Y|Y,YYY|CC|W|WW|Q|RM|rm|FMRM') AS d,"
              + " to_char(" + value + ", 'AM|pm|a.m.|FMHH24|HH24th|FMDDth|FMMM|FMMS|\"h\"HH24') AS e,"
              + " to_char(" + value + ", 'IW|IDDD|IYYY|IYY|IY|I|J') AS g");
        }
        same(postgres, arcade, "SELECT to_char(NULL::interval, 'HH24') AS a, to_char(interval '1 day', '') AS b,"
            + " to_char(timestamp '2026-01-01 10:00', '') AS c, to_char(date '2026-01-01', '') AS e,"
            + " to_char(timestamptz '2026-01-01 10:00+00', '') AS g");
        // FM leaves the digits of a fraction of a second as they are
        same(postgres, arcade, "SELECT to_char(timestamp '2026-01-05 10:00:00.005', 'FMMS|FMUS|FMFF3') AS a");
        // the patterns of a calendar date and of a time zone have no value for an interval
        for (final String pattern : List.of("Day", "DY", "D", "ID", "Month", "Mon", "AD", "B.C.", "TZ", "tz", "TZH", "TZM", "OF"))
          sameError(postgres, arcade, "SELECT to_char(interval '1 year 2 months 3 days 04:05:06', '" + pattern + "')", "22007");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  @Test
  void theTimeZonePatternAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String zone : ZONES) {
          both(postgres, arcade, "SET TIME ZONE " + zone);
          // a timestamp has no zone, a date is the timestamptz of its midnight
          same(postgres, arcade, "SELECT id, to_char(atz, 'YYYY-MM-DD HH24:MI TZ tz OF') AS a, to_char(d, 'TZ') AS b,"
              + " to_char(at, '[TZ][tz]') AS c FROM f ORDER BY id");
        }
        // an instant before the abbreviations of the zone of now: Amsterdam was NST then, at +01:19:32
        both(postgres, arcade, "SET TIME ZONE 'Europe/Amsterdam'");
        refused(arcade, "SELECT to_char(timestamptz '1930-07-05 10:00+00', 'TZ')", "OF");
        same(postgres, arcade, "SELECT to_char(timestamptz '1950-07-05 10:00+00', 'TZ') AS a");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
