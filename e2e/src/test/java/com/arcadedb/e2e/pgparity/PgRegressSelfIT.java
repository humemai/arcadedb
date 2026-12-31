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
package com.arcadedb.e2e.pgparity;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The self-tests of the regression harness (fork issue #119) on a script of its own, {@code pgregress/self_test.sql}: PostgreSQL
 * against PostgreSQL gives only passed and out of scope, a planted wrong row and a planted extra row in a table are reported as
 * wrong, a planted refusal as refused, and the same script runs to its end with ArcadeDB on the side under test. A second script,
 * {@code pgregress/self_test_rules.sql}, holds a case for each rule that blocks a statement or puts it out of scope (fork issue
 * #121): with ArcadeDB the case is not judged, a statement beside it is, and with PostgreSQL nothing is blocked.
 */
class PgRegressSelfIT {
  private static final String FILE       = "self_test";
  private static final int    STATEMENTS = 27;
  private static final String RULES      = "self_test_rules";
  private static final int    RULE_STATEMENTS = 267;
  private static final String SETUP = "self_test_setup";

  private static RegressServer first;
  private static RegressServer second;
  private static RegressServer third;
  private static Path          regress;

  @BeforeAll
  static void start() throws Exception {
    regress = Files.createTempDirectory("pgregress-self");
    Files.createDirectories(regress.resolve("sql"));
    for (final String file : List.of(FILE, RULES, SETUP))
      Files.writeString(regress.resolve("sql").resolve(file + ".sql"),
          RegressOutOfScope.resource("/pgregress/" + file + ".sql"), StandardCharsets.UTF_8);
    first = RegressServer.start(null, 0);
    second = RegressServer.start(null, 1_000);
    third = RegressServer.start(null, 2_000);
  }

  @AfterAll
  static void stop() throws IOException {
    for (final RegressServer server : new RegressServer[] { first, second, third })
      if (server != null)
        server.close();
    for (final String file : List.of(FILE, RULES, SETUP))
      Files.deleteIfExists(regress.resolve("sql").resolve(file + ".sql"));
    Files.deleteIfExists(regress.resolve("sql"));
    Files.deleteIfExists(regress);
  }

  private static RegressRun.FileResult run(final Supplier<RegressSubject> subjects) throws IOException {
    final RegressRun.FileResult result = run(FILE, STATEMENTS, subjects);
    assertThat(result.skipped).isEqualTo(1);
    return result;
  }

  private static RegressRun.FileResult run(final String file, final int statements, final Supplier<RegressSubject> subjects)
      throws IOException {
    final RegressRun.FileResult result = new RegressRun(regress, first, second, subjects).run(file);
    RegressReport.write(Path.of("target", "pgregress", "self-test"), result);
    result.lines.forEach(line -> System.out.println("pgregress: " + RegressReport.line(line)));
    assertThat(result.failure).isNull();
    result.check();
    assertThat(result.statements).isEqualTo(statements);
    return result;
  }

  private static RegressRun.Line line(final RegressRun.FileResult result, final String part) {
    return result.lines.stream().filter(line -> line.statement().contains(part)).findFirst().orElseThrow();
  }

  private static void onlyPassedOrOutOfScope(final List<RegressRun.Line> lines) {
    assertThat(lines).allSatisfy(line -> assertThat(line.verdict()).as(RegressReport.line(line))
        .isIn(RegressJudge.Verdict.PASSED, RegressJudge.Verdict.OUT_OF_SCOPE));
  }

  @Test
  void postgresAgainstPostgresGivesOnlyPassedAndOutOfScope() throws Exception {
    final RegressRun.FileResult result = run(() -> new RegressPostgresSubject(third));

    onlyPassedOrOutOfScope(result.lines);
    assertThat(line(result, "SELECT now()").entry()).isEqualTo("two-runs");
    assertThat(line(result, "SELECT random()").entry()).isEqualTo("two-runs");
    assertThat(line(result, "EXPLAIN").entry()).isEqualTo("explain");
    assertThat(line(result, "ctid").entry()).isEqualTo("system-column");
    assertThat(line(result, "pg_class").entry()).isEqualTo("catalog-relation");
    assertThat(line(result, "TABLESPACE").entry()).isEqualTo("tablespace");
    assertThat(line(result, "SELECT 1/0").serverState()).isEqualTo("22012");
    assertThat(line(result, "SELECT 1/0").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    assertThat(line(result, "sum(age)").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
  }

  @Test
  void reopeningAfterARefusedModeChangeDoesNotFailTheNextWrite() throws Exception {
    final String name = "self_test_reopen";
    final Path file = regress.resolve("sql").resolve(name + ".sql");
    Files.writeString(file, """
        CREATE TABLE reopened (id int);
        BEGIN READ ONLY;
        BEGIN READ WRITE;
        INSERT INTO reopened VALUES (1);
        ROLLBACK;
        """);
    try {
      final RegressRun.FileResult result = run(name, 5, () -> new RegressArcade(30));
      assertThat(line(result, "INSERT INTO reopened").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  void aPlantedWrongRowIsReportedAsWrong() throws Exception {
    final RegressRun.FileResult result = run(() -> new Planted(new RegressPostgresSubject(third), "planted_row",
        (real, send) -> {
          final RegressSubject.Answer answer = real.execute(send, () -> "");
          return new RegressSubject.Answer(answer.columns(), answer.types(), List.of(List.of("eve")), answer.affected(), null,
              null, false);
        }));

    final RegressRun.Line planted = line(result, "planted_row");
    assertThat(planted.verdict()).isEqualTo(RegressJudge.Verdict.WRONG);
    assertThat(planted.reason()).contains("eve");
    onlyPassedOrOutOfScope(result.lines.stream().filter(each -> each != planted).toList());
  }

  @Test
  void aPlantedRefusalIsReportedAsRefused() throws Exception {
    final RegressRun.FileResult result = run(() -> new Planted(new RegressPostgresSubject(third), "planted_refusal",
        (real, send) -> RegressSubject.Answer.error(RegressJudge.FEATURE_NOT_SUPPORTED, "planted refusal")));

    final RegressRun.Line planted = line(result, "planted_refusal");
    assertThat(planted.verdict()).isEqualTo(RegressJudge.Verdict.REFUSED);
    assertThat(planted.subjectState()).isEqualTo(RegressJudge.FEATURE_NOT_SUPPORTED);
    onlyPassedOrOutOfScope(result.lines.stream().filter(each -> each != planted).toList());
  }

  @Test
  void aPlantedRowInATableIsReportedAsWrong() throws Exception {
    final RegressRun.FileResult result = run(() -> new Planted(new RegressPostgresSubject(third), "planted_write",
        (real, send) -> {
          real.execute(send, () -> "");
          return real.execute(send, () -> "");
        }));

    final RegressRun.Line planted = line(result, "planted_write");
    assertThat(planted.verdict()).isEqualTo(RegressJudge.Verdict.WRONG);
    assertThat(planted.reason()).contains("log");
  }

  @Test
  void theScriptRunsToItsEndOnArcadeDB() throws Exception {
    final RegressRun.FileResult result = run(() -> new RegressArcade(30));

    assertThat(line(result, "SELECT now()").verdict()).isEqualTo(RegressJudge.Verdict.OUT_OF_SCOPE);
    assertThat(line(result, "BEGIN").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
  }

  /** As PostgreSQL answers {@code \bind}: the number of values is checked before the statement runs (fork issue #204). */
  @Test
  void aBindWithAnotherNumberOfValuesIsRefusedAsTheWireRefusesIt() {
    try (final RegressArcade arcade = new RegressArcade(30)) {
      assertThat(arcade.execute(send("SELECT $1, $2", List.of("a")), () -> "").sqlState()).isEqualTo("08P01");
      assertThat(arcade.execute(send("SELECT $1", List.of()), () -> "").sqlState()).isEqualTo("08P01");
      assertThat(arcade.execute(send("SELECT $1", List.of("a", "b")), () -> "").sqlState()).isEqualTo("08P01");
      // without \bind there is no Bind: the parameter is one that the statement does not have
      assertThat(arcade.execute(send("SELECT $1", null), () -> "").sqlState()).isEqualTo("42P02");
      // an error of the statement itself comes first
      assertThat(arcade.execute(send("SELECT nosuch WHERE $1 = 1", List.of()), () -> "").sqlState()).isEqualTo("42703");
      assertThat(arcade.execute(send("SELECT $1", List.of("a")), () -> "").sqlState()).isNull();
    }
  }

  /** The engine thread has stack enough to refuse a nesting depth of 10000 with 54001 instead of overflowing (fork issue #603). */
  @Test
  void aDeeplyNestedJsonbIsRefusedAsTooComplexNotAsACrash() {
    try (final RegressArcade arcade = new RegressArcade(30)) {
      assertThat(arcade.execute(send("SELECT repeat('{\"a\":', 10000)::jsonb", null), () -> "").sqlState()).isEqualTo("54001");
    }
  }

  private static RegressPsql.Send send(final String sql, final List<String> parameters) {
    return new RegressPsql.Send("1.1", 1, sql, parameters, null, false);
  }

  @Test
  void theRulesBlockNothingWithPostgresOnBothSides() throws Exception {
    final RegressRun.FileResult result = run(RULES, RULE_STATEMENTS, () -> new RegressPostgresSubject(third));

    onlyPassedOrOutOfScope(result.lines);
    assertThat(line(result, "tied_number").entry()).isEqualTo(RegressOutOfScope.TIED_ROWS);
    assertThat(line(result, "own_number").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
  }

  @Test
  void whatTheSidesCannotAgreeOnIsNotJudgedOnArcadeDB() throws Exception {
    final RegressRun.FileResult result = run(RULES, RULE_STATEMENTS, () -> new RegressArcade(30));

    // a write into a table with a rule, which the plan does not name, and into a table of the language with a default
    // PostgreSQL refuses the ALTER because of a table that the language refused (fork issue #704); once that table is dropped PostgreSQL
    // takes the ALTER, and the statement is judged
    assertBlocked(startingWith(result, "ALTER TABLE held_type ALTER COLUMN b TYPE varchar;"), "depends on row_user");
    assertJudged(startingWith(result, "ALTER TABLE held_type ALTER COLUMN b TYPE varchar(20)"));
    // an index that came with a refused partition is on PostgreSQL only; one that both sides made is judged (fork issue #557)
    assertBlocked(startingWith(result, "DROP INDEX parted1_a_idx"), "parted1_a_idx");
    assertJudged(startingWith(result, "DROP INDEX indexed_both"));
    // the language refused the CREATE TABLE, and the copy lacks what it was refused for (fork issue #559)
    assertBlocked(startingWith(result, "ALTER TABLE no_inherit"), "the language refused the set-up");
    assertBlocked(line(result, "INSERT INTO ruled"), "a rule");
    assertBlocked(line(result, "INSERT INTO preset"), "the table has a default");
    // judged although the harness then writes the rows of PostgreSQL into it, a NULL where the table has a default included
    assertJudged(line(result, "SELECT b FROM preset"));
    // writes that depend on what a copy does not carry, and the COMMIT after one
    assertBlocked(line(result, "INSERT INTO emptied"), "ON COMMIT DELETE ROWS");
    assertBlocked(line(result, "INSERT INTO one_null"), "NULLS NOT DISTINCT");
    assertBlocked(line(result, "INSERT INTO child"), "the table has a foreign key");
    assertBlocked(line(result, "INSERT INTO pending_unique"), "a deferrable key");
    assertBlocked(line(result, "SET CONSTRAINTS ALL IMMEDIATE"), "after a blocked write to public.pending_unique");
    assertBlocked(line(result, "SET CONSTRAINTS held_unique IMMEDIATE"), "after a blocked write to public.pending_unique");
    // a table that is not copied at all, a write that only the changed rows show, a partition that the statement does not name, and
    // a table that a temporary one of the same name hides after the write
    assertBlocked(line(result, "SET CONSTRAINTS elsewhere.held_out"), "after a blocked write to elsewhere.held_outside");
    assertBlocked(line(result, "EXECUTE pending_insert"), "a deferrable key");
    assertBlocked(line(result, "SET CONSTRAINTS \"held_unique\" IMMEDIATE"), "after a blocked write to public.pending_unique");
    assertBlocked(line(result, "SET CONSTRAINTS held_part"), "after a blocked write to public.parted_unique_1");
    assertBlocked(line(result, "SET CONSTRAINTS public.held_unique"), "after a blocked write to public.pending_unique");
    // a table or a key that the blocked statement made itself, and a transaction that AND CHAIN starts, which holds no blocked write
    assertBlocked(line(result, "SELECT make_pending"), "make_pending");
    assertBlocked(line(result, "SET CONSTRAINTS held_made"), "after a blocked write to public.made_unique");
    assertBlocked(line(result, "SELECT add_key"), "add_key");
    assertBlocked(line(result, "SET CONSTRAINTS held_late"), "after a blocked write to public.late_key");
    assertJudged(line(result, "commit and no chain"));
    // a size on disk follows from the page size; an error, a NULL, and a comparison do not
    assertThat(line(result, "SELECT pg_relation_size('stored');").entry()).isEqualTo("storage-size");
    assertThat(line(result, "SELECT pg_size_pretty").entry()).isEqualTo("storage-size");
    assertThat(line(result, "\"Bytes\"").entry()).isEqualTo("storage-size");
    assertJudged(line(result, "SELECT pg_relation_size('never_stored')"));
    assertJudged(line(result, "SELECT pg_relation_size('0'"));
    assertJudged(line(result, "SELECT pg_relation_size('stored') = 0"));
    // what a statement needs and the other side was never given (fork issue #1055)
    assertBlocked(line(result, "'halves'::regclass, 0"), "names halves: ");
    assertJudged(line(result, "'no_halves'::regclass"));
    assertBlocked(line(result, "ALTER TYPE many_words"), "uses many_words: ");
    assertBlocked(line(result, "ALTER TYPE number_multirange"), "uses number_multirange: ");
    assertJudged(line(result, "ALTER TYPE never_multirange"));
    assertJudged(line(result, "AS before_late"));
    assertBlocked(line(result, "AS with_late"), "answers with the schema late_schema");
    assertBlocked(line(result, "AS late_and_text"), "answers with the schema late_schema");
    assertBlocked(line(result, "AS with_quoted"), "answers with the schema late schema");
    // the search path does not lead to the table: both sides say that it does not exist
    assertThat(line(result, "'halves'::regclass, 1").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    assertBlocked(line(result, "ALTER TABLE noted"), "a check constraint");
    assertThat(line(result, "AS kept_comment").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    assertThat(line(result, "generate_series(4, 6)").verdict()).isEqualTo(RegressJudge.Verdict.REFUSED);
    assertThat(line(result, "AS first_rows").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    assertJudged(line(result, "SET CONSTRAINTS \"child_p_fkey\" IMMEDIATE"));
    assertJudged(line(result, "SET CONSTRAINTS child_p_fkey IMMEDIATE"));
    assertJudged(line(result, "set constraints all immediate"));
    assertBlocked(startingWith(result, "COMMIT"), "a transaction that holds a blocked write");
    assertJudged(startingWith(result, "END"));
    // a table that the search path puts outside of public, and relations that the other side cannot hold
    assertBlocked(line(result, "CREATE TABLE placed"), "the search path");
    assertBlocked(line(result, "missing_column"), "elsewhere.placed");
    assertBlocked(line(result, "SELECT b FROM seen"), "a view");
    // a sequence that the language made too is judged (fork issue #643); one that it refused is refused, not wrong
    assertJudged(line(result, "ALTER SEQUENCE held_seq"));
    assertJudged(line(result, "held_next"));
    assertThat(line(result, "refused_next").verdict()).as(RegressReport.line(line(result, "refused_next")))
        .isEqualTo(RegressJudge.Verdict.REFUSED);
    // a blocked write advanced the sequence that the default of the table reads: the next value is still the same on both sides
    assertThat(line(result, "shared_next").verdict()).as(RegressReport.line(line(result, "shared_next")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    // a DROP TABLE of a table with a default is not left out for it (fork issue #643)
    assertJudged(line(result, "DROP TABLE preset"));
    // an identity column, which the language has: the type that holds its counter is no difference between the sides
    assertThat(line(result, "CREATE TABLE numbered").verdict()).as(RegressReport.line(line(result, "CREATE TABLE numbered")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    assertThat(line(result, "is_identity").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    // the hidden types that hold the enum types and the views are no table of the language (fork issue #553)
    assertThat(line(result, "CREATE TYPE mood_kind").verdict()).as(RegressReport.line(line(result, "CREATE TYPE mood_kind")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    assertThat(line(result, "enum_labels").verdict()).as(RegressReport.line(line(result, "enum_labels")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    assertThat(line(result, "CREATE VIEW mood_view").verdict()).as(RegressReport.line(line(result, "CREATE VIEW mood_view")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    // Only json still holds serialized text. A jsonb string is already the value, even if it looks like JSON.
    for (final String part : List.of("numeric_string", "path_string", "scalar_strings"))
      assertThat(line(result, part).verdict()).as(part).isEqualTo(RegressJudge.Verdict.PASSED);
    for (final String part : List.of("empty_json", "text_json", "number_json", "null_json", "array_json", "true_json"))
      assertThat(line(result, part).verdict()).as(part).isEqualTo(RegressJudge.Verdict.PASSED);
    // the result of jsonb_path_query is a jsonb value, read as the value its text holds (fork issue #566)
    for (final String part : List.of("pq_number", "pq_array"))
      assertThat(line(result, part).verdict()).as(part).isEqualTo(RegressJudge.Verdict.PASSED);
    // a timestamptz is compared as the instant it names, not as the text of the zone of one side (fork issue #558)
    for (final String part : List.of("lmt_tz", "offset_tz"))
      assertThat(line(result, part).verdict()).as(part).isEqualTo(RegressJudge.Verdict.PASSED);
    // an array of arrays is read as the list of lists the language answers (fork issue #568)
    assertThat(line(result, "ARRAY[ARRAY[").verdict()).as(RegressReport.line(line(result, "ARRAY[ARRAY[")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    // queries of information_schema about what differs, by the string they write or by what PostgreSQL answers
    assertBlocked(line(result, "table_name = 'seen'"), "seen");
    assertBlocked(line(result, "LIKE 'see%'"), "seen");
    assertBlocked(line(result, "table_schema = 'elsewhere'"), "elsewhere");
    assertJudged(line(result, "table_name = 'ordinary'"));
    // rows that tie in the order of a window
    assertThat(line(result, "tied_number").entry()).isEqualTo(RegressOutOfScope.TIED_ROWS);
    assertJudged(line(result, "own_number"));
    // the values of a window or a DISTINCT ON that read the order of tied rows (fork issue #635); a count of them does not
    for (final String part : List.of("tied_lag", "tied_named", "tied_distinct"))
      assertThat(line(result, part).verdict()).as(RegressReport.line(line(result, part))).isEqualTo(RegressJudge.Verdict.TIED_ORDER);
    assertThat(line(result, "tied_count").verdict()).isEqualTo(RegressJudge.Verdict.PASSED);
    // a write into a table that a publication lists, which PostgreSQL refuses here; what comes before and a read are judged
    assertJudged(line(result, "INSERT INTO published"));
    assertBlocked(line(result, "UPDATE published"), "a publication");
    assertJudged(line(result, "SELECT a FROM published"));
    // a function that a refused CREATE FUNCTION would have made (fork issue #260), and a setting that was refused (fork issue #261)
    assertJudged(line(result, "CREATE FUNCTION declared_fn"));
    assertBlocked(line(result, "calls_declared"), "declared_fn");
    assertBlocked(line(result, "under_refused_set"), "datestyle");
    assertJudged(line(result, "RESET datestyle"));
    assertJudged(line(result, "after_reset"));
    // a time zone that the language refuses but the harness gives it as the wire does (fork issue #614), a read only default of the session (fork issue #618), and a write to a table
    // whose rule the language refused, which the plan of a WITH does not show as a write (fork issue #619)
    assertThat(line(result, "under_timezone").verdict()).as(RegressReport.line(line(result, "under_timezone")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    assertThat(line(result, "after_timezone").verdict()).as(RegressReport.line(line(result, "after_timezone")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    // SET LOCAL TIME ZONE lasts to the end of the transaction, and outside a transaction block it has no effect (fork issue #567)
    for (final String label : List.of("under_set_local_first", "under_set_local_second", "after_set_local_commit",
        "set_local_outside_block"))
      assertThat(line(result, label).verdict()).as(RegressReport.line(line(result, label)))
          .isEqualTo(RegressJudge.Verdict.PASSED);
    assertBlocked(line(result, "under_session_read_only"), "default_transaction_read_only");
    assertJudged(line(result, "after_session_read_write"));
    assertBlocked(line(result, "writes_ruled"), "the language refused the rule");
    // a blocked insert into a serial table: the rows come from PostgreSQL, and so does the next value (fork issue #561)
    assertBlocked(line(result, "INSERT INTO counted"), "the table has a default");
    assertThat(line(result, "next_counted").verdict()).as(RegressReport.line(line(result, "next_counted")))
        .isEqualTo(RegressJudge.Verdict.PASSED);
    // a DROP that PostgreSQL refuses because of an object whose set-up the language refused is blocked, and the row names the
    // set-up; one whose set-up succeeded (a foreign key) is not blocked for that reason (fork issue #572)
    assertBlocked(line(result, "DROP TABLE sourced"), "create materialized view stored");
    assertThat(line(result, "DROP TABLE owner_ok").reason()).doesNotContain("the language refused the set-up");

    // a type and a function that a setup file makes and the language refuses are not called on only one side (fork issue #617)
    // where PostgreSQL's answer is an error and the language's is that the function does not exist; a call that PostgreSQL answers
    // and the language refuses stays a refusal
    assertBlocked(line(result, "calls_setup_range"), "setup_range");
    assertBlocked(line(result, "calls_setup_fn"), "setup_fn");
    assertThat(line(result, "refused_setup_fn").verdict()).as(RegressReport.line(line(result, "refused_setup_fn")))
        .isEqualTo(RegressJudge.Verdict.REFUSED);
    // a view that a blocked DROP left on the language, and a sequence that a blocked write advanced on PostgreSQL only
    // (fork issues #630 and #637): the statement that PostgreSQL answers otherwise is blocked, with the earlier statement as the cause
    assertBlocked(line(result, "DROP VIEW IF EXISTS dropped_view"), "a view");
    assertBlocked(startingWith(result, "DROP VIEW dropped_view"), "dropped_view");
    // a sequence that a blocked write advanced: since #667 the harness syncs the sequences, so the answer is the same on both sides
    assertJudged(line(result, "next_shared"));
    // a table that a refused ALTER changed beyond what the copy carries
    assertBlocked(line(result, "ALTER COLUMN id DROP NOT NULL"), "replica identity");
    // the copy of a table lacks the type modifier, and the statement names it (timestamp(2)): judged here, where the language
    // answers as PostgreSQL does, and blocked in the next test, where its answer is wrong
    assertJudged(line(result, "stamped_hit"));
    // the copy lacks the check constraint: its name in information_schema, and an ALTER that PostgreSQL refuses because of it
    assertBlocked(line(result, "check_clause"), "checked_named");
    assertBlocked(line(result, "ALTER COLUMN a TYPE text"), "checked_named");
    // an event trigger that only PostgreSQL has, and a cursor that a blocked call opened on PostgreSQL only
    assertBlocked(line(result, "ALTER COLUMN b TYPE numeric"), "event trigger evt_rewrite");
    assertBlocked(line(result, "DROP TABLE pinned"), "open cursor");
    // a temporary table that the language refused hides a table of the same name on PostgreSQL only: the DROP takes the other one
    assertBlocked(startingWith(result, "DROP TABLE shadowed"), "shadowed");
    // a sequence that the language refused to give to a column, because the column has one already, stays after the DROP TABLE that took it on PostgreSQL
    // (fork issue #673); one that it gave to a column goes with the table on both sides (fork issue #828)
    assertBlocked(line(result, "owned_gone"), "owned_seq");
    assertThat(line(result, "given_gone").verdict()).as(RegressReport.line(line(result, "given_gone"))).isEqualTo(RegressJudge.Verdict.PASSED);
    // a table of the language whose default PostgreSQL changed, and the language did not: the copy has the new one (fork issue #673)
    assertBlocked(line(result, "kept_default_text"), "kept_default");
    // a typed table is not copied: PostgreSQL refuses to change its columns (42809), the copy would allow it
    assertBlocked(line(result, "extra_typed"), "typed_rows");
  }

  /** An event trigger that PostgreSQL rolled back is not held against a later wrong answer (fork issue #673). */
  @Test
  void anEventTriggerThatWasRolledBackHidesNothing() throws Exception {
    final RegressRun.FileResult result = run(RULES, RULE_STATEMENTS, () -> new Planted(new RegressArcade(30),
        "after_evt_rollback", (real, send) -> new RegressSubject.Answer(null, null, List.of(), 0, null, null, false)));

    assertThat(line(result, "after_evt_rollback").verdict()).as(RegressReport.line(line(result, "after_evt_rollback")))
        .isEqualTo(RegressJudge.Verdict.WRONG);
  }

  /** A wrong answer of a statement that names the type modifier of a column that the copy of its table lacks is not judged. */
  @Test
  void aWrongAnswerThatNamesATypeModifierOfACopyIsBlocked() throws Exception {
    final RegressRun.FileResult result = run(RULES, RULE_STATEMENTS, () -> new Planted(new RegressArcade(30), "stamped_hit",
        (real, send) -> new RegressSubject.Answer(List.of("stamped_hit"), List.of("int8"), List.of(List.of(0L)), -1, null, null,
            false)));

    assertBlocked(line(result, "stamped_hit"), "type modifier");
  }

  /** A wrong answer of a plain read on a table whose copy lacks a check constraint is still wrong: nothing hides it. */
  @Test
  void aPlantedWrongReadOnATableWithALackingCopyIsStillWrong() throws Exception {
    final RegressRun.FileResult result = run(RULES, RULE_STATEMENTS, () -> new Planted(new RegressArcade(30), "planted_read",
        (real, send) -> new RegressSubject.Answer(List.of("planted_read"), List.of("int4"), List.of(List.of(99)), -1, null, null,
            false)));

    assertThat(line(result, "planted_read").verdict()).as(RegressReport.line(line(result, "planted_read")))
        .isEqualTo(RegressJudge.Verdict.WRONG);
  }

  /** A wrong answer of a query whose rows tie is still wrong when no order of the tied rows that the harness asks for gives it (fork issue #635). */
  @Test
  void aPlantedWrongRowOfAQueryWithTiesIsStillWrong() throws Exception {
    final RegressRun.FileResult result = run(RULES, RULE_STATEMENTS, () -> new Planted(new RegressPostgresSubject(third), "tied_lag",
        (real, send) -> {
          final RegressSubject.Answer answer = real.execute(send, () -> "");
          final List<List<Object>> rows = new ArrayList<>(answer.rows());
          rows.set(0, List.of(99, 99));
          return new RegressSubject.Answer(answer.columns(), answer.types(), rows, answer.affected(), null, null, false);
        }));

    final RegressRun.Line planted = line(result, "tied_lag");
    assertThat(planted.verdict()).as(RegressReport.line(planted)).isEqualTo(RegressJudge.Verdict.WRONG);
    onlyPassedOrOutOfScope(result.lines.stream().filter(each -> each != planted).toList());
  }

  private static RegressRun.Line startingWith(final RegressRun.FileResult result, final String word) {
    return result.lines.stream().filter(line -> line.statement().strip().startsWith(word)).findFirst().orElseThrow();
  }

  private static void assertBlocked(final RegressRun.Line line, final String reason) {
    assertThat(line.verdict()).as(RegressReport.line(line)).isEqualTo(RegressJudge.Verdict.BLOCKED);
    assertThat(line.reason()).contains(reason);
  }

  private static void assertJudged(final RegressRun.Line line) {
    assertThat(line.verdict()).as(RegressReport.line(line))
        .isNotIn(RegressJudge.Verdict.BLOCKED, RegressJudge.Verdict.OUT_OF_SCOPE);
  }

  /** A side under test that answers one statement, the one that holds {@code marker}, otherwise than the side it wraps. */
  private record Planted(RegressSubject real, String marker,
      BiFunction<RegressSubject, RegressPsql.Send, RegressSubject.Answer> instead) implements RegressSubject {
    @Override
    public void setup(final RegressPsql.Send send, final Supplier<String> copyData) {
      real.setup(send, copyData);
    }

    @Override
    public Answer execute(final RegressPsql.Send send, final Supplier<String> copyData) {
      return send.sql().contains(marker) ? instead.apply(real, send) : real.execute(send, copyData);
    }

    @Override
    public Set<String> touched() {
      return real.touched();
    }

    @Override
    public Shape shape(final RegressDatabase.Table table) {
      return real.shape(table);
    }

    @Override
    public List<List<Object>> rows(final RegressDatabase.Table table) {
      return real.rows(table);
    }

    @Override
    public void close() {
      real.close();
    }

    @Override
    public void sync(final RegressDatabase reference, final Set<String> changed) {
      real.sync(reference, changed);
    }

    @Override
    public String blocked(final String table, final boolean write) {
      return real.blocked(table, write);
    }

    @Override
    public String blocked(final RegressDatabase.OtherRelation relation) {
      return real.blocked(relation);
    }

    @Override
    public String misplaced(final RegressDatabase.Table table) {
      return real.misplaced(table);
    }

    @Override
    public Set<String> differing(final RegressDatabase reference) {
      return real.differing(reference);
    }

    @Override
    public boolean copied(final String table) {
      return real.copied(table);
    }

    @Override
    public Set<String> rebuiltByHarness() {
      return real.rebuiltByHarness();
    }

    @Override
    public boolean holds(final RegressDatabase.OtherRelation relation) {
      return real.holds(relation);
    }

    @Override
    public void connect(final String user) {
      real.connect(user);
    }

    @Override
    public void load(final String sql, final String data) {
      real.load(sql, data);
    }

    @Override
    public void timeZone(final String value) {
      real.timeZone(value);
    }

    @Override
    public boolean carriesOutSetup() {
      return real.carriesOutSetup();
    }

    @Override
    public void forget(final Set<String> tables) {
      real.forget(tables);
    }
  }
}
