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

import com.arcadedb.database.Document;
import com.arcadedb.database.Record;
import com.arcadedb.exception.ForeignKeyException;
import com.arcadedb.index.TypeIndex;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;

/**
 * The foreign keys of a schema (fork issue #228), each with the two indexes that hold it, as the types and indexes were when the
 * schema last changed them. A key whose indexes or referenced type are gone cannot be checked: every write of its two types is
 * refused until it can, so that no row breaks it unseen.
 */
public final class ForeignKeys {
  /**
   * A key of a type with its indexes.
   *
   * @param type            the referring type, which declares the key
   * @param key             the declaration
   * @param referringIndex  the index of the referring type over the referring columns, in the order of the referenced index
   * @param referencedIndex the unique index of the referenced type over the referenced columns
   */
  public record Resolved(String type, ForeignKey key, TypeIndex referringIndex, TypeIndex referencedIndex) {
  }

  /** What an index is for a key: the index of the referenced columns ({@code referencedSide}) or of the referring ones. */
  public record Role(Resolved key, boolean referencedSide) {
  }

  /** A declaration that cannot be checked: the types whose writes it refuses, and why. */
  private record Broken(String type, String referencedType, String reason) {
  }

  /** What a key says of the records. The name is not in it, nor when the key is checked: a change of those leaves every check right. */
  private record Rule(String type, List<String> columns, String referencedType, List<String> referencedColumns, ForeignKey.Action onDelete,
      ForeignKey.Action onUpdate) {
  }

  /** A key with edges: its type and the column that names them. */
  private record Edged(String type, String column) {
  }

  private final long                    serial;
  /** every declared key, with the registration sequence of the moment it was seen first, 0 for those the database was opened with */
  private final Map<Rule, Long>         addedAt = new HashMap<>();
  private       long                    lastAddedAt;
  private final List<Resolved>          keys   = new ArrayList<>();
  /** the keys of {@link #keys} that have a relationship */
  private final List<Resolved>          relationships = new ArrayList<>();
  private final List<Broken>            broken = new ArrayList<>();
  private final Set<Edged>              edged  = new HashSet<>();
  /** the types that lost a key with edges since the database was opened, with the registration sequence of that moment */
  private final Map<String, Long>       unrelatedAt = new HashMap<>();
  private final Map<String, List<Role>> roles  = new HashMap<>();

  private ForeignKeys(final long serial) {
    this.serial = serial;
  }

  /**
   * @param previous what the types declared before, null when the database is opened
   * @param sequence gives a key that {@code previous} does not have its place among the first writes of the transactions
   */
  static ForeignKeys of(final long serial, final Collection<? extends DocumentType> types, final ForeignKeys previous,
      final LongSupplier sequence) {
    final ForeignKeys result = new ForeignKeys(serial);
    Map<String, DocumentType> byName = null;
    for (final DocumentType type : types) {
      final Object value = type.getCustomValue(ForeignKey.CUSTOM_KEY);
      if (value == null)
        continue;
      if (byName == null) {
        byName = new LinkedHashMap<>();
        for (final DocumentType each : types)
          byName.put(each.getName(), each);
      }
      final List<ForeignKey> declared;
      try {
        declared = ForeignKey.fromJson(value.toString());
      } catch (final RuntimeException e) {
        result.broken.add(new Broken(type.getName(), null,
            "The custom value " + ForeignKey.CUSTOM_KEY + " of type '" + type.getName() + "' is not a list of foreign keys"));
        continue;
      }
      for (final ForeignKey key : declared) {
        result.resolve(type, key, byName.get(key.referencedType()));
        final Rule rule = new Rule(type.getName(), key.columns(), key.referencedType(), key.referencedColumns(), key.onDelete(), key.onUpdate());
        final Long before = previous == null ? Long.valueOf(0L) : previous.addedAt.get(rule);
        if (before == null && result.lastAddedAt == 0L)
          result.lastAddedAt = sequence.getAsLong();
        result.addedAt.put(rule, before != null ? before : result.lastAddedAt);
        if (key.hasEdges())
          result.edged.add(new Edged(type.getName(), key.columns().getFirst()));
      }
    }
    if (previous != null) {
      result.unrelatedAt.putAll(previous.unrelatedAt);
      for (final Edged each : previous.edged)
        if (!result.edged.contains(each)) {
          // fork issue #1137: a transaction that wrote such an edge and has not committed is refused, no key would follow it
          if (result.lastAddedAt == 0L)
            result.lastAddedAt = sequence.getAsLong();
          result.unrelatedAt.put(each.type(), result.lastAddedAt);
        }
    }
    return result;
  }

