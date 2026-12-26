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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A column of an enum type (fork issue #492, stage 2): the label is what the record holds, the engine checks it for every
 * language, and the language reads and writes it as the type. The comparison with PostgreSQL 18 is
 * {@code PostgreSQLEnumColumnTest} of the {@code postgresw} module.
 */
class EnumColumnTest extends TestHelper {
  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<Object> column(final String statement) {
    final List<Object> out = new ArrayList<>();
    try (final ResultSet rows = Answers.typed(database.query("postgresql", statement))) {
      while (rows.hasNext()) {
        final var row = rows.next();
        out.add(row.getPropertyNames().isEmpty() ? null : row.getProperty(row.getPropertyNames().iterator().next()));
      }
    }
    return out;
  }

  private void fails(final String statement, final String sqlState) {
    assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).as(statement + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  @Test
  void aColumnTakesTheLabelsOfItsType() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("CREATE TABLE person (id int PRIMARY KEY, m mood)");
    command("INSERT INTO person VALUES (1, 'sad'), (2, 'happy'), (3, NULL)");
    assertThat(column("SELECT m::text FROM person ORDER BY id")).containsExactly("sad", "happy", null);
    fails("INSERT INTO person VALUES (4, 'angry')", "22P02");
    fails("UPDATE person SET m = 'angry' WHERE id = 1", "22P02");
    command("UPDATE person SET m = 'ok' WHERE id = 1");
    assertThat(column("SELECT m::text FROM person WHERE id = 1")).containsExactly("ok");
    command("INSERT INTO person VALUES (5, 'ok'::mood)");
    fails("INSERT INTO person VALUES (6, 'x'::mood)", "22P02");
    fails("INSERT INTO person VALUES (7, 1)", "42804");
    fails("INSERT INTO person VALUES (8, 'ok'::text)", "42804");
  }

  @Test
  void theValueIsAnEnumValueWithItsPosition() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("CREATE TABLE person (id int PRIMARY KEY, m mood)");
    command("INSERT INTO person VALUES (1, 'happy')");
    assertThat(column("SELECT m FROM person")).containsExactly(new EnumValue("mood", "happy", 2));
  }

  @Test
  void addColumnAndDefault() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (id int PRIMARY KEY)");
    command("INSERT INTO t VALUES (1)");
    command("ALTER TABLE t ADD COLUMN m mood DEFAULT 'ok'");
    assertThat(column("SELECT m::text FROM t")).containsExactly("ok");
    command("INSERT INTO t (id) VALUES (2)");
    assertThat(column("SELECT m::text FROM t ORDER BY id")).containsExactly("ok", "ok");
    fails("ALTER TABLE t ADD COLUMN n mood DEFAULT 'bad'", "22P02");
    fails("CREATE TABLE u (m mood DEFAULT 'bad')", "22P02");
    // PostgreSQL says 42704 for a type it has not; the language cannot tell a type of PostgreSQL it lacks from a typo, so it refuses with a way out
    assertThatThrownBy(() -> command("CREATE TABLE u (m nope)")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .satisfies(e -> assertThat(((PostgreSQLFeatureNotSupportedException) e).getHint()).contains("CREATE TYPE nope AS ENUM"));
  }

  @Test
  void addValueAndRenameValueReachTheColumns() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (id int PRIMARY KEY, m mood)");
    command("INSERT INTO t VALUES (1, 'ok')");
    fails("INSERT INTO t VALUES (2, 'happy')", "22P02");
    command("ALTER TYPE mood ADD VALUE 'happy'");
    command("INSERT INTO t VALUES (2, 'happy')");
    command("ALTER TYPE mood RENAME VALUE 'ok' TO 'fine'");
    assertThat(column("SELECT m::text FROM t ORDER BY id")).containsExactly("fine", "happy");
    fails("INSERT INTO t VALUES (3, 'ok')", "22P02");
    command("INSERT INTO t VALUES (3, 'fine')");
  }

  @Test
  void dropTypeWithAColumnIsRefused() {
    command("CREATE TYPE mood AS ENUM ('sad')");
    command("CREATE TABLE t (m mood)");
    fails("DROP TYPE mood", "2BP01");
    command("DROP TABLE t");
    command("DROP TYPE mood");
  }

  @Test
  void aColumnOfAnEnumTypeSurvivesAReopen() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (id int PRIMARY KEY, m mood)");
    command("INSERT INTO t VALUES (1, 'ok')");
    reopenDatabase();
    assertThat(column("SELECT m FROM t")).containsExactly(new EnumValue("mood", "ok", 1));
    fails("INSERT INTO t VALUES (2, 'x')", "22P02");
  }

  @Test
  void theOrderIsTheDeclaredOneAndFollowsAddValue() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("CREATE TABLE t (id int PRIMARY KEY, m mood)");
    command("INSERT INTO t VALUES (1, 'happy'), (2, 'sad'), (3, 'ok'), (4, NULL)");
    assertThat(column("SELECT id FROM t ORDER BY m")).containsExactly(2, 3, 1, 4);
    assertThat(column("SELECT id FROM t WHERE m > 'sad' ORDER BY id")).containsExactly(1, 3);
    assertThat(column("SELECT max(m)::text FROM t")).containsExactly("happy");
    command("ALTER TYPE mood ADD VALUE 'angry' BEFORE 'sad'");
    command("UPDATE t SET m = 'angry' WHERE id = 1");
    assertThat(column("SELECT id FROM t ORDER BY m DESC NULLS LAST")).containsExactly(3, 2, 1, 4);
    assertThat(column("SELECT id FROM t WHERE m = 'ok'")).containsExactly(3);
    fails("SELECT id FROM t WHERE m = 'nope'", "22P02");
    fails("SELECT id FROM t WHERE m = 1", "42883");
    fails("SELECT id FROM t WHERE m = 'ok'::text", "42883");
  }

  @Test
  void anIndexOnTheColumnAnswersEquality() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("CREATE TABLE t (id int PRIMARY KEY, m mood)");
    command("CREATE INDEX t_m ON t (m)");
    command("INSERT INTO t VALUES (1, 'happy'), (2, 'sad'), (3, 'ok'), (4, 'ok')");
    assertThat(column("SELECT id FROM t WHERE m = 'ok' ORDER BY id")).containsExactly(3, 4);
    assertThat(column("SELECT id FROM t WHERE m < 'happy' ORDER BY m, id")).containsExactly(2, 3, 4);
  }

  private void failsWith(final String statement, final String message) {
    assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState() + " " + e.getMessage()).as(statement).startsWith("42804 " + message));
  }

  // fork issue #1015
  @Test
  void aQueryGivesTheColumnItsValues() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("CREATE TYPE other AS ENUM ('sad', 'x')");
    command("CREATE TABLE e (id int PRIMARY KEY, v mood, o other, n int)");
    command("CREATE TABLE c (id int PRIMARY KEY, v mood)");
    command("INSERT INTO e VALUES (1, 'happy', 'x', 1), (2, 'sad', 'sad', 2), (3, NULL, NULL, 3)");
    command("INSERT INTO c SELECT id, v FROM e");
    command("INSERT INTO c SELECT 4, 'ok'::mood");
    // a type of this name is no type that is not known yet
    command("CREATE TYPE \"enum\" AS ENUM ('sad')");
    failsWith("INSERT INTO c SELECT 8, 'sad'::\"enum\"", "column \"v\" is of type mood but expression is of type enum");
    command("DELETE FROM c WHERE id = 1");
    command("INSERT INTO c SELECT id, (SELECT e.v) FROM e WHERE id = 1");
    command("INSERT INTO c SELECT 5, 'sad'::mood UNION ALL SELECT 6, 'ok' UNION ALL SELECT 7, NULL");
    assertThat(column("SELECT v FROM c ORDER BY id")).containsExactly(new EnumValue("mood", "happy", 2), new EnumValue("mood", "sad", 0), null,
        new EnumValue("mood", "ok", 1), new EnumValue("mood", "sad", 0), new EnumValue("mood", "ok", 1), null);
    final String mismatch = "column \"v\" is of type mood but expression is of type ";
    failsWith("INSERT INTO c SELECT 8, o FROM e", mismatch + "other");
    failsWith("INSERT INTO c SELECT 8, (SELECT e.o) FROM e WHERE id = 2", mismatch + "other");
    failsWith("UPDATE e SET v = (SELECT e.o)", mismatch + "other");
    failsWith("INSERT INTO c SELECT 8, 'sad'::text", mismatch + "text");
    failsWith("INSERT INTO c SELECT 8, n FROM e", mismatch + "integer");
    failsWith("INSERT INTO c SELECT 8, ARRAY[1]", mismatch + "integer[]");
    failsWith("INSERT INTO e (id, n) SELECT 8, v FROM c", "column \"n\" is of type integer but expression is of type mood");
    failsWith("UPDATE c SET v = e.o FROM e WHERE e.id = c.id", mismatch + "other");
    failsWith("MERGE INTO c USING e ON c.id = e.id WHEN MATCHED THEN UPDATE SET v = e.o", mismatch + "other");
    assertThat(column("SELECT count(*) FROM c")).containsExactly(7L);
  }

  // a client that asks for the types of the parameters of a statement before it sends their values
  @Test
  void aParameterOfADescribedWriteTakesTheTypeOfTheColumn() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE e (id int PRIMARY KEY, v mood)");
    command("CREATE TABLE c (id int PRIMARY KEY, v mood)");
    command("INSERT INTO e VALUES (1, 'sad')");
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    // described only: a text that the Java API binds stays a text in the select list of a query, and goes into no enum column
    assertThat(engine.describeStatement("INSERT INTO c SELECT 2, $1").parameterTypes()).containsExactly(PgType.ENUM);
    for (final String write : new String[] { "INSERT INTO c VALUES (1, $1)",
        "UPDATE c SET v = $1 FROM e WHERE e.id = c.id", "MERGE INTO c USING e ON c.id = e.id WHEN MATCHED THEN UPDATE SET v = $1",
        "MERGE INTO c USING e ON c.id = e.id WHEN NOT MATCHED THEN INSERT VALUES (e.id, $1)" }) {
      assertThat(engine.describeStatement(write).parameterTypes()).as(write).containsExactly(PgType.ENUM);
      database.command("postgresql", write, "ok").close();
    }
    assertThat(column("SELECT v FROM c")).containsExactly(new EnumValue("mood", "ok", 1));
  }

  @Test
  void aWriteThatReadsAnotherTableSetsTheColumn() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("CREATE TABLE e (id int PRIMARY KEY, v mood)");
    command("CREATE TABLE c (id int PRIMARY KEY, v mood)");
    command("INSERT INTO e VALUES (1, 'happy'), (2, 'sad'), (3, NULL)");
    command("INSERT INTO c VALUES (1, 'sad'), (3, 'sad')");
    command("UPDATE c SET v = e.v FROM e WHERE e.id = c.id");
    assertThat(column("SELECT v::text FROM c ORDER BY id")).containsExactly("happy", null);
    command("MERGE INTO c USING e ON c.id = e.id WHEN MATCHED THEN UPDATE SET v = 'ok'::mood WHEN NOT MATCHED THEN INSERT VALUES (e.id, e.v)");
    assertThat(column("SELECT v::text FROM c ORDER BY id")).containsExactly("ok", "sad", "ok");
    command("INSERT INTO c SELECT id, v FROM e ON CONFLICT (id) DO UPDATE SET v = excluded.v");
    assertThat(column("SELECT v::text FROM c ORDER BY id")).containsExactly("happy", "sad", null);
    // the values that RETURNING gives keep their type: they compare in the order of it, and go into a column of it
    try (final ResultSet rows = database.command("postgresql",
        "WITH w AS (UPDATE c SET id = id + 10 RETURNING id, v) SELECT id FROM w WHERE v > 'sad'")) {
      assertThat(rows.stream().map(row -> row.<Object>getProperty("id")).toList()).containsExactly(11);
    }
    command("WITH w AS (DELETE FROM c RETURNING id, v) INSERT INTO e SELECT id, v FROM w");
    assertThat(column("SELECT v::text FROM e WHERE id > 10 ORDER BY id")).containsExactly("happy", "sad", null);
  }

  @Test
  void createTableAsKeepsTheTypeWhateverItsName() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE e AS SELECT 1 AS id, 'ok'::mood AS v UNION ALL SELECT 2, NULL");
    command("CREATE TABLE f AS SELECT id, v FROM e WITH NO DATA");
    command("INSERT INTO f SELECT * FROM e");
    assertThat(column("SELECT v FROM f ORDER BY id")).containsExactly(new EnumValue("mood", "ok", 1), null);
    fails("INSERT INTO f VALUES (3, 'x')", "22P02");
    // the name of an array of another type
    command("CREATE TYPE _state AS ENUM ('on', 'off')");
    command("CREATE TABLE g (v _state)");
    command("INSERT INTO g SELECT 'off'::_state");
    command("CREATE TABLE h AS SELECT v FROM g");
    assertThat(column("SELECT v FROM h")).containsExactly(new EnumValue("_state", "off", 1));
  }

  @Test
  void aNameThatIsNoEnumTypeGoesIntoAText() {
    command("CREATE TABLE t (id int PRIMARY KEY, s text)");
    command("INSERT INTO t SELECT 1, 'a'::name");
    command("UPDATE t SET s = q.n FROM (SELECT 'b'::name AS n) q WHERE id = 1");
    assertThat(column("SELECT s FROM t")).containsExactly("b");
  }
}
