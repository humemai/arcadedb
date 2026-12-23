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
 * {@code ALTER TYPE name ADD VALUE [IF NOT EXISTS] 'label' [BEFORE | AFTER 'neighbor']} and
 * {@code ALTER TYPE name RENAME VALUE 'from' TO 'to'} ({@code AlterEnumStmt} of {@code gram.y}), fork issue #492.
 *
 * @param position    where the statement starts
 * @param name        the name of the type: one part, or schema and name
 * @param kind        what the statement does
 * @param label       the label to add, or the label to rename
 * @param ifNotExists whether {@code IF NOT EXISTS} is written (add only)
 * @param neighbor    the label that the new one goes before or after, {@code null} when it goes last (add only)
 * @param before      whether the new label goes before the neighbor, otherwise after it (add only)
 * @param renamedTo   the new name of the label (rename only)
 */
public record AlterTypeStatement(SourcePosition position, List<Name> name, Kind kind, String label, boolean ifNotExists,
    String neighbor, boolean before, String renamedTo) implements Statement {
  /** What the statement does to the labels. */
  public enum Kind {
    ADD_VALUE, RENAME_VALUE
  }

  public AlterTypeStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(label, "label");
    name = List.copyOf(name);
  }
}
