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
import com.arcadedb.query.postgresql.ast.MaintenanceStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.query.postgresql.catalog.UndeclaredColumns;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code VACUUM} and {@code ANALYZE} (fork issue #386) look up the tables and columns they name, as PostgreSQL does. In PostgreSQL
 * neither changes an answer: {@code VACUUM} gives space back and {@code ANALYZE} gathers the statistics of the planner. The engine
 * gives back the space of deleted records itself, and the planner of the language chooses by the indexes, not by statistics, so
 * {@code VACUUM} changes nothing, and {@code ANALYZE} only reads the undeclared properties of the records again (fork issue
 * #1096).
 */
public final class MaintenancePlan {
  private final RelationalCatalog    catalog;
  private final MaintenanceStatement statement;

  public MaintenancePlan(final RelationalCatalog catalog, final MaintenanceStatement statement) {
    this.catalog = catalog;
    this.statement = statement;
  }

  /** The tables that the statement names, every table when it names none. */
  public List<Table> tables() {
    return statement.targets().isEmpty() ? catalog.tables() : statement.targets().stream().map(this::table).toList();
  }

  private Table table(final MaintenanceStatement.Target target) {
    final List<Name> name = target.table().name();
    return name.size() == 1 ? catalog.table(CreateTablePlan.identifier(name.get(0)))
        : catalog.table(CreateTablePlan.identifier(name.get(0)), CreateTablePlan.identifier(name.get(1)));
  }

  /**
   * The answer has no column and no row. As in PostgreSQL, a table that the user may not analyze is skipped with a warning, and
   * its columns are not looked up.
   */
  public PostgreSQLResultSet execute(final Database database) {
    final List<String> plan = new ArrayList<>();
    plan.add(statement.kind()
        + (statement.analyze() ? ": the columns of undeclared properties are read again, the engine keeps no planner statistics"
        : ": nothing to do, the engine keeps no planner statistics and gives back the space of deleted records itself"));
    for (final MaintenanceStatement.Target target : statement.targets()) {
      final Table table = table(target);
      if (!UndeclaredColumns.mayAnalyze(database, table.documentType())) {
        plan.add("WARNING: permission denied to " + (statement.analyze() ? "analyze" : "vacuum") + " \""
            + target.table().name().getLast().value() + "\", skipping it");
        continue;
      }
      for (final Name column : target.columns())
        table.column(CreateTablePlan.identifier(column));
    }
    return new PostgreSQLResultSet(List.of(), new PostgreSQLResultSet.Plan(plan)).rowless().withAffectedRows(0);
  }
}
