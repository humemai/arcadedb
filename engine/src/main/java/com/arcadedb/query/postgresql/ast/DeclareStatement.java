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
 * {@code DECLARE name [BINARY] [INSENSITIVE | ASENSITIVE] [[NO] SCROLL] CURSOR [WITH | WITHOUT HOLD] FOR query}
 * ({@code DeclareCursorStmt} of {@code gram.y}), fork issue #392.
 *
 * @param position where the statement starts
 * @param name     the name of the cursor
 * @param query    the query that the cursor reads
 * @param binary   whether {@code BINARY} is written
 * @param scroll   {@code TRUE} for {@code SCROLL}, {@code FALSE} for {@code NO SCROLL}, {@code null} for neither
 * @param hold     whether {@code WITH HOLD} is written
 */
public record DeclareStatement(SourcePosition position, Name name, Statement query, boolean binary, Boolean scroll, boolean hold)
    implements Statement {
  public DeclareStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(query, "query");
  }
}
