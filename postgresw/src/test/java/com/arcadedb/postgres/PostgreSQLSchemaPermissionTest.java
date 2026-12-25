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

import com.arcadedb.database.Database;
import com.arcadedb.serializer.json.JSONArray;
import com.arcadedb.serializer.json.JSONObject;
import com.arcadedb.server.security.ServerSecurity;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Every schema change of the {@code postgresql} language by a user without the permission to change the schema is SQLSTATE
 * {@code 42501} over the PostgreSQL protocol, whether or not what it names is there (fork issues #355 and #357).
 */
class PostgreSQLSchemaPermissionTest extends PostgresWireProtocolTestBase {
  private static final String USER     = "pgNoSchemaUser";
  private static final String PASSWORD = "pgNoSchemaPassword1";
  private static final String GROUP    = "pgNoSchema";

  @AfterEach
  @Override
  public void endTest() {
    final ServerSecurity security = getServer(0).getSecurity();
    if (security.getUser(USER) != null)
      security.dropUser(USER);
    security.deleteGroup(getDatabaseName(), GROUP);
    super.endTest();
  }

  @ParameterizedTest
  @ValueSource(strings = { "extended", "simple" })
  void aSchemaChangeWithoutThePermissionIsInsufficientPrivilege(final String queryMode) throws Exception {
    final Database database = getServerDatabase(0, getDatabaseName());
    for (final String setup : List.of("CREATE TABLE parent (id int PRIMARY KEY, v text)",
        "CREATE TABLE secret (id int PRIMARY KEY, plain text)", "CREATE INDEX secret_plain_idx ON secret (plain)"))
      database.command("postgresql", setup).close();

    // no permission on the database, so none to change the schema; every record access but to the table secret
    final ServerSecurity security = getServer(0).getSecurity();
    security.saveGroup(getDatabaseName(), GROUP, new JSONObject().put("access", new JSONArray()).put("resultSetLimit", -1)
        .put("readTimeout", -1).put("types", new JSONObject()
            .put("*", new JSONObject().put("access",
                new JSONArray().put("createRecord").put("readRecord").put("updateRecord").put("deleteRecord")))
            .put("secret", new JSONObject().put("access", new JSONArray()))));
    security.createUser(new JSONObject().put("name", USER).put("password", security.encodePassword(PASSWORD))
        .put("databases", new JSONObject().put(getDatabaseName(), new JSONArray().put(GROUP))));

    final Properties properties = new Properties();
    properties.setProperty("user", USER);
    properties.setProperty("password", PASSWORD);
    properties.setProperty("sslmode", "disable");
    properties.setProperty("preferQueryMode", queryMode);
    properties.setProperty("options", "-c arcadedb.language=postgresql");

    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
        final Statement statement = connection.createStatement()) {
      // the connection works, and the user is the restricted one
      try (final ResultSet rows = statement.executeQuery("SELECT count(*) FROM parent")) {
        assertThat(rows.next()).isTrue();
      }
      final SQLException unreadable = catchThrowableOfType(SQLException.class,
          () -> statement.executeQuery("SELECT * FROM secret").close());
      assertThat(unreadable.getSQLState()).isEqualTo("42501");

      final SoftAssertions softly = new SoftAssertions();
      for (final String change : List.of( //
          "CREATE TABLE child (a int)", //
          "CREATE TABLE secret (a int)", //
          "CREATE TABLE IF NOT EXISTS secret (a int)", //
          "CREATE TABLE child (a int REFERENCES nothing)", //
          "CREATE TABLE child (a int REFERENCES secret (nothing))", //
          "CREATE INDEX ON parent (v)", //
          "CREATE INDEX IF NOT EXISTS secret_plain_idx ON parent (v)", //
          "CREATE INDEX ON secret (nothing)", //
          "ALTER TABLE parent ADD COLUMN w int", //
          "ALTER TABLE IF EXISTS nothing DROP COLUMN v", //
          "ALTER TABLE secret DROP COLUMN nothing", //
          "DROP TABLE secret", //
          "DROP TABLE IF EXISTS nothing", //
          "DROP INDEX secret_plain_idx", //
          "DROP INDEX IF EXISTS nothing")) {
        final SQLException refusal = catchThrowableOfType(SQLException.class, () -> statement.execute(change));
        // one string, so that a failure shows what the user was answered, also when the statement was not refused
        softly.assertThat(refusal == null ? "not refused" : refusal.getSQLState() + " " + refusal.getMessage()).as(change)
            .startsWith("42501 ").contains("not allowed to update schema");
      }
      softly.assertAll();
    }

    assertThat(database.getSchema().existsType("child")).isFalse();
    assertThat(database.getSchema().getType("parent").getPropertyNames()).containsExactlyInAnyOrder("id", "v");
  }
}
