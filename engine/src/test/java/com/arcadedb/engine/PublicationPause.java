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
package com.arcadedb.engine;

/** Gives the tests of other packages the seam of {@link PageManager} that holds a commit half published. */
public final class PublicationPause {
  private PublicationPause() {
  }

  /**
   * Runs {@code midway} on the thread of every commit once the first half of its pages is in the read cache and before the
   * second half is, until {@link #clear()}.
   */
  public static void midway(final Runnable midway) {
    PageManager.publishPagesHookForTesting = midway;
  }

  public static void clear() {
    PageManager.publishPagesHookForTesting = null;
  }
}
