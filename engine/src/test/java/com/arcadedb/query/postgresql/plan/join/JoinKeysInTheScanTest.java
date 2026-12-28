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
import com.arcadedb.query.postgresql.eval.PgType;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.JoinKeys;
import com.arcadedb.query.postgresql.plan.RelationSource;
import com.arcadedb.query.postgresql.plan.SelectPlan;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.postgresql.plan.TableSource;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The scan of one side of a join drops the rows whose key is not in the hash table of the other side (fork issue #773). Table {@code f}
 * has 12,000 rows, which are read in parallel. A key that is computed, as {@code f.a + 0}, stays with the join, which gives the answer
 * to compare with.
 */
class JoinKeysInTheScanTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN_PAGES_PER_UNIT, 1);
    for (final String statement : new String[] {
        "CREATE TABLE f (id integer, a integer, b bigint, c text, d date, e numeric, g double precision)",
        "CREATE TABLE p (id integer, a integer, b integer, c text, d date, e numeric, g double precision)",
        "CREATE TABLE q (id bigint, name text)",
        "INSERT INTO f SELECT g, nullif(g % 500, 7), g % 300, 'c' || g % 400, date '2024-01-01' + g % 350, (g % 250) / 10.0, "
            + "(g % 240) / 4.0 FROM generate_series(0, 11999) g",
        // some keys twice, some without a row in f, some NULL
        "INSERT INTO p SELECT g, nullif(g % 30, 5) * 20, g % 30 * 11, 'c' || g * 9, date '2024-01-01' + g * 10, g * 1.50, "
            + "CASE WHEN g = 0 THEN '-0'::float8 ELSE g * 2.5 END FROM generate_series(0, 39) g",
        "INSERT INTO q SELECT g * 3, 'q' || g FROM generate_series(0, 19) g" })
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

  private void same(final String sql, final String reference) {
    final List<String> expected = rows(reference);
    assertThat(rows(sql)).as(sql).isNotEmpty().containsExactlyInAnyOrderElementsOf(expected);
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, false);
    try {
      assertThat(rows(sql)).as(sql).containsExactlyInAnyOrderElementsOf(expected);
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "f.a = p.a", "f.b = p.b", "f.c = p.c", "f.d = p.d", "f.e = p.e", "f.g = p.g", "f.a = p.a AND f.b = p.b",
      "f.a = p.b AND f.id % 2 = 0", "f.a = p.e", "f.b = p.g" })
  void everyKindOfJoin(final String condition) {
    // a condition that is no equality of the join is tested by a nested loop
    final String reference = condition.replace(" = p.", " - 0 = p.").replace("f.c - 0", "f.c || ''").replace("f.d - 0", "f.d + 0");
    for (final String join : new String[] { "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN" }) {
      same("SELECT f.*, p.* FROM f " + join + " p ON " + condition, "SELECT f.*, p.* FROM f " + join + " p ON " + reference);
      same("SELECT f.*, p.* FROM p " + join + " f ON " + condition, "SELECT f.*, p.* FROM p " + join + " f ON " + reference);
    }
  }

  @Test
  void throughTheJoinsInBetween() {
    for (final String first : new String[] { "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN" })
      for (final String second : new String[] { "JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN" }) {
        final String rest = " SELECT f.id, p.id, q.name FROM ";
        same(rest + "(f " + first + " p ON f.a = p.a) " + second + " q ON q.id = f.b", rest + "(f " + first
            + " p ON f.a + 0 = p.a) " + second + " q ON q.id = f.b + 0");
        same(rest + "(f " + first + " p ON f.a = p.a) " + second + " q ON q.id = p.id", rest + "(f " + first
            + " p ON f.a + 0 = p.a) " + second + " q ON q.id = p.id + 0");
        same(rest + "q " + second + " (p " + first + " f ON f.a = p.a) ON q.id = f.b", rest + "q " + second
            + " (p " + first + " f ON f.a + 0 = p.a) ON q.id = f.b + 0");
      }
  }

  @Test
  void withOtherConditionsAndAbove() {
    final String select = "SELECT f.id, p.id FROM f JOIN p ON ";
    same(select + "f.a = p.a WHERE f.id < 6000 AND p.id < 20", select + "f.a + 0 = p.a WHERE f.id < 6000 AND p.id < 20");
    same(select + "f.a = p.a WHERE f.c LIKE '%0' AND f.b <> (SELECT min(id) FROM q)",
        select + "f.a + 0 = p.a WHERE f.c LIKE '%0' AND f.b <> (SELECT min(id) FROM q)");
    same(select + "f.a = p.a WHERE EXISTS (SELECT 1 FROM q WHERE q.id = f.b)",
        select + "f.a + 0 = p.a WHERE EXISTS (SELECT 1 FROM q WHERE q.id = f.b)");
    same("SELECT p.id, count(*), sum(f.b) FROM f JOIN p USING (a) GROUP BY p.id", "SELECT p.id, count(*), sum(f.b) FROM f JOIN p ON f.a + 0 = p.a GROUP BY p.id");
    assertThat(rows(select + "f.a = p.a LIMIT 5")).hasSize(5);
    // no row on one side
    assertThat(rows(select + "f.a = p.a WHERE p.id < 0")).isEmpty();
    // the same table on both sides, and a join that runs again for each row
    same("SELECT x.id, y.id FROM f x JOIN f y ON x.a = y.a WHERE y.id < 50", "SELECT x.id, y.id FROM f x JOIN f y ON x.a + 0 = y.a WHERE y.id < 50");
    same("SELECT q.id, (SELECT count(*) FROM f JOIN p ON f.a = p.a WHERE p.id > q.id) FROM q",
        "SELECT q.id, (SELECT count(*) FROM f JOIN p ON f.a + 0 = p.a WHERE p.id > q.id) FROM q");
  }

  private JoinSource join(final String sql) {
    return (JoinSource) ((SelectPlan) new SelectPlanner(database, Parameters.NONE).planQuery(StatementParser.parse(sql))).source();
  }

  /** The table that a side of a join reads, without the condition on it. */
  private static TableSource table(final RelationSource side) {
    if (side instanceof FilteredSource filtered)
      return filtered.scan() != null ? filtered.scan() : table(filtered.inner());
    return (TableSource) side;
  }

  private static int count(final Iterator<Object[]> rows) {
    int count = 0;
    for (; rows.hasNext(); rows.next())
      ++count;
    return count;
  }

  @Test
  void theScanGetsTheKeys() {
    for (final String condition : new String[] { "f.a = p.a", "f.a = p.a AND f.b = p.b", "f.a = p.a WHERE f.id < 6000", "f.c = p.c WHERE p.id < 20" }) {
      final JoinSource join = join("SELECT f.id, p.id FROM f JOIN p ON " + condition);
      count(join.open());
      assertThat(table(join.left()).testedKeys()).as(condition).hasSize(1);
    }
    // through the join in between, and none for a side whose rows all stay
    final JoinSource outer = join("SELECT f.id FROM (f LEFT JOIN p ON f.a = p.a) JOIN q ON q.id = f.b");
    count(outer.open());
    assertThat(table(((JoinSource) outer.left()).left()).testedKeys()).hasSize(1);
    final JoinSource left = join("SELECT f.id FROM f LEFT JOIN p ON f.a = p.a");
    count(left.open());
    assertThat(table(left.left()).testedKeys()).isEmpty();
  }

  /** The scan alone gives no row without a partner, and its condition is tested before the keys. */
  @Test
  void theScanDropsTheRows() {
    final JoinSource join = join("SELECT f.id, f.a, f.b FROM f JOIN p ON f.a = p.a");
    final TableSource f = (TableSource) join.left();
    final List<String> names = f.columns().stream().map(RelationSource.Field::name).toList();
    final int[] a = { names.indexOf("a") };
    final int[] b = { names.indexOf("b") };
    final PgType[] type = { PgType.INT8 };
    final JoinKeys twoOfA = new JoinKeys(a, type, Set.of(20L, 40L), JoinSource::normalize);
    for (final boolean parallel : new boolean[] { true, false }) {
      database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, parallel);
      assertThat(count(f.open(List.of(twoOfA)))).isEqualTo(48);
      assertThat(count(f.open(List.of(twoOfA, new JoinKeys(b, type, Set.of(20L), JoinSource::normalize))))).isEqualTo(8);
      // all rows but those with NULL have a partner: the keys are given up, and the join drops the rest
      final Set<Object> all = LongStream.range(0, 500).boxed().collect(Collectors.toSet());
      assertThat(count(f.open(List.of(new JoinKeys(a, type, all, JoinSource::normalize))))).isBetween(11_976, 12_000);
    }
    database.getConfiguration().setValue(GlobalConfiguration.QUERY_PARALLEL_SCAN, true);
  }

  /** What a condition changes does not depend on the partners of a row. */
  @Test
  void aConditionWithASideEffect() {
    database.transaction(() -> database.command("postgresql", "CREATE SEQUENCE s").close());
    rows("SELECT f.id FROM f JOIN p ON f.a = p.a WHERE nextval('s') + f.id > 0");
    assertThat(rows("SELECT nextval('s')")).containsExactly("[12001]");
    // the order of an outer join and one above it is fixed
    final String pairs = "f LEFT JOIN p ON f.a = p.a AND nextval('s') + f.id + p.id > 0";
    final int all = rows("SELECT f.id FROM " + pairs + " WHERE p.id IS NOT NULL").size();
    assertThat(rows("SELECT nextval('s')")).containsExactly("[" + (12002 + all) + "]");
    rows("SELECT q.id FROM (" + pairs + ") JOIN q ON q.id = f.b");
    assertThat(rows("SELECT nextval('s')")).containsExactly("[" + (12003 + 2 * all) + "]");
  }

  /** A lookup tests the condition on the table for each row of the other side. */
  @Test
  void aConditionWithASideEffectInALookup() {
    database.transaction(() -> {
      database.command("postgresql", "CREATE SEQUENCE s").close();
      database.command("postgresql", "CREATE TABLE k (id integer PRIMARY KEY, n integer)").close();
    });
    database.transaction(() -> database.command("postgresql", "INSERT INTO k SELECT g, g FROM generate_series(0, 11999) g").close());
    final String sql = "SELECT q.id FROM (p LEFT JOIN ONLY k ON p.a = k.id AND nextval('s') + k.n > 0) JOIN q ON q.id = p.id";
    final JoinSource join = join(sql);
    assertThat(((JoinSource) join.left()).strategy()).isEqualTo(JoinSource.Strategy.INDEX_NESTED_LOOP);
    assertThat(rows(sql)).hasSize(14);
    // two of the 40 rows have no key
    assertThat(rows("SELECT nextval('s')")).containsExactly("[39]");
  }

  @Test
  void theKeysTestARow() {
    final JoinKeys one = new JoinKeys(new int[] { 1 }, new PgType[] { PgType.INT8 }, Set.of(3L), JoinSource::normalize);
    assertThat(one.passes(new Object[] { 5, 3 })).isTrue();
    assertThat(one.passes(new Object[] { 3, 5 })).isFalse();
    assertThat(one.passes(new Object[] { 3, null })).isFalse();
    final JoinKeys two = new JoinKeys(new int[] { 2, 3 }, new PgType[] { PgType.INT8, PgType.TEXT }, Set.of(List.of(3L, "x")),
        JoinSource::normalize);
    assertThat(two.passes(new Object[] { 0, 0, 3, "x" })).isTrue();
    assertThat(two.passes(new Object[] { 0, 0, 3, null })).isFalse();
    // for a side of a join, whose rows have some of the columns
    assertThat(two.of(2, 2).slots()).containsExactly(0, 1);
    assertThat(two.of(0, 3)).isNull();
    assertThat(two.of(3, 2)).isNull();
  }

  /** Fork issue #880: only a value of another class, from a column that is not cast, becomes a new object. */
  @Test
  void aValueInTheFormOfItsTypeIsTheKey() {
    final Long number = 5_000_000_000L;
    assertThat(JoinSource.normalize(number, PgType.INT8)).isSameAs(number);
    final Integer small = 100_000;
    assertThat(JoinSource.normalize(small, PgType.INT4)).isSameAs(small);
    assertThat(JoinSource.normalize(small, PgType.INT8)).isEqualTo(100_000L);
    assertThat(JoinSource.normalize((short) 7, PgType.INT4)).isEqualTo(7);
    // no value of the type
    assertThat(JoinSource.normalize(4_294_967_297L, PgType.INT4)).isEqualTo(4_294_967_297L);
    assertThat(JoinSource.normalize(65_537, PgType.INT2)).isEqualTo(65_537L);
    final Double real = 0.5;
    assertThat(JoinSource.normalize(real, PgType.FLOAT8)).isSameAs(real);
    assertThat(JoinSource.normalize(0.5f, PgType.FLOAT4)).isEqualTo(0.5);
    assertThat(JoinSource.normalize(-0.0, PgType.FLOAT8)).isEqualTo(0.0);
  }

  @Test
  void keysThatDropFewRowsAreNoLongerTested() {
    final JoinKeys keys = new JoinKeys(new int[] { 0 }, new PgType[] { PgType.INT4 }, Set.of(1), JoinSource::normalize);
    for (int i = 0; i < 4096; i++)
      assertThat(keys.passes(new Object[] { i % 10 == 0 ? 2 : 1 })).isEqualTo(i % 10 != 0);
    assertThat(keys.passes(new Object[] { 2 })).isTrue();
    final JoinKeys good = new JoinKeys(new int[] { 0 }, new PgType[] { PgType.INT4 }, Set.of(1), JoinSource::normalize);
    for (int i = 0; i < 9000; i++)
      assertThat(good.passes(new Object[] { i % 2 })).isEqualTo(i % 2 == 1);
  }
}
