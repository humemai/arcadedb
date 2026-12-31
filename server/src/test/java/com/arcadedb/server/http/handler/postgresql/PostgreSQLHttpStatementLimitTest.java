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

import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code postgresql} statement that asks for more rows than the default row limit of the HTTP endpoints gets them, as a
 * {@code sql} one does: the endpoints raise their default to the statement's own {@code LIMIT}. A statement without one is cut at
 * the default, and the answer says so.
 */
class PostgreSQLHttpStatementLimitTest extends BaseGraphServerTest {
  private static final int    DEFAULT_LIMIT = 10;
  private static final String ROWS          = "SELECT i FROM generate_series(1, 30) AS g(i)";

  @Override
  protected void onServerConfiguration(final ContextConfiguration config) {
    config.setValue(GlobalConfiguration.SERVER_HTTP_QUERY_DEFAULT_LIMIT, DEFAULT_LIMIT);
  }

  @Test
  void theLimitOfTheStatementRaisesTheDefault() throws Exception {
    for (final String endpoint : new String[] { "query", "command" }) {
      assertRows(post(endpoint, ROWS + " LIMIT 25", Map.of()), 25, false);
      assertRows(post(endpoint, ROWS + " FETCH FIRST 25 ROWS ONLY", Map.of()), 25, false);
      assertRows(post(endpoint, ROWS + " LIMIT $1", Map.of("1", 25)), 25, false);
      assertRows(post(endpoint, "(" + ROWS + " LIMIT 15) UNION ALL (" + ROWS + " LIMIT 15)", Map.of()), 30, false);
    }
    final HttpRequest get = request("/api/v1/query/" + getDatabaseName() + "/postgresql/"
        + URLEncoder.encode(ROWS + " LIMIT 25", StandardCharsets.UTF_8).replace("+", "%20")).GET().build();
    assertRows(send(get), 25, false);
  }

  @Test
  void aStatementWithoutALimitIsCutAtTheDefaultAndSaysSo() throws Exception {
    assertRows(post("query", ROWS, Map.of()), DEFAULT_LIMIT, true);
    assertRows(post("query", ROWS + " LIMIT ALL", Map.of()), DEFAULT_LIMIT, true);
    assertRows(post("query", "SELECT * FROM (" + ROWS + " LIMIT 25) AS s", Map.of()), DEFAULT_LIMIT, true);
  }

  private static void assertRows(final JSONObject answer, final int rows, final boolean truncated) {
    assertThat(answer.getJSONArray("result").length()).as(answer.toString()).isEqualTo(rows);
    assertThat(answer.getBoolean("truncated")).isEqualTo(truncated);
  }

  private JSONObject post(final String endpoint, final String statement, final Map<String, Object> parameters) throws Exception {
    final JSONObject body = new JSONObject().put("language", "postgresql").put("command", statement);
    if (!parameters.isEmpty())
      body.put("params", new JSONObject(parameters));
    return send(request("/api/v1/" + endpoint + "/" + getDatabaseName())
        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
  }

  private HttpRequest.Builder request(final String path) {
    return HttpRequest.newBuilder(URI.create(getServerHttpUrl(0, path))).header("Authorization",
        "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes(StandardCharsets.UTF_8)));
  }

  private static JSONObject send(final HttpRequest request) throws Exception {
    try (final HttpClient client = HttpClient.newHttpClient()) {
      final HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      return new JSONObject(response.body());
    }
  }
}
