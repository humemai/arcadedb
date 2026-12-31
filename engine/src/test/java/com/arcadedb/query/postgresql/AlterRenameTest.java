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
import com.arcadedb.query.sql.executor.ResultSet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code ALTER INDEX ... RENAME TO} and {@code ALTER VIEW ... RENAME TO} (fork issue #960), with the errors of PostgreSQL 18.
 */
class AlterRenameTest extends TestHelper {
  @Override
  protected void beginTest() {
    sql("CREATE TABLE t (id integer PRIMARY KEY, a integer)");
    sql("INSERT INTO t VALUES (1, 1)");
    sql("CREATE INDEX i ON t (a)");
    sql("COMMENT ON INDEX i IS 'of i'");
    sql("CREATE VIEW v AS SELECT id FROM t");
    sql("COMMENT ON VIEW v IS 'of v'");
  }

  @Test
  void anIndexTakesItsNewNameAndComment() {
    sql("ALTER INDEX i RENAME TO i2");
    assertThat(indexes()).contains("i2").doesNotContain("i");
    assertThat(state("COMMENT ON INDEX i IS 'x'")).isEqualTo("42P01");
    // the name is free again
    sql("CREATE INDEX i ON t (a, id)");
    sql("DROP INDEX i2");
  }

  @Test
  void theIndexOfAKeyAndItsConstraintAreOneName() {
    sql("ALTER INDEX t_pkey RENAME TO pk");
    assertThat(values("SELECT constraint_name AS v FROM information_schema.table_constraints WHERE constraint_type = 'PRIMARY KEY'"))
        .containsExactly("pk");
    sql("ALTER TABLE t DROP CONSTRAINT pk");
  }

  @Test
  void aViewTakesItsNewName() {
    sql("ALTER VIEW v RENAME TO w");
    assertThat(values("SELECT id AS v FROM w")).containsExactly("1");
    assertThat(state("SELECT * FROM v")).isEqualTo("42P01");
    assertThat(values("SELECT obj_description('w'::regclass) AS v")).containsExactly("of v");
    // ALTER INDEX takes a view, as in PostgreSQL
    sql("ALTER INDEX w RENAME TO v");
    sql("DROP VIEW v");
  }

  @Test
  void aViewThatAnotherViewReadsKeepsItsName() {
    sql("CREATE VIEW w AS SELECT * FROM v");
    assertThat(state("ALTER VIEW v RENAME TO x")).isEqualTo("0A000");
    assertThat(values("SELECT id AS v FROM w")).containsExactly("1");
  }

  @Test
  void theErrorsAreThoseOfPostgreSql() {
    assertThat(state("ALTER INDEX nope RENAME TO x")).isEqualTo("42P01");
    assertThat(state("ALTER VIEW nope RENAME TO x")).isEqualTo("42P01");
    assertThat(state("ALTER INDEX IF EXISTS nope RENAME TO x")).isNull();
    assertThat(state("ALTER VIEW IF EXISTS nope RENAME TO x")).isNull();
    assertThat(state("ALTER VIEW t RENAME TO x")).isEqualTo("42809");
    for (final String taken : new String[] { "t", "v", "i", "t_pkey" }) {
      assertThat(state("ALTER INDEX i RENAME TO " + taken)).as(taken).isEqualTo("42P07");
      assertThat(state("ALTER VIEW v RENAME TO " + taken)).as(taken).isEqualTo("42P07");
    }
  }

  @Test
  void aRollbackGivesTheNamesBack() {
    database.begin();
    sql("ALTER INDEX i RENAME TO i2");
    sql("ALTER VIEW v RENAME TO w");
    database.rollback();

    assertThat(indexes()).contains("i").doesNotContain("i2");
    assertThat(values("SELECT id AS v FROM v")).containsExactly("1");
    assertThat(state("SELECT * FROM w")).isEqualTo("42P01");
    assertThat(values("SELECT obj_description('v'::regclass) AS v")).containsExactly("of v");
  }

  @Test
  void aSearchPathWithoutPublicFindsNeitherIndexNorView() {
    SessionSettings.set(name -> "search_path".equals(name) ? "" : null);
    try {
      assertThat(state("ALTER INDEX i RENAME TO x")).isEqualTo("42P01");
      assertThat(state("ALTER INDEX t RENAME TO x")).isEqualTo("42P01");
      assertThat(state("ALTER VIEW v RENAME TO x")).isEqualTo("42P01");
      assertThat(state("ALTER INDEX IF EXISTS i RENAME TO x")).isNull();
      assertThat(state("ALTER VIEW IF EXISTS v RENAME TO x")).isNull();
      sql("ALTER INDEX public.i RENAME TO i2");
    } finally {
      SessionSettings.set(null);
    }
    assertThat(indexes()).containsExactlyInAnyOrder("i2");
  }

  @Test
  void anIndexGoesBeforeATableWhoseNameDiffersInCase() {
    sql("CREATE TABLE \"I\" (id integer)");
    sql("ALTER INDEX i RENAME TO i2");
    assertThat(indexes()).containsExactlyInAnyOrder("i2");
    assertThat(values("SELECT count(*) AS v FROM \"I\"")).containsExactly("0");
  }

  @Test
  void aRenameProtectsTheResolvedNameUntilCommit() throws Exception {
    try (final var other = Executors.newSingleThreadExecutor()) {
      sql("BEGIN");
      sql("ALTER INDEX i RENAME TO \"Mixed\"");
      // The unquoted lookup resolves to the same declaration as the quoted one.
      assertThat(other.submit(() -> state("ALTER INDEX mixed RENAME TO stolen")).get(30, TimeUnit.SECONDS)).isEqualTo("55P03");
      assertThat(other.submit(() -> state("DROP INDEX \"Mixed\"")).get(30, TimeUnit.SECONDS)).isEqualTo("55P03");
      sql("COMMIT");
      other.submit(() -> sql("ALTER INDEX mixed RENAME TO settled")).get(30, TimeUnit.SECONDS);
      assertThat(indexes()).containsExactly("settled");
      other.submit(() -> sql("DROP INDEX settled")).get(30, TimeUnit.SECONDS);
      assertThat(indexes()).isEmpty();
    }
  }

  @Test
  void rollbackToSavepointReleasesOnlyTheLaterIndexName() throws Exception {
    try (final var other = Executors.newSingleThreadExecutor()) {
      sql("BEGIN");
      sql("ALTER INDEX i RENAME TO retained");
      sql("SAVEPOINT s");
      sql("ALTER INDEX retained RENAME TO transient_name");
      assertThat(other.submit(() -> state("DROP INDEX transient_name")).get(30, TimeUnit.SECONDS)).isEqualTo("55P03");
      sql("ROLLBACK TO s");
      assertThat(indexes()).containsExactly("retained");
      other.submit(() -> {
        PostgreSQLQueryEngine.requireSettledIndex(database, database.getSchema().getType("t"), "transient_name");
        assertThat(state("DROP INDEX retained")).isEqualTo("55P03");
      }).get(30, TimeUnit.SECONDS);
      sql("ROLLBACK");
      assertThat(indexes()).containsExactly("i");
      assertThat(values("SELECT obj_description('i'::regclass) AS v")).containsExactly("of i");
    }
  }

  @Test
  void theOldNameOfAnIndexIsHeldUntilTheTransactionEnds() {
    database.begin();
    sql("ALTER INDEX i RENAME TO i2");
    // for every other transaction: a rollback gives the index its name back
    assertThat(CompletableFuture.supplyAsync(() -> state("CREATE TABLE i (id integer)")).join()).isNotNull();
    database.rollback();
    assertThat(indexes()).containsExactlyInAnyOrder("i");
  }

  @Test
  void theIndexOfExactlyTheNameIsTheOneRenamed() {
    sql("CREATE TABLE u (b integer)");
    sql("CREATE INDEX \"Idx\" ON t (id, a)");
    sql("CREATE INDEX idx ON u (b)");
    sql("ALTER INDEX idx RENAME TO z");
    assertThat(indexes()).containsExactlyInAnyOrder("i", "Idx");
  }

  private List<String> indexes() {
    return List.copyOf(com.arcadedb.query.postgresql.catalog.DeclaredIndexes.of(database.getSchema().getType("t")).keySet());
  }

  /** The SQLSTATE that the statement fails with, {@code null} when it runs. */
  private String state(final String statement) {
    try {
      sql(statement);
      return null;
    } catch (final RuntimeException e) {
      return PostgreSQLErrors.sqlState(e);
    }
  }

  private void sql(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<String> values(final String query) {
    try (final ResultSet rows = database.command("postgresql", query)) {
      return rows.stream().map(row -> String.valueOf(row.<Object>getProperty("v"))).collect(Collectors.toList());
    }
  }
}
