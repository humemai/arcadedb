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
package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code random()} (fork issue #475): a {@code double precision} with {@code 0 <= x < 1}, a new value for each row and each call,
 * never folded to a constant. The differential job holds the statements that PostgreSQL 18 answers the same way.
 */
class RandomFunctionTest extends TestHelper {
  private void fill() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, v int)");
    database.command("postgresql", "INSERT INTO t VALUES (1, 1), (2, 2), (3, 3), (4, 4), (5, 5), (6, 6), (7, 7), (8, 8)");
  }

  @Test
  void randomIsInTheUnitIntervalAndDiffersForEachRow() {
    fill();
    final Set<Double> values = new HashSet<>();
    try (final ResultSet rows = database.query("postgresql", "SELECT random() AS r FROM t")) {
      while (rows.hasNext()) {
        final double r = ((Number) rows.next().getProperty("r")).doubleValue();
        assertThat(r).isGreaterThanOrEqualTo(0.0).isLessThan(1.0);
        values.add(r);
      }
    }
    assertThat(values).hasSize(8);
  }

  @Test
  void orderByRandomLimitOnePicksDifferentRows() {
    fill();
    final Set<Object> picked = new HashSet<>();
    for (int run = 0; run < 100; run++)
      try (final ResultSet rows = database.query("postgresql", "SELECT id FROM t ORDER BY random() LIMIT 1")) {
        picked.add(rows.next().getProperty("id"));
      }
    assertThat(picked.size()).isGreaterThan(3);
  }

  @Test
  void randomInAFilterIsNotFolded() {
    fill();
    int kept = 0;
    for (int run = 0; run < 50; run++)
      try (final ResultSet rows = database.query("postgresql", "SELECT count(*) AS n FROM t WHERE random() < 0.5")) {
        kept += ((Number) rows.next().getProperty("n")).intValue();
      }
    // 400 rows read, each kept with probability 1/2: a constant would keep 0 or 400
    assertThat(kept).isBetween(120, 280);
  }
}
