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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.Answers;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The functions that say how many bytes a relation takes, and {@code pg_size_pretty} (fork issue #852). */
class RelationSizeTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE notes (id int PRIMARY KEY, body text)").close();
    database.command("postgresql", "CREATE INDEX notes_body_idx ON notes (body)").close();
  }

  @Test
  void aSizeIsThatOfThePagesAndGrowsWithTheRows() {
    final long before = size("pg_relation_size('notes')");
    database.command("postgresql", "INSERT INTO notes SELECT n, repeat('x', 500) || n FROM generate_series(1, 5000) AS n").close();
    final long rows = size("pg_relation_size('notes')");
    assertThat(rows).isGreaterThan(before).isGreaterThan(5000 * 500L);
    assertThat(size("pg_table_size('public.notes'::regclass)")).isEqualTo(rows);
    final long indexes = size("pg_indexes_size('notes')");
    assertThat(indexes).isPositive();
    assertThat(size("pg_total_relation_size('notes')")).isEqualTo(rows + indexes);
    assertThat(size("pg_relation_size('notes_body_idx')")).isPositive().isLessThan(indexes);
    assertThat(size("pg_relation_size('public.' || 'notes')")).isEqualTo(rows);
    assertThat(size("pg_relation_size(quote_ident('notes'))")).isEqualTo(rows);
    database.command("postgresql", "CREATE VIEW short AS SELECT id FROM notes").close();
    assertThat(size("pg_total_relation_size('short')")).isZero();
    assertThat(size("pg_relation_size('notes', 'main')")).isEqualTo(rows);
    assertThat(size("pg_relation_size('notes', 'fsm')")).isZero();
    assertThat(size("pg_database_size(current_database())")).isGreaterThanOrEqualTo(rows + indexes);
    assertThat(Answers.rows(database, "SELECT pg_size_pretty(pg_total_relation_size('notes'))").getFirst()).matches("[0-9]+ (kB|MB)");
  }

  /** The values of PostgreSQL 18. */
  @Test
  void aSizeAsAText() {
    final String[][] values = { { "0", "0 bytes" }, { "10239", "10239 bytes" }, { "10240", "10 kB" }, { "10751", "10 kB" },
        { "10752", "11 kB" }, { "(-10752)", "-11 kB" }, { "10485247", "10239 kB" }, { "10485248", "10 MB" }, { "1234567890", "1177 MB" },
        { "12345678901234", "11 TB" }, { "9223372036854775807", "8192 PB" }, { "12.5", "12.5 bytes" } };
    for (final String[] value : values)
      assertThat(Answers.rows(database, "SELECT pg_size_pretty(" + value[0] + (value[0].contains(".") ? ")" : "::bigint)"))).as(value[0]).containsExactly(value[1]);
    assertThat(Answers.rows(database, "SELECT pg_size_pretty(NULL::bigint)")).containsExactly("null");
  }

  @Test
  void theErrorsOfPostgreSQL() {
    Answers.assertRefused(database, "SELECT pg_total_relation_size('nope')", "42P01", "relation \"nope\" does not exist");
    Answers.assertRefused(database, "SELECT pg_relation_size(true)", "42883", "pg_relation_size(boolean)");
    Answers.assertRefused(database, "SELECT pg_relation_size('notes', 'x')", "22023", "invalid fork name");
    Answers.assertRefused(database, "SELECT pg_database_size('nope')", "3D000", "database \"nope\" does not exist");
    Answers.assertRefused(database, "SELECT pg_size_pretty('5')", "42725", "function pg_size_pretty(unknown) is not unique");
    Answers.assertRefused(database, "SELECT pg_size_pretty(5)", "42725", "function pg_size_pretty(integer) is not unique");
  }

  private long size(final String call) {
    return Long.parseLong(Answers.rows(database, "SELECT " + call).getFirst());
  }
}
