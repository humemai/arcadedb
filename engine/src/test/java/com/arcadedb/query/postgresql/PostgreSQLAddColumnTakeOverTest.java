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
import com.arcadedb.event.BeforeRecordUpdateListener;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fork issue #1135: ADD COLUMN takes over the values that records hold under a name the table does not declare. */
class PostgreSQLAddColumnTakeOverTest extends TestHelper {

  @BeforeEach
  void table() {
    run("postgresql", "CREATE TABLE person (id int PRIMARY KEY, name text)");
    run("postgresql", "INSERT INTO person VALUES (1, 'Ada'), (2, 'Bo')");
  }

  private List<String> run(final String language, final String statement) {
    final List<String> rows = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.command(language, statement)) {
        while (result.hasNext()) {
          final Result row = result.next();
          final StringBuilder text = new StringBuilder();
          for (final String name : row.getPropertyNames())
            text.append(text.isEmpty() ? "" : "|").append(String.valueOf((Object) row.getProperty(name)));
          rows.add(text.toString());
        }
      }
    });
    return rows;
  }

  private Object stored(final int id, final String property) {
    try (final ResultSet result = database.query("sql", "SELECT FROM person WHERE id = " + id)) {
      return result.next().getProperty(property);
    }
  }

  private void refused(final String statement, final String state) {
    assertThatThrownBy(() -> run("postgresql", statement)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo(state));
    assertThat(database.getSchema().getType("person").getPropertyIfExists("extra")).isNull();
    assertThat(database.getSchema().getType("person").getPropertyIfExists("meta")).isNull();
  }

  @Test
  void valuesBecomeReadable() {
    run("opencypher", "CREATE (:person {id: 3, name: 'Cy', nickname: 'C'})");

    run("postgresql", "ALTER TABLE person ADD COLUMN nickname text");

    assertThat(run("postgresql", "SELECT id, nickname FROM person ORDER BY id")).containsExactly("1|null", "2|null", "3|C");
    assertThat(stored(3, "nickname")).isEqualTo("C");
  }

  @Test
  void defaultAndNotNullApplyToTheRowsWithNoValue() {
    run("sql", "UPDATE person SET extra = 7 WHERE id = 1");

    refused("ALTER TABLE person ADD COLUMN extra int NOT NULL", "23502");
    run("postgresql", "ALTER TABLE person ADD COLUMN extra int NOT NULL DEFAULT 5");

    assertThat(run("postgresql", "SELECT extra FROM person ORDER BY id")).containsExactly("7", "5");
  }

  @Test
  void aValueOfTheKindIsStoredInTheType() {
    run("sql", "UPDATE person SET extra = 42 WHERE id = 1");

    run("postgresql", "ALTER TABLE person ADD COLUMN extra bigint");

    assertThat(stored(1, "extra")).isEqualTo(42L);
    assertThat(run("postgresql", "SELECT id FROM person WHERE extra = 42")).containsExactly("1");
  }

  @Test
  void valuesOfTheOtherTypes() {
    run("sql", "UPDATE person SET b = true, n = 1.25, f = 3, d = date('2026-03-04', 'yyyy-MM-dd'), t = date('2026-03-04 10:11:12', 'yyyy-MM-dd HH:mm:ss'), "
        + "doc = {\"a\": [1]}, w = 2.0, c = 'ab ' WHERE id = 1");

    run("postgresql", "ALTER TABLE person ADD COLUMN b boolean, ADD COLUMN n numeric(6,2), ADD COLUMN f float8, "
        + "ADD COLUMN d date, ADD COLUMN t timestamptz, ADD COLUMN doc jsonb, ADD COLUMN w int, ADD COLUMN c char(4)");

    assertThat(run("postgresql", "SELECT b, n, f, d, doc->'a'->>0, w, length(c), t IS NOT NULL FROM person WHERE id = 1"))
        .containsExactly("true|1.25|3.0|2026-03-04|1|2|2|true");
    assertThat(run("postgresql", "SELECT count(b), count(doc), count(t) FROM person")).containsExactly("1|1|1");
  }

  @Test
  void listsAndMaps() {
    run("opencypher", "MATCH (p:person {id: 1}) SET p.tags = ['a', 'b'], p.vec = [1.0, 2.0]");
    run("sql", "UPDATE person SET meta = {\"a\": 1} WHERE id = 1");
    refused("ALTER TABLE person ADD COLUMN meta text", "42804");
    run("postgresql", "ALTER TABLE person ADD COLUMN tags text[]");
    run("postgresql", "CREATE EXTENSION IF NOT EXISTS vector");
    run("postgresql", "ALTER TABLE person ADD COLUMN vec vector(2)");

    assertThat(run("postgresql", "SELECT id FROM person WHERE tags[2] = 'b' AND vec <-> '[1,2]' = 0"))
        .containsExactly("1");
  }

  @Test
  void theJsonNullOfADroppedColumnStays() {
    run("postgresql", "ALTER TABLE person ADD COLUMN doc jsonb");
    run("postgresql", "UPDATE person SET doc = 'null' WHERE id = 1");
    run("sql", "DROP PROPERTY person.doc");

    run("postgresql", "ALTER TABLE person ADD COLUMN doc jsonb");

    assertThat((Object) stored(1, "doc")).isEqualTo(JSONObject.NULL);
    assertThat(run("postgresql", "SELECT id FROM person WHERE doc = 'null'")).containsExactly("1");
  }

  @Test
  void aLinkAndASequenceAreRefused() {
    run("sql", "UPDATE person SET extra = (SELECT FROM person WHERE id = 2)[0].@rid WHERE id = 1");

    refused("ALTER TABLE person ADD COLUMN extra text", "42804");
    assertThatThrownBy(() -> run("postgresql", "ALTER TABLE person ADD COLUMN extra serial"))
        .isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
  }

  @Test
  void aValueOfAnotherKindOrThatWouldBeCutIsRefused() {
    final String[][] cases = { { "'42'", "int" }, { "'x'", "int" }, { "'true'", "boolean" }, { "5", "boolean" }, { "5", "text" },
        { "'2026-03-04'", "date" }, { "'now'", "timestamp" }, { "'{1}'", "int[]" }, { "['1']", "int[]" }, { "'plain'", "jsonb" },
        { "5", "jsonb" }, { "1.7", "int" }, { "3000000000", "int" }, { "[1.7]", "int[]" },
        { "[1.5, 2]", "bigint[]" }, { "[1.23456789012]", "real[]" }, { "[9007199254740993]", "float8[]" }, { "1.255", "numeric(6,2)" },
        { "1.23456789012", "real" }, { "9007199254740993", "float8" }, { "'abc  '", "varchar(3)" }, { "'abc  '", "char(3)" },
        { "'abcd'", "varchar(3)" }, { "datetime('2026-03-04T12:30:00Z')", "date" },
        { "datetime('2026-03-04T00:00:00+02:00')", "date" }, { "datetime('2026-03-04T12:30:00+02:00')", "timestamp" },
        { "[datetime('2026-03-04T12:30:00Z')]", "date[]" }, { "datetime('2026-03-04T12:30:00Z')", "time" },
        { "localdatetime('2026-03-04T12:30:00.123456')", "timestamp(3)" } };
    for (final String[] each : cases) {
      run("opencypher", "MATCH (p:person {id: 1}) SET p.extra = " + each[0]);
      final Object before = stored(1, "extra");
      assertThatThrownBy(() -> run("postgresql", "ALTER TABLE person ADD COLUMN extra " + each[1])).as(each[0] + " " + each[1])
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
              e -> assertThat(e.getSqlState()).as(each[0] + " " + each[1]).isEqualTo("42804"))
          .hasMessageContaining("Hint: ");
      assertThat(database.getSchema().getType("person").getPropertyIfExists("extra")).isNull();
      assertThat((Object) stored(1, "extra")).isEqualTo(before);
    }
  }

  @Test
  void theHintOfARefusalWorks() {
    run("sql", "UPDATE person SET extra = '42' WHERE id = 1");
    assertThatThrownBy(() -> run("postgresql", "ALTER TABLE person ADD COLUMN extra integer")).hasMessageContaining(
        "ALTER TABLE person ADD COLUMN extra text, then convert it: ALTER TABLE person ALTER COLUMN extra TYPE integer USING "
            + "extra::integer");
    run("postgresql", "ALTER TABLE person ADD COLUMN extra text");
    run("postgresql", "ALTER TABLE person ALTER COLUMN extra TYPE integer USING extra::integer");
    assertThat(run("postgresql", "SELECT extra + 1 FROM person WHERE id = 1")).containsExactly("43");

    run("sql", "CREATE VERTEX TYPE pet");
    run("sql", "CREATE VERTEX pet SET age = '3'");
    assertThatThrownBy(() -> run("postgresql", "ALTER TABLE pet ADD COLUMN age integer"))
        .hasMessageContaining("UPDATE pet SET new_column = age::integer");
    run("postgresql", "ALTER TABLE pet ADD COLUMN new_column integer");
    run("postgresql", "UPDATE pet SET new_column = age::integer");
    assertThat(run("postgresql", "SELECT new_column + 1 FROM pet")).containsExactly("4");
  }

  @Test
  void digitsBelowAMicrosecondAreNotCut() {
    final LocalDateTime time = LocalDateTime.of(2026, 3, 4, 12, 30, 0, 123_456_789);
    database.transaction(() -> database.query("sql", "SELECT FROM person WHERE id = 1").next().getElement().orElseThrow()
        .asVertex().modify().set("extra", time).save());
    assertThat((Object) stored(1, "extra")).isEqualTo(time);

    refused("ALTER TABLE person ADD COLUMN extra timestamp", "42804");
    assertThat((Object) stored(1, "extra")).isEqualTo(time);
  }

  @Test
  void timesAreConvertedInUtc() {
    run("opencypher", "MATCH (p:person {id: 1}) SET p.a = datetime('2026-03-04T00:00:00Z'), "
        + "p.b = datetime('2026-03-04T12:30:00Z'), p.c = localdatetime('2026-03-04T12:30:00'), "
        + "p.d = datetime('2026-03-04T12:30:00+02:00'), p.e = [datetime('2026-03-04T12:30:00Z')], "
        + "p.f = [localdatetime('2026-03-04T00:00:00')]");

    SessionTimeZone.set("Asia/Seoul");
    try {
      for (final String column : new String[] { "a date", "b timestamp", "c timestamptz", "d timestamptz", "e timestamp[]",
          "f date[]" })
        run("postgresql", "ALTER TABLE person ADD COLUMN " + column);
    } finally {
      SessionTimeZone.clear();
    }

    assertThat(run("postgresql", "SELECT a::text, b::text, c::text, d::text, e[1]::text, f[1]::text FROM person WHERE id = 1"))
        .containsExactly("2026-03-04|2026-03-04 12:30:00|2026-03-04 12:30:00+00|2026-03-04 10:30:00+00|2026-03-04 12:30:00|"
            + "2026-03-04");
  }

  @Test
  void nestedValuesKeepWhatTheyHold() {
    run("opencypher", "MATCH (p:person {id: 1}) SET p.extra = [1.5, ['a', 9007199254740993], true]");
    run("sql", "UPDATE person SET meta = {\"a\": {\"b\": [1.25, \"x\"]}} WHERE id = 1");

    run("postgresql", "ALTER TABLE person ADD COLUMN extra jsonb, ADD COLUMN meta jsonb");

    assertThat(run("postgresql", "SELECT extra->1->>1, extra->>0, meta->'a'->'b'->>0 FROM person WHERE id = 1"))
        .containsExactly("9007199254740993|1.5|1.25");
  }

  @Test
  void aVetoedRewriteFailsTheStatement() {
    run("sql", "UPDATE person SET extra = 42 WHERE id = 1");
    final BeforeRecordUpdateListener veto = record -> false;
    database.getEvents().registerListener(veto);
    try {
      assertThatThrownBy(() -> run("postgresql", "ALTER TABLE person ADD COLUMN extra bigint"))
          .hasMessageContaining("vetoed");
      assertThatThrownBy(() -> run("postgresql", "ALTER TABLE person ADD COLUMN other int DEFAULT 5"))
          .hasMessageContaining("vetoed");
    } finally {
      database.getEvents().unregisterListener(veto);
    }
    assertThat(database.getSchema().getType("person").getPropertyIfExists("extra")).isNull();
    assertThat(database.getSchema().getType("person").getPropertyIfExists("other")).isNull();
    assertThat(stored(1, "extra")).isEqualTo(42);
  }

  @Test
  void aRowThatHoldsAValueIsNotWritten() {
    run("sql", "UPDATE person SET extra = 7");
    final AtomicInteger updates = new AtomicInteger();
    final BeforeRecordUpdateListener count = record -> {
      updates.incrementAndGet();
      return true;
    };
    database.getEvents().registerListener(count);
    try {
      run("postgresql", "ALTER TABLE person ADD COLUMN extra int DEFAULT 5");
    } finally {
      database.getEvents().unregisterListener(count);
    }
    assertThat(updates).hasValue(0);
  }

  @Test
  void aRollbackTakesBackTheConversion() {
    run("sql", "UPDATE person SET extra = 42 WHERE id = 1");

    database.begin();
    database.command("postgresql", "ALTER TABLE person ADD COLUMN extra bigint").close();
    database.rollback();
    run("postgresql", "SELECT 1");

    assertThat(stored(1, "extra")).isEqualTo(42);
  }

  @Test
  void aVetoInTheCallersTransactionTakesBackTheStatementOnly() {
    run("sql", "UPDATE person SET extra = 42");
    final AtomicInteger updates = new AtomicInteger();
    final BeforeRecordUpdateListener veto = record -> updates.incrementAndGet() < 2;

    database.begin();
    database.command("sql", "INSERT INTO person SET id = 3, name = 'Cy'").close();
    database.getEvents().registerListener(veto);
    try {
      assertThatThrownBy(() -> database.command("postgresql", "ALTER TABLE person ADD COLUMN extra bigint"))
          .hasMessageContaining("vetoed");
    } finally {
      database.getEvents().unregisterListener(veto);
    }
    database.commit();

    // the first row was written before the second was refused
    assertThat(updates).hasValue(2);

    assertThat(database.getSchema().getType("person").getPropertyIfExists("extra")).isNull();
    assertThat((Object) stored(1, "extra")).isEqualTo(42);
    assertThat((Object) stored(2, "extra")).isEqualTo(42);
    assertThat((Object) stored(3, "name")).isEqualTo("Cy");
  }

  @Test
  void aViewOverTheColumnKeepsItsType() {
    run("sql", "CREATE VERTEX TYPE pet");
    run("sql", "CREATE VERTEX pet SET age = 3");
    run("postgresql", "CREATE VIEW ages AS SELECT age FROM pet");

    assertThatThrownBy(() -> run("postgresql", "ALTER TABLE pet ADD COLUMN age bigint"))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("0A000"))
        .hasMessageContaining("used by a view");
    assertThat(database.getSchema().getType("pet").getPropertyIfExists("age")).isNull();
    run("postgresql", "ALTER TABLE pet ADD COLUMN age int");
    assertThat(run("postgresql", "SELECT age FROM ages")).containsExactly("3");
  }

  @Test
  void aTypeThatAnotherLanguageMade() {
    run("sql", "CREATE VERTEX TYPE pet");
    run("sql", "CREATE VERTEX pet SET age = 3");
    assertThat(run("postgresql", "SELECT age FROM pet")).containsExactly("3");

    run("postgresql", "ALTER TABLE pet ADD COLUMN IF NOT EXISTS age int");
    assertThat(database.getSchema().getType("pet").getPropertyIfExists("age")).isNull();
    run("postgresql", "ALTER TABLE pet ADD COLUMN age int");

    assertThat(run("postgresql", "SELECT age + 1 FROM pet")).containsExactly("4");
  }
}
