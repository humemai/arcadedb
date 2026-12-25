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
 * {@code SELECT ... FOR UPDATE} (fork issue #854). A statement of its own and not a flag of {@link SelectStatement}: whatever
 * rewrites or copies a query would drop a flag without a word, and a lock that is accepted and not taken is a wrong answer.
 */
public record LockingSelectStatement(SourcePosition position, SelectStatement query) implements Statement {
  public LockingSelectStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(query, "query");
  }
}
