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
import com.arcadedb.database.DatabaseFactory;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.catalog.CatalogOids;
import com.arcadedb.query.postgresql.catalog.DeclaredIndexes;
import com.arcadedb.query.postgresql.catalog.DroppedIndexes;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.catalog.Table;
import com.arcadedb.schema.DocumentType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * {@code DROP INDEX} in a transaction block (fork issue #1056): the name goes at once, the index of the engine at the commit, so a
 * rollback has nothing to build. A unique index is not dropped in a block.
 */
class DropIndexInTransactionTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, b int, u int)");
    run("CREATE INDEX t_a ON t (a)");
    run("CREATE INDEX t_b ON t (b)");
    run("CREATE UNIQUE INDEX t_u ON t (u)");
    run("INSERT INTO t VALUES (1, 1, 1, 1)");
  }

  @Test
  void aCommitDropsTheIndex() {
    run("BEGIN");
    run("DROP INDEX t_a, t_b");
    assertThat(indexNames()).containsExactly("t_pkey", "t_u");
    assertState("DROP INDEX t_a", "42704");
    run("ROLLBACK");
    run("BEGIN");
    run("DROP INDEX t_a, t_b");
    run("INSERT INTO t VALUES (2, 2, 2, 2)");
    run("COMMIT");
    assertThat(indexNames()).containsExactly("t_pkey", "t_u");
    assertThat(indexedColumns()).containsExactly("[id]", "[u]");
    run("INSERT INTO t VALUES (3, 1, 1, 3)");
  }

  @Test
  void aRollbackBringsTheIndexBack() {
    run("BEGIN");
    run("DROP INDEX t_a");
    run("DROP INDEX t_b");
    run("INSERT INTO t VALUES (2, 2, 2, 2)");
    run("ROLLBACK");
    assertWhole();
  }

  @Test
  void aRollbackToASavepointBringsTheIndexBack() {
    run("BEGIN");
    run("INSERT INTO t VALUES (2, 2, 2, 2)");
    run("SAVEPOINT s");
    run("DROP INDEX t_b");
    run("ROLLBACK TO SAVEPOINT s");
    assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey", "t_u");
    run("COMMIT");
    assertWhole();
  }

  @Test
  void aFailedStatementLaterInTheBlockBringsTheIndexBack() {
    run("BEGIN");
    run("DROP INDEX t_b");
    assertState("SELECT nope FROM t", "42703");
    run("COMMIT");
    assertWhole();
  }

  @Test
  void otherSessionsFindTheNameFreeButNotTheTable() {
    run("BEGIN");
    run("DROP INDEX t_b");
    // another session, while the drop is not committed
    inAnotherSession(() -> {
      assertThat(indexNames()).containsExactly("t_a", "t_pkey", "t_u");
      assertState("CREATE INDEX other ON t (a)", "55P03");
      run("CREATE TABLE u (a int)");
      assertState("CREATE INDEX t_b ON u (a)", "42P07");
    });
    run("ROLLBACK");
    assertWhole();
  }

  @Test
  void aUniqueIndexIsNotDroppedInABlock() {
    run("CREATE UNIQUE INDEX part_i ON t (a) WHERE b > 0");
    run("CREATE INDEX on_key ON t (id)");
    run("CREATE TABLE child (id int PRIMARY KEY, u int REFERENCES t (u))");
    run("CREATE TABLE l (source_id int NOT NULL REFERENCES t (id) ON DELETE CASCADE,"
        + " target_id int NOT NULL REFERENCES t (id) ON DELETE CASCADE, PRIMARY KEY (source_id, target_id))");
    run("CREATE INDEX l_ends ON l (source_id, target_id)");
    final List<String> listed = indexNames();
    for (final String drop : List.of("t_u", "t_pkey", "part_i", "on_key", "t_a, t_u", "t_u CASCADE", "\"l[@out,@in]\"")) {
      run("BEGIN");
      final Throwable refusal = catchThrowable(() -> run("DROP INDEX " + drop));
      assertThat(refusal).as(drop).isNotNull();
      assertThat(PostgreSQLErrors.sqlState(refusal)).as(drop).isEqualTo("0A000");
      assertThat(PostgreSQLErrors.hint(refusal)).as(drop).contains("autocommit");
      run("ROLLBACK");
      assertThat(indexNames()).isEqualTo(listed);
    }
    // a name over the ends of a link table has no index of the engine of its own: it goes, and the unique index stays
    run("BEGIN");
    run("DROP INDEX l_ends");
    run("COMMIT");
    assertThat(database.getSchema().existsIndex("l[@out,@in]")).isTrue();
    assertThat(DeclaredIndexes.of(database.getSchema().getType("l"))).isEmpty();
  }

  @Test
  void aFailedAlterTableOfACallerKeepsNoDroppedIndex() {
    database.begin();
    run("DROP INDEX t_a");
    assertState("ALTER TABLE t DROP COLUMN a, ADD CONSTRAINT high CHECK (b > 100)", "23514");
    database.commit();
    assertThat(indexNames()).containsExactly("t_b", "t_pkey", "t_u");
    assertThat(indexedColumns()).containsExactly("[b]", "[id]", "[u]");
  }

  @Test
  void theTableCanGoToo() {
    for (final String end : List.of("ROLLBACK", "COMMIT")) {
      run("BEGIN");
      run("DROP INDEX t_a");
      run("DROP INDEX t_b");
      run("DROP TABLE t");
      run(end);
      if (end.equals("ROLLBACK"))
        assertWhole();
    }
    assertThat(database.getSchema().existsType("t")).isFalse();
  }

  @Test
  void theColumnCanGoToo() {
    for (final String end : List.of("ROLLBACK", "COMMIT")) {
      run("BEGIN");
      run("DROP INDEX t_b");
      run("ALTER TABLE t DROP COLUMN b");
      run(end);
      if (end.equals("ROLLBACK"))
        assertWhole();
    }
    assertThat(indexedColumns()).containsExactly("[a]", "[id]", "[u]");
  }

  @Test
  void theNameIsFreeButTheColumnsWaitForTheCommit() {
    run("BEGIN");
    run("DROP INDEX t_a");
    for (final String change : List.of("CREATE INDEX t_a ON t (a)", "ALTER TABLE t RENAME COLUMN a TO c")) {
      run("SAVEPOINT s");
      assertState(change, "0A000");
      run("ROLLBACK TO SAVEPOINT s");
    }
    run("CREATE INDEX t_a ON t (a, b)");
    run("COMMIT");
    assertThat(indexedColumns()).containsExactly("[a, b]", "[b]", "[id]", "[u]");
    run("CREATE INDEX again ON t (a)");
  }

  @Test
  void anIndexMadeInTheBlockCanBeDroppedInIt() {
    for (final String end : List.of("ROLLBACK", "COMMIT")) {
      run("BEGIN");
      run("CREATE INDEX made ON t (a, b)");
      run("DROP INDEX made");
      run(end);
      assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey", "t_u");
      assertThat(indexedColumns()).containsExactly("[a]", "[b]", "[id]", "[u]");
    }
  }

  @Test
  void aClusterStillRefuses(@TempDir final Path dir) {
    try (var factory = new DatabaseFactory(dir.resolve("ha").toString()).setReplicatedNode(true); var node = factory.create()) {
      node.command("postgresql", "CREATE TABLE t (a int)").close();
      node.command("postgresql", "CREATE INDEX i ON t (a)").close();
      node.command("postgresql", "BEGIN").close();
      try {
        assertThatThrownBy(() -> node.command("postgresql", "DROP INDEX i").close())
            .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("0A000"));
      } finally {
        node.command("postgresql", "ROLLBACK").close();
      }
    }
  }

  private void assertWhole() {
    assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey", "t_u");
    assertThat(indexedColumns()).containsExactly("[a]", "[b]", "[id]", "[u]");
  }

  @Test
  void anIndexThatAnotherCallerMadeInItsPlaceStays() {
    run("BEGIN");
    run("DROP INDEX t_a");
    inAnotherSession(() -> {
      database.command("sql", "DROP INDEX `" + indexOn("a") + "`").close();
      database.command("sql", "CREATE INDEX ON t (a) NOTUNIQUE").close();
    });
    run("COMMIT");
    assertThat(indexedColumns()).containsExactly("[a]", "[b]", "[id]", "[u]");
  }

  @Test
  void theDeclarationStaysUntilTheCommit() {
    run("BEGIN");
    run("DROP INDEX t_a");
    final DocumentType type = database.getSchema().getType("t");
    final String written = type.getCustomValue("postgresql_indexes").toString();
    assertThat(written).contains("t_a");
    // as a server that starts again reads it: the drop that hid the name is gone with the process
    type.setCustomValue("postgresql_indexes", written.replaceAll("\"dropped\":\"[^\"]*\"", "\"dropped\":\"of another run\""));
    assertThat(DeclaredIndexes.of(type)).containsKey("t_a");
    type.setCustomValue("postgresql_indexes", written);
    run("COMMIT");
    assertThat(type.getCustomValue("postgresql_indexes").toString()).doesNotContain("t_a").doesNotContain("dropped");
  }

  @Test
  void aRollbackKeepsTheNameThatASharedIndexIsListedBy() {
    run("CREATE INDEX z_second ON t (a)");
    final List<String> listed = indexNames();
    assertThat(listed).contains("t_a").doesNotContain("z_second");
    run("BEGIN");
    run("DROP INDEX t_a");
    assertThat(indexNames()).contains("z_second").doesNotContain("t_a");
    run("ROLLBACK");
    assertThat(indexNames()).isEqualTo(listed);
    // and a statement that writes the names again keeps their order
    run("CREATE INDEX later ON t (a, b)");
    assertThat(indexNames()).contains("t_a").doesNotContain("z_second");
  }

  @Test
  void theNameOfADroppedIndexCanBeUsedAgain() {
    for (final String end : List.of("ROLLBACK", "COMMIT")) {
      run("BEGIN");
      run("DROP INDEX t_a");
      run("CREATE INDEX t_a ON t (a, b)");
      run("DROP INDEX t_a");
      run("CREATE INDEX t_a ON t (b, a)");
      run(end);
      if (end.equals("ROLLBACK"))
        assertWhole();
    }
    final DocumentType type = database.getSchema().getType("t");
    assertThat(DeclaredIndexes.of(type).get("t_a").columns()).containsExactly("b", "a");
    assertThat(indexedColumns()).containsExactly("[b, a]", "[b]", "[id]", "[u]");
  }

  @Test
  void aColumnDroppedAfterASavepointLeavesTheIndexToBeDropped() {
    run("BEGIN");
    run("DROP INDEX t_b");
    run("SAVEPOINT s");
    run("ALTER TABLE t DROP COLUMN b");
    run("ROLLBACK TO SAVEPOINT s");
    assertThat(indexNames()).containsExactly("t_a", "t_pkey", "t_u");
    run("COMMIT");
    assertThat(indexedColumns()).containsExactly("[a]", "[id]", "[u]");
  }

  @Test
  void aUniqueConstraintCanTakeThePlaceOfADroppedIndex() {
    for (final String index : List.of("t_a", "t_b")) {
      final String column = index.substring(2);
      final List<String> listed = indexNames();
      for (final String end : List.of("ROLLBACK", "COMMIT")) {
        run("BEGIN");
        run("DROP INDEX " + index);
        run("SAVEPOINT s");
        run("ALTER TABLE t ADD CONSTRAINT uq_" + column + " UNIQUE (" + column + ")");
        assertThat(indexNames()).contains("uq_" + column);
        run("ROLLBACK TO SAVEPOINT s");
        assertThat(indexNames()).doesNotContain("uq_" + column, index);
        run("ALTER TABLE t ADD CONSTRAINT uq_" + column + " UNIQUE (" + column + ")");
        run(end);
        if (end.equals("ROLLBACK")) {
          assertThat(indexNames()).isEqualTo(listed);
        }
      }
      assertThat(indexNames()).contains("uq_" + column).doesNotContain(index);
      assertState("INSERT INTO t VALUES (9, " + (column.equals("a") ? "1, 9" : "9, 1") + ", 9)", "23505");
    }
  }

  @Test
  void theTypeOfAColumnWaitsForTheCommit() {
    run("BEGIN");
    run("DROP INDEX t_a");
    assertState("ALTER TABLE t ALTER COLUMN a TYPE bigint", "0A000");
    run("ROLLBACK");
    assertWhole();
  }

  @Test
  @Timeout(60)
  void aHierarchyOfManyPathsIsWalkedOnce() {
    run("BEGIN");
    run("DROP INDEX t_a");
    database.command("sql", "CREATE DOCUMENT TYPE a0").close();
    database.command("sql", "CREATE DOCUMENT TYPE b0").close();
    for (int i = 1; i <= 32; i++)
      for (final String side : List.of("a", "b"))
        database.command("sql", "CREATE DOCUMENT TYPE " + side + i + " EXTENDS a" + (i - 1) + ", b" + (i - 1)).close();
    final DocumentType bottom = database.getSchema().getType("a32");
    assertThat(DroppedIndexes.isPending(bottom, index -> true)).isFalse();
    run("ROLLBACK");
  }

  @Test
  void theTableIsHeldUntilTheIndexIsDropped() {
    run("BEGIN");
    run("DROP INDEX t_a");
    // a commit of a caller that holds the database lock returns before the index is dropped
    ((DatabaseInternal) database).executeInReadLock(() -> {
      database.commit();
      return null;
    });
    // and a transaction does not run what is owed
    database.begin();
    try {
      assertState("ALTER TABLE t ADD CONSTRAINT uq_a UNIQUE (a)", "55P03");
    } finally {
      database.rollback();
    }
    run("ALTER TABLE t ADD CONSTRAINT uq_a UNIQUE (a)");
    assertThat(indexNames()).containsExactly("t_b", "t_pkey", "t_u", "uq_a");
  }

  private String indexOn(final String column) {
    return database.getSchema().getType("t").getAllIndexes(false).stream()
        .filter(index -> index.getPropertyNames().equals(List.of(column))).findFirst().orElseThrow().getName();
  }

  /** The names that {@code pg_indexes} lists for the table. */
  private List<String> indexNames() {
    final Table table = RelationalCatalog.of(database).tables().stream().filter(each -> each.name().equals("t")).findFirst()
        .orElseThrow();
    final DocumentType type = table.documentType();
    return CatalogOids.indexes(List.of(type), Map.of(type.getName(), table), new HashSet<>()).stream().map(CatalogOids.Index::name)
        .sorted().toList();
  }

  private List<String> indexedColumns() {
    return database.getSchema().getType("t").getAllIndexes(false).stream().map(index -> index.getPropertyNames().toString())
        .sorted().toList();
  }

  private void inAnotherSession(final Runnable work) {
    CompletableFuture.runAsync(work).join();
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private void assertState(final String statement, final String state) {
    assertThatThrownBy(() -> run(statement)).satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo(state));
  }
}
