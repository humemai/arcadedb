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

import com.arcadedb.exception.QueryTerminatedException;
import com.arcadedb.exception.TimeoutException;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowSize;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * Rows that a step reads before it needs them, so that a correlated subquery can read only the keys that they have (fork issues #762
 * and #768).
 *
 * @param all  every row there is, the first one included; {@code null} when there are more than were read
 * @param rest the rows after the first one, those that were read among them; each is free once it is handed on
 */
record RowsAhead(List<Object[]> all, Iterator<Object[]> rest) {

  /** What a key costs in the set of the keys, besides the row that it is of. */
  private static final int KEY_BYTES = 64;

  /**
   * Reads on until there is no row left, {@code most} rows are read, or {@code memory} is full. An error of a row that was read too
   * early is raised when that row is asked for, which a {@code LIMIT} may never do; a statement that is stopped ends here.
   *
   * @param size how the memory of the rows is counted
   */
  static RowsAhead read(final Object[] first, final Iterator<Object[]> input, final long most, final BuildMemory memory,
      final RowSize size) {
    final List<Object[]> rows = new ArrayList<>();
    rows.add(first);
    Object[] over = null;
    RuntimeException raised = null;
    try {
      while (over == null && input.hasNext()) {
        final Object[] row = input.next();
        if (rows.size() < most && memory.tryChargeBytes(size.of(row) + KEY_BYTES))
          rows.add(row);
        else
          over = row;
      }
    } catch (final RuntimeException e) {
      rethrowWhenStopped(e);
      raised = e;
    }
    if (over != null)
      rows.add(over);
    // apart from the list, which the subquery lets go of when it has the keys
    final Deque<Object[]> read = new ArrayDeque<>(rows.subList(1, rows.size()));
    final RuntimeException error = raised;
    return new RowsAhead(over == null && raised == null ? rows : null, new Iterator<>() {
      @Override
      public boolean hasNext() {
        if (!read.isEmpty())
          return true;
        if (error != null)
          throw error;
        return input.hasNext();
      }

      @Override
      public Object[] next() {
        return hasNext() && !read.isEmpty() ? read.poll() : input.next();
      }
    });
  }

  /** A statement that is stopped or out of time ends here. */
  static void rethrowWhenStopped(final RuntimeException e) {
    if (e instanceof TimeoutException || e instanceof QueryTerminatedException || Thread.currentThread().isInterrupted())
      throw e;
  }
}
