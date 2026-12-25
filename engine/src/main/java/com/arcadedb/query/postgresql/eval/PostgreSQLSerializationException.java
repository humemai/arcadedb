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
package com.arcadedb.query.postgresql.eval;

import com.arcadedb.exception.ConcurrentModificationException;

/**
 * {@code 40001} for a conflict that a statement meets before its commit. {@code database.transaction()} runs its block again for
 * it, as for the conflict it stands for (fork issue #751). Not a subclass of that conflict: the protocols that carry the class name
 * of an error send the engine's exception, the cause, which every client can rebuild.
 */
public class PostgreSQLSerializationException extends PostgreSQLEvaluationException {
  public PostgreSQLSerializationException(final String message, final ConcurrentModificationException conflict) {
    super("40001", message, conflict);
  }

  public ConcurrentModificationException getConflict() {
    return (ConcurrentModificationException) getCause();
  }
}
