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
import org.testcontainers.containers.GenericContainer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code COPY ... TO STDOUT} of the {@code postgresql} language (fork issue #959) against PostgreSQL
 * 18: the same statements give the same bytes, read with pgjdbc's {@code CopyManager}.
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
  void whatIsNotRunIsRefused() throws Exception {
    try (final Connection connection = arcade("")) {
      run(connection, "CREATE TABLE t (id int PRIMARY KEY)");
      refused(connection, "COPY t TO STDOUT (FORMAT binary)", "binary format");
      refused(connection, "COPY t TO '/tmp/x'", "server-side file");
      refused(connection, "COPY t TO PROGRAM 'id'", "PROGRAM");
      assertThat(failures).isEmpty();
    }
  }

  /** The lines of a COPY TO, sorted when no ORDER BY says in which order PostgreSQL and ArcadeDB give the rows. */
  private static String unordered(final String copy, final String data) {
    return copy.contains("ORDER BY") ? data : String.join("\n", data.lines().sorted().toList()) + "\n";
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
}
