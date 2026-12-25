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
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.catalog.Sequences;
import com.arcadedb.query.postgresql.catalog.TableDefinition;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Property;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What {@code pg_dump} writes for a {@code serial} column (fork issue #828): {@code CREATE SEQUENCE}, {@code OWNED BY}, and
 * {@code SET DEFAULT nextval(...)}, and {@code OWNER TO}. The SQLSTATEs are those of PostgreSQL 18, except {@code 0A000}.
 */
class OwnedSequenceTest extends TestHelper {
  private static final String OWNED_BY = "ALTER SEQUENCE public.t_id_seq OWNED BY public.t.id";
  private static final String DEFAULT  =
      "ALTER TABLE ONLY public.t ALTER COLUMN id SET DEFAULT nextval('public.t_id_seq'::regclass)";

  @AfterEach
  void forgetSession() {
    SessionSettings.clear();
  }

  @Test
  void theStatementsOfADumpEndInTheStateOfSerial() {
    run("CREATE TABLE t (id serial, a int)");
    final Map<String, Object> serial = state();
    run("DROP TABLE t");
    dumped();
    assertThat(state()).isEqualTo(serial);

    run("INSERT INTO t (id, a) VALUES (1, 1), (2, 2), (3, 3)");
    run("SELECT pg_catalog.setval('public.t_id_seq', 3, true)");
    run("INSERT INTO t (a) VALUES (4)");
    // another language takes the next number too
    database.transaction(() -> database.command("sql", "INSERT INTO t SET a = 5").close());
    assertThat(number("SELECT id AS n FROM t WHERE a = 4")).isEqualTo(4);
    assertThat(number("SELECT id AS n FROM t WHERE a = 5")).isEqualTo(5);
    check("DROP SEQUENCE t_id_seq", "2BP01");
    // a second run of the statements changes nothing
    run(OWNED_BY);
    run(DEFAULT);
    assertThat(number("SELECT nextval('t_id_seq') AS n")).isEqualTo(6);
  }

  @Test
  void theSequenceGoesWithTheColumnAndTheTable() {
    for (final boolean withDefault : new boolean[] { false, true })
      for (final String drop : List.of("ALTER TABLE t DROP COLUMN id", "DROP TABLE t")) {
        run("CREATE TABLE t (id integer NOT NULL, a int)");
        run("CREATE SEQUENCE t_id_seq AS integer");
        run(OWNED_BY);
        if (withDefault)
          run(DEFAULT);
        assertThat(text("SELECT pg_get_serial_sequence('t', 'id') AS n")).isEqualTo("public.t_id_seq");
        run(drop);
        assertThat(counters()).as(drop + " " + withDefault).isZero();
        run("DROP TABLE IF EXISTS t");
      }
  }

  @Test
  void theValuesThatWereGivenAreNotGivenAgain() {
    run("CREATE TABLE t (id bigint, a int)");
    run("CREATE SEQUENCE other");
    run("SELECT nextval('other')");
    run("SELECT nextval('other')");
    run("ALTER SEQUENCE other OWNED BY t.id");
    run("ALTER TABLE t RENAME COLUMN id TO key");
    run("ALTER TABLE t ALTER key SET DEFAULT pg_catalog.nextval('other')");
    run("INSERT INTO t (a) VALUES (1)");
    assertThat(number("SELECT key AS n FROM t")).isEqualTo(3);
    assertThat(text("SELECT column_default AS n FROM information_schema.columns WHERE column_name = 'key'"))
        .isEqualTo("nextval('other'::regclass)");
    assertThat(number("SELECT nextval('other') AS n")).isEqualTo(4);
    run("TRUNCATE t RESTART IDENTITY");
    assertThat(number("SELECT nextval('other') AS n")).isEqualTo(1);
  }

  @Test
  void truncateRestartsASequenceThatNoDefaultReadsYet() {
    run("CREATE TABLE t (id int)");
    run("CREATE SEQUENCE s START 5");
    run("ALTER SEQUENCE s OWNED BY t.id");
    run("SELECT nextval('s')");
    run("SELECT nextval('s')");
    database.begin();
    run("TRUNCATE t RESTART IDENTITY");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(5);
    database.rollback();
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(7);
    run("TRUNCATE t RESTART IDENTITY");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(5);
  }

  @Test
  void aRollbackTakesTheStatementsBack() {
    run("CREATE SEQUENCE t_id_seq AS integer");
    run("SELECT nextval('t_id_seq')");
    // the table goes, and the sequence that was there before it stays
    database.begin();
    run("CREATE TABLE t (id integer NOT NULL, a int)");
    run(OWNED_BY);
    run(DEFAULT);
    run("INSERT INTO t (a) VALUES (1)");
    database.rollback();
    assertThat(number("SELECT nextval('t_id_seq') AS n")).isEqualTo(3);

    run("CREATE TABLE t (id integer, a int)");
    database.begin();
    run(OWNED_BY);
    run(DEFAULT);
    database.rollback();
    run("INSERT INTO t (a) VALUES (1)");
    assertThat(number("SELECT count(*) AS n FROM t WHERE id IS NULL")).isEqualTo(1);
    assertThat(database.getSchema().getType("t").getProperty("id").getCustomKeys()).isEmpty();
    assertThat(number("SELECT count(*) AS n FROM information_schema.sequences")).isEqualTo(1);

    run(OWNED_BY);
    database.begin();
    run("DROP SEQUENCE t_id_seq");
    database.rollback();
    database.begin();
    run("ALTER TABLE t DROP COLUMN id");
    database.rollback();
    run(DEFAULT);
    run("INSERT INTO t (a) VALUES (2)");
    assertThat(number("SELECT id AS n FROM t WHERE a = 2")).isEqualTo(4);
  }

  @Test
  void aSequenceThatGetsAnotherColumnInTheBlockOfTheDropStays() {
    for (final String drop : List.of("ALTER TABLE t DROP COLUMN id", "DROP TABLE t")) {
      run("CREATE TABLE t (id int, a int)");
      run("CREATE TABLE u (b int, c int)");
      run("CREATE SEQUENCE s");
      run("ALTER SEQUENCE s OWNED BY t.id");
      database.transaction(() -> {
        run(drop);
        run("ALTER SEQUENCE s OWNED BY u.b");
      });
      assertThat(number("SELECT nextval('s') AS n")).as(drop).isEqualTo(1);
      run("DROP TABLE u");
      assertThat(counters()).as(drop).isZero();
      run("DROP TABLE IF EXISTS t");
    }
  }

  @Test
  void aSequenceChangesItsColumnAndIsDropped() {
    run("CREATE TABLE t (id int, b int)");
    run("CREATE SEQUENCE s");
    run("ALTER SEQUENCE s OWNED BY t.id");
    run("ALTER SEQUENCE s OWNED BY t.b");
    run("ALTER TABLE t DROP COLUMN id");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(1);
    run("DROP SEQUENCE s");
    assertThat(database.getSchema().getType("t").getProperty("b").getCustomKeys()).isEmpty();
    run("TRUNCATE t RESTART IDENTITY");
  }

  @Test
  void theSequenceStaysWhenTheDefaultGoes() {
    for (final String action : List.of("DROP DEFAULT", "SET DEFAULT 7", "DROP DEFAULT, ALTER id TYPE bigint")) {
      dumped();
      run("INSERT INTO t (a) VALUES (1)");
      database.begin();
      run("ALTER TABLE t ALTER id " + action);
      database.rollback();
      run("INSERT INTO t (a) VALUES (2)");
      assertThat(number("SELECT id AS n FROM t WHERE a = 2")).as(action).isEqualTo(2);

      run("ALTER TABLE t ALTER id " + action);
      assertThat(number("SELECT nextval('t_id_seq') AS n")).as(action).isEqualTo(3);
      assertThat(text("SELECT pg_get_serial_sequence('t', 'id') AS n")).isEqualTo("public.t_id_seq");
      run(DEFAULT);
      run("INSERT INTO t (a) VALUES (3)");
      assertThat(number("SELECT id AS n FROM t WHERE a = 3")).as(action).isEqualTo(4);
      // the end of a file of pg_dump --clean
      run("ALTER TABLE t ALTER id DROP DEFAULT");
      run("DROP SEQUENCE t_id_seq");
      run("DROP TABLE t");
      assertThat(counters()).isZero();
    }
  }

  @Test
  void aWidenedColumnTakesTheRangeOfItsSequence() {
    run("CREATE TABLE t (id int, a int)");
    run("CREATE SEQUENCE s");
    run("ALTER SEQUENCE s OWNED BY t.id");
    run("ALTER TABLE t ALTER id SET DEFAULT nextval('s')");
    check("SELECT setval('s', 3000000000)", "22003");
    run("ALTER TABLE t ALTER id TYPE bigint");
    run("SELECT setval('s', 3000000000)");
    run("INSERT INTO t (a) VALUES (1)");
    assertThat(number("SELECT id AS n FROM t")).isEqualTo(3000000001L);
  }

  @Test
  void theNameOfASequenceThatADefaultReadsIsTaken() {
    dumped();
    check("CREATE TABLE t_id_seq (a int)", "42P07");
    check("CREATE SEQUENCE t_id_seq", "42P07");
  }

  @Test
  void aRefusedDropDropsNoSequence() {
    dumped();
    run("CREATE SEQUENCE s");
    check("DROP SEQUENCE s, t_id_seq", "2BP01");
    check("DROP SEQUENCE s, missing", "42P01");
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(1);
    run("DROP SEQUENCE IF EXISTS s, missing, s");
    check("SELECT nextval('s')", "42P01");
  }

  @Test
  void theHintOfARefusedDefaultNamesAStatementThatRuns() {
    run("CREATE TABLE \"T\" (\"Id\" int)");
    run("CREATE TABLE u (id serial)");
    run("CREATE SEQUENCE \"S\"");
    check("ALTER TABLE \"T\" ALTER \"Id\" SET DEFAULT nextval('\"S\"')", "0A000", "ALTER SEQUENCE \"S\" OWNED BY \"T\".\"Id\"");
    run("ALTER SEQUENCE \"S\" OWNED BY \"T\".\"Id\"");
    run("ALTER TABLE \"T\" ALTER \"Id\" SET DEFAULT nextval('\"S\"')");
    check("ALTER TABLE \"T\" ALTER \"Id\" SET DEFAULT nextval('u_id_seq')", "0A000",
        "The column has a sequence already");
    // the column that uses it is not named: the user may not be allowed to read its table
    run("CREATE TABLE w (id int)");
    check("ALTER TABLE w ALTER id SET DEFAULT nextval('u_id_seq')", "0A000", "Another column uses it");
  }

  @Test
  void whatCannotEndAsSerialIsRefused() {
    run("CREATE TABLE t (id int, b int, x text)");
    run("CREATE TABLE u (id serial, g int GENERATED ALWAYS AS IDENTITY, a int)");
    run("CREATE VIEW v AS SELECT a FROM u");
    run("CREATE SEQUENCE s");
    run("CREATE SEQUENCE r");
    check("ALTER TABLE t ALTER id SET DEFAULT nextval('s')", "0A000");
    check("ALTER TABLE t ALTER id SET DEFAULT nextval('u_id_seq')", "0A000");
    check("ALTER TABLE t ALTER id SET DEFAULT nextval('missing')", "42P01");
    check("ALTER TABLE t ALTER id SET DEFAULT nextval('u')", "42809");
    check("ALTER TABLE t ALTER id SET DEFAULT nextval('s') + 1", "0A000");
    check("ALTER TABLE t ADD c int, ALTER c SET DEFAULT nextval('s')", "0A000");
    check("ALTER SEQUENCE s OWNED BY t.missing", "42703");
    check("ALTER SEQUENCE s OWNED BY missing.id", "42P01");
    check("ALTER SEQUENCE s OWNED BY v.a", "42809");
    check("ALTER SEQUENCE s OWNED BY id", "42601");
    check("ALTER SEQUENCE s OWNED BY NONE", "0A000");
    check("ALTER SEQUENCE missing OWNED BY t.id", "42P01");
    check("ALTER SEQUENCE t OWNED BY t.id", "42809");
    check("ALTER SEQUENCE IF EXISTS missing OWNED BY t.id", "00000");
    check("ALTER SEQUENCE u_id_seq OWNED BY t.id", "0A000");
    check("ALTER SEQUENCE s OWNED BY u.id", "0A000");
    check("ALTER SEQUENCE s OWNED BY u.g", "0A000");
    run("ALTER SEQUENCE s OWNED BY t.x");
    check("ALTER SEQUENCE r OWNED BY t.x", "0A000");
    check("ALTER TABLE t ALTER x SET DEFAULT nextval('s')", "0A000");
    run("ALTER SEQUENCE s OWNED BY t.id");
    run("ALTER SEQUENCE s INCREMENT 2");
    check("ALTER TABLE t ALTER id SET DEFAULT nextval('s')", "0A000");
    // what was refused changed nothing
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(1);
    assertThat(number("SELECT nextval('s') AS n")).isEqualTo(3);
  }

  @Test
  void ownerToChangesNothing() {
    dumped();
    run("CREATE TABLE u (g int GENERATED ALWAYS AS IDENTITY)");
    run("CREATE VIEW v AS SELECT a FROM t");
    run("CREATE SEQUENCE s");
    run("CREATE TYPE mood AS ENUM ('sad')");
    run("CREATE INDEX t_a ON t (a)");
    for (final String statement : List.of("ALTER TABLE t", "ALTER TABLE ONLY public.t", "ALTER TABLE v", "ALTER TABLE s",
        "ALTER TABLE t_a", "ALTER TABLE IF EXISTS missing", "ALTER VIEW public.v", "ALTER VIEW IF EXISTS missing", "ALTER SEQUENCE public.s",
        "ALTER SEQUENCE t_id_seq", "ALTER SEQUENCE u_g_seq", "ALTER TYPE public.mood"))
      check(statement + " OWNER TO postgres", "00000");
    check("ALTER TABLE t OWNER TO CURRENT_USER", "00000");
    check("ALTER TABLE t OWNER TO \"No Such Role\"", "00000");
    check("ALTER TABLE missing OWNER TO postgres", "42P01");
    check("ALTER VIEW missing OWNER TO postgres", "42P01");
    check("ALTER SEQUENCE missing OWNER TO postgres", "42P01");
    check("ALTER TYPE missing OWNER TO postgres", "42704");
    check("ALTER VIEW t OWNER TO postgres", "42809");
    check("ALTER SEQUENCE t OWNER TO postgres", "42809");
    check("ALTER TYPE t OWNER TO postgres", "42809");
    check("ALTER TABLE t OWNER TO postgres, ADD c int", "0A000");

    SessionSettings.set(name -> "search_path".equals(name) ? "\"\"" : null);
    check("ALTER TABLE t OWNER TO postgres", "42P01");
    check("ALTER TABLE IF EXISTS t OWNER TO postgres", "00000");
    check("ALTER TYPE mood OWNER TO postgres", "42704");
    check("ALTER SEQUENCE public.s OWNED BY t.a", "42P01");
    check("ALTER TABLE public.t ALTER id SET DEFAULT nextval('t_id_seq')", "42P01");
    check(DEFAULT, "00000");
  }

  @Test
  void theStatementsPrintAsTheyAreRead() {
    for (final String statement : List.of("ALTER SEQUENCE IF EXISTS public.s OWNED BY public.t.id",
        "ALTER VIEW IF EXISTS public.v OWNER TO bob", "ALTER TYPE mood OWNER TO \"Bob\""))
      assertThat(AstPrinter.print(StatementParser.parse(statement))).isEqualTo(statement);
  }

  private void dumped() {
    run("CREATE TABLE public.t (id integer NOT NULL, a int)");
    run("CREATE SEQUENCE public.t_id_seq AS integer START WITH 1 INCREMENT BY 1 NO MINVALUE NO MAXVALUE CACHE 1");
    run(OWNED_BY);
    run(DEFAULT);
  }

  /** What the schema and the counter hold for the column, without the key, which is new each time. */
  private Map<String, Object> state() {
    final DocumentType type = database.getSchema().getType("t");
    final Property property = type.getProperty("id");
    final String key = Sequences.keyOf(property.getDefaultValueDefinition());
    assertThat(key).isNotNull();
    final Map<String, Object> state = new TreeMap<>();
    state.put("definition", TableDefinition.of(type).toJson());
    state.put("custom", property.getCustomKeys().toString());
    state.put("required", property.isNotNull() + " " + property.isMandatory());
    state.put("counters", counters());
    try (final ResultSet rows = database.query("sql", "SELECT FROM " + Sequences.TYPE_NAME)) {
      final var counter = rows.next();
      assertThat(counter.<String>getProperty("key")).isEqualTo(key);
      for (final String name : counter.getPropertyNames())
        // the type and the bound of the sequence are what a dropped default and a widened column need
        if (!List.of("key", "seqtype", "own_maximum").contains(name) && !name.startsWith("@"))
          state.put("counter " + name, counter.getProperty(name));
    }
    return state;
  }

  private long counters() {
    try (final ResultSet rows = database.query("sql", "SELECT count(*) AS n FROM " + Sequences.TYPE_NAME)) {
      return rows.next().<Number>getProperty("n").longValue();
    }
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private long number(final String query) {
    try (final ResultSet rows = database.command("postgresql", query)) {
      return rows.next().<Number>getProperty("n").longValue();
    }
  }

  private String text(final String query) {
    try (final ResultSet rows = database.command("postgresql", query)) {
      return rows.next().getProperty("n");
    }
  }

  private void check(final String statement, final String expected) {
    check(statement, expected, "");
  }

  private void check(final String statement, final String expected, final String part) {
    String state = "00000";
    String message = "";
    try {
      run(statement);
    } catch (final RuntimeException e) {
      state = PostgreSQLErrors.sqlState(e);
      message = e.toString() + PostgreSQLErrors.hint(e);
    }
    assertThat(state).as(statement + ": " + message).isEqualTo(expected);
    assertThat(message).contains(part);
  }
}
