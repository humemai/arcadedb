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
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code CREATE TYPE ... AS ENUM} of the {@code postgresql} language (fork issue #492), the registry of stage 1: the labels and
 * their order, kept in the schema. The comparison with PostgreSQL 18 is {@code PostgreSQLEnumTypeTest} of the {@code postgresw}
 * module; this test holds what that one cannot: the type across a reopen of the database, and the take-back of a transaction block.
 */
class EnumTypeTest extends TestHelper {
  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void fails(final String statement, final String sqlState) {
    assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).as(statement + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  private java.util.List<String> labels(final String name) {
    final EnumTypes type = EnumTypes.find(database, name);
    return type == null ? null : type.labels();
  }

  @Test
  void theLabelsAreKeptInTheOrderTheyAreWritten() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    assertThat(labels("mood")).containsExactly("sad", "ok", "happy");
    command("CREATE TYPE empty_type AS ENUM ()");
    assertThat(labels("empty_type")).isEmpty();
  }

  @Test
  void addValueGoesLastBeforeOrAfter() {
    command("CREATE TYPE mood AS ENUM ('sad', 'happy')");
    command("ALTER TYPE mood ADD VALUE 'ok' AFTER 'sad'");
    command("ALTER TYPE mood ADD VALUE 'angry' BEFORE 'sad'");
    command("ALTER TYPE mood ADD VALUE 'elated'");
    assertThat(labels("mood")).containsExactly("angry", "sad", "ok", "happy", "elated");
    command("ALTER TYPE mood ADD VALUE IF NOT EXISTS 'ok'");
    command("ALTER TYPE mood ADD VALUE IF NOT EXISTS 'fine' BEFORE 'ok'");
    assertThat(labels("mood")).containsExactly("angry", "sad", "fine", "ok", "happy", "elated");
  }

  @Test
  void renameValueKeepsThePosition() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    command("ALTER TYPE mood RENAME VALUE 'ok' TO 'fine'");
    assertThat(labels("mood")).containsExactly("sad", "fine", "happy");
  }

  @Test
  void theSqlStatesOfPostgreSQL() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TABLE t (a int)");
    fails("CREATE TYPE mood AS ENUM ('x')", "42710");
    fails("CREATE TYPE t AS ENUM ('x')", "42710");
    fails("CREATE TABLE mood (a int)", "42710");
    fails("CREATE TABLE IF NOT EXISTS mood (a int)", "42710");
    fails("CREATE TYPE dup AS ENUM ('a', 'a')", "23505");
    fails("CREATE TYPE long_label AS ENUM ('" + "x".repeat(64) + "')", "42602");
    fails("ALTER TYPE mood ADD VALUE 'ok'", "42710");
    fails("ALTER TYPE mood ADD VALUE 'x' BEFORE 'nope'", "22023");
    fails("ALTER TYPE mood ADD VALUE 'x' AFTER 'nope'", "22023");
    fails("ALTER TYPE mood RENAME VALUE 'nope' TO 'y'", "22023");
    fails("ALTER TYPE mood RENAME VALUE 'ok' TO 'sad'", "42710");
    fails("ALTER TYPE nope ADD VALUE 'x'", "42704");
    fails("ALTER TYPE t ADD VALUE 'x'", "42809");
    fails("DROP TYPE nope", "42704");
    fails("DROP TYPE t", "2BP01");
    command("DROP TYPE IF EXISTS nope");
    assertThat(labels("mood")).containsExactly("sad", "ok");
  }

  @Test
  void dropTypeAndMakeItAgain() {
    command("CREATE TYPE a AS ENUM ('x')");
    command("CREATE TYPE b AS ENUM ('y')");
    command("DROP TYPE a, b");
    assertThat(labels("a")).isNull();
    assertThat(labels("b")).isNull();
    command("CREATE TYPE a AS ENUM ('z')");
    assertThat(labels("a")).containsExactly("z");
  }

  @Test
  void aTypeStaysAfterAReopen() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("ALTER TYPE mood ADD VALUE 'happy'");
    reopenDatabase();
    assertThat(labels("mood")).containsExactly("sad", "ok", "happy");
  }

  @Test
  void aRollbackTakesTheTypeBack() {
    command("CREATE TYPE kept AS ENUM ('a', 'b')");
    command("CREATE TYPE gone AS ENUM ('a')");
    database.begin();
    command("CREATE TYPE fresh AS ENUM ('a')");
    command("ALTER TYPE kept ADD VALUE 'c'");
    command("DROP TYPE gone");
    assertThat(labels("fresh")).containsExactly("a");
    assertThat(labels("kept")).containsExactly("a", "b", "c");
    assertThat(labels("gone")).isNull();
    database.rollback();
    // the take-back is made by the next statement of the language, which settles what the transaction owed
    command("SELECT 1");
    assertThat(labels("fresh")).isNull();
    assertThat(labels("kept")).containsExactly("a", "b");
    assertThat(labels("gone")).containsExactly("a");
  }

  @Test
  void theHiddenTypeIsNoTableAndAViewCannotTakeTheName() {
    command("CREATE TYPE mood AS ENUM ('a')");
    fails("CREATE VIEW mood AS SELECT 1 AS a", "42710");
    assertThatThrownBy(() -> command("CREATE TABLE _postgresql_types (a int)")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
    assertThatThrownBy(() -> command("CREATE TYPE _postgresql_types AS ENUM ('a')")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
  }

  @Test
  void theOtherKindsOfCreateTypeAreRefusedWithAWayOut() {
    assertThatThrownBy(() -> command("CREATE TYPE pair AS (a int, b int)")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class)
        .hasMessageContaining("AS ENUM");
    assertThatThrownBy(() -> command("ALTER TYPE mood RENAME TO feeling")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
  }
}
