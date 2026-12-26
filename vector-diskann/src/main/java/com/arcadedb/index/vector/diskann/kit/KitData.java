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
package com.arcadedb.index.vector.diskann.kit;

import com.arcadedb.database.RID;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;

/** The vectors, which rows are live and where, and the exact answers. */
final class KitData {
  static final int K = 10;

  private KitData() {
  }

  /**
   * A file of vectors: two little-endian ints (rows, dimensions), then the rows, as floats, or as unsigned bytes in a file named *.u8bin. Mapped,
   * so it is not anonymous memory.
   */
  static final class Vectors implements AutoCloseable {
    private static final ValueLayout.OfFloat FLOAT = ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private final Arena         arena = Arena.ofShared();
    private final MemorySegment map;
    private final boolean       bytes;
    final         int           dimensions;
    final         int           rows;

    Vectors(final Path file) throws IOException {
      try (final FileChannel channel = FileChannel.open(file)) {
        map = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
      }
      dimensions = map.get(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), 4);
      bytes = file.toString().endsWith(".u8bin");
      // from the size: a prefix of a file keeps the header of the whole one
      rows = Math.toIntExact((map.byteSize() - 8) / ((bytes ? 1L : 4L) * dimensions));
    }

    void read(final long row, final float[] into, final int at) {
      if (bytes)
        for (int i = 0; i < dimensions; i++)
          into[at + i] = map.get(ValueLayout.JAVA_BYTE, 8 + row * dimensions + i) & 0xFF;
      else
        MemorySegment.copy(map, FLOAT, 8 + row * 4 * dimensions, into, at, dimensions);
    }

    float[] row(final long row) {
      final float[] vector = new float[dimensions];
      read(row, vector, 0);
      return vector;
    }

