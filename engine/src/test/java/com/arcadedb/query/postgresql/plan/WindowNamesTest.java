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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The names and the definitions of the {@code WINDOW} clause: a definition is checked when no call uses it, and a subquery does not
 * see the names of the query around it. The errors are those of PostgreSQL 18.
 */
class WindowNamesTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int PRIMARY KEY, i int, tx text)").close();
    database.command("postgresql", "CREATE TABLE v (x int)").close();
    database.command("postgresql", "INSERT INTO t VALUES (1, 1, 'a'), (2, 1, 'b')").close();
    database.command("postgresql", "INSERT INTO v VALUES (1)").close();
  }

  @Test
  void aWindowThatNoCallUsesIsChecked() {
    assertRefused("SELECT id FROM t WINDOW w AS (PARTITION BY nope)", "42703");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY t.nope), w2 AS (w)", "42703");
    assertRefused("SELECT id AS z FROM t WINDOW w AS (ORDER BY z)", "42703");
    assertRefused("SELECT row_number() OVER (ORDER BY id) FROM t WINDOW w AS (ORDER BY nope)", "42703");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY nofn(id))", "42883");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY tx + 1)", "42883");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY row_number() OVER ())", "42P20");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY id ROWS id PRECEDING)", "42P10");
    assertRefused("SELECT id FROM t WINDOW w AS (GROUPS 1 PRECEDING)", "42P20");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY id ROWS UNBOUNDED FOLLOWING)", "42P20");
  }

  @Test
  void alsoInAGroupedQuery() {
    assertRefused("SELECT count(*) FROM t WINDOW w AS (ORDER BY id)", "42803");
    assertRefused("SELECT i FROM t GROUP BY i WINDOW w AS (ORDER BY id)", "42803");
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY count(*))", "42803");
    assertRows("SELECT count(*) FROM t WINDOW w AS (ORDER BY count(*))", 1);
    assertRows("SELECT i FROM t GROUP BY i WINDOW w AS (ORDER BY i + 1)", 1);
  }

  @Test
  void alsoInAQueryInsideAnother() {
    assertRefused("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WINDOW w AS (ORDER BY nope))", "42703");
    assertRefused("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY nope))", "42703");
    assertRefused("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY t.id, nope))", "42703");
    assertRefused("SELECT id FROM t WHERE id IN (SELECT x FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY nope))", "42703");
    assertRefused("SELECT id, (SELECT x FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY nope)) FROM t", "42703");
    assertRefused("SELECT id, unnest(ARRAY[1]) FROM t WINDOW w AS (ORDER BY nope)", "42703");
    assertRefused("SELECT * FROM (SELECT id FROM t WINDOW w AS (ORDER BY nope)) q", "42703");
    assertRefused("INSERT INTO t SELECT 9, 9, 'x' FROM t WINDOW w AS (ORDER BY nope)", "42703");
    assertRefused("CREATE VIEW v2 AS SELECT id FROM t WINDOW w AS (ORDER BY nope)", "42703");
  }

  @Test
  void oneThatIsRightChangesNothing() {
    assertRows("SELECT id FROM t WINDOW w AS (ORDER BY id) ORDER BY id", 2);
    assertRows("SELECT id FROM t WINDOW w AS (PARTITION BY 5 ORDER BY 1, NULL)", 2);
    // what only the language refuses does not matter in a window that is never computed
    assertRows("SELECT id FROM t WINDOW w AS (ORDER BY t)", 2);
    // the columns of the query around it are there
    assertRows("SELECT (SELECT x FROM v WINDOW w AS (ORDER BY t.id)) FROM t", 2);
    assertRows("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY t.id))", 1);
    assertRows("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WINDOW w AS (ORDER BY t.id))", 2);
    assertRows("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WINDOW w AS (ORDER BY t.id) LIMIT 1)", 2);
    assertRows("SELECT id FROM t WHERE id IN (SELECT x FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY t.id))", 1);
    assertRows("SELECT id, (SELECT count(*) FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY t.id)) FROM t", 2);
  }

  @Test
  void aKeyThatOnlyTheLanguageRefusesDoesNotHideAnother() {
    assertRefused("SELECT id FROM t WINDOW w AS (ORDER BY t, nope)", "42703");
  }

  @Test
  void anAggregateInAWindowMakesOneRowForEachOuterRow() {
    database.command("postgresql", "CREATE TABLE many (id int PRIMARY KEY)").close();
    database.command("postgresql", "INSERT INTO many SELECT g FROM generate_series(1, 3000) AS g").close();
    try (final ResultSet rows = database.command("postgresql", "SELECT count(s) AS n FROM (SELECT (SELECT 5 FROM v WHERE v.x = many.id"
        + " WINDOW w AS (ORDER BY count(*))) AS s FROM many) q")) {
      assertThat(rows.next().<Long>getProperty("n")).isEqualTo(3000L);
    }
    // an EXISTS with an aggregate has a row for every outer row, and is not answered as if it had none
    assertRows("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM v WHERE v.x = t.id WINDOW w AS (ORDER BY count(*)))", 2);
  }

  @Test
  void distinctOnReadsTheNames() {
    assertRows("SELECT DISTINCT ON (row_number() OVER w) id FROM t WINDOW w AS (ORDER BY id)", 2);
  }

  @Test
  void aSubqueryDoesNotSeeTheNamesOfTheQueryAround() {
    for (final String over : new String[] { "w", "(w)" }) {
      assertRefused("SELECT id, (SELECT x FROM v ORDER BY row_number() OVER " + over + ") FROM t WINDOW w AS (ORDER BY 1)", "42704");
      assertRefused("SELECT id, (SELECT row_number() OVER " + over + " FROM v) FROM t WINDOW w AS (ORDER BY 1)", "42704");
      assertRefused("SELECT id, array(SELECT x FROM v ORDER BY row_number() OVER " + over + ") FROM t WINDOW w AS (ORDER BY 1)", "42704");
      assertRefused("SELECT id FROM t WINDOW a AS (ORDER BY 1), w AS (ORDER BY (SELECT x FROM v ORDER BY row_number() OVER "
          + over.replace('w', 'a') + "))", "42704");
    }
    assertRows("SELECT row_number() OVER w, (SELECT x FROM v WINDOW w AS (ORDER BY x) ORDER BY row_number() OVER w) FROM t"
        + " WINDOW w AS (ORDER BY id)", 2);
  }

  @Test
  void aClauseThatMayHaveNoWindowFunctionSaysThatFirst() {
    assertRefused("SELECT id FROM t WHERE row_number() OVER w = 1", "42P20");
    assertRefused("SELECT id FROM t WHERE row_number() OVER (w) = 1 WINDOW w AS (ORDER BY id)", "42P20");
    assertRefused("SELECT id FROM t GROUP BY id, row_number() OVER w WINDOW w AS (ORDER BY id)", "42P20");
    assertRefused("SELECT id, (SELECT 1 WHERE row_number() OVER w = 1) FROM t WINDOW w AS (ORDER BY 1)", "42P20");
  }

  private void assertRows(final String sql, final int count) {
    try (final ResultSet rows = database.command("postgresql", sql)) {
      assertThat(rows.stream().count()).as(sql).isEqualTo(count);
    }
  }

  private void assertRefused(final String sql, final String sqlState) {
    final Throwable error = catchThrowable(() -> database.command("postgresql", sql).stream().count());
    assertThat(error).as(sql).isNotNull();
    assertThat(error).as(sql).hasFieldOrPropertyWithValue("sqlState", sqlState);
  }
}
