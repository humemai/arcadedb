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
 */
package com.arcadedb.index.vector.diskann;

import com.arcadedb.database.RID;
import com.arcadedb.index.vector.VectorIndexReader;
import com.arcadedb.utility.Pair;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A DiskANN3 graph over the live vectors of one LSM_VECTOR index, outside its write path (prototype): it is built from the index once and does not
 * follow later writes. A search walks the graph on 8-bit codes and ranks its candidates again on the stored vectors.
 */
public final class DiskAnnIndex implements AutoCloseable {
  private static final int SAMPLE = 25_000;

  private final VectorIndexReader reader;
  private final DiskAnnGraph graph;
  private final DiskAnnGraph.Metric metric;

  private DiskAnnIndex(final VectorIndexReader reader, final DiskAnnGraph graph, final DiskAnnGraph.Metric metric) {
    this.reader = reader;
    this.graph = graph;
    this.metric = metric;
  }

  public static DiskAnnIndex build(final VectorIndexReader reader, final DiskAnnGraph.Library library,
      final DiskAnnGraph.Settings settings, final int threads) {
    final DiskAnnGraph.Metric metric = switch (reader.index().getSimilarityFunction()) {
      case COSINE -> DiskAnnGraph.Metric.COSINE;
      case EUCLIDEAN -> DiskAnnGraph.Metric.L2;
      default -> throw new UnsupportedOperationException("The DiskANN prototype has cosine and L2 only");
    };
    final int[] ids = reader.liveIds();
    if (ids.length == 0)
      throw new IllegalStateException("The index holds no vectors");

    // training rows spread over the whole index, not its first rows
    final int wanted = Math.min(SAMPLE, ids.length);
    final List<float[]> sample = new ArrayList<>(wanted);
    for (int i = 0; i < wanted; i++) {
      final float[] v = reader.vector(ids[(int) ((long) i * ids.length / wanted)]);
      if (v != null)
        sample.add(v);
    }

    final DiskAnnGraph graph = DiskAnnGraph.create(library, metric, settings, sample.toArray(float[][]::new));
    final AtomicInteger next = new AtomicInteger();
    try (final var pool = Executors.newFixedThreadPool(threads)) {
      final List<Future<?>> workers = new ArrayList<>(threads);
      for (int t = 0; t < threads; t++)
        workers.add(pool.submit(() -> {
          for (int i = next.getAndIncrement(); i < ids.length; i = next.getAndIncrement()) {
            final float[] v = reader.vector(ids[i]);
            if (v != null)
              graph.insert(ids[i], v);
          }
        }));
      for (final var worker : workers)
        worker.get();
    } catch (final ExecutionException e) {
      graph.close();
      throw new IllegalStateException("The build of the DiskANN graph failed", e.getCause());
    } catch (final InterruptedException e) {
      graph.close();
      Thread.currentThread().interrupt();
      throw new IllegalStateException("The build of the DiskANN graph was interrupted", e);
    }
    return new DiskAnnIndex(reader, graph, metric);
  }

  public DiskAnnGraph graph() {
    return graph;
  }

  /**
   * The {@code k} nearest records and their distances (1 - cosine, or squared L2), from {@code candidates} rows of a walk with beam
   * {@code effort}, ranked on the stored vectors.
   */
  public List<Pair<RID, Float>> search(final float[] query, final int k, final int effort, final int candidates) {
    final long[] found = graph.search(query, Math.max(k, candidates), effort);
    final List<Pair<RID, Float>> ranked = new ArrayList<>(found.length);
    for (final long id : found) {
      final RID rid = reader.rid((int) id);
      final float[] v = rid == null ? null : reader.vector((int) id);
      if (v != null)
        ranked.add(new Pair<>(rid, distance(query, v)));
    }
    ranked.sort(Comparator.comparing(Pair::getSecond));
    return ranked.size() > k ? new ArrayList<>(ranked.subList(0, k)) : ranked;
  }

  private float distance(final float[] a, final float[] b) {
    double dot = 0, aa = 0, bb = 0, l2 = 0;
    for (int i = 0; i < a.length; i++) {
      final double x = a[i], y = b[i];
      dot += x * y;
      aa += x * x;
      bb += y * y;
      l2 += (x - y) * (x - y);
    }
    return (float) (metric == DiskAnnGraph.Metric.L2 ? l2 : 1 - dot / Math.sqrt(aa * bb));
  }

  @Override
  public void close() {
    graph.close();
  }
}
