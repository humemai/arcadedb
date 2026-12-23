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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Two vectors, or two arrays of numbers, with the same numbers are one value for DISTINCT, GROUP BY, and set operations (fork issue #709). */
class EqualArraysTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("sql", "CREATE DOCUMENT TYPE t");
    database.command("sql", "CREATE PROPERTY t.v ARRAY_OF_FLOATS");
    database.command("sql", "CREATE PROPERTY t.i ARRAY_OF_INTEGERS");
    database.command("sql", "CREATE PROPERTY t.l ARRAY_OF_LONGS");
    database.command("sql", "CREATE PROPERTY t.s ARRAY_OF_SHORTS");
    database.command("sql", "CREATE PROPERTY t.d ARRAY_OF_DOUBLES");
    database.transaction(() -> {
      for (final int last : new int[] { 0, 0, 0, 2 })
        database.newDocument("t").set("v", new float[] { 1, last }).set("i", new int[] { 1, last }).set("l", new long[] { 1, last })
            .set("s", new short[] { 1, (short) last }).set("d", new double[] { 1, last }).save();
      database.newDocument("t").save();
    });
  }

  @ParameterizedTest
  @ValueSource(strings = { "v", "i", "l", "s", "d" })
  void equalArraysAreOneValue(final String column) {
    // [1, 0] three times, [1, 2], and NULL
    assertThat(rows("SELECT DISTINCT " + column + " FROM t")).isEqualTo(3);
    assertThat(rows("SELECT " + column + " FROM t UNION SELECT " + column + " FROM t")).isEqualTo(3);
    assertThat(rows("SELECT " + column + " FROM t INTERSECT SELECT " + column + " FROM t")).isEqualTo(3);
    assertThat(rows("SELECT " + column + " FROM t EXCEPT SELECT " + column + " FROM t")).isZero();
    assertThat(rows("SELECT " + column + " FROM t GROUP BY " + column)).isEqualTo(3);
    assertThat(number("SELECT max(n) AS n FROM (SELECT count(*) AS n FROM t GROUP BY " + column + ") g")).isEqualTo(3);
    assertThat(number("SELECT count(DISTINCT " + column + ") AS n FROM t")).isEqualTo(2);
  }

  @Test
  void zeroAndMinusZeroAreEqualInAVector() {
    database.transaction(() -> database.newDocument("t").set("v", new float[] { 1, -0.0f }).set("d", new double[] { 1, -0.0 }).save());
    assertThat(number("SELECT count(DISTINCT v) AS n FROM t")).isEqualTo(2);
    assertThat(number("SELECT count(DISTINCT d) AS n FROM t")).isEqualTo(2);
  }

  /** Embeddings have numbers between -1 and 1: their keys need different hashes, or a hash table is searched row by row. */
  @Test
  void embeddingsHaveDifferentHashes() {
    final Set<Integer> hashes = new HashSet<>();
    for (int i = 0; i < 1000; i++)
      hashes.add(SelectPlan.normalize(new float[] { i / 1000f, 0.5f }).hashCode());
    assertThat(hashes).hasSizeGreaterThan(900);
    assertThat(SelectPlan.normalize(new float[] { Float.NaN })).isEqualTo(SelectPlan.normalize(new float[] { Float.NaN }));
  }

  @Test
  void equalArraysOfBytesAreOneValue() {
    assertThat(rows("SELECT DISTINCT ARRAY['\\x01'::bytea] FROM t")).isEqualTo(1);
    assertThat(rows("SELECT ARRAY['\\x01'::bytea] UNION SELECT ARRAY['\\x01'::bytea] UNION SELECT ARRAY['\\x02'::bytea]")).isEqualTo(2);
  }

  private long number(final String sql) {
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      return ((Number) resultSet.next().getProperty("n")).longValue();
    }
  }

  private long rows(final String sql) {
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      return resultSet.stream().count();
    }
  }
}
