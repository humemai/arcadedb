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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code setseed()} and the {@code random()} after it (fork issue #633). Every expected value and error is what PostgreSQL 18
 * (the {@code postgres:18} image) answers for the same statement: its xoroshiro128** generator, seeded through splitmix64 from
 * {@code (int64) (seed * (2^52 - 1))}.
 */
class SetSeedTest extends TestHelper {
  private static final String HALF = "0.9851677175347999,0.825301858027981,0.12974610012450416,0.16356291958601088,"
      + "0.6476186144084,0.8822771983038762,0.1404566845227775,0.15619865764623442,0.5145227426983392,0.7712969548127826";

  @AfterEach
  void noSession() {
    SessionRandom.clear();
  }

  private String answer(final String query) {
    try (final ResultSet rows = database.query("postgresql", query)) {
      final StringBuilder out = new StringBuilder();
      while (rows.hasNext()) {
        final var row = rows.next();
        if (!out.isEmpty())
          out.append('|');
        out.append(String.valueOf((Object) row.getProperty("v")));
      }
      return out.toString();
    }
  }

  private String sequence(final int count) {
    return answer("SELECT string_agg(r::text, ',') AS v FROM (SELECT random() r FROM generate_series(1, " + count + ")) s");
  }

  @Test
  void setseedGivesPostgreSQLsSequence() {
    assertThat(answer("SELECT setseed(0.5)::text AS v")).isEmpty();
    assertThat(sequence(10)).isEqualTo(HALF);
    // the same seed, the same sequence
    answer("SELECT setseed(0.5) AS v");
    assertThat(answer("SELECT random()::text AS v")).isEqualTo("0.9851677175347999");
    assertThat(answer("SELECT random()::text AS v")).isEqualTo("0.825301858027981");
  }

  @Test
  void otherSeedsAreThoseOfPostgreSQL() {
    assertThat(answer("SELECT setseed(0), random()::text || ',' || random()::text AS v")).isEqualTo("0.8702553105818676,0.426569726107606");
    assertThat(answer("SELECT setseed(1), random()::text AS v")).isEqualTo("0.3978842227698167");
    assertThat(answer("SELECT setseed(-1), random()::text AS v")).isEqualTo("0.725656831544149");
    assertThat(answer("SELECT setseed(1e-10), random()::text AS v")).isEqualTo("0.2544861634679956");
    assertThat(answer("SELECT setseed(-0.25), random()::text || ',' || random()::text AS v"))
        .isEqualTo("0.5553213340039351,0.25148985326005135");
    // an integer is read as double precision
    assertThat(answer("SELECT setseed(1::int), random()::text AS v")).isEqualTo("0.3978842227698167");
  }

  @Test
  void aVolatileCallSeedsOnceForEachRow() {
    // random() after setseed() in the same row: both rows start from the seed
    assertThat(answer("SELECT setseed(1), random()::text AS v FROM generate_series(1, 2)"))
        .isEqualTo("0.3978842227698167|0.3978842227698167");
  }

  @Test
  void setseedIsVoidAndStrict() {
    assertThat(answer("SELECT pg_typeof(setseed(0.5))::text AS v")).isEqualTo("void");
    assertThat(answer("SELECT (setseed(NULL) IS NULL)::text AS v")).isEqualTo("true");
    assertThat(answer("SELECT (setseed(0.5) IS NULL)::text AS v")).isEqualTo("false");
    // a random() is not a constant: two calls differ
    assertThat(answer("SELECT (random() = random())::text AS v")).isEqualTo("false");
  }

  @Test
  void aSeedOutOfRangeIsRefused() {
    for (final String[] each : new String[][] { { "2", "setseed parameter 2 is out of allowed range [-1,1]" },
        { "-1.5", "setseed parameter -1.5 is out of allowed range [-1,1]" },
        { "'NaN'", "setseed parameter NaN is out of allowed range [-1,1]" } })
      assertThatThrownBy(() -> answer("SELECT setseed(" + each[0] + ") AS v")).as(each[0])
          .isInstanceOf(PostgreSQLEvaluationException.class).hasMessageContaining(each[1])
          .satisfies(e -> assertThat(((PostgreSQLEvaluationException) e).getSqlState()).isEqualTo("22023"));
    assertThatThrownBy(() -> answer("SELECT setseed('x') AS v")).isInstanceOf(PostgreSQLEvaluationException.class)
        .hasMessageContaining("invalid input syntax for type double precision: \"x\"")
        .satisfies(e -> assertThat(((PostgreSQLEvaluationException) e).getSqlState()).isEqualTo("22P02"));
  }

  @Test
  void theSeedBelongsToTheSession() throws Exception {
    answer("SELECT setseed(0.5) AS v");
    final AtomicReference<String> other = new AtomicReference<>();
    final Thread thread = new Thread(() -> {
      answer("SELECT setseed(0.5) AS v");
      other.set(answer("SELECT random()::text AS v"));
    });
    thread.start();
    thread.join();
    assertThat(other.get()).isEqualTo("0.9851677175347999");
    // the other session's setseed and random did not move this one
    assertThat(answer("SELECT random()::text AS v")).isEqualTo("0.9851677175347999");
  }

  @Test
  void withoutASeedTheValuesAreInRangeAndDiffer() {
    SessionRandom.clear();
    assertThat(answer("SELECT count(*) FILTER (WHERE r < 0 OR r >= 1)::text AS v FROM (SELECT random() r FROM generate_series(1, 2000)) s"))
        .isEqualTo("0");
    assertThat(answer("SELECT count(DISTINCT r)::text AS v FROM (SELECT random() r FROM generate_series(1, 1000)) s")).isEqualTo("1000");
  }
}
