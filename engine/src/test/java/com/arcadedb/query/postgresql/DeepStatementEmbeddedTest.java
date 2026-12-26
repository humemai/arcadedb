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
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A statement that runs out of stack, for a caller of the database (fork issue #998). */
class DeepStatementEmbeddedTest extends TestHelper {
  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private long rows() {
    try (final ResultSet rows = database.query("postgresql", "SELECT count(*) AS n FROM m")) {
      return ((Number) rows.next().getProperty("n")).longValue();
    }
  }

  private void tooDeep(final String statement) {
    assertThatThrownBy(() -> command(statement)).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("54001"));
  }

  @Test
  void aWriteThatRunsOutOfStackInALaterRowChangesNothingAndLeavesNoTransaction() {
    command("CREATE TABLE m (id int PRIMARY KEY, s text CHECK (s ~ '^(a|b)*$'))");
    command("INSERT INTO m VALUES (1, 'a')");
    // the last row is one over which the regular expression recurses too deep
    final String write = "INSERT INTO m VALUES (2, 'b'), (3, repeat('a', 2000000))";
    final String inWith = "WITH w AS (" + write + " RETURNING id) SELECT count(*) FROM w";
    for (final String statement : new String[] { write, inWith }) {
      tooDeep(statement);
      assertThat(database.isTransactionActive()).as(statement).isFalse();
      assertThat(rows()).isEqualTo(1);
      database.begin();
      command("INSERT INTO m VALUES (4, 'a')");
      tooDeep(statement);
      assertThat(rows()).isEqualTo(2);
      database.rollback();
    }
    command("BEGIN");
    command("INSERT INTO m VALUES (4, 'a')");
    tooDeep(write);
    fails("SELECT 1", "25P02");
    command("ROLLBACK");
    assertThat(rows()).isEqualTo(1);
  }

  private void fails(final String statement, final String sqlState) {
    assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo(sqlState));
  }

  @Test
  void aVeryLongExpressionOnAThreadWithASmallStackIsAnError() throws Exception {
    final String chain = "SELECT 1" + " + 1".repeat(200_000);
    final Throwable[] thrown = new Throwable[1];
    final Thread small = new Thread(null, () -> {
      try {
        database.query("postgresql", chain).close();
      } catch (final Throwable e) {
        thrown[0] = e;
      }
    }, "small", 256 * 1024);
    small.start();
    small.join();
    assertThat(thrown[0]).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("54001"));
  }
}
