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
import com.arcadedb.query.postgresql.eval.PgInfinity;
import com.arcadedb.schema.Type;
import com.arcadedb.schema.VertexType;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.BaseGraphServerTest;
import com.arcadedb.utility.FileUtils;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An infinite {@code date}, {@code timestamp} or {@code timestamptz} is the word {@code infinity} or {@code -infinity} in the JSON
 * of a {@code postgresql} answer, as PostgreSQL writes it (fork issue #671), also inside an array or a row. The engine holds an
 * infinity as the extreme value it stores, which the JSON of every other language still writes as that value.
 */
class PostgreSQLHttpInfinityTest extends BaseGraphServerTest {
  private static final String TABLE = "pg_inf_t";

  @Test
  void anInfiniteValueIsTheWordInAPostgresqlAnswer() throws Exception {
    final JSONObject row = rows("query", "postgresql",
        "SELECT 'infinity'::date AS d, '-infinity'::date AS dn, 'infinity'::timestamp AS t, '-infinity'::timestamp AS tn,"
            + " 'infinity'::timestamptz AS z, '-infinity'::timestamptz AS zn").getJSONObject(0);

    assertThat(row.getString("d")).isEqualTo("infinity");
    assertThat(row.getString("dn")).isEqualTo("-infinity");
    assertThat(row.getString("t")).isEqualTo("infinity");
    assertThat(row.getString("tn")).isEqualTo("-infinity");
    assertThat(row.getString("z")).isEqualTo("infinity");
    assertThat(row.getString("zn")).isEqualTo("-infinity");
  }

  @Test
  void aFiniteValueIsWrittenAsBefore() throws Exception {
    final String statement = "SELECT DATE '2020-01-02' AS d, TIMESTAMP '2020-01-02 03:04:05' AS t, 7 AS n, 'x' AS s";
    final JSONObject postgresql = rows("query", "postgresql", statement).getJSONObject(0);

    assertThat(postgresql.getString("d")).isEqualTo("2020-01-02");
    assertThat(postgresql.getString("t")).startsWith("2020-01-02");
    assertThat(postgresql.getInt("n")).isEqualTo(7);
    assertThat(postgresql.getString("s")).isEqualTo("x");
  }

  @Test
  void anArrayAndAStoredColumnHoldTheWordToo() throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    database.transaction(() -> {
      database.command("postgresql", "CREATE TABLE " + TABLE + " (id int, d date, t timestamp)").close();
      database.command("postgresql", "INSERT INTO " + TABLE + " VALUES (1, 'infinity', '-infinity'), (2, '2020-01-02', '2020-01-02 03:04:05')")
          .close();
    });

    final JSONObject array = rows("query", "postgresql",
        "SELECT ARRAY['infinity'::date, '-infinity'::date, '2020-01-02'::date] AS a").getJSONObject(0);
    final JSONArray values = array.getJSONArray("a");
    assertThat(values.getString(0)).isEqualTo("infinity");
    assertThat(values.getString(1)).isEqualTo("-infinity");
    assertThat(values.get(2).toString()).isNotEqualTo("infinity").doesNotContain("-infinity");

    final JSONArray stored = rows("query", "postgresql", "SELECT id, d, t FROM " + TABLE + " ORDER BY id");
    assertThat(stored.getJSONObject(0).getString("d")).isEqualTo("infinity");
    assertThat(stored.getJSONObject(0).getString("t")).isEqualTo("-infinity");
    assertThat(stored.getJSONObject(1).get("d").toString()).doesNotContain("infinity");

    final JSONArray whole = rows("query", "postgresql", "SELECT * FROM " + TABLE + " WHERE id = 1");
    assertThat(whole.getJSONObject(0).getString("d")).isEqualTo("infinity");
  }

  @Test
  void theGetEndpointAndACommandAnswerTheWordToo() throws Exception {
    final HttpURLConnection get = open("GET", "/api/v1/query/" + getDatabaseName() + "/postgresql/"
        + URLEncoder.encode("SELECT ('infinity'::timestamptz) AS z", StandardCharsets.UTF_8).replace("+", "%20"));
    assertThat(new JSONObject(read(get)).getJSONArray("result").getJSONObject(0).getString("z")).isEqualTo("infinity");

    assertThat(rows("command", "postgresql", "SELECT '-infinity'::date AS d").getJSONObject(0).getString("d"))
        .isEqualTo("-infinity");
  }

  /** The four values are what the shared serializer wrote before this change, read from the same test on the unchanged code. */
  @Test
  void sqlAndCypherStillWriteTheExtremeValue() throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    database.transaction(() -> {
      final VertexType type = database.getSchema().createVertexType("pg_inf_native");
      type.createProperty("d", Type.DATE);
      type.createProperty("t", Type.DATETIME_MICROS);
      database.newVertex("pg_inf_native").set("d", PgInfinity.DATE_POSITIVE).set("t", PgInfinity.TIMESTAMP_POSITIVE).save();
    });

    final JSONObject sql = rows("query", "sql", "SELECT d, t FROM pg_inf_native").getJSONObject(0);
    final JSONObject cypher = rows("query", "opencypher", "MATCH (n:pg_inf_native) RETURN n.d AS d, n.t AS t").getJSONObject(0);

    assertThat(sql.get("d") + "|" + sql.get("t") + "|" + cypher.get("d") + "|" + cypher.get("t")).isEqualTo("+5881580-07-11|+294247-01-10 04:00:54.775807|+5881580-07-11|+294247-01-10T04:00:54.775807");
  }

  private JSONArray rows(final String endpoint, final String language, final String statement) throws Exception {
    final HttpURLConnection connection = open("POST", "/api/v1/" + endpoint + "/" + getDatabaseName());
    formatPayload(connection, language, statement, null, Map.of());
    connection.connect();
    return new JSONObject(read(connection)).getJSONArray("result");
  }

  private HttpURLConnection open(final String method, final String path) throws Exception {
    final HttpURLConnection connection = (HttpURLConnection) new URI(getServerHttpUrl(0, path)).toURL().openConnection();
    connection.setRequestMethod(method);
    connection.setRequestProperty("Authorization",
        "Basic " + Base64.getEncoder().encodeToString(("root:" + DEFAULT_PASSWORD_FOR_TESTS).getBytes()));
    return connection;
  }

  private String read(final HttpURLConnection connection) throws Exception {
    try (final InputStream in = connection.getResponseCode() < 400 ? connection.getInputStream() : connection.getErrorStream()) {
      final String body = FileUtils.readStreamAsString(in, "UTF-8");
      assertThat(connection.getResponseCode()).as(body).isEqualTo(200);
      return body;
    } finally {
      connection.disconnect();
    }
  }
}
