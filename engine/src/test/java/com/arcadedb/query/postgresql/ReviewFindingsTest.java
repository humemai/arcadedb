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
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The confirmed findings of the review of the language (fork issue #651). Each expected value and SQLSTATE is the answer of
 * PostgreSQL 18.
 */
class ReviewFindingsTest extends TestHelper {
  private List<String> rows(final String sql, final Object... parameters) {
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = database.command("postgresql", sql, parameters)) {
      while (rows.hasNext()) {
        final Result row = rows.next();
        final List<Object> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(row.getProperty(name));
        out.add(values.size() == 1 ? String.valueOf(values.get(0)) : values.toString());
      }
    }
    return out;
  }

  private String one(final String sql, final Object... parameters) {
    return rows(sql, parameters).get(0);
  }

  private void refused(final String sql, final String sqlState) {
    assertThatThrownBy(() -> rows(sql)).as(sql).satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo(sqlState));
  }

  private void write(final String sql, final Object... parameters) {
    database.transaction(() -> rows(sql, parameters));
  }

  @Test
  void twoEnumTypesDoNotMix() {
    rows("CREATE TYPE first AS ENUM ('a', 'b')");
    rows("CREATE TYPE second AS ENUM ('x', 'y')");
    for (final String sql : List.of("SELECT greatest('a'::first, 'y'::second)",
        "SELECT case when true then 'a'::first else 'y'::second end", "SELECT coalesce('a'::first, 'y'::second)",
        "SELECT 'a'::first UNION ALL SELECT 'y'::second"))
      refused(sql, "42846");
    assertThat(rows("SELECT 'a'::first UNION ALL SELECT 'b'::first")).containsExactly("a", "b");
  }

  @Test
  void arraysOfTwoElementTypesConcatenate() {
    assertThat(one("SELECT array_cat(ARRAY[1], ARRAY[2.5])")).isEqualTo("[1, 2.5]");
    assertThat(one("SELECT array_cat(ARRAY[1]::int[], ARRAY[2]::bigint[])")).isEqualTo("[1, 2]");
    refused("SELECT array_cat(ARRAY[1], ARRAY['a'::text])", "0A000");
    assertThat(rows("SELECT ARRAY[1] UNION ALL SELECT '{2}'")).containsExactly("[1]", "[2]");
    assertThat(rows("SELECT '{1}' UNION SELECT ARRAY[1]")).containsExactly("[1]");
  }

  @Test
  void datePartReadsTheUnitOfEachRow() {
    assertThat(rows("SELECT date_part(u, timestamp '2020-05-06 07:08:09') FROM (VALUES ('year'), ('month'), (NULL)) v(u)"))
        .containsExactly("2020.0", "5.0", "null");
  }

  @Test
  void statementTimestampIsOneValueForTheStatement() throws InterruptedException {
    assertThat(one("SELECT statement_timestamp() = statement_timestamp()")).isEqualTo("true");
    assertThat(one("SELECT statement_timestamp() = now()")).isEqualTo("true");
    database.begin();
    try {
      final String begun = one("SELECT now()");
      Thread.sleep(2);
      assertThat(one("SELECT now()")).isEqualTo(begun);
      assertThat(one("SELECT statement_timestamp() > now()")).isEqualTo("true");
    } finally {
      database.rollback();
    }
  }

  @Test
  void convertFromRefusesBytesThatAreNoUtf8() {
    for (final String bytes : List.of("c328", "eda080", "c080", "00", "61f09f"))
      refused("SELECT convert_from('\\x" + bytes + "'::bytea, 'UTF8')", "22021");
    assertThat(one("SELECT convert_from('\\x61f09f9880'::bytea, 'UTF8')")).isEqualTo("a😀");
  }

  @Test
  void aNumericOutOfRangeIsRefused() {
    for (final String sql : List.of("SELECT '1e1000000000'::numeric", "SELECT '1e1000000000'::numeric::int",
        "SELECT '1e10000000000'::numeric", "SELECT '1e131072'::numeric", "SELECT '1e-20000'::numeric"))
      refused(sql, "22003");
    assertThat(one("SELECT length(('1e131071'::numeric)::text)")).isEqualTo("131072");
    assertThat(one("SELECT '0e1000000000'::numeric = 0")).isEqualTo("true");
  }

  @Test
  void roundAndTruncClampTheScale() {
    assertThat(one("SELECT length(round(1.5, 20000)::text)")).isEqualTo("16385");
    assertThat(one("SELECT length(trunc(1.5, 2147483647)::text)")).isEqualTo("16385");
    assertThat(one("SELECT round(1.5, -2147483648) = 0 AND trunc(15, -2147483648) = 0")).isEqualTo("true");
  }

  @Test
  void separatorsOfAFormatTakeNoLetterOfTheText() {
    for (final String[] each : new String[][] { { "2000JUN", "YYYY///MON" }, { "2000 JUN", "YYYY///MON" },
        { "2000JUN", "YYYY MON" }, { "2000-JUN", "YYYY///MON" }, { "2000 //JUN", "YYYY///MON" }, { "2000JUN", "YYYY/MON" } })
      assertThat(one("SELECT to_date('" + each[0] + "', '" + each[1] + "')")).as(each[0] + " " + each[1]).isEqualTo("2000-06-01");
    refused("SELECT to_date('2000/x/JUN', 'YYYY///MON')", "22007");
    refused("SELECT to_date('2000//JUN', 'YYYY MON')", "22007");
  }

  @Test
  void jsonpathStartsWithAndSilentErrors() {
    assertThat(one("SELECT jsonb_path_query_array('\"abc\"', '$ ? (@ starts with $p)', '{\"p\":[\"a\"]}')::text")).isEqualTo("[]");
    assertThat(one("SELECT jsonb_path_query_array('[{\"a\":1},{\"b\":2}]', 'strict $[*].a', '{}', true)::text")).isEqualTo("[1]");
    assertThat(one("SELECT jsonb_path_query_first('[{\"a\":1},{\"b\":2}]', 'strict $[*].a', '{}', true)::text")).isEqualTo("1");
    assertThat(one("SELECT jsonb_path_match('[{\"a\":true},{\"b\":2}]', 'strict $[*].a', '{}', true)")).isEqualTo("true");
    assertThat(one("SELECT jsonb_path_exists('[{\"a\":1},{\"b\":2}]', 'strict $[*].a', '{}', true) IS NULL")).isEqualTo("true");
  }

  @Test
  void aBoundSqlTimestampKeepsItsMicroseconds() {
    rows("CREATE TABLE stamps (a timestamp)");
    write("INSERT INTO stamps VALUES ($1)", Timestamp.from(Instant.parse("2020-01-02T03:04:05.123456Z")));
    assertThat(one("SELECT a::text FROM stamps")).isEqualTo("2020-01-02 03:04:05.123456");
  }

  @Test
  void renamingAnEnumLabelRenamesEveryColumnAndDefault() {
    rows("CREATE TYPE mood AS ENUM ('a', 'b')");
    rows("CREATE TABLE m (id int, x mood DEFAULT 'a', y mood)");
    rows("CREATE TABLE n (z mood DEFAULT 'a'::mood, w mood)");
    write("INSERT INTO m VALUES (1, 'a', 'a'), (2, 'b', 'a')");
    write("INSERT INTO n VALUES ('a', 'a')");

    rows("BEGIN");
    rows("ALTER TYPE mood RENAME VALUE 'a' TO 'q'");
    rows("ROLLBACK");
    write("INSERT INTO m (id) VALUES (3)");
    assertThat(rows("SELECT id, x::text, y::text FROM m ORDER BY id")).containsExactly("[1, a, a]", "[2, b, a]", "[3, a, null]");

    rows("ALTER TYPE mood RENAME VALUE 'a' TO 'z'");
    write("INSERT INTO m (id) VALUES (4)");
    write("INSERT INTO n (w) VALUES ('b')");
    assertThat(rows("SELECT id, x::text, y::text FROM m ORDER BY id")).containsExactly("[1, z, z]", "[2, b, z]", "[3, z, null]",
        "[4, z, null]");
    assertThat(rows("SELECT z::text, w::text FROM n")).containsExactlyInAnyOrder("[z, z]", "[z, b]");
  }

  /** Such an index holds words: an equality on the whole text does not read it. */
  @Test
  void anEqualityDoesNotReadAFullTextIndex() {
    rows("CREATE TABLE texts (id int PRIMARY KEY, s text)");
    database.command("sql", "CREATE INDEX ON texts (s) FULL_TEXT").close();
    write("INSERT INTO texts VALUES (1, ''), (2, '!!!'), (3, 'two words'), (4, 'words'), (5, 'Two Words')");
    for (final String[] each : new String[][] { { "", "1" }, { "!!!", "2" }, { "two words", "3" }, { "words", "4" } }) {
      assertThat(rows("SELECT id FROM texts WHERE s = '" + each[0] + "'")).as(each[0]).containsExactly(each[1]);
      assertThat(rows("SELECT t.id FROM (VALUES ('" + each[0] + "')) v(w) JOIN texts t ON t.s = v.w")).as(each[0])
          .containsExactly(each[1]);
    }
    assertThat(rows("EXPLAIN SELECT id FROM texts WHERE s = 'words'").toString()).doesNotContain("FETCH FROM INDEX");
    // the index that holds the values is read, whichever was made first
    rows("CREATE INDEX texts_s ON texts (s)");
    assertThat(rows("EXPLAIN SELECT id FROM texts WHERE s = '!!!'").toString()).contains("FETCH FROM INDEX");
    assertThat(rows("SELECT id FROM texts WHERE s = '!!!'")).containsExactly("2");
    // a unique one that the rows do not allow fails, and leaves the FULL_TEXT index alone
    rows("DROP INDEX texts_s");
    write("INSERT INTO texts VALUES (6, 'words')");
    refused("CREATE UNIQUE INDEX texts_u ON texts (s)", "23505");
    assertThat(database.getSchema().getType("texts").getAllIndexes(false)).extracting(index -> index.getType().name())
        .contains("FULL_TEXT");
    assertThat(rows("SELECT id FROM texts WHERE s = '!!!'")).containsExactly("2");
  }

  @Test
  void aViewDoesNotTakeTheNameOfAnIndex() {
    rows("CREATE TABLE vt (a int)");
    rows("CREATE INDEX vidx ON vt (a)");
    refused("CREATE VIEW vidx AS SELECT 1 AS one", "42P07");
    refused("CREATE OR REPLACE VIEW vidx AS SELECT 1 AS one", "42809");
  }

  @Test
  void alterSequenceLosesNoNextval() throws InterruptedException {
    rows("CREATE SEQUENCE sq");
    final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
    final List<String> twice = Collections.synchronizedList(new ArrayList<>());
    final AtomicBoolean done = new AtomicBoolean();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Thread taker = new Thread(() -> {
      try {
        while (!done.get()) {
          final String value = one("SELECT nextval('sq')");
          if (!seen.add(value))
            twice.add(value);
        }
      } catch (final Throwable e) {
        failure.set(e);
      }
    });
    taker.start();
    try {
      for (int i = 0; i < 300; i++)
        rows("ALTER SEQUENCE sq INCREMENT BY 1");
    } finally {
      done.set(true);
      taker.join();
    }
    assertThat(failure.get()).isNull();
    assertThat(twice).isEmpty();
  }

  @Test
  void aJsonNullAndASqlNullOfABoundListAnswerAlike() {
    final List<Object> json = Arrays.asList(1, JSONObject.NULL);
    final List<Object> sql = Arrays.asList(1, null);
    for (final String statement : List.of("SELECT ($1::int[])[2] IS NULL", "SELECT ($1::jsonb)::text"))
      assertThat(rows(statement, (Object) json)).isEqualTo(rows(statement, (Object) sql));
  }

  @Test
  void aRenamedEnumLabelIsRenamedInTheShownDefaults() {
    rows("CREATE TYPE feel AS ENUM ('a', 'b')");
    rows("CREATE TABLE feels (x feel DEFAULT 'a'::feel, y feel DEFAULT 'a', z feel DEFAULT 'b')");
    rows("ALTER TYPE feel RENAME VALUE 'a' TO 'z'");
    assertThat(rows("SELECT column_default FROM information_schema.columns WHERE table_name = 'feels' ORDER BY ordinal_position"))
        .containsExactly("'z'::feel", "'z'::feel", "'b'::feel");
  }

  @Test
  @Timeout(60)
  void aNumberOutOfRangeIsRefused() {
    for (final String sql : new String[] { "SELECT 1e1000000000", "SELECT 1e-20000", "SELECT 1e131072 > 1", "SELECT 1e100000000 > 1",
        "SELECT 0e-1000000000", "SELECT 0e-20000", "SELECT '0e-1000000000'::numeric", "SELECT '0e-16384'::numeric",
        "SELECT '0.0e-16383'::numeric", "SELECT '0e2147483647'::numeric", "SELECT '$ ? (@ == 1e1000000000)'::jsonpath",
        "SELECT '$ ? (@ == 0e-1000000000)'::jsonpath" })
      refused(sql, "22003");
    assertThat(one("SELECT 0e1000000000")).isEqualTo("0");
    assertThat(one("SELECT '0e1000000000'::numeric")).isEqualTo("0");
    assertThat(one("SELECT '0e-16383'::numeric = 0")).isEqualTo("true");
  }

  @Test
  void aRelationNameIsTakenOnce() {
    rows("CREATE TABLE ins_a (a int)");
    rows("CREATE TABLE other (a int)");
    rows("CREATE INDEX ins_a_idx ON ins_a (a)");
    rows("CREATE VIEW v1 AS SELECT 1 AS one");
    rows("CREATE SEQUENCE s1");
    for (final String sql : new String[] { "CREATE INDEX v1 ON ins_a (a)", "CREATE INDEX s1 ON ins_a (a)",
        "CREATE TABLE ins_a_idx (x int)", "CREATE TABLE s1 (x int)", "CREATE SEQUENCE ins_a_idx", "CREATE VIEW ins_a_idx AS SELECT 1",
        "CREATE VIEW s1 AS SELECT 1", "ALTER TABLE other RENAME TO ins_a_idx", "ALTER TABLE other RENAME TO v1",
        "ALTER TABLE other RENAME TO s1", "ALTER SEQUENCE s1 RENAME TO ins_a_idx", "ALTER SEQUENCE s1 RENAME TO v1" })
      refused(sql, "42P07");
    rows("CREATE TABLE IF NOT EXISTS ins_a_idx (x int)");
    rows("CREATE TABLE IF NOT EXISTS s1 (x int)");
    rows("CREATE SEQUENCE IF NOT EXISTS ins_a_idx");
    rows("CREATE INDEX IF NOT EXISTS v1 ON ins_a (a)");
    assertThat(database.getSchema().existsType("ins_a_idx")).isFalse();
    assertThat(database.getSchema().existsType("s1")).isFalse();
  }

  @Test
  void aKeyStandsBesideAFullTextIndex() {
    rows("CREATE TABLE ft (s text NOT NULL, t text NOT NULL)");
    database.command("sql", "CREATE INDEX ON ft (s) FULL_TEXT").close();
    database.command("sql", "CREATE INDEX ON ft (t) FULL_TEXT").close();
    write("INSERT INTO ft VALUES ('x', 'x'), ('x', 'y')");
    // a key that the rows do not allow leaves the FULL_TEXT index alone
    refused("ALTER TABLE ft ADD UNIQUE (s)", "23505");
    rows("ALTER TABLE ft ADD PRIMARY KEY (t)");
    assertThatThrownBy(() -> write("INSERT INTO ft VALUES ('z', 'y')"))
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("23505"));
    write("DELETE FROM ft WHERE t = 'y'");
    rows("ALTER TABLE ft ADD UNIQUE (s)");
    assertThatThrownBy(() -> write("INSERT INTO ft VALUES ('x', 'w')"))
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("23505"));
    assertThat(database.getSchema().getType("ft").getAllIndexes(false)).extracting(index -> index.getType().name())
        .containsExactlyInAnyOrder("FULL_TEXT", "FULL_TEXT", "LSM_TREE", "LSM_TREE");
  }

  @Test
  void whiteSpaceBeforeTheFirstNodeOfAFormatIsSkipped() {
    assertThat(one("SELECT to_date(' (2024)', '(YYYY)')::text")).isEqualTo("2024-01-01");
    assertThat(one("SELECT to_date(' -2024', '-YYYY')::text")).isEqualTo("2024-01-01");
    assertThat(one("SELECT to_date('   /2024', '/YYYY')::text")).isEqualTo("2024-01-01");
    assertThat(one("SELECT to_date('  (2024)', ' (YYYY)')::text")).isEqualTo("2024-01-01");
    assertThat(one("SELECT to_date('  2024', 'YYYY')::text")).isEqualTo("2024-01-01");
    assertThat(one("SELECT to_timestamp(' (2024) 03', '(YYYY) MM')::date::text")).isEqualTo("2024-03-01");
    // the skipped space stands for the quoted text, so the year begins at the x
    refused("SELECT to_date('  x2024', '\"x\"YYYY')", "22007");
  }

  @Test
  void aSetOperationOfArraysAsksTheirElements() {
    for (final String operation : new String[] { "UNION", "UNION ALL", "INTERSECT", "EXCEPT" })
      refused("SELECT ARRAY[1] " + operation + " SELECT ARRAY['a']", "42846");
    assertThat(rows("SELECT ARRAY[1] UNION SELECT ARRAY[2::bigint]")).containsExactlyInAnyOrder("[1]", "[2]");
    assertThat(rows("SELECT ARRAY[1] UNION SELECT ARRAY[1::bigint]")).containsExactly("[1]");
    assertThat(rows("SELECT ARRAY[1] INTERSECT SELECT ARRAY[1::numeric]")).containsExactly("[1]");
    assertThat(one("SELECT pg_typeof(u)::text FROM (SELECT ARRAY[1] AS u UNION SELECT ARRAY[2::numeric]) q LIMIT 1"))
        .isEqualTo("numeric[]");
    assertThat(rows("SELECT ARRAY['a'] UNION SELECT ARRAY['b'::varchar]")).containsExactlyInAnyOrder("[a]", "[b]");
  }

  /** The type of {@code NULLIF} and of a window {@code max} of an enum is that enum, which a {@code COALESCE} beside it asks for. */
  @Test
  void nullifAndAWindowKeepTheEnum() {
    rows("CREATE TYPE kept AS ENUM ('sad', 'ok')");
    rows("CREATE TABLE ke (id int, m kept)");
    write("INSERT INTO ke VALUES (1, 'sad'), (2, 'ok')");
    assertThat(rows("SELECT coalesce(nullif(m, 'sad'), m) FROM ke ORDER BY id")).containsExactly("sad", "ok");
    assertThat(rows("SELECT CASE WHEN id = 1 THEN m ELSE nullif(m, 'ok') END FROM ke ORDER BY id")).containsExactly("sad", "null");
    assertThat(rows("SELECT coalesce(max(m) OVER (), m) FROM ke ORDER BY id")).containsExactly("ok", "ok");
    assertThat(rows("SELECT pg_typeof(nullif(m, 'sad'))::text FROM ke ORDER BY id")).containsExactly("kept", "kept");
  }

  @Test
  void anUntypedLiteralBesideAnEnumIsALabelOfIt() {
    rows("CREATE TYPE tone AS ENUM ('a', 'b')");
    assertThat(one("SELECT greatest('a'::tone, null, 'b')::text")).isEqualTo("b");
    assertThat(one("SELECT coalesce(null, 'a'::tone, 'b')::text")).isEqualTo("a");
    assertThat(one("SELECT least('b'::tone, 'a')::text")).isEqualTo("a");
    assertThat(one("SELECT (CASE WHEN false THEN 'a'::tone ELSE 'b' END)::text")).isEqualTo("b");
    assertThat(one("SELECT greatest('a'::tone, 'b') > 'a'")).isEqualTo("true");
    refused("SELECT greatest('a'::tone, 'zz')", "22P02");
  }

  @Test
  void anUntypedLiteralInASetOperationIsALabelOfTheEnum() {
    rows("CREATE TYPE hue AS ENUM ('a', 'b')");
    assertThat(rows("SELECT u::text FROM (SELECT 'a'::hue AS u UNION SELECT 'b') q ORDER BY u")).containsExactly("a", "b");
    assertThat(rows("SELECT u::text FROM (SELECT 'b' AS u UNION SELECT 'a'::hue) q ORDER BY u")).containsExactly("a", "b");
    assertThat(rows("SELECT 'a'::hue UNION SELECT 'a'")).hasSize(1);
    refused("SELECT 'a'::hue UNION SELECT 'zz'", "22P02");
  }

  @Test
  void aLongJsonPathDoesNotExhaustTheStack() {
    assertThat(one("SELECT jsonb_path_query_array('[1]', ('$' || repeat('[*]', 100000))::jsonpath)::text")).isEqualTo("[1]");
    assertThat(one("SELECT ('$' || repeat('.a', 100000))::jsonpath")).startsWith("$").hasSizeGreaterThan(200_000);
  }

  @Test
  void aTextThatIsNoNumberIsASyntaxErrorOfJsonPath() {
    for (final String path : new String[] { "$ == 1.2.3", "1.2.3", "$ == 1e", "1e", "$ == .", ".", "$ == 1e+", "$ == -" })
      refused("SELECT '" + path + "'::jsonpath", "42601");
  }

  @Test
  void aViewOverAnotherRelationNamesItsKind() {
    rows("CREATE TABLE kt (a int)");
    rows("CREATE INDEX kix ON kt (a)");
    rows("CREATE SEQUENCE ks");
    rows("CREATE VIEW kv AS SELECT 1 AS one");
    for (final String[] each : new String[][] { { "ks", "DROP SEQUENCE" }, { "kix", "DROP INDEX" }, { "kt", "DROP TABLE" } }) {
      assertThatThrownBy(() -> rows("CREATE OR REPLACE VIEW " + each[0] + " AS SELECT 1 AS one"))
          .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("42809"))
          .hasMessageContaining("is not a view").hasMessageContaining(each[1]);
      refused("CREATE VIEW " + each[0] + " AS SELECT 1 AS one", "42P07");
    }
    for (final String sql : new String[] { "CREATE INDEX kv ON kt (a)", "CREATE INDEX ks ON kt (a)", "CREATE VIEW ks AS SELECT 1" })
      assertThatThrownBy(() -> rows(sql)).as(sql).hasStackTraceContaining("AlreadyExistsException")
          .satisfies(e -> assertThat(kindOfTheTaken(e)).isEqualTo(AlreadyExistsException.Kind.TYPE));
  }

  private static AlreadyExistsException.Kind kindOfTheTaken(final Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause())
      if (cause instanceof AlreadyExistsException taken)
        return taken.getKind();
    return null;
  }

  /** The FULL_TEXT index of a subtype stands beside the index over the values that it inherits. */
  @Test
  void anInheritedIndexIsFoundBesideAFullTextIndexOfTheSubtype() {
    database.command("sql", "CREATE DOCUMENT TYPE base").close();
    database.command("sql", "CREATE PROPERTY base.s STRING").close();
    database.command("sql", "CREATE DOCUMENT TYPE derived EXTENDS base").close();
    database.command("sql", "CREATE INDEX ON base (s) NOTUNIQUE").close();
    database.command("sql", "CREATE INDEX ON derived (s) FULL_TEXT").close();
    final int before = database.getSchema().getIndexes().length;
    rows("CREATE INDEX derived_s ON derived (s)");
    assertThat(database.getSchema().getIndexes()).hasSize(before);
    // it stays with the type that passes it down, and the FULL_TEXT index stays too
    refused("ALTER TABLE derived ADD UNIQUE (s)", "0A000");
    rows("DROP INDEX derived_s");
    assertThat(database.getSchema().getIndexes()).hasSize(before);
  }
}
