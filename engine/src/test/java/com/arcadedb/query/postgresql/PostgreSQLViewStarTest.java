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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Fork issue #1080: a view keeps the columns it was made with, when a type that {@code CREATE TABLE} did not make gets one. */
class PostgreSQLViewStarTest extends TestHelper {

  private List<String> rows(final String statement) {
    final List<String> rows = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.query("postgresql", statement)) {
        result.stream().forEach(row -> rows.add(row.getPropertyNames().stream().map(name -> name + "=" + (name.equals("id") ? "?" : row.getProperty(name)))
            .reduce((one, two) -> one + " " + two).orElse("")));
      }
    });
    return rows;
  }

  private void run(final String language, final String statement) {
    database.transaction(() -> database.command(language, statement).close());
  }

  /** A type that sql made, with one row, whose next property comes before {@code name} by its name. */
  private void person() {
    run("sql", "CREATE VERTEX TYPE person");
    run("sql", "CREATE PROPERTY person.name STRING");
    run("sql", "CREATE VERTEX person SET name = 'Ada'");
  }

  private void addAge() {
    run("sql", "CREATE PROPERTY person.age INTEGER");
    run("sql", "UPDATE person SET age = 36");
  }

  private void assertKeeps(final String query, final String row) {
    person();
    run("postgresql", "CREATE VIEW v AS " + query);
    assertThat(rows("SELECT * FROM v")).containsExactly(row);
    addAge();
    assertThat(rows("SELECT * FROM v")).containsExactly(row);
  }

  @Test
  void aStar() {
    assertKeeps("SELECT * FROM person", "id=? name=Ada");
  }

  @Test
  void aQualifiedStarBesideAnotherColumnAfterComments() {
    assertKeeps("SELECT /* 😀 * */ p /* * */ . *, 1 AS one -- *\nFROM person p", "id=? name=Ada one=1");
  }

  @Test
  void aStarOfASubqueryAndOfTheQueryAroundIt() {
    assertKeeps("SELECT * FROM (SELECT * FROM person) x", "id=? name=Ada");
  }

  @Test
  void aStarInEachArmOfAUnionAndInACommonTableExpression() {
    assertKeeps("WITH c AS (SELECT * FROM person) SELECT * FROM c UNION SELECT * FROM person", "id=? name=Ada");
  }

  @Test
  void aStarOverAView() {
    person();
    run("postgresql", "CREATE VIEW u AS SELECT * FROM person");
    run("postgresql", "CREATE VIEW v AS SELECT * FROM u");
    addAge();

    assertThat(rows("SELECT * FROM v")).containsExactly("id=? name=Ada");
  }

  @Test
  void aStarOverATableThatCreateTableMadeStaysAsWritten() {
    run("postgresql", "CREATE TABLE city (name text)");
    run("postgresql", "CREATE VIEW v AS SELECT * FROM city");

    assertThat(rows("SELECT view_definition FROM information_schema.views WHERE table_name = 'v'"))
        .containsExactly("view_definition=SELECT * FROM city;");
  }

  @Test
  void aStarWithNothingAroundIt() {
    assertKeeps("SELECT*FROM person", "id=? name=Ada");
  }

  @Test
  void aConditionOnAViewOverAViewWithALongText() {
    person();
    run("postgresql", "CREATE TABLE city (name text)");
    run("postgresql", "CREATE VIEW u AS SELECT /* %s */ * FROM city".formatted("a long comment ".repeat(20)));
    run("postgresql", "CREATE VIEW v AS SELECT * FROM u WHERE name IS NOT NULL");

    assertThat(rows("SELECT * FROM v")).isEmpty();
  }

  @Test
  void aCommentThatACarriageReturnEnds() {
    assertKeeps("SELECT p -- *\r.* FROM person p", "id=? name=Ada");
  }

  @Test
  void aTableThatCreateTableMadeAndSqlAddedTo() {
    run("postgresql", "CREATE TABLE city (name text)");
    run("sql", "CREATE PROPERTY city.zone STRING");
    run("sql", "CREATE VERTEX city SET name = 'Delft', zone = 'west'");
    run("postgresql", "CREATE VIEW v AS SELECT * FROM city");
    run("sql", "CREATE PROPERTY city.code STRING");

    assertThat(rows("SELECT * FROM v")).containsExactly("name=Delft zone=west");
  }

  @Test
  void aStarOverAJoinThatMergesColumnsStaysAsWritten() {
    person();
    run("postgresql", "CREATE TABLE city (name text)");
    run("postgresql", "CREATE VIEW v AS SELECT * FROM person JOIN city USING (name)");

    assertThat(rows("SELECT view_definition FROM information_schema.views WHERE table_name = 'v'"))
        .containsExactly("view_definition=SELECT * FROM person JOIN city USING (name);");
  }

  @Test
  void theDefinitionNamesTheColumns() {
    person();
    run("postgresql", "CREATE VIEW v AS SELECT * FROM person");

    assertThat(rows("SELECT view_definition FROM information_schema.views WHERE table_name = 'v'"))
        .containsExactly("view_definition=SELECT \"person\".\"id\", \"person\".\"name\" FROM person;");
  }
}
