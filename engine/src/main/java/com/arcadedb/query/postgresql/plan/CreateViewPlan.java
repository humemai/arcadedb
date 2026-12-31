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
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.ast.CreateViewStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.catalog.CommitWitnesses;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Comments;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code CREATE [OR REPLACE] VIEW} (fork issue #491). The query is planned once, here, so that a name that does not exist or a
 * query that cannot run is an error of the statement, as in PostgreSQL; what the plan read (every table and view) is kept with
 * the definition, so that a {@code DROP} of one of them is refused while the view needs it. The view is read only: a write to it is
 * refused with SQLSTATE {@code 55000} ({@link WritePlanner}).
 * <p>
 * {@code OR REPLACE} keeps the columns that the view has, in order and with their names and types, and may add columns at the end,
 * as PostgreSQL allows; any other change is {@code 42P16}.
 */
public final class CreateViewPlan {
  private final Database            database;
  private final RelationalCatalog   catalog;
  private final CreateViewStatement statement;
  /** the definition that this statement replaced, {@code null} when it made a new view */
  private       Views               replaced;
  /** the comment of a dropped view of the same name, which comes back with that view */
  private       String              commentBefore;
  /** the view that this statement made or replaced */
  private       Views               made;

  public CreateViewPlan(final Database database, final RelationalCatalog catalog, final CreateViewStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  /** Takes back the view, for a transaction that is rolled back. */
  public void takeBack() {
    // another session may have replaced or dropped the view since: what it did stays (fork issue #899)
    if (!made.equals(Views.find(database, made.name())))
      return;
    if (replaced != null)
      Views.put(database, replaced);
    else {
      Views.remove(database, made.name());
      Comments.setView(database, made.name(), commentBefore);
    }
  }

  /** The view that the statement made, {@code null} before it ran. */
  public Views made() {
    return made;
  }

  /** The definition that the statement replaced, {@code null} when the view is a new one. */
  public Views replaced() {
    return replaced;
  }

  public PostgreSQLResultSet execute() {
    // asked before anything is looked up, as by CreateTablePlan
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final List<Name> written = statement.name();
    if (written.size() == 2) {
      final String schema = written.get(0).value();
      if ("information_schema".equals(schema) || "pg_catalog".equals(schema))
        throw new PostgreSQLFeatureNotSupportedException("A view in the schema " + schema + " is not supported by the postgresql"
            + " language (" + statement.position() + ")", "Write the name without a schema");
      catalog.requireSchema(CreateTablePlan.identifier(written.get(0)));
    }
    final String name = written.get(written.size() - 1).value();
    if (Sequences.TYPE_NAME.equals(name) || Views.TYPE_NAME.equals(name) || EnumTypes.TYPE_NAME.equals(name)
        || CommitWitnesses.TYPE_NAME.equals(name))
      throw new PostgreSQLFeatureNotSupportedException("A view named " + name + ", which the language keeps its own data in, is not"
          + " supported by the postgresql language (" + statement.position() + ")", "Give the view another name");
    // also ahead of OR REPLACE: a dropped view of the name may come back
    PostgreSQLQueryEngine.requireNameNotHeld(database, name);
    if (EnumTypes.find(database, name) != null)
      throw PostgreSQLEvaluationException.duplicateType(name);
    final Views before = Views.find(database, name);
    // OR REPLACE onto a table is 42809, as in PostgreSQL, before the name is called taken
    if (before == null && statement.orReplace() && exists(written.get(written.size() - 1)))
      throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a view. Hint: Use DROP TABLE to remove a table,"
          + " then create the view");
    if (before == null && exists(written.get(written.size() - 1)))
      throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.TYPE, name);
    // an index is a relation too
    if (before == null && AlterTablePlan.relationNamed(database, name)) {
      if (statement.orReplace() && Sequences.named(database, name) != null)
        throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a view. Hint: Use DROP SEQUENCE to remove the"
            + " sequence, then create the view");
      if (statement.orReplace())
        throw new PostgreSQLEvaluationException("42809", "\"" + name + "\" is not a view. Hint: Use DROP INDEX to remove the index,"
            + " then create the view");
      throw PostgreSQLEvaluationException.duplicateRelation(AlterTablePlan.holderOf(database, name), name);
    }
    if (before != null && !statement.orReplace())
      throw PostgreSQLEvaluationException.duplicateRelation(AlreadyExistsException.Kind.TYPE, name);

    final SelectPlanner planner = new SelectPlanner(database, catalog, Parameters.NONE);
    final QueryPlan plan = planner.planQuery(statement.query());
    final List<String> names = new ArrayList<>();
    final List<String> types = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : plan.columns()) {
      names.add(column.name());
      types.add(column.typeName());
    }
    if (!statement.columns().isEmpty()) {
      if (statement.columns().size() > names.size())
        throw new PostgreSQLEvaluationException("42601", "CREATE VIEW specifies more column names than columns");
      for (int i = 0; i < statement.columns().size(); i++)
        names.set(i, statement.columns().get(i).value());
    }
    final Set<String> seen = new HashSet<>();
    for (final String column : names)
      if (!seen.add(column))
        throw new PostgreSQLEvaluationException("42701", "column \"" + column + "\" specified more than once");
    final List<String> read = planner.relationsRead();
    if (read.contains(name))
      throw new PostgreSQLEvaluationException("42P16", "the view \"" + name + "\" reads itself. Hint: a view cannot refer to itself");
    if (before != null) {
      final int kept = before.columns().size();
      if (names.size() < kept)
        throw new PostgreSQLEvaluationException("42P16", "cannot drop columns from view. Hint: DROP VIEW " + name
            + " and CREATE VIEW it again");
      final int renamed = firstDifference(before.columns(), names);
      if (renamed >= 0)
        throw new PostgreSQLEvaluationException("42P16", "cannot change name of view column \""
            + before.columns().get(renamed) + "\" to \"" + names.get(renamed) + "\". Hint: DROP VIEW " + name
            + " and CREATE VIEW it again");
      final int retyped = firstDifference(before.types(), types);
      if (retyped >= 0)
        throw new PostgreSQLEvaluationException("42P16", "cannot change data type of view column \""
            + before.columns().get(retyped) + "\" from " + ValueInput.shownType(before.types().get(retyped)) + " to "
            + ValueInput.shownType(types.get(retyped))
            + ". Hint: DROP VIEW " + name + " and CREATE VIEW it again");
    }
    replaced = before;
    made = new Views(name, ViewText.withColumnsForStars(database, catalog, statement.queryText()), names, types, read);
    Views.put(database, made);
    if (before == null) {
      commentBefore = Comments.ofView(database, name);
      Comments.setView(database, name, null);
    }
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of("CREATE VIEW " + name))).rowless()
        .withAffectedRows(0);
  }

  /** The first position, among those of {@code before}, where {@code now} differs; -1 when there is none. */
  private static int firstDifference(final List<String> before, final List<String> now) {
    for (int i = 0; i < before.size() && i < now.size(); i++)
      if (!before.get(i).equals(now.get(i)))
        return i;
    return -1;
  }

  /** Whether the name stands for a table already, or for any type. */
  private boolean exists(final Name name) {
    try {
      return catalog.findTable(CreateTablePlan.identifier(name)) != null || database.getSchema().existsType(name.value());
    } catch (final PostgreSQLAmbiguousIdentifierException severalMatch) {
      return true;
    }
  }
}
