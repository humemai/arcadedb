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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.ForeignKeyException;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.ForeignKey;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The foreign keys the engine holds for every language (fork issue #228), declared on types that {@code sql} made: the checks at
 * commit, the referential actions, the schema changes they refuse, and two transactions that would break a key together.
 */
class ForeignKeyEngineTest extends TestHelper {

  private void schema(final ForeignKey.Action onDelete, final ForeignKey.Action onUpdate) {
    database.command("sql", "CREATE VERTEX TYPE parent");
    database.command("sql", "CREATE PROPERTY parent.id LONG");
    database.command("sql", "CREATE INDEX ON parent (id) UNIQUE");
    database.command("sql", "CREATE VERTEX TYPE child");
    database.command("sql", "CREATE PROPERTY child.id LONG");
    database.command("sql", "CREATE PROPERTY child.pid INTEGER");
    database.command("sql", "CREATE INDEX ON child (pid) NOTUNIQUE");
    database.getSchema().getType("child").setCustomValue(ForeignKey.CUSTOM_KEY, ForeignKey.toJson(
        List.of(new ForeignKey("child_pid_fkey", List.of("pid"), "parent", List.of("id"), onDelete, onUpdate,
            ForeignKey.Deferral.NOT_DEFERRABLE, ForeignKey.Relationship.NONE))));
    write("sql", "INSERT INTO parent SET id = 1");
    write("sql", "INSERT INTO parent SET id = 2");
    write("sql", "INSERT INTO child SET id = 10, pid = 1");
  }

  private void write(final String language, final String statement) {
    database.transaction(() -> database.command(language, statement).close());
  }

  private long count(final String from) {
    try (final ResultSet result = database.query("sql", "SELECT count(*) AS c FROM " + from)) {
      return ((Number) result.next().getProperty("c")).longValue();
    }
  }

  /** The check a statement of the postgresql language runs at its end. */
  private void checkNow() {
    ((DatabaseInternal) database).getTransaction().checkForeignKeys();
  }

  private void refused(final String language, final String statement) {
    refused(language, statement, "violates foreign key constraint");
  }

  private void refused(final String language, final String statement, final String message) {
    assertThatThrownBy(() -> write(language, statement)).hasStackTraceContaining(message);
  }

  @Test
  void sqlAndOpenCypherCannotBreakAKey() {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    refused("sql", "INSERT INTO child SET id = 11, pid = 99");
    refused("sql", "UPDATE child SET pid = 99 WHERE id = 10");
    refused("sql", "DELETE FROM parent WHERE id = 1");
    refused("sql", "UPDATE parent SET id = 7 WHERE id = 1");
    refused("opencypher", "CREATE (:child {id: 11, pid: 99})");
    refused("opencypher", "MATCH (p:parent {id: 1}) DETACH DELETE p");
    refused("opencypher", "MATCH (p:parent {id: 1}) SET p.id = 7");
    assertThat(count("parent")).isEqualTo(2);
    assertThat(count("child WHERE pid = 1")).isEqualTo(1);
    // a null refers to nothing, and a row that nothing refers to can change and go
    write("sql", "INSERT INTO child SET id = 12, pid = null");
    write("sql", "UPDATE parent SET id = 8 WHERE id = 2");
    write("sql", "DELETE FROM parent WHERE id = 8");
    // the order inside a transaction does not matter, and both rows can go together
    database.transaction(() -> {
      database.command("sql", "INSERT INTO child SET id = 13, pid = 3").close();
      database.command("sql", "INSERT INTO parent SET id = 3").close();
    });
    database.transaction(() -> {
      database.command("sql", "DELETE FROM parent WHERE id = 3").close();
      database.command("sql", "DELETE FROM child WHERE id = 13").close();
    });
    // a row that was taken back leaves nothing to refuse
    database.transaction(() -> {
      database.command("sql", "INSERT INTO child SET id = 14, pid = 55").close();
      database.command("sql", "DELETE FROM child WHERE id = 14").close();
    });
    assertThat(count("child")).isEqualTo(2);
  }

  /** The check of a new row does not read the entries of all rows that refer to the same record (fork issue #975). */
  @Test
  void theOtherRowsOfAKeyAreNotReadForANewOne() {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    assumeTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled());
    final int rows = 5_000;
    database.transaction(() -> {
      for (int i = 0; i < rows; i++)
        database.newVertex("child").set("id", (long) i, "pid", 2).save();
    });
    // what one check takes, the fewest of some runs. The one row of parent 1 was made by schema()
    final long[] fewest = { Long.MAX_VALUE, Long.MAX_VALUE };
    for (int run = 0; run < 20; run++)
      for (int parent = 1; parent <= 2; parent++) {
        final int pid = parent;
        database.begin();
        database.newVertex("child").set("id", -1L, "pid", pid).save();
        final long before = threads.getCurrentThreadAllocatedBytes();
        checkNow();
        fewest[parent - 1] = Math.min(fewest[parent - 1], threads.getCurrentThreadAllocatedBytes() - before);
        database.rollback();
      }
    // an entry that is read takes more than its record id
    assertThat(fewest[1] - fewest[0]).as("bytes of the check: %d beside one row, %d beside %d rows", fewest[0], fewest[1], rows)
        .isLessThan(rows * 8L);
  }

  /** The row that took a key last can lose it again, and another row of the transaction still has it. */
  @Test
  void anEarlierRowOfTheTransactionStillRefersToNothing() {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    for (final String last : List.of("DELETE FROM child WHERE id = 12", "UPDATE child SET pid = 1 WHERE id = 12"))
      assertThatThrownBy(() -> database.transaction(() -> {
        database.command("sql", "INSERT INTO child SET id = 11, pid = 99").close();
        database.command("sql", "INSERT INTO child SET id = 12, pid = 99").close();
        database.command("sql", last).close();
      })).hasStackTraceContaining("violates foreign key constraint");
    assertThat(count("child")).isEqualTo(1);
  }

  @Test
  void cascadeRunsForEveryLanguage() {
    schema(ForeignKey.Action.CASCADE, ForeignKey.Action.CASCADE);
    write("sql", "UPDATE parent SET id = 5 WHERE id = 1");
    assertThat(count("child WHERE pid = 5")).isEqualTo(1);
    write("opencypher", "MATCH (p:parent {id: 5}) DELETE p");
    assertThat(count("child")).isZero();
  }

  @Test
  void setNullAndRestrict() {
    schema(ForeignKey.Action.SET_NULL, ForeignKey.Action.RESTRICT);
    assertThatThrownBy(() -> write("sql", "UPDATE parent SET id = 5 WHERE id = 1")).hasStackTraceContaining(
        "violates RESTRICT setting");
    write("sql", "DELETE FROM parent WHERE id = 1");
    assertThat(count("child WHERE pid IS NULL")).isEqualTo(1);
  }

  @Test
  void aTypeThatAKeyNeedsStays() {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    assertThatThrownBy(() -> database.getSchema().dropType("parent")).hasStackTraceContaining("depend on it");
    assertThatThrownBy(() -> database.getSchema().getType("parent").rename("other")).hasStackTraceContaining("refers to it");
    database.command("sql", "DROP INDEX `child[pid]`");
    assertThatThrownBy(() -> write("sql", "INSERT INTO child SET id = 11, pid = 1")).hasStackTraceContaining("cannot be checked");
    assertThatThrownBy(() -> write("sql", "DELETE FROM parent WHERE id = 1")).hasStackTraceContaining("cannot be checked");
    database.command("sql", "CREATE INDEX ON child (pid) NOTUNIQUE");
    write("sql", "INSERT INTO child SET id = 11, pid = 1");
    // without backticks, as the error messages write it
    database.command("sql", "ALTER TYPE child CUSTOM " + ForeignKey.CUSTOM_KEY + " = null");
    write("sql", "DELETE FROM parent WHERE id = 1");
    database.getSchema().dropType("parent");
  }

  /** Custom values are open to users: the names the engine acts on are under its own prefix (fork issue #313). */
  @Test
  void customValuesOfAUserWithTheNamesOfTheRulesAreNone() {
    database.command("sql", "CREATE DOCUMENT TYPE mine");
    database.command("sql", "CREATE PROPERTY mine.name STRING");
    database.command("sql", "ALTER TYPE mine CUSTOM foreignKeys = 'none of the engine'");
    database.command("sql", "ALTER TYPE mine CUSTOM checkConstraints = 'none either'");
    database.command("sql", "ALTER PROPERTY mine.name CUSTOM typeModifier = 'uppercase'");
    write("sql", "INSERT INTO mine SET name = 'a'");
    write("sql", "UPDATE mine SET name = 'b'");
    reopenDatabase();
    write("sql", "INSERT INTO mine SET name = 'c'");
    write("sql", "DELETE FROM mine WHERE name = 'b'");
    assertThat(count("mine")).isEqualTo(1);
    assertThat(database.getSchema().getType("mine").getCustomValue("foreignKeys")).isEqualTo("none of the engine");
  }

  /**
   * One transaction deletes a referenced record and another adds a record that refers to it. Each has checked its own view before
   * the other commits, so only the check under the commit locks can refuse the second one: both orders.
   */
  @Test
  void theSecondOfADeleteAndAnInsertIsRefusedInBothOrders() throws Exception {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    final ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      // the delete commits first
      database.begin();
      database.command("sql", "INSERT INTO child SET id = 20, pid = 2").close();
      checkNow();
      other.submit(() -> write("sql", "DELETE FROM parent WHERE id = 2")).get(60, TimeUnit.SECONDS);
      assertThatThrownBy(() -> database.commit()).isInstanceOf(ConcurrentModificationException.class);
      assertThat(count("child WHERE pid = 2")).isZero();

      // the insert commits first
      write("sql", "INSERT INTO parent SET id = 3");
      database.begin();
      database.command("sql", "DELETE FROM parent WHERE id = 3").close();
      checkNow();
      other.submit(() -> write("sql", "INSERT INTO child SET id = 21, pid = 3")).get(60, TimeUnit.SECONDS);
      assertThatThrownBy(() -> database.commit()).isInstanceOf(ConcurrentModificationException.class);
      assertThat(count("parent WHERE id = 3")).isEqualTo(1);

      // two transactions that add records referring to one record do not conflict
      database.begin();
      database.command("sql", "INSERT INTO child SET id = 22, pid = 3").close();
      checkNow();
      other.submit(() -> write("sql", "INSERT INTO child SET id = 23, pid = 3")).get(60, TimeUnit.SECONDS);
      database.commit();
      assertThat(count("child WHERE pid = 3")).isEqualTo(3);
    } finally {
      if (database.isTransactionActive())
        database.rollback();
      other.shutdownNow();
    }
  }

  /** Another session drops an index of the key and creates it again while a transaction that has to check the key is open. */
  @ParameterizedTest
  @CsvSource({ "parent, id, UNIQUE, false", "parent, id, UNIQUE, true", "child, pid, NOTUNIQUE, false", "child, pid, NOTUNIQUE, true" })
  void anIndexOfAKeyIsMadeAgainWhileATransactionIsOpen(final String type, final String column, final String kind, final boolean checked)
      throws Exception {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    final List<String> again = List.of("DROP INDEX `" + type + "[" + column + "]`", "CREATE INDEX ON " + type + " (" + column + ") " + kind);

    // a good commit is one all the same
    openWhile("INSERT INTO child SET id = 20, pid = 2", checked, again);
    database.commit();
    assertThat(count("child WHERE pid = 2")).isEqualTo(1);
    write("sql", "DELETE FROM child WHERE id = 20");
    openWhile("DELETE FROM parent WHERE id = 2", checked, again);
    database.commit();
    assertThat(count("parent WHERE id = 2")).isZero();

    // and one that would leave a record referring to nothing is refused. The rows of this transaction are queued again
    // for an index of their own table, and their check with them; a check that ran already is otherwise made again under the locks
    final Class<?> ofChild = checked && type.equals("parent") ? ConcurrentModificationException.class : ForeignKeyException.class;
    final Class<?> ofParent = checked && type.equals("child") ? ConcurrentModificationException.class : ForeignKeyException.class;
    write("sql", "INSERT INTO parent SET id = 2");
    openWhile("INSERT INTO child SET id = 20, pid = 2", checked, List.of(again.get(0), again.get(1), "DELETE FROM parent WHERE id = 2"));
    assertThatThrownBy(() -> database.commit()).isInstanceOf(ofChild);
    assertThat(count("child WHERE pid = 2")).isZero();
    write("sql", "INSERT INTO parent SET id = 3");
    openWhile("DELETE FROM parent WHERE id = 3", checked, List.of(again.get(0), again.get(1), "INSERT INTO child SET id = 21, pid = 3"));
    assertThatThrownBy(() -> database.commit()).isInstanceOf(ofParent);
    assertThat(count("parent WHERE id = 3")).isEqualTo(1);
  }

  /** The key cannot be checked without the index: a conflict, so the transaction runs again and is told what is missing. */
  @ParameterizedTest
  @ValueSource(strings = { "parent[id]", "child[pid]" })
  void anIndexOfAKeyIsDroppedWhileATransactionIsOpen(final String index) throws Exception {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    openWhile("INSERT INTO child SET id = 20, pid = 2", true, List.of("DROP INDEX `" + index + "`"));
    assertThatThrownBy(() -> database.commit()).isInstanceOf(ConcurrentModificationException.class);
    assertThat(count("child")).isEqualTo(1);
    refused("sql", "INSERT INTO child SET id = 20, pid = 2", "cannot be checked");
  }

  /**
   * The rows a transaction wrote before another session made the index again are not found through it until the commit (fork issue
   * #1017): whether one of them is the parent is not known, so the statement is a conflict. A parent that is missing anyway is told.
   */
  @Test
  void aRowRefersToOneOfItsTransactionAfterTheIndexWasMadeAgain() throws Exception {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    final List<String> again = List.of("DROP INDEX `parent[id]`", "CREATE INDEX ON parent (id) UNIQUE");
    openWhile("INSERT INTO parent SET id = 5", false, again);
    assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO child (id, pid) VALUES (20, 5)")).hasRootCauseInstanceOf(
        ConcurrentModificationException.class);
    database.rollback();

    openWhile("INSERT INTO child SET id = 20, pid = 2", true, again);
    assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO child (id, pid) VALUES (21, 5)")).hasStackTraceContaining(
        "is not present in table \"parent\"");
    database.rollback();
  }

  /** Another session adds or changes a key while a transaction that wrote to one of its tables is open (fork issue #1017). */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "INSERT INTO c VALUES (2, 2) | ALTER TABLE c ADD CONSTRAINT other FOREIGN KEY (p_id) REFERENCES q",
      "INSERT INTO c VALUES (2, 2) | ALTER TABLE c DROP CONSTRAINT fk, ADD CONSTRAINT fk FOREIGN KEY (p_id) REFERENCES q",
      "DELETE FROM q WHERE id = 1  | ALTER TABLE c DROP CONSTRAINT fk, ADD CONSTRAINT fk FOREIGN KEY (p_id) REFERENCES q" })
  void aKeyIsAddedWhileATransactionIsOpen(final String write, final String change) throws Exception {
    tables();
    openWhile(write, change);
    assertThatThrownBy(() -> database.commit()).isInstanceOf(ConcurrentModificationException.class);
    // the transaction runs again under the new key, which refuses it
    assertThatThrownBy(() -> database.transaction(() -> database.command("postgresql", write).close())).hasStackTraceContaining(
        "violates foreign key constraint");
    assertThat(count("c")).isEqualTo(1);
    assertThat(count("q")).isEqualTo(1);
  }

  /** What another session changes is no conflict when no key was added to a table that the transaction wrote to before. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "INSERT INTO r VALUES (2)    | ALTER TABLE c DROP CONSTRAINT fk, ADD CONSTRAINT fk FOREIGN KEY (p_id) REFERENCES q",
      "INSERT INTO c VALUES (2, 2) | ALTER TABLE c DROP CONSTRAINT fk",
      "INSERT INTO c VALUES (2, 2) | ALTER TABLE c RENAME CONSTRAINT fk TO other",
      "INSERT INTO c VALUES (2, 2) | ALTER TABLE c ALTER CONSTRAINT fk DEFERRABLE",
      "INSERT INTO c VALUES (2, 2) | ALTER TABLE c ADD COLUMN note text",
      "INSERT INTO c VALUES (2, 2) | CREATE TABLE d (p_id integer REFERENCES q)" })
  void aTransactionCommitsBesideAnotherChange(final String write, final String change) throws Exception {
    // without relationships: a drop of the last constraint of a column drops their edge type, which the open transaction wrote to
    // (fork issue #1137)
    ((DatabaseInternal) database).getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_FOREIGN_KEY_RELATIONSHIPS, false);
    tables();
    openWhile(write, change);
    database.commit();
    assertThat(count("c") + count("r")).isEqualTo(2);
  }

  /** The first write to the table comes after the key was added, so the transaction has noted it. */
  @Test
  void aTransactionWritesToTheTableAfterTheKeyWasAdded() throws Exception {
    tables();
    openWhile("INSERT INTO r VALUES (2)", "ALTER TABLE c DROP CONSTRAINT fk, ADD CONSTRAINT fk FOREIGN KEY (p_id) REFERENCES q");
    database.command("postgresql", "INSERT INTO c VALUES (2, 1)").close();
    database.commit();
    assertThat(count("c")).isEqualTo(2);
  }

  /** A transaction that adds a key itself has checked what it wrote before. */
  @Test
  void aTransactionAddsTheKeyItself() {
    tables();
    database.begin();
    database.command("postgresql", "DELETE FROM p WHERE id = 2").close();
    database.command("postgresql", "ALTER TABLE r ADD COLUMN p_id integer").close();
    database.command("postgresql", "ALTER TABLE r ADD CONSTRAINT rfk FOREIGN KEY (p_id) REFERENCES p").close();
    database.commit();
    assertThat(count("p")).isEqualTo(1);
  }

  /**
   * The key is in the schema before ADD CONSTRAINT reads the rows, so a transaction that commits while they are read is refused: as a
   * conflict when it wrote before the key was there, else by the key.
   */
  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void aRowIsCommittedWhileAddConstraintReadsTheTable(final boolean wroteBefore) throws Exception {
    // the relationships of a key are made while the database is held, which no commit gets past (fork issue #1137)
    database.command("sql", "ALTER DATABASE `arcadedb.postgresql.foreignKeyRelationships` false").close();
    tables();
    database.command("postgresql", "ALTER TABLE c DROP CONSTRAINT fk").close();
    final ExecutorService other = Executors.newSingleThreadExecutor();
    final List<Throwable> refused = new ArrayList<>();
    final AtomicBoolean asked = new AtomicBoolean();
    final AfterRecordReadListener reading = record -> {
      if (asked.compareAndSet(false, true))
        try {
          other.submit(() -> {
            try {
              if (!wroteBefore)
                begin("INSERT INTO c VALUES (2, 7)");
              database.commit();
            } catch (final RuntimeException e) {
              refused.add(e);
              if (database.isTransactionActive())
                database.rollback();
            }
          }).get(60, TimeUnit.SECONDS);
        } catch (final Exception e) {
          throw new IllegalStateException(e);
        }
      return record;
    };
    try {
      if (wroteBefore)
        other.submit(() -> begin("INSERT INTO c VALUES (2, 7)")).get(60, TimeUnit.SECONDS);
      database.getSchema().getType("c").getEvents().registerListener(reading);
      database.command("postgresql", "ALTER TABLE c ADD CONSTRAINT fk FOREIGN KEY (p_id) REFERENCES p").close();
    } finally {
      database.getSchema().getType("c").getEvents().unregisterListener(reading);
      other.shutdownNow();
    }
    assertThat(asked).isTrue();
    assertThat(refused).hasSize(1);
    assertThat(refused.getFirst()).hasStackTraceContaining(wroteBefore ? "was added or changed while this transaction" : "violates foreign key");
    assertThat(count("c")).isEqualTo(1);
  }

  /** The table c refers to p, which has the rows 1 and 2. The table q has the row 1 alone. */
  private void tables() {
    for (final String each : List.of("CREATE TABLE p (id integer PRIMARY KEY)", "CREATE TABLE q (id integer PRIMARY KEY)",
        "CREATE TABLE r (id integer PRIMARY KEY)", "INSERT INTO p VALUES (1), (2)", "INSERT INTO q VALUES (1)",
        "CREATE TABLE c (id integer PRIMARY KEY, p_id integer, CONSTRAINT fk FOREIGN KEY (p_id) REFERENCES p)", "INSERT INTO c VALUES (1, 1)"))
      database.command("postgresql", each).close();
  }

  private void begin(final String statement) {
    database.begin();
    database.command("postgresql", statement).close();
  }

  /** Begins a transaction with {@code statement}, and lets another session run {@code change} before it goes on. */
  private void openWhile(final String statement, final String change) throws Exception {
    begin(statement);
    final ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      other.submit(() -> database.command("postgresql", change).close()).get(60, TimeUnit.SECONDS);
    } finally {
      other.shutdownNow();
    }
  }

  /** Begins a transaction with {@code statement}, and lets another session run {@code others} before it goes on. */
  private void openWhile(final String statement, final boolean checked, final List<String> others) throws Exception {
    database.begin();
    database.command("sql", statement).close();
    if (checked)
      checkNow();
    final ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      for (final String each : others)
        other.submit(() -> {
          if (each.contains("INDEX"))
            database.command("sql", each).close();
          else
            write("sql", each);
        }).get(60, TimeUnit.SECONDS);
    } finally {
      other.shutdownNow();
    }
  }

  /** The same two writes at the same moment, many times: no record may be left referring to nothing. */
  @Test
  void concurrentDeletesAndInsertsNeverLeaveARecordReferringToNothing() throws Exception {
    schema(ForeignKey.Action.NO_ACTION, ForeignKey.Action.NO_ACTION);
    final ExecutorService threads = Executors.newFixedThreadPool(2);
    final List<Integer> broken = new ArrayList<>();
    try {
      for (int i = 100; i < 400; i++) {
        final int key = i;
        write("sql", "INSERT INTO parent SET id = " + key);
        final CyclicBarrier start = new CyclicBarrier(2);
        final Future<Boolean> delete = threads.submit(() -> attempt(start, "DELETE FROM parent WHERE id = " + key));
        final Future<Boolean> insert = threads.submit(
            () -> attempt(start, "INSERT INTO child SET id = " + key + ", pid = " + key));
        final boolean deleted = delete.get(60, TimeUnit.SECONDS);
        final boolean inserted = insert.get(60, TimeUnit.SECONDS);
        if (deleted && inserted || count("child WHERE pid = " + key) > count("parent WHERE id = " + key))
          broken.add(key);
      }
    } finally {
      threads.shutdownNow();
    }
    assertThat(broken).isEmpty();
  }

  /** @return whether the statement committed; a refusal by the key or a conflict is the only other answer */
  private boolean attempt(final CyclicBarrier start, final String statement) throws Exception {
    database.begin();
    try {
      database.command("sql", statement).close();
      start.await(30, TimeUnit.SECONDS);
      database.commit();
      return true;
    } catch (final ForeignKeyException | ConcurrentModificationException e) {
      return false;
    } finally {
      if (database.isTransactionActive())
        database.rollback();
    }
  }
}
