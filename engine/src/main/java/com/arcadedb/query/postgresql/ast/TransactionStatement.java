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

import com.arcadedb.database.Database;
import java.util.Objects;

/**
 * {@code BEGIN}, {@code START TRANSACTION}, {@code COMMIT}, {@code END}, {@code ROLLBACK} and {@code ABORT}, each with the optional
 * {@code WORK} or {@code TRANSACTION}: {@code TransactionStmt} of {@code gram.y}. Of the transaction modes, {@code SERIALIZABLE}
 * is refused with SQLSTATE 0A000, as is {@code AND CHAIN}. {@code isolation} is the level a {@code BEGIN} asks for, {@code null}
 * when it names none, and {@code readOnly} is true for {@code READ ONLY}, false for
 * {@code READ WRITE}, {@code null} when it names neither.
 * {@code BEGIN} and {@code START TRANSACTION} are one kind, as are {@code COMMIT} and {@code END}, {@code ROLLBACK} and
 * {@code ABORT}.
 * <p>
 * {@code SAVEPOINT}, {@code RELEASE [SAVEPOINT]} and {@code ROLLBACK TO [SAVEPOINT]} are the other kinds; {@code savepoint} is
 * the name they give, {@code null} for every other kind.
 */
public record TransactionStatement(SourcePosition position, Kind kind, Database.TRANSACTION_ISOLATION_LEVEL isolation,
    Boolean readOnly, String savepoint) implements Statement {
  public enum Kind {
    BEGIN, COMMIT, ROLLBACK, SAVEPOINT, RELEASE, ROLLBACK_TO;

    /** The kind as a message names it. */
    public String keywords() {
      return this == ROLLBACK_TO ? "ROLLBACK TO SAVEPOINT" : this == RELEASE ? "RELEASE SAVEPOINT" : name();
    }
  }

  public TransactionStatement {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(kind, "kind");
  }
}
