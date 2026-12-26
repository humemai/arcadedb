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
package com.arcadedb.index.vector;

import io.github.jbellis.jvector.graph.ImmutableGraphIndex;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * What the measuring program reads of an LSM_VECTOR index without touching its files: {@link LSMVectorIndex#getStats()} reads the graph's
 * manifest on every call, too much for something asked every few milliseconds. Private members are read by reflection, so that the engine
 * carries nothing for the measuring.
 */
public final class VectorIndexSizes {
  private final LSMVectorIndex         index;
  private final VectorRebuildScheduler scheduler;
  private final VectorSearchCaches     caches;
  private final Field                  rebuilding;
  private final Field                  unmerged;

  public VectorIndexSizes(final LSMVectorIndex index) {
    this.index = index;
    try {
      scheduler = (VectorRebuildScheduler) field(LSMVectorIndex.class, "rebuildScheduler").get(index);
      caches = (VectorSearchCaches) field(LSMVectorIndex.class, "searchCaches").get(index);
      rebuilding = field(VectorRebuildScheduler.class, "asyncRebuildInProgress");
      unmerged = field(LSMVectorIndex.class, "mutationsSinceSerialize");
    } catch (final ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Field field(final Class<?> type, final String name) throws NoSuchFieldException {
    final Field field = type.getDeclaredField(name);
    field.setAccessible(true);
    return field;
  }

  /** Graph builds of this session, the first one included. */
  public long rebuilds() {
    return index.metrics.getGraphRebuildCount();
  }

  public boolean rebuilding() {
    try {
      return rebuilding.getBoolean(scheduler);
    } catch (final IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Whether the graph is there and holds every row. DiskANN3's does from the moment it is there; JVector's waits for a rebuild. */
  public boolean complete() {
    if (index.nativeGraph() != null || !index.isWarm())
      return index.isWarm();
    try {
      return !rebuilding() && ((AtomicInteger) unmerged.get(index)).get() == 0;
    } catch (final IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  public long preFilterSearches() {
    return index.metrics.getPreFilterSearches();
  }

  /** What JVector says its resident graph takes, or -1 without one. A graph read from its file (inline vectors) is small here. */
  public long jvectorGraphBytes() {
    final ImmutableGraphIndex graph = index.getGraphIndex();
    return graph == null ? -1 : graph.ramBytesUsed();
  }

  public String jvectorGraphKind() {
    final ImmutableGraphIndex graph = index.getGraphIndex();
    return graph == null ? "none" : graph.getClass().getSimpleName();
  }

  /** The heap of the vectors kept for scoring: float values, also for an INT8 index, which keeps its 8-bit values as floats. */
  public long vectorCacheBytes() {
    try {
      final FlatVectorCache cache = (FlatVectorCache) field(VectorSearchCaches.class, "searchVectorCache").get(caches);
      return cache == null ? 0 : cache.allocatedBytes() + 8L * cache.capacity();
    } catch (final ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The heap of a BINARY index's one-bit codes. */
  public long binaryCodeBytes() {
    final BinaryCodeCache codes = caches.binaryCodesHeld();
    return codes == null ? 0 : codes.capacity() * BinaryCodeCache.bytesPerCode(index.getMetadata().dimensions);
  }
}
