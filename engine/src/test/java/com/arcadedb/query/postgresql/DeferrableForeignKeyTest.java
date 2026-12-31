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
import com.arcadedb.database.TransactionContext;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.ForeignKey;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Deferrable foreign keys (fork issue #958). The answers are those of PostgreSQL 18. */
class DeferrableForeignKeyTest extends TestHelper {

  private void run(final String... statements) {
    for (final String statement : statements)
      try (final ResultSet result = database.command("postgresql", statement)) {
        while (result.hasNext())
          result.next();
      }
  }

  /** The SQLSTATE and the message of what the action throws, "" when it throws nothing. */
  private static String failure(final Runnable action) {
    try {
      action.run();
      return "";
    } catch (final RuntimeException thrown) {
      for (Throwable cause = thrown; cause != null; cause = cause.getCause())
        try {
          return cause.getClass().getMethod("getSqlState").invoke(cause) + " " + cause.getMessage();
        } catch (final ReflectiveOperationException e) {
          // the next cause
        }
      return thrown.toString();
    }
  }

  private String refused(final String statement) {
    return failure(() -> run(statement));
  }

  private String commitFails() {
    return failure(() -> run("COMMIT"));
  }

  private List<String> rows(final String query) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", query)) {
      while (result.hasNext()) {
        final Result row = result.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).toList().toString());
      }
    }
    return rows;
  }

  private void schema() {
    run("CREATE TABLE p (id int PRIMARY KEY)",
        "CREATE TABLE c (id int PRIMARY KEY, a int CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED,"
            + " b int CONSTRAINT cim REFERENCES p)",
        "CREATE TABLE d (id int PRIMARY KEY, a int, CONSTRAINT dfk FOREIGN KEY (a) REFERENCES p DEFERRABLE)");
  }

  @Test
  void aDeferredKeyIsCheckedAtCommit() {
    schema();
    run("BEGIN", "INSERT INTO c VALUES (1, 7, NULL)", "INSERT INTO p VALUES (7)", "COMMIT");
    assertThat(rows("SELECT id FROM c")).containsExactly("[1]");

    run("BEGIN", "INSERT INTO c VALUES (2, 9, NULL)", "INSERT INTO p VALUES (8)");
    assertThat(commitFails()).startsWith("23503 insert or update on table \"c\" violates foreign key constraint \"cfk\"")
        .contains("Key (a)=(9) is not present in table \"p\"");
    assertThat(rows("SELECT id FROM c")).containsExactly("[1]");
    assertThat(rows("SELECT id FROM p")).containsExactly("[7]");

    // in autocommit the end of the statement is the commit
    assertThat(refused("INSERT INTO c VALUES (3, 9, NULL)")).startsWith("23503 ");
    // the other key of the same table is checked by each statement
    run("BEGIN");
    assertThat(refused("INSERT INTO c VALUES (4, 7, 9)")).startsWith("23503 ").contains("\"cim\"");
    run("ROLLBACK");

    // a block that is rolled back leaves nothing to check
    run("BEGIN", "INSERT INTO c VALUES (5, 9, NULL)", "ROLLBACK", "BEGIN", "COMMIT");
    assertThat(rows("SELECT id FROM c")).containsExactly("[1]");
    // and so does a row that is taken back
    run("BEGIN", "INSERT INTO c VALUES (6, 9, NULL)", "DELETE FROM c WHERE id = 6", "COMMIT");
  }

  @Test
  void aParentCanGoAndComeBack() {
    schema();
    run("INSERT INTO p VALUES (1)", "INSERT INTO c VALUES (1, 1, NULL)");
    run("BEGIN", "DELETE FROM p WHERE id = 1", "INSERT INTO p VALUES (1)", "COMMIT");
    run("BEGIN", "UPDATE p SET id = 2");
    assertThat(commitFails()).startsWith("23503 update or delete on table \"p\" violates foreign key constraint \"cfk\" on table \"c\"")
        .contains("Key (id)=(1) is still referenced from table \"c\"");
    assertThat(rows("SELECT id FROM p")).containsExactly("[1]");
    assertThat(refused("DELETE FROM p")).startsWith("23503 ");
    run("BEGIN", "DELETE FROM p", "UPDATE c SET a = NULL", "COMMIT");
  }

  @Test
  void restrictCascadeAndSetNullActAtOnce() {
    run("CREATE TABLE p (id int PRIMARY KEY)",
        "CREATE TABLE r (id int, a int REFERENCES p ON DELETE RESTRICT DEFERRABLE INITIALLY DEFERRED)",
        "CREATE TABLE k (id int, a int REFERENCES p ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED)",
        "CREATE TABLE n (id int, a int REFERENCES p ON DELETE SET NULL DEFERRABLE INITIALLY DEFERRED)",
        "INSERT INTO p VALUES (1), (2)", "INSERT INTO r VALUES (1, 1)", "INSERT INTO k VALUES (1, 2)", "INSERT INTO n VALUES (1, 2)");
    run("BEGIN");
    assertThat(refused("DELETE FROM p WHERE id = 1")).startsWith("23001 ");
    run("ROLLBACK", "BEGIN", "DELETE FROM p WHERE id = 2");
    assertThat(rows("SELECT count(*) FROM k")).containsExactly("[0]");
    assertThat(rows("SELECT a FROM n")).containsExactly("[null]");
    run("COMMIT");
  }

  @Test
  void twoTablesThatReferToEachOther() {
    run("CREATE TABLE x (id int PRIMARY KEY, y int)", "CREATE TABLE y (id int PRIMARY KEY, x int REFERENCES x DEFERRABLE INITIALLY DEFERRED)",
        "ALTER TABLE x ADD CONSTRAINT x_y_fk FOREIGN KEY (y) REFERENCES y DEFERRABLE INITIALLY DEFERRED");
    run("BEGIN", "INSERT INTO x VALUES (1, 2)", "INSERT INTO y VALUES (2, 1)", "COMMIT");
    run("BEGIN", "INSERT INTO x VALUES (3, 4)");
    assertThat(commitFails()).startsWith("23503 ").contains("x_y_fk");
  }

  @Test
  void setConstraints() {
    schema();
    run("BEGIN", "SET CONSTRAINTS dfk DEFERRED", "INSERT INTO d VALUES (1, 9)");
    final Throwable named = catchThrowable(() -> run("SET CONSTRAINTS dfk IMMEDIATE"));
    assertThat(named).hasMessageContaining("\"dfk\"");
    assertThat(PostgreSQLErrors.sqlState(named)).isEqualTo("23503");
    assertThat(refused("SELECT 1")).startsWith("25P02 ");
    run("ROLLBACK", "BEGIN", "SET CONSTRAINTS ALL DEFERRED", "INSERT INTO d VALUES (1, 9)", "INSERT INTO p VALUES (9)",
        "SET CONSTRAINTS public.dfk IMMEDIATE");
    // immediate from now on
    assertThat(refused("INSERT INTO d VALUES (2, 10)")).startsWith("23503 ");
    run("ROLLBACK", "BEGIN", "SET CONSTRAINTS ALL IMMEDIATE");
    assertThat(refused("INSERT INTO c VALUES (1, 9, NULL)")).startsWith("23503 ");
    // a name after ALL, and ALL after a name
    run("ROLLBACK", "BEGIN", "SET CONSTRAINTS ALL IMMEDIATE", "SET CONSTRAINTS cfk DEFERRED", "INSERT INTO c VALUES (1, 9, NULL)");
    final Throwable all = catchThrowable(() -> run("SET CONSTRAINTS ALL IMMEDIATE"));
    assertThat(PostgreSQLErrors.sqlState(all)).isEqualTo("23503");
    // the setting ends with the transaction
    run("ROLLBACK", "BEGIN");
    assertThat(refused("INSERT INTO d VALUES (1, 9)")).startsWith("23503 ");
    run("ROLLBACK", "SET CONSTRAINTS ALL DEFERRED");
    assertThat(refused("INSERT INTO d VALUES (1, 9)")).startsWith("23503 ");

    assertThat(refused("SET CONSTRAINTS cim DEFERRED")).startsWith("42809 constraint \"cim\" is not deferrable");
    assertThat(refused("SET CONSTRAINTS p_pkey IMMEDIATE")).startsWith("42809 ");
    assertThat(refused("SET CONSTRAINTS nosuch DEFERRED")).startsWith("42704 constraint \"nosuch\" does not exist");
    assertThat(refused("SET CONSTRAINTS nosuch.cfk DEFERRED")).startsWith("3F000 schema \"nosuch\" does not exist");
  }

  /** Outside a statement there is nothing that takes back what a refused check did, so all of it is checked again. */
  @Test
  void aModeThatIsRefusedInTheJavaApiLosesNoCheck() {
    schema();
    run("INSERT INTO p VALUES (1)", "CREATE TABLE e (id int PRIMARY KEY REFERENCES p ON DELETE CASCADE DEFERRABLE)",
        "CREATE TABLE f (id int PRIMARY KEY REFERENCES e)", "INSERT INTO e VALUES (1)");
    final TransactionContext transaction = ((DatabaseInternal) database).getTransaction();
    for (final boolean right : new boolean[] { false, true }) {
      database.begin();
      transaction.setConstraintMode(null, true);
      run("INSERT INTO c VALUES (1, 9, NULL)", "DELETE FROM p WHERE id = 1");
      assertThat(failure(() -> transaction.setConstraintMode(null, false))).startsWith("23503 ").contains("\"cfk\"");
      if (right) {
        // the key is deferred still
        run("INSERT INTO p VALUES (9)");
        database.commit();
      } else
        assertThat(failure(database::commit)).startsWith("23503 ").contains("\"cfk\"");
    }
    assertThat(rows("SELECT id FROM p")).containsExactly("[9]");
    assertThat(rows("SELECT id FROM e")).isEmpty();
    assertThat(rows("SELECT a FROM c")).containsExactly("[9]");
  }

  @Test
  void theDeclarationIsKeptAndShown() {
    schema();
    final String constraints = "SELECT constraint_name, is_deferrable, initially_deferred FROM information_schema.table_constraints"
        + " WHERE table_name = 'c' AND constraint_type = 'FOREIGN KEY' ORDER BY constraint_name";
    assertThat(rows(constraints)).containsExactly("[cfk, YES, YES]", "[cim, NO, NO]");
    reopenDatabase();
    assertThat(rows(constraints)).containsExactly("[cfk, YES, YES]", "[cim, NO, NO]");
    run("BEGIN", "INSERT INTO c VALUES (1, 7, NULL)", "INSERT INTO p VALUES (7)", "COMMIT");
    run("ALTER TABLE c ALTER CONSTRAINT cfk NOT DEFERRABLE", "ALTER TABLE c ALTER CONSTRAINT cim DEFERRABLE INITIALLY DEFERRED");
    assertThat(rows(constraints)).containsExactly("[cfk, NO, NO]", "[cim, YES, YES]");
    // a rename of a column and of a table keeps it
    run("ALTER TABLE c RENAME COLUMN b TO bb", "ALTER TABLE p RENAME TO pp", "ALTER TABLE c RENAME CONSTRAINT cim TO cim2");
    assertThat(rows(constraints)).containsExactly("[cfk, NO, NO]", "[cim2, YES, YES]");
    assertThat(refused("ALTER TABLE c ALTER CONSTRAINT nosuch DEFERRABLE"))
        .startsWith("42704 constraint \"nosuch\" of relation \"c\" does not exist");
    assertThat(refused("ALTER TABLE c ALTER CONSTRAINT c_pkey DEFERRABLE")).startsWith("42809 ");
  }

  @Test
  void clausesThatPostgreSQLRefuses() {
    run("CREATE TABLE p (id int PRIMARY KEY)");
    for (final String column : new String[] { "a int CHECK (a > 0) DEFERRABLE", "a int NOT NULL DEFERRABLE", "a int DEFAULT 1 DEFERRABLE",
        "a int DEFERRABLE", "a int REFERENCES p DEFERRABLE NOT DEFERRABLE", "a int REFERENCES p NOT DEFERRABLE INITIALLY DEFERRED",
        "a int REFERENCES p INITIALLY DEFERRED INITIALLY IMMEDIATE", "a int REFERENCES p DEFERRABLE DEFERRABLE" })
      assertThat(refused("CREATE TABLE t (" + column + ")")).as(column).startsWith("42601 ");
    assertThat(refused("CREATE TABLE t (a int, CHECK (a > 0) DEFERRABLE)"))
        .startsWith("0A000 CHECK constraints cannot be marked DEFERRABLE");
    // PostgreSQL takes these, and the language does not yet
    for (final String key : new String[] { "a int UNIQUE DEFERRABLE", "a int PRIMARY KEY INITIALLY DEFERRED",
        "a int, UNIQUE (a) DEFERRABLE" })
      assertThat(refused("CREATE TABLE t (" + key + ")")).as(key).startsWith("0A000 ");
    run("CREATE TABLE t (a int, UNIQUE (a) NOT DEFERRABLE INITIALLY IMMEDIATE, CHECK (a > 0) NOT DEFERRABLE)");
    // INITIALLY DEFERRED alone makes the key deferrable
    run("CREATE TABLE u (a int REFERENCES p INITIALLY DEFERRED)", "BEGIN", "INSERT INTO u VALUES (5)", "INSERT INTO p VALUES (5)",
        "COMMIT");
  }

  @Test
  void aTableIsNotChangedWhileACheckWaits() {
    schema();
    for (final String[] ddl : new String[][] { { "ALTER TABLE c DROP CONSTRAINT cim", "ALTER TABLE" }, { "TRUNCATE c", "TRUNCATE" } }) {
      run("BEGIN", "INSERT INTO c VALUES (1, 9, NULL)");
      assertThat(refused(ddl[0])).startsWith("55006 cannot " + ddl[1] + " \"c\" because it has pending trigger events");
      run("ROLLBACK");
    }
    // nothing waits after SET CONSTRAINTS ALL IMMEDIATE
    run("BEGIN", "INSERT INTO p VALUES (9)", "INSERT INTO c VALUES (1, 9, NULL)", "SET CONSTRAINTS ALL IMMEDIATE",
        "ALTER TABLE c DROP CONSTRAINT cim", "COMMIT");
  }

  @Test
  void theOtherLanguagesAreCheckedAtCommitAsBefore() {
    schema();
    database.transaction(() -> {
      database.command("sql", "INSERT INTO c SET id = 1, a = 7").close();
      database.command("sql", "INSERT INTO p SET id = 7").close();
    });
    assertThat(failure(() -> database.transaction(() -> database.command("sql", "INSERT INTO c SET id = 2, a = 9").close())))
        .contains("violates foreign key constraint \"cfk\"");
    // a write of sql in a block of this language waits for its commit too
    run("BEGIN");
    database.command("sql", "INSERT INTO c SET id = 3, a = 8").close();
    run("INSERT INTO p VALUES (8)", "COMMIT");
  }

  @Test
  void aKeyWrittenBeforeHasNoDeferral() {
    final List<ForeignKey> keys = ForeignKey.fromJson(
        "[{\"name\":\"k\",\"columns\":[\"a\"],\"table\":\"p\",\"references\":[\"id\"],\"onDelete\":\"NO_ACTION\",\"onUpdate\":\"NO_ACTION\"}]");
    assertThat(keys.getFirst().deferral()).isEqualTo(ForeignKey.Deferral.NOT_DEFERRABLE);
    assertThat(ForeignKey.toJson(keys)).doesNotContain("deferral");
  }

  @Test
  void aStatementThatIsUndoneLeavesNoCheckBehind() {
    run("CREATE TABLE p (id integer PRIMARY KEY)",
        "CREATE TABLE c (id integer PRIMARY KEY, later integer, now integer,"
            + " CONSTRAINT c_later FOREIGN KEY (later) REFERENCES p DEFERRABLE INITIALLY DEFERRED,"
            + " CONSTRAINT c_now FOREIGN KEY (now) REFERENCES p)");
    // a transaction of the caller, where a failed statement is undone and the transaction goes on
    database.begin();

    assertThat(refused("INSERT INTO c VALUES (1, 98, 99)")).startsWith("23503");
    assertThat(refused("INSERT INTO c VALUES (1, 98, NULL), (1, 98, NULL)")).startsWith("23505");
    // PostgreSQL refuses this while a check waits for the table: none does
    run("TRUNCATE TABLE c");
    database.commit();
  }

  /** The check remembers the last row that took the value, and that row is gone here: an earlier one still has the value (#975). */
  @Test
  void aStatementThatIsUndoneKeepsTheCheckOfAnEarlierRowOfTheSameValue() {
    run("CREATE TABLE p (id integer PRIMARY KEY)",
        "CREATE TABLE c (id integer PRIMARY KEY, a integer CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED)", "INSERT INTO p VALUES (7)");
    final String undone = "INSERT INTO c VALUES (2, 98), (2, 98)";

    database.begin();
    run("INSERT INTO c VALUES (1, 98)");
    assertThat(refused(undone)).startsWith("23505");
    // takes the place of the row that was taken back, with a value that is there
    run("INSERT INTO c VALUES (3, 7)");
    assertThat(failure(database::commit)).startsWith("23503").contains("Key (a)=(98)");
    assertThat(rows("SELECT id FROM c")).isEmpty();

    database.begin();
    run("INSERT INTO c VALUES (1, 98)");
    assertThat(refused(undone)).startsWith("23505");
    run("INSERT INTO p VALUES (98)");
    database.commit();
    assertThat(rows("SELECT id FROM c")).containsExactly("[1]");

    // no row has the value any more
    database.begin();
    run("INSERT INTO c VALUES (4, 97)");
    assertThat(refused("INSERT INTO c VALUES (5, 97), (5, 97)")).startsWith("23505");
    run("DELETE FROM c WHERE id = 4", "INSERT INTO c VALUES (6, 7)");
    database.commit();
    assertThat(rows("SELECT id FROM c ORDER BY id")).containsExactly("[1]", "[6]");

    // the same with a savepoint that is taken back
    database.begin();
    final TransactionContext tx = ((DatabaseInternal) database).getTransaction();
    run("INSERT INTO c VALUES (7, 96)");
    tx.setSavepoint("s");
    run("INSERT INTO c VALUES (8, 96)");
    tx.rollbackToSavepoint("s");
    run("INSERT INTO c VALUES (9, 7)");
    assertThat(failure(database::commit)).startsWith("23503").contains("Key (a)=(96)");
    assertThat(rows("SELECT id FROM c ORDER BY id")).containsExactly("[1]", "[6]");
  }

  /** A constraint of the name that refers to another table takes the place of the first one, until it is taken back. */
  @Test
  void aConstraintThatIsReplacedAfterASavepointIsTheFirstOneAgain() throws InterruptedException {
    run("CREATE TABLE p (id integer PRIMARY KEY)", "CREATE TABLE q (id integer PRIMARY KEY)",
        "CREATE TABLE c (id integer PRIMARY KEY, a integer CONSTRAINT cfk REFERENCES p)", "INSERT INTO p VALUES (6)", "INSERT INTO q VALUES (6)");
    database.begin();
    run("DELETE FROM p WHERE id = 6", "SAVEPOINT s", "ALTER TABLE c DROP CONSTRAINT cfk",
        "ALTER TABLE c ADD CONSTRAINT cfk FOREIGN KEY (a) REFERENCES q", "DELETE FROM q WHERE id = 6", "ROLLBACK TO s");
    final Thread other = new Thread(() -> run("INSERT INTO c VALUES (1, 6)"));
    other.start();
    other.join();
    assertThat(failure(database::commit)).contains("cfk");
    assertThat(rows("SELECT id FROM c")).containsExactly("[1]");
    assertThat(rows("SELECT id FROM p")).containsExactly("[6]");
  }

  @Test
  void aRefusedSetConstraintsKeepsTheCheckAndTheMode() {
    run("CREATE TABLE p (id integer PRIMARY KEY)",
        "CREATE TABLE c (pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED)");
    database.begin();
    run("INSERT INTO c VALUES (1)");

    assertThat(refused("SET CONSTRAINTS ALL IMMEDIATE")).startsWith("23503");
    // still deferred, and still waiting
    run("INSERT INTO c VALUES (2)", "INSERT INTO p VALUES (2)");
    assertThat(failure(database::commit)).startsWith("23503").contains("(pid)=(1)");
  }


  /** Django writes each of its foreign keys {@code DEFERRABLE INITIALLY DEFERRED}: its tables are created as it writes them. */
  @Test
  void theSchemaOfDjangoIsAccepted() throws IOException {
    try (final InputStream script = getClass().getResourceAsStream("/postgresql-django-auth-admin.sql")) {
      for (final String line : new String(script.readAllBytes(), StandardCharsets.UTF_8).split("\n"))
        if ("BEGIN;".equals(line))
          run("BEGIN");
        else if ("COMMIT;".equals(line))
          run("COMMIT");
        else if (!line.startsWith("--"))
          run(line);
    }
    assertThat(rows("SELECT count(*) FROM information_schema.table_constraints WHERE initially_deferred = 'YES'"))
        .containsExactly("[9]");

    // a row before the row it refers to, as Django loads a fixture
    run("BEGIN", "INSERT INTO auth_user_groups (id, user_id, group_id) VALUES (1, 7, 8)",
        "INSERT INTO auth_group (id, name) VALUES (8, 'staff')",
        "INSERT INTO auth_user (id, password, is_superuser, username, first_name, last_name, email, is_staff, is_active,"
            + " date_joined) VALUES (7, 'x', false, 'ann', '', '', '', true, true, now())",
        "COMMIT");
  }


  @Test
  void aCheckThatWaitsKeepsBothTables() {
    run("CREATE TABLE p (id integer PRIMARY KEY)",
        "CREATE TABLE c (pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED)", "INSERT INTO p VALUES (1)",
        "INSERT INTO c VALUES (1)", "BEGIN", "DELETE FROM p");

    assertThat(refused("ALTER TABLE c DROP CONSTRAINT cfk")).startsWith("55006");
    run("ROLLBACK");
  }

  @Test
  void setConstraintsReadsTheDeclaredKeyAndNotWhatASubtypeInherits() {
    run("CREATE TABLE p (id integer PRIMARY KEY)",
        "CREATE TABLE c (pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE)");
    database.command("sql", "CREATE VERTEX TYPE c2 EXTENDS c");

    run("BEGIN", "SET CONSTRAINTS cfk DEFERRED", "COMMIT");
  }

  @Test
  void aKeyThatIsMadeDeferredAfterAWriteWaits() {
    run("CREATE TABLE p (id integer PRIMARY KEY)", "CREATE TABLE c (id integer, pid integer CONSTRAINT cfk REFERENCES p)",
        "BEGIN", "INSERT INTO p VALUES (7)", "INSERT INTO c VALUES (1, 7)",
        "ALTER TABLE c ALTER CONSTRAINT cfk DEFERRABLE INITIALLY DEFERRED", "DELETE FROM c", "DELETE FROM p",
        "INSERT INTO c VALUES (2, 7)", "INSERT INTO p VALUES (7)", "COMMIT");
  }

  @Test
  void anActionThatIsOwedIsNotLostWithAStatementThatIsUndone() {
    run("CREATE TABLE p (id integer PRIMARY KEY)", "CREATE TABLE c (pid integer REFERENCES p ON DELETE CASCADE)",
        "CREATE TABLE d (pid integer REFERENCES p)", "INSERT INTO p VALUES (1)", "INSERT INTO c VALUES (1)");
    database.begin();
    database.command("sql", "DELETE FROM p");

    assertThat(refused("INSERT INTO d VALUES (9)")).startsWith("23503");
    database.commit();
    assertThat(rows("SELECT pid FROM c")).isEmpty();
  }


  @Test
  void aTruncateLeavesNoCheckWaiting() {
    run("CREATE TABLE p (id integer PRIMARY KEY)",
        "CREATE TABLE c (pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED)", "INSERT INTO p VALUES (1)",
        "INSERT INTO c VALUES (1)");

    run("BEGIN", "TRUNCATE p, c", "TRUNCATE p, c", "ALTER TABLE c ADD COLUMN x integer", "COMMIT");
  }

  @Test
  void aRenamedConstraintKeepsItsModeAndABrokenDeclarationIsNoKey() {
    run("CREATE TABLE p (id integer PRIMARY KEY)", "CREATE TABLE c (pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE)",
        "CREATE TABLE other (id integer)");
    database.command("sql", "ALTER TYPE other CUSTOM arcadedb_foreignKeys = 'no list'");

    run("BEGIN", "SET CONSTRAINTS cfk DEFERRED", "ALTER TABLE c RENAME CONSTRAINT cfk TO cfk2", "INSERT INTO c VALUES (9)",
        "INSERT INTO p VALUES (9)", "COMMIT");
  }


  @Test
  void aNameInAnotherCaseFindsTheCheckThatWaits() {
    run("CREATE TABLE \"Person\" (id integer PRIMARY KEY)",
        "CREATE TABLE c (pid integer REFERENCES \"Person\" DEFERRABLE INITIALLY DEFERRED)");

    for (final String statement : List.of("ALTER TABLE person ADD COLUMN x integer", "TRUNCATE TABLE person, c",
        "DROP TABLE person CASCADE")) {
      run("BEGIN", "INSERT INTO c VALUES (1)");
      assertThat(refused(statement)).as(statement).startsWith("55006");
      run("ROLLBACK");
    }
  }

}
