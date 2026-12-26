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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code SAVEPOINT}, {@code RELEASE} and {@code ROLLBACK TO} of the {@code postgresql} language (fork issue #968). */
class PostgreSQLSavepointStatementTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE t (id int PRIMARY KEY)");
  }

  @Test
  void rollbackToTakesBackWhatFollowsTheSavepoint() {
    run("BEGIN");
    run("INSERT INTO t VALUES (1)");
    run("SAVEPOINT a");
    run("INSERT INTO t VALUES (2)");
    run("ROLLBACK TO a");
    run("INSERT INTO t VALUES (3)");
    run("rollback work to savepoint A");
    run("INSERT INTO t VALUES (4)");
    run("RELEASE SAVEPOINT a");
    run("COMMIT");
    assertThat(ids()).containsExactly(1, 4);
  }

  @Test
  void aFailedBlockGoesOnAfterRollbackTo() {
    run("BEGIN");
    run("INSERT INTO t VALUES (1)");
    run("SAVEPOINT a");
    assertThatThrownBy(() -> run("INSERT INTO t VALUES (1)")).hasMessageContaining("duplicate key");
    assertState("25P02", "SELECT 1");
    assertState("25P02", "RELEASE a");
    assertState("25P02", "SAVEPOINT b");
    assertState("3B001", "ROLLBACK TO nothing");
    run("ROLLBACK TO SAVEPOINT a");
    run("INSERT INTO t VALUES (2)");
    run("COMMIT");
    assertThat(ids()).containsExactly(1, 2);
  }

  @Test
  void theNewestOfOneNameIsMeantAndReleaseUncoversTheOlder() {
    run("BEGIN");
    run("SAVEPOINT a");
    run("INSERT INTO t VALUES (1)");
    run("SAVEPOINT a");
    run("INSERT INTO t VALUES (2)");
    run("ROLLBACK TO a");
    assertThat(ids()).containsExactly(1);
    run("RELEASE a");
    run("ROLLBACK TO a");
    assertThat(ids()).isEmpty();
    run("COMMIT");
  }

  @Test
  void quotedNamesKeepTheirCase() {
    run("BEGIN");
    run("SAVEPOINT \"A\"");
    assertState("3B001", "ROLLBACK TO a");
    run("ROLLBACK");
  }

  @Test
  void outsideABlockTheyAreRefused() {
    for (final String statement : List.of("SAVEPOINT a", "RELEASE a", "ROLLBACK TO a"))
      assertState("25P01", statement);
  }

  @Test
  void aBlockOfTheCallerTakesThem() {
    database.begin();
    run("SAVEPOINT a");
    run("INSERT INTO t VALUES (1)");
    run("ROLLBACK TO a");
    database.commit();
    assertThat(ids()).isEmpty();
  }

  @Test
  void aCursorDeclaredAfterTheSavepointIsClosed() {
    run("BEGIN");
    run("INSERT INTO t VALUES (1), (2)");
    run("DECLARE before_it CURSOR FOR SELECT id FROM t ORDER BY id");
    run("SAVEPOINT a");
    run("DECLARE after_it CURSOR FOR SELECT id FROM t ORDER BY id");
    run("ROLLBACK TO a");
    run("FETCH 1 FROM before_it");
    assertState("34000", "FETCH 1 FROM after_it");
    run("ROLLBACK");
  }

  @Test
  void aSchemaChangeAfterTheSavepointIsNotTakenBackAndTheBlockStaysFailed() {
    run("BEGIN");
    run("SAVEPOINT a");
    run("CREATE TABLE made (id int PRIMARY KEY)");
    assertThatThrownBy(() -> run("ROLLBACK TO a")).hasMessageContaining("the schema changed after it");
    assertState("25P02", "SELECT 1");
    run("ROLLBACK");
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  /** Not only the first schema statement of the transaction. */
  @Test
  void aSchemaChangeAfterAnEarlierOneIsNotTakenBackEither() {
    run("CREATE TABLE kept (id int PRIMARY KEY)");
    run("CREATE VIEW seen AS SELECT id FROM t");
    run("CREATE SEQUENCE numbers");
    for (final String change : List.of("DROP TABLE kept", "CREATE TABLE later (id int PRIMARY KEY)", "DROP VIEW seen",
        "CREATE VIEW seen2 AS SELECT id FROM t", "CREATE TYPE mood AS ENUM ('a')", "CREATE SEQUENCE more",
        "ALTER SEQUENCE numbers RESTART WITH 100", "COMMENT ON TABLE t IS 'x'", "ALTER TABLE t ADD COLUMN w int",
        "TRUNCATE kept RESTART IDENTITY")) {
      run("BEGIN");
      run("CREATE TABLE scratch (id int PRIMARY KEY)");
      run("SAVEPOINT a");
      run(change);
      assertThatThrownBy(() -> run("ROLLBACK TO a")).as(change).hasMessageContaining("the schema changed after it");
      run("ROLLBACK");
      assertThat(database.getSchema().existsType("kept")).isTrue();
    }
  }

  @Test
  void aSchemaStatementThatFindsNothingToDoChangesNothing() {
    for (final String nothing : List.of("CREATE TABLE IF NOT EXISTS t (id int)", "DROP TABLE IF EXISTS none",
        "DROP VIEW IF EXISTS none")) {
      run("BEGIN");
      run("SAVEPOINT a");
      run(nothing);
      run("ROLLBACK TO a");
      run("ROLLBACK");
    }
  }

  @Test
  void aSchemaStatementThatFailedAfterTheSavepointIsTakenBack() {
    run("BEGIN");
    run("SAVEPOINT a");
    assertState("42P07", "CREATE TABLE t (id int PRIMARY KEY)");
    run("ROLLBACK TO a");
    run("INSERT INTO t VALUES (7)");
    run("COMMIT");
    assertThat(ids()).containsExactly(7);
  }

  /** What a deferred foreign key checks at the COMMIT are the writes that are left (fork issue #958). */
  @Test
  void aDeferredForeignKeyChecksWhatIsLeftAfterRollbackTo() {
    run("CREATE TABLE child (id int PRIMARY KEY, t_id int REFERENCES t DEFERRABLE INITIALLY DEFERRED)");
    run("INSERT INTO t VALUES (1)");

    // the row without a parent is taken back
    run("BEGIN");
    run("SAVEPOINT a");
    run("INSERT INTO child VALUES (1, 9)");
    run("ROLLBACK TO a");
    run("COMMIT");

    // the parent that made the row right is taken back
    run("BEGIN");
    run("INSERT INTO child VALUES (2, 9)");
    run("SAVEPOINT a");
    run("INSERT INTO t VALUES (9)");
    run("ROLLBACK TO a");
    assertState("23503", "COMMIT");

    // so is the delete of a parent, and a second savepoint that was released into the first
    run("INSERT INTO child VALUES (3, 1)");
    run("BEGIN");
    run("SAVEPOINT a");
    run("SAVEPOINT b");
    run("DELETE FROM t WHERE id = 1");
    run("RELEASE b");
    run("ROLLBACK TO a");
    run("COMMIT");
    assertThat(ids()).containsExactly(1);

    // and what was written before the savepoint is still checked
    run("BEGIN");
    run("DELETE FROM t WHERE id = 1");
    run("SAVEPOINT a");
    run("INSERT INTO t VALUES (5)");
    run("ROLLBACK TO a");
    assertState("23503", "COMMIT");
    assertThat(ids()).containsExactly(1);
  }

  private void assertState(final String sqlState, final String statement) {
    assertThatThrownBy(() -> run(statement)).as(statement).satisfies(
        e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo(sqlState));
  }

  private void run(final String statement) {
    try (final ResultSet rows = database.command("postgresql", statement)) {
      while (rows.hasNext())
        rows.next();
    }
  }

  private List<Integer> ids() {
    final List<Integer> ids = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", "SELECT id FROM t ORDER BY id")) {
      while (rows.hasNext()) {
        final Result row = rows.next();
        ids.add(((Number) row.getProperty("id")).intValue());
      }
    }
    return ids;
  }
}
