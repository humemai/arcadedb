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
package com.arcadedb.index.vector;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.CommittedReadScope;
import com.arcadedb.database.RID;
import com.arcadedb.log.LogManager;
import com.arcadedb.query.sql.executor.WorkGuard;
import com.arcadedb.utility.IntHashSet;
import com.arcadedb.utility.Pair;
import com.arcadedb.utility.VectorApiSupport;
import io.github.jbellis.jvector.vector.VectorSimilarityFunction;
import io.github.jbellis.jvector.vector.types.VectorFloat;
import io.github.jbellis.jvector.vector.types.VectorTypeSupport;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

/**
 * Everything an {@link LSMVectorIndex} does with a {@link NativeVectorGraph} instead of its JVector graph (prototype).
 * <p>
 * The graph is built from the index's pages on first use. A committed put is inserted after the index write lock is released and
 * before the put returns; a delete is applied only once the commit can no longer be undone; a rollback deletes what its commit
 * had inserted. The delta buffer stays empty and nothing is rebuilt. Commits are kept out by the data file lock while the graph
 * is built.
 */
final class NativeGraphPath {
  /** Below this many rows there is too little to train the codes on: searches score every row. */
  static final int MIN_TRAINING_ROWS = 256;
  private static final int SAMPLE = 25_000;
  /** Rows asked of the graph per row wanted, ranked again on the stored vectors. */
  private static final int OVERFETCH = 3;

  private static final VectorTypeSupport vts = VectorApiSupport.jvectorProvider().getVectorTypeSupport();

  private static NativeVectorGraph.Provider provider;
  private static boolean                    providerResolved;

  private final    LSMVectorIndex             index;
  private final    NativeVectorGraph.Provider implementation;
  private volatile NativeVectorGraph          graph;
  /** Ids a commit has published in the locations and not yet inserted in the graph: searches score them beside the walk. */
  private final    Map<Integer, float[]>      pending = new ConcurrentHashMap<>();
  private volatile boolean                    closed;
  private volatile long                       buildMillis;
  private volatile int                        builds;

  NativeGraphPath(final LSMVectorIndex index, final NativeVectorGraph.Provider implementation) {
    this.index = index;
    this.implementation = implementation;
  }

  /**
   * The provider of {@code name}, or null when it cannot run here: the index then keeps its JVector graph. Resolved once per
   * process, so a missing library is reported once.
   */
  static synchronized NativeVectorGraph.Provider provider(final String name) {
    if (!providerResolved) {
      providerResolved = true;
      String reason = "no implementation is on the classpath";
      if (Runtime.version().feature() < 22)
        reason = "it needs Java 22 or later";
      else
        try {
          for (final NativeVectorGraph.Provider candidate : ServiceLoader.load(NativeVectorGraph.Provider.class,
              NativeGraphPath.class.getClassLoader()))
            if (candidate.name().equals(name))
              provider = candidate;
        } catch (final Throwable t) {
          Throwable cause = t;
          while (cause.getCause() != null)
            cause = cause.getCause();
          reason = cause.toString();
        }
      if (provider == null)
        LogManager.instance().log(NativeGraphPath.class, Level.WARNING,
            "Vector graph implementation '%s' is not available (%s): using JVector for the indexes that ask for it", name, reason);
    }
    return provider;
  }

  static synchronized void forgetProviderForTest() {
    provider = null;
    providerResolved = false;
  }

  boolean isBuilt() {
    return graph != null;
  }

  // ---------------------------------------------------------------- writes

  /** Under the index write lock, for an id just published in the locations. */
  void queue(final int id, final float[] vector) {
    if (graph != null)
      pending.put(id, vector);
  }

  /** Without the index write lock, before the put returns. */
  void insertPending() {
    final NativeVectorGraph current = graph;
    if (current == null || pending.isEmpty())
      return;
    for (final Map.Entry<Integer, float[]> row : pending.entrySet()) {
      try {
        if (!index.isUnscorable(row.getValue()))
          current.insert(row.getKey(), row.getValue());
      } catch (final RuntimeException e) {
        discard(current, "insert", e);
        return;
      }
      // after the insert: a search that no longer finds the id here finds it in the graph
      pending.remove(row.getKey());
    }
  }

  void delete(final int[] ids, final int count) {
    final NativeVectorGraph current = graph;
    if (current == null)
      return;
    try {
      for (int i = 0; i < count; i++) {
        pending.remove(ids[i]);
        current.delete(ids[i]);
      }
    } catch (final RuntimeException e) {
      discard(current, "delete", e);
    }
  }

