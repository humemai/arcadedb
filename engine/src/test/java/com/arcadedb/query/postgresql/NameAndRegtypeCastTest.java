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
import com.arcadedb.query.postgresql.PostgreSQLCatalogException;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.eval.PostgreSQLEvaluationException;
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The casts to {@code name} and {@code regtype} (fork issue #560): the values and the errors are those of PostgreSQL 18 (the
 * values are also compared with a container in {@code PostgreSQLNameTypeTest} of the {@code postgresw} module).
 */
class NameAndRegtypeCastTest extends TestHelper {
  private String text(final String query) {
    try (final ResultSet rows = database.query("postgresql", query)) {
      final Object value = rows.next().getProperty("v");
      return String.valueOf(value);
    }
  }

  @Test
  void theTypeNamesAreBuiltOnceForAllTheRows() {
    database.command("postgresql", "CREATE TABLE t (n text)");
    database.transaction(() -> {
      for (int i = 0; i < 100; i++)
        database.command("postgresql", "INSERT INTO t VALUES ('t')");
    });
    final AtomicInteger builds = new AtomicInteger();
    RelationalCatalog.TEST_TYPE_NAMES_BUILD = builds::incrementAndGet;
    try {
      assertThat(text("SELECT count(n::regtype) + count(('_' || n)::regtype) AS v FROM t")).isEqualTo("200");
    } finally {
      RelationalCatalog.TEST_TYPE_NAMES_BUILD = null;
    }
    assertThat(builds).hasValue(1);
  }

  @Test
  void aNameIsCutTo63Bytes() {
    assertThat(text("SELECT repeat('a', 100)::name::text AS v")).hasSize(63);
    // 40 accented letters are 80 bytes: 31 of them fit, and a letter is never cut in two
    assertThat(text("SELECT repeat('é', 40)::name::text AS v")).hasSize(31);
    assertThat(text("SELECT 'abc'::name AS v")).isEqualTo("abc");
    assertThat(text("SELECT pg_typeof('abc'::name) AS v")).isEqualTo("name");
  }

  @Test
  void aRegtypeIsTheNameOfTheType() {
    assertThat(text("SELECT 'int4'::regtype AS v")).isEqualTo("integer");
    assertThat(text("SELECT 'varchar'::regtype AS v")).isEqualTo("character varying");
    assertThat(text("SELECT 'pg_catalog.timestamptz'::regtype AS v")).isEqualTo("timestamp with time zone");
    assertThat(text("SELECT 'int8[]'::regtype AS v")).isEqualTo("bigint[]");
    assertThat(text("SELECT pg_typeof('text'::regtype) AS v")).isEqualTo("regtype");
    assertThat(text("SELECT NULL::regtype AS v")).isEqualTo("null");
  }

  @Test
  void aNameThatIsNoTypeIsRefusedAsPostgreSqlRefusesIt() {
    assertThatThrownBy(() -> text("SELECT 'nosuch'::regtype AS v")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo("42704");
      assertThat(e.getMessage()).contains("type \"nosuch\" does not exist");
    });
  }

  @Test
  void aRegtypeNamesAnEnumTypeAndRefusesATypeThatOnlyPostgreSQLHas() {
    database.command("postgresql", "CREATE TYPE mood AS ENUM ('sad', 'ok')");
    assertThat(text("SELECT 'mood'::regtype AS v")).isEqualTo("mood");
    assertThat(text("SELECT 'public.mood'::regtype AS v")).isEqualTo("mood");
    // and its array type, under both of its names (fork issue #952)
    assertThat(text("SELECT 'mood[]'::regtype AS v")).isEqualTo("mood[]");
    assertThat(text("SELECT '_mood'::regtype AS v")).isEqualTo("mood[]");
    for (final String type : new String[] { "int4range", "pg_catalog.inet", "xml[]" })
      assertThatThrownBy(() -> database.query("postgresql", "SELECT '" + type + "'::regtype AS v").stream().count())
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("0A000"));
  }

  @Test
  void aLiteralOfNothingIsRefusedAlsoWhereNoRowEvaluatesTheCast() {
    database.command("postgresql", "CREATE TABLE none (id int)");
    for (final String from : new String[] { "FROM none", "WHERE false" }) {
      assertThatThrownBy(() -> database.query("postgresql", "SELECT 'nosuch'::regtype AS v " + from).stream().count())
          .isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> assertThat(e.getSqlState()).isEqualTo("42704"));
      assertThatThrownBy(() -> database.query("postgresql", "SELECT 'nosuch'::regclass AS v " + from).stream().count())
          .isInstanceOfSatisfying(PostgreSQLCatalogException.class, e -> assertThat(e.getSqlState()).isEqualTo("42P01"));
    }
  }

  @Test
  void aValueOfAnotherTypeHasNoCastToName() {
    assertThatThrownBy(() -> text("SELECT 5::name AS v")).isInstanceOfSatisfying(PostgreSQLEvaluationException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo("42846");
      assertThat(e.getMessage()).contains("cannot cast type integer to name");
    });
  }
}
