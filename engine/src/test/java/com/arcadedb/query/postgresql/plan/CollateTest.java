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
import com.arcadedb.query.postgresql.PostgreSQLCatalogException;
import com.arcadedb.query.postgresql.PostgreSQLFeatureNotSupportedException;
import com.arcadedb.query.postgresql.PostgreSQLSyntaxException;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code COLLATE "C"}, {@code "POSIX"} and {@code ucs_basic} are taken, because text has that order here anyway (fork issue
 * 924). The answers and the SQLSTATEs are those of PostgreSQL 18.
 */
class CollateTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE t (id integer PRIMARY KEY, c text COLLATE \"C\", v varchar(5) NOT NULL COLLATE pg_catalog.\"C\", n integer)");
    run("INSERT INTO t VALUES (1, 'b', 'b', 1), (2, 'A', 'é', 2), (3, 'é', 'A', 3), (4, 'a', 'a', 4)");
  }

  @Test
  void theOrderAndTheComparisonsAreThoseOfText() {
    for (final String name : List.of("\"C\"", "\"POSIX\"", "ucs_basic", "UCS_BASIC", "pg_catalog.\"C\""))
      assertThat(column("SELECT c FROM t ORDER BY c COLLATE " + name)).as(name).containsExactly("A", "a", "b", "é");
    assertThat(column("SELECT c FROM t ORDER BY c COLLATE \"C\" DESC LIMIT 2")).containsExactly("é", "b");
    assertThat(column("SELECT c FROM t WHERE c COLLATE \"C\" > 'a' ORDER BY 1")).containsExactly("b", "é");
    assertThat(column("SELECT c FROM t WHERE c > 'a' COLLATE \"C\" ORDER BY 1")).containsExactly("b", "é");
    assertThat(column("SELECT c FROM t WHERE c COLLATE \"C\" = 'a' COLLATE \"C\"")).containsExactly("a");
    assertThat(rows("SELECT min(c COLLATE \"C\"), max(v COLLATE \"C\"), max(c) COLLATE \"C\" FROM t")).containsExactly(List.of("A", "é", "é"));
    assertThat(column("SELECT c COLLATE \"C\" FROM t GROUP BY c COLLATE \"C\" ORDER BY 1")).containsExactly("A", "a", "b", "é");
    assertThat(column("SELECT c COLLATE \"C\" FROM t GROUP BY c ORDER BY 1")).containsExactly("A", "a", "b", "é");
    assertThat(column("SELECT CAST(id AS text) COLLATE \"C\" FROM t ORDER BY 1")).containsExactly("1", "2", "3", "4");
    assertThat(rows("SELECT 'x' COLLATE \"C\", NULL COLLATE \"C\"")).containsExactly(Arrays.asList("x", null));
    assertThat(column("SELECT upper(c) COLLATE \"C\" FROM t WHERE id = 1")).containsExactly("B");
    // the column keeps its name, and its length
    try (final ResultSet resultSet = database.command("postgresql", "SELECT c COLLATE \"C\" FROM t WHERE id = 1")) {
      assertThat(resultSet.next().getPropertyNames()).containsExactly("c");
    }
  }

  @Test
  void aColumnAndAnIndexTakeIt() {
    run("CREATE INDEX ON t (v COLLATE \"C\")");
    run("CREATE INDEX ON t (c COLLATE \"POSIX\" DESC)");
    assertThat(rows("EXPLAIN SELECT id FROM t WHERE v COLLATE \"C\" = 'a'").toString()).contains("FETCH FROM INDEX t[v]");
    assertThat(column("SELECT id FROM t WHERE v COLLATE \"C\" = 'a'")).containsExactly(4);
    // a list is looked up in a table that is large enough for it
    run("CREATE TABLE w (v text)");
    run("CREATE INDEX ON w (v)");
    for (int i = 0; i < 200; i++)
      run("INSERT INTO w VALUES ('k" + i + "')");
    assertThat(rows("EXPLAIN SELECT v FROM w WHERE v COLLATE \"C\" IN ('k1', 'k2')").toString()).contains("FETCH FROM INDEX w[v]");
    run("CREATE TABLE u (a varchar(3) NOT NULL COLLATE \"POSIX\" DEFAULT 'a', b char(3) COLLATE ucs_basic, c text[] COLLATE \"C\")");
    run("ALTER TABLE u ADD COLUMN d text COLLATE \"C\"");
    run("INSERT INTO u (b) VALUES ('b')");
    assertThat(column("SELECT a FROM u")).containsExactly("a");
  }

  @Test
  void whatPostgreSQLRefusesIsRefused() {
    fails("42804", "SELECT n COLLATE \"C\" FROM t");
    fails("42804", "SELECT c FROM t ORDER BY 1 COLLATE \"C\"");
    fails("42804", "CREATE INDEX ON t (n COLLATE \"C\")");
    fails("42804", "CREATE TABLE u (a integer COLLATE \"C\")");
    fails("42804", "CREATE TABLE u (a serial COLLATE \"C\")");
    fails("42601", "CREATE TABLE u (a text COLLATE \"C\" COLLATE \"C\")");
    fails("42601", "CREATE TABLE u (a text CONSTRAINT x COLLATE \"C\")");
    fails("42703", "SELECT c AS x FROM t ORDER BY x COLLATE \"C\"");
    fails("42803", "SELECT c, count(*) FROM t GROUP BY c COLLATE \"C\"");
    fails("42P10", "SELECT DISTINCT c FROM t ORDER BY c COLLATE \"C\"");
    fails("42P21", "SELECT v COLLATE \"C\" = c COLLATE \"POSIX\" FROM t");
  }

  /** Other collations, and what PostgreSQL does for the ASCII letters only under these. */
  @Test
  void whatWouldAnswerOtherwiseIsRefused() {
    for (final String sql : List.of("SELECT c FROM t ORDER BY c COLLATE \"default\"", "SELECT c FROM t ORDER BY c COLLATE \"en_US\"",
        "SELECT c COLLATE c FROM t", "SELECT c COLLATE posix FROM t", "SELECT c COLLATE public.\"C\" FROM t",
        "CREATE TABLE u (a text COLLATE \"en_US\")", "CREATE INDEX ON t (c COLLATE \"en_US\")",
        "SELECT upper(c COLLATE \"C\") FROM t", "SELECT lower(c || 'x' COLLATE \"C\") FROM t", "SELECT initcap(max(c COLLATE \"C\")) FROM t",
        "SELECT c ILIKE 'É' COLLATE \"C\" FROM t", "SELECT c COLLATE \"C\" ILIKE 'É' FROM t", "SELECT c COLLATE \"C\" ~* 'É' FROM t",
        "SELECT c COLLATE \"C\" ~ '\\w' FROM t", "SELECT regexp_replace(c COLLATE \"C\", '\\w', 'x') FROM t",
        "SELECT c COLLATE \"C\" SIMILAR TO '\\w' FROM t"))
      fails("0A000", sql);
    // LIKE compares the characters themselves
    assertThat(column("SELECT c FROM t WHERE c COLLATE \"C\" LIKE 'é'")).containsExactly("é");
  }

  private void fails(final String state, final String sql) {
    assertThatThrownBy(() -> rows(sql)).as(sql)
        .satisfies(e -> assertThat(sqlState(e)).isEqualTo(state));
  }

  private static String sqlState(final Throwable e) {
    return switch (e) {
      case PostgreSQLEvaluationException error -> error.getSqlState();
      case PostgreSQLCatalogException error -> error.getSqlState();
      case PostgreSQLSyntaxException error -> error.getSqlState();
      case PostgreSQLFeatureNotSupportedException error -> error.getSqlState();
      default -> e.toString();
    };
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<Object> column(final String sql) {
    return rows(sql).stream().map(row -> row.get(0)).toList();
  }

  private List<List<Object>> rows(final String sql) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> (Object) row.getProperty(name)).toList());
      }
    }
    return rows;
  }
}
