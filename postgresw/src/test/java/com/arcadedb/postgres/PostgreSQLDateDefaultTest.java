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

import com.arcadedb.database.Database;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Constant {@code DEFAULT}s of {@code date}, {@code timestamp}, {@code timestamptz}, and {@code uuid} columns of the
 * {@code postgresql} language against PostgreSQL 18 (fork issue #412): what a row takes in {@code INSERT}, {@code UPDATE}, and
 * {@code ALTER TABLE}, what the catalog shows, the errors, and what a record of another language takes. Both sessions are in UTC.
 */
class PostgreSQLDateDefaultTest extends PostgreSQLSideBySideTestBase {
  private static final String TABLE = "CREATE TABLE t (id int PRIMARY KEY, d date DEFAULT '2026-01-01',"
      + " e date NOT NULL DEFAULT DATE '1999-12-31', f date DEFAULT '1960-02-29'::date,"
      + " ts timestamp DEFAULT '2026-01-01 12:34:56.789', t0 timestamp DEFAULT '2026-02-03'::timestamp,"
      + " tz timestamptz DEFAULT '2026-01-01 12:00:00+02', tz2 timestamptz NOT NULL DEFAULT '2026-06-30 23:59:59.123456+00',"
      + " u uuid DEFAULT 'A3BB189E-8BF9-3888-9912-ACE4E6543002')";

  private static final String COLUMNS = "SELECT column_name, column_default, is_nullable, data_type FROM information_schema.columns"
      + " WHERE table_name = 't' ORDER BY ordinal_position";

  @Test
  void constantDefaultsOfDatesTimesAndUuidsAnswerAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, TABLE);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        sameValues(postgres, arcade, COLUMNS);

        for (final String write : List.of("INSERT INTO t (id) VALUES (1), (2)", "INSERT INTO t (id, d, tz) VALUES (3, DEFAULT, NULL)",
            "UPDATE t SET d = '2000-01-01', ts = '2000-01-01 00:00:00' WHERE id = 2", "UPDATE t SET d = DEFAULT, ts = DEFAULT WHERE id = 2",
            "ALTER TABLE t ALTER COLUMN d SET DEFAULT '2030-12-31'", "INSERT INTO t (id) VALUES (4)"))
          both(postgres, arcade, write);
        sameValues(postgres, arcade, "SELECT * FROM t ORDER BY id");
        sameValues(postgres, arcade, "INSERT INTO t (id) VALUES (5) RETURNING *");
        sameValues(postgres, arcade, "SELECT count(*) FROM t WHERE e = '1999-12-31' AND tz2 = '2026-06-30 23:59:59.123456+00'");

        // a record that another language creates takes the defaults too
        final Database database = getServerDatabase(0, getDatabaseName());
        database.transaction(() -> database.command("sql", "INSERT INTO t SET id = 100"));
        database.transaction(() -> database.command("opencypher", "CREATE (:t {id: 101})"));
        run(postgres, "INSERT INTO t (id) VALUES (100), (101)");
        sameValues(postgres, arcade, "SELECT * FROM t WHERE id >= 100 ORDER BY id");

        // ADD COLUMN writes the default into each row there
        both(postgres, arcade, "ALTER TABLE t ADD COLUMN a date DEFAULT '2000-02-29', ADD COLUMN b timestamptz DEFAULT"
            + " '2001-01-01 00:00:00+05', ADD COLUMN c timestamp NOT NULL DEFAULT '1970-01-01 00:00:00.000001',"
            + " ADD COLUMN v uuid DEFAULT '00000000-0000-0000-0000-000000000001'");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
        sameValues(postgres, arcade, "SELECT id, a, b, c, v FROM t ORDER BY id");
        sameValues(postgres, arcade, COLUMNS);

        sameError(postgres, arcade, "CREATE TABLE e (d date DEFAULT 'x')", "22007");
        sameError(postgres, arcade, "CREATE TABLE e (d date DEFAULT '2026-02-30')", "22008");
        sameError(postgres, arcade, "CREATE TABLE e (ts timestamp DEFAULT 'nope')", "22007");
        sameError(postgres, arcade, "CREATE TABLE e (tz timestamptz DEFAULT '2026-13-01 00:00:00+00')", "22008");
        sameError(postgres, arcade, "CREATE TABLE e (d date DEFAULT 5)", "42804");
        sameError(postgres, arcade, "CREATE TABLE e (ts timestamp DEFAULT true)", "42804");
        sameError(postgres, arcade, "CREATE TABLE e (u uuid DEFAULT 'x')", "22P02");
        sameValues(postgres, arcade, "SELECT count(*) FROM information_schema.tables WHERE table_name = 'e'");

        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
