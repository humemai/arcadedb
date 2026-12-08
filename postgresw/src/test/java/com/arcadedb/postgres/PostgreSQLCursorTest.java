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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code DECLARE}, {@code FETCH}, {@code MOVE} and {@code CLOSE} of a cursor against PostgreSQL 18 (fork issue #392), over JDBC: each
 * scenario is a run of statements in one transaction block that is rolled back at the end, and every statement gives the same rows,
 * count, or SQLSTATE on both servers.
 */
class PostgreSQLCursorTest extends PostgreSQLSideBySideTestBase {
  private static final String DECLARE = "DECLARE c SCROLL CURSOR FOR SELECT id, 'v' || id AS label FROM nums ORDER BY id";

  /** One transaction block: its statements in order. */
  private static List<String> block(final String... statements) {
    return List.of(statements);
  }

  private static final List<List<String>> SCENARIOS = List.of(
      // the moves of a scrolling cursor, from the start to past the end and back
      block(DECLARE, "FETCH c", "FETCH 2 FROM c", "FETCH PRIOR FROM c", "FETCH FORWARD 10 FROM c", "FETCH NEXT FROM c",
          "FETCH PRIOR FROM c", "FETCH BACKWARD 2 FROM c", "FETCH BACKWARD ALL FROM c", "FETCH PRIOR FROM c", "FETCH FIRST FROM c",
          "FETCH LAST FROM c", "FETCH NEXT FROM c", "FETCH FORWARD ALL FROM c"),
      block(DECLARE, "FETCH ABSOLUTE 2 FROM c", "FETCH ABSOLUTE -1 FROM c", "FETCH ABSOLUTE -2 FROM c", "FETCH ABSOLUTE 0 FROM c",
          "FETCH NEXT FROM c", "FETCH ABSOLUTE 99 FROM c", "FETCH PRIOR FROM c", "FETCH ABSOLUTE -99 FROM c", "FETCH NEXT FROM c",
          "FETCH ABSOLUTE 3 FROM c", "FETCH ABSOLUTE 3 FROM c", "FETCH ABSOLUTE 1 FROM c"),
      block(DECLARE, "FETCH RELATIVE 2 FROM c", "FETCH RELATIVE 0 FROM c", "FETCH RELATIVE -1 FROM c", "FETCH RELATIVE 10 FROM c",
          "FETCH RELATIVE -10 FROM c", "FETCH RELATIVE 1 FROM c", "FETCH FORWARD 0 FROM c", "FETCH BACKWARD 0 FROM c"),
      block(DECLARE, "FETCH FROM c", "FETCH IN c", "FETCH c", "FETCH 0 FROM c", "FETCH -1 FROM c", "FETCH -2 IN c", "FETCH ALL c",
          "FETCH ALL FROM c", "FETCH 3 c", "FETCH BACKWARD c", "FETCH FORWARD c", "FETCH FORWARD 2 IN c"),
      block(DECLARE, "MOVE FORWARD 2 IN c", "FETCH c", "MOVE LAST IN c", "FETCH PRIOR FROM c", "MOVE ABSOLUTE 3 FROM c", "FETCH c",
          "MOVE FORWARD ALL c", "MOVE BACKWARD 2 c", "FETCH c", "MOVE FIRST c", "MOVE PRIOR c", "MOVE 0 c", "MOVE FORWARD 100 c",
          "MOVE c"),
      // a cursor over a query with a parameter-free condition, an empty result, and a join
      block("DECLARE c CURSOR FOR SELECT id FROM nums WHERE id > 2 ORDER BY id", "FETCH ALL FROM c", "FETCH ALL FROM c",
          "FETCH PRIOR FROM c", "FETCH LAST FROM c"),
      block("DECLARE c SCROLL CURSOR FOR SELECT id FROM nums WHERE id > 100", "FETCH FROM c", "FETCH PRIOR FROM c", "FETCH LAST FROM c",
          "FETCH ABSOLUTE 1 FROM c", "FETCH FORWARD ALL FROM c", "MOVE FORWARD 3 FROM c"),
      block("DECLARE c SCROLL CURSOR FOR SELECT n.id, m.label FROM nums n JOIN names m ON m.id = n.id ORDER BY n.id", "FETCH 2 FROM c",
          "FETCH PRIOR FROM c", "FETCH ALL FROM c"),
      // a cursor reads the rows of the moment it was declared
      block(DECLARE, "INSERT INTO nums VALUES (6)", "FETCH ALL FROM c", "FETCH BACKWARD ALL FROM c"),
      block("DECLARE c CURSOR FOR VALUES (1, 'a'), (2, 'b')", "FETCH ALL FROM c"),
      // a cursor that cannot scroll back
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH PRIOR FROM c"),
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH BACKWARD 1 FROM c"),
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH FIRST FROM c"),
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH ABSOLUTE 1 FROM c"),
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH ABSOLUTE 4 FROM c",
          "FETCH RELATIVE 1 FROM c", "FETCH FORWARD ALL FROM c"),
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH RELATIVE -1 FROM c"),
      block("DECLARE c NO SCROLL CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "FETCH ABSOLUTE -1 FROM c"),
      // CLOSE, and the names
      block(DECLARE, "CLOSE c", "FETCH c"),
      block(DECLARE, "CLOSE c", "CLOSE c"),
      block(DECLARE, "DECLARE d CURSOR FOR SELECT 1", "CLOSE ALL", "FETCH c"),
      block(DECLARE, "DECLARE d CURSOR FOR SELECT 1", "FETCH d", "FETCH c", "CLOSE d", "FETCH c"),
      block("FETCH nosuch"),
      block("CLOSE nosuch"),
      block("MOVE nosuch"),
      block(DECLARE, DECLARE),
      block("DECLARE \"Mixed\" CURSOR FOR SELECT 1 AS one", "FETCH FROM \"Mixed\"", "FETCH FROM mixed"),
      block("DECLARE c CURSOR FOR SELECT nosuch FROM nums"),
      block("DECLARE c CURSOR FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM c", "ROLLBACK", "FETCH c"),
      // a cursor WITH HOLD stays after the commit, one WITHOUT HOLD does not
      block("DECLARE h CURSOR WITH HOLD FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM h", "COMMIT", "FETCH 2 FROM h",
          "CLOSE h", "FETCH h"),
      block("DECLARE h CURSOR FOR SELECT id FROM nums ORDER BY id", "COMMIT", "FETCH h"),
      block("DECLARE h CURSOR WITH HOLD FOR SELECT id FROM nums ORDER BY id", "ROLLBACK", "FETCH h"),
      block("DECLARE h SCROLL CURSOR WITH HOLD FOR SELECT id FROM nums ORDER BY id", "FETCH LAST FROM h", "COMMIT", "FETCH PRIOR FROM h",
          "CLOSE ALL"));

  /** Statements outside a transaction block, with the autocommit of the driver. */
  private static final List<String> OUTSIDE = List.of("DECLARE c CURSOR FOR SELECT id FROM nums", "FETCH c",
      "DECLARE h CURSOR WITH HOLD FOR SELECT id FROM nums ORDER BY id", "FETCH 2 FROM h", "FETCH 2 FROM h", "CLOSE h", "FETCH h");

  /** The named (server-side) cursors of psycopg: {@code DECLARE ... WITHOUT HOLD}, {@code FETCH FORWARD n}, and {@code MOVE}. */
  private static final String SCRIPT = """
      import sys
      import psycopg

      with psycopg.connect(sys.argv[1]) as conn:
          conn.execute("CREATE TABLE seq (id int PRIMARY KEY, label text)")
          conn.execute("INSERT INTO seq VALUES (1, 'a'), (2, 'b'), (3, 'c'), (4, 'd'), (5, 'e')")
          conn.commit()
          with conn.cursor(name="named") as cursor:
              cursor.execute("SELECT id, label FROM seq ORDER BY id")
              print(cursor.fetchone())
              print(cursor.fetchmany(2))
              cursor.scroll(-2, mode="relative")
              print(cursor.fetchmany(2))
              cursor.scroll(0, mode="absolute")
              print(cursor.fetchall())
              print(cursor.fetchone())
          with conn.cursor(name="plain", scrollable=False) as cursor:
              cursor.execute("SELECT id FROM seq ORDER BY id")
              print(cursor.fetchmany(2))
              try:
                  cursor.scroll(-1, mode="relative")
              except psycopg.Error as e:
                  print(e.sqlstate)
          conn.rollback()
          with conn.cursor(name="held", withhold=True) as cursor:
              cursor.execute("SELECT id FROM seq ORDER BY id")
              print(cursor.fetchmany(2))
              conn.commit()
              print(cursor.fetchmany(2))
          conn.commit()
          print(conn.execute("SELECT count(*) FROM seq").fetchone())
      """;

  @Test
  void aNamedCursorOfPsycopgAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      python(container, SCRIPT);
    }
  }

  @Test
  void cursorsAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : List.of("CREATE TABLE nums (id int PRIMARY KEY)", "INSERT INTO nums VALUES (1), (2), (3), (4), (5)",
            "CREATE TABLE names (id int PRIMARY KEY, label text)", "INSERT INTO names VALUES (1, 'one'), (2, 'two'), (3, 'three')"))
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        for (final List<String> scenario : SCENARIOS) {
          postgres.setAutoCommit(false);
          arcade.setAutoCommit(false);
          for (final String statement : scenario) {
            final String expected = outcome(postgres, statement);
            final String actual = outcome(arcade, statement);
            if (!expected.equals(actual))
              failures.add(String.join(" ; ", scenario) + "\n  at: " + statement + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual);
          }
          end(postgres);
          end(arcade);
        }
        for (final String statement : OUTSIDE) {
          final String expected = outcome(postgres, statement);
          final String actual = outcome(arcade, statement);
          if (!expected.equals(actual))
            failures.add("outside a block: " + statement + "\n  PostgreSQL: " + expected + "\n  ArcadeDB:   " + actual);
        }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // a cursor that streams in binary is refused, and says what to do
        refused(arcade, "DECLARE b BINARY CURSOR WITH HOLD FOR SELECT 1", "BINARY");
      }
    }
  }

  private static void end(final Connection connection) throws SQLException {
    connection.rollback();
    connection.setAutoCommit(true);
  }

  /** The rows, the count, or the SQLSTATE of one statement. */
  private static String outcome(final Connection connection, final String sql) {
    try (final Statement statement = connection.createStatement()) {
      if (!statement.execute(sql))
        return "count " + statement.getUpdateCount();
      final List<String> rows = new ArrayList<>();
      try (final ResultSet result = statement.getResultSet()) {
        final int width = result.getMetaData().getColumnCount();
        while (result.next()) {
          final StringBuilder row = new StringBuilder();
          for (int i = 1; i <= width; i++)
            row.append(i > 1 ? "," : "").append(result.getString(i));
          rows.add(row.toString());
        }
        return "rows " + width + " " + rows;
      }
    } catch (final SQLException e) {
      try {
        if (!connection.getAutoCommit())
          connection.rollback();
      } catch (final SQLException ignored) {
        // the next statement tells
      }
      return "error " + e.getSQLState();
    }
  }
}
