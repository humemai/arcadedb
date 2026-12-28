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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One ALTER TABLE that drops a column and adds one (fork issue #661). Every value here is the one of a PostgreSQL 18 server: the
 * columns are dropped first, then the others are added in the order of the statement, and a table that loses its only column
 * keeps the one that the statement adds.
 */
class AlterTableDropAndAddTest extends TestHelper {

  @Test
  void aColumnIsDroppedAndAddedAgainWithAnotherType() {
    run("CREATE TABLE t (a int, b int)");
    run("INSERT INTO t VALUES (1, 2)");
    run("ALTER TABLE t DROP COLUMN a, ADD COLUMN a text");
    assertThat(columns("t")).containsExactly("b integer", "a text");
    assertThat(rows("SELECT b, a FROM t")).containsExactly("2|null");
  }

  @Test
  void theColumnsAreDroppedFirstWhateverTheOrderOfTheStatement() {
    run("CREATE TABLE u (a int, b int)");
    run("INSERT INTO u VALUES (1, 2)");
    run("ALTER TABLE u ADD COLUMN z int DEFAULT 5, DROP COLUMN a");
    assertThat(rows("SELECT b, z FROM u")).containsExactly("2|5");
    run("ALTER TABLE u DROP COLUMN z, ADD COLUMN z text DEFAULT 'x', ADD COLUMN y int");
    assertThat(rows("SELECT b, z, y FROM u")).containsExactly("2|x|null");
    // IF NOT EXISTS is read once the drops are done
    run("ALTER TABLE u ADD COLUMN IF NOT EXISTS b int, DROP COLUMN b");
    assertThat(columns("u")).containsExactly("z text", "y integer", "b integer");
    assertThat(rows("SELECT z, y, b FROM u")).containsExactly("x|null|null");
  }

  @Test
  void aColumnAddedByTheStatementCannotBeDropped() {
    run("CREATE TABLE t (a int, b int)");
    expect("42703", "ALTER TABLE t ADD COLUMN q int, DROP COLUMN q", "ALTER TABLE t DROP COLUMN q, ADD COLUMN q int");
    expect("42701", "ALTER TABLE t ADD COLUMN c int, ADD COLUMN c int");
    assertThat(columns("t")).containsExactly("a integer", "b integer");
  }

  @Test
  void aFailedStatementLeavesTheColumnAndItsValues() {
    run("CREATE TABLE t (a int, b int)");
    run("INSERT INTO t VALUES (1, 2)");
    expect("23502", "ALTER TABLE t DROP COLUMN a, ADD COLUMN a int NOT NULL");
    assertThat(columns("t")).containsExactly("a integer", "b integer");
    assertThat(rows("SELECT a, b FROM t")).containsExactly("1|2");
    run("ALTER TABLE t DROP COLUMN a, ADD COLUMN a int NOT NULL DEFAULT 3");
    assertThat(rows("SELECT b, a FROM t")).containsExactly("2|3");
  }

  @Test
  void theOnlyColumnOfATableCanGoWhenTheStatementAddsOne() {
    run("CREATE TABLE s (a int)");
    run("INSERT INTO s VALUES (1)");
    run("ALTER TABLE s DROP COLUMN a, ADD COLUMN b text");
    assertThat(columns("s")).containsExactly("b text");
    assertThat(rows("SELECT b FROM s")).containsExactly("null");
    run("ALTER TABLE s DROP COLUMN b, ADD COLUMN b int");
    assertThat(columns("s")).containsExactly("b integer");
    run("ALTER TABLE s DROP COLUMN b, ADD COLUMN IF NOT EXISTS b text");
    assertThat(columns("s")).containsExactly("b text");
    // the columns of the statement all go, and one comes
    run("CREATE TABLE w (b int, a int)");
    run("ALTER TABLE w DROP COLUMN b, DROP COLUMN a, ADD COLUMN a int");
    assertThat(columns("w")).containsExactly("a integer");
    // a table without a column is not supported, as for a DROP COLUMN alone
    assertThat(failure("ALTER TABLE w DROP COLUMN a")).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);
    assertThat(columns("w")).containsExactly("a integer");
  }

  @Test
  void theKeysAndIndexesOfTheDroppedColumnGoAndTheNewColumnMayTakeTheirNames() {
    run("CREATE TABLE v (id int PRIMARY KEY, a int UNIQUE, b int CHECK (b > 0), c int)");
    run("CREATE INDEX v_c ON v (c)");
    run("INSERT INTO v VALUES (1, 10, 5, 7)");
    run("ALTER TABLE v DROP COLUMN a, ADD COLUMN a text UNIQUE");
    run("ALTER TABLE v DROP COLUMN b, ADD COLUMN b int CHECK (b < 0)");
    run("ALTER TABLE v DROP COLUMN c, ADD COLUMN c text");
    assertThat(columns("v")).containsExactly("id integer", "a text", "b integer", "c text");
    assertThat(rows("SELECT id, a, b, c FROM v")).containsExactly("1|null|null|null");
    run("INSERT INTO v (id, a, b, c) VALUES (3, 'x', -5, 'q')");
    expect("23505", "INSERT INTO v (id, a, b, c) VALUES (4, 'x', -6, 'q')");
    expect("23514", "INSERT INTO v (id, a, b, c) VALUES (5, 'y', 5, 'q')");
    // the key of the dropped column is gone, so its name is free
    run("CREATE TABLE s3 (a int UNIQUE, b int)");
    run("ALTER TABLE s3 DROP COLUMN a, ADD COLUMN a int CONSTRAINT s3_a_key UNIQUE");
    run("ALTER TABLE s3 ADD COLUMN c int, DROP COLUMN a, ADD COLUMN a int CONSTRAINT s3_a_key CHECK (a > 0)");
    assertThat(columns("s3")).containsExactly("b integer", "c integer", "a integer");
  }

  @Test
  void aColumnThatAKeyOrAViewDependsOnIsStillRefused() {
    run("CREATE TABLE z (a int PRIMARY KEY, b int)");
    run("CREATE TABLE zc (r int REFERENCES z (a))");
    expect("2BP01", "ALTER TABLE z DROP COLUMN a, ADD COLUMN a int");
    run("ALTER TABLE z DROP COLUMN a CASCADE, ADD COLUMN a int PRIMARY KEY");
    run("CREATE VIEW vv AS SELECT b FROM z");
    expect("2BP01", "ALTER TABLE z DROP COLUMN b, ADD COLUMN b int");
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private Throwable failure(final String statement) {
    return catchThrowable(() -> run(statement));
  }

  private static Throwable catchThrowable(final Runnable action) {
    try {
      action.run();
    } catch (final Throwable e) {
      return e;
    }
    throw new AssertionError("The statement did not fail");
  }

  private void expect(final String code, final String... statements) {
    for (final String statement : statements) {
      final Throwable failure = failure(statement);
      String found = null;
      for (Throwable cause = failure; cause != null && found == null; cause = cause.getCause())
        if (cause instanceof PostgreSQLError) {
          try {
            found = (String) cause.getClass().getMethod("getSqlState").invoke(cause);
          } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
          }
        }
      assertThat(found).as(statement).isEqualTo(code);
    }
  }

  /** The columns of the table in the order of information_schema, each as its name and type. */
  private List<String> columns(final String table) {
    return rows("SELECT column_name, data_type FROM information_schema.columns WHERE table_name = '" + table
        + "' ORDER BY ordinal_position").stream().map(row -> row.replace('|', ' ')).toList();
  }

  private List<String> rows(final String query) {
    final List<String> out = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", query)) {
      while (rows.hasNext()) {
        final var row = rows.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(String.valueOf((Object) row.getProperty(name)));
        out.add(String.join("|", values));
      }
    }
    return out;
  }
}
