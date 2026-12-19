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

import com.arcadedb.query.facet.FacetResults;
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.query.sql.executor.ExecutionPlan;
import com.arcadedb.query.sql.executor.QueryStatistics;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultInternal;
import com.arcadedb.query.sql.executor.ResultSet;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The rows of a {@code postgresql} answer as the JSON of the HTTP endpoints writes them (fork issue #671). The engine holds
 * {@code infinity} and {@code -infinity} of {@code date}, {@code timestamp} and {@code timestamptz} as the extreme day or instant
 * it stores ({@link PgInfinity}), which the shared JSON serializer would write as a far-off number or date. PostgreSQL writes the
 * word, also inside an array or a row ({@code to_json(array['infinity'::date])} is {@code ["infinity"]}), so this wrapper hands the
 * serializer the word where a row, a list, an array or a map holds an infinity, and every other value as it is.
 * <p>
 * Only the HTTP handlers apply it, and only to the {@code postgresql} language: the PostgreSQL wire protocol and the embedded API read
 * the values themselves, and the other languages keep the serializer's own rendering. A row that is a record of the database is
 * not changed.
 */
public final class PostgreSQLJsonResultSet implements ResultSet {
  private final ResultSet delegate;

  private PostgreSQLJsonResultSet(final ResultSet delegate) {
    this.delegate = delegate;
  }

  /** The answer of {@code language} for the JSON of an HTTP answer: this wrapper for the {@code postgresql} language, else the answer itself. */
  public static ResultSet forJson(final String language, final ResultSet answer) {
    return answer != null && PostgreSQLQueryEngine.ENGINE_NAME.equalsIgnoreCase(language) ?
        new PostgreSQLJsonResultSet(answer) :
        answer;
  }

  @Override
  public boolean hasNext() {
    return delegate.hasNext();
  }

  @Override
  public Result next() {
    return row(delegate.next());
  }

  @Override
  public void close() {
    delegate.close();
  }

  @Override
  public Optional<ExecutionPlan> getExecutionPlan() {
    return delegate.getExecutionPlan();
  }

  @Override
  public Optional<QueryStatistics> getStatistics() {
    return delegate.getStatistics();
  }

  @Override
  public int getStatementLimit() {
    return delegate.getStatementLimit();
  }

  @Override
  public FacetResults getFacets() {
    return delegate.getFacets();
  }

  @Override
  public void reset() {
    delegate.reset();
  }

  private static Result row(final Result row) {
    if (row == null || row.isElement())
      return row;
    ResultInternal changed = null;
    for (final String name : row.getPropertyNames()) {
      final Object value = row.getProperty(name);
      final Object written = written(value);
      if (written != value && changed == null) {
        changed = new ResultInternal();
        for (final String earlier : row.getPropertyNames()) {
          if (earlier.equals(name))
            break;
          changed.setProperty(earlier, row.getProperty(earlier));
        }
      }
      if (changed != null)
        changed.setProperty(name, written);
    }
    return changed == null ? row : changed;
  }

  /** The value as the JSON writes it: the same object when it holds no infinity. */
  private static Object written(final Object value) {
    if (value instanceof LocalDate || value instanceof LocalDateTime || value instanceof OffsetDateTime) {
      final int sign = PgInfinity.sign(value);
      return sign == 0 ? value : PgInfinity.text(sign);
    }
    if (value instanceof ZonedDateTime zoned) {
      final int sign = PgInfinity.sign(zoned.toOffsetDateTime());
      return sign == 0 ? value : PgInfinity.text(sign);
    }
    if (value instanceof List<?> list) {
      List<Object> copy = null;
      for (int i = 0; i < list.size(); i++) {
        final Object item = list.get(i);
        final Object written = written(item);
        if (written != item && copy == null)
          copy = new ArrayList<>(list.subList(0, i));
        if (copy != null)
          copy.add(written);
      }
      return copy == null ? value : copy;
    }
    if (value instanceof Object[] array) {
      Object[] copy = null;
      for (int i = 0; i < array.length; i++) {
        final Object written = written(array[i]);
        if (written != array[i] && copy == null)
          copy = Arrays.copyOf(array, array.length, Object[].class);
        if (copy != null)
          copy[i] = written;
      }
      return copy == null ? value : copy;
    }
    if (value instanceof Map<?, ?> map) {
      Map<Object, Object> copy = null;
      for (final Map.Entry<?, ?> entry : map.entrySet()) {
        final Object written = written(entry.getValue());
        if (written != entry.getValue() && copy == null)
          copy = new LinkedHashMap<>(map);
        if (copy != null)
          copy.put(entry.getKey(), written);
      }
      return copy == null ? value : copy;
    }
    if (value instanceof Result nested)
      return row(nested);
    return value;
  }
}
