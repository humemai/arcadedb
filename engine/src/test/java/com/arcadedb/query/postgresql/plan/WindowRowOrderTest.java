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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The order of the rows of a query with window functions and no {@code ORDER BY} of its own: that of the window which PostgreSQL
 * computes last, with the order of the window before it for rows that tie. SQL does not say this order, but programs read it. Each
 * expected order is what PostgreSQL 18 answers for the same rows.
 */
class WindowRowOrderTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE w (id int, a int, b int)").close();
    database.command("postgresql", "INSERT INTO w VALUES (3, 1, 2), (1, 2, 2), (2, 1, 1), (5, 2, 1), (4, 1, 3)").close();
  }

  @Test
  void oneWindowGivesItsOwnOrder() {
    assertOrder("SELECT id, row_number() OVER (ORDER BY id) FROM w", 1, 2, 3, 4, 5);
    assertOrder("SELECT id, sum(b) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM w", 1, 2, 3, 4, 5);
    assertOrder("SELECT id, rank() OVER (ORDER BY id DESC) FROM w", 5, 4, 3, 2, 1);
    // the partitions by their key, and the rows of one in the order they are read
    assertOrder("SELECT id, count(*) OVER (PARTITION BY a) FROM w", 3, 2, 4, 1, 5);
    assertOrder("SELECT id, count(*) OVER () FROM w", 3, 1, 2, 5, 4);
  }

  @Test
  void aWindowWithNoKeysDecidesNothing() {
    assertOrder("SELECT id, count(*) OVER (), row_number() OVER v FROM w WINDOW v AS (ORDER BY id)", 1, 2, 3, 4, 5);
    assertOrder("SELECT id, row_number() OVER (ORDER BY id), count(*) OVER () FROM w", 1, 2, 3, 4, 5);
  }

  @Test
  void ofSeveralWindowsTheFirstOneIsComputedLast() {
    assertOrder("SELECT id, rank() OVER (ORDER BY a), rank() OVER (ORDER BY b) FROM w", 2, 3, 4, 5, 1);
    assertOrder("SELECT id, rank() OVER (ORDER BY b), rank() OVER (ORDER BY a) FROM w", 2, 5, 3, 1, 4);
    assertOrder("SELECT id, rank() OVER (ORDER BY a), rank() OVER (ORDER BY b), rank() OVER (ORDER BY id) FROM w", 2, 3, 4, 5, 1);
    assertOrder("SELECT id, rank() OVER (ORDER BY a), rank() OVER (ORDER BY b), dense_rank() OVER (ORDER BY a) FROM w", 2, 3, 4, 5, 1);
    assertOrder("SELECT id, count(*) OVER (PARTITION BY a), row_number() OVER (ORDER BY id) FROM w", 2, 3, 4, 1, 5);
    assertOrder("SELECT id, rank() OVER (ORDER BY b), sum(b) OVER (PARTITION BY a ORDER BY id) FROM w", 2, 5, 3, 1, 4);
    // a window of the WINDOW clause comes before one that a call writes, and in the order of the clause
    assertOrder("SELECT id, rank() OVER v, rank() OVER u FROM w WINDOW u AS (ORDER BY id), v AS (ORDER BY b)", 1, 2, 3, 4, 5);
    assertOrder("SELECT id, rank() OVER (ORDER BY b), rank() OVER u FROM w WINDOW u AS (ORDER BY id)", 1, 2, 3, 4, 5);
  }

  @Test
  void windowsThatShareAKeyAreOrderedByTheRest() {
    assertOrder("SELECT id, rank() OVER (ORDER BY a), rank() OVER (ORDER BY a, b) FROM w", 2, 3, 4, 5, 1);
    assertOrder("SELECT id, rank() OVER (ORDER BY b DESC, id), rank() OVER (ORDER BY b, id) FROM w", 2, 5, 1, 3, 4);
    assertOrder("SELECT id, rank() OVER (ORDER BY b, id), rank() OVER (ORDER BY b DESC, id) FROM w", 2, 5, 1, 3, 4);
    assertOrder("SELECT id, rank() OVER (ORDER BY b NULLS FIRST, id), rank() OVER (ORDER BY b, id DESC) FROM w", 5, 2, 3, 1, 4);
    assertOrder("SELECT id, sum(b) OVER (PARTITION BY a ORDER BY id), rank() OVER (ORDER BY a, id DESC) FROM w", 2, 3, 4, 1, 5);
    assertOrder("SELECT id, count(*) OVER (PARTITION BY b, a), count(*) OVER (PARTITION BY a) FROM w", 2, 5, 3, 1, 4);
  }

  @Test
  void aPartitionKeyHasTheDirectionThatTheOrderByGivesIt() {
    assertOrder("SELECT id, count(*) OVER (PARTITION BY a ORDER BY a DESC) FROM w", 1, 5, 3, 2, 4);
    assertOrder("SELECT id, count(*) OVER (PARTITION BY b, a ORDER BY w.a DESC, id) FROM w", 5, 2, 1, 3, 4);
    assertOrder("SELECT id, count(*) OVER (PARTITION BY b ORDER BY id, b DESC) FROM w", 4, 1, 3, 2, 5);
  }

  @Test
  void aWindowOfTheClauseCountsAlsoWhenNoCallUsesIt() {
    assertOrder("SELECT id, rank() OVER (ORDER BY a), rank() OVER (ORDER BY b), rank() OVER v FROM w WINDOW v AS (ORDER BY b)",
        2, 5, 3, 1, 4);
    assertOrder("SELECT id, rank() OVER (ORDER BY a), rank() OVER (ORDER BY b) FROM w WINDOW u AS (ORDER BY b)", 2, 5, 3, 1, 4);
  }

  @Test
  void theKeysOfGroupByAreCountedFirst() {
    assertOrder("SELECT a * 10 + b, rank() OVER (ORDER BY w.a), rank() OVER (ORDER BY w.b) FROM w GROUP BY b, a", 11, 21, 12, 22, 13);
    assertOrder("SELECT a * 10 + b, rank() OVER (ORDER BY a), rank() OVER (ORDER BY b) FROM w GROUP BY b, a", 11, 21, 12, 22, 13);
  }

  @Test
  void anOrderByOfTheQueryStillDecides() {
    assertOrder("SELECT id, rank() OVER (ORDER BY id) FROM w ORDER BY b DESC, id DESC", 4, 3, 1, 5, 2);
  }

  private void assertOrder(final String sql, final int... firstColumn) {
    final List<Integer> answered = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", sql)) {
      while (rows.hasNext()) {
        final Result row = rows.next();
        answered.add(row.<Number>getProperty(row.getPropertyNames().iterator().next()).intValue());
      }
    }
    assertThat(answered.stream().mapToInt(Integer::intValue).toArray()).as(sql).containsExactly(firstColumn);
  }
}
