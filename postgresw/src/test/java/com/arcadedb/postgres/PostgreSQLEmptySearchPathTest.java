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
import org.testcontainers.containers.GenericContainer;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An empty {@code search_path}, as the head of a file of {@code pg_dump} sets it, compared with PostgreSQL 18 over the PostgreSQL
 * protocol (fork issue #720).
 */
class PostgreSQLEmptySearchPathTest extends PostgreSQLSideBySideTestBase {

  @Test
  void anEmptySearchPathAnswersAsPostgreSQL() throws Exception {
    try (final GenericContainer<?> container = startPostgres();
        final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      both(postgres, arcade, "CREATE TABLE t (a int)");
      both(postgres, arcade, "INSERT INTO t VALUES (1)");
      for (final String empty : List.of("SELECT pg_catalog.set_config('search_path', '', false)", "SET search_path TO ''")) {
        both(postgres, arcade, "RESET search_path");
        both(postgres, arcade, empty);
        same(postgres, arcade, "SELECT 1");
        same(postgres, arcade, "SELECT count(*) FROM public.t");
        sameError(postgres, arcade, "SELECT count(*) FROM t", "42P01");
        sameError(postgres, arcade, "INSERT INTO t VALUES (2)", "42P01");
        sameError(postgres, arcade, "CREATE TABLE u (a int)", "3F000");
      }
      // what was made before the path was emptied still works
      both(postgres, arcade, "RESET search_path");
      both(postgres, arcade, "CREATE TABLE author (id serial PRIMARY KEY, name text)");
      both(postgres, arcade, "CREATE TABLE book (id serial PRIMARY KEY, author_id int REFERENCES author, pages int CHECK (pages > 0))");
      both(postgres, arcade, "CREATE VIEW titles AS SELECT a.name, b.pages FROM author a JOIN book b ON b.author_id = a.id");
      both(postgres, arcade, "SET search_path TO ''");
      both(postgres, arcade, "INSERT INTO public.author (name) VALUES ('Ann'), ('Bo')");
      both(postgres, arcade, "INSERT INTO public.book (author_id, pages) VALUES (1, 10)");
      sameValues(postgres, arcade, "SELECT * FROM public.titles");
      sameError(postgres, arcade, "INSERT INTO public.book (author_id, pages) VALUES (1, -1)", "23514");
      sameError(postgres, arcade, "DELETE FROM public.author WHERE id = 1", "23503");
      both(postgres, arcade, "DELETE FROM public.book WHERE id = 1");
      both(postgres, arcade, "DELETE FROM public.author WHERE id = 1");
      sameValues(postgres, arcade, "SELECT * FROM public.author");
      sameError(postgres, arcade, "DROP INDEX missing", "42704");
      both(postgres, arcade, "DROP TABLE IF EXISTS t");
      both(postgres, arcade, "ALTER TABLE IF EXISTS t ADD COLUMN c int");
      sameValues(postgres, arcade, "SELECT * FROM public.t");

      both(postgres, arcade, "CREATE TABLE public.\"Article\" (a int)");
      sameValues(postgres, arcade, "SELECT c.oid::regclass::text AS shown FROM pg_catalog.pg_class c WHERE c.relname = 'Article'");
      both(postgres, arcade, "CREATE TABLE public.u (a int)");
      sameValues(postgres, arcade, "SELECT relname FROM pg_class WHERE relname = 'u'");
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  @Test
  void namesInStringsAnswerAsPostgreSQL() throws Exception {
    try (final GenericContainer<?> container = startPostgres();
        final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      both(postgres, arcade, "CREATE TABLE t (id serial, a int)");
      both(postgres, arcade, "CREATE SEQUENCE s");
      both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad')");
      both(postgres, arcade, "CREATE VIEW reg AS SELECT 't'::regclass AS c, nextval('s') AS n");
      both(postgres, arcade, "SET search_path TO ''");
      for (final String statement : List.of("SELECT nextval('s')", "SELECT setval('s', 5)", "SELECT currval('s')",
          "SELECT pg_get_serial_sequence('t', 'id')", "SELECT 't'::regclass"))
        sameError(postgres, arcade, statement, "42P01");
      sameError(postgres, arcade, "SELECT 'sad'::mood", "42704");
      sameValues(postgres, arcade, "SELECT to_regclass('t') IS NULL, to_regclass('public.t') IS NULL");
      sameValues(postgres, arcade, "SELECT pg_get_serial_sequence('public.t', 'id'), nextval('public.s')");
      sameValues(postgres, arcade, "SELECT c::text, n FROM public.reg");
      sameError(postgres, arcade, "CREATE VIEW public.late AS SELECT nextval('s') AS n", "42P01");
      sameError(postgres, arcade, "SELECT n FROM public.late", "42P01");
      // the catalog queries that the wire protocol answers itself read the path too
      sameError(postgres, arcade,
          "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid = 't'::regclass AND attnum > 0", "42P01");
      sameValues(postgres, arcade,
          "SELECT c.oid::regclass::text AS shown, to_regclass('t') IS NULL AS missing FROM pg_catalog.pg_class c WHERE c.relname = 't'");
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  /** A statement with the marker on a connection of sql, whose SHOW search_path answers the database name. */
  @Test
  void aMarkedStatementOfASqlConnectionReadsThePath() throws Exception {
    try (final Connection postgresql = arcade("");
        final Connection sql = DriverManager.getConnection(getServerPostgresJdbcUrl(), "root", DEFAULT_PASSWORD_FOR_TESTS)) {
      run(postgresql, "CREATE TABLE t (a int)");
      run(postgresql, "INSERT INTO t VALUES (1)");
      run(sql, "SET search_path TO ''");
      assertThat(state(sql, "{postgresql}DELETE FROM t")).isEqualTo("42P01");
      assertThat(answer(sql, "{postgresql}SELECT current_setting('search_path')", false)).contains("\"\"");
      assertThat(answer(postgresql, "SELECT count(*) FROM t", false)).contains("1|");
      run(sql, "RESET search_path");
      run(sql, "{postgresql}DELETE FROM t");
    }
  }

  /** The server keeps whether the path leaves public out: each way of changing the path has to change that too. */
  @Test
  void everyChangeOfThePathIsSeen() throws Exception {
    try (final Connection arcade = arcade("")) {
      run(arcade, "CREATE TABLE t (a int)");
      final String read = "SELECT count(*) FROM t";
      final String empty = "SET search_path TO ''";
      final List<List<String>> changes = List.of(
          List.of(empty, "RESET search_path"),
          List.of(empty, "SET search_path TO public"),
          List.of(empty, "RESET ALL"),
          List.of(empty, "DISCARD ALL"),
          List.of("SELECT set_config('search_path', '', false)", "SELECT set_config('search_path', 'public', false)"),
          List.of("BEGIN", "SET LOCAL search_path TO ''", "COMMIT"),
          List.of("BEGIN", "SELECT set_config('search_path', '', true)", "ROLLBACK"),
          List.of("BEGIN", empty, "ROLLBACK"));
      for (final List<String> change : changes) {
        final int last = change.size() - 1;
        assertThat(state(arcade, read)).as("before %s", change).isEqualTo("00000");
        for (final String statement : change.subList(0, last))
          run(arcade, statement);
        assertThat(state(arcade, read)).as("emptied by %s", change).isEqualTo("42P01");
        run(arcade, change.get(last));
        assertThat(state(arcade, read)).as("after %s", change).isEqualTo("00000");
      }
    }
  }

  /** A file that {@code pg_dump --inserts --no-owner} of PostgreSQL 18 wrote, with its statements sent one by one. */
  @Test
  void aDumpOfPgDumpLoads() throws Exception {
    final String dump;
    try (final InputStream file = getClass().getResourceAsStream("/pg18-dump.sql")) {
      dump = new String(file.readAllBytes(), StandardCharsets.UTF_8);
    }
    try (final Connection arcade = arcade("")) {
      for (final String statement : dump.split(";\n"))
        if (!statement.isBlank())
          run(arcade, statement);
      // the path of the session stays empty, as the head of the file left it
      assertThat(answer(arcade, "SELECT * FROM public.titles ORDER BY name", false)).contains("Ann|One|", "Bo|Two|");
    }
  }
}
