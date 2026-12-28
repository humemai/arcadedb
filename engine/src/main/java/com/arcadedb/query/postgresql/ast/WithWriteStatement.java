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
 * {@code WITH name AS (...), ... INSERT | UPDATE | DELETE | MERGE ...}: a write with common table expressions in front of it (fork
 * issue #719). The write reads their names wherever it can read a table, the table that it writes excepted.
 *
 * @param ctes      the common table expressions in the order written, at least one
 * @param recursive whether {@code RECURSIVE} is written
 * @param write     the write itself, never a {@code WithWriteStatement}
 */
public record WithWriteStatement(SourcePosition position, List<WithStatement.Cte> ctes, boolean recursive, WriteStatement write)
    implements WriteStatement {
  public WithWriteStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(write, "write");
    ctes = List.copyOf(ctes);
    if (ctes.isEmpty())
      throw new IllegalArgumentException("A WITH clause has at least one common table expression");
  }

  @Override
  public TableReference.Table table() {
    return write.table();
  }

  @Override
  public List<SelectItem> returning() {
    return write.returning();
  }
}
