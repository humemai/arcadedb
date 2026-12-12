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
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.postgresql.util.PGobject;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The differential job (docs/postgresql-differential.md): the statements of {@code differential/*.sql} run, in order and as written,
 * on PostgreSQL 18 (the official image, started through Testcontainers) and on the {@code postgresql} language of an in-process
 * server, both through pgjdbc, so both sides speak the PostgreSQL wire protocol. Each statement gives one line of
 * {@code target/pg-differential/<group>.jsonl} with what each side answered. {@code .github/scripts/pg_differential.py} compares
 * the two answers and judges them against the baseline. This class judges nothing: it fails only when a group cannot run to its
 * end, never because of an answer.
 * <p>
 * Each group starts with an empty database on each side and runs its setup statements on both, so every statement of the group
 * sees the same data. A statement with the flag {@code rollback} runs between BEGIN and ROLLBACK on both sides.
 * <p>
 * Runs only with {@code -Dpgdiff.run=true} (the workflow pg-differential.yml) and needs a Docker daemon. {@code -Dpgdiff.tier=fast}
 * (the default) runs the groups marked fast, {@code all} runs every group, and {@code -Dpgdiff.groups=a,b} runs the named ones.
 */
@EnabledIfSystemProperty(named = "pgdiff.run", matches = "true")
class PostgreSQLDifferentialTest extends PostgresWireProtocolTestBase {
  private static final String IMAGE    = System.getProperty("pgdiff.image", "postgres:18");
  private static final String PASSWORD = "differential";
  private static final int    ROW_CAP  = 1000;
  private static final Path   REPORTS  = Path.of("target", "pg-differential");

  private static GenericContainer<?> container;

  private static final class Item {
    String               id;
    String               cls;
    String               reason;
    String               sql;
    final List<String>   flags  = new ArrayList<>();
    final List<String[]> params = new ArrayList<>();
  }

  private static final class Group {
    String       name;
    String       tier;
    String       setup = "";
    final List<Item> items = new ArrayList<>();
  }

  private interface Opener {
    Connection open() throws Exception;
  }

  /** One connection of one side, opened again when a statement closed it. */
  private static final class Session implements AutoCloseable {
    private final Opener     opener;
    private       Connection connection;

    private Session(final Opener opener) {
      this.opener = opener;
    }

    Connection connection() throws Exception {
      if (connection == null || connection.isClosed())
        connection = opener.open();
      return connection;
    }

    @Override
    public void close() {
      if (connection != null)
        try {
          connection.close();
        } catch (final SQLException ignored) {
          // the server goes away anyway
        }
    }
  }

  @Override
  public void setTestConfiguration() {
    super.setTestConfiguration();
    GlobalConfiguration.POSTGRES_LANGUAGES.setValue("sqlscript,cypher,opencypher,postgresql");
  }

  /** Each group starts from an empty database. */
  @Override
  protected void populateDatabase() {
  }

  static Stream<String> groups() throws IOException {
    final String tier = System.getProperty("pgdiff.tier", "fast");
    final String named = System.getProperty("pgdiff.groups", "");
    final List<String> wanted = named.isBlank() ? List.of() : List.of(named.split(","));
    final List<String> names = new ArrayList<>();
    for (final Group group : corpus())
      if (wanted.isEmpty() ? tier.equals("all") || group.tier.equals("fast") : wanted.contains(group.name))
        names.add(group.name);
    assertThat(names).as("groups to run").isNotEmpty();
    return names.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("groups")
  void group(final String name) throws Exception {
    final Group group = corpus().stream().filter(g -> g.name.equals(name)).findFirst().orElseThrow();
    Files.createDirectories(REPORTS);
    final String server = postgresServer();

    // a database of the same name on both sides, so that current_database() answers the same
    try (final Connection admin = openPostgres(server + "postgres")) {
      final Map<String, Object> dropped = exec(admin, "DROP DATABASE IF EXISTS \"" + getDatabaseName() + "\" WITH (FORCE)", List.of());
      assertThat(dropped.get("ok")).as(String.valueOf(dropped)).isEqualTo(true);
      final Map<String, Object> created = exec(admin, "CREATE DATABASE \"" + getDatabaseName() + "\"", List.of());
      assertThat(created.get("ok")).as(String.valueOf(created)).isEqualTo(true);
    }

    try (final Session pg = new Session(() -> openPostgres(server + getDatabaseName()));
        final Session arc = new Session(this::openLanguage);
        final Writer out = Files.newBufferedWriter(REPORTS.resolve(group.name + ".jsonl"), StandardCharsets.UTF_8)) {
      writeAbout(pg.connection());
      int number = 0;
      for (final String statement : splitSetup(group.setup)) {
        final Item setup = new Item();
        setup.id = group.name + "-setup-" + (++number);
        setup.cls = "SETUP";
        setup.reason = "";
        setup.sql = statement;
        record(out, group, setup, pg, arc);
      }
      for (final Item item : group.items)
        record(out, group, item, pg, arc);
    }
  }

  private void record(final Writer out, final Group group, final Item item, final Session pg, final Session arc) throws Exception {
    System.out.println("pg-differential " + item.id);
    final Map<String, Object> line = new LinkedHashMap<>();
    line.put("group", group.name);
    line.put("id", item.id);
    line.put("class", item.cls);
    line.put("reason", item.reason);
    line.put("flags", item.flags);
    line.put("sql", item.sql);
    line.put("pg", run(pg.connection(), item));
    line.put("arc", run(arc.connection(), item));
    out.write(json(line));
    out.write('\n');
    out.flush();
  }

  /** The statement as the corpus says: between BEGIN and ROLLBACK for a statement that must not change the data. */
  private static Map<String, Object> run(final Connection connection, final Item item) {
    final boolean extended = item.flags.contains("extended");
    if (!item.flags.contains("rollback"))
      return exec(connection, item.sql, item.params, extended);
    exec(connection, "BEGIN", List.of());
    final Map<String, Object> result = exec(connection, item.sql, item.params, extended);
    exec(connection, "ROLLBACK", List.of());
    return result;
  }

  /**
   * The JDBC URL of the PostgreSQL server, without a database: the service container of the workflow (PGDIFF_PG_HOST and
   * PGDIFF_PG_PORT), or else an official image that Testcontainers starts.
   */
  private static synchronized String postgresServer() {
    final String host = System.getenv("PGDIFF_PG_HOST");
    if (host != null && !host.isBlank())
      return "jdbc:postgresql://" + host + ":" + environment("PGDIFF_PG_PORT").replace("unknown", "5432") + "/";
    final GenericContainer<?> postgres = postgresContainer();
    return "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/";
  }

  private static GenericContainer<?> postgresContainer() {
    if (container == null) {
      container = new GenericContainer<>(IMAGE)
          .withExposedPorts(5432)
          .withEnv(Map.of("POSTGRES_PASSWORD", PASSWORD, "POSTGRES_DB", "postgres", "POSTGRES_INITDB_ARGS",
              "--locale=C --encoding=UTF8"))
          .withCommand("postgres", "-c", "fsync=off", "-c", "timezone=UTC")
          .withStartupTimeout(Duration.ofSeconds(180))
          .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));
      container.start();
      Runtime.getRuntime().addShutdownHook(new Thread(() -> container.stop()));
    }
    return container;
  }

  private static Connection openPostgres(final String url) throws Exception {
    final Properties properties = new Properties();
    properties.setProperty("user", "postgres");
    properties.setProperty("password", PASSWORD);
    properties.setProperty("socketTimeout", "90");
    SQLException last = null;
    for (int attempt = 0; attempt < 30; attempt++) {
      try {
        return DriverManager.getConnection(url, properties);
      } catch (final SQLException e) {
        last = e;
        Thread.sleep(1000);
      }
    }
    throw new IllegalStateException("PostgreSQL did not accept a connection at " + url, last);
  }

  private Connection openLanguage() throws SQLException {
    final Properties properties = new Properties();
    properties.setProperty("user", "root");
    properties.setProperty("password", DEFAULT_PASSWORD_FOR_TESTS);
    properties.setProperty("sslmode", "disable");
    properties.setProperty("socketTimeout", "90");
    properties.setProperty("options", "-c arcadedb.language=postgresql");
    return DriverManager.getConnection(getServerPostgresJdbcUrl(), properties);
  }

  /** What was measured: the server, the commit, the run, the time and the tier. */
  private static void writeAbout(final Connection postgres) throws Exception {
    final String version;
    try (final Statement statement = postgres.createStatement(); final ResultSet rs = statement.executeQuery("SELECT version()")) {
      rs.next();
      version = rs.getString(1);
    }
    Files.writeString(REPORTS.resolve("about.tsv"), "key\tvalue\n"
        + "PostgreSQL\t" + version + "\n"
        + "engine\t" + environment("PGDIFF_COMMIT") + "\n"
        + "CI run\t" + environment("PGDIFF_RUN_URL") + "\n"
        + "tier\t" + System.getProperty("pgdiff.tier", "fast") + "\n"
        + "date\t" + Instant.now().truncatedTo(ChronoUnit.SECONDS) + "\n", StandardCharsets.UTF_8);
  }

  private static String environment(final String name) {
    final String value = System.getenv(name);
    return value == null || value.isBlank() ? "unknown" : value;
  }

  /** The setup of a group as statements: each ends with a semicolon at the end of a line. */
  static List<String> splitSetup(final String setup) {
    final List<String> statements = new ArrayList<>();
    final StringBuilder current = new StringBuilder();
    for (final String line : setup.split("\n")) {
      if (current.length() > 0)
        current.append('\n');
      current.append(line);
      if (line.stripTrailing().endsWith(";")) {
        statements.add(current.toString().strip());
        current.setLength(0);
      }
    }
    if (!current.toString().isBlank())
      statements.add(current.toString().strip());
    return statements;
  }

  /** The groups of the corpus, in the order of index.txt. The Python judge reads the same format. */
  static List<Group> corpus() throws IOException {
    final List<Group> groups = new ArrayList<>();
    for (final String file : resource("/differential/index.txt").split("\n")) {
      if (file.isBlank() || file.startsWith("#"))
        continue;
      Group group = null;
      Item item = null;
      String block = null;
      final List<String> body = new ArrayList<>();
      for (final String line : (resource("/differential/" + file.strip()) + "\n--# group @end@").split("\n")) {
        // a merge conflict left in a statement file would join the statement before it and fail on both servers alike, so it would read SAME
        if (line.startsWith("<<<<<<< ") || line.equals("=======") || line.startsWith(">>>>>>> "))
          throw new IllegalStateException("A merge conflict marker in " + file.strip() + ": " + line);
        if (line.startsWith("--! ")) {
          // a flag or a parameter of the item: the statement goes on after it
          final String[] words = line.substring(4).strip().split("\\s+", 3);
          if (item == null)
            throw new IllegalStateException("A directive outside an item: " + line);
          if (words[0].equals("param"))
            item.params.add(new String[] { words[1], words.length > 2 ? words[2] : "" });
          else
            item.flags.add(words[0]);
          continue;
        }
        if (line.startsWith("--# setup-from ")) {
          if (group == null)
            throw new IllegalStateException("A setup outside a group: " + line);
          group.setup = resource("/differential/" + line.substring("--# setup-from ".length()).strip()).strip();
          continue;
        }
        final boolean setup = line.strip().equals("--# setup");
        final boolean start = line.startsWith("--# group ");
        if (!setup && !start && !line.startsWith("--@ ")) {
          body.add(line);
          continue;
        }
        final String text = String.join("\n", body).strip();
        body.clear();
        if ("setup".equals(block) && group != null)
          group.setup = text;
        else if ("sql".equals(block) && item != null)
          item.sql = text;
        block = null;
        if (setup) {
          item = null;
          block = "setup";
        } else if (start) {
          final String[] words = line.substring("--# group ".length()).strip().split("\\s+");
          if (words[0].equals("@end@"))
            break;
          group = new Group();
          group.name = words[0];
          group.tier = words.length > 1 ? words[1] : "fast";
          groups.add(group);
          item = null;
        } else {
          final String[] words = line.substring(4).strip().split("\\s+", 3);
          item = new Item();
          item.id = words[0];
          item.cls = words.length > 1 ? words[1] : "";
          item.reason = words.length > 2 ? words[2] : "";
          group.items.add(item);
          block = "sql";
        }
      }
    }
    return groups;
  }

  private static String resource(final String name) throws IOException {
    try (final InputStream in = PostgreSQLDifferentialTest.class.getResourceAsStream(name)) {
      if (in == null)
        throw new IllegalStateException("No resource " + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static Map<String, Object> exec(final Connection connection, final String sql, final List<String[]> params) {
    return exec(connection, sql, params, false);
  }

  private static Map<String, Object> exec(final Connection connection, final String sql, final List<String[]> params,
      final boolean extended) {
    try {
      if (params.isEmpty() && !extended) {
        try (final Statement statement = connection.createStatement()) {
          statement.setEscapeProcessing(false);
          statement.setQueryTimeout(30);
          return outcome(statement, statement.execute(sql));
        }
      }
      try (final PreparedStatement statement = connection.prepareStatement(sql)) {
        for (int i = 0; i < params.size(); i++)
          bind(statement, i + 1, params.get(i)[0], params.get(i)[1]);
        statement.setQueryTimeout(30);
        return outcome(statement, statement.execute());
      }
    } catch (final SQLException e) {
      final Map<String, Object> result = failure(e.getSQLState(), e.getMessage());
      if (e instanceof PSQLException p && p.getServerErrorMessage() != null) {
        final ServerErrorMessage server = p.getServerErrorMessage();
        result.put("text", server.getMessage());
        result.put("detail", server.getDetail());
        result.put("hint", server.getHint());
      }
      return result;
    } catch (final RuntimeException e) {
      // a statement that the driver cannot handle is an answer too, not a failure of the job
      return failure("client", String.valueOf(e));
    }
  }

  private static Map<String, Object> failure(final String state, final String message) {
    final Map<String, Object> result = new LinkedHashMap<>();
    result.put("ok", false);
    result.put("state", state);
    result.put("message", message);
    return result;
  }

  private static void bind(final PreparedStatement statement, final int index, final String type, final String written)
      throws SQLException {
    // the corpus writes an empty string as two single quotes
    final String value = written.equals("''") ? "" : written;
    switch (type) {
    case "null" -> statement.setNull(index, Types.OTHER);
    case "bool" -> statement.setBoolean(index, Boolean.parseBoolean(value));
    case "double" -> statement.setDouble(index, Double.parseDouble(value));
    case "long" -> statement.setLong(index, Long.parseLong(value));
    case "int" -> statement.setInt(index, Integer.parseInt(value));
    case "string" -> statement.setString(index, value);
    case "timestamp" -> statement.setTimestamp(index, Timestamp.valueOf(value));
    case "jsonb" -> {
      final PGobject object = new PGobject();
      object.setType("jsonb");
      object.setValue(value);
      statement.setObject(index, object);
    }
    default -> throw new IllegalStateException("Unknown parameter type " + type);
    }
  }

  private static Map<String, Object> outcome(final Statement statement, final boolean hasRows) throws SQLException {
    final Map<String, Object> result = new LinkedHashMap<>();
    result.put("ok", true);
    if (hasRows) {
      try (final ResultSet rs = statement.getResultSet()) {
        final ResultSetMetaData metaData = rs.getMetaData();
        final int columns = metaData.getColumnCount();
        final List<Object> names = new ArrayList<>();
        final List<Object> types = new ArrayList<>();
        for (int i = 1; i <= columns; i++)
          names.add(metaData.getColumnLabel(i));
        final List<Object> rows = new ArrayList<>();
        int count = 0;
        while (rs.next()) {
          count++;
          if (count > ROW_CAP)
            continue;
          final List<Object> row = new ArrayList<>();
          for (int i = 1; i <= columns; i++) {
            try {
              row.add(rs.getString(i));
            } catch (final SQLException | RuntimeException e) {
              row.add("client cannot read the value: " + e.getMessage());
            }
          }
          rows.add(row);
        }
        for (int i = 1; i <= columns; i++) {
          try {
            types.add(metaData.getColumnTypeName(i));
          } catch (final SQLException | RuntimeException e) {
            types.add("client cannot read the type: " + e.getMessage());
          }
        }
        result.put("columns", names);
        result.put("types", types);
        result.put("rows", rows);
        result.put("count", count);
      }
    } else
      result.put("count", statement.getUpdateCount());
    return result;
  }

  private static String json(final Object value) {
    final StringBuilder out = new StringBuilder();
    append(out, value);
    return out.toString();
  }

  private static void append(final StringBuilder out, final Object value) {
    if (value == null)
      out.append("null");
    else if (value instanceof Boolean || value instanceof Integer || value instanceof Long)
      out.append(value);
    else if (value instanceof Map<?, ?> map) {
      out.append('{');
      boolean first = true;
      for (final Map.Entry<?, ?> entry : map.entrySet()) {
        if (!first)
          out.append(',');
        first = false;
        append(out, String.valueOf(entry.getKey()));
        out.append(':');
        append(out, entry.getValue());
      }
      out.append('}');
    } else if (value instanceof List<?> list) {
      out.append('[');
      for (int i = 0; i < list.size(); i++) {
        if (i > 0)
          out.append(',');
        append(out, list.get(i));
      }
      out.append(']');
    } else {
      out.append('"');
      final String text = value.toString();
      for (int i = 0; i < text.length(); i++) {
        final char c = text.charAt(i);
        if (c == '"' || c == '\\')
          out.append('\\').append(c);
        else if (c < 0x20)
          out.append("\\u00").append(Character.forDigit(c >> 4, 16)).append(Character.forDigit(c & 0xf, 16));
        else
          out.append(c);
      }
      out.append('"');
    }
  }
}
