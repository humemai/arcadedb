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
package com.arcadedb.graph;

import com.arcadedb.TestHelper;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Identifiable;
import com.arcadedb.database.RID;
import com.arcadedb.database.Record;
import com.arcadedb.database.StatementSavepoint;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.engine.LocalBucket;
import com.arcadedb.event.AfterRecordCreateListener;
import com.arcadedb.event.AfterRecordDeleteListener;
import com.arcadedb.event.BeforeRecordCreateListener;
import com.arcadedb.exception.ConcurrentModificationException;
import com.arcadedb.exception.RecordVetoedException;
import com.arcadedb.exception.TransactionException;
import com.arcadedb.exception.ValidationException;
import com.arcadedb.exception.VertexNotFoundException;
import com.arcadedb.function.sql.SQLFunctionAbstract;
import com.arcadedb.function.sql.SQLFunctionFactoryTemplate;
import com.arcadedb.query.sql.SQLQueryEngine;
import com.arcadedb.query.sql.executor.CommandContext;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An edge is a record and an entry in two vertices, and to move a vertex deletes it and creates it anew. When such a call fails after its
 * first write, a caller that handles the exception and commits must not store the half that was written: an edge that a vertex does not
 * list, or the delete of the vertex that was to be moved.
 */
class HalfAppliedGraphWriteTest extends TestHelper {
  private RID a;
  private RID b;
  private RID c;

  @BeforeEach
  void threeVertices() {
    database.getSchema().buildVertexType().withName("V").withTotalBuckets(1).create();
    database.getSchema().buildVertexType().withName("Named").withTotalBuckets(1).create().createProperty("name", Type.STRING).setMandatory(true);
    database.getSchema().buildVertexType().withName("Other").withTotalBuckets(1).create();
    database.getSchema().buildEdgeType().withName("E").withTotalBuckets(1).create().createProperty("n", Type.INTEGER).setMax("10");
    database.getSchema().buildEdgeType().withName("Light").withTotalBuckets(1).withLightweight(true).create();
    database.transaction(() -> {
      a = database.newVertex("V").save().getIdentity();
      b = database.newVertex("V").save().getIdentity();
      c = database.newVertex("V").save().getIdentity();
      vertex(b).newEdge("E", vertex(c), "n", 1);
    });
  }

  @ParameterizedTest
  @ValueSource(strings = { "E", "Light" })
  void anEdgeToAVertexThatWasDeleted(final String type) {
    database.begin();
    final Vertex gone = vertex(c);
    delete(c);
    assertThatThrownBy(() -> vertex(a).newEdge(type, gone)).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    counts(2, 0);
  }

  @Test
  void anEdgeFromAVertexThatWasDeleted() {
    database.begin();
    final Vertex gone = vertex(c);
    delete(c);
    assertThatThrownBy(() -> gone.newEdge("E", vertex(a))).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    counts(2, 0);
  }

  @SuppressWarnings("deprecation")
  @Test
  void anEdgeOfTheOldLightweightCall() {
    database.begin();
    final Vertex gone = vertex(c);
    delete(c);
    assertThatThrownBy(() -> vertex(a).newLightEdge("Light", gone)).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    counts(2, 0);
  }

  @Test
  void severalEdgesOfWhichTheSecondIsRefused() {
    database.begin();
    assertThatThrownBy(() -> newEdges(5, 99)).isInstanceOf(ValidationException.class);
    commitIsRefused();
    counts(3, 1);
  }

  @Test
  void aListenerFailsAfterTheRecordOfTheEdgeWasStored() {
    final AfterRecordCreateListener failing = record -> {
      if (record instanceof Edge)
        throw new IllegalStateException("no edges");
    };
    database.getEvents().registerListener(failing);
    try {
      database.begin();
      assertThatThrownBy(() -> vertex(a).newEdge("E", vertex(b))).isInstanceOf(IllegalStateException.class);
      commitIsRefused();
    } finally {
      database.getEvents().unregisterListener(failing);
    }
    counts(3, 1);
  }

