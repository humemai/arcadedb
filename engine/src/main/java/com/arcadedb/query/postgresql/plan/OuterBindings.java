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

import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.eval.Evaluable;
import com.arcadedb.query.postgresql.eval.ExpressionCompiler;
import com.arcadedb.query.postgresql.eval.PgType;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The columns of the query around a correlated subquery, as the scope of the subquery sees them: each is a constant of the type
 * that the outer query gives it. The subquery is planned twice. The first time ({@link #discovering}) the constants are placeholders
 * and the planner only learns which outer columns the subquery reads; the second time ({@link #bind}) they hold the values of one
 * row of the outer query, so the plan is the one for that row: an {@code outer.k} in {@code WHERE t.k = outer.k} is a key like a
 * parameter, and the table is read through an index on {@code k} when it has one.
 */
final class OuterBindings implements ExpressionCompiler.Scope {
  private final ExpressionCompiler            outer;
  private final Map<String, Read>             reads;
  /** What the planning asked with {@link #shows}, and the answers: which query a name belongs to can depend on them. */
  private final Map<Name, Boolean>            shown = new HashMap<>();
  private final Object[]                      outerRow;

  /** An outer column that the subquery reads, as it was first written, and how to read it from a row of the outer query. */
  private record Read(Expression.ColumnRef reference, Evaluable reader) {
  }

  private OuterBindings(final ExpressionCompiler outer, final Map<String, Read> reads, final Object[] outerRow) {
    this.outer = outer;
    this.reads = reads;
    this.outerRow = outerRow;
  }

  static OuterBindings discovering(final ExpressionCompiler outer) {
    return new OuterBindings(outer, new LinkedHashMap<>(), null);
  }

  /** The scope for one row of the outer query: only the columns that {@link #discovering} saw are read, from that row. */
  OuterBindings bind(final Object[] row) {
    return new OuterBindings(outer, reads, row);
  }

  boolean isEmpty() {
    return reads.isEmpty();
  }

  /**
   * What these bindings learned, for the same subquery compiled over other rows of the outer query, as those of one input of a join:
   * the columns that it reads are looked up there, and the subquery is not planned again (fork issue #830). {@code null} when a column
   * has another type there or another query has it, so that the subquery has to be planned for it.
   */
  OuterBindings over(final ExpressionCompiler other) {
    for (final Map.Entry<Name, Boolean> asked : shown.entrySet())
      if (other.shows(asked.getKey()) != asked.getValue())
        return null;
    final OuterBindings again = discovering(other);
    for (final Read read : reads.values()) {
      final Evaluable found = again.reader(read.reference());
      if (found.type() != read.reader().type() || !Objects.equals(found.typeName(), read.reader().typeName()))
        return null;
    }
    return again;
  }

  /** Whether the subquery read this column from the outer query (the first planning saw it resolve there). */
  boolean reads(final Expression.ColumnRef reference) {
    return reads.containsKey(key(reference));
  }

  /**
   * These bindings with the reads so far in a map of their own: a planning that only asks which columns an expression reads adds
   * nothing to the columns that the subquery reads (fork issue #372).
   */
  OuterBindings copy() {
    return new OuterBindings(outer, new LinkedHashMap<>(reads), outerRow);
  }

  /** These bindings with no read yet, over the same outer query: for one part of a subquery that is told apart from the rest. */
  OuterBindings fresh() {
    return new OuterBindings(outer, new LinkedHashMap<>(), outerRow);
  }

  /** The outer columns read so far, each as it was written. */
  Set<String> names() {
    return Set.copyOf(reads.keySet());
  }

  /** How to read each outer column that the subquery uses, from a row of the outer query, in the order they were first used. */
  List<Evaluable> readers() {
    return reads.values().stream().map(Read::reader).toList();
  }

  private static String key(final Expression.ColumnRef reference) {
    return reference.qualifier().stream().map(name -> name.quoted() ? '"' + name.value() + '"' : name.value())
        .collect(Collectors.joining(".", "", ".")) + (reference.column().quoted() ? '"' + reference.column().value() + '"'
        : reference.column().value());
  }

  @Override
  public EnumTypes enumType(final String name) {
    return outer.enumType(name);
  }

  @Override
  public boolean shows(final Name column) {
    final boolean shows = outer.shows(column);
    if (outerRow == null)
      shown.put(column, shows);
    return shows;
  }

  @Override
  public boolean showsRelation(final Name relation) {
    return outer.showsRelation(relation);
  }

  @Override
  public Object columnIdentity(final Expression.ColumnRef reference) {
    return outer.columnIdentity(reference);
  }

  @Override
  public String recordIdColumn(final Expression expression) {
    return outer.recordIdColumn(expression);
  }

  @Override
  public Evaluable column(final Expression.ColumnRef reference) {
    final Evaluable read = reader(reference);
    final Object value = outerRow == null ? null : read.eval(outerRow);
    // an array keeps the name of its type, which says what it holds, as unnest of an outer column needs (fork issue #243)
    if (read.type() == PgType.ARRAY)
      return new Evaluable.Node(PgType.ARRAY, read.typeName(), row -> value);
    // an enum too: a value of one enum type is none of another (fork issue #1015)
    return read.type() == PgType.ENUM ? new Evaluable.Constant(PgType.ENUM, value, null, read.typeName())
        : new Evaluable.Constant(read.type(), value);
  }

  private Evaluable reader(final Expression.ColumnRef reference) {
    final String key = key(reference);
    Read read = reads.get(key);
    if (read == null) {
      if (outerRow != null)
        throw new PostgreSQLFeatureNotSupportedException(
            "A correlated subquery whose plan depends on the values of the outer row is not supported");
      read = new Read(reference, outer.resolveOutput(outer.compile(reference)));
      reads.put(key, read);
    }
    return read.reader();
  }
}
