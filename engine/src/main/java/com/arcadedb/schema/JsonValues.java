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
package com.arcadedb.schema;

import com.arcadedb.exception.SchemaException;
import com.arcadedb.index.Index;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.serializer.BinaryTypes;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.utility.CollectionUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The values of a property of type {@link Type#JSON}. At the top level the JSON {@code null} is {@link JSONObject#NULL}, a value
 * that is not the Java {@code null} of a missing one. Inside an object or an array it is the Java {@code null}, as in a
 * {@code MAP} or a {@code LIST}.
 */
public final class JsonValues {
  /** The deepest nesting of a value. */
  private static final int MAX_DEPTH = 1000;

  private JsonValues() {
  }

  /**
   * The value as a record holds it: the containers of other code ({@code JSONObject}, {@code JSONArray}, a set, an array, a row
   * of a query) become maps and lists, and a character becomes a string. A value that needs no change is returned as it is, and
   * one that is no JSON value is left for the validator to refuse.
   */
  public static Object normalize(final Object value) {
    return value == JSONObject.NULL ? value : normalize(value, 0);
  }

  private static Object normalize(final Object value, final int depth) {
    if (depth > MAX_DEPTH)
      return value;
    if (value == JSONObject.NULL)
      return null;
    if (value instanceof Character character)
      return character.toString();
    if (value instanceof JSONObject object)
      return normalize(object.toMap(), depth);
    if (value instanceof JSONArray array)
      return normalize(array.toList(), depth);
    if (value instanceof Result result)
      return normalize(BinaryTypes.unwrapResult(result), depth);
    if (value instanceof Map<?, ?> map) {
      Map<Object, Object> copy = null;
      for (final Map.Entry<?, ?> entry : map.entrySet()) {
        final Object member = entry.getValue();
        final Object normalized = normalize(member, depth + 1);
        if (normalized != member) {
          if (copy == null)
            copy = new LinkedHashMap<>(map);
          copy.put(entry.getKey(), normalized);
        }
      }
      return copy != null ? copy : map;
    }
    if (value instanceof Collection<?> collection) {
      boolean changed = !(value instanceof List<?>);
      final List<Object> out = new ArrayList<>(collection.size());
      for (final Object item : collection) {
        final Object normalized = normalize(item, depth + 1);
        changed |= normalized != item;
        out.add(normalized);
      }
      return changed ? out : value;
    }
    if (value != null && value.getClass().isArray() && !(value instanceof byte[]))
      return normalize(new ArrayList<Object>(CollectionUtils.arrayToList(value)), depth);
    return value;
  }

  /** A JSON property holds values of different kinds, which no index orders or hashes: refuses an index over it. */
  static void checkIndexable(final String typeName, final Property property) {
    if (property.getType() == Type.JSON)
      throw new SchemaException("Cannot create the index on type '" + typeName + "." + property.getName()
          + "' because it is a JSON property, whose values cannot be indexed. Index a property of one type instead");
  }

  /**
   * Refuses to declare a JSON property over a name that an index of the type, or of a type below it, already covers: that index
   * was built for values of one type.
   */
  static void checkNotIndexed(final DocumentType type, final String propertyName) {
    for (final Index index : type.getAllIndexes(true))
      for (final String indexed : index.getPropertyNames())
        if (indexed.equals(propertyName) || indexed.startsWith(propertyName + " by ") || indexed.startsWith(propertyName + "."))
          throw new SchemaException("Cannot create the JSON property '" + type.getName() + "." + propertyName
              + "' because the index '" + index.getName() + "' covers it, and a JSON property cannot be indexed. Drop the index first");
    for (final DocumentType subType : type.getSubTypes())
      checkNotIndexed(subType, propertyName);
  }

  /** Why the value is no JSON value, or {@code null} when it is one. */
  public static String refusal(final Object value) {
    return value == JSONObject.NULL ? null : refusal(value, 0);
  }

  private static String refusal(final Object value, final int depth) {
    if (depth > MAX_DEPTH)
      return "it is nested more than " + MAX_DEPTH + " levels";
    if (value == null || value instanceof String || value instanceof Boolean)
      return null;
    if (value instanceof Double || value instanceof Float)
      return Double.isFinite(((Number) value).doubleValue()) ? null : "NaN and Infinity are not JSON numbers";
    if (value instanceof Number)
      return null;
    if (value instanceof Map<?, ?> map) {
      for (final Map.Entry<?, ?> entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String))
          return "the keys of a JSON object are strings";
        final String refusal = refusal(entry.getValue(), depth + 1);
        if (refusal != null)
          return refusal;
      }
      return null;
    }
    if (value instanceof List<?> list) {
      for (final Object item : list) {
        final String refusal = refusal(item, depth + 1);
        if (refusal != null)
          return refusal;
      }
      return null;
    }
    return "a value of class " + value.getClass().getName() + " is not a JSON value";
  }
}
