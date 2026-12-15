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
import com.arcadedb.query.postgresql.eval.ForwardedParameters;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.postgresql.eval.Json;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.plan.CheckClause;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Statements that the planner and the evaluator refuse with {@code 0A000}, run against a database (fork issues #264 and #397).
 * {@link RefusalHintCensusTest} reads the sources and so sees the fixed words of a message; here the message and the hint are the
 * ones a client gets, so a rule of {@link PostgreSQLHints} that matches a word of the variable part is seen too.
 * <ul>
 * <li>{@link #theRefusalsOfTheListNameNoWayOut} and {@link #theRefusalsOfTheListThatNoStatementReaches}: one run for each refusal
 * on {@code refusals-without-a-way.tsv}, which must say that there is no way; {@link #everyRefusalOnTheListIsRun} fails on a line
 * that has none. A refusal that gets a way is taken off the list there, and its statement moves to
 * {@link #aRefusalSaysWhatToWriteInstead}, which also runs the way that the hint names.</li>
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
        "CREATE TABLE bt (id int PRIMARY KEY, b bytea)", //
        "CREATE TABLE person (id bigint PRIMARY KEY, code text UNIQUE)", //
        "CREATE TABLE knows (source_id bigint NOT NULL REFERENCES person (id), target_id bigint NOT NULL REFERENCES person (id))", //
        "CREATE TABLE p2 (id int PRIMARY KEY, code text UNIQUE)", //
        "CREATE UNIQUE INDEX p2_code_idx ON p2 (code)", //
        "CREATE TABLE c2 (code text REFERENCES p2 (code))", //
        "INSERT INTO t (a) VALUES (NULL)", //
        "INSERT INTO v VALUES (1, '[1,2,3]')", //
        "INSERT INTO bt VALUES (1, '\\x0102')" })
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

  /** The statement that reaches each refusal on the list that has one, by the file and the first fixed words of its line. */
  private static final Map<String, String> LISTED = Map.of( //
      "eval/ExpressionCompiler.java\tA cast of bytea to an integer", "SELECT '\\x01'::bytea::int", //
      "eval/ExpressionCompiler.java\tA regclass cast", "CREATE TABLE rc (a text, CHECK (a::regclass IS NOT NULL))", //
      "eval/ExpressionCompiler.java\tof type is not supported", "SELECT GREATEST(tags, tags) FROM ar", //
      "eval/Functions.java\tAn infinite timestamp", "SELECT to_timestamp('Infinity'::float8)", //
      "plan/WindowStage.java\tFILTER is not implemented", "SELECT row_number() FILTER (WHERE a > 0) OVER () FROM t", //
      "plan/WindowStage.java\taggregate ORDER BY", "SELECT array_agg(a ORDER BY a) OVER () FROM t");

  /** The lines of the list that no statement reaches: code that a client cannot call, or a guard that nothing produces today. */
  private static final List<String> NO_STATEMENT = List.of( //
      "SessionIdentity.java\tcurrent_database()", //
      "eval/Json.java\tA json value of a value of class", //
      "eval/Jsonb.java\tA jsonb value of a value of class", //
      "plan/CheckClause.java\tThe expression of the CHECK");

  @Test
  void everyRefusalOnTheListIsRun() throws IOException {
    final TreeSet<String> unclaimed = new TreeSet<>(RefusalHintCensusTest.listedWithReasons().keySet());
    final List<String> claims = new ArrayList<>(LISTED.keySet());
    claims.addAll(NO_STATEMENT);
    for (final String claim : claims)
      assertThat(unclaimed.removeIf(line -> line.startsWith(claim))).as("a line of the list starts with " + claim).isTrue();
    assertThat(unclaimed).as("lines of refusals-without-a-way.tsv that no test runs: add a statement to LISTED").isEmpty();
  }

  /** One statement for each refusal of the list that a statement reaches: it names no way out, and the list says why. */
  @ParameterizedTest
  @MethodSource("listedStatements")
  void theRefusalsOfTheListNameNoWayOut(final String statement) {
    assertThat(refusal(statement).getHint()).as(statement).startsWith(PostgreSQLHints.NO_WAY);
  }

  static Stream<String> listedStatements() {
    return LISTED.values().stream();
  }

  /**
   * The refusals of the list that no statement reaches, run by calling the code: a thread that no statement gave a session, an
   * array element of a Java class that no column or parameter yields, and a CHECK that {@code CheckClause} cannot write as
   * PostgreSQL does, which it gives as declared (no client sees that refusal).
   */
  @Test
  void theRefusalsOfTheListThatNoStatementReaches() throws InterruptedException {
    final AtomicReference<Throwable> noSession = new AtomicReference<>();
    final Thread thread = new Thread(() -> noSession.set(catchThrowable(SessionIdentity::database)));
    thread.start();
    thread.join();
    assertThat(noSession.get()).isInstanceOf(PostgreSQLFeatureNotSupportedException.class);

    final List<Object> unknown = List.of(new Object());
    assertThat(catchThrowable(() -> Json.append(new StringBuilder(), unknown, PgType.ARRAY, null)))
        .isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("A json value of a value of class");
    assertThat(catchThrowable(() -> Jsonb.of(unknown, PgType.ARRAY, null))).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("A jsonb value of a value of class");

    run("CREATE TABLE ck (a int, b text, CHECK (CASE WHEN a > 0 THEN b <> 'x' ELSE true END))");
    for (final var check : CheckClause.declaredOn(database.getSchema().getType("ck")))
      assertThat(CheckClause.of(check, database.getSchema().getType("ck"), false)).isNotBlank();
  }

  /**
   * Refusals that a rule of {@link PostgreSQLHints} gives a way out (fork issue #264): the statement, a part of its message, a part
   * of the hint, and a statement that does what the hint says, which has to run. An empty way is a hint whose way needs a connection
   * over the PostgreSQL protocol: {@code PostgreSQLSessionFunctionTest}, {@code PostgreSQLCurrentSettingTest} and
   * {@code PostgreSQLSerialSequenceTest} (a read of {@code pg_class}) of {@code postgresw} run those.
   */
  static Stream<Arguments> aRefusalSaysWhatToWriteInstead() {
    return Stream.of(//
        Arguments.of("CREATE INDEX ON v USING hnsw (e vector_l2_ops) WHERE id > 1", "A WHERE clause of an hnsw index",
            "Leave the WHERE clause out", "CREATE INDEX ON v USING hnsw (e vector_l2_ops)"), //
        Arguments.of("SELECT localtime", "LOCALTIME is not supported", "to_char(localtimestamp, 'HH24:MI:SS')",
            "SELECT to_char(localtimestamp, 'HH24:MI:SS')"), //
        Arguments.of("SELECT current_time(3)", "CURRENT_TIME is not supported", "or localtimestamp for the whole timestamp",
            "SELECT localtimestamp"), //
        Arguments.of("CREATE INDEX ON ar USING gin (tags)", "A gin index over a column of type", "Index a jsonb column",
            "CREATE INDEX ON js USING gin (j)"), //
        Arguments.of("CREATE INDEX ON js USING gin (j) WITH (fastupdate = 0)", "A parameter of a gin index",
            "Leave the WITH clause out", "CREATE INDEX ON js USING gin (j)"), //
        Arguments.of(
            "CREATE TABLE l (source_id bigint NOT NULL REFERENCES person (id), target_id bigint NOT NULL REFERENCES person (id), CHECK (source_id > 0))",
            "A CHECK that reads an end of a link table", "Check a column of the table",
            "CREATE TABLE l (n int, source_id bigint NOT NULL REFERENCES person (id), target_id bigint NOT NULL REFERENCES person (id), CHECK (n > 0))"), //
        Arguments.of("CREATE TABLE k (id int, CONSTRAINT k_pkey CHECK (id > 0), PRIMARY KEY (id))", "A CHECK with the name k_pkey",
            "Give the CHECK a name that no key", "CREATE TABLE k (id int, CONSTRAINT k_positive CHECK (id > 0), PRIMARY KEY (id))"), //
        // the refusals of the evaluator (fork issue #264)
        Arguments.of("SELECT current_user", "current_user has no value here", "over a connection of the PostgreSQL protocol", ""), //
        Arguments.of("SELECT current_setting('x', true)", "current_setting has no value here",
            "over a connection of the PostgreSQL protocol", ""), //
        Arguments.of("SELECT 1::int4::bytea", "A cast of an integer to bytea", "decode(lpad(to_hex(x), 8, '0'), 'hex')",
            "SELECT decode(lpad(to_hex(258), 8, '0'), 'hex')"), //
        Arguments.of("SELECT 1::regclass", "A regclass of a integer value", "Write the name of the relation as text",
            "SELECT 'person'::regclass"), //
        Arguments.of("SELECT 'a.b.c'::regclass", "A regclass of a name with a database", "Leave the database out",
            "SELECT 'public.person'::regclass"), //
        Arguments.of("SELECT 'pg_catalog.pg_class'::regclass", "A regclass of a relation of PostgreSQL's catalog",
            "SELECT relname FROM pg_class", ""), //
        Arguments.of("SELECT to_json(t) FROM t", "A whole row of \"t\" whose columns are all NULL",
            "jsonb_build_object('a', t.a, 'b', t.b)", "SELECT jsonb_build_object('a', t.a, 'b', t.b) FROM t"), //
        Arguments.of("SELECT ARRAY(SELECT j FROM js)", "ARRAY(SELECT ...) of a value of type jsonb", "ARRAY(SELECT j::text FROM js)",
            "SELECT ARRAY(SELECT j::text FROM js)"), //
        Arguments.of("SELECT ARRAY(SELECT e FROM v)", "ARRAY(SELECT ...) of a value of type vector", "Cast the value to text",
            "SELECT ARRAY(SELECT e::text FROM v)"), //
        Arguments.of("SELECT GREATEST(j, j) FROM js", "GREATEST and LEAST of jsonb", "GREATEST((j->>'a')::numeric, 5)",
            "SELECT GREATEST((j->>'a')::numeric, 5) FROM js"), //
        Arguments.of("SELECT LEAST(e, e) FROM v", "GREATEST and LEAST of vector", "GREATEST(e <-> '[1,2,3]', e <-> '[3,2,1]')",
            "SELECT GREATEST(e <-> '[1,2,3]', e <-> '[3,2,1]') FROM v"), //
        Arguments.of("SELECT GREATEST(b, b) FROM bt", "GREATEST and LEAST of bytea", "GREATEST(encode(a, 'hex'), encode(b, 'hex'))",
            "SELECT GREATEST(encode(b, 'hex'), encode(b, 'hex')) FROM bt"), //
        Arguments.of("SELECT to_json(v) FROM v", "A json value of a value of type vector", "json_build_object('id', id, 'e', e::text)",
            "SELECT json_build_object('id', id, 'e', e::text) FROM v"), //
        Arguments.of("SELECT to_jsonb(v) FROM v", "A jsonb value of a value of type vector", "jsonb_build_object('id', id, 'e', e::text)",
            "SELECT jsonb_build_object('id', id, 'e', e::text) FROM v"), //
        Arguments.of("SELECT * FROM generate_series(timestamp '2026-01-01', timestamp '2026-03-01', interval '1 month -1 day')",
            "A step of generate_series with both positive and negative parts", "interval '1 day'",
            "SELECT * FROM generate_series(timestamp '2026-01-01', timestamp '2026-01-03', interval '1 day')"), //
        Arguments.of("SELECT * FROM generate_series(DISTINCT 1, 3)", "belong to an aggregate", "order the rows with ORDER BY after FROM",
            "SELECT * FROM generate_series(1, 3) AS g ORDER BY 1"), //
        Arguments.of("SELECT regexp_replace('a b', 'a b', 'x', 'gx')", "The regular expression flag x", "Use the flags g, i and c only",
            "SELECT regexp_replace('a b', 'a b', 'x', 'g')"), //
        Arguments.of("SELECT 'a' ~ '(?i)a'", "The regular expression form (?i)", "~* in place of (?i)", "SELECT 'a' ~* 'A'"), //
        Arguments.of("SELECT 'a' ~ '\\p{L}'", "The regular expression form \\p", "[[:alpha:]] in place of \\p{L}",
            "SELECT 'a' ~ '[[:alpha:]]'"), //
        Arguments.of("SELECT to_char(12, 'RN')", "The pattern RN of to_char of a number", "to_char(12, '99')",
            "SELECT to_char(12, '99')"), //
        Arguments.of("SELECT *, unnest(tags) FROM ar", "SELECT * beside unnest", "SELECT ar.*, unnest(tags) FROM ar",
            "SELECT ar.*, unnest(tags) FROM ar"), //
        Arguments.of("SELECT unnest(tags), count(*) FROM ar", "unnest in the select list of a query with GROUP BY",
            "SELECT tag, count(*) FROM ar, unnest(ar.tags) AS tag GROUP BY tag",
            "SELECT tag, count(*) FROM ar, unnest(ar.tags) AS tag GROUP BY tag"), //
        Arguments.of("SELECT a FROM t WHERE EXISTS (SELECT DISTINCT ON (u.x) 1 FROM u WHERE u.x = t.a)",
            "A correlated EXISTS with DISTINCT ON", "Leave DISTINCT ON out", "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u WHERE u.x = t.a)"), //
        Arguments.of("SELECT string_agg(b, '\\x2c'::bytea) FROM bt", "string_agg over bytea", "string_agg(encode(b, 'hex'), ',')",
            "SELECT string_agg(encode(b, 'hex'), ',') FROM bt"), //
        Arguments.of("SELECT lag(a, 1, 'x') OVER () FROM t", "The default of lag has to be of the type of its first argument",
            "lag(a, 1, 0::integer)", "SELECT lag(a, 1, 0::integer) OVER () FROM t"));
  }

  @ParameterizedTest
  @MethodSource
  void aRefusalSaysWhatToWriteInstead(final String statement, final String message, final String hint, final String way) {
    final PostgreSQLError error = refusal(statement);
    assertThat(((Throwable) error).getMessage()).as(statement).contains(message);
    assertThat(error.getHint()).as(statement).contains(hint).doesNotStartWith(PostgreSQLHints.NO_WAY);
    if (!way.isEmpty())
      run(way);
  }

  /**
   * Refusals that no statement of this database reaches, or that a bound value reaches, with the hint that they get from the words
   * of their message, and the way that the hint names.
   */
  @Test
  void aRefusalOfABoundValueSaysWhatToWriteInstead() {
    final Throwable deep = catchThrowable(() -> database.command("postgresql", "SELECT 1 = ANY ($1)", new Object[] { List.of(new Object()) }));
    assertThat(deep).as("a bound array of objects").isNotNull();
    assertThat(PostgreSQLHints.of("An element of a bound array has the unsupported class java.lang.Object")).contains("send the array as text");
    database.command("postgresql", "SELECT 1 = ANY ($1::int[])", "{1,2}").close();
    database.command("postgresql", "SELECT 1 = ANY ($1)", List.of(1, 2)).close();

    assertThat(PostgreSQLHints.of("The element type of this array is not known to the language: cast it, as in x::text[]"))
        .contains("Cast the array, as in x::text[]");
    run("SELECT 'a' = ANY (tags::text[]) FROM ar");
    assertThat(PostgreSQLHints.of("ANY and ALL over an array of interval are not supported: one dimension of booleans")).contains("Use an array of");
    run("SELECT 1 = ANY (ARRAY[1, 2])");

    assertThat(PostgreSQLHints.of("The pattern TZ of to_char has no value for 1900-01-01T00:00Z in the postgresql language"))
        .contains("Write OF for the offset from UTC");
    run("SELECT to_char(timestamptz '1900-01-01 00:00:00+00', 'OF')");

    assertThat(catchThrowable(() -> ForwardedParameters.encode(null, new Object[] { nested(40) })))
        .isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining("nests more than");
    assertThat(PostgreSQLHints.of("The value of parameter $1 nests more than 32 levels: send it as text")).isEqualTo("Send the value as text");
    assertThat(ForwardedParameters.encode(null, new Object[] { "{\"a\":{\"a\":1}}" })).isNotBlank();
  }

  private static Object nested(final int levels) {
    Object value = 1;
    for (int i = 0; i < levels; i++)
      value = List.of(value);
    return value;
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
