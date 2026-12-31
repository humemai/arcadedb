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
import com.arcadedb.exception.ForeignKeyException;
import com.arcadedb.query.postgresql.ast.Name;
import com.arcadedb.query.postgresql.ast.SetConstraintsStatement;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.ForeignKey;
import com.arcadedb.security.SecurityHelper;

import java.util.ArrayList;
import java.util.List;

/** {@code SET CONSTRAINTS} (fork issue #958): when the deferrable foreign keys of the transaction are checked. */
public final class SetConstraintsPlan {
  private SetConstraintsPlan() {
  }

  /** Outside a transaction block there is no transaction to keep the setting, so the names are checked and nothing else. */
  public static void run(final Database database, final SetConstraintsStatement statement) {
    List<String> names = null;
    if (!statement.names().isEmpty()) {
      names = new ArrayList<>(statement.names().size());
      for (final List<Name> written : statement.names())
        names.add(deferrable((DatabaseInternal) database, written));
    }
    if (!database.isTransactionActive())
      return;
    try {
      ((DatabaseInternal) database).getTransaction().setConstraintMode(names, statement.deferred());
    } catch (final ForeignKeyException error) {
      // IMMEDIATE checks pending writes here. Report the same SQLSTATE as a write checked at once.
      throw WriteErrors.translate(error, database);
    }
  }

  /** The name, which every constraint that has it has to allow to be deferred, as in PostgreSQL. */
  private static String deferrable(final DatabaseInternal database, final List<Name> written) {
    final String name = written.getLast().value();
    if (written.size() > 1 && !"public".equals(written.get(written.size() - 2).value()))
      throw new PostgreSQLEvaluationException("3F000", "schema \"" + written.get(written.size() - 2).value() + "\" does not exist");
    boolean found = false;
    boolean another = false;
    for (final DocumentType type : SecurityHelper.readableTypes(database)) {
      final List<ForeignKey> declared;
      final boolean named;
      try {
        declared = AlterTablePlan.foreignKeys(type);
        named = AlterTablePlan.constraintNames(type).contains(name);
      } catch (final RuntimeException e) {
        // custom values are open to users: a type whose declarations do not parse declares nothing
        continue;
      }
      // the keys a type declares: a subtype has the names of its parent's without them
      for (final ForeignKey key : declared)
        if (key.name().equals(name)) {
          if (key.deferral() == ForeignKey.Deferral.NOT_DEFERRABLE)
            throw notDeferrable(name);
          found = true;
        }
      another |= named;
    }
    if (!found)
      throw another ? notDeferrable(name)
          : new PostgreSQLEvaluationException("42704", "constraint \"" + name + "\" does not exist");
    return name;
  }

  private static PostgreSQLEvaluationException notDeferrable(final String name) {
    return new PostgreSQLEvaluationException("42809", "constraint \"" + name + "\" is not deferrable");
  }
}
