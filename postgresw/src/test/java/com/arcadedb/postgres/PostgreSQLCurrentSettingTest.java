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

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;

import java.sql.Connection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code current_setting} inside a statement of the language, against PostgreSQL 18 (fork issue #247): the agent measure's
 * {@code C31} and {@code K269}, a setting that the session changes, and a name that no setting has. The value is the one that
 * {@code SHOW} answers on the same connection.
 */
class PostgreSQLCurrentSettingTest extends PostgreSQLSideBySideTestBase {
  private static final List<String> SETUP = List.of("CREATE TABLE t (id int PRIMARY KEY, owner text)",
      "INSERT INTO t VALUES (1, 'u1'), (2, 'u2')", "SET app.user_id = 'u1'", "SET TimeZone = 'Europe/Amsterdam'");

  private static final List<String> QUERIES = List.of(
      "SELECT current_setting('server_version_num')::int >= 120000 AS modern",
      "SELECT current_setting('app.user_id', true) AS value",
      "SELECT current_setting('app.user_id')",
      "SELECT current_setting('app.nothing', true) IS NULL AS missing",
      "SELECT current_setting('TimeZone') AS zone, current_setting('timezone') AS same_zone",
      "SELECT id FROM t WHERE owner = current_setting('app.user_id') ORDER BY id",
      "SELECT count(*) AS n, current_setting('app.user_id', false) AS who FROM t WHERE owner = current_setting('app.user_id', true)");

  @Test
  void currentSettingAnswersAsPostgreSQL() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        for (final String statement : SETUP)
          both(postgres, arcade, statement);
        for (final String query : QUERIES)
          same(postgres, arcade, query);
        sameError(postgres, arcade, "SELECT current_setting('app.nothing')", "42704");
        // the value is read when the statement runs: a later SET changes it
        both(postgres, arcade, "SET app.user_id = 'u2'");
        same(postgres, arcade, "SELECT current_setting('app.user_id', true) AS value");
        same(postgres, arcade, "SELECT id FROM t WHERE owner = current_setting('app.user_id') ORDER BY id");
        // the server version is the one SHOW answers, 12.0 by design (K270 is a kept difference)
        compare("server_version_num", answer(arcade, "SHOW server_version_num", false),
            answer(arcade, "SELECT current_setting('server_version_num') AS server_version_num", false));
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }

  /** {@code set_config} sets the setting as {@code SET} does (fork issue #547): the session, the open transaction, and a rollback. */
  @Test
  void setConfigIsKeptAsPostgreSQLKeepsIt() throws Exception {
    try (final GenericContainer<?> server = startPostgres()) {
      try (final Connection postgres = postgres(server, ""); final Connection arcade = arcade("")) {
        same(postgres, arcade, "SELECT set_config('app.user_id', 'u1', false) AS value");
        same(postgres, arcade, "SELECT current_setting('app.user_id', true) AS value");
        same(postgres, arcade, "SELECT current_setting('app.user_id') AS value");
        same(postgres, arcade, "SHOW app.user_id");
        // a later call replaces it, and a SET reads back through set_config's own reader
        same(postgres, arcade, "SELECT set_config('app.user_id', 'u2', false) AS value");
        same(postgres, arcade, "SELECT current_setting('app.user_id') AS value");
        both(postgres, arcade, "SET app.other = 'x'");
        same(postgres, arcade, "SELECT set_config('app.other', 'y', false) AS value, current_setting('app.other') AS read_in_the_same_statement");
        same(postgres, arcade, "SELECT current_setting('app.other') AS value");
        // a setting that no one has set
        same(postgres, arcade, "SELECT current_setting('app.never', true) IS NULL AS missing");
        sameError(postgres, arcade, "SELECT current_setting('app.never')", "42704");
        // is_local: the open transaction only
        postgres.setAutoCommit(false);
        arcade.setAutoCommit(false);
        same(postgres, arcade, "SELECT set_config('app.local_one', 'l1', true) AS value");
        same(postgres, arcade, "SELECT current_setting('app.local_one') AS value");
        postgres.commit();
        arcade.commit();
        same(postgres, arcade, "SELECT current_setting('app.local_one', true) AS value");
        // a session set inside a rolled back transaction is undone
        same(postgres, arcade, "SELECT set_config('app.user_id', 'rolled', false) AS value");
        postgres.rollback();
        arcade.rollback();
        same(postgres, arcade, "SELECT current_setting('app.user_id') AS value");
        postgres.setAutoCommit(true);
        arcade.setAutoCommit(true);
        // RESET: a custom setting that was set reads as the empty string afterwards, not as missing
        both(postgres, arcade, "RESET app.user_id");
        same(postgres, arcade, "SELECT current_setting('app.user_id', true) AS value");
      }
    }
    assertThat(failures).as(String.join("\n", failures)).isEmpty();
  }
}
