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
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The shapes of {@code WITH RECURSIVE} that PostgreSQL 18 refuses with SQLSTATE {@code 42P19} (fork issue #613). The statements and
 * the messages are the ones of PostgreSQL's {@code with.sql} and {@code with.out}.
 */
class RecursiveWithCheckTest extends TestHelper {
  @Override
  protected void beginTest() {
    rows("CREATE TABLE y (a int)");
    rows("INSERT INTO y VALUES (1), (2), (3), (4), (5), (6), (7), (8), (9), (10)");
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        final List<String> cells = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          cells.add(String.valueOf((Object) row.getProperty(name)));
        rows.add(String.join(",", cells));
      }
    }
    return rows;
  }

  /** The statement is refused with 42P19 and this text. */
  private void invalid(final String sql, final String message) {
    assertThatThrownBy(() -> rows(sql)).as(sql).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getSqlState()).as(sql + ": " + e.getMessage()).isEqualTo("42P19");
      assertThat(e.getMessage()).as(sql).isEqualTo(message);
    });
  }

  /** The statement is refused with 0A000 and this text. */
  private void notImplemented(final String sql, final String message) {
    assertThatThrownBy(() -> rows(sql)).as(sql).isInstanceOfSatisfying(PostgreSQLFeatureNotSupportedException.class,
        e -> {
          assertThat(e.getSqlState()).isEqualTo("0A000");
          assertThat(e.getMessage()).as(sql).startsWith(message);
        });
  }

  private static String form(final String name) {
    return "recursive query \"" + name + "\" does not have the form non-recursive-term UNION [ALL] recursive-term";
  }

  @Test
  void aTopLevelOtherThanUnionDoesNotHaveTheForm() {
    for (final String shape : List.of("SELECT 1 INTERSECT SELECT n+1 FROM x", "SELECT 1 INTERSECT ALL SELECT n+1 FROM x",
        "SELECT 1 EXCEPT SELECT n+1 FROM x", "SELECT 1 EXCEPT ALL SELECT n+1 FROM x", "SELECT n FROM x"))
      invalid("WITH RECURSIVE x(n) AS (" + shape + ") SELECT * FROM x", form("x"));
  }

  @Test
  void theNonRecursiveTermDoesNotReadTheName() {
    final String message = "recursive reference to query \"x\" must not appear within its non-recursive term";
    invalid("WITH RECURSIVE x(n) AS (SELECT n FROM x UNION ALL SELECT 1) SELECT * FROM x", message);
    invalid("WITH RECURSIVE x(n) AS ((WITH x1 AS (SELECT 1 FROM x) SELECT * FROM x1) UNION SELECT 0) SELECT * FROM x", message);
  }

  @Test
  void aWithOnTopOfTheUnionDoesNotReadTheName() {
    invalid("WITH RECURSIVE x(n) AS (WITH x1 AS (SELECT 1 FROM x) SELECT 0 UNION SELECT * FROM x1) SELECT * FROM x",
        "recursive reference to query \"x\" must not appear within a subquery");
    invalid("WITH RECURSIVE outermost(x) AS (WITH innermost AS (SELECT 2 FROM outermost) SELECT * FROM innermost"
        + " UNION SELECT * FROM outermost) SELECT * FROM outermost ORDER BY 1",
        "recursive reference to query \"outermost\" must not appear within a subquery");
    // a name that the WITH on top defines itself is not the recursive one
    assertThat(rows("WITH RECURSIVE x(n) AS (WITH x1 AS (SELECT 1 AS n) SELECT 0 UNION SELECT * FROM x1) SELECT * FROM x ORDER BY n"))
        .containsExactly("0", "1");
  }

  @Test
  void theRecursiveTermIsNotReadInsideAnOuterJoin() {
    final String message = "recursive reference to query \"x\" must not appear within an outer join";
    final String anchor = "WITH RECURSIVE x(n) AS (SELECT a FROM y WHERE a = 1 UNION ALL ";
    invalid(anchor + "SELECT x.n+1 FROM y LEFT JOIN x ON x.n = y.a WHERE n < 10) SELECT * FROM x", message);
    invalid(anchor + "SELECT x.n+1 FROM x RIGHT JOIN y ON x.n = y.a WHERE n < 10) SELECT * FROM x", message);
    invalid(anchor + "SELECT x.n+1 FROM x FULL JOIN y ON x.n = y.a WHERE n < 10) SELECT * FROM x", message);
    // the preserved side and an inner join are fine
    assertThat(rows(anchor + "SELECT x.n+1 FROM x LEFT JOIN y ON x.n = y.a WHERE x.n < 3) SELECT * FROM x ORDER BY n"))
        .containsExactly("1", "2", "3");
    assertThat(rows(anchor + "SELECT x.n+1 FROM x JOIN y ON x.n = y.a WHERE x.n < 3) SELECT * FROM x ORDER BY n"))
        .containsExactly("1", "2", "3");
  }

  @Test
  void theRecursiveTermIsNotReadInASubquery() {
    final String message = "recursive reference to query \"x\" must not appear within a subquery";
    invalid("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x WHERE n IN (SELECT * FROM x)) SELECT * FROM x", message);
    invalid("WITH RECURSIVE x(id) AS (VALUES (1) UNION ALL SELECT (SELECT * FROM x) FROM x WHERE id < 5) SELECT * FROM x", message);
    invalid("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x WHERE EXISTS (SELECT 1 FROM x)) SELECT * FROM x", message);
    invalid("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x WHERE 1 < ALL (SELECT n FROM x)) SELECT * FROM x", message);
  }

  @Test
  void theRecursiveTermIsReadOnce() {
    final String message = "recursive reference to query \"foo\" must not appear more than once";
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL (SELECT i+1 FROM foo WHERE i < 10 UNION ALL"
        + " SELECT i+1 FROM foo WHERE i < 5)) SELECT * FROM foo", message);
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL SELECT * FROM (SELECT i+1 FROM foo WHERE i < 10 UNION ALL"
        + " SELECT i+1 FROM foo WHERE i < 5) AS t) SELECT * FROM foo", message);
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL (SELECT i+1 FROM foo WHERE i < 10 INTERSECT"
        + " SELECT i+1 FROM foo WHERE i < 5)) SELECT * FROM foo", message);
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL SELECT a.i FROM foo a, foo b) SELECT * FROM foo", message);
  }

  @Test
  void theRecursiveTermIsNotReadUnderExceptOrIntersectAll() {
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL (SELECT i+1 FROM foo WHERE i < 10 EXCEPT"
        + " SELECT i+1 FROM foo WHERE i < 5)) SELECT * FROM foo",
        "recursive reference to query \"foo\" must not appear within EXCEPT");
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL (SELECT 2 EXCEPT SELECT i FROM foo)) SELECT * FROM foo",
        "recursive reference to query \"foo\" must not appear within EXCEPT");
    invalid("WITH RECURSIVE foo(i) AS (VALUES (1) UNION ALL (SELECT i FROM foo INTERSECT ALL SELECT 2)) SELECT * FROM foo",
        "recursive reference to query \"foo\" must not appear within INTERSECT");
  }

  @Test
  void anAggregateIsNotInTheRecursiveTerm() {
    final String message = "aggregate functions are not allowed in a recursive query's recursive term";
    invalid("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT count(*) FROM x) SELECT * FROM x", message);
    invalid("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT sum(n) FROM x) SELECT * FROM x", message);
  }

  @Test
  void aRecursiveQueryHasNoDecoration() {
    notImplemented("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x ORDER BY 1) SELECT * FROM x",
        "ORDER BY in a recursive query is not implemented");
    notImplemented("WITH RECURSIVE x(n) AS (SELECT 0 UNION SELECT 1 ORDER BY (SELECT n FROM x)) SELECT * FROM x",
        "ORDER BY in a recursive query is not implemented");
    notImplemented("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x LIMIT 10 OFFSET 1) SELECT * FROM x",
        "OFFSET in a recursive query is not implemented");
    notImplemented("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x LIMIT 10) SELECT * FROM x",
        "LIMIT in a recursive query is not implemented");
  }

  @Test
  void aWriteThatReadsItsOwnNameIsRefused() {
    invalid("WITH RECURSIVE t AS (INSERT INTO y SELECT * FROM t) VALUES(FALSE)",
        "recursive query \"t\" must not contain data-modifying statements");
  }

  @Test
  void itemsThatReadEachOtherAreNotImplemented() {
    notImplemented("WITH RECURSIVE x (id) AS (SELECT 1 UNION ALL SELECT id+1 FROM y WHERE id < 5),"
        + " y (id) AS (SELECT 1 UNION ALL SELECT id+1 FROM x WHERE id < 5) SELECT * FROM x",
        "mutual recursion between WITH items is not implemented");
    notImplemented("WITH RECURSIVE a AS (SELECT 1 AS n UNION ALL SELECT n FROM c), b AS (SELECT n FROM a),"
        + " c AS (SELECT n FROM b) SELECT * FROM a", "mutual recursion between WITH items is not implemented");
    // the target of a write is a table, not the item of that name
    assertThat(rows("WITH RECURSIVE x AS (INSERT INTO y VALUES (11) RETURNING a), y AS (SELECT a FROM x)"
        + " SELECT * FROM y")).containsExactly("11");
    // an item that reads only itself, and an item that reads another one without being read by it, are no mutual recursion
    assertThat(rows("WITH RECURSIVE a(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM a WHERE n < 2), b AS (SELECT n FROM a)"
        + " SELECT * FROM b ORDER BY 1")).containsExactly("1", "2");
  }

  @Test
  void theAcceptedShapesStillRun() {
    assertThat(rows("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM x WHERE n < 3) SELECT * FROM x"))
        .containsExactly("1", "2", "3");
    assertThat(rows("WITH RECURSIVE outermost(x) AS (SELECT 1 UNION (WITH innermost AS (SELECT 2) SELECT * FROM outermost"
        + " UNION SELECT * FROM innermost)) SELECT * FROM outermost ORDER BY 1")).containsExactly("1", "2");
    // a name that an inner WITH defines again is not the recursive one
    assertThat(rows("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL (WITH x AS (SELECT 5) SELECT * FROM x)) SELECT * FROM x ORDER BY 1"))
        .containsExactly("1", "5");
    // a query that never reads its own name is an ordinary one, whatever its shape
    assertThat(rows("WITH RECURSIVE x(n) AS (SELECT 1 INTERSECT SELECT 1) SELECT * FROM x")).containsExactly("1");
    assertThat(rows("WITH RECURSIVE x(n) AS (SELECT 1 UNION ALL SELECT count(*) FROM y) SELECT * FROM x ORDER BY 1"))
        .containsExactly("1", "10");
  }
}
