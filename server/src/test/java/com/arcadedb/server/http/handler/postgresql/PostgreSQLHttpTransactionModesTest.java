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

import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code BEGIN} over HTTP (fork issue #934): refused without a session, where it would open nothing. In a session, whose
 * transaction has the level of {@code /api/v1/begin}, its modes are honored or refused.
 */
class PostgreSQLHttpTransactionModesTest extends BaseGraphServerTest {
  private static final String SESSION = "arcadedb-session-id";

  @Test
  void beginWithoutASessionIsRefused() throws Exception {
    assertRefused(null, "BEGIN", "0A000");
    assertRefused(null, "BEGIN ISOLATION LEVEL REPEATABLE READ", "0A000");
    // nor when the request asks for no transaction around itself
    final JSONObject body = new JSONObject().put("language", "postgresql").put("command", "BEGIN").put("autoCommit", false);
    final HttpResponse<String> answer = send(request("command", null).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
    assertThat(new JSONObject(answer.body()).getString("sqlState", null)).as(answer.body()).isEqualTo("0A000");
  }

  @Test
  void beginInASessionOpensWhatItAsksFor() throws Exception {
    run(null, "CREATE TABLE t (id int PRIMARY KEY)");

    final String session = begin();
    run(session, "BEGIN ISOLATION LEVEL READ COMMITTED");
    assertRefused(session, "BEGIN ISOLATION LEVEL REPEATABLE READ", "25001");
    run(session, "COMMIT");
    run(session, "BEGIN READ ONLY");
    assertRefused(session, "INSERT INTO t VALUES (1)", "25006");
    run(session, "ROLLBACK");
    run(session, "BEGIN");
    run(session, "INSERT INTO t VALUES (2)");
    assertThat(end("commit", session).statusCode()).isEqualTo(204);

    assertThat(run(null, "SELECT id FROM t").getJSONArray("result").toString()).isEqualTo("[{\"id\":2}]");
  }

  private JSONObject run(final String session, final String statement) throws Exception {
    final HttpResponse<String> answer = command(session, "postgresql", statement);
    assertThat(answer.statusCode()).as(statement + " answered " + answer.body()).isEqualTo(200);
    return new JSONObject(answer.body());
  }

  private void assertRefused(final String session, final String statement, final String sqlState) throws Exception {
    final HttpResponse<String> answer = command(session, "postgresql", statement);
    assertThat(answer.statusCode()).as(statement + " answered " + answer.body()).isGreaterThanOrEqualTo(400);
    assertThat(new JSONObject(answer.body()).getString("sqlState", null)).as(answer.body()).isEqualTo(sqlState);
  }

  private String begin() throws Exception {
    final HttpResponse<String> answer = end("begin", null);
    assertThat(answer.statusCode()).isEqualTo(204);
    return answer.headers().firstValue(SESSION).orElseThrow();
  }

  private HttpResponse<String> command(final String session, final String language, final String statement) throws Exception {
    final JSONObject body = new JSONObject().put("language", language).put("command", statement);
    return send(request("command", session).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
  }

  private HttpResponse<String> end(final String endpoint, final String session) throws Exception {
    return send(request(endpoint, session).POST(HttpRequest.BodyPublishers.noBody()));
  }

  private HttpRequest.Builder request(final String endpoint, final String session) throws Exception {
    final HttpRequest.Builder request = HttpRequest.newBuilder(
            new URI(getServerHttpUrl(0, "/api/v1/" + endpoint + "/" + getDatabaseName())))
        .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes()));
    return session == null ? request : request.header(SESSION, session);
  }

  private static HttpResponse<String> send(final HttpRequest.Builder request) throws Exception {
    try (final HttpClient client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }
}