  /** Under the index write lock and the data file lock, while a compaction renumbers: the new id of {@code oldIds[i]} is i. */
  void renumber(final int[] oldIds) {
    final NativeVectorGraph current = graph;
    if (current == null)
      return;
    final long[] from = new long[oldIds.length];
    final long[] to = new long[oldIds.length];
    for (int i = 0; i < oldIds.length; i++) {
      from[i] = oldIds[i];
      to[i] = i;
    }
    try {
      current.remap(from, to);
    } catch (final RuntimeException e) {
      discard(current, "remap", e);
    }
  }

  /** A graph that failed is never used again: the next search builds another from the pages. A commit does not fail on it. */
  private synchronized void discard(final NativeVectorGraph failed, final String operation, final RuntimeException cause) {
    LogManager.instance().log(this, Level.SEVERE, "The %s in the native graph of index '%s' failed: the graph is dropped",
        cause, operation, index.getName());
    if (graph == failed) {
      graph = null;
      pending.clear();
      failed.close();
    }
  }

  // ---------------------------------------------------------------- build

  /** Builds the graph from the pages unless it is there, or the index holds too few rows for one. */
  void ensureBuilt(final WorkGuard guard) {
    // asked here too: at a schema load the database is not yet wrapped by its replication, so the index could not tell then.
    // Never built on a replicated database, since replicated pages do not reach it: searches score every row.
    if (graph != null || closed || index.isReplicated())
      return;
    index.vectorIndex();
    index.deriveDimensionsFromData();
    if (index.vectorIndex().size() < MIN_TRAINING_ROWS)
      return;
    index.underNativeBuildLocks(guard, () -> {
      if (graph == null && !closed)
        build();
    });
  }

  /**
   * The calling thread reads every vector and the workers only insert, as the JVector build preloads: a build inside
   * {@code CREATE INDEX} holds the database write lock, which a worker asking for the read lock would wait on for ever. What is
   * read is the committed state, not what a caller's transaction has written.
   */
  private void build() {
    final long start = System.currentTimeMillis();
    final var metadata = index.getMetadata();
    try (final CommittedReadScope ignored = CommittedReadScope.open(index.getDatabase())) {
      final int[] ids = index.vectorIndex().getAllVectorIds().toArray();

      // training rows spread over the whole index, not its first rows
      final int wanted = Math.min(SAMPLE, ids.length);
      final List<float[]> sample = new ArrayList<>(wanted);
      for (int i = 0; i < wanted; i++) {
        final float[] v = index.readPersistedVectorArray(ids[(int) ((long) i * ids.length / wanted)]);
        if (v != null)
          sample.add(v);
      }
      if (sample.isEmpty())
        return;

      final NativeVectorGraph built = implementation.create(metadata.similarityFunction != VectorSimilarityFunction.EUCLIDEAN,
          Math.max(1, metadata.maxConnections * 7 / 8), metadata.maxConnections, metadata.beamWidth, metadata.alphaDiversityRelaxation,
          sample.toArray(float[][]::new));
      sample.clear();
      boolean done = false;
      int unreadable = 0;
      try {
        unreadable = fill(built, ids);
        done = true;
      } finally {
        if (!done)
          built.close();
      }
      synchronized (this) {
        // a close or a drop that came during the build
        if (closed) {
          built.close();
          return;
        }
        graph = built;
      }
      buildMillis = System.currentTimeMillis() - start;
      builds++;
      LogManager.instance().log(this, Level.INFO, "Built the native graph of index '%s' from its pages: %d rows (%d unreadable) in %d ms",
          index.getName(), ids.length, unreadable, buildMillis);
    }
  }

  /** Inserts the rows of {@code ids}; returns how many could not be read. */
  private int fill(final NativeVectorGraph built, final int[] ids) {
    int threads = index.getDatabase().getConfiguration().getValueAsInteger(GlobalConfiguration.VECTOR_INDEX_GRAPH_BUILD_PARALLELISM);
    if (threads <= 0)
      threads = Runtime.getRuntime().availableProcessors();
    // the vectors read and not yet inserted
    final Semaphore room = new Semaphore(threads * 64);
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    int unreadable = 0;
    try (final ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      for (int i = 0; i < ids.length && failure.get() == null && !closed; i++) {
        final int id = ids[i];
        final float[] v = index.readPersistedVectorArray(id);
        if (v == null) {
          unreadable++;
          continue;
        }
        room.acquireUninterruptibly();
        pool.execute(() -> {
          try {
            built.insert(id, v);
          } catch (final Throwable e) {
            failure.compareAndSet(null, e);
          } finally {
            room.release();
          }
        });
      }
    }
    if (failure.get() != null)
      throw new IllegalStateException("The build of the native graph of index '" + index.getName() + "' failed", failure.get());
    return unreadable;
  }

  // ---------------------------------------------------------------- search

