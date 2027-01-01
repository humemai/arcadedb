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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Fork issue #1099: ADD COLUMN on a type that openCypher or sql made. */
class PostgreSQLAddColumnOnOtherTypeTest extends TestHelper {

  private List<String> rows(final String statement) {
    final List<String> rows = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.query("postgresql", statement)) {
        while (result.hasNext()) {
          final Result row = result.next();
          final StringBuilder text = new StringBuilder();
          for (final String name : row.getPropertyNames())
            if (!"id".equals(name))
              text.append(text.isEmpty() ? "" : " ").append(name).append('=').append(row.<Object>getProperty(name));
          rows.add(text.toString());
        }
      }
    });
    return rows;
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void movie() {
    database.transaction(() -> database.command("opencypher", "CREATE (:movie)").close());
  }

  @Test
  void aColumnIdOfASupertypeDoesNotReplaceTheRecordIdOfASubtype() {
    run("CREATE TABLE parent (name text)");
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();

    for (final String statement : List.of("ALTER TABLE parent ADD COLUMN id int", "ALTER TABLE parent ADD COLUMN \"Id\" int",
        "ALTER TABLE parent ADD COLUMN IF NOT EXISTS id int"))
      assertThatThrownBy(() -> run(statement)).as(statement).hasMessageContaining("record id");
    assertThat(database.getSchema().getType("child").getPolymorphicPropertyNames()).containsExactly("name");
    run("ALTER TABLE parent ADD COLUMN year int");
  }

  @Test
  void anIdThatTheStatementDoesNotNameIsNotLookedUp() {
    movie();
    database.command("sql", "CREATE PROPERTY movie.`ID` INTEGER").close();
    database.command("sql", "CREATE PROPERTY movie.`Id` INTEGER").close();

    run("ALTER TABLE movie ADD COLUMN note text");

    assertThat(database.getSchema().getType("movie").existsProperty("note")).isTrue();
  }

  @Test
  void aNotNullCannotTakeTheNameOfAKeyThatTheCatalogShows() {
    movie();
    database.command("sql", "CREATE PROPERTY movie.code STRING").close();
    database.command("sql", "CREATE INDEX ON movie (code) UNIQUE").close();
    database.command("sql", "CREATE PROPERTY movie.sequel LINK OF movie").close();
    final List<String> keys = rows("SELECT constraint_name FROM information_schema.table_constraints"
        + " WHERE table_name = 'movie' AND constraint_type <> 'CHECK'").stream().map(row -> row.substring(row.indexOf('=') + 1)).toList();
    assertThat(keys).contains("movie_pkey", "movie_sequel_fkey");

    for (final String key : keys)
      assertThatThrownBy(() -> run("ALTER TABLE movie ADD COLUMN title text CONSTRAINT " + key + " NOT NULL")).as(key)
          .hasMessageContaining("already exists");
    assertThat(database.getSchema().getType("movie").existsProperty("title")).isFalse();
  }

  @Test
  void aColumnIsAddedWithItsTypeAndItsDefault() {
    movie();
    run("ALTER TABLE movie ADD COLUMN year int");
    run("ALTER TABLE movie ADD COLUMN note text NOT NULL DEFAULT 'none'");
    run("ALTER TABLE movie ADD COLUMN IF NOT EXISTS year int");
    run("ALTER TABLE movie ADD COLUMN IF NOT EXISTS id int");

    assertThat(database.getSchema().getType("movie").getProperty("year").getType()).isEqualTo(Type.INTEGER);
    assertThat(rows("SELECT * FROM movie")).containsExactly("year=null note=none");
    assertThat(rows("SELECT column_name, data_type, column_default, is_nullable FROM information_schema.columns"
        + " WHERE table_name = 'movie' AND column_name <> 'id' ORDER BY ordinal_position")).containsExactly(
        "column_name=year data_type=integer column_default=null is_nullable=YES",
        "column_name=note data_type=text column_default='none'::text is_nullable=NO");
    database.transaction(() -> database.command("opencypher", "MATCH (m:movie) SET m.year = 1995").close());
    assertThat(rows("SELECT year FROM movie")).containsExactly("year=1995");
    assertThatThrownBy(() -> run("ALTER TABLE movie ADD COLUMN id int")).hasMessageContaining("already exists");
    assertThatThrownBy(() -> run("ALTER TABLE movie ADD COLUMN year int")).hasMessageContaining("already exists");
  }

  @Test
  void theColumnsKeepTheTypesThatOnlyTheLanguageRecords() {
    database.command("sql", "CREATE EDGE TYPE likes").close();
    run("ALTER TABLE likes ADD COLUMN u uuid, ADD COLUMN j json, ADD COLUMN at timestamptz, ADD COLUMN n serial");

    assertThat(rows("SELECT column_name, data_type FROM information_schema.columns WHERE table_name = 'likes'"
        + " AND column_name IN ('u', 'j', 'at', 'n') ORDER BY ordinal_position")).containsExactly("column_name=u data_type=uuid",
        "column_name=j data_type=json", "column_name=at data_type=timestamp with time zone", "column_name=n data_type=integer");
    run("ALTER SEQUENCE likes_n_seq RENAME TO likes_other_seq");
    assertThat(rows("SELECT column_default FROM information_schema.columns WHERE table_name = 'likes' AND column_name = 'n'"))
        .containsExactly("column_default=nextval('likes_other_seq'::regclass)");
  }

  @Test
  void aTypeWithSubtypesTakesNoColumnThatWouldMoveTheColumnsOfItsSubtypes() {
    database.command("sql", "CREATE VERTEX TYPE parent").close();
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();
    run("ALTER TABLE child ADD COLUMN a int");

    assertThatThrownBy(() -> run("ALTER TABLE parent ADD COLUMN b int")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("subtypes");
    // nothing to add, so nothing moves
    run("ALTER TABLE parent ADD COLUMN IF NOT EXISTS id int");
    assertThat(database.getSchema().getType("parent").getPropertyIfExists("b")).isNull();
    database.transaction(() -> run("INSERT INTO child VALUES (7)"));
    assertThat(rows("SELECT a FROM child")).containsExactly("a=7");
  }

  @Test
  void aTableWhoseSubtypeGotAColumnTakesNoColumn() {
    run("CREATE TABLE parent (k int)");
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();
    run("ALTER TABLE parent ADD COLUMN l int");
    run("ALTER TABLE child ADD COLUMN a int");

    assertThatThrownBy(() -> run("ALTER TABLE parent ADD COLUMN b int")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("subtypes");
    assertThat(database.getSchema().getType("parent").getPropertyIfExists("b")).isNull();
  }

  @Test
  void aDefinitionThatCannotBeReadIsNotReplaced() {
    movie();
    database.command("sql", "ALTER TYPE movie CUSTOM postgresql_table = 'garbage'").close();
    run("ALTER TABLE movie ADD COLUMN year int");

    assertThat(rows("SELECT column_name FROM information_schema.columns WHERE table_name = 'movie' ORDER BY ordinal_position"))
        .containsExactly("column_name=id", "column_name=year");
    assertThat(database.getSchema().getType("movie").getCustomValue("postgresql_table")).isEqualTo("garbage");
  }

  @Test
  void aColumnThatWouldTakeThePlaceOfTheRecordIdIsRefused() {
    movie();

    for (final String statement : List.of("ALTER TABLE movie ADD COLUMN \"ID\" int",
        "ALTER TABLE movie ADD COLUMN IF NOT EXISTS \"Id\" int"))
      assertThatThrownBy(() -> run(statement)).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
          .hasMessageContaining("record id");
    assertThat(database.getSchema().getType("movie").getPropertyNames()).isEmpty();
  }

  @Test
  void aSkippedColumnWritesNothing() {
    run("CREATE TABLE parent (k int)");
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS parent").close();
    run("ALTER TABLE child ADD COLUMN IF NOT EXISTS k int");

    assertThat(database.getSchema().getType("child").getCustomValue("postgresql_columns")).isNull();
    run("ALTER TABLE parent ADD COLUMN b int");
    assertThat(database.getSchema().getType("parent").getPropertyIfExists("b")).isNotNull();
  }

  @Test
  void aNotNullCannotTakeTheNameOfTheRecordIdConstraint() {
    database.command("sql", "CREATE VERTEX TYPE movie").close();

    assertThatThrownBy(() -> run("ALTER TABLE movie ADD COLUMN title text CONSTRAINT movie_id_not_null NOT NULL"))
        .hasMessageContaining("movie_id_not_null").hasMessageContaining("already exists");
    assertThat(database.getSchema().getType("movie").getPropertyIfExists("title")).isNull();
  }

  @Test
  void theOtherChangesAreStillRefused() {
    movie();
    run("ALTER TABLE movie ADD COLUMN year int");

    assertThatThrownBy(() -> run("ALTER TABLE movie DROP COLUMN year")).hasMessageContaining("CREATE TABLE");
    assertThatThrownBy(() -> run("ALTER TABLE movie ADD COLUMN code int UNIQUE")).hasMessageContaining("not supported");
    assertThatThrownBy(() -> run("ALTER TABLE movie ADD COLUMN code int, ALTER COLUMN year SET NOT NULL"))
        .hasMessageContaining("CREATE TABLE");
    assertThat(database.getSchema().getType("movie").getPropertyIfExists("code")).isNull();
  }
}
