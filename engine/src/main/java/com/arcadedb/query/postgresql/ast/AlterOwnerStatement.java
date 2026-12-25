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
 * {@code ALTER { TABLE | VIEW | SEQUENCE | TYPE } name OWNER TO role} (fork issue #828), which changes nothing: there are no owners.
 *
 * @param position where the statement starts
 * @param kind     the kind of object written
 * @param ifExists whether {@code IF EXISTS} is written
 * @param name     the name of the object: one part, or schema and name
 * @param owner    the role written, which nothing looks up
 * @param skipped  whether the {@code search_path} of the session finds no object of the name, so that {@code IF EXISTS} skips the
 *                 statement; the parser leaves it false
 */
public record AlterOwnerStatement(SourcePosition position, DropStatement.Kind kind, boolean ifExists, List<Name> name, Name owner,
                                  boolean skipped) implements Statement {
  public AlterOwnerStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(owner, "owner");
    name = List.copyOf(name);
  }
}
