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

import com.arcadedb.serializer.json.JSONObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Types;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Very long and very deep expressions (fork issue #998), over the PostgreSQL protocol as PostgreSQL 18 answers them. */
class PostgreSQLDeepStatementTest extends PostgreSQLSideBySideTestBase {

  @Test
  void aLongExpressionIsComputed() throws Exception {
    try (final GenericContainer<?> container = startPostgres()) {
      try (final Connection postgres = postgres(container, ""); final Connection arcade = arcade("")) {
        for (final String setup : new String[] { "CREATE TABLE t (x int)", "INSERT INTO t VALUES (1)" })
          both(postgres, arcade, setup);
        for (final String query : new String[] { "SELECT 1" + " + 1".repeat(1_000), "SELECT x" + " + x".repeat(1_000) + " FROM t",
            "SELECT x FROM t WHERE x = 1" + " AND x = 1".repeat(1_000), "SELECT x FROM t WHERE x = 2" + " OR x = 1".repeat(1_000),
            "SELECT 'a'" + " || 'a'".repeat(1_000), "SELECT " + "(".repeat(500) + "1" + ")".repeat(500), "SELECT 1" + " UNION ALL SELECT 1".repeat(1_000) })
          sameValues(postgres, arcade, query);
      }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  @Test
  @Tag("slow")
  void anExpressionThatIsTooDeepIsOneErrorAsAnyOther() throws Exception {
    final String chain = "SELECT 1" + " + 1".repeat(200_000);
    try (final GenericContainer<?> container = startPostgres()) {
      // the extended protocol, and the simple one
      for (final String mode : new String[] { "", "?preferQueryMode=simple" })
        try (final Connection postgres = postgres(container, mode); final Connection arcade = arcade(mode)) {
          sameError(postgres, arcade, chain, "54001");
          sameValues(postgres, arcade, "SELECT 1");
          // a transaction block is aborted, and rolls back
          for (final Connection connection : new Connection[] { postgres, arcade }) {
            connection.setAutoCommit(false);
            assertThat(state(connection, "SELECT 1")).isEqualTo("00000");
          }
          sameError(postgres, arcade, chain, "54001");
          sameError(postgres, arcade, "SELECT 1", "25P02");
          postgres.rollback();
          arcade.rollback();
          sameValues(postgres, arcade, "SELECT 1");
        }
      try (final Connection arcade = arcade("?preferQueryMode=simple"); final Statement statement = arcade.createStatement()) {
        // among several statements of one message
        assertThat(state(arcade, "SELECT 1; " + chain + "; SELECT 2")).isEqualTo("54001");
        assertThat(state(arcade, "SELECT 1")).isEqualTo("00000");
        // nested more than 1,000 deep, or as many set operations, which is refused before the statement is read
        for (final String nested : new String[] { "SELECT " + "(".repeat(2_000) + "1" + ")".repeat(2_000),
            "SELECT " + "abs(".repeat(2_000) + "1" + ")".repeat(2_000),
            "SELECT " + "CASE WHEN true THEN ".repeat(2_000) + "1" + " END".repeat(2_000), "SELECT 1" + " UNION SELECT 1".repeat(2_000) })
          try {
            statement.execute(nested);
            failures.add("ran");
          } catch (final SQLException e) {
            assertThat(e.getSQLState()).isEqualTo("54001");
            assertThat(e.getMessage()).contains("stack depth limit exceeded");
          }
        assertThat(state(arcade, "SELECT 1")).isEqualTo("00000");
      }
      assertThat(failures).as(String.join("\n", failures)).isEmpty();
    }
  }

  /** A row that runs out of stack after others were written: a regular expression that recurses over a long value. */
  @Test
  @Tag("slow")
  void aWriteThatRunsOutOfStackInALaterRowChangesNothing() throws Exception {
    final String tooLong = "repeat('a', 2000000)";
    final String[] writes = { "INSERT INTO m VALUES (10, 'a'), (11, 'b'), (12, " + tooLong + ")",
        "UPDATE m SET s = CASE WHEN id = 3 THEN " + tooLong + " ELSE s || 'a' END" };
    for (final String mode : new String[] { "", "?preferQueryMode=simple" })
      try (final Connection connection = arcade(mode); final Connection other = arcade(mode);
          final Statement statement = connection.createStatement()) {
        statement.execute("CREATE TABLE IF NOT EXISTS m (id int PRIMARY KEY, s text CHECK (s ~ '^(a|b)*$'))");
        statement.execute("DELETE FROM m");
        statement.execute("INSERT INTO m VALUES (1, 'a'), (2, 'b'), (3, 'a')");
        final String unchanged = "1a 2b 3a";
        for (final String write : writes) {
          // in autocommit
          assertThat(state(connection, write)).as(write).isEqualTo("54001");
          assertThat(rows(other)).isEqualTo(unchanged);
          assertThat(state(connection, "UPDATE m SET s = s")).isEqualTo("00000");
          // in a block
          connection.setAutoCommit(false);
          assertThat(state(connection, "UPDATE m SET s = 'b' WHERE id = 1")).isEqualTo("00000");
          assertThat(state(connection, write)).as(write).isEqualTo("54001");
          assertThat(state(connection, "SELECT 1")).isEqualTo("25P02");
          connection.rollback();
          assertThat(rows(connection)).isEqualTo(unchanged);
          // after a savepoint, which keeps what was written ahead of it
          assertThat(state(connection, "UPDATE m SET s = 'b' WHERE id = 1")).isEqualTo("00000");
          final Savepoint savepoint = connection.setSavepoint();
          assertThat(state(connection, write)).as(write).isEqualTo("54001");
          connection.rollback(savepoint);
          assertThat(rows(connection)).isEqualTo("1b 2b 3a");
          connection.rollback();
          connection.setAutoCommit(true);
          // no lock is left
          assertThat(state(other, "UPDATE m SET s = s")).isEqualTo("00000");
          assertThat(rows(other)).isEqualTo(unchanged);
        }
      }
  }

  /**
   * The Bind that plans the statement, for the type of an undeclared parameter, reads the rest of its message when that fails.
   * Which length is read at Parse and runs out of stack only in the plan depends on the machine, so a range of them is bound.
   */
  @Test
  @Tag("slow")
  void aBindThatRunsOutOfStackIsAnErrorAsAnyOther() throws Exception {
    int refused = 0;
    for (int terms = 4_000; terms <= 256_000; terms = terms * 5 / 4)
      try (final Connection connection = arcade("");
          final PreparedStatement statement = connection.prepareStatement("SELECT ?::regtype, ?, 1" + " + 1".repeat(terms))) {
        statement.setObject(1, "int4", Types.OTHER);
        statement.setObject(2, "SELECT 1", Types.OTHER);
        try {
          statement.executeQuery().close();
        } catch (final SQLException e) {
          assertThat(e.getSQLState()).as(terms + ": " + e.getMessage()).isEqualTo("54001");
          refused++;
        }
        assertThat(state(connection, "SELECT 1")).as("after %d terms", terms).isEqualTo("00000");
      }
    assertThat(refused).isPositive();
  }

  /** The same statement over HTTP, on a thread with a smaller stack: an error, and the server goes on. */
  @Test
  void aLongExpressionOverHttpIsAnError() throws Exception {
    final HttpResponse<String> answer = command("SELECT 1" + " + 1".repeat(200_000));
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(400);
    assertThat(answer.body()).contains("stack depth limit exceeded");
    assertThat(command("SELECT 1").statusCode()).isEqualTo(200);
  }

  private HttpResponse<String> command(final String statement) throws Exception {
    final HttpRequest request = HttpRequest.newBuilder(URI.create(getServerHttpUrl("/api/v1/command/" + getDatabaseName())))
        .header("Authorization",
            "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes(StandardCharsets.UTF_8)))
        .POST(HttpRequest.BodyPublishers.ofString(new JSONObject().put("language", "postgresql").put("command", statement).toString()))
        .build();
    try (final HttpClient client = HttpClient.newHttpClient()) {
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  private static String rows(final Connection connection) throws SQLException {
    final StringBuilder out = new StringBuilder();
    try (final Statement statement = connection.createStatement();
        final ResultSet rows = statement.executeQuery("SELECT id, s FROM m ORDER BY id")) {
      while (rows.next())
        out.append(out.isEmpty() ? "" : " ").append(rows.getString(1)).append(rows.getString(2));
    }
    return out.toString();
  }
}
