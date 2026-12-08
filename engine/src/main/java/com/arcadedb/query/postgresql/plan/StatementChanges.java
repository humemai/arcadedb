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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.database.Identifiable;
import com.arcadedb.database.RID;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

import java.util.HashSet;
import java.util.Set;

/**
 * The rows that the writes of one {@code WITH} wrote (fork issue #381). In PostgreSQL every part of the statement reads the rows as
 * they were before it; a transaction of ArcadeDB reads its own changes, so a write skips the rows that an earlier write of the
 * statement inserted. A row that two writes change is refused: PostgreSQL keeps one of the changes, and its manual says that which
 * one is not predictable.
 */
final class StatementChanges {
  private final Set<RID> inserted = new HashSet<>();
  private final Set<RID> changed  = new HashSet<>();

  /** True for a row that an earlier write of the statement inserted: it is not in the rows as they were. */
  boolean insertedBefore(final Identifiable record) {
    return inserted.contains(record.getIdentity());
  }

  void inserted(final Identifiable record) {
    inserted.add(record.getIdentity());
  }

  /** A row that a write updates or deletes: {@code 21000} when another write of the statement changed it already. */
  void change(final Identifiable record) {
    if (!changed.add(record.getIdentity())) {
      throw PostgreSQLEvaluationException.withHint("21000", "a statement with a data-modifying WITH cannot change the same row twice",
          "Change each row in one part of the WITH: PostgreSQL keeps one of the two changes, and which one is not defined");
    }
  }
}
