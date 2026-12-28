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

import com.arcadedb.database.Database;
import com.arcadedb.query.postgresql.eval.Jsonb;
import com.arcadedb.query.postgresql.eval.VectorDistance;
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** The rows of a statement as texts that a test can write down: the values of a row separated by {@code |}. */
public final class Answers {
  private Answers() {
  }

  public static List<String> rows(final Database database, final String sql, final Object... parameters) {
    final List<String> rows = new ArrayList<>();
    try (final ResultSet result = typed(database.command("postgresql", sql, parameters))) {
      while (result.hasNext()) {
        final Result row = result.next();
        final List<String> values = new ArrayList<>();
        for (final String name : row.getPropertyNames())
          values.add(text(row.getProperty(name)));
        rows.add(String.join("|", values));
      }
    }
    return rows;
  }

  /** The answer with its values as the PostgreSQL protocol gets them, so that a jsonb {@code "a"} is told from a text {@code a}. */
  public static ResultSet typed(final ResultSet answer) {
    return answer instanceof PostgreSQLResultSet rows ? rows.typed() : answer;
  }

  private static String text(final Object value) {
    return value instanceof float[] vector ? VectorDistance.toText(vector)
        : value instanceof Map<?, ?> || value instanceof List<?> ? Jsonb.write(value) : String.valueOf(value);
  }

  /** The statement fails with this SQLSTATE, and with this text in its message. */
  public static void assertRefused(final Database database, final String sql, final String state, final String message) {
    final Throwable refused = catchThrowable(() -> rows(database, sql));
    assertThat(refused).as(sql).isNotNull().hasMessageContaining(message);
    try {
      assertThat(refused.getClass().getMethod("getSqlState").invoke(refused)).as(refused.getMessage()).isEqualTo(state);
    } catch (final ReflectiveOperationException noState) {
      throw new AssertionError("no SQLSTATE on " + refused, noState);
    }
  }
}
