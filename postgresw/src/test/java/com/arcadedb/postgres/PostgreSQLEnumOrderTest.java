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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Comparison and sorting of an enum column of the {@code postgresql} language against PostgreSQL 18 (fork issue #492, stage 3):
 * every operator, {@code ORDER BY} in the order that the type declares (which is not the order of the labels as text, in the
 * type that these tests use), {@code MIN} and {@code MAX}, {@code GROUP BY}, a window, an index, and the order after
 * {@code ADD VALUE ... BEFORE} and {@code RENAME VALUE}. A statement whose rows are compared is sorted by what it says, so a
 * wrong order shows as a difference.
 */
class PostgreSQLEnumOrderTest extends PostgreSQLSideBySideTestBase {
  /** The labels in declared order are sad, ok, happy; as text they are happy, ok, sad. */
  private static void setUp(final PostgreSQLEnumOrderTest test, final Connection postgres, final Connection arcade)
      throws Exception {
    test.both(postgres, arcade, "CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    test.both(postgres, arcade, "CREATE TYPE other AS ENUM ('a', 'b')");
    test.both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, m mood, n mood, o other)");
    test.both(postgres, arcade, "INSERT INTO t VALUES (1, 'happy', 'sad', 'a'), (2, 'sad', 'sad', 'b'), (3, 'ok', 'happy', 'a'),"
        + " (4, NULL, 'ok', NULL), (5, 'happy', NULL, 'b'), (6, 'sad', 'ok', 'a'), (7, 'ok', 'ok', NULL)");
  }

  @Test
  void everyOperatorFollowsTheDeclaredOrder() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        setUp(this, postgres, arcade);
        for (final String operator : new String[] { "=", "<>", "<", "<=", ">", ">=" }) {
          sameValues(postgres, arcade, "SELECT id FROM t WHERE m " + operator + " 'ok' ORDER BY id");
          sameValues(postgres, arcade, "SELECT id FROM t WHERE 'ok' " + operator + " m ORDER BY id");
          sameValues(postgres, arcade, "SELECT id FROM t WHERE m " + operator + " 'ok'::mood ORDER BY id");
          sameValues(postgres, arcade, "SELECT id FROM t WHERE m " + operator + " n ORDER BY id");
          sameValues(postgres, arcade, "SELECT id FROM t WHERE m " + operator + " NULL ORDER BY id");
          sameValues(postgres, arcade, "SELECT id, m " + operator + " n AS r FROM t ORDER BY id");
        }
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m IN ('sad', 'happy') ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m NOT IN ('sad', 'happy') ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m BETWEEN 'sad' AND 'ok' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m NOT BETWEEN 'sad' AND 'ok' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m IS DISTINCT FROM n ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m IS NOT DISTINCT FROM n ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, greatest(m, n) AS g, least(m, n) AS l FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, coalesce(m, n) AS c FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, CASE WHEN m > n THEN m ELSE n END AS c FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, nullif(m, n) AS c FROM t ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void orderByAggregatesAndWindows() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        setUp(this, postgres, arcade);
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m, id");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m DESC, id");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m NULLS FIRST, id");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m DESC NULLS LAST, id");
        sameValues(postgres, arcade, "SELECT id FROM t ORDER BY m, n DESC, id");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY 2, 1");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m, id LIMIT 3 OFFSET 1");
        sameValues(postgres, arcade, "SELECT DISTINCT m FROM t ORDER BY m");
        sameValues(postgres, arcade, "SELECT DISTINCT ON (m) m, id FROM t ORDER BY m, id");
        sameValues(postgres, arcade, "SELECT min(m) AS lo, max(m) AS hi FROM t");
        sameValues(postgres, arcade, "SELECT max(m) AS hi FROM t WHERE m < 'happy'");
        sameValues(postgres, arcade, "SELECT min(m) AS lo FROM t WHERE id > 100");
        sameValues(postgres, arcade, "SELECT m, count(*) AS n FROM t GROUP BY m ORDER BY m");
        sameValues(postgres, arcade, "SELECT m, n, count(*) AS c FROM t GROUP BY m, n ORDER BY m, n");
        sameValues(postgres, arcade, "SELECT m, max(n) AS hi, min(n) AS lo FROM t GROUP BY m ORDER BY m");
        sameValues(postgres, arcade, "SELECT m, count(*) AS n FROM t GROUP BY m HAVING m > 'sad' ORDER BY m");
        sameValues(postgres, arcade, "SELECT id, rank() OVER (ORDER BY m) AS r, dense_rank() OVER (ORDER BY m DESC) AS d FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, row_number() OVER (PARTITION BY m ORDER BY id) AS r FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, lag(m) OVER (ORDER BY id) AS prev FROM t ORDER BY id");
        sameValues(postgres, arcade, "SELECT x.m, x.id FROM (SELECT id, m FROM t) x WHERE x.m >= 'ok' ORDER BY x.m, x.id");
        sameValues(postgres, arcade, "SELECT a.id, b.id AS b FROM t a JOIN t b ON a.m < b.m AND b.id = 1 ORDER BY a.id");
        sameValues(postgres, arcade, "SELECT id, m FROM t WHERE m = (SELECT max(m) FROM t) ORDER BY id");
        sameValues(postgres, arcade, "SELECT m FROM t WHERE id IN (1, 2) UNION SELECT m FROM t WHERE id IN (3, 4) ORDER BY m");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void noOperatorForOtherTypesAndBadLabels() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        setUp(this, postgres, arcade);
        sameError(postgres, arcade, "SELECT id FROM t WHERE m = 'angry'", "22P02");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m < 'angry'", "22P02");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m IN ('sad', 'angry')", "22P02");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m = 1", "42883");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m = 'ok'::text", "42883");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m = id::text", "42883");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m = o", "42883");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m < o", "42883");
        sameValues(postgres, arcade, "SELECT id FROM t ORDER BY m, o, id");
        // a written array of labels is read (fork issue #999), an array made from values is not: the way out is named
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m = ANY (ARRAY['sad', 'ok']::mood[]) ORDER BY id");
        refused(arcade, "SELECT array_agg(m ORDER BY m) AS a FROM t", "jsonb_agg");
        // a foreign key over an enum column is not held, a unique key is
        both(postgres, arcade, "CREATE TABLE keyed (m mood PRIMARY KEY)");
        refused(arcade, "CREATE TABLE refers (m mood REFERENCES keyed (m))", "A key over a column of type enum");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void anIndexAnswersEqualityAndTheOrderStaysTheDeclaredOne() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        setUp(this, postgres, arcade);
        both(postgres, arcade, "CREATE INDEX t_m ON t (m)");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m = 'ok' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m = 'ok'::mood ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE 'happy' = m ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m > 'ok' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m < 'ok' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m, id");
        sameValues(postgres, arcade, "SELECT min(m) AS lo, max(m) AS hi FROM t");
        sameError(postgres, arcade, "SELECT id FROM t WHERE m = 'angry'", "22P02");
        both(postgres, arcade, "CREATE TABLE u (id int PRIMARY KEY, m mood UNIQUE)");
        both(postgres, arcade, "INSERT INTO u VALUES (1, 'ok'), (2, 'sad'), (3, NULL), (4, NULL)");
        sameError(postgres, arcade, "INSERT INTO u VALUES (5, 'ok')", "23505");
        sameValues(postgres, arcade, "SELECT id FROM u WHERE m = 'sad'");
        sameValues(postgres, arcade, "SELECT id, m FROM u ORDER BY m, id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void theOrderFollowsAddValueAndRenameValue() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        setUp(this, postgres, arcade);
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'ecstatic' BEFORE 'ok'");
        both(postgres, arcade, "ALTER TYPE mood ADD VALUE 'angry' BEFORE 'sad'");
        both(postgres, arcade, "UPDATE t SET m = 'ecstatic' WHERE id IN (2, 7)");
        both(postgres, arcade, "UPDATE t SET n = 'angry' WHERE id = 3");
        sameValues(postgres, arcade, "SELECT id, m, n FROM t ORDER BY m, n, id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m > 'ecstatic' ORDER BY id");
        sameValues(postgres, arcade, "SELECT min(n) AS lo, max(m) AS hi FROM t");
        both(postgres, arcade, "ALTER TYPE mood RENAME VALUE 'ecstatic' TO 'glad'");
        sameValues(postgres, arcade, "SELECT id, m FROM t ORDER BY m, id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m = 'glad' ORDER BY id");
        sameValues(postgres, arcade, "SELECT id FROM t WHERE m BETWEEN 'sad' AND 'glad' ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
