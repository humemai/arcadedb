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
import com.arcadedb.query.sql.executor.Result;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A cursor of {@code DECLARE} (fork issue #392): the rows of its query as they were when it was declared, which is the snapshot that
 * PostgreSQL gives a cursor, and the position in them. The position {@code at} is the number of the row the cursor is on, 1 to the
 * number of rows; 0 is before the first and one past the last is after the last. {@code FETCH} and {@code MOVE} move it as
 * {@code DoPortalRunFetch} of PostgreSQL does.
 */
final class Cursor {
  private final String                             name;
  private final List<PostgreSQLResultSet.Column>   columns;
  private final List<Object[]>                     rows;
  private final boolean                            noScroll;
  private int                                      at;

  /** What a {@code FETCH} found: the rows it returns, and in a {@code MOVE} how many it passed. */
  record Moved(List<Object[]> rows) {
  }

  Cursor(final String name, final List<PostgreSQLResultSet.Column> columns, final List<Object[]> rows, final boolean noScroll) {
    this.name = name;
    this.columns = columns;
    this.rows = rows;
    this.noScroll = noScroll;
  }

  String name() {
    return name;
  }

  List<PostgreSQLResultSet.Column> columns() {
    return columns;
  }

  static Cursor of(final String name, final PostgreSQLResultSet answer, final boolean noScroll) {
    final List<String> keys = PostgreSQLResultSet.uniqueKeys(answer.columns());
    final List<Object[]> rows = new ArrayList<>();
    while (answer.hasNext()) {
      final Result row = answer.next();
      final Object[] values = new Object[keys.size()];
      for (int i = 0; i < values.length; i++)
        values[i] = row.getProperty(keys.get(i));
      rows.add(values);
    }
    return new Cursor(name, answer.columns(), rows, noScroll);
  }

  /** Moves the cursor as the statement says, and returns the rows that it passes in the order it passes them. */
  Moved move(final FetchStatement fetch) {
    final long count = fetch.count();
    return switch (fetch.direction()) {
      case NEXT -> forward(1);
      case PRIOR -> backward(1);
      case FIRST -> absolute(1);
      case LAST -> absolute(-1);
      case ABSOLUTE -> absolute(count);
      case RELATIVE -> {
        if (count > 0) {
          forward(count - 1);
          yield forward(1);
        } else if (count < 0) {
          backward(-count - 1);
          yield backward(1);
        }
        yield forward(0);
      }
      case FORWARD -> forward(count);
      case BACKWARD -> backward(count);
    };
  }

  private Moved absolute(final long count) {
    if (count > 0) {
      // as PostgreSQL does: a target in the first half of the rows before the cursor is reached from the start, any other from
      // where the cursor is, so a cursor that cannot scroll back can still go forward to it
      final long done = Math.min(at, rows.size());
      if (count - 1 <= done / 2) {
        rewind();
        forward(count - 1);
      } else if (count <= at)
        backward(at - count + 1);
      else if (count > at + 1)
        forward(count - at - 1);
      return forward(1);
    }
    if (count < 0) {
      // advance to the end, back up -count - 1 rows, return the prior row
      forward(FetchStatement.ALL);
      backward(-count - 1);
      return backward(1);
    }
    rewind();
    return new Moved(List.of());
  }

  /** The rows after the current one, up to {@code count}; none moves nothing and answers the current row. */
  private Moved forward(final long count) {
    if (count <= 0)
      return new Moved(current());
    final List<Object[]> found = new ArrayList<>();
    while (found.size() < count && at < rows.size()) {
      at++;
      found.add(rows.get(at - 1));
    }
    // a fetch that wanted more than there was ends after the last row
    if (found.size() < count)
      at = rows.size() + 1;
    return new Moved(found);
  }

  /** The rows before the current one, nearest first, up to {@code count}. */
  private Moved backward(final long count) {
    requireScroll();
    if (count <= 0)
      return new Moved(current());
    final List<Object[]> found = new ArrayList<>();
    int row = Math.min(at, rows.size() + 1);
    while (found.size() < count && row > 1) {
      row--;
      found.add(rows.get(row - 1));
    }
    // a fetch that wanted more than there was ends before the first row
    at = found.size() < count ? 0 : row;
    return new Moved(found);
  }

  private List<Object[]> current() {
    return at >= 1 && at <= rows.size() ? Collections.singletonList(rows.get(at - 1)) : List.of();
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
