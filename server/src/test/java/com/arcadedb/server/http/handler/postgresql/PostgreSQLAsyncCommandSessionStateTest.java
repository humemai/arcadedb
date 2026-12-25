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
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import org.junit.jupiter.api.Test;

import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A command with {@code awaitResponse: false} starts with nothing of PostgreSQL's session state, whatever the thread of the
 * asynchronous executor ran before (fork issue #752).
 */
class PostgreSQLAsyncCommandSessionStateTest extends BaseGraphServerTest {

  @Test
  void aCommandDoesNotFindTheValuesOfTheOneBeforeIt() throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    database.command("sql", "CREATE DOCUMENT TYPE seen").close();
    database.command("sql", "CREATE PROPERTY seen.v LONG").close();
    database.command("postgresql", "CREATE SEQUENCE s").close();
    // one thread of the executor runs both commands
    database.async().setParallelLevel(1);

    send("INSERT INTO seen (v) VALUES (nextval('s'))");
    assertThat(database.async().waitCompletion(30_000)).isTrue();
    assertThat(database.countType("seen", false)).isEqualTo(1);

    // fails, as in a new connection of PostgreSQL, which has not called nextval()
    send("INSERT INTO seen (v) VALUES (currval('s'))");
    assertThat(database.async().waitCompletion(30_000)).isTrue();
    assertThat(database.countType("seen", false)).isEqualTo(1);
  }

  private void send(final String sql) throws Exception {
    final HttpURLConnection connection = (HttpURLConnection) new URI(
        getServerHttpUrl(0, "/api/v1/command/" + getDatabaseName())).toURL().openConnection();
    connection.setRequestMethod("POST");
    connection.setRequestProperty("Authorization",
        "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes()));
    connection.setDoOutput(true);
    try {
      connection.getOutputStream().write(
          new JSONObject().put("language", "postgresql").put("command", sql).put("awaitResponse", false).toString().getBytes());
      assertThat(connection.getResponseCode()).isEqualTo(202);
    } finally {
      connection.disconnect();
    }
  }
}
