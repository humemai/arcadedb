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
 * {@code MERGE INTO [ONLY] table [[AS] alias] USING source ON condition when [...]}: {@code MergeStmt} of {@code gram.y} (fork
 * issue #391). {@code RETURNING} is refused with SQLSTATE 0A000, so a merge returns no rows.
 *
 * @param table  the table that changes
 * @param source the {@code USING} item: a table, a query in parentheses with an alias, or a join
 * @param on     the join condition
 * @param whens  the {@code WHEN} clauses in the order written: the first one that applies to a row decides what happens to it
 */
public record MergeStatement(SourcePosition position, TableReference.Table table, TableReference source, Expression on,
                             List<When> whens) implements WriteStatement {
  public MergeStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(table, "table");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(on, "on");
    whens = List.copyOf(whens);
    if (whens.isEmpty())
      throw new IllegalArgumentException("A MERGE has at least one WHEN clause");
  }

  @Override
  public List<SelectItem> returning() {
    return List.of();
  }

  public enum Match {
    /** {@code WHEN MATCHED}: a row of the source that a row of the table matches. */
    MATCHED,
    /** {@code WHEN NOT MATCHED [BY TARGET]}: a row of the source that no row of the table matches. */
    NOT_MATCHED_BY_TARGET,
    /** {@code WHEN NOT MATCHED BY SOURCE}: a row of the table that no row of the source matches. */
    NOT_MATCHED_BY_SOURCE
  }

  /**
   * One {@code WHEN} clause.
   *
   * @param condition the {@code AND} condition, or {@code null}
   */
  public record When(SourcePosition position, Match match, Expression condition, Action action) implements Node {
    public When {
      Objects.requireNonNull(position, "position");
      Objects.requireNonNull(match, "match");
      Objects.requireNonNull(action, "action");
    }
  }

  /** What a clause does. */
  public sealed interface Action permits Update, Delete, Insert, DoNothing {
  }

  /** {@code UPDATE SET column = value [, ...]} */
  public record Update(List<UpdateStatement.Assignment> assignments) implements Action {
    public Update {
      assignments = List.copyOf(assignments);
    }
  }

  /** {@code DELETE} */
  public record Delete() implements Action {
  }

  /**
   * {@code INSERT [(column, ...)] VALUES (value, ...)}, or {@code INSERT DEFAULT VALUES} with no values.
   *
   * @param columns the column list, empty when there is none
   * @param values  the values, empty for {@code DEFAULT VALUES}
   */
  public record Insert(List<Name> columns, List<WriteValue> values, boolean defaultValues) implements Action {
    public Insert {
      columns = List.copyOf(columns);
      values = List.copyOf(values);
    }
  }

  /** {@code DO NOTHING} */
  public record DoNothing() implements Action {
  }
}
