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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Answers that PostgreSQL's regression files showed to differ (fork issue #562). Each expected value and SQLSTATE
 * is the answer of PostgreSQL 18.7.
 */
class PostgreSQLLastWrongAnswersTest extends TestHelper {
  private String one(final String sql) {
    try (final ResultSet rows = database.command("postgresql", sql)) {
      final var row = rows.next();
      final Object value = row.getProperty(row.getPropertyNames().iterator().next());
      return value == null ? null : value.toString();
    }
  }

  private void refused(final String sql, final String sqlState) {
    assertThatThrownBy(() -> {
      try (final ResultSet rows = database.command("postgresql", sql)) {
        while (rows.hasNext())
          rows.next();
      }
    }).as(sql).satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo(sqlState));
  }

  // a value, a pattern, and the text of to_char
  @Test
  void toCharOfANumberReadsAPatternAsPostgreSQLDoes() {
    final String[][] cases = {
      { "'123'::int8", "99999 \"text\" 9999 \"9999\" 999 \"\\\"text between quote marks\\\"\" 9999",
          "      text      9999     \"text between quote marks\"   123" },
      { "'-83028485'::numeric", "99999 \"text\" 9999 \"9999\" 999 \"\\\"text between quote marks\\\"\" 9999",
          "      text    -8 9999 302 \"text between quote marks\" 8485" },
      { "'100'::numeric", "FM999.",
          "100" },
      { "'100'::numeric", "f\\\"oo999",
          "f\"oo 100" },
      { "'100'::numeric", "f\\\\\"oo999",
          "f\\\"oo 100" },
      { "'-1'::int4", "9\"x\"99",
          " x -1" },
      { "'-1'::int4", "9G99MI9",
          "    -1" },
      { "'1000'::int4", "99.",
          " ##." },
      { "'100'::int4", "999. \"x\"",
          " 100" },
      { "'-5'::numeric", "999S",
          "  5-" },
      { "'-5'::numeric", "S999",
          "  -5" },
      { "'0.5'::numeric", "FM9.99",
          ".5" },
      { "'Infinity'::float8", "999999999",
          "  Infinity" },
      { "'-0'::float8", "9D9",
          " -.0" },
      { "1234567890123456::float8", "9999999999999999.99 \"x\"",
          " 1234567890123456" } };
    for (final String[] each : cases)
      assertThat(one("SELECT to_char(" + each[0] + ", '" + each[1] + "')")).as(each[0] + " " + each[1]).isEqualTo(each[2]);
  }

  @Test
  void toCharOfANumberRefusesTwoSignsAsPostgreSQLDoes() {
    refused("SELECT to_char(1, 'S9S')", "42601");
    refused("SELECT to_char(1, 'PL9S')", "42601");
    refused("SELECT to_char(1, 'S9MI')", "42601");
    refused("SELECT to_char(1, '9.9.9')", "42601");
  }
}
