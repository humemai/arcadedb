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
 * A scan that reads only a range of an indexed column (fork issue #686): the plan, and the same answer as the same statement on a
 * table without the index.
 */
class IndexRangeReadTest extends TestHelper {
  private static final String RANGE = "in a range, read in storage order";

  /** 5,000 rows, a day per 5 of them from 2020-01-01, written in an order that is not the one of the days. */
  @Override
  protected void beginTest() {
    for (final String table : List.of("fact", "plain")) {
      run("CREATE TABLE " + table + " (f_id int, f_day date, f_big bigint, f_note text)");
      if (table.equals("fact")) {
        run("CREATE INDEX ON fact (f_day)");
        run("CREATE INDEX ON fact (f_big)");
      }
      run("INSERT INTO " + table + " SELECT g, DATE '2020-01-01' + (g * 7 % 1000), g * 10, 'n' || g FROM generate_series(0, 4999) AS g");
      run("INSERT INTO " + table + " VALUES (9001, NULL, NULL, 'null'), (9002, 'infinity', NULL, 'late'), (9003, '-infinity', NULL, 'early')");
    }
    run("CREATE TABLE dim (d_id int PRIMARY KEY, d_name text)");
    run("INSERT INTO dim SELECT g, 'd' || g FROM generate_series(0, 4999) AS g");
  }

  /** The condition gives the rows of the table without an index, in the same order, and reads the range or not. */
  private void same(final String where, final boolean ranged, final int count) {
    final String sql = "SELECT f_id, f_day, f_note FROM %s WHERE " + where;
    final List<List<Object>> rows = rows(sql.replace("%s", "fact"));
    assertThat(rows).as(where).hasSize(count).containsExactlyInAnyOrderElementsOf(rows(sql.replace("%s", "plain")));
    assertThat(plan(sql.replace("%s", "fact")).contains(RANGE)).as(where).isEqualTo(ranged);
  }

  @Test
  void theBoundsOfADate() {
    same("f_day >= DATE '2020-02-01' AND f_day < DATE '2020-03-01'", true, 145);
    same("f_day >= '2020-02-01' AND f_day < '2020-03-01'", true, 145);
    same("f_day > '2020-02-01' AND f_day <= '2020-03-01'", true, 145);
    same("DATE '2020-02-01' <= f_day AND DATE '2020-03-01' > f_day", true, 145);
    same("f_day BETWEEN '2020-02-01' AND '2020-02-02'", true, 10);
    same("f_day >= DATE '2020-02-01' AND f_day < DATE '2020-02-01' + INTERVAL '1 month'", true, 145);
    same("f_day > TIMESTAMP '2020-02-01 12:00' AND f_day < TIMESTAMP '2020-02-03 12:00'", true, 10);
    same("f_day >= TIMESTAMP '2020-02-01 12:00' AND f_day <= TIMESTAMP '2020-02-03 12:00'", true, 10);
    same("f_day > '2020-02-01' AND f_day < '2020-02-02'", true, 0);
    same("f_day > '2020-03-01' AND f_day < '2020-02-01'", true, 0);
    same("f_day > '2022-09-25'", true, 6);
    same("f_day <= '2020-01-01'", true, 6);
    same("f_day NOT BETWEEN '2020-01-02' AND '2030-01-01'", false, 7);
    same("f_day < 'infinity' AND f_day > '-infinity'", false, 5000);
    same("f_day >= '2020-02-01' AND f_day < '2020-03-01' AND f_note LIKE '%7'", true, rowsOf("f_note LIKE '%7' AND f_day >= '2020-02-01' AND f_day < '2020-03-01'"));
    same("f_day >= NULL", false, 0);
  }

  @Test
  void aWideRangeScansTheTable() {
    same("f_day >= '2020-01-01' AND f_day < '2023-01-01'", false, 5000);
    same("f_day >= '2021-01-01'", false, 3171);
  }

  /** One value far from the others makes a range look small that holds nearly all rows: the read counts them and scans. */
  @Test
  void aRangeThatHoldsMoreThanItLooksGivesAllOfIt() {
    run("INSERT INTO fact VALUES (9100, '9999-12-31', 4000000000000, 'far')");
    run("INSERT INTO plain VALUES (9100, '9999-12-31', 4000000000000, 'far')");
    same("f_day >= '2020-01-01' AND f_day < '2023-01-01'", true, 5000);
    same("f_big >= 0 AND f_big < 60000", true, 5000);
  }

  @Test
  void theBoundsOfAnInteger() {
    same("f_big < 100", true, 10);
    same("f_big <= 100", true, 11);
    same("f_big > 49900 AND f_big < 60000", true, 9);
    same("f_big >= 49990", true, 1);
    same("f_big > 9223372036854775807", true, 0);
    same("f_big < (-9223372036854775808)", true, 0);
    same("f_big BETWEEN 1000 AND 1000", true, 1);
    same("f_big > 100", false, 4989);
    same("f_big < 99.5", false, 10);
    same("f_big < 100 AND f_day >= '2020-01-01' AND f_day < '2023-01-01'", true, 10);
  }

  @Test
  void aParameterIsABound() {
    final String sql = "SELECT count(*) FROM fact WHERE f_big >= $1 AND f_big < $2";
    final List<List<Object>> out = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", sql, 100, 200)) {
      while (result.hasNext())
        out.add(List.of(result.next().<Object>getProperty("count")));
    }
    assertThat(out).containsExactly(List.of(10L));
  }

  @Test
  void aSmallTableIsScanned() {
    run("CREATE TABLE small (s_v int)");
    run("CREATE INDEX ON small (s_v)");
    run("INSERT INTO small SELECT g FROM generate_series(1, 100) AS g");
    assertThat(plan("SELECT s_v FROM small WHERE s_v < 3")).doesNotContain(RANGE);
    assertThat(rows("SELECT s_v FROM small WHERE s_v < 3")).containsExactlyInAnyOrder(List.of(1), List.of(2));
  }

  /** The changes of the open transaction are in the range: a new row, a row that moved in, one that moved out, and a deleted one. */
  @Test
  void theRowsOfTheOpenTransaction() {
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO fact VALUES (7001, '2020-02-01', 5, 'new')").close();
      database.command("postgresql", "UPDATE fact SET f_big = 6 WHERE f_big = 40000").close();
      database.command("postgresql", "UPDATE fact SET f_big = 30001 WHERE f_big = 10").close();
      database.command("postgresql", "DELETE FROM fact WHERE f_big = 20").close();
      final String sql = "SELECT f_id, f_big FROM fact WHERE f_big < 40 ORDER BY f_big";
      assertThat(plan(sql)).contains(RANGE);
      assertThat(rows(sql)).containsExactly(List.of(0, 0L), List.of(7001, 5L), List.of(4000, 6L), List.of(3, 30L));
    });
  }

  /** An UPDATE that moves rows inside its own range changes each once. */
  @Test
  void anUpdateAndADeleteByRange() {
    assertThat(plan("UPDATE fact SET f_big = f_big + 10 WHERE f_big < 200")).contains(RANGE);
    run("UPDATE fact SET f_big = f_big + 10 WHERE f_big < 200");
    run("UPDATE plain SET f_big = f_big + 10 WHERE f_big < 200");
    same("f_big < 500", true, 50);
    assertThat(rows("SELECT sum(f_big) FROM fact")).isEqualTo(rows("SELECT sum(f_big) FROM plain"));
    run("DELETE FROM fact WHERE f_day BETWEEN '2020-02-01' AND '2020-02-10'");
    run("DELETE FROM plain WHERE f_day BETWEEN '2020-02-01' AND '2020-02-10'");
    assertThat(rows("SELECT count(*), sum(f_id) FROM fact")).isEqualTo(rows("SELECT count(*), sum(f_id) FROM plain"))
        .containsExactly(List.of(4953L, rows("SELECT sum(f_id) FROM plain").get(0).get(0)));
  }

  /** A join reads the range of its table, and a table that is read by a key of the other side keeps that. */
  @Test
  void aJoinOverARange() {
    final String sql = "SELECT d_name, f_day FROM %s, dim WHERE f_id = d_id AND f_day >= '2020-02-01' AND f_day < '2020-02-03' ORDER BY d_name";
    assertThat(plan(sql.replace("%s", "fact"))).contains(RANGE);
    assertThat(rows(sql.replace("%s", "fact"))).hasSize(10).isEqualTo(rows(sql.replace("%s", "plain")));
    final String grouped = "SELECT f_day, count(*) FROM %s WHERE f_day BETWEEN '2020-05-01' AND '2020-05-20' GROUP BY f_day ORDER BY f_day";
    assertThat(rows(grouped.replace("%s", "fact"))).hasSize(20).isEqualTo(rows(grouped.replace("%s", "plain")));
  }

  /** A table with a table that inherits from it is not read by the index of the type alone. */
  @Test
  void aTableWithSubtypesIsScanned() {
    database.command("sql", "CREATE VERTEX TYPE child EXTENDS fact").close();
    run("INSERT INTO child (f_id, f_big) VALUES (8001, 5)");
    assertThat(plan("SELECT f_id FROM fact WHERE f_big < 10")).doesNotContain(RANGE);
    assertThat(rows("SELECT f_id FROM fact WHERE f_big < 10 ORDER BY f_id")).containsExactly(List.of(0), List.of(8001));
    assertThat(rows("SELECT f_id FROM ONLY fact WHERE f_big < 10")).containsExactly(List.of(0));
  }

  private int rowsOf(final String where) {
    return rows("SELECT f_id FROM plain WHERE " + where).size();
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private String plan(final String sql) {
    try (final ResultSet result = database.command("postgresql", "EXPLAIN " + sql)) {
      final StringBuilder out = new StringBuilder();
      while (result.hasNext())
        for (final Object value : result.next().toMap().values())
          out.append(value).append('\n');
      return out.toString();
    }
  }

  private List<List<Object>> rows(final String sql) {
    final List<List<Object>> out = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", sql)) {
      while (result.hasNext()) {
        final Result row = result.next();
        final List<Object> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(row.getProperty(name));
        out.add(values);
      }
    }
    return out;
  }
}
