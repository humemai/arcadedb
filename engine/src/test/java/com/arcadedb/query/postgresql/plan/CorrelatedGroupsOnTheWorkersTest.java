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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.query.postgresql.plan.join.RowCounter;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The groups of a correlated subquery, computed for all keys at once, are made by the workers of a parallel scan (fork issue #805), also
 * though that work has a budget of rows. Table {@code fact} has 60,000 rows, 400 for each key. With few rows for a key in each part of
 * the scan, the workers would give up when fewer than four of them found a free thread in time.
 */
class CorrelatedGroupsOnTheWorkersTest extends TestHelper {
  private List<List<Object>> rows(final String query) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", query)) {
      while (result.hasNext()) {
        final Result row = result.next();
        final List<Object> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(row.getProperty(name));
        rows.add(values);
      }
    }
    return rows;
  }

  @Test
  void theWorkersMakeTheGroupsUnderTheBudget() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    for (final String statement : new String[] { "CREATE TABLE fact (id integer, k integer, m integer, price numeric)",
        "CREATE TABLE dim (id integer, region integer)", "CREATE TABLE few (m integer, n integer)",
        "INSERT INTO fact SELECT g, CASE WHEN g % 97 = 0 THEN NULL ELSE g % 150 END, g % 90, (g % 1000) / 100.0 FROM generate_series(0, 59999) g",
        "INSERT INTO dim SELECT CASE WHEN g % 100 = 99 THEN NULL ELSE g END, g % 5 FROM generate_series(75, 474) g",
        "INSERT INTO few SELECT g, g % 7 FROM generate_series(0, 89) g" })
      database.transaction(() -> database.command("postgresql", statement).close());
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) database).getQueryEngine("postgresql");
    for (final Object[] test : new Object[][] {//
        { "SELECT d.id, (SELECT sum(f.price) FROM fact f WHERE f.k = d.id) FROM dim d", 1 },
        { "SELECT d.id, (SELECT count(*) FROM fact f WHERE f.k = d.id AND f.m > 40) FROM dim d WHERE d.region < 3", 1 },
        { "SELECT d.id FROM dim d WHERE d.region * 20 < (SELECT 0.9 * avg(f.m) FROM fact f WHERE f.k = d.id AND f.price < 9)", 1 },
        // the pairs of rows of a join are counted one by one, on the thread of the statement
        { "SELECT d.id, (SELECT sum(w.n) FROM fact f JOIN few w ON w.m = f.m WHERE f.k = d.id) FROM dim d", 0 } }) {
      final String query = (String) test[0];
      final long grouped = engine.groupedScans();
      final List<List<Object>> rows = rows(query);
      assertThat(engine.groupedScans() - grouped).as("grouped scans of %s", query).isEqualTo((long) (int) test[1]);
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
      try {
        assertThat(rows).as(query).isNotEmpty().isEqualTo(rows(query));
      } finally {
        database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
      }
    }
  }

  @Test
  void aLimitLeavesRoomForTheRowsThatAreNotCountedYet() {
    final RowCounter counter = new RowCounter();
    counter.add(7);
    assertThat(counter.leaves(Long.MAX_VALUE - 7)).isTrue();
    counter.limit(10);
    assertThat(counter.leaves(10)).isTrue();
    assertThat(counter.leaves(11)).isFalse();
    counter.add(10);
    assertThat(counter.leaves(0)).isTrue();
    assertThat(counter.leaves(1)).isFalse();
    assertThatThrownBy(counter::add).isInstanceOf(RowCounter.OverLimit.class);
    counter.unlimited();
    assertThat(counter.leaves(1)).isTrue();
  }
}
