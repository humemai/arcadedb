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
 * {@code ALTER SEQUENCE [IF EXISTS] name options}, {@code ... RENAME TO new} (fork issue #477), and {@code ... OWNED BY table.column}
 * (fork issue #828).
 *
 * @param position where the statement starts
 * @param ifExists whether {@code IF EXISTS} is written
 * @param name     the name of the sequence: one part, or schema and name
 * @param rename   the new name, {@code null} unless the statement is {@code RENAME TO}
 * @param ownedBy  the names after {@code OWNED BY}, the column last, {@code null} unless the statement is that one
 * @param options  the options written
 * @param skipped  whether the {@code search_path} of the session finds no sequence of the name, so that {@code IF EXISTS} skips
 *                 the statement; the parser leaves it false
 */
public record AlterSequenceStatement(SourcePosition position, boolean ifExists, List<Name> name, Name rename, List<Name> ownedBy,
                                     SequenceOptions options, boolean skipped) implements Statement {
  public AlterSequenceStatement(final SourcePosition position, final boolean ifExists, final List<Name> name, final Name rename,
      final List<Name> ownedBy, final SequenceOptions options) {
    this(position, ifExists, name, rename, ownedBy, options, false);
  }

  public AlterSequenceStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(options, "options");
    name = List.copyOf(name);
  }
}
