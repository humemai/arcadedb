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
import com.arcadedb.query.postgresql.PostgreSQLUndefinedTableException;
import com.arcadedb.query.postgresql.ast.AlterOwnerStatement;
import com.arcadedb.query.postgresql.ast.DropStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Identifier;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.RegClass;
import com.arcadedb.security.SecurityDatabaseUser;

import java.util.List;

/**
 * {@code OWNER TO} (fork issue #828), which {@code pg_dump} writes after each object. There are no owners, so it changes nothing and
 * protects nothing, and the role is not looked up. The object has to exist, with the errors of PostgreSQL 18.
 */
public final class AlterOwnerPlan {
  private final Database            database;
  private final RelationalCatalog   catalog;
  private final AlterOwnerStatement statement;

  public AlterOwnerPlan(final Database database, final RelationalCatalog catalog, final AlterOwnerStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.statement = statement;
  }

  public PostgreSQLResultSet execute() {
    ((DatabaseInternal) database).checkPermissionsOnDatabase(SecurityDatabaseUser.DATABASE_ACCESS.UPDATE_SCHEMA);
    final String name = new CreateTablePlan(database, catalog, null).tableName(statement.name(), statement.position());
    final String step = "ALTER " + statement.kind() + " " + name + " OWNER TO: ";
    if (statement.skipped() || !exists(name)) {
      if (statement.ifExists())
        return answer(step + "no such object, nothing to do");
      if (statement.kind() == DropStatement.Kind.TYPE)
        throw new PostgreSQLEvaluationException("42704", "type \"" + name + "\" does not exist");
      throw new PostgreSQLUndefinedTableException(name);
    }
    return answer(step + "there are no owners, nothing to do");
  }

  /**
   * Whether the object exists; one of another kind is {@code 42809}, except that {@code ALTER TABLE} takes every relation, also an
   * index.
   */
  private boolean exists(final String name) {
    final Name written = statement.name().getLast();
    final Identifier relation = CreateTablePlan.identifier(written);
    final boolean table = catalog.findTable(relation) != null;
    final boolean view = Views.find(database, name) != null;
    final boolean sequence = RegClass.isSequence(catalog, relation);
    final boolean found = switch (statement.kind()) {
      case VIEW -> view;
      case SEQUENCE -> sequence;
      case TYPE -> EnumTypes.find(database, name) != null;
      default -> table || view || sequence || AlterTablePlan.relationNamed(database, name);
    };
    // an index is a relation too: no view and no sequence
    if (found || !table && !view && !sequence
        && (statement.kind() == DropStatement.Kind.TYPE || !AlterTablePlan.relationNamed(database, name)))
      return found;
    if (statement.kind() != DropStatement.Kind.TYPE)
      throw new PostgreSQLEvaluationException("42809",
          "\"" + name + "\" is not a " + (statement.kind() == DropStatement.Kind.VIEW ? "view" : "sequence"));
    if (sequence)
      return false;
    throw new PostgreSQLEvaluationException("42809", name + " is a table's row type. Hint: Use ALTER TABLE instead.");
  }

  private static PostgreSQLResultSet answer(final String step) {
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(List.of(step))).rowless().withAffectedRows(0);
  }
}
