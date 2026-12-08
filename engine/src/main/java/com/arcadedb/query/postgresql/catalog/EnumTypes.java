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
import com.arcadedb.query.postgresql.eval.EnumValue;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;

/**
 * The enum types of the {@code postgresql} language ({@code CREATE TYPE name AS ENUM}, fork issue #492). The engine has no enum
 * type, so a definition is the custom value {@code postgresql_enum:NAME} of one hidden document type, {@value #TYPE_NAME}, which never
 * holds a record: it reaches {@code schema.json}, and every replica, as a view's definition does ({@link Views}). The type is no
 * table of the relational view, so the other languages do not see it as a type.
 * <p>
 * A definition is JSON text: the labels in the order of the type. The order is the position in the list, so {@code ADD VALUE
 * BEFORE|AFTER} is an insert into the list, and comparison and sorting by an enum follow the position and not the text.
 *
 * @param name   the name of the type
 * @param labels the labels, in the order of the type
 */
public record EnumTypes(String name, List<String> labels) {
  /** The hidden document type whose custom values hold the definitions. The relational view does not show it as a table. */
  public static final String TYPE_NAME = "_postgresql_types";

  /** The longest label, in bytes of UTF-8, as {@code NAMEDATALEN - 1} of PostgreSQL. */
  public static final int MAX_LABEL_BYTES = 63;

  private static final String PREFIX = "postgresql_enum:";

  public EnumTypes {
    labels = List.copyOf(labels);
  }

  /** The enum types of the database, by name. */
  public static List<EnumTypes> all(final Database database) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(TYPE_NAME))
      return List.of();
    final DocumentType holder = schema.getType(TYPE_NAME);
    final List<EnumTypes> types = new ArrayList<>();
    for (final String key : holder.getCustomKeys())
      if (key.startsWith(PREFIX)) {
        final EnumTypes type = read(key.substring(PREFIX.length()), holder.getCustomValue(key));
        if (type != null)
          types.add(type);
      }
    types.sort((a, b) -> a.name.compareTo(b.name));
    return types;
  }

  /** The type of that name, {@code null} when there is none. */
  public static EnumTypes find(final Database database, final String name) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(TYPE_NAME))
      return null;
    final Object value = schema.getType(TYPE_NAME).getCustomValue(PREFIX + name);
    return value == null ? null : read(name, value);
  }

  /** Keeps the definition, making the hidden type when there is none: a type of that name is replaced. */
  public static void put(final Database database, final EnumTypes type) {
    final Schema schema = database.getSchema();
    final DocumentType holder = schema.existsType(TYPE_NAME) ? schema.getType(TYPE_NAME) : schema.getOrCreateDocumentType(TYPE_NAME, 1);
    holder.setCustomValue(PREFIX + type.name, type.toJson());
  }

  /** Forgets the type; nothing happens when there is none. */
  public static void remove(final Database database, final String name) {
    final Schema schema = database.getSchema();
    if (schema.existsType(TYPE_NAME) && schema.getType(TYPE_NAME).getCustomValue(PREFIX + name) != null)
      schema.getType(TYPE_NAME).setCustomValue(PREFIX + name, null);
  }

  /** The position of the label in the order of the type, {@code -1} when it is none of the labels. */
  /** The properties of the schema that hold a value of the enum type of this name, as {@code type.property}. */
  public static java.util.List<Use> columnsOf(final Database database, final String name) {
    final java.util.List<Use> found = new java.util.ArrayList<>();
    for (final com.arcadedb.schema.DocumentType type : database.getSchema().getTypes())
      for (final com.arcadedb.schema.Property property : type.getProperties())
        if (property.getType() == com.arcadedb.schema.Type.STRING && name.equals(property.getCustomValue(Column.ENUM_KEY)))
          found.add(new Use(type.getName(), property));
    return found;
  }

  /** A column that holds the type: its table and its property. */
  public record Use(String table, com.arcadedb.schema.Property property) {
  }

  /** Makes the engine's check of every column of this type say the labels of the definition (the check all languages share). */
  public void applyToColumns(final Database database) {
    for (final Use use : columnsOf(database, name))
      use.property().setRegexp(pattern());
  }

  public int indexOf(final String label) {
    return labels.indexOf(label);
  }

  /** The value of a label: a label that the type does not have, as a record of another language may hold, sorts last. */
  public EnumValue valueOf(final String label) {
    final int at = labels.indexOf(label);
    return new EnumValue(name, label, at < 0 ? labels.size() : at);
  }

  /** The pattern of the property that keeps a column to the labels of the type: the engine checks it for every language. */
  public String pattern() {
    if (labels.isEmpty())
      return "(?!)";
    final StringBuilder pattern = new StringBuilder("(?:");
    for (int i = 0; i < labels.size(); i++)
      pattern.append(i > 0 ? "|" : "").append(java.util.regex.Pattern.quote(labels.get(i)));
    return pattern.append(')').toString();
  }

  /** The text kept in the custom value. */
  public String toJson() {
    return new JSONObject().put("labels", new JSONArray(labels)).toString();
  }

  private static EnumTypes read(final String name, final Object value) {
    try {
      final JSONArray array = new JSONObject(value.toString()).getJSONArray("labels");
      final List<String> labels = new ArrayList<>(array.length());
      for (int i = 0; i < array.length(); i++)
        labels.add(array.getString(i));
      return new EnumTypes(name, labels);
    } catch (final RuntimeException e) {
      // someone changed the value by hand: the name is no enum type
      LogManager.instance().log(EnumTypes.class, Level.WARNING, "The custom value %s%s of the type %s cannot be read and is ignored",
          e, PREFIX, name, TYPE_NAME);
      return null;
    }
  }
}
