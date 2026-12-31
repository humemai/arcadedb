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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rows looked up by a {@code uuid}, a {@code date}, a {@code timestamp}, and a {@code timestamptz} with an index (fork issue #965): the
 * same random statements here and on PostgreSQL 18, in two time zones, with literals and with parameters.
 */
@Tag("slow")
class PostgreSQLUuidAndTimeKeysAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final List<String> TYPES = List.of("uuid", "date", "timestamp", "timestamptz");
  private static final int          ROWS  = 400;

  private static String value(final String type, final Random random) {
    if (type.equals("uuid"))
      return new UUID(random.nextInt(-2, 3) << 30, random.nextInt(-20, 20)).toString();
    if (random.nextInt(25) == 0)
      return random.nextBoolean() ? "infinity" : "-infinity";
    final LocalDateTime time = switch (random.nextInt(4)) {
      case 0 -> LocalDateTime.of(1, 1, 3, 0, 0).plusHours(random.nextInt(40));
      case 1 -> LocalDateTime.of(9999, 12, 28, 0, 0).plusHours(random.nextInt(40));
      case 2 -> LocalDateTime.of(1969, 12, 31, 0, 0).plusHours(random.nextInt(60)).plus(random.nextInt(3) - 1, ChronoUnit.MICROS);
      // around the hour that New York has twice
      default -> LocalDateTime.of(2026, 11, 1, 0, 0).plusMinutes(30L * random.nextInt(60)).plus(random.nextInt(3), ChronoUnit.MICROS);
    };
    return type.equals("date") ? time.toLocalDate().toString() : time.toString().replace('T', ' ');
  }

  private static String literal(final String type, final Random random) {
    final String value = value(type, random);
    return switch (random.nextInt(6)) {
      case 0 -> "'" + value.toUpperCase() + "'";
      case 1 -> "'" + value + "'::" + type;
      case 2 -> type.equals("uuid") ? "'{" + value.replace("-", "") + "}'" : "DATE '" + value.split(" ")[0] + "'";
      case 3 -> type.equals("uuid") ? "'" + value + "'" : "TIMESTAMP '" + value + "'";
      case 4 -> type.equals("uuid") ? "'" + value + "'" : "TIMESTAMPTZ '" + value + (value.contains("inf") || value.length() < 12 ? "'" : "+02'");
      default -> "'" + value + "'";
    };
  }

  private static List<String> steps() {
    final Random random = new Random(965);
    final List<String> steps = new ArrayList<>();
    for (final String type : TYPES) {
      final String t = "k_" + type;
      final List<String> rows = new ArrayList<>();
      for (int i = 0; i < ROWS; i++)
        rows.add("(" + i + ", " + i % 4 + ", " + (i % 9 == 0 ? "NULL" : "'" + value(type, random) + "'") + ", '" + value(type, random) + "')");
      steps.addAll(List.of("DROP TABLE IF EXISTS " + t, "CREATE TABLE " + t + " (id int PRIMARY KEY, g int, v " + type + ", w " + type + " NOT NULL)",
          "CREATE INDEX " + t + "_v ON " + t + " (v)", "INSERT INTO " + t + " VALUES " + String.join(", ", rows),
          "CREATE INDEX " + t + "_g ON " + t + " (g, w)",
          "CREATE TABLE u_" + type + " (v " + type + " PRIMARY KEY, n int)"));
      for (int i = 0; i < 60; i++) {
        if (i % 10 == 0)
          steps.add("SET TIME ZONE '" + (i % 20 == 0 ? "America/New_York" : "UTC") + "'");
        if (i == 30)
          steps.addAll(List.of("BEGIN", "UPDATE " + t + " SET v = w WHERE id % 7 = 3", "DELETE FROM " + t + " WHERE id % 11 = 5",
              "INSERT INTO " + t + " SELECT id + 1000, g, w, w FROM " + t + " WHERE id < 50"));
        final String a = literal(type, random);
        final String b = literal(type, random);
        final String c = "'" + value(type, random) + "'";
        for (final String condition : List.of("v = " + a, "v IN (" + a + ", " + b + ", " + c + ")", "v = " + a + " OR v = " + b, "g = 1 AND w = " + a,
            "v = ANY (ARRAY[" + c + "::" + type + ", " + c + "])", "v = (SELECT " + c + "::" + type + ")", "v IN (SELECT w FROM " + t + " WHERE id < 4)",
            "v >= " + a + " AND v < " + b, "v BETWEEN " + a + " AND " + b, "v > " + a, "v <= " + a, "g = 2 AND w >= " + a, "g = 2 AND w < " + b))
          steps.add("SELECT id, v FROM " + t + " WHERE " + condition + " ORDER BY id");
        steps.add("SELECT w FROM " + t + " WHERE g = " + i % 4 + " ORDER BY w LIMIT 9");
        steps.add("SELECT w FROM " + t + " WHERE g = " + i % 4 + " AND w > " + a + " ORDER BY w LIMIT 4");
        steps.add("SELECT a.id, b.id FROM (SELECT * FROM " + t + " WHERE id < 9) a LEFT JOIN " + t + " b ON b.v = a.w ORDER BY 1, 2");
        steps.add("INSERT INTO u_" + type + " VALUES (" + c + ", 1) ON CONFLICT (v) DO UPDATE SET n = u_" + type + ".n + 1");
        steps.add("UPDATE u_" + type + " SET n = n + 10 WHERE v = " + c);
        steps.add("DELETE FROM u_" + type + " WHERE v = " + a);
      }
      steps.add("SELECT * FROM u_" + type + " ORDER BY v");
      steps.add("ROLLBACK");
      steps.add("SELECT * FROM u_" + type + " ORDER BY v");
      // an error ends a transaction, so these come last
      for (final String bad : List.of("v = 'abc'", "v IN ('abc', NULL)", "v = 5", "v = ANY ('{abc}')", "v > 'abc'"))
        steps.add("SELECT id FROM " + t + " WHERE " + bad);
    }
    return steps;
  }

  @Test
  void everyStatementAnswersAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> {
      final List<String> steps = steps();
      final List<String> expected;
      final List<String> actual;
      try (final Connection one = postgres.connect(false); final Connection two = arcade.connect(false)) {
        expected = answers(one, steps);
        actual = answers(two, steps);
        expected.addAll(prepared(one));
        actual.addAll(prepared(two));
        expected.addAll(inEachTimeZone(one));
        actual.addAll(inEachTimeZone(two));
        usesTheIndex(two);
      }
      // only what differs: the lists are long
      assertThat(actual).hasSameSizeAs(expected);
      assertThat(IntStream.range(0, expected.size()).filter(i -> !expected.get(i).equals(actual.get(i)))
          .mapToObj(i -> "PostgreSQL: " + expected.get(i) + "\nhere: " + actual.get(i)).toList()).isEmpty();
      assertThat(expected.stream().filter(answer -> answer.contains("-> rows [") && !answer.endsWith("[]")).count()).isGreaterThan(2_000);
    });
  }

  /** The values as a driver sends them: some with a type, some without. */
  private static List<String> prepared(final Connection connection) throws SQLException {
    final List<String> answers = new ArrayList<>();
    final Random random = new Random(9650);
    for (final String type : TYPES)
      for (int i = 0; i < 30; i++) {
        final String value = value(type, random);
        final List<Object> forms = new ArrayList<>();
        if (type.equals("uuid"))
          forms.add(UUID.fromString(value));
        else if (type.equals("date") && !value.contains("inf"))
          forms.addAll(List.of(LocalDate.parse(value), LocalDate.parse(value).atStartOfDay()));
        else if (!value.contains("inf")) {
          final LocalDateTime time = LocalDateTime.parse(value.replace(' ', 'T'));
          forms.addAll(List.of(time, OffsetDateTime.parse(value.replace(' ', 'T') + "Z"), Timestamp.valueOf(time)));
        }
        for (final Object form : forms)
          for (final String condition : List.of("v = ?", "v IN (?)", "v >= ?", "g = 2 AND w = ?"))
            answers.add(prepared(connection, "SELECT id, v FROM k_" + type + " WHERE " + condition + " ORDER BY id", form));
        for (final String condition : List.of("v = ?::" + type, "v = ANY (?::" + type + "[])"))
          answers.add(prepared(connection, "SELECT id, v FROM k_" + type + " WHERE " + condition + " ORDER BY id",
              condition.contains("[]") ? "{" + value + "}" : value));
      }
    return answers;
  }

  /**
   * One prepared statement run again after {@code SET TIME ZONE}: a day begins at another instant then. Not with a text that has
   * no type, which PostgreSQL reads once, in the time zone in which it parsed the statement.
   */
  private static List<String> inEachTimeZone(final Connection connection) throws SQLException {
    final List<String> answers = new ArrayList<>();
    final String days = "SELECT v FROM days WHERE v ";
    for (final String sql : List.of("DROP TABLE IF EXISTS days", "CREATE TABLE days (v timestamptz PRIMARY KEY)",
        "INSERT INTO days SELECT TIMESTAMPTZ '2026-03-01 00:00+00' + g * INTERVAL '1 hour' FROM generate_series(0, 1999) g"))
      assertThat(answer(connection, sql)).as(sql).doesNotStartWith("error");
    for (final String condition : List.of("= DATE '2026-03-10'", "= TIMESTAMP '2026-03-10 01:00'", "= ?::date", "= ?::timestamp",
        "BETWEEN DATE '2026-03-10' AND ?::timestamp"))
      try (final PreparedStatement statement = connection.prepareStatement(days + condition)) {
        if (condition.contains("?"))
          statement.setString(1, "2026-03-10");
        // more runs than the driver needs to keep the statement on the server
        for (final String zone : List.of("UTC", "Asia/Seoul", "America/New_York", "UTC", "Asia/Seoul", "America/New_York", "UTC", "Asia/Seoul")) {
          answer(connection, "SET TIME ZONE '" + zone + "'");
          final StringBuilder answer = new StringBuilder(condition + " in " + zone + " ->");
          try (final ResultSet rows = statement.executeQuery()) {
            while (rows.next())
              answer.append(' ').append(rows.getString(1));
          }
          answers.add(answer.toString());
        }
      }
    return answers;
  }

  private static void usesTheIndex(final Connection connection) throws SQLException {
    final LocalDateTime time = LocalDateTime.of(2026, 11, 1, 1, 0);
    for (final Object[] each : new Object[][] { { "uuid", new UUID(1, 2) }, { "date", time.toLocalDate() }, { "timestamp", time },
        { "timestamp", Timestamp.valueOf(time) },
        { "timestamptz", OffsetDateTime.parse("2026-11-01T01:00Z") }, { "timestamptz", Timestamp.valueOf(time) } })
      try (final PreparedStatement statement = connection.prepareStatement("EXPLAIN SELECT id FROM k_" + each[0] + " WHERE v = ?")) {
        statement.setObject(1, each[1]);
        try (final ResultSet rows = statement.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getString(1)).as("plan for %s %s", each[0], each[1].getClass()).startsWith("FETCH FROM INDEX");
        }
      }
  }

  private static String prepared(final Connection connection, final String sql, final Object value) throws SQLException {
    final StringBuilder answer = new StringBuilder(sql + " " + value.getClass().getSimpleName() + " " + value + " ->");
    try (final PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, value);
      try (final ResultSet rows = statement.executeQuery()) {
        while (rows.next())
          answer.append(' ').append(rows.getInt(1)).append('|').append(rows.getString(2));
      }
    } catch (final SQLException e) {
      answer.append(" error ").append(e.getSQLState());
    }
    return answer.toString();
  }
}
