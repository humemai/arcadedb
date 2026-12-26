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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code column IN (SELECT ...)} on an indexed column looks up the values of the subquery when they are few (fork issue #856). The
 * records are counted, and each answer is that of the same statement on a table without an index.
 */
class InSubqueryByIndexTest extends TestHelper {
  private static final int ROWS = 2_000;

  @Override
  protected void beginTest() {
    for (final String table : List.of("p", "plain")) {
      run("CREATE TABLE " + table + " (id integer, big bigint, small smallint, name text, code varchar(10), pad char(8), grp integer, sub integer, x integer)");
      if (table.equals("p")) {
        run("ALTER TABLE p ADD PRIMARY KEY (id)");
        for (final String columns : List.of("big", "small", "name", "code", "pad", "grp, sub"))
          run("CREATE INDEX ON p (" + columns + ")");
      }
      run("INSERT INTO " + table + " SELECT g, g * 10::bigint, (g % 400)::smallint, 'n' || g, 'c' || g % 500, 'd' || g, g % 100, g % 7, g "
          + "FROM generate_series(0, " + (ROWS - 1) + ") g");
      run("INSERT INTO " + table + " (id, x) VALUES (5000, -1)");
    }
    run("CREATE TABLE few (v integer, w bigint, t text, c varchar(10), d char(8), n numeric)");
    run("INSERT INTO few VALUES (5, 50, 'n5', 'c5', 'd5', 5.0), (6, 60, 'n6', 'c6', 'd6', 6.5), (NULL, NULL, NULL, NULL, NULL, NULL)");
  }

  /** The condition gives the rows of the table without an index, and reads {@code records} records with those of the subquery. */
  private void reads(final int records, final String where, final Object... parameters) {
    final String sql = "SELECT id, x FROM %s WHERE " + where;
    final List<List<Object>> expected = rows(sql.formatted("plain"), parameters);
    final long before = recordsRead();
    // in the order of a scan too
    assertThat(rows(sql.formatted("p"), parameters)).as(where).isEqualTo(expected);
    assertThat(recordsRead() - before).as("records read by %s", where).isEqualTo(records);
  }

  private void readsAll(final int ofSubquery, final String where, final Object... parameters) {
    reads(ROWS + 1 + ofSubquery, where, parameters);
  }

  @Test
  void theRowsOfTheValuesAreRead() {
    reads(1, "id IN (SELECT 5)");
    reads(2, "id IN (SELECT 5 UNION ALL SELECT 6)");
    reads(2, "id = ANY (SELECT 5 UNION ALL SELECT 6)");
    reads(2, "id = SOME (VALUES (6), (5), (5), (7000))");
    reads(3 + 2, "id IN (SELECT v FROM few)");
    reads(3 + 1, "id IN (SELECT v FROM few WHERE v = $1)", 6);
    reads(150, "id IN (SELECT g FROM generate_series(100, 249) g)");
    reads(2, "id IN (SELECT 5 + mod(g, 2) FROM generate_series(0, 1999) g)");
    reads(2, "id IN (SELECT 5 UNION ALL SELECT 6) AND x = 6");
    reads(1, "id IN (WITH a AS (SELECT 5 AS v) SELECT v FROM a)");
    reads(3, "id IN (SELECT g FROM generate_series(10, 90) g ORDER BY g DESC LIMIT 3)");
    reads(3 + 1, "id IN (SELECT max(v) FROM few)");
  }

  /** Whatever is computed from the rows: groups, an order, a part of them, and a table that a query inside another one reads. */
  @Test
  void allReadsOfTheTableAreLookups() {
    for (final String sql : List.of("SELECT count(*) FROM %s WHERE id IN (SELECT v FROM few)",
        "SELECT grp, sum(x) FROM %s WHERE id IN (SELECT v FROM few) GROUP BY grp ORDER BY grp",
        "SELECT id FROM %s WHERE id IN (SELECT v FROM few) ORDER BY id DESC LIMIT 1", "SELECT id FROM %s WHERE id IN (SELECT v FROM few) LIMIT 1",
        "SELECT id, row_number() OVER (ORDER BY id) FROM %s WHERE id IN (SELECT v FROM few)",
        "SELECT * FROM (SELECT id FROM %s WHERE id IN (SELECT v FROM few)) s ORDER BY id",
        "WITH a AS (SELECT id FROM %s WHERE id IN (SELECT v FROM few)) SELECT a.id, b.id FROM a, a b ORDER BY 1, 2",
        "SELECT v FROM few WHERE EXISTS (SELECT 1 FROM %s WHERE id IN (SELECT 5) AND x = v)")) {
      final List<List<Object>> expected = rows(sql.formatted("plain"));
      final long before = recordsRead();
      assertThat(rows(sql.formatted("p"))).as(sql).isNotEmpty().isEqualTo(expected);
      assertThat(recordsRead() - before).as(sql).isLessThan(20);
    }
  }

  @Test
  void aNullOrNoRowNamesNothing() {
    reads(0, "id IN (SELECT NULL::integer)");
    reads(3, "id IN (SELECT v FROM few WHERE v > 100)");
    reads(3, "id IN (SELECT v FROM few WHERE v IS NULL)");
  }

  @Test
  void manyValuesReadTheTable() {
    readsAll(0, "id IN (SELECT g FROM generate_series(0, 200) g)");
    reads(199, "id IN (SELECT g FROM generate_series(1, 199) g)");
    readsAll(0, "id IN (SELECT g FROM generate_series(0, 1000) g)");
    // more rows than the table has are not looked through
    readsAll(0, "id IN (SELECT 5 FROM generate_series(0, 3000) g)");
    // few values that find more than a fifth of the table
    readsAll(0, "grp IN (SELECT g FROM generate_series(0, 29) g)");
  }

  /** Rows are counted in the index up to some thousand, and estimated by a sample of the table beyond, as for a list. */
  @Test
  @Tag("slow")
  void fewValuesOfManyRowsOfALargeTable() {
    run("CREATE TABLE large (id integer PRIMARY KEY, kind integer)");
    run("INSERT INTO large SELECT g, g % 16 FROM generate_series(0, 119999) g");
    run("CREATE INDEX ON large (kind)");
    long before = recordsRead();
    assertThat(rows("SELECT count(*) FROM large WHERE kind IN (SELECT 3 UNION SELECT 4 UNION SELECT 5)")).containsExactly(List.of(22_500L));
    assertThat(recordsRead() - before).isLessThan(100_000);
    before = recordsRead();
    assertThat(rows("SELECT count(*) FROM large WHERE kind IN (SELECT g FROM generate_series(1, 8) g)")).containsExactly(List.of(60_000L));
    assertThat(recordsRead() - before).isGreaterThanOrEqualTo(120_000);
    // a join that reads the table by its own key goes on doing so
    final String join = "SELECT l.id FROM p JOIN large l ON l.id = p.x WHERE p.id = 20 AND l.kind IN (SELECT 3 UNION SELECT 4)";
    before = recordsRead();
    assertThat(rows(join)).containsExactly(List.of(20));
    assertThat(recordsRead() - before).isEqualTo(2);
  }

  @Test
  void otherConditionsReadTheTable() {
    readsAll(0, "id NOT IN (SELECT 5)");
    readsAll(3, "id NOT IN (SELECT v FROM few)");
    readsAll(0, "id NOT IN (SELECT 5 WHERE false)");
    readsAll(0, "id <> ALL (SELECT 5)");
    readsAll(0, "id = ALL (SELECT 5)");
    readsAll(0, "NOT (id IN (SELECT 5))");
    readsAll(0, "id IN (SELECT 5) OR x = 6");
    readsAll(0, "x IN (SELECT 5)");
    readsAll(0, "sub IN (SELECT 5)");
    readsAll(0, "coalesce(id IN (SELECT 5), false)");
    readsAll(3, "id IN (SELECT n FROM few)");
  }

  @Test
  void theTypesOfTheValues() {
    reads(3 + 2, "id IN (SELECT w / 10 FROM few)");
    reads(3 + 2, "big IN (SELECT v * 10 FROM few)");
    reads(3 + 10, "small IN (SELECT v FROM few)");
    reads(0, "small IN (SELECT 100000)");
    reads(0, "id IN (SELECT 5000000000)");
    reads(3 + 2, "name IN (SELECT t FROM few)");
    reads(3 + 8, "code IN (SELECT t FROM (SELECT replace(t, 'n', 'c') AS t FROM few) f)");
    reads(3 + 8, "code IN (SELECT c FROM few)");
    reads(3 + 2, "name IN (SELECT replace(c, 'c', 'n')::varchar FROM few)");
    reads(3 + 2, "pad IN (SELECT d FROM few)");
    reads(3 + 2, "pad IN (SELECT ('d' || v || '  ')::varchar FROM few)");
    // as text the spaces at the end count
    reads(3, "pad IN (SELECT 'd' || v || '  ' FROM few)");
    reads(3 + 2, "name IN (SELECT ('n' || v || '  ')::char(6) FROM few)");
    // a varchar keeps the spaces that the comparison leaves out, so its index is not asked
    readsAll(3, "code IN (SELECT ('c' || v)::char(6) FROM few)");
  }

  @Test
  void anIndexOfSeveralColumns() {
    reads(6, "grp IN (SELECT 3 UNION SELECT 4) AND sub = 5");
    reads(40, "grp IN (SELECT 3 UNION SELECT 4)");
    reads(2, "grp IN (SELECT 3 UNION SELECT 4) AND id IN (3, 4)");
  }

  /** One value that many rows have: they are more than the scan may leave to an index, or than a range of another column has. */
  @Test
  void oneValueOfManyRows() {
    run("CREATE TABLE states (id integer PRIMARY KEY, state integer)");
    run("INSERT INTO states SELECT g, CASE WHEN g % 10 = 0 THEN g ELSE 1 END FROM generate_series(0, 9999) g");
    run("CREATE INDEX ON states (state)");
    for (final String[] whereAndRead : new String[][] { { "state IN (SELECT 1)", "10000" }, { "state IN (SELECT 20)", "1" },
        { "id BETWEEN 1000 AND 2499 AND state IN (SELECT 1)", "1500" }, { "id BETWEEN 1000 AND 2499 AND state IN (SELECT 1100)", "1" } }) {
      final long before = recordsRead();
      assertThat(rows("SELECT id FROM states WHERE " + whereAndRead[0])).isNotEmpty();
      assertThat(recordsRead() - before).as(whereAndRead[0]).isEqualTo(Long.parseLong(whereAndRead[1]));
    }
  }

  /** With a small table, or few rows left by another term, a subquery that no row may ask for is not run early. */
  @Test
  void aSmallReadStaysAsItIs() {
    assertThat(plan("SELECT v FROM few WHERE v IN (SELECT 5)")).doesNotContain("subquery");
    assertThat(plan("SELECT x FROM p WHERE id = 5 AND big IN (SELECT 5)")).doesNotContain("subquery");
    assertThat(plan("SELECT x FROM p WHERE grp = 5 AND big IN (SELECT 5)")).doesNotContain("subquery");
    reads(0, "id = -1 AND big IN (SELECT 1 / 0 FROM few)");
  }

  @Test
  void theSubqueryRunsOnce() {
    run("CREATE SEQUENCE s");
    // one that is volatile runs when a row asks for it, as before
    for (final String table : List.of("p", "plain"))
      assertThat(rows("SELECT id FROM " + table + " WHERE id IN (SELECT 5 + 0 * nextval('s'))")).containsExactly(List.of(5));
    assertThat(rows("SELECT id FROM p WHERE x > 1000000 AND id IN (SELECT nextval('s'))")).isEmpty();
    // also when a view or a query of a WITH calls it
    run("CREATE VIEW drawn AS SELECT nextval('s') AS n");
    run("CREATE VIEW again AS SELECT n FROM drawn");
    assertThat(rows("SELECT id FROM p WHERE x > 1000000 AND id IN (SELECT n FROM again)")).isEmpty();
    assertThat(rows("WITH a AS (SELECT nextval('s') AS n), b AS (SELECT n FROM a) SELECT id FROM p WHERE x > 1000000 AND id IN (SELECT n FROM b)"))
        .isEmpty();
    assertThat(rows("SELECT nextval('s')")).containsExactly(List.of(3L));
    run("CREATE VIEW five AS SELECT 5 AS n");
    reads(1, "id IN (SELECT n FROM five)");
    final long before = recordsRead();
    assertThat(rows("SELECT count(*) FROM p WHERE id IN (SELECT (random() * 1000)::integer)")).containsExactly(List.of(1L));
    assertThat(recordsRead() - before).isEqualTo(ROWS + 1);
  }

  @Test
  void anErrorOfTheSubqueryIsThatOfTheCondition() {
    for (final String table : List.of("p", "plain"))
      assertThatThrownBy(() -> rows("SELECT id FROM " + table + " WHERE id IN (SELECT 1 / (v - 5) FROM few)"))
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("22012"));
    // no row comes to it
    readsAll(3, "x > 1000000 AND id IN (SELECT 1 / (v - 5) FROM few)");
  }

  @Test
  void aCorrelatedSubqueryIsAskedForEachRow() {
    readsAll(0, "id IN (SELECT x - 1 + g FROM generate_series(1, 1) g WHERE x < 10)");
    // in a query that runs for each row of another one
    final String sql = "SELECT v, (SELECT sum(x) FROM %s WHERE id IN (SELECT 5 UNION SELECT 6) AND x >= v) FROM few ORDER BY v";
    final long before = recordsRead();
    final List<List<Object>> rows = rows(sql.formatted("p"));
    assertThat(recordsRead() - before).isLessThan(30);
    assertThat(rows).isEqualTo(rows(sql.formatted("plain"))).hasSize(3);
  }

  @Test
  void aJoinReadsTheRowsOfTheValues() {
    final String sql = "SELECT a.id, b.id FROM %1$s a JOIN %1$s b ON a.x = b.x WHERE a.id IN (SELECT v FROM few) AND b.name IN (SELECT 'n6')";
    final List<List<Object>> expected = rows(sql.formatted("plain"));
    final long before = recordsRead();
    assertThat(rows(sql.formatted("p"))).isEqualTo(expected).containsExactly(List.of(6, 6));
    assertThat(recordsRead() - before).isEqualTo(3 + 2 + 1);
    final String outer = "SELECT f.v, a.id FROM few f LEFT JOIN %s a ON a.x = f.v AND a.id IN (SELECT 5) ORDER BY 1";
    assertThat(rows(outer.formatted("p"))).isEqualTo(rows(outer.formatted("plain"))).hasSize(3);
  }

  @Test
  void updateAndDeleteReadTheRowsTheyChange() {
    for (final String sql : List.of("UPDATE %s SET id = id + 1000000, x = 0 WHERE id IN (SELECT v FROM few) RETURNING x",
        "UPDATE %s SET grp = 4 WHERE grp IN (SELECT 3 UNION SELECT 4) AND sub = 5 RETURNING id",
        "UPDATE %1$s SET x = 1 WHERE id IN (SELECT id + 1 FROM %1$s WHERE id IN (10, 11)) RETURNING id",
        "UPDATE %s SET x = 2 FROM few WHERE few.v = 5 AND id IN (SELECT 30) RETURNING id",
        "DELETE FROM %s WHERE id IN (SELECT v + 2 FROM few) RETURNING id")) {
      final long before = recordsRead();
      final List<List<Object>> changed = rows(sql.formatted("p"));
      assertThat(recordsRead() - before).as(sql).isLessThan(60);
      assertThat(changed).as(sql).isNotEmpty().isEqualTo(rows(sql.formatted("plain")));
    }
    assertThat(rows("SELECT id, x, grp FROM p ORDER BY id")).isEqualTo(rows("SELECT id, x, grp FROM plain ORDER BY id"));
  }

  @Test
  void theChangesOfTheOpenTransactionAreSeen() {
    database.begin();
    try {
      for (final String table : List.of("p", "plain")) {
        rows("INSERT INTO " + table + " (id, grp, x) VALUES (6000, 3, 1)");
        rows("DELETE FROM " + table + " WHERE id = 5");
        rows("UPDATE " + table + " SET id = 6001 WHERE id = 6");
        rows("UPDATE " + table + " SET x = -7 WHERE id = 7");
      }
      rows("INSERT INTO few (v) VALUES (7), (6000), (6001)");
      final String sql = "SELECT id, x FROM %s WHERE id IN (SELECT v FROM few) ORDER BY id";
      final List<List<Object>> expected = rows(sql.formatted("plain"));
      final long before = recordsRead();
      assertThat(rows(sql.formatted("p"))).isEqualTo(expected).hasSize(3);
      assertThat(recordsRead() - before).isLessThan(30);
    } finally {
      database.rollback();
    }
  }

  @Test
  void aRecursiveQueryReadsTheTableInEachRound() {
    final String fixed = "WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + x FROM r, %s WHERE id IN (SELECT 2) AND n < 9) SELECT n FROM r";
    assertThat(rows(fixed.formatted("p"))).isEqualTo(rows(fixed.formatted("plain"))).hasSize(5);
  }

  @Test
  void thePlanSaysBoth() {
    final String plan = plan("SELECT x FROM p WHERE id IN (SELECT 5)");
    assertThat(plan).contains("SCAN TYPE p (polymorphic), OR FETCH FROM INDEX p (id IN subquery) when the subquery gives few values");
    assertThat(plan("DELETE FROM p WHERE id IN (SELECT 5)")).contains("OR FETCH FROM INDEX p (id IN subquery)");
    // the join reads the table by its own key
    assertThat(plan("SELECT 1 FROM few JOIN p ON p.id = few.v WHERE p.id IN (SELECT 5)")).contains("for each left row").doesNotContain("OR FETCH");
    for (final String where : List.of("id NOT IN (SELECT 5)", "x IN (SELECT 5)", "sub IN (SELECT 5)", "id IN (SELECT 5.0)", "id IN (SELECT nextval('s'))",
        "id IN (SELECT x)")) {
      if (where.contains("nextval"))
        run("CREATE SEQUENCE s");
      assertThat(plan("SELECT x FROM p WHERE " + where)).as(where).contains("SCAN TYPE p").doesNotContain("subquery");
    }
  }

  /** {@code = (SELECT ...)} and {@code = ANY (ARRAY(SELECT ...))} are read as {@code IN (SELECT ...)} is (fork issue #947). */
  @Test
  void oneValueAndAnArrayAreLookedUp() {
    reads(1, "id = (SELECT 5)");
    reads(1, "(SELECT 5) = id");
    reads(1, "id = (SELECT 5) AND x = 5");
    reads(3 + 1, "id = (SELECT v FROM few WHERE v = $1)", 6);
    reads(3 + 1, "id = (SELECT max(w) / 10 FROM few)");
    reads(3 + 1, "name = (SELECT max(t) FROM few)");
    reads(3 + 1, "pad = (SELECT d FROM few WHERE v = 5)");
    reads(6, "grp = (SELECT 3) AND sub IN (5, 6)");
    // no row, NULL, and a value that no row has
    reads(3, "id = (SELECT v FROM few WHERE v > 100)");
    reads(0, "id = (SELECT NULL::integer)");
    reads(0, "id = (SELECT 5000000000)");
    reads(0, "id = ANY (ARRAY(SELECT NULL::integer))");
    reads(3, "id = ANY (ARRAY(SELECT v FROM few WHERE v > 100))");
    reads(3 + 2, "id = ANY (ARRAY(SELECT v FROM few))");
    reads(2, "id = SOME (ARRAY(VALUES (6), (5), (5), (7000)))");
    reads(3 + 2, "id = ANY (ARRAY(SELECT v FROM few)::int[])");
    reads(3 + 2, "id = ANY (ARRAY(SELECT v FROM few)::bigint[])");
    reads(3 + 2, "name = ANY (ARRAY(SELECT t FROM few))");
    reads(3 + 2, "name = ANY (ARRAY(SELECT t FROM few)::text[])");
    reads(3, "id = ANY (ARRAY(SELECT g FROM generate_series(10, 90) g ORDER BY g DESC LIMIT 3))");
  }

  @Test
  void otherComparisonsWithOneValueOrAnArrayReadTheTable() {
    // many values, another type, a cast that can fail or cut, and every other operator
    readsAll(0, "id = ANY (ARRAY(SELECT g FROM generate_series(0, 200) g))");
    readsAll(0, "id = (SELECT 5.0)");
    readsAll(0, "id = ANY (ARRAY(SELECT 5::bigint)::int[])");
    readsAll(3, "name = ANY (ARRAY(SELECT c FROM few)::text[])");
    readsAll(0, "id <> ALL (ARRAY(SELECT 5))");
    readsAll(0, "id < (SELECT 5)");
    assertThat(plan("SELECT x FROM p WHERE id = (SELECT 5) AND big = ANY (ARRAY(SELECT 50::bigint))"))
        .contains("OR FETCH FROM INDEX p (id = subquery, big IN subquery) when the subquery gives few values");
    // each row has another value, and a value of its own time
    for (final String where : List.of("id = (SELECT p.x)", "id = ANY (ARRAY(SELECT p.x))", "id = (SELECT (random() * 0)::integer)"))
      assertThat(plan("SELECT x FROM p WHERE " + where)).as(where).contains("SCAN TYPE p").doesNotContain("OR FETCH");
  }

  /** More than one row for {@code =} and a cast that fails are errors, whether the rows of the table are looked up or not. */
  @Test
  void anErrorOfTheValuesIsRaised() {
    for (final String table : List.of("p", "plain")) {
      assertThatThrownBy(() -> rows("SELECT x FROM " + table + " WHERE id = (SELECT v FROM few)")).as(table)
          .hasMessageContaining("more than one row returned by a subquery used as an expression");
      assertThatThrownBy(() -> rows("SELECT x FROM " + table + " WHERE id = ANY (ARRAY(SELECT 5000000000)::int[])")).as(table)
          .hasMessageContaining("out of range");
    }
  }

  /** A query with a small {@code LIMIT} names the rows of the table that it is joined to. */
  @Test
  void theRowsOfAQueryWithALimitAreLookedUp() {
    final String next = "WITH next AS (SELECT g AS id FROM generate_series(4, 90) g ORDER BY g DESC LIMIT %s) ";
    for (final String join : List.of("SELECT p.id, p.x, next.id FROM p, next WHERE p.id = next.id", "SELECT * FROM p JOIN next ON p.id = next.id",
        "SELECT p.x FROM p, next WHERE next.id = p.id AND p.x > 88",
        "SELECT p.x, n.id FROM p, (SELECT id FROM next LIMIT 3) n WHERE p.id = n.id")) {
      final String sql = next.formatted("3") + join + " ORDER BY 1";
      final List<List<Object>> expected = rows(sql.replaceAll("\\bp\\b", "plain"));
      final long before = recordsRead();
      assertThat(rows(sql)).as(sql).isNotEmpty().isEqualTo(expected);
      assertThat(recordsRead() - before).as(sql).isEqualTo(3);
    }
    // the same row twice, NULL, and rows that the table does not have
    final long before = recordsRead();
    assertThat(rows("SELECT p.id FROM p, (SELECT v FROM (VALUES (5), (5), (NULL), (7000)) t(v) LIMIT 4) n WHERE p.id = n.v")).hasSize(2);
    assertThat(recordsRead() - before).isEqualTo(2);
    // no LIMIT, one that is large for the table, a column without an index, and a table that its own terms look up
    for (final String sql : List.of("SELECT p.x FROM p, (SELECT g AS id FROM generate_series(4, 90) g) n WHERE p.id = n.id",
        "SELECT p.x FROM p, (SELECT g AS id FROM generate_series(4, 90) g LIMIT 1000) n WHERE p.id = n.id",
        "SELECT p.x FROM p, (SELECT g AS id FROM generate_series(4, 90) g LIMIT 3) n WHERE p.x = n.id"))
      assertThat(plan(sql)).as(sql).contains("SCAN TYPE p").doesNotContain("for each left row");
    assertThat(plan("SELECT p.x FROM p, (SELECT g AS id FROM generate_series(4, 90) g LIMIT 3) n WHERE p.id = n.id AND p.grp = 5"))
        .contains("FETCH FROM INDEX p");
  }

  /** An {@code UPDATE} reads each row once more to change it, and a {@code DELETE} twice. */
  @Test
  void writesReadTheRowsThatTheyChange() {
    final String keys = "SELECT g FROM generate_series(10, 90) g ORDER BY g LIMIT 3";
    for (final String where : List.of(" WHERE id = ANY (ARRAY(" + keys + "))", " WHERE id = ANY (ARRAY(" + keys + ")::int[])", " WHERE id = (SELECT 11)")) {
      final int rows = where.contains("ANY") ? 3 : 1;
      changes(rows, "UPDATE p SET x = x + 1" + where);
      changes(rows, "DELETE FROM p" + where);
    }
    final String next = "WITH next AS (SELECT g AS id FROM generate_series(100, 190) g ORDER BY g LIMIT 3) ";
    changes(3, next + "UPDATE p SET x = x + 1 FROM next WHERE p.id = next.id");
    changes(3, next + "DELETE FROM p USING next WHERE p.id = next.id");
  }

  private void changes(final int rows, final String sql) {
    database.transaction(() -> {
      final long before = recordsRead();
      try (final ResultSet answer = database.command("postgresql", sql + (sql.contains(" next") ? " RETURNING p.id" : " RETURNING id"))) {
        assertThat(answer.stream().count()).as(sql).isLessThanOrEqualTo(rows);
      }
      assertThat(recordsRead() - before).as(sql).isLessThanOrEqualTo(4L * rows);
    });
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
