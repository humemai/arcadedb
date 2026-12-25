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
package com.arcadedb.query.postgresql.plan;

import java.util.function.Supplier;

/**
 * The index lookup that a table is read by instead of what its plan says, when the values of a subquery turn out to be few (fork issue
 * #856): {@code id IN (SELECT ...)}. They are known only after the subquery has run, so the choice is made when the table is read, once
 * for all its reads. The subquery keeps its rows, and the condition of the statement, which stays on top, takes the same ones.
 */
final class LaterLookup {
  private final Supplier<TableSource> choice;
  private final String                line;
  private boolean                     made;
  private TableSource                 lookup;

  /**
   * @param choice runs the subquery and gives the lookup, {@code null} when the table is read as its plan says
   * @param line   what the plan says about it, after what the table is read by else
   */
  LaterLookup(final Supplier<TableSource> choice, final String line) {
    this.choice = choice;
    this.line = line;
  }

  /** The lookup, {@code null} for none. */
  synchronized TableSource get() {
    if (!made) {
      try {
        lookup = choice.get();
      } catch (final RuntimeException e) {
        RowsAhead.rethrowWhenStopped(e);
        // the condition raises it, if a row comes to it
        lookup = null;
      }
      made = true;
    }
    return lookup;
  }

  /** The rows of the subquery are dropped, to be computed again. */
  synchronized void forget() {
    made = false;
    lookup = null;
  }

  String line() {
    return line;
  }
}
