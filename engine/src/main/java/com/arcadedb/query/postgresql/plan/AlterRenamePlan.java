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
import com.arcadedb.exception.SchemaException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.ast.AlterRenameStatement;
import com.arcadedb.query.postgresql.ast.AlterTableStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code ALTER INDEX ... RENAME TO} and {@code ALTER VIEW ... RENAME TO} (fork issue #960). As in PostgreSQL, the index of a key and
 * its constraint are one name, and {@code ALTER INDEX} takes a table or a view too. A view holds its query as text, so a view that
 * another one reads keeps its name.
 */
public final class AlterRenamePlan {
  private final Database             database;
  private final RelationalCatalog    catalog;
  private final AlterRenameStatement statement;
  private       Runnable             takeBack;

  public AlterRenamePlan(final Database database, final RelationalCatalog catalog, final AlterRenameStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  /**
   * The {@code ALTER TABLE} that does the rename of a table or of the index of a constraint, {@code null} when the statement renames
   * neither.
   */
  public AlterTableStatement asAlterTable() {
    if (!statement.index() || statement.skipped())
      return null;
    final String name = name();
    final Name written = statement.name().getLast();
    final Table table = catalog.findTable(CreateTablePlan.identifier(written));
    if (table != null && table.documentType().getName().equals(name))
      return alterTable(statement.name(), new AlterTableStatement.RenameTable(statement.to()));
    if (declaredIndex() != null)
      return null;
    for (final Table keyed : catalog.tables()) {
      final Table.Key key = ConstraintNames.key(keyed, name);
      if (key != null) {
        // the ALTER TABLE names the table, which a user who may not read it did not write
        if (!ReadPermission.granted(database, keyed.documentType().getName()))
          throw new SecurityException("permission denied for index " + name);
        return alterTable(List.of(new Name(written.position(), keyed.documentType().getName(), true)),
            new AlterTableStatement.RenameConstraint(new Name(written.position(), key.name(), true), statement.to()));
      }
    }
    // the name in another case than the one of the table, as an unquoted name may be written
    return table == null ? null : alterTable(statement.name(), new AlterTableStatement.RenameTable(statement.to()));
  }

  private AlterTableStatement alterTable(final List<Name> table, final AlterTableStatement.Action action) {
    return new AlterTableStatement(statement.position(), table, false, List.of(action));
  }

  /** Takes the rename back, {@code null} when the statement changed nothing: for a transaction that is rolled back. */
  public Runnable takeBack() {
    return takeBack;
  }

  /** Another table, view, or constraint created in the same transaction may still have the original name. */
  public record UndoIndexRename(Database database, DocumentType table, String from, Runnable back) implements Runnable {
    public boolean mayRecoverNameAfter(final DocumentType pending) {
      // A table that survived its own rollback keeps the name. An unrelated restore cannot release it.
      // For a view, sequence, or constraint the owner may be unknown, so wait while the name is taken.
      final DocumentType holder = database.getSchema().getTypeOrNull(from);
      return holder != null ? holder == pending : AlterTablePlan.relationThere(database, from);
    }

    @Override
    public void run() {
      back.run();
    }
  }

  public PostgreSQLResultSet execute() {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String kind = statement.index() ? "INDEX" : "VIEW";
    if (statement.skipped())
      return answer("ALTER " + kind + ": no such relation, nothing to do");
    final String name = name();
    final String to = statement.to().value();
    final DocumentType indexed = statement.index() ? declaredIndex() : null;
    final Views view = Views.find(database, name);
    if (indexed == null && view == null) {
      final boolean other = AlterTablePlan.relationThere(database, name)
          || catalog.findTable(CreateTablePlan.identifier(statement.name().getLast())) != null;
      if (other)
        throw statement.index() ? new PostgreSQLFeatureNotSupportedException("ALTER INDEX of a relation that is no index that"
            + " CREATE INDEX or a constraint named is not supported by the postgresql language (" + statement.position() + ")",
            "Drop it and make it again under the new name")
            : new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a view");
      if (statement.ifExists())
        return answer("ALTER " + kind + ": relation \"" + name + "\" does not exist, nothing to do");
      throw new PostgreSQLUndefinedTableException(name);
    }
    if (!statement.index() && view == null)
      throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a view");
    if (indexed != null)
      return PostgreSQLQueryEngine.withIndexGuard(database, Map.of(indexed.getName(), indexed),
          () -> rename(kind, name, to, indexed, view));
    return rename(kind, name, to, null, view);
  }

  private PostgreSQLResultSet rename(final String kind, final String name, final String to, final DocumentType indexed,
      final Views view) {
    final String from = indexed == null ? null : indexName(indexed, name);
    if (indexed != null && from == null)
      throw new PostgreSQLEvaluationException("55P03", "the index changed during schema lookup");
    if (indexed != null)
      PostgreSQLQueryEngine.requireSettledIndexes(database, indexed);
    PostgreSQLQueryEngine.requireNameNotHeld(database, to);
    if (AlterTablePlan.relationNamed(database, to))
      throw PostgreSQLEvaluationException.duplicateRelation(AlterTablePlan.holderOf(database, to), to);
    if (indexed != null)
      renameIndex(indexed, from, to);
    else
      renameView(view, to);
    return answer("ALTER " + kind + " " + name + " RENAME TO " + to);
  }

  private String name() {
    return new CreateTablePlan(database, catalog, null).tableName(statement.name(), statement.position());
  }

  /**
   * The table that holds the name of an index that {@code CREATE INDEX} named, {@code null} when none does. A name of exactly these
   * letters goes before one that differs in case, whether it is that of another index or of a constraint.
   */
  private DocumentType declaredIndex() {
    final String name = name();
    for (final Table table : catalog.tables())
      if (DeclaredIndexes.of(table.documentType()).containsKey(name))
        return table.documentType();
    for (final Table table : catalog.tables()) {
      final Table.Key key = ConstraintNames.key(table, name);
      if (key != null && key.name().equals(name))
        return null;
    }
    for (final Table table : catalog.tables())
      if (indexName(table.documentType(), name) != null)
        return table.documentType();
    return null;
  }

  private String indexName(final DocumentType type, final String name) {
    if (DeclaredIndexes.of(type).containsKey(name))
      return name;
    if (!statement.name().getLast().quoted())
      for (final String index : DeclaredIndexes.of(type).keySet())
        if (index.equalsIgnoreCase(name))
          return index;
    return null;
  }

  private void renameIndex(final DocumentType type, final String from, final String to) {
    final String table = type.getName();
    // Rollback needs both the old name free and the new name still attached to this index.
    PostgreSQLQueryEngine.holdName(database, from);
    PostgreSQLQueryEngine.holdPendingIndex(database, type, to);
    move(type, from, to);
    final Runnable undoTracking = PostgreSQLQueryEngine.trackIndexRename(database, type, from, to);
    takeBack = new UndoIndexRename(database, type, from, () -> {
      if (database.getSchema().existsType(table)) {
        final DocumentType now = database.getSchema().getType(table);
        if (DeclaredIndexes.of(now).containsKey(to) && !AlterTablePlan.relationThere(database, from)) {
          move(now, to, from);
          undoTracking.run();
        }
      }
    });
  }

  /** The names stay in their order, and the comment goes with its index. */
  private static void move(final DocumentType type, final String from, final String to) {
    final Map<String, DeclaredIndexes.Index> renamed = new LinkedHashMap<>();
    DeclaredIndexes.of(type).forEach((name, index) -> renamed.put(name.equals(from) ? to : name, index));
    final String comment = Comments.ofIndex(type, from);
    DeclaredIndexes.write(type, renamed);
    Comments.setIndex(type, from, null);
    Comments.setIndex(type, to, comment);
  }

  private void renameView(final Views view, final String to) {
    final String from = view.name();
    for (final Views other : Views.all(database))
      if (other.depends().contains(from))
        throw new PostgreSQLFeatureNotSupportedException("A rename of a view that the view " + other.name()
            + " reads is not supported by the postgresql language (" + statement.position() + ")",
            "Drop " + other.name() + ", rename, and create it again");
    if (Views.TYPE_NAME.equals(to) || to.startsWith("@"))
      throw new SchemaException("A view cannot be named " + to);
    // the old name stays taken until the transaction ends, so that a rollback never leaves two relations of one name
    PostgreSQLQueryEngine.holdName(database, from);
    move(view, to);
    takeBack = () -> {
      final Views now = Views.find(database, to);
      if (now != null && Views.find(database, from) == null && !database.getSchema().existsType(from))
        move(now, from);
    };
  }

  private void move(final Views view, final String to) {
    final String comment = Comments.ofView(database, view.name());
    Views.put(database, new Views(to, view.query(), view.columns(), view.types(), view.depends()));
    Views.remove(database, view.name());
    Comments.setView(database, view.name(), null);
    Comments.setView(database, to, comment);
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }
}
