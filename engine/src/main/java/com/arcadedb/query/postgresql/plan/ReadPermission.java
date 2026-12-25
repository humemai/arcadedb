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

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.PostgreSQLAmbiguousIdentifierException;
import com.arcadedb.query.postgresql.PostgreSQLErrors;
import com.arcadedb.security.SecurityHelper;

import java.util.function.Supplier;

/**
 * What a user who may not read a table is told about it (fork issue #361): the refusal, and no column, key, index, or stored name.
 * A statement that reads the table is refused before anything is looked up. An {@code INSERT} and a schema change need no
 * permission to read, so they run, and what would say what is wrong with one is the refusal.
 */
public final class ReadPermission {
  private static final String HIDDEN = "(a table you may not read)";

  private ReadPermission() {
  }

  /** Whether the user may read the rows of the type of this name and of its subtypes; true when there is no such type. */
  public static boolean granted(final Database database, final String typeName) {
    return !database.getSchema().existsType(typeName)
        || SecurityHelper.canReadTable((DatabaseInternal) database, database.getSchema().getType(typeName), true);
  }

  /** The name of a table in a message about another one: not the name of a table that the user may not read. */
  static String shown(final Database database, final String typeName) {
    return granted(database, typeName) ? typeName : HIDDEN;
  }

  /**
   * Runs what needs no permission to read its table. When the user may not read it, an error of the language whose SQLSTATE
   * starts with {@code states}, and a refusal of the engine, are answered with the permission refusal.
   *
   * @param written the name of the table as the statement wrote it
   */
  static <T> T withoutDescribing(final Database database, final String typeName, final String written, final String states,
      final Supplier<T> action) {
    if (granted(database, typeName))
      return action.get();
    try {
      return action.get();
    } catch (final RuntimeException e) {
      final String state = PostgreSQLErrors.sqlState(e);
      // a refusal of the engine, to read a row of the table, writes the stored name
      if (e instanceof SecurityException || state != null && state.startsWith(states))
        throw new SecurityException("permission denied for table " + written);
      throw e;
    }
  }

  /**
   * The error to answer with: an unquoted name that matches several tables lists their stored names, which are not for a user who
   * may not read one of them. Any other error is answered as it is.
   */
  public static RuntimeException answer(final Database database, final RuntimeException error) {
    if (error instanceof PostgreSQLAmbiguousIdentifierException ambiguous
        && PostgreSQLAmbiguousIdentifierException.TABLE_SQLSTATE.equals(ambiguous.getSqlState())
        && !ambiguous.getCandidates().stream().allMatch(candidate -> granted(database, candidate)))
      return new SecurityException("permission denied for table " + ambiguous.getName());
    return error;
  }
}
