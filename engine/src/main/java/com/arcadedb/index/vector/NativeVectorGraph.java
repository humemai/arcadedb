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

import java.nio.file.Path;

/**
 * A vector graph outside JVector that an LSM_VECTOR index writes and searches, selected by the metadata key
 * {@code graphImplementation} (prototype). Rows are the index's own vector ids; the vectors stay in the database. Implementations
 * are found with {@link java.util.ServiceLoader}, so the engine does not depend on them.
 * <p>
 * Inserts run beside inserts and searches. A failure throws a {@link RuntimeException}, and the caller then discards the graph.
 */
public interface NativeVectorGraph extends AutoCloseable {
  /** What makes rows near to a query. */
  enum Distance {
    /** squared */
    EUCLIDEAN,
    COSINE,
    /** the larger the nearer, for rows and queries of any length */
    DOT_PRODUCT
  }

  /** Creates graphs of one implementation. The constructor fails when the implementation cannot run here. */
  interface Provider {
    /** The key value this provider answers to. */
    String name();

    /** The memory outside the heap that all graphs of the process may take, in bytes. What is there stays. */
    void limit(long bytes);

    /**
     * An empty graph. {@code sample} gives its codes their center and scale and places its start point.
     *
     * @param codeBits bits per dimension of the codes: 32 or 16 (the vector itself, as float32 or float16), 8, 4, 2, or 1
     * @param rows     how many will be inserted: a {@link NoRoomException} at once when the limit leaves no room for them
     */
    NativeVectorGraph create(Distance distance, int degree, int maxDegree, int buildBeam, float alpha, int codeBits, float[][] sample,
        long rows);

    /** The graph {@link NativeVectorGraph#save} wrote. Throws when the file is damaged or was written with another tag. */
    Saved load(Path file, Distance distance, int dimensions, String tag);
  }

  /** A loaded graph and what was saved beside it. */
  record Saved(NativeVectorGraph graph, byte[] payload) {
  }

  /** The live rows, and those of them that no path from the start point reaches. */
  record Walk(long live, long unreached) {
  }

  /** There is no memory for more of the graph. What it holds stays good. */
  final class NoRoomException extends RuntimeException {
    public NoRoomException(final String message) {
      super(message);
    }
  }

  /** Nothing when the id is there already. */
  void insert(long id, float[] vector);

  /** Nothing when the id is not there. */
  void delete(long id);

  /** At most {@code k} ids, nearest first by the graph's own distances. */
  default long[] search(final float[] query, final int k, final int effort) {
    return search(query, k, effort, null);
  }

  /**
   * As above. {@code distances} is null, or has room for {@code k}: it gets the distance of each returned id by the graph's codes, on the
   * scale of the index's distances (squared Euclidean, {@code 1 - cosine}, {@code -(1 + dot) / 2}).
   */
  long[] search(float[] query, int k, int effort, float[] distances);

  /** The nearest of the rows {@code among} by the graph's own distances, every one compared: at most {@code k} ids, nearest first. */
  default long[] nearestAmong(final float[] query, final long[] among, final int k) {
    return nearestAmong(query, among, k, null);
  }

  /** As above, with {@code distances} as in {@link #search(float[], int, int, float[])}. */
  long[] nearestAmong(float[] query, long[] among, int k, float[] distances);

  /** Gives rows new ids, all at once; an old id that is not there is left out. */
  void remap(long[] oldIds, long[] newIds);

  Walk walk();

  /** Gives the rows that no search can reach a link; returns how many links that took. */
  long relink();

  /** The live rows. */
  long size();

  /** Writes the graph, {@code tag}, and {@code payload} to {@code file}, which is replaced at once or not at all. */
  void save(Path file, String tag, byte[] payload);

  /**
   * A save that runs while the graph is written to: it writes {@code tag}, {@code payload}, and the rows of an id up to {@code highestId}
   * to {@code file}, which the caller renames into place. The file holds no single moment: the caller brings a graph loaded from it up to
   * date from its own records.
   */
  Save saveBeside(Path file, String tag, byte[] payload, long highestId);

  interface Save {
    /** Writes and syncs the file; throws when it fails or was stopped, and leaves no file then. */
    void run();

    /** Makes {@link #run} give up soon, or at once when it starts later. */
    void stop();
  }

  /** Bytes outside the heap held for the rows. */
  long nativeBytes();

  @Override
  void close();
}
