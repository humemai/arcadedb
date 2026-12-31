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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Deferrable foreign keys over the PostgreSQL protocol (fork issue #958). The answers are those of PostgreSQL 18. */
class PostgreSQLDeferrableForeignKeyWireTest extends PostgreSQLSideBySideTestBase {

  private static final String CHILD = "CREATE TABLE c (id integer PRIMARY KEY, pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE INITIALLY DEFERRED)";

  @Test
  void aDeferredKeyIsCheckedAtCommit() throws Exception {
    try (final Connection first = arcade("?prepareThreshold=1"); final Connection second = arcade("")) {
      run(first, "CREATE TABLE p (id integer PRIMARY KEY)");
      run(first, CHILD);

      first.setAutoCommit(false);
      try (final PreparedStatement child = first.prepareStatement("INSERT INTO c VALUES (?, ?)")) {
        for (int i = 1; i <= 3; i++) {
          child.setInt(1, i);
          child.setInt(2, i);
          child.executeUpdate();
        }
      }
      run(first, "INSERT INTO p VALUES (1), (2), (3)");
      first.commit();

      // the parent never comes: nothing of the block stays
      run(first, "INSERT INTO p VALUES (4)");
      run(first, "INSERT INTO c VALUES (5, 99)");
      assertThat(commitError(first)).isEqualTo("23503 insert or update on table \"c\" violates foreign key constraint \"cfk\"");
      assertThat(rows(second, "SELECT id FROM p ORDER BY id")).containsExactly("1", "2", "3");
      assertThat(rows(second, "SELECT id FROM c ORDER BY id")).containsExactly("1", "2", "3");

      // SET CONSTRAINTS is a command of the transaction, not a setting of the session
      run(first, "INSERT INTO c VALUES (6, 98)");
      assertThat(error(first, "SET CONSTRAINTS cfk IMMEDIATE")).startsWith("23503");
      first.rollback();
      try (final Statement statement = first.createStatement()) {
        assertThat(statement.execute("SET CONSTRAINTS ALL IMMEDIATE")).isFalse();
      }
      assertThat(error(first, "INSERT INTO c VALUES (7, 97)")).startsWith("23503");
      first.rollback();
      // the next transaction is deferred again
      run(first, "INSERT INTO c VALUES (8, 4)");
      run(first, "INSERT INTO p VALUES (4)");
      first.commit();
      first.setAutoCommit(true);
      // in autocommit the check comes at the end of the statement
      assertThat(error(first, "INSERT INTO c VALUES (9, 96)")).startsWith("23503");
    }
  }

  @Test
  void aParentAnotherSessionDeletesIsNotLost() throws Exception {
    try (final Connection first = arcade(""); final Connection second = arcade("")) {
      run(first, "CREATE TABLE p (id integer PRIMARY KEY)");
      run(first, CHILD);
      run(first, "INSERT INTO p VALUES (1)");

      first.setAutoCommit(false);
      run(first, "INSERT INTO c VALUES (1, 1)");
      run(second, "DELETE FROM p WHERE id = 1");
      assertThat(commitError(first)).startsWith("23503");
      assertThat(rows(second, "SELECT id FROM c")).isEmpty();
    }
  }

  /** Each statement on PostgreSQL 18 and on the language: the same SQLSTATE, and in the end the same rows. */
  @Test
  void theSameAsPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres(); final Connection postgres = postgres(server, "");
        final Connection arcade = arcade("")) {
      for (final String statement : List.of("CREATE TABLE p (id integer PRIMARY KEY)",
          "CREATE TABLE c (id integer PRIMARY KEY, pid integer, CONSTRAINT cfk FOREIGN KEY (pid) REFERENCES p"
              + " ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED)",
          "CREATE TABLE r (id integer PRIMARY KEY, pid integer CONSTRAINT rfk REFERENCES p ON DELETE RESTRICT DEFERRABLE"
              + " INITIALLY DEFERRED)",
          "CREATE TABLE s (id integer PRIMARY KEY, pid integer CONSTRAINT sfk REFERENCES p ON DELETE CASCADE DEFERRABLE)",
          "CREATE TABLE left_side (id integer PRIMARY KEY, other integer)",
          "CREATE TABLE right_side (id integer PRIMARY KEY, other integer REFERENCES left_side DEFERRABLE INITIALLY DEFERRED)",
          "ALTER TABLE left_side ADD CONSTRAINT left_fk FOREIGN KEY (other) REFERENCES right_side DEFERRABLE INITIALLY DEFERRED",
          // a cycle of two tables
          "BEGIN", "INSERT INTO left_side VALUES (1, 1)", "INSERT INTO right_side VALUES (1, 1)", "COMMIT",
          // the parent goes and comes back
          "INSERT INTO p VALUES (1), (2)", "INSERT INTO c VALUES (1, 1)", "INSERT INTO r VALUES (1, 2)",
          "INSERT INTO s VALUES (1, 1)", "BEGIN", "DELETE FROM p WHERE id = 1", "INSERT INTO p VALUES (1)", "COMMIT",
          // a block rolled back leaves nothing to check
          "BEGIN", "INSERT INTO c VALUES (2, 50)", "ROLLBACK", "BEGIN", "INSERT INTO c VALUES (3, 2)", "COMMIT"))
        both(postgres, arcade, statement);
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
      for (final String table : List.of("p", "c", "r", "s", "left_side", "right_side"))
        same(postgres, arcade, "SELECT * FROM " + table + " ORDER BY id");

      sameError(postgres, arcade, "INSERT INTO c VALUES (4, 50)", "23503");
      sameError(postgres, arcade, "INSERT INTO s VALUES (2, 50)", "23503");
      // RESTRICT is never deferred
      both(postgres, arcade, "BEGIN");
      sameError(postgres, arcade, "DELETE FROM p WHERE id = 2", "23001");
      both(postgres, arcade, "ROLLBACK");
      both(postgres, arcade, "BEGIN");
      sameError(postgres, arcade, "SET CONSTRAINTS sfk, nosuch DEFERRED", "42704");
      both(postgres, arcade, "ROLLBACK");
      sameError(postgres, arcade, "SET CONSTRAINTS s_pkey DEFERRED", "42809");
      sameError(postgres, arcade, "ALTER TABLE c ALTER CONSTRAINT c_pkey DEFERRABLE", "42809");
      for (final String statement : List.of("BEGIN", "SET CONSTRAINTS sfk DEFERRED", "INSERT INTO s VALUES (3, 60)"))
        both(postgres, arcade, statement);
      sameError(postgres, arcade, "COMMIT", "23503");
      for (final String statement : List.of("BEGIN", "INSERT INTO c VALUES (5, 70)"))
        both(postgres, arcade, statement);
      // DDL on a table with a check that waits
      sameError(postgres, arcade, "TRUNCATE TABLE c", "55006");
      both(postgres, arcade, "ROLLBACK");
      for (final String statement : List.of("BEGIN", "SET CONSTRAINTS ALL DEFERRED", "INSERT INTO c VALUES (1000, 2000)"))
        both(postgres, arcade, statement);
      sameError(postgres, arcade, "SET CONSTRAINTS ALL IMMEDIATE", "23503");
      sameError(postgres, arcade, "SELECT 1", "25P02");
      both(postgres, arcade, "ROLLBACK");
      same(postgres, arcade, "SELECT * FROM c ORDER BY id");
      both(postgres, arcade, "ALTER TABLE c ALTER CONSTRAINT cfk NOT DEFERRABLE");
      both(postgres, arcade, "BEGIN");
      sameError(postgres, arcade, "INSERT INTO c VALUES (6, 80)", "23503");
      both(postgres, arcade, "ROLLBACK");
      for (final String table : List.of("p", "c", "r", "s"))
        same(postgres, arcade, "SELECT * FROM " + table + " ORDER BY id");
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  @Test
  void aKeyValueIsNotAnErrorHint() throws Exception {
    try (final Connection connection = arcade(""); final Statement statement = connection.createStatement()) {
      run(connection, "CREATE TABLE p (code text PRIMARY KEY)");
      run(connection, "CREATE TABLE c (code text REFERENCES p DEFERRABLE)");
      final String insert = "INSERT INTO c VALUES ('x. Hint: y')";
      for (final boolean deferred : List.of(false, true)) {
        run(connection, "BEGIN");
        if (deferred) {
          run(connection, "SET CONSTRAINTS ALL DEFERRED");
          run(connection, insert);
        }
        final PSQLException error = assertThrows(PSQLException.class,
            () -> statement.execute(deferred ? "SET CONSTRAINTS ALL IMMEDIATE" : insert));
        assertThat(error.getSQLState()).isEqualTo("23503");
        assertThat(error.getServerErrorMessage().getMessage()).contains("x. Hint: y");
        assertThat(error.getServerErrorMessage().getHint()).isNull();
        run(connection, "ROLLBACK");
      }
    }
  }

  @Test
  void setConstraintsIsNoSettingHoweverItIsSpaced() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE p (id integer PRIMARY KEY)");
      run(connection, "CREATE TABLE c (pid integer CONSTRAINT cfk REFERENCES p DEFERRABLE)");

      run(connection, "BEGIN READ ONLY");
      run(connection, "SET CONSTRAINTS ALL IMMEDIATE");
      run(connection, "ROLLBACK");
      connection.setAutoCommit(false);
      run(connection, "SET CONSTRAINTS\n cfk DEFERRED");
      run(connection, "INSERT INTO c VALUES (1)");
      assertThat(commitError(connection)).startsWith("23503");
    }
  }

  @Test
  void theCatalogTellsTheDeferral() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE p (id integer PRIMARY KEY)");
      run(connection, "CREATE TABLE c (a integer CONSTRAINT a_fk REFERENCES p, b integer CONSTRAINT b_fk REFERENCES p DEFERRABLE,"
          + " d integer CONSTRAINT d_fk REFERENCES p DEFERRABLE INITIALLY DEFERRED)");

      assertThat(rows(connection, "SELECT conname, condeferrable, condeferred, pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint"
          + " WHERE contype = 'f' ORDER BY conname")).containsExactly(//
          "a_fk|f|f|FOREIGN KEY (a) REFERENCES p(id)", //
          "b_fk|t|f|FOREIGN KEY (b) REFERENCES p(id) DEFERRABLE", //
          "d_fk|t|t|FOREIGN KEY (d) REFERENCES p(id) DEFERRABLE INITIALLY DEFERRED");
      assertThat(rows(connection, "SELECT constraint_name, is_deferrable, initially_deferred FROM information_schema.table_constraints"
          + " WHERE constraint_name LIKE '%_fk' ORDER BY 1")).containsExactly("a_fk|NO|NO", "b_fk|YES|NO", "d_fk|YES|YES");
    }
  }

  private static String error(final Connection connection, final String statement) {
    try {
      run(connection, statement);
      return "";
    } catch (final SQLException e) {
      return e.getSQLState() + " " + e.getMessage();
    }
  }

  private static String commitError(final Connection connection) {
    try {
      connection.commit();
      return "";
    } catch (final SQLException e) {
      final String message = e.getMessage().replace("ERROR: ", "");
      return e.getSQLState() + " " + message.split("\n")[0].replaceAll(": Key .*", "");
    }
  }

  private static List<String> rows(final Connection connection, final String query) throws SQLException {
    final List<String> rows = new ArrayList<>();
    try (final Statement statement = connection.createStatement(); final ResultSet result = statement.executeQuery(query)) {
      while (result.next()) {
        final StringBuilder row = new StringBuilder();
        for (int i = 1; i <= result.getMetaData().getColumnCount(); i++)
          row.append(i > 1 ? "|" : "").append(result.getString(i));
        rows.add(row.toString());
      }
    }
    return rows;
  }
}
