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
package com.arcadedb.query.postgresql.plan.join;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.eval.TemporaryFiles;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An outer join builds its hash table on the side it preserves when that is the smaller one and the other is large. Table {@code few}
 * has 3,000 rows and {@code big} 60,000, both with duplicate keys, {@code NULL} keys, and keys that the other one does not have.
 */
class OuterJoinBuildSideTest extends TestHelper {
  private static final long LARGE = 1L << 30;
  private static final long TINY  = 60_000;

  @Override
  protected void beginTest() {
    for (final String statement : new String[] { "CREATE TABLE few (id integer, k integer, n integer)",
        "CREATE TABLE big (id integer, k integer, n integer)",
        "INSERT INTO few SELECT g, CASE WHEN g % 50 = 0 THEN NULL ELSE g % 2000 END, g % 7 FROM generate_series(0, 2999) g",
        "INSERT INTO big SELECT g, CASE WHEN g % 100 = 1 THEN NULL ELSE g % 30000 + 1000 END, g % 11 FROM generate_series(0, 59999) g" })
      database.transaction(() -> database.command("postgresql", statement).close());
  }

  private String build(final String sql) {
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      return ((JoinSource) ((SelectPlan) new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files)).planQuery(
          StatementParser.parse(sql))).source()).describe().replaceAll(".*\\(build ([^)]*)\\).*", "$1");
    }
  }

  private List<String> rows(final String sql, final long cap, final boolean writes) {
    final List<String> rows = new ArrayList<>();
    try (final TemporaryFiles files = new TemporaryFiles(database)) {
      try (final ResultSet resultSet = new SelectPlanner(database, Parameters.NONE.at(Instant.now(), files), cap).planQuery(
          StatementParser.parse(sql)).execute(database)) {
        while (resultSet.hasNext()) {
          final Result row = resultSet.next();
          rows.add(Arrays.toString(row.getPropertyNames().stream().map(name -> row.<Object>getProperty(name)).toArray()));
        }
      }
      assertThat(files.written() > 0).as("wrote files: %s", sql).isEqualTo(writes);
    }
    rows.sort(null);
    return rows;
  }

  @Test
  void theAnswerIsTheOneOfAnInnerJoinAndTheRowsWithoutAPartner() {
    for (final String on : new String[] { "few.k = big.k", "few.k = big.k AND few.n < big.n", "few.k = big.k AND few.n = big.n",
        "few.k = big.k AND big.n = 3", "few.k = big.k AND few.n = 3", "few.k = big.k AND big.n < 0" }) {
      final String expected = "SELECT few.id AS f, big.id AS b, big.n AS n FROM few JOIN big ON " + on
          + " UNION ALL SELECT few.id, NULL, NULL FROM few WHERE NOT EXISTS (SELECT 1 FROM big WHERE " + on + ")";
      final List<String> rows = rows(expected, LARGE, false);
      assertThat(rows).hasSizeGreaterThanOrEqualTo(3000);
      for (final String from : new String[] { "few LEFT JOIN big", "big RIGHT JOIN few" }) {
        final String sql = "SELECT few.id AS f, big.id AS b, big.n AS n FROM " + from + " ON " + on;
        // a condition that leaves few rows of the large table makes that one the side to build, as for a small table
        assertThat(build(sql)).as(sql).isEqualTo(on.contains("AND big.n") ? "big" : "few");
        assertThat(rows(sql, LARGE, false)).as(sql).isEqualTo(rows);
        assertThat(rows(sql, TINY, !on.endsWith("big.n < 0"))).as(sql).isEqualTo(rows);
      }
    }
  }

  /** The large side is not kept in memory: the rows of the small one are, and the scan of the large one gives only those with a partner. */
  @Test
  void theLargeSideIsNotKept() {
    final String sql = "SELECT count(*), count(big.id), sum(big.n) FROM few LEFT JOIN big ON few.k = big.k";
    final long cap = 1_000_000;
    assertThat(rows(sql, cap, false)).isEqualTo(rows(sql, LARGE, false));
    // the other way round the preserved side is the large one, which is only probed
    assertThat(build("SELECT 1 FROM big LEFT JOIN few ON few.k = big.k")).isEqualTo("few");
    assertThat(build("SELECT 1 FROM few RIGHT JOIN big ON few.k = big.k")).isEqualTo("few");
  }

  /**
   * The small side is over the cap and the large one is not: that one is kept instead. All rows of the small side
   * have one key, which no split makes smaller.
   */
  @Test
  void aSmallSideOverTheCapIsNotKept() {
    database.transaction(() -> {
      database.command("postgresql", "CREATE TABLE wide (id integer, k integer, t text)").close();
      database.command("postgresql", "INSERT INTO wide SELECT g, CASE WHEN g % 10 = 0 THEN NULL ELSE 7 END, repeat('x', 20000) "
          + "FROM generate_series(0, 1499) g").close();
    });
    for (final String from : new String[] { "wide LEFT JOIN big", "big RIGHT JOIN wide" }) {
      final String sql = "SELECT count(*), count(big.id), sum(length(wide.t)) FROM " + from + " ON wide.k = big.";
      assertThat(build(sql + "id")).isEqualTo("wide");
      assertThat(rows(sql + "id", 40_000_000, true)).containsExactly("[1500, 1350, 30000000]");
      assertThat(rows(sql + "k", 40_000_000, true)).containsExactly("[1500, 0, 30000000]");
    }
  }

  /** Without files the join could not go back to the other side. */
  @Test
  void aStatementThatMayNotWriteBuildsTheSideItDoesNotPreserve() {
    final String sql = "SELECT 1 FROM few LEFT JOIN big ON few.k = big.k";
    final long limit = database.getConfiguration().getValueAsLong(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT);
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
    try {
      assertThat(build(sql)).isEqualTo("big");
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, limit);
    }
    assertThat(build(sql)).isEqualTo("few");
  }

  /** What a subquery or another join gives is not counted, and could be far more than the table on the other side. */
  @Test
  void onlyATableIsKeptForItsSize() {
    final String q = "(SELECT * FROM few OFFSET 0) q";
    assertThat(build("SELECT 1 FROM " + q + " LEFT JOIN big ON q.k = big.k")).isEqualTo("big");
    assertThat(build("SELECT 1 FROM big RIGHT JOIN " + q + " ON q.k = big.k")).isEqualTo("big");
    assertThat(build("SELECT 1 FROM few LEFT JOIN big ON few.k = big.k LEFT JOIN big b ON b.k = few.n")).isEqualTo("b");
  }

  /** A join above that tells which keys it has: the preserved side alone may leave out the rows that have none of them. */
  @Test
  void belowAnotherJoin() {
    final String above = "SELECT few.id AS f, big.id AS b, o.id AS o FROM few LEFT JOIN big ON few.k = big.k JOIN few o ON o.id = ";
    final String two = "SELECT f, b, o.id AS o FROM (SELECT few.id AS f, few.n AS n, big.id AS b FROM few LEFT JOIN big ON few.k = big.k OFFSET 0) x "
        + "JOIN few o ON o.id = ";
    assertThat(rows(above + "few.n", LARGE, false)).hasSizeGreaterThanOrEqualTo(3000).isEqualTo(rows(two + "x.n", LARGE, false));
    assertThat(rows(above + "big.id", LARGE, false)).isNotEmpty().isEqualTo(rows(two + "x.b", LARGE, false));
  }

  @Test
  void anEmptySideAndALimit() {
    assertThat(rows("SELECT few.id, big.id FROM few LEFT JOIN big ON few.k = big.k WHERE few.id < 0", LARGE, false)).isEmpty();
    assertThat(rows("SELECT few.id, big.id FROM few LEFT JOIN big ON few.k = big.k LIMIT 5", LARGE, false)).hasSize(5);
    assertThat(rows("SELECT count(*) FROM few LEFT JOIN big ON few.k = big.k AND big.id < 0", LARGE, false)).containsExactly("[3000]");
  }
}
