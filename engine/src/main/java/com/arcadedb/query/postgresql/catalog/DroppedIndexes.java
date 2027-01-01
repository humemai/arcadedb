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
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The indexes of the engine that a {@code DROP INDEX} of a transaction block is yet to drop (fork issue #1056). Until the block
 * commits they are kept up to date, and a unique one keeps its keys unique, while no catalog lists them. Kept on the type, which
 * follows a rename of the table. What a server that stopped inside a block wrote is ignored: the index is listed again.
 */
public final class DroppedIndexes {
  private static final String CUSTOM_KEY = "postgresql_dropped_indexes";
  private static final String RUN        = UUID.randomUUID().toString();

  /** What tells an index apart from the others of its type: its name changes with that of the table. */
  public record Pending(List<String> properties, String condition, Schema.INDEX_TYPE kind) {
    public static Pending of(final TypeIndex index) {
      return new Pending(List.copyOf(index.getPropertyNames()), index.getCondition(), index.getType());
    }

    public boolean matches(final TypeIndex index) {
      return kind == index.getType() && properties.equals(index.getPropertyNames())
          && Objects.equals(condition, index.getCondition());
    }
  }

  private DroppedIndexes() {
  }

  public static List<Pending> of(final DocumentType type) {
    final List<Pending> pending = new ArrayList<>();
    final Object value = type.getCustomValue(CUSTOM_KEY);
    if (value == null)
      return pending;
    final JSONObject json = new JSONObject(value.toString());
    if (!RUN.equals(json.getString("run")))
      return pending;
    final JSONArray indexes = json.getJSONArray("indexes");
    for (int i = 0; i < indexes.length(); i++) {
      final JSONObject entry = indexes.getJSONObject(i);
      final JSONArray array = entry.getJSONArray("properties");
      final List<String> properties = new ArrayList<>(array.length());
      for (int j = 0; j < array.length(); j++)
        properties.add(array.getString(j));
      pending.add(new Pending(properties, entry.has("condition") ? entry.getString("condition") : null,
          Schema.INDEX_TYPE.valueOf(entry.getString("kind"))));
    }
    return pending;
  }

  public static boolean hides(final DocumentType type, final TypeIndex index) {
    return of(type).stream().anyMatch(pending -> pending.matches(index));
  }

  /** Whether an index of the type or of a supertype that waits for its block to commit passes the test. */
  public static boolean isPending(final DocumentType type, final Predicate<Pending> test) {
    return of(type).stream().anyMatch(test) || type.getSuperTypes().stream().anyMatch(parent -> isPending(parent, test));
  }

  public static void add(final DocumentType type, final Pending added) {
    final List<Pending> pending = of(type);
    pending.add(added);
    write(type, pending);
  }

  public static void remove(final DocumentType type, final Pending removed) {
    final List<Pending> pending = of(type);
    if (pending.remove(removed))
      write(type, pending);
  }

  private static void write(final DocumentType type, final List<Pending> pending) {
    if (pending.isEmpty()) {
      type.setCustomValue(CUSTOM_KEY, null);
      return;
    }
    final JSONArray indexes = new JSONArray();
    for (final Pending each : pending) {
      final JSONArray properties = new JSONArray();
      each.properties().forEach(properties::put);
      final JSONObject entry = new JSONObject();
      entry.put("properties", properties);
      if (each.condition() != null)
        entry.put("condition", each.condition());
      entry.put("kind", each.kind().name());
      indexes.put(entry);
    }
    final JSONObject json = new JSONObject();
    json.put("run", RUN);
    json.put("indexes", indexes);
    type.setCustomValue(CUSTOM_KEY, json.toString());
  }
}
