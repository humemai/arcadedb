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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.index.TypeIndex;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Schema;
import com.arcadedb.schema.TypeHierarchy;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * What a {@code DROP INDEX} of a transaction block is yet to drop (fork issue #1056): names that {@code CREATE INDEX} gave, and
 * indexes of the engine. Until the block commits an index is kept up to date, and a unique one keeps its keys unique, while no
 * catalog lists it. All of it is held in memory: nothing has to be written to take a drop back, so a rollback, an abandoned
 * transaction, and a restart of the server leave the names and the indexes as they were.
 */
public final class DroppedIndexes {
  /** The tokens of the drops that are not concluded, see {@link DeclaredIndexes#hide}. */
  private static final Set<String>          NAMES   = ConcurrentHashMap.newKeySet();
  /** By instance: an index that is made again under the same name and columns is another one. */
  private static final Map<TypeIndex, Mark> INDEXES = Collections.synchronizedMap(new IdentityHashMap<>());

  /** One name or one index that waits for its block to end. Running it ends the wait, whichever way the block ended. */
  public static final class Mark implements Runnable {
    private final    Database          database;
    private final    String            token;
    private final    List<String>      properties;
    private final    String            condition;
    private final    Schema.INDEX_TYPE kind;
    private volatile TypeIndex         index;

    private Mark(final Database database, final TypeIndex index) {
      this.database = database;
      this.token = index == null ? UUID.randomUUID().toString() : null;
      this.properties = index == null ? null : List.copyOf(index.getPropertyNames());
      this.condition = index == null ? null : index.getCondition();
      this.kind = index == null ? null : index.getType();
      this.index = index;
    }

    public String token() {
      return token;
    }

    /** The index that is to be dropped, {@code null} for a name, or when a later statement of the block took the index. */
    public TypeIndex index() {
      final TypeIndex marked = index;
      return marked != null && INDEXES.get(marked) == this ? marked : null;
    }

    /**
     * Takes back {@link DroppedIndexes#takeOver}: marks the index that stands on the type for the one that was taken, which is
     * another instance when a take-back built it again.
     */
    public void putBack(final DocumentType type) {
      for (final TypeIndex made : type.getMaintainedIndexes(false))
        if (kind == made.getType() && properties.equals(made.getPropertyNames()) && Objects.equals(condition, made.getCondition())) {
          index = made;
          INDEXES.put(made, this);
          invalidate(database);
          return;
        }
    }

    @Override
    public void run() {
      if (token != null)
        NAMES.remove(token);
      final TypeIndex marked = index;
      if (marked != null)
        INDEXES.remove(marked, this);
      invalidate(database);
    }
  }

  private DroppedIndexes() {
  }

  /** A drop of a name: see {@link DeclaredIndexes#hide}. */
  public static Mark name(final Database database) {
    final Mark mark = new Mark(database, null);
    NAMES.add(mark.token);
    return mark;
  }

  /** A drop of an index of the engine. */
  public static Mark index(final Database database, final TypeIndex index) {
    final Mark mark = new Mark(database, index);
    INDEXES.put(index, mark);
    invalidate(database);
    return mark;
  }

  /**
   * For a statement of the same block that drops the index, or keeps it for a constraint: the commit no longer drops it.
   *
   * @return the mark to {@link Mark#putBack} when that statement is taken back, {@code null} when the index was not marked
   */
  public static Mark takeOver(final Database database, final TypeIndex index) {
    final Mark mark = INDEXES.remove(index);
    if (mark != null)
      invalidate(database);
    return mark;
  }

  static boolean isPendingName(final String token) {
    return NAMES.contains(token);
  }

  public static boolean hides(final TypeIndex index) {
    return !INDEXES.isEmpty() && INDEXES.containsKey(index);
  }

  /** Whether an index of the type or of a supertype that waits for its block to commit passes the test. */
  public static boolean isPending(final DocumentType type, final Predicate<TypeIndex> test) {
    if (INDEXES.isEmpty())
      return false;
    final Predicate<DocumentType> own = each -> each.getMaintainedIndexes(false).stream()
        .anyMatch(index -> INDEXES.containsKey(index) && test.test(index));
    // visits each supertype once
    return own.test(type) || TypeHierarchy.anySuperType(type, own);
  }

  /** The catalogs that were built read the marks. */
  private static void invalidate(final Database database) {
    ((DatabaseInternal) database).getExecutionPlanCache().invalidate();
  }
}
