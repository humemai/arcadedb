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

import com.arcadedb.query.postgresql.eval.NeverFailsTest;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** No function and no cast of {@code NeverFails} fails on PostgreSQL 18 or here for an edge value of its types (fork issue #997). */
class PostgreSQLNeverFailsAgainstPostgresTest extends PostgreSQLSessionAgainstPostgresTestBase {
  @Test
  void noListedFunctionAndNoListedCastFails() throws Exception {
    compare((postgres, arcade) -> {
      try (final Connection one = postgres.connect(true); final Connection two = arcade.connect(true)) {
        for (final Connection connection : List.of(one, two)) {
          for (final String sql : NeverFailsTest.tables())
            assertThat(answer(connection, sql)).as(sql).startsWith("count");
          for (final String zone : List.of("UTC", "Pacific/Kiritimati", "Etc/GMT+12")) {
            answer(connection, "SET TIME ZONE '" + zone + "'");
            assertThat(NeverFailsTest.statements().stream().map(sql -> sql + " -> " + answer(connection, sql)).filter(answer -> answer.contains("-> error")))
                .as("%s, %s", connection == one ? "PostgreSQL" : "here", zone).isEmpty();
          }
        }
      }
    });
  }
}
