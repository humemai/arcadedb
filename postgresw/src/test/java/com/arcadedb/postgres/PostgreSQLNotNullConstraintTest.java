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
 * The {@code NOT NULL} constraints of a table against PostgreSQL 18 (fork issues #519 and #501): one {@code pg_constraint} row of
 * kind {@code n} per column that is not nullable, the primary key's columns included, and the same constraints as {@code CHECK}
 * rows of {@code information_schema}.
 */
class PostgreSQLNotNullConstraintTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> TABLES = List.of(
      "CREATE TABLE customers (id bigint PRIMARY KEY, email text NOT NULL UNIQUE, name text NOT NULL, country text,"
          + " active boolean NOT NULL DEFAULT true)",
      "CREATE TABLE orders (id bigint PRIMARY KEY, customer_id bigint NOT NULL REFERENCES customers (id), note text)",
      "CREATE TABLE order_items (order_id bigint NOT NULL REFERENCES orders (id), line integer NOT NULL, qty integer NOT NULL,"
          + " PRIMARY KEY (order_id, line))",
      // a name that needs quotes, a key word as a name, and a table that has no constraint at all
      "CREATE TABLE odd (\"Mixed Case\" int NOT NULL, \"order\" int NOT NULL, \"user\" text NOT NULL CHECK (length(\"user\") > 0),"
          + " plain int)",
      "CREATE TABLE loose (a int, b text)",
      // a name that a statement gave to a NOT NULL is the name that is listed
      "CREATE TABLE named (a int CONSTRAINT a_given NOT NULL, b text NOT NULL)");

  @Test
  void notNullConstraintsAreListedAsPostgreSQLListsThem() throws Exception {
    try (final GenericContainer<?> container = startPostgres();
        final Connection postgres = postgres(container, "");
        final Connection arcade = arcade("")) {
      for (final String table : TABLES)
        both(postgres, arcade, table);

      for (final String table : List.of("customers", "orders", "order_items", "odd", "loose", "named")) {
        // what an agent reads to learn what a column accepts (the statement C13 of the agent measure)
        sameValues(postgres, arcade, "SELECT conname, contype, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = '"
            + table + "'::regclass ORDER BY conname");
        sameValues(postgres, arcade, "SELECT conname, conkey::text, conislocal, coninhcount, connoinherit, conenforced, convalidated,"
            + " conbin IS NULL AS no_bin FROM pg_constraint WHERE conrelid = '" + table + "'::regclass AND contype = 'n'"
            + " ORDER BY conname");
        sameValues(postgres, arcade, "SELECT constraint_name, constraint_type, is_deferrable, initially_deferred, enforced,"
            + " nulls_distinct FROM information_schema.table_constraints WHERE table_name = '" + table + "' ORDER BY 1");
        sameValues(postgres, arcade, "SELECT table_name, column_name, constraint_name FROM information_schema.constraint_column_usage"
            + " WHERE table_name = '" + table + "' ORDER BY 3, 2");
      }
      sameValues(postgres, arcade, "SELECT constraint_name, check_clause FROM information_schema.check_constraints"
          + " WHERE constraint_schema = 'public' ORDER BY 1");
      // the key columns of a table are what key_column_usage lists: a NOT NULL constraint constrains no key
      sameValues(postgres, arcade, "SELECT constraint_name, column_name, ordinal_position FROM information_schema.key_column_usage"
          + " WHERE table_schema = 'public' ORDER BY 1, 3");
      // the count of the constraints of a kind, as a client that counts them reads it
      sameValues(postgres, arcade, "SELECT c.contype, count(*) FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid"
          + " WHERE t.relname IN ('customers', 'orders', 'order_items', 'odd', 'loose', 'named') GROUP BY c.contype ORDER BY 1");
      // pg_attribute says the same as the constraints
      sameValues(postgres, arcade, "SELECT a.attname FROM pg_attribute a WHERE a.attrelid = 'order_items'::regclass AND a.attnum > 0"
          + " AND a.attnotnull ORDER BY 1");

      // a column that changes its nullability changes the constraints with it
      both(postgres, arcade, "ALTER TABLE loose ALTER COLUMN a SET NOT NULL");
      both(postgres, arcade, "ALTER TABLE customers ALTER COLUMN name DROP NOT NULL");
      both(postgres, arcade, "ALTER TABLE orders ADD COLUMN placed int NOT NULL DEFAULT 0");
      for (final String table : List.of("loose", "customers", "orders"))
        sameValues(postgres, arcade, "SELECT conname, contype, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = '"
            + table + "'::regclass AND contype = 'n' ORDER BY conname");
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }
}
