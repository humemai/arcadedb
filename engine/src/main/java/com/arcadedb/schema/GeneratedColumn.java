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

import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A stored generated column of a type (fork issue #972): the engine gives the property the value of {@code expression} in every
 * record that any language creates or updates, see {@link CheckConstraints#generate}. The expression is one of the
 * {@code postgresql} language over the other properties of the record.
 * <p>
 * The declaration is the custom value {@link #CUSTOM_KEY} of the type: the text of a JSON array of the columns.
 */
public record GeneratedColumn(String property, String expression) {

  /** The custom value of a type that holds its generated columns, under the engine's prefix as {@link ForeignKey#CUSTOM_KEY}. */
  public static final String CUSTOM_KEY = "arcadedb_generatedColumns";

  public GeneratedColumn {
    Objects.requireNonNull(property, "property");
    Objects.requireNonNull(expression, "expression");
  }

  public static String toJson(final List<GeneratedColumn> columns) {
    final JSONArray array = new JSONArray();
    for (final GeneratedColumn column : columns) {
      final JSONObject json = new JSONObject();
      json.put("property", column.property);
      json.put("expression", column.expression);
      array.put(json);
    }
    return array.toString();
  }

  /** The columns that a custom value holds. Fails with a runtime exception for a value that is no such text. */
  public static List<GeneratedColumn> fromJson(final String text) {
    final JSONArray array = new JSONArray(text);
    final List<GeneratedColumn> columns = new ArrayList<>(array.length());
    for (int i = 0; i < array.length(); i++) {
      final JSONObject json = array.getJSONObject(i);
      columns.add(new GeneratedColumn(json.getString("property"), json.getString("expression")));
    }
    return columns;
  }

  /** The generated columns that the records of the type have, its own and those of its super types; a broken value has none. */
  public static List<GeneratedColumn> of(final DocumentType type) {
    final List<GeneratedColumn> found = new ArrayList<>();
    collect(type, found);
    return found;
  }

  private static void collect(final DocumentType type, final List<GeneratedColumn> found) {
    final Object value = type.getCustomValue(CUSTOM_KEY);
    if (value != null)
      try {
        for (final GeneratedColumn column : fromJson(value.toString()))
          if (found.stream().noneMatch(each -> each.property.equals(column.property)))
            found.add(column);
      } catch (final RuntimeException unreadable) {
        // someone changed the value by hand: CheckConstraints refuses the writes of the type
      }
    for (final DocumentType superType : type.getSuperTypes())
      collect(superType, found);
  }
}
