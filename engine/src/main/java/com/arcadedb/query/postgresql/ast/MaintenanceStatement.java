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
 * {@code VACUUM} and {@code ANALYZE} ({@code VacuumStmt} and {@code AnalyzeStmt} of {@code gram.y}), fork issue #386. The options
 * are checked by the tree builder; what is left is what the plan checks against the tables.
 *
 * @param position where the statement starts
 * @param kind     which of the two statements
 * @param analyze  whether it is an {@code ANALYZE}, or a {@code VACUUM} with that option
 * @param targets  the tables written, empty for every table
 */
public record MaintenanceStatement(SourcePosition position, Kind kind, boolean analyze, List<Target> targets) implements Statement {

  /** The two statements. */
  public enum Kind {
    VACUUM, ANALYZE
  }

  /**
   * A table and the columns written after it.
   *
   * @param table   the table
   * @param columns the columns, empty when none is written
   */
  public record Target(TableReference.Table table, List<Name> columns) {
    public Target {
      Objects.requireNonNull(table, "table");
      columns = List.copyOf(columns);
    }
  }

  public MaintenanceStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(kind, "kind");
    targets = List.copyOf(targets);
  }
}
