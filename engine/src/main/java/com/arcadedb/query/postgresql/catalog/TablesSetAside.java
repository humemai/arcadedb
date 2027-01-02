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
import com.arcadedb.database.Record;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.exception.SchemaException;
import com.arcadedb.graph.Vertex;
import com.arcadedb.log.LogManager;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.schema.Schema;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * The tables that a {@code DROP TABLE} inside a message of several statements set aside (fork issue #339). PostgreSQL runs such a
 * message as one transaction, so a later failure keeps the table. The schema of the engine is not transactional, so the table is
 * renamed to a hidden name, with its buckets and indexes, until the message ends: then it is dropped, or it gets its name back. The
 * catalogs and the checks for a taken name skip a hidden table, so a {@code CREATE TABLE} of the same name in the message gets the
 * names PostgreSQL gives it.
 * <p>
 * A server that stops inside a message leaves the tables set aside, and what happens to them when the database opens is what
 * PostgreSQL does (fork issue #442): the message is one transaction, so a table of a message that did not commit is back under
 * its name, with its rows, and one of a message that did commit is dropped. Each table keeps its name in a custom value of its type,
 * which the schema writes at once, and the transaction of the message writes a marker record that commits with the rest.
 */
public final class TablesSetAside {
  /** The start of the name of a table set aside. */
  public static final String PREFIX = "_postgresql_dropped_";
  /** The type of the markers: one record for each table set aside, which commits or rolls back with the message. */
  public static final String MARKS = PREFIX + "marks";

  private static final String NAME_KEY = "postgresql_dropped_name";
  private static final String HIDDEN   = "hidden";
  private static final Object NEW_TYPE = new Object();
  /** On a link table set aside to be made again as a table of nodes (fork issue #1138), which has its counters. */
  private static final String CONVERTING_KEY = "postgresql_converting";
  /** On the table of nodes, once it is whole: the hidden name of the link table it was made from. */
  public static final String MADE_FROM_KEY = "postgresql_made_from";

  private TablesSetAside() {
  }

  /** Whether the type is a table set aside, which no catalog lists and which holds no name. */
  public static boolean isSetAside(final String typeName) {
    return typeName.startsWith(PREFIX);
  }

  /** Renames the table to a hidden name, with its buckets and indexes, and gives that name, for {@link #markAtCommit}. */
  public static String setAside(final Database database, final DocumentType type) {
    final String hidden = PREFIX + UUID.randomUUID().toString().replace("-", "");
    makeMarks(database);
    type.setCustomValue(NAME_KEY, type.getName());
    type.rename(hidden);
    return hidden;
  }

  /**
   * Sets aside a link table that a table of nodes takes the place of. The same counters serve both.
   */
  public static String setAsideToConvert(final Database database, final DocumentType type) {
    final String hidden = PREFIX + UUID.randomUUID().toString().replace("-", "");
    makeMarks(database);
    final String name = type.getName();
    type.setCustomValue(NAME_KEY, name);
    type.setCustomValue(CONVERTING_KEY, Boolean.TRUE);
    try {
      type.rename(hidden);
    } catch (final RuntimeException e) {
      if (database.getSchema().existsType(name)) {
        type.setCustomValue(NAME_KEY, null);
        type.setCustomValue(CONVERTING_KEY, null);
      }
      throw e;
    }
    return hidden;
  }

  /**
   * Has the commit of {@code transaction}, the outermost one, write the marker of the table, so that it is there after the message
   * committed and not after a stop before that, nor after the commit of a nested level alone (fork issue #864).
   */
  public static void markAtCommit(final Database database, final TransactionContext transaction, final String hidden) {
    // written when the commit starts, so that it is of the transaction that commits and yet no write of the statements: a run of
    // messages that holds one stops being an implicit block once an earlier statement wrote into it
    transaction.addBeforeCommitCallbackIfAbsent(MARKS + hidden, () -> {
      // unless a rollback to a savepoint gave the table its name back
      if (database.getSchema().existsType(hidden))
        database.newDocument(MARKS).set(HIDDEN, hidden).save();
    });
  }

  private static void makeMarks(final Database database) {
    synchronized (NEW_TYPE) {
      if (!database.getSchema().existsType(MARKS))
        database.getSchema().buildDocumentType().withName(MARKS).withTotalBuckets(1).create();
    }
  }

  /** The hidden names that a committed message wrote a marker for. */
  private static Set<String> marked(final Database database) {
    final Set<String> hidden = new HashSet<>();
    if (database.getSchema().existsType(MARKS))
      for (final Iterator<Record> records = database.iterateType(MARKS, false); records.hasNext(); )
        hidden.add(records.next().asDocument().getString(HIDDEN));
    return hidden;
  }

  /** Deletes the markers of tables that are gone, in a transaction of their own. */
  private static void unmark(final Database database, final Set<String> gone) {
    if (gone.isEmpty() || !database.getSchema().existsType(MARKS))
      return;
    database.transaction(() -> {
      for (final Iterator<Record> records = database.iterateType(MARKS, false); records.hasNext(); ) {
        final Record record = records.next();
        if (gone.contains(record.asDocument().getString(HIDDEN)))
          database.deleteRecord(record);
      }
    }, false);
  }

  /**
   * Gives a table set aside its name back.
   *
   * @throws SchemaException when another table has the name by now: the old one stays hidden, with its rows, until that one is gone
   */
  public static void putBack(final Database database, final String hidden, final String name) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(hidden))
      return;
    if (schema.existsType(name))
      throw new SchemaException("The table " + name + " that a failed message dropped cannot get its name back, which another table"
          + " has: it stays as " + hidden);
    final DocumentType type = schema.getType(hidden);
    type.rename(name);
    schema.getType(name).setCustomValue(NAME_KEY, null);
    schema.getType(name).setCustomValue(CONVERTING_KEY, null);
  }

  /**
   * Drops a table set aside, as {@code DROP TABLE} drops one: the rows that an edge of {@code sql} or openCypher holds first, in a
   * transaction of their own, then the type and the counters of its serial and identity columns.
   */
  public static void drop(final Database database, final String hidden) {
    final Schema schema = database.getSchema();
    if (!schema.existsType(hidden)) {
      // a drop that failed after the type was gone
      unmark(database, Set.of(hidden));
      return;
    }
    final boolean converted = schema.getType(hidden).getCustomValue(CONVERTING_KEY) != null;
    if (converted && database.countType(hidden, false) > 0) {
      // a session that wrote the link table while it was set aside: its rows are not dropped
      LogManager.instance().log(TablesSetAside.class, Level.WARNING, "The table %s has rows and is kept", null, hidden);
      return;
    }
    final List<String> counters = converted ? List.of() : Sequences.keysOf(schema.getType(hidden));
    database.transaction(() -> {
      for (final Iterator<Record> records = database.iterateType(hidden, false); records.hasNext(); ) {
        final Record record = records.next();
        if (record.asDocument(true) instanceof Vertex vertex && vertex.getEdges(Vertex.DIRECTION.BOTH).iterator().hasNext())
          database.deleteRecord(record.asDocument(true));
      }
    }, false);
    // before the type, which tells a drop that is tried again which they are
    Sequences.drop(database, counters);
    schema.dropType(hidden);
    unmark(database, Set.of(hidden));
  }

  /**
   * Settles the tables that a server left set aside when it stopped inside a message; nothing is thrown. A table whose message
   * committed is dropped, one whose message did not is given its name back (and stays hidden, with a log line, when another table
   * has the name by now), and one without a recorded name, which an older server left, is dropped.
   */
  public static void dropLeftovers(final Database database) {
    final Set<String> committed = marked(database);
    final Set<String> seen = new HashSet<>();
    for (final DocumentType type : List.copyOf(database.getSchema().getTypes()))
      if (isSetAside(type.getName()) && !MARKS.equals(type.getName()))
        try {
          final String hidden = type.getName();
          seen.add(hidden);
          final Object name = type.getCustomValue(NAME_KEY);
          if (type.getCustomValue(CONVERTING_KEY) != null && name != null && !committed.contains(hidden)) {
            // the table of nodes made from it, under whatever name it has by now
            final DocumentType made = database.getSchema().getTypes().stream()
                .filter(each -> hidden.equals(each.getCustomValue(MADE_FROM_KEY))).findFirst().orElse(null);
            // a table that another one refers to was made whole: the link table cannot take its place again
            if (made != null && (database.countType(made.getName(), false) > 0 || database.getSchema().getTypes().stream()
                .anyMatch(each -> each.getCustomValue(ForeignKey.CUSTOM_KEY) instanceof Object keys && ForeignKey.fromJson(keys.toString())
                    .stream().anyMatch(key -> key.referencedType().equals(made.getName())))
                || database.getSchema().getTypes().stream().anyMatch(each -> each instanceof EdgeType link
                    && (made.getName().equals(EdgeEndpoints.sourceTable(link)) || made.getName().equals(EdgeEndpoints.targetTable(link))))))
              drop(database, hidden);
            else {
              // one that the stop left with nothing in it has no mark yet
              final DocumentType begun = made != null ? made : database.getSchema().getTypeOrNull(name.toString());
              if (begun != null && (made != null || begun.getProperties().isEmpty() && database.countType(begun.getName(), false) == 0))
                database.getSchema().dropType(begun.getName());
              putBack(database, hidden, name.toString());
            }
          } else if (committed.contains(hidden) || name == null)
            drop(database, hidden);
          else
            putBack(database, hidden, name.toString());
        } catch (final RuntimeException e) {
          LogManager.instance().log(TablesSetAside.class, Level.WARNING, "Cannot settle the table %s that a message left set aside", e,
              type.getName());
        }
    // a marker of a message that failed after it wrote one, or of a table that is gone
    try {
      final Set<String> orphans = new HashSet<>(committed);
      orphans.removeAll(seen);
      unmark(database, orphans);
    } catch (final RuntimeException e) {
      LogManager.instance().log(TablesSetAside.class, Level.WARNING, "Cannot delete the markers of tables that are gone", e);
    }
  }
}
