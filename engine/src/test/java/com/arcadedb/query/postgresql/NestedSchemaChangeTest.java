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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A schema change in a nested level of a transaction is not rolled back with the level: it is taken back later. Nothing may be
 * committed on top of it, and a BEGIN block ends with its own transaction and no other (fork issue #836).
 */
class NestedSchemaChangeTest extends TestHelper {

  @Test
  void aJavaTransactionCannotCommitOnTopOfARolledBackNestedChange() {
    sql("CREATE TABLE t (id integer)");

    assertThatThrownBy(() -> database.transaction(() -> {
      nestedThatThrows("ALTER TABLE t ADD COLUMN s text");
      sql("INSERT INTO t (id, s) VALUES (1, 'lost')");
    })).isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("nested");

    assertThat(database.getSchema().getType("t").getPropertyIfExists("s")).isNull();
    assertThat(rows()).isEmpty();
  }

  @Test
  void aCommitStatementOfANestedLevelDoesNotEndTheBlock() {
    statementInANestedLevel("COMMIT");
  }

  @Test
  void aRollbackStatementOfANestedLevelDoesNotEndTheBlock() {
    statementInANestedLevel("ROLLBACK");
  }

  @Test
  void aBlockThatJavaEndedDoesNotFailTheNextTransaction() {
    sql("CREATE TABLE t (id integer)");
    sql("BEGIN");
    database.commit();
    database.begin();
    nestedThatThrows("ALTER TABLE t ADD COLUMN s text");

    sql("SELECT 1");
    database.rollback();
  }

  @Test
  void aCommitThatWasRefusedIsRefusedAgain() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    nestedThatThrows("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t (id, s) VALUES (1, 'lost')");

    assertThatThrownBy(() -> database.commit()).hasMessageContaining("nested");
    if (database.isTransactionActive())
      assertThatThrownBy(() -> database.commit()).hasMessageContaining("nested");
    database.rollbackAllNested();
    assertThat(rows()).isEmpty();
  }

  @Test
  void everyLevelAboveTheRolledBackOneIsRefused() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.begin();
    database.begin();
    sql("CREATE TABLE made (id integer)");
    database.rollback();
    sql("INSERT INTO t (id) VALUES (1)");

    assertThatThrownBy(() -> database.commit()).hasMessageContaining("nested");
    database.rollbackAllNested();
    assertThat(rows()).isEmpty();
  }

  @Test
  void rollbackOfTheOuterTransactionTakesBackWhatANestedLevelChanged() {
    database.begin();
    database.begin();
    sql("CREATE TABLE made (id integer)");
    database.rollback();
    database.rollback();
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void aColumnStaysBesideTheRowsThatANestedLevelCommittedWithIt() {
    for (final int depth : new int[] { 1, 2 }) {
      final String table = "rows" + depth;
      sql("CREATE TABLE " + table + " (id integer)");
      database.begin();
      sql("ALTER TABLE " + table + " ADD COLUMN s text");
      for (int i = 0; i < depth; i++)
        database.begin();
      sql("INSERT INTO " + table + " VALUES (1, 'x')");
      for (int i = 0; i < depth; i++)
        database.commit();
      database.rollback();

      assertThat(database.getSchema().getType(table).existsProperty("s")).as("depth " + depth).isTrue();
      assertThat(database.countType(table, false)).isEqualTo(1);
    }
  }

  @Test
  void aColumnThatWasFilledInTheRowsStaysBesideThoseOfANestedLevel() {
    sql("CREATE TABLE filled (id integer)");
    sql("INSERT INTO filled VALUES (0)");
    database.begin();
    sql("ALTER TABLE filled ADD COLUMN s text DEFAULT 'd'");
    database.begin();
    sql("INSERT INTO filled VALUES (1, 'x')");
    database.commit();
    database.rollback();

    assertThat(database.getSchema().getType("filled").existsProperty("s")).isTrue();
    assertThat(database.countType("filled", false)).isEqualTo(2);
  }

  @Test
  void aColumnGoesWhenTheNestedLevelCommittedNoRowOfItsTable() {
    sql("CREATE TABLE altered (id integer)");
    sql("CREATE TABLE other (id integer)");
    database.begin();
    sql("ALTER TABLE altered ADD COLUMN s text");
    database.begin();
    sql("INSERT INTO other VALUES (1)");
    database.commit();
    database.begin();
    sql("INSERT INTO altered VALUES (1, 'x')");
    database.rollback();
    database.rollback();

    assertThat(database.getSchema().getType("altered").existsProperty("s")).isFalse();
  }

  @Test
  void rollbackOfAllLevelsTakesBackWhatTheyChanged() {
    database.begin();
    sql("CREATE TABLE outer_made (id integer)");
    database.begin();
    sql("CREATE TABLE made (id integer)");
    database.rollbackAllNested();
    assertThat(database.getSchema().existsType("made")).isFalse();
    assertThat(database.getSchema().existsType("outer_made")).isFalse();
  }

  @Test
  void aCommitStatementThatFailsInANestedLevelKeepsTheBlock() {
    sql("CREATE TABLE t (id integer)");
    sql("BEGIN");
    sql("INSERT INTO t VALUES (1)");
    database.begin();
    ((DatabaseInternal) database).getTransaction().addBeforeCommitCallbackIfAbsent("test", () -> {
      throw new IllegalStateException("refused");
    });
    assertThatThrownBy(() -> sql("COMMIT")).hasMessageContaining("refused");

    assertThat(database.isTransactionActive()).isTrue();
    sql("COMMIT");
    assertThat(rows()).hasSize(1);
  }

  private void statementInANestedLevel(final String end) {
    sql("CREATE TABLE t (id integer)");
    sql("BEGIN");
    nestedThatThrows(end);
    nestedThatThrows("ALTER TABLE t ADD COLUMN s text");

    assertThatThrownBy(() -> sql("INSERT INTO t (id, s) VALUES (1, 'lost')")).hasMessageContaining("aborted");
    sql("COMMIT");
    assertThat(database.getSchema().getType("t").getPropertyIfExists("s")).isNull();
  }

  /** A nested level that runs the statements and then fails; the caller goes on. */
  private void nestedThatThrows(final String... statements) {
    try {
      database.transaction(() -> {
        for (final String statement : statements)
          sql(statement);
        throw new IllegalStateException("give up");
      }, false);
    } catch (final IllegalStateException expected) {
      assertThat(expected).hasMessage("give up");
    }
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> rows() {
    try (final ResultSet result = database.query("postgresql", "SELECT * FROM t")) {
      return result.stream().map(row -> row.toJSON().toString()).collect(Collectors.toList());
    }
  }
}
