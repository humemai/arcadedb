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
 * A lookup by the first columns of an index reads only the range that the terms leave to the column after them (fork issue 922), and
 * a join reads a table that its own terms look up once for each row of a small other side, when an index has those columns and the
 * join key (fork issue 922). The records are counted, and each answer is that of the same statement on tables without an index.
 */
class KeyRangeLookupTest extends TestHelper {
  // 2 districts, 300 orders, 4 lines
  private static final int LINES_OF_DISTRICT = 1_200;
  private static final int STOCK             = 2_000;

  /** The Stock-Level statement of TPC-C. */
  private static final String STOCK_LEVEL = "SELECT count(DISTINCT s_i_id) FROM order_line%1$s, stock%1$s WHERE ol_w_id = $1 AND ol_d_id = $2 "
      + "AND ol_o_id < $3 AND ol_o_id >= $4 AND s_w_id = $5 AND s_i_id = ol_i_id AND s_quantity < $6";

  @Override
  protected void beginTest() {
    for (final String suffix : List.of("", "_plain")) {
      run("CREATE TABLE order_line" + suffix + " (ol_w_id integer, ol_d_id integer, ol_o_id integer, ol_number integer, ol_i_id integer)");
      run("CREATE TABLE stock" + suffix + " (s_w_id integer, s_i_id integer, s_quantity integer)");
      if (suffix.isEmpty()) {
        run("ALTER TABLE order_line ADD PRIMARY KEY (ol_w_id, ol_d_id, ol_o_id, ol_number)");
        run("ALTER TABLE stock ADD PRIMARY KEY (s_w_id, s_i_id)");
      }
      run("INSERT INTO order_line" + suffix + " SELECT 1, d, o, n, (d * 7919 + o * 31 + n) % " + STOCK
          + " FROM generate_series(1, 2) d, generate_series(1, 300) o, generate_series(1, 4) n");
      run("INSERT INTO stock" + suffix + " SELECT 1, g, g % 100 FROM generate_series(0, " + (STOCK - 1) + ") g");
    }
  }

  /** The statement over the tables with keys gives the rows of the tables without, and reads {@code records} records. */
  private void reads(final long records, final String sql, final Object... parameters) {
    final List<List<Object>> expected = rows(sql.formatted("_plain"), parameters);
    final long before = recordsRead();
    assertThat(rows(sql.formatted(""), parameters)).as(sql).isEqualTo(expected);
    assertThat(recordsRead() - before).as("records read by %s", sql).isEqualTo(records);
  }

  @Test
  void aRangeAfterTheEqualitiesIsRead() {
    final String sql = "SELECT ol_o_id, ol_number FROM order_line%1$s WHERE ol_w_id = 1 AND ol_d_id = 2 AND ";
    reads(80, sql + "ol_o_id >= 281 AND ol_o_id < 301 ORDER BY 1, 2");
    reads(80, sql + "ol_o_id > 280 ORDER BY 1, 2");
    reads(8, sql + "ol_o_id BETWEEN 7 AND 8 ORDER BY 1, 2");
    reads(8, sql + "ol_o_id <= 2 ORDER BY 1, 2");
    reads(8, sql + "3 > ol_o_id ORDER BY 1, 2");
    reads(0, sql + "ol_o_id > 10 AND ol_o_id < 11 ORDER BY 1, 2");
    reads(0, sql + "ol_o_id > 3000000000 ORDER BY 1, 2");
    reads(LINES_OF_DISTRICT, sql + "ol_o_id < 3000000000 ORDER BY 1, 2");
    reads(8, sql + "ol_o_id >= $1 AND ol_o_id < $2 ORDER BY 1, 2", 5, 7);
    // the other terms are tested on the rows of the range
    // a list is looked up by its keys, which are then all that is read
    reads(12, sql + "ol_o_id IN (5, 6, 90) AND ol_o_id < 7 AND ol_number > 0 ORDER BY 1, 2");
    assertThat(plan(sql.formatted("") + "ol_o_id >= 281"))
        .contains("FETCH FROM INDEX order_line[ol_w_id, ol_d_id] (ol_w_id = key, ol_d_id = key, ol_o_id in a range)");
  }

  /** A column that is not right after the equalities narrows nothing, and neither does a comparison with a value of the row. */
  @Test
  void otherRangesReadTheEqualities() {
    final String sql = "SELECT ol_o_id, ol_number FROM order_line%1$s WHERE ol_w_id = 1 AND ol_d_id = 2 AND ";
    reads(LINES_OF_DISTRICT, sql + "ol_number < 2 ORDER BY 1, 2");
    reads(LINES_OF_DISTRICT, sql + "ol_o_id < ol_i_id ORDER BY 1, 2");
    reads(LINES_OF_DISTRICT, sql + "(ol_o_id < 3 OR ol_o_id > 9) ORDER BY 1, 2");
    reads(LINES_OF_DISTRICT, sql + "ol_o_id IS NOT NULL ORDER BY 1, 2");
  }

