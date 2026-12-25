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
import com.arcadedb.exception.ArcadeDBException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Fork issue #913: the engine records the text of a statement it refused to parse, so a server in production mode answers the
 * refusal in full. What the planner and the run refuse is not recorded.
 */
class PostgreSQLCompileRefusalTest extends TestHelper {
  @Test
  void aStatementThatDoesNotParseNamesItsText() {
    // not PostgreSQL, outside the subset, and empty
    for (final String statement : List.of("SELEC 1", "LISTEN news", ";")) {
      assertCompiledFrom(statement, catchThrowable(() -> database.query("postgresql", statement)));
      assertCompiledFrom(statement, catchThrowable(() -> database.command("postgresql", statement)));
      assertCompiledFrom(statement, catchThrowable(() -> database.getQueryEngine("postgresql").analyze(statement)));
    }
  }

  @Test
  void aRefusalOfThePlannerOrTheRunNamesNoText() {
    for (final String statement : List.of("SELECT * FROM nosuch", "SELECT nosuch(1)", "SELECT 1 / 0")) {
      final Throwable failure = catchThrowable(() -> {
        try (final ResultSet rows = database.query("postgresql", statement)) {
          rows.stream().count();
        }
      });
      assertThat(failure).as(statement).isInstanceOf(ArcadeDBException.class);
      assertThat(((ArcadeDBException) failure).getCompiledStatement()).as(statement).isNull();
    }
  }

  private static void assertCompiledFrom(final String statement, final Throwable failure) {
    assertThat(failure).as(statement).isInstanceOf(ArcadeDBException.class);
    assertThat(((ArcadeDBException) failure).getCompiledStatement()).as(statement).isEqualTo(statement);
  }
}
