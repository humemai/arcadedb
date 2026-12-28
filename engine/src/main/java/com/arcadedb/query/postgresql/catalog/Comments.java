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

import com.arcadedb.database.Database;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.schema.Schema;

import java.util.List;
import java.util.Map;

/**
 * The comments of {@code COMMENT ON} (fork issue #852), kept in the schema as custom values: that of a table on its type, that of a
 * column on its property, that of an index on the type of its table, and that of a view on the type that holds the views. So a comment
 * goes with a renamed table or column, and with a dropped one. That of a constraint is on the type of its table, and that of a
 * sequence on the type that holds the counters, under the key of the counter, which no other sequence ever has.
 */
public final class Comments {
  /** The custom value that holds a comment. */
  public static final String KEY = "postgresql_comment";

  private Comments() {
  }

  public static String ofTable(final DocumentType type) {
    return (String) type.getCustomValue(KEY);
  }

  public static void setTable(final DocumentType type, final String comment) {
    type.setCustomValue(KEY, comment);
  }

  /** The comment of a column, {@code null} for one with none and for a column that is no property, such as an end of an edge. */
  public static String ofColumn(final Table table, final Column column) {
    final Property property = property(table, column);
    return property == null ? null : (String) property.getCustomValue(KEY);
  }

  /** The comment among the custom values of a property. */
  public static String ofProperty(final Map<String, Object> custom) {
    return (String) custom.get(KEY);
  }

  public static void setColumn(final Property property, final String comment) {
    if (comment != null || property.getCustomValue(KEY) != null)
      property.setCustomValue(KEY, comment);
  }

  /** The property that keeps the comment of a column, {@code null} when the column has none. */
  public static Property property(final Table table, final Column column) {
    return column.property() == null ? null : table.documentType().getPolymorphicPropertyIfExists(column.property());
  }

  public static String ofIndex(final DocumentType type, final String index) {
    return (String) type.getCustomValue(KEY + ":" + index);
  }

  /** @param comment {@code null} for none, as a new index starts: the comment of a dropped one stays behind */
  public static void setIndex(final DocumentType type, final String index, final String comment) {
    if (comment != null || ofIndex(type, index) != null)
      type.setCustomValue(KEY + ":" + index, comment);
  }

  // no index or view name gives a key of this form: theirs are the key, a colon, and the name
  private static final String CONSTRAINT_PREFIX = KEY + "_constraint:";

  public static String ofConstraint(final DocumentType type, final String constraint) {
    return (String) type.getCustomValue(CONSTRAINT_PREFIX + constraint);
  }

  /** @return the key of the custom value of the type that holds the comment on the constraint */
  public static String constraintKey(final String constraint) {
    return CONSTRAINT_PREFIX + constraint;
  }

  public static void setConstraint(final DocumentType type, final String constraint, final String comment) {
    if (comment != null || ofConstraint(type, constraint) != null)
      type.setCustomValue(CONSTRAINT_PREFIX + constraint, comment);
  }

  /** The constraint names that the type keeps a comment for. */
  public static List<String> commentedConstraints(final DocumentType type) {
    return type.getCustomKeys().stream().filter(key -> key.startsWith(CONSTRAINT_PREFIX))
        .map(key -> key.substring(CONSTRAINT_PREFIX.length())).toList();
  }

  public static String ofSequence(final Database database, final String counter) {
    final Schema schema = database.getSchema();
    return schema.existsType(Sequences.TYPE_NAME) ? ofIndex(schema.getType(Sequences.TYPE_NAME), counter) : null;
  }

  /** Whether any sequence may have a comment: the type that holds the counters keeps nothing else. */
  public static boolean hasSequenceComments(final Database database) {
    final Schema schema = database.getSchema();
    return schema.existsType(Sequences.TYPE_NAME) && schema.getType(Sequences.TYPE_NAME).getCustomKeys().stream()
        .anyMatch(key -> key.startsWith(KEY + ":"));
  }

  public static void setSequence(final Database database, final String counter, final String comment) {
    setIndex(database.getSchema().getType(Sequences.TYPE_NAME), counter, comment);
  }

  public static String ofView(final Database database, final String view) {
    final Schema schema = database.getSchema();
    return schema.existsType(Views.TYPE_NAME) ? ofIndex(schema.getType(Views.TYPE_NAME), view) : null;
  }

  /** @param comment {@code null} for none, as a new view starts: the comment of a dropped one stays, for a rollback of its drop */
  public static void setView(final Database database, final String view, final String comment) {
    setIndex(database.getSchema().getType(Views.TYPE_NAME), view, comment);
  }
}
