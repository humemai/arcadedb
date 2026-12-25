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

import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * The rows of a derived table, a {@code WITH} query, an input of a set operation or of a window (fork issue #699), or the answer
 * of a statement (fork issue #698): added one at a time, kept in memory while they fit its cap and all in one temporary file from
 * then on, and read from the first one as often as needed, also by two readers at once. Add all rows, {@link #finish()}, then
 * read. With a memory that is {@link BuildMemory#goingOn}, all rows are in memory again when one comes that no file can keep.
 */
public final class RowStore implements AutoCloseable {
  private final TemporaryFiles files;
  private final BuildMemory    memory;
  private final boolean        kept;
  private final RowSize        rowSize;
  /** The rows while they fit, {@code null} once they are in the file. */
  private List<Object[]>       rows = new ArrayList<>();
  private RowFile              file;
  private long                 size;
  private boolean              overMemory;

  /** @param files where to write, {@code null} for nowhere */
  public RowStore(final TemporaryFiles files, final BuildMemory memory) {
    this(files, memory, true);
  }

  /** @param size how the memory of the rows is counted */
  public RowStore(final TemporaryFiles files, final BuildMemory memory, final RowSize size) {
    this(files, memory, true, size);
  }

  /** @param kept as for {@link TemporaryFiles#create(boolean)} */
  public RowStore(final TemporaryFiles files, final BuildMemory memory, final boolean kept) {
    this(files, memory, kept, RowSize.ANY);
  }

  private RowStore(final TemporaryFiles files, final BuildMemory memory, final boolean kept, final RowSize size) {
    this.rowSize = size;
    this.kept = kept;
    this.files = files;
    this.memory = memory;
  }

  /** @throws PostgreSQLEvaluationException {@code 53200} for a row that neither the memory nor a file can keep */
  public void add(final Object[] row) {
    size++;
    if (file == null) {
      if (memory.tryChargeBytes(rowSize.of(row))) {
        rows.add(row);
        return;
      }
      if (files == null || !files.enabled() || !writeHeld()) {
        memory.refuse();
        overMemory = true;
        rows.add(row);
        return;
      }
    }
    if (!file.write(row)) {
      memory.refuse();
      overMemory = true;
      rows = new ArrayList<>();
      file.read().forEachRemaining(rows::add);
      file = null;
      rows.add(row);
    }
  }

  /** Moves the rows from the memory to a file, or answers {@code false} and leaves them when one of them cannot be written. */
  private boolean writeHeld() {
    // set while it is written, so that close() closes it when the limit of the files ends that
    file = new RowFile(files, JoinSource.bufferSize(memory.cap()), kept);
    for (final Object[] held : rows)
      if (!file.write(held)) {
        file.close();
        file = null;
        return false;
      }
    files.rowsWritten(memory.cap());
    rows = null;
    return true;
  }

  public void finish() {
    if (file != null)
      file.finish();
  }

  /** The number of rows. */
  public long size() {
    return size;
  }

  /** Whether the rows are over the cap of the memory and in memory all the same, as no file could keep them. */
  public boolean overMemory() {
    return overMemory;
  }

  /** The end of the statement leaves the file open: from now on only {@link #close()} closes it. */
  public void outliveStatement() {
    if (file != null)
      file.outliveStatement();
  }

  /** The rows when they are in memory, {@code null} when they are in the file. */
  public List<Object[]> inMemory() {
    return rows;
  }

  public Iterator<Object[]> read() {
    return file == null ? rows.iterator() : file.read(false);
  }

  /** Gives the file and the rows back: nothing is read after this. */
  @Override
  public void close() {
    if (file != null)
      file.close();
    rows = null;
  }
}
