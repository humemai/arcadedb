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
import com.arcadedb.query.postgresql.PostgreSQLReferenceException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The conditions of a query on one table: the cheap ones are tested first, as in PostgreSQL (fork issue #781), and of several indexes
 * the one that finds the fewest rows is read (fork issue #782).
 */
class OneTableConditionsTest extends TestHelper {

  private void run(final String... statements) {
    for (final String statement : statements)
      database.command("postgresql", statement).close();
  }

  private List<Object> column(final String query) {
    try (final ResultSet rows = database.query("postgresql", query)) {
      return rows.stream().map((final Result row) -> row.getProperty("id")).toList();
    }
  }

  private String plan(final String query) {
    try (final ResultSet rows = database.query("postgresql", "EXPLAIN " + query)) {
      return String.join("\n", rows.stream().map(row -> row.toJSON().toString()).toList());
    }
  }

  private void guarded() {
    run("CREATE TABLE a (id integer PRIMARY KEY, x integer)", "INSERT INTO a VALUES (1, 0), (2, 1)");
  }

  @Test
  void aCheapConditionGuardsAnotherOneWhereverItIsWritten() {
    guarded();
    assertThat(column("SELECT id FROM a WHERE x > 0 AND 10 / x = 10")).containsExactly(2);
    assertThat(column("SELECT id FROM a WHERE 10 / x = 10 AND x > 0")).containsExactly(2);
    assertThat(column("SELECT id FROM (SELECT * FROM a WHERE 10 / x = 10 AND x > 0) q")).containsExactly(2);
    assertThat(column("SELECT count(*) AS id FROM a WHERE 10 / x = 10 AND x > 0")).containsExactly(1L);
    // PostgreSQL keeps the order inside an OR
    assertThatThrownBy(() -> column("SELECT id FROM a WHERE 10 / x = 10 OR x = 0")).hasMessageContaining("division by zero");
  }

  @Test
  void aConditionThatReadsNoColumnIsTestedFirst() {
    guarded();
    run("CREATE SEQUENCE s");
    for (final String where : List.of("lower(current_schema()) = 'other' AND 10 / x = 1",
        "10 / x = 1 AND lower(current_schema()) = 'other'",
        "current_schema() = 'other' AND CAST(current_schema() AS integer) + 1 > 0", "current_setting('no.such') = 'x' AND 1 = 0"))
      assertThat(column("SELECT id FROM a WHERE " + where)).as(where).isEmpty();
    // PostgreSQL tests the terms that read no column as they are written, whatever they cost (fork issue #797)
    assertThatThrownBy(() -> column("SELECT id FROM a WHERE CAST(current_schema() AS integer) + 1 > 0 AND current_schema() = 'other'"))
        .hasMessageContaining("invalid input syntax");
    // PostgreSQL asks for the setting before it reads a row
    assertThatThrownBy(() -> column("SELECT id FROM a WHERE id < 0 AND current_setting('no.such') = 'x'")).hasMessageContaining("current_setting");
    // currval has no value before nextval ran
    assertThat(column("SELECT id FROM a WHERE nextval('s') > 0 AND currval('s') > 0 ORDER BY id")).containsExactly(1, 2);
  }

  @Test
  void aSubqueryThatReadsTheRowIsTestedLast() {
    guarded();
    assertThat(column("SELECT id FROM a WHERE (SELECT 10 / a.x) = 10 AND x > 0")).containsExactly(2);
    assertThat(column("SELECT id FROM a WHERE EXISTS (SELECT 1 FROM a b WHERE b.id = 10 / a.x - 9) AND x + 0 > 0")).containsExactly(2);
  }

  @Test
  void updateAndDeleteTestTheCheapConditionFirst() {
    guarded();
    run("UPDATE a SET x = 5 WHERE 10 / x = 10 AND x > 0");
    assertThat(column("SELECT id FROM a WHERE x = 5")).containsExactly(2);
    run("DELETE FROM a WHERE 10 / x = 2 AND x > 0");
    assertThat(column("SELECT id FROM a")).containsExactly(1);
  }

  @Test
  void ofTwoMistakesTheFirstOneInTheTextIsReported() {
    guarded();
    assertThatThrownBy(() -> column("SELECT id FROM a WHERE x + nope = 1 AND other > 0")).isInstanceOf(PostgreSQLReferenceException.class)
        .hasMessageContaining("nope");
    assertThatThrownBy(() -> column("SELECT id FROM a WHERE x > 0 AND x")).hasMessageContaining(
        "argument of AND must be type boolean, not type integer");
    assertThatThrownBy(() -> column("SELECT id FROM a WHERE x")).hasMessageContaining(
        "argument of WHERE must be type boolean, not type integer");
    assertThatThrownBy(() -> column("SELECT a.id FROM a, a b WHERE current_schema()")).hasMessageContaining(
        "argument of WHERE must be type boolean");
    assertThatThrownBy(() -> column("SELECT a.id FROM a JOIN a b ON current_schema()")).hasMessageContaining(
        "argument of JOIN/ON must be type boolean");
    assertThatThrownBy(() -> column("SELECT a.id FROM a, a b WHERE a.id = b.id AND current_schema()")).hasMessageContaining(
        "argument of AND must be type boolean");
  }

  private void indexed() {
    run("CREATE TABLE t (id integer PRIMARY KEY, status integer, kind integer, customer integer, area integer, town integer)",
        "CREATE INDEX ON t (status, kind)", "CREATE INDEX ON t (customer)", "CREATE INDEX ON t (area, town)",
        "INSERT INTO t SELECT g, g % 2, g % 2, g % 100, g % 10, g % 200 FROM generate_series(0, 999) g");
  }

  @Test
  void anIndexOnOneColumnThatFindsFewerRowsIsReadInsteadOfOneOnTwo() {
    indexed();
    final String few = "SELECT id FROM t WHERE status = 1 AND kind = 1 AND customer = 5";
    assertThat(plan(few)).contains("FETCH FROM INDEX t[customer]");
    assertThat(column(few + " ORDER BY id")).containsExactly(5, 105, 205, 305, 405, 505, 605, 705, 805, 905);
    // no row has both, so the index on two columns finds the fewest
    final String none = "SELECT id FROM t WHERE status = 1 AND kind = 0 AND customer = 5";
    assertThat(plan(none)).contains("FETCH FROM INDEX t[status, kind]");
    assertThat(column(none)).isEmpty();
  }

  @Test
  void ofTwoIndexesOnTwoColumnsTheOneThatFindsFewerRowsIsRead() {
    indexed();
    for (final String where : List.of("status = 1 AND kind = 1 AND area = 5 AND town = 5", "town = 5 AND area = 5 AND kind = 1 AND status = 1")) {
      assertThat(plan("SELECT id FROM t WHERE " + where)).contains("FETCH FROM INDEX t[area, town]");
      assertThat(column("SELECT id FROM t WHERE " + where + " ORDER BY id")).containsExactly(5, 205, 405, 605, 805);
    }
    // the other way round: no row has status 1 and kind 0
    assertThat(plan("SELECT id FROM t WHERE status = 1 AND kind = 0 AND area = 5 AND town = 5")).contains("FETCH FROM INDEX t[status, kind]");
  }

  @Test
  void ofTwoIndexesThatBothFindManyRowsASampleTellsTheSmallerOne() {
    run("CREATE TABLE big (id integer PRIMARY KEY, status integer, kind integer, customer integer, area integer, town integer)",
        "CREATE INDEX ON big (status, kind)", "CREATE INDEX ON big (customer)", "CREATE INDEX ON big (area, town)",
        "INSERT INTO big SELECT g, g % 2, g % 2, g % 20, g % 3, g % 3 FROM generate_series(0, 29999) g");
    // 15,000 rows, 10,000 rows, and 1,500 rows
    final String all = "SELECT count(*) AS id FROM big WHERE status = 1 AND kind = 1 AND area = 2 AND town = 2";
    assertThat(plan(all)).contains("FETCH FROM INDEX big[area, town]");
    assertThat(column(all)).containsExactly(5_000L);
    assertThat(plan(all + " AND customer = 5")).contains("FETCH FROM INDEX big[customer]");
    assertThat(column(all + " AND customer = 5")).containsExactly(500L);
    // a LIMIT can still read all that the lookup finds
    assertThat(plan("SELECT id FROM big WHERE status = 1 AND kind = 1 AND customer = 5 AND id < 0 LIMIT 1")).contains("FETCH FROM INDEX big[customer]");
    // an index on two columns that is read by its first one, 10,000 rows, before one that is read by both, 15,000 rows
    assertThat(plan("SELECT id FROM big WHERE status = 1 AND kind = 1 AND area = 2")).contains("FETCH FROM INDEX big[area]");
  }

  /** A subquery is not planned twice at each level (fork issue #796): these would take hours. */
  @Test
  @Timeout(60)
  void subqueriesInsideEachOtherArePlannedOnce() {
    guarded();
    // x has no index, and id has one
    for (final String level : List.of("SELECT max(x) FROM a WHERE x + 0 > 0 AND x <= (@)", "SELECT max(x) FROM a WHERE x = (@)",
        "SELECT x FROM a WHERE x IN (@)", "SELECT max(id) - 1 FROM a WHERE id >= (@)")) {
      String query = "SELECT 1";
      for (int i = 0; i < 40; i++)
        query = level.replace("@", query);
      assertThat(column("SELECT id FROM a WHERE x = (" + query + ")")).as(level).containsExactly(2);
    }
  }

  @Test
  void aUniqueIndexOnTwoColumnsIsReadAtOnce() {
    indexed();
    run("CREATE UNIQUE INDEX ON t (town, id)");
    assertThat(plan("SELECT id FROM t WHERE town = 5 AND area = 5 AND customer = 5")).contains("FETCH FROM INDEX t[area, town]");
    run("CREATE TABLE u (id integer, a integer, b integer, c integer)", "CREATE UNIQUE INDEX ON u (a, b)", "CREATE INDEX ON u (c)",
        "INSERT INTO u SELECT g, g % 10, g, g % 50 FROM generate_series(0, 99) g");
    assertThat(plan("SELECT id FROM u WHERE c = 7 AND a = 7 AND b = 7")).contains("FETCH FROM INDEX u[a, b]");
    assertThat(column("SELECT id FROM u WHERE c = 7 AND a = 7 AND b = 7")).containsExactly(7);
  }
}
