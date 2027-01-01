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

/**
 * {@code DROP INDEX} in a transaction block (fork issue #1056): the name goes at once, the index of the engine at the commit, so a
 * rollback has nothing to build and a unique index holds until the drop is committed.
 */
class DropIndexInTransactionTest extends TestHelper {
  @Override
  protected void beginTest() {
    run("CREATE TABLE t (id int PRIMARY KEY, a int, b int)");
    run("CREATE INDEX t_a ON t (a)");
    run("CREATE UNIQUE INDEX t_b ON t (b)");
    run("INSERT INTO t VALUES (1, 1, 1)");
  }

  @Test
  void aCommitDropsTheIndex() {
    run("BEGIN");
    run("DROP INDEX t_a, t_b");
    assertThat(indexNames()).containsExactly("t_pkey");
    assertState("DROP INDEX t_a", "42704");
    run("ROLLBACK");
    run("BEGIN");
    run("DROP INDEX t_a, t_b");
    run("INSERT INTO t VALUES (2, 2, 2)");
    run("COMMIT");
    assertThat(indexNames()).containsExactly("t_pkey");
    assertThat(indexedColumns()).containsExactly("[id]");
    run("INSERT INTO t VALUES (3, 1, 1)");
  }

  @Test
  void aRollbackBringsTheIndexBack() {
    run("BEGIN");
    run("DROP INDEX t_a");
    run("DROP INDEX t_b");
    run("INSERT INTO t VALUES (2, 2, 2)");
    run("ROLLBACK");
    assertWhole();
  }

