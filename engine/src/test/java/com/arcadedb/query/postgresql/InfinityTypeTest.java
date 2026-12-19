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
 * {@code 'infinity'} and {@code '-infinity'} of {@code date}, {@code timestamp} and {@code timestamptz} (fork issue #481, step 4 of
 * 4): the input, the text, the casts, the order against every other value, {@code isfinite}, arithmetic, the fields, a column and
 * its default. Every expected answer and every error is what PostgreSQL 18 (the {@code postgres:18} image) answers for the same
 * statement, in a session of the zone Europe/Amsterdam. The word inputs {@code epoch}, {@code now}, {@code today},
 * {@code tomorrow} and {@code yesterday} are checked here too.
 */
class InfinityTypeTest extends TestHelper {
  private static final String[][] ANSWERS = {
      {"SELECT 'infinity'::date::text AS v", "infinity"},
      {"SELECT '-infinity'::date::text AS v", "-infinity"},
      {"SELECT 'infinity'::timestamp::text AS v", "infinity"},
      {"SELECT '-infinity'::timestamp::text AS v", "-infinity"},
      {"SELECT 'infinity'::timestamptz::text AS v", "infinity"},
      {"SELECT '-infinity'::timestamptz::text AS v", "-infinity"},
      {"SELECT ' Infinity '::date::text AS v", "infinity"},
      {"SELECT '+INFINITY'::timestamp::text AS v", "infinity"},
      {"SELECT '-Infinity'::timestamptz::text AS v", "-infinity"},
      {"SELECT 'infinity'::timestamp(0)::text AS v", "infinity"},
      {"SELECT 'infinity'::timestamp with time zone::text AS v", "infinity"},
      {"SELECT 'epoch'::date::text AS v", "1970-01-01"},
      {"SELECT 'epoch'::timestamp::text AS v", "1970-01-01 00:00:00"},
      {"SELECT 'epoch'::timestamptz::text AS v", "1970-01-01 01:00:00+01"},
      {"SELECT ('now'::timestamp = now()::timestamp)::text AS v", "true"},
      {"SELECT ('today'::date = current_date)::text AS v", "true"},
      {"SELECT ('tomorrow'::date - 'today'::date)::text AS v", "1"},
      {"SELECT ('yesterday'::date - 'today'::date)::text AS v", "-1"},
      {"SELECT ('infinity'::timestamp > '9999-12-31'::timestamp)::text AS v", "true"},
      {"SELECT ('-infinity'::timestamp < '0001-01-01'::timestamp)::text AS v", "true"},
      {"SELECT ('infinity'::timestamp = 'infinity'::timestamp)::text AS v", "true"},
      {"SELECT ('infinity'::date > '9999-12-31'::date)::text AS v", "true"},
      {"SELECT ('-infinity'::date < '0001-01-01'::date)::text AS v", "true"},
      {"SELECT ('-infinity'::timestamptz < '-infinity'::timestamptz)::text AS v", "false"},
      {"SELECT ('infinity'::timestamp > '2020-01-01'::date)::text AS v", "true"},
      {"SELECT ('infinity'::date > '2020-01-01'::timestamptz)::text AS v", "true"},
      {"SELECT ('infinity'::timestamp = 'infinity'::date)::text AS v", "true"},
      {"SELECT ('-infinity'::timestamptz < 'infinity'::date)::text AS v", "true"},
      {"SELECT ('2020-01-01'::date < 'infinity')::text AS v", "true"},
      {"SELECT ('2020-01-01'::timestamptz < '-infinity')::text AS v", "false"},
      {"SELECT (now() < 'infinity' AND now() > '-infinity')::text AS v", "true"},
      {"SELECT ('infinity'::date BETWEEN '2020-01-01' AND '2030-01-01')::text AS v", "false"},
      {"SELECT least('infinity'::timestamp, '-infinity')::text AS v", "-infinity"},
      {"SELECT greatest('infinity'::timestamp, now()::timestamp)::text AS v", "infinity"},
      {"SELECT least('infinity'::date, '2020-01-01'::date)::text AS v", "2020-01-01"},
      {"SELECT greatest('-infinity'::date, '2020-01-01'::date)::text AS v", "2020-01-01"},
      {"SELECT isfinite('infinity'::date)::text || isfinite('-infinity'::date)::text || isfinite('2020-01-01'::date)::text AS v", "falsefalsetrue"},
      {"SELECT isfinite('infinity'::timestamp)::text || isfinite('-infinity'::timestamp)::text || isfinite('2020-01-01'::timestamp)::text AS v", "falsefalsetrue"},
      {"SELECT isfinite('infinity'::timestamptz)::text || isfinite('-infinity'::timestamptz)::text || isfinite(now())::text AS v", "falsefalsetrue"},
      {"SELECT ('infinity'::date + 1)::text AS v", "infinity"},
      {"SELECT (1 + 'infinity'::date)::text AS v", "infinity"},
      {"SELECT ('-infinity'::date - 5)::text AS v", "-infinity"},
      {"SELECT ('infinity'::timestamp + interval '1 day')::text AS v", "infinity"},
      {"SELECT ('infinity'::timestamp - interval '1 month')::text AS v", "infinity"},
      {"SELECT ('-infinity'::timestamptz + interval '1 hour')::text AS v", "-infinity"},
      {"SELECT (interval '1 hour' + 'infinity'::timestamptz)::text AS v", "infinity"},
      {"SELECT ('infinity'::date + interval '1 day')::text AS v", "infinity"},
      {"SELECT pg_typeof('infinity'::date + interval '1 day')::text AS v", "timestamp without time zone"},
      {"SELECT 'infinity'::date::timestamp::text AS v", "infinity"},
      {"SELECT '-infinity'::date::timestamptz::text AS v", "-infinity"},
      {"SELECT 'infinity'::timestamp::date::text AS v", "infinity"},
      {"SELECT 'infinity'::timestamptz::timestamp::text AS v", "infinity"},
      {"SELECT '-infinity'::timestamp::timestamptz::text AS v", "-infinity"},
      {"SELECT ('infinity'::timestamp::time IS NULL)::text AS v", "true"},
      {"SELECT date_part('year', '-infinity'::timestamp)::text AS v", "-Infinity"},
      {"SELECT date_part('epoch', 'infinity'::timestamptz)::text AS v", "Infinity"},
      {"SELECT date_part('epoch', 'infinity'::date)::text AS v", "Infinity"},
      {"SELECT (date_part('month', 'infinity'::date) IS NULL)::text AS v", "true"},
      {"SELECT (extract(month FROM 'infinity'::timestamp) IS NULL)::text AS v", "true"},
      {"SELECT (extract(dow FROM '-infinity'::date) IS NULL)::text AS v", "true"},
      {"SELECT date_trunc('day', 'infinity'::timestamp)::text AS v", "infinity"},
      {"SELECT date_trunc('year', '-infinity'::timestamptz)::text AS v", "-infinity"},
      {"SELECT date_trunc('week', timestamp 'infinity')::text AS v", "infinity"},
      {"SELECT date_trunc('week', timestamptz '-infinity')::text AS v", "-infinity"},
      {"SELECT date_trunc('week', date 'infinity')::text AS v", "infinity"},
      {"SELECT date_trunc('microseconds', timestamp 'infinity')::text AS v", "infinity"},
      {"SELECT (extract(timezone_hour FROM timestamp 'infinity') IS NULL)::text AS v", "true"},
      {"SELECT ((timestamp '-infinity', timestamp '2020-01-01') OVERLAPS (timestamp '2019-01-01', timestamp '2021-01-01'))::text AS v", "true"},
      {"SELECT ((timestamp '2020-01-01', timestamp 'infinity') OVERLAPS (timestamp '2019-01-01', timestamp '2021-01-01'))::text AS v", "true"},
      {"SELECT ((timestamptz '-infinity', timestamptz 'infinity') OVERLAPS (timestamptz '2019-01-01', timestamptz '2021-01-01'))::text AS v", "true"},
      {"SELECT ((date '-infinity', date 'infinity') OVERLAPS (date '2019-01-01', date '2021-01-01'))::text AS v", "true"},
      {"SELECT ((timestamp '2020-01-01', interval '1 day') OVERLAPS (timestamp 'infinity', timestamp 'infinity'))::text AS v", "false"},
      {"SELECT date_trunc('month', '-infinity'::date)::text AS v", "-infinity"},
      {"SELECT ('infinity'::timestamptz AT TIME ZONE 'Asia/Tokyo')::text AS v", "infinity"},
      {"SELECT ('-infinity'::timestamp AT TIME ZONE 'Asia/Tokyo')::text AS v", "-infinity"},
      {"SELECT (to_char('infinity'::timestamp, 'YYYY') IS NULL)::text AS v", "true"},
      {"SELECT date_bin('1 day', 'infinity'::timestamp, '2020-01-01'::timestamp)::text AS v", "infinity"},
      {"SELECT ('infinity'::timestamp::text || 'x') AS v", "infinityx"},
      {"SELECT array['infinity'::date, '2020-01-01']::text AS v", "{infinity,2020-01-01}"},
      {"SELECT jsonb_build_object('d', 'infinity'::date)::text AS v", "{\"d\": \"infinity\"}"},
      {"SELECT to_jsonb('-infinity'::timestamptz)::text AS v", "\"-infinity\""},
      {"SELECT string_agg(id::text, ',' ORDER BY d, id) AS v FROM ev", "3,2,1,4,5"},
      {"SELECT string_agg(id::text, ',' ORDER BY d DESC, id) AS v FROM ev", "5,1,4,2,3"},
      {"SELECT string_agg(id::text, ',' ORDER BY ts, id) AS v FROM ev", "1,2,4,3,5"},
      {"SELECT string_agg(id::text, ',' ORDER BY ts DESC NULLS FIRST, id) AS v FROM ev", "5,3,4,2,1"},
      {"SELECT string_agg(id::text, ',' ORDER BY tz, id) AS v FROM ev", "3,2,4,1,5"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE d = 'infinity'", "1,4"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE ts = '-infinity'", "1"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE tz = 'infinity'", "1"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE d < 'infinity'", "2,3"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE ts > '-infinity'", "2,3,4"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE isfinite(d)", "2"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE NOT isfinite(tz)", "1,3"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE d >= '2020-01-01'", "1,2,4"},
      {"SELECT string_agg(id::text, ',' ORDER BY id) AS v FROM ev WHERE tz BETWEEN '-infinity' AND '2020-06-01'", "2,3"},
      {"SELECT max(d)::text || ' ' || min(d)::text AS v FROM ev", "infinity -infinity"},
      {"SELECT max(ts)::text || ' ' || min(ts)::text AS v FROM ev", "infinity -infinity"},
      {"SELECT max(tz)::text || ' ' || min(tz)::text AS v FROM ev", "infinity -infinity"},
      {"SELECT count(*)::text AS v FROM (SELECT d FROM ev GROUP BY d) g", "4"},
      {"SELECT count(DISTINCT ts)::text AS v FROM ev", "4"},
      {"SELECT (d)::text || '|' || ts::text || '|' || tz::text AS v FROM ev WHERE id = 1", "infinity|-infinity|infinity"},
      {"SELECT (d)::text || '|' || ts::text || '|' || tz::text AS v FROM ev WHERE id = 3", "-infinity|infinity|-infinity"},
      {"SELECT to_jsonb(ev)::text AS v FROM ev WHERE id = 1", "{\"d\": \"infinity\", \"id\": 1, \"ts\": \"-infinity\", \"tz\": \"infinity\"}"},
      {"SELECT column_default AS v FROM information_schema.columns WHERE table_name = 'ev' AND column_name = 'd'", "'infinity'::date"},
      {"SELECT column_default AS v FROM information_schema.columns WHERE table_name = 'ev' AND column_name = 'ts'", "'-infinity'::timestamp without time zone"},
      {"SELECT column_default AS v FROM information_schema.columns WHERE table_name = 'ev' AND column_name = 'tz'", "'infinity'::timestamp with time zone"}
  };

