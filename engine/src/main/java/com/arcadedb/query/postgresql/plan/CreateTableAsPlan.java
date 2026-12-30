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
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SourcePosition;
import com.arcadedb.query.postgresql.ast.TableReference;
import com.arcadedb.query.postgresql.ast.TypeName;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.eval.ValueInput;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.postgresql.plan.join.RowStore;
import com.arcadedb.schema.DocumentType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code CREATE TABLE ... AS query} and {@code SELECT ... INTO} (fork issue #486). The query is planned first, so that an error in
 * it is the error of the statement and nothing is made; its columns give the columns of the table (their names, or the names the
 * statement lists, and their types), the table is made as {@code CREATE TABLE} makes one, and the rows go in as an
 * {@code INSERT ... SELECT} writes them. The query runs before the table is made, its rows in memory or in a temporary file: a table
 * is there at once, also for other sessions, so an error of the query must come before it (fork issue #750). The table has no key
 * and no default, as in PostgreSQL. A {@code numeric(p,s)} or {@code varchar(n)} of the query is a plain {@code numeric} or
 * {@code varchar} column.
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
    for (int i = 0; i < names.size(); i++) {
      final Name name = new Name(position, names.get(i), true);
      columns.add(new CreateTableStatement.Column(position, name, typeOf(position, types.get(i), plan.outputTypes().get(i)), List.of()));
    }
    final CreateTablePlan make = new CreateTablePlan(database, catalog, new CreateTableStatement(position, statement.table(),
        statement.ifNotExists(), columns, List.of()));
    if (!statement.withData()) {
      final PostgreSQLResultSet made = make.execute();
      created = make.created();
      return made;
    }

    final TemporaryFiles files = parameters.temporaryFiles();
    final long capBytes = BuildMemory.configuredCapBytes();
    final String holder = "the query of a CREATE TABLE AS";
    final String hint = "its rows go to temporary files only when arcadedb.postgresql.temporaryFileLimit is not 0, the data is not "
        + "encrypted, and the file can keep the values of the rows; make the table from a part of the rows and insert the others, or "
        + "raise the cap with the JVM property " + BuildMemory.CAP_PROPERTY + " (MiB)";
    try (final RowStore rows = new RowStore(files, files != null && files.enabled() ? new BuildMemory(capBytes, holder, hint)
        : BuildMemory.ofAnswer(capBytes, holder, hint))) {
      final PostgreSQLResultSet made = make.execute(() -> {
        WritePlanner.forEachRow(plan, parameters, rows::add);
        rows.finish();
      });
      created = make.created();
      if (created == null)
        return made;
      // the table is there now: the catalog that planned the query does not know it
      return new WritePlanner(database, RelationalCatalog.of(database), parameters).planFill(
          new TableReference.Table(position, statement.table(), false, null), plan.outputTypes().toArray(PgType[]::new), rows).execute(database);
    }
  }

  /** The column type that the engine writes for the type name of a column of the query. */
  private static TypeName typeOf(final SourcePosition position, final String name, final PgType kind) {
    // the name of an enum type may begin as the one of an array
    if (kind == PgType.ENUM)
      return new TypeName(position, List.of("public", name), List.of(), null, 0);
    // a string literal or NULL in the select list has no type until it meets one: PostgreSQL makes it text
    // A name returned by current_schema or current_schemas is stored as text, like other identifier strings.
    final String type = switch (name) {
    case "unknown", "name" -> "text";
    case "_name" -> "_text";
    default -> name;
    };
    if (ValueInput.isEnumArray(type))
      return new TypeName(position, List.of(ValueInput.enumElement(type)), List.of(), null, 1);
    return type.startsWith("_") ? new TypeName(position, List.of(type.substring(1)), List.of(), null, 1)
        : new TypeName(position, List.of(type), List.of(), null, 0);
  }
}
