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
import org.postgresql.util.PGInterval;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A parameter of type {@code interval} (fork issue #383): a Python {@code timedelta} that psycopg sends in the text or the binary
 * format, that asyncpg sends in the binary format of the type the server describes, and a {@code PGInterval} of the JDBC driver.
 * The answers are those of PostgreSQL 18.
 */
class PostgreSQLIntervalParameterTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(
      "CREATE TABLE memories (id int PRIMARY KEY, content text, created_at timestamptz, deleted_at timestamptz)",
      "INSERT INTO memories VALUES (1, 'a', '2026-03-30 12:00:00+00', NULL), (2, 'b', '2025-12-31 23:59:59.5+00',"
          + " '2026-01-01 00:00:00+00'), (3, 'c', NULL, NULL), (4, 'd', '1990-06-15 08:30:00+00', '2026-03-31 00:00:00+00')");

  private static final List<String> SPANS = List.of("7 days", "-1 hours", "1 day 00:00:01.5", "00:00:00", "-3 days 00:00:00.000001",
      "40000 days", "1 mon 2 days");

  private static final String SCRIPT = """
      import asyncio
      import datetime
      import shlex
      import sys

      import asyncpg
      import psycopg

      conninfo = sys.argv[1]
      SPANS = [datetime.timedelta(days=7), datetime.timedelta(hours=-1), datetime.timedelta(days=1, seconds=1.5),
               datetime.timedelta(0), datetime.timedelta(days=-3, microseconds=1), datetime.timedelta(days=40000)]
      READ = "SELECT id FROM memories WHERE created_at > timestamptz '2026-04-01' - {} ORDER BY id"


      def show(label, function):
          # one line per call, so that one failure does not hide the others
          try:
              print(label, repr(function()))
          except Exception as e:
              print(label, "ERROR", type(e).__name__, getattr(e, "sqlstate", None))


      # psycopg declares the parameter interval and sends a timedelta in the text format (%t) or in the binary format (%b)
      with psycopg.connect(conninfo, autocommit=True) as connection:
          for marker in ("%t", "%b"):
              for binary in (False, True):
                  with connection.cursor(binary=binary) as cursor:
                      for span in SPANS:
                          show("psycopg " + marker + " " + str(binary) + " " + str(span),
                               lambda: cursor.execute(READ.format(marker), (span,)).fetchall())
                          show("psycopg " + marker + " " + str(binary) + " value " + str(span),
                               lambda: cursor.execute("SELECT " + marker + " AS v, " + marker + "::interval AS w",
                                                      (span, span)).fetchall())
                      show("psycopg " + marker + " " + str(binary) + " now",
                           lambda: cursor.execute("SELECT count(*) FROM memories WHERE created_at > now() - " + marker,
                                                  (SPANS[5],)).fetchall())
                      show("psycopg " + marker + " " + str(binary) + " null",
                           lambda: cursor.execute(READ.format(marker + "::interval"), (None,)).fetchall())
          # the statement of the issue, as SQLAlchemy sends it with psycopg
          show("psycopg delete", lambda: connection.execute(
              "DELETE FROM memories WHERE memories.id = 2 AND memories.deleted_at < now() - %s RETURNING memories.id",
              (datetime.timedelta(days=30),)).fetchall())


      async def main():
          settings = dict(item.split("=", 1) for item in shlex.split(conninfo))
          server_settings = {"options": settings["options"]} if "options" in settings else None
          connection = await asyncpg.connect(host=settings["host"], port=int(settings["port"]), user=settings["user"],
                                             password=settings["password"], database=settings["dbname"], ssl=False,
                                             server_settings=server_settings)

          async def call(label, coroutine):
              try:
                  print(label, repr(await coroutine))
              except Exception as e:
                  print(label, "ERROR", type(e).__name__, getattr(e, "sqlstate", None))

          # asyncpg binds a parameter in the binary format of the type the server describes
          for span in SPANS:
              await call("asyncpg " + str(span), connection.fetch(READ.format("$1::interval"), span))
              await call("asyncpg value " + str(span), connection.fetch("SELECT $1::interval AS v", span))
          statement = await connection.prepare("SELECT id FROM memories WHERE created_at > now() - $1::interval ORDER BY id")
          print("asyncpg described", [p.name for p in statement.get_parameters()], [a.type.name for a in statement.get_attributes()])
          await call("asyncpg untyped", connection.fetch("SELECT id FROM memories WHERE created_at > now() - $1 ORDER BY id", SPANS[0]))
          await call("asyncpg interval column", connection.fetch(
              "SELECT id, timestamptz '2026-04-01' - created_at AS age FROM memories ORDER BY id"))
          await call("asyncpg delete", connection.fetch(
              "DELETE FROM memories WHERE memories.deleted_at < timestamptz '2026-04-01' - $1::interval RETURNING memories.id",
              datetime.timedelta(days=30)))
          await connection.close()


      asyncio.run(main())
      """;

  @Test
  void aTimedeltaIsBoundAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
      }
      // a PGInterval of the JDBC driver, in the text format and with every statement prepared on the server
      for (final String parameters : List.of("", "?prepareThreshold=-1"))
        try (final Connection postgres = postgres(server, parameters); final Connection arcade = arcade(parameters)) {
          for (final String span : SPANS)
            for (final String statement : List.of(
                "SELECT id FROM memories WHERE created_at > timestamptz '2026-04-01' - ? ORDER BY id",
                "SELECT ?::interval AS v", "SELECT id FROM memories WHERE created_at > now() - ? ORDER BY id"))
              compare(statement + " with " + span + " " + parameters, bound(postgres, statement, span),
                  bound(arcade, statement, span));
        }
      python(server, SCRIPT);
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  private static String bound(final Connection connection, final String sql, final String span) {
    try (final PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setObject(1, new PGInterval(span));
      try (final ResultSet rows = statement.executeQuery()) {
        return text(rows, true);
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + "\n";
    }
  }
}
