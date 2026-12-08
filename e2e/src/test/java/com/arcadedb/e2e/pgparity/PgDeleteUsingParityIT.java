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
package com.arcadedb.e2e.pgparity;

import com.arcadedb.query.postgresql.corpus.Values;
import com.arcadedb.query.postgresql.corpus.WriteOutcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DELETE ... USING} and {@code UPDATE ... FROM} with {@code RETURNING} (fork issue #245): the same {@code CREATE TABLE} and
 * {@code INSERT} texts make the tables on the {@code postgresql} language and on a real PostgreSQL 18, then each write runs on both
 * sides in a transaction that is rolled back, with checks after it. Nothing is recorded in a file: the two outcomes of one run have
 * to be equal.
 */
class PgDeleteUsingParityIT {
  private static final List<String> TABLES = List.of(
      "CREATE TABLE entities (id bigint PRIMARY KEY, type text NOT NULL)",
      "CREATE TABLE facts (id bigint PRIMARY KEY, entity_id bigint, source text)",
      "CREATE TABLE orders (id bigint PRIMARY KEY, status text NOT NULL, total numeric)",
      "CREATE TABLE order_items (id bigint PRIMARY KEY, order_id bigint NOT NULL, quantity int NOT NULL, unit_price numeric NOT NULL)");

  private static final List<String> ROWS = List.of(
      "INSERT INTO entities (id, type) VALUES (1, 'organization'), (2, 'person'), (3, 'place')",
      "INSERT INTO facts (id, entity_id, source) VALUES (1, 1, 'web'), (2, 1, NULL), (3, 2, NULL), (4, 3, 'web'), (5, 9, NULL)",
      "INSERT INTO orders (id, status, total) VALUES (1, 'open', NULL), (2, 'cancelled', NULL), (3, 'open', NULL), (4, 'cancelled', NULL)",
      "INSERT INTO order_items (id, order_id, quantity, unit_price) VALUES (1, 1, 2, 10.50), (2, 1, 1, 98.30), (3, 2, 3, 5.00), "
          + "(4, 2, 1, 7.25), (5, 3, 4, 70.75), (6, 5, 1, 1.00)");

  private static final String ITEMS = "SELECT id, order_id, quantity FROM order_items ORDER BY id";
  private static final String FACTS = "SELECT id, entity_id, source FROM facts ORDER BY id";
  private static final String ORDERS = "SELECT id, status, total FROM orders ORDER BY id";

  /** One write and the queries that read what it left. */
  private record Write(String statement, List<String> checks) {
    static Write of(final String statement, final String... checks) {
      return new Write(statement, List.of(checks));
    }
  }

  private static final List<Write> WRITES = List.of(
      // UPDATE ... FROM with RETURNING, the two forms of the issue
      Write.of("UPDATE facts f SET source = e.type FROM entities e WHERE e.id = f.entity_id AND f.source IS NULL RETURNING f.id, f.source",
          FACTS),
      Write.of("UPDATE orders SET total = s.total FROM (SELECT order_id, sum(quantity * unit_price) AS total FROM order_items "
          + "GROUP BY order_id) s WHERE orders.id = s.order_id RETURNING orders.id, orders.total", ORDERS),
      // DELETE ... USING
      Write.of("DELETE FROM order_items USING orders o WHERE order_items.order_id = o.id AND o.status = 'cancelled'", ITEMS),
      Write.of("DELETE FROM order_items oi USING orders o WHERE oi.order_id = o.id AND o.status = 'open'", ITEMS),
      Write.of("DELETE FROM order_items USING orders o WHERE o.id = 99 AND order_items.order_id = o.id", ITEMS),
      Write.of("DELETE FROM order_items USING orders o WHERE order_items.order_id = o.id AND o.status = 'cancelled' "
          + "RETURNING order_items.id, quantity", ITEMS),
      Write.of("DELETE FROM order_items oi USING orders o WHERE oi.order_id = o.id RETURNING oi.*", ITEMS),
      // a target row that several USING rows reach is deleted once
      Write.of("DELETE FROM facts USING entities e, orders o WHERE facts.entity_id = e.id AND o.status = 'open' RETURNING facts.id", FACTS),
      Write.of("DELETE FROM facts USING entities e WHERE facts.entity_id = e.id", FACTS),
      // a derived table, a subquery and a join in USING
      Write.of("DELETE FROM order_items USING (SELECT order_id FROM order_items GROUP BY order_id HAVING sum(quantity) > 3) big "
          + "WHERE order_items.order_id = big.order_id RETURNING id", ITEMS),
      Write.of("DELETE FROM order_items USING orders o JOIN entities e ON e.id = o.id WHERE order_items.order_id = o.id "
          + "AND e.type = 'person'", ITEMS),
      Write.of("DELETE FROM order_items USING orders o WHERE order_items.order_id = o.id AND o.id IN (SELECT entity_id FROM facts)",
          ITEMS),
      // no WHERE: every target row of the product goes
      Write.of("DELETE FROM facts USING entities", FACTS),
      Write.of("DELETE FROM facts USING entities WHERE false", FACTS),
      // the same parameter-free condition twice does the same
      Write.of("DELETE FROM order_items USING orders o WHERE order_items.order_id = o.id AND order_items.quantity > 1 "
          + "RETURNING order_items.id, order_items.quantity * 2", ITEMS),
      // refusals both sides share
      Write.of("DELETE FROM order_items USING nobody n WHERE n.id = order_items.id", ITEMS),
      Write.of("DELETE FROM order_items USING orders o WHERE order_items.nosuch = o.id", ITEMS));

  private static PostgresServer pg;
  private static ArcadeSide     arcade;

  @BeforeAll
  static void start() throws Exception {
    pg = PostgresServer.start();
    pg.load(String.join(";\n", TABLES) + ";\n" + String.join(";\n", ROWS) + ";");
    arcade = new ArcadeSide("deleteusing");
    for (final String statement : TABLES)
      arcade.database().command("postgresql", statement);
    for (final String statement : ROWS)
      arcade.database().transaction(() -> arcade.database().command("postgresql", statement));
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (arcade != null)
        arcade.close();
    } finally {
      if (pg != null)
        pg.close();
    }
  }

  @Test
  void writesDoWhatTheServerDoes() throws Exception {
    final List<String> failures = new ArrayList<>();
    for (final Write write : WRITES) {
      final WriteOutcome server = pg.runWrite(write.statement(), write.checks());
      final WriteOutcome engine = arcade.runWrite(write.statement(), write.checks());
      final String difference = WriteOutcome.compare(server, engine, Values.DEFAULT_TOLERANCE);
      System.out.println("pgparity deleteusing " + (difference == null ? "equal " : "different ") + write.statement());
      if (difference != null)
        failures.add(write.statement() + ": " + difference);
    }
    assertTrue(failures.isEmpty(), "the engine and the server disagree on writes:\n" + String.join("\n", failures));
  }
}
