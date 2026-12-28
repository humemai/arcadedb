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
 * {@code COMMENT ON} a table, a column, a view, an index, a constraint, or a sequence ({@code CommentStmt} of {@code gram.y}), fork issue #852.
 *
 * @param position where the statement starts
 * @param kind     what the comment is on
 * @param name     the name as written; for a column the last part is the column, and for a constraint the last part is the
 *                 constraint and the parts before it are its table
 * @param comment  the text, {@code null} for {@code IS NULL}, which removes the comment
 */
public record CommentStatement(SourcePosition position, Kind kind, List<Name> name, String comment) implements Statement {
  /** What a comment can be on. */
  public enum Kind {
    TABLE, COLUMN, VIEW, INDEX, CONSTRAINT, SEQUENCE
  }

  public CommentStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(kind, "kind");
    name = List.copyOf(name);
  }
}
