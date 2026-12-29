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
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.ast.CommentStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.catalog.Column;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.RegClass;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** {@code COMMENT ON} (fork issue #852): keeps the text in the schema ({@link Comments}). An empty text removes it, as in PostgreSQL. */
public final class CommentPlan {
  private final Database          database;
  private final RelationalCatalog catalog;
  private final CommentStatement  statement;
  private       Runnable          takeBack;
  private       DocumentType      indexedTable;

  /** The table whose index carries this comment, so rollback can move it with a rename. */
  public DocumentType indexedTable() {
    return indexedTable;
  }

  public CommentPlan(final Database database, final RelationalCatalog catalog, final CommentStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  /** Gives the object the comment it had: for a transaction that is rolled back. */
  public void takeBack() {
    takeBack.run();
  }

  public PostgreSQLResultSet execute() {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String comment = statement.comment() == null || statement.comment().isEmpty() ? null : statement.comment();
    final boolean column = statement.kind() == CommentStatement.Kind.COLUMN;
    final List<Name> relation = column || statement.kind() == CommentStatement.Kind.CONSTRAINT
        ? statement.name().subList(0, statement.name().size() - 1) : statement.name();
    if (relation.isEmpty())
      throw new PostgreSQLEvaluationException("42601", "column name must be qualified");
    if (relation.size() > 2)
      throw new PostgreSQLFeatureNotSupportedException("A name with a database is not supported by the postgresql language ("
          + statement.position() + ")", "Write the name without the database");
    if (relation.size() == 2)
      catalog.requireSchema(CreateTablePlan.identifier(relation.getFirst()));
    final Identifier name = CreateTablePlan.identifier(relation.getLast());
    switch (statement.kind()) {
    case INDEX -> commentIndex(name, comment);
    case CONSTRAINT -> commentConstraint(name, comment);
    case SEQUENCE -> commentSequence(name, comment);
    case VIEW -> {
      final Views view = Views.find(database, name.text());
      if (view == null)
        throw notOfThisKind(name, "a view");
      final String before = Comments.ofView(database, view.name());
      takeBack = () -> {
        if (Objects.equals(Comments.ofView(database, view.name()), comment))
          Comments.setView(database, view.name(), before);
      };
      Comments.setView(database, view.name(), comment);
    }
    default -> {
      if (Views.find(database, name.text()) != null)
        throw column ? new PostgreSQLFeatureNotSupportedException("A comment on a column of a view is not supported by the postgresql"
            + " language (" + statement.position() + ")", "Comment on the column of the table that the view reads, or on the view")
            : new PostgreSQLEvaluationException("42809", "\"" + name.text() + "\" is not a table");
      if (catalog.findTable(name) == null && AlterTablePlan.relationThere(database, name.text()))
        throw column ? new PostgreSQLEvaluationException("42809", "cannot set comment on relation \"" + name.text() + "\"")
            : notOfThisKind(name, "a table");
      final Table table = catalog.table(name);
      if (column)
        commentColumn(table, comment);
      else {
        final DocumentType type = table.documentType();
        final String before = Comments.ofTable(type);
        takeBack = () -> withType(type.getName(), now -> {
          if (Objects.equals(Comments.ofTable(now), comment))
            Comments.setTable(now, before);
        });
        Comments.setTable(type, comment);
      }
    }
    }
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("COMMENT ON " + statement.kind()))).rowless()
        .withAffectedRows(0);
  }

  /**
   * The type as it is when the comment is taken back: a statement after this one can have made it or its property again. Each
   * take-back writes only over its own comment, not over one that another session wrote since (fork issue #899).
   */
  private void withType(final String name, final Consumer<DocumentType> change) {
    if (database.getSchema().existsType(name))
      change.accept(database.getSchema().getType(name));
  }

  private void commentColumn(final Table table, final String comment) {
    final Column column = table.column(CreateTablePlan.identifier(statement.name().getLast()));
    final Property property = Comments.property(table, column);
    if (property == null)
      throw new PostgreSQLFeatureNotSupportedException("A comment on the column " + column.name() + ", which the engine keeps outside the"
          + " properties of the table, is not supported by the postgresql language (" + statement.position() + ")",
          "Write it in the comment on the table");
    final String before = Comments.ofColumn(table, column);
    final String type = table.documentType().getName();
    takeBack = () -> withType(type, now -> {
      final Property found = now.getPolymorphicPropertyIfExists(column.property());
      if (found != null && Objects.equals(found.getCustomValue(Comments.KEY), comment))
        Comments.setColumn(found, before);
    });
    Comments.setColumn(property, comment);
  }

  private void commentConstraint(final Identifier name, final String comment) {
    final Table table = catalog.findTable(name);
    final String constraint = statement.name().getLast().value();
    if (table == null) {
      // a view and a sequence have no constraint, and an index is not opened at all
      if (Views.find(database, name.text()) != null || Sequences.named(database, name.text()) != null
          || RegClass.columnSequence(catalog, name.text()) != null)
        throw noConstraint(constraint, name.text());
      if (AlterTablePlan.relationThere(database, name.text()))
        throw new PostgreSQLEvaluationException("42809", "cannot open relation \"" + name.text() + "\"");
      throw new PostgreSQLUndefinedTableException(name.text());
    }
    if (!AlterTablePlan.constraintNames(table).contains(constraint))
      throw noConstraint(constraint, table.name());
    final DocumentType type = table.documentType();
    final String before = Comments.ofConstraint(type, constraint);
    takeBack = () -> withType(type.getName(), now -> {
      if (Objects.equals(Comments.ofConstraint(now, constraint), comment))
        Comments.setConstraint(now, constraint, before);
    });
    Comments.setConstraint(type, constraint, comment);
  }

  private static PostgreSQLEvaluationException noConstraint(final String constraint, final String table) {
    return new PostgreSQLEvaluationException("42704",
        "constraint \"" + constraint + "\" for table \"" + table + "\" does not exist");
  }

  private void commentSequence(final Identifier name, final String comment) {
    final String counter = RegClass.sequenceKey(catalog, name.text());
    if (counter == null)
      throw notOfThisKind(name, "a sequence");
    final String before = Comments.ofSequence(database, counter);
    takeBack = () -> {
      if (Objects.equals(Comments.ofSequence(database, counter), comment))
        Comments.setSequence(database, counter, before);
    };
    Comments.setSequence(database, counter, comment);
  }

  private void commentIndex(final Identifier name, final String comment) {
    for (final Table table : catalog.tables())
      for (final String index : DeclaredIndexes.of(table.documentType()).keySet())
        if (name.quoted() ? index.equals(name.text()) : index.equalsIgnoreCase(name.text())) {
          indexedTable = table.documentType();
          final String before = Comments.ofIndex(table.documentType(), index);
          final String type = table.documentType().getName();
          takeBack = () -> withType(type, now -> {
            if (Objects.equals(Comments.ofIndex(now, index), comment))
              Comments.setIndex(now, index, before);
          });
          Comments.setIndex(table.documentType(), index, comment);
          return;
        }
    if (catalog.tables().stream().anyMatch(table -> ConstraintNames.key(table, name.text()) != null))
      throw new PostgreSQLFeatureNotSupportedException("A comment on the index of a constraint is not supported by the postgresql"
          + " language (" + statement.position() + ")", "Comment on the table, or on an index that CREATE INDEX made");
    throw notOfThisKind(name, "an index");
  }

  /** A table, a view, an index, and a sequence share their names: {@code 42809} when the name is that of another one. */
  private RuntimeException notOfThisKind(final Identifier name, final String kind) {
    return catalog.findTable(name) == null && !AlterTablePlan.relationThere(database, name.text())
        ? new PostgreSQLUndefinedTableException(name.text())
        : new PostgreSQLEvaluationException("42809", "\"" + name.text() + "\" is not " + kind);
  }
}
