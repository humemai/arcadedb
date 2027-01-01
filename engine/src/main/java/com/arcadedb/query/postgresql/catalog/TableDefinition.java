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

import com.arcadedb.log.LogManager;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;

/**
 * What a table made by {@code CREATE TABLE} of the {@code postgresql} language declares and the schema of the engine does not
 * record (fork issue #118). It is kept as JSON text in the custom value {@value #CUSTOM_KEY} of the type. A type that has it is
 * shown as the statement declared it: its columns in the declared order, its record id out of {@code *} and listed only when a
 * foreign key refers to it, and the declared primary key and no other. A type without it, one made with the {@code sql} language
 * for example, is shown by the rules of {@link RelationalCatalog} alone.
 * <p>
 * The definition only describes: what a write has to keep (not-null, unique keys, defaults, the dimensions of a vector) is in the
 * schema itself, so it holds for every language. What a later {@code sql} statement changes in the schema wins: a column that it
 * dropped is gone, one that it added follows the declared ones, and a key whose index it dropped is no key any more.
 *
 * @param columns     the declared column names in order; for an edge table the two ends are among them
 * @param textColumns the columns declared {@code text}: the engine's {@code STRING} is {@code varchar} otherwise
 * @param primaryKey  the declared primary key, {@code null} when the table has none
 * @param uniqueKeys  the declared unique constraints, with their names
 * @param defaults    for a column with a default, the text that {@code information_schema.columns.column_default} shows
 * @param foreignKeys the name of the foreign key of an end of an edge, by column name
 * @param timestamptzColumns the columns declared {@code timestamptz}: the engine's {@code DATETIME} is {@code timestamp}
 *                           otherwise, and it holds an instant as its time in UTC (fork issue #223)
 * @param identity           the identity columns, each with its generation, {@code ALWAYS} or {@code BY DEFAULT} (fork issue
 *                           #221)
 * @param uuidColumns        the columns declared {@code uuid}: the engine holds them as {@code STRING} (fork issue #225)
 * @param jsonColumns        the columns declared {@code json}: the engine holds the text as written as {@code STRING} (fork
 *                           issue #388)
 */
