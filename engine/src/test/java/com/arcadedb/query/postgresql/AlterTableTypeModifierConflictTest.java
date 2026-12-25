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
import com.arcadedb.schema.DocumentType;
import org.junit.jupiter.api.Test;

import java.util.Comparator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * ADD COLUMN on a table whose child has the column from somewhere else: merged when both have the same type modifier, {@code 42804}
 * when they differ, none against some included, as in PostgreSQL (fork issue #642).
 */
class AlterTableTypeModifierConflictTest extends TestHelper {

  @Test
  void aModifierTheOtherParentDoesNotHaveIsRefused() {
    tables("v varchar");

    refused("ALTER TABLE p1 ADD COLUMN v varchar(5)");
  }

  @Test
  void anotherOrNoModifierThanTheOtherParentHasIsRefused() {
    tables("v varchar(3)");

    refused("ALTER TABLE p1 ADD COLUMN v varchar");
    refused("ALTER TABLE p1 ADD COLUMN v varchar(5)");
  }

  @Test
  void theSameModifierIsMerged() {
    tables("v numeric(3,2)");

    command("ALTER TABLE p1 ADD COLUMN v numeric(3,2)");
    command("INSERT INTO q (v) VALUES (9.99)");
    command("UPDATE q SET k = 1");
  }

  @Test
  void aColumnOfAGrandchildItselfIsCompared() {
    command("CREATE TABLE p1 (k int)");
    command("CREATE TABLE q (j int)");
    command("CREATE TABLE r (v numeric(3,0))");
    database.command("sql", "ALTER TYPE q SUPERTYPE +p1");
    database.command("sql", "ALTER TYPE r SUPERTYPE +q");

    final Throwable error = catchThrowable(() -> command("ALTER TABLE p1 ADD COLUMN v numeric(3,2)"));
    assertThat(error).hasMessageContaining("child table \"r\" has different type for column \"v\"");
    assertThat(PostgreSQLErrors.sqlState(error)).isEqualTo("42804");
    assertThat(database.getSchema().getType("p1").existsProperty("v")).isFalse();
    command("ALTER TABLE p1 ADD COLUMN v numeric(3,0)");
  }

  /** A column of a table with children is neither retyped nor renamed, so no child's modifier is met after a change. */
  @Test
  void aRefusedTypeChangeOrRenameLeavesTheTablesAsTheyWere() {
    command("CREATE TABLE p1 (v numeric(3,2) NOT NULL DEFAULT 1.5, a numeric(3,2) NOT NULL DEFAULT 2.5)");
    command("CREATE TABLE p2 (v numeric(3,2))");
    database.command("sql", "CREATE VERTEX TYPE q EXTENDS p1, p2");
    database.command("sql", "CREATE PROPERTY q.b DECIMAL");
    database.command("sql", "ALTER PROPERTY q.b CUSTOM arcadedb_typeModifier = '3,0'");
    final String before = declarations();

    for (final String statement : new String[] { "ALTER TABLE p1 ALTER COLUMN v TYPE numeric(5,2)",
        "ALTER TABLE p1 RENAME COLUMN v TO w", "ALTER TABLE p1 RENAME COLUMN a TO b" }) {
      assertThat(catchThrowable(() -> command(statement))).as(statement).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
      assertThat(declarations()).as(statement).isEqualTo(before);
    }
  }

  @Test
  void aRollbackGivesBackAColumnWithEveryAttributeBesideAnotherModifier() {
    command("CREATE TABLE p1 (k int, v numeric(3,2) NOT NULL DEFAULT 1.5)");
    command("CREATE TABLE p2 (v numeric(3,0))");
    final String before = declarations();

    command("BEGIN");
    command("ALTER TABLE p1 DROP COLUMN v");
    // the two can be linked while p1 has no column of the name
    database.command("sql", "CREATE VERTEX TYPE q EXTENDS p1, p2");
    command("ROLLBACK");

    assertThat(declarations().replace("q{}", "")).isEqualTo(before);
  }

  /** Every property that the types declare, with all that the schema keeps of it. */
  private String declarations() {
    final StringBuilder all = new StringBuilder();
    database.getSchema().getTypes().stream().sorted(Comparator.comparing(DocumentType::getName)).forEach(type -> {
      all.append(type.getName()).append('{');
      type.getPropertyNames().stream().sorted()
          .forEach(name -> all.append(name).append('=').append(type.getProperty(name).toJSON()).append(';'));
      all.append('}');
    });
    return all.toString();
  }

  private void tables(final String columnOfTheSecond) {
    command("CREATE TABLE p1 (k int)");
    command("CREATE TABLE p2 (j int, " + columnOfTheSecond + ")");
    database.command("sql", "CREATE VERTEX TYPE q EXTENDS p1, p2");
  }

  private void refused(final String statement) {
    final Throwable error = catchThrowable(() -> command(statement));
    assertThat(error).hasMessageContaining("child table \"q\" has different type for column \"v\"");
    assertThat(PostgreSQLErrors.sqlState(error)).isEqualTo("42804");
    assertThat(database.getSchema().getType("p1").existsProperty("v")).isFalse();
  }

  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }
}