  private void resolve(final DocumentType type, final ForeignKey key, final DocumentType referenced) {
    final String what = "The foreign key '" + key.name() + "' of type '" + type.getName() + "' cannot be checked: ";
    if (referenced == null) {
      broken.add(new Broken(type.getName(), key.referencedType(), what + "the type '" + key.referencedType() + "' does not exist"));
      return;
    }
    TypeIndex referencedIndex = null;
    TypeIndex referringIndex = null;
    List<String> columns = null;
    for (final TypeIndex index : referenced.getAllIndexes(false))
      if (answersEquality(index) && index.isUnique() && index.getPropertyNames().size() == key.referencedColumns().size() && index.getPropertyNames()
          .containsAll(key.referencedColumns()) && Set.copyOf(key.referencedColumns()).size() == key.referencedColumns().size()) {
        referencedIndex = index;
        // Several unique indexes can cover the same columns in different orders. Keep looking
        // until both sides support the same order, independent of schema iteration order.
        columns = key.columnsInKeyOrder(index.getPropertyNames());
        for (final TypeIndex candidate : type.getAllIndexes(false))
          if (answersEquality(candidate) && candidate.getPropertyNames().equals(columns)) {
            referringIndex = candidate;
            break;
          }
        if (referringIndex != null)
          break;
      }
    if (referencedIndex == null) {
      broken.add(new Broken(type.getName(), referenced.getName(), what + "the type '" + referenced.getName()
          + "' has no unique index over " + key.referencedColumns() + ": create it again"));
      return;
    }
    if (referringIndex == null) {
      broken.add(new Broken(type.getName(), referenced.getName(),
          what + "the type '" + type.getName() + "' has no index over " + columns + ": create it again"));
      return;
    }
    final Resolved resolved = new Resolved(type.getName(), key, referringIndex, referencedIndex);
    keys.add(resolved);
    if (key.hasEdges())
      relationships.add(resolved);
    roles.computeIfAbsent(referringIndex.getName(), name -> new ArrayList<>(2)).add(new Role(resolved, false));
    roles.computeIfAbsent(referencedIndex.getName(), name -> new ArrayList<>(2)).add(new Role(resolved, true));
  }

  private static boolean answersEquality(final TypeIndex index) {
    return index.getType() == Schema.INDEX_TYPE.LSM_TREE || index.getType() == Schema.INDEX_TYPE.HASH;
  }

  long serial() {
    return serial;
  }

  /** The sequence the keys took that this change of the types brought, 0 for none. */
  long lastAddedAt() {
    return lastAddedAt;
  }

  /** Gives the keys of a type the sequence of this moment, which is returned: 0 when the type has none. */
  long addedAnew(final String typeName, final LongSupplier sequence) {
    long now = 0L;
    for (final Map.Entry<Rule, Long> each : addedAt.entrySet())
      if (each.getKey().type().equals(typeName)) {
        if (now == 0L)
          now = sequence.getAsLong();
        each.setValue(now);
      }
    return now;
  }

  /**
   * Asks {@code wroteBefore}, with a type and a sequence, of both types of every key added after {@code since}, and of every type
   * that lost a key with edges after it: the first type it says yes to.
   */
  String firstTypeWrittenBefore(final long since, final BiPredicate<String, Long> wroteBefore) {
    for (final Map.Entry<Rule, Long> each : addedAt.entrySet())
      if (each.getValue() > since)
        for (final String type : List.of(each.getKey().type(), each.getKey().referencedType()))
          if (wroteBefore.test(type, each.getValue()))
            return type;
    for (final Map.Entry<String, Long> each : unrelatedAt.entrySet())
      if (each.getValue() > since && wroteBefore.test(each.getKey(), each.getValue()))
        return each.getKey();
    return null;
  }

  /** Whether the schema declares no key at all, which is all a write of such a database asks. */
  public boolean isEmpty() {
    return keys.isEmpty() && broken.isEmpty();
  }

  public boolean hasRelationships() {
    return !relationships.isEmpty();
  }

  /** The keys with a relationship that the rows of a type have, empty for most types. */
  public List<Resolved> relationshipsOf(final DocumentType type) {
    final List<Resolved> found = new ArrayList<>(1);
    for (final Resolved each : relationships)
      if (type.instanceOf(each.type()))
        found.add(each);
    return found;
  }

  /** The keys that a type index holds, empty for most. */
  public List<Role> rolesOf(final String typeIndexName) {
    final List<Role> found = roles.get(typeIndexName);
    return found == null ? List.of() : found;
  }

  /** The key of a name that the type declares, with the indexes it has now, or null: it is gone, or an index of it is. */
  public Resolved find(final String type, final String name) {
    for (final Resolved each : keys)
      if (each.type().equals(type) && each.key().name().equals(name))
        return each;
    return null;
  }

  /** Refuses a write of a record of a type that a key which cannot be checked refers from or to. */
  public void checkWritable(final Record record) {
    if (broken.isEmpty() || !(record instanceof Document document))
      return;
    final DocumentType type = document.getType();
    if (type == null)
      return;
    for (final Broken each : broken)
      if (type.instanceOf(each.type()) || each.referencedType() != null && type.instanceOf(each.referencedType()))
        throw new ForeignKeyException("55000", each.reason() + ", or remove the key with ALTER TYPE `" + each.type()
            + "` CUSTOM " + ForeignKey.CUSTOM_KEY + " = null (sql)");
  }

  /** Refuses the drop of a type that another type refers to. */
  void checkDroppable(final String typeName) {
    for (final Resolved each : keys)
      if (each.key().referencedType().equals(typeName) && !each.type().equals(typeName))
        throw new ForeignKeyException("2BP01", "cannot drop table " + typeName + " because other objects depend on it: constraint "
            + each.key().name() + " on table " + each.type() + " depends on table " + typeName);
  }

  /** Refuses the rename of a type that a key refers to, because the declaration holds the name. */
  void checkRenamable(final String typeName) {
    for (final Resolved each : keys)
      if (each.key().referencedType().equals(typeName))
        throw new ForeignKeyException("2BP01", "cannot rename type " + typeName + " because the foreign key " + each.key().name()
            + " of type " + each.type() + " refers to it by name");
  }
}
