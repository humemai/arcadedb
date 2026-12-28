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
import com.arcadedb.database.TransactionContext;
import com.arcadedb.event.BeforeRecordCreateListener;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.event.BeforeRecordUpdateListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.TablesSetAside;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.LocalSchema;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Type;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a transaction that ended owes the schema is not lost: a take-back that fails is tried again, the outermost transaction
 * decides about what its nested levels changed, and a column comes back as it was (fork issues #864 and #865).
 */
class SchemaTakeBackTest extends TestHelper {

  // ------------------------------------------------------------------------------------------------ a step that fails

  @Test
  void aTableThatCouldNotBeDroppedIsDroppedByALaterStatement() {
    database.begin();
    sql("CREATE TABLE made (id integer)");
    // the engine drops no type that a view of the sql language reads
    onAnotherThread(() -> database.command("sql", "CREATE MATERIALIZED VIEW reader AS SELECT id FROM made").close());
    database.rollback();
    assertThat(database.getSchema().existsType("made")).isTrue();

    database.command("sql", "DROP MATERIALIZED VIEW reader").close();
    sql("SELECT 1");
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void theCountersOfATableThatWasTakenBackGoWithTheSecondTry() {
    database.begin();
    sql("CREATE TABLE made (id serial)");
    final BeforeRecordDeleteListener refuse = refusingTheFirstDeleteOfACounter();
    try {
      database.rollback();
      sql("SELECT 1");
    } finally {
      database.getEvents().unregisterListener(refuse);
    }
    assertThat(database.getSchema().existsType("made")).isFalse();
    assertThat(database.countType(Sequences.TYPE_NAME, false)).isZero();
  }

  @Test
  void aCounterThatCouldNotBeRestoredIsRestoredBeforeTheNextStatement() {
    sql("CREATE TABLE t (id serial PRIMARY KEY, v integer)");
    sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    sql("TRUNCATE t RESTART IDENTITY");
    rollbackRefusingCounterUpdates(1);

    sql("INSERT INTO t (v) VALUES (2)");
    assertThat(ids()).containsExactly("1", "2");
  }

  @Test
  void aCounterThatIsRestoredLateGivesNoValueTwice() throws Exception {
    sql("CREATE TABLE t (id serial, v integer)");
    sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    sql("TRUNCATE t RESTART IDENTITY");
    // the second try, before the next statement, fails too
    final AtomicInteger refused = new AtomicInteger();
    final BeforeRecordUpdateListener refuse = record -> {
      if (Sequences.TYPE_NAME.equals(record.asDocument().getTypeName()) && refused.incrementAndGet() <= 2)
        throw new IllegalStateException("refused");
      return true;
    };
    database.getEvents().registerListener(refuse);
    try {
      database.rollback();
      sql("SELECT 1");
    } finally {
      database.getEvents().unregisterListener(refuse);
    }
    for (int i = 0; i < 3; i++)
      sql("INSERT INTO t (v) VALUES (2)");
    Thread.sleep(1_100);
    sql("INSERT INTO t (v) VALUES (3)");
    // 1 is repeated by the first insert after two failures; what was given since is not given again
    assertThat(ids()).containsExactly("1", "1", "2", "3", "4");
  }

  @Test
  void aRestartedSequenceThatIsRestoredLateGivesNoValueTwice() {
    sql("CREATE SEQUENCE s");
    for (int i = 0; i < 3; i++)
      sql("SELECT nextval('s')");
    database.begin();
    sql("ALTER SEQUENCE s RESTART WITH 10");
    rollbackRefusingCounterUpdates(1);
    sql("SELECT 1");
    try (final ResultSet next = database.command("postgresql", "SELECT nextval('s') AS n")) {
      assertThat(next.next().<Long>getProperty("n")).isEqualTo(4L);
    }
  }

  @Test
  void aFailedStepOfAlterTableIsTriedAgain() {
    sql("CREATE TABLE t (id serial, v integer)");
    database.begin();
    sql("ALTER TABLE t ALTER COLUMN id TYPE smallint");
    rollbackRefusingCounterUpdates(1);
    sql("SELECT 1");
    assertThat(database.getSchema().getType("t").getProperty("id").getType()).isEqualTo(Type.INTEGER);
    try (final ResultSet counters = database.query("sql", "SELECT FROM `" + Sequences.TYPE_NAME + "`")) {
      assertThat(counters.next().<Long>getProperty("maximum")).isEqualTo(Integer.MAX_VALUE);
    }
  }

  @Test
  void aDroppedTableWhoseNameIsTakenGetsItBackOnceTheNameIsFree() {
    sql("CREATE TABLE t (id integer)");
    sql("INSERT INTO t VALUES (7)");
    database.begin();
    sql("DROP TABLE t");
    onAnotherThread(() -> database.command("sql", "CREATE DOCUMENT TYPE t").close());
    database.rollback();
    assertThat(hiddenTables()).isOne();

    database.command("sql", "DROP TYPE t").close();
    sql("SELECT 1");
    assertThat(hiddenTables()).isZero();
    assertThat(ids()).containsExactly("7");
  }

  @Test
  void twoChangesOfOneSequenceAreTakenBackInOrderAfterAFailure() {
    sql("CREATE SEQUENCE s MAXVALUE 300");
    database.begin();
    sql("ALTER SEQUENCE s MAXVALUE 100");
    sql("ALTER SEQUENCE s MAXVALUE 200");
    rollbackRefusingCounterUpdates(1);
    sql("SELECT 1");
    assertThat(Sequences.named(database, "s").maximum()).isEqualTo(300);
  }

  @Test
  void aLateTakeBackDoesNotReplaceAChangeMadeAfterTheRollback() throws Exception {
    sql("CREATE SEQUENCE s MAXVALUE 300");
    database.begin();
    sql("ALTER SEQUENCE s MAXVALUE 100");
    twoFailedTries(this::refusingCounterUpdates);
    sql("ALTER SEQUENCE s MAXVALUE 50");
    afterThePause();
    assertThat(Sequences.named(database, "s").maximum()).isEqualTo(50);
  }

  @Test
  void aSequenceWithoutAValueYetGivesNoValueTwiceWhenItIsRestoredLate() throws Exception {
    sql("CREATE SEQUENCE s");
    database.begin();
    sql("ALTER SEQUENCE s RESTART");
    twoFailedTries(this::refusingCounterUpdates);
    assertThat(next("s")).isEqualTo(1);
    afterThePause();
    assertThat(next("s")).isEqualTo(2);
  }

  @Test
  void theSequenceOfAColumnIsRestoredLateUnlessItGaveAValue() throws Exception {
    sql("CREATE TABLE t (id serial, v integer)");
    sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    sql("ALTER SEQUENCE t_id_seq RESTART WITH 1000");
    twoFailedTries(this::refusingCounterUpdates);
    afterThePause();
    sql("INSERT INTO t (v) VALUES (2)");
    assertThat(ids()).containsExactly("1", "2");

    database.begin();
    sql("ALTER SEQUENCE t_id_seq RESTART WITH 1000");
    twoFailedTries(this::refusingCounterUpdates);
    sql("INSERT INTO t (v) VALUES (3)");
    afterThePause();
    sql("INSERT INTO t (v) VALUES (4)");
    assertThat(ids()).containsExactly("1", "2", "1000", "1001");
  }

  @Test
  void aColumnLetsGoOfASequenceWhoseTakeBackIsTriedAgain() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    sql("CREATE SEQUENCE s");
    onAnotherThread(() -> sql("ALTER SEQUENCE s OWNED BY t.id"));
    final BeforeRecordDeleteListener refuse = refusingTheFirstDeleteOfACounter();
    try {
      database.rollback();
      assertThat(Sequences.named(database, "s")).isNotNull();
      sql("SELECT 1");
    } finally {
      database.getEvents().unregisterListener(refuse);
    }
    assertThat(Sequences.named(database, "s")).isNull();
    assertThat(database.getSchema().getType("t").getProperty("id").getCustomValue(Sequences.OWNED_KEY)).isNull();
  }

  @Test
  void aRetypedOrRenamedIdentityColumnKeepsTheNameOfItsSequence() {
    sql("CREATE TABLE t (id integer GENERATED ALWAYS AS IDENTITY, v integer)");
    sql("ALTER SEQUENCE t_id_seq RENAME TO other");
    for (final String change : List.of("ALTER TABLE t DROP COLUMN id", "ALTER TABLE t RENAME COLUMN id TO key",
        "ALTER SEQUENCE other RENAME TO third")) {
      database.begin();
      sql(change);
      database.rollback();
      assertThat(database.getSchema().getType("t").getProperty("id").getCustomValue(Sequences.IDENTITY_NAME_KEY)).isEqualTo("other");
    }
  }

  @Test
  void aSequenceThatCameBackIsNotPutBackAgainWithTheOneThatFailed() throws Exception {
    sql("CREATE SEQUENCE a");
    sql("CREATE SEQUENCE b");
    database.begin();
    sql("DROP SEQUENCE a, b");
    twoFailedTries(refused -> {
      final BeforeRecordCreateListener refuse = record -> {
        if (Sequences.TYPE_NAME.equals(record.asDocument().getTypeName()) && "a".equals(record.asDocument().getString("name"))
            && refused.incrementAndGet() <= 2)
          throw new IllegalStateException("refused");
        return true;
      };
      database.getEvents().registerListener(refuse);
      return () -> database.getEvents().unregisterListener(refuse);
    });
    assertThat(next("b")).isEqualTo(1);
    afterThePause();
    assertThat(next("b")).isEqualTo(2);
    assertThat(next("a")).isEqualTo(1);
  }

  @Test
  void aColumnWhoseNewFormCannotBeDroppedYetIsNotLost() {
    sql("CREATE TABLE t (id integer, v text)");
    database.begin();
    sql("ALTER TABLE t ALTER COLUMN v TYPE varchar(20)");
    onAnotherThread(() -> database.command("sql", "CREATE INDEX ON t (v) NOTUNIQUE").close());
    database.rollback();

    database.command("sql", "DROP INDEX `t[v]`").close();
    sql("SELECT 1");
    assertThat(database.getSchema().getType("t").existsProperty("v")).isTrue();
    sql("INSERT INTO t VALUES (1, 'longer than twenty characters')");
  }

  @Test
  void aTableThatCannotComeBackYetDoesNotHoldUpAnotherOne() {
    sql("CREATE TABLE t (id integer)");
    sql("INSERT INTO t VALUES (7)");
    sql("CREATE TABLE b (id integer)");
    database.begin();
    sql("DROP TABLE t");
    sql("DROP TABLE b");
    onAnotherThread(() -> database.command("sql", "CREATE DOCUMENT TYPE b").close());
    database.rollback();
    assertThat(ids()).containsExactly("7");
    assertThat(hiddenTables()).isOne();
  }

  @Test
  void aColumnThatAnotherSessionMadeMeanwhileIsNotChangedByTheTakeBack() {
    sql("CREATE TABLE t (id integer, v integer DEFAULT 1)");
    database.begin();
    sql("ALTER TABLE t DROP COLUMN v");
    onAnotherThread(() -> database.command("sql", "CREATE PROPERTY t.v INTEGER (default 2)").close());
    database.rollback();
    sql("SELECT 1");
    assertThat(database.getSchema().getType("t").getProperty("v").getDefaultValue()).isEqualTo(2);
  }

  @Test
  void aStatementOfAnotherSessionDoesNotRunBeforeWhatARefusedCommitTakesBack() throws Exception {
    final AtomicReference<Boolean> seen = new AtomicReference<>();
    final Thread other = new Thread(() -> {
      sql("SELECT 1");
      seen.set(database.getSchema().existsType("made"));
    });
    other.setDaemon(true);
    sql("CREATE TABLE t (id integer)");
    sql("INSERT INTO t VALUES (1)");
    database.begin();
    sql("CREATE TABLE made (id integer)");
    sql("UPDATE t SET id = 2");
    onAnotherThread(() -> sql("UPDATE t SET id = 3"));
    final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
    // runs after what the engine registered, while the database is still locked
    transaction.addAfterCompletionCallbackIfAbsent("test", () -> {
      other.start();
      // until the other statement is done, or waits for a lock
      final long deadline = System.nanoTime() + 10_000_000_000L;
      while (other.isAlive() && other.getState() != Thread.State.WAITING && other.getState() != Thread.State.TIMED_WAITING
          && System.nanoTime() < deadline)
        Thread.onSpinWait();
    });
    assertThatThrownBy(() -> database.commit()).isInstanceOf(ConcurrentModificationException.class);
    other.join(10_000);
    assertThat(seen).hasValue(false);
  }

  // ------------------------------------------------------------------------------------------------ nested levels

  @Test
  void theOuterCommitDropsTheTableThatANestedLevelDropped() {
    sql("CREATE TABLE t (id integer)");
    sql("INSERT INTO t VALUES (1)");
    database.transaction(() -> database.transaction(() -> sql("DROP TABLE t"), false));
    assertThat(hiddenTables()).isZero();
    assertThat(database.countType(TablesSetAside.MARKS, false)).isZero();
  }

  @Test
  void theOuterRollbackTakesBackWhatACommittedNestedLevelMade() {
    database.begin();
    database.begin();
    sql("CREATE TABLE made (id integer)");
    database.commit();
    assertThat(database.getSchema().existsType("made")).isTrue();
    database.rollback();
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void theOuterRollbackGivesBackTheTableThatACommittedNestedLevelDropped() {
    sql("CREATE TABLE t (id integer)");
    sql("INSERT INTO t VALUES (7)");
    database.begin();
    database.begin();
    sql("DROP TABLE t");
    database.commit();
    // a server that stops here finds no word that the drop was committed, and gives the table back when it opens
    assertThat(database.countType(TablesSetAside.MARKS, false)).isZero();
    database.rollback();
    assertThat(hiddenTables()).isZero();
    assertThat(ids()).containsExactly("7");
  }

  @Test
  void aRollbackBetweenTwoCommitsTakesBackWhatIsBelowIt() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.begin();
    database.begin();
    sql("CREATE TABLE made (id integer)");
    database.commit();
    database.rollback();
    sql("INSERT INTO t VALUES (1)");
    assertThatThrownBy(() -> database.commit()).hasMessageContaining("nested");
    database.rollbackAllNested();
    assertThat(database.getSchema().existsType("made")).isFalse();
    assertThat(ids()).isEmpty();
  }

  @Test
  void theOuterRollbackLeavesATableWithTheRowsThatANestedLevelCommitted() {
    database.begin();
    database.begin();
    sql("CREATE TABLE made (id integer)");
    sql("INSERT INTO made VALUES (1)");
    database.commit();
    database.rollback();
    assertThat(database.countType("made", false)).isOne();
  }

  @Test
  void theOuterRollbackKeepsAColumnWhoseRowsANestedLevelCommitted() {
    sql("CREATE TABLE t (id integer, v integer)");
    sql("INSERT INTO t VALUES (1, 2)");
    database.begin();
    database.begin();
    sql("ALTER TABLE t ALTER COLUMN v TYPE text");
    database.commit();
    database.rollback();
    // the rows of a nested level are committed with it, and hold text now
    assertThat(database.getSchema().getType("t").getProperty("v").getType()).isEqualTo(Type.STRING);
    assertThat(database.iterateType("t", false).next().asDocument().get("v")).isEqualTo("2");
  }

  @Test
  void theOuterRollbackTakesBackAnAlterThatChangedNoRow() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.begin();
    sql("ALTER TABLE t ADD COLUMN v integer");
    database.commit();
    database.rollback();
    assertThat(database.getSchema().getType("t").existsProperty("v")).isFalse();
  }

  @Test
  void theOuterRollbackKeepsAColumnThatRowsOfANestedLevelUse() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.begin();
    sql("ALTER TABLE t ADD COLUMN v integer");
    sql("INSERT INTO t VALUES (1, 2)");
    database.commit();
    database.rollback();
    assertThat(database.getSchema().getType("t").existsProperty("v")).isTrue();
  }

  @Test
  void theOuterRollbackKeepsTheCountersOfATableThatANestedLevelEmptied() {
    sql("CREATE TABLE t (id serial PRIMARY KEY, v integer)");
    for (int i = 0; i < 2; i++)
      sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    database.begin();
    sql("TRUNCATE t RESTART IDENTITY");
    for (int i = 0; i < 3; i++)
      sql("INSERT INTO t (v) VALUES (2)");
    database.commit();
    database.rollback();
    sql("INSERT INTO t (v) VALUES (3)");
    assertThat(ids()).containsExactly("1", "2", "3", "4");
  }

  @Test
  void theOuterRollbackGivesNoValueOfASequenceTwiceThatANestedLevelTook() {
    sql("CREATE SEQUENCE s");
    sql("SELECT nextval('s')");
    database.begin();
    database.begin();
    sql("ALTER SEQUENCE s RESTART");
    for (int i = 0; i < 3; i++)
      sql("SELECT nextval('s')");
    database.commit();
    database.rollback();
    assertThat(next("s")).isEqualTo(4);
  }

  // ------------------------------------------------------------------------------------------------ the settings of a column

  @Test
  void aDroppedColumnComesBackWithItsSettings() {
    settingsAfter("ALTER TABLE t DROP COLUMN v");
  }

  @Test
  void aRetypedColumnComesBackWithItsSettings() {
    settingsAfter("ALTER TABLE t ALTER COLUMN v TYPE varchar(20)");
  }

  @Test
  void aRenamedColumnComesBackWithItsSettings() {
    settingsAfter("ALTER TABLE t RENAME COLUMN v TO w");
  }

  @Test
  void aRenamedAndARetypedColumnKeepTheirSettings() {
    tableWithSettings();
    sql("ALTER TABLE t RENAME COLUMN v TO w");
    assertSettings("w");
    sql("ALTER TABLE t ALTER COLUMN w TYPE varchar(20)");
    assertSettings("w");
  }

  @Test
  void aColumnThatASuperTypeDeclaresWithAnotherTypeComesBackOnceTheTwoAreUnlinked() {
    sql("CREATE TABLE t (id integer, v integer)");
    database.begin();
    sql("ALTER TABLE t DROP COLUMN v");
    onAnotherThread(() -> {
      database.command("sql", "CREATE DOCUMENT TYPE parent").close();
      database.command("sql", "CREATE PROPERTY parent.v STRING").close();
      database.command("sql", "ALTER TYPE t SUPERTYPE +parent").close();
    });
    // the engine takes no two types for one name in a hierarchy
    database.rollback();
    assertThat(database.getSchema().getType("t").getPropertyIfExists("v")).isNull();

    database.command("sql", "ALTER TYPE t SUPERTYPE -parent").close();
    sql("SELECT 1");
    assertThat(database.getSchema().getType("t").getPropertyIfExists("v").getType()).isEqualTo(Type.INTEGER);
  }

  /** A database from before the engine refused two types for one name of a hierarchy, made by a change of its schema file. */
  @Test
  void aColumnOfAnotherTypeThanThatOfItsSuperTypeIsNeitherDroppedNorChanged() throws Exception {
    sql("CREATE TABLE parent (id integer)");
    sql("CREATE TABLE t (w integer, v integer)");
    database.command("sql", "ALTER TYPE t SUPERTYPE +parent").close();
    final Path file = Path.of(database.getDatabasePath(), LocalSchema.SCHEMA_FILE_NAME);
    database.close();
    final JSONObject schema = new JSONObject(Files.readString(file));
    schema.getJSONObject("types").getJSONObject("parent").getJSONObject("properties").put("v", new JSONObject().put("type", "STRING"));
    Files.writeString(file, schema.toString());
    database = factory.open();
    assertThat(database.getSchema().getType("parent").getProperty("v").getType()).isEqualTo(Type.STRING);

    for (final String change : List.of("DROP COLUMN v", "ALTER COLUMN v TYPE bigint", "RENAME COLUMN v TO x")) {
      database.begin();
      assertThatThrownBy(() -> sql("ALTER TABLE t " + change)).hasMessageContaining("inherited column");
      database.rollback();
      assertThat(database.getSchema().getType("t").getPropertyIfExists("v").getType()).isEqualTo(Type.INTEGER);
    }
  }

  private void tableWithSettings() {
    sql("CREATE TABLE t (id integer, v text)");
    final Property property = database.getSchema().getType("t").getProperty("v");
    property.setHidden(true);
    property.setExternal(true);
    property.setCompression("max");
    sql("INSERT INTO t (id, v) VALUES (1, 'before')");
  }

  private void settingsAfter(final String statement) {
    tableWithSettings();
    database.begin();
    sql(statement);
    database.rollback();
    assertSettings("v");
    sql("INSERT INTO t (id, v) VALUES (2, 'after')");
    try (final ResultSet rows = database.query("postgresql", "SELECT v FROM t ORDER BY id")) {
      assertThat(rows.stream().map(row -> row.<String>getProperty("v"))).containsExactly("before", "after");
    }
  }

  private void assertSettings(final String name) {
    final Property property = database.getSchema().getType("t").getProperty(name);
    assertThat(property.isHidden()).isTrue();
    assertThat(property.isExternal()).isTrue();
    assertThat(property.getCompression()).isEqualTo("max");
  }

  // ------------------------------------------------------------------------------------------------ helpers

  private BeforeRecordDeleteListener refusingTheFirstDeleteOfACounter() {
    final AtomicInteger refused = new AtomicInteger();
    final BeforeRecordDeleteListener refuse = record -> {
      if (Sequences.TYPE_NAME.equals(record.asDocument().getTypeName()) && refused.incrementAndGet() == 1)
        throw new IllegalStateException("refused");
      return true;
    };
    database.getEvents().registerListener(refuse);
    return refuse;
  }

  private Runnable refusingCounterUpdates(final AtomicInteger refused) {
    final BeforeRecordUpdateListener refuse = record -> {
      if (Sequences.TYPE_NAME.equals(record.asDocument().getTypeName()) && refused.incrementAndGet() <= 2)
        throw new IllegalStateException("refused");
      return true;
    };
    database.getEvents().registerListener(refuse);
    return () -> database.getEvents().unregisterListener(refuse);
  }

  /** Rolls back with a refusal that also hits the try before the next statement, so that the one after it is a pause away. */
  private void twoFailedTries(final Function<AtomicInteger, Runnable> refusal) {
    final AtomicInteger refused = new AtomicInteger();
    final Runnable end = refusal.apply(refused);
    try {
      database.rollback();
      sql("SELECT 1");
    } finally {
      end.run();
    }
    assertThat(refused).hasValue(2);
  }

  private void afterThePause() throws InterruptedException {
    Thread.sleep(1_100);
    sql("SELECT 1");
  }

  private long next(final String sequence) {
    try (final ResultSet result = database.command("postgresql", "SELECT nextval('" + sequence + "') AS n")) {
      return result.next().<Long>getProperty("n");
    }
  }

  /** Rolls back while the first {@code times} updates of a counter are refused. */
  private void rollbackRefusingCounterUpdates(final int times) {
    final AtomicInteger refused = new AtomicInteger();
    final BeforeRecordUpdateListener refuse = record -> {
      if (Sequences.TYPE_NAME.equals(record.asDocument().getTypeName()) && refused.incrementAndGet() <= times)
        throw new IllegalStateException("refused");
      return true;
    };
    database.getEvents().registerListener(refuse);
    try {
      database.rollback();
    } finally {
      database.getEvents().unregisterListener(refuse);
    }
    assertThat(refused).hasValueGreaterThanOrEqualTo(times);
  }

  private static void onAnotherThread(final Runnable action) {
    final Throwable[] failure = new Throwable[1];
    final Thread other = new Thread(action);
    other.setUncaughtExceptionHandler((thread, thrown) -> failure[0] = thrown);
    other.start();
    try {
      other.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
    assertThat(failure[0]).isNull();
  }

  private long hiddenTables() {
    return database.getSchema().getTypes().stream()
        .filter(type -> TablesSetAside.isSetAside(type.getName()) && !TablesSetAside.MARKS.equals(type.getName())).count();
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> ids() {
    try (final ResultSet result = database.query("postgresql", "SELECT id FROM t ORDER BY id")) {
      return result.stream().map(row -> row.getProperty("id").toString()).collect(Collectors.toList());
    }
  }
}
