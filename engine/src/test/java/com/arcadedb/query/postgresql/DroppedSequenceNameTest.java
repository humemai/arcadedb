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
import com.arcadedb.query.postgresql.catalog.EnumTypes;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.Views;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The name of a sequence that a transaction dropped stays taken until that transaction ends, so that a rollback never leaves two
 * sequences with one name (fork issue #918). PostgreSQL makes the other session wait. The other session is another thread.
 */
class DroppedSequenceNameTest extends TestHelper {

  @Test
  void anotherSessionCannotTakeTheNameOfADroppedSequenceBeforeTheTransactionEnds() {
    sql("CREATE SEQUENCE s");
    sql("CREATE SEQUENCE other");
    sql("CREATE TABLE t (id integer)");
    number("SELECT nextval('s') AS n");
    database.begin();
    sql("DROP SEQUENCE s");

    for (final String statement : new String[] { "CREATE SEQUENCE s", "CREATE SEQUENCE IF NOT EXISTS s", "CREATE TABLE s (id integer)",
        "CREATE VIEW s AS SELECT 1", "CREATE TABLE IF NOT EXISTS s (id integer)", "CREATE TABLE IF NOT EXISTS s AS SELECT 1",
        "CREATE INDEX IF NOT EXISTS s ON t (id)", "ALTER SEQUENCE other RENAME TO s", "ALTER TABLE t RENAME TO s" })
      assertThat(elsewhere(statement)).as(statement).isEqualTo("42P07");
    assertThat(elsewhere("SELECT nextval('s')")).isEqualTo("42P01");
    assertThat(elsewhere("DROP SEQUENCE s")).isEqualTo("42P01");
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("other", "s");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(2);
  }

  /** The name is taken, but nothing is there of it: a statement about it answers as for an absent name (fork issue #937). */
  @Test
  void anotherSessionFindsNoRelationOfTheNameOfADroppedSequence() {
    sql("CREATE SEQUENCE q");
    database.begin();
    sql("DROP SEQUENCE q");

    assertThat(elsewhere("ALTER SEQUENCE IF EXISTS q OWNER TO root")).isNull();
    assertThat(elsewhere("ALTER SEQUENCE IF EXISTS q RESTART")).isNull();
    for (final String statement : new String[] { "COMMENT ON TABLE q IS 'x'", "COMMENT ON VIEW q IS 'x'", "COMMENT ON INDEX q IS 'x'",
        "ALTER SEQUENCE q OWNER TO root" })
      assertThat(elsewhere(statement)).as(statement).isEqualTo("42P01");
    database.rollback();
  }

  /** PostgreSQL gives an index no row type, so it may have the name of a type (fork issue #951). */
  @Test
  void anIndexOfAnotherSessionMayTakeTheNameOfADroppedType() {
    sql("CREATE TYPE e AS ENUM ('a')");
    sql("CREATE VIEW v AS SELECT 1 AS n");
    sql("CREATE TABLE indexed (id integer)");
    database.begin();
    sql("DROP TYPE e");
    sql("DROP VIEW v");

    assertThat(elsewhere("CREATE INDEX v ON indexed (id)")).isEqualTo("42P07");
    assertThat(elsewhere("CREATE INDEX e ON indexed (id)")).isNull();
    database.rollback();

    assertThat(EnumTypes.find(database, "e")).isNotNull();
    sql("SELECT 'a'::e");
  }

  /** As the name of a sequence, so that a rollback never leaves a view and a table of one name (fork issue #936). */
  @Test
  void anotherSessionCannotTakeTheNameOfADroppedViewOrEnumType() {
    sql("CREATE VIEW v AS SELECT 1 AS n");
    sql("CREATE TYPE e AS ENUM ('a')");
    database.begin();
    sql("DROP VIEW v");
    sql("DROP TYPE e");

    for (final String name : new String[] { "v", "e" })
      for (final String statement : new String[] { "CREATE TABLE %s (id integer)", "CREATE VIEW %s AS SELECT 2",
          "CREATE OR REPLACE VIEW %s AS SELECT 2", "CREATE TYPE %s AS ENUM ('b')", "CREATE SEQUENCE %s" })
        assertThat(elsewhere(statement.formatted(name))).as(statement, name).isEqualTo("42P07");
    assertThat(elsewhere("DROP VIEW v")).isEqualTo("42P01");
    assertThat(elsewhere("DROP TYPE e")).isEqualTo("42704");
    assertThat(elsewhere("COMMENT ON TABLE v IS 'x'")).isEqualTo("42P01");
    database.rollback();

    assertThat(Views.find(database, "v")).isNotNull();
    assertThat(EnumTypes.find(database, "e")).isNotNull();
    assertThat(database.getSchema().existsType("v") || database.getSchema().existsType("e")).isFalse();
    // and nothing is held any more
    sql("DROP VIEW v");
    assertThat(elsewhere("CREATE TABLE v (id integer)")).isNull();
  }

  @Test
  void theNameIsFreeOnceTheDropIsCommitted() {
    sql("CREATE SEQUENCE s");
    database.begin();
    sql("DROP SEQUENCE s");
    database.commit();

    assertThat(elsewhere("CREATE SEQUENCE s")).isNull();
  }

  @Test
  void theTransactionThatDroppedTheSequenceMayMakeOneOfTheName() {
    sql("CREATE SEQUENCE s");
    number("SELECT nextval('s') AS n");
    database.begin();
    sql("DROP SEQUENCE s");
    sql("CREATE SEQUENCE s START 10");
    sql("DROP SEQUENCE s");
    sql("CREATE SEQUENCE s START 20");
    assertThat(elsewhere("CREATE SEQUENCE s")).isEqualTo("42P07");
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("s");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(2);
  }

  @Test
  void aDropOfANestedTransactionHoldsTheNameUntilTheOutermostOneEnds() {
    sql("CREATE SEQUENCE s");
    database.begin();
    database.begin();
    sql("DROP SEQUENCE s");
    database.commit();
    assertThat(elsewhere("CREATE SEQUENCE s")).isEqualTo("42P07");
    database.rollback();

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("s");
    // and nothing is held any more
    sql("DROP SEQUENCE s");
    assertThat(elsewhere("CREATE SEQUENCE s")).isNull();
  }

  @Test
  void theNameStaysTakenWhileASecondTransactionThatDroppedASequenceOfItIsOpen() {
    sql("CREATE SEQUENCE s");
    database.begin();
    sql("DROP SEQUENCE s");
    sql("CREATE SEQUENCE s");
    final CountDownLatch dropped = new CountDownLatch(1);
    final CountDownLatch committed = new CountDownLatch(1);
    final Thread second = new Thread(() -> {
      database.begin();
      sql("DROP SEQUENCE s");
      dropped.countDown();
      await(committed);
      database.rollback();
    });
    second.start();
    await(dropped);
    database.commit();
    assertThat(elsewhere("CREATE SEQUENCE s")).isEqualTo("42P07");
    committed.countDown();
    join(second);

    assertThat(Sequences.named(database)).extracting(Sequences.Named::name).containsExactly("s");
    sql("DROP SEQUENCE s");
    assertThat(elsewhere("CREATE SEQUENCE s")).isNull();
  }

  private static void await(final CountDownLatch latch) {
    try {
      latch.await();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void join(final Thread thread) {
    try {
      thread.join();
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The SQLSTATE of the statement on another thread, {@code null} when it ran. */
  private String elsewhere(final String statement) {
    final Throwable[] failure = new Throwable[1];
    final Thread other = new Thread(() -> sql(statement));
    other.setUncaughtExceptionHandler((thread, thrown) -> failure[0] = thrown);
    other.start();
    join(other);
    return failure[0] == null ? null : PostgreSQLErrors.sqlState(failure[0]);
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private long number(final String statement) {
    try (final ResultSet result = database.command("postgresql", statement)) {
      return result.next().<Number>getProperty("n").longValue();
    }
  }
}
