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

import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The parallel scans of one statement of the {@code postgresql} language (fork issue #695). The rows of a table are read through
 * iterators, which are not closed: a scan that a {@code LIMIT}, an {@code EXISTS}, or an error leaves in part read is ended when
 * the query that opened it has its answer, or at the latest when the statement is over. One statement is one thread: nothing here
 * is synchronized.
 */
public final class TableScans implements AutoCloseable {
  /** Counts every scan that starts, for the engine. */
  private final AtomicLong      started;
  /** Counts those whose workers grouped the rows. */
  private final AtomicLong      grouped;
  private       List<Scan>      open;

  public TableScans(final AtomicLong started) {
    this(started, new AtomicLong());
  }

  public TableScans(final AtomicLong started, final AtomicLong grouped) {
    this.started = started;
    this.grouped = grouped;
  }

  Scan add(final ResultSet rows) {
    if (open == null)
      open = new ArrayList<>();
    final Scan scan = new Scan(rows);
    open.add(scan);
    started.incrementAndGet();
    return scan;
  }

  /** A scan whose workers grouped the rows, and are done. */
  void addGrouped() {
    started.incrementAndGet();
    grouped.incrementAndGet();
  }

  /** A point to {@link #releaseSince(int)} from. */
  int mark() {
    return open == null ? 0 : open.size();
  }

  /**
   * Ends the scans that began since {@code mark}: those of a query that has its answer. Its workers would otherwise wait, with the
   * rows they read ahead, until the whole statement is over.
   */
  void releaseSince(final int mark) {
    if (open != null)
      while (open.size() > mark)
        open.removeLast().close();
  }

  @Override
  public void close() {
    releaseSince(0);
  }

  /** One scan. Reading it after it was ended before its last row is an error of the planner, never an answer with fewer rows. */
  static final class Scan {
    private final ResultSet rows;
    private       boolean   complete;
    private       boolean   closed;

    private Scan(final ResultSet rows) {
      this.rows = rows;
    }

    boolean hasNext() {
      if (complete)
        return false;
      if (closed)
        throw new IllegalStateException("A parallel scan is read after the query that opened it was over");
      return rows.hasNext();
    }

    Result next() {
      return rows.next();
    }

    /** The last row was read. */
    void complete() {
      complete = true;
      close();
    }

    private void close() {
      if (!closed) {
        closed = true;
        rows.close();
      }
    }
  }
}
