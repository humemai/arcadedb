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

import com.arcadedb.index.TypeIndex;
import com.arcadedb.log.LogManager;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

/**
 * The indexes that {@code CREATE INDEX} of the {@code postgresql} language made on a type, by the names PostgreSQL knows them by
 * (fork issue #125). The engine names an index after its type and properties, and one index of the engine serves every
 * {@code CREATE INDEX} over the same columns, so the names are kept as JSON text in the custom value {@value #CUSTOM_KEY} of the
 * type. A name lives while its index does.
 */
public final class DeclaredIndexes {
  /** The custom value of a type that holds the names. */
  public static final String CUSTOM_KEY = "postgresql_indexes";

  /**
   * One name.
   *
   * @param columns the columns the statement named
   * @param unique  whether the statement said {@code UNIQUE}
   * @param engine  whether an index of the engine over these columns stands behind the name; not so for the ends of an edge
   * @param options   what the statement wrote after each column, as PostgreSQL writes it back: the operator class of a tree
   *                  index and {@code DESC}, each empty when there is none (fork issue #380). The engine keeps one order
   * @param predicate the condition after {@code WHERE} as it was written, {@code null} when there is none. An index that is
   *                  not unique indexes every row, which answers the same; a unique one is a partial index of the engine (fork
   *                  issue #978)
   * @param method    the access method the statement named when the engine builds nothing for it: {@code gin} over
   *                  {@code jsonb} columns (fork issue #411), whose columns are then those of the table. {@code null} for the
   *                  others, whose method is that of the index of the engine
   */
  public record Index(List<String> columns, boolean unique, boolean engine, List<String> options, String predicate,
                      String method) {
    /** The access method of an index over {@code jsonb} columns that is declared and not built (fork issue #411). */
    public static final String GIN = "gin";

    public Index {
      columns = List.copyOf(columns);
      options = options == null || options.isEmpty() ? Collections.nCopies(columns.size(), "") : List.copyOf(options);
    }

    public Index(final List<String> columns, final boolean unique, final boolean engine, final List<String> options,
        final String predicate) {
      this(columns, unique, engine, options, predicate, null);
    }

    public Index(final List<String> columns, final boolean unique, final boolean engine) {
      this(columns, unique, engine, null, null);
    }

    /** The same name over the columns {@code columns}, with the condition {@code predicate}. */
    public Index with(final List<String> columns, final String predicate) {
      return new Index(columns, unique, engine, options, predicate, method);
    }

    /** Whether a partial index of the engine stands behind the name: a unique one with a condition (fork issue #978). */
    public boolean partial() {
      return engine && unique && predicate != null;
    }

    /** Whether the name is a {@code gin} index that the engine does not build. */
    public boolean declaredOnly() {
      return GIN.equals(method);
    }

    /** Whether a column is written {@code DESC}: {@code indoption} of PostgreSQL, 3 for {@code DESC} and 0 otherwise. */
    public boolean descending(final int column) {
      return options.get(column).endsWith("DESC");
    }
  }

  private static final String DROPPED  = "dropped";
  private static final String REPLACED = "replaced";

  private DeclaredIndexes() {
  }

