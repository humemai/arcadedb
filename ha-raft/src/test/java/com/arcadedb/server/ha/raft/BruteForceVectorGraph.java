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

import com.arcadedb.index.vector.NativeVectorGraph;
import com.arcadedb.index.vector.NativeVectorGraph.Distance;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stands in for the DiskANN3 library, which the reactor does not build: every row compared, so that what the engine puts into a graph
 * is what a search over it answers. Tests that require the library exclude this provider by name.
 */
public class BruteForceVectorGraph implements NativeVectorGraph.Provider {
  static final long BYTES_PER_ROW = 1000;
  /** Inserts of an id that is there and deletes of one that is not: the library refuses them, and its Java side ignores that. */
  static final AtomicInteger REFUSED = new AtomicInteger();
  /** Graphs created or loaded and not closed: more than one per node and index is a leak. */
  static final AtomicInteger OPEN = new AtomicInteger();
  /** Run by the next creation of a graph, then forgotten. */
  static volatile Runnable beforeNextCreate;
  /** Run before every insert while it is set, on the thread that inserts. */
  static volatile Runnable beforeInsert;

  @Override
  public String name() {
    return Boolean.getBoolean("arcadedb.test.requireDiskAnn") ? "test-only" : "diskann";
  }

  @Override
  public void limit(final long bytes) {
    // it counts none
  }

  @Override
  public NativeVectorGraph create(final Distance distance, final int degree, final int maxDegree, final int buildBeam, final float alpha,
      final int codeBits, final float[][] sample, final long rows) {
    final Runnable hook = beforeNextCreate;
    beforeNextCreate = null;
    if (hook != null)
      hook.run();
    return new Graph(distance);
  }

  @Override
  public NativeVectorGraph.Saved load(final Path file, final Distance distance, final int dimensions, final String tag) {
    try (final DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
      if (!in.readUTF().equals(tag))
        throw new IllegalStateException("another tag");
      final byte[] payload = in.readNBytes(in.readInt());
      final Graph graph = new Graph(distance);
      for (int i = in.readInt(); i > 0; i--) {
        final long id = in.readLong();
        final float[] vector = new float[dimensions];
        for (int d = 0; d < dimensions; d++)
          vector[d] = in.readFloat();
        graph.rows.put(id, vector);
      }
      return new NativeVectorGraph.Saved(graph, payload);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static final class Graph implements NativeVectorGraph {
    private final Map<Long, float[]> rows = new ConcurrentHashMap<>();
    private final Distance           distance;

    private final AtomicBoolean closed = new AtomicBoolean();

    Graph(final Distance distance) {
      this.distance = distance;
      OPEN.incrementAndGet();
    }

    @Override
    public void insert(final long id, final float[] vector) {
      final Runnable hook = beforeInsert;
      if (hook != null)
        hook.run();
      if (rows.putIfAbsent(id, vector.clone()) != null)
        REFUSED.incrementAndGet();
    }

    @Override
    public void delete(final long id) {
      if (rows.remove(id) == null)
        REFUSED.incrementAndGet();
    }

    @Override
    public long[] search(final float[] query, final int k, final int effort, final float[] distances) {
      return nearest(query, rows.keySet().stream().mapToLong(Long::longValue).toArray(), k, distances);
    }

    @Override
    public long[] nearestAmong(final float[] query, final long[] among, final int k, final float[] distances) {
      return nearest(query, among, k, distances);
    }

    private long[] nearest(final float[] query, final long[] among, final int k, final float[] distances) {
      final long[] found = Arrays.stream(among).filter(rows::containsKey).boxed()
          .sorted(Comparator.comparingDouble(id -> distance(query, rows.get(id)))).limit(k).mapToLong(Long::longValue).toArray();
      if (distances != null)
        for (int i = 0; i < found.length; i++)
          distances[i] = (float) distance(query, rows.get(found[i]));
      return found;
    }

    private double distance(final float[] a, final float[] b) {
      double dot = 0, aa = 0, bb = 0, squared = 0;
      for (int i = 0; i < a.length; i++) {
        dot += (double) a[i] * b[i];
        aa += (double) a[i] * a[i];
        bb += (double) b[i] * b[i];
        squared += (double) (a[i] - b[i]) * (a[i] - b[i]);
      }
      return switch (distance) {
        case COSINE -> 1 - dot / Math.sqrt(aa * bb);
        case DOT_PRODUCT -> -dot;
        case EUCLIDEAN -> squared;
      };
    }

    @Override
    public void remap(final long[] oldIds, final long[] newIds) {
      final Map<Long, float[]> renamed = new HashMap<>();
      for (int i = 0; i < oldIds.length; i++) {
        final float[] vector = rows.remove(oldIds[i]);
        if (vector != null)
          renamed.put(newIds[i], vector);
      }
      rows.putAll(renamed);
    }

    @Override
    public NativeVectorGraph.Walk walk() {
      return new NativeVectorGraph.Walk(rows.size(), 0);
    }

    @Override
    public long relink() {
      return 0;
    }

    @Override
    public long size() {
      return rows.size();
    }

    @Override
    public void save(final Path file, final String tag, final byte[] payload) {
      final Path temporary = Path.of(file + ".tmp.full");
      write(temporary, tag, payload);
      try {
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private void write(final Path file, final String tag, final byte[] payload) {
      try (final DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
        out.writeUTF(tag);
        out.writeInt(payload.length);
        out.write(payload);
        final Map<Long, float[]> copy = new HashMap<>(rows);
        out.writeInt(copy.size());
        for (final Map.Entry<Long, float[]> row : copy.entrySet()) {
          out.writeLong(row.getKey());
          for (final float x : row.getValue())
            out.writeFloat(x);
        }
      } catch (final IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public NativeVectorGraph.Save saveBeside(final Path file, final String tag, final byte[] payload, final long highestId) {
      return new NativeVectorGraph.Save() {
        @Override
        public void run() {
          write(file, tag, payload);
        }

        @Override
        public void stop() {
          // writes at once, nothing to stop
        }
      };
    }

    @Override
    public long nativeBytes() {
      return rows.size() * BYTES_PER_ROW;
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true))
        OPEN.decrementAndGet();
      rows.clear();
    }
  }
}
