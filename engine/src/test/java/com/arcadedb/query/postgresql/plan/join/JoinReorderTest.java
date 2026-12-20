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
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The order of a run of {@code INNER} joins (fork issue #682): the plan the statement gets, and the same answer as the statement
 * with its tables written in a good order. The tables are shaped like those of TPC-H Q8 and Q9: a fact table that links two
 * dimensions that nothing links to each other.
 */
class JoinReorderTest extends TestHelper {

  @Override
  protected void beginTest() {
    run("CREATE TABLE nation (n_key int PRIMARY KEY, n_name text)");
    run("CREATE TABLE supplier (s_key int PRIMARY KEY, s_nation int, s_name text)");
    run("CREATE TABLE part (p_key int PRIMARY KEY, p_name text)");
    run("CREATE TABLE lineitem (l_id int PRIMARY KEY, l_part int, l_supp int, l_qty int)");
    run("CREATE INDEX ON lineitem (l_supp)");
    run("CREATE TABLE extra (e_id int, e_tag text)");
    run("INSERT INTO nation VALUES (1, 'NL'), (2, 'DE'), (3, 'FR'), (4, 'IT')");
    final StringBuilder suppliers = new StringBuilder();
    for (int i = 1; i <= 4; i++)
      suppliers.append(i > 1 ? ", " : "").append("(").append(i).append(", ").append(i % 3 + 1).append(", 's").append(i).append("')");
    run("INSERT INTO supplier VALUES " + suppliers);
    final StringBuilder parts = new StringBuilder();
    for (int i = 1; i <= 6; i++)
      parts.append(i > 1 ? ", " : "").append("(").append(i).append(", '").append(i % 2 == 0 ? "green" : "red").append(i).append("')");
    run("INSERT INTO part VALUES " + parts);
    final StringBuilder items = new StringBuilder();
    for (int i = 0; i < 60; i++)
      items.append(i > 0 ? ", " : "").append("(").append(i).append(", ").append(i % 6 + 1).append(", ").append(i % 4 + 1)
          .append(", ").append(i % 5).append(")");
    run("INSERT INTO lineitem VALUES " + items);
    run("CREATE TABLE partsupp (ps_part int, ps_supp int, ps_cost int)");
    run("CREATE INDEX ON partsupp (ps_part, ps_supp)");
    final StringBuilder pairs = new StringBuilder();
    for (int part = 1; part <= 6; part++)
      for (int supp = 1; supp <= 4; supp++)
        pairs.append(pairs.length() > 0 ? ", " : "").append("(").append(part).append(", ").append(supp).append(", ").append(part * supp)
            .append(")");
    run("INSERT INTO partsupp VALUES " + pairs);
    run("INSERT INTO extra VALUES (1, 'x'), (2, 'y')");
  }

  private static final String Q9_WRITTEN = "SELECT n.n_name, count(*) AS c, sum(l.l_qty) AS q FROM part p, supplier s, lineitem l, nation n"
      + " WHERE s.s_key = l.l_supp AND p.p_key = l.l_part AND s.s_nation = n.n_key AND p.p_name LIKE 'green%'"
      + " GROUP BY n.n_name ORDER BY n.n_name";
  private static final String Q9_GOOD = "SELECT n.n_name, count(*) AS c, sum(l.l_qty) AS q FROM part p JOIN lineitem l ON p.p_key = l.l_part"
      + " JOIN supplier s ON s.s_key = l.l_supp JOIN nation n ON s.s_nation = n.n_key WHERE p.p_name LIKE 'green%'"
      + " GROUP BY n.n_name ORDER BY n.n_name";

  private static List<Object> row(final Object... values) {
    return java.util.Arrays.asList(values);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<List<Object>> rows(final String sql) {
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      final List<List<Object>> out = new ArrayList<>();
      while (resultSet.hasNext()) {
        final Result result = resultSet.next();
        final List<Object> values = new ArrayList<>();
        for (final String name : result.getPropertyNames())
          values.add(result.getProperty(name));
        out.add(values);
      }
      return out;
    }
  }

  private String plan(final String sql) {
    try (final PostgreSQLResultSet resultSet = (PostgreSQLResultSet) database.query("postgresql", sql)) {
      return resultSet.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
  }

  private static long total(final List<List<Object>> rows, final int column) {
    long sum = 0;
    for (final List<Object> row : rows)
      sum += ((Number) row.get(column)).longValue();
    return sum;
  }

  @Test
  void q9ShapeJoinsThroughTheFactTableInsteadOfPairingTheDimensions() {
    final String plan = plan(Q9_WRITTEN);
    assertThat(plan).doesNotContain("NESTED LOOP INNER ON true").doesNotContain("every pair of rows");
    // the written order starts with part and supplier, which nothing links; the fact table comes second
    assertThat(plan.indexOf("SCAN TYPE lineitem")).isGreaterThan(plan.indexOf("SCAN TYPE part"));
    final List<List<Object>> rows = rows(Q9_WRITTEN);
    assertThat(rows).isEqualTo(rows(Q9_GOOD));
    // the green parts are 2, 4 and 6: half of the 60 lines
    assertThat(total(rows, 1)).isEqualTo(30);
  }

  @Test
  void q8ShapeGivesTheSameAnswerAsTheStatementWithItsJoinsWrittenInOrder() {
    final String written = "SELECT n1.n_name, n2.n_name AS other, count(*) AS c FROM part p, supplier s, lineitem l, nation n1, nation n2"
        + " WHERE p.p_key = l.l_part AND s.s_key = l.l_supp AND s.s_nation = n1.n_key AND n2.n_key = n1.n_key AND p.p_name LIKE 'red%'"
        + " GROUP BY n1.n_name, n2.n_name ORDER BY n1.n_name";
    final String good = "SELECT n1.n_name, n2.n_name AS other, count(*) AS c FROM part p JOIN lineitem l ON p.p_key = l.l_part"
        + " JOIN supplier s ON s.s_key = l.l_supp JOIN nation n1 ON s.s_nation = n1.n_key JOIN nation n2 ON n2.n_key = n1.n_key"
        + " WHERE p.p_name LIKE 'red%' GROUP BY n1.n_name, n2.n_name ORDER BY n1.n_name";
    assertThat(plan(written)).doesNotContain("NESTED LOOP INNER ON true");
    final List<List<Object>> rows = rows(written);
    assertThat(rows).isEqualTo(rows(good));
    assertThat(total(rows, 2)).isEqualTo(30);
  }

  @Test
  void aTableThatNothingLinksIsStillACrossJoin() {
    assertThat(rows("SELECT count(*) FROM nation n, extra e, part p")).containsExactly(row(4L * 2 * 6));
    // extra links to nothing: the other two are joined first and the cross join comes last
    final String sql = "SELECT count(*) FROM extra e, nation n, part p WHERE p.p_key = n.n_key";
    assertThat(rows(sql)).containsExactly(row(2L * 4));
    assertThat(plan(sql)).contains("NESTED LOOP INNER ON true");
  }

  @Test
  void aRunInsideAndOutsideALeftJoin() {
    // a run of four
    final String left = "SELECT count(*) AS c, count(n0.n_key) AS matched FROM lineitem l, supplier s, part p, nation n0"
        + " WHERE s.s_key = l.l_supp AND p.p_key = l.l_part AND n0.n_key = s.s_nation";
    assertThat(rows(left)).containsExactly(row(60L, 60L));
    // a run of three on the preserved side of a LEFT join
    final String outer = "SELECT count(*) AS c, count(n.n_key) AS matched FROM supplier s JOIN lineitem l ON s.s_key = l.l_supp"
        + " JOIN part p ON p.p_key = l.l_part LEFT JOIN nation n ON n.n_key = s.s_nation + 1";
    assertThat(rows(outer)).containsExactly(row(60L, 60L));
    // a run of three on the null supplying side: nation 4 has no supplier and is kept with NULLs
    final String right = "SELECT count(*) AS c, count(s.s_key) AS matched FROM nation n LEFT JOIN (part p JOIN lineitem l"
        + " ON p.p_key = l.l_part JOIN supplier s ON s.s_key = l.l_supp) ON s.s_nation = n.n_key";
    assertThat(rows(right)).containsExactly(row(61L, 60L));
    assertThat(plan(right)).contains("LEFT ON");
  }

  @Test
  void selectStarKeepsTheColumnsInTheOrderTheTablesAreWritten() {
    final String sql = "SELECT * FROM lineitem l, supplier s, nation n WHERE s.s_key = l.l_supp AND n.n_key = s.s_nation AND l.l_id = 7";
    final String plan = plan(sql);
    assertThat(plan.indexOf("lineitem")).as("lineitem is joined last: " + plan).isGreaterThan(plan.indexOf("nation"));
    try (final ResultSet resultSet = database.query("postgresql", sql)) {
      final Result row = resultSet.next();
      assertThat(row.getPropertyNames()).containsExactly("l_id", "l_part", "l_supp", "l_qty", "s_key", "s_nation", "s_name", "n_key",
          "n_name");
      assertThat((Number) row.getProperty("l_id")).isEqualTo(7);
      assertThat((Number) row.getProperty("s_key")).isEqualTo(4);
      assertThat((String) row.getProperty("n_name")).isEqualTo("DE");
      assertThat(resultSet.hasNext()).isFalse();
    }
  }

  @Test
  void aCompositeIndexIsReadByAllTheJoinColumnsItCovers() {
    final String sql = "SELECT count(*) FROM lineitem l JOIN partsupp ps ON ps.ps_part = l.l_part AND ps.ps_supp = l.l_supp"
        + " WHERE l.l_id < 10";
    assertThat(plan(sql)).contains("INDEX NESTED LOOP").contains("probe ps by ps_part, ps_supp")
        .contains("FETCH FROM INDEX partsupp[ps_part, ps_supp] (ps_part = key, ps_supp = key) for each left row");
    assertThat(rows(sql)).containsExactly(row(10L));
  }

  @Test
  void aPrefixOfACompositeIndexServesAJoinOnItsFirstColumnAndTheRestIsAResidual() {
    final String sql = "SELECT count(*) FROM lineitem l JOIN partsupp ps ON ps.ps_part = l.l_part AND ps.ps_cost > l.l_qty"
        + " WHERE l.l_id = 3";
    assertThat(plan(sql)).contains("FETCH FROM INDEX partsupp[ps_part] (ps_part = key) for each left row");
    // line 3 has part 4 and quantity i % 5; a pair of the part costs part * supp for supp 1 to 4
    long expected = 0;
    for (int i = 3; i < 4; i++)
      for (int supp = 1; supp <= 4; supp++)
        if ((i + 1) * supp > i % 5)
          expected++;
    assertThat(rows(sql)).containsExactly(row(expected));
  }

  @Test
  void anIndexThatFitsAsAWholeIsUsedWhenTheWiderOneWouldBeReadByAPrefixOfManyRows() {
    run("CREATE TABLE wide (w_a int, w_b int, w_c int)");
    run("CREATE INDEX ON wide (w_a)");
    run("CREATE INDEX ON wide (w_a, w_b, w_c)");
    run("INSERT INTO wide SELECT ps_part, ps_supp, ps_cost FROM partsupp");
    final String sql = "SELECT count(*) FROM partsupp ps JOIN wide w ON w.w_a = ps.ps_part AND w.w_b = ps.ps_supp";
    assertThat(plan(sql)).contains("INDEX NESTED LOOP").contains("probe w by w_a)");
    assertThat(rows(sql)).containsExactly(row(24L));
  }

  /** A name in {@code ON} is a column of the tables of its own join, also when a table joined later has a column of that name. */
  @Test
  void aNameInOnKeepsItsColumnWhenALaterTableHasOneOfThatName() {
    run("CREATE TABLE ra (a_id int)");
    run("CREATE TABLE rb (b_id int)");
    run("CREATE TABLE rc (c_id int, b_id int, tag int)");
    run("INSERT INTO ra VALUES (1)");
    run("INSERT INTO rb VALUES (1), (2)");
    run("INSERT INTO rc VALUES (1, 7, 5), (2, 8, 5), (3, 9, 5)");
    assertThat(rows("SELECT ra.a_id FROM ra JOIN rb ON ra.a_id = b_id JOIN rc ON rc.c_id = ra.a_id")).containsExactly(row(1));
    // the first ON has no column tag of its own, so it is the one of the query around it, not the one of rc
    run("CREATE TABLE ro (tag int)");
    run("INSERT INTO ro VALUES (2), (5)");
    assertThat(rows("SELECT ro.tag, (SELECT count(*) FROM rc JOIN rb ON rb.b_id = rc.c_id JOIN ra ON ra.a_id <= rb.b_id) AS all_pairs,"
        + " (SELECT count(*) FROM rb JOIN ra ON ra.a_id <= rb.b_id AND rb.b_id = tag JOIN rc ON rc.c_id = rb.b_id) AS own"
        + " FROM ro ORDER BY ro.tag")).containsExactly(row(2, 2L, 1L), row(5, 2L, 0L));
  }

  /** TPC-H Q5: the customers of the nation of a supplier would be a pair of each of them with each supplier there. */
  @Test
  void twoTablesThatOnlyShareAValueAreNotJoinedWhileAKeyLinksAnother() {
    run("CREATE TABLE buyer (b_key int PRIMARY KEY, b_nation int)");
    run("CREATE TABLE sale (o_key int PRIMARY KEY, o_buyer int)");
    run("INSERT INTO buyer VALUES (1, 1), (2, 2), (3, 3), (4, 1), (5, 2), (6, 3)");
    run("INSERT INTO sale SELECT l_id, l_id % 6 + 1 FROM lineitem");
    final String sql = "SELECT n.n_name, count(*) AS c FROM buyer b, sale o, lineitem l, supplier s, nation n"
        + " WHERE b.b_key = o.o_buyer AND l.l_id = o.o_key AND l.l_supp = s.s_key AND b.b_nation = s.s_nation"
        + " AND s.s_nation = n.n_key GROUP BY n.n_name ORDER BY n.n_name";
    final String plan = plan(sql);
    assertThat(plan).doesNotContainPattern("ON \\((\\w+\\.)?[bs]_nation = (\\w+\\.)?[bs]_nation\\) \\(");
    long expected = 0;
    for (int i = 0; i < 60; i++)
      if ((i % 6) % 3 + 1 == (i % 4 + 1) % 3 + 1)
        expected++;
    assertThat(total(rows(sql), 1)).isEqualTo(expected).isPositive();
  }
}
