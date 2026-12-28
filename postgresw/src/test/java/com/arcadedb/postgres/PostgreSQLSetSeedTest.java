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
 * {@code setseed()} and the {@code random()} after it against PostgreSQL 18 (fork issue #633), over JDBC: the sequence of a seed,
 * the seed that belongs to the connection, and the errors of a seed out of range.
 */
class PostgreSQLSetSeedTest extends PostgreSQLSideBySideTestBase {
  @Test
  void setseedAnswersAsOnPostgreSql() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("");
          final Connection postgres2 = postgres(container, ""); final Connection arcade2 = arcade("")) {
        for (final String seed : List.of("0.5", "0", "1", "-1", "-0.25", "1e-10", "0.123456789")) {
          sameValues(postgres, arcade, "SELECT setseed(" + seed + ")::text");
          sameValues(postgres, arcade, "SELECT random() FROM generate_series(1, 10)");
        }
        sameValues(postgres, arcade, "SELECT pg_typeof(setseed(0.5))::text, setseed(NULL) IS NULL, setseed(0.5) IS NULL");

        // the seed belongs to the connection: another connection draws from its own
        sameValues(postgres, arcade, "SELECT setseed(0.5)::text");
        sameValues(postgres2, arcade2, "SELECT setseed(0.75)::text");
        sameValues(postgres, arcade, "SELECT random()");
        sameValues(postgres2, arcade2, "SELECT random()");

        for (final String[] error : new String[][] { { "SELECT setseed(2)", "22023" }, { "SELECT setseed(-1.5)", "22023" },
            { "SELECT setseed('NaN')", "22023" }, { "SELECT setseed('x')", "22P02" } })
          sameError(postgres, arcade, error[0], error[1]);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
