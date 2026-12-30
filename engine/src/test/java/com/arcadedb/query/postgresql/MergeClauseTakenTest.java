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
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code MERGE} tests the {@code WHEN} clauses in their order and computes only what the clause that a row takes needs (fork issue
 * #728). The answers are those of PostgreSQL 18.7.
 */
class MergeClauseTakenTest extends TestHelper {
  private static final String ON = "MERGE INTO t USING s ON t.id = s.id ";

  @Override
  protected void beginTest() {
    for (final String sql : new String[] { "CREATE TABLE t (id int PRIMARY KEY, v int)", "CREATE TABLE s (id int, z int)",
        "CREATE SEQUENCE sq", "INSERT INTO t VALUES (1, 10), (2, 20), (9, NULL)", "INSERT INTO s VALUES (1, 0), (2, 5), (3, 0)" })
      run(sql);
  }

  private void run(final String sql) {
    database.transaction(() -> database.command("postgresql", sql).close());
  }

  private List<String> rows(final String sql) {
    final List<String> rows = new ArrayList<>();
    database.transaction(() -> {
      try (final ResultSet resultSet = database.command("postgresql", sql)) {
        while (resultSet.hasNext()) {
          final Result row = resultSet.next();
          rows.add(row.getPropertyNames().stream().map(name -> String.valueOf((Object) row.getProperty(name)))
              .collect(Collectors.joining("|")));
        }
      }
    });
    return rows;
  }

  private List<String> table() {
    return rows("SELECT id, v FROM t ORDER BY id");
  }

  @Test
  void recursiveWithBeforeMergeFailsBeforeResolvingNamesOrWriting() {
    final String merge = " MERGE INTO t USING w ON t.id = w.id WHEN MATCHED THEN DELETE";
    final String cte = "w AS (SELECT 1 AS id)";
    for (final String sql : List.of("WITH RECURSIVE " + cte + merge,
        "WITH RECURSIVE w AS (SELECT * FROM missing)" + merge,
        "WITH RECURSIVE " + cte + merge + " RETURNING t.id",
        "EXPLAIN WITH RECURSIVE " + cte + merge,
        "WITH RECURSIVE " + cte + " MERGE INTO absent USING w ON TRUE WHEN MATCHED THEN DELETE"))
      assertThatThrownBy(() -> run(sql)).satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("42601"));
    assertThat(table()).containsExactly("1|10", "2|20", "9|null");

    run("WITH " + cte + merge);
    assertThat(table()).containsExactly("2|20", "9|null");
    run("WITH RECURSIVE " + cte + " INSERT INTO t SELECT id, 100 FROM w");
    assertThat(table()).containsExactly("1|100", "2|20", "9|null");
  }

  @Test
  void theValuesOfAnotherClauseAreNotComputed() {
    run(ON + "WHEN MATCHED AND s.z = 0 THEN DELETE WHEN MATCHED THEN UPDATE SET v = 100 / s.z WHEN NOT MATCHED THEN INSERT VALUES (s.id, 7)");
    assertThat(table()).containsExactly("2|20", "3|7", "9|null");
  }

  @Test
  void aSequenceCountsTheRowsThatTakeTheClause() {
    run(ON + "WHEN NOT MATCHED THEN INSERT VALUES (s.id, nextval('sq'))");
    assertThat(table()).containsExactly("1|10", "2|20", "3|1", "9|null");
    assertThat(rows("SELECT nextval('sq')")).containsExactly("2");
  }

  @Test
  void theConditionsAreTestedUpToTheFirstThatFits() {
    // the first clause takes the row with z = 0
    run(ON + "WHEN MATCHED AND s.z = 0 THEN DO NOTHING WHEN MATCHED AND 5 / s.z = 1 THEN UPDATE SET v = v + 1");
    assertThat(table()).containsExactly("1|10", "2|21", "9|null");
    // the condition of a clause for the rows without a match is not asked of the others, and the other way round
    run(ON + "WHEN MATCHED AND 100 / (t.id + s.z) > 0 THEN DO NOTHING WHEN NOT MATCHED AND 6 / (s.id - 1) = 3 THEN INSERT VALUES (s.id, 0)");
    assertThat(table()).containsExactly("1|10", "2|21", "3|0", "9|null");
  }

  @Test
  void aConditionStopsAtTheFirstTermThatIsNotTrue() {
    run("UPDATE t SET v = NULL WHERE id = 1");
    run(ON + "WHEN MATCHED AND t.v > 0 AND 5 / s.z > 0 THEN DELETE");
    assertThat(table()).containsExactly("1|null", "9|null");
    run(ON + "WHEN NOT MATCHED BY SOURCE AND t.v > 0 AND 1 / (t.id - 9) > 0 THEN DELETE");
    assertThat(table()).containsExactly("1|null", "9|null");
    assertThatThrownBy(() -> run(ON + "WHEN MATCHED AND 5 / s.z > 0 AND t.v > 0 THEN DELETE"))
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("22012"));
  }

  @Test
  void rowsThatTheSourceDoesNotMatchTakeTheirOwnClauses() {
    run(ON + "WHEN NOT MATCHED BY SOURCE AND t.v IS NULL THEN UPDATE SET v = t.id * 2 WHEN NOT MATCHED BY SOURCE THEN UPDATE SET v = 1 / (t.id - 9)"
        + " WHEN MATCHED THEN UPDATE SET v = s.z");
    assertThat(table()).containsExactly("1|0", "2|5", "9|18");
  }

  @Test
  void aConditionIsABoolean() {
    run(ON + "WHEN MATCHED AND NULL THEN DELETE");
    run(ON + "WHEN MATCHED AND 'f' THEN DELETE");
    assertThat(table()).containsExactly("1|10", "2|20", "9|null");
    assertThatThrownBy(() -> run(ON + "WHEN MATCHED AND 5 THEN DELETE"))
        .hasStackTraceContaining("argument of WHEN must be type boolean, not type integer")
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("42804"));
    run(ON + "WHEN MATCHED AND 't' THEN DELETE");
    assertThat(table()).containsExactly("9|null");
    final String parameter = "MERGE INTO t USING s ON t.id = s.id + 6 WHEN MATCHED AND $1 THEN DELETE";
    for (final Object other : new Object[] { 5, 5L, 1.5 })
      assertThatThrownBy(() -> database.transaction(() -> database.command("postgresql", parameter, other).close()))
          .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("42804"));
    database.transaction(() -> database.command("postgresql", parameter, false).close());
    database.transaction(() -> database.command("postgresql", parameter, new Object[] { null }).close());
    assertThat(table()).containsExactly("9|null");
    database.transaction(() -> database.command("postgresql", parameter, true).close());
    assertThat(table()).isEmpty();
  }
}
