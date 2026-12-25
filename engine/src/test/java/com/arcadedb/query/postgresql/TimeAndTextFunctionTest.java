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
package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.exception.ArcadeDBException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code date_trunc}, {@code to_timestamp}, {@code split_part}, {@code lpad}, {@code rpad}, {@code starts_with},
 * {@code translate}, {@code ascii}, {@code chr}, and {@code md5} (fork issue #242). Every expected value and SQLSTATE is the
 * answer of PostgreSQL 18.
 */
class TimeAndTextFunctionTest extends TestHelper {
  @AfterEach
  void forgetTheZone() {
    SessionTimeZone.clear();
  }

  /** The one row of a query, each value as the text of its cast to {@code text}. */
  private List<String> row(final String statement) {
    try (final ResultSet rows = database.query("postgresql", statement)) {
      final Result row = rows.next();
      final List<String> values = new ArrayList<>();
      for (final String name : row.getPropertyNames())
        values.add(String.valueOf((Object) row.getProperty(name)));
      return values;
    }
  }

  private String sqlState(final String statement) {
    try {
      row(statement);
    } catch (final ArcadeDBException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause())
        if (cause instanceof com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException error)
          return error.getSqlState();
      throw e;
    }
    return "no error";
  }

  private String trunc(final String field, final String value) {
    return row("SELECT CAST(date_trunc('" + field + "', " + value + ") AS text) AS t").getFirst();
  }

  @Test
  void dateTruncOfATimestamp() {
    final String[][] expected = {
        { "microseconds", "2026-02-10 11:30:45.123456" }, { "milliseconds", "2026-02-10 11:30:45.123" },
        { "second", "2026-02-10 11:30:45" }, { "minute", "2026-02-10 11:30:00" }, { "hour", "2026-02-10 11:00:00" },
        { "day", "2026-02-10 00:00:00" }, { "week", "2026-02-09 00:00:00" }, { "month", "2026-02-01 00:00:00" },
        { "quarter", "2026-01-01 00:00:00" }, { "year", "2026-01-01 00:00:00" }, { "decade", "2020-01-01 00:00:00" },
        { "century", "2001-01-01 00:00:00" }, { "millennium", "2001-01-01 00:00:00" }, { "mons", "2026-02-01 00:00:00" } };
    for (final String[] one : expected)
      assertThat(trunc(one[0], "timestamp '2026-02-10 11:30:45.123456'")).as(one[0]).isEqualTo(one[1]);
    assertThat(row("SELECT date_trunc('month', CAST(NULL AS timestamp)) AS t")).containsExactly("null");
  }

  @Test
  void dateTruncInTheZoneOfTheSession() {
    SessionTimeZone.set("Europe/Berlin");
    // the day starts at the offset of its start; an hour keeps the offset of the value, so the repeated hour stays apart
    assertThat(trunc("day", "timestamptz '2026-03-29 12:00:00+00'")).isEqualTo("2026-03-29 00:00:00+01");
    assertThat(trunc("hour", "timestamptz '2026-10-25 00:30:00+00'")).isEqualTo("2026-10-25 02:00:00+02");
    assertThat(trunc("hour", "timestamptz '2026-10-25 01:30:00+00'")).isEqualTo("2026-10-25 02:00:00+01");
    assertThat(trunc("month", "date '2026-02-10'")).isEqualTo("2026-02-01 00:00:00+01");
  }

  @Test
  void dateTruncRefusals() {
    assertThat(sqlState("SELECT date_trunc('dow', timestamp '2026-02-10 00:00:00')")).isEqualTo("22023");
    assertThat(sqlState("SELECT date_trunc('foo', timestamp '2026-02-10 00:00:00')")).isEqualTo("22023");
    assertThat(sqlState("SELECT date_trunc('timezone', timestamptz '2026-02-10 00:00:00+00')")).isEqualTo("0A000");
    assertThat(sqlState("SELECT date_trunc('day', '2026-02-10 23:59:00')")).isEqualTo("42725");
  }

  @Test
  void toTimestamp() {
    assertThat(row("SELECT CAST(to_timestamp(1767225600) AS text) AS a, CAST(to_timestamp(1.5) AS text) AS b,"
        + " CAST(to_timestamp(-1) AS text) AS c"))
        .containsExactly("2026-01-01 00:00:00+00", "1970-01-01 00:00:01.5+00", "1969-12-31 23:59:59+00");
    assertThat(sqlState("SELECT to_timestamp(CAST('NaN' AS float8))")).isEqualTo("22008");
  }

  @Test
  void textFunctions() {
    assertThat(row("SELECT split_part('a,b,c', ',', 2) AS a, split_part('a,b,c', ',', -1) AS b, split_part('a,b,c', ',', 9) AS c,"
        + " split_part('abc', '', 1) AS d, split_part('abc', '', 2) AS e, split_part('', ',', 1) AS f,"
        + " split_part('a,,', ',', -2) AS g")).containsExactly("b", "c", "", "abc", "", "", "");
    assertThat(row("SELECT lpad('7', 5, '0') AS a, rpad('ab', 6, 'xy') AS b, lpad('abcdef', 3) AS c, rpad('abc', -1) AS d,"
        + " lpad('ab', 5) AS e, lpad('ab', 5, '') AS f, lpad('é', 3, 'ü😀') AS g"))
        .containsExactly("00007", "abxyxy", "abc", "", "   ab", "ab", "ü😀é");
    assertThat(row("SELECT starts_with('lives', 'li') AS a, starts_with('lives', '') AS b,"
        + " translate('hello', 'el', 'ip') AS c, translate('12345', '143', 'ax') AS d")).containsExactly("true", "true", "hippo", "a2x5");
    assertThat(row("SELECT ascii('A') AS a, ascii('') AS b, ascii('😀') AS c, chr(65) AS d, chr(128512) AS e"))
        .containsExactly("65", "0", "128512", "A", "😀");
    assertThat(row("SELECT md5('abc') AS a, md5(CAST('\\x00ff' AS bytea)) AS b, md5('') AS c")).containsExactly(
        "900150983cd24fb0d6963f7d28e17f72", "d07d34efac6328007ad67c7e0a985e00", "d41d8cd98f00b204e9800998ecf8427e");
  }

  @Test
  void textFunctionRefusals() {
    assertThat(sqlState("SELECT split_part('a', ',', 0)")).isEqualTo("22023");
    assertThat(sqlState("SELECT chr(0)")).isEqualTo("54000");
    assertThat(sqlState("SELECT chr(-1)")).isEqualTo("22023");
    assertThat(sqlState("SELECT chr(55296)")).isEqualTo("54000");
    assertThat(sqlState("SELECT chr(1114112)")).isEqualTo("54000");
  }

  /** Fork issue #557: SQLSTATEs of PostgreSQL 18.7 for a stride that is no stride, and for an hour on the 12-hour clock. */
  @Test
  void dateBinStrideAndTwelveHourClockSqlStates() {
    for (final String type : new String[] { "timestamp", "timestamptz" }) {
      assertThat(sqlState("SELECT date_bin('0 days'::interval, '2024-02-01'::" + type + ", '2024-01-01'::" + type + ")"))
          .as(type + " zero stride").isEqualTo("22008");
      assertThat(sqlState("SELECT date_bin('-2 days'::interval, '2024-02-01'::" + type + ", '2024-01-01'::" + type + ")"))
          .as(type + " negative stride").isEqualTo("22008");
      assertThat(sqlState("SELECT date_bin('200000000 days'::interval, '2024-02-01'::" + type + ", '2024-01-01'::" + type + ")"))
          .as(type + " stride that overflows").isEqualTo("22008");
      assertThat(sqlState("SELECT date_bin('1 month'::interval, '2024-02-01'::" + type + ", '2024-01-01'::" + type + ")"))
          .as(type + " month stride").isEqualTo("0A000");
    }
    assertThat(sqlState("SELECT to_timestamp('2016-06-13 15:50:55', 'YYYY-MM-DD HH:MI:SS')")).isEqualTo("22007");
  }
}
