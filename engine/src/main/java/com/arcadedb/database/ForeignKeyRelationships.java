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
package com.arcadedb.database;

import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.exception.SchemaException;
import com.arcadedb.graph.Edge;
import com.arcadedb.graph.Vertex;
import com.arcadedb.index.IndexCursor;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.ForeignKeys;
import com.arcadedb.schema.Schema;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The relationships of the foreign keys of one column (fork issue #1137). A key with {@link ForeignKey#relationship()} also exists as
 * edges of the edge type named after its column, from the referring vertex to the referenced one, so that openCypher can
 * follow it. The column is the truth: the engine brings the edges of a row in step with it after every write of the row and of the
 * referenced key, in the same transaction, so a rollback takes both back.
 * <p>
 * The edge type is managed: nothing but this class creates or deletes its edges, except the delete of a vertex.
 */
public final class ForeignKeyRelationships {
  /** The custom value of an edge type that marks it as managed, under the engine's prefix as {@link ForeignKey#CUSTOM_KEY}. */
  public static final String CUSTOM_KEY = "arcadedb_foreignKeyRelationship";

  /** A key value of a referenced table that a row took or lost: the rows that hold it are brought in step. */
  record Relink(String type, String name, TransactionIndexContext.ComparableKey value) {
  }

  private static final ThreadLocal<Boolean> MAINTAINING = new ThreadLocal<>();
  /** The rows whose relationships this thread is writing: the first one of a row writes the row itself, which is no change of it. */
  private static final ThreadLocal<Set<RID>> SYNCING = ThreadLocal.withInitial(HashSet::new);

  private ForeignKeyRelationships() {
  }

  public static boolean isManaged(final DocumentType type) {
    return type instanceof EdgeType && type.getCustomValue(CUSTOM_KEY) != null;
  }

  /** Refuses a write of an edge of a managed type that does not come from the engine. */
  public static void checkDirectWrite(final DocumentType type) {
    if (isManaged(type) && MAINTAINING.get() == null)
      throw new SchemaException("The relationship '" + type.getName() + "' follows the foreign key column '" + type.getName()
          + "': it cannot be created, changed, or deleted directly, change the column instead");
  }

  /** Refuses the drop of an edge type that a foreign key still maintains. */
  public static void checkDroppable(final Schema schema, final DocumentType type) {
    if (isManaged(type) && MAINTAINING.get() == null && isUsed(schema, type.getName(), null))
      throw new SchemaException("Cannot drop the type '" + type.getName() + "': it holds the relationships of the foreign key column '"
          + type.getName() + "'. Drop the constraint instead");
  }

  /** Called after a row was created or updated, in the transaction of the write. */
  static void rowWritten(final DatabaseInternal database, final Record record) {
    final ForeignKeys keys = database.getSchema().getEmbedded().getForeignKeys();
    if (keys.hasRelationships() && record instanceof Vertex vertex && !keys.relationshipsOf(vertex.getType()).isEmpty())
      maintain(database, () -> sync(database, record.getIdentity(), Set.of()));
    relink(database);
  }

  /** Brings in step the rows that hold a key value which a referenced row took or lost. */
  static void relink(final DatabaseInternal database) {
    final TransactionContext tx = database.getTransactionIfExists();
    if (tx == null || !tx.isActive())
      return;
    final Set<Relink> relinks = tx.getIndexChanges().takeRelinks();
    if (relinks == null)
      return;
    maintain(database, () -> {
      final ForeignKeys keys = database.getSchema().getEmbedded().getForeignKeys();
      for (final Relink each : relinks) {
        final ForeignKeys.Resolved key = keys.find(each.type(), each.name());
        if (key == null)
          continue;
        final Object[] value = each.value().values;
        // without a holder there is nothing to link to, and a deleted row took its relationships along
        final List<RID> holders = find(database, key.referencedIndex(), value);
        for (final RID rid : find(database, key.referringIndex(), value))
          if (!holders.isEmpty() || isLinkedToOtherKey(database, rid, key, value))
            sync(database, rid, Set.of());
      }
    });
  }

  /** Whether the row still has a relationship of the column to a record that is there: the one that lost the key. */
  private static boolean isLinkedToOtherKey(final DatabaseInternal database, final RID rid, final ForeignKeys.Resolved key,
      final Object[] value) {
    final Vertex row = load(database, rid);
    return row != null && row.getEdges(Vertex.DIRECTION.OUT, key.key().columns().getFirst()).iterator().hasNext();
  }

  /**
   * Called after the foreign keys a type declares have changed. Creates the edge types that the keys need, brings the edges of every
   * row of the type in step, and drops the edge types that no key uses any more.
   */
  public static void declarationsChanged(final DatabaseInternal database, final String typeName, final Object before,
      final Object after) {
    final List<String> old = columns(before);
    final List<String> now = columns(after);
    if (old.equals(now))
      return;
    final Set<String> changed = new LinkedHashSet<>(old);
    changed.addAll(now);
    maintain(database, () -> {
      final Schema schema = database.getSchema();
      for (final String column : now)
        if (!schema.existsType(column)) {
          final EdgeType type = schema.buildEdgeType().withName(column).create();
          type.setCustomValue(CUSTOM_KEY, true);
        }
      syncAll(database, typeName, changed);
      for (final String column : changed)
        if (!now.contains(column))
          dropUnused(database, column, null);
    });
  }

  /** Called before a type is dropped: its rows lose their relationships, which are entries of the referenced vertices too. */
  public static void beforeDrop(final DatabaseInternal database, final DocumentType type) {
    final List<String> columns = columns(type.getCustomValue(ForeignKey.CUSTOM_KEY));
    if (columns.isEmpty())
      return;
    maintain(database, () -> {
      database.transaction(() -> {
        for (final Iterator<Record> rows = database.iterateType(type.getName(), false); rows.hasNext(); )
          if (rows.next() instanceof Vertex vertex)
            for (final String column : columns)
              if (database.getSchema().existsType(column))
                for (final Edge edge : list(vertex.getEdges(Vertex.DIRECTION.OUT, column)))
                  edge.delete();
      }, true);
      for (final String column : columns)
        dropUnused(database, column, type.getName());
    });
  }

  private static void syncAll(final DatabaseInternal database, final String typeName, final Set<String> columns) {
    database.transaction(() -> {
      for (final Iterator<Record> rows = database.iterateType(typeName, true); rows.hasNext(); )
        sync(database, rows.next().getIdentity(), columns);
    }, true);
  }

  /**
   * Drops the edge type of a column that no key uses. Within a transaction, only once it has committed: a rollback, or a rollback to a
   * savepoint, brings the constraint back, and a dropped file cannot be taken back.
   */
  private static void dropUnused(final DatabaseInternal database, final String column, final String dropping) {
    final TransactionContext tx = database.getTransactionIfExists();
    if (tx != null && tx.isActive())
      tx.addAfterCommitCallback(() -> maintain(database, () -> drop(database.getSchema(), column, null)));
    else
      drop(database.getSchema(), column, dropping);
  }

  private static void drop(final Schema schema, final String column, final String dropping) {
    if (schema.existsType(column) && isManaged(schema.getType(column)) && !isUsed(schema, column, dropping))
      schema.dropType(column);
  }

  private static boolean isUsed(final Schema schema, final String column, final String dropping) {
    for (final DocumentType type : schema.getTypes())
      if (!type.getName().equals(dropping) && columns(type.getCustomValue(ForeignKey.CUSTOM_KEY)).contains(column))
        return true;
    return false;
  }

  /** The columns of the keys of a declaration that have a relationship, one entry for each key, sorted. */
  private static List<String> columns(final Object declared) {
    if (declared == null)
      return List.of();
    final List<ForeignKey> keys;
    try {
      keys = ForeignKey.fromJson(declared.toString());
    } catch (final RuntimeException e) {
      // no list of keys, as ForeignKeys.of() reads it
      return List.of();
    }
    final List<String> columns = new ArrayList<>();
    for (final ForeignKey key : keys)
      if (key.relationship())
        columns.add(key.columns().getFirst());
    Collections.sort(columns);
    return columns;
  }

  /**
   * Makes the relationships of one row what its columns say. {@code columns} names edge types to look at beside those of the keys
   * the row has now, whose keys are gone. A column whose key cannot be checked is left as it is.
   */
  private static void sync(final DatabaseInternal database, final RID rid, final Set<String> columns) {
    final Vertex row = load(database, rid);
    if (row == null || !SYNCING.get().add(rid))
      return;
    try {
      sync(database, row, columns);
    } finally {
      SYNCING.get().remove(rid);
    }
  }

  private static void sync(final DatabaseInternal database, final Vertex row, final Set<String> columns) {
    final RID rid = row.getIdentity();
    final Schema schema = database.getSchema();
    final Map<String, List<ForeignKeys.Resolved>> keys = new LinkedHashMap<>();
    for (final String column : columns)
      keys.put(column, new ArrayList<>(1));
    for (final ForeignKeys.Resolved key : schema.getEmbedded().getForeignKeys().relationshipsOf(row.getType()))
      keys.computeIfAbsent(key.key().columns().getFirst(), name -> new ArrayList<>(1)).add(key);

    for (final Map.Entry<String, List<ForeignKeys.Resolved>> each : keys.entrySet()) {
      final String column = each.getKey();
      if (!schema.existsType(column) || !isManaged(schema.getType(column)))
        continue;
      // the row again: a relationship added or removed before can have changed the head of its lists
      final List<Edge> extra = list(load(database, rid).getEdges(Vertex.DIRECTION.OUT, column));
      final List<Vertex> missing = new ArrayList<>(1);
      for (final ForeignKeys.Resolved key : each.getValue()) {
        final Object value = load(database, rid).get(column);
        if (value == null)
          continue;
        // a relationship that is right already is kept without looking the key up
        if (!keep(database, extra, key, value)) {
          final Vertex target = lookup(database, key, value);
          if (target != null)
            missing.add(target);
        }
      }
      for (final Edge edge : extra)
        edge.delete();
      for (final Vertex target : missing)
        load(database, rid).newEdge(column, target);
    }
  }

  /** Takes out of {@code edges} the one that leads to the row which holds the key value. */
  private static boolean keep(final DatabaseInternal database, final List<Edge> edges, final ForeignKeys.Resolved key,
      final Object value) {
    for (final Iterator<Edge> each = edges.iterator(); each.hasNext(); ) {
      final RID target = each.next().getIn();
      if (ForeignKeyChecks.holdsReferenced(database, key, target, new Object[] { value })) {
        each.remove();
        found(database, key, value, target);
        return true;
      }
    }
    return false;
  }

  private static Vertex lookup(final DatabaseInternal database, final ForeignKeys.Resolved key, final Object value) {
    final List<RID> found = find(database, key.referencedIndex(), new Object[] { value });
    if (found.isEmpty())
      return null;
    found(database, key, value, found.getFirst());
    return load(database, found.getFirst());
  }

  /** Tells the check of the key which row holds the value, so that it does not look it up again. */
  private static void found(final DatabaseInternal database, final ForeignKeys.Resolved key, final Object value, final RID target) {
    final ForeignKeyChecks checks = database.getTransaction().getIndexChanges().getForeignKeyChecks();
    if (checks != null)
      checks.found(key, new Object[] { value }, target);
  }

  private static List<Edge> list(final Iterable<Edge> edges) {
    final List<Edge> list = new ArrayList<>(1);
    for (final Edge edge : edges)
      list.add(edge);
    return list;
  }

  private static List<RID> find(final DatabaseInternal database, final com.arcadedb.index.TypeIndex index, final Object[] value) {
    final List<RID> found = new ArrayList<>(1);
    try (final IndexCursor cursor = index.get(value)) {
      while (cursor.hasNext()) {
        final RID rid = cursor.next().getIdentity();
        if (load(database, rid) != null)
          found.add(rid);
      }
    } catch (final IllegalArgumentException e) {
      // a value that the types of the index cannot hold is the key of no record
      return List.of();
    }
    return found;
  }

  private static Vertex load(final DatabaseInternal database, final RID rid) {
    try {
      return database.lookupByRID(rid, true) instanceof Vertex vertex ? vertex : null;
    } catch (final RecordNotFoundException e) {
      return null;
    }
  }

  /**
   * Runs the engine's own writes of relationships. No permission is asked: the user writes a column, and the relationship is part of
   * that write.
   */
  private static void maintain(final DatabaseInternal database, final Runnable body) {
    final Boolean outer = MAINTAINING.get();
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    final SecurityDatabaseUser user = context == null ? null : context.getCurrentUser();
    MAINTAINING.set(Boolean.TRUE);
    if (context != null)
      context.setCurrentUser(null);
    try {
      body.run();
    } finally {
      if (context != null)
        context.setCurrentUser(user);
      if (outer == null)
        MAINTAINING.remove();
    }
  }
}
