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
package com.arcadedb.query.postgresql.eval;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.log.LogManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * The temporary files of one statement of the {@code postgresql} language (fork issue #699): what a step that does not fit its
 * memory cap writes rows to. A file is in the directory of the database and is opened with "delete on close", which on Linux and
 * macOS removes its name at once, so a crash leaves nothing either. All the bytes the statement writes count against
 * {@code arcadedb.postgresql.temporaryFileLimit}, also those of a file that is closed again. {@link #close()} closes what is
 * still open, but for the file of an answer that is read after the statement ({@link TemporaryFile#outliveStatement}). A statement
 * that never writes opens nothing.
 *
 * <p>One thread at a time uses it, the one of the statement. While that waits for its workers, or works as one of them, they open, write
 * and close files at the same time: only that is synchronized, and each of them has files of its own.
 */
public final class TemporaryFiles implements AutoCloseable {
  /** The extension of the files, which no component of the engine has. */
  public static final String EXTENSION = ".spill";

  private final Database      database;
  /** The files that are open, in the order they were opened; {@code null} until the first one. */
  private List<TemporaryFile> open;
  private int                 mostOpen;
  private long                opened;
  private long                written;
  private long                storedCap;
  /** Whether the directory of the database can be written, {@code null} until it is asked. */
  private Boolean             writable;
  /** The most that {@link #written} may reach while an {@link #optional} step runs, besides the limit. */
  private long                ceiling       = Long.MAX_VALUE;
  private boolean             inOptional;
  /** What the {@link #optional} steps of the statement may still write together, -1 before the first one. */
  private long                optionalShare = -1;
  private long                optionalWritten;

  public TemporaryFiles(final Database database) {
    this.database = database;
  }

  /**
   * Whether the statement may write at all: the limit is not zero, the data of the database is not encrypted, and its directory can
   * be written, which it cannot be for a database on a read-only file system.
   */
  public boolean enabled() {
    if (limitMb() == 0 || ((DatabaseInternal) database).getDataEncryption() != null)
      return false;
    if (writable == null)
      writable = Files.isWritable(Path.of(database.getDatabasePath()));
    return writable;
  }

  private long limitMb() {
    return database.getConfiguration().getValueAsLong(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT);
  }

  /** A new empty file, which a {@link #releaseSince(long)} closes. */
  public TemporaryFile create() {
    return create(false);
  }

  /** @param kept whether only its owner, or the end of the statement, closes the file */
  public TemporaryFile create(final boolean kept) {
    final Path path = Path.of(database.getDatabasePath(), "postgresql-" + UUID.randomUUID() + EXTENSION);
    final FileChannel channel;
    try {
      channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE,
          StandardOpenOption.DELETE_ON_CLOSE);
    } catch (final IOException e) {
      throw failure(e, path, 0);
    }
    synchronized (this) {
      if (open == null)
        open = new ArrayList<>();
      final TemporaryFile file = new TemporaryFile(path, channel, opened++, kept);
      open.add(file);
      mostOpen = Math.max(mostOpen, open.size());
      return file;
    }
  }

  /** A point to {@link #releaseSince(long)} from. */
  public long mark() {
    return opened;
  }

  /**
   * Closes the files opened since {@code mark} that are still open: those of a query that has its answer, also of a join that it
   * stopped reading early (a {@code LIMIT}). The kept files stay: the rows of a derived table, a {@code WITH} query, or a set
   * operation are written while the query that gives them runs, and are read after it.
   */
  public void releaseSince(final long mark) {
    if (open != null)
      for (int i = open.size() - 1; i >= 0 && open.get(i).number >= mark; i--)
        if (!open.get(i).kept)
          open.get(i).close();
  }

  /**
   * A derived table, a {@code WITH} query, or a set operation with this memory cap wrote rows to files: from then on an answer
   * can be larger than what the cap let through before, so what keeps one in memory must limit it.
   */
  public void rowsWritten(final long capBytes) {
    storedCap = capBytes;
  }

  /** The cap given to {@link #rowsWritten(long)}, 0 when nothing was. */
  public long capOfWrittenRows() {
    return storedCap;
  }

  /** The bytes that the statement may still write before it is over the limit, {@link Long#MAX_VALUE} with no limit. */
  private long remaining() {
    final long limit = limitMb();
    return limit < 0 || limit > Long.MAX_VALUE / (1024 * 1024) ? Long.MAX_VALUE : Math.max(0, limit * 1024 * 1024 - written);
  }

  /** Counts bytes that are about to be written against the limit. */
  private synchronized void count(final int length) {
    final long limit = limitMb();
    // in MiB, as the limit in bytes can be more than a long holds; a negative limit is none, as for PostgreSQL's temp_file_limit
    if (limit >= 0 && (written + length - 1) / (1024 * 1024) >= limit)
      throw new PostgreSQLEvaluationException("53400", "temporary file limit exceeded: the statement wrote more than " + limit
          + " MiB to temporary files. Hint: raise arcadedb.postgresql.temporaryFileLimit (MiB), or narrow the query so that "
          + "less of it has to be written");
    if (written + length > ceiling)
      throw new PostgreSQLEvaluationException("53400", "temporary file limit exceeded: a step that can do without temporary files "
          + "may write only a part of arcadedb.postgresql.temporaryFileLimit");
    written += length;
  }

  /**
   * Runs a step that the statement can do without. All such steps of a statement share half of what was left of the limit when the
   * first one began, so that the steps that need their files find the other half. Over it, the step fails with SQLSTATE 53400.
   */
  public void optional(final Runnable step) {
    if (inOptional) {
      step.run();
      return;
    }
    if (optionalShare < 0) {
      final long remaining = remaining();
      optionalShare = remaining == Long.MAX_VALUE ? remaining : remaining / 2;
    }
    final long before = written;
    inOptional = true;
    ceiling = optionalShare == Long.MAX_VALUE ? Long.MAX_VALUE : written + optionalShare;
    try {
      step.run();
    } finally {
      ceiling = Long.MAX_VALUE;
      inOptional = false;
      final long took = written - before;
      optionalWritten += took;
      if (optionalShare != Long.MAX_VALUE)
        optionalShare -= took;
    }
  }

  /** Whether a step wrote to a file, without the {@link #optional} ones that are over: they change nothing for the steps after them. */
  public boolean wroteWhatItNeeds() {
    return written > optionalWritten;
  }

  /** The files that are open. */
  public synchronized int openFiles() {
    return open == null ? 0 : open.size();
  }

  /** The most files that were open at one time. */
  public int mostOpenFiles() {
    return mostOpen;
  }

  /** The bytes the statement has written so far. */
  public synchronized long written() {
    return written;
  }

  /**
   * Work that was given up does not count against the limit: the statement does it again another way. Its files are closed.
   *
   * @param before {@link #written()} before that work, while which nothing else wrote
   */
  public void forgetWrittenSince(final long before) {
    written = before;
  }

  @Override
  public void close() {
    while (open != null && !open.isEmpty())
      open.getLast().close();
  }

  private static PostgreSQLEvaluationException failure(final IOException e, final Path path, final int needed) {
    if (isDiskFull(e, path, needed))
      return new PostgreSQLEvaluationException("53100", "could not write a temporary file: no space left on device. Hint: free "
          + "space on the disk of the database, or narrow the query", e);
    // the path of the database is for the log of the server, not for a client; a cancel closes the file, which is no fault of it
    LogManager.instance().log(TemporaryFiles.class, e instanceof AsynchronousCloseException ? Level.FINE : Level.WARNING,
        "Cannot use the temporary file %s", e, path);
    return new PostgreSQLEvaluationException("58030", "could not use a temporary file in the directory of the database. Hint: the "
        + "log of the server has the cause", e);
  }

  /** Java has no error number: the text of the system, or a store with less room than the write needs. */
  private static boolean isDiskFull(final IOException e, final Path path, final int needed) {
    final String message = e.getMessage();
    if (message != null && message.contains("No space left on device"))
      return true;
    try {
      return needed > 0 && Files.getFileStore(path.getParent()).getUsableSpace() < needed;
    } catch (final IOException unknown) {
      return false;
    }
  }

  /** One file: bytes are appended to it and read back from any position. */
  public final class TemporaryFile implements AutoCloseable {
    private final Path        path;
    private final FileChannel channel;
    private final long        number;
    private boolean           kept;
    private boolean           outlives;
    private long              size;

    private TemporaryFile(final Path path, final FileChannel channel, final long number, final boolean kept) {
      this.kept = kept;
      this.path = path;
      this.channel = channel;
      this.number = number;
    }

    public long size() {
      return size;
    }

    /** From now on a {@link #releaseSince(long)} closes the file, as one made with {@code create(false)}. */
    public void unkeep() {
      kept = false;
    }

    /** The file is no longer one of the statement: only its owner closes it, with {@link #close()}. */
    public void outliveStatement() {
      synchronized (TemporaryFiles.this) {
        outlives |= open.remove(this);
      }
    }

    public void append(final byte[] bytes, final int offset, final int length) {
      count(length);
      final ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, length);
      try {
        while (buffer.hasRemaining())
          size += channel.write(buffer, size);
      } catch (final IOException e) {
        synchronized (TemporaryFiles.this) {
          written -= length;
        }
        throw failure(e, path, length);
      }
    }

    /** Reads up to {@code length} bytes at {@code position}, and answers how many, or -1 at the end of the file. */
    public int read(final long position, final byte[] bytes, final int offset, final int length) {
      try {
        return channel.read(ByteBuffer.wrap(bytes, offset, length), position);
      } catch (final IOException e) {
        throw failure(e, path, 0);
      }
    }

    @Override
    public void close() {
      final boolean wasOpen;
      synchronized (TemporaryFiles.this) {
        wasOpen = open.remove(this) || outlives;
        outlives = false;
      }
      if (wasOpen)
        try {
          channel.close();
        } catch (final IOException e) {
          // the name is already gone or goes with the process: a failed close must not replace the answer or the error
          LogManager.instance().log(this, Level.WARNING, "Cannot close the temporary file %s", e, path);
        }
    }
  }
}
