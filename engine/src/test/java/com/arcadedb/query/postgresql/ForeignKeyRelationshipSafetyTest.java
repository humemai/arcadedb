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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.event.BeforeRecordCreateListener;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.function.BiPredicate;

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
    DatabaseContext.INSTANCE.getContext(database.getDatabasePath()).setCurrentUser(new SecurityDatabaseUser() {
      @Override
      public String getName() {
        return "writer";
      }

      @Override
      public boolean requestAccessOnDatabase(final DATABASE_ACCESS access) {
        return false;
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
}
