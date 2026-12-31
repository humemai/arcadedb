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
package com.arcadedb.server.http.handler.postgresql;

import com.arcadedb.database.Database;
import com.arcadedb.database.DatabaseContext;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.TransactionContext;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code now()} is one time for all statements of a transaction, as in PostgreSQL, also over HTTP, where another thread of the
 * server may serve each request of the session that holds the transaction (fork issue #735).
 */
class PostgreSQLHttpTransactionClockTest extends BaseGraphServerTest {
  private static final int REQUESTS = 60;

  @Test
  void nowIsOneTimeForEveryStatementOfAnHttpTransaction() throws Exception {
    final AtomicBoolean done = new AtomicBoolean();
    final List<Future<?>> background = new ArrayList<>();
    final ExecutorService others = Executors.newFixedThreadPool(4);
    try {
      // other requests keep threads of the server busy, so that the requests of the session are served by more than one
      for (int i = 0; i < 4; i++)
        background.add(others.submit(() -> {
          while (!done.get())
            now(null);
          return null;
        }));

      final String first = begin();
      final Set<String> times = new HashSet<>();
      for (int i = 0; i < REQUESTS; i++)
        times.add(now(first));
      assertThat(times).hasSize(1);
      send("commit", first, null);

      // the next transaction has its own time
      final String second = begin();
      assertThat(now(second)).isNotIn(times).isEqualTo(now(second));
      send("rollback", second, null);
    } finally {
      done.set(true);
      others.shutdown();
      assertThat(others.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
    for (final Future<?> requests : background)
      requests.get();
  }

  /** The same without a server: the transaction goes from one thread to another between two statements. */
  @Test
  void nowIsOneTimeForATransactionThatChangesItsThread() throws Exception {
    final DatabaseInternal database = (DatabaseInternal) getServerDatabase(0, getDatabaseName());
    database.begin();
    try {
      final TransactionContext transaction = database.getTransaction();
      final String here = nowIn(database);
      final ExecutorService other = Executors.newSingleThreadExecutor();
      try {
        final String there = other.submit(() -> {
          DatabaseContext.INSTANCE.init(database, transaction);
          try {
            return nowIn(database);
          } finally {
            DatabaseContext.INSTANCE.removeContext(database.getDatabasePath());
          }
        }).get();
        assertThat(there).isEqualTo(here).isEqualTo(nowIn(database));
      } finally {
        other.shutdown();
      }
    } finally {
      database.rollback();
    }
  }

  private static String nowIn(final Database database) {
    try (final ResultSet result = database.query("postgresql", "SELECT now()::text AS t")) {
      return result.next().getProperty("t");
    }
  }

  private String begin() throws Exception {
    final HttpURLConnection connection = open("begin", null);
    try {
      assertThat(connection.getResponseCode()).isEqualTo(204);
      return connection.getHeaderField("arcadedb-session-id");
    } finally {
      connection.disconnect();
    }
  }

  private String now(final String session) throws Exception {
    return new JSONObject(send("command", session, "SELECT now()::text AS t")).getJSONArray("result").getJSONObject(0).getString("t");
  }

  private String send(final String endpoint, final String session, final String statement) throws Exception {
    final HttpURLConnection connection = open(endpoint, session);
    try {
      if (statement != null)
        formatPayload(connection, "postgresql", statement, null, Map.of());
      final int status = connection.getResponseCode();
      try (final InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
        final String body = in == null ? "" : FileUtils.readStreamAsString(in, "UTF-8");
        assertThat(status).as(body).isIn(200, 204);
        return body;
      }
    } finally {
      connection.disconnect();
    }
  }

  private HttpURLConnection open(final String endpoint, final String session) throws Exception {
    final HttpURLConnection connection = (HttpURLConnection) new URI(
        getServerHttpUrl(0, "/api/v1/" + endpoint + "/" + getDatabaseName())).toURL().openConnection();
    connection.setRequestMethod("POST");
    connection.setRequestProperty("Authorization",
        "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes()));
    if (session != null)
      connection.setRequestProperty("arcadedb-session-id", session);
    return connection;
  }
}
