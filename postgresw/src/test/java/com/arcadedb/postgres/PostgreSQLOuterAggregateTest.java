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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An aggregate inside a subquery whose arguments read only columns of a query further out belongs to that query: PostgreSQL 18
 * computes it there, over the rows of that query (fork issue #372). The language does not compute it there, so it has to refuse
 * the statement and never answer other rows than PostgreSQL. The rows written here are the ones PostgreSQL has to answer, and
 * the server of the test is asked too.
 */
class PostgreSQLOuterAggregateTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE t (f1 int)", "INSERT INTO t VALUES (1), (2)",
      "CREATE TABLE u (g int, v int)", "INSERT INTO u VALUES (1, 10), (1, 20), (2, 30)");

  private static final String S = " FROM (SELECT 1 AS y) AS s";

  private static String rows(final String... values) {
    final StringBuilder out = new StringBuilder("    a|\n");
    for (final String value : values)
      out.append("    ").append(value).append("|\n");
    return out.toString();
  }

  /**
   * PostgreSQL has to answer {@code values} in the column {@code a}. The language has to answer the same rows or fail: with
   * {@code 0A000} when {@code refusal} is true, with any error otherwise. Other rows are the wrong answer of the issue.
   */
  private void outer(final Connection postgres, final Connection arcade, final boolean refusal, final String query,
      final String... values) {
    final String expected = rows(values);
    final String server = answer(postgres, query, false);
    if (!expected.equals(server))
      failures.add(query + "\n  expected of PostgreSQL:\n" + expected + "  PostgreSQL:\n" + server);
    final String language = answer(arcade, query, false);
    if (!language.equals(server) && !language.startsWith(refusal ? "    error 0A000 " : "    error "))
      failures.add(query + "\n  PostgreSQL:\n" + server + "  ArcadeDB (neither these rows nor " + (refusal ? "0A000" : "an error")
          + "):\n" + language);
  }

  /** The statements of the issue, and the other set operations. */
  @Test
  void anOuterAggregateUnderAFromClauseOrASetOperationIsNeverAnotherAnswer() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        // the two statements of the issue: PostgreSQL 18.7 answered one row, 2 and 1
        outer(postgres, arcade, true, "SELECT (SELECT count((SELECT i.f1))" + S + ") AS a FROM t AS i", "2");
        outer(postgres, arcade, true, "SELECT (SELECT 1 UNION SELECT count(i.f1) ORDER BY 1 LIMIT 1) AS a FROM t AS i", "1");
        // the count is 2, over the rows of t, in each operand of each set operation
        outer(postgres, arcade, true, "SELECT (SELECT count(i.f1) UNION ALL SELECT 5 ORDER BY 1 LIMIT 1) AS a FROM t AS i", "2");
        outer(postgres, arcade, true, "SELECT (SELECT 2 INTERSECT SELECT count(i.f1)) AS a FROM t AS i", "2");
        outer(postgres, arcade, true, "SELECT (SELECT 1 EXCEPT SELECT count(i.f1)) AS a FROM t AS i", "1");
        outer(postgres, arcade, true, "SELECT (SELECT count(i.f1) FROM (SELECT 1 AS y) AS s UNION SELECT 9 ORDER BY 1 LIMIT 1) AS a"
            + " FROM t AS i", "2");
        // the aggregate with no set operation and no FROM clause, which fork issue #194 refused already
        outer(postgres, arcade, true, "SELECT (SELECT count(i.f1)) AS a FROM t AS i", "2");
        // two levels down: the aggregate is the one of the query that has t
        outer(postgres, arcade, true, "SELECT (SELECT (SELECT count(i.f1))" + S + ") AS a FROM t AS i", "2");
        outer(postgres, arcade, true, "SELECT (SELECT (SELECT 1 UNION SELECT count(i.f1) ORDER BY 1 LIMIT 1)" + S + ") AS a"
            + " FROM t AS i", "1");
        outer(postgres, arcade, true, "SELECT (SELECT (SELECT count((SELECT i.f1))" + S + ")" + S + ") AS a FROM t AS i", "2");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  /** The outer query has groups, or has the subquery in its HAVING or WHERE clause. */
  @Test
  void anOuterAggregateOfAGroupedQueryIsNeverAnotherAnswer() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        // the count of each group of u: 2 rows have g = 1 and 1 row has g = 2. Which error the language gives is not fixed here.
        outer(postgres, arcade, false, "SELECT (SELECT count((SELECT o.v))" + S + ") AS a FROM u AS o GROUP BY g ORDER BY 1", "1",
            "2");
        outer(postgres, arcade, false, "SELECT (SELECT 0 UNION ALL SELECT count(o.v) ORDER BY 1 DESC LIMIT 1) AS a FROM u AS o"
            + " GROUP BY g ORDER BY 1", "1", "2");
        outer(postgres, arcade, false, "SELECT g AS a FROM u AS o GROUP BY g HAVING (SELECT count(o.v)) > 1 ORDER BY 1", "1");
        outer(postgres, arcade, false, "SELECT g AS a FROM u AS o GROUP BY g HAVING (SELECT count((SELECT o.v))" + S + ") > 1"
            + " ORDER BY 1", "1");
        outer(postgres, arcade, false, "SELECT g AS a FROM u AS o GROUP BY g"
            + " HAVING (SELECT 0 UNION ALL SELECT count(o.v) ORDER BY 1 DESC LIMIT 1) > 1 ORDER BY 1", "1");
        // in WHERE the aggregate of the outer query has no place: PostgreSQL says 42803, and the language fails too
        for (final String query : List.of("SELECT f1 AS a FROM t AS i WHERE (SELECT count(i.f1)) > 0",
            "SELECT f1 AS a FROM t AS i WHERE (SELECT count((SELECT i.f1))" + S + ") > 0",
            "SELECT f1 AS a FROM t AS i WHERE (SELECT 0 UNION ALL SELECT count(i.f1) ORDER BY 1 DESC LIMIT 1) > 0")) {
          final String expected = state(postgres, query);
          final String actual = state(arcade, query);
          if (!"42803".equals(expected) || "00000".equals(actual))
            failures.add(query + "\n  expected: 42803, and an error of the language\n  PostgreSQL: " + expected + "\n  ArcadeDB:   "
                + actual);
        }
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  /** An aggregate that reads a column of the FROM clause of its own query is that query's, and is answered. */
  @Test
  void anAggregateOverTheSubqueryOwnRowsAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : List.of(
            // one row of s for each row of t: 1 and 1
            "SELECT (SELECT count((SELECT s.y))" + S + " WHERE i.f1 > 0) AS a FROM t AS i",
            // the query inside the argument reads both levels: the nearest one, the subquery, has the aggregate
            "SELECT (SELECT count((SELECT s.y + i.f1))" + S + ") AS a FROM t AS i",
            "SELECT (SELECT count(s.y)" + S + " WHERE i.f1 > 0 UNION ALL SELECT 7 ORDER BY 1 LIMIT 1) AS a FROM t AS i",
            // the rows of u of each row of t: 20 for 1 and 30 for 2
            "SELECT f1, (SELECT max(u.v) FROM u WHERE u.g = i.f1) AS a FROM t AS i ORDER BY f1"))
          sameValues(postgres, arcade, query);
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