  private static final String[][] ERRORS = {
      {"SELECT 'infinity'::date - '2020-01-01'::date AS v", "22008", "cannot subtract infinite dates"},
      {"SELECT '2020-01-01'::date - '-infinity'::date AS v", "22008", "cannot subtract infinite dates"},
      {"SELECT 'infinity'::date - 'infinity'::date AS v", "22008", "cannot subtract infinite dates"},
      {"SELECT 'infinity'::timestamp - 'infinity'::timestamp AS v", "22008", "interval out of range"},
      {"SELECT 'infinity'::timestamptz - 'infinity'::timestamptz AS v", "22008", "interval out of range"},
      {"SELECT 'inf'::timestamp AS v", "22007", "invalid input syntax for type timestamp"},
      {"SELECT 'infinity 1'::date AS v", "22007", "invalid input syntax for type date"},
      {"SELECT 'infinity'::date::int AS v", "42846", "cannot cast type date to integer"},
      {"SELECT date_bin('1 day', '2020-01-02'::timestamp, 'infinity'::timestamp) AS v", "22008", "origin out of range"},
      {"SELECT age('infinity'::timestamp, 'infinity'::timestamp) AS v", "22008", "interval out of range"},
      {"SELECT date_trunc('timezone', 'infinity'::timestamp) AS v", "0A000", "unit \"timezone\" not supported for type timestamp without time zone"},
      // a name that is no field is refused for an infinity as for every value (fork issue #670)
      {"SELECT extract(microsec FROM date 'infinity') AS v", "22023", "unit \"microsec\" not recognized for type date"},
      {"SELECT extract(ago FROM timestamptz '-infinity') AS v", "22023", "unit \"ago\" not recognized for type timestamp with time zone"},
      {"SELECT date_part('xyz', date 'infinity') AS v", "22023", "unit \"xyz\" not recognized for type timestamp without time zone"},
      {"SELECT date_part('ago', timestamp 'infinity') AS v", "22023", "unit \"ago\" not recognized for type timestamp without time zone"},
      {"SELECT date_trunc('ago', timestamp 'infinity') AS v", "22023", "unit \"ago\" not recognized for type timestamp without time zone"},
      {"SELECT date_trunc('ago', timestamptz 'infinity') AS v", "22023", "unit \"ago\" not recognized for type timestamp with time zone"},
      {"SELECT date_trunc('microsec', timestamp '-infinity') AS v", "22023", "unit \"microsec\" not recognized for type timestamp without time zone"},
      {"SELECT date_trunc('ago', date 'infinity') AS v", "22023", "unit \"ago\" not recognized for type timestamp with time zone"},
      {"SELECT extract(hour FROM date 'infinity') AS v", "0A000", "unit \"hour\" not supported for type date"},
      {"SELECT extract(timezone FROM date '-infinity') AS v", "0A000", "unit \"timezone\" not supported for type date"}
  };

