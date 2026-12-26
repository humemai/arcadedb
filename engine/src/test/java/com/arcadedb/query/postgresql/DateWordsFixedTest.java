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
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.CheckConstraint;
import com.arcadedb.schema.GeneratedColumn;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code now}, {@code today}, {@code tomorrow}, and {@code yesterday} in a definition become their values when it is made, as in
 * PostgreSQL 18 (fork issue #1016).
 */
class DateWordsFixedTest extends TestHelper {
  @Test
  void aCheckKeepsTheTimeOfItsStatement() throws InterruptedException {
    run("CREATE TABLE event (at timestamp CHECK (at <= 'now'))");
    Thread.sleep(10);
    refused("INSERT INTO event VALUES ('now')", "23514");
    assertThat(checks("event")).doesNotContain("now").containsPattern("at <= '\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d");
  }

  @Test
  void everyPlaceAWordIsReadAsADayHoldsTheDay() {
    run("CREATE TABLE event (d date, at timestamp, t time, s text)");
    final LocalDate today = LocalDate.now();
    final String[] conditions = { "d >= 'today'", "d > date 'tomorrow' - 2", "d > CAST(' ToDay ' AS date)", "d > 'today'::date",
        "d IN ('yesterday', 'tomorrow', '2999-01-01')", "d BETWEEN 'yesterday' AND 'tomorrow'", "coalesce(d, 'today') > '2000-01-01'",
        "greatest(d, 'today') > '2000-01-01'", "CASE WHEN d IS NULL THEN 'today' ELSE d END > '2000-01-01'",
        "d = ANY ('{today,tomorrow}'::date[])", "(d, at) > ('today', 'now')", "t < 'now'", "at > 'today'", "d >= E'today'",
        "d >= $$today$$" };
    for (int i = 0; i < conditions.length; i++)
      run("ALTER TABLE event ADD CONSTRAINT c" + i + " CHECK (" + conditions[i] + ")");
    assertThat(checks("event").toLowerCase()).doesNotContain("today", "tomorrow", "yesterday", "now")
        .contains("(d, at) > ('" + today + "', '", "d >= '" + today + "'", "'" + today.minusDays(1) + "'", "'" + today.plusDays(1) + "'");
  }

  @Test
  void aWordThatIsATextStays() {
    run("CREATE TABLE event (d date, s text)");
    final String[] conditions = { "s <> 'today'", "s <> 'now or tomorrow' AND d IS NOT NULL", "d > ('to' || 'day')::date",
        "d > 'today'::text::date" };
    for (int i = 0; i < conditions.length; i++) {
      run("ALTER TABLE event ADD CONSTRAINT c" + i + " CHECK (" + conditions[i] + ")");
      assertThat(checks("event")).contains(conditions[i].replace("\"", "\\\""));
    }
  }

  @Test
  void aGeneratedColumnKeepsTheDay() {
    run("CREATE TABLE event (d date, late boolean GENERATED ALWAYS AS (d >= 'today') STORED)");
    run("ALTER TABLE event ADD COLUMN shown date GENERATED ALWAYS AS (coalesce(d, 'tomorrow')) STORED");
    assertThat(String.valueOf(database.getSchema().getType("event").getCustomValue(GeneratedColumn.CUSTOM_KEY)))
        .doesNotContain("today", "tomorrow").contains(LocalDate.now().toString(), LocalDate.now().plusDays(1).toString());
  }

  @Test
  void aStatementThatWritesTheWordIsNoProofOfTheCondition() {
    run("CREATE TABLE event (id int, d date, code text)");
    run("CREATE UNIQUE INDEX event_open ON event (code) WHERE d >= 'today'");
    run("INSERT INTO event VALUES (1, 'tomorrow', 'a')");
    refused("INSERT INTO event VALUES (2, 'today', 'a')", "23505");
    run("INSERT INTO event VALUES (2, 'yesterday', 'a')");
    refused("INSERT INTO event VALUES (3, 'today', 'a') ON CONFLICT (code) WHERE d >= 'today' DO NOTHING", "42P10");
    run("INSERT INTO event VALUES (3, 'today', 'a') ON CONFLICT (code) WHERE d >= '" + LocalDate.now() + "' DO NOTHING");
    assertThat(plan("SELECT id FROM event WHERE code = 'a' AND d >= 'today'")).doesNotContain("of the index WHERE");
    assertThat(plan("SELECT id FROM event WHERE code = 'a' AND d >= '" + LocalDate.now() + "'")).contains("of the index WHERE");
  }

  private String checks(final String type) {
    return String.valueOf(database.getSchema().getType(type).getCustomValue(CheckConstraint.CUSTOM_KEY));
  }

  private String plan(final String query) {
    try (final ResultSet result = database.query("postgresql", "EXPLAIN " + query)) {
      return String.join("\n", result.stream().map(row -> String.valueOf(row.<Object>getProperty("QUERY PLAN"))).toList());
    }
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void refused(final String statement, final String state) {
    assertThatThrownBy(() -> run(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(state));
  }
}