  @Test
  void aVertexThatItsNewTypeRefuses() {
    database.begin();
    assertThatThrownBy(() -> vertex(b).moveToType("Named")).isInstanceOf(ValidationException.class);
    commitIsRefused();
    counts(3, 1);
  }

  @Test
  void aVertexThatAListenerRefusesInItsNewType() {
    final BeforeRecordCreateListener refusing = record -> !(record instanceof Vertex);
    database.getEvents().registerListener(refusing);
    try {
      database.begin();
      assertThatThrownBy(() -> vertex(b).moveToType("Other")).isInstanceOf(RecordVetoedException.class);
      commitIsRefused();
    } finally {
      database.getEvents().unregisterListener(refusing);
    }
    counts(3, 1);
  }

  /** The entry of the first vertex is written by then. */
  @SuppressWarnings("deprecation")
  @ParameterizedTest
  @ValueSource(strings = { "newEdge", "newLightEdge", "newEdges" })
  void aListenerFailsAfterTheFirstEntryOfALightweightEdge(final String call) {
    final GraphEngine.EdgeWriteListener failing = new GraphEngine.EdgeWriteListener() {
      @Override
      public void onLightEdgeCreated(final Edge edge) {
        throw new IllegalStateException("no light edges");
      }

      @Override
      public void onEdgesWrittenInBulk(final Set<String> edgeTypeNames) {
        // not called by these
      }
    };
    final GraphEngine engine = ((DatabaseInternal) database).getGraphEngine();
    engine.registerEdgeWriteListener(failing);
    try {
      database.begin();
      assertThatThrownBy(() -> {
        switch (call) {
        case "newEdge" -> vertex(a).newEdge("Light", vertex(b));
        case "newLightEdge" -> vertex(a).newLightEdge("Light", vertex(b));
        default -> engine.newEdges((VertexInternal) vertex(a),
            List.of(new GraphEngine.CreateEdgeOperation("Light", vertex(b), new Object[0])), true);
        }
      }).isInstanceOf(IllegalStateException.class);
      commitIsRefused();
    } finally {
      engine.unregisterEdgeWriteListener(failing);
    }
    counts(3, 1);
  }

  /** A function a statement calls can handle the failure and commit before the statement ends. */
  @Test
  void theCommitInsideTheRunningStatementIsRefused() {
    database.begin();
    final TransactionContext tx = ((DatabaseInternal) database).getTransaction();
    final StatementSavepoint statement = tx.beginStatement();
    assertThatThrownBy(() -> newEdges(5, 99)).isInstanceOf(ValidationException.class);
    assertThatThrownBy(() -> tx.commit1stPhase(true)).isInstanceOf(TransactionException.class)
        .hasMessageContaining("after a part of it was written");
    // the statement can still be taken back, and the transaction goes on
    assertThat(tx.rollbackStatement(statement)).isTrue();
    tx.endStatement(statement);
    vertex(a).newEdge("E", vertex(b), "n", 2);
    database.commit();
    counts(3, 2);
  }

  /** Without a transaction of the caller, the call is one transaction: the record of the edge was committed on its own. */
  @SuppressWarnings("deprecation")
  @ParameterizedTest
  @ValueSource(strings = { "newEdge", "newEdge light", "newLightEdge", "newEdges" })
  void aCallThatStartsItsOwnTransaction(final String call) {
    delete(c);
    database.setAutoTransaction(true);
    try {
      assertThatThrownBy(() -> newEdgeWithoutTransaction(call, c)).isInstanceOf(RuntimeException.class);
      assertThat(database.isTransactionActive()).isFalse();
      counts(2, 0);
      newEdgeWithoutTransaction(call, b);
      assertThat(database.isTransactionActive()).isFalse();
    } finally {
      database.setAutoTransaction(false);
    }
    database.transaction(() -> {
      assertThat(vertex(a).countEdges(Vertex.DIRECTION.OUT)).isEqualTo(1);
      assertThat(vertex(b).countEdges(Vertex.DIRECTION.IN)).isEqualTo(1);
    });
  }

