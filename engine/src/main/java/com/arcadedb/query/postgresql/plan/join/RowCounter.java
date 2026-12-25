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
package com.arcadedb.query.postgresql.plan.join;

/**
 * Counts the rows that a statement makes of its records and, for a step that asks, the pairs of rows that a join tries (fork issue
 * #717). Work that is only worth doing while it is small sets a limit, and is stopped the moment it goes over, also in the middle
 * of a join that gives no row. Not thread safe.
 */
public final class RowCounter {
  /** Thrown by {@link #add()} past the limit: the work is given up, the statement goes on another way. Never reaches a client. */
  public static final class OverLimit extends RuntimeException {
    private OverLimit() {
      super("over the limit of rows", null, false, false);
    }
  }

  private long rows;
  private long limit = Long.MAX_VALUE;

  public void add() {
    if (++rows > limit)
      throw new OverLimit();
  }

  public long rows() {
    return rows;
  }

  /** Lets {@code more} rows be counted from here on, until {@link #unlimited()}. */
  public void limit(final long more) {
    limit = rows + more;
  }

  public boolean isLimited() {
    return limit != Long.MAX_VALUE;
  }

  /** Whether {@code more} rows can be counted without going over the limit. */
  public boolean leaves(final long more) {
    return more <= limit - rows;
  }

  public void add(final long more) {
    rows += more;
  }

  public void unlimited() {
    limit = Long.MAX_VALUE;
  }
}