  List<Pair<RID, Float>> search(final float[] query, final int requestedK, final int efSearch, final Set<RID> allowList,
      final WorkGuard guard) {
    ensureBuilt(guard);
    final TransactionVectorOverlay overlay = index.transactionOverlay();
    return index.underSearchLocks("Error performing vector search", null, () -> {
      final VectorLocationIndex locations = index.vectorIndex();
      final int k = Math.min(requestedK, Math.max(locations.size(), 0) + LSMVectorIndex.pendingCount(overlay));
      final VectorFloat<?> vector = vts.createFloatVector(query);
      final Ranking ranking = new Ranking(vector, locations, allowList, overlay, guard);
      final NativeVectorGraph current = graph;
      if (ranking.filtered && !(allowList instanceof PredicateRidSet)) {
        // the exact scan over the members of the list
        for (final RID rid : allowList)
          for (final int id : locations.getVectorIdsForRid(rid))
            ranking.add(id);
      } else if (ranking.filtered || current == null) {
        ranking.addAll();
      } else {
        // taken before the walk: an id leaves this set only after the graph holds it
        final List<Integer> inFlight = new ArrayList<>(pending.keySet());
        int wanted = (int) Math.min(Integer.MAX_VALUE, (long) k * OVERFETCH);
        final int beam = efSearch > 0 ? efSearch : index.getMetadata().efSearchConfigured ? index.getMetadata().efSearch :
            LSMVectorIndex.DEFAULT_SEARCH_BEAM_FLOOR;
        while (wanted > 0) {
          final long[] found;
          try {
            // one more than asked: the start point takes a place in the beam and is never returned
            found = current.search(query, wanted, Math.max(beam, wanted + 1));
          } catch (final IllegalStateException e) {
            if (graph == current)
              throw e;
            // dropped or closed under this search: the scan below answers
            break;
          }
          for (final long id : found)
            ranking.add((int) id);
          // deleted or unreadable rows took places: ask for more until the graph has no more to give
          if (ranking.results.size() >= k || found.length < wanted || wanted > Integer.MAX_VALUE / 2)
            break;
          wanted *= 2;
        }
        for (final int id : inFlight)
          ranking.add(id);
        // rows no path of the graph reaches, or a graph that went away: score what is left, as a JVector search does
        if (ranking.results.size() < k)
          ranking.addAll();
      }
      final List<Pair<RID, Float>> results = ranking.results;
      results.sort(Comparator.comparing(Pair::getSecond));
      if (results.size() > k)
        results.subList(k, results.size()).clear();
      // the rows the calling transaction wrote and has not committed
      if (LSMVectorIndex.pendingCount(overlay) > 0)
        index.exactScan().mergeWithDeltaScan(vector, k, allowList, results, overlay, guard);
      return results;
    });
  }

  /** The candidates of one search, each scored once on its stored vector. */
  private final class Ranking {
    final  List<Pair<RID, Float>>   results = new ArrayList<>();
    final  boolean                  filtered;
    private final IntHashSet               seen    = new IntHashSet();
    private final VectorFloat<?>           query;
    private final VectorLocationIndex      locations;
    private final Set<RID>                 allowList;
    private final TransactionVectorOverlay overlay;
    private final WorkGuard                guard;
    private int                            scored;

    Ranking(final VectorFloat<?> query, final VectorLocationIndex locations, final Set<RID> allowList,
        final TransactionVectorOverlay overlay, final WorkGuard guard) {
      this.query = query;
      this.locations = locations;
      this.allowList = allowList;
      this.filtered = allowList != null && !allowList.isEmpty();
      this.overlay = overlay;
      this.guard = guard;
    }

    void addAll() {
      for (final int id : locations.getAllVectorIds().toArray())
        add(id);
    }

    void add(final int id) {
      guard.checkPeriodically(++scored);
      if (!seen.add(id))
        return;
      final RID rid = locations.getRid(id);
      if (rid == null || (overlay != null && overlay.supersedes(rid)) || (filtered && !allowList.contains(rid)))
        return;
      final float[] stored = index.readPersistedVectorArray(id);
      if (stored == null)
        return;
      final var similarity = index.getMetadata().similarityFunction;
      final float distance = LSMVectorIndex.scoreToDistance(similarity, similarity.compare(query, vts.createFloatVector(stored)));
      results.add(index.scoredNeighbor(rid, id, locations, distance));
    }
  }

  // ---------------------------------------------------------------- the rest

  NativeVectorGraph.Walk walk() {
    final NativeVectorGraph current = graph;
    return current == null ? null : current.walk();
  }

  void stats(final Map<String, Long> stats) {
    final NativeVectorGraph current = graph;
    stats.put("nativeGraphBuilds", (long) builds);
    stats.put("nativeGraphBuildMillis", buildMillis);
    stats.put("nativeGraphBytes", current == null ? 0L : current.nativeBytes());
  }

  synchronized void close() {
    closed = true;
    final NativeVectorGraph current = graph;
    graph = null;
    pending.clear();
    if (current != null)
      current.close();
  }
}
