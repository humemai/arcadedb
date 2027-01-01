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

import com.arcadedb.TestHelper;
import com.arcadedb.event.AfterRecordReadListener;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The rows that the conditions of a large table keep come from a sample of the table, not from a guess of a quarter. Table {@code f} has
 * 60,000 rows and refers to {@code o}, which has 30,000, and {@code s} is as {@code f} with fewer rows than a sample is worth.
 */
class JoinEstimatesTest extends TestHelper {
  private static final double GUESS = 0.25;

  @Override
  protected void beginTest() {
    for (final String statement : new String[] {
        "CREATE TABLE o (id integer PRIMARY KEY, n integer)",
        "CREATE TABLE f (id integer, o integer, n integer, c text)",
        "CREATE TABLE s (id integer, o integer, n integer, c text)",
        "INSERT INTO o SELECT g, g % 10 FROM generate_series(0, 29999) g",
        "INSERT INTO f SELECT g, g % 30000, g % 100, CASE WHEN g % 50 = 0 THEN NULL ELSE 'c' || g % 7 END FROM generate_series(0, 59999) g",
        "INSERT INTO s SELECT g, g % 30000, g % 100, 'c' || g % 7 FROM generate_series(0, 39999) g" })
      database.transaction(() -> database.command("postgresql", statement).close());
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(Arrays.deepToString(row.getPropertyNames().stream().map(name -> row.<Object>getProperty(name)).toArray()));
      }
    }
    return rows;
  }

  private JoinSource join(final String sql) {
    return (JoinSource) ((SelectPlan) new SelectPlanner(database, Parameters.NONE).planQuery(StatementParser.parse(sql))).source();
  }

  /** The share of {@code table} that the plan expects the condition to keep. */
  private double share(final String table, final double rows, final String condition) {
    return share(table, rows, condition, "o");
  }

  private double share(final String table, final double rows, final String condition, final String key) {
    final JoinSource join = join("SELECT o.n FROM o JOIN " + table + " t ON t." + key + " = o.id WHERE " + condition);
    return ((FilteredSource) (join.left() instanceof FilteredSource ? join.left() : join.right())).estimatedRows() / rows;
  }

  @Test
  void aSampleOfALargeTable() {
    final Map<String, Double> kept = Map.of("t.n = 3", 0.01, "t.n < 90", 0.9, "t.n >= 0", 1.0, "t.n < 0", 0.0, "t.c IS NULL", 0.02,
        "t.n < 50 AND t.c LIKE 'c%'", 0.49, "t.id < 30000", 0.5);
    kept.forEach((condition, expected) -> {
      assertThat(share("f", 60_000, condition)).as(condition).isCloseTo(expected, within(0.03));
      assertThat(share("s", 40_000, condition)).as("too small for a sample: " + condition).isEqualTo(GUESS);
    });
  }

  /** Beside the scan of a large table, a sample of a small one costs little. Without it, a condition that keeps one row of 25 is taken for 6. */
  @Test
  void aSampleOfASmallTableThatIsJoinedWithALargeOne() {
    database.command("postgresql", "CREATE TABLE d (id integer PRIMARY KEY, name text, code char(8))").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO d SELECT g, 'd' || g, 'c' || g FROM generate_series(0, 24) g").close());
    final String select = "SELECT count(*), min(o.id), max(d.name) FROM d, o, f WHERE d.id = o.n AND o.id = f.o AND ";
    final JoinSource large = join(select + "d.name = 'd3'");
    assertThat(large.describe()).contains("(build d, o)");
    assertThat(((FilteredSource) ((JoinSource) large.left()).left()).estimatedRows()).isEqualTo(1);
    assertThat(rows(select + "d.name = 'd3'")).containsExactly("[6000, 3, d3]");
    // a char column is sampled too
    final JoinSource padded = join(select + "d.code = 'c3'");
    assertThat(((FilteredSource) ((JoinSource) padded.left()).left()).estimatedRows()).isEqualTo(1);
    assertThat(rows(select + "d.code = 'c3'")).containsExactly("[6000, 3, d3]");
    // and padded to its declared width, as when it is read
    final JoinSource width = join(select + "octet_length(d.code) = 8");
    assertThat(((FilteredSource) ((JoinSource) width.left()).left()).estimatedRows()).isGreaterThan(20);
    // no large table, or one that is read by a lookup: a guess
    final JoinSource small = join("SELECT 1 FROM d, o WHERE d.id = o.n AND d.name = 'd3'");
    assertThat(((FilteredSource) small.left()).estimatedRows()).isEqualTo(6);
    database.command("postgresql", "CREATE INDEX f_id ON f (id)").close();
    final JoinSource lookup = join("SELECT 1 FROM d, f WHERE d.id = f.n AND d.name = 'd3' AND f.id = 3");
    assertThat(List.of(((FilteredSource) lookup.left()).estimatedRows(), ((FilteredSource) lookup.right()).estimatedRows()))
        .containsExactlyInAnyOrder(1L, 6L);
  }

  @Test
  void aGuessWhereASampleTellsNothing() {
    // the last one fails for some rows
    for (final String condition : new String[] { "t.n + random() >= 0", "t.n <> (SELECT min(id) FROM s)", "t.n IN (SELECT id FROM s)",
        "EXISTS (SELECT 1 FROM s WHERE s.id = t.n)", "10 / t.n > 2" }) {
      assertThat(share("f", 60_000, condition)).as(condition).isEqualTo(GUESS);
      // the other conditions are tested on the sample
      assertThat(share("f", 60_000, "t.n < 0 AND " + condition)).as(condition).isLessThan(0.01);
    }
  }

  @Test
  void theHashTableIsBuiltOnTheSmallerSide() {
    final String select = "SELECT count(*), sum(o.n) FROM o JOIN f ON f.o = o.id WHERE ";
    assertThat(join(select + "f.n < 2").describe()).contains("(build f)");
    assertThat(join(select + "f.n < 98").describe()).contains("(build o)");
    assertThat(rows(select + "f.n < 2")).isEqualTo(rows(select + "f.n + 0 < 2 AND random() >= 0"));
  }

  /** f is read once, and o has the share of its rows that the condition on f leaves. */
  @Test
  void aJoinOnAKeyKeepsTheShareOfTheOtherSide() {
    assertThat(join("SELECT 1 FROM f JOIN o ON f.o = o.id WHERE f.n < 10").estimatedRows()).isBetween(5_000L, 7_000L);
    assertThat(join("SELECT 1 FROM f JOIN o ON f.o = o.id WHERE o.n = 1").estimatedRows()).isEqualTo(15_000L);
    // each row of o is there twice before the last join, and gives two rows for each of its rows in s
    assertThat(join("SELECT 1 FROM o JOIN f ON f.o = o.id LEFT JOIN o p ON p.id = o.id JOIN s ON s.o = o.id").estimatedRows())
        .isEqualTo(80_000L);
    // no key: as many as the larger side
    assertThat(join("SELECT 1 FROM f JOIN s ON f.n = s.n").estimatedRows()).isEqualTo(60_000L);
  }

  @Test
  void aLookupTakesNoSample() {
    database.command("postgresql", "CREATE TABLE k (id integer PRIMARY KEY, v numeric, d jsonb)").close();
    database.transaction(() -> database.command("postgresql", "INSERT INTO k SELECT g, g, '{}' FROM generate_series(0, 59999) g").close());
    assertThat(((FilteredSource) join("SELECT 1 FROM k JOIN f ON f.id = k.id WHERE k.id = 5").left()).estimatedRows()).isEqualTo(1);
    // jsonb is compared on the thread of the statement: the other condition alone is tested
    final double share = share("k", 60_000, "t.v < 0 AND t.d = '{}'", "id");
    assertThat(share).isLessThan(0.01);
  }

  /** Each of some rows finds its partner by a lookup, but for all rows a hash table is faster. */
  @Test
  void aLimitKeepsTheLookups() {
    final String select = "SELECT f.id, o.n FROM f JOIN ONLY o ON f.o = o.id WHERE f.n < 40";
    assertThat(join(select + " LIMIT 5").strategy()).isEqualTo(JoinSource.Strategy.INDEX_NESTED_LOOP);
    assertThat(rows(select + " LIMIT 5")).hasSize(5);
    // an outer join would keep all rows of o in its hash table
    assertThat(join(select.replace("JOIN", "LEFT JOIN")).strategy()).isEqualTo(JoinSource.Strategy.INDEX_NESTED_LOOP);
  }

  @Test
  void aStatementThatIsDescribedTakesNoSample() {
    final JoinSource join = (JoinSource) ((SelectPlan) new SelectPlanner(database, Parameters.describing()).planQuery(
        StatementParser.parse("SELECT o.n FROM o JOIN f t ON t.o = o.id WHERE t.n < 0"))).source();
    assertThat(((FilteredSource) (join.left() instanceof FilteredSource ? join.left() : join.right())).estimatedRows()).isEqualTo(15_000);
  }

  @Test
  void aConditionOnTheRowAround() {
    final String count = "SELECT x.id, (SELECT count(*) FROM f JOIN o ON f.o = o.id WHERE f.n = x.id AND f.n < 50) FROM o x WHERE x.id IN (3, 70)";
    assertThat(rows(count)).containsExactlyInAnyOrder("[3, 600]", "[70, 0]");
  }

  @Test
  void aReadListenerSeesNoRowOfASample() {
    final int[] read = new int[1];
    final AfterRecordReadListener listener = record -> {
      ++read[0];
      return record;
    };
    database.getSchema().getType("f").getEvents().registerListener(listener);
    try {
      assertThat(share("f", 60_000, "t.n < 0")).isEqualTo(GUESS);
      assertThat(read[0]).isZero();
    } finally {
      database.getSchema().getType("f").getEvents().unregisterListener(listener);
    }
  }

  @Test
  void inATransactionThatWroteToTheTable() {
    database.transaction(() -> {
      assertThat(share("f", 60_000, "t.n < 0")).isLessThan(0.01);
      database.command("postgresql", "INSERT INTO f VALUES (-1, 1, -1, 'x')").close();
      assertThat(share("f", 60_001, "t.n < 0")).isCloseTo(GUESS, within(0.001));
      assertThat(rows("SELECT f.id, o.id FROM f JOIN o ON f.o = o.id WHERE f.n < 0")).containsExactly("[-1, 1]");
    });
  }
}