public record TableDefinition(List<String> columns, Set<String> textColumns, Table.Key primaryKey, List<Table.Key> uniqueKeys,
    Map<String, String> defaults, Map<String, String> foreignKeys, Set<String> timestamptzColumns, Map<String, String> identity,
    Set<String> uuidColumns, Set<String> jsonColumns) {
  /** The custom value of a type that holds its definition. */
  public static final String CUSTOM_KEY = "postgresql_table";

  /** A table with no {@code timestamptz} column, no identity column, no {@code uuid} column and no {@code json} column. */
  public TableDefinition(final List<String> columns, final Set<String> textColumns, final Table.Key primaryKey,
      final List<Table.Key> uniqueKeys, final Map<String, String> defaults, final Map<String, String> foreignKeys) {
    this(columns, textColumns, primaryKey, uniqueKeys, defaults, foreignKeys, Set.of(), Map.of(), Set.of(), Set.of());
  }

  /**
   * The custom value of a type that {@code CREATE TABLE} did not make and that got columns with {@code ADD COLUMN} (fork issue
   * #1099): what the schema of the engine does not record of those columns, in the form of a definition that lists only them. It
   * does not make the type a table of {@code CREATE TABLE}.
   */
  public static final String ADDED_KEY = "postgresql_columns";

  /** The definition of the type, {@code null} when it has none or the value cannot be read. */
  public static TableDefinition of(final DocumentType type) {
    return read(type, CUSTOM_KEY);
  }

  /** What was declared of the added columns of a type without a definition, see {@link #ADDED_KEY}; {@code null} for none. */
  static TableDefinition ofAdded(final DocumentType type) {
    return read(type, ADDED_KEY);
  }

  /** What the language declared of columns of the type: its definition, else that of its added columns; {@code null} for none. */
  public static TableDefinition declared(final DocumentType type) {
    final TableDefinition definition = of(type);
    return definition != null ? definition : ofAdded(type);
  }

  /** The custom value that holds what {@link #declared} reads, and takes what is declared from now on. */
  public static String keyOf(final DocumentType type) {
    return type.getCustomValue(CUSTOM_KEY) != null ? CUSTOM_KEY : ADDED_KEY;
  }

  /** A definition that declares nothing, which the first added column of a type without a definition starts from. */
  public static TableDefinition empty() {
    return new TableDefinition(List.of(), Set.of(), null, List.of(), Map.of(), Map.of());
  }

  private static TableDefinition read(final DocumentType type, final String key) {
    final Object value = type.getCustomValue(key);
    if (value == null)
      return null;
    try {
      final JSONObject json = new JSONObject(value.toString());
      final List<Table.Key> unique = new ArrayList<>();
      final JSONArray keys = json.getJSONArray("unique");
      for (int i = 0; i < keys.length(); i++)
        unique.add(key(keys.getJSONObject(i)));
      return new TableDefinition(strings(json.getJSONArray("columns")), new LinkedHashSet<>(strings(json.getJSONArray("text"))),
          json.has("primaryKey") ? key(json.getJSONObject("primaryKey")) : null, unique, map(json.getJSONObject("defaults")),
          map(json.getJSONObject("foreignKeys")),
          json.has("timestamptz") ? new LinkedHashSet<>(strings(json.getJSONArray("timestamptz"))) : Set.of(),
          json.has("identity") ? map(json.getJSONObject("identity")) : Map.of(),
          json.has("uuid") ? new LinkedHashSet<>(strings(json.getJSONArray("uuid"))) : Set.of(),
          json.has("json") ? new LinkedHashSet<>(strings(json.getJSONArray("json"))) : Set.of());
    } catch (final RuntimeException e) {
      // someone changed the value by hand: the type is still a table, by the rules of a type without a definition
      LogManager.instance().log(TableDefinition.class, Level.WARNING,
          "The custom value %s of the type %s cannot be read and is ignored", e, key, type.getName());
      return null;
    }
  }

  /** The nearest type, depth first, that declares the property; the type itself when it does, or when none does. */
  public static DocumentType declaringType(final DocumentType type, final String property) {
    if (!type.existsProperty(property))
      for (final DocumentType parent : type.getSuperTypes())
        if (parent.getPolymorphicPropertyIfExists(property) != null)
          return declaringType(parent, property);
    return type;
  }

  /**
   * The definition that says what the column of the property was declared as: the one of the type that declares the property, which
   * for an inherited column is a super type. {@code null} when that type has none.
   */
  public static TableDefinition ofColumn(final DocumentType type, final String property) {
    return declared(declaringType(type, property));
  }

  /** The text kept in the custom value of the type. */
  public String toJson() {
    final JSONObject json = new JSONObject();
    json.put("columns", array(columns));
    json.put("text", array(textColumns));
    if (primaryKey != null)
      json.put("primaryKey", object(primaryKey));
    final JSONArray unique = new JSONArray();
    for (final Table.Key key : uniqueKeys)
      unique.put(object(key));
    json.put("unique", unique);
    json.put("defaults", object(defaults));
    json.put("foreignKeys", object(foreignKeys));
    if (!timestamptzColumns.isEmpty())
      json.put("timestamptz", array(timestamptzColumns));
    if (!identity.isEmpty())
      json.put("identity", object(identity));
    if (!uuidColumns.isEmpty())
      json.put("uuid", array(uuidColumns));
    if (!jsonColumns.isEmpty())
      json.put("json", array(jsonColumns));
    return json.toString();
  }

  /** The declared name of the unique constraint over exactly these columns, {@code otherwise} when none was declared over them. */
  String uniqueName(final List<String> keyColumns, final String otherwise) {
    for (final Table.Key key : uniqueKeys)
      if (key.columns().equals(keyColumns))
        return key.name();
    return otherwise;
  }

  private static JSONArray array(final Iterable<String> values) {
    final JSONArray array = new JSONArray();
    for (final String value : values)
      array.put(value);
    return array;
  }

  private static JSONObject object(final Table.Key key) {
    final JSONObject json = new JSONObject();
    json.put("name", key.name());
    json.put("columns", array(key.columns()));
    return json;
  }

  private static JSONObject object(final Map<String, String> map) {
    final JSONObject json = new JSONObject();
    for (final Map.Entry<String, String> entry : map.entrySet())
      json.put(entry.getKey(), entry.getValue());
    return json;
  }

  private static Table.Key key(final JSONObject json) {
    return new Table.Key(json.getString("name"), strings(json.getJSONArray("columns")));
  }

  private static List<String> strings(final JSONArray array) {
    final List<String> values = new ArrayList<>(array.length());
    for (int i = 0; i < array.length(); i++)
      values.add(array.getString(i));
    return values;
  }

  private static Map<String, String> map(final JSONObject json) {
    final Map<String, String> map = new LinkedHashMap<>();
    for (final String name : json.keySet())
      map.put(name, json.getString(name));
    return map;
  }
}
