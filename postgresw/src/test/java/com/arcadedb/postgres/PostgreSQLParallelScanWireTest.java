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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.query.postgresql.PostgreSQLQueryEngine;
import com.arcadedb.schema.DocumentType;
import com.arcadedb.schema.Type;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which {@code SELECT}s of the {@code postgresql} language that arrive at a server scan in parallel (fork issue #695): those
 * that run outside a transaction. A query that is the whole of its extended-protocol run begins none.
 */
class PostgreSQLParallelScanWireTest extends PostgresWireProtocolTestBase {
  private static final int    ROWS  = 2_000;
  private static final String QUERY = "{postgresql} SELECT count(*) FROM item WHERE n >= 1000";

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Override
  protected void populateDatabase() {
    final Database database = getDatabase(0);
    database.transaction(() -> {
      // several buckets: a parallel scan has more than one unit to share
      final DocumentType item = database.getSchema().buildDocumentType().withName("item").withTotalBuckets(4).create();
      item.createProperty("n", Type.INTEGER);
      for (int i = 0; i < ROWS; i++)
        database.newDocument("item").set("n", i).save();
    });
  }

  @Test
  void aSimpleQueryScansInParallel() throws Exception {
    try (final Connection connection = connect("simple"); final Statement statement = connection.createStatement()) {
      for (int i = 0; i < 3; i++)
        assertThat(parallelScansOf(() -> assertThat(count(statement.executeQuery(QUERY))).isEqualTo(1000))).isEqualTo(1);
    }
  }

  @Test
  void anExtendedQueryInAutocommitScansInParallel() throws Exception {
    // past the prepare threshold of the driver too, where a named statement is bound and executed without a new Parse
    try (final Connection connection = connect("extended"); final PreparedStatement statement = connection.prepareStatement(QUERY)) {
      for (int i = 0; i < 12; i++)
        assertThat(parallelScansOf(() -> assertThat(count(statement.executeQuery())).isEqualTo(1000))).as("execution %d", i)
            .isEqualTo(1);
    }
  }

  @Test
  void aQueryInATransactionBlockScansSequentially() throws Exception {
    try (final Connection connection = connect("extended"); final Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      assertThat(parallelScansOf(() -> assertThat(count(statement.executeQuery(QUERY))).isEqualTo(1000))).isZero();
      statement.executeUpdate("{postgresql} INSERT INTO item (n) VALUES (5000)");
      assertThat(parallelScansOf(() -> assertThat(count(statement.executeQuery(QUERY))).isEqualTo(1001))).isZero();
      connection.rollback();
    }
  }

  /** Several statements before one Sync share a transaction, as before. */
  @Test
  void aQueryThatSharesItsRunSharesItsTransaction() throws Exception {
    try (final Connection connection = connect("extended")) {
      try (final PreparedStatement statement = connection.prepareStatement(
          "{postgresql} INSERT INTO item (n) VALUES (5000); " + QUERY)) {
        assertThat(parallelScansOf(() -> {
          statement.execute();
          assertThat(statement.getMoreResults()).isTrue();
          assertThat(count(statement.getResultSet())).isEqualTo(1001);
        })).isZero();
      }
      // the clock is that of the transaction of both
      try (final PreparedStatement statement = connection.prepareStatement("{postgresql} SELECT now(); {postgresql} SELECT now()")) {
        statement.execute();
        final String first = text(statement.getResultSet());
        assertThat(statement.getMoreResults()).isTrue();
        assertThat(text(statement.getResultSet())).isEqualTo(first);
      }
    }
  }

  @Test
  void functionsThatChangeTheSessionBehaveAsBefore() throws Exception {
    try (final Connection connection = connect("extended"); final Connection other = connect("extended");
        final Statement statement = connection.createStatement(); final Statement others = other.createStatement()) {
      // a lock and a local setting of a transaction end with the statement
      statement.executeQuery("{postgresql} SELECT pg_advisory_xact_lock(7)").close();
      assertThat(text(others.executeQuery("{postgresql} SELECT pg_try_advisory_lock(7)"))).isEqualTo("t");
      assertThat(text(statement.executeQuery("{postgresql} SELECT set_config('a.b', 'x', true)"))).isEqualTo("x");
      assertThat(text(statement.executeQuery("{postgresql} SELECT current_setting('a.b', true)"))).isNotEqualTo("x");
      assertThat(text(statement.executeQuery("{postgresql} SELECT set_config('a.b', 'y', false)"))).isEqualTo("y");
      assertThat(text(statement.executeQuery("{postgresql} SELECT current_setting('a.b', true)"))).isEqualTo("y");
      statement.executeUpdate("{postgresql} CREATE SEQUENCE s");
      assertThat(text(statement.executeQuery("{postgresql} SELECT nextval('s')"))).isEqualTo("1");
      assertThat(text(statement.executeQuery("{postgresql} SELECT setval('s', 10)"))).isEqualTo("10");
      assertThat(text(others.executeQuery("{postgresql} SELECT nextval('s')"))).isEqualTo("11");
    }
  }

  @Test
  void theHttpQueryEndpointScansInParallelAndTheCommandEndpointDoesNot() throws Exception {
    assertThat(parallelScansOf(() -> http("query"))).isEqualTo(1);
    assertThat(parallelScansOf(() -> http("command"))).isZero();
  }

  private void http(final String endpoint) throws Exception {
    final String body = "{\"language\":\"postgresql\",\"command\":\"SELECT count(*) FROM item WHERE n >= 1000\"}";
    final HttpRequest request = HttpRequest.newBuilder(URI.create(getServerHttpUrl(0, "/api/v1/" + endpoint + "/" + getDatabaseName())))
        .header("Authorization", "Basic " + Base64.getEncoder()
            .encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes(StandardCharsets.UTF_8)))
        .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    try (final HttpClient client = HttpClient.newHttpClient()) {
      final HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      assertThat(response.body()).contains("1000");
    }
  }

  private Connection connect(final String queryMode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("preferQueryMode", queryMode);
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  @FunctionalInterface
  private interface Run {
    void run() throws Exception;
  }

  private long parallelScansOf(final Run run) throws Exception {
    final PostgreSQLQueryEngine engine = (PostgreSQLQueryEngine) ((DatabaseInternal) getServerDatabase(0, getDatabaseName()))
        .getQueryEngine("postgresql");
    final long before = engine.parallelScans();
    run.run();
    return engine.parallelScans() - before;
  }

  private static long count(final ResultSet rows) throws SQLException {
    try (rows) {
      assertThat(rows.next()).isTrue();
      return rows.getLong(1);
    }
  }

  private static String text(final ResultSet rows) throws SQLException {
    try (rows) {
      assertThat(rows.next()).isTrue();
      return rows.getString(1);
    }
  }
}
