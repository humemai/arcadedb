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
 * {@code now}, {@code today}, {@code tomorrow}, and {@code yesterday} in a definition become their values when it is made, as in
 * PostgreSQL 18 (fork issue #1016).
 */
class PostgreSQLDateWordsTest extends PostgreSQLSideBySideTestBase {
  @Test
  void aDefinitionKeepsTheDayOfItsStatement() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE e (d date CHECK (d >= 'yesterday'), n timestamp CHECK (n <= 'now'), s text CHECK (s <> 'today'))");
        both(postgres, arcade, "ALTER TABLE e ADD CONSTRAINT e_range CHECK (d BETWEEN 'yesterday' AND 'tomorrow')");
        both(postgres, arcade, "ALTER TABLE e ADD CONSTRAINT e_list CHECK (d IN ('today', 'tomorrow', '2999-01-01'))");
        // a fraction of a second is written as the column type, as the time that 'now' left has one
        both(postgres, arcade, "ALTER TABLE e ADD CONSTRAINT e_from CHECK (n > '2000-01-01 10:00:00.25')");
        both(postgres, arcade, "ALTER TABLE e ADD CONSTRAINT e_rows CHECK ((d, n) > ('yesterday', '2000-01-01'))");
        both(postgres, arcade, "ALTER TABLE e ADD CONSTRAINT e_array CHECK (s <> '\\uD83D\\uDE00' AND d = ANY (ARRAY['yesterday', 'today']::date[]))");
        // past the time of the constraint
        Thread.sleep(10);
        sameError(postgres, arcade, "INSERT INTO e (n) VALUES ('now')", "23514");
        sameError(postgres, arcade, "INSERT INTO e (s) VALUES ('today')", "23514");
        both(postgres, arcade, "INSERT INTO e VALUES ('today', '2001-01-01', 'now')");
        sameValues(postgres, arcade, "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'e'::regclass"
            + " AND conname IN ('e_d_check', 'e_range', 'e_list', 'e_s_check', 'e_from') ORDER BY conname");

        both(postgres, arcade, "CREATE TABLE g (d date, late boolean GENERATED ALWAYS AS (d >= 'today') STORED)");
        both(postgres, arcade, "ALTER TABLE g ADD COLUMN shown date GENERATED ALWAYS AS (coalesce(d, 'tomorrow')) STORED");
        both(postgres, arcade, "INSERT INTO g (d) VALUES ('yesterday'), ('today'), (NULL)");
        sameValues(postgres, arcade, "SELECT d, late, shown FROM g ORDER BY d");

        both(postgres, arcade, "CREATE TABLE p (d date, code text)");
        sameError(postgres, arcade, "CREATE UNIQUE INDEX p_read ON p (code) WHERE d >= 'today'::text::date", "42P17");
        both(postgres, arcade, "CREATE UNIQUE INDEX p_open ON p (code) WHERE d >= 'today'");
        sameValues(postgres, arcade, "SELECT indexdef FROM pg_indexes WHERE tablename = 'p'");
        both(postgres, arcade, "INSERT INTO p VALUES ('today', 'a'), ('yesterday', 'a')");
        sameError(postgres, arcade, "INSERT INTO p VALUES ('tomorrow', 'a')", "23505");
        sameValues(postgres, arcade, "SELECT d FROM p WHERE code = 'a' AND d >= 'today'");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
