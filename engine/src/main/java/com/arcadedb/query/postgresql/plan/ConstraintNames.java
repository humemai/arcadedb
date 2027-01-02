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

import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.database.Database;
import com.arcadedb.index.Index;
import com.arcadedb.index.IndexInternal;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * The names of the constraints of a table as {@code information_schema.table_constraints} lists them (fork issue #246). An agent
 * tells one error from another by this name (for example {@code users_email_key}), and writes it after {@code ON CONFLICT ON
 * CONSTRAINT}. The engine names the index behind a key {@code users[email]} instead.
 */
public final class ConstraintNames {
  private ConstraintNames() {
  }

  /**
   * The name that PostgreSQL shows for the unique index of the engine with this name: the name of the primary key or the unique key
   * over the same columns, else the name that {@code CREATE UNIQUE INDEX} gave an index over them, else the engine's own name. It
   * never throws: an error is being reported when this is called.
   */
  public static String of(final Database database, final String indexName) {
    try {
      if (indexName == null || !database.getSchema().existsIndex(indexName))
        return indexName;
      final Index index = database.getSchema().getIndexByName(indexName);
      final String typeName = index.getTypeName();
      final Table table = typeName == null ? null : RelationalCatalog.of(database).findTable(Identifier.quoted(typeName));
      if (table == null)
        return indexName;
      // a partial index is no constraint: it is known by the name that CREATE UNIQUE INDEX gave it
      if (index instanceof IndexInternal internal && internal.getCondition() != null)
        return DeclaredIndexes.of(database.getSchema().getType(table.name())).entrySet().stream()
            .filter(each -> each.getValue().partial() && internal.getCondition().equals(each.getValue().predicate())
                && each.getValue().columns().equals(index.getPropertyNames()))
            .map(Map.Entry::getKey).findFirst().orElse(indexName);
      final List<String> shown = new ArrayList<>();
      for (final String property : index.getPropertyNames()) {
        final String column = shownName(table, property);
        if (column == null)
          return indexName;
        shown.add(column);
      }
      final Table.Key key = keyOver(table, shown);
      if (key != null)
        return key.name();
      final DocumentType type = database.getSchema().getType(table.name());
      for (final Map.Entry<String, DeclaredIndexes.Index> declared : DeclaredIndexes.of(type).entrySet())
        if (declared.getValue().unique() && !declared.getValue().partial() && sameColumns(declared.getValue().columns(), shown))
          return declared.getKey();
    } catch (final RuntimeException e) {
      // the name of the engine is a true answer too
    }
    return indexName;
  }

  /** The primary key or the unique key of the table with this name, {@code null} when it has none. */
  public static Table.Key key(final Table table, final String name) {
    if (table.primaryKey() != null && table.primaryKey().name().equals(name))
      return table.primaryKey();
    for (final Table.Key key : table.uniqueKeys())
      if (key.name().equals(name))
        return key;
    return null;
  }

  private static Table.Key keyOver(final Table table, final List<String> columns) {
    if (table.primaryKey() != null && sameColumns(table.primaryKey().columns(), columns))
      return table.primaryKey();
    for (final Table.Key key : table.uniqueKeys())
      if (sameColumns(key.columns(), columns))
        return key;
    return null;
  }

  private static boolean sameColumns(final List<String> a, final List<String> b) {
    return a.size() == b.size() && new HashSet<>(a).equals(new HashSet<>(b));
  }

  private static String shownName(final Table table, final String property) {
    // the endpoints of an index of a link table are its columns source_id and target_id
    final String end = EdgeEndpoints.endColumnOf(table.documentType(), property);
    if (end != null)
      return end;
    for (final Column column : table.columns())
      if (property.equals(column.property()))
        return column.name();
    return null;
  }
}
