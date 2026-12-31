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

import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;

import java.util.Collections;
import java.util.Iterator;

/**
 * The files of one split of rows by the hash of a key (fork issue #699), for the steps other than the join: a row goes to the
 * file of its key, so the rows of one key are in one file, in the order they were written.
 */
public final class SplitFiles {
  /** The files of one split. */
  public static final int COUNT = JoinSource.PARTITIONS;

  /** The most times the rows of one file are split again. */
  public static final int MAX_SPLITS = JoinSource.MAX_SPLITS;

  private final TemporaryFiles files;
  private final BuildMemory    memory;
  private final int            splits;
  private final int            bufferSize;
  private final boolean        kept;
  private final RowFile[]      parts = new RowFile[COUNT];

  /**
   * @param memory what refuses a row that no file can keep; its cap bounds the buffers of the files
   * @param splits how often the rows have been split before
   */
  public SplitFiles(final TemporaryFiles files, final BuildMemory memory, final int splits) {
    this(files, memory, splits, false);
  }

  /** @param kept as for {@link TemporaryFiles#create(boolean)} */
  public SplitFiles(final TemporaryFiles files, final BuildMemory memory, final int splits, final boolean kept) {
    this.kept = kept;
    this.files = files;
    this.memory = memory;
    this.splits = splits;
    this.bufferSize = JoinSource.bufferSize(memory.cap());
  }

  /** The bytes that reading one of the files keeps in memory. */
  public int bufferSize() {
    return bufferSize;
  }

  /** The number of the file of a key. */
  public int fileOf(final Object key) {
    return fileOf(key, splits);
  }

  /** The number of the file of a key in rows that were split {@code splits} times before. */
  public static int fileOf(final Object key, final int splits) {
    return JoinSource.partitionOf(key, splits);
  }

  /** @throws PostgreSQLEvaluationException {@code 53200} for a row a file cannot keep */
  public void write(final Object key, final Object[] row) {
    if (!tryWrite(key, row))
      memory.refuse();
  }

  /** As {@link #write}, but answers {@code false} for a row a file cannot keep. */
  public boolean tryWrite(final Object key, final Object[] row) {
    final int number = fileOf(key);
    if (parts[number] == null)
      parts[number] = new RowFile(files, bufferSize, kept);
    return parts[number].write(row);
  }

  /** Gives the buffers back: no row is written after this. */
  public void finish() {
    for (final RowFile part : parts)
      if (part != null)
        part.finish();
  }

  /** As {@link TemporaryFiles.TemporaryFile#unkeep()}, for each file. */
  public void unkeep() {
    for (final RowFile part : parts)
      if (part != null)
        part.unkeep();
  }

  /** Whether a row was written to the file. */
  public boolean has(final int number) {
    return parts[number] != null;
  }

  /** Deletes a file that nothing reads. */
  public void discard(final int number) {
    if (parts[number] != null)
      parts[number].close();
  }

  /** The rows of a file, once; the file is deleted when the last one is read. */
  public Iterator<Object[]> read(final int number) {
    return parts[number] == null ? Collections.emptyIterator() : parts[number].read();
  }

  /**
   * The rows of a file, as often as needed: the file stays until {@link #discard} or {@link #read}. After {@link #finish}, several threads
   * can read different files.
   */
  public Iterator<Object[]> readAgain(final int number) {
    return parts[number] == null ? Collections.emptyIterator() : StatementGuard.over(parts[number].read(false));
  }
}
