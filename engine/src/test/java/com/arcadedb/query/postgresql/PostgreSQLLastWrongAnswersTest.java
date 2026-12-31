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
 * Answers that PostgreSQL's regression files showed to differ (fork issues #557, #562 and #639). Each expected value and SQLSTATE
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

  @Test
  void subscriptsOfTheWrongTypeOrNumberAreRefusedWithTheCodesOfPostgreSQL() {
    refused("SELECT ('[1,2]'::jsonb)[1.0]", "42804");
    refused("SELECT ('[1,2]'::jsonb)[1::bigint]", "42804");
    refused("SELECT ('[1,2]'::jsonb)[true]", "42804");
    assertThat(one("SELECT (('[1,2]'::jsonb)['1'])::text")).isEqualTo("2");
    refused("SELECT ('{}'::int[])[1][2][3][4][5][6][7]", "54000");
    assertThatThrownBy(() -> one("SELECT ('{}'::int[])[1][2][3][4][5][6][7][8]")).hasMessageContaining("dimensions (8)");
    // a jsonb value has no such limit
    assertThat(one("SELECT ('[[[[[[[7]]]]]]]'::jsonb)[0][0][0][0][0][0][0]::text")).isEqualTo("7");
  }

  @Test
  void aLiteralBesideAnElementIsAnArrayOfItsType() {
    assertThat(one("SELECT array_remove('{1,2,2}', 2)::text")).isEqualTo("{1}");
    assertThat(one("SELECT array_append('{1,2}', 3)::text")).isEqualTo("{1,2,3}");
    assertThat(one("SELECT array_position('{1,2}', 2)::text")).isEqualTo("2");
    assertThat(one("SELECT array_prepend(0, '{1}')::text")).isEqualTo("{0,1}");
    assertThat(one("SELECT array_remove('{1,2}', 2.5)::text")).isEqualTo("{1,2}");
    refused("SELECT array_remove('{{1,2,2},{1,4,3}}', 2)", "0A000");
    refused("SELECT array_remove('nope', 2)", "22P02");
    assertThat(one("SELECT array_cat('{1,2}', ARRAY[3])::text")).isEqualTo("{1,2,3}");
    assertThat(one("SELECT array_cat(ARRAY[3], '{1,2}')::text")).isEqualTo("{3,1,2}");
    assertThat(one("SELECT array_cat('{1,2}', '{3}')::text")).isEqualTo("{1,2,3}");
  }

  @Test
  void selectIntoInAViewIsNotSupported() {
    refused("CREATE VIEW v AS SELECT 1 INTO t9", "0A000");
    refused("CREATE VIEW v AS (SELECT 1 INTO t9)", "0A000");
    refused("CREATE VIEW v AS WITH w AS (SELECT 1) SELECT * INTO t9 FROM w", "0A000");
    refused("CREATE VIEW v AS SELECT 1 INTO t9 UNION SELECT 2", "0A000");
    refused("CREATE VIEW v AS SELECT 1 UNION SELECT 2 INTO t9", "42601");
    refused("CREATE VIEW v AS VALUES ((SELECT 1 INTO t9))", "42601");
    refused("CREATE VIEW v AS SELECT * FROM (SELECT 1 INTO t9) s", "42601");
  }

  // merge.sql: a NULL or a string literal in a MERGE takes the type of its column
  @Test
  void aLiteralInAMergeTakesTheTypeOfItsColumn() {
    database.command("postgresql", "CREATE TABLE target (tid integer PRIMARY KEY, balance integer)");
    database.command("postgresql", "CREATE TABLE source (sid integer, delta integer)");
    database.command("postgresql", "INSERT INTO source VALUES (4, 40)");
    database.command("postgresql", "MERGE INTO target t USING source s ON t.tid = s.sid WHEN NOT MATCHED THEN INSERT VALUES (4, NULL)");
    assertThat(one("SELECT count(*) FROM target WHERE tid = 4 AND balance IS NULL")).isEqualTo("1");
    database.command("postgresql", "MERGE INTO target t USING source s ON t.tid = s.sid WHEN MATCHED THEN UPDATE SET balance = '7'");
    assertThat(one("SELECT balance FROM target")).isEqualTo("7");
    database.command("postgresql", "INSERT INTO source VALUES (5, 1), (5, 2)");
    refused("MERGE INTO target t USING source s ON t.tid = s.sid WHEN NOT MATCHED THEN INSERT VALUES (5, NULL)", "23505");
    refused("MERGE INTO target t USING source s ON t.tid = s.sid WHEN MATCHED THEN UPDATE SET balance = 'x'", "22P02");
    database.command("postgresql", "UPDATE target t SET balance = NULL FROM source s WHERE t.tid = s.sid AND s.sid = 4");
    assertThat(one("SELECT count(*) FROM target WHERE balance IS NULL")).isEqualTo("1");
    database.command("postgresql", "UPDATE target t SET balance = '9' FROM source s WHERE t.tid = s.sid AND s.sid = 4");
    assertThat(one("SELECT balance FROM target")).isEqualTo("9");
  }

  // the literal is read when the statement is planned, so no row has to reach it
  @Test
  void aBadLiteralIsRefusedAlsoWhenNoRowIsWritten() {
    database.command("postgresql", "CREATE TABLE target (tid integer PRIMARY KEY, balance integer, name varchar(3), day date)");
    database.command("postgresql", "CREATE TABLE source (sid integer)");
    final String merge = "MERGE INTO target t USING source s ON t.tid = s.sid WHEN ";
    refused(merge + "MATCHED THEN UPDATE SET balance = 'x'", "22P02");
    refused(merge + "NOT MATCHED THEN INSERT (tid, day) VALUES (1, 'nope')", "22007");
    refused("UPDATE target t SET balance = 'x' FROM source s WHERE t.tid = s.sid", "22P02");
    refused("UPDATE target SET balance = 'x'", "22P02");
    refused("UPDATE target SET name = 'abcd'", "22001");
    database.command("postgresql", "UPDATE target SET balance = '7', name = 'abc   ', day = '2026-01-02'");
    database.command("postgresql", merge + "MATCHED THEN UPDATE SET balance = '7', name = NULL");
  }

  // PostgreSQL answers 42P07 and 26000 here; the language has no SQL-level prepared statements and says so
  @Test
  void createTableAsExecuteIsNotSupported() {
    refused("CREATE TABLE as1 AS EXECUTE select1", "0A000");
    refused("CREATE TABLE as1 (a) AS EXECUTE select1", "0A000");
  }

  // only an item that reads the target is 42P10; another missing name keeps its own code
  @Test
  void anItemOfUpdateFromThatMissesAnotherNameKeepsItsCode() {
    database.command("postgresql", "CREATE TABLE t (a int, b int)");
    refused("UPDATE t SET a = 1 FROM LATERAL (SELECT no_such_column) s", "42703");
    refused("UPDATE t SET a = 1 FROM LATERAL (SELECT 1) s, LATERAL (SELECT no_such_column) r", "42703");
    refused("UPDATE t SET a = 1 FROM LATERAL (SELECT nosuch.a) s", "42P01");
    refused("UPDATE t SET a = 1 FROM generate_series(1, nosuch) g", "42703");
    refused("DELETE FROM t USING LATERAL (SELECT no_such_column) s", "42703");
    refused("UPDATE t SET a = 1 FROM LATERAL (SELECT t.a) s", "42P10");
    refused("UPDATE t SET a = 1 FROM LATERAL (SELECT a) s", "42P10");
    refused("UPDATE t AS u SET a = 1 FROM LATERAL (SELECT u.a) s", "42P10");
    refused("UPDATE t SET a = 1 FROM generate_series(1, t.a) g", "42P10");
    refused("DELETE FROM t USING LATERAL (SELECT t.a) s", "42P10");
  }
}
