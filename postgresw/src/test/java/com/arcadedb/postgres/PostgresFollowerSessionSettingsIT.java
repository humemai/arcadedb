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

import com.arcadedb.ContextConfiguration;
import com.arcadedb.GlobalConfiguration;
import com.arcadedb.server.ha.raft.BaseRaftHATest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** A write that a follower forwards to the leader runs under the settings of the session that sent it. */
class PostgresFollowerSessionSettingsIT extends BaseRaftHATest {
  private final int[] postgresPorts = allocateFixturePorts(3);

  @Override
  protected void onServerConfiguration(final ContextConfiguration config) {
    super.onServerConfiguration(config);
    final int index = serverIndexOf(config);
    config.setValue(GlobalConfiguration.SERVER_PLUGINS.getKey(), "Postgres:com.arcadedb.postgres.PostgresProtocolPlugin");
    config.setValue(GlobalConfiguration.POSTGRES_PORT.getKey(), String.valueOf(postgresPorts[index]));
    config.setValue(GlobalConfiguration.POSTGRES_LANGUAGES.getKey(), "cypher,postgresql");
  }

  @Override
  protected int getServerCount() {
    return 3;
  }

  /** A time without a zone is one of the zone of the session, in every statement that a follower forwards. */
  @Test
  @Timeout(300)
  void theTimeZoneOfTheSessionReachesTheLeader() throws Exception {
    final int leader = findLeaderIndex();
    final int follower = leader == 0 ? 1 : 0;
    getServerDatabase(leader, getDatabaseName()).command("postgresql",
        "CREATE TABLE zoned (id int, z timestamptz, s text)");
    waitForAllServers();
    final List<String> stored = new ArrayList<>();
    final List<String> returned = new ArrayList<>();
    int id = 0;
    for (final String queryMode : List.of("extended", "simple"))
      for (final int server : new int[] { leader, follower }) {
        try (final Connection connection = connect(server, queryMode); final Statement statement = connection.createStatement()) {
          statement.execute("SET TimeZone = 'America/New_York'");
          // without and with rows: the two forms of a forward
          statement.executeUpdate("INSERT INTO zoned (id, z) VALUES (" + (++id) + ", '2026-03-01 10:00')");
          try (final ResultSet result = statement.executeQuery("INSERT INTO zoned (id, z, s) VALUES (" + (++id)
              + ", '2026-07-01 10:00', '2026-07-01 10:00'::timestamptz::text) RETURNING z, s")) {
            result.next();
            returned.add(result.getString(1) + "|" + result.getString(2));
          }
        }
        waitForAllServers();
      }
    try (final Connection connection = connect(leader, "extended"); final Statement statement = connection.createStatement()) {
      statement.execute("SET TimeZone = 'UTC'");
      try (final ResultSet result = statement.executeQuery("SELECT z::text FROM zoned ORDER BY id")) {
        while (result.next())
          stored.add(result.getString(1));
      }
    }
    assertThat(stored).hasSize(8).containsOnly("2026-03-01 15:00:00+00", "2026-07-01 14:00:00+00");
    assertThat(returned).containsOnly("2026-07-01 10:00:00-04|2026-07-01 10:00:00-04");
  }

  /** The search_path and a setting of the application are those of the session, and the next statement of another one has its own. */
  @Test
  @Timeout(300)
  void theSearchPathAndOtherSettingsReachTheLeader() throws Exception {
    final int leader = findLeaderIndex();
    final int follower = leader == 0 ? 1 : 0;
    getServerDatabase(leader, getDatabaseName()).command("postgresql", "CREATE TABLE named (s text)");
    waitForAllServers();
    for (final String queryMode : List.of("simple", "extended")) {
      final List<List<String>> answers = new ArrayList<>();
      for (final int server : new int[] { leader, follower }) {
        final List<String> answer = new ArrayList<>();
        try (final Connection connection = connect(server, queryMode); final Statement statement = connection.createStatement()) {
          statement.execute("SET app.tenant = 'blue'");
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('app.tenant'))"));
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('app.other', true))"));
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('app.other'))"));
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('arcadedb.language'))"));
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('is_superuser'))"));
          statement.execute("SET DateStyle = 'ISO, DMY'");
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('DateStyle'))"));
          answer.add(outcome(statement, "INSERT INTO named VALUES (current_setting('session_authorization') || ' ' || current_user)"));
          answer.add(outcome(statement, "INSERT INTO named VALUES (coalesce(inet_server_addr()::text, 'none'))"));
          statement.execute("SET search_path TO ''");
          answer.add(outcome(statement, "INSERT INTO named VALUES ('unqualified')"));
          answer.add(outcome(statement, "INSERT INTO public.named VALUES (coalesce(current_schema(), 'none'))"));
          answer.add(outcome(statement, "INSERT INTO public.named VALUES (coalesce(to_regclass('named')::text, 'no table'))"));
          answer.add(outcome(statement, "INSERT INTO public.named VALUES (nextval('unnamed')::text)"));
        }
        // another session has none of these settings
        try (final Connection connection = connect(server, queryMode); final Statement statement = connection.createStatement()) {
          answer.add(outcome(statement, "INSERT INTO named VALUES (coalesce(current_setting('app.tenant', true), current_schema()))"));
        }
        waitForAllServers();
        answers.add(answer);
      }
      assertThat(answers.get(1)).as(queryMode).isEqualTo(answers.get(0));
    }
  }

  /** The number of rows with the values that are now in the table, or the SQLSTATE of the refusal. */
  private String outcome(final Statement statement, final String sql) throws SQLException {
    try {
      try (final ResultSet result = statement.executeQuery(sql + " RETURNING s")) {
        return result.next() ? String.valueOf(result.getString(1)) : "no row";
      }
    } catch (final SQLException refused) {
      return refused.getSQLState();
    }
  }

  private Connection connect(final int serverIndex, final String queryMode) throws SQLException {
    final Properties props = new Properties();
    props.setProperty("user", "root");
    props.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    props.setProperty("sslmode", "disable");
    props.setProperty("preferQueryMode", queryMode);
    props.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection("jdbc:postgresql://localhost:" + postgresPorts[serverIndex] + "/" + getDatabaseName(), props);
  }
}
