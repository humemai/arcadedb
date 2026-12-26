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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.TestHelper;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A number in quotes, which drivers and ORMs send, finds its rows with the index as the plain number does (fork issue #986). The
 * answers and the errors are the ones of PostgreSQL 18. {@code PostgreSQLQuotedNumbersAgainstPostgresTest} sends parameters.
 */
class LookupByQuotedNumberTest extends TestHelper {
  private static final int ROWS = 2_000;

  @ParameterizedTest
  @ValueSource(strings = { "integer", "bigint", "smallint" })
  void theRecordsOfTheAnswerAreRead(final String type) {
    create(type);
    for (final String five : List.of("'5'", "'5 '", "' 5'", "'+5'", "'005'", "'0x5'", "5"))
      reads(1, List.of(5), "SELECT x FROM k WHERE id = " + five);
    reads(1, List.of(5), "SELECT x FROM k WHERE '5' = id");
    reads(0, List.of(), "SELECT x FROM k WHERE id = '-5'");
    reads(2, List.of(5, 7), "SELECT x FROM k WHERE id IN ('5', '7') ORDER BY id");
    reads(2, List.of(5, 7), "SELECT x FROM k WHERE id IN ('5', 7) ORDER BY id");
    reads(1, List.of(5), "SELECT x FROM k WHERE id IN ('5', NULL)");
    reads(2, List.of(5, 7), "SELECT x FROM k WHERE id = ANY ('{5, 7}') ORDER BY id");
    reads(2, List.of(5, 7), "SELECT x FROM k WHERE id = '5' OR id = '7' ORDER BY id");
    reads(1, List.of(5), "SELECT x FROM k WHERE g = '1' AND id = '5'");
    reads(2, List.of(5, 7), "SELECT x FROM k WHERE g = '1' AND id IN ('5', '7') ORDER BY id");
    reads(3, List.of(5, 6, 7), "SELECT x FROM k WHERE id BETWEEN '5' AND '7' ORDER BY id");
    reads(3, List.of(0, 1, 2), "SELECT x FROM k WHERE id < '3' ORDER BY id");
    reads(1, List.of(1), "SELECT x FROM k WHERE g = '1' ORDER BY id LIMIT 1");
    reads(1, List.of(1_999), "SELECT x FROM k WHERE g = '1' ORDER BY id DESC LIMIT 1");
    reads(2, List.of(7, 9), "SELECT x FROM k WHERE g = '1' AND id > '5' ORDER BY id LIMIT 2");
    reads(2, List.of(5), "SELECT k.x FROM k JOIN k o ON o.id = '7' WHERE k.id = '5'");
    reads(2, List.of(5), "SELECT k.x FROM k JOIN k o ON o.id = k.id WHERE k.id = '5'");
    changes(1, "UPDATE k SET x = -1 WHERE id = '5'");
    changes(2, "UPDATE k SET x = -2 WHERE id IN ('5', '7')");
    // the record is read once to find it and once to delete it, as for a plain number
    changes(2, "DELETE FROM k WHERE id = '5'");
    reads(2, List.of(6, -2), "SELECT x FROM k WHERE id BETWEEN '5' AND '7' ORDER BY id");
  }

  /** The errors do not depend on the index. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = { "integer|5.0|22P02", "integer||22P02", "integer|abc|22P02", "integer|2147483648|22003",
      "bigint|5.0|22P02", "bigint|9223372036854775808|22003", "smallint|5.0|22P02", "smallint|32768|22003", "smallint|-32769|22003" })
  void aTextThatIsNoNumberIsRefused(final String type, final String text, final String sqlState) {
    create(type);
    run("CREATE TABLE empty (id " + type + ", g " + type + ", x integer)");
    final String literal = "'" + (text == null ? "" : text) + "'";
    for (final String condition : List.of("id = " + literal, "id IN ('5', " + literal + ")", "g = 1 AND id = " + literal, "id > " + literal))
      for (final String statement : List.of("SELECT x FROM k WHERE ", "UPDATE k SET x = 1 WHERE ", "DELETE FROM k WHERE ", "SELECT x FROM empty WHERE "))
        assertThatThrownBy(() -> run(statement + condition)).as(statement + condition)
            .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo(sqlState));
  }

  /** A column of text keeps the spelling. */
  @Test
  void aTextColumnComparesText() {
    run("CREATE TABLE t (id text PRIMARY KEY)");
    run("INSERT INTO t VALUES ('5'), ('005')");
    assertThat(values("SELECT id FROM t WHERE id = '5'")).isEqualTo(List.of("5"));
  }

  private void create(final String type) {
    run("CREATE TABLE k (id " + type + " PRIMARY KEY, g " + type + ", x integer)");
    run("INSERT INTO k SELECT g, g % 2, g FROM generate_series(0, " + (ROWS - 1) + ") g");
    run("CREATE INDEX ON k (g, id)");
  }

  private void reads(final int records, final List<Object> expected, final String sql) {
    final long before = recordsRead();
    assertThat(values(sql)).as(sql).isEqualTo(expected);
    assertThat(recordsRead() - before).as("records read by %s", sql).isEqualTo(records);
  }

  private void changes(final int records, final String sql) {
    final long before = recordsRead();
    run(sql);
    assertThat(recordsRead() - before).as("records read by %s", sql).isEqualTo(records);
  }

  private long recordsRead() {
    return ((Number) database.getStats().get("readRecord")).longValue();
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<Object> values(final String sql) {
    final List<Object> values = new ArrayList<>();
    try (final ResultSet result = database.query("postgresql", sql)) {
      while (result.hasNext()) {
        final Result row = result.next();
        values.add(row.getProperty(row.getPropertyNames().iterator().next()));
      }
    }
    return values;
  }
}
