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
 * The input words {@code now}, {@code today}, {@code tomorrow}, {@code yesterday} and {@code epoch} of {@code date},
 * {@code timestamp} and {@code timestamptz} (fork issue #481). The expected values are what PostgreSQL 18 answers for the same
 * statement in a session of the zone Europe/Amsterdam.
 */
class RelativeDateTimeInputTest extends TestHelper {
  @AfterEach
  void noSession() {
    SessionTimeZone.clear();
  }

  private String text(final String query) {
    SessionTimeZone.set("Europe/Amsterdam");
    try (final ResultSet rows = database.query("postgresql", query)) {
      final Object value = rows.next().getProperty("v");
      return String.valueOf(value);
    }
  }

  @Test
  void epochIsTheStartOfTheUnixTimeInEveryType() {
    assertThat(text("SELECT 'epoch'::date::text AS v")).isEqualTo("1970-01-01");
    assertThat(text("SELECT 'epoch'::timestamp::text AS v")).isEqualTo("1970-01-01 00:00:00");
    assertThat(text("SELECT 'epoch'::timestamptz::text AS v")).isEqualTo("1970-01-01 01:00:00+01");
    assertThat(text("SELECT timestamp 'epoch' AS v")).isEqualTo("1970-01-01T00:00");
  }

  @Test
  void theWordsAreReadWithAnyCaseAndSpaces() {
    assertThat(text("SELECT ('TOMORROW'::date - ' Yesterday '::date) AS v")).isEqualTo("2");
  }

  @Test
  void theDayWordsAgreeWithTheClockOfTheStatement() {
    assertThat(text("SELECT ('now'::date = current_date) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('now'::timestamp = localtimestamp) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('now'::timestamptz = now()) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('today'::date = current_date) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('today'::timestamp = current_date::timestamp) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('today'::timestamptz = date_trunc('day', now())) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('tomorrow'::date = current_date + 1) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('yesterday'::date = current_date - 1) AS v")).isEqualTo("true");
    assertThat(text("SELECT ('tomorrow'::timestamptz = date_trunc('day', now()) + interval '1 day') AS v")).isEqualTo("true");
  }

  @Test
  void nowKeepsTheTypeOfTheCast() {
    assertThat(text("SELECT pg_typeof(timestamp 'now') AS v")).isEqualTo("timestamp without time zone");
    assertThat(text("SELECT pg_typeof('today'::date) AS v")).isEqualTo("date");
  }

  /** PostgreSQL 18 reads the words for the three date and time types only: every other type says it cannot read the text. */
  @Test
  void aWordOnAnotherTypeIsAnInputError() {
    SessionTimeZone.set("Europe/Amsterdam");
    for (final String word : new String[] { "now", "today", "tomorrow", "yesterday", "epoch" })
      for (final String type : new String[] { "int", "bigint", "numeric", "bool", "uuid" })
        assertThatThrownBy(() -> database.query("postgresql", "SELECT '" + word + "'::" + type + " AS v").next())
            .as(word + " as " + type).isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("invalid input syntax for type")
            .hasMessageContaining("\"" + word + "\"");
    // text keeps the word as it is
    assertThat(text("SELECT 'epoch'::text AS v")).isEqualTo("epoch");
  }

  @Test
  void everyWordIsReadInEveryOfTheThreeTypes() {
    for (final String word : new String[] { "now", "today", "tomorrow", "yesterday", "epoch" })
      for (final String type : new String[] { "date", "timestamp", "timestamptz" })
        assertThat(text("SELECT pg_typeof('" + word + "'::" + type + ") AS v")).as(word + " as " + type).isNotEmpty();
    assertThat(text("SELECT 'tomorrow'::timestamp::text = (current_date + 1)::timestamp::text AS v")).isEqualTo("true");
    assertThat(text("SELECT 'yesterday'::timestamp::text = (current_date - 1)::timestamp::text AS v")).isEqualTo("true");
  }
}
