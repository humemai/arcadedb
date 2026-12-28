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
import com.arcadedb.database.MutableDocument;
import com.arcadedb.database.RID;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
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
  void rollbackRestoresMoreThanEightPreviouslyQueuedRecords() {
    run("INSERT INTO t VALUES (1),(2),(3),(4),(5),(6),(7),(8),(9)");
    run("BEGIN");
    run("UPDATE t SET id = id + 10");
    run("SAVEPOINT s");
    run("UPDATE t SET id = id + 10");
    run("ROLLBACK TO s");
    run("COMMIT");
    assertThat(ids()).containsExactly(11, 12, 13, 14, 15, 16, 17, 18, 19);
  }

  @Test
  void rollbackKeepsTheIndexWorkForAnAssignmentMadeAfterSave() {
    run("INSERT INTO t VALUES (1)");
    run("BEGIN");
    final RID rid;
    try (final var cursor = database.lookupByKey("t", "id", 1)) {
      rid = cursor.next().getIdentity();
    }
    final MutableDocument record = rid.asDocument().modify();
    record.set("id", 2).save();
    record.set("id", 3);
    run("SAVEPOINT s");
    run("UPDATE t SET id = 4");
    run("ROLLBACK TO s");
    run("COMMIT");
    assertThat(ids()).containsExactly(3);
    try (final var oldKey = database.lookupByKey("t", "id", 2);
         final var newKey = database.lookupByKey("t", "id", 3)) {
      assertThat(oldKey.hasNext()).isFalse();
      assertThat(newKey.next().getIdentity()).isEqualTo(rid);
      assertThat(newKey.hasNext()).isFalse();
    }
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

  /** One schema change each: ROLLBACK TO takes it back inside the block, and the COMMIT keeps it taken back. */
  @Test
  void aSchemaChangeAfterTheSavepointIsTakenBack() {
    schemaFixture();
    final String before = schema();
    for (final String change : List.of("CREATE TABLE made (id serial PRIMARY KEY, t_id int REFERENCES t)",
        "CREATE TABLE made AS SELECT id FROM t", "DROP TABLE kept", "CREATE VIEW seen2 AS SELECT id FROM t",
        "CREATE OR REPLACE VIEW seen AS SELECT id, id + 1 AS next FROM t", "DROP VIEW seen", "CREATE SEQUENCE more",
        "DROP SEQUENCE numbers", "ALTER SEQUENCE numbers RESTART WITH 100", "ALTER SEQUENCE numbers RENAME TO figures",
        "CREATE TYPE size AS ENUM ('s')", "ALTER TYPE mood ADD VALUE 'sad'", "DROP TYPE mood",
        "COMMENT ON TABLE t IS 'x'", "COMMENT ON COLUMN t.id IS 'x'", "ALTER TABLE t ADD COLUMN w int DEFAULT 5",
        "ALTER TABLE t ADD COLUMN w int NOT NULL DEFAULT 5", "ALTER TABLE kept DROP COLUMN v",
        "ALTER TABLE kept ALTER COLUMN v TYPE bigint", "ALTER TABLE kept ALTER COLUMN v SET NOT NULL",
        "ALTER TABLE kept ADD CONSTRAINT kept_v UNIQUE (v)", "ALTER TABLE kept RENAME COLUMN v TO w",
        "ALTER TABLE kept RENAME TO renamed", "ALTER TABLE keyed DROP CONSTRAINT keyed_v_key", "ALTER TABLE keyed DROP COLUMN v",
        "ALTER TABLE keyed ALTER COLUMN v TYPE bigint", "TRUNCATE kept RESTART IDENTITY", "TRUNCATE kept")) {
      run("BEGIN");
      run("SAVEPOINT a");
      try {
        run(change);
        run("ROLLBACK TO a");
        assertThat(schema()).as(change).isEqualTo(before);
        // and once more, from the same savepoint
        run(change);
        run("ROLLBACK TO a");
        run("COMMIT");
      } catch (final RuntimeException e) {
        throw new AssertionError(change + ": " + e.getMessage(), e);
      }
      assertThat(schema()).as(change + ", committed").isEqualTo(before);
    }
    // RESTART was taken back every time
    assertThat(column("SELECT nextval('numbers') AS n", "n")).containsExactly(1);
  }

  /** As a test fixture of a framework does: tables made, filled, indexed and altered under a savepoint, and all gone. */
  @Test
  void tablesMadeAndFilledAfterTheSavepointGoWithWhatWasAddedToThem() {
    run("BEGIN");
    run("INSERT INTO t VALUES (1)");
    for (int round = 0; round < 3; round++) {
      run("SAVEPOINT a");
      run("CREATE TABLE parent (id serial PRIMARY KEY, name text)");
      run("CREATE TABLE child (id serial PRIMARY KEY, parent_id int)");
      run("INSERT INTO parent (name) VALUES ('p')");
      run("SAVEPOINT b");
      run("INSERT INTO child (parent_id) VALUES (1)");
      run("ALTER TABLE child ADD CONSTRAINT child_parent FOREIGN KEY (parent_id) REFERENCES parent");
      run("CREATE INDEX child_parent_id ON child (parent_id)");
      run("ALTER TABLE parent ADD COLUMN extra int DEFAULT 1");
      run("ROLLBACK TO a");
      assertThat(database.getSchema().existsType("parent")).isFalse();
      assertThat(database.getSchema().existsType("child")).isFalse();
      run("RELEASE a");
    }
    run("INSERT INTO t VALUES (2)");
    run("COMMIT");
    assertThat(ids()).containsExactly(1, 2);
    run("CREATE TABLE parent (id serial PRIMARY KEY)");
  }

  /** Changes made before the savepoint stay, those after it go, also when a release came in between. */
  @Test
  void onlyWhatFollowsTheSavepointIsTakenBack() {
    run("BEGIN");
    run("CREATE TABLE first (id int PRIMARY KEY)");
    run("SAVEPOINT a");
    run("CREATE TABLE second (id int PRIMARY KEY)");
    run("SAVEPOINT b");
    run("CREATE TABLE third (id int PRIMARY KEY)");
    run("CREATE INDEX first_id ON first (id)");
    run("ALTER TABLE first ADD COLUMN w int");
    run("RELEASE b");
    run("INSERT INTO first VALUES (1, 2)");
    run("ROLLBACK TO a");
    assertThat(database.getSchema().existsType("second")).isFalse();
    assertThat(database.getSchema().existsType("third")).isFalse();
    assertState("42703", "SELECT w FROM first");
    run("ROLLBACK TO a");
    run("CREATE INDEX first_id ON first (id)");
    run("INSERT INTO first VALUES (1)");
    run("COMMIT");
    assertThat(database.getSchema().existsType("first")).isTrue();
    assertThat(database.getSchema().existsType("second")).isFalse();
  }

  @Test
  void aDroppedTableComesBackWithItsRowsAndARollbackOfTheBlockStillWorks() {
    schemaFixture();
    final String before = schema();
    run("BEGIN");
    run("INSERT INTO kept (v) VALUES (3)");
    run("SAVEPOINT a");
    run("DROP TABLE kept");
    run("CREATE TABLE kept (other int)");
    run("ROLLBACK TO a");
    assertThat(column("SELECT v FROM kept ORDER BY v", "v")).containsExactly(2, 3);
    run("DROP TABLE kept");
    run("ROLLBACK");
    assertThat(schema()).isEqualTo(before);
    assertThat(column("SELECT v FROM kept ORDER BY v", "v")).containsExactly(2);
  }

  /** The take-back of an ALTER TABLE reads and writes rows, which it cannot do over writes that are still pending. */
  @Test
  void anAlteredTableWithPendingRowsIsRefusedAndTheBlockCanOnlyBeRolledBack() {
    schemaFixture();
    final String before = schema();
    run("BEGIN");
    run("INSERT INTO kept (v) VALUES (3)");
    run("SAVEPOINT a");
    run("ALTER TABLE kept ADD COLUMN w int");
    assertState("0A000", "ROLLBACK TO a");
    assertState("25P02", "SELECT 1");
    assertState("0A000", "ROLLBACK TO a");
    run("ROLLBACK");
    assertThat(schema()).isEqualTo(before);
    assertThat(column("SELECT v FROM kept ORDER BY v", "v")).containsExactly(2);
  }

  /** The first schema change of the block is under the savepoint: the COMMIT has still to be known as one. */
  @Test
  void aSchemaChangeAfterRollbackToIsCommitted() {
    schemaFixture();
    run("BEGIN");
    run("SAVEPOINT a");
    run("CREATE TABLE gone (id int)");
    run("ROLLBACK TO a");
    run("ALTER TABLE t ADD COLUMN w int");
    run("CREATE TABLE stays (id int)");
    run("DROP TABLE kept");
    run("COMMIT");
    run("SELECT w FROM t");
    run("SELECT id FROM stays");
    assertThat(database.getSchema().existsType("kept")).isFalse();
    assertThat(database.getSchema().existsType("gone")).isFalse();
  }

  /** The counters of a TRUNCATE that a nested level committed stay, and there is nothing to run for them. */
  @Test
  void rollbackToAfterATruncateOfANestedTransaction() {
    schemaFixture();
    run("BEGIN");
    run("SAVEPOINT a");
    database.transaction(() -> run("TRUNCATE kept RESTART IDENTITY"), false);
    run("ROLLBACK TO a");
    run("COMMIT");
  }

  /** The index made under a savepoint goes with ROLLBACK TO, and the table it was made before stays. */
  @Test
  void anIndexOfAnOlderTableOfTheBlockGoesWithRollbackTo() {
    run("BEGIN");
    run("CREATE TABLE made (id int)");
    run("SAVEPOINT a");
    run("CREATE UNIQUE INDEX made_id ON made (id)");
    run("ROLLBACK TO a");
    run("INSERT INTO made VALUES (1), (1)");
    run("COMMIT");
  }

  /** A rollback to a savepoint of the Java API takes no schema change back, so it is refused. */
  @Test
  void aSavepointOfTheJavaApiDoesNotTakeBackSchemaChanges() {
    database.begin();
    final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
    transaction.setSavepoint("a");
    run("CREATE TABLE made (id int)");
    assertThatThrownBy(() -> transaction.rollbackToSavepoint("a")).hasMessageContaining("the schema changed after it");
    database.rollback();
  }

  @Test
  void aSchemaChangeOfANestedTransactionThatRolledBackIsNotTakenBack() {
    run("BEGIN");
    run("SAVEPOINT a");
    assertThatThrownBy(() -> database.transaction(() -> {
      run("CREATE TABLE nested (id int)");
      throw new IllegalStateException("no");
    }, false)).hasMessage("no");
    assertState("0A000", "ROLLBACK TO a");
    run("ROLLBACK");
  }

  @Test
  void aSchemaChangeOfSqlIsRefused() {
    run("BEGIN");
    run("SAVEPOINT a");
    database.command("sql", "CREATE DOCUMENT TYPE Other").close();
    assertThatThrownBy(() -> run("ROLLBACK TO a")).hasMessageContaining("the schema changed after it");
    run("ROLLBACK");
  }

  private void schemaFixture() {
    run("INSERT INTO t VALUES (1)");
    run("CREATE TABLE kept (id serial PRIMARY KEY, v int)");
    run("INSERT INTO kept (v) VALUES (2)");
    run("CREATE VIEW seen AS SELECT id FROM t");
    run("CREATE SEQUENCE numbers");
    run("CREATE TYPE mood AS ENUM ('a')");
    run("CREATE TABLE keyed (id int PRIMARY KEY, v int UNIQUE)");
    run("INSERT INTO keyed VALUES (1, 1)");
  }

  private String schema() {
    final StringBuilder text = new StringBuilder();
    for (final String query : List.of(
        "SELECT table_name, column_name, data_type, is_nullable, column_default FROM information_schema.columns"
            + " WHERE table_schema = 'public' ORDER BY table_name, ordinal_position",
        "SELECT constraint_name, table_name FROM information_schema.table_constraints ORDER BY constraint_name",
        "SELECT sequence_name FROM information_schema.sequences ORDER BY sequence_name",
        "SELECT col_description('t'::regclass, 1) AS c, obj_description('t'::regclass) AS o",
        "SELECT id FROM t ORDER BY id", "SELECT id, v FROM kept ORDER BY id"))
      try (final ResultSet rows = database.query("postgresql", query)) {
        rows.stream().forEach(row -> text.append(row.toJSON()).append('\n'));
      }
    // asked of the catalog, as a query that fails would fail the block
    for (final String type : List.of("mood", "size"))
      text.append(EnumTypes.find(database, type)).append('\n');
    return text.toString();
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

  /** What was noted for a foreign key of a table that is taken back does not stand in the way of the same table made again. */
  @Test
  void aTableWithAForeignKeyIsMadeAgainAfterRollbackTo() {
    run("INSERT INTO t VALUES (1)");
    run("BEGIN");
    for (int round = 0; round < 3; round++) {
      run("SAVEPOINT a");
      run("CREATE TABLE made (id serial PRIMARY KEY, t_id int REFERENCES t)");
      run("CREATE INDEX made_t ON made (t_id)");
      run("INSERT INTO made (t_id) VALUES (1)");
      if (round < 2)
        run("ROLLBACK TO a");
    }
    run("SAVEPOINT b");
    assertThatThrownBy(() -> run("INSERT INTO made (t_id) VALUES (9)")).hasMessageContaining("violates foreign key constraint");
    run("ROLLBACK TO b");
    run("COMMIT");
    assertThatThrownBy(() -> run("DELETE FROM t WHERE id = 1")).hasMessageContaining("violates foreign key constraint");
    run("DELETE FROM made");
    run("DELETE FROM t WHERE id = 1");
    assertThat(ids()).isEmpty();
  }

  /** The commit reads the keys of what is left: the table that referred to the deleted row was taken back. */
  @Test
  void aRowIsDeletedAfterTheTableThatReferredToItsTableIsTakenBack() {
    run("INSERT INTO t VALUES (1), (2)");
    run("BEGIN");
    run("SAVEPOINT a");
    run("CREATE TABLE made (id serial PRIMARY KEY, t_id int REFERENCES t)");
    run("DELETE FROM t WHERE id = 1");
    run("INSERT INTO made (t_id) VALUES (2)");
    run("ROLLBACK TO a");
    run("DELETE FROM t WHERE id = 1");
    run("COMMIT");
    assertThat(ids()).containsExactly(2);
  }

  /** A row that lost its key in what is taken back does not count as deleted when the same tables are made again. */
  @Test
  void aDeleteThatIsTakenBackDoesNotCascadeLater() {
    run("BEGIN");
    for (int round = 0; round < 2; round++) {
      run("SAVEPOINT a");
      run("CREATE TABLE p (id int PRIMARY KEY)");
      run("CREATE TABLE c (id int PRIMARY KEY, p_id int REFERENCES p ON DELETE CASCADE ON UPDATE CASCADE)");
      run("INSERT INTO p VALUES (1)");
      if (round == 0) {
        run("DELETE FROM p WHERE id = 1");
        run("ROLLBACK TO a");
      }
    }
    run("INSERT INTO c VALUES (1, 1)");
    run("UPDATE p SET id = 2");
    run("COMMIT");
    assertThat(column("SELECT p_id FROM c", "p_id")).containsExactly(2);
  }

  /** The record id of a row that is taken back can be given to another row, which then has nothing to do with the key. */
  @Test
  void anUpdateThatIsTakenBackDoesNotMoveRowsLater() {
    run("CREATE TABLE p (id int PRIMARY KEY)");
    run("CREATE TABLE c (id int PRIMARY KEY, p_id int REFERENCES p ON UPDATE CASCADE)");
    run("BEGIN");
    run("SAVEPOINT a");
    run("INSERT INTO p VALUES (3)");
    run("UPDATE p SET id = 4 WHERE id = 3");
    run("ROLLBACK TO a");
    run("INSERT INTO p VALUES (9)");
    run("INSERT INTO p VALUES (3)");
    run("INSERT INTO c VALUES (1, 3)");
    run("SAVEPOINT b");
    assertThatThrownBy(() -> run("DELETE FROM p WHERE id = 3")).hasMessageContaining("violates foreign key constraint");
    run("ROLLBACK TO b");
    run("COMMIT");
    assertThat(column("SELECT p_id FROM c", "p_id")).containsExactly(3);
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

  private List<Integer> column(final String query, final String name) {
    try (final ResultSet rows = database.query("postgresql", query)) {
      return rows.stream().map(row -> ((Number) row.getProperty(name)).intValue()).toList();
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
