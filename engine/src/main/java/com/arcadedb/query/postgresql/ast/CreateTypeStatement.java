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
 * {@code CREATE TYPE name AS ENUM ('label', ...)} ({@code CreateEnumStmt} of {@code gram.y}), fork issue #492. The other kinds of
 * {@code CREATE TYPE} (composite, range, base, shell) are refused with SQLSTATE 0A000 before a tree exists.
 *
 * @param position where the statement starts
 * @param name     the name of the type: one part, or schema and name
 * @param labels   the labels in the order they were written, which is the order of the type
 */
public record CreateTypeStatement(SourcePosition position, List<Name> name, List<String> labels) implements Statement {
  public CreateTypeStatement {
    Objects.requireNonNull(position, "position");
    name = List.copyOf(name);
    labels = List.copyOf(labels);
  }
}
