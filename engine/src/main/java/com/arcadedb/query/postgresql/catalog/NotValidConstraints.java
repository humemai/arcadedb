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

import com.arcadedb.schema.CheckConstraint;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.serializer.json.JSONArray;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The {@code CHECK} and foreign key constraints that were added {@code NOT VALID} and not validated since (fork issue #971): every
 * write is checked against them, the rows that were there are not. Their names are a custom value of the type that declares them.
 */
public final class NotValidConstraints {
  public static final String CUSTOM_KEY = "postgresql_not_valid";

  private NotValidConstraints() {
  }

  /**
   * The type that holds the constraint as not validated, {@code null} when none does. It is the nearest one that declares a
   * constraint of the name, the type itself or one above it: the name that a dropped constraint left says nothing.
   */
  public static DocumentType holder(final DocumentType type, final String name) {
    if (declares(type, name))
      return names(type).contains(name) ? type : null;
    for (final DocumentType parent : type.getSuperTypes()) {
      final DocumentType found = holder(parent, name);
      if (found != null)
        return found;
    }
    return null;
  }

  private static boolean declares(final DocumentType type, final String name) {
    return type.getCustomValue(CheckConstraint.CUSTOM_KEY) instanceof String checks
        && CheckConstraint.fromJson(checks).stream().anyMatch(check -> check.name().equals(name))
        || type.getCustomValue(ForeignKey.CUSTOM_KEY) instanceof String keys
        && ForeignKey.fromJson(keys).stream().anyMatch(key -> key.name().equals(name));
  }

  /** The names that the type itself holds. */
  public static Set<String> names(final DocumentType type) {
    final Set<String> names = new LinkedHashSet<>();
    if (type.getCustomValue(CUSTOM_KEY) instanceof String text) {
      final JSONArray array = new JSONArray(text);
      for (int i = 0; i < array.length(); i++)
        names.add(array.getString(i));
    }
    return names;
  }

  /** The custom value of the type once the constraint is, or is no longer, not validated. */
  public static String with(final DocumentType type, final String name, final boolean notValid) {
    final Set<String> names = names(type);
    if (notValid)
      names.add(name);
    else
      names.remove(name);
    return names.isEmpty() ? null : new JSONArray(names).toString();
  }
}
