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

import com.arcadedb.index.vector.NativeVectorGraph;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;

/**
 * The engine's way to a {@link DiskAnnGraph}: loads the library named by {@code -Darcadedb.diskann.library}, or else the one the jar
 * has for this machine, or fails. The property is for a system that lets nothing in its temporary folder be run.
 */
public final class DiskAnnProvider implements NativeVectorGraph.Provider {
  public static final String LIBRARY_PROPERTY = "arcadedb.diskann.library";

  private final DiskAnnGraph.Library library = library();

  static DiskAnnGraph.Library library() {
    final String file = System.getProperty(LIBRARY_PROPERTY);
    try {
      return file != null ? new DiskAnnGraph.Library(Path.of(file)) : BundledLibrary.with(DiskAnnGraph.Library::new);
    } catch (final IOException e) {
      throw new UncheckedIOException("The native library could not be unpacked: name a copy with -D" + LIBRARY_PROPERTY, e);
    }
  }

  @Override
  public String name() {
    return "diskann";
  }

  private static DiskAnnGraph.Metric metric(final NativeVectorGraph.Distance distance) {
    return switch (distance) {
      case EUCLIDEAN -> DiskAnnGraph.Metric.L2;
      case COSINE -> DiskAnnGraph.Metric.COSINE;
      case DOT_PRODUCT -> DiskAnnGraph.Metric.DOT;
    };
  }

  @Override
  public void limit(final long bytes) {
    library.limit(bytes);
  }

  @Override
  public NativeVectorGraph create(final NativeVectorGraph.Distance distance, final int degree, final int maxDegree, final int buildBeam, final float alpha,
      final int codeBits, final float[][] sample, final long rows) {
    DiskAnnGraph graph = null;
    try {
      graph = DiskAnnGraph.create(library, metric(distance), new DiskAnnGraph.Settings(degree, maxDegree, buildBeam, alpha, codeBits), sample);
      graph.room(rows);
      final NativeVectorGraph made = wrap(graph);
      graph = null;
      return made;
    } catch (final DiskAnnGraph.DiskAnnException e) {
      throw translated(e);
    } finally {
      if (graph != null)
        graph.close();
    }
  }

  private static RuntimeException translated(final DiskAnnGraph.DiskAnnException e) {
    return e.code() == DiskAnnGraph.FULL ? new NativeVectorGraph.NoRoomException(e.getMessage()) : e;
  }

  @Override
  public NativeVectorGraph.Saved load(final Path file, final NativeVectorGraph.Distance distance, final int dimensions, final String tag) {
    final DiskAnnGraph graph;
    try {
      graph = DiskAnnGraph.load(library, file, dimensions, metric(distance), tag);
    } catch (final DiskAnnGraph.DiskAnnException e) {
      throw translated(e);
    }
    boolean done = false;
    try {
      final NativeVectorGraph.Saved saved = new NativeVectorGraph.Saved(wrap(graph), graph.payload());
      done = true;
      return saved;
    } finally {
      if (!done)
        graph.close();
    }
  }

  private static NativeVectorGraph wrap(final DiskAnnGraph graph) {
    return new NativeVectorGraph() {
      @Override
      public void insert(final long id, final float[] vector) {
        try {
          graph.insert(id, vector);
        } catch (final DiskAnnGraph.DiskAnnException e) {
          if (e.code() != DiskAnnGraph.EXISTS)
            throw translated(e);
        }
      }

      @Override
      public void delete(final long id) {
        try {
          graph.delete(id);
        } catch (final DiskAnnGraph.DiskAnnException e) {
          if (e.code() != DiskAnnGraph.NOT_FOUND)
            throw e;
        }
      }

      @Override
      public long[] search(final float[] query, final int k, final int effort, final float[] distances) {
        return graph.search(query, k, effort, distances);
      }

      @Override
      public long[] nearestAmong(final float[] query, final long[] among, final int k, final float[] distances) {
        return graph.nearestAmong(query, among, k, distances);
      }

      @Override
      public void remap(final long[] oldIds, final long[] newIds) {
        graph.remap(oldIds, newIds);
      }

      @Override
      public Walk walk() {
        final DiskAnnGraph.Walk walk = graph.walk();
        return new Walk(walk.live(), walk.unreached());
      }

      @Override
      public long relink() {
        return graph.relink();
      }

      @Override
      public long size() {
        return graph.size();
      }

      @Override
      public void save(final Path file, final String tag, final byte[] payload) {
        graph.save(file, tag, payload);
      }

      @Override
      public Save saveBeside(final Path file, final String tag, final byte[] payload, final long highestId) {
        // collected with the save
        final MemorySegment stop = Arena.ofAuto().allocate(ValueLayout.JAVA_INT);
        return new Save() {
          @Override
          public void run() {
            graph.saveBeside(file, tag, payload, highestId, stop);
          }

          @Override
          public void stop() {
            DiskAnnGraph.stop(stop);
          }
        };
      }

      @Override
      public long nativeBytes() {
        return graph.nativeBytes();
      }

      @Override
      public void close() {
        graph.close();
      }
    };
  }
}