  @AfterEach
  void noSession() {
    SessionTimeZone.clear();
  }

  private String answer(final String query) {
    SessionTimeZone.set("Europe/Amsterdam");
    try (final ResultSet rows = database.query("postgresql", query)) {
      return String.valueOf((Object) rows.next().getProperty("v"));
    }
  }

  private void run(final String statement) {
    SessionTimeZone.set("Europe/Amsterdam");
    database.command("postgresql", statement).close();
  }

  private void events() {
    run("CREATE TABLE ev (id int PRIMARY KEY, d date DEFAULT 'infinity', ts timestamp DEFAULT '-infinity',"
        + " tz timestamptz DEFAULT 'infinity')");
    run("INSERT INTO ev (id) VALUES (1)");
    run("INSERT INTO ev VALUES (2, '2020-01-01', '2020-01-01 10:00', '2020-01-01 10:00+01')");
    run("INSERT INTO ev VALUES (3, '-infinity', 'infinity', '-infinity')");
    run("INSERT INTO ev VALUES (4, 'infinity', '2030-06-01 12:00:00.5', '2030-06-01 12:00+00')");
    run("INSERT INTO ev VALUES (5, NULL, NULL, NULL)");
  }

  @Test
  void valuesAnswerAsPostgreSQL18Does() {
    events();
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
  void aValueThatPostgreSQLHoldsAsInfiniteAndTheLanguageDoesNotIsRefusedWithTheWayOut() {
    SessionTimeZone.set("Europe/Amsterdam");
    // an infinite interval and a numeric Infinity are not values of the language
    for (final String query : new String[] { "SELECT 'infinity'::timestamp - '2020-01-01'::timestamp AS v",
        "SELECT '2020-01-01'::timestamptz - '-infinity'::timestamptz AS v", "SELECT age('infinity'::timestamp, '2020-01-01') AS v",
        "SELECT extract(year FROM 'infinity'::timestamp) AS v", "SELECT extract(epoch FROM '-infinity'::date) AS v" })
      assertThatThrownBy(() -> database.query("postgresql", query).next()).as(query)
          .isInstanceOf(PostgreSQLEvaluationException.class)
          .satisfies(e -> assertThat(((PostgreSQLEvaluationException) e).getSqlState()).isEqualTo("0A000"));
  }

  @Test
  void theOtherLanguagesReadTheStoredValuesInOrder() {
    events();
    SessionTimeZone.set("Europe/Amsterdam");
    // the stored value of an infinity is the extreme day or instant, which orders after or before every other one
    try (final ResultSet rows = database.query("sql", "SELECT id FROM ev ORDER BY d, id")) {
      final StringBuilder order = new StringBuilder();
      while (rows.hasNext())
        order.append((Object) rows.next().getProperty("id")).append(',');
      assertThat(order).hasToString("5,3,2,1,4,");
    }
    try (final ResultSet rows = database.query("sql", "SELECT count(*) AS n FROM ev WHERE tz > '2100-01-01 00:00:00'")) {
      assertThat((Object) rows.next().getProperty("n")).isEqualTo(1L);
    }
  }
}
