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
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.engine.Bucket;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A {@code DROP TABLE} that more statements of its message follow (fork issue #339). PostgreSQL 18 runs the statements of one
 * message as one transaction: a later failure keeps the table and its rows, and a {@code CREATE TABLE} of the same name in the
 * message gets the names PostgreSQL gives a new table ({@code t_pkey}). Here the server's run is played on the Java API: a
 * transaction that the server opened ({@code setImplicit}), with the server saying that statements follow.
 */
class DropInMessageTest extends TestHelper {
  private static final String HIDDEN = "_postgresql_dropped_";

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, v text UNIQUE)");
    database.command("postgresql", "CREATE INDEX t_v_idx ON t (v)");
    database.transaction(() -> database.command("postgresql", "INSERT INTO t VALUES (1, 'old')"));
  }

  @Test
  void aTableDroppedInAMessageFreesItsNames() {
    run("DROP TABLE t", "CREATE TABLE t (id int PRIMARY KEY, v text UNIQUE)", "CREATE INDEX t_v_idx ON t (v)",
        "INSERT INTO t VALUES (2, 'new')");
    assertThat(rows("SELECT id, v FROM t")).containsExactly(List.of(2, "new"));
    // the names of PostgreSQL, not t_pkey1: the table that was dropped holds none of them
    assertThat(rows("SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = 't'"
        + " AND constraint_type IN ('PRIMARY KEY', 'UNIQUE') ORDER BY constraint_name"))
        .containsExactly(List.of("t_pkey"), List.of("t_v_key"));
    for (final Bucket bucket : database.getSchema().getType("t").getBuckets(false))
      assertThat(bucket.getName()).startsWith("t_");
    // the next statement finds the old table dropped
    database.command("postgresql", "SELECT 1");
    assertThat(typeNames()).containsExactly("t");
  }

  @Test
  void aFailedMessageKeepsTheTable() {
    final Throwable failed = catchThrowable(() -> run("DROP TABLE IF EXISTS t", "CREATE TABLE t (id int PRIMARY KEY)",
        "SELECT 1/0"));
    assertThat(failed).hasMessageContaining("division by zero");
    assertThat(rows("SELECT id, v FROM t")).containsExactly(List.of(1, "old"));
    assertThat(rows("SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = 't'"
        + " AND constraint_type IN ('PRIMARY KEY', 'UNIQUE') ORDER BY constraint_name"))
        .containsExactly(List.of("t_pkey"), List.of("t_v_key"));
    // the keys hold, and the name of the index is taken again
    assertThat(catchThrowable(() -> database.transaction(() -> database.command("postgresql", "INSERT INTO t VALUES (1, 'x')"))))
        .isNotNull();
    assertThat(catchThrowable(() -> database.command("postgresql", "CREATE INDEX t_v_idx ON t (v)")))
        .hasMessageContaining("already exists");
    assertThat(typeNames()).containsExactly("t");
  }

  @Test
  void aStatementAfterTheDropSeesTheTableGone() {
    assertThat(catchThrowable(() -> run("DROP TABLE t", "SELECT * FROM t"))).hasMessageContaining("does not exist");
    assertThat(rows("SELECT id, v FROM t")).containsExactly(List.of(1, "old"));
    assertThat(typeNames()).containsExactly("t");
  }

  @Test
  void aTableOfAMessageThatDidNotCommitIsBackWhenTheDatabaseOpens() {
    // a server that stops inside the message: the transaction ends, and nothing of the language runs after it
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    PostgreSQLQueryEngine.statementsFollow(database, true);
    database.command("postgresql", "DROP TABLE t");
    // the transaction alone: Database.rollback() would give the table back too (fork issue #839)
    ((DatabaseInternal) database).getTransaction().rollback();
    assertThat(hidden()).hasSize(1);

    reopenDatabase();
    assertThat(hidden()).isEmpty();
    // PostgreSQL keeps the table of a transaction that did not commit, with its rows and its names
    assertThat(rows("SELECT id, v FROM t")).containsExactly(List.of(1, "old"));
    assertThat(rows("SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = 't'"
        + " AND constraint_type IN ('PRIMARY KEY', 'UNIQUE') ORDER BY constraint_name"))
        .containsExactly(List.of("t_pkey"), List.of("t_v_key"));
    assertThat(catchThrowable(() -> database.transaction(() -> database.command("postgresql", "INSERT INTO t VALUES (1, 'x')"))))
        .isNotNull();
    assertThat(typeNames()).containsExactly("t");
  }

  @Test
  void aTableOfAMessageThatCommittedIsDroppedWhenTheDatabaseOpens() {
    // the stop comes after the commit and before the end of the message drops the table
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    PostgreSQLQueryEngine.statementsFollow(database, true);
    database.command("postgresql", "DROP TABLE t");
    // the transaction alone: Database.commit() would drop the table too (fork issue #831)
    ((DatabaseInternal) database).getTransaction().commit();
    assertThat(hidden()).hasSize(1);

    reopenDatabase();
    assertThat(hidden()).isEmpty();
    assertThat(typeNames()).isEmpty();
    assertThat(catchThrowable(() -> database.query("postgresql", "SELECT * FROM t").close())).hasMessageContaining("does not exist");
  }

  @Test
  void aTableThatAnotherTableTookTheNameOfStaysHidden() {
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    PostgreSQLQueryEngine.statementsFollow(database, true);
    database.command("postgresql", "DROP TABLE t");
    // the transaction alone: Database.rollback() would give the table back too (fork issue #839)
    ((DatabaseInternal) database).getTransaction().rollback();
    // another session sees the name free as soon as the DROP ran
    database.getSchema().createDocumentType("t");

    reopenDatabase();
    assertThat(hidden()).hasSize(1);
    assertThat(database.getSchema().getType("t").getPropertyNames()).isEmpty();
    assertThat(database.countType("t", false)).isZero();
  }

  private List<String> hidden() {
    return database.getSchema().getTypes().stream().map(DocumentType::getName)
        .filter(name -> name.startsWith(HIDDEN) && !name.equals(HIDDEN + "marks")).toList();
  }

  /** The statements as one message: in one transaction that the server opened, committed at the end, rolled back on an error. */
  private void run(final String... statements) {
    database.begin();
    ((DatabaseInternal) database).getTransaction().setImplicit(true);
    try {
      for (int i = 0; i < statements.length; i++) {
        PostgreSQLQueryEngine.statementsFollow(database, i < statements.length - 1);
        database.command("postgresql", statements[i]).close();
      }
      database.commit();
    } catch (final RuntimeException e) {
      if (database.isTransactionActive())
        database.rollback();
      throw e;
    } finally {
      PostgreSQLQueryEngine.afterRollback(database);
    }
  }

  private List<List<Object>> rows(final String query) {
    final List<List<Object>> out = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", query)) {
      while (resultSet.hasNext()) {
        final Result result = resultSet.next();
        final List<Object> values = new ArrayList<>();
        for (final String name : result.getPropertyNames())
          values.add(result.getProperty(name));
        out.add(values);
      }
    }
    return out;
  }

  /** The types of the database but the counters of the serial columns. */
  private List<String> typeNames() {
    return database.getSchema().getTypes().stream().map(DocumentType::getName)
        .filter(name -> !name.equals("_postgresql_sequences") && !name.startsWith(HIDDEN)).sorted().toList();
  }
}
