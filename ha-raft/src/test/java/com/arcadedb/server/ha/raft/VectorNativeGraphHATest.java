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
package com.arcadedb.server.ha.raft;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.RID;
import com.arcadedb.event.BeforeRecordReadListener;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.index.vector.LSMVectorIndex;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.utility.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;

import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A vector index with {@code graphImplementation: diskann} on a 3-node cluster: each node keeps its own graph, which gets the rows
 * other nodes commit. The graph of {@link BruteForceVectorGraph} stands in for the library.
 * <p>
 * Every check asks each node that the graph holds exactly the live rows, and that a filtered search is answered from the graph's codes,
 * not by scoring every row.
 */
@EnabledForJreRange(minVersion = 22, disabledReason = "below it an index keeps its JVector graph (NativeGraphPath.provider)")
class VectorNativeGraphHATest extends BaseRaftHATest {
  private static final String TYPE_NAME  = "Doc";
  private static final int    DIMENSIONS = 16;
  private static final int    FIRST      = 400;

  /** What the database should hold: the version of the embedding of each id. */
  private final Map<Integer, Integer> live = new ConcurrentHashMap<>();

  @Override
  protected int getServerCount() {
    return 3;
  }

  @Override
  protected void populateDatabase() {
  }

  @Override
  protected boolean persistentRaftStorage() {
    return true;
  }

  @Test
  void theGraphOfEveryNodeGetsTheWritesOfTheOthers() {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();
    checkEveryNode();
    BruteForceVectorGraph.REFUSED.set(0);

    // on the leader, seen by the followers
    insert(leader, FIRST, 50);
    update(leader, 0, 20);
    delete(leader, 20, 20);
    checkEveryNode();

    // on a follower, seen by the leader and the other follower
    insert(follower, 1000, 50);
    update(follower, 40, 20);
    delete(follower, 60, 20);
    checkEveryNode();

    for (int server = 0; server < getServerCount(); server++)
      assertThat(stat(server, "nativeGraphBuilds")).as("builds on server %d", server).isEqualTo(1L);
    assertThat(BruteForceVectorGraph.REFUSED.get()).as("inserts and deletes the library refuses").isZero();
  }

