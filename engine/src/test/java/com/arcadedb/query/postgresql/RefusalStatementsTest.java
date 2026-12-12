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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Statements that the planner and the evaluator refuse with {@code 0A000}, run against a database (fork issues #264 and #397).
 * {@link RefusalHintCensusTest} reads the sources and so sees the fixed words of a message; here the message and the hint are the
 * ones a client gets, so a rule of {@link PostgreSQLHints} that matches a word of the variable part is seen too.
 * <ul>
 * <li>{@link #theRefusalsOfTheListNameNoWayOut}: one statement for each refusal on {@code refusals-without-a-way.tsv} that a
 * statement reaches, which must say that there is no way. A refusal that gets a way is taken off the list there, and its statement
 * moves to {@link #aRefusalSaysWhatToWriteInstead}.</li>
 * <li>{@link #theAlterTableRefusalsThatStay}: what {@code ALTER TABLE} still refuses on purpose (fork issue #397), each with
 * its message and its hint.</li>
 * </ul>
 */
class RefusalStatementsTest extends TestHelper {
  @BeforeEach
  void schema() {
    for (final String statement : new String[] { //
        "CREATE TABLE t (a int, b int, x int)", //
        "CREATE TABLE u (x int)", //
        "CREATE TABLE v (id int PRIMARY KEY, e vector(3))", //
        "CREATE TABLE ar (id int PRIMARY KEY, tags text[])", //
        "CREATE TABLE js (id int PRIMARY KEY, j jsonb)", //
        "CREATE TABLE person (id bigint PRIMARY KEY, code text UNIQUE)", //
        "CREATE TABLE knows (source_id bigint NOT NULL REFERENCES person (id), target_id bigint NOT NULL REFERENCES person (id))", //
        "CREATE TABLE p2 (id int PRIMARY KEY, code text UNIQUE)", //
        "CREATE UNIQUE INDEX p2_code_idx ON p2 (code)", //
        "CREATE TABLE c2 (code text REFERENCES p2 (code))" })
      run(statement);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  /** The error of the language that {@code statement} raises, with SQLSTATE {@code 0A000}. */
  private PostgreSQLError refusal(final String statement) {
    final Throwable thrown = catchThrowable(() -> run(statement));
    assertThat(thrown).as(statement + " must be refused").isNotNull();
    for (Throwable cause = thrown; cause != null; cause = cause.getCause())
      if (cause instanceof PostgreSQLError error) {
        assertThat(PostgreSQLErrors.sqlState(cause)).as(statement + ": " + cause.getMessage()).isEqualTo("0A000");
        return error;
      }
    throw new AssertionError(statement + " raised " + thrown, thrown);
  }

  /**
   * The refusals on the list that a statement reaches. The two of the session ({@code current_database()}, {@code current_user},
   * {@code current_setting} outside a connection) are raised only by code that calls the functions without one, and stay on the
   * list without a statement.
   */
  @ParameterizedTest
  @ValueSource(strings = { //
      "SELECT a FROM t WHERE EXISTS (SELECT DISTINCT ON (u.x) 1 FROM u WHERE u.x = t.a)", //
      "SELECT row_number() FILTER (WHERE a > 0) OVER () FROM t", //
      "SELECT array_agg(a ORDER BY a) OVER () FROM t" })
  void theRefusalsOfTheListNameNoWayOut(final String statement) {
    assertThat(refusal(statement).getHint()).as(statement).startsWith(PostgreSQLHints.NO_WAY);
  }

  /** Refusals of a plan that a rule of {@link PostgreSQLHints} gives a way out (fork issue #264). */
  static Stream<Arguments> aRefusalSaysWhatToWriteInstead() {
    return Stream.of(//
        Arguments.of("CREATE INDEX ON v USING hnsw (e vector_l2_ops) WHERE id > 1", "A WHERE clause of an hnsw index",
            "Leave the WHERE clause out"), //
        Arguments.of("SELECT localtime", "LOCALTIME is not supported", "to_char(localtimestamp, 'HH24:MI:SS')"), //
        Arguments.of("SELECT current_time(3)", "CURRENT_TIME is not supported", "or localtimestamp for the whole timestamp"), //
        Arguments.of("CREATE INDEX ON ar USING gin (tags)", "A gin index over a column of type", "Index a jsonb column"), //
        Arguments.of("CREATE INDEX ON js USING gin (j) WITH (fastupdate = 0)", "A parameter of a gin index",
            "Leave the WITH clause out"), //
        Arguments.of(
            "CREATE TABLE l (source_id bigint NOT NULL REFERENCES person (id), target_id bigint NOT NULL REFERENCES person (id), CHECK (source_id > 0))",
            "A CHECK that reads an end of a link table", "Check a column of the table"), //
        Arguments.of("CREATE TABLE k (id int, CONSTRAINT k_pkey CHECK (id > 0), PRIMARY KEY (id))", "A CHECK with the name k_pkey",
            "Give the CHECK a name that no key"));
  }

  @ParameterizedTest
  @MethodSource
  void aRefusalSaysWhatToWriteInstead(final String statement, final String message, final String hint) {
    final PostgreSQLError error = refusal(statement);
    assertThat(((Throwable) error).getMessage()).as(statement).contains(message);
    assertThat(error.getHint()).as(statement).contains(hint).doesNotStartWith(PostgreSQLHints.NO_WAY);
  }

  /** What {@code ALTER TABLE} still refuses on purpose (fork issue #397), as {@code docs/postgresql-differences.md} says. */
  static Stream<Arguments> theAlterTableRefusalsThatStay() {
    return Stream.of(//
        // the rows of a link table cannot stay without their ends
        Arguments.of("ALTER TABLE knows DROP CONSTRAINT knows_source_id_fkey",
            "DROP CONSTRAINT of a foreign key of a link table, whose rows cannot stay without their ends", "DROP TABLE knows"), //
        Arguments.of("ALTER TABLE person DROP CONSTRAINT person_pkey CASCADE",
            "DROP CONSTRAINT CASCADE of a key that a link table refers to", "Drop the link table first: DROP TABLE knows"), //
        // the engine does not record which of two unique keys a foreign key is tied to
        Arguments.of("ALTER TABLE p2 DROP CONSTRAINT p2_code_key", "DROP CONSTRAINT of one of two unique keys over columns",
            "Drop the foreign key first"));
  }

  @ParameterizedTest
  @MethodSource
  void theAlterTableRefusalsThatStay(final String statement, final String message, final String hint) {
    final PostgreSQLError error = refusal(statement);
    assertThat(((Throwable) error).getMessage()).as(statement).contains(message);
    assertThat(error.getHint()).as(statement).contains(hint);
  }
}
