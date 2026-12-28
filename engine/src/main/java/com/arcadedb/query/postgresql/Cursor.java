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

package com.arcadedb.query.postgresql;

import com.arcadedb.query.postgresql.ast.FetchStatement;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.postgresql.plan.join.RowStore;

import java.util.List;
import java.util.function.Consumer;

/**
 * A cursor of {@code DECLARE} (fork issue #392): the rows of its query as they were when it was declared, which is the snapshot that
 * PostgreSQL gives a cursor, and the position in them. The position {@code at} is the number of the row the cursor is on, 1 to the
 * number of rows; 0 is before the first and one past the last is after the last. {@code FETCH} and {@code MOVE} move it as
 * {@code DoPortalRunFetch} of PostgreSQL does.
 *
 * <p>The rows stay where the answer of the query keeps them, in a temporary file when they are over the memory cap (fork issue
 * #698); the cursor holds the block it is in, and owns the file until {@link #close()}.
 */
final class Cursor implements AutoCloseable {
  private final PostgreSQLQueryEngine.Block session;
  private final String              name;
  private final List<PostgreSQLResultSet.Column> columns;
  /** {@code null} when the cursor is closed: it leads to the database, which a session that kept it would hold in memory. */
  private PostgreSQLResultSet       answer;
  private final long                size;
  private final boolean             noScroll;
  private long                      at;
  private RowStore.Block            block;

  /**
   * @param session the session that declared it
   * @param answer  the answer of the query, of which no row was taken
   */
  Cursor(final PostgreSQLQueryEngine.Block session, final String name, final PostgreSQLResultSet answer, final boolean noScroll) {
    this.session = session;
    this.name = name;
    this.columns = answer.columns();
    this.answer = answer;
    this.size = answer.countEntries();
    this.noScroll = noScroll;
  }

  PostgreSQLQueryEngine.Block session() {
    return session;
  }

  String name() {
    return name;
  }

  long position() {
    return at;
  }

  /** Takes a move back. */
  void moveBackTo(final long position) {
    at = position;
  }

  List<PostgreSQLResultSet.Column> columns() {
    return columns;
  }

  /** Gives the file back: the cursor is not used after this. */
  @Override
  public void close() {
    block = null;
    if (answer != null)
      answer.close();
    answer = null;
  }

  /**
   * Moves the cursor as the statement says, and gives {@code reader} the rows that it passes in the order it passes them.
   *
   * @param reader {@code null} for a {@code MOVE}, which reads no row
   *
   * @return the number of those rows
   */
  long move(final FetchStatement fetch, final Consumer<Object[]> reader) {
    final long count = fetch.count();
    return switch (fetch.direction()) {
      case NEXT -> forward(1, reader);
      case PRIOR -> backward(1, reader);
      case FIRST -> absolute(1, reader);
      case LAST -> absolute(-1, reader);
      case ABSOLUTE -> absolute(count, reader);
      case RELATIVE -> {
        if (count > 0) {
          forward(count - 1, null);
          yield forward(1, reader);
        } else if (count < 0) {
          backward(-count - 1, null);
          yield backward(1, reader);
        }
        yield forward(0, reader);
      }
      case FORWARD -> forward(count, reader);
      case BACKWARD -> backward(count, reader);
    };
  }

  private long absolute(final long count, final Consumer<Object[]> reader) {
    if (count > 0) {
      // as PostgreSQL does: a target in the first half of the rows before the cursor is reached from the start, any other from
      // where the cursor is, so a cursor that cannot scroll back can still go forward to it
      final long done = Math.min(at, size);
      if (count - 1 <= done / 2) {
        rewind();
        forward(count - 1, null);
      } else if (count <= at)
        backward(at - count + 1, null);
      else if (count > at + 1)
        forward(count - at - 1, null);
      return forward(1, reader);
    }
    if (count < 0) {
      // advance to the end, back up -count - 1 rows, return the prior row
      forward(FetchStatement.ALL, null);
      backward(-count - 1, null);
      return backward(1, reader);
    }
    rewind();
    return 0;
  }

  /** Passes the rows after the current one, up to {@code count}; none moves nothing and answers the current row. */
  private long forward(final long count, final Consumer<Object[]> reader) {
    if (count <= 0)
      return current(reader);
    final long from = Math.min(at, size);
    final long passed = Math.min(count, size - from);
    if (reader != null) {
      final StatementGuard guard = StatementGuard.current();
      for (long row = from + 1; row <= from + passed; row++) {
        guard.tick();
        reader.accept(row(row));
      }
    }
    // a fetch that wanted more than there was ends after the last row
    at = passed < count ? size + 1 : from + passed;
    return passed;
  }

  /** Passes the rows before the current one, nearest first, up to {@code count}. */
  private long backward(final long count, final Consumer<Object[]> reader) {
    requireScroll();
    if (count <= 0)
      return current(reader);
    final long from = Math.min(at, size + 1);
    final long passed = Math.min(count, Math.max(0, from - 1));
    if (reader != null) {
      final StatementGuard guard = StatementGuard.current();
      for (long row = from - 1; row >= from - passed; row--) {
        guard.tick();
        reader.accept(row(row));
      }
    }
    // a fetch that wanted more than there was ends before the first row
    at = passed < count ? 0 : from - passed;
    return passed;
  }

  private long current(final Consumer<Object[]> reader) {
    if (at < 1 || at > size)
      return 0;
    if (reader != null)
      reader.accept(row(at));
    return 1;
  }

  /** The row with this number, counted from 1. */
  private Object[] row(final long number) {
    final long index = number - 1;
    if (block == null || index < block.first() || index >= block.first() + block.rows().size())
      block = answer.block(index);
    return answer.asShown(block.rows().get((int) (index - block.first())));
  }

  private void rewind() {
    if (at == 0)
      return;
    requireScroll();
    at = 0;
  }

  private void requireScroll() {
    if (noScroll)
      throw PostgreSQLEvaluationException.withHint("55000", "cursor can only scan forward",
          "Declare it with SCROLL option to enable backward scan.");
  }
}
