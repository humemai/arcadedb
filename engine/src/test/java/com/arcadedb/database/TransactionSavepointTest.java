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
package com.arcadedb.database;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.event.BeforeRecordUpdateListener;
import com.arcadedb.exception.DuplicatedKeyException;
import com.arcadedb.exception.TransactionException;
import com.arcadedb.graph.Vertex;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Savepoints of the caller ({@link TransactionContext#setSavepoint}, fork issue #968), random operations against a model: nested and
 * repeated names, roll back and release, failing statements under them, and a savepoint before every statement.
 */
class TransactionSavepointTest extends TestHelper {
  private static final String[] NAMES = { "a", "b", "c" };

  private record Row(String tag, String payload) {
  }

  private record Mark<S>(String name, S state) {
  }

  /** The savepoints of the running transaction as the model has them. */
  private final class Model<S> {
    private final List<Mark<S>> marks = new ArrayList<>();

    void set(final String name, final S state) {
      tx().setSavepoint(name);
      marks.add(new Mark<>(name, state));
    }

    S rollbackToAny() {
      final int at = newest(marks.get(random.nextInt(marks.size())).name);
      tx().rollbackToSavepoint(marks.get(at).name);
      marks.subList(at + 1, marks.size()).clear();
      return marks.get(at).state;
    }

    void releaseAny() {
      final int at = newest(marks.get(random.nextInt(marks.size())).name);
      tx().releaseSavepoint(marks.get(at).name);
      marks.subList(at, marks.size()).clear();
    }

    private int newest(final String name) {
      for (int i = marks.size() - 1; ; i--)
        if (marks.get(i).name.equals(name))
          return i;
    }
  }

  private Random random;

  private TransactionContext tx() {
    return ((DatabaseInternal) database).getTransaction();
  }

  private void sql(final String statement, final Object... args) {
    database.command("sql", statement, args).close();
  }

  @Test
  @Tag("slow")
  void documentsUnderNestedSavepoints() {
    randomDocuments(false);
  }

  @Test
  @Tag("slow")
  void documentsWithASavepointBeforeEveryStatement() {
    randomDocuments(true);
  }

  private void randomDocuments(final boolean beforeEveryStatement) {
    final var type = database.getSchema().buildDocumentType().withName("T").withTotalBuckets(2).create();
    type.createProperty("k", Type.INTEGER);
    type.createProperty("tag", Type.STRING);
    type.createProperty("payload", Type.STRING);
    database.getSchema().createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "T", "k");
    database.getSchema().createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, false, "T", "tag");
    sql("CREATE PROPERTY T.h INTEGER");
    sql("CREATE INDEX ON T (h) UNIQUE_HASH");
    sql("CREATE PROPERTY T.words STRING");
    sql("CREATE INDEX ON T (words) FULL_TEXT");

    TreeMap<Integer, Row> committed = new TreeMap<>();
    for (int round = 0; round < 40; round++) {
      random = new Random(round);
      TreeMap<Integer, Row> rows = new TreeMap<>(committed);
      final Model<TreeMap<Integer, Row>> savepoints = new Model<>();
      database.begin();
      for (int step = 0; step < 150; step++) {
        final int op = random.nextInt(100);
        final String where = "round " + round + " step " + step + " op " + op;
        if (beforeEveryStatement && op < 70) {
          savepoints.set("every", new TreeMap<>(rows));
        }
        if (op < 22) {
          final int k = random.nextInt(300);
          if (!rows.containsKey(k)) {
            final Row row = row();
            insert(k, row);
            rows.put(k, row);
          }
        } else if (op < 32) {
          if (!rows.isEmpty()) {
            final int k = any(rows);
            final Row row = row();
            sql("UPDATE T SET tag = ?, payload = ?, words = ? WHERE k = ?", row.tag, row.payload, "w" + row.tag, k);
            rows.put(k, row);
          }
        } else if (op < 38) {
          if (!rows.isEmpty()) {
            final int k = any(rows);
            final Row row = row();
            database.lookupByKey("T", "k", k).next().asDocument(true).modify()//
                .set("tag", row.tag, "payload", row.payload, "words", "w" + row.tag).save();
            rows.put(k, row);
          }
        } else if (op < 43) {
          if (!rows.isEmpty()) {
            final int k = any(rows), to = 1000 + random.nextInt(1000);
            if (!rows.containsKey(to)) {
              sql("UPDATE T SET k = ?, h = ? WHERE k = ?", to, to, k);
              rows.put(to, rows.remove(k));
            }
          }
        } else if (op < 55) {
          if (!rows.isEmpty()) {
            final int k = any(rows);
            sql("DELETE FROM T WHERE k = ?", k);
            rows.remove(k);
          }
        } else if (op < 62) {
          // a statement that fails after writing is taken back on its own, under however many savepoints
          assertThatThrownBy(() -> sql("INSERT INTO T (k, h, tag, words) VALUES (5000, 5000, 't0', 'wt0'), "
              + "(5001, 5001, 't0', 'wt0'), (5000, 5002, 't0', 'wt0')")).as(where).isInstanceOf(DuplicatedKeyException.class);
          verify(rows, where);
        } else if (op < 66) {
          if (rows.size() > 1) {
            final int a = any(rows), b = any(rows);
            if (a != b) {
              assertThatThrownBy(() -> sql("UPDATE T SET tag = 'gone', k = 7777 WHERE k IN [?, ?]", a, b)).as(where)
                  .isInstanceOf(DuplicatedKeyException.class);
              verify(rows, where);
            }
          }
        } else if (op < 76) {
          savepoints.set(NAMES[random.nextInt(NAMES.length)], new TreeMap<>(rows));
        } else if (op < 85) {
          if (!savepoints.marks.isEmpty()) {
            rows = new TreeMap<>(savepoints.rollbackToAny());
            verify(rows, where);
          }
        } else if (op < 92) {
          if (!savepoints.marks.isEmpty())
            savepoints.releaseAny();
        } else {
          final int k = random.nextInt(2000);
          assertThat(find(k)).as(where).isEqualTo(rows.get(k));
        }
      }
      verify(rows, "round " + round + " before the end");
      if (random.nextInt(5) == 0)
        database.rollback();
      else {
        database.commit();
        committed = rows;
      }
      database.transaction(() -> {
      });
      verify(committed, "round " + round + " after the end");
      if (round % 10 == 9) {
        reopenDatabase();
        verify(committed, "round " + round + " after a restart");
      }
    }
    checkDatabase();
  }

  @Test
  @Tag("slow")
  void graphUnderNestedSavepoints() {
    randomGraph(false);
  }

  @Test
  @Tag("slow")
  void graphWithASavepointBeforeEveryStatement() {
    randomGraph(true);
  }

  private void randomGraph(final boolean beforeEveryStatement) {
    database.getSchema().createVertexType("V").createProperty("k", Type.INTEGER);
    database.getSchema().createEdgeType("E").createProperty("uid", Type.INTEGER);
    database.getSchema().createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "V", "k");
    database.getSchema().createTypeIndex(Schema.INDEX_TYPE.LSM_TREE, true, "E", "uid");

    TreeMap<Integer, List<Integer>> committed = new TreeMap<>();
    for (int round = 0; round < 30; round++) {
      random = new Random(1000 + round);
      TreeMap<Integer, List<Integer>> graph = copy(committed);
      final Model<TreeMap<Integer, List<Integer>>> savepoints = new Model<>();
      database.begin();
      for (int step = 0; step < 120; step++) {
        final int op = random.nextInt(100);
        final String where = "round " + round + " step " + step + " op " + op;
        if (beforeEveryStatement && op < 66)
          savepoints.set("every", copy(graph));
        if (op < 20) {
          final int k = random.nextInt(60);
          if (!graph.containsKey(k)) {
            database.newVertex("V").set("k", k).save();
            graph.put(k, new ArrayList<>());
          }
        } else if (op < 50) {
          if (!graph.isEmpty()) {
            final int from = any(graph), to = any(graph);
            vertex(from).newEdge("E", vertex(to));
            graph.get(from).add(to);
          }
        } else if (op < 58) {
          if (!graph.isEmpty()) {
            final int k = any(graph);
            vertex(k).delete();
            graph.remove(k);
            for (final List<Integer> out : graph.values())
              out.removeIf(to -> to == k);
          }
        } else if (op < 66) {
          if (graph.size() > 1) {
            // the second edge repeats the uid of the first, so the statement fails with one edge made
            final int from = any(graph), a = any(graph), b = any(graph);
            if (a != b) {
              assertThatThrownBy(() -> sql("CREATE EDGE E FROM (SELECT FROM V WHERE k = ?) TO (SELECT FROM V WHERE k IN [?, ?]) "
                  + "SET uid = 1", from, a, b)).as(where).isInstanceOf(DuplicatedKeyException.class);
              verifyGraph(graph, where);
            }
          }
        } else if (op < 76) {
          savepoints.set("s" + random.nextInt(3), copy(graph));
        } else if (op < 86) {
          if (!savepoints.marks.isEmpty()) {
            graph = copy(savepoints.rollbackToAny());
            verifyGraph(graph, where);
          }
        } else if (op < 93) {
          if (!savepoints.marks.isEmpty())
            savepoints.releaseAny();
        }
      }
      database.commit();
      committed = graph;
      final TreeMap<Integer, List<Integer>> expected = committed;
      database.transaction(() -> verifyGraph(expected, "after the commit"));
      if (round % 10 == 9) {
        reopenDatabase();
        database.transaction(() -> verifyGraph(expected, "after a restart"));
      }
    }
    checkDatabase();
  }

  @Test
  void hashFullTextAndVectorIndexesAreTakenBack() {
    sql("CREATE DOCUMENT TYPE D");
    sql("CREATE PROPERTY D.k INTEGER");
    sql("CREATE PROPERTY D.t STRING");
    sql("CREATE PROPERTY D.e ARRAY_OF_FLOATS");
    sql("CREATE INDEX ON D (k) UNIQUE_HASH");
    sql("CREATE INDEX ON D (t) FULL_TEXT");
    sql("CREATE INDEX ON D (e) LSM_VECTOR METADATA {\"dimensions\": 3, \"similarity\": \"COSINE\"}");
    final String insert = "INSERT INTO D SET k = ?, t = ?, e = [1.0, ?, 0.0]";
    database.transaction(() -> sql(insert, 1, "word1", 1));

    database.begin();
    sql(insert, 2, "word2", 2);
    tx().setSavepoint("s");
    sql(insert, 3, "word3", 3);
    sql("UPDATE D SET k = 20, t = 'other', e = [0.0, 0.0, 1.0] WHERE k = 2");
    sql("DELETE FROM D WHERE k = 1");
    tx().rollbackToSavepoint("s");
    for (int round = 0; round < 2; round++) {
      assertThat(keys("SELECT FROM D WHERE k IN [1, 2, 3, 20]")).containsExactlyInAnyOrder(1, 2);
      assertThat(keys("SELECT FROM D WHERE t CONTAINSTEXT 'word1'")).containsExactly(1);
      assertThat(keys("SELECT FROM D WHERE t CONTAINSTEXT 'word2'")).containsExactly(2);
      assertThat(keys("SELECT FROM D WHERE t CONTAINSTEXT 'word3'")).isEmpty();
      assertThat(keys("SELECT FROM D WHERE t CONTAINSTEXT 'other'")).isEmpty();
      assertThat(keys("SELECT expand(`vector.neighbors`('D[e]', [1.0, 2.0, 0.0], 10))")).containsExactlyInAnyOrder(1, 2);
      if (round == 0) {
        database.commit();
        database.begin();
      }
    }
    database.commit();
  }

  @Test
  void namesAndRefusals() {
    sql("CREATE DOCUMENT TYPE D");
    assertThatThrownBy(() -> tx().setSavepoint("a")).isInstanceOf(TransactionException.class).hasMessageContaining("not begun");

    database.begin();
    assertThatThrownBy(() -> tx().rollbackToSavepoint("a")).isInstanceOf(TransactionException.class)
        .hasMessageContaining("no savepoint named 'a'");
    tx().setSavepoint("a");
    sql("INSERT INTO D SET k = 1");
    tx().setSavepoint("a");
    sql("INSERT INTO D SET k = 2");
    tx().rollbackToSavepoint("a");
    assertThat(keys("SELECT FROM D")).containsExactly(1);
    // the newer of the two names goes, the older one is meant again
    tx().releaseSavepoint("a");
    tx().rollbackToSavepoint("a");
    assertThat(keys("SELECT FROM D")).isEmpty();
    // and it stays after a rollback to it
    sql("INSERT INTO D SET k = 3");
    tx().rollbackToSavepoint("a");
    assertThat(keys("SELECT FROM D")).isEmpty();
    tx().releaseSavepoint("a");
    assertThatThrownBy(() -> tx().releaseSavepoint("a")).isInstanceOf(TransactionException.class);

    sql("INSERT INTO D SET k = 4");
    tx().setSavepoint("ddl");
    sql("INSERT INTO D SET k = 5");
    sql("CREATE PROPERTY D.other STRING");
    assertThatThrownBy(() -> tx().rollbackToSavepoint("ddl")).isInstanceOf(TransactionException.class)
        .hasMessageContaining("the schema changed after it");
    // nothing was changed by the refusal
    assertThat(keys("SELECT FROM D")).containsExactlyInAnyOrder(4, 5);
    database.commit();
    database.transaction(() -> assertThat(keys("SELECT FROM D")).containsExactlyInAnyOrder(4, 5));
  }

  /**
   * A record a statement queued for the commit under the savepoint, then saved again outside any statement: the database and the
   * object the caller holds go back to the committed record, not to the statement's version of it.
   */
  @Test
  void aRecordQueuedByAStatementAndSavedAgainGoesBackToItsPage() {
    sql("CREATE DOCUMENT TYPE D");
    database.transaction(() -> sql("INSERT INTO D SET k = 1, t = 'committed'"));

    database.begin();
    final RID rid = database.iterateType("D", false).next().getIdentity();
    tx().setSavepoint("s");
    sql("UPDATE D SET t = 'by statement' WHERE k = 1");
    final MutableDocument held = database.lookupByRID(rid, true).asDocument().modify();
    held.set("t", "by save").save();
    tx().rollbackToSavepoint("s");
    assertThat(held.getString("t")).isEqualTo("committed");
    assertThat(database.lookupByRID(rid, true).asDocument().getString("t")).isEqualTo("committed");
    try (final ResultSet result = database.query("sql", "SELECT FROM D")) {
      assertThat(result.next().<String>getProperty("t")).isEqualTo("committed");
    }
    database.commit();
    database.transaction(() -> assertThat(database.lookupByRID(rid, true).asDocument().getString("t")).isEqualTo("committed"));
  }

  @Test
  void aTransactionEndsItsSavepoints() {
    sql("CREATE DOCUMENT TYPE D");
    for (int round = 0; round < 2; round++) {
      database.begin();
      tx().setSavepoint("a");
      sql("INSERT INTO D SET k = ?", round);
      tx().setSavepoint("b");
      sql("INSERT INTO D SET k = ?", round + 10);
      if (round == 0)
        database.commit();
      else
        database.rollback();
      database.begin();
      assertThatThrownBy(() -> tx().rollbackToSavepoint("a")).isInstanceOf(TransactionException.class)
          .hasMessageContaining("no savepoint named");
      database.commit();
    }
    database.transaction(() -> assertThat(keys("SELECT FROM D")).containsExactlyInAnyOrder(0, 10));
  }

  @Test
  void aViewRefreshedAtCommitDoesNotSeeWhatWasRolledBack() {
    sql("CREATE DOCUMENT TYPE S");
    sql("CREATE PROPERTY S.g STRING");
    sql("CREATE PROPERTY S.v INTEGER");
    sql("CREATE MATERIALIZED VIEW Sums AS SELECT g, sum(v) AS total FROM S GROUP BY g REFRESH INCREMENTAL");

    database.begin();
    sql("INSERT INTO S SET g = 'a', v = 1");
    tx().setSavepoint("s");
    sql("INSERT INTO S SET g = 'a', v = 10");
    sql("INSERT INTO S SET g = 'b', v = 100");
    tx().rollbackToSavepoint("s");
    sql("INSERT INTO S SET g = 'a', v = 2");
    database.commit();

    final List<String> found = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet result = database.query("sql", "SELECT FROM Sums")) {
        result.stream().forEach(r -> found.add(r.<String>getProperty("g") + "=" + ((Number) r.getProperty("total")).intValue()));
      }
    });
    assertThat(found).containsExactly("a=3");
  }

  /** The object was saved before the savepoint and is held: changed under it, saved or not, it goes back. */
  @Test
  void aHeldObjectChangedUnderASavepointGoesBack() {
    sql("CREATE DOCUMENT TYPE D");
    database.transaction(() -> sql("INSERT INTO D SET k = 1, t = 'committed'"));
    for (final boolean save : new boolean[] { true, false }) {
      database.begin();
      final MutableDocument held = database.iterateType("D", false).next().asDocument(true).modify();
      held.set("t", "before " + save).save();
      tx().setSavepoint("s");
      held.set("t", "after");
      if (save)
        held.save();
      tx().rollbackToSavepoint("s");
      assertThat(held.getString("t")).isEqualTo("before " + save);
      database.commit();
      database.transaction(
          () -> assertThat(database.iterateType("D", false).next().asDocument(true).getString("t")).isEqualTo("before " + save));
    }
  }

  /** Index entries lost to a removed lane spoil the savepoints set before, not the ones set after. */
  @Test
  void aRemovedIndexLaneDoesNotBlockLaterSavepoints() {
    sql("CREATE DOCUMENT TYPE D");
    sql("CREATE PROPERTY D.k INTEGER");
    database.begin();
    tx().setSavepoint("a");
    sql("INSERT INTO D SET k = 1");
    tx().getIndexChanges().removeIndex("any");
    tx().setSavepoint("b");
    sql("INSERT INTO D SET k = 2");
    tx().rollbackToSavepoint("b");
    assertThat(keys("SELECT FROM D")).containsExactly(1);
    assertThatThrownBy(() -> tx().rollbackToSavepoint("a")).isInstanceOf(TransactionException.class);
    database.rollback();
  }

  /** What was taken from a held object before the savepoint, and changed under it without touching the record again, goes back. */
  @Test
  void aListOfAHeldObjectChangedUnderASavepointGoesBack() {
    sql("CREATE DOCUMENT TYPE D");
    database.transaction(() -> sql("INSERT INTO D SET l = []"));
    for (final boolean save : new boolean[] { true, false }) {
      database.begin();
      final MutableDocument held = database.iterateType("D", false).next().asDocument(true).modify();
      held.set("l", new ArrayList<>(List.of(1))).save();
      final List<Integer> list = held.getList("l");
      tx().setSavepoint("s");
      list.add(2);
      if (save)
        held.save();
      tx().rollbackToSavepoint("s");
      database.commit();
      database.transaction(
          () -> assertThat(database.iterateType("D", false).next().asDocument(true).getList("l")).isEqualTo(List.of(1)));
    }
  }

  @Test
  void aHeldObjectReloadedUnderASavepointGoesBack() {
    sql("CREATE DOCUMENT TYPE D");
    database.transaction(() -> sql("INSERT INTO D SET t = 'committed'"));
    database.begin();
    final MutableDocument held = database.iterateType("D", false).next().asDocument(true).modify();
    held.set("t", "updated").save();
    tx().setSavepoint("s");
    held.reload();
    tx().rollbackToSavepoint("s");
    database.commit();
    database.transaction(() -> assertThat(database.iterateType("D", false).next().asDocument(true).getString("t")).isEqualTo("updated"));
  }

  /** A listener refuses the update of a record the transaction had already queued: the savepoint takes it off the object. */
  @Test
  void aVetoedUpdateOfAQueuedRecordIsTakenBack() {
    sql("CREATE DOCUMENT TYPE D");
    database.transaction(() -> sql("INSERT INTO D SET k = 1, v = 0"));
    final BeforeRecordUpdateListener veto = record -> ((Document) record).getInteger("v") != 2;
    database.getEvents().registerListener(veto);
    try {
      database.begin();
      final MutableDocument held = database.iterateType("D", false).next().asDocument(true).modify();
      held.set("v", 1).save();
      tx().setSavepoint("s");
      held.set("v", 2).save();
      tx().rollbackToSavepoint("s");
      database.commit();
      database.transaction(
          () -> assertThat(database.iterateType("D", false).next().asDocument(true).getInteger("v")).isEqualTo(1));
    } finally {
      database.getEvents().unregisterListener(veto);
    }
  }

  @Test
  void noSavepointCallWhileAStatementRuns() {
    database.getConfiguration().setValue(GlobalConfiguration.TX_STATEMENT_SAVEPOINT_MAX_ENTRIES, 0);
    database.begin();
    tx().beginStatement();
    assertThatThrownBy(() -> tx().setSavepoint("s")).isInstanceOf(TransactionException.class)
        .hasMessageContaining("while a statement is running");
    tx().endStatement(null);
    tx().setSavepoint("s");
    database.rollback();
  }

  private void postgresql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void deferrableKey() {
    postgresql("CREATE TABLE p (id int PRIMARY KEY)");
    postgresql("CREATE TABLE c (id int PRIMARY KEY, pid int CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED)");
  }

  private void assertCommitRefused() {
    assertThatThrownBy(database::commit).hasMessageContaining("violates foreign key constraint \"cfk\"");
  }

  /** A check that waits for the commit is taken back with the write that asked for it, and waits again when its answer goes. */
  @Test
  void aDeferredCheckThatWaitsFollowsTheSavepoint() {
    deferrableKey();
    database.begin();
    tx().setSavepoint("s");
    postgresql("INSERT INTO c VALUES (1, 1)");
    tx().rollbackToSavepoint("s");
    database.commit();

    database.begin();
    postgresql("INSERT INTO c VALUES (1, 1)");
    tx().setSavepoint("s");
    for (int i = 0; i < 2; i++) {
      postgresql("INSERT INTO p VALUES (1)");
      tx().rollbackToSavepoint("s");
    }
    assertCommitRefused();
  }

  @Test
  void setConstraintsAfterASavepointIsTakenBackEveryTime() {
    deferrableKey();
    database.begin();
    tx().setSavepoint("s");
    for (int i = 0; i < 2; i++) {
      postgresql("SET CONSTRAINTS ALL IMMEDIATE");
      assertThatThrownBy(() -> postgresql("INSERT INTO c VALUES (1, 1)")).hasMessageContaining("violates foreign key");
      tx().rollbackToSavepoint("s");
    }
    // deferred again: the orphan is accepted and waits
    postgresql("INSERT INTO c VALUES (1, 1)");
    assertCommitRefused();
  }

  /** SET CONSTRAINTS IMMEDIATE runs the checks that wait: rolled back, they wait again. */
  @Test
  void aCheckRunBySetConstraintsWaitsAgain() {
    deferrableKey();
    database.begin();
    postgresql("INSERT INTO c VALUES (1, 1)");
    tx().setSavepoint("s");
    for (int i = 0; i < 2; i++) {
      postgresql("INSERT INTO p VALUES (1)");
      postgresql("SET CONSTRAINTS ALL IMMEDIATE");
      tx().rollbackToSavepoint("s");
    }
    assertCommitRefused();
  }

  @Test
  void aReleasedSavepointLeavesItsChecksToTheOneBelow() {
    deferrableKey();
    database.begin();
    tx().setSavepoint("a");
    tx().setSavepoint("b");
    postgresql("INSERT INTO c VALUES (1, 1)");
    tx().releaseSavepoint("b");
    tx().rollbackToSavepoint("a");
    database.commit();

    database.begin();
    postgresql("INSERT INTO c VALUES (1, 1)");
    tx().setSavepoint("a");
    tx().setSavepoint("b");
    postgresql("INSERT INTO p VALUES (1)");
    postgresql("SET CONSTRAINTS ALL IMMEDIATE");
    tx().releaseSavepoint("b");
    tx().rollbackToSavepoint("a");
    assertCommitRefused();

    database.begin();
    postgresql("INSERT INTO c VALUES (1, 1)");
    tx().setSavepoint("a");
    postgresql("INSERT INTO p VALUES (1)");
    tx().releaseSavepoint("a");
    database.commit();
  }

  private List<Integer> keys(final String query) {
    try (final ResultSet result = database.query("sql", query)) {
      return result.stream().map(TransactionSavepointTest::key).toList();
    }
  }

  private static Integer key(final Result result) {
    final Object record = result.getProperty("record");
    return record instanceof Document document ? document.getInteger("k") : result.getProperty("k");
  }

  private void checkDatabase() {
    try (final ResultSet result = database.command("sql", "CHECK DATABASE")) {
      final var row = result.next();
      for (final String property : row.getPropertyNames())
        if (property.matches("(?i).*(error|invalid|corrupt|missing|warning).*")) {
          final Object value = row.getProperty(property);
          assertThat(value instanceof Number n ? n.longValue() : value instanceof Collection<?> c ? c.size() : 0L)
              .as(property).isZero();
        }
    }
  }

  private static TreeMap<Integer, List<Integer>> copy(final TreeMap<Integer, List<Integer>> graph) {
    final TreeMap<Integer, List<Integer>> out = new TreeMap<>();
    graph.forEach((k, v) -> out.put(k, new ArrayList<>(v)));
    return out;
  }

  private Vertex vertex(final int k) {
    return database.lookupByKey("V", "k", k).next().asVertex(true);
  }

  private void verifyGraph(final TreeMap<Integer, List<Integer>> graph, final String where) {
    assertThat(database.countType("V", false)).as(where).isEqualTo(graph.size());
    assertThat(database.countType("E", false)).as(where).isEqualTo(graph.values().stream().mapToInt(List::size).sum());
    graph.forEach((k, out) -> {
      final List<Integer> found = new ArrayList<>();
      for (final Vertex to : vertex(k).getVertices(Vertex.DIRECTION.OUT))
        found.add(to.getInteger("k"));
      assertThat(found).as(where + " from " + k).containsExactlyInAnyOrderElementsOf(out);
    });
  }

  private void insert(final int k, final Row row) {
    database.newDocument("T").set("k", k, "h", k).set("tag", row.tag, "payload", row.payload, "words", "w" + row.tag).save();
  }

  private Row row() {
    final int size = random.nextInt(40) == 0 ? 70_000 + random.nextInt(100_000) : random.nextInt(8) == 0 ? 3_000 : random.nextInt(60);
    return new Row("t" + random.nextInt(5), String.valueOf((char) ('a' + random.nextInt(26))).repeat(size));
  }

  private <V> int any(final TreeMap<Integer, V> map) {
    return new ArrayList<>(map.keySet()).get(random.nextInt(map.size()));
  }

  private Row find(final int k) {
    try (final ResultSet result = database.query("sql", "SELECT FROM T WHERE k = ?", k)) {
      if (!result.hasNext())
        return null;
      final var found = result.next();
      return new Row(found.getProperty("tag"), found.getProperty("payload"));
    }
  }

  private void verify(final TreeMap<Integer, Row> rows, final String where) {
    final TreeMap<Integer, Row> scanned = new TreeMap<>();
    try (final ResultSet result = database.query("sql", "SELECT FROM T")) {
      result.stream().forEach(r -> assertThat(scanned.put(r.getProperty("k"), new Row(r.getProperty("tag"), r.getProperty("payload"))))
          .as(where).isNull());
    }
    assertThat(scanned).as(where).isEqualTo(rows);
    assertThat(database.countType("T", false)).as(where).isEqualTo(rows.size());
    for (final var entry : rows.entrySet()) {
      assertThat(find(entry.getKey())).as(where + " k " + entry.getKey()).isEqualTo(entry.getValue());
    }
    for (int tag = 0; tag < 5; tag++) {
      final String t = "t" + tag;
      final long expected = rows.values().stream().filter(row -> row.tag.equals(t)).count();
      try (final ResultSet result = database.query("sql", "SELECT FROM T WHERE tag = ?", t)) {
        assertThat(result.stream().count()).as(where + " " + t).isEqualTo(expected);
      }
      try (final ResultSet result = database.query("sql", "SELECT FROM T WHERE words CONTAINSTEXT ?", "w" + t)) {
        assertThat(result.stream().count()).as(where + " words " + t).isEqualTo(expected);
      }
    }
    try (final ResultSet result = database.query("sql", "SELECT FROM T WHERE h IN ?", new ArrayList<>(rows.keySet()))) {
      assertThat(result.stream().count()).as(where + " hash").isEqualTo(rows.size());
    }
  }
}
