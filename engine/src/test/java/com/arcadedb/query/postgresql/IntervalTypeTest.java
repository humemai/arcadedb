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
 * The {@code interval} type as a column (fork issue #481, step 3 of 4): what a column keeps, the order of its values (a month is
 * 30 days and a day 24 hours, so {@code '25 hours'} and {@code '1 day 1 hour'} are equal and each prints as written), the casts to and
 * from text, and the output of PostgreSQL 18. Every expected answer and every error is what PostgreSQL 18 (the {@code postgres:18}
 * image) answers for the same statement, in a session of the zone Europe/Amsterdam.
 */
class IntervalTypeTest extends TestHelper {
  private static final String[][] ANSWERS = {
      {"SELECT '1 mon'::interval::text AS v", "1 mon"},
      {"SELECT '30 days'::interval::text AS v", "30 days"},
      {"SELECT '25 hours'::interval::text AS v", "25:00:00"},
      {"SELECT '-1 days +02:00:00'::interval::text AS v", "-1 days +02:00:00"},
      {"SELECT '-02:00:00'::interval::text AS v", "-02:00:00"},
      {"SELECT '1 day -02:00:00'::interval::text AS v", "1 day -02:00:00"},
      {"SELECT '-1 mon -1 day -01:00:00'::interval::text AS v", "-1 mons -1 days -01:00:00"},
      {"SELECT '1:30'::interval::text AS v", "01:30:00"},
      {"SELECT '90 minutes'::interval::text AS v", "01:30:00"},
      {"SELECT '@ 2 days ago'::interval::text AS v", "-2 days"},
      {"SELECT '25 hours'::interval = '1 day 1 hour'::interval AS v", "true"},
      {"SELECT '1 mon'::interval = '30 days' AS v", "true"},
      {"SELECT '1 day'::interval = '24 hours' AS v", "true"},
      {"SELECT '2 mon'::interval <> '60 days' AS v", "false"},
      {"SELECT interval '1 day' < interval '25 hours' AS v", "true"},
      {"SELECT interval '1 mon' >= interval '30 days' AS v", "true"},
      {"SELECT '1 day'::interval BETWEEN '1 hour' AND '2 days' AS v", "true"},
      {"SELECT least('25 hours'::interval, '1 day'::interval)::text AS v", "1 day"},
      {"SELECT greatest('25 hours'::interval, '1 day 1 hour'::interval)::text AS v", "25:00:00"},
      {"SELECT to_json('1 day 1 hour'::interval)::text AS v", "\"1 day 01:00:00\""},
      {"SELECT to_jsonb('25 hours'::interval)::text AS v", "\"25:00:00\""},
      {"SELECT '1 day'::interval::varchar::text AS v", "1 day"},
      {"SELECT '25 hours'::interval::varchar(5) AS v", "25:00"}
  };

  private static final String[][] ERRORS = {
      {"SELECT 'abc'::interval AS v", "22007", "invalid input syntax for type interval: \"abc\""},
      {"SELECT ''::interval AS v", "22007", "invalid input syntax for type interval: \"\""},
      {"SELECT '1 day'::interval::int AS v", "42846", "cannot cast type interval to integer"},
      {"SELECT '1 day'::interval = 'x'::text AS v", "42883", "operator does not exist: interval = text"},
      {"SELECT '1 day'::interval = 86400 AS v", "42883", "operator does not exist: interval = integer"}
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

  private void sql(final String statement) {
    database.transaction(() -> database.command("sql", statement).close());
  }

  private void spans() {
    run("CREATE TABLE s (id int PRIMARY KEY, ttl interval NOT NULL, k interval DEFAULT '1 day')");
    run("INSERT INTO s VALUES (1, '25 hours', '1 mon'), (2, '1 day 1 hour', '30 days'), (3, '-1 days +02:00:00', NULL),"
        + " (4, '1 year 2 mons 3 days 04:05:06.789', DEFAULT), (5, '-1 mon +5 days', '1 day'), (6, '0', '24 hours'),"
        + " (7, '1 day -2 hours', NULL)");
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
  void aColumnPrintsEachValueAsWritten() {
    spans();
    assertThat(answer("SELECT ttl::text || '|' || k::text AS v FROM s WHERE id = 1")).isEqualTo("25:00:00|1 mon");
    assertThat(answer("SELECT ttl::text || '|' || k::text AS v FROM s WHERE id = 2")).isEqualTo("1 day 01:00:00|30 days");
    assertThat(answer("SELECT ttl::text || '|' || coalesce(k::text, '-') AS v FROM s WHERE id = 3")).isEqualTo("-1 days +02:00:00|-");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 4")).isEqualTo("1 year 2 mons 3 days 04:05:06.789");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 5")).isEqualTo("-1 mons +5 days");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 7")).isEqualTo("1 day -02:00:00");
    assertThat(answer("SELECT k::text AS v FROM s WHERE id = 6")).isEqualTo("24:00:00");
    assertThat(answer("SELECT k::text AS v FROM s WHERE id = 4")).isEqualTo("1 day");
    assertThat(answer("SELECT pg_typeof(ttl)::text AS v FROM s LIMIT 1")).isEqualTo("interval");
    assertThat(answer("SELECT data_type || '|' || udt_name || '|' || datetime_precision AS v FROM information_schema.columns"
        + " WHERE table_name = 's' AND column_name = 'ttl'")).isEqualTo("interval|interval|6");
    assertThat(answer("SELECT to_jsonb(s)::text AS v FROM s WHERE id = 1")).isEqualTo("{\"k\": \"1 mon\", \"id\": 1, \"ttl\": \"25:00:00\"}");
    assertThat(answer("SELECT to_json(ttl)::text AS v FROM s WHERE id = 2")).isEqualTo("\"1 day 01:00:00\"");
  }

