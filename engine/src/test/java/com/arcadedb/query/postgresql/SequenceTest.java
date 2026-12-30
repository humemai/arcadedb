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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code CREATE SEQUENCE}, {@code ALTER SEQUENCE}, {@code DROP SEQUENCE}, {@code currval} and {@code lastval} (fork issue #477).
 * The expected values and SQLSTATEs are those of PostgreSQL 18.
 */
class SequenceTest extends TestHelper {
  @BeforeEach
  void forgetTheSession() {
    SessionSequences.clear();
  }

  @Test
  void aReadOnlyTransactionRefusesSequenceChangesBeforeCheckingBounds() {
    run("CREATE SEQUENCE s MINVALUE 10 START WITH 10");
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(10L);
    for (final String expression : List.of("nextval('s')", "setval('s', 30)", "setval('s', 1, false)")) {
      run("START TRANSACTION READ ONLY");
      try {
        assertThat(longs("SELECT currval('s') AS v")).containsExactly(10L);
        assertThat(longs("SELECT lastval() AS v")).containsExactly(10L);
        assertState("SELECT " + expression, "25006");
      } finally {
        run("ROLLBACK");
      }
    }
    assertThat(longs("SELECT currval('s') AS v")).containsExactly(10L);
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(11L);
  }

  @Test
  void aNestedSavepointCannotClearTheOuterReadOnlyMode() {
    run("CREATE SEQUENCE s");
    run("BEGIN READ ONLY");
    try {
      database.begin();
      try {
        run("SAVEPOINT inner_point");
        run("ROLLBACK TO inner_point");
        assertState("SELECT nextval('s')", "25006");
      } finally {
        database.rollback();
      }
    } finally {
      run("ROLLBACK");
    }
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(1L);
  }

  @Test
  void readOnlyDoesNotRejectAnUnevaluatedCall() {
    run("CREATE SEQUENCE s");
    run("BEGIN READ ONLY");
    try {
      assertThat(longs("SELECT CASE WHEN false THEN nextval('s') ELSE 7 END AS v")).containsExactly(7L);
      assertState("SELECT nextval('absent_seq')", "42P01");
    } finally {
      run("ROLLBACK");
    }
  }

  @Test
  void aSequenceGivesStartAndThenAddsTheIncrement() {
    run("CREATE SEQUENCE s1");
    assertThat(longs("SELECT nextval('s1') AS v")).containsExactly(1L);
    assertThat(longs("SELECT nextval('s1') AS v")).containsExactly(2L);
    run("CREATE SEQUENCE s2 INCREMENT BY 5 START WITH 10 MINVALUE 10 MAXVALUE 20");
    assertThat(longs("SELECT nextval('s2') AS v")).containsExactly(10L);
    assertThat(longs("SELECT nextval('s2') AS v")).containsExactly(15L);
    assertThat(longs("SELECT nextval('s2') AS v")).containsExactly(20L);
    assertState("SELECT nextval('s2')", "2200H");
    assertThat(message("SELECT nextval('s2')")).contains("nextval: reached maximum value of sequence \"s2\" (20)");
  }

  @Test
  void aDescendingSequenceStartsAtItsMaximumAndACycleWraps() {
    run("CREATE SEQUENCE d INCREMENT -1 MINVALUE 1 MAXVALUE 3 CYCLE");
    assertThat(longs("SELECT nextval('d') AS v")).containsExactly(3L);
    assertThat(longs("SELECT nextval('d') AS v")).containsExactly(2L);
    assertThat(longs("SELECT nextval('d') AS v")).containsExactly(1L);
    assertThat(longs("SELECT nextval('d') AS v")).containsExactly(3L);
    run("CREATE SEQUENCE e INCREMENT -2 MINVALUE 1 MAXVALUE 4");
    assertThat(longs("SELECT nextval('e') AS v")).containsExactly(4L);
    assertThat(longs("SELECT nextval('e') AS v")).containsExactly(2L);
    assertState("SELECT nextval('e')", "2200H");
    assertThat(message("SELECT nextval('e')")).contains("nextval: reached minimum value of sequence \"e\" (1)");
  }

  @Test
  void currvalAndLastvalAreStatePerSession() {
    run("CREATE SEQUENCE a");
    run("CREATE SEQUENCE b START 100");
    assertState("SELECT lastval()", "55000");
    assertThat(message("SELECT lastval()")).contains("lastval is not yet defined in this session");
    assertState("SELECT currval('a')", "55000");
    assertThat(message("SELECT currval('a')")).contains("currval of sequence \"a\" is not yet defined in this session");
    run("SELECT nextval('a')");
    run("SELECT nextval('b')");
    run("SELECT nextval('a')");
    assertThat(longs("SELECT currval('a') AS v")).containsExactly(2L);
    assertThat(longs("SELECT currval('b') AS v")).containsExactly(100L);
    assertThat(longs("SELECT lastval() AS v")).containsExactly(2L);
    // setval with the value called is what currval of its sequence answers (PostgreSQL 18), and lastval only for the sequence
    // that nextval used last
    run("SELECT setval('b', 500)");
    assertThat(longs("SELECT currval('b') AS v")).containsExactly(500L);
    assertThat(longs("SELECT lastval() AS v")).containsExactly(2L);
    run("SELECT setval('a', 50)");
    assertThat(longs("SELECT lastval() AS v")).containsExactly(50L);
    assertThat(longs("SELECT nextval('b') AS v")).containsExactly(501L);
    assertThat(longs("SELECT lastval() AS v")).containsExactly(501L);
    // with false it changes neither
    run("SELECT setval('a', 900, false)");
    assertThat(longs("SELECT currval('a') AS v")).containsExactly(50L);
    assertThat(longs("SELECT lastval() AS v")).containsExactly(501L);
    // a session that only called setval has no lastval
    SessionSequences.clear();
    run("SELECT setval('a', 7)");
    assertState("SELECT lastval()", "55000");
    assertState("SELECT currval('nosuch')", "42P01");
  }

  /** Fork issue #928: the value that the default of a serial or identity column takes is one of the session, as in PostgreSQL. */
  @Test
  void currvalAndLastvalAnswerTheValueThatAnInsertTook() {
    run("CREATE TABLE u (id serial, v int)");
    run("CREATE TABLE w (id int GENERATED ALWAYS AS IDENTITY, v int)");
    SessionSequences.clear();
    run("INSERT INTO u (v) VALUES (1), (2)");
    assertThat(longs("SELECT currval('u_id_seq') AS v")).containsExactly(2L);
    assertThat(longs("SELECT lastval() AS v")).containsExactly(2L);
    run("INSERT INTO w (v) VALUES (1)");
    assertThat(longs("SELECT lastval() AS v")).containsExactly(1L);
    assertThat(longs("SELECT currval('u_id_seq') AS v")).containsExactly(2L);
  }

  @Test
  void discardSequencesForgetsTheValuesOfTheSession() {
    run("CREATE SEQUENCE s");
    run("SELECT nextval('s')");
    run("DISCARD SEQUENCES");
    assertState("SELECT currval('s')", "55000");
    assertState("SELECT lastval()", "55000");
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(2L);
  }

  @Test
  void lastvalIsNotDefinedAfterItsSequenceIsDropped() {
    run("CREATE SEQUENCE s");
    run("SELECT nextval('s')");
    run("DROP SEQUENCE s");
    assertState("SELECT lastval()", "55000");
    assertThat(message("SELECT lastval()")).contains("lastval is not yet defined in this session");
  }

  @Test
  void aTypeThatDoesNotExistIs42704AndAnotherTypeIs22023() {
    assertState("CREATE SEQUENCE x AS nosuchtype", "42704");
    assertThat(message("CREATE SEQUENCE x AS nosuchtype")).contains("type \"nosuchtype\" does not exist");
    assertState("CREATE SEQUENCE x AS text", "22023");
    assertState("CREATE SEQUENCE x AS float", "22023");
  }

  @Test
  void aTableIsNoSequence() {
    run("CREATE TABLE tab (id bigint PRIMARY KEY)");
    assertState("ALTER SEQUENCE tab CYCLE", "42809");
    assertState("ALTER SEQUENCE IF EXISTS tab CYCLE", "42809");
    assertThat(message("ALTER SEQUENCE tab CYCLE")).contains("\"tab\" is not a sequence");
    assertState("DROP SEQUENCE tab", "42809");
    // nothing is dropped when a later name is a table
    run("CREATE SEQUENCE kept");
    assertState("DROP SEQUENCE kept, tab", "42809");
    assertThat(longs("SELECT nextval('kept') AS v")).containsExactly(1L);
  }

  @Test
  void restartAndCycleFollowThePostgreSQLValues() {
    run("CREATE SEQUENCE c START WITH 32");
    run("SELECT nextval('c')");
    run("ALTER SEQUENCE c RESTART");
    assertThat(longs("SELECT nextval('c') AS v")).containsExactly(32L);
    run("ALTER SEQUENCE c RESTART WITH 24 INCREMENT BY 4 MAXVALUE 36 MINVALUE 5 CYCLE");
    for (final long expected : new long[] { 24, 28, 32, 36, 5 })
      assertThat(longs("SELECT nextval('c') AS v")).containsExactly(expected);
    run("ALTER SEQUENCE c RESTART WITH 24 NO CYCLE");
    for (final long expected : new long[] { 24, 28, 32, 36 })
      assertThat(longs("SELECT nextval('c') AS v")).containsExactly(expected);
    assertState("SELECT nextval('c')", "2200H");
    assertState("SELECT setval('c', 100)", "22003");
  }

  @Test
  void setvalWithIsCalledFalseGivesTheValueNext() {
    run("CREATE SEQUENCE s MINVALUE 1 MAXVALUE 10");
    assertThat(longs("SELECT setval('s', 7, false) AS v")).containsExactly(7L);
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(7L);
    assertState("SELECT setval('s', 11)", "22003");
    assertThat(message("SELECT setval('s', 11)")).contains("setval: value 11 is out of bounds for sequence \"s\" (1..10)");
  }

  @Test
  void alterRestartsAndChangesTheOptions() {
    run("CREATE SEQUENCE s");
    run("SELECT nextval('s')");
    run("SELECT nextval('s')");
    run("ALTER SEQUENCE s RESTART");
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(1L);
    run("ALTER SEQUENCE s RESTART WITH 50 INCREMENT BY 10");
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(50L);
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(60L);
    run("ALTER SEQUENCE s RENAME TO t");
    assertThat(longs("SELECT nextval('t') AS v")).containsExactly(70L);
    assertState("SELECT nextval('s')", "42P01");
    assertState("ALTER SEQUENCE s MAXVALUE 5", "42P01");
    run("ALTER SEQUENCE IF EXISTS s MAXVALUE 5");
    assertState("ALTER SEQUENCE t RESTART WITH 0", "22023");
    assertState("ALTER SEQUENCE t INCREMENT 0", "22023");
  }

  @Test
  void createAndDropErrors() {
    run("CREATE SEQUENCE s");
    assertState("CREATE SEQUENCE s", "42P07");
    run("CREATE SEQUENCE IF NOT EXISTS s");
    run("CREATE TABLE t (id bigint PRIMARY KEY)");
    assertState("CREATE SEQUENCE t", "42P07");
    assertState("CREATE SEQUENCE x MINVALUE 5 MAXVALUE 3", "22023");
    assertState("CREATE SEQUENCE x START 0", "22023");
    assertState("CREATE SEQUENCE x START 11 MAXVALUE 10", "22023");
    assertState("CREATE SEQUENCE x AS smallint MAXVALUE 40000", "22023");
    assertState("CREATE SEQUENCE x CACHE 0", "22023");
    assertState("CREATE TEMP SEQUENCE x", "0A000");
    assertState("CREATE SEQUENCE x OWNED BY t.id", "0A000");
    run("DROP SEQUENCE s");
    assertState("DROP SEQUENCE s", "42P01");
    run("DROP SEQUENCE IF EXISTS s");
    assertState("SELECT nextval('s')", "42P01");
  }

  @Test
  void aSequenceOfAnIntegerTypeEndsAtTheLimitOfTheType() {
    run("CREATE SEQUENCE s AS smallint START 32766");
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(32766L);
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(32767L);
    assertState("SELECT nextval('s')", "2200H");
  }

  @Test
  void aRollbackTakesTheDefinitionBackAndTheValuesStay() {
    run("BEGIN");
    run("CREATE SEQUENCE s");
    run("ROLLBACK");
    assertState("SELECT nextval('s')", "42P01");
    run("CREATE SEQUENCE s");
    run("SELECT nextval('s')");
    run("BEGIN");
    run("DROP SEQUENCE s");
    run("ROLLBACK");
    assertThat(longs("SELECT nextval('s') AS v")).containsExactly(2L);
  }

  @Test
  void aSerialSequenceIsNotDroppedByItself() {
    run("CREATE TABLE u (id bigserial PRIMARY KEY)");
    assertState("DROP SEQUENCE u_id_seq", "2BP01");
    assertThat(longs("SELECT nextval('u_id_seq') AS v")).containsExactly(1L);
    assertThat(longs("SELECT currval('u_id_seq') AS v")).containsExactly(1L);
  }

  @Test
  void aSequenceIsInTheCatalog() {
    run("CREATE SEQUENCE s INCREMENT 2 START 4 MINVALUE 4 MAXVALUE 100 CYCLE");
    assertThat(rows("SELECT sequence_name, data_type, start_value, minimum_value, maximum_value, increment, cycle_option"
        + " FROM information_schema.sequences")).containsExactly("s|bigint|4|4|100|2|YES");
  }

  /** A volatile CASE operand or {@code jsonb_build_object} key is evaluated once per row, as on PostgreSQL 18 (fork issue #650). */
  @Test
  void aVolatileCaseOperandIsEvaluatedOnce() {
    run("CREATE SEQUENCE sc");
    assertThat(rows("SELECT CASE nextval('sc') WHEN 0 THEN 'zero' WHEN 1 THEN 'one' ELSE 'other' END AS v")).containsExactly("one");
    assertThat(longs("SELECT nextval('sc') AS v")).containsExactly(2L);
  }

  @Test
  void aVolatileJsonbBuildObjectKeyIsEvaluatedOnce() {
    run("CREATE SEQUENCE sj");
    assertThat(rows("SELECT jsonb_build_object(nextval('sj'), 'item')::text AS v")).containsExactly("{\"1\": \"item\"}");
    assertThat(longs("SELECT nextval('sj') AS v")).containsExactly(2L);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<Long> longs(final String statement) {
    final List<Long> out = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", statement)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        out.add(row.<Number>getProperty("v").longValue());
      }
    }
    return out;
  }

  private List<String> rows(final String statement) {
    final List<String> out = new ArrayList<>();
    final List<String> columns = ((PostgreSQLQueryEngine) ((com.arcadedb.database.DatabaseInternal) database).getQueryEngine(
        "postgresql")).describe(statement).stream().map(column -> column.name()).toList();
    try (final ResultSet resultSet = database.command("postgresql", statement)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        out.add(String.join("|", columns.stream().map(column -> String.valueOf(row.<Object>getProperty(column))).toList()));
      }
    }
    return out;
  }

  private String message(final String statement) {
    try {
      run(statement);
    } catch (final RuntimeException e) {
      return e.getMessage();
    }
    return "";
  }

  private void assertState(final String statement, final String sqlState) {
    assertThatThrownBy(() -> run(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState));
  }
}
