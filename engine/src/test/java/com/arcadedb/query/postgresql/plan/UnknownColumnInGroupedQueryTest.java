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
 * A name that is no column is that error in a grouped query too, and not a column that is missing from {@code GROUP BY} (fork
 * issue #895). The SQLSTATEs are those of PostgreSQL 18.
 */
class UnknownColumnInGroupedQueryTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE t (id int, a int)").close();
    database.command("postgresql", "CREATE TABLE u (id int, x int)").close();
    database.command("postgresql", "INSERT INTO t VALUES (1, 1), (2, 1)").close();
    database.command("postgresql", "INSERT INTO u VALUES (1, 1)").close();
  }

  @Test
  void inEveryClause() {
    assertRefused("SELECT nope, count(*) FROM t", "42703");
    assertRefused("SELECT nope, count(*) FROM t GROUP BY a", "42703");
    assertRefused("SELECT count(*) FROM t GROUP BY a HAVING nope > 1", "42703");
    assertRefused("SELECT count(*) FROM t GROUP BY a ORDER BY nope", "42703");
    assertRefused("SELECT DISTINCT ON (nope) count(*) FROM t GROUP BY a", "42703");
    assertRefused("SELECT count(*) FROM t WINDOW w AS (ORDER BY nope)", "42703");
    assertRefused("SELECT count(*) OVER w FROM t GROUP BY a WINDOW w AS (ORDER BY nope)", "42703");
    assertRefused("SELECT sum(a) OVER (ORDER BY nope), count(*) FROM t", "42703");
    assertRefused("SELECT a AS z, count(*) FROM t GROUP BY a HAVING z > 1", "42703");
    assertRefused("SELECT a AS z, count(*) FROM t GROUP BY a ORDER BY z + 1", "42703");
    assertRefused("SELECT t.nope, count(*) FROM t", "42703");
    assertRefused("SELECT grouping(nope), count(*) FROM t GROUP BY a", "42703");
    assertRefused("SELECT grouping(id), count(*) FROM t GROUP BY a", "42803");
    assertRefused("SELECT z.a, count(*) FROM t", "42P01");
    assertRefused("SELECT id, count(*) FROM t, u", "42702");
  }

  @Test
  void inASubquery() {
    assertRefused("SELECT (SELECT count(*) + nope FROM u) FROM t", "42703");
    assertRefused("SELECT count(*), (SELECT nope) FROM t GROUP BY a", "42703");
    assertRefused("SELECT count(*), (SELECT max(nope) FROM u) FROM t GROUP BY a", "42703");
    assertRefused("SELECT count(*), (SELECT t.nope FROM u) FROM t GROUP BY a", "42703");
    assertRefused("SELECT count(*) FROM t GROUP BY a HAVING EXISTS (SELECT 1 FROM u WHERE u.x = nope)", "42703");
    // a name of the query around is a column, grouped or not
    assertRefused("SELECT count(*), (SELECT t.id + 0 FROM u) FROM t GROUP BY a", "42803");
    assertRefused("SELECT count(*) FROM t GROUP BY a HAVING EXISTS (SELECT 1 FROM u WHERE u.x = t.id)", "42803");
    assertRows("SELECT a, (SELECT count(*) + a FROM u) FROM t GROUP BY a", 1);
    assertRows("SELECT (SELECT count(*) + a FROM u) FROM t", 2);
  }

  @Test
  void aColumnThatIsThereStaysUngrouped() {
    assertRefused("SELECT id, count(*) FROM t GROUP BY a", "42803");
    // PostgreSQL has no whole row in GROUP BY either
    assertRefused("SELECT t, count(*) FROM t GROUP BY a", "42803");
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
