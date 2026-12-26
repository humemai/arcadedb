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
import org.postgresql.util.PGobject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integer keys looked up by numbers in quotes (fork issue #986), and dates written with a time (fork issue #987): the same statements
 * here and on PostgreSQL 18, in the simple mode of the driver, which sends a parameter as a literal in quotes, and in the extended one.
 */
@Tag("slow")
class PostgreSQLQuotedNumbersAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  private static final List<String> TYPES = List.of("integer", "bigint", "smallint");
  private static final List<String> DATES = List.of("2026-01-05", "2026-01-05 10:00", "2026-01-05T10:00:00.5", "2026-01-05 24:00:00",
      "2026-01-05 23:59:60", "2026-01-05 10:20:60", "2026-01-05 23:30+02", "2026-01-05 23:30-05:00", "2026-01-05 00:30:00Z", " 2026-01-05 10:00 ",
      "2026-01-05 24:00:01", "2026-01-05 24:00:00.000001", "2026-01-05 23:59:60.5", "2026-01-05 25:00", "2026-01-05 10:60", "2026-02-30 10:00",
      "2026-01-05 10:00+25", "abc 10:00");

  private static String number(final String type, final Random random) {
    final String number = Integer.toString(random.nextInt(-20, 420));
    return switch (random.nextInt(24)) {
      case 0 -> " " + number;
      case 1 -> number + "  ";
      case 2 -> number.startsWith("-") ? number : "+" + number;
      case 3 -> number.startsWith("-") ? number : "00" + number;
      case 4 -> "0x1F";
      case 5 -> number + ".0";
      case 6 -> List.of("", "abc", "5 5", "1e2", "5_0").get(random.nextInt(5));
      case 7 -> type.equals("smallint") ? "32768" : type.equals("integer") ? "2147483648" : "9223372036854775808";
      case 8 -> type.equals("smallint") ? "-32768" : type.equals("integer") ? "-2147483648" : "-9223372036854775808";
      default -> number;
    };
  }

  private static List<String> steps() {
    final Random random = new Random(5);
    final List<String> steps = new ArrayList<>();
    for (final String type : TYPES) {
      final String t = "q_" + type;
      steps.addAll(List.of("DROP TABLE IF EXISTS " + t, "CREATE TABLE " + t + " (id " + type + " PRIMARY KEY, g " + type + ", n int)",
          "INSERT INTO " + t + " SELECT g, g % 4, 0 FROM generate_series(0, 399) g", "CREATE INDEX " + t + "_g ON " + t + " (g, id)"));
      for (int i = 0; i < 120; i++) {
        final String a = "'" + number(type, random) + "'";
        final String b = "'" + number(type, random) + "'";
        final String plain = Integer.toString(random.nextInt(400));
        // beside a plain integer PostgreSQL reads the texts of the list as integers, also for a smallint column, and here they are smallints
        final String listed = a.contains("32768") ? "'5'" : a;
        for (final String condition : List.of("id = " + a, a + " = id", "id IN (" + a + ", " + b + ")", "id IN (" + listed + ", " + plain + ", NULL)",
            "id = ANY ('{" + plain + ", 7}')", "id = " + a + " OR id = " + b, "g = '1' AND id = " + a, "g IN ('1', '2') AND id = " + a,
            "id BETWEEN " + a + " AND " + b, "id > " + a + " AND id < '" + plain + "'", "g = '2' AND id >= " + a, "id <> " + a + " AND id < '9'"))
          steps.add("SELECT id, g, n FROM " + t + " WHERE " + condition + " ORDER BY id");
        steps.add("SELECT id FROM " + t + " WHERE g = '" + i % 5 + "' AND id > " + a + " ORDER BY id LIMIT 3");
        steps.add("SELECT id FROM " + t + " WHERE g = '" + i % 5 + "' ORDER BY id DESC LIMIT 3");
        steps.add("SELECT x.id, y.id FROM " + t + " x JOIN " + t + " y ON y.g = x.id AND y.id = " + b + " WHERE x.id < '4' ORDER BY 1, 2");
        steps.add("SELECT x.id, y.id FROM " + t + " x LEFT JOIN " + t + " y ON y.id = " + a + " WHERE x.id = '" + plain + "' ORDER BY 1, 2");
        steps.add("UPDATE " + t + " SET n = n + 1 WHERE id = " + a);
        steps.add("UPDATE " + t + " SET n = n + 1 WHERE id IN (" + b + ", '" + plain + "')");
        steps.add("DELETE FROM " + t + " WHERE id = " + b);
      }
      steps.add("SELECT * FROM " + t + " ORDER BY id");
    }
    for (final String date : DATES)
      for (final String expression : List.of("DATE '%s'", "'%s'::date", "'%s'::timestamp", "DATE '2026-01-05' = '%s'", "'%s'::date + 1"))
        steps.add("SELECT " + expression.formatted(date));
    steps.addAll(List.of("CREATE TABLE days (d date PRIMARY KEY)", "INSERT INTO days VALUES ('2026-01-05 10:00'), ('2026-01-06 23:00-05')",
        "SELECT * FROM days WHERE d = '2026-01-06 01:00' ORDER BY d", "SELECT * FROM days ORDER BY d"));
    return steps;
  }

  /** What drivers send: a text without a type, a text of the type of the key, and a date as a text. */
  private static List<String> prepared(final Connection connection, final boolean simple) throws SQLException {
    final List<String> answers = new ArrayList<>();
    final Random random = new Random(6);
    for (final String type : TYPES)
      for (int i = 0; i < 40; i++) {
        final String number = number(type, random);
        for (final String sql : List.of("SELECT id FROM q_%s WHERE id = ?", "SELECT id FROM q_%s WHERE id IN (?, '7') ORDER BY id",
            "SELECT id FROM q_%s WHERE id > ? ORDER BY id LIMIT 3", "UPDATE q_%s SET n = 5 WHERE id = ?")) {
          answers.add(prepared(connection, sql.formatted(type), object("unknown", number)));
          answers.add(prepared(connection, sql.formatted(type), object(type.equals("integer") ? "int4" : type.equals("bigint") ? "int8" : "int2", number)));
        }
        if (!simple && i < 10)
          answers.add(prepared(connection, "SELECT id FROM q_" + type + " WHERE id = ANY (?) ORDER BY id", object("unknown", "{" + i * 9 + ",7}")));
      }
    for (final String date : DATES) {
      for (final String sql : List.of("SELECT ?::date", "SELECT d FROM days WHERE d = ?"))
        answers.add(prepared(connection, sql, object("date", date)));
      answers.add(prepared(connection, "SELECT d FROM days WHERE d = ANY (?)", object("_date", "{\"" + date + "\"}")));
    }
    return answers;
  }

  private static PGobject object(final String type, final String value) throws SQLException {
    final PGobject object = new PGobject();
    object.setType(type);
    object.setValue(value);
    return object;
  }

  private static void send(final PreparedStatement statement, final PGobject value) throws SQLException {
    if (value.getType().equals("unknown"))
      // the driver leaves the type to the server
      statement.setObject(1, value.getValue(), Types.OTHER);
    else
      statement.setObject(1, value);
  }

  private static String prepared(final Connection connection, final String sql, final PGobject value) {
    final StringBuilder answer = new StringBuilder(sql + " " + value.getType() + " '" + value + "' ->");
    try (final PreparedStatement statement = connection.prepareStatement(sql)) {
      send(statement, value);
      if (!statement.execute())
        return answer.append(" count ").append(statement.getUpdateCount()).toString();
      try (final ResultSet rows = statement.getResultSet()) {
        while (rows.next())
          answer.append(' ').append(rows.getString(1));
      }
    } catch (final SQLException e) {
      answer.append(" error ").append(e.getSQLState());
    }
    return answer.toString();
  }

  @Test
  void everyStatementAnswersAsInPostgreSql() throws Exception {
    compare((postgres, arcade) -> {
      final List<String> expected = new ArrayList<>();
      final List<String> actual = new ArrayList<>();
      for (final boolean simple : List.of(false, true)) {
        try (final Connection one = postgres.connect(simple); final Connection two = arcade.connect(simple)) {
          final List<String> steps = steps();
          if (simple)
            steps.add(0, "DROP TABLE days");
          expected.addAll(answers(one, steps));
          actual.addAll(answers(two, steps));
          expected.addAll(prepared(one, simple));
          actual.addAll(prepared(two, simple));
          try (final PreparedStatement plan = two.prepareStatement("EXPLAIN SELECT n FROM q_bigint WHERE id = ?")) {
            send(plan, object("unknown", "5"));
            try (final ResultSet rows = plan.executeQuery()) {
              assertThat(rows.next()).isTrue();
              assertThat(rows.getString(1)).startsWith("FETCH FROM INDEX");
            }
          }
        }
      }
      // only what differs: the lists are long
      assertThat(actual).hasSameSizeAs(expected);
      assertThat(IntStream.range(0, expected.size()).filter(i -> !expected.get(i).equals(actual.get(i)))
          .mapToObj(i -> "PostgreSQL: " + expected.get(i) + "\nhere: " + actual.get(i)).toList()).isEmpty();
      assertThat(expected.stream().filter(answer -> answer.contains("-> rows [") && !answer.endsWith("[]")).count()).isGreaterThan(4_000);
    });
  }
}
