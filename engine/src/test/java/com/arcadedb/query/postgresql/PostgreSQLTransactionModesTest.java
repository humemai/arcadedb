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

import com.arcadedb.TestHelper;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.ProtocolContext;
import com.arcadedb.database.async.AsyncResultsetCallback;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The modes of {@code BEGIN} outside the PostgreSQL protocol (fork issue #934): the isolation level and {@code READ ONLY} are
 * honored, and a {@code BEGIN} that could open nothing is refused.
 */
class PostgreSQLTransactionModesTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY)").close();
  }

  @Test
  void theLevelOfTheStatementIsTheLevelOfTheTransaction() {
    for (final String[] asked : new String[][] { { "REPEATABLE READ", "REPEATABLE_READ" }, { "READ COMMITTED", "READ_COMMITTED" },
        { "READ UNCOMMITTED", "READ_COMMITTED" } }) {
      command("BEGIN ISOLATION LEVEL " + asked[0]);
      assertThat(level()).isEqualTo(Database.TRANSACTION_ISOLATION_LEVEL.valueOf(asked[1]));
      command("ROLLBACK");
    }
    command("START TRANSACTION READ WRITE, ISOLATION LEVEL REPEATABLE READ NOT DEFERRABLE");
    assertThat(level()).isEqualTo(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    command("INSERT INTO t VALUES (1)");
    command("COMMIT");
    assertThat(count()).isEqualTo(1);
  }

  @Test
  void aTransactionThatIsOpenKeepsItsLevel() {
    database.begin(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    command("BEGIN");
    command("BEGIN ISOLATION LEVEL REPEATABLE READ");
    assertState("BEGIN ISOLATION LEVEL READ COMMITTED", "25001");
    assertThat(level()).isEqualTo(Database.TRANSACTION_ISOLATION_LEVEL.REPEATABLE_READ);
    database.rollback();
  }

  @Test
  void aReadOnlyTransactionRefusesWritesUntilItEnds() {
    command("BEGIN READ ONLY");
    assertThat(count()).isZero();
    assertState("INSERT INTO t VALUES (1)", "25006");
    command("ROLLBACK");

    command("BEGIN READ ONLY");
    assertThatThrownBy(() -> command("SELECT id FROM t FOR SHARE")).hasMessageContaining(
        "cannot execute SELECT FOR SHARE in a read-only transaction");
    command("ROLLBACK");

    // a locking clause in a query of a WITH too
    command("BEGIN READ ONLY");
    assertThatThrownBy(() -> command("WITH w AS (SELECT id FROM t FOR UPDATE) SELECT id FROM w")).hasMessageContaining(
        "cannot execute SELECT FOR UPDATE in a read-only transaction");
    command("ROLLBACK");

    database.begin();
    command("BEGIN READ ONLY");
    assertState("CREATE TABLE u (id int)", "25006");
    assertState("BEGIN READ WRITE", "25001");
    database.rollback();

    command("INSERT INTO t VALUES (1)");
    assertThat(count()).isEqualTo(1);
  }

  @Test
  void rebuildingABlockWithoutSavepointsKeepsOnlyTheOuterMode() {
    for (final boolean outer : new boolean[] { false, true }) {
      command(outer ? "BEGIN READ ONLY" : "BEGIN");
      try {
        command("SAVEPOINT a");
        command("BEGIN READ ONLY");
        assertThat(PostgreSQLQueryEngine.isReadOnlyTransaction(database)).isTrue();
        assertThat(PostgreSQLQueryEngine.isOuterBlockReadOnly(database)).isEqualTo(outer);
        command("RELEASE a");
        assertThat(PostgreSQLQueryEngine.isReadOnlyTransaction(database)).isEqualTo(outer);
      } finally {
        command("ROLLBACK");
      }
    }
  }

  @Test
  void aBeginInATransactionOfOneRequestIsRefused() {
    // what a server opens around a request that has no session
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    assertState("BEGIN", "0A000");
    database.rollback();

    // the PostgreSQL protocol keeps the block itself
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    ProtocolContext.set("postgres");
    try {
      command("BEGIN");
    } finally {
      ProtocolContext.clear();
      database.rollback();
    }
  }

  @Test
  void aBeginOfAnAsynchronousCommandIsRefused() {
    final AtomicReference<Exception> refused = new AtomicReference<>();
    database.async().command("postgresql", "BEGIN READ ONLY", new AsyncResultsetCallback() {
      @Override
      public void onComplete(final ResultSet resultSet) {
      }

      @Override
      public void onError(final Exception exception) {
        refused.set(exception);
      }
    });
    database.async().waitCompletion();
    assertThat(PostgreSQLErrors.sqlState(refused.get())).isEqualTo("0A000");
  }

  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void assertState(final String statement, final String sqlState) {
    assertThatThrownBy(() -> command(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState));
  }

  private Database.TRANSACTION_ISOLATION_LEVEL level() {
    return ((DatabaseInternal) database).getTransaction().getIsolationLevel();
  }

  private long count() {
    try (final ResultSet rows = database.query("postgresql", "SELECT count(*) AS c FROM t")) {
      return rows.next().<Long>getProperty("c");
    }
  }
}
