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
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** A {@code jsonb} string, number, or {@code null} is that JSON value in an answer over HTTP, and not a string of its JSON text. */
class PostgreSQLHttpPlainValuesTest extends BaseGraphServerTest {
  @Test
  void aJsonbScalarIsTheJsonValue() throws Exception {
    final JSONObject body = new JSONObject().put("language", "postgresql")
        .put("command", "SELECT '\"q\"'::jsonb AS s, '5'::jsonb AS n, 'null'::jsonb AS z, '{\"a\":1}'::jsonb AS o, 'ab'::char(3) AS c");
    final HttpRequest request = HttpRequest.newBuilder(URI.create(getServerHttpUrl(0, "/api/v1/query/" + getDatabaseName())))
        .header("Authorization",
            "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes(StandardCharsets.UTF_8)))
        .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
    try (final HttpClient client = HttpClient.newHttpClient()) {
      final HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(response.body()).contains("\"s\":\"q\"", "\"n\":5", "\"z\":null", "\"o\":{\"a\":1}", "\"c\":\"ab \"");
    }
  }
}
