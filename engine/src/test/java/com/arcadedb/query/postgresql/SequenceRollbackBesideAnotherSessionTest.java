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
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A sequence changes at once, for every session. The rollback of a change keeps what another session did with the sequence since: it
 * gives no value twice, and it leaves no two sequences with one name (fork issue #897). The other session is another thread.
 */
class SequenceRollbackBesideAnotherSessionTest extends TestHelper {

  @Test
  void aRolledBackRestartStaysWhereAnotherSessionTookValues() {
    sql("CREATE SEQUENCE s");
    number("SELECT nextval('s') AS n");
    database.begin();
    sql("ALTER SEQUENCE s RESTART WITH 1000");
    elsewhere(() -> sql("SELECT nextval('s')"));
    elsewhere(() -> sql("SELECT nextval('s')"));
    database.rollback();

    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(1002);
  }

  @Test
  void aRolledBackRestartOfTheSequenceOfAColumnGivesNoValueTwice() {
    sql("CREATE TABLE t (id serial PRIMARY KEY, v integer)");
    sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    sql("ALTER SEQUENCE t_id_seq RESTART WITH 1000");
    elsewhere(() -> sql("INSERT INTO t (v) VALUES (2)"));
    database.rollback();

    sql("INSERT INTO t (v) VALUES (3)");
    assertThat(ids()).containsExactlyInAnyOrder("1", "1000", "1001");
  }

  @Test
  void aRolledBackRestartLeavesALaterRestartOfAnotherSession() {
    for (final String later : List.of("500", "50", "2")) {
      sql("CREATE SEQUENCE s");
      number("SELECT nextval('s') AS n");
      database.begin();
      sql("ALTER SEQUENCE s RESTART WITH 50");
      elsewhere(() -> sql("ALTER SEQUENCE s RESTART WITH " + later));
      database.rollback();

      assertThat(number("SELECT nextval('s') AS n")).as(later).isEqualTo(Long.parseLong(later));
      sql("DROP SEQUENCE s");
    }
  }

  @Test
  void aRolledBackRestartOfTheSequenceOfAColumnLeavesALaterRestartOfAnotherSession() {
    // the other session restarts where the statement did, which the value of the counter alone does not tell apart
    for (final String[] restart : new String[][] { { "ALTER SEQUENCE t_id_seq RESTART WITH 50", "50" },
        { "TRUNCATE t RESTART IDENTITY", "1" } }) {
      sql("CREATE TABLE t (id serial, v integer)");
      sql("INSERT INTO t (v) VALUES (1)");
      database.begin();
      sql(restart[0]);
      elsewhere(() -> sql("ALTER SEQUENCE t_id_seq RESTART WITH " + restart[1]));
      database.rollback();

      sql("INSERT INTO t (v) VALUES (3)");
      assertThat(ids()).as(restart[0]).containsExactlyInAnyOrder("1", restart[1]);
      sql("DROP TABLE t");
    }
  }

  @Test
  void aRolledBackRestartOfASequenceThatTheTransactionThenDroppedGivesThePositionBack() {
    sql("CREATE SEQUENCE s");
    number("SELECT nextval('s') AS n");
    database.begin();
    sql("ALTER SEQUENCE s RESTART WITH 50");
    sql("DROP SEQUENCE s");
    database.rollback();

    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(2);
  }

  @Test
  void twoRolledBackRestartsOfOneTransactionGiveTheFirstPositionBack() {
    sql("CREATE SEQUENCE s");
    sql("CREATE TABLE t (id serial, v integer)");
    number("SELECT nextval('s') AS n");
    sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    sql("ALTER SEQUENCE s RESTART WITH 50");
    sql("ALTER SEQUENCE s RESTART WITH 60");
    sql("ALTER SEQUENCE t_id_seq RESTART WITH 50");
    sql("ALTER SEQUENCE t_id_seq RESTART WITH 60");
    database.rollback();

    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(2);
    sql("INSERT INTO t (v) VALUES (2)");
    assertThat(ids()).containsExactlyInAnyOrder("1", "2");
  }

  @Test
  void aRolledBackRestartLeavesTheSetvalOfAnotherSession() {
    for (final String made : List.of("CREATE SEQUENCE s", "CREATE TABLE t (id serial)")) {
      sql(made);
      final String name = made.startsWith("CREATE SEQUENCE") ? "s" : "t_id_seq";
      sql("SELECT setval('" + name + "', 100)");
      database.begin();
      sql("ALTER SEQUENCE " + name + " RESTART WITH 50");
      elsewhere(() -> sql("SELECT setval('" + name + "', 5)"));
      database.rollback();

      assertThat(number("SELECT nextval('" + name + "') AS n")).as(made).isEqualTo(6);

      // that of the session itself goes back with the restart, also after one of another session before it (a lower one)
      database.begin();
      sql("ALTER SEQUENCE " + name + " RESTART WITH 50");
      sql("SELECT setval('" + name + "', 2)");
      database.rollback();

      assertThat(number("SELECT nextval('" + name + "') AS n")).as(made).isEqualTo(7);
      sql(name.equals("s") ? "DROP SEQUENCE s" : "DROP TABLE t");
    }
  }

  @Test
  void aRolledBackRestartIdentityGivesNoValueTwice() {
    sql("CREATE TABLE t (id serial, v integer)");
    sql("INSERT INTO t (v) VALUES (1)");
    database.begin();
    sql("TRUNCATE t RESTART IDENTITY");
    elsewhere(() -> sql("INSERT INTO t (v) VALUES (2), (2)"));
    database.rollback();

    sql("INSERT INTO t (v) VALUES (3)");
    // the first 1 is the row that the rollback gave back, the second one is the other session's
    assertThat(ids()).containsExactlyInAnyOrder("1", "1", "2", "3");
  }

  @Test
  void aRolledBackRenameLeavesTheNameToTheSequenceMadeSince() {
    sql("CREATE SEQUENCE s");
    number("SELECT nextval('s') AS n");
    database.begin();
    sql("ALTER SEQUENCE s RENAME TO x");
    elsewhere(() -> sql("CREATE SEQUENCE s"));
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("s", "x");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(1);
    assertThat(number("SELECT nextval('x') AS n")).isEqualTo(2);
  }

  @Test
  void aRolledBackRenameLeavesTheNameToTheTableMadeSince() {
    sql("CREATE SEQUENCE s");
    database.begin();
    sql("ALTER SEQUENCE s RENAME TO x");
    elsewhere(() -> sql("CREATE TABLE s (id integer)"));
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("x");
  }

  @Test
  void aRolledBackRenameOfTheSequenceOfAColumnLeavesTheNameToTheSequenceMadeSince() {
    for (final String declared : List.of("serial", "integer GENERATED ALWAYS AS IDENTITY")) {
      sql("CREATE TABLE t (id " + declared + ", v integer)");
      database.begin();
      sql("ALTER SEQUENCE t_id_seq RENAME TO x");
      elsewhere(() -> sql("CREATE SEQUENCE t_id_seq"));
      database.rollback();

      sql("INSERT INTO t (v) VALUES (1)");
      assertThat(number("SELECT nextval('x') AS n")).as(declared).isEqualTo(2);
      assertThat(number("SELECT nextval('t_id_seq') AS n")).as(declared).isEqualTo(1);
      sql("DROP SEQUENCE t_id_seq");
      sql("DROP TABLE t");
    }
  }

  @Test
  void aRolledBackOptionDoesNotTakeBackARenameOfAnotherSession() {
    sql("CREATE SEQUENCE s MAXVALUE 300");
    database.begin();
    sql("ALTER SEQUENCE s MAXVALUE 100");
    elsewhere(() -> sql("ALTER SEQUENCE s RENAME TO z"));
    elsewhere(() -> sql("CREATE SEQUENCE s"));
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("s", "z");
    assertThat(Sequences.named(database, "z").maximum()).isEqualTo(300);
  }

  @Test
  void aRolledBackRenameDoesNotTakeBackALaterRenameOfAnotherSession() {
    for (final String made : List.of("CREATE SEQUENCE s", "CREATE TABLE t (id serial)",
        "CREATE TABLE t (id integer GENERATED ALWAYS AS IDENTITY)")) {
      sql(made);
      final String name = made.startsWith("CREATE SEQUENCE") ? "s" : "t_id_seq";
      database.begin();
      sql("ALTER SEQUENCE " + name + " RENAME TO x");
      elsewhere(() -> sql("ALTER SEQUENCE x RENAME TO z"));
      database.rollback();

      assertThat(number("SELECT nextval('z') AS n")).as(made).isEqualTo(1);
      sql(name.equals("s") ? "DROP SEQUENCE z" : "DROP TABLE t");
    }
  }

  @Test
  void aRolledBackRenameWithoutAnotherSessionGivesTheNameBack() {
    sql("CREATE SEQUENCE s");
    database.begin();
    sql("ALTER SEQUENCE s RENAME TO x");
    sql("ALTER SEQUENCE x RENAME TO y");
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("s");
  }

  private static void elsewhere(final Runnable action) {
    final Throwable[] failure = new Throwable[1];
    final Thread other = new Thread(action);
    other.setUncaughtExceptionHandler((thread, thrown) -> failure[0] = thrown);
    other.start();
    try {
      other.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
    assertThat(failure[0]).isNull();
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private long number(final String statement) {
    try (final ResultSet result = database.command("postgresql", statement)) {
      return result.next().<Number>getProperty("n").longValue();
    }
  }

  private List<String> ids() {
    try (final ResultSet result = database.query("postgresql", "SELECT id FROM t")) {
      return result.stream().map(row -> String.valueOf(row.<Object>getProperty("id"))).collect(Collectors.toList());
    }
  }
}
