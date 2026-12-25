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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Enum literals of a {@code UNION}, the zero of {@code jsonb} with a large exponent, {@code jsonpath::text}, and the names of the
 * sequences of serial columns (fork issue #733). The answers are those of PostgreSQL 18.
 */
class SmallDifferencesOfLiteralsAndNamesTest extends TestHelper {

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  @Test
  void anEnumLiteralOfASetOperationIsReadThoughNoRowOfItComes() {
    run("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    for (final String sql : new String[] { "SELECT 'ok'::mood UNION SELECT 'zz' WHERE false",
        "SELECT 'zz' WHERE false UNION SELECT 'ok'::mood", "SELECT 'ok'::mood EXCEPT SELECT 'zz' WHERE false" })
      assertThatThrownBy(() -> rows(sql), sql).hasMessageContaining("invalid input value for enum mood: \"zz\"");
    assertThat(rows("SELECT 'ok'::mood UNION SELECT 'sad' WHERE false")).containsExactly("ok");
  }

  @Test
  void aZeroOfJsonbHasNoExponentTooLarge() {
    assertThat(rows("SELECT '[0e1000000000]'::jsonb::text")).containsExactly("[0]");
    assertThat(rows("SELECT '0.0e1000000000'::jsonb::text")).containsExactly("0");
    assertThat(rows("SELECT '0.000e2'::jsonb::text")).containsExactly("0.0");
    assertThatThrownBy(() -> rows("SELECT '0e1073741824'::jsonb")).hasMessageContaining("out of range");
    assertThatThrownBy(() -> rows("SELECT '1e1000000000'::jsonb")).hasMessageContaining("out of range");
  }

  @Test
  void aJsonpathHasATextForm() {
    assertThat(rows("SELECT '$.a'::jsonpath::text")).containsExactly("$.\"a\"");
    assertThat(rows("SELECT '$.a'::jsonpath::varchar(2)")).containsExactly("$.");
    assertThat(rows("SELECT 'x' || '$.a'::jsonpath")).containsExactly("x$.\"a\"");
    assertThat(rows("SELECT 'strict $.a ? (@ >= 1 && @ <= 2 || !(@ <> 3)).b[0, last - 2]'::jsonpath::text"))
        .containsExactly("strict $.\"a\"?(@ >= 1 && @ <= 2 || !(@ != 3)).\"b\"[0,last - 2]");
    // a long chain is printed without recursion
    assertThat(rows("SELECT '1 == 1" + " && 1 == 1".repeat(50_000) + "'::jsonpath::text").get(0)).endsWith("&& 1 == 1)");
  }

  @Test
  void aLiteralOfARecursiveTermIsReadInTheTypeOfItsColumn() {
    run("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    assertThatThrownBy(() -> rows("WITH RECURSIVE r(m) AS (SELECT 'ok'::mood UNION SELECT 'zz' FROM r WHERE false) SELECT * FROM r"))
        .hasMessageContaining("invalid input value for enum mood: \"zz\"");
    assertThat(rows("SELECT m::text, n FROM (WITH RECURSIVE r(m, n) AS (SELECT 'ok'::mood, 1 UNION ALL "
        + "SELECT 'sad', n + 1 FROM r WHERE n < 3) SELECT * FROM r) x ORDER BY n")).containsExactly("ok|1", "sad|2", "sad|3");
    assertThat(rows("WITH RECURSIVE r(m, n) AS (SELECT 1, 1 UNION ALL SELECT '2', n + 1 FROM r WHERE n < 2) "
        + "SELECT m + 1 FROM r ORDER BY n")).containsExactly("2", "3");
    assertThat(rows("WITH RECURSIVE r(m, n) AS (SELECT 1, 1 UNION ALL SELECT NULL, n + 1 FROM r WHERE n < 2) "
        + "SELECT m FROM r ORDER BY n")).containsExactly("1", "null");
    assertThat(rows("WITH RECURSIVE r(m, n) AS (SELECT 'a'::text, 1 UNION ALL SELECT 'b', n + 1 FROM r WHERE n < 2) "
        + "SELECT m FROM r ORDER BY n")).containsExactly("a", "b");
  }

  /** A literal has no modifier, so it does not go into a column that has one. */
  @Test
  void aLiteralOfARecursiveTermDoesNotTakeAModifier() {
    run("CREATE TABLE v (s varchar(3))");
    database.transaction(() -> run("INSERT INTO v VALUES ('a')"));
    for (final String anchor : new String[] { "SELECT 'a'::varchar(3), 1", "SELECT s, 1 FROM v", "SELECT 1.5::numeric(5,2), 1",
        "SELECT '2020-01-01'::timestamp(0), 1", "SELECT '2020-01-01 00:00:00Z'::timestamptz(0), 1", "SELECT '10:00'::time(0), 1",
        "SELECT '[1,2,3]'::vector(3), 1" })
      for (final String literal : new String[] { "'12345678'", "NULL" }) {
        final String sql = "WITH RECURSIVE r(s, n) AS (" + anchor + " UNION ALL SELECT " + literal
            + ", n + 1 FROM r WHERE n < 2) SELECT s FROM r";
        assertThatThrownBy(() -> rows(sql), sql)
            .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("42804"));
      }
    assertThat(rows("WITH RECURSIVE r(s, n) AS (SELECT 'a'::varchar, 1 UNION ALL SELECT 'abcdefgh', n + 1 FROM r WHERE n < 2) "
        + "SELECT s FROM r ORDER BY n")).containsExactly("a", "abcdefgh");
    assertThat(rows("WITH RECURSIVE r(s, n) AS (SELECT '10:00'::time, 1 UNION ALL SELECT '10:00:00.5', n + 1 FROM r WHERE n < 2) "
        + "SELECT s::text FROM r ORDER BY n")).containsExactly("10:00:00", "10:00:00.5");
    for (final String anchor : new String[] { "1.5", "round(1.5, 1)", "'2020-01-01'::timestamp", "now()", "'[1,2]'::vector" })
      assertThat(rows("WITH RECURSIVE r(s, n) AS (SELECT " + anchor + ", 1 UNION ALL SELECT NULL, n + 1 FROM r WHERE n < 2) "
          + "SELECT s IS NULL FROM r ORDER BY n")).as(anchor).containsExactly("false", "true");
  }

  @Test
  void aStoredPathThatTheInputRefusesIsStillRead() {
    run("CREATE TABLE p (path jsonpath)");
    database.transaction(() -> database.command("sql", "INSERT INTO p SET path = '@.a'").close());
    assertThat(rows("SELECT path FROM p")).containsExactly("@.\"a\"");
    assertThat(rows("SELECT jsonb_path_exists('{\"a\":1}'::jsonb, path) FROM p")).hasSize(1);
  }

  /** What PostgreSQL refuses has no text form. */
  @Test
  void aTextThatIsNoJsonpathIsRefused() {
    for (final String path : new String[] { "@", "@.a", "exists(@)", "TRUE", "$ == True", "$ == Null", "$.1a", "$.1" })
      assertThatThrownBy(() -> rows("SELECT '" + path + "'::jsonpath::text"), path)
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("42601"));
    assertThat(rows("SELECT '$.TRUE ? (@ == true)'::jsonpath::text")).containsExactly("$.\"TRUE\"?(@ == true)");
  }

  @Test
  void aDroppedColumnHoldsNoSequenceNameAndAKeyMayNotHaveOne() {
    run("CREATE TABLE d (a integer, id serial)");
    database.command("sql", "DROP PROPERTY d.id").close();
    run("ALTER TABLE d ADD COLUMN id serial");
    assertThat(rows("SELECT pg_get_serial_sequence('d', 'id')")).containsExactly("public.d_id_seq");
    for (final String sql : new String[] { "CREATE TABLE t (id serial, CONSTRAINT t_id_seq UNIQUE (id))",
        "CREATE TABLE t (id serial, a integer CONSTRAINT t_id_seq PRIMARY KEY)" })
      assertThatThrownBy(() -> run(sql), sql).hasStackTraceContaining("relation \"t_id_seq\" already exists");
  }

  @Test
  void theSequenceOfASerialColumnIsARelation() {
    run("CREATE TABLE l (k integer)");
    run("CREATE TABLE ser (id serial)");
    for (final String sql : new String[] { "CREATE INDEX ser_id_seq ON l (k)", "CREATE TABLE ser_id_seq (a integer)",
        "CREATE VIEW ser_id_seq AS SELECT 1", "CREATE SEQUENCE ser_id_seq", "ALTER TABLE l RENAME TO ser_id_seq" })
      assertThatThrownBy(() -> run(sql), sql).hasStackTraceContaining("relation \"ser_id_seq\" already exists");
  }

  @Test
  void aSerialColumnWhoseSequenceNameIsTakenGetsANumber() {
    run("CREATE TABLE q_id_seq (a integer)");
    run("CREATE TABLE q (id serial)");
    assertThat(rows("SELECT pg_get_serial_sequence('q', 'id')")).containsExactly("public.q_id_seq1");
    database.transaction(() -> run("INSERT INTO q DEFAULT VALUES"));
    assertThat(rows("SELECT id FROM q")).containsExactly("1");

    run("CREATE TABLE ac (a integer)");
    run("CREATE INDEX ac_b_seq ON ac (a)");
    run("ALTER TABLE ac ADD COLUMN b serial");
    assertThat(rows("SELECT pg_get_serial_sequence('ac', 'b')")).containsExactly("public.ac_b_seq1");
  }
}
