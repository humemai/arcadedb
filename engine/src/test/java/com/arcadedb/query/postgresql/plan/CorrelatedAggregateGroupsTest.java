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
import com.arcadedb.query.postgresql.plan.join.BuildMemory;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.utility.StallAwareStopwatch;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A correlated aggregate subquery that is computed once for all keys (fork issue #717). The tables are small, so the groups take
 * over from the second key on. Each expected answer is the one PostgreSQL 18.7 gives for the same statements on the same rows.
 */
class CorrelatedAggregateGroupsTest extends TestHelper {
  @Override
  protected void beginTest() {
    for (final String statement : new String[] {
      "CREATE TABLE p (id integer, name text, n numeric, big bigint, f double precision, v varchar, ts timestamp, a "
          + "integer, b integer)",
      "CREATE TABLE l (k integer, s integer, qty numeric, z integer, tag text, d double precision, big bigint, day "
          + "date)",
      "CREATE SEQUENCE sq",
      "INSERT INTO p (id, name, n, big, f, v, ts, a, b) VALUES (1, 'one', 1.00, 9007199254740992, 0, 'ab', "
          + "'2024-01-01 00:00:00', 1, 1), (2, 'two', 2, 9007199254740993, 'NaN', 'cd ', '2024-01-02 00:00:00', 2, 1), (3, "
          + "'three', 3.5, 3, 1.5, 'zz', '2024-01-03 12:00:00', 3, 1), (NULL, 'null', NULL, NULL, NULL, NULL, NULL, NULL, "
          + "NULL), (4, 'four', 4, 4, -0.0, 'ef', '2024-01-04 00:00:00', 1, 2)",
      "INSERT INTO l (k, s, qty, z, tag, d, big, day) VALUES (1, 1, 10, 1, 'ab', -0.0, 9007199254740992, "
          + "'2024-01-01'), (1, 1, 20, 2, 'ab ', 0, 9007199254740992, '2024-01-01'), (2, 1, 5, 1, 'cd', 'NaN', 3, "
          + "'2024-01-02'), (3, 1, 7, 5, 'zz', 1.5, 4, '2024-01-03'), (1, 2, 100, 1, 'q', 2, 5, '2024-01-04'), (99, 1, 1, "
          + "0, 'x', 9, 9, NULL), (NULL, NULL, 1000, 1, NULL, NULL, NULL, NULL)" })
      database.transaction(() -> rows(statement));
  }

  private List<String> rows(final String sql, final Object... parameters) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> text(row.getProperty(name))).collect(Collectors.joining("|")));
      }
    }
    return rows;
  }

  private static String text(final Object value) {
    if (value instanceof BigDecimal decimal)
      return decimal.toPlainString();
    if (value instanceof Boolean bool)
      return bool ? "t" : "f";
    if (value instanceof Collection<?> list)
      return list.stream().map(CorrelatedAggregateGroupsTest::text).collect(Collectors.joining(",", "{", "}"));
    return String.valueOf(value);
  }

  private void assertAnswer(final String sql, final String... expected) {
    assertThat(rows(sql)).as(sql).containsExactlyInAnyOrder(expected);
  }

  private void assertState(final String sql, final String sqlState) {
    assertThatThrownBy(() -> rows(sql)).as(sql).isInstanceOfSatisfying(RuntimeException.class, e -> {
      try {
        assertThat(e.getClass().getMethod("getSqlState").invoke(e)).as(String.valueOf(e.getMessage())).isEqualTo(sqlState);
      } catch (final ReflectiveOperationException noState) {
        throw new AssertionError("no SQLSTATE on " + e, noState);
      }
    });
  }

  @Test
  void aKeyWithNoRowsAndANullKeyGiveTheAggregateOfNoRows() {
    assertAnswer("SELECT name, (SELECT avg(qty) FROM l WHERE l.k = p.id), (SELECT sum(qty) FROM l WHERE l.k = p.id), (SELECT "
        + "min(qty) FROM l WHERE l.k = p.id), (SELECT max(qty) FROM l WHERE l.k = p.id) FROM p",
        "one|43.3333333333333333|130|10|100",
        "two|5.0000000000000000|5|5|5",
        "three|7.0000000000000000|7|7|7",
        "null|null|null|null|null",
        "four|null|null|null|null");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.k = p.id), (SELECT coalesce(sum(qty), 0) FROM l WHERE p.id = "
        + "l.k), (SELECT count(*) + 10 FROM l WHERE l.k = p.id AND l.qty > 6), (SELECT CASE WHEN count(*) = 0 THEN "
        + "'none' ELSE 'some' END FROM l WHERE l.k = p.id) FROM p",
        "one|3|130|13|some",
        "two|1|5|10|some",
        "three|1|7|11|some",
        "null|0|0|10|none",
        "four|0|0|10|none");
  }

  @Test
  void anErrorIsRaisedOnlyForAKeyThatIsAskedFor() {
    assertAnswer("SELECT name, (SELECT sum(10 / z) FROM l WHERE l.k = p.id) FROM p",
        "one|25",
        "two|10",
        "three|2",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT 100 / sum(z) FROM l WHERE l.k = p.id) FROM p",
        "one|25",
        "two|100",
        "three|20",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.id AND 10 / l.z > 0) FROM p",
        "one|130",
        "two|5",
        "three|7",
        "null|null",
        "four|null");
    assertState("SELECT name, (SELECT 1 / count(*) FROM l WHERE l.k = p.id) FROM p", "22012");
    database.transaction(() -> rows("INSERT INTO p (id, name) VALUES (99, 'asked')"));
    assertState("SELECT name, (SELECT sum(10 / z) FROM l WHERE l.k = p.id) FROM p", "22012");
    assertState("SELECT name, (SELECT 100 / sum(z) FROM l WHERE l.k = p.id) FROM p", "22012");
  }

  @Test
  void twoKeysAndJoins() {
    assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.a AND l.s = p.b) FROM p",
        "one|30",
        "two|5",
        "three|7",
        "null|null",
        "four|100");
    assertAnswer("SELECT name, (SELECT sum(x.qty) FROM l x, l y WHERE x.k = p.id AND x.k = y.k AND x.s = y.s) FROM p",
        "one|160",
        "two|5",
        "three|7",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT count(y.k) FROM l x LEFT JOIN l y ON x.qty = y.qty AND y.z = 1 WHERE x.k = p.id) FROM p",
        "one|2",
        "two|1",
        "three|0",
        "null|0",
        "four|0");
  }

  @Test
  void keysOfTwoTypesCompareAsInOneRunForEachKey() {
    assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.n) FROM p",
        "one|130",
        "two|5",
        "three|null",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.qty = p.n * 5) FROM p",
        "one|5",
        "two|10",
        "three|null",
        "null|null",
        "four|20");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.tag = p.v) FROM p",
        "one|1",
        "two|0",
        "three|1",
        "null|0",
        "four|0");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.d = p.f) FROM p",
        "one|2",
        "two|1",
        "three|1",
        "null|0",
        "four|2");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.big = p.big) FROM p",
        "one|2",
        "two|0",
        "three|1",
        "null|0",
        "four|1");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.big = p.f) FROM p",
        "one|0",
        "two|0",
        "three|0",
        "null|0",
        "four|0");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.day = p.ts) FROM p",
        "one|2",
        "two|1",
        "three|0",
        "null|0",
        "four|1");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.d = p.big) FROM p",
        "one|0",
        "two|0",
        "three|0",
        "null|0",
        "four|0");
    assertAnswer("SELECT p.a, count(*), (SELECT sum(qty) FROM l WHERE l.k = p.a) FROM p GROUP BY p.a",
        "null|1|null",
        "3|1|7",
        "2|1|5",
        "1|2|130");
  }

  @Test
  void theShapesThatStayOneRunForEachKey() {
    assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.id HAVING count(*) > 1) FROM p",
        "one|130",
        "two|null",
        "three|null",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.id GROUP BY k) FROM p",
        "one|130",
        "two|5",
        "three|7",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.k = p.id LIMIT 1 OFFSET 0) FROM p",
        "one|3",
        "two|1",
        "three|1",
        "null|0",
        "four|0");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.k = p.id UNION SELECT count(*) FROM l WHERE l.k = p.id) FROM p",
        "one|3",
        "two|1",
        "three|1",
        "null|0",
        "four|0");
    assertAnswer("SELECT name, (SELECT sum(sum(qty)) OVER () FROM l WHERE l.k = p.id) FROM p",
        "one|130",
        "two|5",
        "three|7",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.k < p.id) FROM p",
        "one|0",
        "two|3",
        "three|4",
        "null|0",
        "four|5");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.k = p.id OR l.s = p.b) FROM p",
        "one|6",
        "two|5",
        "three|5",
        "null|0",
        "four|1");
    assertAnswer("SELECT name, (SELECT count(*) FROM l WHERE l.k = p.id AND l.qty > (SELECT min(m.qty) FROM l m WHERE m.k = "
        + "p.id)) FROM p",
        "one|2",
        "two|0",
        "three|0",
        "null|0",
        "four|0");
    assertAnswer("SELECT name, (SELECT count(*) + p.id FROM l WHERE l.k = p.id) FROM p",
        "one|4",
        "two|3",
        "three|4",
        "null|null",
        "four|4");
    assertAnswer("SELECT name, (SELECT sum(t.qty) FROM (SELECT k, qty FROM l) t WHERE t.k = p.id) FROM p",
        "one|130",
        "two|5",
        "three|7",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, x.total FROM p, LATERAL (SELECT sum(qty) AS total FROM l WHERE l.k = p.id) x",
        "one|130",
        "two|5",
        "three|7",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, p.id IN (SELECT max(k) FROM l WHERE l.k = p.id) FROM p",
        "one|t",
        "two|t",
        "three|t",
        "null|null",
        "four|null");
    assertAnswer("SELECT name, ARRAY(SELECT count(*) FROM l WHERE l.k = p.id) FROM p",
        "one|{3}",
        "two|{1}",
        "three|{1}",
        "null|{0}",
        "four|{0}");
    assertAnswer("SELECT name FROM p WHERE p.n * 10 > (SELECT sum(qty) FROM l WHERE l.k = p.id)",
        "two",
        "three");
    assertAnswer("WITH RECURSIVE r (i, t) AS (SELECT 1, 0::numeric UNION ALL SELECT i + 1, t + (SELECT coalesce(sum(qty), 0) "
        + "FROM l WHERE l.k = r.i) FROM r WHERE i < 6) SELECT i, t FROM r",
        "1|0",
        "2|130",
        "3|135",
        "4|142",
        "5|142",
        "6|142");
    assertAnswer("WITH w AS (SELECT k, qty FROM l) SELECT name, (SELECT sum(qty) FROM w WHERE w.k = p.id) FROM p",
        "one|130", "two|5", "three|7", "null|null", "four|null");
  }

  @Test
  void aVolatileFunctionIsCalledForEachKey() {
    assertAnswer("SELECT name, (SELECT count(*) + 0 * nextval('sq') FROM l WHERE l.k = p.id) FROM p",
        "one|3",
        "two|1",
        "three|1",
        "null|0",
        "four|0");
    assertAnswer("SELECT currval('sq')",
        "5");
  }

  @Test
  void aStatementThatWritesReadsItsOwnRowsAsBefore() {
    database.transaction(() -> rows("UPDATE l SET qty = (SELECT sum(x.qty) FROM l x WHERE x.k = l.k)"));
    assertAnswer("SELECT k, s, qty FROM l ORDER BY k, s, qty",
        "1|1|130",
        "1|1|130",
        "1|2|130",
        "2|1|5",
        "3|1|7",
        "99|1|1",
        "null|null|null");
    database.transaction(() -> rows("UPDATE p SET n = (SELECT count(*) FROM l WHERE l.k = p.id)"));
    assertAnswer("SELECT name, n FROM p ORDER BY id",
        "one|3",
        "two|1",
        "three|1",
        "four|0",
        "null|0");
    database.transaction(() -> rows("DELETE FROM l WHERE l.qty >= (SELECT max(x.qty) FROM l x WHERE x.k = l.k)"));
    assertAnswer("SELECT k, s, qty FROM l ORDER BY k, s, qty",
        "null|null|null");
    database.transaction(() -> rows("INSERT INTO l (k, qty) SELECT id, (SELECT count(*) FROM l x WHERE x.k = p.id) FROM p"));
    assertAnswer("SELECT k, qty FROM l ORDER BY k, qty",
        "1|0",
        "2|0",
        "3|0",
        "4|0",
        "null|0",
        "null|null");
  }

  @Test
  void keysThatTheCommonTypeMakesOneAreRunOneByOne() {
    database.transaction(() -> rows("CREATE TABLE d (id integer, f double precision)"));
    database.transaction(() -> rows("CREATE TABLE g (big bigint)"));
    database.transaction(() -> rows("INSERT INTO d VALUES (1, 3), (2, 9007199254740992)"));
    database.transaction(() -> rows("INSERT INTO g VALUES (3), (9007199254740992), (9007199254740993)"));
    assertAnswer("SELECT id, (SELECT count(*) FROM g WHERE g.big = d.f) FROM d", "1|1", "2|2");
  }

  /** Two tables of {@code 20,000} rows that only the outer keys connect, so that their groups are the product of the two. */
  private void twoTablesThatTheKeysConnect() {
    for (final String table : new String[] { "x", "y" }) {
      database.command("postgresql", "CREATE TABLE " + table + " (k integer, cat integer, v integer)");
      database.transaction(() -> rows("INSERT INTO " + table + " SELECT g, g % 10, g FROM generate_series(0, 19999) g"));
      database.command("postgresql", "CREATE INDEX ON " + table + " (k)");
    }
    database.command("postgresql", "CREATE TABLE o (i integer, j integer)");
    database.transaction(() -> rows("INSERT INTO o SELECT g, g + 1 FROM generate_series(0, 1999) g"));
  }

  /** Without its budget the pass tries 400 million pairs, and 40 million in the second query, which gives the groups no row. */
  @Test
  void aPassThatWouldPairTheTablesIsGivenUp() {
    twoTablesThatTheKeysConnect();
    final StallAwareStopwatch watch = StallAwareStopwatch.start();
    final long read = recordsRead("SELECT o.i, (SELECT sum(x.v + y.v) FROM x, y WHERE x.k = o.i AND y.k = o.j) FROM o");
    assertThat(read).isLessThan(100_000L);
    final List<String> sums = new ArrayList<>();
    final List<String> counts = new ArrayList<>();
    for (int i = 0; i < 2000; i++) {
      sums.add(i + "|" + (2 * i + 1));
      counts.add(i + "|0");
    }
    assertThat(rows("SELECT o.i, (SELECT sum(x.v + y.v) FROM x, y WHERE x.k = o.i AND y.k = o.j) FROM o"))
        .containsExactlyInAnyOrderElementsOf(sums);
    assertThat(rows("SELECT o.i, (SELECT count(*) FROM x, y WHERE x.cat = y.cat AND x.v + y.v < 0 AND x.k = o.i AND y.k = o.j) FROM o"))
        .containsExactlyInAnyOrderElementsOf(counts);
    watch.assertGaveUpWithin(60_000, "a pass over the tables from the product of the two");
  }

  /** 2,000 vertices of {@code people}, each with one edge of {@code edge} to a vertex of its own, and the keys 1 to 20 in {@code q}. */
  private void graph(final String edge) {
    for (final String command : new String[] { "CREATE VERTEX TYPE people", "CREATE PROPERTY people.num INTEGER", "CREATE PROPERTY people.town INTEGER",
        "CREATE INDEX ON people (num) UNIQUE", "CREATE VERTEX TYPE cities", "CREATE PROPERTY cities.num INTEGER",
        "CREATE INDEX ON cities (num) UNIQUE", "CREATE EDGE TYPE " + edge, "ALTER TYPE knows CUSTOM source_table = 'people'",
        "ALTER TYPE knows CUSTOM target_table = 'cities'" })
      database.command("sql", command);
    database.transaction(() -> {
      for (int i = 0; i < 2000; i++)
        database.newVertex("people").set("num", i, "town", i % 100).save().newEdge("knows", database.newVertex("cities").set("num", i).save());
    });
    database.command("postgresql", "CREATE TABLE q (id integer)");
    database.transaction(() -> rows("INSERT INTO q SELECT g FROM generate_series(1, 20) g"));
  }

  /** The join that starts at the person with the given number, so it has one row. */
  private static String fromThePerson(final String number) {
    return "SELECT count(*) FROM people v JOIN knows e ON e.source_id = v.rid WHERE v.num = " + number;
  }

  /**
   * The column of the outer row is a constant of the subquery, so the join starts at its vertex as it does with a literal (fork
   * issue #726) and does not read all 2,000 vertices for each of the 20 keys.
   */
  private void assertEachKeyStartsAtItsVertex() {
    final List<String> ones = new ArrayList<>();
    for (int i = 1; i <= 20; i++)
      ones.add(i + "|1");
    final long oneKey = recordsRead(fromThePerson("5"));
    assertThat(oneKey).isLessThan(10L);
    for (final String number : new String[] { "q.id", "q.id + 1" }) {
      final String sql = "SELECT q.id, (" + fromThePerson(number) + ") FROM q";
      assertThat(rows(sql)).containsExactlyInAnyOrderElementsOf(ones);
      assertThat(recordsRead(sql)).isLessThan(20 * (oneKey + 2));
    }
    final String lateral = "SELECT q.id, s.n FROM q, LATERAL (" + fromThePerson("q.id") + ") AS s(n)";
    assertThat(rows(lateral)).containsExactlyInAnyOrderElementsOf(ones);
    assertThat(recordsRead(lateral)).isLessThan(20 * (oneKey + 2));
    // a list is not looked up in the index, with literals neither, so the people are read for each key, but only one of them is walked
    final String list = "SELECT q.id, (SELECT count(*) FROM people v JOIN knows e ON e.source_id = v.rid WHERE v.num IN (q.id)) FROM q";
    assertThat(rows(list)).containsExactlyInAnyOrderElementsOf(ones);
    assertThat(recordsRead(list)).isLessThan(20 * 2_500L);
    // on to the far end of the edge
    final String far = "SELECT q.id, (SELECT sum(c.num) FROM people v JOIN knows e ON e.source_id = v.rid JOIN cities c ON "
        + "c.rid = e.target_id WHERE v.num = q.id) FROM q";
    assertThat(rows(far)).contains("1|1", "20|20").hasSize(20);
    assertThat(recordsRead(far)).isLessThan(200L);
  }

  @Test
  void aSubqueryOverLightweightEdgesStartsAtTheVertexOfTheOuterRow() {
    graph("knows LIGHTWEIGHT");
    assertEachKeyStartsAtItsVertex();
    // a lightweight edge is walked from its source only: from the other end the vertices of the source are walked, as with a literal
    assertThat(rows("SELECT q.id, (SELECT count(*) FROM cities c JOIN knows e ON e.target_id = c.rid WHERE c.num = q.id) FROM q"))
        .hasSize(20).allMatch(row -> row.endsWith("|1"));
  }

  @Test
  void aSubqueryOverEdgeRecordsStartsAtTheVertexOfTheOuterRow() {
    graph("knows");
    assertEachKeyStartsAtItsVertex();
    final String in = "SELECT q.id, (SELECT count(*) FROM cities c JOIN knows e ON e.target_id = c.rid WHERE c.num = q.id) FROM q";
    assertThat(rows(in)).hasSize(20).allMatch(row -> row.endsWith("|1"));
    assertThat(recordsRead(in)).isLessThan(200L);
  }

  /**
   * The order of the run is chosen by the count of the lookup, as with no walk, and not left as written, which would pair the person
   * with all cities before it comes to an edge.
   */
  @Test
  void theOuterRowDoesNotFreezeTheWrittenOrderOfARun() {
    graph("knows LIGHTWEIGHT");
    assertEachKeyWalksFromItsPerson("people v, cities c, knows e");
  }

  /** Edge records are counted, so the run also leaves the person when it is written last. */
  @Test
  void theOuterRowStartsARunAtTheTableWrittenLast() {
    graph("knows");
    assertEachKeyWalksFromItsPerson("cities c, knows e, people v");
  }

  private void assertEachKeyWalksFromItsPerson(final String from) {
    final String sql = "SELECT q.id, (SELECT sum(c.num) FROM " + from + " WHERE e.source_id = v.rid AND c.rid = e.target_id AND "
        + "v.num = q.id) FROM q";
    assertThat(rows(sql)).contains("1|1", "20|20").hasSize(20);
    assertThat(recordsRead(sql)).isLessThan(200L);
  }

  /** The customer of the outer row has one record, as the only row of the settings does: the count of its lookup makes it a start. */
  @Test
  void theCountOfAKeyOfTheOuterRowStillMakesItsTableAStart() {
    for (final String statement : new String[] { "CREATE TABLE settings (id integer PRIMARY KEY, v integer)",
        "CREATE TABLE customers (id integer PRIMARY KEY, name text)",
        "CREATE TABLE orders (id integer PRIMARY KEY, sid integer, cid integer)", "CREATE INDEX ON orders (cid)",
        "CREATE TABLE q (cid integer)" })
      database.command("postgresql", statement);
    database.transaction(() -> {
      rows("INSERT INTO settings VALUES (1, 1)");
      rows("INSERT INTO customers SELECT g, 'c' FROM generate_series(1, 500) g");
      rows("INSERT INTO orders SELECT g, 1, g % 500 + 1 FROM generate_series(1, 5000) g");
      rows("INSERT INTO q SELECT g FROM generate_series(1, 20) g");
    });
    final String sql = "SELECT q.cid, (SELECT count(*) FROM settings s, orders o, customers c WHERE o.sid = s.id AND o.cid = c.id "
        + "AND c.id = q.cid) FROM q";
    assertThat(rows(sql)).contains("1|10", "20|10").hasSize(20);
    assertThat(recordsRead(sql)).isLessThan(1_000L);
  }

  /** A column that is no key binds no start: each key walks the edges itself, and the groups would not walk them once for all. */
  @Test
  void aTableThatIsReadByWalkingVerticesKeepsOneRunForEachKey() {
    graph("knows LIGHTWEIGHT");
    final String sql = "SELECT q.id, (SELECT count(*) FROM people v JOIN knows e ON e.source_id = v.rid WHERE v.town = q.id) FROM q";
    assertThat(rows(sql)).hasSize(20).allMatch(row -> row.endsWith("|20"));
    assertThat(recordsRead(sql)).isGreaterThanOrEqualTo(20 * 2_000L);
  }

  @Test
  void anOuterValueWithNoVertexReadsNothingOfTheEdges() {
    graph("knows LIGHTWEIGHT");
    database.command("postgresql", "CREATE TABLE r (id integer)");
    database.transaction(() -> rows("INSERT INTO r VALUES (NULL), (99999), (-1)"));
    final String sql = "SELECT r.id, (" + fromThePerson("r.id") + ") FROM r";
    assertThat(rows(sql)).containsExactlyInAnyOrder("null|0", "99999|0", "-1|0");
    assertThat(recordsRead(sql)).isLessThan(20L);
  }

  /** The value is compared in the common type of the two, as a literal of its type is. */
  @Test
  void anOuterValueOfAnotherType() {
    graph("knows LIGHTWEIGHT");
    database.command("postgresql", "CREATE TABLE r (b bigint, n numeric, t text)");
    database.transaction(() -> rows("INSERT INTO r VALUES (5, 5.0, '5'), (3000000000, 5.5, 'x')"));
    assertThat(rows("SELECT r.b, (" + fromThePerson("r.b") + ") FROM r")).containsExactlyInAnyOrder("5|1", "3000000000|0");
    assertThat(rows("SELECT r.n, (" + fromThePerson("r.n") + ") FROM r")).containsExactlyInAnyOrder("5.0|1", "5.5|0");
    assertThatThrownBy(() -> rows("SELECT (" + fromThePerson("r.t") + ") FROM r"))
        .hasMessageContaining("operator does not exist: integer = text");
  }

  /** A subquery is planned again while the statement runs, and still reads the table, not the WITH query of its name after it. */
  @Test
  void aLaterWithQueryIsNotReadInPlaceOfTheTable() {
    assertAnswer("WITH a AS (SELECT p.id, (SELECT count(*) FROM l WHERE l.k = p.id) AS n FROM p WHERE p.id < 3), l AS (SELECT 1 AS k) "
        + "SELECT a.id, a.n, l.k FROM a, l", "1|3|1", "2|1|1");
    assertAnswer("WITH a AS (SELECT p.id, (SELECT max(qty) FROM l WHERE l.k < p.id) AS n FROM p WHERE p.id < 4), l AS (SELECT 1 AS k, "
        + "0 AS qty) SELECT a.id, a.n FROM a", "1|null", "2|100", "3|100");
  }

  @Test
  void theSameStatementWithOtherParameters() {
    final String sql = "SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.id AND l.qty > $1) FROM p";
    assertThat(rows(sql, 0)).containsExactlyInAnyOrder("one|130", "two|5", "three|7", "null|null", "four|null");
    assertThat(rows(sql, 6)).containsExactlyInAnyOrder("one|130", "two|null", "three|7", "null|null", "four|null");
  }

  @Test
  void groupsOverTheMemoryCapLeaveOneRunForEachKey() {
    database.transaction(() -> rows("INSERT INTO l (k, qty) SELECT g, 1 FROM generate_series(1000, 11000) g"));
    final String before = System.getProperty(BuildMemory.CAP_PROPERTY);
    System.setProperty(BuildMemory.CAP_PROPERTY, "1");
    try {
      assertAnswer("SELECT name, (SELECT sum(qty) FROM l WHERE l.k = p.id) FROM p", "one|130", "two|5", "three|7", "null|null",
          "four|null");
    } finally {
      if (before == null)
        System.clearProperty(BuildMemory.CAP_PROPERTY);
      else
        System.setProperty(BuildMemory.CAP_PROPERTY, before);
    }
  }

  /** The records that the statement reads. */
  private long recordsRead(final String sql) {
    final long before = (Long) database.getStats().get("readRecord");
    rows(sql);
    return (Long) database.getStats().get("readRecord") - before;
  }

  @Test
  void manyKeysReadTheTableTwiceAndNotOnceForEachKey() {
    database.transaction(() -> rows("INSERT INTO l (k, qty) SELECT g % 500, 1 FROM generate_series(1, 5000) g"));
    database.transaction(() -> rows("INSERT INTO p (id) SELECT g FROM generate_series(100, 599) g"));
    assertThat(recordsRead("SELECT p.id, (SELECT sum(qty) FROM l WHERE l.k = p.id) FROM p")).isLessThan(20_000L);
  }

  @Test
  void fewKeysWithAnIndexAreReadThroughIt() {
    database.transaction(() -> rows("INSERT INTO l (k, qty) SELECT g, 1 FROM generate_series(100, 5099) g"));
    database.command("postgresql", "CREATE INDEX ON l (k)");
    assertThat(recordsRead("SELECT p.name, (SELECT sum(qty) FROM l WHERE l.k = p.id) FROM p")).isLessThan(100L);
  }
}
