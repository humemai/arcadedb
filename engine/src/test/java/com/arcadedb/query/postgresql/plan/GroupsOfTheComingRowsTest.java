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
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A comparison with a correlated aggregate computes only the groups of the rows that come (fork issue #762). Table {@code item} has
 * {@value #ITEMS} rows, ten for each {@code k} from 0 to 499 with the quantities {@code k % 7 + 0 .. 9}, so that the average of a key is
 * {@code k % 7 + 4.5}. No key has an index, so each run for a key would be a scan.
 */
class GroupsOfTheComingRowsTest extends TestHelper {
  private static final int ITEMS = 5_000;

  @Override
  protected void beginTest() {
    for (final String statement : new String[] {
        "CREATE TABLE part (id integer, n integer, name text, day date, x integer)",
        "CREATE TABLE item (k integer, s integer, qty integer, name text, day date, z integer, num numeric)",
        "INSERT INTO item SELECT g % 500, g % 2, g % 500 % 7 + g / 500, 'n' || g % 500, date '2024-01-01' + g % 500, "
            + "CASE WHEN g % 500 = 499 THEN 0 ELSE 1 END, g % 500 FROM generate_series(0, 4999) g",
        "INSERT INTO part SELECT g, 6, 'n' || g, date '2024-01-01' + g, 1 FROM generate_series(0, 39) g" })
      database.transaction(() -> rows(statement));
  }

  private List<String> rows(final String sql, final Object... parameters) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf(row.<Object>getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  /** The records that the statement reads. */
  private long recordsRead(final String sql) {
    final long before = (Long) database.getStats().get("readRecord");
    rows(sql);
    return (Long) database.getStats().get("readRecord") - before;
  }

  /** The keys below {@code end} whose average is over 6, the {@code n} of every part. */
  private static List<String> over(final int end) {
    return IntStream.range(0, end).filter(k -> k % 7 + 4.5 > 6).mapToObj(String::valueOf).toList();
  }

  private void assertOnePass(final String sql, final List<String> expected) {
    assertThat(rows(sql)).as(sql).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(recordsRead(sql)).as(sql).isLessThan(ITEMS + 1_000L);
  }

  @Test
  void theTableOfTheSubqueryIsReadOnce() {
    assertOnePass("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id)", over(40));
    assertOnePass("SELECT id FROM part p WHERE (SELECT avg(qty) FROM item WHERE k = p.id) > n", over(40));
    assertOnePass("SELECT id FROM part p WHERE NOT n >= (SELECT avg(qty) FROM item WHERE k = p.id)", over(40));
    assertOnePass("SELECT id FROM part p WHERE n < 2 * (SELECT 0.5 * avg(qty) FROM item WHERE k = p.id) AND id < 20", over(20));
    assertOnePass("SELECT id FROM part p WHERE 10 = (SELECT count(*) FROM item WHERE k = p.id) AND id < 3", List.of("0", "1", "2"));
  }

  @Test
  void keysOfOtherTypesAndTwoKeys() {
    assertOnePass("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item i WHERE i.name = p.name)", over(40));
    assertOnePass("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item i WHERE i.day = p.day)", over(40));
    assertOnePass("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item i WHERE i.k = p.id AND i.name = p.name)", over(40));
    // half of these pairs of two keys that both exist has no row
    assertOnePass("SELECT id FROM part p WHERE 0 < (SELECT count(*) FROM item i WHERE i.k = p.id AND i.s = p.x) AND id < 6",
        List.of("1", "3", "5"));
    // the values of these two types are no keys of one set, so all groups are computed
    assertOnePass("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item i WHERE i.num = p.id)", over(40));
  }

  @Test
  void aNullKeyAndAKeyWithoutRowsGetTheAnswerOfNoRows() {
    database.transaction(() -> rows("INSERT INTO part (id, n) VALUES (NULL, 1), (7000, 2)"));
    database.transaction(() -> rows("INSERT INTO item (k, qty) VALUES (NULL, 1000)"));
    assertOnePass("SELECT n FROM part p WHERE 0 = (SELECT count(*) FROM item WHERE k = p.id) ORDER BY n", List.of("1", "2"));
    assertOnePass("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id)", over(40));
    // only such keys
    assertOnePass("SELECT n FROM part p WHERE id IS NULL AND 0 = (SELECT count(*) FROM item WHERE k = p.id)", List.of("1"));
    assertOnePass("SELECT n FROM part p WHERE id > 6000 AND 0 = (SELECT count(*) FROM item WHERE k = p.id)", List.of("2"));
  }

  /** Key 499 has a division by zero. */
  @Test
  void anErrorOfAKeyThatNoRowAsksForStopsNothing() {
    final String sql = "SELECT id FROM part p WHERE n < (SELECT avg(qty / z) FROM item WHERE k = p.id)";
    assertOnePass(sql, over(40));
    database.transaction(() -> rows("INSERT INTO part (id, n) VALUES (499, 1)"));
    assertThatThrownBy(() -> rows(sql)).hasMessageContaining("division by zero");
  }

  @Test
  void anErrorOfARowAfterTheLimitIsNotRaised() {
    database.transaction(() -> rows("INSERT INTO part (id, n, x) VALUES (40, 6, 0)"));
    final String sql = "SELECT id FROM part p WHERE 10 / x > 0 AND n < (SELECT avg(qty) FROM item WHERE k = p.id)";
    assertThat(rows(sql + " LIMIT 1")).containsExactly("2");
    // an EXISTS needs one row too, and here the rows that come are read first
    assertThat(rows("SELECT 1 AS one WHERE EXISTS (" + sql + ")")).containsExactly("1");
    assertThatThrownBy(() -> rows(sql)).hasMessageContaining("division by zero");
  }

  /** The other terms of the subquery are tested before its key is computed: {@code z} is 0 for the key 499. */
  @Test
  void aTermThatGuardsTheKeyIsTestedFirst() {
    assertOnePass("SELECT id FROM part p WHERE 0 < (SELECT count(*) FROM item WHERE z <> 0 AND 1 / z = p.id)", List.of("1"));
  }

  /** With a {@code LIMIT} the first row that passes is the last that is read, however few rows pass. */
  @Test
  void aLimitReadsNoRowsAhead() {
    database.transaction(() -> rows("INSERT INTO part SELECT 2, 6, 'n2', NULL, 1 FROM generate_series(1, 4000) g"));
    final String sql = "SELECT id FROM part p WHERE id = 2 AND n < (SELECT avg(qty) FROM item WHERE k = p.id)";
    assertThat(rows(sql + " LIMIT 1")).containsExactly("2");
    assertThat(recordsRead(sql + " LIMIT 1")).isLessThan(ITEMS + 2_000L);
    assertThat(recordsRead(sql)).isGreaterThan(ITEMS + 4_000L);
  }

  /** A condition of a join whose subquery reads no table of the join, or has no aggregate, stays in the join. */
  @Test
  void onlyACorrelatedAggregateLeavesTheJoin() {
    final String join = "EXPLAIN SELECT count(*) FROM part p JOIN part q ON p.n < q.n + ";
    assertThat(String.join("\n", rows(join + "(SELECT max(qty) FROM item)"))).contains("INNER ON").doesNotContain("INNER ON true");
    assertThat(String.join("\n", rows(join + "(SELECT max(qty) FROM item WHERE k = p.id)"))).contains("INNER ON true");
    assertThat(String.join("\n", rows(join + "(SELECT qty FROM item WHERE k = p.id LIMIT 1)"))).doesNotContain("INNER ON true");
  }

  /** The rows that come are more than a pass over {@code item} reads, and in the second query more than the memory holds. */
  @Test
  void moreRowsThanCanBeLookedAtGiveTheSameAnswer() {
    database.transaction(() -> rows("INSERT INTO part SELECT g % 500, 6, 'n' || g % 500, NULL, 1 FROM generate_series(40, 7999) g"));
    final String sql = "SELECT count(*), sum(id) FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id)";
    final int[] keys = IntStream.range(0, 8000).map(g -> g % 500).filter(k -> k % 7 + 4.5 > 6).toArray();
    final String expected = keys.length + "|" + IntStream.of(keys).sum();
    assertThat(rows(sql)).containsExactly(expected);
    assertThat(recordsRead(sql)).isLessThan(8_000 + 4 * ITEMS);

    database.transaction(() -> rows("DELETE FROM part WHERE id >= 250"));
    database.transaction(() -> rows("UPDATE part SET name = repeat('x', 1000)"));
    final String wide = "SELECT id, length(name) FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id)";
    final List<String> all = rows(wide);
    assertThat(all).hasSize((int) IntStream.of(keys).filter(k -> k < 250).count());
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    try {
      assertThat(rows(wide)).containsExactlyElementsOf(all);
    } finally {
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
  }

  /** As in TPC-H Q17: the comparison is applied to the rows of the join. */
  @Test
  void aComparisonAboveAJoin() {
    assertOnePass("SELECT p.id FROM part p JOIN part q ON p.id = q.id WHERE p.n < (SELECT avg(qty) FROM item WHERE k = p.id)", over(40));
    final String joined = "SELECT p.id, i.qty FROM item i, part p WHERE p.id = i.k AND p.id < 3 AND i.qty < (SELECT 0.5 * avg(qty) FROM item WHERE k = p.id)";
    assertThat(rows(joined)).containsExactlyInAnyOrder("0|0", "0|1", "0|2", "1|1", "1|2", "2|2", "2|3");
    assertThat(recordsRead(joined)).isLessThan(2 * ITEMS + 1_000L);
    // the comparison of an outer join stays in it
    assertThat(rows("SELECT p.id, q.id FROM part p LEFT JOIN part q ON p.id = q.id AND q.n < (SELECT avg(qty) FROM item WHERE k = q.id) "
        + "WHERE p.id < 3")).containsExactlyInAnyOrder("0|null", "1|null", "2|2");
  }

  /** As in TPC-H Q20: the comparison is inside another subquery. */
  @Test
  void aComparisonInsideASubquery() {
    assertOnePass("SELECT id FROM part o WHERE id IN (SELECT p.id FROM part p WHERE p.n < (SELECT avg(qty) FROM item WHERE k = p.id))", over(40));
    assertThat(rows("SELECT o.id, t.id FROM part o, LATERAL (SELECT p.id FROM part p WHERE p.id >= o.id AND p.n < (SELECT avg(qty) FROM item "
        + "WHERE k = p.id) ORDER BY p.id LIMIT 1) t WHERE o.id < 10")).containsExactlyInAnyOrder("0|2", "1|2", "2|2", "3|3", "4|4", "5|5",
        "6|6", "7|9", "8|9", "9|9");
    assertThat(rows("SELECT o.id FROM part o WHERE o.id < 4 AND o.id = (SELECT min(p.id) FROM part p WHERE p.id >= o.id AND p.n < (SELECT "
        + "avg(qty) FROM item WHERE k = p.id))")).containsExactlyInAnyOrder("2", "3");
  }

  @Test
  void twoSubqueriesInOneComparisonAndTwoComparisons() {
    assertThat(rows("SELECT id FROM part p WHERE (SELECT min(qty) FROM item WHERE k = p.id) + 9 = (SELECT max(qty) FROM item WHERE k = p.id)"))
        .hasSize(40);
    assertThat(rows("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id) AND 4 < (SELECT min(qty) FROM item WHERE k = "
        + "p.id) AND id < 14")).containsExactlyInAnyOrder("5", "6", "12", "13");
  }

  @Test
  void theParametersOfTheClientKeepTheirPlaces() {
    final String sql = "SELECT id FROM part p WHERE id < $2 AND n < (SELECT avg(qty) + $1 FROM item WHERE k = p.id AND s < $3)";
    assertThat(rows(sql, 0, 20, 2)).containsExactlyInAnyOrderElementsOf(over(20));
    assertThat(rows(sql, 100, 5, 2)).containsExactlyInAnyOrder("0", "1", "2", "3", "4");
    assertThat(rows(sql, 100, 5, 0)).isEmpty();
  }

  @Test
  void theStatementsOfATransactionSeeItsRows() {
    database.transaction(() -> {
      rows("INSERT INTO item (k, qty) VALUES (0, 1000)");
      rows("INSERT INTO part (id, n) VALUES (1, 5)");
      assertThat(rows("SELECT id, n FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id) AND id < 3"))
          .containsExactlyInAnyOrder("0|6", "2|6", "1|5");
    });
  }

  @Test
  void anIndexOnTheKeyIsStillUsedForFewKeys() {
    database.command("postgresql", "CREATE INDEX ON item (k)");
    assertThat(recordsRead("SELECT id FROM part p WHERE n < (SELECT avg(qty) FROM item WHERE k = p.id) AND id < 5")).isLessThan(200L);
  }
}
