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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.event.AfterRecordCreateListener;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A foreign key declared in the {@code postgresql} language is a relationship that openCypher follows (fork issue #1137). */
class ForeignKeyRelationshipTest extends TestHelper {

  private void tables(final String reference) {
    pg("CREATE TABLE person (id int PRIMARY KEY, name text)");
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int REFERENCES person " + reference + ")");
    pg("INSERT INTO person VALUES (1, 'Ada')");
    pg("INSERT INTO person VALUES (2, 'Bob')");
    pg("INSERT INTO orders VALUES (10, 1)");
  }

  private void pg(final String statement) {
    database.transaction(() -> database.command("postgresql", statement).close());
  }

  private void write(final String language, final String statement) {
    database.transaction(() -> database.command(language, statement).close());
  }

  /** The relationships as "order&gt;person name", sorted. */
  private List<String> links() {
    return links("person_id");
  }

  private List<String> links(final String type) {
    final List<String> found = new ArrayList<>();
    try (final ResultSet result = database.query("opencypher", "MATCH (o)-[:" + type + "]->(p) RETURN o.id AS o, p.name AS n")) {
      while (result.hasNext()) {
        final Result row = result.next();
        found.add(row.getProperty("o") + ">" + row.getProperty("n"));
      }
    }
    Collections.sort(found);
    return found;
  }

  /** The edges that ADD FOREIGN KEY makes are committed apart from the block, which still takes back all it changed. */
  @Test
  void aRollbackTakesBackWhatTheBlockChangedBeforeTheKey() {
    pg("CREATE TABLE person (id int PRIMARY KEY, name text)");
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int, price int)");
    pg("INSERT INTO person VALUES (1, 'Ada')");
    pg("INSERT INTO orders VALUES (10, 1, 5)");

    database.begin();
    database.command("postgresql", "ALTER TABLE orders ADD CONSTRAINT cheap CHECK (price < 10)").close();
    database.command("postgresql", "ALTER TABLE orders ADD CONSTRAINT one_price UNIQUE (price)").close();
    database.command("postgresql", "ALTER TABLE orders ADD FOREIGN KEY (person_id) REFERENCES person").close();
    database.rollback();

    // neither the check nor the unique key is left
    pg("INSERT INTO orders VALUES (11, 1, 50)");
    pg("INSERT INTO orders VALUES (12, 1, 50)");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
  }

  /** A row that a listener writes while the edges are made is committed with them, so what the block changed for it stays. */
  @Test
  void aRollbackKeepsWhatARowOfAListenerNeeds() {
    pg("CREATE TABLE person (id int PRIMARY KEY, name text)");
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int)");
    pg("CREATE TABLE audit (id int, note text NOT NULL)");
    pg("INSERT INTO person VALUES (1, 'Ada')");
    pg("INSERT INTO orders VALUES (10, 1)");
    final AfterRecordCreateListener audit = record -> {
      if (record.asDocument() instanceof Edge)
        database.command("postgresql", "INSERT INTO audit (id) VALUES (1)").close();
    };
    database.getEvents().registerListener(audit);
    try {
      database.begin();
      database.command("postgresql", "ALTER TABLE audit ALTER COLUMN note DROP NOT NULL").close();
      database.command("postgresql", "ALTER TABLE orders ADD FOREIGN KEY (person_id) REFERENCES person").close();
      database.rollback();
    } finally {
      database.getEvents().unregisterListener(audit);
    }

    // the row of the listener is there, so the column stays nullable
    pg("INSERT INTO audit (id) VALUES (2)");
    assertThat(database.countType("audit", false)).isEqualTo(2);
  }

  @Test
  void insertUpdateNullAndDelete() {
    tables("");
    assertThat(links()).containsExactly("10>Ada");
    pg("INSERT INTO orders VALUES (11, 2)");
    pg("INSERT INTO orders VALUES (12, NULL)");
    assertThat(links()).containsExactly("10>Ada", "11>Bob");
    pg("UPDATE orders SET person_id = 2 WHERE id = 10");
    assertThat(links()).containsExactly("10>Bob", "11>Bob");
    pg("UPDATE orders SET person_id = NULL WHERE id = 10");
    assertThat(links()).containsExactly("11>Bob");
    pg("UPDATE orders SET person_id = 1 WHERE id = 12");
    assertThat(links()).containsExactly("11>Bob", "12>Ada");
    pg("UPDATE orders SET id = 13 WHERE id = 12");
    assertThat(links()).containsExactly("11>Bob", "13>Ada");
    pg("DELETE FROM orders WHERE id = 11");
    assertThat(links()).containsExactly("13>Ada");
    pg("UPDATE person SET name = 'Eve' WHERE id = 1");
    assertThat(links()).containsExactly("13>Eve");
  }

  @Test
  void writesFromSqlOpenCypherAndJava() {
    tables("");
    write("sql", "INSERT INTO orders SET id = 11, person_id = 2");
    write("opencypher", "CREATE (:orders {id: 12, person_id: 2})");
    assertThat(links()).containsExactly("10>Ada", "11>Bob", "12>Bob");
    write("sql", "UPDATE orders SET person_id = 1 WHERE id = 11");
    write("opencypher", "MATCH (o:orders {id: 12}) SET o.person_id = null");
    assertThat(links()).containsExactly("10>Ada", "11>Ada");
    write("opencypher", "MATCH (o:orders {id: 11}) DETACH DELETE o");
    write("sql", "DELETE FROM orders WHERE id = 12");
    assertThat(links()).containsExactly("10>Ada");
    database.transaction(() -> {
      final Vertex row = database.query("sql", "SELECT FROM orders WHERE id = 10").next().getVertex().get();
      row.modify().set("person_id", 2).save();
    });
    assertThat(links()).containsExactly("10>Bob");
    // without a transaction of the caller
    database.setAutoTransaction(true);
    database.query("sql", "SELECT FROM orders WHERE id = 10").next().getVertex().get().modify().set("person_id", 1).save();
    assertThat(links()).containsExactly("10>Ada");
    database.newVertex("orders").set("id", 14).set("person_id", 2).save();
    assertThat(links()).containsExactly("10>Ada", "14>Bob");
  }

  @Test
  void oneStatementSeesItsOwnRelationships() {
    tables("");
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO orders VALUES (11, 2)").close();
      assertThat(links()).containsExactly("10>Ada", "11>Bob");
      database.command("postgresql", "UPDATE orders SET person_id = 1 WHERE id = 11").close();
      database.command("postgresql", "UPDATE orders SET person_id = 2 WHERE id = 11").close();
      assertThat(links()).containsExactly("10>Ada", "11>Bob");
    });
    assertThat(links()).containsExactly("10>Ada", "11>Bob");
  }

  @Test
  void rollbackAndSavepoint() {
    tables("");
    database.begin();
    database.command("postgresql", "UPDATE orders SET person_id = 2 WHERE id = 10").close();
    database.command("postgresql", "INSERT INTO orders VALUES (11, 2)").close();
    database.rollback();
    assertThat(links()).containsExactly("10>Ada");
    // a statement that fails leaves nothing behind, and the transaction goes on
    database.begin();
    assertThatThrownBy(() -> database.command("postgresql", "INSERT INTO orders VALUES (11, 2), (12, 99)").close())
        .hasStackTraceContaining("violates foreign key constraint");
    database.command("postgresql", "INSERT INTO orders VALUES (13, 2)").close();
    assertThatThrownBy(() -> database.command("postgresql", "UPDATE orders SET person_id = 99").close())
        .hasStackTraceContaining("violates foreign key constraint");
    database.commit();
    assertThat(links()).containsExactly("10>Ada", "13>Bob");
    database.begin();
    database.command("postgresql", "DELETE FROM orders WHERE id = 13").close();
    assertThatThrownBy(() -> database.command("postgresql", "DELETE FROM person WHERE id = 1").close())
        .hasStackTraceContaining("violates foreign key constraint");
    database.commit();
    assertThat(links()).containsExactly("10>Ada");
  }

  @Test
  void cascadeAndSetNull() {
    tables("ON DELETE CASCADE ON UPDATE CASCADE");
    pg("INSERT INTO orders VALUES (11, 2)");
    pg("UPDATE person SET id = 5 WHERE id = 1");
    assertThat(links()).containsExactly("10>Ada", "11>Bob");
    pg("DELETE FROM person WHERE id = 5");
    assertThat(links()).containsExactly("11>Bob");
    database.command("postgresql", "DROP TABLE orders").close();
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int REFERENCES person ON DELETE SET NULL)");
    pg("INSERT INTO orders VALUES (10, 2)");
    assertThat(links()).containsExactly("10>Bob");
    pg("DELETE FROM person WHERE id = 2");
    assertThat(links()).isEmpty();
  }

  @Test
  void deferredAndReplacedReferencedRows() {
    tables("DEFERRABLE INITIALLY DEFERRED");
    // the referring row first
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO orders VALUES (11, 3)").close();
      database.command("postgresql", "INSERT INTO person VALUES (3, 'Cyd')").close();
    });
    assertThat(links()).containsExactly("10>Ada", "11>Cyd");
    // the referenced row replaced under the same key
    database.transaction(() -> {
      database.command("postgresql", "DELETE FROM person WHERE id = 3").close();
      database.command("postgresql", "INSERT INTO person VALUES (3, 'Dee')").close();
    });
    assertThat(links()).containsExactly("10>Ada", "11>Dee");
    // two keys swapped
    database.transaction(() -> {
      database.command("sql", "UPDATE person SET id = 100 WHERE id = 1").close();
      database.command("sql", "UPDATE person SET id = 1 WHERE id = 3").close();
      database.command("sql", "UPDATE person SET id = 3 WHERE id = 100").close();
    });
    assertThat(links()).containsExactly("10>Dee", "11>Ada");
    // a key moved away and another row given it
    database.transaction(() -> {
      database.command("sql", "UPDATE person SET id = 50 WHERE id = 1").close();
      database.command("sql", "INSERT INTO person SET id = 1, name = 'Fay'").close();
    });
    assertThat(links()).containsExactly("10>Fay", "11>Ada");
  }

  @Test
  void selfReference() {
    pg("CREATE TABLE emp (id int PRIMARY KEY, name text, boss_id int REFERENCES emp)");
    pg("INSERT INTO emp VALUES (2, 'b', 1), (1, 'a', NULL), (3, 'c', 3)");
    assertThat(links("boss_id")).containsExactly("2>a", "3>c");
    pg("DELETE FROM emp WHERE id = 3");
    assertThat(links("boss_id")).containsExactly("2>a");
  }

  @Test
  void reload() {
    tables("");
    reopenDatabase();
    assertThat(links()).containsExactly("10>Ada");
    pg("INSERT INTO orders VALUES (11, 2)");
    assertThat(links()).containsExactly("10>Ada", "11>Bob");
    assertThatThrownBy(() -> write("sql", "DELETE FROM person_id")).hasStackTraceContaining("change the column instead");
    assertThat(database.command("sql", "CHECK DATABASE").next().<Number>getProperty("autoFix").intValue()).isZero();
    assertThat(links()).containsExactly("10>Ada", "11>Bob");
  }

  @Test
  void backfillAndDrop() {
    pg("CREATE TABLE person (id int PRIMARY KEY, name text)");
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int)");
    pg("INSERT INTO person VALUES (1, 'Ada'), (2, 'Bob')");
    pg("INSERT INTO orders VALUES (10, 1), (11, 2), (12, NULL), (13, 99)");
    assertThatThrownBy(() -> pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person"))
        .hasStackTraceContaining("violates foreign key constraint");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    pg("DELETE FROM orders WHERE id = 13");
    pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    assertThat(links()).containsExactly("10>Ada", "11>Bob");

    // a second table shares the edge type, and dropping its constraint leaves the first one alone
    pg("CREATE TABLE note (id int PRIMARY KEY, person_id int REFERENCES person)");
    pg("INSERT INTO note VALUES (90, 1)");
    assertThat(links()).containsExactly("10>Ada", "11>Bob", "90>Ada");
    pg("ALTER TABLE orders DROP CONSTRAINT fk");
    assertThat(links()).containsExactly("90>Ada");
    database.command("postgresql", "DROP TABLE note").close();
    assertThat(database.getSchema().existsType("person_id")).isFalse();

    pg("ALTER TABLE orders ADD COLUMN buyer_id int DEFAULT 2 REFERENCES person");
    assertThat(links("buyer_id")).containsExactly("10>Bob", "11>Bob", "12>Bob");
    pg("ALTER TABLE orders DROP COLUMN buyer_id");
    assertThat(database.getSchema().existsType("buyer_id")).isFalse();
  }

  @Test
  void renameAndTruncate() {
    tables("");
    pg("ALTER TABLE orders RENAME COLUMN person_id TO buyer_id");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    assertThat(links("buyer_id")).containsExactly("10>Ada");
    pg("ALTER TABLE orders RENAME TO purchase");
    pg("ALTER TABLE person RENAME TO customer");
    pg("ALTER TABLE customer RENAME COLUMN id TO number");
    assertThat(links("buyer_id")).containsExactly("10>Ada");
    pg("INSERT INTO purchase VALUES (11, 2)");
    assertThat(links("buyer_id")).containsExactly("10>Ada", "11>Bob");
    pg("TRUNCATE purchase");
    assertThat(links("buyer_id")).isEmpty();
    pg("INSERT INTO purchase VALUES (12, 2)");
    pg("TRUNCATE customer CASCADE");
    assertThat(links("buyer_id")).isEmpty();
    assertThat(database.command("sql", "CHECK DATABASE").next().<Number>getProperty("autoFix").intValue()).isZero();
  }

  private String failure(final String language, final String statement) {
    try {
      write(language, statement);
      return "no failure";
    } catch (final RuntimeException e) {
      return e.toString() + " " + e.getCause();
    }
  }

  @Test
  void directWritesAreRefused() {
    tables("");
    for (final String[] statement : new String[][] {
        { "opencypher", "MATCH (o:orders), (p:person) CREATE (o)-[:person_id]->(p)" },
        { "opencypher", "MATCH ()-[r:person_id]->() DELETE r" },
        { "sql", "CREATE EDGE person_id FROM (SELECT FROM orders) TO (SELECT FROM person)" },
        { "sql", "DELETE FROM person_id" },
        { "sql", "UPDATE person_id SET x = 1" },
        { "sql", "DROP TYPE person_id UNSAFE" } })
      assertThat(failure(statement[0], statement[1])).as(statement[1]).contains("column");
    assertThatThrownBy(() -> database.transaction(() -> {
      final Vertex row = database.query("sql", "SELECT FROM orders").next().getVertex().get();
      for (final Edge edge : row.getEdges(Vertex.DIRECTION.OUT, "person_id"))
        edge.delete();
    })).hasStackTraceContaining("change the column instead");
    assertThat(links()).containsExactly("10>Ada");
    // deleting a vertex takes its relationships along
    pg("INSERT INTO orders VALUES (11, 2)");
    write("sql", "DELETE FROM orders WHERE id = 11");
    assertThat(links()).containsExactly("10>Ada");
  }

  @Test
  void matchWithoutLabelsAndCatalog() {
    tables("");
    try (final ResultSet result = database.query("opencypher", "MATCH ()-[r:person_id]->() RETURN count(r) AS c")) {
      assertThat(result.next().<Number>getProperty("c").longValue()).isOne();
    }
    try (final ResultSet result = database.query("postgresql",
        "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name")) {
      final List<String> names = new ArrayList<>();
      while (result.hasNext())
        names.add(result.next().getProperty("table_name"));
      assertThat(names).containsExactly("orders", "person");
    }
  }

  @Test
  void aTakenNameAndCompositeKeysGiveANotice() {
    pg("CREATE TABLE person (id int PRIMARY KEY, a int, b int, UNIQUE (a, b))");
    assertThat(notices("CREATE TABLE orders (id int PRIMARY KEY, person int REFERENCES person)")).singleElement().asString()
        .contains("person_id");
    assertThat(notices("CREATE TABLE line (id int PRIMARY KEY, a int, b int, FOREIGN KEY (a, b) REFERENCES person (a, b))"))
        .singleElement().asString().contains("several columns");
    pg("INSERT INTO person VALUES (1, 1, 1)");
    pg("INSERT INTO orders VALUES (1, 1)");
    assertThat(notices("ALTER TABLE orders RENAME COLUMN person TO person_id")).isEmpty();
    try (final ResultSet result = database.query("opencypher", "MATCH ()-[r:person_id]->() RETURN count(r) AS c")) {
      assertThat(result.next().<Number>getProperty("c").longValue()).isOne();
    }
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

  @Test
  void aConstraintAddedInATransactionThatRollsBack() {
    pg("CREATE TABLE person (id int PRIMARY KEY, name text)");
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int)");
    pg("INSERT INTO person VALUES (1, 'Ada')");
    pg("INSERT INTO orders VALUES (10, 1)");
    database.begin();
    database.command("postgresql", "ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person").close();
    database.rollback();
    // the constraint and its relationships stay or go together
    final boolean declared = database.getSchema().getType("orders").getCustomValue("arcadedb_foreignKeys") != null;
    assertThat(declared ? links() : List.of()).hasSize(declared ? 1 : 0);
    assertThat(database.getSchema().existsType("person_id")).isEqualTo(declared);
  }

  /** An assignment after the save is written by the commit: the relationship follows it. */
  @Test
  void anAssignmentAfterTheSave() {
    tables("");
    database.transaction(() -> {
      final var row = database.query("sql", "SELECT FROM orders WHERE id = 10").next().getVertex().get().modify();
      row.set("id", 10).save();
      row.set("person_id", 2);
    });
    assertThat(links()).containsExactly("10>Bob");
  }

  /** Ordinary edges: they have an id in openCypher, one for each row, however often the row is written. */
  @Test
  void oneEdgeRecordForEachRow() {
    tables("");
    pg("UPDATE orders SET id = 11 WHERE id = 10");
    pg("UPDATE orders SET person_id = 2 WHERE id = 11");
    assertThat(database.countType("person_id", false)).isOne();
    try (final ResultSet result = database.query("opencypher", "MATCH ()-[r:person_id]->() RETURN id(r) AS id")) {
      assertThat(result.next().<Object>getProperty("id")).isNotNull();
    }
    pg("DELETE FROM orders WHERE id = 11");
    assertThat(database.countType("person_id", false)).isZero();
  }

  @Test
  void aConstraintReplacedBehindASavepoint() {
    tables("");
    database.begin();
    database.command("postgresql", "SAVEPOINT s").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey").close();
    database.command("postgresql", "ROLLBACK TO SAVEPOINT s").close();
    database.commit();
    assertThat(links()).containsExactly("10>Ada");
    database.begin();
    database.command("postgresql", "SAVEPOINT s").close();
    database.command("postgresql", "ALTER TABLE orders DROP CONSTRAINT orders_person_id_fkey").close();
    database.commit();
    assertThat(links()).isEmpty();
    assertThat(database.getSchema().existsType("person_id")).isFalse();
  }

  @Test
  void theSettingIsReadAtTheDeclaration() {
    ((DatabaseInternal) database).getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_FOREIGN_KEY_RELATIONSHIPS, false);
    tables("");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    ((DatabaseInternal) database).getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_FOREIGN_KEY_RELATIONSHIPS, true);
    pg("INSERT INTO orders VALUES (11, 2)");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
  }
}
