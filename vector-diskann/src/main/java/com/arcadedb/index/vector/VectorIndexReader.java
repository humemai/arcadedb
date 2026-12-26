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
 * What the measuring program and the tests read of an LSM_VECTOR index. It lives in the engine's package because these members are
 * package-private.
 */
public final class VectorIndexReader {
  private final LSMVectorIndex index;

  public VectorIndexReader(final LSMVectorIndex index) {
    this.index = index;
  }

  /** Whether the index asked for another graph and has it, rather than JVector. */
  public boolean usesNativeGraph() {
    return index.nativeGraph() != null;
  }

  /** The live rows of the native graph and those no path reaches; null without a built one. */
  public NativeVectorGraph.Walk nativeWalk() {
    return index.nativeGraph() == null ? null : index.nativeGraph().walk();
  }

  /** Rows of the current JVector graph that no path from its entry reaches, or -1 without a graph. */
  public int jvectorUnreachable() {
    return index.getGraphIndex() == null ? -1 : index.findUnreachableOrdinals(index.getGraphIndex()).length;
  }

  /** Rows of the delta buffer. */
  public int deltaRows() {
    return Math.toIntExact(index.getStats().get("deltaVectorsCount"));
  }

  /** As if no provider had been looked for yet, so that a test can take the library away. */
  public static void forgetNativeProviderForTest() {
    NativeGraphPath.forgetProviderForTest();
  }
}
