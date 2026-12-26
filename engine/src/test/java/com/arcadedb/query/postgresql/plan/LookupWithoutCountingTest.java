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
import com.arcadedb.engine.PageManager;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The planner counts the entries of two lookups only when it has to choose between them (fork issue #976): not when the condition has all
 * columns of a unique index, and not when both are the same lookup. What it counts is seen in the pages that a statement asks for: another
 * index of the table, which the statement has no use for, adds none.
 */
class LookupWithoutCountingTest extends TestHelper {
  private static final int ROWS = 500;

  @Test
  void anIndexThatFindsOneRowIsTakenAtOnce() {
    for (final String table : new String[] { "alone", "beside" })
      run("CREATE TABLE " + table + " (w integer NOT NULL, i integer NOT NULL, q integer, PRIMARY KEY (w, i))");
    run("CREATE INDEX ON beside (w)");
    run("CREATE INDEX ON beside (i)");
    fill();
    samePages("SELECT q FROM %s WHERE i = 7 AND w = 1", 1);
    samePages("SELECT q FROM %s WHERE w = 1 AND i = 7 AND q >= 0", 1);
  }

  @Test
  void oneLookupByTwoIndexesIsNotCompared() {
    for (final String table : new String[] { "alone", "beside" })
      run("CREATE TABLE " + table + " (w integer NOT NULL, i integer NOT NULL, q integer, PRIMARY KEY (w, i, q))");
    run("CREATE INDEX ON beside (w, i)");
    fill();
    samePages("SELECT q FROM %s WHERE w = 1 AND i > 3 AND i < 50", 46);
  }

  private void fill() {
    for (final String table : new String[] { "alone", "beside" })
      run("INSERT INTO " + table + " SELECT 1, g, g FROM generate_series(1, " + ROWS + ") g");
  }

  private void samePages(final String sql, final int rows) {
    assertThat(pages(sql.formatted("beside"), rows)).as("pages asked for by %s", sql).isEqualTo(pages(sql.formatted("alone"), rows));
  }

  /** The fewest of some runs: the pages are counted for all threads, and one in the background may ask for some. */
  private long pages(final String sql, final int rows) {
    long fewest = Long.MAX_VALUE;
    for (int run = 0; run < 10; run++) {
      final long before = PageManager.INSTANCE.getStats().cacheHits;
      try (final ResultSet result = database.command("postgresql", sql)) {
        assertThat(result.stream().count()).isEqualTo(rows);
      }
      fewest = Math.min(fewest, PageManager.INSTANCE.getStats().cacheHits - before);
    }
    return fewest;
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }
}
