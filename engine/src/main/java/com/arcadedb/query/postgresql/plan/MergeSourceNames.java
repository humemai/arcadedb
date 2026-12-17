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

import com.arcadedb.query.postgresql.ast.Expression;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.Node;
import com.arcadedb.query.postgresql.ast.Statement;
import com.arcadedb.query.postgresql.ast.TableReference;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What a {@code WHEN NOT MATCHED} clause of a {@code MERGE} reads (fork issue #621): in PostgreSQL there is no row of the target
 * there, so an unqualified column name is a column of the source, also when the target has a column of that name. The query that
 * reads the rows has both tables, so the clause is planned with the name qualified by the source.
 */
final class MergeSourceNames {
  private MergeSourceNames() {
  }

  /** The name that the source of a {@code MERGE} has in the query, {@code null} when it has none, as a join of two items. */
  static Name relationOf(final TableReference source) {
    return switch (source) {
      case TableReference.Table table -> table.alias() != null ? table.alias() : table.name().get(table.name().size() - 1);
      case TableReference.Subquery subquery -> subquery.alias();
      case TableReference.Function function -> function.alias() != null ? function.alias()
          : function.call().name().get(function.call().name().size() - 1);
      case TableReference.Join ignored -> null;
    };
  }

  /**
   * The expression with each unqualified column reference whose name is one of {@code columns} qualified by {@code relation}. The
   * references inside a subquery stay as written.
   */
  static Expression qualify(final Expression expression, final Name relation, final Set<String> columns) {
    return (Expression) rewrite(expression, relation, columns);
  }

  private static Object rewrite(final Object value, final Name relation, final Set<String> columns) {
    if (value instanceof Expression.ColumnRef reference)
      return reference.qualifier().isEmpty() && columns.contains(reference.column().value()) ?
          new Expression.ColumnRef(reference.position(), List.of(new Name(reference.position(), relation.value(), true)),
              reference.column()) :
          reference;
    if (value instanceof Statement)
      return value;
    if (value instanceof List<?> list) {
      final List<Object> rewritten = new ArrayList<>(list.size());
      for (final Object element : list)
        rewritten.add(rewrite(element, relation, columns));
      return List.copyOf(rewritten);
    }
    if (value instanceof Node && value instanceof Record record && !(value instanceof Name)) {
      final RecordComponent[] components = record.getClass().getRecordComponents();
      final Object[] arguments = new Object[components.length];
      final Class<?>[] types = new Class<?>[components.length];
      try {
        for (int i = 0; i < components.length; i++) {
          types[i] = components[i].getType();
          arguments[i] = rewrite(components[i].getAccessor().invoke(record), relation, columns);
        }
        final Constructor<?> constructor = record.getClass().getDeclaredConstructor(types);
        constructor.setAccessible(true);
        return constructor.newInstance(arguments);
      } catch (final ReflectiveOperationException e) {
        if (e instanceof InvocationTargetException failed && failed.getCause() instanceof RuntimeException cause)
          throw cause;
        throw new IllegalStateException("The expression " + record + " cannot be read", e);
      }
    }
    return value;
  }
}
