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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Stored generated columns over the PostgreSQL protocol (fork issue #972), side by side with PostgreSQL 18. */
class PostgreSQLGeneratedColumnWireTest extends PostgreSQLSideBySideTestBase {

  @Test
  void theSameAsPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres(); final Connection postgres = postgres(server, "");
        final Connection arcade = arcade("")) {
      for (final String statement : List.of(
          "CREATE TABLE t (id integer PRIMARY KEY, a integer, b text, price numeric(8,2),"
              + " g integer GENERATED ALWAYS AS (a * 2) STORED, l text GENERATED ALWAYS AS (lower(b)) STORED,"
              + " n integer GENERATED ALWAYS AS (nullif(a, 7)) STORED, total numeric(10,2) GENERATED ALWAYS AS (price * 3) STORED,"
              + " label text GENERATED ALWAYS AS (coalesce(b, 'x') || '!') STORED)",
          "CREATE UNIQUE INDEX t_g ON t (g)",
          "INSERT INTO t (id, a, b, price) VALUES (1, 5, 'Ab', 1.25), (2, 7, NULL, NULL)",
          "INSERT INTO t VALUES (3, 9, 'C', 2, DEFAULT, DEFAULT, DEFAULT, DEFAULT, DEFAULT)",
          "UPDATE t SET a = a + 100 WHERE id = 1",
          "INSERT INTO t (id, a) VALUES (2, 50) ON CONFLICT (id) DO UPDATE SET a = excluded.g",
          "INSERT INTO t (id, a) VALUES (4, 9) ON CONFLICT (g) DO NOTHING",
          "ALTER TABLE t ADD COLUMN h bigint GENERATED ALWAYS AS (a + id) STORED",
          "ALTER TABLE t RENAME COLUMN a TO aa",
          "UPDATE t SET aa = 11 WHERE id = 3"))
        both(postgres, arcade, statement);
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
      same(postgres, arcade, "SELECT * FROM t ORDER BY id");
      same(postgres, arcade, "SELECT column_name, column_default, is_nullable, is_generated, generation_expression, is_updatable"
          + " FROM information_schema.columns WHERE table_name = 't' ORDER BY column_name");
      // attgenerated is of the type "char" there and a varchar here, as attidentity is
      sameValues(postgres, arcade, "SELECT a.attname, a.attgenerated, a.atthasdef, pg_get_expr(d.adbin, d.adrelid) FROM pg_attribute a"
          + " LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum"
          + " WHERE a.attrelid = 't'::regclass AND a.attnum > 0 ORDER BY a.attname");

      sameError(postgres, arcade, "INSERT INTO t (id, g) VALUES (9, 1)", "428C9");
      sameError(postgres, arcade, "UPDATE t SET g = 1", "428C9");
      sameError(postgres, arcade, "INSERT INTO t (id, aa) VALUES (9, 11)", "23505");
      sameError(postgres, arcade, "ALTER TABLE t DROP COLUMN aa", "2BP01");
      sameError(postgres, arcade, "ALTER TABLE t ALTER COLUMN aa TYPE bigint", "0A000");
      sameError(postgres, arcade, "ALTER TABLE t ALTER COLUMN g SET DEFAULT 1", "42601");
      sameError(postgres, arcade, "ALTER TABLE t ALTER COLUMN g DROP DEFAULT", "42601");
      sameError(postgres, arcade, "ALTER TABLE t ALTER COLUMN aa DROP EXPRESSION", "55000");
      sameError(postgres, arcade, "CREATE TABLE e (a integer, b integer GENERATED ALWAYS AS (random()) STORED)", "42P17");
      for (final String statement : List.of("ALTER TABLE t ALTER COLUMN h DROP EXPRESSION",
          "ALTER TABLE t ALTER COLUMN label DROP EXPRESSION", "UPDATE t SET h = 1 WHERE id = 1",
          "ALTER TABLE t DROP COLUMN aa CASCADE"))
        both(postgres, arcade, statement);
      same(postgres, arcade, "SELECT * FROM t ORDER BY id");
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  /** What a driver reads of a returned generated column, and a prepared insert that leaves it out. */
  @Test
  void aPreparedInsertReturnsIt() throws Exception {
    try (final Connection connection = arcade("?prepareThreshold=1")) {
      run(connection, "CREATE TABLE t (id serial PRIMARY KEY, a integer, g integer GENERATED ALWAYS AS (a * 2) STORED)");
      try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO t (a) VALUES (?)", new String[] { "g" })) {
        for (int i = 1; i <= 3; i++) {
          insert.setInt(1, i);
          insert.executeUpdate();
          try (final ResultSet keys = insert.getGeneratedKeys()) {
            assertThat(keys.next()).isTrue();
            assertThat(keys.getInt(1)).isEqualTo(2 * i);
            final ResultSetMetaData described = keys.getMetaData();
            assertThat(described.getColumnTypeName(1)).isEqualTo("int4");
          }
        }
      }
    }
  }
}
