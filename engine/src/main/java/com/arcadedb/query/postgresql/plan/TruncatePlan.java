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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.Document;
import com.arcadedb.database.Record;
import com.arcadedb.graph.Edge;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.StatementGuard;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TruncateStatement;
import com.arcadedb.query.postgresql.catalog.EdgeEndpoints;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.EdgeType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.security.SecurityHelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code TRUNCATE} (fork issue #386) deletes every row of the tables in the transaction of the statement, so a rollback brings
 * them back and a commit keeps them deleted, as in PostgreSQL. It deletes row by row, as {@code DELETE} does, so it takes as long
 * as a {@code DELETE} without {@code WHERE}; the engine has no file that a transaction can swap.
 * <p>
 * A table that a foreign key or a link table of another table refers to is refused with PostgreSQL's {@code 0A000}, whether or not
 * a row refers to it; {@code CASCADE} truncates those tables too, and the ones that refer to them. A user who may not delete the
 * rows of a table may not truncate it: the engine has no {@code TRUNCATE} privilege, and asks for the one {@code DELETE} asks for.
 * {@code RESTART IDENTITY} sets the counters of the serial and identity columns back to their start. They are of no transaction,
 * so the caller gives them their values back when the transaction of the statement does not commit ({@link #restoreCounters}).
 */
public final class TruncatePlan {
  private final Database          database;
  private final RelationalCatalog catalog;
  private final TruncateStatement statement;
  /** The counters that {@code RESTART IDENTITY} set back, each with what gives it its value back. */
  private final Map<String, Runnable> restarted = new LinkedHashMap<>();

  public TruncatePlan(final Database database, final RelationalCatalog catalog, final TruncateStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  /** Empties the tables; the answer has no column and no row. */
  public PostgreSQLResultSet execute() {
    // by type: whether its subtypes go too, which they do unless ONLY is written
    final Map<String, Boolean> tables = new LinkedHashMap<>();
    final Map<String, String> shown = new LinkedHashMap<>();
    for (final TableReference.Table reference : statement.tables()) {
      final List<Name> name = reference.name();
      Views.requireNotView(database, name.get(name.size() - 1).value(), "TRUNCATE");
      final Table table = name.size() == 1 ? catalog.table(CreateTablePlan.identifier(name.get(0)))
          : catalog.table(CreateTablePlan.identifier(name.get(0)), CreateTablePlan.identifier(name.get(1)));
      final DocumentType type = table.documentType();
      // as DELETE does (fork issue #361)
      SecurityHelper.requireReadOfTable((DatabaseInternal) database, type, !reference.only(), name.get(name.size() - 1).value());
      tables.merge(type.getName(), !reference.only(), Boolean::logicalOr);
      shown.putIfAbsent(type.getName(), table.name());
    }
    for (boolean grew = true; grew; ) {
      grew = false;
      for (final DocumentType type : database.getSchema().getTypes()) {
        if (tables.containsKey(type.getName()))
          continue;
        final String referenced = referenced(type, tables.keySet());
        if (referenced == null)
          continue;
        final String referring = ReadPermission.shown(database, type.getName());
        if (!statement.cascade())
          throw new PostgreSQLFeatureNotSupportedException("cannot truncate a table referenced in a foreign key constraint: Table \""
              + referring + "\" references \"" + shown.get(referenced) + "\"",
              "Truncate table \"" + referring + "\" at the same time, or use TRUNCATE ... CASCADE");
        tables.put(type.getName(), true);
        shown.put(type.getName(), referring);
        grew = true;
      }
    }

    final boolean own = !database.isTransactionActive();
    // as in sql, the wrapper of the database begins and commits: on a high availability server its commit reaches the others
    final Database transactions = ((DatabaseInternal) database).getWrappedDatabaseInstance();
    if (own)
      transactions.begin();
    try {
      ((DatabaseInternal) database).getTransaction().holdEarlierForeignKeyChecks();
      // the links first, so that a vertex has none left when it goes
      for (final boolean links : new boolean[] { true, false })
        for (final Map.Entry<String, Boolean> each : tables.entrySet()) {
          if (database.getSchema().getType(each.getKey()) instanceof EdgeType != links)
            continue;
          final List<Record> rows = new ArrayList<>();
          StatementGuard.over(database.iterateType(each.getKey(), each.getValue())).forEachRemaining(rows::add);
          final StatementGuard guard = StatementGuard.current();
          for (final Record row : rows) {
            guard.tick();
            final Document document = row.asDocument(true);
            if (document instanceof Edge edge)
              edge.delete();
            else
              database.deleteRecord(document);
          }
        }
      ((DatabaseInternal) database).getTransaction().checkForeignKeys(tables.keySet());
      // the last moment to stop it: a short write may not have been asked before
      StatementGuard.current().check();
      if (own)
        transactions.commit();
    } catch (final RuntimeException | StackOverflowError thrown) {
      final RuntimeException e = WriteErrors.asException(thrown);
      if (own && database.isTransactionActive())
        try {
          transactions.rollback();
        } catch (final RuntimeException suppressed) {
          e.addSuppressed(suppressed);
        }
      throw WriteErrors.translate(e, database);
    }
    if (statement.restartIdentity())
      // the tables are empty, so nothing may stop what is left
      StatementGuard.unstopped(() -> {
        for (final String type : tables.keySet())
          for (final String key : Sequences.keysOf(database.getSchema().getType(type)))
            if (!restarted.containsKey(key))
              restarted.put(key, Sequences.restart(database, key));
      });
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("TRUNCATE TABLE " + String.join(", ",
        shown.values())))).rowless().withAffectedRows(0);
  }

  /**
   * For a transaction that did not commit: each gives a counter that {@code RESTART IDENTITY} set back the value it had, unless
   * others have used the counter since.
   */
  public Collection<Runnable> restoreCounters() {
    return restarted.values();
  }

  /** The table of {@code tables} that a foreign key or an end of a link table of {@code type} refers to, {@code null} for none. */
  private static String referenced(final DocumentType type, final Set<String> tables) {
    for (final String end : List.of(EdgeEndpoints.SOURCE_KEY, EdgeEndpoints.TARGET_KEY)) {
      final Object value = type.getCustomValue(end);
      if (value != null && tables.contains(value.toString()))
        return value.toString();
    }
    final Object keys = type.getCustomValue(ForeignKey.CUSTOM_KEY);
    if (keys != null)
      for (final ForeignKey key : ForeignKey.fromJson(keys.toString()))
        if (tables.contains(key.referencedType()))
          return key.referencedType();
    return null;
  }
}
