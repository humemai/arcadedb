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
import com.arcadedb.log.LogManager;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;

/**
 * The views of the {@code postgresql} language (fork issue #491): a view is a stored query, kept in the schema. The engine has no
 * plain view, so the definitions are the custom values {@code postgresql_view:NAME} of one hidden document type,
 * {@value #TYPE_NAME}, which never holds a record: they reach {@code schema.json}, and every replica, as a table's own
 * definition does ({@link TableDefinition}). Nothing here is a table of the relational view, so a view has no type, no bucket and no
 * rows: the other languages do not see it as a type, and a statement of {@code sql} that reads {@value #TYPE_NAME} sees no
 * record.
 * <p>
 * A definition is JSON text: the query as it was written, the names and the PostgreSQL type names of its columns as they were
 * when the view was made, and the names of every table and view that the planning of the query read, those that a view it reads
 * reads included. A {@code DROP} of one of them is refused without {@code CASCADE} as a foreign key's is.
 *
 * @param name    the name of the view
 * @param query   the text of the query
 * @param columns the names of the columns
 * @param types   the PostgreSQL type names of the columns, as {@code pg_type.typname} names them
 * @param depends the names of the tables and views that the query reads, directly or through a view
 */
public record Views(String name, String query, List<String> columns, List<String> types, List<String> depends) {
  /** The hidden document type whose custom values hold the definitions. The relational view does not show it as a table. */
  public static final String TYPE_NAME = "_postgresql_views";

  private static final String PREFIX = "postgresql_view:";

  public Views {
    columns = List.copyOf(columns);
    types = List.copyOf(types);
    depends = List.copyOf(depends);
  }

  /** The views of the database, by name. */
  public static List<Views> all(final Database database) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(TYPE_NAME))
      return List.of();
    final DocumentType holder = schema.getType(TYPE_NAME);
    final List<Views> views = new ArrayList<>();
    for (final String key : holder.getCustomKeys())
      if (key.startsWith(PREFIX)) {
        final Views view = read(key.substring(PREFIX.length()), holder.getCustomValue(key));
        if (view != null)
          views.add(view);
      }
    views.sort((a, b) -> a.name.compareTo(b.name));
    return views;
  }

  /** The view of that name, {@code null} when there is none. */
  public static Views find(final Database database, final String name) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(TYPE_NAME))
      return null;
    final Object value = schema.getType(TYPE_NAME).getCustomValue(PREFIX + name);
    return value == null ? null : read(name, value);
  }

  /**
   * Refuses a statement that is for tables when the name is that of a view, with the answer of PostgreSQL: SQLSTATE {@code 42809}.
   *
   * @param statement what the statement does, as the hint says it: {@code "ALTER TABLE"}
   */
  public static void requireNotView(final Database database, final String name, final String statement) {
    if (find(database, name) != null)
      throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a table. Hint: " + statement
          + " changes a table, and a view is read only: change the table that the view reads, or drop the view and make it again");
  }

  /** Keeps the definition, making the hidden type when there is none: a view of that name is replaced. */
  public static void put(final Database database, final Views view) {
    final Schema schema = database.getSchema();
    final DocumentType holder = schema.existsType(TYPE_NAME) ? schema.getType(TYPE_NAME) : schema.getOrCreateDocumentType(TYPE_NAME, 1);
    holder.setCustomValue(PREFIX + view.name, view.toJson());
  }

  /** Forgets the view; nothing happens when there is none. */
  public static void remove(final Database database, final String name) {
    final Schema schema = database.getSchema();
    if (schema.existsType(TYPE_NAME) && schema.getType(TYPE_NAME).getCustomValue(PREFIX + name) != null)
      schema.getType(TYPE_NAME).setCustomValue(PREFIX + name, null);
  }

  /** The text kept in the custom value. */
  public String toJson() {
    return new JSONObject().put("query", query).put("columns", new JSONArray(columns)).put("types", new JSONArray(types))
        .put("depends", new JSONArray(depends)).toString();
  }

  private static Views read(final String name, final Object value) {
    try {
      final JSONObject json = new JSONObject(value.toString());
      return new Views(name, json.getString("query"), strings(json.getJSONArray("columns")), strings(json.getJSONArray("types")),
          strings(json.getJSONArray("depends")));
    } catch (final RuntimeException e) {
      // someone changed the value by hand: the name is no view
      LogManager.instance().log(Views.class, Level.WARNING, "The custom value %s%s of the type %s cannot be read and is ignored", e,
          PREFIX, name, TYPE_NAME);
      return null;
    }
  }

  private static List<String> strings(final JSONArray array) {
    final List<String> list = new ArrayList<>();
    for (int i = 0; i < array.length(); i++)
      list.add(array.getString(i));
    return list;
  }
}
