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

import com.arcadedb.schema.ForeignKey;
import java.util.List;
import java.util.Objects;

/**
 * {@code ALTER TABLE} ({@code AlterTableStmt} of {@code gram.y}), fork issue #230: adding columns and constraints, and changing
 * the default and the {@code NOT NULL} of a column.
 *
 * @param position where the statement starts
 * @param table    the name of the table, one or two parts
 * @param ifExists whether {@code IF EXISTS} is written
 * @param actions  what to change, in the order written, never empty
 * @param skipped  whether the {@code search_path} of the session finds no table of the name, so that {@code IF EXISTS} skips the
 *                 statement; the parser leaves it false
 */
public record AlterTableStatement(SourcePosition position, List<Name> table, boolean ifExists, List<Action> actions, boolean skipped)
    implements Statement {

  /** One change of a table. */
  public sealed interface Action
      permits AddColumn, AddConstraint, AlterConstraint, DropColumn, DropConstraint, RenameColumn, RenameConstraint, RenameTable, SetDefault, SetNotNull,
      SetType, AddIdentity, NoEffect, ValidateConstraint, DropExpression {
  }

  /**
   * {@code SET (...)}, {@code RESET (...)} and {@code ALTER [COLUMN] c SET STATISTICS n}, which change no answer in PostgreSQL and
   * nothing here (fork issue #966).
   *
   * @param column the column of {@code SET STATISTICS}, which has to be there; {@code null} for storage options
   */
  public record NoEffect(Name column) implements Action {
  }

  /** {@code VALIDATE CONSTRAINT name}: reads the rows that a constraint added {@code NOT VALID} left unread. */
  public record ValidateConstraint(Name name) implements Action {
  }

  /** {@code RENAME TO name}, which is a statement of its own: the only action of one. */
  public record RenameTable(Name to) implements Action {
  }

  /** {@code ALTER [COLUMN] c [SET DATA] TYPE type [USING value]}, with a {@code null} value without {@code USING}. */
  public record SetType(Name column, TypeName type, Expression using) implements Action {
  }

  /** {@code DROP CONSTRAINT [IF EXISTS] name [CASCADE | RESTRICT]}. */
  public record DropConstraint(Name name, boolean ifExists, boolean cascade) implements Action {
  }

  /** {@code DROP [COLUMN] [IF EXISTS] c [CASCADE | RESTRICT]}. */
  public record DropColumn(Name column, boolean ifExists, boolean cascade) implements Action {
  }

  /** {@code RENAME [COLUMN] a TO b}, which is a statement of its own: the only action of one. */
  public record RenameColumn(Name from, Name to) implements Action {
  }

  /** {@code RENAME CONSTRAINT a TO b}, which is a statement of its own: the only action of one. */
  public record RenameConstraint(Name from, Name to) implements Action {
  }

  /** {@code ALTER CONSTRAINT name} with when a foreign key is checked (fork issue #958). */
  /** {@code ALTER [COLUMN] c DROP EXPRESSION [IF EXISTS]} (fork issue #972): the column keeps its values and takes writes. */
  public record DropExpression(Name column, boolean ifExists) implements Action {
  }

  public record AlterConstraint(Name name, ForeignKey.Deferral deferral) implements Action {
  }

  /** {@code ADD [CONSTRAINT name]} a table constraint: {@code UNIQUE}, {@code PRIMARY KEY}, {@code FOREIGN KEY} or {@code CHECK}. */
  public record AddConstraint(CreateTableStatement.Constraint constraint, boolean notValid) implements Action {
  }

  /** {@code ADD [COLUMN] [IF NOT EXISTS]} a column definition. */
  public record AddColumn(boolean ifNotExists, CreateTableStatement.Column column) implements Action {
  }

  /** {@code ALTER [COLUMN] c SET DEFAULT value}, or {@code DROP DEFAULT} with a {@code null} value. */
  public record SetDefault(Name column, Expression value) implements Action {
  }

  /** {@code ALTER [COLUMN] c SET NOT NULL}, or {@code DROP NOT NULL}. */
  public record SetNotNull(Name column, boolean notNull) implements Action {
  }

  /**
   * {@code ALTER [COLUMN] c ADD GENERATED { ALWAYS | BY DEFAULT } AS IDENTITY}, with the name after {@code SEQUENCE NAME}, empty
   * without one (fork issue #848), and that of {@code START WITH}, {@code null} when not written (fork issue #954).
   */
  public record AddIdentity(Name column, boolean always, List<Name> sequence, Long start) implements Action {
  }

  public AlterTableStatement(final SourcePosition position, final List<Name> table, final boolean ifExists,
      final List<Action> actions) {
    this(position, table, ifExists, actions, false);
  }

  public AlterTableStatement {
    Objects.requireNonNull(position, "position");
    table = List.copyOf(table);
    actions = List.copyOf(actions);
  }
}
