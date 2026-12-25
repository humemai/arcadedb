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

import com.arcadedb.database.RID;

/**
 * Read access to what an LSM_VECTOR index holds, for a graph that is not inside the index yet (prototype). It lives in the engine's package
 * because these members are package-private; the engine itself is unchanged.
 */
public final class VectorIndexReader {
  private final LSMVectorIndex index;

  public VectorIndexReader(final LSMVectorIndex index) {
    this.index = index;
  }

  public LSMVectorIndex index() {
    return index;
  }

  /** The ids of the live vectors, ascending. */
  public int[] liveIds() {
    return index.vectorIndex().getAllVectorIds().toArray();
  }

  /** Null when the id is not live. */
  public RID rid(final int id) {
    return index.vectorIndex().getRid(id);
  }

  /** The stored vector of an id, null when it is not live or cannot be scored. */
  public float[] vector(final int id) {
    return index.readPersistedVectorArray(id);
  }

  /** Rows of the current JVector graph that no path from its entry reaches, or -1 without a graph. */
  public int jvectorUnreachable() {
    return index.getGraphIndex() == null ? -1 : index.findUnreachableOrdinals(index.getGraphIndex()).length;
  }
}
