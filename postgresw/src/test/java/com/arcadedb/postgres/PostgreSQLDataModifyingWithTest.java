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
package com.arcadedb.postgres;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * INSERT, UPDATE, and DELETE inside {@code WITH} (fork issue #381), against PostgreSQL 18: the statements that the LangGraph store
 * sends ({@code langgraph-checkpoint-postgres} 3.2.1, {@code langgraph/store/postgres/base.py}) and that agents write, the answer
 * and the tables after it. All parts see the rows as they were before the statement, and each write runs once.
 */
class PostgreSQLDataModifyingWithTest extends PostgreSQLSideBySideTestBase {
  /** The table of the LangGraph store, its migrations applied. */
  private static final List<String> STORE = List.of(//
      "CREATE TABLE store (prefix text NOT NULL, key text NOT NULL, value jsonb NOT NULL,"
          + " created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,"
          + " expires_at TIMESTAMP WITH TIME ZONE, ttl_minutes INT, PRIMARY KEY (prefix, key))",
      "INSERT INTO store (prefix, key, value, created_at, updated_at, ttl_minutes) VALUES"
          + " ('users.u1', 'k1', '{\"text\": \"likes tea\", \"n\": 3}', '2026-11-01 10:00:00+00', '2026-11-01 10:00:00+00', 30),"
          + " ('users.u1', 'k2', '{\"text\": \"lives in Berlin\", \"n\": 1}', '2026-11-02 10:00:00+00', '2026-11-02 10:00:00+00', NULL),"
          + " ('users.u1', 'k3', '{\"text\": \"has a cat\", \"n\": 5}', '2026-11-03 10:00:00+00', '2026-11-03 10:00:00+00', 60),"
          + " ('users.u2', 'k1', '{\"text\": \"likes coffee\", \"n\": 4}', '2026-11-04 10:00:00+00', '2026-11-04 10:00:00+00', 30)");

  private static final String REFRESHED = "SELECT prefix, key, expires_at IS NOT NULL AS refreshed FROM store ORDER BY prefix, key";

  /** {@code get} of the store, as {@code _prepare_batch_get_queries} writes it, with its four parameters. */
  private static final String GET = """
      WITH passed_in AS (
          SELECT unnest(?::text[]) AS key,
              unnest(?::bool[])  AS do_refresh
      ),
      updated AS (
          UPDATE store s
          SET expires_at = NOW() + (s.ttl_minutes || ' minutes')::interval
          FROM passed_in p
          WHERE s.prefix = ?
          AND s.key    = p.key
          AND p.do_refresh = TRUE
          AND s.ttl_minutes IS NOT NULL
          RETURNING s.key
      )
      SELECT s.key, s.value, s.created_at, s.updated_at
      FROM store s
      JOIN passed_in p ON s.key = p.key
      WHERE s.prefix = ?
      """;

  /** {@code search} of the store with {@code refresh_ttl}, as {@code _prepare_batch_search_queries} writes it. */
  private static final String SEARCH = """
      WITH search_results AS (
      SELECT store.prefix, store.key, store.value, store.created_at, store.updated_at, NULL AS score
      FROM store
      WHERE (store.prefix = 'users' OR store.prefix LIKE 'users.%' ESCAPE '\\')  AND value->>'n' > '2'
      ORDER BY store.updated_at DESC
      LIMIT 2
      OFFSET 0
      ),
      updated AS (
          UPDATE store s
          SET expires_at = NOW() + (s.ttl_minutes || ' minutes')::interval
          FROM search_results sr
          WHERE s.prefix = sr.prefix
          AND s.key = sr.key
          AND s.ttl_minutes IS NOT NULL
      )
      SELECT sr.prefix, sr.key, sr.value, sr.created_at, sr.updated_at, sr.score
      FROM search_results sr
      """;

  @Test
  void theLangGraphStoreReadsAndRefreshesItsRows() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : STORE)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // get: k1 is refreshed, k2 has no time to live, k3 is not asked to be refreshed
        compare(GET, get(postgres), get(arcade));
        sameValues(postgres, arcade, REFRESHED);

        // search: the two newest rows with n > 2, and only those are refreshed
        sameValues(postgres, arcade, SEARCH);
        sameValues(postgres, arcade, REFRESHED);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  private static String get(final Connection connection) throws SQLException {
    try (final PreparedStatement get = connection.prepareStatement(GET)) {
      get.setArray(1, connection.createArrayOf("text", new String[] { "k1", "k2", "k3" }));
      get.setArray(2, connection.createArrayOf("bool", new Boolean[] { true, true, false }));
      get.setString(3, "users.u1");
      get.setString(4, "users.u1");
      try (final ResultSet rows = get.executeQuery()) {
        // the main query has no ORDER BY, and the store reads the rows by key: the lines are compared sorted
        final List<String> lines = new java.util.ArrayList<>(List.of(text(rows, true).split("\n")));
        final String labels = lines.remove(0);
        java.util.Collections.sort(lines);
        return labels + "\n" + String.join("\n", lines) + "\n";
      }
    } catch (final SQLException e) {
      return "    error " + e.getSQLState() + " " + e.getMessage() + "\n";
    }
  }

  private static final List<String> MEMORIES = List.of(//
      "CREATE TABLE memories (id bigserial PRIMARY KEY, user_id text NOT NULL, content text NOT NULL,"
          + " deleted_at TIMESTAMP WITH TIME ZONE)",
      "INSERT INTO memories (user_id, content, deleted_at) VALUES ('u1', 'likes tea', NULL), ('u1', 'has a cat', '2026-11-05 10:00:00+00'),"
          + " ('u2', 'likes coffee', '2026-11-06 10:00:00+00')",
      "CREATE TABLE facts (id int PRIMARY KEY, content text NOT NULL, source text)",
      "INSERT INTO facts VALUES (1, 'a', 'profile'), (2, 'b', 'chat'), (3, 'c', 'profile')");

  private static final String GET_OR_CREATE = "WITH existing AS (SELECT id FROM memories WHERE user_id = 'u1' AND content = 'lives in"
      + " Berlin'), added AS (INSERT INTO memories (user_id, content) SELECT 'u1', 'lives in Berlin' WHERE NOT EXISTS (SELECT 1 FROM"
      + " existing) RETURNING id) SELECT id FROM existing UNION ALL SELECT id FROM added";

  /**
   * The table after a write, compared by its values: the JDBC driver names the type of a {@code bigserial} column of a table
   * {@code bigserial} from the catalog of PostgreSQL, and {@code int8} here, which is not a matter of {@code WITH}.
   */
  private static final String ALL_MEMORIES = "SELECT id, user_id, content, deleted_at FROM memories ORDER BY id";

  @Test
  void agentsGetOrCreateRestoreAndMoveRows() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String statement : MEMORIES)
          both(postgres, arcade, statement);
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // get or create: the first run inserts, the second finds the row
        same(postgres, arcade, GET_OR_CREATE);
        same(postgres, arcade, GET_OR_CREATE);
        sameValues(postgres, arcade, ALL_MEMORIES);

        // the count of what a write changed
        same(postgres, arcade, "WITH gone AS (UPDATE memories SET deleted_at = NULL WHERE deleted_at IS NOT NULL RETURNING id)"
            + " SELECT count(*) AS restored FROM gone");
        sameValues(postgres, arcade, ALL_MEMORIES);
        same(postgres, arcade, "WITH moved AS (DELETE FROM facts WHERE source = 'profile' RETURNING id, content)"
            + " SELECT count(*) FROM moved");
        same(postgres, arcade, "SELECT * FROM facts ORDER BY id");

        // the returned rows themselves, and a plain WITH query before the write
        same(postgres, arcade, "WITH chat AS (SELECT id FROM facts WHERE source = 'chat'), renamed AS (UPDATE facts SET content ="
            + " content || '!' WHERE id IN (SELECT id FROM chat) RETURNING id, content) SELECT * FROM renamed ORDER BY id");
        same(postgres, arcade, "SELECT * FROM facts ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }

  @Test
  void everyPartSeesTheRowsAsTheyWereAndEachWriteRunsOnce() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        both(postgres, arcade, "CREATE TABLE t (id int PRIMARY KEY, v int)");
        both(postgres, arcade, "INSERT INTO t VALUES (1, 10), (2, 20), (3, 30)");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();

        // the main query reads the table as it was before the write
        same(postgres, arcade, "WITH u AS (UPDATE t SET v = v + 1) SELECT id, v FROM t ORDER BY id");
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");

        // a write that nothing reads runs all the same
        same(postgres, arcade, "WITH d AS (DELETE FROM t WHERE id = 3 RETURNING id) SELECT 1 AS one");
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");

        // a later write does not see the rows that an earlier one inserted
        same(postgres, arcade, "WITH a AS (INSERT INTO t VALUES (4, 40) RETURNING id), b AS (UPDATE t SET v = v + 100 RETURNING id)"
            + " SELECT (SELECT count(*) FROM a) AS inserted, (SELECT count(*) FROM b) AS updated");
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");

        // a failure in the main query takes the write back
        sameError(postgres, arcade, "WITH d AS (DELETE FROM t WHERE id = 1 RETURNING v) SELECT v / 0 FROM d", "22012");
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");

        // what PostgreSQL refuses
        sameError(postgres, arcade, "WITH u AS (UPDATE t SET v = 0) SELECT * FROM u", "0A000");
        sameError(postgres, arcade, "SELECT * FROM (WITH d AS (DELETE FROM t RETURNING id) SELECT id FROM d) s", "0A000");
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");

        // what the language refuses: the main query would read a table that a write changed, and a row changed twice, whose
        // winner PostgreSQL does not say
        refused(arcade, "WITH u AS (UPDATE t SET v = 5 WHERE id = 1 RETURNING id) SELECT t.v FROM t JOIN u ON t.id = u.id",
            "RETURNING");
        compare("a row changed twice", "21000", state(arcade, "WITH a AS (UPDATE t SET v = 7 WHERE id = 1 RETURNING id),"
            + " b AS (DELETE FROM t WHERE id = 1 RETURNING id) SELECT count(*) FROM a"));
        compare("a write as the main statement", "0A000", state(arcade, "WITH a AS (SELECT 5 AS id) INSERT INTO t SELECT id, 0 FROM a"));
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");
        // and the way out that the refusal names
        same(postgres, arcade, "WITH a AS (SELECT 5 AS id), b AS (INSERT INTO t SELECT id, 0 FROM a RETURNING id) SELECT count(*) FROM b");
        same(postgres, arcade, "SELECT id, v FROM t ORDER BY id");
        assertThat(failures).as(String.join("\n", failures)).isEmpty();
      }
    }
  }
}
