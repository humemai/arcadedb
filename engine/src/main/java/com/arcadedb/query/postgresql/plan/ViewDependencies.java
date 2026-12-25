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
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;

import java.util.ArrayList;
import java.util.List;

/**
 * The views that depend on one column of a table, or on its primary key (fork issue #555). PostgreSQL records what a view reads
 * and refuses to drop or retype it; here the definition is the text of the query, so the test is made by planning it again against
 * a catalog without the column: a view that fails to plan, or that plans to other columns, reads it. Without the primary key,
 * a {@code GROUP BY} query that reads the other columns of the table through it fails with {@code 42803}, as PostgreSQL's
 * {@code check_functional_grouping} records a dependency on the key for exactly those. A view that fails to plan as it is does not
 * count: it depends on nothing that this statement changes.
 */
final class ViewDependencies {
  private ViewDependencies() {
  }

  /** The views that read the column of the table, directly or through another view. */
  static List<String> readingColumn(final Database database, final RelationalCatalog catalog, final String table,
      final String column) {
    return depending(database, catalog, table, column);
  }

  /** The views that rely on the primary key of the table to group. */
  static List<String> relyingOnPrimaryKey(final Database database, final RelationalCatalog catalog, final String table) {
    return depending(database, catalog, table, null);
  }

  private static List<String> depending(final Database database, final RelationalCatalog catalog, final String table,
      final String column) {
    final List<String> found = new ArrayList<>();
    RelationalCatalog without = null;
    for (final Views view : Views.all(database)) {
      if (!view.depends().contains(table))
        continue;
      final List<String> now = columns(database, catalog, view);
      if (now == null)
        continue;
      if (without == null)
        without = catalog.hiding(table, column);
      if (!now.equals(columns(database, without, view)))
        found.add(view.name());
    }
    return found;
  }

  /** The names of the columns that the query of the view plans to, {@code null} when it does not plan. */
  private static List<String> columns(final Database database, final RelationalCatalog catalog, final Views view) {
    try {
      return new SelectPlanner(database, catalog.asMade(), Parameters.NONE).planQuery(StatementParser.parse(view.query())).columns().stream()
          .map(column -> column.name()).toList();
    } catch (final RuntimeException e) {
      return null;
    }
  }
}
