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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code RETURNING xmax} of an {@code INSERT ... ON CONFLICT} against PostgreSQL 18 (fork issue #391): {@code xmax = 0} is how an
 * upsert tells the row it inserted from the row it changed, the idiom of agents and ORMs.
 */
class PostgreSQLUpsertXmaxTest extends PostgreSQLSideBySideTestBase {
  @Test
  void anUpsertTellsAnInsertedRowFromAChangedOne() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE users (id int PRIMARY KEY, email text UNIQUE, full_name text)");

        final String upsert = "INSERT INTO users (id, email, full_name) VALUES (%s) ON CONFLICT (email) DO UPDATE SET full_name = EXCLUDED.full_name";
        same(postgres, arcade, upsert.formatted("1, 'ann@example.com', 'Ann'") + " RETURNING id, (xmax = 0) AS inserted");
        same(postgres, arcade, upsert.formatted("2, 'ann@example.com', 'Ann B. Lee'") + " RETURNING id, full_name, (xmax = 0) AS inserted");
        same(postgres, arcade, "INSERT INTO users (id, email, full_name) VALUES (3, 'bob@example.com', 'Bob'), (4, 'ann@example.com', 'Ann C') "
            + "ON CONFLICT (email) DO UPDATE SET full_name = EXCLUDED.full_name RETURNING id, (xmax = 0) AS inserted");
        sameValues(postgres, arcade, "SELECT id, email, full_name FROM users ORDER BY id");
        // a row that the condition leaves alone is not returned
        same(postgres, arcade, "INSERT INTO users (id, email, full_name) VALUES (5, 'bob@example.com', 'Robert') ON CONFLICT (email) DO UPDATE "
            + "SET full_name = EXCLUDED.full_name WHERE users.full_name = 'nobody' RETURNING id, (xmax = 0) AS inserted");
        // the plain forms
        same(postgres, arcade, "INSERT INTO users (id, email, full_name) VALUES (6, 'cy@example.com', 'Cy') RETURNING id, xmax = 0 AS inserted, xmax <> 0 AS changed");
        same(postgres, arcade, "INSERT INTO users (id, email, full_name) VALUES (7, 'cy@example.com', 'Cyd') ON CONFLICT (email) DO UPDATE "
            + "SET full_name = EXCLUDED.full_name RETURNING users.id, (users.xmax = 0) AS inserted");
        same(postgres, arcade, "INSERT INTO users AS u (id, email, full_name) VALUES (8, 'cy@example.com', 'Cy D') ON CONFLICT (email) DO UPDATE "
            + "SET full_name = EXCLUDED.full_name RETURNING u.id, (u.xmax = 0) AS inserted");
        // * leaves the system column out
        same(postgres, arcade, "INSERT INTO users (id, email, full_name) VALUES (9, 'di@example.com', 'Di') RETURNING *");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
