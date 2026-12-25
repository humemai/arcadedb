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
import com.arcadedb.query.postgresql.plan.PostgreSQLResultSet;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code LIMIT} of a statement is told by its answer ({@link ResultSet#getStatementLimit()}), as {@code sql} and openCypher tell
 * theirs: the HTTP endpoints cut an answer at their default row limit unless the statement itself asks for more.
 */
class PostgreSQLStatementLimitTest extends TestHelper {
  private static final String ROWS = "SELECT i FROM generate_series(1, 5) AS g(i)";

  private int limitOf(final String sql, final Object... parameters) {
    try (final ResultSet answer = database.command("postgresql", sql, parameters)) {
      return answer.getStatementLimit();
    }
  }

  @Test
  void aLimitIsToldHoweverItIsWritten() {
    assertThat(limitOf(ROWS + " LIMIT 30000")).isEqualTo(30000);
    assertThat(limitOf(ROWS + " ORDER BY i DESC LIMIT 30000 OFFSET 2")).isEqualTo(30000);
    assertThat(limitOf("SELECT DISTINCT i FROM generate_series(1, 5) AS g(i) LIMIT 30000")).isEqualTo(30000);
    assertThat(limitOf("SELECT count(*) FROM generate_series(1, 5) AS g(i) LIMIT 30000")).isEqualTo(30000);
    assertThat(limitOf(ROWS + " LIMIT 10000 * 3")).isEqualTo(30000);
    assertThat(limitOf(ROWS + " LIMIT $1", 30000)).isEqualTo(30000);
    assertThat(limitOf(ROWS + " FETCH FIRST 30000 ROWS ONLY")).isEqualTo(30000);
    assertThat(limitOf(ROWS + " FETCH FIRST ROW ONLY")).isEqualTo(1);
    assertThat(limitOf("VALUES (1), (2) LIMIT 30000")).isEqualTo(30000);
    assertThat(limitOf(ROWS + " LIMIT 10000000000")).isEqualTo(Integer.MAX_VALUE);
    assertThat(limitOf("WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT n FROM r LIMIT 30000"))
        .isEqualTo(30000);
  }

  @Test
  void aStatementWithoutALimitTellsNone() {
    assertThat(limitOf(ROWS)).isZero();
    assertThat(limitOf(ROWS + " LIMIT ALL")).isZero();
    assertThat(limitOf(ROWS + " LIMIT NULL")).isZero();
    assertThat(limitOf(ROWS + " LIMIT $1", new Object[] { null })).isZero();
    assertThat(limitOf(ROWS + " OFFSET 2")).isZero();
    assertThat(limitOf("EXPLAIN " + ROWS + " LIMIT 30000")).isZero();
  }

  @Test
  void aLimitInsideAQueryIsNotTheStatements() {
    assertThat(limitOf("SELECT * FROM (" + ROWS + " LIMIT 30000) AS s")).isZero();
    assertThat(limitOf("WITH w AS (" + ROWS + " LIMIT 30000) SELECT * FROM w")).isZero();
    assertThat(limitOf("SELECT (SELECT i FROM generate_series(1, 5) AS g(i) LIMIT 1) AS x")).isZero();
    assertThat(limitOf("WITH w AS (" + ROWS + ") SELECT * FROM w LIMIT 30000")).isEqualTo(30000);
  }

  @Test
  void aSetOperationTellsItsOwnLimitAndAUnionTheSumOfThoseOfItsBranches() {
    final String limited = "(" + ROWS + " LIMIT 15000)";
    assertThat(limitOf(ROWS + " UNION ALL " + ROWS + " LIMIT 30000")).isEqualTo(30000);
    assertThat(limitOf(limited + " UNION ALL " + limited + " ORDER BY 1 LIMIT 7")).isEqualTo(7);
    assertThat(limitOf(limited + " UNION ALL " + limited)).isEqualTo(30000);
    assertThat(limitOf(limited + " UNION " + limited + " UNION ALL " + limited)).isEqualTo(45000);
    assertThat(limitOf(limited + " UNION ALL " + ROWS)).isZero();
    assertThat(limitOf(limited + " INTERSECT " + limited)).isZero();
    assertThat(limitOf(limited + " EXCEPT " + limited)).isZero();
  }

  @Test
  void aWriteTellsNoneButAQueryOverItsRowsTellsItsOwn() {
    database.command("postgresql", "CREATE TABLE t (i int)").close();
    assertThat(limitOf("INSERT INTO t VALUES (1), (2) RETURNING i")).isZero();
    assertThat(limitOf("INSERT INTO t SELECT i FROM generate_series(1, 5) AS g(i) LIMIT 3 RETURNING i")).isZero();
    assertThat(limitOf("UPDATE t SET i = i RETURNING i")).isZero();
    assertThat(limitOf("WITH d AS (DELETE FROM t RETURNING i) SELECT * FROM d LIMIT 30000")).isEqualTo(30000);
  }

  @Test
  void aFetchTellsTheRowsItsCursorMovedPast() {
    database.command("postgresql", "BEGIN").close();
    database.command("postgresql", "DECLARE c SCROLL CURSOR FOR " + ROWS).close();
    assertThat(limitOf("FETCH 2 FROM c")).isEqualTo(2);
    assertThat(limitOf("FETCH ALL FROM c")).isEqualTo(3);
    assertThat(limitOf("FETCH BACKWARD ALL FROM c")).isEqualTo(5);
    assertThat(limitOf("MOVE ALL FROM c")).isZero();
    database.command("postgresql", "COMMIT").close();
  }

  @Test
  void theLimitReachesAReplicaThatForwardsTheStatement() {
    try (final ResultSet answer = database.command("postgresql", ROWS + " LIMIT 30000")) {
      final JSONObject sent = new JSONObject().put(ForwardedAnswer.FIELD,
          ForwardedAnswer.toJSON((PostgreSQLResultSet) answer, 0, row -> {
          }));
      assertThat(ForwardedAnswer.fromJSON(new JSONObject(sent.toString())).getStatementLimit()).isEqualTo(30000);
      // as a leader that does not send it
      sent.getJSONObject(ForwardedAnswer.FIELD).remove("limit");
      assertThat(ForwardedAnswer.fromJSON(sent).getStatementLimit()).isZero();
    }
  }
}
