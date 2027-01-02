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

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.Parameters;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.SelectPlanner;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A join through an edge table starts at the vertex that a key names, in whatever order the tables are written (fork issues #833 and
 * #834). What is checked is the number of records read: 2,000 {@code people} have an edge {@code knows} each to one of 50 {@code cities}.
 */
class WalkOrderTest extends TestHelper {

  private static final String JOINED = " WHERE e.source_id = v.rid AND c.rid = e.target_id AND ";

  private void graph(final String storage) {
    graph(storage, 50);
  }

  private void graph(final String storage, final int cities) {
    graph(storage, storage, cities);
  }

  private void graph(final String storage, final String nearStorage, final int cities) {
    for (final String command : new String[] { "CREATE VERTEX TYPE people", "CREATE PROPERTY people.num INTEGER",
        "CREATE INDEX ON people (num) UNIQUE", "CREATE VERTEX TYPE cities", "CREATE PROPERTY cities.num INTEGER",
        "CREATE INDEX ON cities (num) UNIQUE", "CREATE EDGE TYPE knows" + storage, "ALTER TYPE knows CUSTOM source_table = 'people'",
        "ALTER TYPE knows CUSTOM target_table = 'cities'", "CREATE EDGE TYPE near" + nearStorage,
        "ALTER TYPE near CUSTOM source_table = 'cities'", "ALTER TYPE near CUSTOM target_table = 'cities'" })
      database.command("sql", command);
    database.transaction(() -> {
      rows("INSERT INTO people (num) SELECT g FROM generate_series(0, 1999) g");
      rows("INSERT INTO cities (num) SELECT g FROM generate_series(0, " + (cities - 1) + ") g");
      rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM people v JOIN cities c ON c.num = v.num % " + cities);
      rows("INSERT INTO near (source_id, target_id) SELECT a.rid, b.rid FROM cities a JOIN cities b ON b.num = (a.num + 1) % " + cities);
    });
    database.command("postgresql", "CREATE TABLE q (id integer)");
    database.command("postgresql", "CREATE TABLE names (num integer, name text)");
    database.transaction(() -> {
      rows("INSERT INTO q VALUES (55)");
      rows("INSERT INTO names SELECT g, 'n' || g FROM generate_series(0, 9) g");
    });
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = database.command("postgresql", sql)) {
      while (result.hasNext()) {
        final Result row = result.next();
        rows.add(String.join("|", row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name))).toList()));
      }
    }
    return rows;
  }

  private void assertReads(final String sql, final String answer, final long most) {
    final long before = (Long) database.getStats().get("readRecord");
    final List<String> rows = rows(sql);
    final long read = (Long) database.getStats().get("readRecord") - before;
    assertThat(rows).as(sql).containsExactly(answer);
    assertThat(read).as("records read by " + sql).isLessThanOrEqualTo(most);
  }

  /** The comma lists of the tables in every order. */
  private static List<String> orders(final String... tables) {
    if (tables.length == 1)
      return List.of(tables[0]);
    final List<String> orders = new ArrayList<>();
    for (final String first : tables)
      for (final String rest : orders(List.of(tables).stream().filter(table -> !table.equals(first)).toArray(String[]::new)))
        orders.add(first + ", " + rest);
    return orders;
  }

  private void assertEveryOrderStartsAtTheNamedVertex() {
    for (final String from : orders("people v", "knows e"))
      for (final String key : new String[] { "55", "q.id", "q.id + 0" })
        assertReads("SELECT (SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND v.num = " + key + ") FROM q", "1", 6);
    for (final String from : orders("people v", "knows e", "cities c"))
      for (final String key : new String[] { "55", "q.id", "q.id + 0" })
        assertReads("SELECT (SELECT sum(c.num) FROM " + from + JOINED + "v.num = " + key + ") FROM q", "5", 8);
  }

  @Test
  void aWalkOverLightweightEdgesStartsAtTheNamedVertexInEveryOrder() {
    graph(" LIGHTWEIGHT");
    assertEveryOrderStartsAtTheNamedVertex();
  }

  @Test
  void aWalkOverEdgeRecordsStartsAtTheNamedVertexInEveryOrder() {
    graph("");
    assertEveryOrderStartsAtTheNamedVertex();
    assertReads("SELECT count(*) FROM knows e JOIN people v ON e.source_id = v.rid WHERE v.num = 55", "1", 4);
  }

  /** The ends of the edges refer to the key of the table, and both are the same table. */
  @Test
  void aWalkOverEdgesWhoseEndsAreKeysStartsAtTheNamedVertexInEveryOrder() {
    for (final String command : new String[] { "CREATE TABLE person (id integer PRIMARY KEY)",
        "CREATE TABLE follows (source_id integer NOT NULL REFERENCES person (id), target_id integer NOT NULL REFERENCES person (id), PRIMARY KEY (source_id, target_id))" })
      database.command("postgresql", command);
    database.transaction(() -> {
      rows("INSERT INTO person SELECT g FROM generate_series(0, 1999) g");
      rows("INSERT INTO follows SELECT g, (g + 1) % 2000 FROM generate_series(0, 1999) g");
    });
    for (final String from : orders("person a", "follows f", "person b"))
      assertReads("SELECT b.id FROM " + from + " WHERE f.source_id = a.id AND b.id = f.target_id AND a.id = 55", "56", 10);
  }

  /** The tables are written in the order of the walk, but the join of the last two is the right input of the first join. */
  @Test
  void parenthesesDoNotEndTheWalk() {
    graph(" LIGHTWEIGHT");
    assertReads("SELECT sum(c.num) FROM people v JOIN (knows e JOIN cities c ON e.target_id = c.rid) ON e.source_id = v.rid WHERE v.num = 55",
        "5", 6);
  }

  /** From the end that is written last, against the direction of the edges: 40 people know the city. */
  @Test
  void aWalkStartsAtTheNamedVertexOfTheOtherEnd() {
    graph("");
    for (final String from : orders("people v", "knows e", "cities c"))
      assertReads("SELECT sum(v.num) FROM " + from + JOINED + "c.num = 5", "39200", 100);
  }

  /** A fifth of the people know the city: a scan of lightweight edges walks from all people, and is no cheaper than that. */
  @Test
  void aWalkOverManyLightweightEdgesIsNoScanOfThem() {
    graph(" LIGHTWEIGHT", 5);
    for (final String from : orders("people v", "knows e", "cities c"))
      assertReads("SELECT count(*) FROM " + from + JOINED + "c.num = 3", "400", 1_300);
  }

  /** The three admins have three of the 2,003 edges, which the average over the admins alone does not say. */
  @Test
  void aNamedVertexOfASmallSubtypeStartsTheWalk() {
    graph("");
    database.command("sql", "CREATE VERTEX TYPE admins EXTENDS people");
    database.transaction(() -> {
      rows("INSERT INTO admins (num) SELECT g FROM generate_series(5000, 5002) g");
      rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM admins v JOIN cities c ON c.num = v.num % 50");
    });
    for (final String from : orders("admins v", "knows e"))
      assertReads("SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND v.num = 5001", "1", 10);
  }

  /** With both ends named, the walk starts where it is expected to pass fewer edges. */
  @Test
  void ofTwoNamedVerticesTheOneWithFewerEdgesStarts() {
    graph("");
    for (final String from : orders("people v", "knows e", "cities c"))
      assertReads("SELECT count(*) FROM " + from + JOINED + "c.num = 5 AND v.num = 55", "1", 10);
  }

  /** A table that is no part of the walk comes after it: between two steps it would end the walk, and all edges would be read. */
  @Test
  void anotherTableDoesNotInterruptTheWalk() {
    graph(" LIGHTWEIGHT");
    for (final String from : orders("people v", "knows e", "cities c", "near f", "names n"))
      assertReads("SELECT count(*) || n.name FROM " + from + JOINED + "f.source_id = c.rid AND n.num = c.num AND n.name <> 'x' "
          + "AND v.num = 55 GROUP BY n.name", "1n5", 20);
  }

  /** From the city, 10 edges to people are walked. From the person, the city is looked up and all 200 rows of near are read: 205 records. */
  @Test
  void theNamedVertexFromWhichLessIsReadStarts() {
    graph("", 200);
    for (final String from : orders("people v", "knows e", "cities c", "near f"))
      assertReads("SELECT count(*) FROM " + from + JOINED + "f.source_id = c.rid AND v.num = 55 AND c.num = 55", "1", 20);
  }

  /** The person has 3,000 edges, and one edge is named too: all edges have one end for a person on the average, so only a count is sure. */
  @Test
  void anEdgeThatAKeyNamesStartsBeforeAVertexWithManyEdges() {
    graph("");
    database.command("sql", "CREATE PROPERTY knows.uid INTEGER");
    database.command("sql", "CREATE INDEX ON knows (uid) UNIQUE");
    database.transaction(() -> rows("INSERT INTO knows (source_id, target_id, uid) SELECT v.rid, c.rid, g FROM generate_series(0, 2999) g "
        + "JOIN people v ON v.num = 55 JOIN cities c ON c.num = g % 50"));
    for (final String from : orders("people v", "knows e"))
      assertReads("SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND v.num = 55 AND e.uid = 7", "1", 4);
    for (final String from : orders("people v", "knows e", "cities c", "near f"))
      assertReads("SELECT sum(c.num) FROM " + from + JOINED + "f.source_id = c.rid AND v.num = 55 AND e.uid = 7", "7", 10);
  }

  /**
   * The person has 3,000 edges to 50 cities, and the join goes on from the cities (fork issue #878). The edges are read once each, and
   * each city and its edges once, not once for each edge that leads to it.
   */
  @ParameterizedTest
  @ValueSource(strings = { "", " LIGHTWEIGHT" })
  void aVertexWithManyEdgesToFewOthersReadsEachOfThemOnce(final String storage) {
    graph(storage);
    final long most = storage.isEmpty() ? 3_250 : 170;
    database.transaction(() -> rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM generate_series(0, 2999) g "
        + "JOIN people v ON v.num = 55 JOIN cities c ON c.num = g % 50"));
    for (final String from : orders("people v", "knows e", "cities c", "near f")) {
      assertReads("SELECT count(*) FROM " + from + JOINED + "f.source_id = c.rid AND v.num = 55", "3001", most);
      assertReads("SELECT count(*) FROM " + from + JOINED + "f.source_id = c.rid AND v.num = 55 AND c.num % 2 = 0", "1500", most);
    }
    assertReads("SELECT count(*) || '|' || count(f.source_id) FROM people v JOIN knows e ON e.source_id = v.rid JOIN cities c ON "
        + "c.rid = e.target_id LEFT JOIN near f ON f.source_id = c.rid AND c.num < 25 WHERE v.num = 55", "3001|1501", most);
  }

  /** What a step of a walk remembers has a limit. The rows of a vertex that do not fit are read each time, the others are remembered. */
  @Test
  void aWalkGoesOnWhenItCannotRememberARow() {
    graph("");
    database.transaction(() -> {
      rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM generate_series(0, 299) g "
          + "JOIN people v ON v.num = 55 JOIN cities c ON c.num = CASE WHEN g > 290 THEN 0 ELSE g % 50 END");
      rows("INSERT INTO near (source_id, target_id) SELECT a.rid, b.rid FROM generate_series(1, 500) g JOIN cities a ON a.num = 0 "
          + "JOIN cities b ON b.num = 1");
    });
    final List<Long> read = new ArrayList<>();
    for (final long cap : new long[] { 800, 160_000, 16_000_000 }) {
      final long before = (Long) database.getStats().get("readRecord");
      try (final ResultSet result = new SelectPlanner(database, Parameters.NONE, cap).planQuery(StatementParser.parse(
          "SELECT count(*) AS n FROM people v, knows e, cities c, near f" + JOINED + "f.source_id = c.rid AND v.num = 55")).execute(database)) {
        assertThat((Object) result.next().getProperty("n")).as("cap " + cap).isEqualTo(301L + 15 * 500);
      }
      read.add((Long) database.getStats().get("readRecord") - before);
    }
    // 15 edges lead to the city with 501 edges, which does not fit the second limit
    assertThat(read.get(0)).as("with nothing remembered").isGreaterThan(9_000);
    assertThat(read.get(1)).as("with the 49 other cities remembered").isBetween(7_500L, 8_200L);
    assertThat(read.get(2)).as("with all cities remembered").isLessThan(1_100);
  }

  /** A condition with a side effect is evaluated for each edge that leads to the city, not once for the city. */
  @Test
  void aVolatileConditionIsEvaluatedForEachRow() {
    graph("");
    rows("CREATE SEQUENCE calls");
    database.transaction(() -> rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM generate_series(0, 299) g "
        + "JOIN people v ON v.num = 55 JOIN cities c ON c.num = g % 50"));
    assertThat(rows("SELECT count(*) FROM people v JOIN knows e ON e.source_id = v.rid JOIN cities c ON c.rid = e.target_id "
        + "AND c.num + 0 * nextval('calls') >= 0 WHERE v.num = 55")).containsExactly("301");
    assertThat(rows("SELECT nextval('calls')")).containsExactly("302");
  }

  /** The index on the kind is not unique and finds 3 edges, while the person has 3,000: the average would be 3 as well. */
  @Test
  void aLookupThatFindsAFewEdgesStartsBeforeAVertexWithManyEdges() {
    graph("");
    database.command("sql", "CREATE PROPERTY knows.kind STRING");
    database.command("sql", "CREATE INDEX ON knows (kind) NOTUNIQUE");
    database.transaction(() -> rows("INSERT INTO knows (source_id, target_id, kind) SELECT v.rid, c.rid, CASE WHEN g < 3 THEN 'x' ELSE 'y' END "
        + "FROM generate_series(0, 2999) g JOIN people v ON v.num = 55 JOIN cities c ON c.num = g % 50"));
    for (final String from : orders("people v", "knows e"))
      assertReads("SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND v.num = 55 AND e.kind = 'x'", "3", 10);
    for (final String from : orders("people v", "knows e", "cities c"))
      assertReads("SELECT sum(c.num) FROM " + from + JOINED + "v.num = 55 AND e.kind = 'x'", "3", 15);
  }

  /** A walk reads the edges of each of the people on its own: many of them are joined by a scan of the edges, one is not. */
  @Test
  void aLongListOfKeysIsNoStartOfAWalk() {
    graph("");
    database.transaction(() -> {
      rows("INSERT INTO people (num) SELECT g FROM generate_series(2000, 5999) g");
      rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM people v JOIN cities c ON c.num = v.num % 50");
    });
    final String list = String.join(", ", IntStream.range(0, 3000).mapToObj(String::valueOf).toList());
    for (final String from : orders("people v", "knows e")) {
      final String sql = "SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND v.num IN (";
      assertThat(plan(sql + list + ")")).as(from).contains("HASH JOIN").doesNotContain("TRAVERSE");
      assertThat(rows(sql + list + ")")).containsExactly("5000");
      assertThat(plan(sql + "1, 2, 3)")).as(from).contains("TRAVERSE");
      assertReads("SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND v.num = 55", "2", 6);
    }
  }

  /**
   * 6,000 people, and near is lightweight while knows has records (fork issue #878). The walk from 3,000 people reads their edges, a
   * city for each of them and the edges of that city again, so the scan of knows reads less. From 400 people the walk reads less.
   */
  @Test
  void aLongListOfKeysIsNoStartOfAWalkBesideLightweightEdges() {
    graph("", " LIGHTWEIGHT", 50);
    database.transaction(() -> {
      rows("INSERT INTO people (num) SELECT g FROM generate_series(2000, 5999) g");
      rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM people v JOIN cities c ON c.num = v.num % 50 WHERE v.num >= 2000");
    });
    for (final String from : orders("people v", "knows e", "cities c", "near f")) {
      final String sql = "SELECT count(*) FROM " + from + JOINED + "f.source_id = c.rid AND v.num IN (";
      assertReads(sql + numbers(3000) + ")", "3000", 13_000);
      assertReads(sql + numbers(400) + ")", "400", 1_900);
    }
  }

  /** Five people with 1,200 edges each: the list names 200 keys and the equality one, which is what counts (fork issue #878). */
  @Test
  void ofTwoConditionsOnTheKeyTheOneWithFewerKeysIsCounted() {
    for (final String command : new String[] { "CREATE VERTEX TYPE people", "CREATE PROPERTY people.num INTEGER",
        "CREATE INDEX ON people (num) UNIQUE", "CREATE VERTEX TYPE cities", "CREATE EDGE TYPE knows",
        "ALTER TYPE knows CUSTOM source_table = 'people'", "ALTER TYPE knows CUSTOM target_table = 'cities'" })
      database.command("sql", command);
    database.command("sql", "CREATE PROPERTY cities.num INTEGER");
    database.transaction(() -> {
      rows("INSERT INTO people (num) SELECT g FROM generate_series(0, 4) g");
      rows("INSERT INTO cities (num) SELECT g FROM generate_series(0, 49) g");
      rows("INSERT INTO knows (source_id, target_id) SELECT v.rid, c.rid FROM generate_series(0, 5999) g "
          + "JOIN people v ON v.num = g % 5 JOIN cities c ON c.num = g % 50");
    });
    final String list = "v.num IN (" + numbers(200) + ")";
    // the records are read once, for their undeclared properties (fork issue #1096)
    rows("SELECT 1 FROM people LIMIT 0");
    for (final String from : orders("people v", "knows e"))
      for (final String keys : new String[] { list + " AND v.num = 3", "v.num = 3 AND " + list })
        assertReads("SELECT count(*) FROM " + from + " WHERE e.source_id = v.rid AND " + keys, "1200", 1_300);
  }

  private static String numbers(final int count) {
    return String.join(", ", IntStream.range(0, count).mapToObj(String::valueOf).toList());
  }

  private String plan(final String sql) {
    try (final ResultSet result = database.query("postgresql", sql)) {
      return result.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
  }

  /** 1,000 people are named and one city, which 40 people know. */
  @Test
  void aListOfKeysIsAsManyRowsAsItHasValues() {
    graph("");
    final String list = String.join(", ", IntStream.range(0, 1000).mapToObj(String::valueOf).toList());
    for (final String from : orders("people v", "knows e", "cities c"))
      // the list is not looked up in the index, so the people are read, but not their edges
      assertReads("SELECT count(*) FROM " + from + JOINED + "c.num = 5 AND v.num IN (" + list + ")", "20", 2_100);
  }

  /** The city has a lookup of its own, which ends a walk that comes from the person: all 2,000 rows of near would be read. */
  @Test
  void anExpressionOfTheOuterRowIsTheLookupThatThePlanTakes() {
    graph("", 2_000);
    for (final String from : orders("people v", "knows e", "cities c", "near f"))
      for (final String key : new String[] { "55", "q.id", "(q.id + 0)::integer" })
        assertReads("SELECT (SELECT count(*) FROM " + from + JOINED + "f.source_id = c.rid AND v.num = 55 AND c.num = " + key + ") FROM q",
            "1", 12);
  }

  @Test
  void withNoNamedVertexALightweightEdgeTableIsNoTableOfOneRow() {
    graph(" LIGHTWEIGHT");
    for (final String from : orders("people v", "knows e", "cities c"))
      assertReads("SELECT count(*) FROM " + from + JOINED + "c.num >= 0", "2000", 6200);
  }
}
