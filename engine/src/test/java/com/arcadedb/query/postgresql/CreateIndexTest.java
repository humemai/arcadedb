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
import com.arcadedb.exception.AlreadyExistsException;
import com.arcadedb.exception.ErrorCategory;
import com.arcadedb.query.postgresql.ast.CreateIndexStatement;
import com.arcadedb.query.postgresql.catalog.RelationalCatalog;
import com.arcadedb.query.postgresql.parser.StatementParser;
import com.arcadedb.query.postgresql.plan.CreateIndexPlan;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@code CREATE INDEX} (fork issue #125): the index each accepted form makes and the SQLSTATE of each refusal. */
class CreateIndexTest extends TestHelper {
  @Override
  protected void beginTest() {
    database.command("sqlscript", """
        CREATE VERTEX TYPE person;
        CREATE PROPERTY person.id LONG;
        CREATE PROPERTY person.name STRING;
        CREATE PROPERTY person.tags LIST OF STRING;
        CREATE PROPERTY person.photo ARRAY_OF_FLOATS;""");
    run("CREATE TABLE memory (id int PRIMARY KEY, body text, embedding vector(3))");
    run("CREATE TABLE link (source_id text NOT NULL REFERENCES memory (rid) ON DELETE CASCADE,"
        + " target_id text NOT NULL REFERENCES memory (rid) ON DELETE CASCADE, weight int, PRIMARY KEY (source_id, target_id))");
  }

  @Test
  void anOldCatalogCannotBuildAnUnnamedIndexOnAReplacementTable() {
    run("CREATE TABLE t (a int)");
    final CreateIndexPlan stale = new CreateIndexPlan(database, RelationalCatalog.of(database),
        (CreateIndexStatement) StatementParser.parse("CREATE UNIQUE INDEX i ON t (a)"));
    run("DROP TABLE t");
    run("CREATE TABLE t (a int)");
    database.begin();
    try {
      assertThatThrownBy(() -> stale.execute(type -> { }, type -> { }).close())
          .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("55P03"));
    } finally {
      database.rollback();
    }
    assertThat(database.getSchema().getType("t").getAllIndexes(false)).isEmpty();
    run("INSERT INTO t VALUES (1), (1)");
  }

  @Test
  void aClusterKeepsIndexChangesOnExistingTablesOutsideExplicitBlocks(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) {
    try (var factory = new DatabaseFactory(dir.resolve("ha").toString()).setReplicatedNode(true); var node = factory.create()) {
      node.command("postgresql", "CREATE TABLE t (a int, b int, CONSTRAINT t_a_key UNIQUE (a))").close();
      node.command("postgresql", "CREATE INDEX i ON t (a)").close();
      for (final String change : List.of("CREATE UNIQUE INDEX j ON t (b)", "CREATE INDEX alias_i ON t (a)")) {
        node.command("postgresql", "BEGIN").close();
        try {
          node.command("postgresql", "CREATE INDEX IF NOT EXISTS i ON t (a)").close();
          node.command("postgresql", "CREATE INDEX IF NOT EXISTS t_a_key ON t (a)").close();
          node.command("postgresql", "CREATE INDEX IF NOT EXISTS t ON t (b)").close();
          assertThatThrownBy(() -> node.command("postgresql", change).close())
              .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("0A000"));
        } finally {
          node.command("postgresql", "ROLLBACK").close();
        }
      }
      node.command("postgresql", "INSERT INTO t VALUES (1, 1), (2, 1)").close();
      node.command("postgresql", "CREATE INDEX alias_i ON t (a)").close();
    }
  }

  @Test
  void aWorkerOfAnotherDatabaseCanBuildAnIndex(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) {
    run("CREATE TABLE t (a int)");
    try (var factory = new DatabaseFactory(dir.resolve("other").toString()); var other = factory.create()) {
      final var failures = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
      other.async().transaction(() -> run("CREATE UNIQUE INDEX i ON t (a)"), 0, null, failures::add);
      assertThat(other.async().waitCompletion(30_000)).isTrue();
      assertThat(failures).isEmpty();
    }
    run("INSERT INTO t VALUES (1)");
    assertState("INSERT INTO t VALUES (1)", "23505");
  }

  @Test
  void anAsyncWorkerCanNameAnExistingIndexButCannotWaitForItselfToBuildOne() {
    final var failures = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
    final var attempts = new java.util.concurrent.atomic.AtomicInteger();
    database.async().transaction(() -> {
      attempts.incrementAndGet();
      run("CREATE INDEX i ON person (id)");
    }, 2, null, failures::add);
    assertThat(database.async().waitCompletion(30_000)).isTrue();
    assertThat(attempts).hasValue(1);
    assertThat(failures).singleElement().satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).isEqualTo("0A000"));

    run("CREATE INDEX i ON person (id)");
    failures.clear();
    database.async().transaction(() -> run("CREATE INDEX alias_i ON person (id)"), 0, null, failures::add);
    assertThat(database.async().waitCompletion(30_000)).isTrue();
    assertThat(failures).isEmpty();
    run("DROP INDEX alias_i");
  }

  @Test
  void theUniqueIndexOfTheIssueIsATreeIndex() {
    run("CREATE UNIQUE INDEX ON person (id)");
    run("INSERT INTO person (id) VALUES (1)");

    assertThat(database.getSchema().getType("person").getPolymorphicIndexByProperties("id").isUnique()).isTrue();
    assertState("INSERT INTO person (id) VALUES (1)", "23505");
  }

  @Test
  void aVectorIndexAnswersAsOneThatSqlMade() {
    run("CREATE TABLE other (id int PRIMARY KEY, embedding vector(3))");
    run("CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops)");
    database.command("sql",
        "CREATE INDEX ON other (embedding) LSM_VECTOR METADATA {\"dimensions\": 3, \"similarity\": \"EUCLIDEAN\"}").close();
    for (int i = 0; i < 30; i++) {
      final String values = "(" + i + ", '[" + i % 7 + "," + i % 5 + "," + i + "]')";
      run("INSERT INTO memory (id, embedding) VALUES " + values);
      run("INSERT INTO other (id, embedding) VALUES " + values);
    }

    assertThat(database.getSchema().getType("memory").getPolymorphicIndexByProperties("embedding").getType())
        .isEqualTo(Schema.INDEX_TYPE.LSM_VECTOR);
    final String nearest = "SELECT id FROM %s ORDER BY embedding <-> '[1,2,11]' LIMIT 5";
    assertThat(values("EXPLAIN " + nearest.formatted("memory"), "QUERY PLAN")).anySatisfy(
        line -> assertThat(String.valueOf(line)).contains("VECTOR INDEX SEARCH"));
    assertThat(values(nearest.formatted("memory"), "id")).hasSize(5)
        .containsExactlyInAnyOrderElementsOf(values(nearest.formatted("other"), "id"));
  }

  @ParameterizedTest
  @CsvSource({ "vector_cosine_ops, <=>", "vector_ip_ops, <#>" })
  void theOperatorClassSetsTheSimilarity(final String operatorClass, final String operator) {
    run("CREATE INDEX IF NOT EXISTS memory_nearest ON memory USING hnsw (embedding " + operatorClass
        + ") WITH (m = 16, ef_construction = 64)");
    run("CREATE INDEX IF NOT EXISTS memory_nearest ON memory USING hnsw (embedding " + operatorClass + ")");
    run("INSERT INTO memory (id, embedding) VALUES (1, '[1,0,0]'), (2, '[0,1,0]')");

    assertThat(values("EXPLAIN SELECT id FROM memory ORDER BY embedding " + operator + " '[1,0,0]' LIMIT 1", "QUERY PLAN"))
        .anySatisfy(line -> assertThat(String.valueOf(line)).contains("VECTOR INDEX SEARCH"));
  }

  @Test
  void namesAreKeptAndAUniqueIndexOfATableIsNoConstraint() {
    run("CREATE UNIQUE INDEX memory_body ON memory (body)");
    run("CREATE INDEX ON memory (body)");

    assertState("CREATE INDEX memory_body ON memory (id)", "42P07");
    assertState("CREATE INDEX memory_body_idx ON memory (id)", "42P07");
    assertState("CREATE INDEX memory_pkey ON memory (id)", "42P07");
    assertState("CREATE INDEX person ON memory (id)", "42P07");
    assertConflict("CREATE INDEX memory_body ON memory (id)", AlreadyExistsException.Kind.INDEX);
    assertConflict("CREATE INDEX person ON memory (id)", AlreadyExistsException.Kind.TYPE);
    run("CREATE INDEX IF NOT EXISTS memory_body ON memory (id)");
    assertThat(values("SELECT constraint_name FROM information_schema.table_constraints WHERE table_name = 'memory'"
        + " AND constraint_type <> 'CHECK' ORDER BY constraint_name", "constraint_name")).containsExactly("memory_pkey", "memory_rid_key");
    assertState("INSERT INTO memory (id, body) VALUES (1, 'a'), (2, 'a')", "23505");
  }

  @Test
  void anIndexOnAnEndOfAnEdgeKeepsItsNameOnly() {
    final int before = database.getSchema().getType("link").getAllIndexes(true).size();
    run("CREATE INDEX link_source ON link (source_id)");
    run("CREATE INDEX ON link (target_id, weight)");
    run("CREATE INDEX ON memory (rid)");

    assertThat(database.getSchema().getType("link").getAllIndexes(true)).hasSize(before);
    assertState("CREATE INDEX link_source ON link (target_id)", "42P07");
    assertState("CREATE UNIQUE INDEX ON link (source_id)", "0A000");
  }

  @Test
  void aUniqueIndexOverRowsThatRepeatAKeyIsNotMade() {
    run("INSERT INTO person (id) VALUES (1), (1)");

    assertState("CREATE UNIQUE INDEX ON person (id)", "23505");
    assertThat(database.getSchema().getType("person").getPolymorphicIndexByProperties("id")).isNull();
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
      "CREATE INDEX ON nobody (id); 42P01",
      "CREATE INDEX ON person (nothing); 42703",
      "CREATE INDEX ON memory USING hnsw (embedding); 42704",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops) WITH (m = 1); 22023",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops) WITH (m = 40); 22023",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops) WITH (m = 8, m = 8); 22023",
      "CREATE INDEX person (id); 42601",
      "CREATE INDEX IF NOT EXISTS ON person (id); 42601" })
  void anErrorKeepsItsState(final String statement, final String sqlState) {
    assertState(statement, sqlState);
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE INDEX ON person USING hash (id)", "CREATE INDEX ON person USING gin (tags)",
      "CREATE INDEX ON memory USING ivfflat (embedding vector_l2_ops)",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l1_ops)",
      "CREATE INDEX ON person USING hnsw (photo vector_l2_ops)", "CREATE INDEX ON person USING hnsw (name vector_l2_ops)",
      "CREATE UNIQUE INDEX ON memory USING hnsw (embedding vector_l2_ops)",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops, id vector_l2_ops)",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops) WITH (ef_search = 10)",
      "CREATE INDEX ON person (name text_ops)",
      "CREATE INDEX ON person (tags)", "CREATE INDEX ON person (id, id)", "CREATE INDEX ON person ((id + 1))",
      "CREATE INDEX ON person (lower(name))", "CREATE INDEX ON person (name COLLATE \"en_US\")",
      "CREATE INDEX ON person (id NULLS FIRST)", "CREATE INDEX ON person (id DESC NULLS LAST)",
      "CREATE UNIQUE INDEX ON person (id) NULLS NOT DISTINCT", "CREATE INDEX ON information_schema.tables (table_name)",
      "CREATE INDEX ON person (id) TABLESPACE pg_default", "DROP INDEX CONCURRENTLY memory_pkey" })
  void whatTheEngineCannotDoIsNotSupportedWithItsPosition(final String statement) {
    assertThatThrownBy(() -> run(statement)).isInstanceOfSatisfying(PostgreSQLFeatureNotSupportedException.class, e -> {
      assertThat(e.getSqlState()).isEqualTo("0A000");
      assertThat(e.getMessage()).contains("(line 1, column ");
    });
  }

  /** Fork issue #1103: the refusal names the statement that does make the column unique, and that statement runs. */
  @Test
  void aUniqueIndexOverAnIndexedColumnPointsToTheConstraint() {
    run("CREATE TABLE users (id integer PRIMARY KEY)");
    run("CREATE TABLE profile (id integer PRIMARY KEY, user_id integer REFERENCES users (id))");
    assertThatThrownBy(() -> run("CREATE UNIQUE INDEX ON profile (user_id)")).isInstanceOfSatisfying(
        PostgreSQLFeatureNotSupportedException.class,
        e -> assertThat(e.getHint()).contains("ALTER TABLE name ADD CONSTRAINT name_key UNIQUE (column)"));
    run("ALTER TABLE profile ADD CONSTRAINT profile_user_key UNIQUE (user_id)");
    assertThat(database.getSchema().getType("profile").getPolymorphicIndexByProperties("user_id").isUnique()).isTrue();
  }

  /** Forms that build the same index (fork issue #380), {@link CreateIndexOptionsTest} has the rest. */
  @ParameterizedTest
  @ValueSource(strings = { "CREATE INDEX ON person (id DESC)", "CREATE INDEX ON person (id) WHERE id > 1",
      "CREATE INDEX CONCURRENTLY ON person (id)", "CREATE INDEX ON person (name text_pattern_ops)" })
  void whatBuildsTheSameIndexRuns(final String statement) {
    run(statement);
    assertThat(database.getSchema().getType("person").getAllIndexes(true)).hasSize(1);
  }

  @Test
  void aMigrationCanRollBackAndRetryAnIndexOnAnExistingTable() {
    run("INSERT INTO person (id) VALUES (1)");
    run("BEGIN");
    run("CREATE UNIQUE INDEX person_id ON person (id)");
    assertThat(database.getSchema().getType("person").getPolymorphicIndexByProperties("id").isUnique()).isTrue();
    run("ROLLBACK");
    assertThat(database.getSchema().getType("person").getPolymorphicIndexByProperties("id")).isNull();
    run("BEGIN");
    run("CREATE UNIQUE INDEX person_id ON person (id)");
    run("COMMIT");
    assertState("INSERT INTO person (id) VALUES (1)", "23505");
  }

  @Test
  void aFailedNestedBuildLeavesTheCallerFreeToCommit() {
    run("CREATE TABLE t (id int, j json)");
    database.begin();
    run("INSERT INTO t (id) VALUES (17)");
    assertThatThrownBy(() -> database.transaction(() -> run("CREATE INDEX i ON t (j)"), false))
        .hasMessageContaining("json");
    database.commit();
    assertThat(values("SELECT id FROM t", "id")).hasSize(1);
  }

  @Test
  void anAliasNeedsNoUniqueBuildAfterAnInsert() {
    run("BEGIN");
    run("INSERT INTO memory (id) VALUES (5)");
    run("CREATE UNIQUE INDEX alias_i ON memory (id)");
    run("COMMIT");
    assertState("INSERT INTO memory (id) VALUES (5)", "23505");
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE INDEX i ON t (a)", "CREATE UNIQUE INDEX i ON t (a)" })
  void aWriteUndoneBeforeTheBuildDoesNotConflictWithALaterUpdate(final String statement) {
    run("CREATE TABLE t (id int PRIMARY KEY, a int)");
    run("INSERT INTO t VALUES (1, 1)");
    run("BEGIN");
    run("SAVEPOINT s");
    run("UPDATE t SET a = 2 WHERE id = 1");
    run("ROLLBACK TO s");
    run(statement);
    run("UPDATE t SET a = 3 WHERE id = 1");
    run("COMMIT");
    assertThat(values("SELECT id FROM t WHERE a = 3", "id")).hasSize(1);
    assertThat(values("SELECT id FROM t WHERE a IN (1, 2)", "id")).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE UNIQUE INDEX i ON person (id)", "CREATE INDEX i ON person (id)" })
  void aNestedBuildAlsoChecksWritesOfItsCaller(final String statement) {
    database.begin();
    run("INSERT INTO person (id) VALUES (1)");
    database.transaction(() -> assertState(statement, "0A000"), false);
    run("INSERT INTO person (id) VALUES (2)");
    database.commit();
    assertThat(values("SELECT id FROM person", "id")).hasSize(2);
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE UNIQUE INDEX i ON person (id)", "CREATE INDEX i ON person (id)",
      "CREATE INDEX i ON memory USING hnsw (embedding vector_l2_ops)" })
  void aRefusedBuildDoesNotInvalidateTheSavepointOfAnUnrelatedWrite(final String statement) {
    run("BEGIN");
    run("INSERT INTO memory (id) VALUES (5)");
    run("SAVEPOINT s");
    assertState(statement, "0A000");
    run("ROLLBACK TO s");
    run("COMMIT");
    assertThat(values("SELECT id FROM memory", "id")).hasSize(1);
  }

  @Test
  void aNestedCommitKeepsAnAliasWithoutPreventingRollbackToASavepoint() {
    run("BEGIN");
    run("INSERT INTO memory (id) VALUES (5)");
    run("SAVEPOINT s");
    run("CREATE UNIQUE INDEX alias_i ON memory (id)");
    database.transaction(() -> run("INSERT INTO memory (id) VALUES (6)"), false);
    run("ROLLBACK TO s");
    run("COMMIT");
    assertThat(values("SELECT id FROM memory", "id")).hasSize(2);
    run("DROP INDEX alias_i");
    assertState("INSERT INTO memory (id) VALUES (5)", "23505");
  }

  @Test
  void undoingAnIndexAliasAtASavepointKeepsTheEarlierInsert() {
    run("BEGIN");
    run("INSERT INTO memory (id) VALUES (5)");
    run("SAVEPOINT s");
    run("CREATE UNIQUE INDEX alias_i ON memory (id)");
    run("ROLLBACK TO s");
    run("COMMIT");
    assertThat(values("SELECT id FROM memory", "id")).hasSize(1);
    assertState("DROP INDEX alias_i", "42704");
    assertState("INSERT INTO memory (id) VALUES (5)", "23505");
  }

  @Test
  void aSavepointCanRecoverWhenTheTableHasPendingRowsButNoIndexEntriesYet() {
    run("BEGIN");
    run("INSERT INTO person (id) VALUES (9)");
    run("SAVEPOINT s");
    assertState("CREATE INDEX i ON person (id)", "0A000");
    run("ROLLBACK TO s");
    run("COMMIT");
    assertThat(values("SELECT id FROM person", "id")).hasSize(1);
  }

  @Test
  void aUniqueBuildCannotJudgePendingRowsByTheCommittedSnapshot() {
    run("INSERT INTO person (id) VALUES (1)");
    run("BEGIN");
    run("INSERT INTO person (id) VALUES (1)");
    assertState("CREATE UNIQUE INDEX i ON person (id)", "0A000");
    run("ROLLBACK");
    run("INSERT INTO person (id) VALUES (1)");
    run("BEGIN");
    run("DELETE FROM person WHERE id = 1");
    assertState("CREATE UNIQUE INDEX i ON person (id)", "0A000");
    run("ROLLBACK");
    assertThat(database.getSchema().getType("person").getPolymorphicIndexByProperties("id")).isNull();
  }

  @Test
  void rollingBackToASavepointRemovesTheUniqueIndexButKeepsEarlierRows() {
    run("INSERT INTO person (id) VALUES (1)");
    run("BEGIN");
    run("SAVEPOINT before_index");
    run("CREATE UNIQUE INDEX person_id ON person (id)");
    run("ROLLBACK TO before_index");
    run("INSERT INTO person (id) VALUES (1)");
    run("COMMIT");
    assertThat(values("SELECT id FROM person", "id")).hasSize(2);
  }

  private void run(final String statement) {
    database.command("postgresql", statement).close();
  }

  private List<Object> values(final String statement, final String column) {
    final List<Object> values = new ArrayList<>();
    try (final ResultSet resultSet = database.query("postgresql", statement)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        values.add(row.getProperty(column));
      }
    }
    return values;
  }

  private void assertState(final String statement, final String sqlState) {
    assertThatThrownBy(() -> run(statement)).as(statement)
        .satisfies(e -> assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState));
  }

  /** A taken name is the conflict that every protocol answers (fork issue #160). */
  private void assertConflict(final String statement, final AlreadyExistsException.Kind holder) {
    assertThatThrownBy(() -> run(statement)).as(statement).satisfies(e -> {
      assertThat(ErrorCategory.of(e)).isEqualTo(ErrorCategory.ALREADY_EXISTS);
      assertThat(e.getCause()).isInstanceOfSatisfying(AlreadyExistsException.class,
          taken -> assertThat(taken.getKind()).isEqualTo(holder));
    });
  }
}
