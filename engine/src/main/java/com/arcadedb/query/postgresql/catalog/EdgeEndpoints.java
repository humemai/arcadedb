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
package com.arcadedb.query.postgresql.catalog;

import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.Property;
import com.arcadedb.serializer.json.JSONArray;

import java.util.List;

/**
 * The endpoint tables of an edge type, which the schema does not record (an {@link EdgeType} knows bidirectional, lightweight
 * and unique, nothing else). They are declared, never inferred, in two custom metadata entries of the edge type, the form
 * {@code CREATE EDGE TYPE works_at CUSTOM source_table = 'person', target_table = 'company'} writes. An edge type without them
 * has no foreign key in the relational view. Every reader of the declaration goes through this class, so the foreign keys of the
 * catalog and the paths of the planner that reach the two ends cannot disagree.
 * <p>
 * The columns of the two ends are those that {@code CREATE TABLE} declared for a join table (fork issue #1138), and
 * the source column and the target column for an edge type that it did not make.
 */
public final class EdgeEndpoints {
  /** Custom metadata key of the table the the source column column refers to. */
  public static final String SOURCE_KEY = "source_table";
  /** Custom metadata key of the table the the target column column refers to. */
  public static final String TARGET_KEY = "target_table";
  /**
   * Custom metadata key of the column of the source table that the source column refers to (fork issue #213). Without it, or when
   * it names the record id, the end holds record ids.
   */
  public static final String SOURCE_COLUMN_KEY = "source_column";
  /** The same for the target column. */
  public static final String TARGET_COLUMN_KEY = "target_column";
  /**
   * Custom metadata key of the delete rule of an end that refers to a key: {@code CASCADE}, which is what the engine does and the
   * rule when the entry is absent, or {@code NO ACTION} or {@code RESTRICT}, which only the writes of the {@code postgresql}
   * language enforce.
   */
  public static final String SOURCE_ON_DELETE_KEY = "source_on_delete";
  /** The same for the target column. */
  public static final String TARGET_ON_DELETE_KEY = "target_on_delete";
  /**
   * Custom metadata key of the update rule of an end that refers to a key: {@code NO ACTION}, the rule when the entry is absent,
   * so that the writes of the {@code postgresql} language refuse a change of a key that links point at, or {@code CASCADE}, which
   * lets the links show the new key.
   */
  public static final String SOURCE_ON_UPDATE_KEY = "source_on_update";
  /** The same for the target column. */
  public static final String TARGET_ON_UPDATE_KEY = "target_on_update";

  /** Custom metadata key of the names of the two end columns, the source first, of a link table that {@code CREATE TABLE} made. */
  public static final String END_COLUMNS_KEY = "postgresql_end_columns";

  private EdgeEndpoints() {
  }

  /** The name of the column of the out vertex of the edge type. */
  public static String sourceColumn(final DocumentType type) {
    return endColumn(type, 0, Column.SOURCE_ID);
  }

  /** The name of the column of the in vertex of the edge type. */
  public static String targetColumn(final DocumentType type) {
    return endColumn(type, 1, Column.TARGET_ID);
  }

  /** The column that shows an endpoint property, {@code @out} or {@code @in}, of an edge type; {@code null} for any other. */
  public static String endColumnOf(final DocumentType type, final String property) {
    if (!(type instanceof EdgeType))
      return null;
    if (Property.OUT_PROPERTY.equals(property))
      return sourceColumn(type);
    return Property.IN_PROPERTY.equals(property) ? targetColumn(type) : null;
  }

  /** The endpoint property that a column name of the edge type stands for, {@code null} for a column that is no end. */
  public static String endPropertyOf(final DocumentType type, final String column) {
    if (!(type instanceof EdgeType))
      return null;
    if (sourceColumn(type).equals(column))
      return Property.OUT_PROPERTY;
    return targetColumn(type).equals(column) ? Property.IN_PROPERTY : null;
  }

  /** A subtype that another language made has the columns of its supertype, as it inherits its other columns. */
  private static String endColumn(final DocumentType type, final int end, final String undeclared) {
    final Object value = type.getCustomValue(END_COLUMNS_KEY);
    if (value != null)
      return new JSONArray(value.toString()).getString(end);
    for (final DocumentType superType : type.getSuperTypes()) {
      final String inherited = endColumn(superType, end, null);
      if (inherited != null)
        return inherited;
    }
    return undeclared;
  }

  /** The column of the table at an end that the end refers to, {@code null} for the record id. */
  public static String declaredColumn(final EdgeType type, final boolean source) {
    return declared(type, source ? SOURCE_COLUMN_KEY : TARGET_COLUMN_KEY);
  }

  /** Whether the custom value of an edge type under this key declares its ends. */
  public static boolean isDeclaration(final String key) {
    return List.of(SOURCE_KEY, TARGET_KEY, SOURCE_COLUMN_KEY, TARGET_COLUMN_KEY, SOURCE_ON_DELETE_KEY, TARGET_ON_DELETE_KEY,
        SOURCE_ON_UPDATE_KEY, TARGET_ON_UPDATE_KEY, END_COLUMNS_KEY).contains(key);
  }

  /** The declared source table of the edge type, or {@code null} when none is declared. */
  public static String sourceTable(final EdgeType type) {
    return declared(type, SOURCE_KEY);
  }

  /** The declared target table of the edge type, or {@code null} when none is declared. */
  public static String targetTable(final EdgeType type) {
    return declared(type, TARGET_KEY);
  }

  /** The custom metadata entry of the edge type under this key as text, {@code null} when the type has none. */
  static String declared(final EdgeType type, final String key) {
    final Object value = type.getCustomValue(key);
    return value == null ? null : value.toString();
  }
}
