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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The join order when the keys are {@code CREATE UNIQUE INDEX} indexes and no constraints: such an index says as much about how many
 * rows a join leaves as a {@code PRIMARY KEY} does. The tables are shaped like those of TPC-H Q5, where the customers and the
 * suppliers of a nation pair up many to many.
 */
class JoinUniqueIndexTest extends TestHelper {
  private static final String Q5 = "SELECT count(*) AS c FROM customer c, orders o, lineitem l, supplier s, nation n, region r"
      + " WHERE c.c_key = o.o_cust AND l.l_order = o.o_key AND l.l_supp = s.s_key AND c.c_nation = s.s_nation"
      + " AND s.s_nation = n.n_key AND n.n_region = r.r_key AND r.r_name = 'ASIA'";

  @Override
  protected void beginTest() {
    run("CREATE TABLE region (r_key int, r_name text)");
    run("CREATE TABLE nation (n_key int, n_region int)");
    run("CREATE TABLE supplier (s_key int, s_nation int)");
    run("CREATE TABLE customer (c_key int, c_nation int)");
    run("CREATE TABLE orders (o_key int, o_cust int)");
    run("CREATE TABLE lineitem (l_key int, l_order int, l_supp int)");
    run("CREATE UNIQUE INDEX ON region (r_key)");
    run("CREATE UNIQUE INDEX ON nation (n_key)");
    run("CREATE UNIQUE INDEX ON supplier (s_key)");
    run("CREATE UNIQUE INDEX ON customer (c_key)");
    run("CREATE UNIQUE INDEX ON orders (o_key)");
    run("CREATE INDEX ON supplier (s_nation)");
    run("CREATE INDEX ON customer (c_nation)");
    run("CREATE INDEX ON orders (o_cust)");
    run("CREATE INDEX ON lineitem (l_supp)");
    run("INSERT INTO region VALUES (1, 'ASIA')");
    database.transaction(() -> {
      for (int i = 0; i < 5; i++)
        run("INSERT INTO nation VALUES (" + i + ", 1)");
      for (int i = 0; i < 20; i++)
        run("INSERT INTO supplier VALUES (" + i + ", " + i % 5 + ")");
      for (int i = 0; i < 100; i++)
        run("INSERT INTO customer VALUES (" + i + ", " + i % 5 + ")");
      for (int i = 0; i < 300; i++)
        run("INSERT INTO orders VALUES (" + i + ", " + i % 100 + ")");
      for (int i = 0; i < 600; i++)
        run("INSERT INTO lineitem VALUES (" + i + ", " + i % 300 + ", " + i % 20 + ")");
    });
  }

  @Test
  void theFactTableComesBeforeTheTableThatOnlySharesAValue() {
    assertThatTheCustomersComeLast();
  }

  @Test
  void aPartialUniqueIndexIsNoKeyOfTheWholeTable() {
    // one customer of each nation among the first five: unique there only
    run("CREATE UNIQUE INDEX ON customer (c_nation) WHERE c_key < 5");
    assertThatTheCustomersComeLast();
  }

  private void assertThatTheCustomersComeLast() {
    final String plan;
    try (final PostgreSQLResultSet resultSet = (PostgreSQLResultSet) database.query("postgresql", Q5)) {
      plan = resultSet.getExecutionPlan().orElseThrow().prettyPrint(0, 2);
    }
    // customer is joined by both its conditions, after the orders
    assertThat(plan).containsPattern("ON \\(c\\.c_key = o\\.o_cust\\) AND \\(c\\.c_nation = s\\.s_nation\\)");
    // the supplier of every line is of the nation of its customer
    try (final ResultSet resultSet = database.query("postgresql", Q5)) {
      assertThat(((Number) resultSet.next().getProperty("c")).longValue()).isEqualTo(600);
    }
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }
}
