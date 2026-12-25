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

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.database.Database;
import com.arcadedb.query.RunningQuery;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Over HTTP, where there is no {@code SET}, {@code arcadedb.command.timeout} of the database and a terminate stop a statement of the
 * {@code postgresql} language (fork issue #875), with the status that every language has for it, and the SQLSTATE.
 */
class PostgreSQLHttpTimeoutTest extends BaseGraphServerTest {
  private static final String LONG = "SELECT count(*) FROM generate_series(1, 100000) x, generate_series(1, 100000) y WHERE x + y < 0";

  private record Answer(int status, String body) {
  }

  @BeforeEach
  void createTable() {
    final Database database = getServerDatabase(0, getDatabaseName());
    database.command("postgresql", "CREATE TABLE timed (id int PRIMARY KEY)").close();
  }

  @Test
  void theTimeOfTheDatabaseEndsAStatement() throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    final String session = begin();
    assertThat(send(session, "INSERT INTO timed VALUES (1)").status()).isEqualTo(200);
    database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 300L);
    try {
      for (final String in : new String[] { null, session })
        for (final String sql : new String[] { LONG, "INSERT INTO timed SELECT (" + LONG + " + x) FROM generate_series(1, 10) x" }) {
          if (in != null && sql.startsWith("INSERT"))
            // the session has ended with the first error
            continue;
          final Answer answer = send(in, sql);
          assertThat(answer.status()).as(answer.body()).isEqualTo(400);
          assertThat(new JSONObject(answer.body()).getString("sqlState")).isEqualTo("57014");
        }
    } finally {
      database.getConfiguration().setValue(GlobalConfiguration.COMMAND_TIMEOUT, 0L);
    }
    assertThat(send(null, "SELECT count(*) AS n FROM timed").body()).contains("\"n\":0");
  }

  @Test
  void aTerminateEndsAStatement() throws Exception {
    final CompletableFuture<Answer> answer = CompletableFuture.supplyAsync(() -> {
      try {
        return send(null, LONG);
      } catch (final Exception e) {
        throw new IllegalStateException(e);
      }
    });
    while (!answer.isDone()) {
      for (final RunningQuery running : getServer(0).getRunningQueries().getRunning())
        if (LONG.equals(running.getText()))
          running.terminate("root");
      Thread.sleep(50);
    }
    final Answer ended = answer.get(60, TimeUnit.SECONDS);
    assertThat(ended.status()).as(ended.body()).isEqualTo(409);
    assertThat(new JSONObject(ended.body()).getString("sqlState")).isEqualTo("57014");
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

  private Answer send(final String session, final String sql) throws Exception {
    final HttpURLConnection connection = open("command", session);
    // against a server that does not stop
    connection.setReadTimeout(60_000);
    try {
      formatPayload(connection, "postgresql", sql, null, Map.of());
      final int status = connection.getResponseCode();
      try (final InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
        return new Answer(status, in == null ? "" : FileUtils.readStreamAsString(in, "UTF-8"));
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
