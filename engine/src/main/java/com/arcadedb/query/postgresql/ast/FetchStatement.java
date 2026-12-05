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

import java.util.Objects;

/**
 * {@code FETCH} and {@code MOVE} of a cursor ({@code FetchStmt} of {@code gram.y}), fork issue #392.
 *
 * @param position  where the statement starts
 * @param move      true for {@code MOVE}, which moves the cursor and returns no row
 * @param direction how the cursor moves
 * @param count     the number of rows, or the row number for {@code ABSOLUTE} and the offset for {@code RELATIVE}; unused for the
 *                  directions that take none. A count of {@code ALL} is {@link #ALL}
 * @param name      the name of the cursor
 */
public record FetchStatement(SourcePosition position, boolean move, Direction direction, long count, Name name)
    implements Statement {
  /** The count of {@code FORWARD ALL}, {@code BACKWARD ALL} and {@code ALL}: every row there is. */
  public static final long ALL = Long.MAX_VALUE;

  public enum Direction {
    NEXT, PRIOR, FIRST, LAST, ABSOLUTE, RELATIVE, FORWARD, BACKWARD
  }

  public FetchStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(direction, "direction");
    Objects.requireNonNull(name, "name");
  }
}
