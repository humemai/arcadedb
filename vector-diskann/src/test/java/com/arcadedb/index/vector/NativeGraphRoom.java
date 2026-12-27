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
}
