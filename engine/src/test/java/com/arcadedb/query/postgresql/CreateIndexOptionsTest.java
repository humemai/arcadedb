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
import com.arcadedb.index.TypeIndex;
import com.arcadedb.query.postgresql.ast.AstPrinter;
import com.arcadedb.query.postgresql.parser.StatementParser;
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
 * {@code CREATE INDEX} with {@code CONCURRENTLY}, {@code DESC}, a {@code WHERE} clause, and a pattern operator class (fork issue
 * #380). The engine builds the same index for each, over every row and in one order, so the answers stay those of PostgreSQL. The
 * SQLSTATEs and messages are those of PostgreSQL 18.7.
 */
class CreateIndexOptionsTest extends TestHelper {
  @Override
  protected void beginTest() {
    // the store of LangGraph, with a column of each kind that a condition can read
    run("CREATE TABLE store (prefix text NOT NULL, key text NOT NULL, value jsonb, expires_at timestamptz, ttl_minutes int,"
        + " flag boolean, day date, PRIMARY KEY (prefix, key))");
    run("CREATE TABLE memory (id int PRIMARY KEY, body text, embedding vector(3))");
  }

  // ------------------------------------------------------------------------------------------------ CONCURRENTLY

  @Test
  void concurrentlyBuildsTheIndex() {
    run("CREATE INDEX CONCURRENTLY IF NOT EXISTS store_ttl ON store (ttl_minutes)");
    run("CREATE INDEX CONCURRENTLY IF NOT EXISTS store_ttl ON store (ttl_minutes)");
    run("CREATE UNIQUE INDEX CONCURRENTLY memory_body ON memory (body)");

    assertThat(index("store", "ttl_minutes")).isNotNull();
    assertThat(index("memory", "body").isUnique()).isTrue();
    assertState("INSERT INTO memory (id, body) VALUES (1, 'a'), (2, 'a')", "23505");
  }

  @Test
  void concurrentlyInATransactionBlockIs25001() {
    run("BEGIN");
    assertError("CREATE INDEX CONCURRENTLY ON store (ttl_minutes)", "25001",
        "CREATE INDEX CONCURRENTLY cannot run inside a transaction block");
    run("ROLLBACK");

    // on a table that the block made, where CREATE INDEX runs, too
    run("BEGIN");
    run("CREATE TABLE fresh (a int)");
    assertError("CREATE INDEX CONCURRENTLY ON fresh (a)", "25001",
        "CREATE INDEX CONCURRENTLY cannot run inside a transaction block");
    run("ROLLBACK");

    // and in a transaction of the caller
    database.begin();
    try {
      assertError("CREATE INDEX CONCURRENTLY ON store (ttl_minutes)", "25001",
          "CREATE INDEX CONCURRENTLY cannot run inside a transaction block");
    } finally {
      database.rollback();
    }
    assertThat(index("store", "ttl_minutes")).isNull();
  }

  // ------------------------------------------------------------------------------------------------ DESC

  @Test
  void descendingBuildsTheIndexOverTheColumns() {
    run("CREATE INDEX IF NOT EXISTS store_prefix_expires ON store (prefix, expires_at DESC)");
    run("CREATE INDEX store_ttl ON store (ttl_minutes ASC, day DESC)");
    run("INSERT INTO store (prefix, key, value, expires_at) VALUES ('a', '1', '{}', '2026-01-01 00:00:00+00'),"
        + " ('a', '2', '{}', '2026-03-01 00:00:00+00'), ('b', '3', '{}', '2026-02-01 00:00:00+00')");

    assertThat(index("store", "prefix", "expires_at")).isNotNull();
    assertThat(index("store", "ttl_minutes", "day")).isNotNull();
    assertThat(values("SELECT key FROM store WHERE prefix = 'a' ORDER BY expires_at DESC", "key")).containsExactly("2", "1");
  }

  @ParameterizedTest
  @ValueSource(strings = { "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops DESC)",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops ASC)" })
  void anHnswIndexTakesNoOrder(final String statement) {
    assertError(statement, "0A000", "access method \"hnsw\" does not support ASC/DESC options");
  }

  // ------------------------------------------------------------------------------------------------ WHERE

  @Test
  void aPartialIndexHoldsEveryRowAndTheAnswersStay() {
    // as LangGraph's setup sends it
    run("-- Add indexes for efficient TTL sweeping\nCREATE INDEX IF NOT EXISTS idx_store_expires_at ON store (expires_at)\n"
        + "WHERE expires_at IS NOT NULL;");
    run("CREATE INDEX IF NOT EXISTS idx_store_expires_at ON store (expires_at) WHERE expires_at IS NOT NULL");
    run("INSERT INTO store (prefix, key, value, expires_at) VALUES ('a', '1', '{}', '2026-01-01 00:00:00+00'),"
        + " ('a', '2', '{}', NULL)");

    assertThat(index("store", "expires_at")).isNotNull();
    assertThat(values("SELECT key FROM store WHERE expires_at IS NOT NULL", "key")).containsExactly("1");
    assertThat(values("SELECT key FROM store WHERE expires_at IS NULL", "key")).containsExactly("2");
    assertThat(values("SELECT key FROM store WHERE expires_at < '2027-01-01 00:00:00+00'", "key")).containsExactly("1");
  }

  @ParameterizedTest
  @ValueSource(strings = { "flag", "NULL", "true", "ttl_minutes > 1 AND (prefix = 'a' OR prefix IS NULL)",
      "store.ttl_minutes > 1", "public.store.ttl_minutes > 1", "lower(prefix) = 'a'", "prefix IN ('a', 'b')",
      "ttl_minutes BETWEEN 1 AND 5", "prefix LIKE 'a%'", "coalesce(ttl_minutes, 0) > 1", "expires_at > '2020-01-01'",
      "day > '2020-01-01'" })
  void aConditionThatPostgreSQLTakesIsTaken(final String condition) {
    run("CREATE INDEX ON store (ttl_minutes) WHERE " + condition);

    assertThat(index("store", "ttl_minutes")).isNotNull();
  }

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { //
      "ttl_minutes; 42804; argument of WHERE must be type boolean, not type integer",
      "prefix; 42804; argument of WHERE must be type boolean, not type text",
      "nope > 1; 42703; column \"nope\" does not exist", //
      "count(*) > 1; 42803; aggregate functions are not allowed in index predicates",
      "row_number() OVER () > 1; 42P20; window functions are not allowed in index predicates",
      "ttl_minutes IN (SELECT 1); 0A000; cannot use subquery in index predicate",
      "EXISTS (SELECT 1); 0A000; cannot use subquery in index predicate",
      "expires_at > now(); 42P17; functions in index predicate must be marked IMMUTABLE",
      "random() > 0.5; 42P17; functions in index predicate must be marked IMMUTABLE",
      "day > CURRENT_DATE; 42P17; functions in index predicate must be marked IMMUTABLE",
      "expires_at::date > '2020-01-01'; 42P17; functions in index predicate must be marked IMMUTABLE",
      "other.ttl_minutes > 1; 42P01; other", //
      "ctid > '(0,1)'; 0A000; index creation on system columns is not supported" })
  void aConditionIsCheckedAsPostgreSQLChecksIt(final String condition, final String sqlState, final String message) {
    assertError("CREATE INDEX ON store (ttl_minutes) WHERE " + condition, sqlState, message);
    assertThat(index("store", "ttl_minutes")).isNull();
  }

  // ------------------------------------------------------------------------------------------------ operator classes

  @Test
  void aPatternOperatorClassBuildsTheTreeIndex() {
    // as LangGraph's setup sends it
    run("-- For faster lookups by prefix\n"
        + "CREATE INDEX CONCURRENTLY IF NOT EXISTS store_prefix_idx ON store USING btree (prefix text_pattern_ops);");
    run("CREATE INDEX ON memory (body varchar_pattern_ops)");
    run("INSERT INTO store (prefix, key, value) VALUES ('ab', '1', '{}'), ('b', '2', '{}')");

    assertThat(index("store", "prefix")).isNotNull();
    assertThat(index("memory", "body")).isNotNull();
    assertThat(values("SELECT key FROM store WHERE prefix LIKE 'a%'", "key")).containsExactly("1");
    assertError("CREATE INDEX ON store (ttl_minutes text_pattern_ops)", "42804",
        "operator class \"text_pattern_ops\" does not accept data type integer");
  }

  // ------------------------------------------------------------------------------------------------ what stays refused

  @ParameterizedTest
  @CsvSource(delimiter = ';', value = { //
      "CREATE UNIQUE INDEX ON store (key) WHERE expires_at IS NULL; A unique index with a WHERE clause",
      "CREATE INDEX ON memory USING hnsw (embedding vector_l2_ops) WHERE id > 1; A WHERE clause of an hnsw index",
      "CREATE INDEX ON store (ttl_minutes NULLS FIRST); NULLS", //
      "CREATE INDEX ON store (ttl_minutes DESC NULLS LAST); NULLS", //
      "CREATE INDEX ON store (lower(prefix)); An index on an expression" })
  void whatWouldChangeTheMeaningIsRefused(final String statement, final String what) {
    assertThatThrownBy(() -> run(statement)).as(statement)
        .isInstanceOfSatisfying(PostgreSQLFeatureNotSupportedException.class, e -> {
          assertThat(e.getSqlState()).isEqualTo("0A000");
          assertThat(e.getMessage()).contains(what).contains("(line 1, column ");
        });
  }

  @Test
  void aStatementWithAnOptionPrintsIt() {
    assertThat(AstPrinter.print(StatementParser.parse(
        "CREATE INDEX CONCURRENTLY IF NOT EXISTS s ON store (prefix text_pattern_ops, expires_at DESC) WHERE ttl_minutes > 1")))
        .isEqualTo("CREATE INDEX CONCURRENTLY IF NOT EXISTS s ON store (prefix text_pattern_ops, expires_at DESC)"
            + " WHERE (ttl_minutes > 1)");
  }

  // ------------------------------------------------------------------------------------------------ helpers

  private TypeIndex index(final String table, final String... columns) {
    return database.getSchema().getType(table).getPolymorphicIndexByProperties(columns);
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

  private void assertError(final String statement, final String sqlState, final String message) {
    assertThatThrownBy(() -> run(statement)).as(statement).satisfies(e -> {
      assertThat(PostgreSQLErrors.sqlState(e)).as(e.getMessage()).isEqualTo(sqlState);
      assertThat(e.getMessage()).contains(message);
    });
  }
}