  @Test
  void aRollbackToASavepointBringsTheIndexBack() {
    run("BEGIN");
    run("INSERT INTO t VALUES (2, 2, 2)");
    run("SAVEPOINT s");
    run("DROP INDEX t_b");
    run("ROLLBACK TO SAVEPOINT s");
    assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey");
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
  void aDroppedUniqueIndexHoldsUntilTheCommit() {
    run("BEGIN");
    run("DROP INDEX t_b");
    // another session, while the drop is not committed
    inAnotherSession(() -> {
      assertState("INSERT INTO t VALUES (5, 5, 1)", "23505");
      assertThat(indexNames()).containsExactly("t_a", "t_pkey");
      assertState("CREATE INDEX other ON t (a)", "55P03");
      run("CREATE TABLE u (a int)");
      assertState("CREATE INDEX t_b ON u (a)", "42P07");
    });
    assertState("INSERT INTO t VALUES (2, 2, 1)", "23505");
    run("ROLLBACK");
    assertWhole();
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
    assertThat(indexedColumns()).containsExactly("[a]", "[id]");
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
    assertThat(indexedColumns()).containsExactly("[a, b]", "[b]", "[id]");
    run("CREATE INDEX again ON t (a)");
  }

  @Test
  void anIndexMadeInTheBlockCanBeDroppedInIt() {
    for (final String end : List.of("ROLLBACK", "COMMIT")) {
      run("BEGIN");
      run("CREATE INDEX made ON t (a, b)");
      run("DROP INDEX made");
      run(end);
      assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey");
      assertThat(indexedColumns()).containsExactly("[a]", "[b]", "[id]");
    }
  }

  @Test
  void aPartialIndexGoesTheSameWay() {
    run("CREATE UNIQUE INDEX part_i ON t (a) WHERE b > 0");
    for (final String end : List.of("ROLLBACK", "COMMIT")) {
      run("BEGIN");
      run("DROP INDEX part_i");
      assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey");
      run(end);
      if (end.equals("ROLLBACK")) {
        assertThat(indexNames()).containsExactly("part_i", "t_a", "t_b", "t_pkey");
        assertState("INSERT INTO t VALUES (2, 1, 2)", "23505");
      }
    }
    run("INSERT INTO t VALUES (2, 1, 2)");
  }

  @Test
  void aForeignKeyIsNotDroppedWithItsIndexInABlock() {
    run("CREATE TABLE child (id int PRIMARY KEY, b int REFERENCES t (b))");
    run("BEGIN");
    assertState("DROP INDEX t_b CASCADE", "0A000");
    run("ROLLBACK");
    assertState("INSERT INTO child VALUES (1, 9)", "23503");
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
    assertThat(indexNames()).containsExactly("t_a", "t_b", "t_pkey");
    assertThat(indexedColumns()).containsExactly("[a]", "[b]", "[id]");
    assertState("INSERT INTO t VALUES (9, 9, 1)", "23505");
  }

  @Test
  void aLinkTableIsNotMadeOnADroppedUniqueIndex() {
    run("BEGIN");
    run("DROP INDEX t_b");
    assertState("CREATE TABLE l (source_id int NOT NULL REFERENCES t (b) ON DELETE CASCADE,"
        + " target_id int NOT NULL REFERENCES t (b) ON DELETE CASCADE)", "42830");
    run("ROLLBACK");
    run("BEGIN");
    run("DROP INDEX t_b");
    assertState("CREATE TABLE child (id int PRIMARY KEY, b int REFERENCES t (b))", "42830");
    run("ROLLBACK");
    assertWhole();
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
    assertThat(indexedColumns()).containsExactly("[a]", "[b]", "[id]");
  }

  @Test
  void theLastIndexThatAForeignKeyNeedsIsNotDroppedInABlock() {
    run("CREATE TABLE p (x int, y int)");
    run("CREATE UNIQUE INDEX p_xy ON p (x, y)");
    run("CREATE UNIQUE INDEX p_yx ON p (y, x)");
    run("CREATE TABLE c (x int, y int, FOREIGN KEY (x, y) REFERENCES p (x, y))");
    run("BEGIN");
    run("DROP INDEX p_xy");
    assertState("DROP INDEX p_yx", "2BP01");
    run("ROLLBACK");
    run("BEGIN");
    assertState("DROP INDEX p_xy, p_yx", "2BP01");
    run("ROLLBACK");
  }

  @Test
  void theDeclarationStaysUntilTheCommit() {
    run("CREATE UNIQUE INDEX part_i ON t (a) WHERE b > 0");
    run("BEGIN");
    run("DROP INDEX part_i");
    final DocumentType type = database.getSchema().getType("t");
    final String written = type.getCustomValue("postgresql_indexes").toString();
    assertThat(written).contains("part_i");
    // as a server that starts again reads it: the drop that hid the name is gone with the process
    type.setCustomValue("postgresql_indexes", written.replaceAll("\"dropped\":\"[^\"]*\"", "\"dropped\":\"of another run\""));
    assertThat(DeclaredIndexes.of(type)).containsKey("part_i");
    type.setCustomValue("postgresql_indexes", written);
    run("COMMIT");
    assertThat(type.getCustomValue("postgresql_indexes").toString()).doesNotContain("part_i").doesNotContain("dropped");
  }

  @Test
  void aDroppedIndexIsNoArbiterOfAnUpsert() {
    run("BEGIN");
    run("DROP INDEX t_b");
    assertState("INSERT INTO t VALUES (2, 2, 1) ON CONFLICT (b) DO UPDATE SET a = 7", "42P10");
    run("ROLLBACK");
    run("INSERT INTO t VALUES (2, 2, 1) ON CONFLICT (b) DO UPDATE SET a = 7");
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
    assertThat(indexedColumns()).containsExactly("[b, a]", "[b]", "[id]");
  }

  @Test
  void aFullIndexStaysListedWhenAPartialOneOverItsColumnIsDropped() {
    database.command("sql", "CREATE INDEX ON t (a, b) UNIQUE").close();
    run("CREATE UNIQUE INDEX part_i ON t (a, b) WHERE b > 5");
    final List<String> listed = indexNames();
    run("BEGIN");
    run("DROP INDEX part_i");
    assertThat(indexNames()).containsExactlyElementsOf(listed.stream().filter(name -> !name.equals("part_i")).toList());
    run("ROLLBACK");
  }

  @Test
  void aColumnDroppedAfterASavepointLeavesTheIndexToBeDropped() {
    run("BEGIN");
    run("DROP INDEX t_b");
    run("SAVEPOINT s");
    run("ALTER TABLE t DROP COLUMN b");
    run("ROLLBACK TO SAVEPOINT s");
    assertThat(indexNames()).containsExactly("t_a", "t_pkey");
    run("COMMIT");
    assertThat(indexedColumns()).containsExactly("[a]", "[id]");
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
          assertState("INSERT INTO t VALUES (9, 9, 1)", "23505");
        }
      }
      assertThat(indexNames()).contains("uq_" + column).doesNotContain(index);
      assertState("INSERT INTO t VALUES (9, " + (column.equals("a") ? "1, 9" : "9, 1") + ")", "23505");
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
  void aLinkTableThatIsThereWorksUntilTheCommit() {
    run("CREATE TABLE l (source_id int NOT NULL REFERENCES t (b) ON DELETE CASCADE,"
        + " target_id int NOT NULL REFERENCES t (b) ON DELETE CASCADE)");
    run("BEGIN");
    run("DROP INDEX t_b");
    inAnotherSession(() -> run("INSERT INTO l VALUES (1, 1)"));
    run("INSERT INTO l VALUES (1, 1)");
    run("ROLLBACK");
    run("INSERT INTO l VALUES (1, 1)");
  }

  @Test
  void aConstraintIsNotBackedByADroppedIndexOfASupertype() {
    run("CREATE TABLE child (x int)");
    database.command("sql", "ALTER TYPE child SUPERTYPE +t").close();
    run("BEGIN");
    run("DROP INDEX t_b");
    assertState("ALTER TABLE child ADD CONSTRAINT child_b UNIQUE (b)", "0A000");
    run("ROLLBACK");
  }

  @Test
  void theIndexOfAUniqueLinkTableIsRefusedAtTheDrop() {
    run("CREATE TABLE l (source_id int NOT NULL REFERENCES t (b) ON DELETE CASCADE,"
        + " target_id int NOT NULL REFERENCES t (b) ON DELETE CASCADE, UNIQUE (source_id, target_id))");
    run("BEGIN");
    assertState("DROP INDEX \"l[@out,@in]\"", "2BP01");
    run("ROLLBACK");
    // a name that CREATE INDEX gave to it goes, and the index stays
    run("CREATE INDEX l_ends ON l (source_id, target_id)");
    run("BEGIN");
    run("DROP INDEX l_ends");
    run("COMMIT");
    assertThat(database.getSchema().existsIndex("l[@out,@in]")).isTrue();
    assertThat(DeclaredIndexes.of(database.getSchema().getType("l"))).isEmpty();
    assertState("DROP INDEX \"l[@out,@in]\"", "2BP01");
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
    assertThat(indexNames()).containsExactly("t_b", "t_pkey", "uq_a");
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