  /** Big integers, an index whose columns are written DESC, and more entries than one lookup holds. */
  @Test
  void theRangeOfOtherIndexes() {
    for (final String table : List.of("t", "t_plain")) {
      run("CREATE TABLE " + table + " (a integer, b bigint, x integer)");
      if (table.equals("t"))
        run("CREATE INDEX ON t (a DESC, b DESC)");
      run("INSERT INTO " + table + " SELECT g % 2, g / 2, g FROM generate_series(0, 1999) g");
      run("INSERT INTO " + table + " (a, x) VALUES (1, -1), (1, -2)");
    }
    reads(10, "SELECT x FROM t%1$s WHERE a = 1 AND b >= 0 AND b < 10 ORDER BY x");
    reads(300, "SELECT x FROM t%1$s WHERE a = 1 AND b > 699 ORDER BY x");
  }

  @Test
  void theChangesOfTheOpenTransactionAreSeen() {
    database.begin();
    try {
      for (final String suffix : List.of("", "_plain")) {
        run("INSERT INTO order_line" + suffix + " VALUES (1, 1, 6, 9, 1)");
        run("DELETE FROM order_line" + suffix + " WHERE ol_w_id = 1 AND ol_d_id = 1 AND ol_o_id = 5 AND ol_number = 1");
        run("UPDATE order_line" + suffix + " SET ol_o_id = 1000 WHERE ol_w_id = 1 AND ol_d_id = 1 AND ol_o_id = 5 AND ol_number = 2");
      }
      reads(7, "SELECT ol_o_id, ol_number FROM order_line%1$s WHERE ol_w_id = 1 AND ol_d_id = 1 AND ol_o_id >= 5 AND ol_o_id <= 6 ORDER BY 1, 2");
    } finally {
      database.rollback();
    }
  }

  @Test
  void updateAndDeleteReadTheRange() {
    final String where = " WHERE ol_w_id = 1 AND ol_d_id = 1 AND ol_o_id = 8 - 1 + $1 AND ol_o_id < 9";
    long before = recordsRead();
    assertThat(rows("UPDATE order_line SET ol_i_id = 5" + where + " RETURNING ol_number", 0)).hasSize(4);
    assertThat(recordsRead() - before).isLessThan(20);
    before = recordsRead();
    assertThat(rows("DELETE FROM order_line WHERE ol_w_id = 1 AND ol_d_id = 1 AND ol_o_id < 3 RETURNING ol_number")).hasSize(8);
    assertThat(recordsRead() - before).isLessThan(20);
  }

  @Test
  void stockLevelReadsTheLinesOfTheLastOrdersAndTheirStock() {
    // 20 orders of 4 lines, and the stock of each line by its key
    reads(160, STOCK_LEVEL, 1, 1, 301, 281, 1, 50);
    final String plan = plan(STOCK_LEVEL.formatted(""), 1, 1, 301, 281, 1, 50);
    assertThat(plan).contains("INDEX NESTED LOOP INNER ON (s_i_id = ol_i_id) (probe stock by s_w_id, s_i_id)")
        .contains("FETCH FROM INDEX stock[s_w_id, s_i_id] (s_w_id = key, s_i_id = key) for each left row")
        .contains("ol_o_id in a range").doesNotContain("WARNING");
    // with a condition of the join, a left join, and a value of the lookup that no row has
    final String left = "SELECT ol_o_id, ol_number, s_quantity FROM order_line%1$s LEFT JOIN stock%1$s ON s_w_id = $1 AND s_i_id = ol_i_id "
        + "WHERE ol_w_id = 1 AND ol_d_id = 1 AND ol_o_id = 3 ORDER BY 1, 2";
    assertThat(rows(left.formatted(""), 1)).isEqualTo(rows(left.formatted("_plain"), 1));
    assertThat(rows(left.formatted(""), 9)).isEqualTo(rows(left.formatted("_plain"), 9)).hasSize(4);
    assertThat(rows(STOCK_LEVEL.formatted(""), 1, 1, 301, 281, 9, 50)).containsExactly(List.of(0L));
  }

  /** Probes by the keys alone would read the entries of all orders for each left row: the range is read once. */
  @Test
  void aLookupWithARangeIsNotProbed() {
    run("CREATE INDEX ON order_line (ol_w_id, ol_d_id, ol_i_id)");
    final String sql = "SELECT count(*) FROM stock%1$s, order_line%1$s WHERE s_w_id = 1 AND s_i_id = 5 AND ol_w_id = 1 AND ol_d_id = 1 "
        + "AND ol_o_id < 101 AND ol_i_id = s_i_id";
    assertThat(rows(sql.formatted(""))).isEqualTo(rows(sql.formatted("_plain")));
    assertThat(plan(sql.formatted(""))).contains("ol_o_id in a range").doesNotContain("probe order_line");
  }

  /** A left side that is not small reads the looked up side once. */
  @Test
  void aLargeOtherSideReadsTheLookupOnce() {
    assertThat(plan(STOCK_LEVEL.formatted(""), 1, 1, 301, 1, 1, 50)).contains("HASH JOIN")
        // a hash join does not compare every pair of rows, and its warning does not say so
        .doesNotContain("every pair");
  }

  private long recordsRead() {
    return (Long) database.getStats().get("readRecord");
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private String plan(final String sql, final Object... parameters) {
    return rows("EXPLAIN " + sql, parameters).toString();
  }

  private List<List<Object>> rows(final String sql, final Object... parameters) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> (Object) row.getProperty(name)).toList());
      }
    }
    return rows;
  }
}
