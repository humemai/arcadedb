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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Savepoints over the PostgreSQL protocol (fork issue #968), with pgjdbc in the simple and the extended protocol. */
class PostgresSavepointIT extends PostgresWireProtocolTestBase {
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aSavepointOfTheDriverTakesBackWhatFollowsIt(final String mode) throws Exception {
    try (final Connection connection = open(mode, ""); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE a_" + mode + " (id int PRIMARY KEY)");
      connection.setAutoCommit(false);
      statement.execute("INSERT INTO a_" + mode + " VALUES (1)");
      final Savepoint savepoint = connection.setSavepoint();
      statement.execute("INSERT INTO a_" + mode + " VALUES (2)");
      assertSqlState("23505", () -> statement.execute("INSERT INTO a_" + mode + " VALUES (1)"));
      assertSqlState("25P02", () -> statement.execute("SELECT 1"));
      connection.rollback(savepoint);
      statement.execute("INSERT INTO a_" + mode + " VALUES (3)");
      final Savepoint named = connection.setSavepoint("Named one");
      statement.execute("INSERT INTO a_" + mode + " VALUES (4)");
      connection.rollback(named);
      connection.releaseSavepoint(savepoint);
      assertSqlState("3B001", () -> statement.execute("ROLLBACK TO nothing"));
      connection.rollback();
      statement.execute("INSERT INTO a_" + mode + " VALUES (5)");
      connection.commit();
      assertThat(ids(statement, "a_" + mode)).containsExactly(5);
    }
  }

  /** What pgjdbc does with {@code autosave}: a savepoint in front of each statement, and back to it when the statement fails. */
  @ParameterizedTest
  @ValueSource(strings = { "always", "conservative" })
  void autosaveKeepsTheBlockAfterAFailedStatement(final String autosave) throws Exception {
    try (final Connection connection = open("extended", "&autosave=" + autosave);
        final Statement statement = connection.createStatement()) {
      final String table = "s_" + autosave;
      statement.execute("CREATE TABLE " + table + " (id int PRIMARY KEY)");
      connection.setAutoCommit(false);
      statement.execute("INSERT INTO " + table + " VALUES (1)");
      try (final PreparedStatement insert = connection.prepareStatement("INSERT INTO " + table + " VALUES (?)")) {
        for (int i = 0; i < 12; i++) {
          final int id = i % 3 == 0 ? 1 : 10 + i;
          insert.setInt(1, id);
          if (id == 1) {
            // conservative goes back only after a failure that a stale statement causes: the block stays failed for this one
            assertSqlState("23505", insert::execute);
            if ("conservative".equals(autosave))
              break;
          } else
            insert.execute();
        }
      }
      if ("always".equals(autosave)) {
        connection.commit();
        assertThat(ids(statement, table)).containsExactly(1, 11, 12, 14, 15, 17, 18, 20, 21);
      } else
        connection.rollback();
    }
  }

  @Test
  void theSettingsAndTheLocksSinceTheSavepointGoBack() throws Exception {
    try (final Connection connection = open("extended", ""); final Connection other = open("extended", "");
        final Statement statement = connection.createStatement(); final Statement outside = other.createStatement()) {
      statement.execute("CREATE TABLE l (id int PRIMARY KEY)");
      statement.execute("INSERT INTO l VALUES (1), (2)");
      connection.setAutoCommit(false);
      statement.execute("SET application_name = 'before'");
      statement.execute("SELECT pg_advisory_xact_lock(1)");
      statement.execute("SELECT id FROM l WHERE id = 1 FOR UPDATE");
      final Savepoint savepoint = connection.setSavepoint();
      statement.execute("SET application_name = 'after'");
      statement.execute("SELECT set_config('my.value', 'x', false)");
      statement.execute("SELECT pg_advisory_xact_lock(2)");
      statement.execute("SELECT id FROM l WHERE id = 2 FOR UPDATE");
      other.setAutoCommit(false);
      assertThat(value(outside, "SELECT pg_try_advisory_xact_lock(2)")).isEqualTo("f");
      // a failed statement keeps the locks: the block can still go on
      assertSqlState("23505", () -> statement.execute("INSERT INTO l VALUES (1)"));
      assertThat(value(outside, "SELECT pg_try_advisory_xact_lock(1)")).isEqualTo("f");
      connection.rollback(savepoint);
      assertThat(value(statement, "SHOW application_name")).isEqualTo("before");
      assertThat(value(statement, "SHOW my.value")).isEmpty();
      assertThat(value(outside, "SELECT pg_try_advisory_xact_lock(2)")).isEqualTo("t");
      assertThat(value(outside, "SELECT id FROM l WHERE id = 2 FOR UPDATE NOWAIT")).isEqualTo("2");
      assertThat(value(outside, "SELECT pg_try_advisory_xact_lock(1)")).isEqualTo("f");
      assertSqlState("55P03", () -> outside.execute("SELECT id FROM l WHERE id = 1 FOR UPDATE NOWAIT"));
      other.rollback();
      connection.commit();
      assertThat(value(statement, "SHOW application_name")).isEqualTo("before");
    }
  }

  @Test
  void aPortalAndACursorMadeAfterTheSavepointAreGone() throws Exception {
    try (final Connection connection = open("extended", ""); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE p (id int PRIMARY KEY)");
      statement.execute("INSERT INTO p VALUES (1), (2), (3), (4)");
      connection.setAutoCommit(false);
      try (final PreparedStatement older = connection.prepareStatement("SELECT id FROM p ORDER BY id");
          final PreparedStatement newer = connection.prepareStatement("SELECT id FROM p ORDER BY id")) {
        older.setFetchSize(1);
        newer.setFetchSize(1);
        final ResultSet before = older.executeQuery();
        assertThat(before.next()).isTrue();
        final Savepoint savepoint = connection.setSavepoint();
        final ResultSet after = newer.executeQuery();
        assertThat(after.next()).isTrue();
        statement.execute("DECLARE c CURSOR FOR SELECT id FROM p");
        connection.rollback(savepoint);
        assertThat(before.next()).isTrue();
        assertSqlState("34000", after::next);
        connection.rollback(savepoint);
        assertSqlState("34000", () -> statement.execute("FETCH 1 FROM c"));
        connection.rollback();
      }
    }
  }

  /** A test fixture of a framework: tables made and filled under a savepoint, then taken back, and the block goes on. */
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void aSchemaChangeIsTakenBackAndTheBlockGoesOn(final String mode) throws Exception {
    try (final Connection connection = open(mode, ""); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE kept (id serial PRIMARY KEY, v int)");
      statement.execute("INSERT INTO kept (v) VALUES (1)");
      connection.setAutoCommit(false);
      for (int round = 0; round < 3; round++) {
        final Savepoint savepoint = connection.setSavepoint();
        statement.execute("CREATE TABLE made (id serial PRIMARY KEY, kept_id int REFERENCES kept)");
        statement.execute("CREATE INDEX made_kept ON made (kept_id)");
        statement.execute("INSERT INTO made (kept_id) VALUES (1)");
        statement.execute("DROP TABLE made");
        statement.execute("ALTER TABLE kept ADD COLUMN w int DEFAULT 2");
        assertThat(value(statement, "SELECT w FROM kept")).isEqualTo("2");
        connection.rollback(savepoint);
        assertThat(value(statement, "SELECT count(*) FROM information_schema.tables WHERE table_name = 'made'")).isEqualTo("0");
        assertThat(value(statement,
            "SELECT count(*) FROM information_schema.columns WHERE table_name = 'kept'")).isEqualTo("2");
      }
      final Savepoint savepoint = connection.setSavepoint();
      statement.execute("DROP TABLE kept");
      connection.rollback(savepoint);
      statement.execute("INSERT INTO kept (v) VALUES (2)");
      connection.commit();
      assertThat(value(statement, "SELECT count(*) FROM kept")).isEqualTo("2");
    }
  }

  @Test
  void anAlteredTableWithPendingRowsKeepsTheBlockFailed() throws Exception {
    try (final Connection connection = open("extended", ""); final Statement statement = connection.createStatement()) {
      statement.execute("CREATE TABLE kept (id int PRIMARY KEY)");
      connection.setAutoCommit(false);
      statement.execute("INSERT INTO kept VALUES (1)");
      final Savepoint savepoint = connection.setSavepoint();
      statement.execute("ALTER TABLE kept ADD COLUMN w int");
      assertSqlState("0A000", () -> connection.rollback(savepoint));
      assertSqlState("25P02", () -> statement.execute("SELECT 1"));
      connection.rollback();
      assertThat(value(statement, "SELECT count(*) FROM kept")).isEqualTo("0");
    }
  }

  @Test
  void aSqlSessionHasSavepointsTooAndItsSchemaChangesStay() throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    try (final Connection connection = DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
        final Statement statement = connection.createStatement()) {
      statement.execute("CREATE DOCUMENT TYPE FromSql");
      connection.setAutoCommit(false);
      statement.execute("INSERT INTO FromSql SET id = 1");
      final Savepoint savepoint = connection.setSavepoint();
      statement.execute("INSERT INTO FromSql SET id = 2");
      connection.rollback(savepoint);
      connection.commit();
      assertThat(value(statement, "SELECT count(*) FROM FromSql")).isEqualTo("1");
      final Savepoint beforeSchema = connection.setSavepoint();
      statement.execute("CREATE DOCUMENT TYPE FromSqlLater");
      assertSqlState("0A000", () -> connection.rollback(beforeSchema));
      connection.rollback();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void theIsolationLevelDoesNotForgetTheSavepoints(final String mode) throws Exception {
    try (final Connection connection = open(mode, ""); final Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      final Savepoint savepoint = connection.setSavepoint();
      assertSqlState("25001", () -> statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"));
      connection.rollback(savepoint);
      connection.rollback();
    }
  }

  @Test
  void aLanguageMarkerAndALongNameAreRead() throws Exception {
    try (final Connection connection = open("simple", ""); final Statement statement = connection.createStatement()) {
      final String name = "\"" + "n".repeat(100_000) + "\"";
      connection.setAutoCommit(false);
      statement.execute("SAVEPOINT " + name);
      assertSqlState("42601", () -> statement.execute("SELEC 1"));
      statement.execute("{postgresql}ROLLBACK TO " + name);
      statement.execute("{postgresql}SAVEPOINT a");
      assertSqlState("42601", () -> statement.execute("SELEC 1"));
      statement.execute("{postgresql}ROLLBACK TO a");
      connection.rollback();
    }
  }

  /** 1,000 rollbacks of random blocks, the rows compared with a model after each. */
  @ParameterizedTest
  @ValueSource(strings = { "simple", "extended" })
  void randomBlocksAgreeWithAModel(final String mode) throws Exception {
    final Random random = new Random("simple".equals(mode) ? 968 : 969);
    try (final Connection connection = open(mode, ""); final Statement statement = connection.createStatement()) {
      final String table = "r_" + mode;
      statement.execute("CREATE TABLE " + table + " (id int PRIMARY KEY, v int UNIQUE)");
      final TreeMap<Integer, Integer> committed = new TreeMap<>();
      connection.setAutoCommit(false);
      int rollbacks = 0;
      while (rollbacks < 500) {
        TreeMap<Integer, Integer> rows = new TreeMap<>(committed);
        final List<String> names = new ArrayList<>();
        final List<TreeMap<Integer, Integer>> states = new ArrayList<>();
        boolean failed = false;
        for (int step = 0; step < 40; step++) {
          final int choice = random.nextInt(12);
          if (choice < 5 && !failed) {
            final int id = random.nextInt(30), v = random.nextInt(60);
            final String sql = choice < 2 ? "INSERT INTO " + table + " VALUES (" + id + ", " + v + ")"
                : choice < 4 ? "UPDATE " + table + " SET v = " + v + " WHERE id = " + id
                : "DELETE FROM " + table + " WHERE id = " + id;
            final boolean duplicate = choice < 2 ? rows.containsKey(id) || rows.containsValue(v)
                : choice < 4 && rows.containsKey(id) && rows.containsValue(v) && rows.get(id) != v;
            if (duplicate) {
              assertSqlState("23505", () -> statement.execute(sql));
              failed = true;
            } else {
              statement.execute(sql);
              if (choice < 2 || choice < 4 && rows.containsKey(id))
                rows.put(id, v);
              else if (choice == 4)
                rows.remove(id);
            }
          } else if (choice < 7 && !failed) {
            final String name = "s" + random.nextInt(4);
            statement.execute("SAVEPOINT " + name);
            names.add(name);
            states.add(new TreeMap<>(rows));
          } else if (choice == 7 && !failed && !names.isEmpty()) {
            final String name = names.get(random.nextInt(names.size()));
            statement.execute("RELEASE " + name);
            for (int i = names.lastIndexOf(name); names.size() > i; ) {
              names.removeLast();
              states.removeLast();
            }
          } else if (choice >= 8 && !names.isEmpty()) {
            final String name = names.get(random.nextInt(names.size()));
            statement.execute("ROLLBACK TO " + name);
            rollbacks++;
            failed = false;
            final int i = names.lastIndexOf(name);
            rows = new TreeMap<>(states.get(i));
            while (names.size() > i + 1) {
              names.removeLast();
              states.removeLast();
            }
            assertThat(rows(statement, table)).isEqualTo(rows);
          }
        }
        if (failed || random.nextInt(4) == 0)
          connection.rollback();
        else {
          connection.commit();
          committed.clear();
          committed.putAll(rows);
        }
        assertThat(rows(statement, table)).isEqualTo(committed);
        connection.rollback();
      }
    }
  }

  private static TreeMap<Integer, Integer> rows(final Statement statement, final String table) throws SQLException {
    final TreeMap<Integer, Integer> rows = new TreeMap<>();
    try (final ResultSet result = statement.executeQuery("SELECT id, v FROM " + table)) {
      while (result.next())
        rows.put(result.getInt(1), result.getInt(2));
    }
    return rows;
  }

  private static List<Integer> ids(final Statement statement, final String table) throws SQLException {
    final List<Integer> ids = new ArrayList<>();
    try (final ResultSet result = statement.executeQuery("SELECT id FROM " + table + " ORDER BY id")) {
      while (result.next())
        ids.add(result.getInt(1));
    }
    return ids;
  }

  private static String value(final Statement statement, final String query) throws SQLException {
    try (final ResultSet result = statement.executeQuery(query)) {
      assertThat(result.next()).isTrue();
      return result.getString(1);
    }
  }

  private interface Call {
    void run() throws Exception;
  }

  private static void assertSqlState(final String sqlState, final Call call) {
    assertThatThrownBy(call::run).isInstanceOfSatisfying(PSQLException.class,
        e -> assertThat(e.getSQLState()).isEqualTo(sqlState));
  }

  private Connection open(final String mode, final String urlParameters) throws Exception {
    Class.forName("org.postgresql.Driver");
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    if ("simple".equals(mode))
      properties.setProperty("preferQueryMode", "simple");
    return DriverManager.getConnection(getServerPostgresJdbcUrl() + (urlParameters.isEmpty() ? "" : "?" + urlParameters.substring(1)),
        properties);
  }
}
