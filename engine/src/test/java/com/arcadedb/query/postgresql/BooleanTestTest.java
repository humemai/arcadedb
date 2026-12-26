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

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code IS [NOT] TRUE}, {@code FALSE}, and {@code UNKNOWN} (fork issue #955). The answers are those of PostgreSQL 18.
 */
class BooleanTestTest extends TestHelper {
  @Override
  protected void beginTest() {
    sql("CREATE TABLE t (id integer, b boolean)");
    sql("INSERT INTO t VALUES (1, true), (2, false), (3, NULL)");
    sql("CREATE TABLE u (id integer, f boolean)");
    sql("INSERT INTO u VALUES (1, true), (2, NULL)");
  }

  @Test
  void eachFormAnswersTrueOrFalseAndNeverNull() {
    for (final String[] form : new String[][] { { "TRUE", "true false false" }, { "FALSE", "false true false" },
        { "UNKNOWN", "false false true" }, { "NOT TRUE", "false true true" }, { "NOT FALSE", "true false true" },
        { "NOT UNKNOWN", "true true false" } })
      assertThat(String.join(" ", values("SELECT b IS " + form[0] + " AS v FROM t ORDER BY id"))).as(form[0]).isEqualTo(form[1]);
  }

  @Test
  void itBindsWeakerThanAComparisonAndStrongerThanNot() {
    assertThat(values("SELECT id AS v FROM t WHERE id = 1 IS FALSE ORDER BY id")).containsExactly("2", "3");
    assertThat(values("SELECT id AS v FROM t WHERE NOT b IS TRUE ORDER BY id")).containsExactly("2", "3");
    assertThat(values("SELECT id AS v FROM t WHERE b AND id > 1 IS TRUE ORDER BY id")).isEmpty();
  }

  @Test
  void anOuterJoinKeepsTheRowsThatItExtendsWithNulls() {
    assertThat(values("SELECT t.id AS v FROM t LEFT JOIN u ON u.id = t.id WHERE u.f IS NOT TRUE ORDER BY 1"))
        .containsExactly("2", "3");
    assertThat(values("SELECT t.id AS v FROM t LEFT JOIN u ON u.id = t.id WHERE u.f IS UNKNOWN ORDER BY 1"))
        .containsExactly("2", "3");
    assertThat(values("SELECT COALESCE(u.id, 0) AS v FROM t LEFT JOIN u ON u.id = t.id AND u.f IS NOT TRUE ORDER BY t.id"))
        .containsExactly("0", "2", "0");
  }

  @Test
  void aCheckAViewAndAnIndexedColumnReadIt() {
    sql("CREATE TABLE c (b boolean CHECK (b IS NOT FALSE))");
    sql("INSERT INTO c VALUES (NULL)");
    assertThatThrownBy(() -> sql("INSERT INTO c VALUES (false)")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).isEqualTo("23514"));
    assertThat(values("SELECT check_clause AS v FROM information_schema.check_constraints")).contains("(b IS NOT FALSE)");

    sql("CREATE VIEW w AS SELECT id, b IS NOT TRUE AS x FROM t");
    assertThat(values("SELECT id AS v FROM w WHERE x ORDER BY id")).containsExactly("2", "3");

    sql("CREATE INDEX tb ON t (b)");
    assertThat(values("SELECT id AS v FROM t WHERE b IS NOT TRUE ORDER BY id")).containsExactly("2", "3");
  }

  @Test
  void anOperandThatIsNoBooleanIsRefused() {
    assertThatThrownBy(() -> values("SELECT id IS NOT FALSE AS v FROM t"))
        .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
          assertThat(e.getSqlState()).isEqualTo("42804");
          assertThat(e.getMessage()).contains("argument of IS NOT FALSE must be type boolean, not type integer");
        });
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> values(final String query) {
    try (final ResultSet rows = database.query("postgresql", query)) {
      return rows.stream().map(row -> String.valueOf(row.<Object>getProperty("v"))).collect(Collectors.toList());
    }
  }
}