  /** The names of the type, without those whose index a later statement dropped. */
  public static Map<String, Index> of(final DocumentType type) {
    final Map<String, Index> indexes = new LinkedHashMap<>();
    final Object value = type.getCustomValue(CUSTOM_KEY);
    if (value == null)
      return indexes;
    try {
      final JSONObject json = new JSONObject(value.toString());
      for (final String name : json.keySet()) {
        final JSONObject entry = json.getJSONObject(name);
        // a DROP INDEX of a transaction block is yet to drop it
        if (isHidden(entry))
          continue;
        final JSONArray array = entry.getJSONArray("columns");
        final List<String> columns = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++)
          columns.add(array.getString(i));
        final boolean engine = entry.getBoolean("engine");
        List<String> options = null;
        if (entry.has("options")) {
          final JSONArray written = entry.getJSONArray("options");
          options = new ArrayList<>(written.length());
          for (int i = 0; i < written.length(); i++)
            options.add(written.getString(i));
          if (options.size() != columns.size())
            options = null;
        }
        final String predicate = entry.has("predicate") ? entry.getString("predicate") : null;
        final String method = entry.has("method") ? entry.getString("method") : null;
        final Index index = new Index(columns, entry.getBoolean("unique"), engine, options, predicate, method);
        if (!engine || (index.partial() ? partialIndexOf(type, index.columns(), predicate) != null
            : type.getPolymorphicIndexByProperties(columns.toArray(new String[0])) != null))
          indexes.put(name, index);
      }
    } catch (final RuntimeException e) {
      // someone changed the value by hand
      LogManager.instance().log(DeclaredIndexes.class, Level.WARNING,
          "The custom value %s of the type %s cannot be read and is ignored", e, CUSTOM_KEY, type.getName());
      indexes.clear();
    }
    return indexes;
  }

  /** The partial index of the engine over these properties with this condition, of the type or of a supertype, or {@code null}. */
  public static TypeIndex partialIndexOf(final DocumentType type, final List<String> properties, final String condition) {
    for (final TypeIndex index : type.getMaintainedIndexes(true))
      if (condition.equals(index.getCondition()) && index.getPropertyNames().equals(properties))
        return index;
    return null;
  }

  /** Keeps one more name on the type. */
  public static void add(final DocumentType type, final String name, final Index index) {
    final Map<String, Index> indexes = of(type);
    indexes.put(name, index);
    write(type, indexes);
  }

  /** Takes names off the type (fork issue #230). */
  public static void remove(final DocumentType type, final Collection<String> names) {
    final Map<String, Index> indexes = of(type);
    indexes.keySet().removeAll(names);
    write(type, indexes);
  }

  /**
   * Hides the name until the drop of the token is concluded (fork issue #1056). The entry stays where it is, so a take-back writes
   * nothing, the order of the names stays, and after a restart of the server the name is there again.
   */
  public static void hide(final DocumentType type, final String name, final String token) {
    final JSONObject json = stored(type);
    json.getJSONObject(name).put(DROPPED, token);
    type.setCustomValue(CUSTOM_KEY, json.toString());
  }

  /** Takes off what the drop of the token hid, at its commit. */
  public static void purge(final DocumentType type, final String token) {
    final JSONObject json = stored(type);
    final JSONObject left = new JSONObject();
    for (final String name : json.keySet()) {
      final JSONObject entry = purged(json.getJSONObject(name), token);
      if (entry != null)
        left.put(name, entry);
    }
    type.setCustomValue(CUSTOM_KEY, left.toString());
  }

  // REPLACED holds a dropped declaration of the same name that the block may still bring back
  private static JSONObject purged(final JSONObject entry, final String token) {
    if (token.equals(entry.getString(DROPPED, null)))
      return null;
    if (entry.has(REPLACED)) {
      final JSONObject older = purged(entry.getJSONObject(REPLACED), token);
      if (older == null)
        entry.remove(REPLACED);
      else
        entry.put(REPLACED, older);
    }
    return entry;
  }

  private static boolean isHidden(final JSONObject entry) {
    return entry.has(DROPPED) && DroppedIndexes.isPendingName(entry.getString(DROPPED));
  }

  private static JSONObject stored(final DocumentType type) {
    final Object value = type.getCustomValue(CUSTOM_KEY);
    if (value != null)
      try {
        return new JSONObject(value.toString());
      } catch (final RuntimeException e) {
        // someone changed the value by hand, see of(): it is written anew
      }
    return new JSONObject();
  }

  /**
   * Keeps exactly these names on the type, those of an index that is not there yet too, and beside them the hidden ones, see
   * {@link #hide}.
   */
  public static void write(final DocumentType type, final Map<String, Index> indexes) {
    final JSONObject json = new JSONObject();
    final JSONObject before = stored(type);
    final Deque<String> hidden = new ArrayDeque<>();
    for (final String name : before.keySet())
      if (!indexes.containsKey(name) && (isHidden(before.getJSONObject(name)) || before.getJSONObject(name).has(REPLACED)))
        hidden.add(name);
    for (final Map.Entry<String, Index> entry : indexes.entrySet()) {
      // a hidden name keeps its place
      if (before.has(entry.getKey()))
        while (!hidden.isEmpty() && precedes(before, hidden.peek(), entry.getKey()))
          keepHidden(json, before, hidden.poll());
      final JSONArray columns = new JSONArray();
      for (final String column : entry.getValue().columns())
        columns.put(column);
      final JSONObject object = new JSONObject();
      object.put("columns", columns);
      object.put("unique", entry.getValue().unique());
      object.put("engine", entry.getValue().engine());
      // written only when there is something to say, so that the names of an older statement read the same
      if (entry.getValue().options().stream().anyMatch(option -> !option.isEmpty())) {
        final JSONArray options = new JSONArray();
        for (final String option : entry.getValue().options())
          options.put(option);
        object.put("options", options);
      }
      if (entry.getValue().predicate() != null)
        object.put("predicate", entry.getValue().predicate());
      if (entry.getValue().method() != null)
        object.put("method", entry.getValue().method());
      if (before.has(entry.getKey())) {
        final JSONObject was = before.getJSONObject(entry.getKey());
        final JSONObject replaced = isHidden(was) ? was : was.has(REPLACED) ? was.getJSONObject(REPLACED) : null;
        if (replaced != null && isHidden(replaced))
          object.put(REPLACED, replaced);
      }
      json.put(entry.getKey(), object);
    }
    while (!hidden.isEmpty())
      keepHidden(json, before, hidden.poll());
    type.setCustomValue(CUSTOM_KEY, json.toString());
  }

  private static boolean precedes(final JSONObject json, final String first, final String second) {
    for (final String name : json.keySet())
      if (name.equals(first) || name.equals(second))
        return name.equals(first);
    return false;
  }

  /** A hidden entry stays; a name that was removed gives way to the hidden one it replaced. */
  private static void keepHidden(final JSONObject json, final JSONObject before, final String name) {
    final JSONObject was = before.getJSONObject(name);
    if (isHidden(was))
      json.put(name, was);
    else if (isHidden(was.getJSONObject(REPLACED)))
      json.put(name, was.getJSONObject(REPLACED));
  }
}
