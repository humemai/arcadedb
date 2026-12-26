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
 * A conflict at COMMIT carries the SQLSTATE PostgreSQL gives it, for a session that has run the {@code postgresql} language: its
 * client decides on the state whether to run the transaction again.
 */
class PostgreSQLHttpConflictSqlStateTest extends BaseGraphServerTest {
  private static final String SESSION = "arcadedb-session-id";

  @Test
  void aSessionThatRanTheLanguageGetsTheState() throws Exception {
    createAccounts();

    assertConflict("postgresql", "UPDATE account SET balance = balance + 1 WHERE id = 1", 503, "40001");
    assertConflict("postgresql", "INSERT INTO account (id, balance) VALUES (2, 0)", 409, "23505");
  }

  @Test
  void aSessionOfAnotherLanguageGetsNone() throws Exception {
    createAccounts();

    assertConflict("sql", "UPDATE account SET balance = balance + 1 WHERE id = 1", 503, null);
    assertConflict("sql", "INSERT INTO account SET id = 3, balance = 0", 409, null);
  }

  private void createAccounts() throws Exception {
    for (final String statement : new String[] { "CREATE TABLE account (id int PRIMARY KEY, balance int)",
        "INSERT INTO account (id, balance) VALUES (1, 0)" })
      assertThat(command(null, "postgresql", statement).statusCode()).isEqualTo(200);
  }

  /** Two sessions run the same statement, and the second one to commit is refused. */
  private void assertConflict(final String language, final String statement, final int status, final String sqlState)
      throws Exception {
    final String first = begin();
    final String second = begin();
    assertThat(command(first, language, statement).statusCode()).isEqualTo(200);
    assertThat(command(second, language, statement).statusCode()).isEqualTo(200);
    assertThat(end("commit", first).statusCode()).isEqualTo(204);

    final HttpResponse<String> refused = end("commit", second);
    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(status);
    assertThat(new JSONObject(refused.body()).getString("sqlState", null)).as(refused.body()).isEqualTo(sqlState);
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
