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

import com.arcadedb.query.sql.executor.ResultSet;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The parallel scans of one statement of the {@code postgresql} language (fork issue #695). The rows of a table are read through
 * iterators, which are not closed: a scan that a {@code LIMIT}, an {@code EXISTS}, or an error leaves in part read is ended here,
 * when the statement is over. An answer is complete by then, so nothing reads a scan after it. One statement is one thread:
 * nothing here is synchronized.
 */
public final class TableScans implements AutoCloseable {
  /** Counts every scan that starts, for the engine. */
  private final AtomicLong      started;
  private       List<ResultSet> open;

  public TableScans(final AtomicLong started) {
    this.started = started;
  }

  ResultSet add(final ResultSet rows) {
    if (open == null)
      open = new ArrayList<>();
    open.add(rows);
    started.incrementAndGet();
    return rows;
  }

  @Override
  public void close() {
    if (open != null) {
      open.forEach(ResultSet::close);
      open = null;
    }
  }
}