  @Test
  void aColumnOrdersAndComparesByTheLengthOfTheInterval() {
    spans();
    // ties (1 and 2: 25 hours and 1 day 1 hour; 1, 2 of k: 1 mon and 30 days) fall to the second key
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY ttl, id) AS v FROM s")).isEqualTo("5,3,6,7,1,2,4");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY k DESC NULLS LAST, id) AS v FROM s")).isEqualTo("1,2,4,5,6,3,7");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY k NULLS FIRST, id) AS v FROM s")).isEqualTo("3,7,4,5,6,1,2");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY ttl DESC, id) AS v FROM s WHERE ttl > '0'")).isEqualTo("4,1,2,7");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM s WHERE ttl = '1 day 1 hour'")).isEqualTo("1,2");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM s WHERE ttl < '30 days'")).isEqualTo("1,2,3,5,6,7");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM s WHERE k = interval '1 mon'")).isEqualTo("1,2");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM s WHERE k IN ('30 days', '1 day')")).isEqualTo("1,2,4,5,6");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM s WHERE ttl BETWEEN '-1 day' AND '1 day'"))
        .isEqualTo("3,6,7");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM s WHERE ttl = (SELECT max(ttl) FROM s WHERE id < 3)"))
        .isEqualTo("1,2");
    assertThat(answer("SELECT id::text AS v FROM s ORDER BY ttl DESC LIMIT 1")).isEqualTo("4");
    assertThat(answer("SELECT row_number() OVER (ORDER BY ttl)::text AS v FROM s WHERE id = 5")).isEqualTo("1");
  }

  @Test
  void equalIntervalsGroupTogetherAndMinAndMaxFollowTheOrder() {
    spans();
    // 1 day, 1 day and 24 hours are one group, 1 mon and 30 days another, the NULLs a third
    assertThat(answer("SELECT string_agg(c::text, ',' ORDER BY k) AS v FROM (SELECT k, count(*) c FROM s GROUP BY k) g"))
        .isEqualTo("3,2,2");
    assertThat(answer("SELECT count(*)::text AS v FROM (SELECT DISTINCT k FROM s) d")).isEqualTo("3");
    assertThat(answer("SELECT count(DISTINCT k)::text AS v FROM s")).isEqualTo("2");
    assertThat(answer("SELECT max(ttl)::text || ' ' || min(ttl)::text AS v FROM s")).isEqualTo("1 year 2 mons 3 days 04:05:06.789 -1 mons +5 days");
  }

  @Test
  void aColumnTakesWritesAndArithmetic() {
    spans();
    run("UPDATE s SET ttl = '2 weeks' WHERE id = 2");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 2")).isEqualTo("14 days");
    run("UPDATE s SET k = ttl WHERE id = 3");
    assertThat(answer("SELECT k::text AS v FROM s WHERE id = 3")).isEqualTo("-1 days +02:00:00");
    run("INSERT INTO s VALUES (8, timestamp '2026-03-09 10:00' - timestamp '2026-03-07 08:30', NULL)");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 8")).isEqualTo("2 days 01:30:00");
    run("INSERT INTO s VALUES (9, interval '1 hour' * 30, NULL)");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 9")).isEqualTo("30:00:00");
    assertThat(answer("SELECT ttl::text AS v FROM s WHERE id = 9 AND ttl = '1 day 6 hours'")).isEqualTo("30:00:00");
    assertThat(answer("SELECT 'x'::text || ttl AS v FROM s WHERE id = 9")).isEqualTo("x30:00:00");
    assertThat(answer("SELECT (ttl + interval '1 hour')::text AS v FROM s WHERE id = 1")).isEqualTo("26:00:00");
    assertThat(answer("SELECT (timestamp '2026-01-31 10:00' + ttl)::text AS v FROM s WHERE id = 5")).isEqualTo("2026-01-05 10:00:00");
  }

  @Test
  void aColumnAddedLaterHoldsIntervalsToo() {
    run("CREATE TABLE late (id int PRIMARY KEY)");
    run("INSERT INTO late VALUES (1), (2)");
    run("ALTER TABLE late ADD COLUMN ttl interval");
    run("UPDATE late SET ttl = '25 hours' WHERE id = 1");
    run("UPDATE late SET ttl = '1 mon' WHERE id = 2");
    assertThat(answer("SELECT string_agg(id::text, ',' ORDER BY ttl DESC) AS v FROM late")).isEqualTo("2,1");
    assertThat(answer("SELECT ttl::text AS v FROM late WHERE id = 1")).isEqualTo("25:00:00");
    // the other languages read the text that PostgreSQL prints
    try (final ResultSet rows = database.query("sql", "SELECT ttl FROM late WHERE id = 2")) {
      assertThat((Object) rows.next().getProperty("ttl")).isEqualTo("1 mon");
    }
  }

  @Test
  void anotherLanguageCannotWriteAnIntervalThatDoesNotReadBack() {
    run("CREATE TABLE wide (id int PRIMARY KEY, every interval)");
    for (final String text : new String[] { "999999999999999999999999 years", "1 day ", "", "1 week", "x 1 day" })
      assertThatThrownBy(() -> sql("INSERT INTO wide SET id = 1, every = '" + text + "'")).as(text)
          .hasMessageContaining("does not match");
    sql("INSERT INTO wide SET id = 2, every = '99999999 years 11 mons -999999999 days -999999999:59:59.999999'");
    assertThat(answer("SELECT every::text AS v FROM wide WHERE id = 2"))
        .isEqualTo("99999999 years 11 mons -999999999 days -999999999:59:59.999999");
  }

  @Test
  void aColumnRefusesWhatIsNoIntervalForEveryLanguage() {
    run("CREATE TABLE slot (id int PRIMARY KEY, every interval)");
    assertThatThrownBy(() -> run("INSERT INTO slot VALUES (1, 'bad')")).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("invalid input syntax for type interval: \"bad\"");
    assertThatThrownBy(() -> run("INSERT INTO slot VALUES (1, 5)")).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("column \"every\" is of type interval but expression is of type integer");
    assertThatThrownBy(() -> sql("INSERT INTO slot SET id = 2, every = 'bad'")).hasMessageContaining("does not match");
  }

  @Test
  void whatStaysRefused() {
    assertThatThrownBy(() -> run("CREATE TABLE p (id int PRIMARY KEY, at interval(3))"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class).hasMessageContaining("type modifier");
    assertThatThrownBy(() -> run("CREATE TABLE q (id int PRIMARY KEY, at interval year to month)"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class).hasMessageContaining("interval with fields");
    run("CREATE TABLE ix (id int PRIMARY KEY, a interval)");
    assertThatThrownBy(() -> run("CREATE INDEX ix_a ON ix (a)")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("An index over a column of type");
    assertThatThrownBy(() -> run("CREATE TABLE u (a interval PRIMARY KEY)")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("A key over a column of type");
    assertThatThrownBy(() -> run("CREATE TABLE w (a interval UNIQUE)")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("A key over a column of type");
    assertThatThrownBy(() -> run("CREATE TABLE arr (a interval[])")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
  }
}
