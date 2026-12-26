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
 * {@code INSERT INTO table [AS alias] [(column, ...)] [OVERRIDING ... VALUE] source [ON CONFLICT ...] [RETURNING ...]}:
 * {@code InsertStmt} of {@code gram.y}. A {@code WITH} in front of it is a
 * {@link WithWriteStatement}.
 *
 * @param table      the table, with its alias if it has one ({@code only} is always false: {@code INSERT INTO ONLY} is not syntax)
 * @param columns    the column list; empty when the statement has none, which means every column in the declared order
 * @param source     where the rows come from
 * @param onConflict the {@code ON CONFLICT} clause, {@code null} when there is none
 * @param returning  the {@code RETURNING} list, empty when there is none
 */
public record InsertStatement(SourcePosition position, TableReference.Table table, List<Name> columns, Overriding overriding,
                              Source source, OnConflict onConflict, List<SelectItem> returning) implements WriteStatement {
  public InsertStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(table, "table");
    Objects.requireNonNull(overriding, "overriding");
    Objects.requireNonNull(source, "source");
    columns = List.copyOf(columns);
    returning = List.copyOf(returning);
  }

  /**
   * {@code ON CONFLICT [(column, ...)] DO NOTHING} or {@code ON CONFLICT (column, ...) DO UPDATE SET ... [WHERE ...]}: {@code
   * OnConflictClause} of {@code gram.y} for a target of plain columns or {@code ON CONSTRAINT name}, without an index predicate and
   * an expression or a collation in the target, which are refused with SQLSTATE 0A000.
   *
   * @param target      the columns that name the unique index; empty when there is no target or the target is a constraint
   * @param constraint  the name after {@code ON CONSTRAINT}, {@code null} when the target is not a constraint (fork issue #246)
   * @param assignments the {@code SET} items of {@code DO UPDATE}; empty for {@code DO NOTHING}
   * @param where       the condition of {@code DO UPDATE}, or {@code null}
   */
  public record OnConflict(SourcePosition position, List<Name> target, Expression predicate, Name constraint,
                           List<UpdateStatement.Assignment> assignments, Expression where) implements Node {
    public OnConflict {
      Objects.requireNonNull(position, "position");
      target = List.copyOf(target);
      if (predicate != null && target.isEmpty())
        throw new IllegalArgumentException("an index predicate goes with a column list");
      if (constraint != null && !target.isEmpty())
        throw new IllegalArgumentException("ON CONSTRAINT has no column list");
      assignments = List.copyOf(assignments);
      if (assignments.isEmpty() && where != null)
        throw new IllegalArgumentException("DO NOTHING has no WHERE");
    }

    public boolean doNothing() {
      return assignments.isEmpty();
    }
  }

  /** {@code OVERRIDING { SYSTEM | USER } VALUE}: what becomes of a value written for an identity column. */
  public enum Overriding {
    NONE, SYSTEM_VALUE, USER_VALUE
  }

  /** The rows of an {@code INSERT}. */
  public sealed interface Source extends Node {
  }

  /** {@code DEFAULT VALUES}: one row of the default of every column. */
  public record DefaultValues(SourcePosition position) implements Source {
    public DefaultValues {
      Objects.requireNonNull(position, "position");
    }
  }

  /**
   * {@code VALUES (...), (...)}: one list of values per row, every list as long as the first (the parser checks that: PostgreSQL
   * does too, as a syntax-level error of the VALUES list).
   */
  public record Values(SourcePosition position, List<List<WriteValue>> rows) implements Source {
    public Values {
      Objects.requireNonNull(position, "position");
      rows = rows.stream().map(List::copyOf).toList();
      if (rows.isEmpty())
        throw new IllegalArgumentException("A VALUES list has at least one row");
    }
  }

  /**
   * {@code INSERT ... query}: the rows of a query of any shape, a {@link SelectStatement}, a {@link SetOperationStatement} or a
   * {@link WithStatement} (fork issue #719).
   *
   * @param untypedLiterals true when a string literal or {@code NULL} of a plain {@code SELECT} list takes the type of the column it
   *                        goes into; false for a {@code VALUES} list with a clause of its own ({@code ORDER BY}, {@code LIMIT},
   *                        {@code WITH}), which PostgreSQL types before the column is looked at
   */
  public record Query(SourcePosition position, Statement query, boolean untypedLiterals) implements Source {
    public Query {
      Objects.requireNonNull(position, "position");
      Objects.requireNonNull(query, "query");
    }
  }
}
