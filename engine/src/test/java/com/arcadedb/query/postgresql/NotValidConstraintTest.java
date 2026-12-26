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
import com.arcadedb.query.postgresql.catalog.NotValidConstraints;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * {@code ADD CONSTRAINT ... NOT VALID} and {@code VALIDATE CONSTRAINT} (fork issue #971), with the SQLSTATEs of PostgreSQL 18.
 */
class NotValidConstraintTest extends TestHelper {

  @Override
  protected void beginTest() {
    run("CREATE TABLE p (id int PRIMARY KEY)");
    run("CREATE TABLE t (id int PRIMARY KEY, a int, b int, note text)");
    run("INSERT INTO t VALUES (1, -1, 7, 'old')");
  }

  @Test
  void aCheckLeavesTheRowsThatAreThereUnread() {
    run("ALTER TABLE t ADD CONSTRAINT pos CHECK (a > 0) NOT VALID");
    // every new write is checked, an update of an old row too, whatever it changes
    refused("INSERT INTO t VALUES (2, -2, NULL, 'new')", "23514");
    refused("UPDATE t SET note = 'x' WHERE id = 1", "23514");
    refused("ALTER TABLE t VALIDATE CONSTRAINT pos", "23514");
    run("UPDATE t SET a = 1 WHERE id = 1");
    run("ALTER TABLE t VALIDATE CONSTRAINT pos");
    // validated already: nothing to do
    run("ALTER TABLE t VALIDATE CONSTRAINT pos");
    assertThat(notValid()).isEmpty();
  }

  @Test
  void aForeignKeyLeavesTheRowsThatAreThereUnread() {
    run("ALTER TABLE t ADD CONSTRAINT ref FOREIGN KEY (b) REFERENCES p NOT VALID");
    refused("INSERT INTO t VALUES (2, 1, 8, 'new')", "23503");
    // as in PostgreSQL, a write that leaves the key as it was is not checked against it
    run("UPDATE t SET note = 'x' WHERE id = 1");
    refused("ALTER TABLE t VALIDATE CONSTRAINT ref", "23503");
    run("INSERT INTO p VALUES (7)");
    run("ALTER TABLE t VALIDATE CONSTRAINT ref");
    assertThat(notValid()).isEmpty();
    refused("DELETE FROM p WHERE id = 7", "23503");
  }

  @Test
  void theStateGoesWithTheNameAndARollback() {
    run("ALTER TABLE t ADD CONSTRAINT pos CHECK (a > 0) NOT VALID");
    run("ALTER TABLE t RENAME CONSTRAINT pos TO positive");
    assertThat(notValid()).containsExactly("positive");

    database.begin();
    run("UPDATE t SET a = 1 WHERE id = 1");
    run("ALTER TABLE t VALIDATE CONSTRAINT positive");
    database.rollback();
    assertThat(notValid()).containsExactly("positive");

    // a constraint added again under the name is as its statement says
    run("ALTER TABLE t DROP CONSTRAINT positive");
    run("UPDATE t SET a = 1 WHERE id = 1");
    run("ALTER TABLE t ADD CONSTRAINT positive CHECK (a > 0)");
    assertThat(notValid()).isEmpty();
  }

  @Test
  void aChangeThatWritesTheRowsAgainLeavesThemUnchecked() {
    run("ALTER TABLE t ADD CONSTRAINT pos CHECK (a > 0) NOT VALID");
    run("ALTER TABLE t ADD CONSTRAINT ref FOREIGN KEY (b) REFERENCES p NOT VALID");
    run("ALTER TABLE t ADD COLUMN c int DEFAULT 0");
    run("ALTER TABLE t DROP COLUMN note");
    run("ALTER TABLE t ALTER a TYPE bigint");
    assertThat(notValid()).containsExactlyInAnyOrder("pos", "ref");
    // and every other write is checked as before
    refused("UPDATE t SET c = 1", "23514");
  }

  @Test
  void aWriteThatATriggerMakesMeanwhileIsChecked() {
    run("CREATE TABLE audit (x int)");
    run("ALTER TABLE audit ADD CONSTRAINT positive CHECK (x > 0) NOT VALID");
    database.command("sql", "CREATE TRIGGER noted AFTER UPDATE ON TYPE t EXECUTE SQL 'INSERT INTO audit SET x = -1'").close();
    assertThat(catchThrowable(() -> run("ALTER TABLE t ADD COLUMN c int DEFAULT 0"))).hasStackTraceContaining("positive");
  }

  @Test
  void aDroppedConstraintCannotBeValidated() {
    run("ALTER TABLE t ADD CONSTRAINT pos CHECK (a > 0) NOT VALID");
    run("ALTER TABLE t DROP CONSTRAINT pos");
    refused("ALTER TABLE t VALIDATE CONSTRAINT pos", "42704");
  }

  @Test
  void addAndValidateInOneStatement() {
    refused("ALTER TABLE t ADD CONSTRAINT pos CHECK (a > 0) NOT VALID, VALIDATE CONSTRAINT pos", "23514");
    assertThat(notValid()).isEmpty();
    run("INSERT INTO t VALUES (2, -2, NULL, 'nothing was added')");
  }

  @Test
  void itStandsAmongTheConstraintAttributes() {
    run("ALTER TABLE t ADD CONSTRAINT k1 FOREIGN KEY (b) REFERENCES p DEFERRABLE NOT VALID");
    run("ALTER TABLE t ADD CONSTRAINT k2 FOREIGN KEY (b) REFERENCES p NOT VALID DEFERRABLE INITIALLY DEFERRED");
    run("ALTER TABLE t ADD CONSTRAINT k3 FOREIGN KEY (b) REFERENCES p NOT VALID NOT DEFERRABLE");
    run("ALTER TABLE t ADD CONSTRAINT k4 CHECK (a > 0) NOT DEFERRABLE NOT VALID");
    assertThat(notValid()).containsExactlyInAnyOrder("k1", "k2", "k3", "k4");
    refused("ALTER TABLE t ADD CONSTRAINT k5 CHECK (a > 0) DEFERRABLE NOT VALID", "0A000");
    refused("ALTER TABLE t ADD CONSTRAINT k6 UNIQUE (a) DEFERRABLE NOT VALID", "0A000");
    // CREATE TABLE ignores it among the attributes too
    run("CREATE TABLE c (a int, CONSTRAINT ca FOREIGN KEY (a) REFERENCES p NOT VALID INITIALLY DEFERRED)");
    assertThat(NotValidConstraints.names(database.getSchema().getType("c"))).isEmpty();
  }

  @Test
  void aDeferredForeignKeyKeepsItsState() {
    run("ALTER TABLE t ADD CONSTRAINT ref FOREIGN KEY (b) REFERENCES p NOT VALID");
    // a change of when the key is checked reads no row and keeps the mark
    run("ALTER TABLE t ALTER CONSTRAINT ref DEFERRABLE INITIALLY DEFERRED");
    assertThat(notValid()).containsExactly("ref");

    // a new row is checked at the commit, the old one is not
    database.begin();
    run("INSERT INTO t VALUES (2, 1, 9, 'new')");
    run("UPDATE t SET note = 'x' WHERE id = 1");
    run("INSERT INTO p VALUES (9)");
    database.commit();

    database.begin();
    run("INSERT INTO t VALUES (3, 1, 10, 'new')");
    assertThat(catchThrowable(() -> run("SET CONSTRAINTS ref IMMEDIATE"))).hasMessageContaining("\"ref\"");
    database.rollback();

    refused("ALTER TABLE t VALIDATE CONSTRAINT ref", "23503");
    run("INSERT INTO p VALUES (7)");
    run("ALTER TABLE t VALIDATE CONSTRAINT ref");
    assertThat(notValid()).isEmpty();
  }

  @Test
  void theErrorsAreThoseOfPostgreSql() {
    refused("ALTER TABLE t ADD CONSTRAINT u UNIQUE (a) NOT VALID", "0A000");
    refused("ALTER TABLE p ADD PRIMARY KEY (id) NOT VALID", "0A000");
    refused("ALTER TABLE t VALIDATE CONSTRAINT nope", "42704");
    refused("ALTER TABLE t VALIDATE CONSTRAINT t_pkey", "42809");
    refused("ALTER TABLE nope VALIDATE CONSTRAINT pos", "42P01");
    run("ALTER TABLE IF EXISTS nope VALIDATE CONSTRAINT pos");
    refused("ALTER TABLE t ADD COLUMN d int CHECK (d > 0) NOT VALID", "42601");
    // CREATE TABLE takes it and ignores it
    run("CREATE TABLE c (a int, CONSTRAINT ca CHECK (a > 0) NOT VALID, FOREIGN KEY (a) REFERENCES p NOT VALID)");
    refused("INSERT INTO c VALUES (-1)", "23514");
  }

  private Iterable<String> notValid() {
    return NotValidConstraints.names(database.getSchema().getType("t"));
  }

  private void refused(final String statement, final String sqlState) {
    final Throwable failure = catchThrowable(() -> run(statement));
    assertThat(failure).as(statement).isNotNull();
    assertThat(PostgreSQLErrors.sqlState(failure)).as(statement + ": " + failure.getMessage()).isEqualTo(sqlState);
  }

  private void run(final String statement) {
    try (final ResultSet result = database.command("postgresql", statement)) {
      while (result.hasNext())
        result.next();
    }
  }
}
