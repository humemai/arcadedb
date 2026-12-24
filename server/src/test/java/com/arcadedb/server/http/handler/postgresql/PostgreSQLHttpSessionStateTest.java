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
import com.arcadedb.serializer.json.JSONArray;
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
 * What a session of PostgreSQL keeps between its statements belongs to the HTTP session, whichever thread of the server serves the
 * next request, and a request without a session starts with nothing (fork issue #749).
 */
class PostgreSQLHttpSessionStateTest extends BaseGraphServerTest {
  private static final int REQUESTS = 60;

  @Test
  void theValuesOfASessionAreItsOwn() throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    database.command("postgresql", "CREATE SEQUENCE s").close();
    final AtomicBoolean done = new AtomicBoolean();
    final List<Future<?>> background = new ArrayList<>();
    final ExecutorService others = Executors.newFixedThreadPool(4);
    try {
      // other requests use the same sequence and generator, on every thread that serves requests
      for (int i = 0; i < 4; i++)
        background.add(others.submit(() -> {
          while (!done.get()) {
            value(null, "SELECT nextval('s')::text AS t");
            value(null, "SELECT setseed(0.1)::text AS t");
          }
          return null;
        }));

      final String first = begin();
      final String second = begin();
      final String mine = value(first, "SELECT nextval('s')::text AS t");
      final String theirs = value(second, "SELECT nextval('s')::text AS t");
      assertThat(mine).isNotEqualTo(theirs);
      final Set<String> random = new HashSet<>();
      for (int i = 0; i < REQUESTS; i++) {
        assertThat(value(first, "SELECT currval('s')::text AS t")).isEqualTo(mine);
        assertThat(value(second, "SELECT lastval()::text AS t")).isEqualTo(theirs);
        value(first, "SELECT setseed(0.5)::text AS t");
        random.add(value(first, "SELECT random()::text AS t") + " " + value(first, "SELECT random()::text AS t"));
        // as a new connection of PostgreSQL, which has not called nextval()
        assertThat(value(null, "SELECT currval('s')::text AS t")).contains("not yet defined in this session");
      }
      assertThat(random).hasSize(1);
      value(second, "ROLLBACK");
    } finally {
      done.set(true);
      others.shutdown();
      assertThat(others.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
    }
    for (final Future<?> requests : background)
      requests.get();
  }

  /** A cursor that is held belongs to the session that declared it, on every thread that serves its requests. */
  @Test
  void aHeldCursorIsOfItsSession() throws Exception {
    final String session = begin();
    final String other = begin();
    value(session, "DECLARE c CURSOR WITH HOLD FOR SELECT i::text AS t FROM generate_series(1, 1000) AS i");
    value(session, "COMMIT");
    for (int i = 1; i <= REQUESTS; i++) {
      assertThat(value(session, "FETCH 1 FROM c")).isEqualTo(String.valueOf(i));
      // an error ends an HTTP session, so the others ask without failing
      assertThat(value(null, "FETCH 1 FROM c")).contains("cursor \\\"c\\\" does not exist");
    }
    assertThat(value(other, "FETCH 1 FROM c")).contains("cursor \\\"c\\\" does not exist");
  }

  /** The value of the column {@code t} of the one row, or the text of the error. */
  private String value(final String session, final String sql) throws Exception {
    final HttpURLConnection connection = open("command", session);
    try {
      formatPayload(connection, "postgresql", sql, null, Map.of());
      final int status = connection.getResponseCode();
      try (final InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
        final String body = in == null ? "" : FileUtils.readStreamAsString(in, "UTF-8");
        if (status >= 400)
          return body;
        final JSONArray rows = new JSONObject(body).getJSONArray("result");
        return rows.isEmpty() ? "" : String.valueOf(rows.getJSONObject(0).get("t", null));
      }
    } finally {
      connection.disconnect();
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
