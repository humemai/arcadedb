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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code CREATE VIEW} of the {@code postgresql} language (fork issue #491): a stored query, kept in the schema, read only. The
 * comparison with PostgreSQL 18 is {@code PostgreSQLCreateViewTest} of the {@code postgresw} module; this test holds what that one
 * cannot: the view across a reopen of the database, and what the other languages and the Java API see.
 */
class CreateViewTest extends TestHelper {
  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<List<Object>> rows(final String query) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", query)) {
      while (result.hasNext()) {
        final Result row = result.next();
        final List<Object> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(row.getProperty(name));
        rows.add(values);
      }
    }
    return rows;
  }

  private void setup() {
    command("CREATE TABLE person (id int PRIMARY KEY, name text, age int)");
    command("INSERT INTO person VALUES (1, 'ann', 30), (2, 'bob', 17), (3, 'cy', 45)");
    command("CREATE VIEW adults AS SELECT id, name FROM person WHERE age >= 18");
  }

  @Test
  void aViewReadsLikeATable() {
    setup();
    assertThat(rows("SELECT id, name FROM adults ORDER BY id")).containsExactly(List.of(1, "ann"), List.of(3, "cy"));
    assertThat(rows("SELECT a.name FROM adults a JOIN person p ON p.id = a.id WHERE p.age > 40")).containsExactly(List.of("cy"));
    assertThat(rows("SELECT count(*) AS n FROM public.adults")).containsExactly(List.of(2L));
    command("INSERT INTO person VALUES (4, 'di', 22)");
    assertThat(rows("SELECT name FROM adults ORDER BY id")).containsExactly(List.of("ann"), List.of("cy"), List.of("di"));
  }

  @Test
  void aViewOfAViewAndAColumnList() {
    setup();
    command("CREATE VIEW seniors (who, years) AS SELECT name, age FROM person WHERE age > 40");
    command("CREATE VIEW names AS SELECT who FROM seniors");
    assertThat(rows("SELECT who, years FROM seniors")).containsExactly(List.of("cy", 45));
    assertThat(rows("SELECT who FROM names")).containsExactly(List.of("cy"));
  }

  @Test
  void aViewStaysAfterAReopen() {
    setup();
    reopenDatabase();
    assertThat(rows("SELECT name FROM adults ORDER BY id")).containsExactly(List.of("ann"), List.of("cy"));
    assertThat(rows("SELECT table_name FROM information_schema.views WHERE table_schema = 'public'"))
        .containsExactly(List.of("adults"));
    command("DROP VIEW adults");
    reopenDatabase();
    assertThatThrownBy(() -> rows("SELECT name FROM adults")).isInstanceOf(PostgreSQLUndefinedTableException.class);
  }

  @Test
  void aWriteToAViewIsRefusedWithAHint() {
    setup();
    for (final String statement : List.of("INSERT INTO adults VALUES (9, 'x')", "UPDATE adults SET name = 'x'", "DELETE FROM adults"))
      assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
        assertThat(e.getSqlState()).isEqualTo("55000");
        assertThat(e.getMessage()).contains("adults").contains("Hint: A view is read only");
      });
    assertThat(rows("SELECT count(*) AS n FROM person")).containsExactly(List.of(3L));
  }

  @Test
  void aTableThatAViewReadsIsDroppedOnlyWithCascade() {
    setup();
    assertThatThrownBy(() -> command("DROP TABLE person")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo("2BP01");
      assertThat(e.getMessage()).contains("view adults depends on table person").contains("DROP ... CASCADE");
    });
    assertThat(database.getSchema().existsType("person")).isTrue();
    command("DROP TABLE person CASCADE");
    assertThat(database.getSchema().existsType("person")).isFalse();
    assertThat(rows("SELECT table_name FROM information_schema.views")).isEmpty();
    // the name is free again
    command("CREATE TABLE adults (id int)");
  }

  @Test
  void theOtherLanguagesDoNotSeeTheViewAsAType() {
    setup();
    assertThat(database.getSchema().existsType("adults")).isFalse();
    final List<String> types = new ArrayList<>();
    try (final ResultSet result = database.query("sql", "SELECT name FROM schema:types")) {
      while (result.hasNext())
        types.add(result.next().getProperty("name"));
    }
    assertThat(types).doesNotContain("adults").contains("person");
    assertThatThrownBy(() -> database.query("sql", "SELECT FROM adults").close()).isInstanceOf(RuntimeException.class);
  }

  @Test
  void theInformationSchemaListsTheViewAndItsColumns() {
    setup();
    assertThat(rows("SELECT table_name, table_type, is_insertable_into FROM information_schema.tables WHERE table_name = 'adults'"))
        .containsExactly(List.of("adults", "VIEW", "NO"));
    assertThat(rows("SELECT column_name, data_type FROM information_schema.columns WHERE table_name = 'adults'"
        + " ORDER BY ordinal_position")).containsExactly(List.of("id", "integer"), List.of("name", "text"));
    assertThat(rows("SELECT check_option, is_updatable FROM information_schema.views WHERE table_name = 'adults'"))
        .containsExactly(List.of("NONE", "NO"));
  }

  @Test
  void aViewIsNotAnotherNameForATable() {
    setup();
    for (final String statement : List.of("TRUNCATE adults", "ALTER TABLE adults ADD COLUMN x int", "CREATE INDEX ON adults (id)",
        "DROP TABLE adults"))
      assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
          e -> assertThat(e.getSqlState()).isEqualTo("42809"));
    assertThatThrownBy(() -> command("CREATE TABLE adults (id int)")).hasMessageContaining("already exists");
    assertThatThrownBy(() -> command("DROP VIEW person")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("42809"));
  }

  @Test
  void aViewDoesNotShowAColumnThatTheTableGainedLater() {
    command("CREATE TABLE t (a int PRIMARY KEY, b text)");
    command("INSERT INTO t VALUES (1, 'x')");
    command("CREATE VIEW everything AS SELECT * FROM t");
    command("ALTER TABLE t ADD COLUMN c int");
    assertThat(rows("SELECT * FROM everything")).containsExactly(List.of(1, "x"));
  }
}