  @Test
  void writesDuringABuildOnAFollowerReachTheNewGraph() throws Exception {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();

    final CountDownLatch building = new CountDownLatch(1);
    final CountDownLatch written = new CountDownLatch(1);
    // runs after the build has listed the live rows
    BruteForceVectorGraph.beforeNextCreate = () -> {
      building.countDown();
      try {
        written.await(60, TimeUnit.SECONDS);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    };
    // a thread of its own: it stays blocked, and the common pool also completes the replication's futures
    final FutureTask<RID> search = new FutureTask<>(() -> search(follower, embedding(1, 0), Set.of()));
    new Thread(search).start();
    assertThat(building.await(60, TimeUnit.SECONDS)).as("the follower builds").isTrue();

    // the applying thread must not wait for the build
    insert(leader, FIRST, 50);
    update(leader, 0, 20);
    delete(leader, 20, 20);
    waitForAllServers();
    written.countDown();
    search.get(60, TimeUnit.SECONDS);

    checkEveryNode();
    assertThat(stat(follower, "nativeGraphBuilds")).isEqualTo(1L);
  }

  @Test
  void aFilteredSearchLooksAtEveryAllowedRowWhileOneWaits() throws Exception {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();
    checkEveryNode();

    final CountDownLatch inserting = new CountDownLatch(1);
    final CountDownLatch searched = new CountDownLatch(1);
    holdTheThreadsThatTakeRowsIn(inserting, searched);
    try {
      insert(leader, FIRST, 1);
      assertThat(inserting.await(60, TimeUnit.SECONDS)).as("a follower has the row and its graph does not").isTrue();
      await().atMost(30, TimeUnit.SECONDS).until(() -> rids(follower).containsKey(FIRST));
      final Map<Integer, RID> rids = rids(follower);
      final Set<RID> allowed = Set.of(rids.get(FIRST), rids.get(7));
      assertThat(search(follower, embedding(7, 0), allowed)).as("a row of the graph").isEqualTo(rids.get(7));
      await().atMost(30, TimeUnit.SECONDS).untilAsserted(
          () -> assertThat(search(follower, embedding(FIRST, 0), allowed)).as("the row that waits").isEqualTo(rids.get(FIRST)));
    } finally {
      searched.countDown();
      BruteForceVectorGraph.beforeInsert = null;
    }
    checkEveryNode();
  }

  @Test
  void aRowWhoseReadFailedIsReadAgain() {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();
    checkEveryNode();

    final Set<RID> failed = ConcurrentHashMap.newKeySet();
    final BeforeRecordReadListener failsOnce = rid -> {
      if (Thread.currentThread().getName().startsWith("ArcadeDB-NativeGraphUpkeep") && failed.add(rid))
        throw new IllegalArgumentException("the first read of " + rid);
      return true;
    };
    final Database database = getServerDatabase(follower, getDatabaseName());
    database.getEvents().registerListener(failsOnce);
    try {
      insert(leader, FIRST, 5);
      await().atMost(30, TimeUnit.SECONDS).untilAsserted(() -> assertThat(failed).hasSize(5));
      checkEveryNode();
    } finally {
      database.getEvents().unregisterListener(failsOnce);
    }
  }

  @Test
  void aCompactionWhileRowsOfAnotherNodeAreTakenIn() throws Exception {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();
    update(leader, 0, 100);
    checkEveryNode();

    final CountDownLatch inserting = new CountDownLatch(1);
    final CountDownLatch compacted = new CountDownLatch(1);
    holdTheThreadsThatTakeRowsIn(inserting, compacted);
    final FutureTask<Boolean> compaction = new FutureTask<>(() -> {
      final LSMVectorIndex index = vectorIndex(getServerDatabase(leader, getDatabaseName()));
      index.scheduleCompaction();
      return index.compact();
    });
    // more rows than are taken in at a time
    final FutureTask<Void> writes = new FutureTask<>(() -> insert(follower, 1000, 2500), null);
    try {
      new Thread(writes).start();
      assertThat(inserting.await(60, TimeUnit.SECONDS)).isTrue();
      new Thread(compaction).start();
      try {
        compaction.get(3, TimeUnit.SECONDS);
      } catch (final TimeoutException e) {
        // waits
      }
    } finally {
      compacted.countDown();
      BruteForceVectorGraph.beforeInsert = null;
    }
    writes.get(60, TimeUnit.SECONDS);
    compaction.get(60, TimeUnit.SECONDS);
    checkEveryNode();
  }

  private static void holdTheThreadsThatTakeRowsIn(final CountDownLatch there, final CountDownLatch until) {
    BruteForceVectorGraph.beforeInsert = () -> {
      if (!Thread.currentThread().getName().contains("NativeGraphUpkeep"))
        return;
      there.countDown();
      try {
        until.await(60, TimeUnit.SECONDS);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    };
  }

  @Test
  void aRestartedFollowerLoadsItsGraphAndCatchesUp() {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();
    checkEveryNode();

    getServer(follower).stop();
    insert(leader, FIRST, 50);
    update(leader, 0, 20);
    delete(leader, 20, 20);
    restartServer(follower);

    checkEveryNode();
    assertThat(stat(follower, "nativeGraphLoads")).as("loaded from what it saved at its close").isEqualTo(1L);
    assertThat(stat(follower, "nativeGraphBuilds")).isZero();
  }

  @Test
  void aFullFollowerResyncReplacesTheGraphAndReplicationContinues() {
    final int leader = setUpIndex();
    final int follower = (leader + 1) % getServerCount();
    checkEveryNode();

    update(leader, 0, 20);
    delete(leader, 20, 20);
    insert(leader, FIRST, 30);
    checkEveryNode();

    final LSMVectorIndex previous = vectorIndex(getServerDatabase(follower, getDatabaseName()));
    getRaftPlugin(follower).getRaftHAServer().getStateMachine().resyncDatabaseFromLeader(getDatabaseName());
    assertThat(vectorIndex(getServerDatabase(follower, getDatabaseName()))).isNotSameAs(previous);
    checkEveryNode();
    assertThat(stat(follower, "nativeGraphBuilds")).as("the follower rebuilds from the installed pages").isEqualTo(1L);
    assertThat(stat(follower, "nativeGraphLoads")).as("a snapshot does not ship a node's graph").isZero();

    // Both directions must work with the replacement database and its new index instance.
    insert(leader, FIRST + 30, 10);
    update(follower, 40, 20);
    delete(follower, 60, 20);
    checkEveryNode();
  }

  @Test
  void aCompactionOnTheLeaderLeavesEveryNodeWithARightGraph() throws Exception {
    BruteForceVectorGraph.OPEN.set(0);
    final int leader = setUpIndex();
    // ids that a compaction renumbers
    update(leader, 0, 100);
    delete(leader, 100, 50);
    checkEveryNode();

    final LSMVectorIndex index = vectorIndex(getServerDatabase(leader, getDatabaseName()));
    final String before = index.getName();
    index.scheduleCompaction();
    assertThat(index.compact()).isTrue();
    waitForAllServers();
    assertThat(vectorIndex(getServerDatabase((leader + 1) % getServerCount(), getDatabaseName())).getName())
        .as("the follower has the new data file").isNotEqualTo(before);
    checkEveryNode();

    insert(leader, FIRST, 30);
    update(leader, 0, 20);
    delete(leader, 20, 20);
    checkEveryNode();

    // a schema change reloads the schema of the followers
    getServerDatabase(leader, getDatabaseName()).command("sql", "CREATE DOCUMENT TYPE Other");
    checkEveryNode();
    assertThat(BruteForceVectorGraph.OPEN.get()).as("one open graph per node, none of the old data file").isEqualTo(getServerCount());
    for (int server = 0; server < getServerCount(); server++)
      assertThat(new File(((DatabaseInternal) getServerDatabase(server, getDatabaseName())).getDatabasePath()).list())
          .as("saved graph of the old data file on server %d", server).doesNotContain(before + ".diskann");
  }

  @Test
  void manyConcurrentEntriesAllReachEveryGraph() throws Exception {
    final int leader = setUpIndex();
    checkEveryNode();

    try (final ExecutorService writers = Executors.newFixedThreadPool(8)) {
      final CompletableFuture<?>[] done = new CompletableFuture<?>[8];
      for (int w = 0; w < done.length; w++) {
        final int writer = w;
        done[w] = CompletableFuture.runAsync(() -> {
          for (int i = 0; i < 20; i++) {
            final int id = 1000 + writer * 100 + i;
            insert(leader, id, 1);
            if (i % 4 == 1)
              update(leader, id, 1);
            else if (i % 4 == 2)
              delete(leader, id, 1);
          }
        }, writers);
      }
      CompletableFuture.allOf(done).get(180, TimeUnit.SECONDS);
    }
    checkEveryNode();
  }

  private int setUpIndex() {
    final int leader = findLeaderIndex();
    assertThat(leader).as("a Raft leader must be elected").isGreaterThanOrEqualTo(0);
    final Database database = getServerDatabase(leader, getDatabaseName());
    database.command("sql", "CREATE DOCUMENT TYPE " + TYPE_NAME + " BUCKETS 1");
    database.command("sql", "CREATE PROPERTY Doc.id INTEGER");
    database.command("sql", "CREATE PROPERTY Doc.embedding ARRAY_OF_FLOATS");
    database.command("sql", "CREATE INDEX ON Doc (id) UNIQUE");
    database.command("sql", "CREATE INDEX ON Doc (embedding) LSM_VECTOR METADATA { \"dimensions\": " + DIMENSIONS
        + ", \"similarity\": \"COSINE\", \"graphImplementation\": \"diskann\" }");
    insert(leader, 0, FIRST);
    waitForAllServers();
    return leader;
  }

  private void insert(final int server, final int from, final int count) {
    final Database database = getServerDatabase(server, getDatabaseName());
    database.transaction(() -> {
      for (int i = from; i < from + count; i++)
        database.command("sql", "INSERT INTO Doc SET id = ?, embedding = ?", i, embedding(i, 0));
    }, false, 20);
    for (int i = from; i < from + count; i++)
      live.put(i, 0);
  }

  private void update(final int server, final int from, final int count) {
    waitForAllServers();
    final Database database = getServerDatabase(server, getDatabaseName());
    database.transaction(() -> {
      for (int i = from; i < from + count; i++)
        database.command("sql", "UPDATE Doc SET embedding = ? WHERE id = ?", embedding(i, 1), i);
    }, false, 20);
    for (int i = from; i < from + count; i++)
      live.put(i, 1);
  }

  private void delete(final int server, final int from, final int count) {
    waitForAllServers();
    final Database database = getServerDatabase(server, getDatabaseName());
    database.transaction(() -> database.command("sql", "DELETE FROM Doc WHERE id >= ? AND id < ?", from, from + count), false, 20);
    for (int i = from; i < from + count; i++)
      live.remove(i);
  }

  private Map<Integer, RID> rids(final int server) {
    return withResyncRetry(server, database -> {
      final Map<Integer, RID> rids = new HashMap<>();
      try (final ResultSet result = database.query("sql", "SELECT id, @rid AS rid FROM Doc")) {
        while (result.hasNext()) {
          final var row = result.next();
          rids.put(row.<Integer>getProperty("id"), row.getProperty("rid"));
        }
      }
      return rids;
    });
  }

  /** The nearest row, filtered by {@code allowed} when there is one. */
  private RID search(final int server, final float[] query, final Set<RID> allowed) {
    return withResyncRetry(server, database -> {
      final List<Pair<RID, Float>> answer = vectorIndex(database).findNeighborsFromVector(query, 1, allowed.isEmpty() ? null : allowed);
      return answer.isEmpty() ? null : answer.getFirst().getFirst();
    });
  }

  private void checkEveryNode() {
    waitForAllServers();
    for (int i = 0; i < getServerCount(); i++) {
      final int server = i;
      final Map<Integer, RID> rids = rids(server);
      assertThat(rids.keySet()).as("records on server %d", server).isEqualTo(live.keySet());
      final Set<RID> all = new HashSet<>(rids.values());
      // the first one builds or loads the graph
      search(server, embedding(0, 0), all);

      final long compared = stat(server, "nativeGraphFiltersCompared");
      final long scored = stat(server, "nativeGraphFiltersScored");
      for (final Map.Entry<Integer, Integer> row : live.entrySet())
        assertThat(search(server, embedding(row.getKey(), row.getValue()), all)).as("server %d, id %d", server, row.getKey())
            .isEqualTo(rids.get(row.getKey()));
      assertThat(stat(server, "nativeGraphFiltersCompared") - compared).as("answered by the graph on server %d", server)
          .isEqualTo(live.size());
      assertThat(stat(server, "nativeGraphFiltersScored")).as("scans on server %d", server).isEqualTo(scored);
      // deleted rows leave the graph on a thread of their own
      await().atMost(30, TimeUnit.SECONDS)
          .untilAsserted(() -> assertThat(stat(server, "nativeGraphRows")).as("rows in the graph of server %d", server)
              .isEqualTo(live.size()));
    }
  }

  private long stat(final int server, final String name) {
    return withResyncRetry(server, database -> vectorIndex(database).getStats().get(name));
  }

  private static LSMVectorIndex vectorIndex(final Database database) {
    return (LSMVectorIndex) ((TypeIndex) database.getSchema().getIndexByName("Doc[embedding]")).getIndexesOnBuckets()[0];
  }

  private static float[] embedding(final int id, final int version) {
    final Random random = new Random(0x9857L * 31 + id + version * 1_000_000L);
    final float[] vector = new float[DIMENSIONS];
    for (int d = 0; d < DIMENSIONS; d++)
      vector[d] = (float) random.nextGaussian();
    return vector;
  }
}
