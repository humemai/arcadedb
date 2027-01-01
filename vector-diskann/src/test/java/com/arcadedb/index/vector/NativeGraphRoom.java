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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

/** What the tests need of {@link NativeGraphPath} about its memory. */
public final class NativeGraphRoom {
  private NativeGraphRoom() {
  }

  /** Sets how long rows without memory wait until they are tried again, in nanoseconds; returns what it was. */
  public static long again(final long nanos) {
    final long before = NativeGraphPath.roomAgainNanos;
    NativeGraphPath.roomAgainNanos = nanos;
    return before;
  }

  public static long byDefault(final long memory, final long heap) {
    return NativeGraphPath.defaultLimit(memory, heap);
  }

  /** The graph that answers for {@code index}. */
  public static NativeVectorGraph graph(final LSMVectorIndex index) {
    return (NativeVectorGraph) field(index.nativeGraph(), "graph");
  }

  /** The ids a search of {@code index} ranks beside what its graph answers. */
  public static int[] noted(final LSMVectorIndex index) {
    try {
      final Method noted = NativeGraphPath.class.getDeclaredMethod("noted");
      noted.setAccessible(true);
      return (int[]) noted.invoke(index.nativeGraph());
    } catch (final ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /** Notes {@code id} as a row that the graph lacks. */
  @SuppressWarnings("unchecked")
  public static void unread(final LSMVectorIndex index, final int id) {
    ((Set<Integer>) field(index.nativeGraph(), "unread")).add(id);
  }

  /** Puts {@code next}, which lacks the rows of {@code unread}, in place of the graph, as a build does. */
  public static void publish(final LSMVectorIndex index, final NativeVectorGraph next, final Set<Integer> unread) {
    try {
      for (final Method method : NativeGraphPath.class.getDeclaredMethods())
        if (method.getName().equals("publish")) {
          method.setAccessible(true);
          method.invoke(index.nativeGraph(), next, 1L, unread, null, new double[0]);
          return;
        }
      throw new AssertionError("no publish");
    } catch (final ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  private static Object field(final NativeGraphPath path, final String name) {
    try {
      final Field field = NativeGraphPath.class.getDeclaredField(name);
      field.setAccessible(true);
      return field.get(path);
    } catch (final ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
