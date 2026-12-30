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
package com.arcadedb.query.postgresql;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.exception.TransactionException;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;

/**
 * The savepoint statements of PostgreSQL over those of the transaction, refused as PostgreSQL refuses them. Used by the language
 * and by the PostgreSQL protocol, whose caller has checked that a transaction block is open.
 */
public final class Savepoints {
  private Savepoints() {
  }

  public static void set(final Database database, final String name) {
    ((DatabaseInternal) database).getTransaction().setSavepoint(name);
  }

  public static void release(final Database database, final String name) {
    final TransactionContext transaction = existing(database, name);
    transaction.releaseSavepoint(name);
    PostgreSQLQueryEngine.restoreTransactionMode(transaction, false);
  }

  /**
   * @throws PostgreSQLFeatureNotSupportedException when the savepoint cannot be rolled back to exactly, after a schema change for
   *                                                one: the block can then only be rolled back
   */
  public static void rollbackTo(final Database database, final String name) {
    final TransactionContext transaction = existing(database, name);
    final RuntimeException[] schemaLeft = new RuntimeException[1];
    try {
      transaction.rollbackToSavepoint(name, () -> {
        try {
          PostgreSQLQueryEngine.takeBackToSavepoint(database);
        } catch (final RuntimeException e) {
          schemaLeft[0] = e;
        }
      });
    } catch (final TransactionException e) {
      throw refused(e.getMessage());
    }
    if (schemaLeft[0] != null) {
      // the records are back and the schema is not: neither a commit nor another rollback to a savepoint may follow
      final String reason = "Cannot roll back to savepoint '" + name + "': " + schemaLeft[0].getMessage();
      transaction.setRollbackOnly(reason);
      transaction.reportSchemaChange();
      throw refused(reason);
    }
    PostgreSQLQueryEngine.restoreTransactionMode(transaction, true);
  }

  private static PostgreSQLFeatureNotSupportedException refused(final String reason) {
    return new PostgreSQLFeatureNotSupportedException(reason, "Send ROLLBACK, which takes back the whole transaction");
  }

  private static TransactionContext existing(final Database database, final String name) {
    final TransactionContext transaction = database.isTransactionActive() ? ((DatabaseInternal) database).getTransaction() : null;
    if (transaction == null || !transaction.hasSavepoint(name))
      throw new PostgreSQLEvaluationException("3B001", "savepoint \"" + name + "\" does not exist");
    return transaction;
  }
}
