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
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code CREATE TABLE ... AS} and {@code SELECT ... INTO} of the {@code postgresql} language against PostgreSQL 18 (fork issue
 * #486), over JDBC: the rows, the column names and types of the new table, {@code WITH NO DATA}, {@code IF NOT EXISTS}, the update
 * count of the statement, and the SQLSTATE of every refusal. A table made this way has no key, as in PostgreSQL.
 */
class PostgreSQLCreateTableAsTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of(//
      "CREATE TABLE customers (id bigint PRIMARY KEY, name text NOT NULL, country text, born date)", //
      "CREATE TABLE orders (id bigint PRIMARY KEY, customer_id bigint NOT NULL REFERENCES customers (id), total numeric(10,2) NOT NULL,"
          + " status text NOT NULL)", //
      "INSERT INTO customers (id, name, country, born) VALUES (1, 'ann', 'NL', '1990-01-02'), (2, 'bob', 'KR', NULL),"
          + " (3, 'cy', 'NL', '1985-12-31')", //
      "INSERT INTO orders (id, customer_id, total, status) VALUES (1, 1, 10.50, 'paid'), (2, 1, 20.00, 'paid'), (3, 2, 5.25, 'open'),"
          + " (4, 3, 7.00, 'paid')");

  private static final List<String> MAKE = List.of(//
      "CREATE TABLE customers_copy AS SELECT * FROM customers", //
      "CREATE TABLE paid AS SELECT id, customer_id, total FROM orders WHERE status = 'paid'", //
      "CREATE TABLE totals AS SELECT customer_id, sum(total) AS spent, count(*) AS n FROM orders GROUP BY customer_id", //
      "CREATE TABLE renamed (a, b) AS SELECT id, name FROM customers", //
      "CREATE TABLE half_named (a) AS SELECT id, name FROM customers", //
      "CREATE TABLE literals AS SELECT 1 AS one, 'x' AS txt, true AS flag, 2.5 AS dec, NULL::int AS nothing", //
      "CREATE TABLE no_rows AS SELECT * FROM orders WITH NO DATA", //
      "CREATE TABLE with_rows AS SELECT id FROM orders WITH DATA", //
      "CREATE TABLE both_ways AS SELECT id FROM customers UNION ALL SELECT id FROM orders", //
      "CREATE TABLE from_with AS WITH big AS (SELECT * FROM orders WHERE total > 6) SELECT id, total FROM big", //
      "CREATE TABLE joined AS SELECT c.name, o.total FROM customers c JOIN orders o ON o.customer_id = c.id", //
      "CREATE TABLE ordered AS SELECT id, total FROM orders ORDER BY total DESC LIMIT 2", //
      "CREATE TABLE IF NOT EXISTS customers_copy AS SELECT 1", //
      "SELECT id, name INTO selected FROM customers WHERE country = 'NL'", //
      "SELECT * INTO TABLE selected_all FROM orders", //
      "SELECT customer_id, count(*) AS n INTO per_customer FROM orders GROUP BY customer_id", //
      "SELECT 1 AS a, 'b' AS b INTO consts");

  private static final List<String> TABLES = List.of("customers_copy", "paid", "totals", "renamed", "half_named", "literals", "no_rows",
      "with_rows", "both_ways", "from_with", "joined", "ordered", "selected", "selected_all", "per_customer", "consts");

  @Test
  void aTableMadeFromAQueryHoldsItsRowsAndColumns() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String statement : MAKE)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        for (final String table : TABLES)
          sameValues(postgres, arcade, "SELECT * FROM " + table + " ORDER BY 1");
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM no_rows");
        sameValues(postgres, arcade, "SELECT * FROM ordered ORDER BY total DESC");
        sameValues(postgres, arcade, "SELECT table_name, column_name, ordinal_position, data_type, is_nullable FROM"
            + " information_schema.columns WHERE table_schema = 'public' AND table_name IN ('" + String.join("', '", TABLES)
            + "') ORDER BY table_name, ordinal_position");

        // no key, no default: the table takes what the table it came from refuses
        both(postgres, arcade, "INSERT INTO paid VALUES (1, 1, 1)");
        both(postgres, arcade, "INSERT INTO customers_copy (id, name) VALUES (1, 'again')");
        sameValues(postgres, arcade, "SELECT id, name FROM customers_copy ORDER BY id, name");
        // and it is a table of its own: a change of the source is not seen
        both(postgres, arcade, "UPDATE customers SET name = 'changed' WHERE id = 3");
        sameValues(postgres, arcade, "SELECT name FROM customers_copy WHERE id = 3");

        sameError(postgres, arcade, "CREATE TABLE paid AS SELECT 1", "42P07");
        sameError(postgres, arcade, "CREATE TABLE dup AS SELECT 1, 2", "42701");
        sameError(postgres, arcade, "CREATE TABLE dup2 (a, a) AS SELECT 1, 2", "42701");
        sameError(postgres, arcade, "CREATE TABLE many (a, b, c) AS SELECT 1, 2", "42601");
        sameError(postgres, arcade, "CREATE TABLE broken AS SELECT * FROM nowhere", "42P01");
        sameError(postgres, arcade, "CREATE TABLE broken AS SELECT nope FROM orders", "42703");
        sameError(postgres, arcade, "SELECT * FROM broken", "42P01");
        sameError(postgres, arcade, "SELECT id INTO paid FROM orders", "42P07");
        sameError(postgres, arcade, "SELECT * FROM (SELECT 1 INTO inner_table) s", "42601");

        // the table is made as the statement ends, and a failing statement makes none
        sameError(postgres, arcade, "CREATE TABLE half AS SELECT 1 / (id - 1) AS x FROM customers", "22012");
        sameError(postgres, arcade, "SELECT * FROM half", "42P01");
      }
    }
  }

  @Test
  void theUpdateCountIsTheNumberOfRows() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String sql : List.of("CREATE TABLE a AS SELECT * FROM orders", "SELECT * INTO b FROM orders WHERE id > 1",
            "CREATE TABLE c AS SELECT * FROM orders WITH NO DATA")) {
          final int expected = count(postgres, sql);
          final int actual = count(arcade, sql);
          if (expected != actual)
            failures.add(sql + "\n  update count PostgreSQL: " + expected + "\n  update count ArcadeDB:   " + actual);
        }
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void aTableMadeInATransactionBlockFollowsTheTransaction() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final Connection connection : List.of(postgres, arcade)) {
          connection.setAutoCommit(false);
          run(connection, "CREATE TABLE rolled AS SELECT * FROM orders");
          run(connection, "CREATE TABLE kept AS SELECT id FROM orders");
          run(connection, "SELECT id INTO kept2 FROM orders");
          connection.commit();
          run(connection, "CREATE TABLE gone AS SELECT * FROM orders");
          connection.rollback();
          connection.setAutoCommit(true);
        }
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM kept");
        sameValues(postgres, arcade, "SELECT count(*) AS n FROM kept2");
        sameError(postgres, arcade, "SELECT * FROM gone", "42P01");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static int count(final Connection connection, final String sql) throws Exception {
    try (final Statement run = connection.createStatement()) {
      run.execute(sql);
      return run.getUpdateCount();
    }
  }
}
