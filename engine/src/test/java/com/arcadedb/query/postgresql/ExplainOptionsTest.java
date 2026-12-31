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
package com.arcadedb.query.postgresql;

import com.arcadedb.TestHelper;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The options of {@code EXPLAIN} (fork issue #964): one that asks for nothing the plan cannot give changes nothing. */
class ExplainOptionsTest extends TestHelper {
  @Test
  void anOptionThatAsksForNothingMoreGivesThePlan() {
    final List<String> plain = plan("EXPLAIN SELECT 1");
    for (final String options : new String[] { "VERBOSE", "(COSTS OFF)", "(COSTS, VERBOSE, SETTINGS, FORMAT TEXT)",
        "(ANALYZE false, BUFFERS off, TIMING 0, WAL false, SUMMARY false, MEMORY false, GENERIC_PLAN false, SERIALIZE none)",
        "(FORMAT 'text')" })
      assertThat(plan("EXPLAIN " + options + " SELECT 1")).as(options).isEqualTo(plain);
  }

  @Test
  void whatTakesARunOrAnotherFormatIsRefused() {
    for (final String options : new String[] { "ANALYZE", "(ANALYZE)", "(BUFFERS)", "(TIMING true)", "(WAL)", "(SUMMARY)",
        "(MEMORY)", "(GENERIC_PLAN)", "(SERIALIZE)", "(FORMAT JSON)", "(FORMAT xml)", "(FORMAT yaml)" })
      assertThat(state("EXPLAIN " + options + " SELECT 1")).as(options).isEqualTo("0A000");
  }

  @Test
  void theErrorsAreThoseOfPostgreSql() {
    assertThat(state("EXPLAIN (NOSUCH) SELECT 1")).isEqualTo("42601");
    assertThat(state("EXPLAIN (COSTS maybe) SELECT 1")).isEqualTo("42601");
    assertThat(state("EXPLAIN (FORMAT) SELECT 1")).isEqualTo("42601");
    assertThat(state("EXPLAIN (FORMAT nosuch) SELECT 1")).isEqualTo("22023");
  }

  private List<String> plan(final String statement) {
    try (final ResultSet rows = database.command("postgresql", statement)) {
      return rows.stream().map(row -> String.valueOf(row.toMap().values())).collect(Collectors.toList());
    }
  }

  private String state(final String statement) {
    try {
      database.command("postgresql", statement).close();
      return null;
    } catch (final RuntimeException e) {
      return PostgreSQLErrors.sqlState(e);
    }
  }
}