  @SuppressWarnings("deprecation")
  private void newEdgeWithoutTransaction(final String call, final RID to) {
    switch (call) {
    case "newEdge" -> vertex(a).newEdge("E", to);
    case "newEdge light" -> vertex(a).newEdge("Light", to);
    case "newLightEdge" -> vertex(a).newLightEdge("Light", to);
    default -> ((DatabaseInternal) database).getGraphEngine()
        .newEdges((VertexInternal) vertex(a), List.of(new GraphEngine.CreateEdgeOperation("E", to, new Object[0])), true);
    }
  }

  /** A function that handles the failure and commits, before the statement that calls it is over. */
  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void aCommitInsideTheStatementThatIsRunning(final boolean savepoint) {
    final Vertex[] gone = new Vertex[1];
    final SQLFunctionAbstract function = new SQLFunctionAbstract("edge_and_commit") {
      @Override
      public Object execute(final Object self, final Identifiable record, final Object result, final Object[] params, final CommandContext context) {
        assertThatThrownBy(() -> vertex(a).newEdge("E", gone[0])).isInstanceOf(ConcurrentModificationException.class);
        context.getDatabase().commit();
        return null;
      }

      @Override
      public String getSyntax() {
        return "edge_and_commit()";
      }
    };
    final SQLFunctionFactoryTemplate functions = ((SQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("sql")).getFunctionFactory();
    functions.register(function);
    try {
      database.begin();
      if (savepoint)
        ((DatabaseInternal) database).getTransaction().setSavepoint("s");
      gone[0] = vertex(c);
      delete(c);
      assertThatThrownBy(() -> database.command("sql", "UPDATE V SET x = edge_and_commit() WHERE @rid = " + b).close())
          .hasStackTraceContaining("failed after a part of it was written");
      // the statement was taken back with the half of the edge, so the transaction goes on
      vertex(a).newEdge("E", vertex(b), "n", 2);
      database.commit();
    } finally {
      functions.unregister(function.getName());
    }
    counts(2, 1);
  }

  /** The vertex is deleted by then, although the delete did not return. */
  @Test
  void aListenerFailsAfterTheVertexToMoveWasDeleted() {
    final AfterRecordDeleteListener failing = record -> {
      if (record instanceof Vertex)
        throw new IllegalStateException("no deletes");
    };
    database.getEvents().registerListener(failing);
    try {
      database.begin();
      assertThatThrownBy(() -> vertex(b).moveToType("Other")).isInstanceOf(IllegalStateException.class);
      commitIsRefused();
    } finally {
      database.getEvents().unregisterListener(failing);
    }
    counts(3, 1);
  }

  /** The edges of the vertex are deleted before it, each with its own listeners. */
  @ParameterizedTest
  @ValueSource(strings = { "delete", "moveToType" })
  void aListenerFailsAfterAnEdgeOfTheVertexWasDeleted(final String call) {
    final AfterRecordDeleteListener failing = record -> {
      if (record instanceof Edge)
        throw new IllegalStateException("no deletes");
    };
    database.getEvents().registerListener(failing);
    try {
      database.begin();
      final Vertex linked = vertex(b);
      assertThatThrownBy(() -> {
        if (call.equals("delete"))
          linked.delete();
        else
          linked.moveToType("Other");
      }).isInstanceOf(IllegalStateException.class);
      commitIsRefused();
    } finally {
      database.getEvents().unregisterListener(failing);
    }
    counts(3, 1);
  }

  /**
   * An edge is taken out of the list of its first vertex, and then out of that of the second, which changed after this transaction read
   * it: a conflict. The edge would stay with no entry in the first vertex, and with no entry in its index.
   */
  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void anEdgeWhoseSecondListChanged(final boolean indexed) {
    if (indexed)
      database.command("sql", "CREATE INDEX ON E (n) NOTUNIQUE").close();
    final RID near = near();
    final RID edge = edgeWithAStaleList(near, Vertex.DIRECTION.IN);
    assertThatThrownBy(() -> database.deleteRecord(record(edge))).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    isWhole(near);
  }

  /** The conflict is in the first list, so only the entry of the index was removed. */
  @Test
  void anIndexedEdgeWhoseFirstListChanged() {
    database.command("sql", "CREATE INDEX ON E (n) NOTUNIQUE").close();
    final RID edge = edgeWithAStaleList(a, Vertex.DIRECTION.OUT);
    assertThatThrownBy(() -> database.deleteRecord(record(edge))).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    counts(3, 2);
    found("E", "n", 2);
  }

  /** The same in the delete of a vertex: its own entry in the index is gone, or its EXTERNAL value, or the entry of its edge. */
  @ParameterizedTest
  @CsvSource({ "Near (k), delete", "E (n), delete", "EXTERNAL, delete", "Near (k), moveToType", "E (n), moveToType", "EXTERNAL, moveToType" })
  void aVertexWhoseNeighborChanged(final String has, final String call) {
    final RID near = near();
    if (has.equals("EXTERNAL")) {
      database.getSchema().getType("Near").createProperty("text", Type.STRING).setExternal(true);
      database.transaction(() -> vertex(near).modify().set("text", "long").save());
    } else
      database.command("sql", "CREATE INDEX ON " + has + " NOTUNIQUE").close();
    edgeWithAStaleList(near, Vertex.DIRECTION.IN);
    final Vertex linked = vertex(near);
    assertThatThrownBy(() -> {
      if (call.equals("delete"))
        linked.delete();
      else
        linked.moveToType("Other");
    }).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    isWhole(near);
    if (has.equals("EXTERNAL"))
      assertThat(vertex(near).getString("text")).isEqualTo("long");
  }

  /** Another end of an edge is a new edge in the place of the old one, which is deleted before the new one is refused. */
  @Test
  void anEdgeThatMovesToAVertexThatWasDeleted() {
    database.begin();
    final MutableEdge edge = vertex(b).getEdges(Vertex.DIRECTION.OUT, "E").iterator().next().modify();
    delete(a);
    assertThatThrownBy(() -> edge.set("@in", a)).isInstanceOf(VertexNotFoundException.class);
    commitIsRefused();
    counts(2, 1);
  }

  /** The conflict comes before the first write, so there is no half. */
  @Test
  void theTransactionGoesOnWhenTheDeleteOfAnEdgeWroteNothing() {
    final RID edge = edgeWithAStaleList(a, Vertex.DIRECTION.OUT);
    assertThatThrownBy(() -> database.deleteRecord(record(edge))).isInstanceOf(ConcurrentModificationException.class);
    database.commit();
    counts(3, 2);
  }

  /** Under a savepoint of the transaction the commit is refused all the same, until the half is taken back with a rollback to it. */
  @ParameterizedTest
  @ValueSource(booleans = { true, false })
  void underASavepointOfTheTransaction(final boolean takenBack) {
    database.begin();
    final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
    transaction.setSavepoint("s");
    assertThatThrownBy(() -> newEdges(5, 99)).isInstanceOf(ValidationException.class);
    if (takenBack) {
      transaction.rollbackToSavepoint("s");
      vertex(a).newEdge("E", vertex(b), "n", 2);
      database.commit();
    } else
      commitIsRefused();
    counts(3, takenBack ? 2 : 1);
  }

  /** What failed before its first write, or took it back itself, leaves the transaction as it was. */
  @Test
  void theTransactionGoesOnWhenNothingWasWritten() {
    database.transaction(() -> {
      assertThatThrownBy(() -> vertex(a).newEdge("E", vertex(b), "n", 99)).isInstanceOf(ValidationException.class);
      assertThatThrownBy(() -> newEdges(99, 5)).isInstanceOf(ValidationException.class);
      assertThatThrownBy(() -> vertex(b).moveToType("Nowhere")).isInstanceOf(RuntimeException.class);
      vertex(a).newEdge("E", vertex(b), "n", 2);
    });
    counts(3, 2);
  }

  /** A lightweight edge has no record, so nothing is written when the list of its first vertex is refused. */
  @Test
  void theTransactionGoesOnAfterALightweightEdgeFromADeletedVertex() {
    database.begin();
    final Vertex gone = vertex(c);
    delete(c);
    assertThatThrownBy(() -> gone.newEdge("Light", vertex(b))).isInstanceOf(ConcurrentModificationException.class);
    assertThatThrownBy(() -> database.command("sql", "CREATE EDGE Light FROM ? TO ?", gone, b).close()).isInstanceOf(RuntimeException.class);
    vertex(a).newEdge("E", vertex(b), "n", 2);
    database.commit();
    counts(2, 1);
  }

  /** The savepoint of a statement takes the half back, so the transaction can go on. */
  @Test
  void theTransactionGoesOnAfterAStatement() {
    database.begin();
    final Vertex gone = vertex(c);
    delete(c);
    assertThatThrownBy(() -> database.command("sql", "CREATE EDGE E FROM ? TO ?", a, gone).close()).isInstanceOf(
        ConcurrentModificationException.class);
    assertThatThrownBy(() -> database.command("sql", "MOVE VERTEX " + b + " TO TYPE:Named").close()).isInstanceOf(ValidationException.class);
    vertex(a).newEdge("E", vertex(b), "n", 2);
    database.commit();
    counts(2, 1);
  }

  private void newEdges(final int first, final int second) {
    ((DatabaseInternal) database).getGraphEngine().newEdges((VertexInternal) vertex(a),
        List.of(new GraphEngine.CreateEdgeOperation("E", vertex(b), new Object[] { "n", first }),
            new GraphEngine.CreateEdgeOperation("E", vertex(c), new Object[] { "n", second })), true);
  }

  /** An index BY ITEM has no entry for an empty list, so nothing is removed before the conflict: there is no half. */
  @Test
  void theTransactionGoesOnWhenTheIndexHadNoEntryToRemove() {
    final RID near = nearWithItems(List.of());
    edgeWithAStaleList(near, Vertex.DIRECTION.IN);
    final Vertex linked = vertex(near);
    assertThatThrownBy(linked::delete).isInstanceOf(ConcurrentModificationException.class);
    database.commit();
    isWhole(near);
  }

  /**
   * The entry of the first item is removed, and the second item, which was stored without the index, is refused as a key. The delete goes
   * on without the index, as it does for a damaged record, and then fails at the edge.
   */
  @Test
  void anIndexFailsAfterItsFirstEntryWasRemoved() {
    final RID near = nearWithItems(List.of(1));
    database.transaction(() -> {
      final MutableVertex changed = vertex(near).modify().set("k", 7);
      changed.getList("items").add("x");
      ((LocalBucket) database.getSchema().getBucketById(near.getBucketId())).updateRecord(changed, true);
    });
    edgeWithAStaleList(near, Vertex.DIRECTION.IN);
    final Vertex linked = vertex(near);
    assertThatThrownBy(linked::delete).isInstanceOf(ConcurrentModificationException.class);
    commitIsRefused();
    isWhole(near);
    try (final ResultSet found = database.query("sql", "SELECT FROM Near WHERE items CONTAINS 1")) {
      assertThat(found.stream().count()).isEqualTo(1);
    }
  }

  private RID nearWithItems(final List<?> items) {
    final RID near = near();
    database.command("sql", "CREATE PROPERTY Near.items LIST OF INTEGER").close();
    database.command("sql", "CREATE INDEX ON Near (items BY ITEM) NOTUNIQUE").close();
    database.transaction(() -> vertex(near).modify().set("items", items).save());
    return near;
  }

  private void commitIsRefused() {
    assertThatThrownBy(() -> database.commit()).isInstanceOf(TransactionException.class).hasMessageContaining("after a part of it was written");
    if (database.isTransactionActive())
      database.rollback();
  }

  /**
   * An edge to {@code b} that another transaction creates after this one read one of the two vertices, which had no edge
   * in that direction then: this one does not see the edge in the list of that vertex.
   */
  private RID edgeWithAStaleList(final RID from, final Vertex.DIRECTION stale) {
    database.setTransactionIsolationLevel(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    database.begin();
    assertThat(vertex(stale == Vertex.DIRECTION.OUT ? from : b).getEdges(stale)).isEmpty();
    final RID[] edge = new RID[1];
    inAnotherTransaction(() -> edge[0] = vertex(from).newEdge("E", vertex(b), "n", 2).getIdentity());
    return edge[0];
  }

  /** A vertex of a type of its own: one on the page of {@code b} would be as old as {@code b} is to a transaction that read that. */
  private RID near() {
    database.getSchema().buildVertexType().withName("Near").withTotalBuckets(1).create().createProperty("k", Type.INTEGER);
    final RID[] near = new RID[1];
    database.transaction(() -> near[0] = database.newVertex("Near").set("k", 7).save().getIdentity());
    return near[0];
  }

  /** The vertex of {@link #near()}, its edge to {@code b}, and what the lists and the indexes say of them. */
  private void isWhole(final RID near) {
    assertThat(vertex(near).countEdges(Vertex.DIRECTION.OUT)).isEqualTo(1);
    assertThat(vertex(b).countEdges(Vertex.DIRECTION.IN)).isEqualTo(1);
    found("Near", "k", 7);
    found("E", "n", 2);
    checkFindsNothing();
  }

  private Record record(final RID rid) {
    return database.lookupByRID(rid, true);
  }

  private void found(final String type, final String property, final int value) {
    try (final ResultSet found = database.query("sql", "SELECT FROM " + type + " WHERE " + property + " = " + value)) {
      assertThat(found.stream().count()).as(type + " with " + property + " = " + value).isEqualTo(1);
    }
  }

  private Vertex vertex(final RID rid) {
    return database.lookupByRID(rid, true).asVertex();
  }

  private void delete(final RID rid) {
    inAnotherTransaction(() -> database.deleteRecord(vertex(rid)));
  }

  /** By a transaction of another thread that commits. */
  private void inAnotherTransaction(final Runnable work) {
    final Thread other = new Thread(() -> database.transaction(work::run));
    other.start();
    try {
      other.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The vertices, and the edges as records and in the lists of both sides, and a check of the database without a warning. */
  private void counts(final int vertices, final int edges) {
    database.transaction(() -> {
      // read, not counted: countType() answers from a cached counter
      assertThat(database.iterateType("V", true)).toIterable().hasSize(vertices);
      assertThat(database.iterateType("Named", true)).toIterable().isEmpty();
      assertThat(database.iterateType("Other", true)).toIterable().isEmpty();
      assertThat(database.iterateType("E", true)).toIterable().hasSize(edges);
      final long[] listed = new long[2];
      database.iterateType("V", true).forEachRemaining(one -> {
        listed[0] += one.asVertex().countEdges(Vertex.DIRECTION.OUT);
        listed[1] += one.asVertex().countEdges(Vertex.DIRECTION.IN);
      });
      assertThat(listed).containsExactly(edges, edges);
    });
    checkFindsNothing();
  }

  private void checkFindsNothing() {
    try (final ResultSet check = database.command("sql", "CHECK DATABASE")) {
      assertThat((Iterable<?>) check.next().getProperty("warnings")).isEmpty();
    }
  }
}
