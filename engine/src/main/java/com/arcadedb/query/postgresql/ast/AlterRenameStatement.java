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
 * {@code ALTER INDEX [IF EXISTS] name RENAME TO new_name} and the same of a view (fork issue #960).
 *
 * @param index true for {@code ALTER INDEX}, false for {@code ALTER VIEW}
 * @param name    the name as written, with its schema when there is one
 * @param skipped whether the {@code search_path} of the session finds no relation of the name, so that {@code IF EXISTS} skips the
 *                statement; the parser leaves it false
 */
public record AlterRenameStatement(SourcePosition position, boolean index, List<Name> name, boolean ifExists, Name to,
    boolean skipped) implements Statement {
  public AlterRenameStatement {
    Objects.requireNonNull(position, "position");
    name = List.copyOf(name);
    Objects.requireNonNull(to, "to");
  }
}
