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
 * {@code CREATE VIEW}, {@code CREATE OR REPLACE VIEW} and {@code DROP VIEW} of the {@code postgresql} language against PostgreSQL 18
 * (fork issue #491), over JDBC: what a view reads, what {@code information_schema} and {@code pg_views} list, the SQLSTATE of every
 * refusal, what a {@code DROP} does to what depends on it, and a view in a transaction block. A write to a view is refused here for
 * every view, where PostgreSQL runs it for a simple one: those statements are compared on a view that PostgreSQL refuses too.
 */
class PostgreSQLCreateViewTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(//
      "CREATE TABLE customers (id bigint PRIMARY KEY, name text NOT NULL, country text)", //
      "CREATE TABLE orders (id bigint PRIMARY KEY, customer_id bigint NOT NULL REFERENCES customers (id), total numeric(10,2) NOT NULL,"
          + " status text NOT NULL)", //
      "INSERT INTO customers (id, name, country) VALUES (1, 'ann', 'NL'), (2, 'bob', 'KR'), (3, 'cy', 'NL')", //
      "INSERT INTO orders (id, customer_id, total, status) VALUES (1, 1, 10.50, 'paid'), (2, 1, 20.00, 'paid'), (3, 2, 5.25, 'open'),"
          + " (4, 3, 7.00, 'paid')");

  private static final List<String> VIEWS = List.of(//
      "CREATE VIEW paid_orders AS SELECT id, customer_id, total FROM orders WHERE status = 'paid'", //
      "CREATE VIEW revenue_by_country AS SELECT c.country, count(*) AS orders, sum(o.total) AS revenue FROM customers c"
          + " JOIN orders o ON o.customer_id = c.id WHERE o.status = 'paid' GROUP BY c.country", //
      "CREATE VIEW big_orders (order_id, amount) AS SELECT id, total FROM paid_orders WHERE total > 10");

  private static final List<String> READS = List.of(//
      "SELECT count(*) AS n FROM paid_orders", //
      "SELECT * FROM paid_orders ORDER BY id", //
      "SELECT country, orders, revenue FROM revenue_by_country ORDER BY country", //
      "SELECT order_id, amount FROM big_orders ORDER BY order_id", //
      "SELECT p.id, c.name FROM paid_orders p JOIN customers c ON c.id = p.customer_id ORDER BY p.id", //
      "SELECT v.total FROM public.paid_orders v WHERE v.total > 10 ORDER BY v.total", //
      "WITH paid_orders AS (SELECT 1 AS id) SELECT * FROM paid_orders", //
      "WITH x AS (SELECT * FROM paid_orders) SELECT count(*) FROM x", //
      "SELECT id FROM paid_orders WHERE customer_id IN (SELECT id FROM customers WHERE country = 'NL') ORDER BY id", //
      "SELECT table_name, table_type FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name", //
      "SELECT table_name FROM information_schema.views WHERE table_schema = 'public' ORDER BY table_name", //
      "SELECT schemaname, viewname FROM pg_views WHERE schemaname = 'public' ORDER BY viewname", //
      "SELECT c.relname, c.relkind, c.relnatts, c.relhasrules, c.relhasindex FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
          + " WHERE n.nspname = 'public' AND c.relkind = 'v' ORDER BY c.relname", //
      "SELECT c.relname, a.attnum, a.attname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_attribute a"
          + " ON a.attrelid = c.oid WHERE n.nspname = 'public' AND c.relkind = 'v' AND a.attnum > 0 ORDER BY c.relname, a.attnum", //
      "SELECT table_name, column_name, ordinal_position, data_type, is_nullable FROM information_schema.columns"
          + " WHERE table_name IN ('revenue_by_country', 'big_orders') ORDER BY table_name, ordinal_position");

  @Test
  void aViewReadsListsAndDropsAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String statement : VIEWS)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        for (final String query : READS)
          sameValues(postgres, arcade, query);

        // the rows follow the table: a view is a query, not a copy
        both(postgres, arcade, "INSERT INTO orders (id, customer_id, total, status) VALUES (5, 2, 50.00, 'paid')");
        sameValues(postgres, arcade, "SELECT * FROM paid_orders ORDER BY id");
        sameValues(postgres, arcade, "SELECT order_id, amount FROM big_orders ORDER BY order_id");
        sameValues(postgres, arcade, "SELECT country, orders, revenue FROM revenue_by_country ORDER BY country");

        // a view of a grouped query is not updatable in PostgreSQL either
        sameError(postgres, arcade, "INSERT INTO revenue_by_country VALUES ('XX', 1, 1)", "55000");
        sameError(postgres, arcade, "UPDATE revenue_by_country SET orders = 0", "55000");
        sameError(postgres, arcade, "DELETE FROM revenue_by_country", "55000");
        sameError(postgres, arcade, "TRUNCATE revenue_by_country", "42809");
        sameError(postgres, arcade, "ALTER TABLE revenue_by_country ADD COLUMN x int", "42809");
        sameError(postgres, arcade, "CREATE INDEX ON revenue_by_country (country)", "42809");

        sameError(postgres, arcade, "CREATE VIEW paid_orders AS SELECT 1", "42P07");
        sameError(postgres, arcade, "CREATE VIEW customers AS SELECT 1", "42P07");
        sameError(postgres, arcade, "CREATE TABLE paid_orders (id int)", "42P07");
        sameError(postgres, arcade, "CREATE OR REPLACE VIEW customers AS SELECT 1", "42809");
        sameError(postgres, arcade, "CREATE VIEW broken AS SELECT * FROM nowhere", "42P01");
        sameError(postgres, arcade, "CREATE VIEW broken AS SELECT nope FROM orders", "42703");
        sameError(postgres, arcade, "CREATE VIEW dup (a, a) AS SELECT 1, 2", "42701");
        sameError(postgres, arcade, "CREATE VIEW many (a, b, c) AS SELECT 1, 2", "42601");
        sameError(postgres, arcade, "SELECT * FROM broken", "42P01");
        sameError(postgres, arcade, "DROP VIEW nowhere", "42P01");
        sameError(postgres, arcade, "DROP VIEW customers", "42809");
        sameError(postgres, arcade, "DROP TABLE paid_orders", "42809");

        // OR REPLACE keeps the columns that the view has and may add columns at the end
        sameError(postgres, arcade, "CREATE OR REPLACE VIEW paid_orders AS SELECT id, customer_id FROM orders", "42P16");
        sameError(postgres, arcade, "CREATE OR REPLACE VIEW paid_orders AS SELECT id AS x, customer_id, total FROM orders", "42P16");
        sameError(postgres, arcade, "CREATE OR REPLACE VIEW paid_orders AS SELECT id, customer_id, total::text FROM orders", "42P16");
        both(postgres, arcade, "CREATE OR REPLACE VIEW paid_orders AS SELECT id, customer_id, total, status FROM orders"
            + " WHERE status = 'paid'");
        sameValues(postgres, arcade, "SELECT * FROM paid_orders ORDER BY id");
        sameValues(postgres, arcade, "SELECT order_id, amount FROM big_orders ORDER BY order_id");

        // what a table or a view is needed by is not dropped without CASCADE
        sameError(postgres, arcade, "DROP TABLE orders", "2BP01");
        sameError(postgres, arcade, "DROP VIEW paid_orders", "2BP01");
        sameError(postgres, arcade, "DROP TABLE customers", "2BP01");
        sameValues(postgres, arcade, "SELECT * FROM big_orders ORDER BY order_id");

        // the views that read it go with it
        both(postgres, arcade, "DROP VIEW paid_orders CASCADE");
        sameError(postgres, arcade, "SELECT * FROM big_orders", "42P01");
        sameValues(postgres, arcade, "SELECT table_name FROM information_schema.views WHERE table_schema = 'public' ORDER BY table_name");
        both(postgres, arcade, "DROP VIEW IF EXISTS paid_orders, nowhere");
        both(postgres, arcade, "DROP TABLE orders CASCADE");
        sameError(postgres, arcade, "SELECT * FROM revenue_by_country", "42P01");
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM pg_views WHERE schemaname = 'public'");

        // the order that an ORM drops in
        both(postgres, arcade, "CREATE VIEW names AS SELECT id, name FROM customers");
        both(postgres, arcade, "DROP VIEW names");
        both(postgres, arcade, "DROP TABLE customers");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void aViewInATransactionBlockFollowsTheTransaction() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, v text)");
        both(postgres, arcade, "INSERT INTO t VALUES (1, 'a'), (2, 'b')");
        both(postgres, arcade, "CREATE VIEW kept AS SELECT id FROM t");
        postgres.setAutoCommit(false);
        arcade.setAutoCommit(false);
        both(postgres, arcade, "CREATE VIEW gone AS SELECT id, v FROM t");
        both(postgres, arcade, "CREATE OR REPLACE VIEW kept AS SELECT id, v FROM t");
        sameValues(postgres, arcade, "SELECT * FROM gone ORDER BY id");
        postgres.rollback();
        arcade.rollback();
        sameError(postgres, arcade, "SELECT * FROM gone", "42P01");
        sameValues(postgres, arcade, "SELECT * FROM kept ORDER BY id");
        sameValues(postgres, arcade, "SELECT table_name FROM information_schema.views WHERE table_schema = 'public' ORDER BY table_name");
        postgres.rollback();
        arcade.rollback();

        both(postgres, arcade, "DROP VIEW kept");
        both(postgres, arcade, "CREATE VIEW again AS SELECT id FROM t");
        postgres.commit();
        arcade.commit();
        both(postgres, arcade, "DROP VIEW again");
        postgres.rollback();
        arcade.rollback();
        sameValues(postgres, arcade, "SELECT * FROM again ORDER BY id");
        postgres.commit();
        arcade.commit();
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void whatTheLanguageDoesNotTakeIsRefusedWithAWayOut() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY)");
        // plain CREATE TEMP VIEW is read by the temporary-table rule first, whose refusal names a table; with OR REPLACE the view rule reads it
        refused(arcade, "CREATE OR REPLACE TEMP VIEW tv AS SELECT id FROM t", "Create an ordinary view");
        refused(arcade, "CREATE RECURSIVE VIEW rv (n) AS SELECT 1", "read a tree in a loop");
        refused(arcade, "CREATE VIEW cv AS SELECT id FROM t WITH CHECK OPTION", "Leave the option out");
        refused(arcade, "CREATE VIEW sv WITH (security_barrier) AS SELECT id FROM t", "Leave the option out");
        refused(arcade, "CREATE MATERIALIZED VIEW mv AS SELECT id FROM t", "MATERIALIZED");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
