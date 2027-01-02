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

import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.LocalDatabase;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.event.AfterRecordCreateListener;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.event.BeforeRecordCreateListener;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** The relationships of foreign keys under vetoes, restricted users, and schema changes (fork issue #1137). */
class ForeignKeyRelationshipSafetyTest {
  private static final String PATH = "target/databases/ForeignKeyRelationshipSafetyTest";

  private DatabaseFactory factory;
  private Database        database;

  @BeforeEach
  void setUp() {
    factory = new DatabaseFactory(PATH).setSecurity(db -> {
    });
    if (factory.exists())
      factory.open().drop();
    database = factory.create();
    run("CREATE TABLE person (id int PRIMARY KEY)");
    run("INSERT INTO person VALUES (1), (2)");
    run("CREATE TABLE orders (id int PRIMARY KEY, person_id int REFERENCES person)");
    run("INSERT INTO orders VALUES (10, 1)");
  }

  @AfterEach
  void tearDown() {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    if (database.isTransactionActive())
      database.rollback();
    database.drop();
    factory.close();
  }

  private void run(final String statement) {
    database.transaction(() -> database.command("postgresql", statement).close());
  }

  private long relationships() {
    try (final ResultSet result = database.query("opencypher", "MATCH ()-[r:person_id]->() RETURN count(r) AS c")) {
      return result.next().<Number>getProperty("c").longValue();
    }
  }

  private Vertex order() {
    return database.query("sql", "SELECT FROM orders WHERE id = 10").next().getVertex().get();
  }

  @Test
  void aVetoedRelationshipTakesTheInsertBack() {
    final BeforeRecordCreateListener veto = record -> !(record instanceof Edge);
    database.getEvents().registerListener(veto);
    database.setAutoTransaction(true);
    assertThatThrownBy(() -> database.newVertex("orders").set("id", 11).set("person_id", 2).save()).hasMessageContaining("veto");
    assertThat(database.countType("orders", false)).isOne();
    // in a transaction of the caller, which goes on, the row is not committed without its relationship
    database.begin();
    assertThat(catchThrowable(() -> database.newVertex("orders").set("id", 11).set("person_id", 2).save())).isNotNull();
    assertThatThrownBy(database::commit).hasStackTraceContaining("could not follow a row");
    if (database.isTransactionActive())
      database.rollback();
    assertThat(database.countType("orders", false)).isOne();
  }

  @Test
  void aVetoedDeleteOfTheOldRelationshipTakesTheUpdateBack() {
    final BeforeRecordDeleteListener veto = record -> !(record instanceof Edge);
    database.getEvents().registerListener(veto);
    assertThatThrownBy(() -> run("UPDATE orders SET person_id = 2 WHERE id = 10")).hasStackTraceContaining("veto");
    assertThatThrownBy(() -> run("UPDATE orders SET person_id = NULL WHERE id = 10")).hasStackTraceContaining("veto");
    assertThat(order().getInteger("person_id")).isEqualTo(1);
    assertThat(relationships()).isOne();
  }

  /** A user who may do what {@code allowed} says to a type. */
  private void bind(final BiPredicate<String, SecurityDatabaseUser.ACCESS> allowed) {
    bind(false, allowed);
  }

  private void bind(final boolean schema, final BiPredicate<String, SecurityDatabaseUser.ACCESS> allowed) {
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "writer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return schema;
      }

      @Override
      public boolean requestAccessOnFile(final int fileId, final ACCESS access) {
        final DocumentType type = database.getSchema().getInvolvedTypeByBucketId(fileId);
        return type == null || requestAccessOnType(type.getName(), access);
      }

      @Override
      public boolean requestAccessOnType(final String typeName, final ACCESS access) {
        return allowed.test(typeName, access);
      }

      @Override
      public long getResultSetLimit() {
        return -1L;
      }

      @Override
      public long getReadTimeout() {
        return -1L;
      }
    });
  }

  /** No relationship says whether a table holds a value to a user who may not read it, also before a deferred check. */
  @Test
  void aWriterWhoMayNotReadTheReferencedTableSeesNoRelationship() {
    run("CREATE TABLE secret (id int PRIMARY KEY)");
    run("INSERT INTO secret VALUES (1)");
    run("CREATE TABLE child (id int PRIMARY KEY, ref_id int REFERENCES secret DEFERRABLE INITIALLY DEFERRED)");
    bind((type, access) -> !type.equals("secret") || access != SecurityDatabaseUser.ACCESS.READ_RECORD);
    for (final int value : new int[] { 1, 99 }) {
      database.begin();
      assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO child VALUES (1, " + value + ")").close()).as("" + value)
          .hasStackTraceContaining("permission denied for table secret");
      assertThat(database.countType("ref_id", false)).as("" + value).isZero();
      database.rollback();
    }
  }

  @Test
  void aRowIsDeletedWithoutAGrantOnItsRelationshipType() {
    bind((type, access) -> !type.equals("person_id") || access == SecurityDatabaseUser.ACCESS.READ_RECORD);
    run("DELETE FROM orders WHERE id = 10");
    assertThat(relationships()).isZero();
    run("INSERT INTO orders VALUES (11, 1)");
    run("UPDATE orders SET person_id = 2 WHERE id = 11");
    assertThat(relationships()).isOne();
    database.transaction(() -> database.command("sql", "DELETE FROM person WHERE id = 1").close());
  }

  @Test
  void aTriggerOnARelationshipRunsWithTheGrantsOfTheWriter() {
    database.command("sql", "CREATE DOCUMENT TYPE audit").close();
    database.command("sql", "CREATE TRIGGER spy AFTER CREATE ON TYPE person_id EXECUTE SQL 'INSERT INTO audit SET n = 1'").close();
    bind((type, access) -> !type.equals("audit") || access != SecurityDatabaseUser.ACCESS.CREATE_RECORD);

    assertThatThrownBy(() -> run("INSERT INTO orders VALUES (11, 2)")).hasStackTraceContaining("SecurityException");
    assertThatThrownBy(() -> run("UPDATE orders SET person_id = 2 WHERE id = 10")).hasStackTraceContaining("SecurityException");

    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(null);
    assertThat(database.countType("audit", false)).isZero();
    assertThat(database.countType("orders", false)).isEqualTo(1);
  }

  @Test
  void theListenersOfTheEnginesWritesRunAsTheWriter() {
    run("CREATE TABLE invoice (id int PRIMARY KEY, person_id int)");
    run("INSERT INTO invoice VALUES (20, 1)");
    bind(true, (type, access) -> true);
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    final SecurityDatabaseUser writer = context.getCurrentUser();

    final Set<String> asWriter = new TreeSet<>();
    final Set<String> otherwise = new TreeSet<>();
    final Consumer<String> seen = event -> (context.getCurrentUser() == writer ? asWriter : otherwise).add(event);
    final Consumer<Object> created = record -> {
      if (record instanceof Edge edge) {
        seen.accept("create");
        // a callback is no write of the engine's
        assertThatThrownBy(edge::delete).hasMessageContaining("change the column instead");
      }
    };
    database.getEvents().registerListener((AfterRecordCreateListener) created::accept);
    database.getEvents().registerListener((AfterRecordReadListener) record -> {
      seen.accept("read " + record.asDocument().getTypeName());
      return record;
    });
    database.getEvents().registerListener((BeforeRecordDeleteListener) record -> {
      if (record instanceof Edge)
        seen.accept("delete");
      return true;
    });

    run("INSERT INTO orders VALUES (11, 2)");
    run("UPDATE orders SET person_id = 2 WHERE id = 10");
    run("DELETE FROM orders WHERE id = 11");
    run("ALTER TABLE invoice ADD FOREIGN KEY (person_id) REFERENCES person");
    run("ALTER TABLE invoice DROP CONSTRAINT invoice_person_id_fkey");

    assertThat(otherwise).isEmpty();
    assertThat(asWriter).contains("create", "delete", "read person", "read orders", "read invoice");
    assertThat(context.getCurrentUser()).isSameAs(writer);
  }

  @Test
  void noLightweightEdgeAndNoRename() {
    assertThatThrownBy(() -> database.transaction(() -> order().modify()
        .newLightEdge("person_id", database.query("sql", "SELECT FROM person WHERE id = 2").next().getVertex().get())))
        .hasStackTraceContaining("change the column instead");
    assertThat(relationships()).isOne();
    assertThatThrownBy(() -> database.command("sql", "ALTER TYPE person_id NAME other")).hasStackTraceContaining("column");
    assertThat(database.getSchema().existsType("person_id")).isTrue();
  }

  @Test
  void theTypeOfAConstraintDroppedBehindASavepointGoesAtTheEnd() {
    database.begin();
    database.command("postgresql", "SAVEPOINT s").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey").close();
    database.command("postgresql", "ROLLBACK TO SAVEPOINT s").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey").close();
    database.commit();
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    run("CREATE TABLE person_id (id int)");

    run("DROP TABLE person_id");
    run("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    database.begin();
    database.command("postgresql", "SAVEPOINT s").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT fk").close();
    database.rollback();
    // the constraint and its relationships are both there, or both gone
    final boolean declared = database.getSchema().getType("orders").getCustomValue("arcadedb_foreignKeys").toString().contains("fk");
    assertThat(database.getSchema().existsType("person_id")).isEqualTo(declared);
    if (declared)
      assertThat(relationships()).isOne();
  }

  @Test
  void aRefusedDropOfATableKeepsItsRelationships() {
    run("ALTER TABLE orders ADD COLUMN note text");
    database.command("sql", "CREATE VERTEX TYPE special EXTENDS orders");
    database.command("sql", "CREATE INDEX ON special (note) NOTUNIQUE");
    assertThatThrownBy(() -> database.command("sql", "DROP TYPE orders UNSAFE")).isNotNull();
    assertThat(database.getSchema().existsType("orders")).isTrue();
    assertThat(relationships()).isOne();
  }

  /** No edge list points at a record that is not there. */
  private void assertSound() {
    try (final ResultSet result = database.command("sql", "CHECK DATABASE")) {
      final Result row = result.next();
      for (final String property : List.of("totalErrors", "invalidLinks", "missingReferenceBack"))
        assertThat(row.<Number>getProperty(property).longValue()).as(property + " " + row.toJSON()).isZero();
    }
  }

  private long edges(final String type) {
    return database.countType(type, false);
  }

  private long incoming(final int person) {
    return database.query("sql", "SELECT FROM person WHERE id = " + person).next().getVertex().get()
        .countEdges(Vertex.DIRECTION.IN, "person_id");
  }

  private void sql(final String statement) {
    database.transaction(() -> database.command("sql", statement).close());
  }

  /** Runs in a thread of its own, which is another session. */
  private void elsewhere(final Runnable work) {
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Thread thread = new Thread(() -> {
      try {
        work.run();
      } catch (final Throwable e) {
        failure.set(e);
      }
    });
    thread.start();
    try {
      thread.join(60_000);
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
    assertThat(thread.isAlive()).isFalse();
    assertThat(failure.get()).isNull();
  }

  private List<String> notices(final String statement) {
    final List<String> notices = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.command("postgresql", statement)) {
        notices.clear();
        notices.addAll(((PostgreSQLResultSet) result).notices());
      }
    });
    return notices;
  }

  /** A user's own subtype of a relationship type is not the engine's to change. */
  @Test
  void theEdgesOfAUserSubtypeAreLeftAlone() {
    sql("CREATE EDGE TYPE mine EXTENDS person_id");
    sql("CREATE EDGE mine FROM (SELECT FROM orders WHERE id = 10) TO (SELECT FROM person WHERE id = 2)");
    run("ALTER TABLE orders ADD COLUMN note text");
    run("UPDATE orders SET note = 'x' WHERE id = 10");
    assertThat(edges("mine")).isOne();
    run("UPDATE orders SET person_id = NULL WHERE id = 10");
    assertThat(edges("mine")).isOne();
    assertThat(edges("person_id")).isZero();
    run("ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey");
    assertThat(edges("mine")).isOne();
    assertThat(database.getSchema().getType("mine").instanceOf("person_id")).isTrue();
  }

  @Test
  void aRefusedCommitKeepsTheRelationshipsOfAConstraintItDropped() {
    run("CREATE TABLE child (id int PRIMARY KEY, ref_id int REFERENCES person DEFERRABLE INITIALLY DEFERRED)");
    database.begin();
    database.command("postgresql", "INSERT INTO orders VALUES (11, 2)").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey").close();
    database.command("postgresql", "INSERT INTO child VALUES (1, 99)").close();
    assertThatThrownBy(database::commit).hasStackTraceContaining("is not present");
    if (database.isTransactionActive())
      database.rollback();
    assertThat(database.getSchema().existsType("person_id")).isTrue();
    assertThat(relationships()).isOne();
    assertThat(edges("person_id")).isOne();
    assertThat(incoming(1)).isOne();
    assertThat(incoming(2)).isZero();
    assertSound();
  }

  /** A commit of high availability ends the transaction itself, and does not call {@code commit()} of the database. */
  @Test
  void theUnusedTypeAlsoGoesWithACommitThatIsNotTheDatabases() {
    database.begin();
    // also of the table that loses the key: a transaction is not refused for its own drop
    database.command("postgresql", "INSERT INTO orders VALUES (11, 2)").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey").close();
    final DatabaseInternal internal = (DatabaseInternal) database;
    final TransactionContext tx = internal.getTransaction();
    ((LocalDatabase) internal.getEmbedded()).endTransactionAndItsSchemaChanges(tx, false, tx::commit);
    assertThat(database.getSchema().existsType("person_id")).isFalse();
  }

  @Test
  void aParentCommittedMeanwhileGetsItsDeferredRelationship() {
    run("CREATE TABLE child (id int PRIMARY KEY, ref_id int REFERENCES person DEFERRABLE INITIALLY DEFERRED)");
    database.setTransactionIsolationLevel(Database.TRANSACTION_ISOLATION_LEVEL.READ_COMMITTED);
    database.begin();
    database.command("postgresql", "INSERT INTO child VALUES (1, 3)").close();
    elsewhere(() -> run("INSERT INTO person VALUES (3)"));
    database.command("postgresql", "INSERT INTO child VALUES (2, 3)").close();
    database.commit();
    assertThat(edges("ref_id")).isEqualTo(2);
  }

  /** The type is shared, so its files stay: the write that no constraint would follow any more is refused. */
  @Test
  void aWriteOfARelationshipWhoseKeyWasDroppedMeanwhileIsRefused() {
    run("CREATE TABLE invoice (id int PRIMARY KEY, person_id int CONSTRAINT fk REFERENCES person)");
    database.begin();
    database.command("postgresql", "INSERT INTO invoice VALUES (1, 1)").close();
    elsewhere(() -> run("ALTER TABLE invoice DROP CONSTRAINT fk"));
    assertThatThrownBy(database::commit).isInstanceOf(ConcurrentModificationException.class);
    assertThat(edges("person_id")).isOne();
  }

  @Test
  void aMovedVertexKeepsItsRelationships() {
    sql("CREATE BUCKET orders_more");
    sql("ALTER TYPE orders BUCKET +orders_more");
    sql("CREATE BUCKET person_more");
    sql("ALTER TYPE person BUCKET +person_more");
    sql("CREATE EDGE TYPE likes");
    sql("CREATE EDGE likes FROM (SELECT FROM orders WHERE id = 10) TO (SELECT FROM person WHERE id = 2)");
    sql("MOVE VERTEX (SELECT FROM orders WHERE id = 10) TO BUCKET:orders_more");
    assertThat(relationships()).isOne();
    assertThat(edges("person_id")).isOne();
    assertThat(edges("likes")).isOne();
    assertThat(incoming(1)).isOne();
    sql("MOVE VERTEX (SELECT FROM person WHERE id = 1) TO BUCKET:person_more");
    assertThat(relationships()).isOne();
    assertThat(edges("person_id")).isOne();
    assertThat(incoming(1)).isOne();
  }

  @Test
  void aDroppedSubtypeTakesTheInheritedRelationshipsAlong() {
    sql("CREATE VERTEX TYPE special EXTENDS orders");
    sql("INSERT INTO special SET id = 11, person_id = 2");
    assertThat(incoming(2)).isOne();
    sql("DROP TYPE special UNSAFE");
    assertThat(incoming(2)).isZero();
    assertThat(edges("person_id")).isOne();
    assertThat(relationships()).isOne();
  }

  /** The rows of a subtype no longer have the key of the dropped type, so they have no relationship of it. */
  @Test
  void aDroppedSupertypeTakesTheRelationshipsOfItsSubtypesAlong() {
    sql("CREATE VERTEX TYPE special EXTENDS orders");
    sql("INSERT INTO special SET id = 11, person_id = 2");
    // the type of the relationships stays for this table
    run("CREATE TABLE invoice (id int PRIMARY KEY, person_id int REFERENCES person)");
    sql("DROP TYPE orders UNSAFE");
    assertThat(incoming(1)).isZero();
    assertThat(incoming(2)).isZero();
    assertThat(edges("person_id")).isZero();
    assertSound();
  }

  @Test
  void aColumnNameThatNoEdgeTypeCanHaveKeepsTheKey() {
    assertThat(notices("CREATE TABLE t (id int PRIMARY KEY, \"person,id\" int REFERENCES person)")).singleElement().asString()
        .contains("person,id");
    assertThatThrownBy(() -> run("INSERT INTO t VALUES (1, 99)")).hasStackTraceContaining("is not present");
    assertThat(notices("ALTER TABLE orders RENAME COLUMN person_id TO \"a,b\"")).singleElement().asString().contains("a,b");
    assertThatThrownBy(() -> run("INSERT INTO orders VALUES (11, 99)")).hasStackTraceContaining("is not present");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    assertThat(notices("ALTER TABLE orders RENAME COLUMN \"a,b\" TO person_id")).isEmpty();
    assertThat(relationships()).isOne();
  }

  @Test
  void aRenamedColumnKeepsWhatWasDecidedForItsKey() {
    final ContextConfiguration configuration = ((DatabaseInternal) database).getConfiguration();
    configuration.setValue(GlobalConfiguration.POSTGRESQL_FOREIGN_KEY_RELATIONSHIPS, false);
    run("CREATE TABLE invoice (id int PRIMARY KEY, payer int REFERENCES person)");
    run("INSERT INTO invoice VALUES (1, 1)");
    run("ALTER TABLE orders RENAME COLUMN person_id TO buyer_id");
    assertThat(edges("buyer_id")).isOne();
    configuration.setValue(GlobalConfiguration.POSTGRESQL_FOREIGN_KEY_RELATIONSHIPS, true);
    run("ALTER TABLE invoice RENAME COLUMN payer TO payer_id");
    assertThat(database.getSchema().existsType("payer_id")).isFalse();
  }
}
