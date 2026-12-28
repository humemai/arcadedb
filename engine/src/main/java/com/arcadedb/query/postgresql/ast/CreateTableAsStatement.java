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
package com.arcadedb.query.postgresql.ast;

import java.util.List;
import java.util.Objects;

/**
 * {@code CREATE TABLE [IF NOT EXISTS] name [(column, ...)] AS query [WITH [NO] DATA]} ({@code CreateAsStmt} of {@code gram.y}) and
 * {@code SELECT ... INTO name ...}, which PostgreSQL treats as the same statement (fork issue #486): a table with the columns of the
 * query, their types and, unless {@code WITH NO DATA}, its rows. The table has no key. {@code TEMP}, {@code UNLOGGED} and the
 * options of the table are refused with SQLSTATE 0A000 before a tree exists.
 *
 * @param position    where the statement starts
 * @param table       the name of the new table: one part, or schema and name
 * @param ifNotExists whether a table of that name makes the statement do nothing
 * @param columns     the names after the table name, empty when none is written
 * @param query       the query: a {@link SelectStatement}, a {@link SetOperationStatement} or a {@link WithStatement}
 * @param withData    false for {@code WITH NO DATA}: the table is made and stays empty
 */
public record CreateTableAsStatement(SourcePosition position, List<Name> table, boolean ifNotExists, List<Name> columns,
    Statement query, boolean withData) implements Statement {
  public CreateTableAsStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(query, "query");
    table = List.copyOf(table);
    columns = List.copyOf(columns);
  }
}
