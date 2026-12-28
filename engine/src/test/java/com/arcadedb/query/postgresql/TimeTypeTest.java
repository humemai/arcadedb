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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The {@code time} type, a column and a value, and {@code LOCALTIME} (fork issue #481, step 2 of 4). Every expected answer and
 * every error is what PostgreSQL 18 (the {@code postgres:18} image) answers for the same statement, in a session of the zone
 * Europe/Amsterdam; the one difference is {@code 24:00:00}, which the language refuses with {@code 0A000}.
 */
class TimeTypeTest extends TestHelper {
  private static final String[][] ANSWERS = {
      {"SELECT '12:30'::time::text AS v", "12:30:00"},
      {"SELECT '12:30:00+02'::time::text AS v", "12:30:00"},
      {"SELECT '12:30:00-15:59'::time::text AS v", "12:30:00"},
      {"SELECT '2026-01-01 12:34:56.6'::timestamp::time(0)::text AS v", "12:34:57"},
      {"SELECT '1:2:3'::time::text AS v", "01:02:03"},
      {"SELECT '12:30:45.123456789'::time::text AS v", "12:30:45.123457"},
      {"SELECT '12:30:00.5'::time::text AS v", "12:30:00.5"},
      {"SELECT '12:30 PM'::time::text AS v", "12:30:00"},
      {"SELECT '12:00 AM'::time::text AS v", "00:00:00"},
      {"SELECT '00:30 AM'::time::text AS v", "00:30:00"},
      {"SELECT '00:30 PM'::time::text AS v", "12:30:00"},
      {"SELECT 'allballs'::time::text AS v", "00:00:00"},
      {"SELECT '12:30:00.5'::time(0)::text AS v", "12:30:01"},
      {"SELECT '12:30:00.123456'::time(3)::text AS v", "12:30:00.123"},
      {"SELECT '12:30:00.1235'::time(3)::text AS v", "12:30:00.124"},
      {"SELECT time '09:00' < time '10:00' AS v", "true"},
      {"SELECT '12:30'::time = '12:30:00'::time AS v", "true"},
      {"SELECT '12:30'::time BETWEEN '09:00' AND '13:00' AS v", "true"},
      {"SELECT '2026-03-09 10:11:12.5'::timestamp::time::text AS v", "10:11:12.5"},
      {"SELECT '2026-03-09 10:11:12+02'::timestamptz::time::text AS v", "09:11:12"},
      {"SELECT pg_typeof(localtime)::text AS v", "time without time zone"},
      {"SELECT pg_typeof(localtime(2))::text AS v", "time without time zone"},
      {"SELECT ('now'::time = localtime)::text AS v", "true"},
      {"SELECT to_json('12:30:00.5'::time)::text AS v", "\"12:30:00.5\""},
      {"SELECT to_jsonb('12:30'::time)::text AS v", "\"12:30:00\""},
      {"SELECT LEAST('12:30'::time, '09:00')::text AS v", "09:00:00"},
      {"SELECT position('.' in localtime(0)::text) = 0 AS v", "true"}
  };

  private static final String[][] ERRORS = {
      {"SELECT '12:30:00+16'::time AS v", "22009", "time zone displacement out of range: \"12:30:00+16\""},
      {"SELECT '12:30+15:60'::time AS v", "22009", "time zone displacement out of range: \"12:30+15:60\""},
      {"SELECT '25:00'::time AS v", "22008", "date/time field value out of range: \"25:00\""},
      {"SELECT '13:30 PM'::time AS v", "22008", "date/time field value out of range: \"13:30 PM\""},
      {"SELECT '12:60'::time AS v", "22008", "date/time field value out of range: \"12:60\""},
      {"SELECT 'abc'::time AS v", "22007", "invalid input syntax for type time: \"abc\""},
      {"SELECT ''::time AS v", "22007", "invalid input syntax for type time: \"\""},
      {"SELECT '12:30'::time::int AS v", "42846", "cannot cast type time without time zone to integer"},
      {"SELECT '12:30'::time::timestamp AS v", "42846", "cannot cast type time without time zone to timestamp without time zone"},
      {"SELECT '12:30'::time = '12:30'::text AS v", "42883", "operator does not exist: time without time zone = text"},
      {"SELECT '12:30'::time = '2026-03-09 12:30'::timestamp AS v", "42883", "operator does not exist: time without time zone = timestamp without time zone"},
      {"SELECT time '12:30' + 1 AS v", "42883", "operator does not exist: time without time zone + integer"}
  };

  @AfterEach
  void noSession() {
    SessionTimeZone.clear();
  }

  private String answer(final String query) {
    SessionTimeZone.set("Europe/Amsterdam");
    try (final ResultSet rows = database.query("postgresql", query)) {
      final Object value = rows.next().getProperty("v");
      return String.valueOf(value);
    }
  }

  private void run(final String statement) {
    SessionTimeZone.set("Europe/Amsterdam");
    database.command("postgresql", statement).close();
  }

  @Test
  void valuesAnswerAsPostgreSQL18Does() {
    for (final String[] each : ANSWERS)
      assertThat(answer(each[0])).as(each[0]).isEqualTo(each[1]);
  }

  @Test
  void refusalsCarryTheStateAndTheMessageOfPostgreSQL18() {
    SessionTimeZone.set("Europe/Amsterdam");
    for (final String[] each : ERRORS)
      assertThatThrownBy(() -> database.query("postgresql", each[0]).next()).as(each[0])
          .isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining(each[2])
          .satisfies(e -> assertThat(((PostgreSQLEvaluationException) e).getSqlState()).isEqualTo(each[1]));
  }

  @Test
  void twentyFourHoursIsRefusedWhereverPostgreSQLHoldsIt() {
    SessionTimeZone.set("Europe/Amsterdam");
    for (final String text : new String[] { "24:00:00", "23:59:60", "23:59:59.9999999" })
      assertThatThrownBy(() -> database.query("postgresql", "SELECT '" + text + "'::time AS v").next())
          .as(text).isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("24:00:00");
  }

  @Test
  void aTimeColumnKeepsOrdersAndComparesTimes() {
    run("CREATE TABLE shop (id int PRIMARY KEY, opens time NOT NULL, closes time DEFAULT '18:00')");
    run("INSERT INTO shop VALUES (1, '09:00', '17:30:00.5'), (2, '7:05', DEFAULT), (3, '12:00:00.25', NULL)");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY opens) AS v FROM shop")).isEqualTo("2,1,3");
    assertThat(answer("SELECT closes::text AS v FROM shop WHERE id = 2")).isEqualTo("18:00:00");
    assertThat(answer("SELECT closes::text AS v FROM shop WHERE id = 1")).isEqualTo("17:30:00.5");
    assertThat(answer("SELECT opens::text AS v FROM shop WHERE id = 2")).isEqualTo("07:05:00");
    assertThat(answer("SELECT count(*) AS v FROM shop WHERE opens < '10:00' AND opens >= time '07:05'")).isEqualTo("2");
    assertThat(answer("SELECT max(opens)::text AS v FROM shop")).isEqualTo("12:00:00.25");
    assertThat(answer("SELECT pg_typeof(opens)::text AS v FROM shop LIMIT 1")).isEqualTo("time without time zone");
    assertThat(answer("SELECT data_type AS v FROM information_schema.columns WHERE table_name = 'shop' AND column_name = 'opens'"))
        .isEqualTo("time without time zone");
    // the assignment casts of PostgreSQL 18 from timestamp and timestamptz
    run("INSERT INTO shop VALUES (4, timestamp '2026-01-01 09:30:15.6', '2026-01-01 09:30:00+02'::timestamptz)");
    assertThat(answer("SELECT opens::text || ' ' || closes::text AS v FROM shop WHERE id = 4")).isEqualTo("09:30:15.6 08:30:00");
    run("UPDATE shop SET opens = '08:30' WHERE id = 3");
    assertThat(answer("SELECT opens::text AS v FROM shop WHERE id = 3")).isEqualTo("08:30:00");
  }

  @Test
  void aTimeColumnRefusesWhatIsNoTimeForEveryLanguage() {
    run("CREATE TABLE slot (id int PRIMARY KEY, at time)");
    assertThatThrownBy(() -> run("INSERT INTO slot VALUES (1, 'noon')")).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("invalid input syntax for type time: \"noon\"");
    assertThatThrownBy(() -> run("INSERT INTO slot VALUES (1, 12)")).isInstanceOf(PostgreSQLEvaluationException.class);
    assertThatThrownBy(() -> database.command("sql", "INSERT INTO slot SET id = 2, at = 'noon'")).isNotNull();
  }

  @Test
  void aPrecisionOnAColumnStaysRefused() {
    assertThatThrownBy(() -> run("CREATE TABLE p (id int PRIMARY KEY, at time(3))"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("type modifier");
  }

  @Test
  void currentTimeStaysRefusedBecauseItHasATimeZone() {
    assertThatThrownBy(() -> database.query("postgresql", "SELECT current_time AS v").next())
        .isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("CURRENT_TIME is not supported");
  }
}
