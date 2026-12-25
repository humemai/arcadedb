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

import com.arcadedb.GlobalConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Advisory locks of the {@code postgresql} language over the PostgreSQL protocol (fork issue #382): a lock table in the server,
 * session locks that end with the connection, transaction locks that end with the transaction, exclusive and shared locks, and
 * the {@code bigint} and the two {@code integer} keys. Every scenario runs with two sessions on PostgreSQL 18 and on this server,
 * and the outcome of each step must be the same: rows, {@code ok}, a SQLSTATE, or {@code waits} for a statement that the server
 * holds until the other session lets the lock go.
 */
class PostgreSQLAdvisoryLockTest extends PostgresWireProtocolTestBase {
  private static final String IMAGE    = System.getProperty("pgexamples.image", "pgvector/pgvector:pg18");
  private static final String PASSWORD = "advisory";

  private static GenericContainer<?> postgres;
  private static String              postgresUrl;

  private enum Kind {RUN, WAITS, AWAIT, CLOSE}

  /** One step of session {@code A} or {@code B}. {@code WAITS} sends a statement that must wait, {@code AWAIT} collects it. */
  private record Step(char session, String sql, Kind kind) {
  }

  private interface Opener {
    Connection open() throws SQLException;
  }

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  @Override
  protected void populateDatabase() {
  }

  @BeforeAll
  static void startPostgres() {
    boolean available;
    try {
      available = DockerClientFactory.instance().isDockerAvailable();
    } catch (final RuntimeException e) {
      available = false;
    }
    if (!available)
      return;
    postgres = new GenericContainer<>(IMAGE).withExposedPorts(5432)
        .withEnv(Map.of("POSTGRES_PASSWORD", PASSWORD, "POSTGRES_DB", "advisory", "POSTGRES_INITDB_ARGS", "--locale=C --encoding=UTF8"))
        .withCommand("postgres", "-c", "fsync=off")
        .withStartupTimeout(Duration.ofSeconds(180))
        .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));
    postgres.start();
    postgresUrl = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/advisory";
  }

  @AfterAll
  static void stopPostgres() {
    if (postgres != null)
      postgres.stop();
  }

  private static Step a(final String sql) {
    return new Step('A', sql, Kind.RUN);
  }

  private static Step b(final String sql) {
    return new Step('B', sql, Kind.RUN);
  }

  private static Step waits(final char session, final String sql) {
    return new Step(session, sql, Kind.WAITS);
  }

  private static Step await(final char session) {
    return new Step(session, null, Kind.AWAIT);
  }

  private static Step close(final char session) {
    return new Step(session, null, Kind.CLOSE);
  }

  @Test
  void theSecondSessionWaitsForASessionLock() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(42)"), b("SELECT pg_try_advisory_lock(42)"),
        waits('B', "SELECT pg_advisory_lock(42)"), a("SELECT pg_advisory_unlock(42)"), await('B'),
        a("SELECT pg_try_advisory_lock(42)"), b("SELECT pg_advisory_unlock(42)"), b("SELECT pg_advisory_unlock(42)"),
        a("SELECT pg_try_advisory_lock(42)")));
  }

  @Test
  void aTransactionLockEndsWithTheTransaction() throws Exception {
    same("extended", List.of(a("BEGIN"), a("SELECT pg_advisory_xact_lock(7)"), b("SELECT pg_try_advisory_xact_lock(7)"),
        waits('B', "SELECT pg_advisory_xact_lock(7)"), a("SELECT pg_try_advisory_xact_lock(7)"), a("COMMIT"), await('B'),
        a("SELECT pg_try_advisory_lock(7)"), b("SELECT pg_try_advisory_lock(7)"), a("BEGIN"),
        a("SELECT pg_advisory_xact_lock(8)"), a("ROLLBACK"), b("SELECT pg_try_advisory_lock(8)")));
  }

  @Test
  void aTransactionLockOutsideABlockEndsWithItsStatement() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_xact_lock(9)"), b("SELECT pg_try_advisory_lock(9)"),
        a("SELECT pg_try_advisory_xact_lock(9)"), b("SELECT pg_advisory_unlock(9)"), a("SELECT pg_try_advisory_xact_lock(9)")));
  }

  @Test
  void sharedLocksShareAndExclusiveOnesWait() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock_shared(5)"), b("SELECT pg_try_advisory_lock_shared(5)"),
        b("SELECT pg_try_advisory_lock(5)"), waits('B', "SELECT pg_advisory_lock(5)"), a("SELECT pg_advisory_unlock_shared(5)"),
        await('B'), a("SELECT pg_try_advisory_lock_shared(5)"), b("SELECT pg_advisory_unlock_all()"),
        a("SELECT pg_try_advisory_lock(5)"), a("SELECT pg_advisory_unlock(5)"), a("SELECT pg_advisory_unlock_shared(5)"),
        b("SELECT pg_try_advisory_xact_lock_shared(5)"), b("SELECT pg_try_advisory_xact_lock(5)")));
  }

  @Test
  void aSessionTakesItsOwnLockAgainAndReleasesItAsOftenAsItTookIt() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(11)"), a("SELECT pg_advisory_lock(11)"),
        a("SELECT pg_try_advisory_lock(11)"), a("SELECT pg_advisory_unlock(11)"), a("SELECT pg_advisory_unlock(11)"),
        b("SELECT pg_try_advisory_lock(11)"), a("SELECT pg_advisory_unlock(11)"), a("SELECT pg_advisory_unlock(11)"),
        b("SELECT pg_try_advisory_lock(11)")));
  }

  @Test
  void twoIntegerKeysAreADifferentLockThanTheBigintKey() throws Exception {
    // 4294967298 is 1 * 2^32 + 2: the same bits as the key (1, 2), and still another lock
    same("extended", List.of(a("SELECT pg_advisory_lock(1, 2)"), b("SELECT pg_try_advisory_lock(1, 2)"),
        b("SELECT pg_try_advisory_lock(4294967298)"), b("SELECT pg_try_advisory_lock(2, 1)"),
        a("SELECT pg_try_advisory_lock_shared(-1, -2147483647)"), b("SELECT pg_try_advisory_lock(-1, -2147483647)"),
        a("SELECT pg_advisory_unlock(1, 2)"), b("SELECT pg_try_advisory_lock(1, 2)"),
        b("SELECT pg_try_advisory_lock(-9223372036854775807)")));
  }

  @Test
  void theLocksOfASessionEndWithItsConnection() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(13)"), a("BEGIN"), a("SELECT pg_advisory_xact_lock(14)"),
        waits('B', "SELECT pg_advisory_lock(13)"), close('A'), await('B'), b("SELECT pg_try_advisory_lock(14)")));
  }

  @Test
  void unlockAllKeepsTheTransactionLocks() throws Exception {
    same("extended", List.of(a("BEGIN"), a("SELECT pg_advisory_xact_lock(15)"), a("SELECT pg_advisory_lock(16)"),
        a("SELECT pg_advisory_unlock_all()"), b("SELECT pg_try_advisory_lock(16)"), b("SELECT pg_try_advisory_lock(15)"),
        a("COMMIT"), b("SELECT pg_try_advisory_lock(15)")));
  }

  @Test
  void aWaitThatClosesACycleIsADeadlock() throws Exception {
    // B's wait closes the cycle: its check after deadlock_timeout (1 s) finds it, A's check ran before B waited
    same("extended", List.of(a("SELECT pg_advisory_lock(21)"), b("SELECT pg_advisory_lock(22)"),
        waits('A', "SELECT pg_advisory_lock(22)"), b("SELECT pg_advisory_lock(21)"), b("SELECT pg_advisory_unlock(22)"),
        await('A'), b("SELECT pg_try_advisory_lock(21)"), a("SELECT pg_advisory_unlock_all()"),
        b("SELECT pg_try_advisory_lock(21)")));
  }

  /**
   * A write that meets a write conflict (fork issue #422). B reads both rows and waits for its lock of the second one while A
   * changes that row, so the server runs B's statement again; PostgreSQL runs it once and checks the changed row again. The lock
   * of the first row is taken once on PostgreSQL, so one unlock releases it.
   */
  @Test
  void aStatementRunAgainAfterAWriteConflictTakesEachLockOnce() throws Exception {
    same("extended", List.of(a("DROP TABLE IF EXISTS acc_retry"), a("CREATE TABLE acc_retry (id integer PRIMARY KEY, v integer)"),
        a("INSERT INTO acc_retry VALUES (31, 0), (32, 0)"), a("SELECT pg_advisory_lock(32)"),
        waits('B', "UPDATE acc_retry SET v = v + 10 WHERE pg_advisory_lock_shared(id) IS NOT NULL"),
        a("UPDATE acc_retry SET v = v + 1 WHERE id = 32"), a("SELECT pg_advisory_unlock(32)"), await('B'),
        b("SELECT pg_advisory_unlock_shared(31)"), a("SELECT pg_try_advisory_lock(31)"),
        a("SELECT id, v FROM acc_retry ORDER BY id")));
  }

  /** In a block it is not the server that runs the statement again, but the statement that finds its rows again (fork issue #854). */
  @Test
  void aStatementThatFindsItsRowsAgainTakesEachLockOnce() throws Exception {
    for (final String statement : List.of("UPDATE acc_again SET v = v + 10 WHERE pg_advisory_lock_shared(id) IS NOT NULL",
        "SELECT id, v FROM acc_again WHERE pg_advisory_lock_shared(id) IS NOT NULL ORDER BY id FOR UPDATE"))
      same("extended", List.of(a("DROP TABLE IF EXISTS acc_again"), a("CREATE TABLE acc_again (id integer PRIMARY KEY, v integer)"),
          a("INSERT INTO acc_again VALUES (51, 0), (52, 0)"), a("SELECT pg_advisory_lock(52)"), b("BEGIN"), waits('B', statement),
          a("UPDATE acc_again SET v = v + 1 WHERE id = 52"), a("SELECT pg_advisory_unlock(52)"), await('B'), b("COMMIT"),
          b("SELECT pg_advisory_unlock_shared(51)"), a("SELECT pg_try_advisory_lock(51)"), a("SELECT pg_advisory_unlock_all()"),
          a("SELECT id, v FROM acc_again ORDER BY id")));
  }

  /** {@code lock_timeout} and {@code statement_timeout} end a wait for a lock with PostgreSQL's codes (fork issue #422). */
  @Test
  void aTimeoutEndsALockWait() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(41)"), b("SET lock_timeout = '200ms'"),
        b("SELECT pg_advisory_lock(41)"), b("SELECT pg_try_advisory_lock(41)"), b("SET lock_timeout = 0"),
        b("SET statement_timeout = '200ms'"), b("SELECT pg_advisory_lock_shared(41)"), b("SET statement_timeout = 0"),
        b("SET lock_timeout = '100ms'"), b("SET statement_timeout = '5s'"), b("SELECT pg_advisory_lock(41, 1)"),
        b("SELECT pg_advisory_lock(41)"), b("SET lock_timeout = '5s'"), b("SET statement_timeout = '100ms'"),
        b("SELECT pg_advisory_lock(41)"), b("RESET ALL"), b("BEGIN"), b("SET LOCAL lock_timeout = '200ms'"),
        b("SELECT pg_advisory_xact_lock(41)"), b("SELECT 1"), b("ROLLBACK"), a("SELECT pg_advisory_unlock(41)"),
        b("SELECT pg_try_advisory_lock(41)"), a("SELECT pg_try_advisory_lock(41)")));
  }

  /** An invalid {@code lock_timeout} is refused at SET, and leaves no waiter behind (fork issue #648). */
  @Test
  void anInvalidLockTimeoutIsRefusedAndLeavesNoWaiter() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(43)"), b("SET lock_timeout = 'invalid'"),
        b("SET lock_timeout = '200ms'"), b("SELECT pg_advisory_lock(43)"),
        a("SELECT pg_advisory_unlock(43)"), b("SELECT pg_advisory_lock(43)"), a("SELECT pg_try_advisory_lock(43)")));
  }

  /** The error lets the transaction locks go, not the {@code ROLLBACK} that follows it, and keeps the session locks (fork issue #871). */
  @Test
  void aFailedBlockLetsItsTransactionLocksGo() throws Exception {
    for (final String mode : List.of("simple", "extended"))
      same(mode, List.of(a("BEGIN"), a("SELECT pg_advisory_xact_lock(46)"), a("SELECT pg_advisory_lock(47)"),
          waits('B', "SELECT pg_advisory_lock(46)"), a("SELECT 1 / 0"), await('B'), b("SELECT pg_try_advisory_lock(47)"),
          a("SELECT 1"), a("ROLLBACK"), b("SELECT pg_try_advisory_lock(47)"), a("SELECT pg_try_advisory_lock(46)"),
          a("SELECT pg_advisory_unlock(47)"), b("SELECT pg_try_advisory_lock(47)")));
  }

  /** Sessions that wait for a lock leave the slots of the server to the one that holds it (fork issue #871). */
  @Test
  void theHolderRunsWhileMoreSessionsWaitThanThereAreSlots() throws Exception {
    final Object slots = GlobalConfiguration.QUERY_MAX_CONCURRENT.getValue();
    final Object patience = GlobalConfiguration.QUERY_QUEUE_TIMEOUT.getValue();
    final ExecutorService threads = Executors.newFixedThreadPool(3);
    final List<Connection> waiting = new ArrayList<>();
    try (final Connection holder = arcade("extended")) {
      assertThat(outcome(holder, "SELECT pg_advisory_lock(48)")).isNotEqualTo("40P01");
      GlobalConfiguration.QUERY_MAX_CONCURRENT.setValue(2);
      GlobalConfiguration.QUERY_QUEUE_TIMEOUT.setValue(2000L);
      final List<Future<String>> answers = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        final Connection connection = arcade("extended");
        waiting.add(connection);
        answers.add(threads.submit(() -> outcome(connection, "SELECT pg_advisory_lock_shared(48)")));
      }
      Thread.sleep(1500);
      assertThat(outcome(holder, "SELECT 1")).isEqualTo("[[1]]");
      assertThat(outcome(holder, "SELECT pg_advisory_unlock(48)")).isEqualTo("[[t]]");
      for (final Future<String> answer : answers)
        assertThat(answer.get(60, TimeUnit.SECONDS)).isEqualTo("[[]]");
    } finally {
      GlobalConfiguration.QUERY_MAX_CONCURRENT.setValue(slots);
      GlobalConfiguration.QUERY_QUEUE_TIMEOUT.setValue(patience);
      for (final Connection connection : waiting)
        connection.close();
      threads.shutdownNow();
    }
  }

  /** {@code DISCARD ALL} releases the session's advisory locks, as {@code pg_advisory_unlock_all()} (fork issue #649). */
  @Test
  void discardAllReleasesTheSessionLocks() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(44)"), a("SELECT pg_advisory_lock_shared(45)"),
        waits('B', "SELECT pg_advisory_lock(44)"), a("DISCARD ALL"), await('B'), b("SELECT pg_try_advisory_lock(45)"),
        a("SELECT pg_try_advisory_lock(44)")));
  }

  /** The functions without a value answer a column of the type {@code void}, as on PostgreSQL (fork issue #422). */
  @Test
  void theVoidFunctionsAnswerAVoidColumn() throws Exception {
    assumeTrue(postgres != null, "Docker is needed to run PostgreSQL 18");
    final List<String> statements = List.of("SELECT pg_advisory_lock(61)", "SELECT pg_advisory_lock_shared(61, 62)",
        "SELECT pg_advisory_xact_lock(63)", "SELECT pg_advisory_xact_lock_shared(63, 64)", "SELECT pg_advisory_unlock_all()",
        "SELECT pg_advisory_lock(65)::text AS t, pg_advisory_lock(66) IS NULL AS n");
    for (final String mode : List.of("simple", "extended"))
      try (final Connection pg = postgres(mode); final Connection arcade = arcade(mode)) {
        for (final String statement : statements)
          assertThat(columns(arcade, statement)).as(mode + " " + statement).isEqualTo(columns(pg, statement));
      }
  }

  /** {@code pg_advisory_unlock} of a lock the session does not hold warns as PostgreSQL does (fork issue #422). */
  @Test
  void anUnlockOfALockNotHeldWarns() throws Exception {
    assumeTrue(postgres != null, "Docker is needed to run PostgreSQL 18");
    final List<String> statements = List.of("SELECT pg_advisory_unlock(71)", "SELECT pg_advisory_unlock_shared(71)",
        "SELECT pg_advisory_unlock(71, 72)", "SELECT pg_advisory_lock(73)", "SELECT pg_advisory_unlock(73), pg_advisory_unlock(73)",
        "SELECT pg_advisory_lock_shared(74)", "SELECT pg_advisory_unlock(74), pg_advisory_unlock_shared(74)",
        "SELECT pg_advisory_unlock(NULL)");
    for (final String mode : List.of("simple", "extended"))
      try (final Connection pg = postgres(mode); final Connection arcade = arcade(mode)) {
        for (final String statement : statements)
          assertThat(warned(arcade, statement)).as(mode + " " + statement).isEqualTo(warned(pg, statement));
      }
  }

  @Test
  void nullAndTheWrongTypesAnswerAsOnPostgreSql() throws Exception {
    same("extended", List.of(a("SELECT pg_advisory_lock(NULL)"), a("SELECT pg_try_advisory_lock(NULL, 1)"),
        a("SELECT pg_advisory_lock('x')"), a("SELECT pg_advisory_lock(1.5)"), a("SELECT pg_advisory_lock(1::bigint, 2)"),
        a("SELECT pg_advisory_lock(4294967296, 1)"), a("SELECT pg_try_advisory_lock('17')"),
        b("SELECT pg_try_advisory_lock(17)"), a("SELECT pg_advisory_unlock(17)")));
  }

  /** The first statement of the LangChain PostgreSQL vector store, sent as one simple query with the statement after it. */
  @Test
  void theLangChainVectorStoreSetupRuns() throws Exception {
    same("simple", List.of(a("SELECT pg_advisory_xact_lock(1573678846307946496);CREATE EXTENSION IF NOT EXISTS vector;"),
        b("SELECT pg_try_advisory_lock(1573678846307946496)")));
  }

  /** What a client that binds by the described types (asyncpg) needs: the types of the parameters of each form. */
  @Test
  void theParametersAreDescribedAsOnPostgreSql() throws Exception {
    assumeTrue(postgres != null, "Docker is needed to run PostgreSQL 18");
    final List<String> statements = List.of("SELECT pg_try_advisory_xact_lock(?)", "SELECT pg_advisory_lock(?, ?)",
        "SELECT pg_advisory_unlock_shared(?)");
    for (final String statement : statements)
      try (final Connection pg = postgres("extended"); final Connection arcade = arcade("extended")) {
        assertThat(described(arcade, statement)).as(statement).isEqualTo(described(pg, statement));
      }
    try (final Connection arcade = arcade("extended");
        final PreparedStatement lock = arcade.prepareStatement("SELECT pg_try_advisory_xact_lock(?)")) {
      lock.setLong(1, 1573678846307946496L);
      try (final java.sql.ResultSet rows = lock.executeQuery()) {
        assertThat(rows.next()).isTrue();
        assertThat(rows.getBoolean(1)).isTrue();
      }
    }
  }

  @Test
  void skipLockedStaysRefusedWithAWayOut() throws Exception {
    try (final Connection arcade = arcade("extended"); final Statement statement = arcade.createStatement()) {
      statement.execute("CREATE TABLE job (id integer PRIMARY KEY, state text)");
      assertThatThrownBy(() -> statement.executeQuery("SELECT id FROM job WHERE state = 'new' LIMIT 1 FOR UPDATE SKIP LOCKED"))
          .isInstanceOf(SQLException.class)
          .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("0A000"))
          .hasMessageContaining("FOR UPDATE alone");
    }
  }

  @Test
  void withoutAConnectionOfTheProtocolAnAdvisoryLockIsRefused() {
    assertThatThrownBy(() -> {
      try (final com.arcadedb.query.sql.executor.ResultSet rows = getServerDatabase(0, getDatabaseName()).command("postgresql",
          "SELECT pg_advisory_lock(1)")) {
        rows.next();
      }
    }).hasMessageContaining("PostgreSQL protocol");
  }

  private void same(final String mode, final List<Step> steps) throws Exception {
    assumeTrue(postgres != null, "Docker is needed to run PostgreSQL 18");
    final List<String> expected = run(steps, () -> postgres(mode));
    final List<String> actual = run(steps, () -> arcade(mode));
    for (int i = 0; i < steps.size(); i++)
      System.out.println("pg-advisory " + steps.get(i).session() + " " + steps.get(i).kind() + " " + steps.get(i).sql()
          + " | postgresql " + expected.get(i) + " | server " + actual.get(i));
    assertThat(actual).isEqualTo(expected);
  }

  private static List<String> run(final List<Step> steps, final Opener opener) throws Exception {
    final Map<Character, Connection> connections = new HashMap<>();
    final Map<Character, ExecutorService> threads = new HashMap<>();
    final Map<Character, Future<String>> waiting = new HashMap<>();
    final List<String> outcomes = new ArrayList<>();
    try {
      for (final char session : new char[] { 'A', 'B' }) {
        connections.put(session, opener.open());
        threads.put(session, Executors.newSingleThreadExecutor());
      }
      for (final Step step : steps) {
        final Connection connection = connections.get(step.session());
        final ExecutorService thread = threads.get(step.session());
        switch (step.kind()) {
        case RUN -> outcomes.add(thread.submit(() -> outcome(connection, step.sql())).get(60, TimeUnit.SECONDS));
        case WAITS -> {
          final Future<String> sent = thread.submit(() -> outcome(connection, step.sql()));
          Thread.sleep(1500);
          outcomes.add(sent.isDone() ? "did not wait: " + sent.get() : "waits");
          waiting.put(step.session(), sent);
        }
        case AWAIT -> outcomes.add(waiting.remove(step.session()).get(60, TimeUnit.SECONDS));
        case CLOSE -> {
          connection.close();
          outcomes.add("closed");
        }
        }
      }
    } finally {
      for (final Connection connection : connections.values())
        try {
          connection.close();
        } catch (final SQLException ignored) {
          // closed by a step
        }
      for (final ExecutorService thread : threads.values())
        thread.shutdownNow();
    }
    return outcomes;
  }

  /** The rows of the first result, {@code ok}, or the SQLSTATE. */
  private static String outcome(final Connection connection, final String sql) {
    try (final Statement statement = connection.createStatement()) {
      statement.setQueryTimeout(60);
      if (!statement.execute(sql))
        return "ok";
      try (final java.sql.ResultSet rs = statement.getResultSet()) {
        final ResultSetMetaData columns = rs.getMetaData();
        final List<List<String>> rows = new ArrayList<>();
        while (rs.next()) {
          final List<String> row = new ArrayList<>();
          for (int i = 1; i <= columns.getColumnCount(); i++)
            row.add(String.valueOf(rs.getString(i)));
          rows.add(row);
        }
        return rows.toString();
      }
    } catch (final SQLException e) {
      return e.getSQLState();
    }
  }

  /** The label, the type name, and the value of each column of the first row, or the SQLSTATE. */
  private static List<String> columns(final Connection connection, final String sql) {
    try (final Statement statement = connection.createStatement(); final java.sql.ResultSet rs = statement.executeQuery(sql)) {
      final ResultSetMetaData columns = rs.getMetaData();
      final List<String> described = new ArrayList<>();
      final boolean row = rs.next();
      for (int i = 1; i <= columns.getColumnCount(); i++)
        described.add(columns.getColumnLabel(i) + " " + columns.getColumnTypeName(i) + " '" + (row ? rs.getString(i) : "no row") + "'");
      return described;
    } catch (final SQLException e) {
      return List.of("error " + e.getSQLState());
    }
  }

  /** The values of {@code sql}, and the SQLSTATE and the text of each warning it sent. */
  private static String warned(final Connection connection, final String sql) {
    try (final Statement statement = connection.createStatement()) {
      final List<String> values = new ArrayList<>();
      try (final java.sql.ResultSet rs = statement.executeQuery(sql)) {
        while (rs.next())
          for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
            values.add(String.valueOf(rs.getString(i)));
      }
      final List<String> warnings = new ArrayList<>();
      for (java.sql.SQLWarning warning = statement.getWarnings(); warning != null; warning = warning.getNextWarning())
        warnings.add(warning.getSQLState() + " " + warning.getMessage());
      return values + " warnings " + warnings;
    } catch (final SQLException e) {
      return "error " + e.getSQLState();
    }
  }

  private static List<String> described(final Connection connection, final String statement) {
    try (final PreparedStatement prepared = connection.prepareStatement(statement)) {
      final ParameterMetaData parameters = prepared.getParameterMetaData();
      final List<String> types = new ArrayList<>();
      for (int i = 1; i <= parameters.getParameterCount(); i++)
        types.add(parameters.getParameterTypeName(i));
      return types;
    } catch (final SQLException e) {
      return List.of("error " + e.getSQLState());
    }
  }

  private static Connection postgres(final String mode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "postgres");
    properties.setProperty("password", PASSWORD);
    properties.setProperty("preferQueryMode", mode);
    properties.setProperty("binaryTransfer", "false");
    properties.setProperty("socketTimeout", "90");
    return DriverManager.getConnection(postgresUrl, properties);
  }

  private Connection arcade(final String mode) throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("ssl", "false");
    properties.setProperty("preferQueryMode", mode);
    properties.setProperty("binaryTransfer", "false");
    properties.setProperty("socketTimeout", "90");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }
}
