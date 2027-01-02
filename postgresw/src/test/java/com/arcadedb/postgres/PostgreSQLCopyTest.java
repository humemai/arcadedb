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
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;
import org.postgresql.util.PSQLException;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static com.arcadedb.postgres.PostgresWireMessages.readUntilReadyForQuery;
import static com.arcadedb.postgres.PostgresWireMessages.sendSimpleQuery;
import static com.arcadedb.postgres.PostgresWireProtocolTestBase.readMessageOfType;
import static com.arcadedb.postgres.PostgresWireProtocolTestBase.sendPasswordMessage;
import static com.arcadedb.postgres.PostgresWireProtocolTestBase.sendStartupMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code COPY ... TO STDOUT} and {@code COPY ... FROM STDIN} of the {@code postgresql} language (fork issue #959) against PostgreSQL
 * 18: the same statements with the same data give the same bytes, rows, SQLSTATEs, and context lines, with pgjdbc's
 * {@code CopyManager}, psycopg, and psql.
 */
class PostgreSQLCopyTest extends PostgreSQLSideBySideTestBase {
  private static final String TYPES_TABLE = "CREATE TABLE every (id int PRIMARY KEY, t text, v varchar(8), c char(4), b boolean, "
      + "s smallint, l bigint, n numeric(10,3), r real, d double precision, dt date, ts timestamp, tz timestamptz, j jsonb, "
      + "ta text[], ia int[], y bytea, u uuid)";

  private static final List<String> TYPE_ROWS = List.of(
      "INSERT INTO every VALUES (1, 'plain', 'abc', 'ab', true, 1, 10000000000, 1.5, 1.5, 0.1, '2024-02-29', "
          + "'2024-02-29 12:34:56.789', '2024-02-29 12:34:56+02', '{\"b\":1,\"a\":[true,null]}', ARRAY['a','b c','d\"e'], "
          + "ARRAY[1,2], '\\x00ff10', 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11')",
      "INSERT INTO every (id, t, v) VALUES (2, E'tab\\there\\nnew\\rcr \\\\ back, comma; \"quote\" | pipe', '')",
      "INSERT INTO every (id, t) VALUES (3, E'\\\\.')",
      "INSERT INTO every (id, t, d, r, n) VALUES (4, '\\N', 'NaN', 'Infinity', -0.001)",
      "INSERT INTO every (id, t) VALUES (5, 'ünïcode 漢字')");

  private static final List<String> OUT = List.of(
      "COPY every TO STDOUT",
      "COPY public.every (id, t, v) TO stdout",
      "COPY every TO STDOUT WITH (FORMAT csv)",
      "COPY every TO STDOUT (FORMAT csv, HEADER)",
      "COPY every TO STDOUT (FORMAT text, HEADER true, DELIMITER '|', NULL 'nil')",
      "COPY every (id, t, v) TO STDOUT (FORMAT csv, DELIMITER ';', NULL 'NULL', QUOTE '''', ESCAPE '\\')",
      "COPY every (id, t, v) TO STDOUT (FORMAT csv, FORCE_QUOTE (t, v))",
      "COPY every (id, t, v) TO STDOUT (FORMAT csv, HEADER, FORCE_QUOTE *)",
      "COPY every TO STDOUT CSV HEADER",
      "COPY every (id, t) TO STDOUT DELIMITER AS ',' NULL AS 'x'",
      "COPY every (id, t) TO STDOUT WITH CSV FORCE QUOTE t",
      "COPY (SELECT id, t, l + 1 AS more FROM every WHERE id < 3 ORDER BY id DESC) TO STDOUT (FORMAT csv, HEADER)",
      "COPY (SELECT 1 AS a, 2 AS a, NULL AS c, 1.50 AS n, now() IS NULL AS f) TO STDOUT (HEADER)",
      "COPY (SELECT id FROM every WHERE false) TO STDOUT (FORMAT csv, HEADER)",
      "COPY (VALUES (1, 'a'), (2, NULL)) TO STDOUT");

  private static final String IN_TABLES = "CREATE TABLE ref (id int PRIMARY KEY, name text); "
      + "INSERT INTO ref VALUES (1, 'one'), (2, 'two'); "
      + "CREATE TABLE item (id serial PRIMARY KEY, name text NOT NULL, qty int DEFAULT 7 CHECK (qty > 0), code text UNIQUE, "
      + "ref_id int REFERENCES ref, made date); "
      + "CREATE TABLE g (id int GENERATED ALWAYS AS IDENTITY, name text); "
      + "CREATE TABLE knows (source_id int NOT NULL REFERENCES ref, target_id int NOT NULL REFERENCES ref, since int, PRIMARY KEY (source_id, target_id))";

  /** A COPY FROM STDIN and its data; each runs on a new pair of tables. */
  private record Load(String copy, String data) {
  }

  private static final List<Load> LOADS = List.of(
      new Load("COPY item (name) FROM STDIN", "a\nb\n"),
      new Load("COPY item (name, qty, code, ref_id, made) FROM STDIN", "a\t1\tx\t1\t2024-01-02\nb\t\\N\t\\N\t\\N\t\\N\n"),
      new Load("COPY item FROM STDIN", "10\ta\t1\tx\t1\t2024-01-02\n"),
      new Load("COPY public.item (name, code) FROM stdin;", "a\\tb\\nc\\\\d\t\\x41\\101\\b\\q\n\\N\\N\tz\n"),
      new Load("COPY item (name, code) FROM STDIN", "a\tx\r\nb\ty\r\n"),
      new Load("COPY item (name, code) FROM STDIN", "a\tx\nb\ty"),
      new Load("COPY item (name) FROM STDIN", "a\n\\.\nnot read\n"),
      new Load("COPY item (name) FROM STDIN", ""),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv)",
          "\"a,b\",\"q\"\"uote\"\n\"two\nlines\",\"\"\nx\"y\"z,\n\"\\.\",ü\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, HEADER)", "anything,at all\na,b\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, HEADER MATCH)", "name,code\na,b\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, HEADER MATCH)", "name,nope\na,b\n"),
      new Load("COPY item (name, code) FROM STDIN (HEADER match)", "name\na\tb\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, DELIMITER ';', NULL 'NIL', QUOTE '''', ESCAPE '\\')",
          "'it\\'s';NIL\n'NIL';b\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, FORCE_NOT_NULL (code))", "a,\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, FORCE_NULL (code))", "a,\"\"\n"),
      new Load("COPY item (name, code) FROM STDIN CSV FORCE NOT NULL code", "a,\n"),
      new Load("COPY item (name) FROM STDIN (DELIMITER ',', NULL '')", "a\n\n"),
      // an identity column, and a link table, whose ends the rows name by key
      new Load("COPY g (name) FROM STDIN", "a\nb\n"),
      new Load("COPY g FROM STDIN", "7\ta\n"),
      new Load("COPY knows FROM STDIN", "1\t2\t2024\n2\t1\t\\N\n"),
      new Load("COPY knows (source_id, target_id) FROM STDIN", "1\t2\n1\t99\n"),
      // a carriage return alone ends the lines too, and a dropped tail after the end marker
      new Load("COPY item (name, code) FROM STDIN", "a\tx\rb\ty\r"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv)", "a,x\rb,y"),
      new Load("COPY item (name) FROM STDIN", "a\rb\n"),
      // the errors: none of them leaves a row
      new Load("COPY item (name, code) FROM STDIN (DELIMITER 'n')", "anb\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, FORCE_NULL code)", "a,\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, FORCE_NOT_NULL (cdoe))", "a,\n"),
      new Load("COPY item (name, code) FROM STDIN (FORMAT csv, FORCE_NULL (qty))", "a,\n"),
      new Load("COPY item (name, qty) FROM STDIN", "a\t1\nb\tmany\n"),
      new Load("COPY item (name, qty) FROM STDIN", "a\t1\nb\t-1\n"),
      new Load("COPY item (name) FROM STDIN", "a\n\\N\n"),
      new Load("COPY item (name, code) FROM STDIN", "a\tx\nb\tx\n"),
      new Load("COPY item (name, ref_id) FROM STDIN", "a\t1\nb\t99\n"),
      new Load("COPY item (name, made) FROM STDIN", "a\t2024-13-01\n"),
      new Load("COPY item (name, code) FROM STDIN", "a\tb\nonly\n"),
      new Load("COPY item (name, code) FROM STDIN", "a\tb\textra\n"),
      new Load("COPY item (name) FROM STDIN (FORMAT csv)", "a\n\"open\n"),
      new Load("COPY item (name) FROM STDIN", "a\r\nb\n"),
      new Load("COPY item (nosuch) FROM STDIN", "a\n"),
      new Load("COPY nosuch FROM STDIN", "a\n"),
      new Load("COPY item (name, name) FROM STDIN", "a\tb\n"));

  @Test
  void copyOutWritesWhatPostgresWrites() throws Exception {
    try (final GenericContainer<?> container = startPostgres(); final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      both(postgres, arcade, TYPES_TABLE);
      for (final String insert : TYPE_ROWS)
        both(postgres, arcade, insert);
      for (final String copy : OUT)
        compare(copy, unordered(copy, out(postgres, copy)), unordered(copy, out(arcade, copy)));
      assertThat(failures).isEmpty();
    }
  }

  @Test
  void copyInKeepsAndRefusesWhatPostgresDoes() throws Exception {
    try (final GenericContainer<?> container = startPostgres(); final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      for (final Load load : LOADS) {
        for (final Connection connection : List.of(postgres, arcade)) {
          run(connection, "DROP TABLE IF EXISTS knows");
          run(connection, "DROP TABLE IF EXISTS g");
          run(connection, "DROP TABLE IF EXISTS item");
          run(connection, "DROP TABLE IF EXISTS ref");
          for (final String statement : IN_TABLES.split("; "))
            run(connection, statement);
        }
        final String what = load.copy + "  <<  " + load.data.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
        compare(what, in(postgres, load.copy, load.data), in(arcade, load.copy, load.data));
        for (final String rows : List.of("SELECT * FROM item ORDER BY id", "SELECT * FROM g ORDER BY id",
            "SELECT * FROM knows ORDER BY source_id, target_id"))
          compare(what + " : " + rows, answer(postgres, rows, false), answer(arcade, rows, false));
      }
      assertThat(failures).isEmpty();
    }
  }

  @Test
  void copyInReadsBackWhatCopyOutWrote() throws Exception {
    try (final GenericContainer<?> container = startPostgres(); final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      both(postgres, arcade, TYPES_TABLE);
      for (final String insert : TYPE_ROWS)
        both(postgres, arcade, insert);
      both(postgres, arcade, TYPES_TABLE.replace("every", "back"));
      for (final String options : List.of("", "(FORMAT csv)", "(FORMAT csv, HEADER MATCH)")) {
        final String data = out(postgres, "COPY every TO STDOUT " + options.replace("HEADER MATCH", "HEADER"));
        compare("load " + options, in(postgres, "COPY back FROM STDIN " + options, data),
            in(arcade, "COPY back FROM STDIN " + options, data));
        compare("back " + options, unordered("", out(postgres, "COPY back TO STDOUT")), unordered("", out(arcade, "COPY back TO STDOUT")));
        both(postgres, arcade, "DELETE FROM back");
      }
      assertThat(failures).isEmpty();
    }
  }

  @Test
  void aCopyIsOfTheTransactionItRunsIn() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      connection.setAutoCommit(false);
      assertThat(in(connection, "COPY t FROM STDIN", "1\n2\n")).isEqualTo("    2 rows\n");
      connection.rollback();
      assertThat(count(connection)).isZero();

      assertThat(in(connection, "COPY t FROM STDIN", "1\n")).isEqualTo("    1 rows\n");
      assertThat(in(connection, "COPY t FROM STDIN", "2\nx\n")).startsWith("    error 22P02");
      // the block failed: nothing runs in it
      assertThat(state(connection, "SELECT 1")).isEqualTo("25P02");
      connection.rollback();
      assertThat(count(connection)).isZero();

      assertThat(in(connection, "COPY t FROM STDIN", "1\n2\n3\n")).isEqualTo("    3 rows\n");
      connection.commit();
      assertThat(count(connection)).isEqualTo(3);
    }
  }

  @Test
  void aCopyThatTheClientGivesUpOrLeavesKeepsNothing() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      final byte[] rows = "1\n2\n".getBytes(StandardCharsets.UTF_8);

      final CopyIn cancelled = connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY t FROM STDIN");
      cancelled.writeToCopy(rows, 0, rows.length);
      cancelled.flushCopy();
      cancelled.cancelCopy();
      assertThat(count(connection)).isZero();

      final Connection leaving = arcade("");
      final CopyIn abandoned = leaving.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY t FROM STDIN");
      abandoned.writeToCopy(rows, 0, rows.length);
      abandoned.flushCopy();
      leaving.abort(Runnable::run);
      // the server sees the closed connection, rolls back, and frees the keys for another to write
      for (int attempt = 0; !"00000".equals(state(connection, "INSERT INTO t VALUES (1), (2)")) && attempt < 100; attempt++)
        Thread.sleep(100);
      assertThat(count(connection)).isEqualTo(2);
    }
  }

  /** The server reads the rest of a message whose first row it refuses, so the next one is found where it starts. */
  @Test
  void anErrorEarlyInALargeMessageLeavesTheConnectionInStep() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      final StringBuilder data = new StringBuilder("x\n");
      for (int i = 0; i < 100_000; i++)
        data.append(i).append('\n');
      final byte[] rows = data.toString().getBytes(StandardCharsets.UTF_8);
      final CopyIn load = connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY t FROM STDIN");
      assertThatThrownBy(() -> {
        load.writeToCopy(rows, 0, rows.length);
        load.endCopy();
      }).isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("22P02"));
      assertThat(count(connection)).isZero();
    }
  }

  @Test
  void aTypeOfSqlIsCopiedWithoutItsRecordId() throws Exception {
    try (final Connection connection = arcade("")) {
      getServerDatabase(0, getDatabaseName()).command("sql", "CREATE DOCUMENT TYPE made");
      getServerDatabase(0, getDatabaseName()).command("sql", "CREATE PROPERTY made.name STRING");
      assertThat(in(connection, "COPY made FROM STDIN", "a\n")).isEqualTo("    1 rows\n");
      assertThat(out(connection, "COPY made TO STDOUT")).isEqualTo("a\n");
    }
  }

  @Test
  void anErrorOfACopyHasNoPositionInAStatementTheClientNeverSent() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      for (final String copy : List.of("COPY (SELECT nosuch FROM t) TO STDOUT", "COPY t (nosuch) TO STDOUT", "COPY t (nosuch) FROM STDIN")) {
        try (final Statement statement = connection.createStatement()) {
          statement.execute(copy);
          throw new AssertionError("ran: " + copy);
        } catch (final PSQLException e) {
          assertThat(e.getSQLState()).as(copy).isEqualTo("42703");
          assertThat(e.getServerErrorMessage().getPosition()).as(copy).isZero();
        }
      }
    }
  }

  @Test
  void aQueryWithoutRowsIsRefusedBeforeItRuns() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      run(connection, "INSERT INTO t VALUES (1), (2)");
      for (final String query : List.of("DELETE FROM t", "UPDATE t SET id = id + 10", "DROP TABLE t"))
        assertThat(out(connection, "COPY (" + query + ") TO STDOUT")).contains("error 0A000");
      assertThat(out(connection, "COPY (SELECT id, $$it's (a$$ AS s FROM t ORDER BY id) TO STDOUT")).isEqualTo("1\tit's (a\n2\tit's (a\n");
      assertThat(out(connection, "COPY (DELETE FROM t WHERE id = 2 RETURNING id) TO STDOUT")).isEqualTo("2\n");
      assertThat(count(connection)).isEqualTo(1);
    }
  }

  @Test
  void aCopyOverTheExtendedProtocolHasTheTimeoutOfItsSession() throws Exception {
    exposeThisServer();
    try (final GenericContainer<?> container = startPostgres()) {
      final StringBuilder script = new StringBuilder("CREATE TABLE s (id int PRIMARY KEY);\nSET statement_timeout = '1ms';\n"
          + "COPY s FROM STDIN \\bind \\g\n");
      for (int i = 0; i < 100_000; i++)
        script.append(i).append('\n');
      container.copyFileToContainer(Transferable.of(script.append("\\.\n").toString()), "/tmp/timeout.sql");
      final Container.ExecResult arcade = psql(container, "host.testcontainers.internal", getServerPostgresPort(), getDatabaseName(),
          "root", DEFAULT_PASSWORD_FOR_TESTS, "-qAt", "-f", "/tmp/timeout.sql");
      assertThat(arcade.getStderr()).contains("statement timeout");
    }
  }

  @Test
  void aNulInALineDoesNotBreakTheError() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id text PRIMARY KEY)");
      try {
        connection.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY t FROM STDIN",
            new ByteArrayInputStream("a\0Mother\n".getBytes(StandardCharsets.UTF_8)));
        throw new AssertionError("a NUL was stored");
      } catch (final PSQLException e) {
        assertThat(e.getSQLState()).isEqualTo("22021");
        assertThat(e.getServerErrorMessage().getMessage()).contains("0x00");
        assertThat(e.getServerErrorMessage().getWhere()).isEqualTo("COPY t, line 1: \"a\\0Mother\"");
      }
      assertThat(count(connection)).isZero();
    }
  }

  @Test
  void aMessageThatIsNotCopyDataEndsTheConnection() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
    }
    try (final Socket socket = new Socket("localhost", getServerPostgresPort())) {
      socket.setSoTimeout(30_000);
      final DataOutputStream to = new DataOutputStream(socket.getOutputStream());
      final DataInputStream from = new DataInputStream(socket.getInputStream());
      sendStartupMessage(to, "root", getDatabaseName());
      readMessageOfType(from, 'R');
      sendPasswordMessage(to, DEFAULT_PASSWORD_FOR_TESTS);
      readUntilReadyForQuery(from);
      sendSimpleQuery(to, "{postgresql} COPY t FROM STDIN");
      readMessageOfType(from, 'G');
      sendSimpleQuery(to, "SELECT 1");
      assertThat((char) from.readUnsignedByte()).isEqualTo('E');
      assertThat(new String(from.readNBytes(from.readInt() - 4), StandardCharsets.UTF_8)).contains("FATAL", "08P01");
      assertThat(from.read()).isEqualTo(-1);
    }
  }

  @Test
  void whatIsNotRunIsRefused() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      refused(connection, "COPY t TO STDOUT (FORMAT binary)", "binary format");
      refused(connection, "COPY t FROM STDIN (FORMAT binary)", "binary format");
      refused(connection, "COPY t TO '/tmp/x'", "server-side file");
      refused(connection, "COPY t FROM '/etc/passwd'", "server-side file");
      refused(connection, "COPY t TO PROGRAM 'id'", "PROGRAM");
      refused(connection, "COPY t FROM PROGRAM 'id'", "PROGRAM");
      refused(connection, "COPY t FROM STDIN WHERE id > 0", "WHERE");
      refused(connection, "COPY t FROM STDIN (ON_ERROR ignore)", "ON_ERROR");
      run(connection, "BEGIN READ ONLY");
      assertThat(in(connection, "COPY t FROM STDIN", "1\n")).startsWith("    error 25006");
      run(connection, "ROLLBACK");
      assertThat(failures).isEmpty();
    }
  }

  /** The children load ahead of their parents, in one block, into a key that is checked at its commit. */
  @Test
  void rowsLoadAheadOfTheRowsADeferredKeyRefersTo() throws Exception {
    try (final GenericContainer<?> container = startPostgres(); final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      both(postgres, arcade, "CREATE TABLE parent (id int PRIMARY KEY)");
      both(postgres, arcade, "CREATE TABLE child (id int PRIMARY KEY, parent_id int REFERENCES parent DEFERRABLE INITIALLY DEFERRED, "
          + "elder int REFERENCES child DEFERRABLE INITIALLY DEFERRED)");
      for (final String parents : List.of("7\n8\n", "7\n")) {
        for (final Connection connection : List.of(postgres, arcade))
          connection.setAutoCommit(false);
        compare("children", in(postgres, "COPY child FROM STDIN", "1\t7\t2\n2\t8\t\\N\n"),
            in(arcade, "COPY child FROM STDIN", "1\t7\t2\n2\t8\t\\N\n"));
        compare("parents " + parents, in(postgres, "COPY parent FROM STDIN", parents), in(arcade, "COPY parent FROM STDIN", parents));
        // with a parent missing the commit is refused, and keeps nothing of the block
        compare("commit " + parents, committed(postgres), committed(arcade));
        for (final Connection connection : List.of(postgres, arcade))
          connection.setAutoCommit(true);
        same(postgres, arcade, "SELECT id, parent_id, elder FROM child ORDER BY id");
        same(postgres, arcade, "SELECT id FROM parent ORDER BY id");
        both(postgres, arcade, "DELETE FROM child");
        both(postgres, arcade, "DELETE FROM parent");
      }
      // outside a block the COPY is its own transaction, checked at its end
      compare("alone", in(postgres, "COPY child FROM STDIN", "1\t7\t\\N\n"), in(arcade, "COPY child FROM STDIN", "1\t7\t\\N\n"));
      same(postgres, arcade, "SELECT count(*) FROM child");
      assertThat(failures).isEmpty();
    }
  }

  private static String committed(final Connection connection) {
    try {
      connection.commit();
      return "committed";
    } catch (final SQLException e) {
      return "error " + e.getSQLState();
    }
  }

  /** psql, with {@code \copy}, COPY data in a script, the extended protocol, pg_dump's own file, and psycopg. */
  @Test
  void psqlAndPsycopgLoadAndRead() throws Exception {
    exposeThisServer();
    try (final GenericContainer<?> container = startPostgres()) {
      container.copyFileToContainer(Transferable.of("""
          CREATE TABLE p (id int PRIMARY KEY, name text);
          COPY p (id, name) FROM stdin;
          1\tone
          2\t\\N
          \\.
          \\copy p FROM stdin WITH (FORMAT csv)
          3,"th,ree"
          \\.
          COPY p FROM STDIN \\bind \\g
          4\tfour
          \\.
          COPY p FROM STDIN \\bind \\g
          5\tfive
          x\tbad
          \\.
          SELECT count(*) FROM p;
          \\copy (SELECT * FROM p ORDER BY id) TO stdout WITH (FORMAT csv, HEADER)
          COPY (SELECT id FROM p ORDER BY id) TO stdout \\bind \\g
          """), "/tmp/copy.sql");
      final Container.ExecResult postgres = psql(container, "localhost", 5432, "sidebyside", "postgres", "sidebyside",
          "-qAt", "-f", "/tmp/copy.sql");
      final Container.ExecResult arcade = psql(container, "host.testcontainers.internal", getServerPostgresPort(), getDatabaseName(),
          "root", DEFAULT_PASSWORD_FOR_TESTS, "-qAt", "-f", "/tmp/copy.sql");
      // PostgreSQL adds the column to the context of a value it cannot read, this server the text of the line
      assertThat((arcade.getStdout() + arcade.getStderr()).replaceAll("(line \\d+).*", "$1"))
          .isEqualTo((postgres.getStdout() + postgres.getStderr()).replaceAll("(line \\d+).*", "$1"));
      python(container, """
          import sys
          import psycopg

          with psycopg.connect(sys.argv[1]) as conn:
              conn.execute("DROP TABLE IF EXISTS c")
              conn.execute("CREATE TABLE c (id int PRIMARY KEY, name text, n numeric, tags text[])")
              with conn.cursor().copy("COPY c FROM STDIN") as copy:
                  copy.write_row((1, "a\\tb", None, ["x", "y z"]))
                  copy.write_row((2, None, 1.5, []))
              with conn.cursor().copy("COPY c (id, name) FROM STDIN (FORMAT csv)") as copy:
                  copy.write("3,c\\n")
              with conn.cursor().copy("COPY (SELECT * FROM c ORDER BY id) TO STDOUT") as copy:
                  for data in copy:
                      print(bytes(data))
              try:
                  with conn.cursor().copy("COPY c (id) FROM STDIN") as copy:
                      copy.write_row((9,))
                      raise RuntimeError("the client gives up")
              except Exception as e:
                  print(type(e).__name__)
              conn.rollback()
              print(conn.execute("SELECT to_regclass('c') IS NULL").fetchone())
          """);
    }
  }

  /** The file that pg_dump writes of a small schema: psql runs every statement of it, its COPY ... FROM stdin included. */
  @Test
  void psqlLoadsAPgDumpFile() throws Exception {
    exposeThisServer();
    try (final GenericContainer<?> container = startPostgres(); final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      for (final String statement : List.of("CREATE TYPE mood AS ENUM ('sad', 'happy')",
          "CREATE TABLE author (id serial PRIMARY KEY, name text NOT NULL, m mood)",
          "CREATE TABLE book (id int GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, author_id int REFERENCES author, "
              + "title varchar(40), price numeric(6,2) DEFAULT 1, added timestamptz DEFAULT now())",
          "CREATE INDEX book_title ON book (title)", "CREATE VIEW titles AS SELECT title FROM book",
          "INSERT INTO author (name, m) VALUES ('x', 'sad'), (E'y\\ty', NULL)",
          "INSERT INTO book (author_id, title) VALUES (1, 'one'), (2, NULL)"))
        run(postgres, statement);
      final Container.ExecResult dump = container.execInContainer("sh", "-c",
          "PGPASSWORD=sidebyside pg_dump -h localhost -U postgres --no-owner -f /tmp/dump.sql sidebyside");
      assertThat(dump.getStderr()).isEmpty();
      final Container.ExecResult load = psql(container, "host.testcontainers.internal", getServerPostgresPort(), getDatabaseName(),
          "root", DEFAULT_PASSWORD_FOR_TESTS, "-q", "-v", "ON_ERROR_STOP=1", "-f", "/tmp/dump.sql");
      assertThat(load.getStderr()).isEmpty();
      same(postgres, arcade, "SELECT id, name, m::text FROM author ORDER BY id");
      same(postgres, arcade, "SELECT * FROM book ORDER BY id");
      same(postgres, arcade, "INSERT INTO author (name) VALUES ('z') RETURNING id");
      for (final String copy : List.of("COPY nosuch TO STDOUT", "COPY book (nosuch) TO STDOUT"))
        compare(copy, out(postgres, copy).replaceAll("(error \\w+).*(\\n.*)*", "$1"),
            out(arcade, copy).replaceAll("(error \\w+).*(\\n.*)*", "$1"));
      // a view: PostgreSQL copies neither way (42809); here it is read as its query, and refused as INSERT refuses it
      assertThat(out(arcade, "COPY titles TO STDOUT").lines()).containsExactlyInAnyOrder("one", "\\N");
      assertThat(in(arcade, "COPY titles FROM STDIN", "t\n")).startsWith("    error 55000");
      assertThat(failures).isEmpty();
    }
  }

  /** Before a container starts, for psql in it to reach this server; without Docker the test is left out here. */
  private void exposeThisServer() {
    requireDocker();
    Testcontainers.exposeHostPorts(getServerPostgresPort());
  }

  private static Container.ExecResult psql(final GenericContainer<?> container, final String host, final int port,
      final String database, final String user, final String password, final String... arguments) throws Exception {
    final StringBuilder command = new StringBuilder("PGPASSWORD=" + password + " PGSSLMODE=disable ");
    if (!host.equals("localhost"))
      command.append("PGOPTIONS='-c arcadedb.language=postgresql' ");
    command.append("psql -X -h ").append(host).append(" -p ").append(port).append(" -U ").append(user).append(" -d ").append(database);
    for (final String argument : arguments)
      command.append(' ').append(argument);
    return container.execInContainer("sh", "-c", command.toString());
  }

  /** The lines of a COPY TO, sorted when no ORDER BY says in which order PostgreSQL and ArcadeDB give the rows. */
  private static String unordered(final String copy, final String data) {
    return copy.contains("ORDER BY") ? data : String.join("\n", data.lines().sorted().toList()) + "\n";
  }

  private static long count(final Connection connection) throws SQLException {
    try (final Statement run = connection.createStatement(); final var rows = run.executeQuery("SELECT count(*) FROM t")) {
      rows.next();
      return rows.getLong(1);
    }
  }

  private static String out(final Connection connection, final String copy) {
    try {
      final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      connection.unwrap(PGConnection.class).getCopyAPI().copyOut(copy, bytes);
      return bytes.toString(StandardCharsets.UTF_8);
    } catch (final SQLException | IOException e) {
      return "    error " + (e instanceof SQLException sql ? sql.getSQLState() : "") + " " + e.getMessage() + "\n";
    }
  }

  /** The number of rows a COPY FROM STDIN wrote, or its SQLSTATE, message, and context. */
  private static String in(final Connection connection, final String copy, final String data) {
    try {
      return "    " + connection.unwrap(PGConnection.class).getCopyAPI()
          .copyIn(copy, new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8))) + " rows\n";
    } catch (final PSQLException e) {
      final String where = e.getServerErrorMessage() == null ? null : e.getServerErrorMessage().getWhere();
      // the line, which both give; PostgreSQL adds the column or the text of the line to it. It checks a foreign key at the end
      // of the statement, with no line to name; this server checks it at the row
      if ("23503".equals(e.getSQLState()))
        return "    error 23503\n";
      return "    error " + e.getSQLState() + (where == null ? "" : " " + where.replaceAll("(line \\d+).*", "$1").replace("public.", ""))
          + "\n";
    } catch (final SQLException | IOException e) {
      return "    error " + e.getMessage() + "\n";
    }
  }
}
