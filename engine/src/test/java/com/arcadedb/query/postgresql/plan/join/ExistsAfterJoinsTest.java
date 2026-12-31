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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Where an {@code EXISTS} on one table of a join is tested (fork issue #767). Table {@code item} has 60 rows, {@code buyer} 20 and
 * {@code land} 4, and each buyer of an item and each land of a buyer is one row, by a primary key. {@code tag} has two rows for an item.
 */
class ExistsAfterJoinsTest extends TestHelper {
  private static final String ANSWERS  = "EXISTS (SELECT 1 FROM tag t WHERE t.item = i.id AND t.n <> i.n)";
  private static final String NO_OTHER = "NOT EXISTS (SELECT 1 FROM tag t WHERE t.item = i.id AND t.n > i.n + 1)";

  @Override
  protected void beginTest() {
    for (final String statement : new String[] {
        "CREATE TABLE land (id integer PRIMARY KEY, name text)",
        "CREATE TABLE buyer (id integer PRIMARY KEY, land integer, name text)",
        "CREATE TABLE item (id integer, buyer integer, n integer)",
        "CREATE TABLE tag (item integer, n integer)",
        "INSERT INTO land SELECT g, 'land' || g FROM generate_series(0, 3) g",
        "INSERT INTO buyer SELECT g, nullif(g % 5, 4), 'buyer' || g FROM generate_series(0, 19) g",
        "INSERT INTO item SELECT g, nullif(g % 21, 20), g % 3 FROM generate_series(0, 59) g",
        "INSERT INTO tag SELECT g / 2, g % 4 FROM generate_series(0, 99) g" })
      database.transaction(() -> database.command("postgresql", statement).close());
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> String.valueOf(row.<Object>getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  /** Whether the plan tests an {@code EXISTS} on the rows of {@code item}, before the joins. */
  private boolean isTestedWithItsTable(final String sql) {
    final List<String> plan = rows("EXPLAIN " + sql);
    assertThat(plan).as(sql).anyMatch(line -> line.contains("SEMI JOIN (EXISTS)") || line.contains("ANTI JOIN (NOT EXISTS)"));
    return plan.stream().anyMatch(line -> line.contains("FILTER pushed to i: ") && line.contains("EXISTS ("));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "FROM item i, buyer b WHERE i.buyer = b.id AND b.name < 'buyer15'",
      "FROM land l, buyer b, item i WHERE i.buyer = b.id AND b.land = l.id AND l.name = 'land1'",
      "FROM item i JOIN buyer b ON i.buyer = b.id AND b.land = 2",
      "FROM item i JOIN buyer b ON i.buyer = b.id JOIN land l ON l.id = b.land AND l.name <> 'land0' WHERE i.n > 0" })
  void theJoinsComeFirst(final String from) {
    for (final String exists : new String[] { ANSWERS, NO_OTHER, ANSWERS + " AND " + NO_OTHER }) {
      final String select = "SELECT i.id, b.name " + from + (from.contains("WHERE") ? " AND " : " WHERE ");
      final String sql = select + exists;
      assertThat(isTestedWithItsTable(sql)).as(sql).isFalse();
      // a CASE is no EXISTS term, so it is tested with the table
      assertThat(rows(sql)).as(sql).isNotEmpty()
          .containsExactlyInAnyOrderElementsOf(rows(select + "CASE WHEN " + exists + " THEN true ELSE false END"));
    }
  }

  /** The {@code EXISTS} stays with its table when the joins drop nothing, can make two rows of one, or keep a row without a partner. */
  @ParameterizedTest
  @ValueSource(strings = {
      "FROM item i, buyer b WHERE i.buyer = b.id",
      "FROM item i, buyer b, tag g WHERE i.buyer = b.id AND b.land = 1 AND g.item = i.id",
      "FROM item i, buyer b WHERE i.buyer < b.id AND b.land = 1",
      "FROM item i, buyer b WHERE i.buyer = b.land AND b.name = 'buyer1'",
      "FROM item i LEFT JOIN buyer b ON i.buyer = b.id AND b.land = 1 WHERE i.n > 0",
      // the condition of the other table is an EXISTS too
      "FROM item i, buyer b WHERE i.buyer = b.id AND EXISTS (SELECT 1 FROM land l WHERE l.id = b.land)",
      // the join tests its condition for each pair, so a row of item can have several buyers
      "FROM item i, buyer b WHERE b.id = i.buyer + floor(random() * 2)::int AND b.name < 'buyer9'",
      // a subquery that would run for the rows that the EXISTS drops
      "FROM item i, buyer b WHERE i.buyer = b.id AND b.land = 1 AND i.n + b.land > (SELECT min(t.n) FROM tag t WHERE t.item = i.id)",
      // name is that of b in its ON clause, and of b or l for the whole FROM clause
      "FROM item i JOIN buyer b ON i.buyer = b.id AND name < 'buyer15' JOIN land l ON l.id = b.land WHERE i.n >= 0" })
  void theTableComesFirst(final String from) {
    final String select = "SELECT i.id, b.name " + from + " AND ";
    assertThat(isTestedWithItsTable(select + ANSWERS)).as(from).isTrue();
    if (from.contains("random"))
      return;
    assertThat(rows(select + ANSWERS)).as(from).isNotEmpty()
        .containsExactlyInAnyOrderElementsOf(rows(select + "CASE WHEN " + ANSWERS + " THEN true ELSE false END"));
  }

  /** Without files the joins could need more memory than there is, for rows that the EXISTS drops. */
  @Test
  void theTableComesFirstWhenNoFileCanBeWritten() {
    final String sql = "SELECT i.id FROM item i, buyer b WHERE i.buyer = b.id AND b.land = 1 AND " + ANSWERS;
    assertThat(isTestedWithItsTable(sql)).isFalse();
    database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT, 0L);
    try {
      // another text, as the plan of the first one may be kept
      assertThat(isTestedWithItsTable(sql + " AND i.id >= 0")).isTrue();
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT,
          GlobalConfiguration.POSTGRESQL_TEMPORARY_FILE_LIMIT.getDefValue());
    }
  }

  @Test
  void anExistsInAnAggregateWithGroupsAndALimit() {
    assertThat(rows("SELECT l.name, count(*) FROM item i, buyer b, land l WHERE i.buyer = b.id AND b.land = l.id AND l.id < 2 AND "
        + NO_OTHER + " GROUP BY l.name ORDER BY l.name")).isEqualTo(rows("SELECT l.name, count(*) FROM (SELECT * FROM item i WHERE " + NO_OTHER
            + ") i, buyer b, land l WHERE i.buyer = b.id AND b.land = l.id AND l.id < 2 GROUP BY l.name ORDER BY l.name"));
    assertThat(rows("SELECT i.id FROM item i, buyer b WHERE i.buyer = b.id AND b.land = 1 AND " + ANSWERS + " LIMIT 2")).hasSize(2);
  }
}
