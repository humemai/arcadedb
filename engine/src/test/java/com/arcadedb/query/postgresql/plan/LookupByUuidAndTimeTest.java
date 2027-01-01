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
package com.arcadedb.query.postgresql.plan;

import com.arcadedb.GlobalConfiguration;
import com.arcadedb.TestHelper;
import com.arcadedb.database.DatabaseInternal;
import com.arcadedb.database.MutableDocument;
import com.arcadedb.query.postgresql.SessionTimeZone;
import com.arcadedb.query.sql.executor.Result;
import com.arcadedb.query.sql.executor.ResultSet;
import com.arcadedb.schema.VertexType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Random;
import java.util.TimeZone;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lookups by a {@code uuid}, a {@code date}, a {@code timestamp}, and a {@code timestamptz} read the index (fork issue #965). The
 * random tests ask a table with indexes and one without the same, over rows that each language and the Java API wrote.
 */
class LookupByUuidAndTimeTest extends TestHelper {
  private static final int ROWS = 800;

  private final Random random = new Random(965);

  private Class<?> implementation;
  private boolean  nanos;

  @AfterEach
  void theDefaultsAgain() {
    SessionTimeZone.clear();
    GlobalConfiguration.DATE_IMPLEMENTATION.reset();
    GlobalConfiguration.DATE_TIME_IMPLEMENTATION.reset();
  }

  /** Every way to write a value: a table has rows of each, and the two tables the same ones. */
  @ParameterizedTest
  @CsvSource({ "uuid,,", "date,,", "timestamp,,", "timestamptz,,", "timestamp,DATETIME,", "timestamp,DATETIME_SECOND,", "timestamp,DATETIME_NANOS,",
      "timestamp,,java.time.ZonedDateTime", "timestamptz,,java.time.Instant", "timestamp,DATETIME,java.util.Date", "timestamp,,java.util.Date",
      "date,,java.util.Date", "date,,java.time.LocalDateTime", "timestamptz,,global:java.time.Instant", "date,,global:java.util.Date",
      "date,,global:java.time.LocalDateTime" })
  void theSameRowsWithAndWithoutAnIndex(final String type, final String property, final String className) throws Exception {
    nanos = "DATETIME_NANOS".equals(property);
    if (className != null) {
      implementation = Class.forName(className.replace("global:", ""));
      database.getSchema().setTimeZone(TimeZone.getTimeZone("Asia/Tokyo"));
      if (className.startsWith("global:"))
        (type.equals("date") ? GlobalConfiguration.DATE_IMPLEMENTATION : GlobalConfiguration.DATE_TIME_IMPLEMENTATION).setValue(implementation);
      if (type.equals("date"))
        ((DatabaseInternal) database).getSerializer().setDateImplementation(implementation);
      else
        ((DatabaseInternal) database).getSerializer().setDateTimeImplementation(implementation);
    }
    for (final String table : List.of("k", "plain")) {
      if (property == null)
        run("CREATE TABLE " + table + " (id integer, g integer, v " + type + ", w " + type + " NOT NULL)");
      else {
        database.command("sql", "CREATE DOCUMENT TYPE " + table).close();
        for (final String column : List.of("id INTEGER", "g INTEGER", "v " + property, "w " + property + " (mandatory true, notnull true)"))
          database.command("sql", "CREATE PROPERTY " + table + "." + column).close();
      }
    }
    // one index is there before the rows and one is built from them
    run("CREATE INDEX ON k (v)");
    final List<Object> values = new ArrayList<>();
    database.transaction(() -> write(type, values, 0, ROWS));
    if (property == null)
      infinities(type);
    run("CREATE INDEX ON k (g, v)");
    run("CREATE INDEX ON k (g, w)");
    database.command("sql", "CREATE INDEX ON k (w) NOTUNIQUE_HASH").close();
    compare(type, values, 60);
    database.begin();
    write(type, values, ROWS, 200);
    for (final String change : List.of("DELETE FROM %s WHERE id %% 7 = 3", "UPDATE %s SET v = w WHERE id %% 11 = 5",
        "UPDATE %s SET v = NULL WHERE id %% 13 = 2"))
      for (final String table : List.of("k", "plain"))
        run(change.formatted(table));
    compare(type, values, 30);
    database.rollback();
    compare(type, values, 10);
  }

  /** The records that a query reads, with the rows of the table that has no index. */
  private void reads(final int records, final String query, final Object... parameters) {
    final List<List<Object>> expected = rows(query.formatted("p"), parameters);
    final long before = recordsRead();
    assertThat(rows(query.formatted("k"), parameters)).as(query).isEqualTo(expected);
    assertThat(recordsRead() - before).as("records read by %s", query).isEqualTo(records);
  }

  /** The type of the property is not the one that the rows were written with. */
  @ParameterizedTest
  @CsvSource({ "LONG,DATETIME_MICROS,timestamp", "DATETIME,DATETIME_MICROS,timestamp", "DATE,DATETIME_MICROS,timestamp",
      "DATETIME_NANOS,DATETIME_MICROS,timestamp", "DATETIME_MICROS,DATE,date", "DATETIME_MICROS,DATETIME,timestamp",
      "DATETIME_MICROS,DATETIME_SECOND,timestamp" })
  void aPropertyOfAnotherTypeBefore(final String before, final String after, final String type) {
    for (final String table : List.of("k", "plain")) {
      for (final String sql : List.of("CREATE DOCUMENT TYPE " + table, "CREATE PROPERTY " + table + ".v " + before, "CREATE PROPERTY " + table + ".id INTEGER"))
        database.command("sql", sql).close();
      database.begin();
      for (int i = 0; i < 40; i++) {
        final LocalDateTime time = LocalDateTime.of(2026, 1, 1 + i % 5, i % 3, 0, i % 2, i % 7 * 1000 + (before.equals("DATETIME_NANOS") ? i % 3 * 400 : 0));
        database.command("sql", "INSERT INTO " + table + " SET id = ?, v = ?", i, switch (before) {
          case "LONG" -> time.toEpochSecond(ZoneOffset.UTC) * (i % 4 == 0 ? 1_000L : 1_000_000L);
          case "DATE" -> time.toLocalDate();
          default -> time;
        }).close();
      }
      database.commit();
      database.command("sql", "DROP PROPERTY " + table + ".v").close();
      database.command("sql", "CREATE PROPERTY " + table + ".v " + after).close();
    }
    database.command("sql", "CREATE INDEX ON k (v) NOTUNIQUE").close();
    for (final String literal : List.of("2026-01-01", "2026-01-03", "2026-01-02 01:00:01", "2026-01-05 01:00:00.000004",
        "2026-01-02 01:00:01.000001", "2026-01-04 00:00:01.000003"))
      for (final String operator : List.of("=", "<", ">=", ">", "<="))
        same("SELECT id FROM %s WHERE v " + operator + " '" + (type.equals("date") ? literal.substring(0, 10) : literal) + "'::" + type + " ORDER BY id");
  }

  private long recordsRead() {
    return ((Number) database.getStats().get("readRecord")).longValue();
  }

  /** A number in quotes reads what the others do (fork issue #986). */
  @ParameterizedTest
  @ValueSource(strings = { "integer", "bigint", "smallint", "uuid", "date", "timestamp", "timestamptz" })
  void onlyTheRecordsOfTheAnswerAreRead(final String type) {
    final boolean isNumber = type.endsWith("int") || type.equals("integer");
    final String value = type.equals("uuid") ? "('00000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid"
        : isNumber ? "g" : type.equals("date") ? "DATE '2026-01-01' + g" : "TIMESTAMP '2026-01-01' + g * INTERVAL '1 day'";
    for (final String table : List.of("k", "p")) {
      run("CREATE TABLE " + table + " (v " + type + (table.equals("k") ? " PRIMARY KEY" : " NOT NULL") + ", g integer, x integer)");
      run("INSERT INTO " + table + " SELECT " + value + ", g % 2, g FROM generate_series(0, 1999) g");
    }
    run("CREATE INDEX ON k (g, v)");
    run("CREATE TABLE few (id integer, r " + type + " REFERENCES k (v)" + ")");
    final boolean isUuid = type.equals("uuid");
    final String a = isUuid ? "'00000000-0000-0000-0000-000000000005'" : isNumber ? "'5'" : "'2026-01-06'";
    final String b = isUuid ? "'00000000-0000-0000-0000-000000000007'" : isNumber ? "'7'" : "'2026-01-08'";
    final String c = isUuid ? "'00000000-0000-0000-0000-000000000009'" : isNumber ? "'9'" : "'2026-01-10'";
    run("INSERT INTO few VALUES (1, " + a + "), (2, " + b + "), (3, NULL)");
    for (final String one : List.of(a, a + "::" + type, "$1", "$1::" + type, "(SELECT " + a + "::" + type + ")", "ANY (ARRAY(SELECT " + a + "::" + type + "))"))
      if (one.startsWith("$1"))
        reads(1, "SELECT x FROM %s WHERE v = " + one, one.equals("$1") ? switch (type) {
          case "integer", "bigint", "smallint" -> 5;
          case "uuid" -> UUID.fromString(a.replace("'", ""));
          case "date" -> LocalDate.of(2026, 1, 6);
          case "timestamp" -> LocalDateTime.of(2026, 1, 6, 0, 0);
          default -> LocalDateTime.of(2026, 1, 6, 0, 0).atOffset(ZoneOffset.UTC);
        } : a.replace("'", ""));
      else
        reads(1, "SELECT x FROM %s WHERE v = " + one);
    reads(2, "SELECT x FROM %s WHERE v IN (" + a + ", " + b + ")");
    reads(2, "SELECT x FROM %s WHERE v = ANY ($1::" + type + "[])", "{" + (a + "," + b).replace("'", "") + "}");
    reads(2, "SELECT x FROM %s WHERE v = " + a + " OR v = " + b);
    // and the three rows of few
    reads(4, "SELECT x FROM %s WHERE v = (SELECT r FROM few WHERE id = 1)");
    reads(5, "SELECT x FROM %s WHERE v IN (SELECT r FROM few) ORDER BY x");
    reads(1, "SELECT x FROM %s WHERE g = 1 AND v = " + a);
    // a uuid has no ranges: PostgreSQL reads them from the index, and few statements have one
    reads(isUuid ? 1_000 : 2, "SELECT x FROM %s WHERE v BETWEEN " + a + " AND " + b + " AND g = 1");
    reads(isUuid ? 2_000 : 3, "SELECT x FROM %s WHERE v BETWEEN " + a + " AND " + b);
    reads(isUuid ? 2_000 : 2, "SELECT x FROM %s WHERE v >= " + a + " AND v < " + b);
    reads(isUuid ? 2_000 : 5, "SELECT x FROM %s WHERE v < " + a);
    reads(1, "SELECT x FROM %s WHERE g = 1 ORDER BY v LIMIT 1");
    reads(1, "SELECT x FROM %s WHERE g = 1 ORDER BY v DESC LIMIT 1");
    reads(5, "SELECT x FROM few JOIN %s ON v = r ORDER BY x");
    reads(5, "SELECT few.id, x FROM few LEFT JOIN %s ON v = r ORDER BY 1");
    reads(5, "SELECT few.id, x FROM few LEFT JOIN %s ON v = r AND g = 1 ORDER BY 1");
    reads(5, "WITH next AS (SELECT r FROM few ORDER BY id LIMIT 2) SELECT x FROM %s, next WHERE v = next.r ORDER BY x");
    changes(1, "UPDATE k SET x = -1 WHERE v = " + a);
    changes(1, "UPDATE k SET x = -2 WHERE v = (SELECT " + a + "::" + type + ")");
    changes(1, "UPDATE k SET x = -3 WHERE v IN (" + a + ")");
    changes(1, "INSERT INTO k VALUES (" + a + ", 1, 1) ON CONFLICT DO NOTHING");
    changes(1, "INSERT INTO k VALUES (" + a + ", 1, 1) ON CONFLICT (v) DO UPDATE SET x = 7");
    // and the rows of few, which may refer to it
    changes(4, "DELETE FROM k WHERE v = " + c);
    assertThat(rows("SELECT v FROM k WHERE v = " + c)).isEmpty();
  }

  private void changes(final int records, final String sql) {
    final long before = recordsRead();
    run(sql);
    assertThat(recordsRead() - before).as("records read by %s", sql).isEqualTo(records);
  }

  /** What an index holds in another form than the records: the scan stays, and finds the rows. */
  @Test
  void theScanStays() {
    // another language took the pattern away, and wrote upper case
    run("CREATE TABLE k (v uuid, x integer)");
    run("CREATE INDEX ON k (v)");
    run("INSERT INTO k VALUES ('0000000a-0000-0000-0000-00000000000a', 1)");
    final String one = "SELECT x FROM k WHERE v = '0000000A-0000-0000-0000-00000000000A'";
    assertThat(plan(one)).contains("FETCH FROM INDEX");
    database.command("sql", "ALTER PROPERTY k.v REGEXP NULL").close();
    assertThat(plan(one)).contains("SCAN TYPE").doesNotContain("FETCH");
    assertThat(rows(one)).isEqualTo(List.of(List.of(1)));

    run("CREATE TABLE t (v timestamp, z timestamptz, d date)");
    for (final String column : List.of("v", "z", "d"))
      run("CREATE INDEX ON t (" + column + ")");
    final List<String> queries = List.of("SELECT * FROM t WHERE v = '2026-01-01'", "SELECT * FROM t WHERE z = '2026-01-01'");
    // the column in a wider type, and an operator that depends on the time zone of the session
    for (final String wider : List.of("SELECT * FROM t WHERE v = TIMESTAMPTZ '2026-01-01'", "SELECT * FROM t WHERE d = TIMESTAMP '2026-01-01'",
        "SELECT * FROM t WHERE d = TIMESTAMPTZ '2026-01-01'"))
      assertThat(plan(wider)).as(wider).doesNotContain("FETCH");
    for (final String query : queries)
      assertThat(plan(query)).as(query).contains("FETCH FROM INDEX");
    // the engine makes other keys of a time than it makes values
    for (final Class<?> implementation : List.of(Date.class, ZonedDateTime.class)) {
      GlobalConfiguration.DATE_TIME_IMPLEMENTATION.setValue(implementation);
      for (final String query : queries)
        assertThat(plan(query)).as(query).doesNotContain("FETCH");
    }
  }

  /** An infinity makes no range look small: most of the table is read by a scan. */
  @ParameterizedTest
  @ValueSource(strings = { "DATETIME_MICROS", "DATETIME", "DATETIME_SECOND" })
  void aRangeOfMostRowsScansBesideAnInfinity(final String property) {
    for (final String sql : List.of("CREATE VERTEX TYPE k", "CREATE PROPERTY k.v " + property, "CREATE INDEX ON k (v) NOTUNIQUE"))
      database.command("sql", sql).close();
    run("INSERT INTO k (v) SELECT TIMESTAMP '2026-01-01' + g * INTERVAL '1 minute' FROM generate_series(0, 1999) g");
    // a property that keeps less than microseconds takes no infinity from this language (fork issue #1107): sql writes the far
    // values, as the milliseconds of the two infinities
    if ("DATETIME_MICROS".equals(property))
      run("INSERT INTO k (v) VALUES ('infinity'), ('-infinity')");
    else
      database.transaction(() -> {
        database.command("sql", "INSERT INTO k SET v = " + Long.MAX_VALUE / 1_000).close();
        database.command("sql", "INSERT INTO k SET v = " + Long.MIN_VALUE / 1_000).close();
      });
    // the records are read once, for their undeclared properties (fork issue #1096)
    run("SELECT 1 FROM k LIMIT 0");
    long before = recordsRead();
    assertThat(rows("SELECT v FROM k WHERE v >= '2026-01-01' AND v < '2026-01-02'")).hasSize(1_440);
    assertThat(recordsRead() - before).isEqualTo(2_002);
    before = recordsRead();
    assertThat(rows("SELECT v FROM k WHERE v >= '2026-01-01' AND v < '2026-01-01 00:10'")).hasSize(10);
    assertThat(recordsRead() - before).isEqualTo(10);
  }

  @Test
  void aTextThatIsNoValueIsRefused() {
    run("CREATE TABLE k (u uuid PRIMARY KEY, t timestamp, d date)");
    run("CREATE INDEX ON k (t)");
    run("CREATE INDEX ON k (d)");
    for (final String condition : List.of("u = 'abc'", "u IN ('abc', '00000000-0000-0000-0000-000000000005')", "t = 'abc'", "t > 'abc'", "d = 'abc'"))
      assertThatThrownBy(() -> rows("SELECT * FROM k WHERE " + condition)).as(condition).hasMessageContaining("abc");
  }

  private String plan(final String sql) {
    return rows("EXPLAIN " + sql).toString();
  }

  private void write(final String type, final List<Object> values, final int from, final int count) {
    for (int i = from; i < from + count; i++) {
      final Object v = i % 17 == 0 ? null : i % 5 == 0 && !values.isEmpty() ? values.get(random.nextInt(values.size())) : value(type);
      final Object w = value(type);
      if (v != null)
        values.add(v);
      final int way = i % 4;
      for (final String table : List.of("k", "plain"))
        if (way == 0)
          run("INSERT INTO " + table + " (id, g, v, w) VALUES (" + i + ", " + i % 5 + ", " + (v == null ? "NULL" : text(v)) + ", " + text(w) + ")");
        else if (way == 1)
          database.command("sql", "INSERT INTO " + table + " SET id = ?, g = ?, v = ?, w = ?", i, i % 5, sent(v), sent(w)).close();
        else if (way == 2 && i % 8 == 2 && database.getSchema().getType(table) instanceof VertexType)
          database.command("opencypher", "CREATE (:" + table + " {id: " + i + ", g: " + i % 5 + (v == null ? "" : ", v: " + cypher(type, v)) + ", w: "
              + cypher(type, w) + "})").close();
        else {
          final MutableDocument document = database.getSchema().getType(table) instanceof VertexType ? database.newVertex(table) : database.newDocument(table);
          document.set("id", i, "g", i % 5, "v", javaValue(v, i), "w", javaValue(w, i / 4));
          document.save();
        }
    }
  }

  private void infinities(final String type) {
    if (type.equals("uuid"))
      return;
    for (final String table : List.of("k", "plain"))
      run("INSERT INTO " + table + " (id, g, v, w) VALUES (9001, 2, 'infinity', 'infinity'), "
          + "(9002, 2, '-infinity', '-infinity'), (9003, 3, 'infinity', '-infinity')");
  }

  /** What another language sends: a text for some of the values. */
  private static Object sent(final Object value) {
    return value instanceof LocalDateTime time && time.getYear() < 9999 && time.getYear() > 1
        ? time.truncatedTo(ChronoUnit.SECONDS).toString().replace('T', ' ')
        + (time.getSecond() == 0 ? ":00" : "") : value;
  }

  private static String cypher(final String type, final Object value) {
    return switch (type) {
      case "uuid" -> "'" + value + "'";
      case "date" -> "date('" + value + "')";
      case "timestamp" -> "localdatetime('" + value + "')";
      default -> "datetime('" + value + "+00:00')";
    };
  }

  private Object javaValue(final Object value, final int way) {
    return switch (value) {
      case null -> null;
      case LocalDateTime time -> switch (way % 5) {
        case 0 -> time.toInstant(ZoneOffset.UTC);
        case 1 -> time.atZone(ZoneOffset.UTC).withZoneSameInstant(ZoneId.of("America/New_York"));
        case 2 -> implementation == Date.class ? time : time.atOffset(ZoneOffset.UTC).withOffsetSameInstant(ZoneOffset.ofHours(5));
        case 3 -> Date.from(time.toInstant(ZoneOffset.UTC));
        default -> time.plusNanos(789);
      };
      case LocalDate day -> way % 2 == 0 || implementation == LocalDateTime.class ? day : Date.from(day.atStartOfDay().toInstant(ZoneOffset.UTC));
      default -> value;
    };
  }

  private Object value(final String type) {
    if (type.equals("uuid"))
      return new UUID(random.nextInt(4) == 0 ? random.nextInt(3) - 1 : random.nextLong(), random.nextLong()).toString();
    final LocalDateTime time = switch (nanos ? 2 + random.nextInt(4) : random.nextInt(6)) {
      case 0 -> LocalDateTime.of(1, 1, 2, 0, 0).plusSeconds(random.nextInt(100_000));
      case 1 -> LocalDateTime.of(9999, 12, 29, 0, 0).plusSeconds(random.nextInt(100_000));
      case 2 -> LocalDateTime.of(1969, 12, 31, 23, 59, 58).plus(random.nextInt(4_000_000), ChronoUnit.MICROS);
      case 3 -> LocalDateTime.of(2026, 1, 1, 0, 0).plus(random.nextInt(5_000), ChronoUnit.MICROS);
      case 4 -> LocalDateTime.of(2026, 1, 1, 0, 0).plusDays(random.nextInt(60));
      default -> LocalDateTime.of(1700 + random.nextInt(500), 1 + random.nextInt(12), 1 + random.nextInt(28), random.nextInt(24), random.nextInt(60),
          random.nextInt(60), random.nextInt(1_000_000) * 1_000);
    };
    return type.equals("date") ? time.toLocalDate() : time;
  }

  private void compare(final String type, final List<Object> values, final int rounds) {
    for (int i = 0; i < rounds; i++) {
      if (i % 3 == 0)
        SessionTimeZone.set("America/New_York");
      else
        SessionTimeZone.clear();
      final String a = literal(type, values);
      final String b = literal(type, values);
      final String c = literal(type, values);
      final List<String> conditions = new ArrayList<>(List.of("v = " + a, "v IN (" + a + ", " + b + ", " + c + ")", "v = " + a + " OR v = " + b,
          "v = ANY (ARRAY[" + a + "::" + type + ", " + b + "])", "v = (SELECT " + a + "::" + type + ")",
          "v IN (SELECT w FROM k WHERE id < 5)", "g = 2 AND v = " + a, "g = 2 AND v IN (" + a + ", " + b + ")", "w = " + b));
      if (!type.equals("uuid"))
        for (final String column : List.of("v", "g = 2 AND v", "g = 3 AND v"))
          conditions.addAll(List.of(column + " >= " + a + " AND v < " + b, column + " BETWEEN " + a + " AND " + b, column + " > " + a, column + " <= " + a,
              column + " < " + a, column + " >= " + a));
      for (final String condition : conditions)
        same("SELECT id FROM %s WHERE " + condition + " ORDER BY id");
      same("SELECT a.id, b.id FROM (SELECT id, w FROM %s WHERE id < 40) a LEFT JOIN %<s b ON b.v = a.w ORDER BY 1, 2");
      same("SELECT id, v FROM %s WHERE g = " + i % 5 + " AND v IS NOT NULL ORDER BY v, id LIMIT 20");
      // rows with the same value have no order
      same("SELECT w FROM %s WHERE g = " + i % 5 + " ORDER BY w LIMIT " + (1 + i * 3));
      same("SELECT w FROM %s WHERE g = " + i % 5 + " AND w > " + a + " ORDER BY w LIMIT 7");
      same("SELECT w FROM %s WHERE g = " + i % 5 + " ORDER BY w DESC LIMIT " + (1 + i * 3));
      same("SELECT w FROM %s WHERE g = " + i % 5 + " AND w < " + a + " ORDER BY w DESC LIMIT 7");
    }
    SessionTimeZone.clear();
  }

  private void same(final String sql) {
    assertThat(rows(sql.formatted("k"))).as(sql).isEqualTo(rows(sql.formatted("plain")));
  }

  private String literal(final String type, final List<Object> values) {
    final Object value = random.nextInt(3) == 0 ? value(type) : values.get(random.nextInt(values.size()));
    final int way = random.nextInt(8);
    if (value instanceof LocalDate day && way < 3)
      return (way == 0 ? "TIMESTAMP '" : "TIMESTAMPTZ '") + day + (random.nextBoolean() ? " 00:00" : " 03:00") + (way == 2 ? "+00'" : "'");
    if (value instanceof LocalDateTime time) {
      if (way == 0)
        return "DATE '" + time.toLocalDate() + "'";
      if (way == 1)
        return "TIMESTAMP " + text(time.plus(random.nextInt(3) - 1, ChronoUnit.MICROS));
      if (way == 2)
        return "'" + (random.nextBoolean() ? "-" : "") + "infinity'";
      if (way == 3)
        return "TIMESTAMPTZ " + text(time + "+00");
      if (way == 4)
        return text(time.truncatedTo(ChronoUnit.MILLIS));
    }
    return text(way == 5 && value instanceof String text ? text.toUpperCase() : value);
  }

  private static String text(final Object value) {
    return "'" + value.toString().replace('T', ' ') + "'";
  }

  private void run(final String sql) {
    database.command("postgresql", sql).close();
  }

  private List<List<Object>> rows(final String sql, final Object... parameters) {
    final List<List<Object>> rows = new ArrayList<>();
    try (final ResultSet resultSet = database.command("postgresql", sql, parameters)) {
      while (resultSet.hasNext()) {
        final Result row = resultSet.next();
        rows.add(row.getPropertyNames().stream().map(name -> (Object) row.getProperty(name)).toList());
      }
    }
    return rows;
  }
}