    @Override
    public void close() {
      arena.close();
    }
  }

  /**
   * The rows of the database: an id is the row of the file it was loaded from, and later ids are the inserted ones. An update gives an id
   * another row of the file. Kept outside the timed parts.
   */
  static final class Live {
    int[]  rowOf;
    long[] positionOf;
    int    ids;
    int    live;
    final  int                bucket;
    private final int         loaded;
    // a deleted record's place may be given out again: these win over the loaded ones
    private final Map<Long, Integer> added = new HashMap<>();

    /** The places the load wrote, ascending. */
    Live(final Path file, final int room) throws IOException {
      try (final DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 20))) {
        bucket = in.readInt();
        loaded = in.readInt();
        rowOf = new int[loaded + room];
        positionOf = new long[loaded + room];
        for (int id = 0; id < loaded; id++) {
          rowOf[id] = id;
          positionOf[id] = in.readLong();
          if (id > 0 && positionOf[id] <= positionOf[id - 1])
            throw new IllegalStateException("the places of the loaded rows do not ascend");
        }
      }
      Arrays.fill(rowOf, loaded, rowOf.length, -1);
      ids = loaded;
      live = loaded;
    }

    RID rid(final int id) {
      return new RID(bucket, positionOf[id]);
    }

    int insert(final int row, final RID rid) {
      final int id = ids++;
      rowOf[id] = row;
      positionOf[id] = rid.getPosition();
      added.put(rid.getPosition(), id);
      live++;
      return id;
    }

    void update(final int id, final int row) {
      rowOf[id] = row;
    }

    void delete(final int id) {
      rowOf[id] = -1;
      added.remove(positionOf[id], id);
      live--;
    }

    /** The row of the file a record holds now, or -1 when no live row is there. */
    int rowAt(final RID rid) {
      final Integer id = added.get(rid.getPosition());
      if (id != null)
        return rowOf[id];
      final int found = Arrays.binarySearch(positionOf, 0, loaded, rid.getPosition());
      return found < 0 ? -1 : rowOf[found];
    }

    /** Appends the rows inserted since the load, for the process that opens the database after this one is gone. */
    void saveAdded(final Path file) throws IOException {
      try (final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
        for (int id = loaded; id < ids; id++) {
          out.writeInt(rowOf[id]);
          out.writeLong(positionOf[id]);
        }
      }
    }

    void loadAdded(final Path file) throws IOException {
      try (final DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
        while (true) {
          final int row;
          try {
            row = in.readInt();
          } catch (final EOFException e) {
            return;
          }
          insert(row, new RID(bucket, in.readLong()));
        }
      }
    }
  }

  /** Whether a row passes a filter of {@code percent}: by a hash of its id, so the passing rows lie anywhere among the vectors. */
  static boolean passes(final int id, final int percent) {
    int h = id * 0x9E3779B9;
    h ^= h >>> 15;
    h *= 0x85EBCA6B;
    h ^= h >>> 13;
    return (h & 0x7fffffff) % 100 < percent;
  }

  /**
   * The rows of the file nearest to queries {@code from..from+count}, by cosine or by Euclidean distance, among the live ids that {@code wanted}
   * takes: exact.
   */
  static int[][] truth(final boolean cosine, final Vectors base, final int[] rowOf, final int ids, final IntPredicate wanted, final Vectors queries, final int from,
      final int count, final int threads) {
    final int d = base.dimensions;
    final float[] wantedVectors = new float[count * d];
    for (int q = 0; q < count; q++) {
      queries.read(from + q, wantedVectors, q * d);
      if (cosine)
        normalize(wantedVectors, q * d, d);
    }
    final int block = 64;
    final float[][][] scores = new float[threads][count][K];
    final int[][][] rows = new int[threads][count][K];
    final AtomicInteger next = new AtomicInteger();
    final Thread[] workers = new Thread[threads];
    for (int t = 0; t < threads; t++) {
      final float[][] myScores = scores[t];
      final int[][] myRows = rows[t];
      for (final float[] s : myScores)
        Arrays.fill(s, Float.NEGATIVE_INFINITY);
      for (final int[] r : myRows)
        Arrays.fill(r, -1);
      workers[t] = new Thread(() -> {
        final float[] vectors = new float[block * d];
        final int[] blockRows = new int[block];
        for (int first = next.getAndAdd(4096); first < ids; first = next.getAndAdd(4096)) {
          int filled = 0;
          final int end = Math.min(ids, first + 4096);
          for (int id = first; id < end; id++) {
            if (rowOf[id] >= 0 && (wanted == null || wanted.test(id))) {
              base.read(rowOf[id], vectors, filled * d);
              if (cosine)
                normalize(vectors, filled * d, d);
              blockRows[filled++] = rowOf[id];
            }
            if (filled == block || id == end - 1) {
              for (int q = 0; q < count; q++)
                for (int i = 0; i < filled; i++)
                  insert(myScores[q], myRows[q], cosine ? dot(wantedVectors, q * d, vectors, i * d, d) : -squaredDistance(wantedVectors, q * d, vectors, i * d, d),
                      blockRows[i]);
              filled = 0;
            }
          }
        }
      });
      workers[t].start();
    }
    for (final Thread worker : workers)
      try {
        worker.join();
      } catch (final InterruptedException e) {
        throw new IllegalStateException(e);
      }
    final int[][] result = new int[count][K];
    for (int q = 0; q < count; q++) {
      final float[] best = new float[K];
      Arrays.fill(best, Float.NEGATIVE_INFINITY);
      Arrays.fill(result[q], -1);
      for (int t = 0; t < threads; t++)
        for (int i = 0; i < K; i++)
          insert(best, result[q], scores[t][q][i], rows[t][q][i]);
    }
    return result;
  }

  private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;

  static float dot(final float[] a, final int aAt, final float[] b, final int bAt, final int d) {
    final int width = SPECIES.length();
    FloatVector s0 = FloatVector.zero(SPECIES);
    FloatVector s1 = s0;
    int i = 0;
    for (; i + 2 * width <= d; i += 2 * width) {
      s0 = FloatVector.fromArray(SPECIES, a, aAt + i).fma(FloatVector.fromArray(SPECIES, b, bAt + i), s0);
      s1 = FloatVector.fromArray(SPECIES, a, aAt + i + width).fma(FloatVector.fromArray(SPECIES, b, bAt + i + width), s1);
    }
    float sum = s0.add(s1).reduceLanes(VectorOperators.ADD);
    for (; i < d; i++)
      sum += a[aAt + i] * b[bAt + i];
    return sum;
  }

  private static float squaredDistance(final float[] a, final int aAt, final float[] b, final int bAt, final int d) {
    FloatVector total = FloatVector.zero(SPECIES);
    int i = 0;
    for (; i + SPECIES.length() <= d; i += SPECIES.length()) {
      final FloatVector apart = FloatVector.fromArray(SPECIES, a, aAt + i).sub(FloatVector.fromArray(SPECIES, b, bAt + i));
      total = apart.fma(apart, total);
    }
    float sum = total.reduceLanes(VectorOperators.ADD);
    for (; i < d; i++)
      sum += (a[aAt + i] - b[bAt + i]) * (a[aAt + i] - b[bAt + i]);
    return sum;
  }

  /** Keeps {@code scores} descending, its {@code rows} beside it. */
  private static void insert(final float[] scores, final int[] rows, final float score, final int row) {
    int i = scores.length - 1;
    if (!(score > scores[i]))
      return;
    for (; i > 0 && scores[i - 1] < score; i--) {
      scores[i] = scores[i - 1];
      rows[i] = rows[i - 1];
    }
    scores[i] = score;
    rows[i] = row;
  }

  static void normalize(final float[] v, final int at, final int d) {
    double sum = 0;
    for (int i = at; i < at + d; i++)
      sum += (double) v[i] * v[i];
    final float scale = (float) (1 / Math.sqrt(sum));
    for (int i = at; i < at + d; i++)
      v[i] *= scale;
  }

  static void writeTruth(final Path file, final int[][] truth) throws IOException {
    try (final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
      out.writeInt(truth.length);
      for (final int[] rows : truth)
        for (final int row : rows)
          out.writeInt(row);
    }
  }

  static int[][] readTruth(final Path file) throws IOException {
    try (final DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
      final int[][] truth = new int[in.readInt()][K];
      for (final int[] rows : truth)
        for (int i = 0; i < K; i++)
          rows[i] = in.readInt();
      return truth;
    }
  }
}
