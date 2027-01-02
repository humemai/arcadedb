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
import com.arcadedb.event.BeforeRecordCreateListener;
import com.arcadedb.event.BeforeRecordDeleteListener;
import com.arcadedb.graph.Edge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The relationships of a table with many rows are made and removed in transactions of their own, within the heap budget of one
 * statement (fork issue #1137).
 */
class ForeignKeyRelationshipBackfillTest extends TestHelper {
  private static final int ROWS = 30_000;

  private Object budget;

  @Override
  protected void beginTest() {
    budget = GlobalConfiguration.QUERY_MAX_HEAP_RAM.getValue();
    pg("CREATE TABLE person (id int PRIMARY KEY)");
    pg("INSERT INTO person SELECT g FROM generate_series(0, 99) AS g");
    pg("CREATE TABLE orders (id int PRIMARY KEY, person_id int)");
    for (int from = 0; from < ROWS; from += 1_000)
      pg("INSERT INTO orders SELECT g, g % 100 FROM generate_series(" + from + ", " + (from + 999) + ") AS g");
  }

  @AfterEach
  void restoreBudget() {
    GlobalConfiguration.QUERY_MAX_HEAP_RAM.setValue(budget);
  }

  private void pg(final String statement) {
    database.command("postgresql", statement).close();
  }

  @Test
  void addConstraintAddColumnAndDropsStayWithinTheBudget() {
    GlobalConfiguration.QUERY_MAX_HEAP_RAM.setValue(12);
    pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    assertThat(database.countType("person_id", false)).isEqualTo(ROWS);
    pg("ALTER TABLE orders DROP CONSTRAINT fk");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    pg("DROP TABLE orders");
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    assertThat(database.command("sql", "CHECK DATABASE").next().<Number>getProperty("autoFix").intValue()).isZero();
  }

  @Test
  void aFailureAfterSomeBatchesLeavesNothing() {
    final AtomicInteger made = new AtomicInteger();
    final BeforeRecordCreateListener veto = record -> !(record instanceof Edge) || made.incrementAndGet() < ROWS / 2;
    database.getEvents().registerListener(veto);
    assertThatThrownBy(() -> pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person"))
        .hasStackTraceContaining("veto");
    database.getEvents().unregisterListener(veto);
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    assertThat(database.getSchema().getType("orders").getCustomValue("arcadedb_foreignKeys")).isNull();
    assertThat(database.command("sql", "CHECK DATABASE").next().<Number>getProperty("autoFix").intValue()).isZero();
    // and the statement can run again
    pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    assertThat(database.countType("person_id", false)).isEqualTo(ROWS);
  }

  /** Rows that a transaction wrote are seen by it alone, so there the budget of that transaction holds, and the error says so. */
  @Test
  void aTransactionWithWritesOverTheBudgetSaysWhatToDo() {
    GlobalConfiguration.QUERY_MAX_HEAP_RAM.setValue(12);
    database.command("postgresql", "BEGIN").close();
    pg("INSERT INTO orders VALUES (1000000, 1)");
    assertThatThrownBy(() -> pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person"))
        .hasStackTraceContaining("statement of its own");
    database.command("postgresql", "ROLLBACK").close();
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    assertThat(database.countType("orders", false)).isEqualTo(ROWS);
  }

  @Test
  void aDropTableThatFailsAfterSomeBatchesKeepsEveryRelationship() {
    pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    final AtomicInteger deleted = new AtomicInteger();
    final BeforeRecordDeleteListener veto = record -> !(record instanceof Edge) || deleted.incrementAndGet() != ROWS / 2;
    database.getEvents().registerListener(veto);
    assertThatThrownBy(() -> database.getSchema().dropType("orders")).hasStackTraceContaining("veto");
    database.getEvents().unregisterListener(veto);
    assertThat(database.countType("orders", false)).isEqualTo(ROWS);
    assertThat(database.countType("person_id", false)).isEqualTo(ROWS);
  }

  /** The change that takes a failure back can fail too: it is tried once. */
  @Test
  void aFailureThatCannotBeTakenBackEnds() {
    final AtomicInteger made = new AtomicInteger();
    final BeforeRecordCreateListener noCreate = record -> !(record instanceof Edge) || made.incrementAndGet() < ROWS / 2;
    final BeforeRecordDeleteListener noDelete = record -> !(record instanceof Edge);
    database.getEvents().registerListener(noCreate);
    database.getEvents().registerListener(noDelete);
    assertThatThrownBy(() -> pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person"))
        .hasStackTraceContaining("veto");
    database.getEvents().unregisterListener(noCreate);
    database.getEvents().unregisterListener(noDelete);
    assertThat(database.getSchema().getType("orders").getCustomValue("arcadedb_foreignKeys")).isNull();
  }

  /**
   * Writers beside the backfill leave one relationship for each row, to the row its column names. The rows have a relationship
   * of another type already, so that a new one is appended to a list, which concurrent transactions can merge.
   */
  @Test
  void rowsWrittenBesideTheBackfillHaveOneRelationship() throws Exception {
    database.getSchema().createEdgeType("note");
    database.transaction(() -> database.command("opencypher",
        "MATCH (o:orders) MATCH (p:person {id: 0}) CREATE (o)-[:note]->(p)").close());
    for (int round = 0; round < 3; round++) {
      final AtomicBoolean done = new AtomicBoolean();
      final AtomicReference<Throwable> failure = new AtomicReference<>();
      final Thread[] writers = new Thread[4];
      for (int w = 0; w < writers.length; w++) {
        final int first = w;
        writers[w] = new Thread(() -> {
          for (int i = first; !done.get(); i += writers.length) {
            final int id = i * 97 % ROWS;
            try {
              database.transaction(() -> database.command("postgresql",
                  "UPDATE orders SET person_id = (person_id + 1) % 100 WHERE id = " + id).close(), false, 100);
            } catch (final Throwable e) {
              failure.set(e);
            }
          }
        });
        writers[w].start();
      }
      pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
      done.set(true);
      for (final Thread writer : writers)
        writer.join();
      assertThat(failure.get()).isNull();
      assertThat(database.countType("person_id", false)).isEqualTo(ROWS);
      try (final var result = database.query("opencypher",
          "MATCH (o:orders)-[:person_id]->(p:person) WHERE o.person_id = p.id RETURN count(*) AS c")) {
        assertThat(result.next().<Number>getProperty("c").intValue()).isEqualTo(ROWS);
      }
      pg("ALTER TABLE orders DROP CONSTRAINT fk");
    }
  }

  /** In a transaction with writes of its own the rows are changed in it, and a rollback takes the constraint back. */
  @Test
  void aTransactionWithWritesChangesItsRowsItself() {
    database.command("postgresql", "BEGIN").close();
    pg("INSERT INTO orders VALUES (1000000, 1)");
    pg("ALTER TABLE orders ADD CONSTRAINT fk FOREIGN KEY (person_id) REFERENCES person");
    assertThat(database.countType("person_id", false)).isEqualTo(ROWS + 1);
    database.command("postgresql", "ROLLBACK").close();
    assertThat(database.getSchema().existsType("person_id")).isFalse();
    assertThat(database.countType("orders", false)).isEqualTo(ROWS);
  }
}
