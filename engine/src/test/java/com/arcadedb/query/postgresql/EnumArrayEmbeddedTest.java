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

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Arrays of the labels of an enum type for a caller outside the PostgreSQL protocol (fork issue #999). The comparison with
 * PostgreSQL 18 is {@code PostgreSQLEnumArrayValueTest} of the {@code postgresw} module.
 */
class EnumArrayEmbeddedTest extends TestHelper {
  private void command(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<Object> column(final String statement) {
    final List<Object> out = new ArrayList<>();
    try (final ResultSet rows = database.query("postgresql", statement)) {
      while (rows.hasNext())
        out.add(rows.next().getProperty("a"));
    }
    return out;
  }

  private void fails(final String statement, final String sqlState) {
    assertThatThrownBy(() -> command(statement)).as(statement).isInstanceOfSatisfying(PostgreSQLEvaluationException.class,
        e -> assertThat(e.getSqlState()).as(statement + ": " + e.getMessage()).isEqualTo(sqlState));
  }

  @Test
  void theLabelsAreStringsAndAnArrayOfThemIsStoredAsText() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    assertThat(column("SELECT '{sad,ok}'::mood[] AS a")).containsExactly(List.of("sad", "ok"));
    command("CREATE TABLE c (id int PRIMARY KEY, a char(20))");
    command("INSERT INTO c VALUES (1, '{sad,ok}'::mood[])");
    assertThat(column("SELECT rtrim(a) AS a FROM c")).containsExactly("{sad,ok}");
  }

  @Test
  void aSubscriptKeepsTheEnumTypeAndItsDeclaredOrder() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
    assertThat(column("SELECT ('{sad,ok}'::mood[])[1] < ('{sad,ok}'::mood[])[2] AS a")).containsExactly(true);
    assertThat(column("SELECT pg_typeof(('{sad}'::mood[])[2])::text AS a")).containsExactly("mood");
    assertThat(column("SELECT ('{NULL,ok}'::mood[])[1] AS a")).containsOnlyNulls();
    assertThat(column("SELECT ('{sad,ok}'::mood[])[2] AS a")).containsExactly("ok");
    fails("SELECT ('{sad}'::mood[])[1] = 'missing'", "22P02");
  }

  @Test
  void anEnumArrayIsToldFromOtherArraysByItsType() {
    command("CREATE TYPE mood AS ENUM ('sad', 'ok')");
    command("CREATE TYPE color AS ENUM ('red')");
    assertThat(column("SELECT pg_typeof('{sad}'::mood[])::text AS a")).containsExactly("mood[]");
    fails("SELECT '{sad}'::mood[] UNION SELECT '{red}'::color[]", "42846");
    fails("SELECT '{sad}'::mood[] UNION SELECT '{1}'::int4[]", "42846");
    fails("SELECT '{sad}'::mood[] = '{sad}'::mood[]", "0A000");
    // two arrays of which one is of enum labels are of one type, or they are not put together
    fails("SELECT CASE WHEN true THEN '{sad}'::mood[] ELSE '{red}'::color[] END", "42804");
    fails("SELECT COALESCE('{sad}'::mood[], '{x}'::text[])", "42804");
    fails("SELECT '{sad}'::mood[] || '{red}'::color[]", "42883");
    assertThatThrownBy(() -> command("SELECT array_cat('{sad}'::mood[], '{x}'::text[])"))
        .hasMessageContaining("function array_cat");
    assertThat(column("SELECT '{sad}'::mood[] || '{ok}'::mood[] AS a")).containsExactly(List.of("sad", "ok"));
    assertThatThrownBy(() -> command("CREATE TABLE copied AS SELECT '{sad}'::mood[] AS a"))
        .hasMessageContaining("A column of type mood[] is not supported");
    // the arrays of the other types are compared as before
    command("CREATE TABLE t (a text[], b int4[])");
    command("INSERT INTO t VALUES ('{y}', '{1}')");
    assertThat(column("SELECT (a <> '{x}' AND b < '{9}') AS a FROM t")).containsExactly(true);
  }
}
