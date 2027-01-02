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

import com.arcadedb.exception.HeapLimitExceededException;
import com.arcadedb.exception.RecordNotFoundException;
import com.arcadedb.exception.RecordVetoedException;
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
import com.arcadedb.security.SecurityHelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The relationships of the foreign keys of one column (fork issue #1137). A key with {@link ForeignKey#hasEdges()} also exists as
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

  /** The rows of one transaction of a change of a whole table, halved while they do not fit its heap budget. */
  private static final int BATCH_ROWS = 5_000;

  /** Set while this thread writes relationships: the user set aside meanwhile, and the context it belongs to. */
  private static final ThreadLocal<Engine>  MAINTAINING = new ThreadLocal<>();
  /** Set while this thread commits a batch of relationships, see {@link #callerRowsOfBatch}. */
  private static final ThreadLocal<Set<Integer>> BATCH = new ThreadLocal<>();
  /** The rows whose relationships this thread is writing: the first one of a row writes the row itself, which is no change of it. */
  private static final ThreadLocal<Set<RID>> SYNCING = ThreadLocal.withInitial(HashSet::new);

  private record Engine(DatabaseContext.DatabaseContextTL context, SecurityDatabaseUser user) {
  }

  /** The time of a callback within the engine's writes, see {@link #asCaller}. */
  public interface CallerScope extends AutoCloseable {
    @Override
    void close();
  }

  private static final CallerScope UNCHANGED = () -> {
  };

  private ForeignKeyRelationships() {
  }

  /**
   * To be held around the triggers and record listeners, which are not the engine's writes: within a write of relationships they run
   * as the writer, with its permissions, and may not write a relationship.
   */
  public static CallerScope asCaller() {
    final Engine engine = MAINTAINING.get();
    if (engine == null)
      return UNCHANGED;
    final DatabaseContext.DatabaseContextTL context = engine.context();
    final SecurityDatabaseUser set = context == null ? null : context.getCurrentUser();
    MAINTAINING.remove();
    if (context != null)
      context.setCurrentUser(engine.user());
    return () -> {
      if (context != null)
        context.setCurrentUser(set);
      MAINTAINING.set(engine);
    };
  }

  /**
   * For the commit of a batch of relationships, the buckets that triggers and listeners wrote rows of in it: the only rows of the
   * caller's that it holds. Null for any other commit.
   */
  public static Set<Integer> callerRowsOfBatch() {
    return MAINTAINING.get() == null ? null : BATCH.get();
  }

  /** Called for every row that is written or deleted, to tell those of the caller apart within a batch. */
  static void noteCallerRow(final Record record) {
    final Set<Integer> buckets = BATCH.get();
    if (buckets != null && MAINTAINING.get() == null && record.getIdentity() != null)
      buckets.add(record.getIdentity().getBucketId());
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
    noteCallerRow(record);
    final ForeignKeys keys = database.getSchema().getEmbedded().getForeignKeys();
    try {
      if (keys.hasRelationships() && record instanceof Vertex vertex && !keys.relationshipsOf(vertex.getType()).isEmpty()) {
        final SecurityDatabaseUser writer = currentUser(database);
        maintain(database, () -> sync(database, record.getIdentity(), Set.of(), writer));
      }
      relink(database);
    } catch (final RuntimeException | Error e) {
      refuseCommit(database, e);
      throw e;
    }
  }

  /**
   * A row written without its relationships is not committed: a statement with a savepoint is taken back to it, else the transaction
   * can only be rolled back.
   */
  private static void refuseCommit(final DatabaseInternal database, final Throwable cause) {
    final TransactionContext tx = database.getTransactionIfExists();
    if (tx == null || !tx.isActive())
      return;
    final StatementSavepoint statement = tx.getActiveStatement();
    if (statement == null)
      tx.setRollbackOnly("the relationships of a foreign key could not follow a row: " + cause.getMessage());
    else if (statement.hasChanges())
      statement.nestedStatementFailed(cause);
  }

  private static SecurityDatabaseUser currentUser(final DatabaseInternal database) {
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    return context == null ? null : context.getCurrentUser();
  }

  /**
   * Whether a relationship is there says whether the referenced table holds a value, so the writer of the value has to be allowed to
   * read that table, as for the check of the key. Asked before the lookup, and for the writer, not for the engine.
   */
  private static void requireRead(final DatabaseInternal database, final SecurityDatabaseUser writer,
      final ForeignKeys.Resolved key) {
    if (writer == null)
      return;
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    context.setCurrentUser(writer);
    try {
      final String table = key.key().referencedType();
      SecurityHelper.requireReadOfTable(database, database.getSchema().getType(table), true, table);
    } finally {
      context.setCurrentUser(null);
    }
  }

  /** Runs the delete of a relationship that goes with its vertex, which the grants of the vertex allow. */
  static boolean asEngine(final DatabaseInternal database, final BooleanSupplier delete) {
    final boolean[] deleted = new boolean[1];
    maintain(database, () -> deleted[0] = delete.getAsBoolean());
    return deleted[0];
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
          if (!holders.isEmpty() || isLinkedToOtherKey(database, rid, key))
            sync(database, rid, Set.of(), null);
      }
    });
  }

  /** Whether the row still has a relationship of the column to a record that is there: the one that lost the key. */
  private static boolean isLinkedToOtherKey(final DatabaseInternal database, final RID rid, final ForeignKeys.Resolved key) {
    final Vertex row = load(database, rid);
    return row != null && !edges(row, key.key().columns().getFirst()).isEmpty();
  }

  /**
   * Makes the relationships of the rows that hold a key value for which there was no referenced row when they were written, and for
   * which the check of the key finds one now: another session committed it meanwhile.
   */
  static void targetFound(final DatabaseInternal database, final ForeignKeys.Resolved key, final Object[] value) {
    maintain(database, () -> {
      for (final RID rid : find(database, key.referringIndex(), value))
        sync(database, rid, Set.of(), null);
    });
  }

  /**
   * The relationships of the column that a vertex holds. Of the managed type only: the edges of a subtype that a user made are the
   * user's.
   */
  private static List<Edge> edges(final Vertex row, final String column) {
    final List<Edge> edges = new ArrayList<>(1);
    for (final Edge edge : row.getEdges(Vertex.DIRECTION.OUT, column))
      if (column.equals(edge.getTypeName()))
        edges.add(edge);
    return edges;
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
          dropUnused(database, column);
    });
  }

  /**
   * Called when nothing can refuse the drop of a type any more: its rows lose their relationships, which are entries of the
   * referenced vertices too. The rows of its subtypes, which stay, lose those of the keys that the type declares, which they inherit
   * no longer. Returns the columns whose edge types can be unused once the type is gone.
   */
  public static List<String> beforeDrop(final DatabaseInternal database, final DocumentType type) {
    final ForeignKeys keys = database.getSchema().getEmbedded().getForeignKeys();
    final List<String> declared = columns(type.getCustomValue(ForeignKey.CUSTOM_KEY));
    final Set<String> all = new LinkedHashSet<>(declared);
    for (final ForeignKeys.Resolved key : keys.relationshipsOf(type))
      all.add(key.key().columns().getFirst());
    if (all.isEmpty())
      return List.of();
    maintain(database, () -> {
      try {
        forEachRow(database, type.getName(), true, rid -> {
          final Vertex row = load(database, rid);
          if (row == null)
            return;
          final boolean own = row.getType() == type;
          final Set<String> lost = new LinkedHashSet<>(own ? all : declared);
          if (!own)
            // but for a column that a key of another type gives the row too
            for (final ForeignKeys.Resolved key : keys.relationshipsOf(row.getType()))
              if (!key.type().equals(type.getName()))
                lost.remove(key.key().columns().getFirst());
          for (final String column : lost)
            if (database.getSchema().existsType(column) && isManaged(database.getSchema().getType(column)))
              for (final Edge edge : edges(load(database, rid), column))
                delete(database, edge);
        }, () -> {
        });
      } catch (final RuntimeException | Error e) {
        // the type stays, so the rows of the batches that were committed get their relationships back
        try {
          syncAll(database, type.getName(), Set.of());
        } catch (final RuntimeException failed) {
          e.addSuppressed(failed);
        }
        throw e;
      }
    });
    return List.copyOf(all);
  }

  private static void syncAll(final DatabaseInternal database, final String typeName, final Set<String> columns) {
    // a transaction that wrote the table while its batches were committed made its relationships without seeing theirs
    forEachRow(database, typeName, true, rid -> sync(database, rid, columns, null),
        () -> database.getSchema().getEmbedded().foreignKeysMadeAnew(typeName));
  }

  /**
   * Changes the relationships of every row of a table. A table can be larger than one transaction can hold, so the rows are taken in
   * batches, each committed in a transaction of its own, while the database is held as it is while an index is built. The caller
   * takes a failure back by running the opposite change. A transaction with writes of its own is the only one that sees them, so its
   * rows are changed in it. {@code afterBatches} runs before the database is let go.
   */
  private static void forEachRow(final DatabaseInternal database, final String typeName, final boolean polymorphic,
      final Consumer<RID> change, final Runnable afterBatches) {
    final TransactionContext tx = database.getTransactionIfExists();
    if (tx != null && tx.isActive() && tx.hasChanges()) {
      try {
        database.transaction(() -> {
          for (final Iterator<Record> rows = database.iterateType(typeName, polymorphic); rows.hasNext(); )
            change.accept(rows.next().getIdentity());
        }, true);
      } catch (final HeapLimitExceededException e) {
        final HeapLimitExceededException hinted = new HeapLimitExceededException(e.getMessage()
            + ". The relationships of a foreign key are made in the transaction that wrote the rows: add the constraint in a "
            + "statement of its own, outside such a transaction");
        hinted.initCause(e);
        throw hinted;
      }
      return;
    }
    database.executeInWriteLock(() -> {
      final List<RID> batch = new ArrayList<>(BATCH_ROWS);
      for (final Iterator<Record> rows = database.iterateType(typeName, polymorphic); rows.hasNext(); ) {
        batch.add(rows.next().getIdentity());
        if (batch.size() == BATCH_ROWS || !rows.hasNext()) {
          commit(database, batch, change);
          batch.clear();
        }
      }
      afterBatches.run();
      return null;
    });
  }

  private static void commit(final DatabaseInternal database, final List<RID> rows, final Consumer<RID> change) {
    final Set<Integer> outer = BATCH.get();
    BATCH.set(new HashSet<>());
    try {
      database.transaction(() -> rows.forEach(change), false, 1);
    } catch (final HeapLimitExceededException e) {
      if (rows.size() == 1)
        throw e;
      commit(database, rows.subList(0, rows.size() / 2), change);
      commit(database, rows.subList(rows.size() / 2, rows.size()), change);
    } finally {
      if (outer == null)
        BATCH.remove();
      else
        BATCH.set(outer);
    }
  }

  /**
   * Drops the edge type of a column that no key uses. Within a transaction, at its end: a rollback to a savepoint brings the
   * constraint back, and cannot take back a dropped file.
   */
  public static void dropUnused(final DatabaseInternal database, final String column) {
    final TransactionContext tx = database.getTransactionIfExists();
    if (tx != null && tx.isActive())
      tx.dropRelationshipTypeAtEnd(column);
    else
      drop(database, column);
  }

  /**
   * Drops the edge types that a transaction left to its end, unless a key uses them again. To be called once the transaction has
   * ended, however it ended.
   */
  static void drop(final DatabaseInternal database, final Collection<String> columns) {
    if (columns != null)
      for (final String column : columns)
        drop(database, column);
  }

  /**
   * A type that still has edges stays: a rollback brought them back, and their files cannot go while the vertices list them. So does
   * one that a user made a subtype of.
   */
  private static void drop(final DatabaseInternal database, final String column) {
    final Schema schema = database.getSchema();
    if (schema.existsType(column) && isManaged(schema.getType(column)) && !isUsed(schema, column, null)
        && schema.getType(column).getSubTypes().isEmpty())
      // counted as the engine: whoever ends the transaction needs no grant on the type
      maintain(database, () -> {
        if (database.countType(column, false) == 0)
          schema.dropType(column);
      });
  }

  /** Refuses the rename of an edge type that a foreign key still maintains, which is found by the name of its column. */
  public static void checkRenamable(final Schema schema, final DocumentType type) {
    if (isManaged(type) && isUsed(schema, type.getName(), null))
      throw new SchemaException("Cannot rename the type '" + type.getName() + "': it holds the relationships of the foreign key column '"
          + type.getName() + "'. Rename the column instead");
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
      if (key.hasEdges())
        columns.add(key.columns().getFirst());
    Collections.sort(columns);
    return columns;
  }

  /**
   * Makes the relationships of one row what its columns say. {@code columns} names edge types to look at beside those of the keys
   * the row has now, whose keys are gone. A column whose key cannot be checked is left as it is.
   */
  private static void sync(final DatabaseInternal database, final RID rid, final Set<String> columns,
      final SecurityDatabaseUser writer) {
    final Vertex row = load(database, rid);
    if (row == null || !SYNCING.get().add(rid))
      return;
    try {
      sync(database, row, columns, writer);
    } finally {
      SYNCING.get().remove(rid);
    }
  }

  private static void sync(final DatabaseInternal database, final Vertex row, final Set<String> columns,
      final SecurityDatabaseUser writer) {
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
      final List<Edge> extra = edges(load(database, rid), column);
      final List<Vertex> missing = new ArrayList<>(1);
      for (final ForeignKeys.Resolved key : each.getValue()) {
        final Object value = load(database, rid).get(column);
        if (value == null)
          continue;
        // a relationship that is right already is kept without looking the key up
        if (!keep(database, extra, key, value)) {
          requireRead(database, writer, key);
          final Vertex target = lookup(database, key, value);
          if (target != null)
            missing.add(target);
          else
            missed(database, key, value);
        }
      }
      for (final Edge edge : extra)
        delete(database, edge);
      for (final Vertex target : missing)
        load(database, rid).newEdge(column, target);
    }
  }

  /** A relationship that a listener keeps would say what its column does not: the write of the column is refused. */
  private static void delete(final DatabaseInternal database, final Edge edge) {
    if (!database.deleteRecordReportingVeto(edge))
      throw RecordVetoedException.ofDelete(edge.getIdentity());
  }

  /** Takes out of {@code edges} the one that leads to the row which holds the key value. */
  private static boolean keep(final DatabaseInternal database, final List<Edge> edges, final ForeignKeys.Resolved key,
      final Object value) {
    for (final Iterator<Edge> each = edges.iterator(); each.hasNext(); ) {
      final RID target = each.next().getIn();
      if (ForeignKeyChecks.holdsReferenced(database, key, target, new Object[] { value })) {
        each.remove();
        return true;
      }
    }
    return false;
  }

  private static Vertex lookup(final DatabaseInternal database, final ForeignKeys.Resolved key, final Object value) {
    final List<RID> found = find(database, key.referencedIndex(), new Object[] { value });
    return found.isEmpty() ? null : load(database, found.getFirst());
  }

  /** Tells the check of the key that no row holds the value yet, see {@link #targetFound}. */
  private static void missed(final DatabaseInternal database, final ForeignKeys.Resolved key, final Object value) {
    final ForeignKeyChecks checks = database.getTransaction().getIndexChanges().getForeignKeyChecks();
    if (checks != null)
      checks.missed(key, new Object[] { value });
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
   * that write. The triggers and listeners that those writes and their reads fire do ask, see {@link #asCaller}.
   */
  private static void maintain(final DatabaseInternal database, final Runnable body) {
    final Engine outer = MAINTAINING.get();
    final DatabaseContext.DatabaseContextTL context = DatabaseContext.INSTANCE.getContext(database.getDatabasePath());
    final SecurityDatabaseUser user = context == null ? null : context.getCurrentUser();
    // a write within a write of the same database has no user left to set aside: the outer one stays the writer
    if (outer == null || outer.context() != context)
      MAINTAINING.set(new Engine(context, user));
    if (context != null)
      context.setCurrentUser(null);
    try {
      body.run();
    } finally {
      if (context != null)
        context.setCurrentUser(user);
      if (outer == null)
        MAINTAINING.remove();
      else
        MAINTAINING.set(outer);
    }
  }
}
