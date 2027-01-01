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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.Answers;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Statements that Django and Rails send (fork issues #1001, #1003, #1004). Each expected value is what PostgreSQL 18 answers. */
class OrmStatementTest extends TestHelper {
  @Test
  void aStarReadsEveryColumnOfAnUnnestOfSeveralArrays() {
    assertThat(rows("SELECT * FROM unnest(ARRAY[1, 2], ARRAY['a', 'b'])")).containsExactly("1|a", "2|b");
    database.command("postgresql", "CREATE TABLE u (i int, t text, b boolean)").close();
    database.command("postgresql",
        "INSERT INTO u (i, t, b) SELECT * FROM unnest(ARRAY[1, 2], ARRAY['a', NULL], ARRAY[true, false])").close();
    assertThat(rows("SELECT i, t, b FROM u ORDER BY i")).containsExactly("1|a|true", "2|null|false");
    // the name alone stays ambiguous, in the select list and as a key
    for (final String sql : new String[] { "SELECT unnest FROM unnest(ARRAY[1], ARRAY['a'])",
        "SELECT * FROM unnest(ARRAY[2, 1], ARRAY['a', 'b']) ORDER BY unnest",
        "SELECT DISTINCT ON (unnest) * FROM unnest(ARRAY[2, 1], ARRAY['a', 'b'])" })
      Answers.assertRefused(database, sql, "42702", "ambiguous");
    assertThat(rows("SELECT * FROM unnest(ARRAY[2, 1], ARRAY['b', 'a']) ORDER BY 2")).containsExactly("1|a", "2|b");
    assertThat(rows("SELECT * FROM (SELECT 'a'::text AS x, 'b'::text AS x) s")).containsExactly("a|b");
  }

  @Test
  void aConditionAroundAStarOverSharedNamesReadsItsColumn() {
    assertThat(rows("SELECT * FROM (SELECT * FROM unnest(ARRAY[1, 2], ARRAY['a', 'b'])) AS s(i, t) WHERE i = 1"))
        .containsExactly("1|a");
    assertThat(rows("WITH s(i, t) AS (SELECT * FROM unnest(ARRAY[1, 2], ARRAY['a', 'b'])) SELECT * FROM s WHERE t = 'b'"))
        .containsExactly("2|b");
  }

  @Test
  void aColumnOfMicrosecondPrecisionIsATimestamp() {
    database.command("postgresql", "CREATE TABLE ts (a timestamp(6) without time zone, b timestamptz(6), c timestamp(9), d timestamp(6)[])")
        .close();
    database.command("postgresql", "ALTER TABLE ts ADD COLUMN e timestamp(6)").close();
    database.command("postgresql", "INSERT INTO ts (a, e) VALUES ('2026-01-02 03:04:05.123456', '2026-01-02 03:04:05.654321')").close();
    try (final ResultSet result = database.query("postgresql", "SELECT a, e FROM ts")) {
      final Result row = result.next();
      assertThat(row.<LocalDateTime>getProperty("a")).isEqualTo(LocalDateTime.parse("2026-01-02T03:04:05.123456"));
      assertThat(row.<LocalDateTime>getProperty("e")).isEqualTo(LocalDateTime.parse("2026-01-02T03:04:05.654321"));
    }
    // milliseconds and seconds are kept by a property of their own (fork issue #1107), the other precisions by none
    for (final String type : List.of("timestamp(1)", "timestamp(2)", "timestamp(4)", "timestamp(5)", "timestamptz(5)",
        "timestamp(3)[]"))
      Answers.assertRefused(database, "CREATE TABLE ts3 (a " + type + ")", "0A000", "A precision under 6");
    Answers.assertRefused(database, "ALTER TABLE ts ADD COLUMN f timestamp(2)", "0A000", "A precision under 6");
    Answers.assertRefused(database, "ALTER TABLE ts ALTER COLUMN a TYPE timestamp(4)", "0A000", "A precision under 6");
    Answers.assertRefused(database, "CREATE TABLE ts4 (a timestamptz(3)[])", "0A000", "timestamptz[] is not supported");
  }

  @Test
  void currentSchemasIsAFunction() {
    assertThat(rows("SELECT current_schemas(false), current_schemas(true), current_schemas(NULL)"))
        .containsExactly("[\"public\"]|[\"pg_catalog\", \"public\"]|null");
    assertThat(rows("SELECT 'public' = ANY (current_schemas(false))")).containsExactly("true");
    try (final PostgreSQLResultSet result = (PostgreSQLResultSet) database.query("postgresql",
        "SELECT current_schemas(false), current_schemas(true), current_schemas(NULL), (current_schemas(false))[1]")) {
      assertThat(result.columns()).extracting(PostgreSQLResultSet.Column::typeName).containsExactly("_name", "_name", "_name", "name");
    }
    assertThat(rows("SELECT pg_typeof(current_schemas(false)), pg_typeof((current_schemas(true))[1])"))
        .containsExactly("name[]|name");
    assertThat(rows("SELECT pg_typeof(s), s FROM unnest(current_schemas(false)) AS u(s)")).containsExactly("name|public");
  }

  @Test
  void schemaNamesStillWorkInQueriesAndStoredResults() {
    assertThat(rows("SELECT * FROM (SELECT current_schemas(false) AS s) q WHERE 'public' = ANY (q.s)"))
        .containsExactly("[\"public\"]");
    database.command("postgresql", "CREATE TABLE saved AS SELECT current_schemas(false) AS names, (current_schemas(false))[1] AS first_name")
        .close();
    assertThat(rows("SELECT names, first_name FROM saved")).containsExactly("[\"public\"]|public");
    assertThat(rows("WITH RECURSIVE r(s, n) AS (SELECT (SELECT current_schemas(false)), 1 UNION ALL"
        + " SELECT s || 'x'::text, n + 1 FROM r WHERE n < 3) SELECT cardinality(s) FROM r ORDER BY n"))
        .containsExactly("1", "2", "3");
  }

  private List<String> rows(final String sql) {
    return Answers.rows(database, sql);
  }
}
