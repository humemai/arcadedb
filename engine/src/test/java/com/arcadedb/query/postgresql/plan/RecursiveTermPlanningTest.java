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
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Subqueries inside each other in the recursive term of a {@code WITH RECURSIVE} that read the rows of the round (fork issue #849).
 * They are planned once and used again, and the rows must still be read again in each round. The answers are those of PostgreSQL 18.
 */
class RecursiveTermPlanningTest extends TestHelper {

  private static final String STATEMENT =
      "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL (WITH w AS (SELECT n FROM r) SELECT w.n + 1 FROM w WHERE w.n < 4 AND @)) "
          + "SELECT count(*) FROM r";

  /** A level of each shape: {@code @} is the level inside, {@code $p} and {@code $q} its names, {@code $o} the name around. */
  private static final String[][] SHAPES = {
      // the level, the innermost one, and the condition over the outermost one
      { "(SELECT max($p.n) FROM w $p JOIN w $q ON $p.n = $q.n AND $p.n >= @)", "(SELECT 0)", "w.n >= @" },
      { "(SELECT max($p.n) FROM w $p WHERE $p.n >= @)", "(SELECT 0)", "w.n >= @" },
      { "(SELECT max($p.n) FROM w $p JOIN w $q ON $p.n = $q.n AND $p.n >= @ WHERE $p.n <= $o.n)", "(SELECT 0)", "w.n >= @" },
      { "EXISTS (SELECT 1 FROM w $p JOIN w $q ON $p.n = $q.n AND @)", "1 = 1", "@" },
      { "EXISTS (SELECT 1 FROM w $p JOIN w $q ON $p.n = $q.n AND @ WHERE $p.n = $o.n)", "1 = 1", "@" },
      { "$o.n IN (SELECT $p.n FROM w $p JOIN w $q ON $p.n = $q.n AND @)", "1 = 1", "@" } };

  private static String statement(final String[] shape, final int levels) {
    String inner = shape[1];
    for (int i = levels; i > 0; i--)
      inner = shape[0].replace("$p", "p" + i).replace("$q", "q" + i).replace("$o", i == 1 ? "w" : "p" + (i - 1)).replace("@", inner);
    return STATEMENT.replace("@", shape[2].replace("@", inner));
  }

  private SelectPlanner planner() {
    return new SelectPlanner(database, Parameters.NONE, BuildMemory.FLOOR_CAP_BYTES);
  }

  private int queriesPlanned(final String sql) {
    final SelectPlanner planner = planner();
    planner.planQuery(StatementParser.parse(sql));
    return planner.queriesPlanned();
  }

  @Test
  @Timeout(120)
  void theQueriesPlannedDoNotMultiplyWithTheDepth() {
    for (final String[] shape : SHAPES) {
      // a subquery planned again at each compilation makes three times as many for one level more
      assertThat(queriesPlanned(statement(shape, 7))).as(shape[0]).isLessThan(200);
      final String deep = statement(shape, 40);
      assertThat(queriesPlanned(deep)).as(shape[0]).isLessThan(3000);
      assertThat(answer(deep)).as(shape[0]).isEqualTo("4");
      for (final int levels : new int[] { 1, 2, 4 })
        assertThat(answer(statement(shape, levels))).as("%s, %d", shape[0], levels).isEqualTo("4");
    }
  }

  /** A plan that is used again reads the rows of each round, and not those of an earlier one. */
  @Test
  void aSubqueryThatIsUsedAgainReadsTheRowsOfEachRound() {
    for (final String sql : new String[] {
        "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL (WITH w AS (SELECT n FROM r) SELECT w.n + 1 FROM w "
            + "JOIN w x ON x.n = w.n AND x.n = (SELECT max(n) FROM w) WHERE w.n < 5)) SELECT count(*), sum(n) FROM r",
        "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL (WITH w AS (SELECT n FROM r) SELECT w.n + 1 FROM w "
            + "JOIN w x ON x.n = w.n AND x.n IN (SELECT n FROM w) AND EXISTS (SELECT 1 FROM w y WHERE y.n = x.n AND y.n IN "
            + "(SELECT n FROM w)) WHERE w.n < 5)) SELECT count(*), sum(n) FROM r",
        "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL (WITH w AS (SELECT n FROM r) SELECT w.n + 1 FROM w WHERE w.n < 5 AND w.n = "
            + "(WITH RECURSIVE s(m) AS (SELECT 1 UNION ALL SELECT s.m + 1 FROM s JOIN w a ON a.n = (SELECT max(n) FROM w) "
            + "AND s.m < a.n) SELECT max(m) FROM s))) SELECT count(*), sum(n) FROM r" })
      try (final ResultSet resultSet = database.query("postgresql", sql)) {
        final Result row = resultSet.next();
        assertThat(row.<Long>getProperty("count")).as(sql).isEqualTo(5L);
        assertThat(((Number) row.getProperty("sum")).longValue()).as(sql).isEqualTo(15L);
      }
  }

  private String answer(final String sql) {
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      return String.valueOf(resultSet.next().<Object>getProperty("count"));
    }
  }
}
