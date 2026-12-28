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
 * {@code CREATE [OR REPLACE] VIEW name [(column, ...)] AS query} ({@code ViewStmt} of {@code gram.y}), fork issue #491: a plain
 * view, a stored query that reads like a table. {@code TEMPORARY}, {@code RECURSIVE}, the options after the name and
 * {@code WITH CHECK OPTION} are refused with SQLSTATE 0A000 before a tree exists.
 *
 * @param position  where the statement starts
 * @param orReplace whether {@code OR REPLACE} is written
 * @param name      the name of the view: one part, or schema and name
 * @param columns   the names after the view name, empty when none is written
 * @param query     the query: a {@link SelectStatement}, a {@link SetOperationStatement} or a {@link WithStatement}
 * @param queryText the text of the query as it was written, which the view keeps
 */
public record CreateViewStatement(SourcePosition position, boolean orReplace, List<Name> name, List<Name> columns,
    Statement query, String queryText) implements Statement {
  public CreateViewStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(queryText, "queryText");
    name = List.copyOf(name);
    columns = List.copyOf(columns);
  }
}
