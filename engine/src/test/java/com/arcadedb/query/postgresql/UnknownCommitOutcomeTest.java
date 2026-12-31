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
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.RID;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.NeedRetryException;
import com.arcadedb.exception.TransactionCommittedRemotelyException;
import com.arcadedb.exception.TransactionOutcomeUnknownException;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Type;
import com.arcadedb.security.SecurityDatabaseUser;
import com.arcadedb.security.SecurityManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A commit of high availability whose reply is lost leaves what it did to the schema to be settled by what it really did (fork issue
 * #899). The cluster is played by {@code endTransactionAndItsSchemaChanges}, which is how a replicated database ends a transaction.
 */
class UnknownCommitOutcomeTest extends TestHelper {
  private static final String WITNESSES = "_postgresql_commits";

  @Test
  void aCommitThatHappenedKeepsItsSchemaAndDropsWhatItSetAside() {
    sql("CREATE TABLE t (id integer)");
    sql("CREATE TABLE gone (id integer)");
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("DROP TABLE gone");
    sql("INSERT INTO t VALUES (1, 'x')");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.commit();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);

    sql("SELECT 1");

    assertThat(database.getSchema().getType("t").existsProperty("s")).isTrue();
    assertThat(database.countType("t", false)).isEqualTo(1);
    assertThat(database.getSchema().getTypes()).extracting(type -> type.getName()).containsExactlyInAnyOrder("t", WITNESSES,
        "_postgresql_dropped_marks");
    assertThat(database.countType(WITNESSES, false)).isZero();
    try (final ResultSet tables = database.query("postgresql",
        "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")) {
      assertThat(tables.stream().map(row -> row.<String>getProperty("table_name"))).containsExactly("t");
    }
  }

  @Test
  void aCommitThatDidNotHappenTakesItsSchemaBack() {
    sql("CREATE TABLE t (id integer)");
    sql("CREATE TABLE kept (id integer)");
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("CREATE TABLE made (id integer)");
    sql("DROP TABLE kept");
    sql("INSERT INTO t VALUES (1, 'x')");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.rollback();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);

    sql("SELECT 1");

    assertThat(database.getSchema().getType("t").existsProperty("s")).isFalse();
    assertThat(database.getSchema().existsType("made")).isFalse();
    assertThat(database.getSchema().existsType("kept")).isTrue();
    assertThat(database.countType(WITNESSES, false)).isZero();
  }

  @Test
  void aNestedLevelWithoutAnAnswerLeavesItsChangesToTheOutermostRollback() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("CREATE TABLE made (id integer)");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.rollback();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);
    database.rollback();

    sql("SELECT 1");

    assertThat(database.getSchema().getType("t").existsProperty("s")).isFalse();
    assertThat(database.getSchema().existsType("made")).isFalse();
  }

  @Test
  void aNestedLevelWithoutAnAnswerLeavesItsChangesToTheOutermostCommit() {
    sql("CREATE TABLE gone (id integer)");
    database.begin();
    database.begin();
    sql("DROP TABLE gone");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.commit();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);
    database.commit();

    sql("SELECT 1");

    assertThat(database.getSchema().getTypes()).extracting(type -> type.getName()).containsExactly("_postgresql_dropped_marks");
  }

  @Test
  void theColumnOfRowsThatANestedLevelMayHaveCommittedStays() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t VALUES (1, 'x')");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.commit();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);
    database.rollback();

    sql("SELECT 1");

    assertThat(database.getSchema().getType("t").existsProperty("s")).isTrue();
    assertThat(database.countType("t", false)).isEqualTo(1);
  }

  @Test
  void aCommitThatNothingHangsOnMakesNoRecord() {
    sql("CREATE TABLE t (id integer)");
    // rows and no schema change
    database.begin();
    sql("INSERT INTO t VALUES (1)");
    commitReplicated(() -> database.commit());
    // a schema change and no write
    database.begin();
    sql("ALTER TABLE t ADD COLUMN a text");
    commitReplicated(() -> database.commit());
    // both, on a database that is not replicated
    database.begin();
    sql("ALTER TABLE t ADD COLUMN b text");
    sql("INSERT INTO t VALUES (2, 'x', 'y')");
    database.commit();

    assertThat(database.getSchema().existsType(WITNESSES)).isFalse();
  }

  @Test
  void theRecordOfACommitThatToldIsDeleted() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t VALUES (1, 'x')");
    commitReplicated(() -> database.commit());

    assertThat(database.countType(WITNESSES, false)).isZero();
    assertThat(database.getSchema().getType("t").existsProperty("s")).isTrue();
  }

  @Test
  void aCommitWhoseRecordCannotBeWrittenFailsAndTakesItsSchemaBack() {
    sql("CREATE TABLE t (id integer)");
    database.getSchema().createDocumentType(WITNESSES).createProperty("other", Type.STRING).setMandatory(true);
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t VALUES (1, 'x')");

    assertThatThrownBy(() -> commitReplicated(() -> database.commit())).hasMessageContaining("Nothing of the transaction was sent");

    // a replicated database rolls back a commit that fails here; this one leaves that to the caller, as for any failed commit
    database.rollback();
    assertThat(database.getSchema().getType("t").existsProperty("s")).isFalse();
    assertThat(database.countType("t", false)).isZero();
  }

  @Test
  void aRecordThatThisNodeLeftWhenItStoppedIsDeletedAndThoseOfOtherNodesStay() {
    database.getSchema().createDocumentType(WITNESSES);
    final String node = database.getConfiguration().getValueAsString(GlobalConfiguration.SERVER_NAME);
    final long before = System.currentTimeMillis() - 1_000;
    database.transaction(() -> {
      database.newDocument(WITNESSES).set("state", "p").set("node", node).set("madeAt", before).save();
      database.newDocument(WITNESSES).set("state", "p").set("node", "another").set("madeAt", before).save();
    });
    reopenDatabase();

    sql("SELECT 1");

    try (final ResultSet records = database.query("sql", "SELECT node FROM " + WITNESSES)) {
      assertThat(records.stream().map(row -> row.<String>getProperty("node"))).containsExactly("another");
    }
  }

  @Test
  void aStepThatFailsAfterAnUnknownOutcomeDoesNotHoldUpThoseOfOtherTables() {
    sql("CREATE TABLE dropped (id integer)");
    sql("CREATE TABLE altered (id integer)");
    database.begin();
    sql("ALTER TABLE altered ADD COLUMN s text");
    sql("DROP TABLE dropped");
    sql("INSERT INTO altered VALUES (1, 'x')");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.rollback();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);
    // the dropped table cannot have its name back while another one has it
    database.getSchema().createDocumentType("dropped");

    sql("SELECT 1");

    assertThat(database.getSchema().getType("altered").existsProperty("s")).isFalse();
  }

  @Test
  void aUserWhoMayNotWriteOtherTypesCommitsAllTheSame() {
    // an embedded database checks permissions only with a security manager
    final String path = database.getDatabasePath();
    database.close();
    try (final DatabaseFactory factory = new DatabaseFactory(path)) {
      database = factory.setSecurity(mock(SecurityManager.class)).open();
    }
    sql("CREATE TABLE t (id integer)");
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t VALUES (1, 'x')");
    final var context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    // may write every type but the one of the records, and may not change the schema
    final SecurityDatabaseUser user = mock(SecurityDatabaseUser.class);
    final Database db = database;
    when(user.requestAccessOnFile(anyInt(), any())).thenAnswer(
        call -> !((DatabaseInternal) db).getSchema().getEmbedded().getFileById(call.getArgument(0)).getName().startsWith(WITNESSES));
    context.setCurrentUser(user);
    try {
      commitReplicated(() -> database.commit());
    } finally {
      context.setCurrentUser(null);
    }

    assertThat(database.countType("t", false)).isEqualTo(1);
  }

  @Test
  void aCommitUnderExplicitLocksWritesItsRecord() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    database.acquireLock().type("t").lock();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t VALUES (1, 'x')");

    commitReplicated(() -> database.commit());

    assertThat(database.countType("t", false)).isEqualTo(1);
  }

  @Test
  void twoCommitsInFlightDoNotFailEachOther() throws Exception {
    twoCommitsInFlight(false);
  }

  @Test
  void twoCommitsUnderExplicitLocksDoNotFailEachOther() throws Exception {
    twoCommitsInFlight(true);
  }

  /**
   * Both commits have their record. The one of table {@code a} writes it and stops, and only then the one of table {@code b} writes
   * its own, and is through before the first one is, or has to wait for it.
   */
  private void twoCommitsInFlight(final boolean locked) throws Exception {
    sql("CREATE TABLE a (id integer)");
    sql("CREATE TABLE b (id integer)");
    // the type of the records is there
    database.begin();
    sql("ALTER TABLE a ADD COLUMN first text");
    sql("INSERT INTO a VALUES (0, 'x')");
    commitReplicated(() -> database.commit());

    // both run their statements before either commits: a change of the schema waits for a commit that is on its way
    final CountDownLatch secondIsWritten = new CountDownLatch(1);
    final CountDownLatch firstIsWritten = new CountDownLatch(1);
    final CountDownLatch secondMayCommit = new CountDownLatch(1);
    final CountDownLatch secondHasItsRecord = new CountDownLatch(1);
    final CountDownLatch firstHasWritten = new CountDownLatch(1);
    final CountDownLatch secondIsThrough = new CountDownLatch(1);
    final List<Throwable> failures = new CopyOnWriteArrayList<>();
    // a callback registered before commitReplicated runs ahead of the one that writes the record, one registered in it runs after
    final Thread second = writer("b", locked, failures, () -> {
      secondIsWritten.countDown();
      await(secondMayCommit, 30);
    }, () -> {
      secondHasItsRecord.countDown();
      await(firstHasWritten, 30);
    }, null, secondIsThrough);
    second.start();
    assertThat(secondIsWritten.await(30, TimeUnit.SECONDS)).isTrue();
    final Thread first = writer("a", locked, failures, () -> {
      firstIsWritten.countDown();
      await(secondHasItsRecord, 30);
    }, null, () -> {
      firstHasWritten.countDown();
      // runs out when the second one waits for this one
      await(secondIsThrough, 2);
    }, new CountDownLatch(1));
    first.start();
    assertThat(firstIsWritten.await(30, TimeUnit.SECONDS)).isTrue();
    secondMayCommit.countDown();
    assertThat(secondHasItsRecord.await(30, TimeUnit.SECONDS)).isTrue();
    first.join();
    second.join();

    assertThat(failures).isEmpty();
    assertThat(database.countType("a", false)).isEqualTo(2);
    assertThat(database.countType("b", false)).isEqualTo(1);
  }

  private Thread writer(final String table, final boolean locked, final List<Throwable> failures, final Runnable written,
      final Runnable ahead,
      final Runnable behind, final CountDownLatch through) {
    return new Thread(() -> {
      try {
        database.begin();
        if (locked)
          database.acquireLock().type(table).lock();
        sql("ALTER TABLE " + table + " ADD COLUMN s text");
        sql("INSERT INTO " + table + " (id, s) VALUES (1, 'x')");
        written.run();
        commitReplicated(() -> {
          final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
          if (behind != null)
            transaction.addBeforeCommitCallbackIfAbsent("behind", behind);
          database.commit();
        }, ahead);
      } catch (final Throwable e) {
        failures.add(e);
      } finally {
        through.countDown();
      }
    });
  }

  private static void await(final CountDownLatch latch, final int seconds) {
    try {
      latch.await(seconds, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void theCallThatFailedDoesNotAskForTheOutcome() {
    sql("CREATE TABLE t (id integer)");
    database.begin();
    sql("ALTER TABLE t ADD COLUMN s text");
    sql("INSERT INTO t VALUES (1, 'x')");
    assertThatThrownBy(() -> commitReplicated(() -> {
      database.rollback();
      throw new TransactionOutcomeUnknownException("the reply is lost");
    })).isInstanceOf(TransactionOutcomeUnknownException.class);

    // what a server does right after a commit of its own failed
    PostgreSQLQueryEngine.afterRollback(database);
    assertThat(database.getSchema().getType("t").existsProperty("s")).isTrue();

    sql("SELECT 1");
    assertThat(database.getSchema().getType("t").existsProperty("s")).isFalse();
  }

  @Test
  void theNameOfTheRecordsIsReserved() {
    sql("CREATE TABLE t (id integer)");
    for (final String statement : new String[] { "CREATE TABLE " + WITNESSES + " (id integer)",
        "ALTER TABLE t RENAME TO " + WITNESSES, "CREATE VIEW " + WITNESSES + " AS SELECT 1",
        "CREATE SEQUENCE " + WITNESSES, "CREATE TYPE " + WITNESSES + " AS ENUM ('a')" })
      assertThatThrownBy(() -> sql(statement)).as(statement).isInstanceOf(RuntimeException.class)
          .hasMessageNotContaining("counters");
    assertThat(database.getSchema().existsType(WITNESSES)).isFalse();
  }

  @Test
  void aColumnStaysWhenTheCommitOfANestedLevelDidNotTell() {
    for (final RuntimeException told : new RuntimeException[] { new TransactionOutcomeUnknownException("the reply is lost"),
        new TransactionCommittedRemotelyException("committed, and not applied here") })
      assertThat(columnAfterNestedCommit(told)).as(told.getClass().getSimpleName()).isTrue();
  }

  @Test
  void aColumnGoesWhenTheCommitOfANestedLevelFailed() {
    assertThat(columnAfterNestedCommit(new NeedRetryException("refused"))).isFalse();
  }

  /** An outer transaction adds a column, the commit of a nested one that writes it ends as told, and the outer one rolls back. */
  private boolean columnAfterNestedCommit(final RuntimeException told) {
    final String table = ("t" + told.getClass().getSimpleName()).toLowerCase(Locale.ROOT);
    sql("CREATE TABLE " + table + " (id integer)");
    database.begin();
    sql("ALTER TABLE " + table + " ADD COLUMN s text");
    database.begin();
    sql("INSERT INTO " + table + " VALUES (1, 'x')");
    assertThatThrownBy(() -> commitReplicated(() -> {
      // whether the rows are there is up to the cluster: here only what the commit throws says
      database.rollback();
      throw told;
    })).isSameAs(told);
    database.rollback();
    return database.getSchema().getType(table).existsProperty("s");
  }

  @Test
  void aFenceThatComesFirstStopsTheCommit() throws Exception {
    final RID witness = CommitWitnesses.pending(database);
    database.begin();
    CommitWitnesses.markCommitted(database, witness);
    final AtomicReference<Boolean> committed = new AtomicReference<>();
    final Thread fence = new Thread(() -> committed.set(CommitWitnesses.hasCommitted(database, witness)));
    fence.start();
    fence.join();

    assertThat(committed.get()).isFalse();
    assertThatThrownBy(() -> database.commit()).isInstanceOf(ConcurrentModificationException.class);
    assertThat(CommitWitnesses.hasCommitted(database, witness)).isFalse();
  }

  private void commitReplicated(final Runnable commit) {
    commitReplicated(commit, null);
  }

  /** @param ahead a callback of the commit that runs ahead of the one that writes the record, {@code null} for none */
  private void commitReplicated(final Runnable commit, final Runnable ahead) {
    final LocalDatabase local = (LocalDatabase) database;
    if (ahead != null)
      local.getTransaction().addBeforeCommitCallbackIfAbsent("ahead", ahead);
    local.endTransactionAndItsSchemaChanges(local.getTransactionIfExists(), true, commit);
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }
}
