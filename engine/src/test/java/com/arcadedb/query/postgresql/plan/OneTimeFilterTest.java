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
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A condition that reads no column of its query is tested once, before a row is read, as the {@code One-Time Filter} of PostgreSQL
 * (fork issue #797). The answers and the errors are those of PostgreSQL 18.
 */
class OneTimeFilterTest extends TestHelper {
  private static final String FAILS   = "(SELECT 1 / (y - 1) FROM b) = 1";
  private static final String FALSE   = "to_regclass('zz') IS NOT NULL";
  private static final String NO_ROW  = "EXISTS (SELECT 1 FROM b WHERE false)";

  @Override
  protected void beginTest() {
    database.command("postgresql", "CREATE TABLE a (id integer PRIMARY KEY, x integer)").close();
    database.command("postgresql", "CREATE TABLE b (id integer, y integer)").close();
    database.command("postgresql", "CREATE TABLE e (id integer, x integer)").close();
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO a VALUES (1, 0), (2, 1)").close();
      database.command("postgresql", "INSERT INTO b VALUES (1, 1)").close();
    });
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    database.transaction(() -> {
      rows.clear();
      try (final ResultSet resultSet = database.command("postgresql", sql)) {
        while (resultSet.hasNext()) {
          final Result row = resultSet.next();
          rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name)))
              .collect(Collectors.joining("|")));
        }
      }
    });
    return rows;
  }

  private void answers(final String sql, final String... expected) {
    assertThat(rows(sql)).as(sql).containsExactly(expected);
  }

  private void fails(final String sql, final String message) {
    assertThatThrownBy(() -> rows(sql)).as(sql).hasStackTraceContaining(message);
  }

  @Test
  void aTermThatIsNotTrueStopsTheOthers() {
    answers("SELECT id FROM a WHERE 10 / x = 1 AND " + NO_ROW);
    answers("SELECT id FROM a WHERE 10 / x = 1 AND (SELECT count(*) FROM b) = 0");
    answers("SELECT id FROM a WHERE 10 / x = 1 AND 5 IN (SELECT y FROM b)");
    answers("SELECT id FROM a WHERE 10 / x = 1 AND (SELECT NULL::boolean)");
    answers("SELECT count(*), sum(x) FROM a WHERE 10 / x = 1 AND " + FALSE, "0|null");
    answers("SELECT id FROM a WHERE " + FALSE + " AND " + FAILS);
    answers("SELECT id FROM a WHERE x = 1 AND (SELECT y FROM b) = 1 AND " + FALSE);
    answers("SELECT id FROM a WHERE " + NO_ROW + " AND " + FAILS);
    answers("SELECT id FROM a WHERE x >= 0 AND (EXISTS (SELECT 1 FROM b) OR " + FAILS + ") ORDER BY 1", "1", "2");
    answers("SELECT count(*) FROM a WHERE random() < 2 AND x >= 0", "2");
  }

  @Test
  void aTermIsTestedWithoutARow() {
    final String failed = "division by zero";
    fails("SELECT id FROM a WHERE id = 999 AND " + FAILS, failed);
    fails("SELECT id FROM e WHERE " + FAILS, failed);
    fails("SELECT id FROM a WHERE " + FAILS + " AND " + FALSE, failed);
    fails("SELECT a.id FROM a JOIN e ON a.id = e.id WHERE " + FAILS, failed);
    fails("SELECT a.id FROM a JOIN b ON a.id = b.id AND " + FAILS + " WHERE a.id = 999", failed);
    fails("UPDATE a SET x = x WHERE id = 999 AND " + FAILS, failed);
    fails("DELETE FROM a WHERE id = 999 AND " + FAILS, failed);
    // the terms are tested as they are written, whatever they cost
    fails("SELECT id FROM a WHERE " + FAILS + " AND " + NO_ROW, failed);
    // ON comes before WHERE
    answers("SELECT a.id FROM a JOIN b ON a.id = b.id AND " + FALSE + " WHERE " + FAILS);
    fails("SELECT a.id FROM a JOIN b ON a.id = b.id AND " + FAILS + " WHERE " + FALSE, failed);
    // a limit of 0 asks for no row, so for no test either
    answers("SELECT id FROM a WHERE " + FAILS + " LIMIT 0");
    for (final String sql : new String[] { "SELECT id FROM e WHERE " + FAILS + " ORDER BY 1 LIMIT 0",
        "SELECT DISTINCT id FROM e WHERE " + FAILS + " LIMIT 0", "SELECT id FROM e WHERE " + FAILS + " GROUP BY id LIMIT 0",
        "SELECT id FROM e WHERE " + FAILS + " ORDER BY 1 FETCH FIRST 0 ROWS ONLY",
        "SELECT id FROM e WHERE " + FAILS + " ORDER BY 1 LIMIT 0 OFFSET 3",
        "SELECT * FROM (SELECT id FROM e WHERE " + FAILS + " ORDER BY 1 LIMIT 0) t" })
      answers(sql);
  }

  @Test
  void aJoin() {
    answers("SELECT a.id FROM a JOIN b ON a.id = b.id WHERE 10 / a.x = 1 AND " + NO_ROW);
    answers("SELECT a.id FROM a JOIN b ON 10 / a.x = 1 AND " + NO_ROW);
    answers("SELECT a.id FROM a, b WHERE 10 / a.x = 1 AND " + NO_ROW);
    // an outer join keeps its rows
    answers("SELECT a.id, b.y FROM a LEFT JOIN b ON a.id = b.id AND " + FALSE + " ORDER BY 1", "1|null", "2|null");
    answers("SELECT e.id, b.y FROM e LEFT JOIN b ON e.id = b.id AND " + FAILS);
  }

  /** A column name inside an {@code EXISTS} that a table of the join has too is the one of its own table (fork issue #838). */
  @Test
  void anExistsInAJoinReadsItsOwnColumns() {
    answers("SELECT a.id FROM a JOIN b ON a.id = b.id WHERE 10 / a.x = 1 AND EXISTS (SELECT 1 FROM b WHERE y = 999)");
    answers("SELECT a.id FROM a JOIN b ON a.id = b.id WHERE 10 / a.x = 1 AND NOT EXISTS (SELECT 1 FROM b WHERE b.y = 1)");
    answers("SELECT a.id FROM a JOIN b ON a.id = b.id AND EXISTS (SELECT 1 FROM b WHERE y = 999) WHERE 10 / a.x = 1");
    answers("SELECT a.id FROM a JOIN b ON a.id = b.id WHERE EXISTS (SELECT 1 FROM b WHERE y = 1 AND id = a.id)", "1");
    answers("SELECT a.id FROM a LEFT JOIN b ON a.id = b.id WHERE EXISTS (SELECT 1 FROM b c WHERE c.y = b.y)", "1");
    fails("SELECT a.id FROM a JOIN b ON a.id = b.id WHERE 10 / a.x = 1 AND EXISTS (SELECT 1 FROM b c WHERE c.y = b.y + 998)",
        "division by zero");
  }

  @Test
  void aTermOfHaving() {
    answers("SELECT x, count(*) FROM a WHERE 10 / x = 1 GROUP BY x HAVING " + FALSE);
    answers("SELECT count(*) FROM a WHERE 10 / x = 1 HAVING " + FALSE);
    answers("SELECT count(*) FROM a WHERE 10 / x = 1 HAVING " + NO_ROW);
    answers("SELECT count(*) FROM a HAVING " + FALSE);
    answers("SELECT x = 1 AND x > 0 FROM a GROUP BY x = 1 AND x > 0 HAVING x = 1 AND x > 0", "true");
    // a subquery of HAVING that reads a key is tested for each group
    answers("SELECT x FROM a GROUP BY x HAVING EXISTS (SELECT 1 FROM b WHERE b.y = a.x)", "1");
    answers("SELECT x FROM a GROUP BY x HAVING (SELECT max(y) FROM b WHERE b.y = a.x) = 1", "1");
    // the empty grouping set has a row without any input, so its HAVING stays where it is
    answers("SELECT count(*) FROM a GROUP BY GROUPING SETS (()) HAVING to_regclass('a') IS NOT NULL", "2");
  }

  @Test
  void aTermThatIsTakenFromOnIsStillChecked() {
    fails("SELECT * FROM a JOIN b ON nosuch(1) = 1 WHERE false", "nosuch");
    fails("SELECT * FROM a JOIN b ON current_schema() WHERE false", "must be type boolean");
    fails("SELECT * FROM a JOIN b ON (SELECT nosuch FROM b) = 1 WHERE false", "nosuch");
  }

  @Test
  void aConstantIsTestedBeforeTheOtherTerms() {
    for (final String on : new String[] { "1 = 0", "false", "NULL" })
      answers("SELECT * FROM a JOIN b ON " + on + " WHERE " + FAILS);
    answers("SELECT * FROM a, b WHERE NULL AND " + FAILS);
    database.transaction(() -> {
      try (final ResultSet resultSet = database.command("postgresql", "SELECT * FROM a JOIN b ON $1 WHERE " + FAILS, false)) {
        assertThat(resultSet.hasNext()).isFalse();
      }
    });
    fails("SELECT id FROM a WHERE 1 / 0 = 1 AND (SELECT false)", "division by zero");
    // a constant that is more than literals and operators
    for (final String constant : new String[] { "'x' IS NULL", "1 IN (2)", "2 BETWEEN 3 AND 4" }) {
      answers("SELECT * FROM a JOIN b ON " + FAILS + " AND " + constant);
      answers("SELECT id FROM a WHERE " + FAILS + " AND " + constant);
      answers("SELECT x FROM a WHERE " + FAILS + " GROUP BY x HAVING " + constant);
    }
  }

  @Test
  void aSubPlanOfHavingStaysThere() {
    fails("SELECT x FROM a WHERE 10 / x = 1 GROUP BY x HAVING 5 IN (SELECT y FROM b)", "division by zero");
    fails("SELECT x FROM a WHERE 10 / x = 1 GROUP BY x HAVING 5 NOT IN (SELECT y FROM b)", "division by zero");
    answers("SELECT x FROM e GROUP BY x HAVING 1 IN (SELECT 1 / (y - 1) FROM b)");
  }

  @Test
  void withoutFromTheCheapTermsComeFirst() {
    answers("SELECT 1 WHERE CAST(current_schema() AS integer) + 1 > 0 AND current_schema() = 'other'");
    answers("SELECT 1 WHERE " + FAILS + " AND " + NO_ROW);
    fails("SELECT 1 WHERE " + FAILS + " AND " + FALSE, "division by zero");
  }

  @Test
  void aTermOfHavingThatIsAGroupKeyStaysThere() {
    answers("SELECT count(*) FROM a GROUP BY lower('A') HAVING lower('A') = 'a'", "2");
    answers("SELECT count(*) FROM a GROUP BY current_schema() HAVING current_schema() = 'public'", "2");
    answers("SELECT count(*) FROM a GROUP BY current_schema() HAVING current_schema() = 'zz'");
    answers("SELECT count(*) FROM a GROUP BY 1 + 1 HAVING 1 + 1 = 2 AND to_regclass('a') IS NOT NULL", "2");
  }

  @Test
  void aColumnOfAQueryAroundInOnKeepsItsName() {
    database.command("postgresql", "CREATE TABLE c (id integer, k integer)").close();
    database.command("postgresql", "CREATE TABLE o (k integer)").close();
    database.transaction(() -> {
      database.command("postgresql", "INSERT INTO c VALUES (1, 5)").close();
      database.command("postgresql", "INSERT INTO o VALUES (1), (2)").close();
    });
    // a later table of the join has a column of that name, or that alias
    answers("SELECT o.k, (SELECT count(*) FROM a JOIN b ON k = 1 JOIN c ON a.id = c.id) FROM o ORDER BY 1", "1|1", "2|0");
    answers("SELECT k, (SELECT count(*) FROM a JOIN b ON o.k = 1 JOIN c o ON a.id = o.id) FROM o ORDER BY 1", "1|1", "2|0");
    answers("SELECT k, (SELECT count(*) FROM a JOIN b ON o.k = 1 JOIN c AS o ON true) FROM o ORDER BY 1", "1|2", "2|0");
  }

  @Test
  void updateAndDelete() {
    answers("UPDATE a SET x = x WHERE 10 / x = 1 AND " + NO_ROW + " RETURNING id");
    answers("DELETE FROM a WHERE 10 / x = 1 AND " + NO_ROW + " RETURNING id");
    answers("UPDATE a SET x = x WHERE x = 1 AND EXISTS (SELECT 1 FROM b) RETURNING id", "2");
    answers("UPDATE a SET x = x FROM b WHERE a.id = b.id AND 10 / a.x = 1 AND " + NO_ROW + " RETURNING a.id");
  }

  @Test
  void aCorrelatedSubqueryTestsItOnceForEachRun() {
    answers("SELECT o.id, (SELECT count(*) FROM a i WHERE o.x = 9 AND 10 / i.x = 1) FROM a o ORDER BY 1", "1|0", "2|0");
    answers("SELECT o.id, (SELECT count(*) FROM a i WHERE o.x = 1) FROM a o ORDER BY 1", "1|0", "2|2");
    answers("SELECT o.id FROM a o WHERE EXISTS (SELECT 1 FROM b WHERE b.id = o.id) ORDER BY 1", "1");
    answers("SELECT o.id FROM a o WHERE o.id IN (SELECT b.id FROM b WHERE b.y = o.x + 1) ORDER BY 1", "1");
  }

  @Test
  void thePlanSaysSo() {
    final String line = "ONE-TIME FILTER, tested before a row is read";
    for (final String sql : new String[] { "SELECT id FROM a WHERE x = 5 AND to_regclass('a') IS NOT NULL",
        "SELECT id FROM a WHERE " + NO_ROW, "SELECT a.id FROM a JOIN b ON a.id = b.id AND " + FALSE,
        "SELECT x, count(*) FROM a GROUP BY x HAVING " + FALSE, "UPDATE a SET x = x WHERE " + FALSE, "DELETE FROM a WHERE " + FALSE })
      assertThat(plan(sql)).as(sql).contains(line);
    // nothing is tested when HAVING is never true
    assertThat(plan("SELECT x FROM a WHERE " + NO_ROW + " GROUP BY x HAVING false")).doesNotContain(line);
    // the only term is tested once, so no row is filtered
    assertThat(plan("SELECT id FROM a WHERE " + FALSE)).doesNotContain("FILTER WHERE");
    assertThat(plan("SELECT id FROM a WHERE x = 1")).doesNotContain(line);
    assertThat(plan("SELECT o.id FROM a o WHERE EXISTS (SELECT 1 FROM b WHERE b.id = o.id)")).doesNotContain(line);
  }

  private String plan(final String sql) {
    try (final ResultSet resultSet = database.command("postgresql", "EXPLAIN " + sql)) {
      return resultSet.stream().map(row -> row.toJSON().toString()).collect(Collectors.joining());
    }
  }
}
