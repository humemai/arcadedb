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
import com.arcadedb.query.postgresql.ast.CreateTableAsStatement;
import com.arcadedb.query.postgresql.ast.CreateTableStatement;
import com.arcadedb.query.postgresql.ast.InsertStatement;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SelectItem;
import com.arcadedb.query.postgresql.ast.SelectStatement;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code CREATE TABLE ... AS query} and {@code SELECT ... INTO} (fork issue #486). The query is planned first, so that an error in
 * it is the error of the statement and nothing is made; its columns give the columns of the table (their names, or the names the
 * statement lists, and their types), the table is made as {@code CREATE TABLE} makes one, and the rows go in as an
 * {@code INSERT ... SELECT} writes them, so every rule of that statement holds, but one at a time as the query finds them. The table has no key and no default, as in
 * PostgreSQL. A {@code numeric(p,s)} or {@code varchar(n)} of the query is a plain {@code numeric} or {@code varchar} column.
 */
public final class CreateTableAsPlan {
  private final Database                database;
  private final RelationalCatalog       catalog;
  private final Parameters              parameters;
  private final CreateTableAsStatement  statement;
  private       DocumentType            created;

  public CreateTableAsPlan(final Database database, final RelationalCatalog catalog, final Parameters parameters,
      final CreateTableAsStatement statement) {
    this.database = database;
    this.catalog = catalog;
    this.parameters = parameters;
    this.statement = statement;
  }

  /** The type that {@link #execute} made, {@code null} before it and when the table was there ({@code IF NOT EXISTS}). */
  public DocumentType created() {
    return created;
  }

  public PostgreSQLResultSet execute() {
    final QueryPlan plan = new SelectPlanner(database, catalog, parameters).planQuery(statement.query());
    final List<String> names = new ArrayList<>();
    final List<String> types = new ArrayList<>();
    for (final PostgreSQLResultSet.Column column : plan.columns()) {
      names.add(column.name());
      types.add(column.typeName());
    }
    if (statement.columns().size() > names.size())
      throw new PostgreSQLEvaluationException("42601", "CREATE TABLE AS specifies too many column names");
    for (int i = 0; i < statement.columns().size(); i++)
      names.set(i, statement.columns().get(i).value());
    final Set<String> seen = new HashSet<>();
    for (final String column : names)
      if (!seen.add(column))
        throw new PostgreSQLEvaluationException("42701", "column \"" + column + "\" specified more than once");

    final var position = statement.position();
    final List<CreateTableStatement.Column> columns = new ArrayList<>();
    final List<Name> columnNames = new ArrayList<>();
    for (int i = 0; i < names.size(); i++) {
      final Name name = new Name(position, names.get(i), true);
      columnNames.add(name);
      columns.add(new CreateTableStatement.Column(position, name, typeOf(position, types.get(i)), List.of()));
    }
    final CreateTablePlan make = new CreateTablePlan(database, catalog, new CreateTableStatement(position, statement.table(),
        statement.ifNotExists(), columns, List.of()));
    final PostgreSQLResultSet made = make.execute();
    created = make.created();
    if (created == null || !statement.withData())
      return made;

    // the table is there now: the catalog that planned the query does not know it
    final RelationalCatalog fresh = RelationalCatalog.of(database);
    final InsertStatement insert = new InsertStatement(position,
        new TableReference.Table(position, statement.table(), false, null), List.of(),
        new InsertStatement.Query(position, asSelect(position, columnNames), true), null, List.of());
    return new WritePlanner(database, fresh, parameters).planFill(insert).execute(database);
  }

  /** The query as the {@code SELECT} that an {@code INSERT} reads: itself, or a read of it as a derived table. */
  private SelectStatement asSelect(final com.arcadedb.query.postgresql.ast.SourcePosition position, final List<Name> columnNames) {
    if (statement.query() instanceof SelectStatement select && statement.columns().isEmpty())
      return select;
    final Name alias = new Name(position, "ctas", true);
    return new SelectStatement(position, false, List.of(), List.of(new SelectItem.Star(position, List.of())),
        List.of(new TableReference.Subquery(position, statement.query(), alias, columnNames, false)), null, List.of(), null,
        List.of(), null, null);
  }

  /** The column type that the engine writes for the type name of a column of the query. */
  private static TypeName typeOf(final com.arcadedb.query.postgresql.ast.SourcePosition position, final String name) {
    // a string literal or NULL in the select list has no type until it meets one: PostgreSQL makes it text
    final String type = "unknown".equals(name) ? "text" : name;
    return type.startsWith("_") ? new TypeName(position, List.of(type.substring(1)), List.of(), null, 1)
        : new TypeName(position, List.of(type), List.of(), null, 0);
  }
}
